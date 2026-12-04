package com.hinnka.mycamera.processor.detail

/**
 * Parameter gabungan Detail Enhancement untuk seluruh pass pipeline
 * (preset-ready, dapat diserialisasi sebagai preset pengguna nanti).
 *
 * Urutan pass di LutImageProcessor.applyLut (dokumentasi lengkap di header
 * [PerIsoDenoise] dan [AdaptiveSharpening]):
 *   1. Color science    — NaturalColorScience.applyToRgba16Half()
 *                         (hook milik modul color/, parameter terpisah
 *                         NaturalColorParams di sana).
 *   2. Chroma/luma NR   — PerIsoDenoise.apply  ([denoise]).
 *   3. Adaptive sharpen — AdaptiveSharpening.apply ([sharpening]).
 */
data class DetailEnhanceParams(
    /** Master switch pass 2 & 3 (color science punya flag sendiri). */
    val enabled: Boolean = true,
    /** Parameter denoise per-ISO. */
    val denoise: PerIsoDenoise.PerIsoDenoiseParams = PerIsoDenoise.PerIsoDenoiseParams(),
    /** Parameter sharpening adaptif. */
    val sharpening: AdaptiveSharpening.AdaptiveSharpenParams =
        AdaptiveSharpening.AdaptiveSharpenParams(),
)
