package com.hinnka.mycamera.livephoto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.opengl.*
import android.os.Bundle
import android.view.Surface
import androidx.core.app.ActivityCompat
import com.hinnka.mycamera.lut.LutConfig
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
    private val bufferDurationMs: Long = 1500L,
    private val postCaptureDurationMs: Long = 1500L,
    private val frameRateHz: Int = 30
) {
    companion object {
        private const val TAG = "LivePhotoRecorder"
        private const val MIME_TYPE_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val VIDEO_BITRATE_HD = 6_000_000
        private const val VIDEO_BITRATE_SD = 4_500_000
        private const val I_FRAME_INTERVAL = 1
        private const val CAPTURE_START_TIMEOUT_MS = 2_000L
        private const val ENCODER_INIT_RETRY_BACKOFF_MS = 100L
        private const val PERIODIC_SYNC_INTERVAL_US = 500_000L

        /** Batas durasi klip Live Photo (pre-roll + post-roll). */
        private const val DEFAULT_CAPTURE_DURATION_MS = 3_000L
        private const val MIN_CAPTURE_DURATION_MS = 500L
        private const val MAX_CAPTURE_DURATION_MS = 5_000L
        private const val MAX_PRE_ROLL_MS = 2_800L

        /** Batas ukuran encoder Live Photo (spesifikasi: 1440x1080, minimum tinggi 480). */
        private const val MAX_ENCODER_LONG_SIDE = 1440
        private const val MAX_ENCODER_SHORT_SIDE = 1080
        private const val MIN_ENCODER_SHORT_SIDE = 480
        private const val MAX_ENCODER_CANDIDATES = 6
        private const val ENCODER_ASPECT_TOLERANCE = 0.04f

        /** Margin untuk memastikan ada keyframe sebelum jendela pre-roll. */
        private const val KEYFRAME_MARGIN_MS = 1_400L

        private const val MIME_TYPE_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val AUDIO_SAMPLE_RATE = 48000
        private const val AUDIO_BITRATE = 96000

        /** Robust audio-clock estimate: median of a short window, not two frames. */
        private const val AUDIO_CLOCK_WINDOW = 9
        private const val AUDIO_CLOCK_MIN_SAMPLES = 3
        private const val AUDIO_CLOCK_MAX_SPREAD_US = 20_000L
        private const val AUDIO_CLOCK_MAX_WINDOW_FRAMES = 120
        private const val AUDIO_CLOCK_VERIFY_INTERVAL_FRAMES = 300
    }

    private data class AudioInputConfig(
        val source: Int,
        val sampleRate: Int,
        val channelMask: Int,
        val channelCount: Int,
    )

    // 核心组件：缓冲只保存 pre-roll + keyframe 裕量；post-roll 在触发后实时编码。
    private val bufferCapacity = MAX_PRE_ROLL_MS + KEYFRAME_MARGIN_MS
    private val circularVideoRecorder = CircularSampleRecorder(bufferCapacity)
    private val circularAudioRecorder = CircularSampleRecorder(bufferCapacity)

    @Volatile
    private var preRollDurationMs: Long = bufferDurationMs

    @Volatile
    private var postRollDurationMs: Long = postCaptureDurationMs

    /** Pacer: interval minimum antar frame yang dikirim ke encoder Live Photo. */
    @Volatile
    private var targetFrameIntervalUs: Long = 1_000_000L / 30L

    private var lastPeriodicSyncUs = Long.MIN_VALUE
    private var lastPeriodicSyncEncoder: MediaCodec? = null
    // Keep keyframe selection and retention atomic against eviction on the encoder thread.
    private val videoSamplesLock = Any()

    @Volatile
    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null

    @Volatile
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var videoFormat: MediaFormat? = null

    @Volatile
    private var audioFormat: MediaFormat? = null

    // 渲染组件 (负责将纹理绘制到编码器 Surface)
    @Volatile
    private var lutRenderer: HardwareLutVideoRenderer? = null

    // 状态控制
    @Volatile
    private var isRunning = false
    /** Number of snapshots whose clip has not been exported/cancelled yet. */
    private val activeCaptureCount = AtomicInteger(0)
    private val hasActiveCapture: Boolean get() = activeCaptureCount.get() > 0
    @Volatile
    private var snapshotTimestampUs: Long = 0

    private class PendingCaptureStart(val minimumTimestampUs: Long) {
        val ready = CompletableDeferred<Long>()
        var syncFrameRequested = false // Only accessed on renderDispatcher.
    }

    private val pendingCaptureStart = AtomicReference<PendingCaptureStart?>(null)
    private val latestEncodedVideoTimestampUs = MutableStateFlow(Long.MIN_VALUE)
    @Volatile
    private var preCaptureBufferingEnabled = true
    @Volatile
    private var captureMinimumTimestampUs: Long? = null
    @Volatile
    private var acceptingTorchFrames = false

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    // Audio Live Photo berjalan di thread sendiri dengan prioritas −19 agar rekaman tidak putus.
    private val audioDispatcher = Executors.newFixedThreadPool(2) { runnable ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            runnable.run()
        }, "LivePhotoAudio")
    }.asCoroutineDispatcher()
    private var videoDrainJob: Job? = null
    private var audioDrainJob: Job? = null
    private var audioRecordJob: Job? = null
    private val renderDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val hardwareMutex = Mutex()

    @Volatile
    private var lastFrameTimestampUs: Long = 0
    // SmoothCam encoderPts(): forced monotonic encoder input (last pts + 1 ms guard).
    @Volatile
    private var lastEncoderPtsUs: Long = Long.MIN_VALUE
    // Invalidates render jobs queued by a previous recording session.
    @Volatile
    private var recordingSessionId: Long = 0L
    private var livePhotoAcceptedWindowStartMs: Long = 0L
    private var livePhotoAcceptedFrames: Int = 0
    private var lastSharedContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    @Volatile
    private var pendingRelease = false

    /** Exports still reading the sample buffers; a deferred release waits for them. */
    private val activeExportCount = AtomicInteger(0)
    private val shutdownStarted = AtomicBoolean(false)
    private var nextEncoderInitAttemptMs = 0L // Only accessed on renderDispatcher under hardwareMutex.

    /**
     * 更新实时编码器的配置（如 LUT 或色彩配方）
     */
    fun updateConfig(lutConfig: LutConfig?, params: ColorRecipeParams?) {
        lutRenderer?.updateConfig(lutConfig, params)
    }

    /**
     * 开始录制 (当实况照片模式开启时调用)
     */
    fun startRecording() = synchronized(videoSamplesLock) {
        if (isRunning || shutdownStarted.get()) return@synchronized
        circularVideoRecorder.startRecording()
        circularAudioRecorder.startRecording()
        latestEncodedVideoTimestampUs.value = Long.MIN_VALUE
        lastFrameTimestampUs = 0
        lastEncoderPtsUs = Long.MIN_VALUE
        captureMinimumTimestampUs = null
        acceptingTorchFrames = false
        // A previous session may have deferred its release; the buffers are being
        // restarted, so that deferral must not free the new session's encoder.
        activeCaptureCount.set(0)
        pendingRelease = false
        recordingSessionId++
        lastPeriodicSyncUs = Long.MIN_VALUE
        lastPeriodicSyncEncoder = null
        // Reset the audio<->sensor clock calibration: each recording session
        // re-anchors the offset (sensor clock domain vs elapsedRealtime).
        audioClockOffsetUs = 0L
        audioClockCalibrated = false
        audioClockSampleCount = 0
        audioClockWindowFrames = 0
        audioClockFramesSinceVerify = 0
        // Publish the running state only after every field is reset: preview
        // frames must not observe a half-reset session (calibration lives off
        // the sample buffer lock and would race the reset above).
        isRunning = true
        PLog.d(TAG, "Live Photo recording prepared")
    }

    /**
     * 停止录制 (当实况照片模式关闭或相机关闭时调用)
     */
    fun stopRecording() = synchronized(videoSamplesLock) {
        isRunning = false
        pendingCaptureStart.getAndSet(null)?.let {
            it.ready.cancel()
        }
        circularVideoRecorder.stopRecording()
        circularAudioRecorder.stopRecording()
        if (hasActiveCapture || activeExportCount.get() > 0) {
            PLog.d(TAG, "Stop requested while capture/export in progress, delaying encoder release")
            pendingRelease = true
        } else {
            release()
        }
        PLog.d(TAG, "Live Photo recording stopped")
    }

    /**
     * Releases the encoder/mic once every consumer is done. A stop request that
     * arrived while a capture or an export was still running leaves
     * [pendingRelease] set; this is the single place that honours it.
     */
    private fun maybeReleaseDeferred() {
        val shouldRelease = synchronized(videoSamplesLock) {
            if (pendingRelease && !hasActiveCapture && activeExportCount.get() == 0) {
                pendingRelease = false
                true
            } else {
                false
            }
        }
        if (shouldRelease) {
            PLog.d(TAG, "Executing delayed encoder release")
            release()
        }
    }

    private fun beginCapture() {
        activeCaptureCount.incrementAndGet()
    }

    /** Ends one snapshot; the shared retention window is cleared with the last one. */
    private fun endCapture() {
        val remaining = activeCaptureCount.updateAndGet { if (it > 0) it - 1 else 0 }
        if (remaining == 0) {
            captureMinimumTimestampUs = null
        }
    }

    // ---- audio <-> sensor clock-domain calibration ----
    // Audio encoder PTS live in the elapsedRealtimeNanos() domain while the
    // video encoder PTS are camera sensor timestamps. On affected devices the
    // two domains differ by a large (~64.5 s) constant offset, which made EVERY
    // Live Photo come out with zero audio samples ("Audio samples exist but
    // none match video range"). We calibrate the constant offset from preview
    // frames (sensor ts vs elapsedRealtime taken at the same frame) and apply
    // it to audio PTS at mux time. A median window rejects frames whose
    // pipeline latency spiked instead of trusting a single pair.
    @Volatile
    private var audioClockOffsetUs: Long = 0L
    @Volatile
    private var audioClockCalibrated: Boolean = false
    private val audioClockSamples = LongArray(AUDIO_CLOCK_WINDOW)
    private var audioClockSampleCount = 0
    private var audioClockWindowFrames = 0
    private var audioClockFramesSinceVerify = 0

    /** Called per accepted preview frame (GL thread): anchor/verify the clock-domain offset. */
    private fun maybeCalibrateAudioClock(sensorTimestampUs: Long) {
        if (audioClockCalibrated) {
            // Drift check only when no clip is being exported; the mapping is
            // constant for the whole mux, so a mid-export change is pointless.
            if (hasActiveCapture) return
            if (++audioClockFramesSinceVerify < AUDIO_CLOCK_VERIFY_INTERVAL_FRAMES) return
            audioClockFramesSinceVerify = 0
            audioClockCalibrated = false
            audioClockSampleCount = 0
            audioClockWindowFrames = 0
        }
        val nowElapsedUs = android.os.SystemClock.elapsedRealtimeNanos() / 1000
        val candidate = sensorTimestampUs - nowElapsedUs
        if (audioClockSampleCount < AUDIO_CLOCK_WINDOW) {
            audioClockSamples[audioClockSampleCount++] = candidate
        } else {
            System.arraycopy(audioClockSamples, 1, audioClockSamples, 0, AUDIO_CLOCK_WINDOW - 1)
            audioClockSamples[AUDIO_CLOCK_WINDOW - 1] = candidate
        }
        audioClockWindowFrames++
        if (audioClockSampleCount < AUDIO_CLOCK_MIN_SAMPLES) return

        var min = Long.MAX_VALUE
        var max = Long.MIN_VALUE
        for (i in 0 until audioClockSampleCount) {
            val v = audioClockSamples[i]
            if (v < min) min = v
            if (v > max) max = v
        }
        val stable = max - min <= AUDIO_CLOCK_MAX_SPREAD_US
        if (!stable && audioClockWindowFrames < AUDIO_CLOCK_MAX_WINDOW_FRAMES) return

        // Insertion sort the (small) window; median is robust against a single
        // outlier from a preview frame with an unusually long pipeline delay.
        for (i in 1 until audioClockSampleCount) {
            val v = audioClockSamples[i]
            var j = i - 1
            while (j >= 0 && audioClockSamples[j] > v) {
                audioClockSamples[j + 1] = audioClockSamples[j]
                j--
            }
            audioClockSamples[j + 1] = v
        }
        val median = audioClockSamples[audioClockSampleCount / 2]
        val previous = audioClockOffsetUs
        audioClockOffsetUs = median
        audioClockCalibrated = true
        val framesUsed = audioClockWindowFrames
        audioClockSampleCount = 0
        audioClockWindowFrames = 0
        if (previous == 0L || kotlin.math.abs(median - previous) > 2_000L) {
            PLog.i(
                TAG,
                "Live Photo audio clock calibrated: offset=${median}us " +
                    "(${if (stable) "stable" else "forced"} window, frames=$framesUsed, " +
                    "previous=$previous)",
            )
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

        if (!isRunning ||
            (!preCaptureBufferingEnabled && !acceptingTorchFrames) ||
            timestampUs < (captureMinimumTimestampUs ?: Long.MIN_VALUE) ||
            (lastFrameTimestampUs > 0L && timestampUs <= lastFrameTimestampUs) ||
            (lastFrameTimestampUs > 0L &&
                timestampUs - lastFrameTimestampUs < targetFrameIntervalUs * 3 / 4)
        ) {
            if (isRunning) {
                // Diagnostik: frame masuk ditolak (duplikat / di luar jendela
                // capture) — tampil sebagai dropped di layar diagnostik.
                com.hinnka.mycamera.lut.PerformanceDiagnostics.livePhotoDroppedFrames += 1
            }
            releasePendingFrame()
            return
        }

        lastFrameTimestampUs = timestampUs
        // Cheap (primitive-only) clock-domain calibration on the GL thread. Only
        // for accepted frames of a running session so it cannot race the reset
        // performed by startRecording().
        maybeCalibrateAudioClock(timestampUs)
        // Diagnostik: fps frame yang diterima encoder Live Photo (jendela 1s).
        run {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (livePhotoAcceptedWindowStartMs == 0L) {
                livePhotoAcceptedWindowStartMs = nowMs
                livePhotoAcceptedFrames = 0
            }
            livePhotoAcceptedFrames++
            val elapsedMs = nowMs - livePhotoAcceptedWindowStartMs
            if (elapsedMs >= 1000L) {
                com.hinnka.mycamera.lut.PerformanceDiagnostics.livePhotoEncoderFps =
                    livePhotoAcceptedFrames * 1000f / elapsedMs.toFloat()
                livePhotoAcceptedWindowStartMs = nowMs
                livePhotoAcceptedFrames = 0
            }
        }

        val matrix = transformMatrix.clone()
        val sessionId = recordingSessionId
        val job = scope.launch(renderDispatcher) {
            try {
                hardwareMutex.withLock {
                    if (sessionId != recordingSessionId) return@withLock
                    if (!isRunning) return@withLock
                    if (!preCaptureBufferingEnabled && !acceptingTorchFrames) return@withLock
                    if (timestampUs < (captureMinimumTimestampUs ?: Long.MIN_VALUE)) return@withLock

                    // 如果上下文发生了变化（比如 App 重入）或者分辨率发生了变化（旋转），必须释放旧编码器并重新创建
                    if (videoEncoder != null && (
                                (lastSharedContext != EGL14.EGL_NO_CONTEXT && lastSharedContext != sharedContext) ||
                                        (lastWidth != width || lastHeight != height)
                                )
                    ) {
                        PLog.w(TAG, "Shared EGL Context or dimensions changed, forcing encoder re-init.")
                        releaseHardwareLocked()
                    }

                    if (!isRunning) return@withLock

                    // 延迟初始化编码器
                    if (videoEncoder == null && sharedContext != EGL14.EGL_NO_CONTEXT &&
                        android.os.SystemClock.elapsedRealtime() >= nextEncoderInitAttemptMs
                    ) {
                        try {
                            initEncoder(width, height, lutConfig, params, sharedContext, sharedDisplay)
                            lastSharedContext = sharedContext
                            lastWidth = width
                            lastHeight = height
                            pendingRelease = false
                        } catch (e: Exception) {
                            // Sebelumnya hanya di-log: encoder/AudioRecord yang sudah terlanjur dibuat
                            // bocor (mic tetap aktif) dan frame berikutnya jalan tanpa renderer.
                            // NOTE: exception di sini hanya berasal dari tahap video codec
                            // (initAudio menangkap exception-nya sendiri; HardwareLutVideoRenderer.initialize
                            // fail-soft tanpa melempar), jadi teardown di bawah tidak mengorbankan
                            // pipeline video yang sudah berjalan.
                            PLog.e(TAG, "Failed to init encoders; releasing partial resources", e)
                            // Backoff PENDEK (regresi build 22: 2 detik blind + siklus teardown/rebuild
                            // tiap 2 dtk membuat live photo patah-patah; build 21 retry frame berikutnya
                            // dan mulus). Cleanup resource bocor tetap dipertahankan.
                            nextEncoderInitAttemptMs =
                                android.os.SystemClock.elapsedRealtime() + ENCODER_INIT_RETRY_BACKOFF_MS
                            releaseHardwareLocked()
                        }
                    }

                    if (!isRunning) return@withLock

                    try {
                        pendingCaptureStart.get()?.let { pending ->
                            if (!pending.syncFrameRequested && timestampUs >= pending.minimumTimestampUs) {
                                videoEncoder?.setParameters(Bundle().apply {
                                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                })
                                pending.syncFrameRequested = true
                            }
                        }
                        // Sync periodik (~0,5 dtk) agar pemotongan klip selalu punya
                        // keyframe dekat jendela pre-roll, bukan hanya saat shutter.
                        videoEncoder?.let { encoder ->
                            if (lastPeriodicSyncEncoder !== encoder) {
                                lastPeriodicSyncEncoder = encoder
                                lastPeriodicSyncUs = timestampUs
                            } else if (timestampUs - lastPeriodicSyncUs >= PERIODIC_SYNC_INTERVAL_US) {
                                lastPeriodicSyncUs = timestampUs
                                runCatching {
                                    encoder.setParameters(Bundle().apply {
                                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                    })
                                }
                            }
                        }
                        // SmoothCam encoderPts(): surface encoders misbehave on
                        // non-monotonic input — force last pts + 1 ms. Only the
                        // value handed to the encoder is clamped; dedupe/retention
                        // logic above still uses the raw camera timestamp.
                        val encoderPtsUs = if (lastEncoderPtsUs != Long.MIN_VALUE &&
                            timestampUs <= lastEncoderPtsUs
                        ) {
                            lastEncoderPtsUs + 1_000L
                        } else {
                            timestampUs
                        }
                        lastEncoderPtsUs = encoderPtsUs
                        // Re-check right before feeding the encoder: startRecording()
                        // may have begun a new session while this job was queued.
                        if (sessionId != recordingSessionId) return@withLock
                        lutRenderer?.renderFrame(textureId, matrix, encoderPtsUs, fenceSync = fenceSync)
                    } catch (e: Exception) {
                        PLog.e(TAG, "Failed to render Live Photo frame: timestampUs=$timestampUs", e)
                        pendingCaptureStart.get()?.ready?.completeExceptionally(e)
                    }
                }
            } finally {
                releasePendingFrame()
            }
        }
        // Jika coroutine dibatalkan SEBELUM sempat berjalan (scope dibatalkan / executor menolak
        // task), blok try/finally di dalamnya tidak pernah dieksekusi -> EGLSync bocor dan slot
        // texture LutRenderer tetap `inUse` selamanya (setelah 3 kali, live photo berhenti diam-diam).
        // releasePendingFrame() idempoten (CAS), jadi aman dipanggil juga pada jalur normal.
        job.invokeOnCompletion { releasePendingFrame() }
    }

    private fun initEncoder(
        width: Int,
        height: Int,
        lutConfig: LutConfig?,
        params: ColorRecipeParams?,
        sharedContext: EGLContext,
        sharedDisplay: EGLDisplay
    ) {
        run {
            var w = width
            var h = height

            // Ensure even dimensions
            if (w % 2 != 0) w--
            if (h % 2 != 0) h--

            // User prefs for the Live Photo motion clip (fps + resolution).
            // Resolution mode only ever downscales (never upscales) the incoming
            // preview-sized frame; FOLLOW_VIDEO keeps the existing behaviour.
            val prefs = try {
                com.hinnka.mycamera.data.ContentRepository.getInstance(context)
                    .userPreferencesRepository.current
            } catch (e: Exception) {
                null
            }
            val encoderFps = prefs?.livePhotoFps ?: frameRateHz
            // Pacer 33,3 ms untuk permukaan Live Photo; bila pengguna memilih fps
            // lebih tinggi, interval mengikuti fps tersebut (tidak pernah lebih lambat).
            targetFrameIntervalUs = minOf(
                1_000_000L / 30L,
                1_000_000L / encoderFps.coerceIn(1, 120),
            )
            val captureDurationMs = (prefs?.livePhotoDurationMs?.toLong()
                ?: DEFAULT_CAPTURE_DURATION_MS)
                .coerceIn(MIN_CAPTURE_DURATION_MS, MAX_CAPTURE_DURATION_MS)
            val preRoll = (captureDurationMs / 2L).coerceIn(250L, MAX_PRE_ROLL_MS)
            preRollDurationMs = preRoll
            postRollDurationMs = (captureDurationMs - preRoll).coerceAtLeast(250L)
            when (prefs?.livePhotoResolution) {
                com.hinnka.mycamera.data.LivePhotoResolutionMode.HD_720P -> {
                    val short = minOf(w, h)
                    if (short > 720) {
                        val scale = 720f / short
                        w = ((w * scale).toInt() / 2) * 2
                        h = ((h * scale).toInt() / 2) * 2
                    }
                }
                com.hinnka.mycamera.data.LivePhotoResolutionMode.FHD_1080P -> {
                    val short = minOf(w, h)
                    if (short > 1080) {
                        val scale = 1080f / short
                        w = ((w * scale).toInt() / 2) * 2
                        h = ((h * scale).toInt() / 2) * 2
                    }
                }
                else -> { /* FOLLOW_VIDEO */ }
            }
            // Batas spesifikasi: sisi panjang maksimum 1440, sisi pendek maksimum 1080.
            val longSide = maxOf(w, h)
            val shortSide = minOf(w, h)
            var specScale = 1f
            if (longSide > MAX_ENCODER_LONG_SIDE) {
                specScale = minOf(specScale, MAX_ENCODER_LONG_SIDE.toFloat() / longSide)
            }
            if (shortSide > MAX_ENCODER_SHORT_SIDE) {
                specScale = minOf(specScale, MAX_ENCODER_SHORT_SIDE.toFloat() / shortSide)
            }
            if (specScale < 1f) {
                w = ((w * specScale).toInt() / 2) * 2
                h = ((h * specScale).toInt() / 2) * 2
            }
            // Verifikasi terhadap MediaCodecList (hingga enam kandidat, rasio ±0,04).
            val encoderSize = resolveEncoderSize(w, h)
            w = encoderSize.first
            h = encoderSize.second
            if (encoderFps != frameRateHz || w != width || h != height) {
                PLog.i(TAG, "Live Photo encoder prefs applied: fps=$encoderFps, output=${w}x$h (input=${width}x${height})")
            }

            // Video Encoder
            val newVideoEncoder = MediaCodec.createEncoderByType(MIME_TYPE_VIDEO)
            val codecInfo = newVideoEncoder.codecInfo
            val isCbrSupported = codecInfo.getCapabilitiesForType(MIME_TYPE_VIDEO)
                .encoderCapabilities?.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                ) == true
            val bitrateMode = if (isCbrSupported) {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            } else {
                PLog.w(TAG, "Live Photo: CBR not supported, falling back to VBR")
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            }
            val videoFormat = MediaFormat.createVideoFormat(MIME_TYPE_VIDEO, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    if (w.toLong() * h.toLong() >= 1_000_000L) VIDEO_BITRATE_HD
                    else VIDEO_BITRATE_SD,
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, encoderFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
                // SmoothCam LivePreRoll parity: low-latency surface encoding.
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            }

            // Tetapkan ke field SEBELUM configure/start: jika configure() melempar exception,
            // codec sudah tercatat dan ikut dilepas oleh releaseHardwareLocked().
            videoEncoder = newVideoEncoder
            configureVideoFormatTiers(newVideoEncoder, videoFormat, isCbrSupported)
            inputSurface = newVideoEncoder.createInputSurface()
            newVideoEncoder.start()

            // Audio Record & Encoder
            initAudio()

            val newRenderer = HardwareLutVideoRenderer(w, h, lutConfig, params)
            lutRenderer = newRenderer // dicatat dulu agar release() tetap membersihkan jika initialize() gagal
            newRenderer.initialize(inputSurface!!, sharedContext, sharedDisplay)

            startDraining()
            PLog.d(TAG, "Encoders initialized: ${w}x${h}")
        }
    }

    /**
     * Memilih ukuran encoder Live Photo: maksimal kandidat mendekati ukuran target
     * yang benar-benar didukung MediaCodecList. Rasio harus dalam ±0,04.
     */
    private fun resolveEncoderSize(width: Int, height: Int): Pair<Int, Int> {
        val targetRatio = width.toFloat() / height.toFloat()
        var candidateW = alignTo16(width)
        repeat(MAX_ENCODER_CANDIDATES) {
            if (candidateW < 16) return@repeat
            // Derive the other side from the target ratio instead of rounding
            // both sides independently: the renderer stretches a full quad, so
            // any ratio mismatch shows up as visible squeeze.
            val candidateH = roundTo16((candidateW / targetRatio).roundToInt())
            val shortSide = minOf(candidateW, candidateH)
            val ratio = candidateW.toFloat() / candidateH.toFloat()
            val ratioOk = kotlin.math.abs(ratio - targetRatio) <= ENCODER_ASPECT_TOLERANCE
            if (candidateH >= 16 && shortSide >= MIN_ENCODER_SHORT_SIDE && ratioOk &&
                isEncoderSizeSupported(candidateW, candidateH)
            ) {
                return candidateW to candidateH
            }
            candidateW = alignTo16(candidateW - 16)
        }
        PLog.w(TAG, "Live Photo: no verified encoder size, using ${width}x$height")
        return width to height
    }

    private fun isEncoderSizeSupported(width: Int, height: Int): Boolean {
        return try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(MIME_TYPE_VIDEO, true) } &&
                    runCatching {
                        info.getCapabilitiesForType(MIME_TYPE_VIDEO)
                            .videoCapabilities?.isSizeSupported(width, height) == true
                    }.getOrDefault(false)
            }
        } catch (e: Exception) {
            PLog.w(TAG, "Live Photo: MediaCodecList query failed", e)
            false
        }
    }

    private fun alignTo16(value: Int): Int = ((value / 16) * 16).coerceAtLeast(16)

    /** Nearest multiple of 16; keeps the derived side as close to the ratio as possible. */
    private fun roundTo16(value: Int): Int = (((value + 8) / 16) * 16).coerceAtLeast(16)

    /**
     * Tiga tingkat konfigurasi format, dimulai dari profil Baseline tanpa B-frame.
     * Jika tingkat sebelumnya ditolak codec, reset lalu turun ke tingkat berikutnya.
     */
    private fun configureVideoFormatTiers(
        encoder: MediaCodec,
        format: MediaFormat,
        isCbrSupported: Boolean,
    ) {
        val baselineAvailable = runCatching {
            encoder.codecInfo.getCapabilitiesForType(MIME_TYPE_VIDEO).profileLevels?.any {
                it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
            } == true
        }.getOrDefault(false)
        if (baselineAvailable) {
            format.setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
            )
            val tier1 = runCatching {
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            if (tier1.isSuccess) {
                PLog.d(TAG, "Live Photo encoder tier 1 (baseline, no B-frames)")
                return
            }
            PLog.w(TAG, "Live Photo encoder tier 1 rejected, retrying", tier1.exceptionOrNull())
            format.removeKey(MediaFormat.KEY_PROFILE)
            format.removeKey(MediaFormat.KEY_LEVEL)
            runCatching { encoder.reset() }
        }
        format.setInteger(
            MediaFormat.KEY_BITRATE_MODE,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
        )
        val tier2 = runCatching {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        if (tier2.isSuccess) {
            PLog.d(TAG, "Live Photo encoder tier 2 (no profile, VBR=$isCbrSupported)")
            return
        }
        PLog.w(TAG, "Live Photo encoder tier 2 rejected, retrying minimal format", tier2.exceptionOrNull())
        format.removeKey(MediaFormat.KEY_MAX_B_FRAMES)
        format.removeKey(MediaFormat.KEY_PRIORITY)
        format.removeKey(MediaFormat.KEY_BITRATE_MODE)
        runCatching { encoder.reset() }
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        PLog.d(TAG, "Live Photo encoder tier 3 (minimal format)")
    }

    private fun initAudio() {
        if (ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val configurations = listOf(
            AudioInputConfig(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                2,
            ),
            AudioInputConfig(
                MediaRecorder.AudioSource.CAMCORDER,
                44100,
                AudioFormat.CHANNEL_IN_STEREO,
                2,
            ),
            AudioInputConfig(
                MediaRecorder.AudioSource.CAMCORDER,
                44100,
                AudioFormat.CHANNEL_IN_MONO,
                1,
            ),
            AudioInputConfig(
                MediaRecorder.AudioSource.MIC,
                44100,
                AudioFormat.CHANNEL_IN_MONO,
                1,
            ),
        )
        for (config in configurations) {
            if (startAudioInput(config)) {
                PLog.d(
                    TAG,
                    "Audio initialized: ${config.sampleRate} Hz, " +
                        "channels=${config.channelCount}, source=${config.source}"
                )
                return
            }
        }
        PLog.e(TAG, "Failed to init audio: no supported configuration")
    }

    private fun startAudioInput(config: AudioInputConfig): Boolean {
        var record: AudioRecord? = null
        var encoder: MediaCodec? = null
        try {
            val bufferSize = AudioRecord.getMinBufferSize(
                config.sampleRate,
                config.channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (bufferSize <= 0) return false

            record = AudioRecord(
                config.source,
                config.sampleRate,
                config.channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize * 2
            )
            val newRecord = record ?: return false
            if (newRecord.state != AudioRecord.STATE_INITIALIZED) {
                PLog.w(
                    TAG,
                    "AudioRecord not initialized: ${config.sampleRate} Hz, " +
                        "channels=${config.channelCount}"
                )
                newRecord.release()
                record = null
                return false
            }
            newRecord.startRecording()

            val format = MediaFormat.createAudioFormat(
                MIME_TYPE_AUDIO,
                config.sampleRate,
                config.channelCount,
            ).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }

            encoder = MediaCodec.createEncoderByType(MIME_TYPE_AUDIO)
            val newEncoder = encoder ?: return false
            newEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            newEncoder.start()

            audioRecord = newRecord
            audioEncoder = newEncoder
            startAudioRecordingLoop()
            return true
        } catch (e: Exception) {
            PLog.w(
                TAG,
                "Audio input rejected: ${config.sampleRate} Hz, channels=${config.channelCount}",
                e
            )
            // Video tetap jalan tanpa audio, tapi mic & codec audio tidak boleh tertinggal aktif.
            runCatching { record?.stop() }
            runCatching { record?.release() }
            runCatching { encoder?.release() }
            return false
        }
    }

    private fun startAudioRecordingLoop() {
        audioRecordJob = scope.launch(audioDispatcher) {
            val buffer = ByteArray(2048)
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
                            try {
                                encoder.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    len,
                                    android.os.SystemClock.elapsedRealtimeNanos() / 1000,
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

    fun setPreCaptureBufferingEnabled(enabled: Boolean) {
        preCaptureBufferingEnabled = enabled
    }

    fun finishTorchRecording(cancelled: Boolean = false) {
        acceptingTorchFrames = false
        if (cancelled) {
            captureMinimumTimestampUs?.let(::releaseCaptureRetention)
            endCapture()
            maybeReleaseDeferred()
        }
    }

    private fun retainCaptureFrom(timestampUs: Long) {
        circularVideoRecorder.retainFrom(timestampUs)
        circularAudioRecorder.retainFrom(timestampUs)
    }

    private fun releaseCaptureRetention(timestampUs: Long) {
        circularVideoRecorder.releaseRetention(timestampUs)
        circularAudioRecorder.releaseRetention(timestampUs)
    }

    fun cancelCapture(captureStartTimestampUs: Long) {
        releaseCaptureRetention(captureStartTimestampUs)
        if (captureMinimumTimestampUs == captureStartTimestampUs) {
            endCapture()
            maybeReleaseDeferred()
        }
    }

    /** Begin a capture on a decodable frame after the camera confirms torch illumination. */
    fun startCaptureAfterTorch(minimumTimestampUs: Long, onReady: (Long?) -> Unit): Job {
        val pending = PendingCaptureStart(minimumTimestampUs)
        pendingCaptureStart.getAndSet(pending)?.let {
            it.ready.cancel()
        }
        retainCaptureFrom(minimumTimestampUs)
        captureMinimumTimestampUs = minimumTimestampUs
        beginCapture()
        acceptingTorchFrames = true
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var startTimestampUs: Long? = null
            try {
                check(isRunning) { "Live Photo recorder is not running" }
                startTimestampUs = withTimeout(CAPTURE_START_TIMEOUT_MS) { pending.ready.await() }
                if (startTimestampUs != minimumTimestampUs) {
                    retainCaptureFrom(startTimestampUs)
                    releaseCaptureRetention(minimumTimestampUs)
                }
                captureMinimumTimestampUs = startTimestampUs
                snapshotTimestampUs = startTimestampUs
                PLog.i(TAG, "Torch video started: minimum=$minimumTimestampUs, keyframe=$startTimestampUs")
            } catch (e: TimeoutCancellationException) {
                PLog.e(TAG, "Timed out waiting for torch video keyframe", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to start torch video", e)
            } finally {
                if (pendingCaptureStart.compareAndSet(pending, null) && startTimestampUs == null) {
                    acceptingTorchFrames = false
                }
                if (startTimestampUs == null) {
                    releaseCaptureRetention(minimumTimestampUs)
                    endCapture()
                }
                if (!hasActiveCapture) maybeReleaseDeferred()
            }
            onReady(startTimestampUs)
        }
    }

    /** Retains pre-roll for a cached still only when an earlier decodable start is available. */
    internal fun snapshotAt(imageTimestampUs: Long): Long? = synchronized(videoSamplesLock) {
        if (!isRunning || imageTimestampUs <= 0L) return@synchronized null
        val retainedStartUs = findSnapshotStart(imageTimestampUs, latestStartUs = imageTimestampUs)
            ?: return@synchronized null
        beginSnapshot(imageTimestampUs, retainedStartUs)
        retainedStartUs
    }

    private fun findSnapshotStart(centerUs: Long, latestStartUs: Long): Long? {
        val samples = circularVideoRecorder.snapshot()
        val desiredStartUs = minOf(centerUs - preRollDurationMs * 1000, latestStartUs)
        val keyframe = samples.lastOrNull {
            it.info.presentationTimeUs <= desiredStartUs &&
                (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        } ?: samples.firstOrNull {
            it.info.presentationTimeUs <= latestStartUs &&
                (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        }
        return keyframe?.info?.presentationTimeUs
    }

    private fun beginSnapshot(centerUs: Long, retainedStartUs: Long?) {
        retainedStartUs?.let(::retainCaptureFrom)
        snapshotTimestampUs = centerUs
        beginCapture()
        captureMinimumTimestampUs = retainedStartUs
        PLog.i(TAG, "Live Photo snapshot: shutter=$centerUs, retainedStart=$retainedStartUs")
    }

    /**
     * 完成并生成视频 (拍照后延迟调用)
     * @param imageTimestampUs 可选的图像精确时间戳（纳秒/1000），若不传则使用 snapshot 时的预览时间戳
     */
    fun recordVideo(
        imageTimestampUs: Long? = null,
        captureStartTimestampUs: Long? = null,
        onCaptured: (File, Long) -> Unit
    ) {
        val centerTs = imageTimestampUs ?: snapshotTimestampUs
        val startTimeUs = centerTs - preRollDurationMs * 1000
        val endTimeUs = centerTs + postRollDurationMs * 1000
        // Register the export before launching so a stop request cannot release
        // the hardware in the window between launch and the coroutine starting.
        activeExportCount.incrementAndGet()
        scope.launch {
            var videoFile: File? = null
            var delivered = false
            try {
                PLog.i(TAG, "Waiting for Live Photo post-roll: center=$centerTs, end=$endTimeUs, " +
                    "preview=$lastFrameTimestampUs, encoded=${latestEncodedVideoTimestampUs.value}, " +
                    "retainedStart=$captureStartTimestampUs")
                // RAWmax processing can delay encoder output. Wait for the actual end
                // of the requested interval instead of exporting whatever arrived in 2s.
                withTimeout(postRollDurationMs + CAPTURE_START_TIMEOUT_MS) {
                    latestEncodedVideoTimestampUs.first { it >= endTimeUs }
                }

                val currentVideoSamples = circularVideoRecorder.snapshot()
                val currentAudioSamples = circularAudioRecorder.snapshot()
                if (currentVideoSamples.isEmpty()) {
                    PLog.e(TAG, "No video samples in buffer")
                    onCaptured(File("error"), 0L)
                    return@launch
                }

                val firstSampleTs = currentVideoSamples.first().info.presentationTimeUs
                val lastSampleTs = currentVideoSamples.last().info.presentationTimeUs
                // A capture can start at the first encodable keyframe even when
                // the still timestamp predates it; the key photo then sits at
                // the clip start instead of failing the whole export.
                val effectiveCenterTs = maxOf(centerTs, firstSampleTs)
                check(effectiveCenterTs in firstSampleTs..lastSampleTs && lastSampleTs >= endTimeUs) {
                    "Live Photo interval unavailable: center=$centerTs, end=$endTimeUs, " +
                        "available=[$firstSampleTs, $lastSampleTs], retainedStart=$captureStartTimestampUs"
                }

                PLog.i(TAG, "Live Photo interval: center=$centerTs, range=[$startTimeUs, $endTimeUs], " +
                    "available=[$firstSampleTs, $lastSampleTs], retainedStart=$captureStartTimestampUs")

                // Retention protects old samples while RAWmax collects/processes its frames;
                // the photo timestamp still determines the 1.5s pre-roll to export.
                val earliestStartUs = captureStartTimestampUs ?: Long.MIN_VALUE
                var startIndex = currentVideoSamples.indexOfLast {
                    it.info.presentationTimeUs in earliestStartUs..startTimeUs &&
                        (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                }

                // A newly opened camera or torch capture may not have a full pre-roll yet.
                if (startIndex == -1) {
                    startIndex = currentVideoSamples.indexOfFirst {
                        it.info.presentationTimeUs >= earliestStartUs &&
                            (it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    }
                }

                if (startIndex == -1 || videoFormat == null) {
                    PLog.e(TAG, "No keyframe or format to mux (format=${videoFormat != null})")
                    onCaptured(File("error"), 0L) // Notify failure to prevent hang
                    return@launch
                }

                // 构建最终视频样本列表，直到 endTimeUs
                val muxVideoSamples = mutableListOf<CircularSampleRecorder.Sample>()
                for (i in startIndex until currentVideoSamples.size) {
                    val sample = currentVideoSamples[i]
                    muxVideoSamples.add(sample)
                    if (sample.info.presentationTimeUs >= endTimeUs) break
                }

                if (muxVideoSamples.size < 2) {
                    PLog.e(TAG, "Too few video samples for video: ${muxVideoSamples.size}")
                    onCaptured(File("error"), 0L) // Notify failure
                    return@launch
                }

                val finalVideoStartTs = muxVideoSamples.first().info.presentationTimeUs
                val finalVideoEndTs = muxVideoSamples.last().info.presentationTimeUs
                check(captureStartTimestampUs == null || effectiveCenterTs in finalVideoStartTs..finalVideoEndTs) {
                    "Still timestamp $centerTs outside Live Photo video [$finalVideoStartTs, $finalVideoEndTs]"
                }

                // 过滤出相同时间段的音频样本. Audio PTS live in the
                // elapsedRealtime domain while video PTS are sensor timestamps;
                // map audio into the video domain with the calibrated constant
                // offset (audioClockOffsetUs) so the ranges are comparable.
                val audioPtsOffsetUs = audioClockOffsetUs
                val muxAudioSamples = currentAudioSamples.filter {
                    val mapped = it.info.presentationTimeUs + audioPtsOffsetUs
                    mapped in finalVideoStartTs..finalVideoEndTs
                }
                if (audioPtsOffsetUs != 0L) {
                    PLog.i(
                        TAG,
                        "Audio clock-domain mapping: audioOffsetUs=$audioPtsOffsetUs, " +
                            "raw audio range=[${currentAudioSamples.first().info.presentationTimeUs}, " +
                            "${currentAudioSamples.last().info.presentationTimeUs}]"
                    )
                }

                if (muxAudioSamples.isEmpty() && !currentAudioSamples.isEmpty()) {
                    PLog.w(
                        TAG,
                        "Audio samples exist but none match video range (after offset=$audioPtsOffsetUs). Video: [$finalVideoStartTs, $finalVideoEndTs], Audio raw range: [${currentAudioSamples.first().info.presentationTimeUs}, ${currentAudioSamples.last().info.presentationTimeUs}]"
                    )
                }

                PLog.d(TAG, "Selected ${muxVideoSamples.size} video, ${muxAudioSamples.size} audio samples")
                PLog.d(
                    TAG,
                    "Selected range: [$finalVideoStartTs, $finalVideoEndTs], duration: ${(finalVideoEndTs - finalVideoStartTs) / 1000}ms"
                )

                val outFile = File(context.cacheDir, "livephoto_${java.util.UUID.randomUUID()}.mp4")
                videoFile = outFile

                // 封装 MP4，并在失败时回退为无音频轨道
                check(muxAndVerify(outFile, muxVideoSamples, muxAudioSamples, audioPtsOffsetUs)) {
                    "Live Photo clip verification failed"
                }

                // 计算拍照时刻在视频中的相对时间戳
                val presentationTimestampUs = effectiveCenterTs - finalVideoStartTs

                // Tandai sebelum memanggil callback: jika callback melempar exception, catch di bawah
                // TIDAK boleh memanggil onCaptured kedua kalinya dengan File("error").
                delivered = true
                onCaptured(outFile, presentationTimestampUs)

            } catch (e: Exception) {
                PLog.e(TAG, "Failed to finish Live Photo capture: center=$centerTs, end=$endTimeUs, " +
                    "preview=$lastFrameTimestampUs, encoded=${latestEncodedVideoTimestampUs.value}, " +
                    "retainedStart=$captureStartTimestampUs, running=$isRunning, " +
                    "draining=${videoDrainJob?.isActive}, delivered=$delivered", e)
                if (!delivered) {
                    videoFile?.delete() // file mp4 parsial di cacheDir tidak boleh menumpuk
                    onCaptured(File("error"), 0L)
                }
            } finally {
                captureStartTimestampUs?.let(::releaseCaptureRetention)
                endCapture()
                activeExportCount.decrementAndGet()
                maybeReleaseDeferred()
            }
        }
    }

    private fun startDraining() {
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
                        synchronized(this@LivePhotoRecorder) {
                            videoFormat = encoderRef.outputFormat
                        }
                        PLog.d(TAG, "Video encoder format changed: $videoFormat")
                    } else if (outputBufferIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        //PLog.v(TAG, "Video encoder dequeue timeout")
                    } else if (outputBufferIndex >= 0) {
                        val outputBuffer = encoderRef.getOutputBuffer(outputBufferIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            synchronized(videoSamplesLock) {
                                circularVideoRecorder.addSample(outputBuffer, bufferInfo)
                            }
                            latestEncodedVideoTimestampUs.value = bufferInfo.presentationTimeUs
                            pendingCaptureStart.get()?.let { pending ->
                                if (bufferInfo.presentationTimeUs >= pending.minimumTimestampUs &&
                                    (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                ) {
                                    pending.ready.complete(bufferInfo.presentationTimeUs)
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

        audioDrainJob = scope.launch(audioDispatcher) {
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
                        synchronized(this@LivePhotoRecorder) {
                            audioFormat = encoderRef.outputFormat
                        }
                        PLog.d(TAG, "Audio encoder format changed: $audioFormat")
                    } else if (outputBufferIndex >= 0) {
                        val outputBuffer = encoderRef.getOutputBuffer(outputBufferIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            circularAudioRecorder.addSample(outputBuffer, bufferInfo)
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

    private fun muxVideo(
        outputFile: File,
        videoSamples: List<CircularSampleRecorder.Sample>,
        audioSamples: List<CircularSampleRecorder.Sample>,
        audioPtsOffsetUs: Long = 0L
    ) {
        val vFormat = synchronized(this) { videoFormat }
        val aFormat = synchronized(this) { audioFormat }
        // Sebelumnya hanya return diam-diam -> pemanggil mengirim path file yang tidak pernah dibuat.
        checkNotNull(vFormat) { "Cannot mux video: videoFormat is null" }
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            val videoTrackIndex = muxer.addTrack(vFormat)
            val audioTrackIndex = if (aFormat != null && audioSamples.isNotEmpty()) muxer.addTrack(aFormat) else -1
            muxer.start()
            started = true

            val baseTimeUs = videoSamples.first().info.presentationTimeUs
            videoSamples.forEach { sample ->
                val info = MediaCodec.BufferInfo()
                info.set(0, sample.info.size, sample.info.presentationTimeUs - baseTimeUs, sample.info.flags)
                val buffer = ByteBuffer.wrap(sample.data)
                muxer.writeSampleData(videoTrackIndex, buffer, info)
            }

            if (audioTrackIndex != -1) {
                audioSamples.forEach { sample ->
                    val info = MediaCodec.BufferInfo()
                    // Map the audio PTS from the elapsedRealtime domain into the
                    // video (sensor) domain with the calibrated constant offset.
                    info.set(
                        0,
                        sample.info.size,
                        sample.info.presentationTimeUs + audioPtsOffsetUs - baseTimeUs,
                        sample.info.flags
                    )
                    val buffer = ByteBuffer.wrap(sample.data)
                    muxer.writeSampleData(audioTrackIndex, buffer, info)
                }
            }
            muxer.stop()
            started = false
        } finally {
            // Tanpa ini, exception di writeSampleData membocorkan MediaMuxer + file descriptor.
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
        PLog.d(TAG, "Muxed ${videoSamples.size} video and ${audioSamples.size} audio samples to ${outputFile.name}")
    }

    private fun muxAndVerify(
        outputFile: File,
        videoSamples: List<CircularSampleRecorder.Sample>,
        audioSamples: List<CircularSampleRecorder.Sample>,
        audioPtsOffsetUs: Long,
    ): Boolean {
        try {
            muxVideo(outputFile, videoSamples, audioSamples, audioPtsOffsetUs)
            if (verifyClip(outputFile)) return true
            PLog.w(TAG, "Muxed clip failed verification (audio=${audioSamples.size})")
        } catch (e: Exception) {
            PLog.w(TAG, "Mux failed (audio=${audioSamples.size})", e)
        }
        if (audioSamples.isEmpty()) {
            outputFile.delete()
            return false
        }
        // Fallback sesuai spesifikasi: jika audio merusak klip, ulangi tanpa audio.
        PLog.w(TAG, "Retrying clip mux without audio track")
        outputFile.delete()
        return try {
            muxVideo(outputFile, videoSamples, emptyList(), 0L)
            val ok = verifyClip(outputFile)
            if (!ok) outputFile.delete()
            ok
        } catch (e: Exception) {
            PLog.e(TAG, "Video-only mux failed", e)
            outputFile.delete()
            false
        }
    }

    /** Memastikan klip bisa dibaca kembali: ada track video dan satu sample valid. */
    private fun verifyClip(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val extractor = try {
            MediaExtractor().apply { setDataSource(file.absolutePath) }
        } catch (e: Exception) {
            PLog.w(TAG, "Clip verification could not open ${file.name}", e)
            return false
        }
        return try {
            var videoTrackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("video/")) {
                    videoTrackIndex = i
                    break
                }
            }
            if (videoTrackIndex < 0) {
                false
            } else {
                extractor.selectTrack(videoTrackIndex)
                val buffer = ByteBuffer.allocateDirect(64 * 1024)
                val size = extractor.readSampleData(buffer, 0)
                size > 0 && extractor.sampleTime >= 0L
            }
        } catch (e: Exception) {
            PLog.w(TAG, "Clip verification failed for ${file.name}", e)
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    fun release() {
        synchronized(videoSamplesLock) {
            isRunning = false
        }
        // 不要在这里立刻置空 videoFormat，因为异步的 recordVideo 还需要它进行 mux
        scope.launch(renderDispatcher) {
            hardwareMutex.withLock {
                releaseHardwareLocked()
            }
        }
    }

    /**
     * Pelepasan PERMANEN (mis. saat controller di-release dan tidak dipakai lagi).
     * `release()` hanya membebaskan encoder; [scope] dan [renderDispatcher] (thread non-daemon)
     * tetap hidup selamanya jika shutdown() tidak dipanggil.
     */
    fun shutdown() {
        if (!shutdownStarted.compareAndSet(false, true)) return
        synchronized(videoSamplesLock) {
            isRunning = false
            activeCaptureCount.set(0)
            pendingRelease = false
            captureMinimumTimestampUs = null
            pendingCaptureStart.getAndSet(null)?.ready?.cancel()
        }
        circularVideoRecorder.stopRecording()
        circularAudioRecorder.stopRecording()
        scope.launch(renderDispatcher) {
            hardwareMutex.withLock { releaseHardwareLocked() }
        }.invokeOnCompletion {
            scope.cancel()
            renderDispatcher.close()
            audioDispatcher.close()
        }
    }

    private suspend fun releaseHardwareLocked() {
        val jobs = listOfNotNull(videoDrainJob, audioDrainJob, audioRecordJob)
        videoDrainJob = null
        audioDrainJob = null
        audioRecordJob = null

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

        // 核心修复：不要在这里调用 circularVideoRecorder.release()。
        // 因为 release() 是异步执行的，如果此时用户已经重新打开了相机（Session B），
        // 调用 circularVideoRecorder.release() 会把已经开始的 Session B 也关掉（isRecording=false）。
        // 样本缓冲区的生命周期应由 startRecording / stopRecording 同步控制。

        lastSharedContext = EGL14.EGL_NO_CONTEXT
        PLog.d(TAG, "Live Photo hardware resources released")
    }

    // 简单透出状态
    fun isRecording(): Boolean = isRunning
    fun isCapturing(): Boolean = hasActiveCapture
}
