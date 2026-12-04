package com.hinnka.mycamera.processor.hdr

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Mertens-style exposure fusion (Smart HDR Phase A, fusion stage).
 *
 * Classic Mertens weights per pixel per frame:
 *   W = C^wc * S^ws * E^we where
 *     C = contrast   (|Laplacian| of luma)
 *     S = saturation (std-dev of R,G,B)
 *     E = well-exposedness (product of gaussians centred on 0.5 per channel)
 * Weights are normalised across frames per pixel, then blended with a Gaussian/Laplacian
 * pyramid of 3–4 levels (levels chosen by image size).
 *
 * Manual HDR parameters from `RawTuningConfiguration` act as preset scalars:
 *  - `hdrToneCurveStrength` scales the well-exposedness sigma (a stronger curve accepts a
 *    wider exposure range per frame before its weight collapses).
 *  - `hdrShadowLift` / `hdrHighlightRecovery` bias the per-pixel weights toward the frames
 *    that contain detail in the corresponding regions.
 *
 * All inputs are float RGB planes in [0, 1], row-major, planar layout
 * (r plane, then g, then b, each width*height). Everything is pure Kotlin; on any failure
 * [fuse] returns null so the caller falls back to the existing DRO pipeline.
 */
internal object MertensExposureFusion {

    const val MIN_FUSION_FRAMES = 1
    const val MAX_FUSION_FRAMES = 5

    private const val WEIGHT_CONTRAST = 1.0f
    private const val WEIGHT_SATURATION = 1.0f
    private const val WEIGHT_WELL_EXPOSED = 1.0f
    private const val BASE_EXPOSURE_SIGMA = 0.2f
    private const val MIN_WEIGHT = 1e-6f

    /** Manual-preset scalars (validated/clamped). Defaults mirror a neutral HDR look. */
    data class ManualTuning(
        val shadowLift: Float = 0.5f,
        val highlightRecovery: Float = 0.5f,
        val toneCurveStrength: Float = 0.5f,
    ) {
        companion object {
            const val RANGE = 0f..1f
            fun sanitized(
                shadowLift: Float,
                highlightRecovery: Float,
                toneCurveStrength: Float,
            ): ManualTuning = ManualTuning(
                shadowLift = shadowLift.coerceIn(RANGE),
                highlightRecovery = highlightRecovery.coerceIn(RANGE),
                toneCurveStrength = toneCurveStrength.coerceIn(RANGE),
            )
        }
    }

    /**
     * Fuse planar float RGB frames. Returns the fused planar RGB result, or null on any
     * invalid input / runtime failure (caller must fall back to DRO).
     */
    fun fuse(
        frames: List<Array<FloatArray>>,
        width: Int,
        height: Int,
        tuning: ManualTuning = ManualTuning(),
    ): Array<FloatArray>? = runCatching {
        require(width > 0 && height > 0)
        require(frames.size in MIN_FUSION_FRAMES..MAX_FUSION_FRAMES)
        frames.forEach { frame ->
            require(frame.size == 3)
            frame.forEach { plane -> require(plane.size == width * height) }
        }
        fuseInternal(frames, width, height, tuning)
    }.getOrNull()

    private fun fuseInternal(
        frames: List<Array<FloatArray>>,
        width: Int,
        height: Int,
        tuning: ManualTuning,
    ): Array<FloatArray> {
        val weights = frames.map { frame -> computeWeights(frame, width, height, tuning) }
        normalizeWeights(weights, width, height)
        return pyramidBlend(frames, weights, width, height, pyramidLevels(width, height))
    }

    private fun pyramidLevels(width: Int, height: Int): Int {
        val minSide = min(width, height)
        return when {
            minSide >= 1024 -> 4
            minSide >= 256 -> 3
            else -> 2
        }.coerceAtMost(MAX_FUSION_FRAMES)
    }

