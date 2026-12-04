package com.hinnka.mycamera.processor.detail

import kotlin.math.max
import kotlin.math.min

/**
 * Per-ISO denoise — bagian dari Detail Enhancement (pass 2 dari pipeline
 * LutImageProcessor.applyLut).
 * =============================================================================
 *
 * URUTAN PASS (dokumentasi pipeline, sama di AdaptiveSharpening.kt):
 *   1. Color science   — NaturalColorScience.applyToRgba16Half()
 *                        (dipanggil SEBELUM uploadImageTextureFromArgb).
 *   2. Chroma/luma NR  — [PerIsoDenoise.apply] (file ini): denoise ringan
 *                        dengan kurva per-ISO; chroma NR lebih agresif
 *                        daripada luma; edge-preserving.
 *   3. Adaptive sharpen— [AdaptiveSharpening.apply]: unsharp mask
 *                        edge-aware, noise tidak diasah.
 *
 * Pure Kotlin float buffer — input RGBA half-float ShortBuffer, format
 * identik dengan pipeline LutImageProcessor.
 */
object PerIsoDenoise {

    /** Parameter denoise per-ISO (preset-ready). */
    data class PerIsoDenoiseParams(
        val enabled: Boolean = true,
        /** ISO di mana kurva mulai naik di atas baseline. */
        val isoKnee: Float = 400f,
        /** ISO maksimum setelah kurva jenuh. */
        val isoMax: Float = 12800f,
        /** Strength dasar chroma NR pada ISO baseline. [0..1] */
        val chromaBaseStrength: Float = 0.25f,
        /** Strength dasar luma NR pada ISO baseline. [0..1] */
        val lumaBaseStrength: Float = 0.12f,
        /** Chroma NR selalu lebih agresif dari luma (bias per-ISO). */
        val chromaBias: Float = 2.0f,
        /** Skala log kurva: strength penuh tercapai ~[isoSaturationLog]. */
        val isoSaturationLog: Float = 3.0f,
        /** Edge-preserving: jarak luma yang dianggap tepi. */
        val edgeThreshold: Float = 0.06f,
        /** Chroma asli pada region berwarna kuat dipertahankan minimal 60%. */
        val chromaFloor: Float = 0.60f,
    ) {
        /**
         * Kurva strength denoise per-ISO (0..1): log growth mulai dari
         * [isoKnee] menuju saturasi di sekitar [isoMax].
         */
        fun strengthForIso(iso: Int): Float {
            if (!enabled || iso <= isoKnee) return 0f
            val isoC = min(iso.toFloat(), isoMax)
            val t = ((ln(isoC) - ln(isoKnee)) / isoSaturationLog).coerceIn(0f, 1f)
            return t
        }
    }

    private fun ln(x: Float): Float = kotlin.math.ln(max(x, 1f))

