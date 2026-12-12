package com.hinnka.mycamera.livephoto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.opengl.*
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import androidx.core.app.ActivityCompat
import com.hinnka.mycamera.lut.LutConfig
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Live Photo 录制管理器 (重构版 - 解决 OOM)
 *
 * 采用“实时编码+样本缓冲”方案：
 * 1. 持续将预览帧发送到硬件编码器 (MediaCodec)。
 * 2. 缓冲编码后的压缩数据 (H.264 Samples) 而非原始像素。
 * 3. 内存占用从数百 MB 降低到约 2-5 MB。
 */
class LivePhotoRecorder(
    private val context: Context,
    durationMs: Long = 3_000L,
    private val frameRateHz: Int = 30
) {
    companion object {
        private const val TAG = "LivePhotoRecorder"
        private const val MIME_TYPE_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MAX_VIDEO_WIDTH = 1440
        private const val MAX_VIDEO_HEIGHT = 1080
        private const val MIN_VIDEO_HEIGHT = 480
        private const val VIDEO_RING_DURATION_MS = 2800L
        private const val DEFAULT_VIDEO_BITRATE = 6_000_000
        private const val LOW_RES_VIDEO_BITRATE = 4_500_000
        private const val I_FRAME_INTERVAL = 1
        private const val SYNC_REQUEST_INTERVAL_US = 500_000L
        private const val FRAME_INTERVAL_NS = 1_000_000_000L / 30L
        private const val ENCODER_DRAIN_TIMEOUT_MS = 2_000L

        private const val MIME_TYPE_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val AUDIO_BITRATE = 64000
    }

    @Volatile
    private var clipDurationMs = durationMs.coerceIn(500L, 5_000L)
    private val preRollDurationMs: Long
        get() = (clipDurationMs / 2L).coerceIn(250L, VIDEO_RING_DURATION_MS)
    private val postRollDurationMs: Long
        get() = maxOf(300L, clipDurationMs - preRollDurationMs)
    private val circularVideoRecorder = CircularSampleRecorder(VIDEO_RING_DURATION_MS)
    private val circularAudioRecorder = CircularSampleRecorder(VIDEO_RING_DURATION_MS, trimAtKeyframeBoundary = false)
    private val samplesLock = Any()

    class Capture internal constructor(
        internal val retainedFromUs: Long,
        internal val encodedThroughUs: StateFlow<Long?>,
        internal val requiresPreShutterKeyframe: Boolean,
        internal val triggerUs: Long,
        internal val preRollUs: Long,
        internal val postRollUs: Long,
    )

    private val pendingCaptures = mutableSetOf<Capture>()
    // A null value wakes waiting exports when this recording stops.
    private var encodedThroughUs = MutableStateFlow<Long?>(null)
    private var lastEncodedKeyframeUs = 0L

    @Volatile
    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null

    @Volatile
    private var audioEncoder: MediaCodec? = null
    @Volatile
    private var audioRecord: AudioRecord? = null

    private var videoFormat: MediaFormat? = null

    private var audioFormat: MediaFormat? = null
    @Volatile
    private var audioSampleRate = 48_000
    @Volatile
    private var audioChannelCount = 2

    // 渲染组件 (负责将纹理绘制到编码器 Surface)
    private var lutRenderer: HardwareLutVideoRenderer? = null

    // 状态控制
    @Volatile
    private var isRunning = false
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var videoDrainJob: Job? = null
    private var audioDrainJob: Job? = null
    private var audioRecordJob: Job? = null
    @Volatile
    private var pendingReleaseJob: Job? = null
    private val renderDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            runnable.run()
        }, "LivePhotoRecorderPipe")
    }.asCoroutineDispatcher()
    private val audioDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runnable.run()
        }, "LivePhotoAudio")
    }.asCoroutineDispatcher()
    private val hardwareMutex = Mutex()

    @Volatile
    private var lastFrameTimestampUs: Long = 0
    private var lastSharedContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    // Accessed on renderDispatcher.
    private var lastSyncRequestUs = 0L
    private var nextPacedFrameNs = 0L

    fun setDurationMs(durationMs: Long) {
        clipDurationMs = durationMs.coerceIn(500L, 5_000L)
    }

    fun isReady(): Boolean = isRunning && videoEncoder != null && videoFormat != null

    /** Called on the GL thread before copying a preview output into a recorder slot. */
    fun shouldDrawFrame(timestampNs: Long): Boolean {
        if (!isRunning || timestampNs <= 0L) return false
        if (nextPacedFrameNs != 0L && timestampNs - nextPacedFrameNs < 0L) return false
        nextPacedFrameNs = timestampNs + FRAME_INTERVAL_NS
        return true
    }

    /**
     * 更新实时编码器的配置（如 LUT 或色彩配方）
     */
    fun updateConfig(lutConfig: LutConfig?, params: ColorRecipeParams?) {
        lutRenderer?.updateConfig(lutConfig, params)
    }

    /**
     * 开始录制 (当实况照片模式开启时调用)
     */
    fun startRecording() = synchronized(samplesLock) {
        if (isRunning) return@synchronized
        resetSamples()
        isRunning = true
        lastFrameTimestampUs = 0
        nextPacedFrameNs = 0L
        PLog.d(TAG, "Live Photo recording prepared")
    }

    private fun resetSamples() {
        encodedThroughUs.value = null
        encodedThroughUs = MutableStateFlow(Long.MIN_VALUE)
        lastEncodedKeyframeUs = 0L
        pendingCaptures.clear()
        circularVideoRecorder.startRecording()
        circularAudioRecorder.startRecording()
        videoFormat = null
        audioFormat = null
    }

    /**
     * 停止录制 (当实况照片模式关闭或相机关闭时调用)
     */
    fun stopRecording() = synchronized(samplesLock) {
        if (!isRunning) return@synchronized
        isRunning = false
        circularVideoRecorder.stopRecording()
        circularAudioRecorder.stopRecording()
        encodedThroughUs.value = null
        pendingReleaseJob = scope.launch(renderDispatcher) {
            hardwareMutex.withLock {
                releaseHardwareLocked()
            }
        }
        PLog.d(TAG, "Live Photo recording stopped")
    }

    fun stopRecordingAndAwaitRelease(timeoutMs: Long = 500L) {
        stopRecording()
        val releaseJob = pendingReleaseJob ?: return
        if (releaseJob.isCompleted) return
        val completed = runBlocking {
            withTimeoutOrNull(timeoutMs) {
                releaseJob.join()
                true
            } ?: false
        }
        if (!completed) {
            PLog.w(TAG, "Timed out waiting ${timeoutMs}ms for Live Photo hardware release")
        }
    }

    /**
     * 处理预览帧 (GL 线程调用)
     */
    fun onPreviewFrame(
        textureId: Int,
        transformMatrix: FloatArray,
        width: Int,
        height: Int,
        timestampNs: Long,
        lutConfig: LutConfig?,
        params: ColorRecipeParams?,
        sharedContext: EGLContext,
        sharedDisplay: EGLDisplay,
        fenceSync: EGLSync? = null,
        onFrameConsumed: (() -> Unit)? = null,
    ) {
        val timestampUs = timestampNs / 1000
        val frameReleased = AtomicBoolean(false)
        fun releasePendingFrame() {
            if (!frameReleased.compareAndSet(false, true)) return
            if (fenceSync != null && fenceSync != EGL15.EGL_NO_SYNC && sharedDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL15.eglDestroySync(sharedDisplay, fenceSync)
            }
            onFrameConsumed?.invoke()
        }

        val frameRecording = synchronized(samplesLock) {
            if (!isRunning || timestampUs <= lastFrameTimestampUs) null
            else {
                lastFrameTimestampUs = timestampUs
                encodedThroughUs
            }
        }
        if (frameRecording == null) {
            releasePendingFrame()
            return
        }

        val matrix = transformMatrix.clone()
        val job = scope.launch(renderDispatcher) {
            try {
                hardwareMutex.withLock {
                    var recording: MutableStateFlow<Long?> = frameRecording
                    fun isCurrentRecording() = synchronized(samplesLock) {
                        isRunning && recording === encodedThroughUs
                    }
                    if (!isCurrentRecording()) return@withLock

                    // 如果上下文发生了变化（比如 App 重入）或者分辨率发生了变化（旋转），必须释放旧编码器并重新创建
                    if (videoEncoder != null && (
                                (lastSharedContext != EGL14.EGL_NO_CONTEXT && lastSharedContext != sharedContext) ||
                                        (lastWidth != width || lastHeight != height)
                                )
                    ) {
                        PLog.w(TAG, "Shared EGL Context or dimensions changed, forcing encoder re-init.")
                        releaseHardwareLocked()
                        synchronized(samplesLock) {
                            if (!isRunning || recording !== encodedThroughUs) return@withLock
                            resetSamples()
                            recording = encodedThroughUs
                        }
                    }

                    // 延迟初始化编码器
                    if (videoEncoder == null && sharedContext != EGL14.EGL_NO_CONTEXT) {
                        initEncoder(width, height, lutConfig, params, sharedContext, sharedDisplay, recording)
                        lastSharedContext = sharedContext
                        lastWidth = width
                        lastHeight = height
                    }

                    if (!isCurrentRecording()) return@withLock

                    requestSyncFrameIfDue(timestampUs)
                    try {
                        lutRenderer?.renderFrame(textureId, matrix, timestampUs, fenceSync = fenceSync)
                    } catch (e: Exception) {
                        PLog.e(TAG, "Failed to render Live Photo frame: timestampUs=$timestampUs", e)
                    }
                }
            } finally {
                releasePendingFrame()
            }
        }
        if (job.isCancelled) {
            releasePendingFrame()
        }
    }

    private fun requestSyncFrameIfDue(timestampUs: Long) {
        val encoder = videoEncoder ?: return
        if (lastSyncRequestUs == 0L) lastSyncRequestUs = timestampUs
        val lastKeyframeUs = synchronized(samplesLock) { lastEncodedKeyframeUs }
        // Some encoders count frames for their configured GOP. Preview gaps then
        // make that GOP last much longer than one second on the capture timeline.
        if (timestampUs - maxOf(lastKeyframeUs, lastSyncRequestUs) < SYNC_REQUEST_INTERVAL_US) return
        lastSyncRequestUs = timestampUs
        try {
            encoder.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (e: IllegalStateException) {
            PLog.w(TAG, "Unable to request Live Photo keyframe: ${e.message}")
        }
    }

    private fun initEncoder(
        width: Int,
        height: Int,
        lutConfig: LutConfig?,
        params: ColorRecipeParams?,
        sharedContext: EGLContext,
        sharedDisplay: EGLDisplay,
        progress: MutableStateFlow<Long?>,
    ) {
        val candidates = resolveEncoderCandidates(width, height)
        if (candidates.isEmpty()) {
            PLog.e(TAG, "No AVC encoder supports a <=1440x1080 size matching aspect ${width}x$height")
            return
        }
        val bitrate = if (candidates.first().width.toLong() * candidates.first().height >= 1_000_000L) {
            DEFAULT_VIDEO_BITRATE
        } else {
            LOW_RES_VIDEO_BITRATE
        }
        var initializedCodec: MediaCodec? = null
        var selectedCandidate: EncoderCandidate? = null
        candidateLoop@ for (candidate in candidates) {
            for (tier in 0..2) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createByCodecName(candidate.codecName)
                    codec.configure(
                        createVideoFormat(candidate.width, candidate.height, bitrate, tier),
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE,
                    )
                    val surface = codec.createInputSurface()
                    codec.start()
                    videoEncoder = codec
                    inputSurface = surface
                    initializedCodec = codec
                    selectedCandidate = candidate
                    break@candidateLoop
                } catch (failure: Exception) {
                    PLog.w(
                        TAG,
                        "AVC encoder config failed: ${candidate.codecName} ${candidate.width}x${candidate.height} tier=$tier",
                        failure,
                    )
                    try {
                        codec?.stop()
                    } catch (_: Exception) {
                    }
                    codec?.release()
                }
            }
        }
        if (initializedCodec == null || selectedCandidate == null) {
            PLog.e(TAG, "All ${candidates.size} AVC encoder candidates failed")
            return
        }

        try {
            lastSyncRequestUs = 0L
            initAudio()
            lutRenderer = HardwareLutVideoRenderer(
                selectedCandidate.width,
                selectedCandidate.height,
                lutConfig,
                params,
            ).apply {
                initialize(checkNotNull(inputSurface), sharedContext, sharedDisplay)
            }
            if (!lutRenderer!!.isReady()) {
                throw IllegalStateException("Live Photo EGL renderer failed to initialize")
            }
            startDraining(progress)
            PLog.i(
                TAG,
                "Encoders initialized: ${selectedCandidate.width}x${selectedCandidate.height}, " +
                    "codec=${selectedCandidate.codecName}, bitrate=$bitrate",
            )
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to initialize Live Photo rendering pipeline", e)
            internalReleaseLocked()
        }
    }

    private data class EncoderCandidate(
        val codecName: String,
        val width: Int,
        val height: Int,
        val aspectError: Float,
    )

    private fun resolveEncoderCandidates(sourceWidth: Int, sourceHeight: Int): List<EncoderCandidate> {
        if (sourceWidth <= 0 || sourceHeight <= 0) return emptyList()
        val targetAspect = sourceWidth.toFloat() / sourceHeight
        val candidateSizes = (MAX_VIDEO_HEIGHT downTo MIN_VIDEO_HEIGHT step 60)
            .map { targetHeight ->
                val targetWidth = (targetHeight * targetAspect).roundToInt().let {
                    if (it % 2 == 0) it else it - 1
                }
                targetWidth to targetHeight
            }
            .filter { (candidateWidth, candidateHeight) ->
                candidateWidth in 2..MAX_VIDEO_WIDTH &&
                    candidateHeight in MIN_VIDEO_HEIGHT..MAX_VIDEO_HEIGHT
            }
            .distinct()
        val candidates = mutableListOf<EncoderCandidate>()
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals(MIME_TYPE_VIDEO, true) } }
        codecs.forEach { codecInfo ->
            val capabilities = try {
                codecInfo.getCapabilitiesForType(MIME_TYPE_VIDEO).videoCapabilities
            } catch (failure: Exception) {
                PLog.w(TAG, "Unable to query ${codecInfo.name} video capabilities", failure)
                return@forEach
            }
            candidateSizes.forEach { (candidateWidth, candidateHeight) ->
                val aspectError = abs(candidateWidth.toFloat() / candidateHeight - targetAspect)
                if (aspectError <= 0.04f &&
                    capabilities.areSizeAndRateSupported(candidateWidth, candidateHeight, frameRateHz.toDouble())
                ) {
                    candidates += EncoderCandidate(codecInfo.name, candidateWidth, candidateHeight, aspectError)
                }
            }
        }
        return candidates
            .distinctBy { Triple(it.codecName, it.width, it.height) }
            .sortedWith(compareBy<EncoderCandidate> { it.aspectError }.thenByDescending { it.width.toLong() * it.height })
            .take(6)
    }

    private fun createVideoFormat(width: Int, height: Int, bitrate: Int, tier: Int): MediaFormat =
        MediaFormat.createVideoFormat(MIME_TYPE_VIDEO, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRateHz)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (tier < 2) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            }
            if (tier == 0) {
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
            }
        }

    private fun initAudio() {
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            PLog.w(TAG, "Audio permission unavailable; recording video without audio")
            return
        }
        val plans = buildList {
            listOf(
                48_000 to AudioFormat.CHANNEL_IN_STEREO,
                48_000 to AudioFormat.CHANNEL_IN_MONO,
                44_100 to AudioFormat.CHANNEL_IN_STEREO,
                44_100 to AudioFormat.CHANNEL_IN_MONO,
            ).forEach { (sampleRate, channelMask) ->
                add(AudioPlan(MediaRecorder.AudioSource.CAMCORDER, sampleRate, channelMask))
            }
            listOf(
                48_000 to AudioFormat.CHANNEL_IN_STEREO,
                48_000 to AudioFormat.CHANNEL_IN_MONO,
                44_100 to AudioFormat.CHANNEL_IN_STEREO,
                44_100 to AudioFormat.CHANNEL_IN_MONO,
            ).forEach { (sampleRate, channelMask) ->
                add(AudioPlan(MediaRecorder.AudioSource.MIC, sampleRate, channelMask))
            }
        }
        for (plan in plans) {
            val minBufferSize = try {
                AudioRecord.getMinBufferSize(
                    plan.sampleRate,
                    plan.channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            } catch (failure: Exception) {
                PLog.w(TAG, "Audio buffer query failed for ${plan.label}", failure)
                continue
            }
            if (minBufferSize <= 0) continue

            var recorder: AudioRecord? = null
            var encoder: MediaCodec? = null
            try {
                recorder = AudioRecord(
                    plan.source,
                    plan.sampleRate,
                    plan.channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufferSize * 2,
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    continue
                }
                val channels = if (plan.channelMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
                val format = MediaFormat.createAudioFormat(MIME_TYPE_AUDIO, plan.sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                }
                encoder = MediaCodec.createEncoderByType(MIME_TYPE_AUDIO).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("AudioRecord did not enter recording state")
                }
                audioRecord = recorder
                audioEncoder = encoder
                audioSampleRate = plan.sampleRate
                audioChannelCount = channels
                startAudioRecordingLoop()
                PLog.i(TAG, "Live Photo audio initialized: ${plan.label}, channels=$channels")
                return
            } catch (failure: Exception) {
                PLog.w(TAG, "Audio initialization failed for ${plan.label}", failure)
                try {
                    recorder?.stop()
                } catch (_: Exception) {
                }
                recorder?.release()
                try {
                    encoder?.stop()
                } catch (_: Exception) {
                }
                encoder?.release()
            }
        }
        PLog.w(TAG, "No supported AudioRecord/AAC configuration; recording video without audio")
    }

    private data class AudioPlan(
        val source: Int,
        val sampleRate: Int,
        val channelMask: Int,
    ) {
        val label: String
            get() = "${if (source == MediaRecorder.AudioSource.CAMCORDER) "CAMCORDER" else "MIC"}@$sampleRate"
    }

    private fun startAudioRecordingLoop() {
        audioRecordJob = scope.launch(audioDispatcher) {
            val buffer = ByteArray(2048)
            var audioFramesRead = 0L
            val firstPtsUs = SystemClock.elapsedRealtimeNanos() / 1000L
            while (isActive && isRunning) {
                try {
                    val record = audioRecord ?: break
                    val encoder = audioEncoder ?: break
                    val len = record.read(buffer, 0, buffer.size)
                    if (len > 0 && isRunning) {
                        val inputBufferIndex = try {
                            encoder.dequeueInputBuffer(10_000L)
                        } catch (e: IllegalStateException) {
                            break
                        }
                        if (!isActive || !isRunning) break
                        if (inputBufferIndex >= 0) {
                            val inputBuffer = encoder.getInputBuffer(inputBufferIndex)
                            inputBuffer?.clear()
                            if (inputBuffer == null || inputBuffer.remaining() < len) {
                                PLog.w(
                                    TAG,
                                    "Audio input buffer too small: len=$len, remaining=${inputBuffer?.remaining() ?: -1}"
                                )
                                try {
                                    encoder.queueInputBuffer(
                                        inputBufferIndex,
                                        0,
                                        0,
                                        android.os.SystemClock.elapsedRealtimeNanos() / 1000,
                                        0
                                    )
                                } catch (e: IllegalStateException) {
                                    break
                                }
                                continue
                            }
                            inputBuffer.put(buffer, 0, len)
                            val bytesPerFrame = audioChannelCount * 2
                            val frameCount = len / bytesPerFrame
                            val ptsUs = firstPtsUs + audioFramesRead * 1_000_000L / audioSampleRate
                            audioFramesRead += frameCount
                            try {
                                encoder.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    len,
                                    ptsUs,
                                    0
                                )
                            } catch (e: IllegalStateException) {
                                break
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e !is IllegalStateException) {
                        PLog.e(TAG, "Error in audio recording loop", e)
                    }
                    break
                }
            }
        }
    }

    internal fun mark(): Capture? = synchronized(samplesLock) {
        if (!isRunning) return@synchronized null
        if (videoEncoder == null || videoFormat == null || circularVideoRecorder.snapshot().isEmpty()) {
            return@synchronized null
        }
        val triggerUs = maxOf(
            lastFrameTimestampUs,
            SystemClock.elapsedRealtimeNanos() / 1_000L,
        )
        requestSyncFrameNow()
        reserveCapture(
            triggerUs = triggerUs,
            requiresPreShutterKeyframe = true,
        )
    }

    internal fun snapshot(): Capture? = synchronized(samplesLock) {
        if (!isRunning) return@synchronized null
        val triggerUs = lastFrameTimestampUs.takeIf { it > 0L } ?: return@synchronized null
        reserveCapture(triggerUs, requiresPreShutterKeyframe = false)
    }

    /** A cached still must already have a decodable pre-roll in the rolling buffer. */
    internal fun snapshotAt(imageTimestampUs: Long): Capture? = synchronized(samplesLock) {
        if (!isRunning || imageTimestampUs <= 0L) return@synchronized null
        val startIndex = findClipStart(
            circularVideoRecorder.snapshot(), imageTimestampUs, imageTimestampUs,
            imageTimestampUs - preRollDurationMs * 1_000L - 1_000_000L,
            requiresPreShutterKeyframe = true,
        )
        if (startIndex < 0) return@synchronized null
        reserveCapture(imageTimestampUs, requiresPreShutterKeyframe = true)
    }

    private fun reserveCapture(
        triggerUs: Long,
        requiresPreShutterKeyframe: Boolean,
    ): Capture {
        val preRollUs = preRollDurationMs * 1_000L
        val postRollUs = postRollDurationMs * 1_000L
        val retainFromUs = triggerUs - preRollUs - 1_000_000L
        // A regular still may arrive after this preview frame. Retain candidates here
        // and select the final keyframe against the still timestamp during export.
        circularVideoRecorder.retainFrom(retainFromUs)
        circularAudioRecorder.retainFrom(retainFromUs)
        return Capture(
            retainedFromUs = retainFromUs,
            encodedThroughUs = encodedThroughUs,
            requiresPreShutterKeyframe = requiresPreShutterKeyframe,
            triggerUs = triggerUs,
            preRollUs = preRollUs,
            postRollUs = postRollUs,
        ).also { pendingCaptures.add(it) }
    }

    private fun requestSyncFrameNow() {
        try {
            videoEncoder?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (failure: IllegalStateException) {
            PLog.w(TAG, "Unable to request Live Photo trigger keyframe: ${failure.message}")
        }
    }

    private fun releaseCaptureRetention(capture: Capture) {
        if (capture.encodedThroughUs !== encodedThroughUs) return
        circularVideoRecorder.releaseRetention(capture.retainedFromUs)
        circularAudioRecorder.releaseRetention(capture.retainedFromUs)
    }

    internal fun cancelCapture(capture: Capture) = synchronized(samplesLock) {
        if (pendingCaptures.remove(capture)) releaseCaptureRetention(capture)
    }

    private fun findClipStart(
        samples: List<CircularSampleRecorder.Sample>,
        centerUs: Long,
        endUs: Long,
        earliestStartUs: Long,
        requiresPreShutterKeyframe: Boolean,
    ): Int {
        val desiredStartUs = centerUs - preRollDurationMs * 1_000L
        val prerollStart = samples.indexOfLast {
            it.info.presentationTimeUs in earliestStartUs..desiredStartUs &&
                (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        }
        if (prerollStart >= 0) return prerollStart
        if (requiresPreShutterKeyframe) return -1

        // Allow a shorter pre-roll when the encoder has no keyframe near the
        // desired start. A fresh still can also precede the first decodable frame.
        val latestStartUs = if (requiresPreShutterKeyframe) centerUs else endUs
        return samples.indexOfFirst {
            it.info.presentationTimeUs in maxOf(earliestStartUs, desiredStartUs)..latestStartUs &&
                (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        }
    }

    internal fun recordVideo(
        capture: Capture,
        centerUs: Long,
        onCaptured: (File, Long) -> Unit,
    ) {
        if (!synchronized(samplesLock) { pendingCaptures.remove(capture) }) {
            onCaptured(File("error"), 0L)
            return
        }
        val endUs = capture.triggerUs + capture.postRollUs
        scope.launch {
            var outputFile: File? = null
            val result = try {
                val clip = try {
                    withTimeout(capture.postRollUs / 1_000L + ENCODER_DRAIN_TIMEOUT_MS) {
                        capture.encodedThroughUs.first { it == null || it >= endUs }
                    }
                    synchronized(samplesLock) {
                        snapshotClip(capture, capture.triggerUs, centerUs, endUs)
                    }
                } finally {
                    synchronized(samplesLock) { releaseCaptureRetention(capture) }
                }
                val videoFile = File(context.cacheDir, "livephoto_${java.util.UUID.randomUUID()}.mp4")
                outputFile = videoFile
                var clipVerified = false
                try {
                    muxVideo(videoFile, clip)
                    clipVerified = verifyClip(videoFile)
                } catch (failure: Exception) {
                    PLog.w(TAG, "Live Photo mux with audio failed; retrying without audio", failure)
                }
                if (!clipVerified) {
                    videoFile.delete()
                    muxVideo(videoFile, clip, includeAudio = false)
                    check(verifyClip(videoFile)) { "Muxed Live Photo clip failed verification" }
                }
                val coverTimestampUs = (centerUs - clip.videoSamples.first().info.presentationTimeUs)
                    .coerceAtLeast(0L)
                videoFile to coverTimestampUs
            } catch (e: Exception) {
                outputFile?.delete()
                PLog.e(
                    TAG,
                    "Failed to export Live Photo: center=$centerUs, end=$endUs, " +
                        "preview=$lastFrameTimestampUs, encoded=${capture.encodedThroughUs.value}, " +
                        "retainedFrom=${capture.retainedFromUs}",
                    e,
                )
                File("error") to 0L
            }
            onCaptured(result.first, result.second)
        }
    }

    private data class Clip(
        val videoSamples: List<CircularSampleRecorder.Sample>,
        val audioSamples: List<CircularSampleRecorder.Sample>,
        val videoFormat: MediaFormat,
        val audioFormat: MediaFormat?,
        val endUs: Long,
    )

    private fun snapshotClip(
        capture: Capture,
        triggerUs: Long,
        stillTimestampUs: Long,
        endUs: Long,
    ): Clip {
        check(capture.encodedThroughUs === encodedThroughUs) { "Live Photo encoder changed during capture" }
        val samples = circularVideoRecorder.snapshot()
        val format = checkNotNull(videoFormat) { "No Live Photo video format" }
        val lastEncodedUs = samples.lastOrNull()?.info?.presentationTimeUs
        check(lastEncodedUs != null && lastEncodedUs >= endUs) { "Live Photo post-roll is incomplete" }

        val earliestStartUs = maxOf(capture.retainedFromUs, triggerUs - capture.preRollUs)
        val startIndex = findClipStart(
            samples, triggerUs, endUs, earliestStartUs, capture.requiresPreShutterKeyframe,
        )
        // The first encoded sample at or after endUs confirms the end has arrived.
        // It may be far away if a still capture interrupted the preview.
        val endIndex = samples.indexOfLast { it.info.presentationTimeUs < endUs }
        check(startIndex >= 0 && endIndex > startIndex) {
            "No decodable Live Photo clip in [$earliestStartUs, $endUs]"
        }

        val videoSamples = samples.subList(startIndex, endIndex + 1)
        val firstUs = videoSamples.first().info.presentationTimeUs
        val lastUs = videoSamples.last().info.presentationTimeUs
        check(lastUs >= stillTimestampUs) { "Live Photo has no video at or after the still timestamp" }
        val audioSamples = circularAudioRecorder.snapshot().filter {
            it.info.presentationTimeUs in firstUs..lastUs
        }
        PLog.d(TAG, "Live Photo clip: center=$centerUs, selected=[$firstUs, $lastUs], end=$endUs")
        return Clip(videoSamples, audioSamples, format, audioFormat, endUs)
    }

    private fun startDraining(progress: MutableStateFlow<Long?>) {
        videoDrainJob = scope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            while (isActive && isRunning) {
                try {
                    val encoderRef = videoEncoder ?: break
                    val outputBufferIndex = try {
                        encoderRef.dequeueOutputBuffer(bufferInfo, 10_000L)
                    } catch (e: IllegalStateException) {
                        // 编码器可能在 dequeue 时被 stop 了
                        PLog.d(TAG, "Video encoder dequeue cancelled (encoder stopped)")
                        break
                    }
                    if (!isActive || !isRunning) break

                    if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(samplesLock) {
                            if (isRunning && progress === encodedThroughUs) videoFormat = encoderRef.outputFormat
                        }
                        PLog.d(TAG, "Video encoder format changed: $videoFormat")
                    } else if (outputBufferIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        //PLog.v(TAG, "Video encoder dequeue timeout")
                    } else if (outputBufferIndex >= 0) {
                        val outputBuffer = encoderRef.getOutputBuffer(outputBufferIndex)
                        if (outputBuffer != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            synchronized(samplesLock) {
                                if (isRunning && progress === encodedThroughUs) {
                                    circularVideoRecorder.addSample(outputBuffer, bufferInfo)
                                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                                        lastEncodedKeyframeUs = bufferInfo.presentationTimeUs
                                    }
                                    progress.value = bufferInfo.presentationTimeUs
                                }
                            }
                        }
                        encoderRef.releaseOutputBuffer(outputBufferIndex, false)
                    }
                } catch (e: Exception) {
                    PLog.e(TAG, "Error draining video encoder", e)
                    break
                }
            }
        }

        audioDrainJob = scope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            while (isActive && isRunning) {
                try {
                    val encoderRef = audioEncoder ?: break
                    val outputBufferIndex = try {
                        encoderRef.dequeueOutputBuffer(bufferInfo, 10_000L)
                    } catch (e: IllegalStateException) {
                        PLog.d(TAG, "Audio encoder dequeue cancelled (encoder stopped)")
                        break
                    }
                    if (!isActive || !isRunning) break

                    if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(samplesLock) {
                            if (isRunning && progress === encodedThroughUs) audioFormat = encoderRef.outputFormat
                        }
                        PLog.d(TAG, "Audio encoder format changed: $audioFormat")
                    } else if (outputBufferIndex >= 0) {
                        val outputBuffer = encoderRef.getOutputBuffer(outputBufferIndex)
                        if (outputBuffer != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            synchronized(samplesLock) {
                                if (isRunning && progress === encodedThroughUs) {
                                    circularAudioRecorder.addSample(outputBuffer, bufferInfo)
                                }
                            }
                        }
                        encoderRef.releaseOutputBuffer(outputBufferIndex, false)
                    }
                } catch (e: IllegalStateException) {
                    PLog.w(TAG, "Error draining audio encoder", e)
                    break
                } catch (e: Exception) {
                    PLog.e(TAG, "Error draining audio encoder", e)
                    break
                }
            }
        }
    }

    private fun muxVideo(outputFile: File, clip: Clip, includeAudio: Boolean = true) {
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            muxer.setOrientationHint(0)
            val videoTrackIndex = muxer.addTrack(clip.videoFormat)
            val audioTrackIndex = if (includeAudio) {
                clip.audioFormat?.takeIf { clip.audioSamples.isNotEmpty() }?.let(muxer::addTrack)
            } else {
                null
            }
            muxer.start()
            val baseTimeUs = clip.videoSamples.first().info.presentationTimeUs
            val audioPtsOffsetUs = if (audioTrackIndex != null) resolveAudioPtsOffsetUs(clip) else 0L
            fun writeSamples(
                trackIndex: Int,
                samples: List<CircularSampleRecorder.Sample>,
                ptsOffsetUs: Long = 0L,
            ) {
                val info = MediaCodec.BufferInfo()
                samples.forEach { sample ->
                    info.set(
                        0,
                        sample.info.size,
                        (sample.info.presentationTimeUs - ptsOffsetUs - baseTimeUs).coerceAtLeast(0L),
                        sample.info.flags,
                    )
                    muxer.writeSampleData(trackIndex, ByteBuffer.wrap(sample.data), info)
                }
            }
            writeSamples(videoTrackIndex, clip.videoSamples)
            if (audioTrackIndex != null) {
                writeSamples(audioTrackIndex, clip.audioSamples, audioPtsOffsetUs)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
        PLog.d(
            TAG,
            "Muxed ${clip.videoSamples.size} video and " +
                "${if (includeAudio) clip.audioSamples.size else 0} audio samples to ${outputFile.name}",
        )
    }

    private fun resolveAudioPtsOffsetUs(clip: Clip): Long {
        if (clip.audioSamples.isEmpty() || clip.videoSamples.isEmpty()) return 0L
        val firstVideo = clip.videoSamples.take(20)
        val firstAudio = clip.audioSamples.take(20)
        val minFilteredOffsetUs = firstAudio.minOf { audio ->
            val nearestVideo = firstVideo.minBy { video ->
                abs(video.info.presentationTimeUs - audio.info.presentationTimeUs)
            }
            audio.info.presentationTimeUs - nearestVideo.info.presentationTimeUs
        }
        val finalVideoPts = clip.videoSamples.last().info.presentationTimeUs
        val finalAudioPts = clip.audioSamples.last().info.presentationTimeUs
        val estimatedDriftUs = (finalAudioPts - finalVideoPts) - minFilteredOffsetUs
        val resolvedOffsetUs = if (abs(estimatedDriftUs) > 400_000L) {
            PLog.w(TAG, "Live Photo audio drift ${estimatedDriftUs}us; re-anchoring to first samples")
            clip.audioSamples.first().info.presentationTimeUs - clip.videoSamples.first().info.presentationTimeUs
        } else {
            minFilteredOffsetUs
        }
        PLog.d(TAG, "Live Photo A/V PTS offset=${resolvedOffsetUs}us")
        return resolvedOffsetUs
    }

    private fun verifyClip(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            var hasAudioTrack = false
            for (index in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) videoTrack = index
                if (mime.startsWith("audio/")) hasAudioTrack = true
            }
            if (videoTrack < 0) return false
            extractor.selectTrack(videoTrack)
            val sampleSize = extractor.readSampleData(ByteBuffer.allocate(1 shl 20), 0)
            val durationUs = extractor.getTrackFormat(videoTrack)
                .getLong(MediaFormat.KEY_DURATION)
            sampleSize > 0 && durationUs > 0L && (!hasAudioTrack || extractor.trackCount >= 2)
        } catch (failure: Exception) {
            PLog.w(TAG, "Live Photo clip verification failed: ${file.name}", failure)
            false
        } finally {
            extractor.release()
        }
    }

    private suspend fun releaseHardwareLocked() {
        val jobs = listOfNotNull(videoDrainJob, audioDrainJob, audioRecordJob)
        videoDrainJob = null
        audioDrainJob = null
        audioRecordJob = null

        audioRecord?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
        }
        jobs.forEach { it.cancel() }
        jobs.joinAll()

        internalReleaseLocked()
    }

    private fun internalReleaseLocked() {
        videoEncoder?.let {
            try {
                it.stop()
                it.release()
            } catch (e: Exception) {
                PLog.w(TAG, "Error releasing video encoder: ${e.message}")
            }
        }
        videoEncoder = null
        inputSurface = null

        audioEncoder?.let {
            try {
                it.stop()
                it.release()
            } catch (e: Exception) {
                PLog.w(TAG, "Error releasing audio encoder: ${e.message}")
            }
        }
        audioEncoder = null

        audioRecord?.let {
            try {
                it.stop()
                it.release()
            } catch (e: Exception) {
                PLog.w(TAG, "Error releasing audio record: ${e.message}")
            }
        }
        audioRecord = null

        lutRenderer?.release()
        lutRenderer = null

        lastSharedContext = EGL14.EGL_NO_CONTEXT
        PLog.d(TAG, "Live Photo hardware resources released")
    }

    // 简单透出状态
    fun isRecording(): Boolean = isRunning
}
