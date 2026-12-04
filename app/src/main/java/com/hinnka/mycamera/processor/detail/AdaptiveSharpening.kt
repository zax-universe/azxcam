package com.hinnka.mycamera.processor.detail

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Adaptive edge-aware sharpening — bagian dari Detail Enhancement
 * (pass 3, pass TERAKHIR sebelum upload LUT di LutImageProcessor.applyLut).
 * =============================================================================
 *
 * URUTAN PASS (dokumentasi pipeline, sama di PerIsoDenoise.kt):
 *   1. Color science   — NaturalColorScience.applyToRgba16Half()
 *                        (dipanggil SEBELUM uploadImageTextureFromArgb).
 *   2. Chroma/luma NR  — PerIsoDenoise.apply(): denoise ringan per-ISO.
 *   3. Adaptive sharpen— [apply] (file ini): unsharp mask edge-aware;
 *                        noise tidak diasah.
 *
 * CARA KERJA
 * ----------
 * - Radius unsharp & amount adaptif terhadap noise level (estimasi dari
 *   ISO/sensitivity metadata via [estimateNoiseSigma]): ISO tinggi → radius
 *   lebih besar + amount lebih rendah, sehingga noise tidak ikut diasah.
 * - Edge gate berbasis gradient magnitude (Sobel ringan 4-neighbour) dengan
 *   threshold adaptif: gate = base + sigma * noiseScale. Piksel di bawah
 *   gate dianggap noise dan tidak diasah.
 * - Variance lokal (kontras blur-vs-original) menambah amount pada region
 *   ber-detail tinggi (tekstur mendapat boost, area datar tidak).
 * - Overshoot guard mencegah halo pada tepi keras.
 *
 * Pure Kotlin float buffer — input RGBA half-float ShortBuffer, format
 * identik dengan pipeline LutImageProcessor.
 */
object AdaptiveSharpening {

    /** Parameter sharpening adaptif (preset-ready). */
    data class AdaptiveSharpenParams(
        val enabled: Boolean = true,
        /** Unsharp radius minimum (ISO rendah, noise rendah). Piksel. */
        val minRadiusPx: Int = 1,
        /** Unsharp radius maximum (ISO tinggi). Piksel. */
        val maxRadiusPx: Int = 3,
        /** Amount minimum pada scene bersih. [0..2] */
        val minAmount: Float = 0.55f,
        /** Amount maximum — di-scale turun oleh noise level. [0..2] */
        val maxAmount: Float = 1.20f,
        /**
         * Gradient gate: piksel dengan |grad| di bawah threshold dianggap
         * noise dan tidak diasah. Skala basis [0..1].
         */
        val edgeGateBase: Float = 0.030f,
        /** Threshold edge naik proporsional dengan noise sigma ini. */
        val edgeGateNoiseScale: Float = 2.5f,
        /** Variance lokal tinggi (tekstur/detail) menambah amount. [0..1] */
        val localVarianceBoost: Float = 0.35f,
        /** Guard halo: overshoot maksimum relatif terhadap kontras lokal. */
        val overshootLimit: Float = 0.35f,
    )

    /**
     * Estimasi sigma noise (0..1 domain sRGB) dari ISO/sensitivity metadata
     * (mis. CaptureResult.SENSOR_SENSITIVITY). Model log-linear praktis.
     */
    fun estimateNoiseSigma(isoOrSensitivity: Int): Float {
        val iso = max(isoOrSensitivity, 50).toFloat()
        // ln(50)≈3.9 .. ln(25600)≈10.1 → sigma 0.004 .. 0.045
        val t = ((ln(iso) - 3.9f) / (10.1f - 3.9f)).coerceIn(0f, 1f)
        return 0.004f + 0.041f * t * t
    }

