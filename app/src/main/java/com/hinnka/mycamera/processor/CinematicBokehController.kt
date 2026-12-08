package com.hinnka.mycamera.processor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import com.hinnka.mycamera.ml.SelfieSegmenter
import com.hinnka.mycamera.stabilization.StabilizationImageReader
import com.hinnka.mycamera.utils.PLog
import java.util.concurrent.atomic.AtomicReference

/**
 * Cinematic-mode bokeh pipeline.
 *
 * Dual-path: [CinematicBokehPath.HARDWARE] devices keep the real depth bokeh
 * for capture; single-camera devices render [CinematicSoftwareBokeh] from the
 * lightweight MediaPipe selfie segmenter (249 KB tflite asset).
 *
 * Preview runs at a reduced resolution and refresh interval so it never
 * starves the viewfinder or recording: the controller owns its own
 * HandlerThread, keeps only the latest YUV lease, and protects fps with an
 * auto-degrade ladder (mask refresh every frame → every 2nd → every 4th →
 * static mask, blur only). Capture uses the full-resolution path once per
 * photo.
 *
 * Zero-alloc hot path: YUV→RGBA conversion, segmentation input and the
 * published preview bitmap are all reused; frames are dropped, never queued.
 */
class CinematicBokehController(context: Context) : AutoCloseable {

    companion object {
        private const val TAG = "CinematicBokeh"

        /** Short edge of the processed preview frame (px). */
        private const val PREVIEW_SHORT_EDGE = 256

        /** Segmentation input is the model's native square. */
        private const val SEG_INPUT = SelfieSegmenter.INPUT_SIZE

        /** Consecutive slow frames before dropping one degrade tier. */
        private const val DEGRADE_TRIGGER_FRAMES = 3

        /** Consecutive healthy frames (at ~24 fps ≈ 5 s) before upgrading. */
        private const val UPGRADE_TRIGGER_FRAMES = 120

        private val TIER_MASK_INTERVAL = intArrayOf(1, 2, 4, Int.MAX_VALUE)
    }

    /** Preview quality tiers, from best to cheapest. */
    enum class Tier(val label: String) {
        FULL("full"),
        HALVED("halved"),
        QUARTERED("quartered"),
        STATIC_MASK("static_mask"),
    }

    /** Compose-observable so the viewfinder overlay toggles without extra plumbing. */
    private val enabledState = androidx.compose.runtime.mutableStateOf(false)
    var enabled: Boolean
        get() = enabledState.value
        private set(value) { enabledState.value = value }

    @Volatile
    var path: CinematicBokehPath = CinematicBokehPath.SOFTWARE
        private set

    /** Viewfinder fps the protection ladder keeps clear of. */
    @Volatile
    var targetFps: Int = 24

    @Volatile
    private var tierIndex = 0

    private val appContext = context.applicationContext
    private val thread = HandlerThread("CinematicBokeh").apply { start() }
    private val handler = Handler(thread.looper)
    private val pendingFrame = AtomicReference<StabilizationImageReader.AcquiredImage?>(null)
    private var listener: ((Bitmap) -> Unit)? = null

    private var segmenter: SelfieSegmenter? = null
    private var segmenterFailed = false
    private val bokeh = CinematicSoftwareBokeh()

    private var previewWidth = 0
    private var previewHeight = 0
    private var previewPixels = IntArray(0)
    private var previewOutput = IntArray(0)
    private var segmentBitmap = Bitmap.createBitmap(SEG_INPUT, SEG_INPUT, Bitmap.Config.ARGB_8888)
    private var segmentCanvas = android.graphics.Canvas(segmentBitmap)
    private var segmentRect = android.graphics.Rect(0, 0, SEG_INPUT, SEG_INPUT)
    private var publishedBitmap: Bitmap? = null
    private var publishBuffer = java.nio.ByteBuffer.allocateDirect(0)
    private var frameBitmap: Bitmap? = null

    private var frameSequence = 0L
    private var lastFrameTimestampNs = 0L
    private var slowFrames = 0
    private var healthyFrames = 0
    private var processingEmaMs = 0f
    private var maskDirty = true
    private val lastMask = FloatArray(SEG_INPUT * SEG_INPUT)

    private val tick = object : Runnable {
        override fun run() {
            if (!enabled) return
            processPendingFrame()
            handler.postDelayed(this, 16L)
        }
    }