    /**
     * Denoise ringan per-ISO pada buffer RGBA half-float (in-place).
     * Chroma (Cb/Cr, konversi YCbCr) difilter lebih agresif daripada luma;
     * blending dijaga oleh edge gate berbasis jarak luma agar tepi & tekstur
     * tidak melembut.
     */
    fun apply(
        data: ShortArray,
        width: Int,
        height: Int,
        iso: Int,
        params: PerIsoDenoiseParams = PerIsoDenoiseParams(),
    ) {
        if (!params.enabled) return
        val px = width * height
        if (px == 0 || data.size < px * 4) return

        val base = params.strengthForIso(iso)
        if (base <= 0f) return
        val chromaStrength = (params.chromaBaseStrength + base * params.chromaBias)
            .coerceIn(0f, 0.95f)
        val lumaStrength = (params.lumaBaseStrength + base).coerceIn(0f, 0.70f)
        val edgeT = params.edgeThreshold

        val src = FloatArray(px * 4)
        for (i in 0 until px) {
            src[i * 4] = halfToFloat(data[i * 4])
            src[i * 4 + 1] = halfToFloat(data[i * 4 + 1])
            src[i * 4 + 2] = halfToFloat(data[i * 4 + 2])
            src[i * 4 + 3] = halfToFloat(data[i * 4 + 3])
        }

        val out = FloatArray(px * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                val r = src[idx * 4]; val g = src[idx * 4 + 1]; val b = src[idx * 4 + 2]
                val y0 = 0.299f * r + 0.587f * g + 0.114f * b
                val cbOrig = -0.168736f * r - 0.331264f * g + 0.5f * b
                val crOrig = 0.5f * r - 0.418688f * g - 0.081312f * b

                // Weighted 3x3 blur pada YCbCr, bobot edge-aware: piksel
                // yang jauh secara luma dari pusat (kemungkinan tepi)
                // diberi bobot kecil → preserve edge.
                var cbSum = 0f; var crSum = 0f; var ySum = 0f; var wSum = 0f
                for (dy in -1..1) {
                    val yy = (y + dy).coerceIn(0, height - 1)
                    for (dx in -1..1) {
                        val j = (yy * width + (x + dx).coerceIn(0, width - 1)) * 4
                        val rj = src[j]; val gj = src[j + 1]; val bj = src[j + 2]
                        val yj = 0.299f * rj + 0.587f * gj + 0.114f * bj
                        val dluma = kotlin.math.abs(yj - y0)
                        val w = exp(-dluma / max(edgeT, 1e-4f))
                        cbSum += w * (-0.168736f * rj - 0.331264f * gj + 0.5f * bj)
                        crSum += w * (0.5f * rj - 0.418688f * gj - 0.081312f * bj)
                        ySum += w * yj
                        wSum += w
                    }
                }
                val wInv = 1f / max(wSum, 1e-6f)
                val cbAvg = cbSum * wInv
                val crAvg = crSum * wInv
                val yAvg = ySum * wInv

                // Detail ratio: region ber-detail tinggi mempertahankan
                // luma asli; region homogen diberi NR lebih penuh.
                val detail = kotlin.math.abs(y0 - yAvg)
                val lumaKeep = 1f - (lumaStrength * exp(-detail / max(edgeT * 2f, 1e-4f)))
                    .coerceIn(0f, 1f)
                val chromaKeep = 1f - chromaStrength.coerceIn(0f, 1f)

                val newY = y0 * lumaKeep + yAvg * (1f - lumaKeep)
                val newCb = cbAvg + cbOrig * (1f - chromaKeep)
                val newCr = crAvg + crOrig * (1f - chromaKeep)

                // Chroma floor: jangan matikan warna — saturasi asli pada
                // region berwarna kuat dipertahankan minimal [chromaFloor].
                val chromaOrig = sqrt(cbOrig * cbOrig + crOrig * crOrig)
                val chromaNew = sqrt(newCb * newCb + newCr * newCr)
                val chromaScale = if (chromaNew < 1e-6f) 1f
                else max(chromaNew, chromaOrig * params.chromaFloor) / chromaNew
                val cbF = newCb * chromaScale
                val crF = newCr * chromaScale

                val nr = newY + 1.402f * crF
                val ng = newY - 0.344136f * cbF - 0.714136f * crF
                val nb = newY + 1.772f * cbF

                out[idx * 4] = nr.coerceIn(0f, 1f)
                out[idx * 4 + 1] = ng.coerceIn(0f, 1f)
                out[idx * 4 + 2] = nb.coerceIn(0f, 1f)
                out[idx * 4 + 3] = src[idx * 4 + 3]
            }
        }

        for (i in 0 until px) {
            data[i * 4] = floatToHalf(out[i * 4])
            data[i * 4 + 1] = floatToHalf(out[i * 4 + 1])
            data[i * 4 + 2] = floatToHalf(out[i * 4 + 2])
        }
    }

    // Konversi half-float dipinjam dari NaturalColorScience (sudah ada &
    // teruji di pipeline color science) supaya tidak ada duplikasi bit-manip.
    private fun halfToFloat(h: Short): Float =
        com.hinnka.mycamera.color.NaturalColorScience.halfToFloat(h)
    private fun floatToHalf(f: Float): Short =
        com.hinnka.mycamera.color.NaturalColorScience.floatToHalf(f)

    private fun exp(x: Float): Float = kotlin.math.exp(x)
    private fun sqrt(x: Float): Float = kotlin.math.sqrt(x)
}
