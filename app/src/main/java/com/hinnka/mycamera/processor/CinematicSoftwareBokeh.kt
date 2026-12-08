package com.hinnka.mycamera.processor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF

/**
 * Software bokeh renderer for Cinematic mode on devices without depth
 * hardware. Renders a lens-like background defocus from a person
 * segmentation mask:
 *
 * 1. The mask is upscaled and feathered into the working resolution.
 * 2. Progressive dilations of the mask (3 growing box-blur radii) partition
 *    the background into near/mid/far rings, so blur strength ramps up with
 *    distance from the subject — a graded falloff like a real lens, not a
 *    uniform blur.
 * 3. Each ring composites its own blur level; when [RenderConfig.roundHighlights]
 *    is on, bright background highlights are re-blurred with a large kernel so
 *    they read as round bokeh discs.
 *
 * All pixel buffers are allocated through [ensureCapacity] and reused across
 * frames: the preview hot path never allocates once the working resolution
 * is stable.
 */
class CinematicSoftwareBokeh {

    /** Tunables for one render pass. */
    data class RenderConfig(
        /** Blur radius (px, working res) just outside the subject. */
        val radiusNear: Int,
        /** Blur radius (px, working res) at the deepest background. */
        val radiusFar: Int,
        /** Round highlight bokeh discs (costs two extra blur passes). */
        val roundHighlights: Boolean,
    ) {
        companion object {
            fun fromAperture(aperture: Float, shortEdge: Int, roundHighlights: Boolean): RenderConfig {
                val safeAperture = aperture.coerceIn(0.9f, 16f)
                // f/1.0 ≈ strongest defocus, f/16 ≈ none; scale with resolution.
                val farRadius = ((2.8f / safeAperture) * (shortEdge / 64f)).toInt()
                    .coerceIn(2, shortEdge / 20)
                val nearRadius = (farRadius / 4).coerceAtLeast(1)
                return RenderConfig(nearRadius, farRadius, roundHighlights && farRadius >= 3)
            }
        }
    }

    private var width = 0
    private var height = 0

    private var upscaledMask = FloatArray(0)
    private var ring1 = FloatArray(0)
    private var ring2 = FloatArray(0)
    private var blurA = IntArray(0)
    private var blurB = IntArray(0)
    private var blurNear = IntArray(0)
    private var blurMid = IntArray(0)
    private var blurFar = IntArray(0)
    private var highlightRgb = IntArray(0)
    private var highlightBlur = IntArray(0)
    private var floatScratch = FloatArray(0)
    private var highlightRing = FloatArray(0)
    private var highlightMask = FloatArray(0)

    /** Sizes the reusable buffers for [w]x[h]; no-op when already big enough. */
    fun ensureCapacity(w: Int, h: Int) {
        if (w <= width && h <= height) return
        width = w
        height = h
        val size = w * h
        upscaledMask = FloatArray(size)
        ring1 = FloatArray(size)
        ring2 = FloatArray(size)
        blurA = IntArray(size)
        blurB = IntArray(size)
        blurNear = IntArray(size)
        blurMid = IntArray(size)
        blurFar = IntArray(size)
        highlightRgb = IntArray(size)
        highlightBlur = IntArray(size)
        highlightMask = FloatArray(size)
        floatScratch = FloatArray(size)
        highlightRing = FloatArray(size)
    }

    /**
     * Renders bokeh into [out] (must be at least [width]x[height] ints, may be
     * the same array as [src]). [subjectMask] is [maskWidth]x[maskHeight]
     * row-major confidence in 0..1, sampled bilinearly.
     */
    fun render(
        src: IntArray,
        width: Int,
        height: Int,
        subjectMask: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        config: RenderConfig,
        out: IntArray,
    ) {
        ensureCapacity(width, height)
        upscaleMask(subjectMask, maskWidth, maskHeight, width, height)
        val far = config.radiusFar.coerceAtLeast(1)
        val mid = (far / 2).coerceAtLeast(1)
        val near = config.radiusNear.coerceAtLeast(1)

        // Ring masks: progressive dilations of the subject mask.
        blurFloat(upscaledMask, ring1, width, height, near)
        blurFloat(upscaledMask, ring2, width, height, mid)

        // Ring blur levels of the source image.
        boxBlurRgb(src, blurNear, width, height, near)
        boxBlurRgb(src, blurMid, width, height, mid)
        boxBlurRgb(src, blurFar, width, height, far)

        val roundHighlights = config.roundHighlights
        if (roundHighlights) {
            buildHighlightPass(blurFar, upscaledMask, width, height, mid)
        }

        for (i in 0 until width * height) {
            val subject = upscaledMask[i]
            val bgWeight = 1f - subject
            if (bgWeight <= 0.004f) {
                out[i] = src[i]
                continue
            }
            // Graded falloff: far field is fully blurred; dilated rings near the
            // subject mix back toward the light near-field blur, so defocus
            // ramps up with distance from the subject (like a real lens).
            var background = blurFar[i]
            val midRing = ring2[i].coerceIn(0f, 1f)
            if (midRing > 0.01f) background = blendPixel(background, blurMid[i], midRing)
            val nearRing = ring1[i].coerceIn(0f, 1f)
            if (nearRing > 0.01f) background = blendPixel(background, blurNear[i], nearRing)
            var color = blendPixel(src[i], background, bgWeight)
            if (roundHighlights) {
                val disc = highlightMask[i]
                if (disc > 0.02f) {
                    color = blendPixel(color, highlightBlur[i], (disc * 0.65f).coerceAtMost(0.85f))
                }
            }
            out[i] = color
        }
    }