    private fun computeWeights(
        frame: Array<FloatArray>,
        width: Int,
        height: Int,
        tuning: ManualTuning,
    ): FloatArray {
        val size = width * height
        val out = FloatArray(size)
        val sigma = BASE_EXPOSURE_SIGMA * (0.5f + tuning.toneCurveStrength)
        val shadowBias = 1f + tuning.shadowLift * 2f
        val highlightBias = 1f + tuning.highlightRecovery * 2f
        for (index in 0 until size) {
            val r = frame[0][index]
            val g = frame[1][index]
            val b = frame[2][index]
            val luma = 0.299f * r + 0.587f * g + 0.114f * b

            // Well-exposedness: gaussian product over channels.
            var well = exp(-((r - 0.5f) * (r - 0.5f) + (g - 0.5f) * (g - 0.5f) +
                (b - 0.5f) * (b - 0.5f)) / (2f * sigma * sigma))

            // Manual presets: boost weight where this frame preserves detail in shadows or
            // highlights (dark luma -> shadow-lift frame matters, bright luma -> recovery).
            if (luma < 0.25f) well *= shadowBias
            if (luma > 0.75f) well *= highlightBias

            // Saturation: std-dev across channels.
            val mean = (r + g + b) / 3f
            val saturation = sqrt(((r - mean) * (r - mean) + (g - mean) * (g - mean) +
                (b - mean) * (b - mean)) / 3f)

            // Contrast is spatial (Laplacian magnitude); computed below in a second pass.
            out[index] = well * (WEIGHT_SATURATION * (saturation + MIN_WEIGHT))
        }
        addContrastWeights(out, frame, width, height)
        return out
    }

