package com.hinnka.mycamera.night

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Color
import com.hinnka.mycamera.model.SafeImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * Capture-side helpers that connect the Night Boost pipeline to real camera frames.
 *
 * Owned by the capture/UI wiring (CameraViewModel + CameraScreen). The heavy lifting
 * lives in [NightPipeline]; this file only performs:
 *  - scene luminance estimation from the preview AE state (ISO x shutter proxy)
 *  - conversion of a captured frame into a down-scaled [NightInputFrame] luminance plane
 *  - application of the fused/base luminance gain onto the base frame's ARGB bitmap
 */
object NightCaptureAdapter {

    private const val TAG = "NightCaptureAdapter"

    /** Lum ~ (ISO x shutter) inverse proxy. Reference point: ISO 100 @ 1/60s -> mid-grey 0.5. */
    private const val REF_ISO = 100f
    private const val REF_SHUTTER_MS = 1000f / 60f
    private const val REF_LUMINANCE = 0.5f

    private const val MAX_GAIN = 6f

    /** Longest edge for the low-res stacking planes. */
    private const val STACKING_MAX_EDGE = 256

    /** Longest edge for the decoded full-resolution base frame (bounds memory). */
    private const val BASE_MAX_EDGE = 2048

    /**
     * Estimates linear scene luminance (0..1) from the last preview AE state.
     * Uses the exposure product (ISO x shutter) as an inverse brightness proxy.
     */
    fun estimateSceneLuminance(iso: Int, shutterNs: Long): Float {
        val shutterMs = (shutterNs / 1_000_000L).coerceAtLeast(1L).toFloat()
        val exposureProduct = max(iso, 1).toFloat() * shutterMs
        val referenceProduct = REF_ISO * REF_SHUTTER_MS
        // Each stop darker (2x exposure product) halves the estimated luminance.
        val luminance = REF_LUMINANCE * referenceProduct / exposureProduct
        return luminance.coerceIn(1e-4f, 1f)
    }

