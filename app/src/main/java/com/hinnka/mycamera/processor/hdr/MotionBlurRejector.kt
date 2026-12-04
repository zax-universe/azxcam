package com.hinnka.mycamera.processor.hdr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Minimal anti-ghost guard (Smart HDR Phase A).
 *
 * Full optical-flow alignment is intentionally out of scope: instead, each frame of the
 * burst gets a scalar sharpness score — the mean absolute Sobel gradient of a decimated
 * luma plane — and frames whose score falls far below the base (first) frame are rejected
 * as motion-blurred before exposure fusion. Rejected frames are excluded from fusion; the
 * base frame is never rejected so the burst always yields at least one frame.
 *
 * The decimation step keeps the cost O(N/step^2) with no allocation-heavy intermediates,
 * which is acceptable on the CPU at burst time.
 */
internal object MotionBlurRejector {

    /** Luma sampling grid step (pixels). 4 is a good throughput/quality trade-off. */
    const val DEFAULT_SAMPLE_STEP = 4

    /**
     * Frames scoring below (score * [REJECT_RATIO]) of the base-frame score are rejected.
     * 0.55 keeps clearly shaken frames out while tolerating mild hand tremor.
     */
    const val REJECT_RATIO = 0.55f

    /**
     * Per-frame sharpness score: mean |Sobel| over a decimated luma grid.
     * `luma` is row-major, size width*height, values in any consistent scale.
     */
    fun sharpnessScore(
        luma: FloatArray,
        width: Int,
        height: Int,
        step: Int = DEFAULT_SAMPLE_STEP,
    ): Float? {
        if (width <= 0 || height <= 0 || luma.size < width * height || step < 1) return null
        var sum = 0f
        var count = 0
        var y = step
        while (y < height - step) {
            val row = y * width
            val rowUp = row - step * width
            val rowDown = row + step * width
            var x = step
            while (x < width - step) {
                val gx = luma[row + x + step] - luma[row + x - step]
                val gy = luma[rowDown + x] - luma[rowUp + x]
                sum += abs(gx) + abs(gy)
                count++
                x += step
            }
            y += step
        }
        if (count == 0) return null
        return sum / count
    }

    /**
     * Filter burst frames, dropping motion-blurred ones. `scores` must be aligned with
     * `frames` (use null scores to keep a frame). Index 0 (base) is always kept.
     *
     * @return indices of frames that survived, including the base frame.
     */
    fun selectSharpFrames(
        frames: List<Any?>,
        scores: List<Float?>,
        rejectRatio: Float = REJECT_RATIO,
    ): List<Int> {
        require(frames.size == scores.size)
        if (frames.isEmpty()) return emptyList()
        val baseScore = scores.firstOrNull() ?: return frames.indices.toList()
        val threshold = baseScore * rejectRatio
        return frames.indices.filter { index ->
            index == 0 || scores[index]?.let { it >= threshold } ?: true
        }
    }

    /**
     * Convenience overload for callers that hold typed frames.
     */
    inline fun <T> selectSharpFrames(
        frames: List<T>,
        scoreOf: (T) -> Float?,
        rejectRatio: Float = REJECT_RATIO,
    ): List<T> {
        if (frames.isEmpty()) return emptyList()
        val baseScore = scoreOf(frames.first()) ?: return frames
        val threshold = baseScore * rejectRatio
        return frames.filterIndexed { index, frame ->
            index == 0 || scoreOf(frame)?.let { it >= threshold } ?: true
        }
    }

    /** Cheap luma extraction from planar RGB float frames (green channel as luma proxy). */
    fun lumaFromGreen(greenPlane: FloatArray): FloatArray = greenPlane

    /** Clamp helper shared with the fusion stage. */
    fun clampIndex(value: Int, max: Int): Int = max(0, min(value, max))
}