    /** Enables or disables the pipeline. Disposal of pending leases is immediate. */
    fun setPipelineEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (value) {
            frameSequence = 0
            slowFrames = 0
            healthyFrames = 0
            maskDirty = true
            handler.post(tick)
            PLog.i(TAG, "Cinematic bokeh preview enabled: path=$path tier=${currentTier().label}")
        } else {
            pendingFrame.getAndSet(null)?.close()
            PLog.i(TAG, "Cinematic bokeh preview disabled")
        }
    }

    /** Feeds camera characteristics so the dual-path decision can be made. */
    fun onCameraCharacteristics(characteristics: android.hardware.camera2.CameraCharacteristics?) {
        val resolved = CinematicBokehPath.resolve(characteristics)
        if (resolved != path) {
            path = resolved
            PLog.i(TAG, "Cinematic bokeh path resolved: ${CinematicBokehPath.summarize(characteristics)}")
        }
    }

    fun setListener(callback: ((Bitmap) -> Unit)?) {
        listener = callback
    }

    /** Current quality tier. */
    fun currentTier(): Tier = Tier.entries[tierIndex.coerceIn(0, Tier.entries.size - 1)]

    /**
     * Accepts ownership of one preview YUV lease; the previous pending frame is
     * closed so the reader never backs up. Call from the camera thread only.
     */
    internal fun submitFrame(frame: StabilizationImageReader.AcquiredImage) {
        if (!enabled) {
            frame.close()
            return
        }
        pendingFrame.getAndSet(frame)?.close()
    }

    /**
     * Full-resolution capture bokeh for the software path. Returns [source]
     * untouched when bokeh is off, the model is unavailable, or the aperture
     * is out of range.
     */
    fun applyCaptureBokeh(source: Bitmap, aperture: Float): Bitmap {
        if (!enabled || path != CinematicBokehPath.SOFTWARE) return source
        if (!aperture.isFinite() || aperture <= 0f || aperture > 16f) return source
        val segmenter = obtainSegmenter() ?: return source
        val working = if (source.config == Bitmap.Config.HARDWARE) {
            source.copy(Bitmap.Config.ARGB_8888, false) ?: return source
        } else {
            source
        }
        val shortEdge = minOf(working.width, working.height).coerceAtMost(512)
        val scaled = Bitmap.createScaledBitmap(working, shortEdge, shortEdge, true)
        val mask = runCatching { segmenter.segment(scaled) }
            .onFailure { PLog.w(TAG, "Capture segmentation failed", it) }
            .getOrNull()
        scaled.recycle()
        if (mask == null) return source
        val maskCopy = mask.copyOf()
        return try {
            bokeh.applyToBitmap(source, maskCopy, SEG_INPUT, SEG_INPUT, aperture)
        } finally {
            if (working !== source) working.recycle()
        }
    }

    /** fps-protect verdict for logging/UI. */
    fun protectionSummary(): String =
        "tier=${currentTier().label} emaMs=${"%.1f".format(processingEmaMs)} slowFrames=$slowFrames"

    private fun obtainSegmenter(): SelfieSegmenter? {
        if (segmenterFailed) return null
        segmenter?.let { return it }
        return try {
            SelfieSegmenter(appContext).also { segmenter = it }
        } catch (error: Throwable) {
            segmenterFailed = true
            PLog.w(TAG, "Selfie segmenter unavailable: ${error.message}")
            null
        }
    }

    private fun processPendingFrame() {
        val frame = pendingFrame.getAndSet(null) ?: return
        try {
            val startedAt = SystemClock.elapsedRealtime()
            val image = frame.image
            val planes = image.planes
            if (image.format != ImageFormat.YUV_420_888 || planes.size < 3) return

            val sourceShortEdge = minOf(frame.width, frame.height)
            val downscale = (sourceShortEdge + PREVIEW_SHORT_EDGE - 1) / PREVIEW_SHORT_EDGE
            val targetW = (frame.width / downscale).coerceAtLeast(SEG_INPUT / 4)
            val targetH = (frame.height / downscale).coerceAtLeast(SEG_INPUT / 4)
            prepareBuffers(targetW, targetH)

            convertYuvToRgba(image, targetW, targetH, downscale)

            frameSequence += 1
            val maskInterval = TIER_MASK_INTERVAL[tierIndex]
            val runSegmentation = maskDirty ||
                (maskInterval != Int.MAX_VALUE && frameSequence % maskInterval == 0L)
            if (runSegmentation && stageSegmentationInput(previewPixels, targetW, targetH)) {
                val mask = obtainSegmenter()?.segment(segmentBitmap)
                if (mask != null) {
                    System.arraycopy(mask, 0, lastMask, 0, lastMask.size)
                    maskDirty = false
                }
            }

            val config = CinematicSoftwareBokeh.RenderConfig.fromAperture(
                aperture = 2.0f,
                shortEdge = targetW.coerceAtMost(targetH),
                roundHighlights = tierIndex <= Tier.HALVED.ordinal,
            )
            bokeh.render(previewPixels, targetW, targetH, lastMask, SEG_INPUT, SEG_INPUT, config, previewOutput)
            publish(targetW, targetH)

            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            processingEmaMs = if (processingEmaMs == 0f) elapsedMs.toFloat()
            else processingEmaMs * 0.9f + elapsedMs * 0.1f
            updateFpsProtection(elapsedMs)
        } catch (error: Throwable) {
            PLog.w(TAG, "Cinematic bokeh preview pass failed: ${error.message}")
        } finally {
            frame.close()
        }
    }

    /**
     * Draws the working-resolution frame into the segmentation input without
     * allocating per frame: pixel data is copied into a reused staging bitmap
     * via setPixels, then letterboxed into the model's square input.
     */
    private fun stageSegmentationInput(pixels: IntArray, width: Int, height: Int): Boolean {
        val staging = frameBitmap ?: return false
        return try {
            staging.setPixels(pixels, 0, width, 0, 0, width, height)
            segmentCanvas.drawBitmap(staging, null, segmentRect, null)
            true
        } catch (error: Throwable) {
            PLog.w(TAG, "Segmentation staging failed: ${error.message}")
            false
        }
    }

    private fun prepareBuffers(width: Int, height: Int) {
        if (previewWidth == width && previewHeight == height) return
        previewWidth = width
        previewHeight = height
        previewPixels = IntArray(width * height)
        previewOutput = IntArray(width * height)
        bokeh.ensureCapacity(width, height)
        publishBuffer = java.nio.ByteBuffer.allocateDirect(width * height * 4)
        publishedBitmap?.recycle()
        publishedBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        frameBitmap?.recycle()
        frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        PLog.d(TAG, "Cinematic bokeh preview buffers: ${width}x${height}")
    }

    /**
     * Subsampled YUV_420_888 → RGBA with per-plane row/pixel strides handled
     * generically (works for both semiplanar and planar layouts). Reads only
     * every [downscale]-th source pixel — no intermediate full-res conversion.
     */
    private fun convertYuvToRgba(
        image: android.media.Image,
        targetWidth: Int,
        targetHeight: Int,
        downscale: Int,
    ) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val srcWidth = image.width
        val srcHeight = image.height
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride
        var outIndex = 0
        for (ty in 0 until targetHeight) {
            val sy = (ty * downscale).coerceIn(0, srcHeight - 1)
            val yRow = sy * yRowStride
            val uvRow = (sy / 2) * uvRowStride
            for (tx in 0 until targetWidth) {
                val sx = (tx * downscale).coerceIn(0, srcWidth - 1)
                val yIndex = yRow + sx * yPixelStride
                val uvIndex = uvRow + (sx / 2) * uvPixelStride
                if (yIndex >= yBuffer.limit() || uvIndex >= uBuffer.limit() || uvIndex >= vBuffer.limit()) {
                    previewPixels[outIndex++] = 0xFF000000.toInt()
                    continue
                }
                val y = (yBuffer.get(yIndex).toInt() and 0xFF)
                val u = (uBuffer.get(uvIndex).toInt() and 0xFF) - 128
                val v = (vBuffer.get(uvIndex).toInt() and 0xFF) - 128
                val r = (y + 1.402f * v).toInt().coerceIn(0, 255)
                val g = (y - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
                val b = (y + 1.772f * u).toInt().coerceIn(0, 255)
                previewPixels[outIndex++] =
                    0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun publish(width: Int, height: Int) {
        val bitmap = publishedBitmap ?: return
        publishBuffer.clear()
        publishBuffer.asIntBuffer().put(previewOutput, 0, width * height)
        publishBuffer.rewind()
        bitmap.copyPixelsFromBuffer(publishBuffer)
        listener?.invoke(bitmap)
    }

    private fun updateFpsProtection(elapsedMs: Long) {
        val budgetMs = 1000f / targetFps.coerceAtLeast(1)
        if (processingEmaMs > budgetMs * 0.9f || elapsedMs > budgetMs * 2) {
            healthyFrames = 0
            slowFrames += 1
            if (slowFrames >= DEGRADE_TRIGGER_FRAMES && tierIndex < TIER_MASK_INTERVAL.size - 1) {
                tierIndex += 1
                slowFrames = 0
                PLog.w(TAG, "fps protect: degraded to ${currentTier().label} (${protectionSummary()})")
            }
        } else {
            slowFrames = 0
            healthyFrames += 1
            if (healthyFrames >= UPGRADE_TRIGGER_FRAMES && tierIndex > 0) {
                tierIndex -= 1
                healthyFrames = 0
                PLog.i(TAG, "fps protect: upgraded to ${currentTier().label} (${protectionSummary()})")
            }
        }
    }

    override fun close() {
        setPipelineEnabled(false)
        handler.post {
            thread.quitSafely()
        }
        segmenter?.close()
        segmenter = null
        publishedBitmap?.recycle()
        publishedBitmap = null
        segmentBitmap.recycle()
        frameBitmap?.recycle()
        frameBitmap = null
        listener = null
    }
}