    /**
     * Full-resolution capture path: segments [segmenter] output already
     * captured at [maskWidth]x[maskHeight], renders at a bounded working
     * resolution and composites back onto a full-resolution copy of [source]
     * through an ALPHA_8 subject matte. Allocation-heavy by design — the
     * capture path runs once per photo, not per frame.
     */
    fun applyToBitmap(
        source: Bitmap,
        subjectMask: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        aperture: Float,
    ): Bitmap {
        if (source.config == Bitmap.Config.HARDWARE) return source
        val shortEdge = minOf(source.width, source.height)
        val workShortEdge = shortEdge.coerceAtMost(1440)
        val scale = workShortEdge.toFloat() / shortEdge
        val workWidth = (source.width * scale).toInt().coerceAtLeast(16)
        val workHeight = (source.height * scale).toInt().coerceAtLeast(16)

        val work = Bitmap.createScaledBitmap(source, workWidth, workHeight, true)
        val workPixels = IntArray(workWidth * workHeight)
        work.getPixels(workPixels, 0, workWidth, 0, 0, workWidth, workHeight)

        val config = RenderConfig.fromAperture(aperture, workShortEdge, roundHighlights = true)
        render(workPixels, workWidth, workHeight, subjectMask, maskWidth, maskHeight, config, workPixels)

        val blurredWork = Bitmap.createBitmap(workWidth, workHeight, Bitmap.Config.ARGB_8888)
        blurredWork.setPixels(workPixels, 0, workWidth, 0, 0, workWidth, workHeight)

        // ALPHA_8 subject matte at working resolution, drawn scaled.
        val mattePixels = ByteArray(workWidth * workHeight)
        for (i in mattePixels.indices) {
            mattePixels[i] = (upscaledMask[i].coerceIn(0f, 1f) * 255f).toInt().toByte()
        }
        val matte = Bitmap.createBitmap(workWidth, workHeight, Bitmap.Config.ALPHA_8)
        matte.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(mattePixels))

        val fullRect = Rect(0, 0, source.width, source.height)
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(blurredWork, null, fullRect, paint)

        // Original constrained to the subject, composited over the blur.
        val subjectLayer = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val layerCanvas = Canvas(subjectLayer)
        layerCanvas.drawBitmap(source, null, fullRect, paint)
        val mattePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        val workRect = RectF(0f, 0f, workWidth.toFloat(), workHeight.toFloat())
        layerCanvas.drawBitmap(matte, null, workRect, mattePaint)
        canvas.drawBitmap(subjectLayer, null, fullRect, paint)