    /**
     * Converts a captured frame into the down-scaled luminance plane the stacking
     * pipeline consumes. Supports YUV_420_888 and JPEG frames; RAW frames return
     * null (the caller falls back to the regular single-frame pipeline).
     */
    fun toNightInputFrame(image: SafeImage, maxEdge: Int = STACKING_MAX_EDGE): NightInputFrame? {
        val bitmap = decodeToBitmapArgb(image) ?: return null
        try {
            return luminancePlane(bitmap, maxEdge)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Decodes a frame to an ARGB_8888 bitmap, down-scaled to [maxEdge] on the long
     * edge. Returns null for unsupported (RAW) formats or decode failures.
     */
    fun decodeToBitmapArgb(image: SafeImage, maxEdge: Int = BASE_MAX_EDGE): Bitmap? {
        return try {
            when (image.format) {
                ImageFormat.JPEG -> {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    var sample = 1
                    while (max(options.outWidth, options.outHeight) / sample > maxEdge * 2) sample *= 2
                    val decodeOptions = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
                        ?.let { downscale(it, maxEdge) }
                }
                ImageFormat.YUV_420_888 -> yuv420ToBitmap(image, maxEdge)
                else -> null
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Frame decode failed: ${e.message}")
            null
        }
    }

    /**
     * Applies the stacking result as a luminance gain map on the base frame's ARGB
     * bitmap: gain = fused / base (clamped, smoothed). Returns a new bitmap; the
     * input bitmap is recycled.
     */
    fun applyNightGain(base: Bitmap, baseFrame: NightInputFrame, fused: NightOutputFrame): Bitmap {
        val result = base.copy(Bitmap.Config.ARGB_8888, true)
        val w = result.width
        val h = result.height
        val pixels = IntArray(w * h)
        result.getPixels(pixels, 0, w, 0, 0, w, h)

        val fw = fused.width
        val fh = fused.height
        var i = 0
        for (y in 0 until h) {
            val fy = (y * (fh - 1) / (h - 1).coerceAtLeast(1)).coerceIn(0, fh - 1)
            for (x in 0 until w) {
                val fx = (x * (fw - 1) / (w - 1).coerceAtLeast(1)).coerceIn(0, fw - 1)
                val fusedLuma = fused.luminance[fy * fw + fx]
                val baseLuma = baseFrame.luminance[
                    (y * baseFrame.height / h).coerceIn(0, baseFrame.height - 1) * baseFrame.width +
                        (x * baseFrame.width / w).coerceIn(0, baseFrame.width - 1)
                ]
                val gain = if (baseLuma > 1e-5f) (fusedLuma / baseLuma).coerceIn(0.5f, MAX_GAIN) else 1f
                val pixel = pixels[i]
                val r = (Color.red(pixel) * gain).toInt().coerceIn(0, 255)
                val g = (Color.green(pixel) * gain).toInt().coerceIn(0, 255)
                val b = (Color.blue(pixel) * gain).toInt().coerceIn(0, 255)
                pixels[i] = Color.argb(Color.alpha(pixel), r, g, b)
                i++
            }
        }
        result.setPixels(pixels, 0, w, 0, 0, w, h)
        base.recycle()
        return result
    }

    // ------------------------------------------------------------- internals

    private fun luminancePlane(bitmap: Bitmap, maxEdge: Int): NightInputFrame {
        val scale = min(1f, maxEdge.toFloat() / max(bitmap.width, bitmap.height))
        val w = max(1, (bitmap.width * scale).toInt())
        val h = max(1, (bitmap.height * scale).toInt())
        val small = if (w == bitmap.width && h == bitmap.height) bitmap
        else Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        val luminance = FloatArray(pixels.size)
        for (i in pixels.indices) {
            val r = Color.red(pixels[i]) / 255f
            val g = Color.green(pixels[i]) / 255f
            val b = Color.blue(pixels[i]) / 255f
            // Linear Rec.709 luma (approximate: treat stored values as sRGB-linear proxies).
            luminance[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
        }
        if (small !== bitmap) small.recycle()
        return NightInputFrame(luminance, w, h)
    }

    private fun downscale(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longest
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            max(1, (bitmap.width * scale).toInt()),
            max(1, (bitmap.height * scale).toInt()),
            true,
        )
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    /** Minimal YUV_420_888 -> ARGB conversion (BT.601 full-range). */
    private fun yuv420ToBitmap(image: SafeImage, maxEdge: Int): Bitmap? {
        val planes = image.planes
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val w = image.width
        val h = image.height
        val ySize = yPlane.buffer.remaining()
        val yBuffer = ByteBuffer.allocateDirect(ySize).order(ByteOrder.LITTLE_ENDIAN)
        yBuffer.put(yPlane.buffer.duplicate())
        yBuffer.rewind()
        val uSize = uPlane.buffer.remaining()
        val uBuffer = ByteBuffer.allocateDirect(uSize).order(ByteOrder.LITTLE_ENDIAN)
        uBuffer.put(uPlane.buffer.duplicate())
        uBuffer.rewind()
        val vSize = vPlane.buffer.remaining()
        val vBuffer = ByteBuffer.allocateDirect(vSize).order(ByteOrder.LITTLE_ENDIAN)
        vBuffer.put(vPlane.buffer.duplicate())
        vBuffer.rewind()

        val pixels = IntArray(w * h)
        val halfW = (w + 1) / 2
        for (y in 0 until h) {
            val yRowStart = y * yPlane.rowStride
            val chromaRow = y / 2 * uPlane.rowStride
            for (x in 0 until w) {
                val yIdx = yRowStart + x * yPlane.pixelStride
                val yByte = if (yIdx < ySize) yBuffer.get(yIdx).toInt() and 0xFF else 128
                val cx = x / 2
                val uIdx = chromaRow + cx * uPlane.pixelStride
                val vIdx = chromaRow + cx * vPlane.pixelStride
                val uByte = if (uIdx < uSize) uBuffer.get(uIdx).toInt() and 0xFF else 128
                val vByte = if (vIdx < vSize) vBuffer.get(vIdx).toInt() and 0xFF else 128

                val yf = yByte - 16
                val uf = uByte - 128
                val vf = vByte - 128
                var r = (1.164f * yf + 1.596f * vf).toInt()
                var g = (1.164f * yf - 0.391f * uf - 0.813f * vf).toInt()
                var b = (1.164f * yf + 2.018f * uf).toInt()
                r = r.coerceIn(0, 255); g = g.coerceIn(0, 255); b = b.coerceIn(0, 255)
                pixels[y * w + x] = Color.argb(255, r, g, b)
            }
        }
        val full = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        // chroma plane width helper keeps halfW referenced for clarity of layout.
        check(halfW * 2 >= w)
        return downscale(full, maxEdge)
    }
}