    private fun addContrastWeights(weights: FloatArray, frame: Array<FloatArray>, width: Int, height: Int) {
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                val center = lumaAt(frame, index)
                val left = lumaAt(frame, index - if (x > 0) 1 else 0)
                val right = lumaAt(frame, index + if (x < width - 1) 1 else 0)
                val up = lumaAt(frame, index - if (y > 0) width else 0)
                val down = lumaAt(frame, index + if (y < height - 1) width else 0)
                val laplacian = abs(left + right + up + down - 4f * center)
                weights[index] *= (WEIGHT_CONTRAST * (laplacian + MIN_WEIGHT))
            }
        }
    }

    private fun lumaAt(frame: Array<FloatArray>, index: Int): Float =
        0.299f * frame[0][index] + 0.587f * frame[1][index] + 0.114f * frame[2][index]

    private fun normalizeWeights(weights: List<FloatArray>, width: Int, height: Int) {
        val size = width * height
        for (index in 0 until size) {
            var sum = 0f
            for (weight in weights) sum += weight[index]
            if (sum <= MIN_WEIGHT) {
                // Degenerate pixel (all frames black): spread weight over the base frame.
                weights[0][index] = 1f
                for (i in 1 until weights.size) weights[i][index] = 0f
            } else {
                for (weight in weights) weight[index] /= sum
            }
        }
    }

    private fun pyramidBlend(
        frames: List<Array<FloatArray>>,
        weights: List<FloatArray>,
        width: Int,
        height: Int,
        levels: Int,
    ): Array<FloatArray> {
        val gaussianWeights = buildGaussianPyramids(weights, width, height, levels)
        val laplacianFrames = frames.map { buildLaplacianPyramid(it, width, height, levels) }
        val fused = Array(levels) { level ->
            Array(3) { channel ->
                FloatArray(gaussianWeights[level].width * gaussianWeights[level].height)
            }
        }
        for (level in 0 until levels) {
            val plane = gaussianWeights[level]
            for (channel in 0 until 3) {
                val out = fused[level][channel]
                val size = plane.width * plane.height
                for (index in 0 until size) {
                    var value = 0f
                    for (frameIndex in frames.indices) {
                        value += laplacianFrames[frameIndex][level][channel][index] *
                            plane.data[index]
                    }
                    out[index] = value
                }
            }
        }
        // Collapse pyramid.
        var result = fused[levels - 1]
        var levelWidth = gaussianWeights[levels - 1].width
        var levelHeight = gaussianWeights[levels - 1].height
        for (level in levels - 2 downTo 0) {
            val up = upsample(result, levelWidth, levelHeight, gaussianWeights[level].width, gaussianWeights[level].height)
            val nextWidth = gaussianWeights[level].width
            val nextHeight = gaussianWeights[level].height
            for (channel in 0 until 3) {
                for (index in 0 until nextWidth * nextHeight) {
                    up[channel][index] += fused[level][channel][index]
                }
            }
            result = up
            levelWidth = nextWidth
            levelHeight = nextHeight
        }
        // Clamp to valid range.
        for (channel in 0 until 3) {
            for (index in result[channel].indices) {
                result[channel][index] = result[channel][index].coerceIn(0f, 1f)
            }
        }
        return result
    }

    private class PyramidPlane(val data: FloatArray, val width: Int, val height: Int)

    private fun buildGaussianPyramids(
        weights: List<FloatArray>,
        width: Int,
        height: Int,
        levels: Int,
    ): List<PyramidPlane> {
        var current = PyramidPlane(weights[0].copyOf(), width, height)
        val pyramids = mutableListOf(current)
        repeat(levels - 1) {
            val blurred = blur(current)
            current = PyramidPlane(downsamplePlane(blurred, current.width, current.height),
                max(1, current.width / 2), max(1, current.height / 2))
            pyramids += current
        }
        return pyramids
    }

    private fun buildLaplacianPyramid(
        frame: Array<FloatArray>,
        width: Int,
        height: Int,
        levels: Int,
    ): List<Array<FloatArray>> {
        val result = mutableListOf<Array<FloatArray>>()
        var currentWidth = width
        var currentHeight = height
        var current = Array(3) { channel -> frame[channel].copyOf() }
        repeat(levels - 1) {
            val blurred = blurChannels(current, currentWidth, currentHeight)
            val down = Array(3) { channel ->
                downsamplePlane(blurred[channel], currentWidth, currentHeight)
            }
            val nextWidth = max(1, currentWidth / 2)
            val nextHeight = max(1, currentHeight / 2)
            val up = upsample(down, nextWidth, nextHeight, currentWidth, currentHeight)
            val lap = Array(3) { channel ->
                FloatArray(currentWidth * currentHeight).also { out ->
                    for (index in out.indices) out[index] = current[channel][index] - up[channel][index]
                }
            }
            result += lap
            current = Array(3) { channel -> FloatArray(nextWidth * nextHeight).also { out ->
                for (index in out.indices) out[index] = down[channel][index]
            } }
            currentWidth = nextWidth
            currentHeight = nextHeight
        }
        result += current
        return result
    }

    private fun blur(plane: PyramidPlane): FloatArray = blurPlane(plane.data, plane.width, plane.height)

    private fun blurChannels(channels: Array<FloatArray>, width: Int, height: Int): Array<FloatArray> =
        Array(3) { channel -> blurPlane(channels[channel], width, height) }

    /** Separable 3-tap [1,2,1]/4 blur with clamped borders. */
    private fun blurPlane(plane: FloatArray, width: Int, height: Int): FloatArray {
        val horizontal = FloatArray(plane.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val left = plane[row + max(0, x - 1)]
                val center = plane[row + x]
                val right = plane[row + min(width - 1, x + 1)]
                horizontal[row + x] = (left + 2f * center + right) * 0.25f
            }
        }
        val vertical = FloatArray(plane.size)
        for (y in 0 until height) {
            val upRow = max(0, y - 1) * width
            val row = y * width
            val downRow = min(height - 1, y + 1) * width
            for (x in 0 until width) {
                vertical[row + x] = (horizontal[upRow + x] + 2f * horizontal[row + x] +
                    horizontal[downRow + x]) * 0.25f
            }
        }
        return vertical
    }

    private fun downsamplePlane(plane: FloatArray, width: Int, height: Int): FloatArray {
        val outWidth = max(1, width / 2)
        val outHeight = max(1, height / 2)
        val out = FloatArray(outWidth * outHeight)
        for (y in 0 until outHeight) {
            for (x in 0 until outWidth) {
                val sx = min(width - 1, x * 2)
                val sy = min(height - 1, y * 2)
                out[y * outWidth + x] = plane[sy * width + sx]
            }
        }
        return out
    }

    private fun upsample(
        planes: Array<FloatArray>,
        fromWidth: Int,
        fromHeight: Int,
        toWidth: Int,
        toHeight: Int,
    ): Array<FloatArray> {
        val result = Array(3) { FloatArray(toWidth * toHeight) }
        if (fromWidth == toWidth && fromHeight == toHeight) {
            for (channel in 0 until 3) planes[channel].copyInto(result[channel])
            return result
        }
        for (y in 0 until toHeight) {
            val sy = min(fromHeight - 1, y / 2)
            for (x in 0 until toWidth) {
                val sx = min(fromWidth - 1, x / 2)
                val sourceIndex = sy * fromWidth + sx
                val outIndex = y * toWidth + x
                result[0][outIndex] = planes[0][sourceIndex]
                result[1][outIndex] = planes[1][sourceIndex]
                result[2][outIndex] = planes[2][sourceIndex]
            }
        }
        return result
    }
}
