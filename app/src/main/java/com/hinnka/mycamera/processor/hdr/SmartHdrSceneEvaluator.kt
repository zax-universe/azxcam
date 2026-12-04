package com.hinnka.mycamera.processor.hdr

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * AUTO HDR scene evaluator (Smart HDR Phase A).
 *
 * Input: a luma histogram (256 bins, values in [0, 255]) of the first frame of a burst,
 * plus the sensor exposure capability expressed as the largest reachable positive/negative
 * EV step. The reachable EV is derived by the caller from ISO/shutter ranges
 * (see `CameraExposureRanges`); the hard bracket limit is +/-2 EV per project spec.
 *
 * Heuristics:
 *  - Scene dynamic range is estimated from the 1st / 99th percentile luma.
 *  - Highlight clipping (bins >= 250 fraction) drives the need for a short (negative EV)
 *    bracket; shadow clipping (bins <= 5 fraction) drives a long (positive EV) bracket.
 *  - High-DR scenes (range > ~9 EV or both ends clipping) get 5 frames, medium 3,
 *    low-DR 1 (no bracketing — fusion degrades to single frame).
 */
internal object SmartHdrSceneEvaluator {

    /** Hard project limit regardless of sensor capability. */
    const val MAX_BRACKET_EV = 2.0f

    const val MIN_FRAMES = 1
    const val MAX_FRAMES = 5
    const val DEFAULT_FRAMES = 3

    private const val HIGHLIGHT_BIN_FLOOR = 250
    private const val SHADOW_BIN_CEILING = 5
    private const val HIGH_DR_EV_THRESHOLD = 9.0f
    private const val MEDIUM_DR_EV_THRESHOLD = 5.0f
    private const val CLIP_FRACTION_TRIGGER = 0.005f

    /** Percentile/histogram-derived statistics of the first frame. */
    data class SceneLumaStats(
        val medianLuma: Float,
        val percentile1: Float,
        val percentile99: Float,
        val shadowClipFraction: Float,
        val highlightClipFraction: Float,
    ) {
        /** Approximate scene dynamic range in EV between p1 and p99. */
        val dynamicRangeEv: Float
            get() {
                if (percentile1 <= 0f || percentile99 <= percentile1) return 0f
                return (ln(percentile99.toDouble() / percentile1.toDouble()) / ln(2.0)).toFloat()
            }

        companion object {
            const val HISTOGRAM_BINS = 256

            /** Build stats from a 256-bin histogram of frame 0 (counts must be >= 0). */
            fun fromHistogram(histogram: LongArray): SceneLumaStats? {
                if (histogram.size != HISTOGRAM_BINS) return null
                val total = histogram.sum()
                if (total <= 0L) return null
                var cumulative = 0L
                var p1 = 0
                var p50 = 0
                var p99 = 0
                var p1Found = false
                for (bin in histogram.indices) {
                    cumulative += histogram[bin]
                    if (!p1Found && cumulative >= total * 0.01) { p1 = bin; p1Found = true }
                    if (cumulative >= total * 0.50) p50 = bin
                    if (cumulative >= total * 0.99) { p99 = bin; break }
                }
                var shadow = 0L
                var highlight = 0L
                for (bin in histogram.indices) {
                    if (bin <= SHADOW_BIN_CEILING) shadow += histogram[bin]
                    if (bin >= HIGHLIGHT_BIN_FLOOR) highlight += histogram[bin]
                }
                return SceneLumaStats(
                    medianLuma = p50 / (HISTOGRAM_BINS - 1).toFloat(),
                    percentile1 = max(p1, 1) / (HISTOGRAM_BINS - 1).toFloat(),
                    percentile99 = max(p99, 1) / (HISTOGRAM_BINS - 1).toFloat(),
                    shadowClipFraction = shadow / total.toFloat(),
                    highlightClipFraction = highlight / total.toFloat(),
                )
            }
        }
    }

    /** Dynamic bracketing decision for one burst. */
    data class SmartHdrBracketPlan(
        val frameCount: Int,
        /** EV offsets relative to the AE base exposure, sorted ascending (short → long). */
        val evOffsets: List<Float>,
        /** True when sensor capability clipped the requested bracket. */
        val capabilityLimited: Boolean,
    )

    fun evaluate(
        stats: SceneLumaStats,
        reachablePositiveEv: Float,
        reachableNegativeEv: Float,
    ): SmartHdrBracketPlan {
        require(reachablePositiveEv >= 0f && reachableNegativeEv >= 0f) {
            "Reachable EV steps must be non-negative"
        }
        val positive = min(MAX_BRACKET_EV, max(0f, reachablePositiveEv))
        val negative = min(MAX_BRACKET_EV, max(0f, reachableNegativeEv))
        var capabilityLimited =
            reachablePositiveEv > MAX_BRACKET_EV || reachableNegativeEv > MAX_BRACKET_EV ||
                positive < reachablePositiveEv || negative < reachableNegativeEv

        val drEv = stats.dynamicRangeEv
        val clipping = stats.shadowClipFraction >= CLIP_FRACTION_TRIGGER ||
            stats.highlightClipFraction >= CLIP_FRACTION_TRIGGER

        val (frames, step) = when {
            drEv >= HIGH_DR_EV_THRESHOLD || (stats.shadowClipFraction >= CLIP_FRACTION_TRIGGER &&
                stats.highlightClipFraction >= CLIP_FRACTION_TRIGGER) -> 5 to 1.5f
            drEv >= MEDIUM_DR_EV_THRESHOLD || clipping -> DEFAULT_FRAMES to 1.0f
            else -> MIN_FRAMES to 0f
        }

        if (frames == MIN_FRAMES) return SmartHdrBracketPlan(1, listOf(0f), false)

        // Build symmetric offsets, then clamp each side to the reachable EV. If a side is
        // fully unusable (0 EV reachable) reduce the frame count so we never capture
        // duplicates of the same exposure.
        val half = frames / 2
        // Clamping to a limited sensor range can collapse several steps onto the same EV
        // (e.g. positive cap 1.0 EV with step 1.5 -> [1.0, 1.0]); keep unique offsets only.
        val longOffsets = (1..half).map { index -> min(positive, step * index) }
            .filter { it > 0f }.distinct()
        val shortOffsets = (half downTo 1).map { index -> -min(negative, step * index) }
            .filter { it < 0f }.distinct()
        val offsets = shortOffsets + listOf(0f) + longOffsets
        if (offsets.size != frames) capabilityLimited = true
        return SmartHdrBracketPlan(offsets.size, offsets.sorted(), capabilityLimited)
    }

    /** Convert an EV offset into a linear exposure multiplier (2^ev). */
    fun exposureMultiplier(ev: Float): Float = 2.0.pow(ev.toDouble()).toFloat()
}