    /**
     * Unsharp mask edge-aware pada buffer RGBA half-float (in-place).
     * Amount sharpening diterapkan sebagai per-channel scale dari luminance
     * sehingga hue tidak bergeser.
     */
    fun apply(
        data: ShortArray,
        width: Int,
        height: Int,
        iso: Int,
        params: AdaptiveSharpenParams = AdaptiveSharpenParams(),
    ) {
        if (!params.enabled) return
        val px = width * height
        if (px == 0 || data.size < px * 4) return

        val sigma = estimateNoiseSigma(iso)
        // ISO tinggi → radius lebih besar (sharpen halus, bukan halation
        // noise) dan amount lebih rendah (noise tidak ikut diasah).
        val radius = (params.minRadiusPx +
            ((params.maxRadiusPx - params.minRadiusPx).toFloat() * sigma / 0.045f))
            .toInt().coerceIn(params.minRadiusPx, params.maxRadiusPx)
        val noiseDamp = (1f - sigma / 0.06f).coerceIn(0.25f, 1f)
        val gateT = params.edgeGateBase + sigma * params.edgeGateNoiseScale

        val src = FloatArray(px * 3)
        for (i in 0 until px) {
            src[i * 3] = halfToFloat(data[i * 4])
            src[i * 3 + 1] = halfToFloat(data[i * 4 + 1])
            src[i * 3 + 2] = halfToFloat(data[i * 4 + 2])
        }

        val luma = FloatArray(px)
        for (i in 0 until px) {
            luma[i] = 0.299f * src[i * 3] + 0.587f * src[i * 3 + 1] + 0.114f * src[i * 3 + 2]
        }
        val blurred = boxBlurLuma(luma, width, height, radius)

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                val y0 = luma[idx]

                // Gradient magnitude lokal (Sobel ringan 4-neighbour).
                val gx = (luma[at(x + 1, y, width, height)] - luma[at(x - 1, y, width, height)]) * 0.5f
                val gy = (luma[at(x, y + 1, width, height)] - luma[at(x, y - 1, width, height)]) * 0.5f
                val grad = sqrt(gx * gx + gy * gy)

                // Edge gate adaptif: di bawah threshold → kemungkinan noise,
                // tidak diasah.
                val edgeGate = if (grad < gateT) 0f
                else ((grad - gateT) / max(gateT, 1e-4f)).coerceIn(0f, 1f)

                // Variance lokal → scene ber-detail mendapat boost kecil.
                val detailDiff = y0 - blurred[idx]
                val localVar = detailDiff * detailDiff
                val varBoost = 1f + params.localVarianceBoost * localVar.coerceAtMost(0.04f) / 0.04f

                val amount = (params.minAmount +
                    (params.maxAmount - params.minAmount) * edgeGate * noiseDamp) * varBoost

                var sharpened = y0 + amount * detailDiff

                // Overshoot guard: batasi overshoot relatif terhadap kontras
                // lokal untuk mencegah halo pada tepi keras.
                val localContrast = max(
                    abs(luma[at(x + 1, y, width, height)] - y0),
                    abs(luma[at(x, y + 1, width, height)] - y0),
                )
                val overshoot = params.overshootLimit * max(localContrast, gateT)
                sharpened = sharpened.coerceIn(
                    min(y0, blurred[idx]) - overshoot,
                    max(y0, blurred[idx]) + overshoot,
                )

                // Delta diterapkan sebagai per-channel scale dari luminance
                // (hue-preserving), dengan damping di highlight penuh agar
                // tidak clipping.
                val delta = (sharpened - y0).coerceIn(-0.15f, 0.15f)
                val damped = if (y0 > 0.95f) delta * ((1f - y0) / 0.05f).coerceIn(0f, 1f) else delta
                val scale = (y0 + damped) / max(y0, 1e-3f)

                for (c in 0 until 3) {
                    data[idx * 4 + c] = floatToHalf((src[idx * 3 + c] * scale).coerceIn(0f, 1f))
                }
            }
        }
    }

    private fun at(x: Int, y: Int, w: Int, h: Int): Int =
        (y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1))

    private fun boxBlurLuma(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        val div = 2 * r + 1
        for (y in 0 until h) {
            var sum = 0f
            val row = y * w
            for (dx in -r..r) sum += src[row + dx.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = sum / div
                sum += src[row + (x + r + 1).coerceIn(0, w - 1)] -
                    src[row + (x - r).coerceIn(0, w - 1)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (dy in -r..r) sum += tmp[dy.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / div
                sum += tmp[(y + r + 1).coerceIn(0, h - 1) * w + x] -
                    tmp[(y - r).coerceIn(0, h - 1) * w + x]
            }
        }
        return out
    }

    // Konversi half-float dipinjam dari NaturalColorScience (sudah ada &
    // teruji di pipeline color science) supaya tidak ada duplikasi bit-manip.
    private fun halfToFloat(h: Short): Float =
        com.hinnka.mycamera.color.NaturalColorScience.halfToFloat(h)
    private fun floatToHalf(f: Float): Short =
        com.hinnka.mycamera.color.NaturalColorScience.floatToHalf(f)
}