        work.recycle()
        blurredWork.recycle()
        matte.recycle()
        subjectLayer.recycle()
        return result
    }

    /** Reusable ALU helpers ------------------------------------------------ */

    private fun upscaleMask(
        mask: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        width: Int,
        height: Int,
    ) {
        if (maskWidth <= 0 || maskHeight <= 0 || mask.size < maskWidth * maskHeight) return
        val xRatio = maskWidth.toFloat() / width
        val yRatio = maskHeight.toFloat() / height
        for (y in 0 until height) {
            val srcY = (y * yRatio).toInt().coerceIn(0, maskHeight - 1)
            val row = srcY * maskWidth
            val outRow = y * width
            for (x in 0 until width) {
                val srcX = (x * xRatio).toInt().coerceIn(0, maskWidth - 1)
                upscaledMask[outRow + x] = mask[row + srcX].coerceIn(0f, 1f)
            }
        }
    }

    /** Separable box blur with a running sum; [buffer] receives the result. */
    private fun blurFloat(
        input: FloatArray,
        buffer: FloatArray,
        width: Int,
        height: Int,
        radius: Int,
    ) {
        val scratch = floatScratch
        // Horizontal.
        for (y in 0 until height) {
            val row = y * width
            var running = 0f
            for (x in -radius..radius) {
                running += input[row + x.coerceIn(0, width - 1)]
            }
            val divisor = (2 * radius + 1).toFloat()
            for (x in 0 until width) {
                scratch[row + x] = running / divisor
                val outgoing = input[row + (x - radius).coerceIn(0, width - 1)]
                val incoming = input[row + (x + radius + 1).coerceIn(0, width - 1)]
                running += incoming - outgoing
            }
        }
        // Vertical.
        for (x in 0 until width) {
            var running = 0f
            for (y in -radius..radius) {
                running += scratch[y.coerceIn(0, height - 1) * width + x]
            }
            val divisor = (2 * radius + 1).toFloat()
            for (y in 0 until height) {
                buffer[y * width + x] = running / divisor
                val outgoing = scratch[(y - radius).coerceIn(0, height - 1) * width + x]
                val incoming = scratch[(y + radius + 1).coerceIn(0, height - 1) * width + x]
                running += incoming - outgoing
            }
        }
    }

    /**
     * Separable RGB box blur with three running sums. Writes into [buffer],
     * leaving [input] untouched.
     */
    private fun boxBlurRgb(
        input: IntArray,
        buffer: IntArray,
        width: Int,
        height: Int,
        radius: Int,
    ) {
        val scratch = blurA
        val divisor = (2 * radius + 1).toFloat()
        // Horizontal into scratch.
        for (y in 0 until height) {
            val row = y * width
            var rSum = 0f
            var gSum = 0f
            var bSum = 0f
            for (x in -radius..radius) {
                val px = input[row + x.coerceIn(0, width - 1)]
                rSum += (px shr 16) and 0xFF
                gSum += (px shr 8) and 0xFF
                bSum += px and 0xFF
            }
            for (x in 0 until width) {
                scratch[row + x] =
                    (rSum / divisor).toInt() shl 16 or
                    ((gSum / divisor).toInt() shl 8) or
                    (bSum / divisor).toInt()
                val outPx = input[row + (x - radius).coerceIn(0, width - 1)]
                val inPx = input[row + (x + radius + 1).coerceIn(0, width - 1)]
                rSum += ((inPx shr 16) and 0xFF) - ((outPx shr 16) and 0xFF)
                gSum += ((inPx shr 8) and 0xFF) - ((outPx shr 8) and 0xFF)
                bSum += (inPx and 0xFF) - (outPx and 0xFF)
            }
        }
        // Vertical into buffer.
        for (x in 0 until width) {
            var rSum = 0f
            var gSum = 0f
            var bSum = 0f
            for (y in -radius..radius) {
                val px = scratch[y.coerceIn(0, height - 1) * width + x]
                rSum += (px shr 16) and 0xFF
                gSum += (px shr 8) and 0xFF
                bSum += px and 0xFF
            }
            for (y in 0 until height) {
                buffer[y * width + x] =
                    (rSum / divisor).toInt() shl 16 or
                    ((gSum / divisor).toInt() shl 8) or
                    (bSum / divisor).toInt()
                val outPx = scratch[(y - radius).coerceIn(0, height - 1) * width + x]
                val inPx = scratch[(y + radius + 1).coerceIn(0, height - 1) * width + x]
                rSum += ((inPx shr 16) and 0xFF) - ((outPx shr 16) and 0xFF)
                gSum += ((inPx shr 8) and 0xFF) - ((outPx shr 8) and 0xFF)
                bSum += (inPx and 0xFF) - (outPx and 0xFF)
            }
        }
    }

    /**
     * Round highlight bokeh: bright pixels in the blurred background are
     * re-spread with a large kernel. A box-blurred point highlight approximates
     * a circular disc, so this reads as rounded bokeh at preview cost.
     */
    private fun buildHighlightPass(
        blurredBackground: IntArray,
        subjectMask: FloatArray,
        width: Int,
        height: Int,
        radius: Int,
    ) {
        for (i in 0 until width * height) {
            val px = blurredBackground[i]
            val luma = (0.299f * ((px shr 16) and 0xFF) +
                0.587f * ((px shr 8) and 0xFF) + 0.114f * (px and 0xFF)) / 255f
            val weight = ((luma - 0.78f) * 5f).coerceIn(0f, 1f) * (1f - subjectMask[i])
            highlightMask[i] = weight
            // Premultiplied highlight color so the blur only spreads bright areas.
            highlightRgb[i] = scalePixel(px, weight)
        }
        blurFloat(highlightMask, highlightRing, width, height, radius)
        boxBlurRgb(highlightRgb, highlightBlur, width, height, radius)
        for (i in 0 until width * height) {
            val alpha = highlightRing[i]
            val color = highlightBlur[i]
            if (alpha > 0.01f) {
                highlightBlur[i] = scalePixel(color, 1f / alpha.coerceAtLeast(0.01f))
                highlightMask[i] = alpha.coerceAtMost(1f)
            } else {
                highlightMask[i] = 0f
            }
        }
    }

    private fun blendPixel(base: Int, other: Int, weight: Float): Int {
        val inv = 1f - weight
        val r = ((base shr 16) and 0xFF) * inv + ((other shr 16) and 0xFF) * weight
        val g = ((base shr 8) and 0xFF) * inv + ((other shr 8) and 0xFF) * weight
        val b = (base and 0xFF) * inv + (other and 0xFF) * weight
        return (r.toInt().coerceIn(0, 255) shl 16) or
            (g.toInt().coerceIn(0, 255) shl 8) or
            b.toInt().coerceIn(0, 255)
    }

    private fun scalePixel(px: Int, factor: Float): Int {
        val r = (((px shr 16) and 0xFF) * factor).toInt().coerceIn(0, 255)
        val g = (((px shr 8) and 0xFF) * factor).toInt().coerceIn(0, 255)
        val b = ((px and 0xFF) * factor).toInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }
}
