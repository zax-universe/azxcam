package com.hinnka.mycamera.raw

import com.hinnka.mycamera.processor.DenoiseStrength
import com.hinnka.mycamera.processor.AzxDenoiseFrequencyResponse
import com.hinnka.mycamera.processor.AzxDenoiseTuning
import com.hinnka.mycamera.processor.AzxPyramidScales

/**
 * Capture-time multipliers on the HDR+ denoise tuning. Unity keeps the native model
 * amplitude of the selected noise model. Profile coefficients and Azx core tuning
 * are applied independently of these capture-time user-strength multipliers.
 */
object RawDenoiseDefaults {
    const val RAW_MAX_LUMA_STRENGTH = 1.0f
    const val RAW_MAX_CHROMA_STRENGTH = 1.0f

    fun normalize(value: Float): Float = DenoiseStrength.clamp(value)
}

/** Baseline for single-image RAW and bitmap adjustments using the stock denoise assets. */
internal object SingleImageDenoiseTuning {
    const val DEFAULT_LUMA_STRENGTH = 1f
    const val DEFAULT_CHROMA_STRENGTH = 1f
    const val NOISE_SPECTRUM_SEED = 1f
    const val MISSING_REFERENCE_SIGNAL = 0.18f
    const val CHROMA_MEDIAN_FILTER_TYPE = AzxDenoiseTuning.CHROMA_MEDIAN_DUAL_3_POINT
    val frequencyResponse = AzxDenoiseFrequencyResponse.DEFAULT
    val lumaStrengthScale = AzxPyramidScales.uniform(0.3125f)
    val lumaReconstructionBlendScale = AzxPyramidScales.uniform(0.125f)
    val lumaOutlierDistanceScale = AzxPyramidScales.uniform(0.8125f)
    val chromaStrengthScale = AzxPyramidScales.uniform(0.125f)
}
