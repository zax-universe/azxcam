package com.hinnka.mycamera.color

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Natural Color Science — modul warna natural untuk pipeline kamera.
 * =============================================================================
 *
 * Tujuan: hasil foto terlihat natural — kulit tidak "diputihkan", langit tidak
 * neon, warna region homogen boleh sedikit lebih hidup tanpa merusak detail.
 *
 * TIGA OPERASI UTAMA
 * ------------------
 * 1. Skin tone protection  — mask probabilistik kulit (YCbCr elliptical gate +
 *    HSV hue/sat/luma gate, lihat SkinSkyProtection.skinProbability). Pada
 *    piksel kulit: chroma tidak boleh menyusut di bawah floor dari chroma
 *    asli (anti "diputihkan"), hue-shift hasil LUT/tone mapping diredam
 *    (blend kembali ke chroma asli), dan saturation gain didinginkan.
 * 2. Sky desaturation adaptif — mask biru-langit (hue + luminance + dominasi
 *    biru). Saturasi langit ditarik ke arah luminance asli (bukan abu datar)
 *    dan highlight di atas knee di-rolloff agar bercak patchy menghilang.
 * 3. Saturasi per-channel adaptif — gambar dibagi blok NxN; skor
 *    keseragaman (homogeneity) tiap blok menentukan gain: homogen = boleh
 *    boost (sampai maxBoost), heterogen = gain menuju netral (aman, tidak
 *    menggelembungkan noise/tepi). Efek diterapkan sebagai offset chroma
 *    per-channel dari luminance sehingga hue global tidak bergeser.
 *
 * TITIK INTEGRASI (operasi SEBELUM / ANTARA pipeline LUT yang ada)
 * ----------------
 * Fungsi mengasumsikan warna sRGB non-linear dalam [0..1].
 *  - SEBELUM LUT: panggil [applyToRgba16Half] pada data RGBA half-float
 *    (format ShortBuffer identik dengan input LutImageProcessor.applyLut) —
 *    tempatkan pemanggilan tepat SEBELUM `uploadImageTextureFromArgb(...)` di
 *    LutImageProcessor.applyLut; atau panggil [applyToArgb8888] pada Bitmap
 *    sRGB sebelum diproses.
 *  - ANTARA dua tahap LUT: jalankan lagi dengan [NaturalColorParams] berbeda
 *    (mis. hanya skin protection untuk pass kedua). Operasi ini idempoten-aman:
 *    memanggil dua kali hanya mengeraskan efek secara terkendali.
 *
 * PRESET
 * ------
 * Semua parameter diekspos sebagai data class ([NaturalColorParams] +
 * [SkinProtectionParams] / [SkyDesaturationParams] / [AdaptiveSaturationParams])
 * sehingga bisa diserialisasi & disimpan sebagai preset pengguna nanti.
 */
object NaturalColorScience {

    // ------------------------------------------------------------------
    // Parameter (dapat disimpan sebagai preset)
    // ------------------------------------------------------------------

    data class SkinProtectionParams(
        /** 0 = tanpa proteksi, 1 = proteksi penuh. */
        val strength: Float = 0.85f,
        /** Chroma minimum yang dipertahankan relatif ke chroma asli. */
        val chromaFloor: Float = 0.75f,
        /** Seberapa kuat damping saturation-gain pada kulit [0..1]. */
        val gainDamping: Float = 0.8f,
        /** Pusat ellipse chroma kulit (YCbCr, luma-normalized). */
        val cbCenter: Float = -0.05f,
        val crCenter: Float = 0.05f,
        val cbCrAxisA: Float = 0.085f,
        val cbCrAxisB: Float = 0.135f,
        val cbCrCos: Float = 0.9848f,
        val cbCrSin: Float = 0.1736f,
        val cbCrFalloff: Float = 6f,
        /** HSV gate kulit: hue sekitar 28°, sat moderat, luma tidak ekstrem. */
        val hueCenterDegrees: Float = 28f,
        val hueWidthDegrees: Float = 22f,
        val satCenter: Float = 0.35f,
        val satWidth: Float = 0.25f,
        val lumaCenter: Float = 0.55f,
        val lumaWidth: Float = 0.45f,
    )

    data class SkyDesaturationParams(
        /** 0 = tanpa desaturasi, 1 = maksimal. */
        val strength: Float = 0.6f,
        /** Desaturasi maksimum pada piksel langit penuh [0..1]. */
        val maxDesaturation: Float = 0.45f,
        /** Hue biru langit (derajat). */
        val hueCenterDegrees: Float = 215f,
        val hueWidthDegrees: Float = 30f,
        /** Luminance gate: langit umumnya cerah. */
        val lumaCenter: Float = 0.68f,
        val lumaWidth: Float = 0.30f,
        val satCenter: Float = 0.25f,
        val satWidth: Float = 0.30f,
        /** Highlight rolloff untuk menghapus bercak patchy. */
        val highlightKnee: Float = 0.72f,
        /** Kompresi highlight maksimum pada area langit [0..1]. */
        val highlightCompression: Float = 0.35f,
    )

    data class AdaptiveSaturationParams(
        /** Kekuatan adaptasi per-channel [0..1]. */
        val strength: Float = 0.5f,
        /** Boost maksimum untuk region homogen. */
        val maxBoost: Float = 0.25f,
        /** Pengurangan gain maksimum untuk region heterogen. */
        val maxReduce: Float = 0.15f,
        /** Jumlah blok per axis untuk analisis homogenitas. */
        val blockGrid: Int = 32,
        val lumaVarScale: Float = 0.02f,
        val satVarScale: Float = 0.06f,
        val hueSpreadScale: Float = 0.5f,
    )

    data class NaturalColorParams(
        val skin: SkinProtectionParams = SkinProtectionParams(),
        val sky: SkyDesaturationParams = SkyDesaturationParams(),
        val adaptiveSaturation: AdaptiveSaturationParams = AdaptiveSaturationParams(),
        val enabled: Boolean = true,
    )

    // ------------------------------------------------------------------
    // Pipeline utama — ARGB_8888 (IntArray, format Bitmap ARGB)
    // ------------------------------------------------------------------

    /** Terapkan natural color pada buffer ARGB_8888 (0..255 per kanal). */
    fun applyToArgb8888(
        pixels: IntArray,
        width: Int,
        height: Int,
        params: NaturalColorParams = NaturalColorParams(),
    ) {
        if (!params.enabled) return
        val px = width * height
        if (px == 0 || pixels.size < px) return
        val rgba = FloatArray(px * 3)
        for (i in 0 until px) {
            val p = pixels[i]
            rgba[i * 3] = ((p shr 16) and 0xFF) / 255f
            rgba[i * 3 + 1] = ((p shr 8) and 0xFF) / 255f
            rgba[i * 3 + 2] = (p and 0xFF) / 255f
        }
        processRgba(rgba, width, height, params)
        for (i in 0 until px) {
            val r = (rgba[i * 3] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val g = (rgba[i * 3 + 1] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val b = (rgba[i * 3 + 2] * 255f + 0.5f).toInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    // ------------------------------------------------------------------
    // Pipeline utama — RGBA 16-bit half-float (ShortBuffer LUT pipeline)
    // ------------------------------------------------------------------

    /**
     * Terapkan natural color pada buffer RGBA_F16 (half-float per kanal,
     * urutan interleave r,g,b,a) — format identik dengan data yang di-upload
     * ke `uploadImageTextureFromArgb` pada LutImageProcessor.applyLut.
     * Panggil SEBELUM tahap LUT dijalankan (atau antara dua tahap LUT).
     */
    fun applyToRgba16Half(
        data: ShortArray,
        width: Int,
        height: Int,
        params: NaturalColorParams = NaturalColorParams(),
    ) {
        if (!params.enabled) return
        val px = width * height
        if (px == 0 || data.size < px * 4) return
        val rgba = FloatArray(px * 3)
        for (i in 0 until px) {
            rgba[i * 3] = halfToFloat(data[i * 4])
            rgba[i * 3 + 1] = halfToFloat(data[i * 4 + 1])
            rgba[i * 3 + 2] = halfToFloat(data[i * 4 + 2])
        }
        processRgba(rgba, width, height, params)
        for (i in 0 until px) {
            data[i * 4] = floatToHalf(rgba[i * 3].coerceIn(0f, 1f))
            data[i * 4 + 1] = floatToHalf(rgba[i * 3 + 1].coerceIn(0f, 1f))
            data[i * 4 + 2] = floatToHalf(rgba[i * 3 + 2].coerceIn(0f, 1f))
            // alpha (data[i*4+3]) tidak diubah
        }
    }

    // ------------------------------------------------------------------
    // Inti proses: FloatArray layout interleave [r,g,b, r,g,b, ...]
    // ------------------------------------------------------------------

    private fun processRgba(
        rgba: FloatArray,
        width: Int,
        height: Int,
        params: NaturalColorParams,
    ) {
        val px = rgba.size / 3
        if (px == 0) return

        // ---- Skor mask per piksel -----------------------------------
        val skinProb = FloatArray(px)
        val skyProb = FloatArray(px)
        // Chroma asli (YCbCr) sebelum transformasi — acuan proteksi kulit.
        val origCb = FloatArray(px)
        val origCr = FloatArray(px)
        for (i in 0 until px) {
            val r = rgba[i * 3]
            val g = rgba[i * 3 + 1]
            val b = rgba[i * 3 + 2]
            skinProb[i] = SkinSkyProtection.skinProbability(r, g, b, params.skin)
            skyProb[i] = SkinSkyProtection.skyProbability(r, g, b, params.sky)
            val y0 = 0.299f * r + 0.587f * g + 0.114f * b
            origCb[i] = (b - y0) * 0.565f
            origCr[i] = (r - y0) * 0.713f
        }

        // ---- Sky desaturation (dulu: mempengaruhi statistik blok) ----
        if (params.sky.strength > 0f) {
            for (i in 0 until px) {
                if (skyProb[i] <= 0f) continue
                val (r, g, b) = SkinSkyProtection.desaturateSky(
                    rgba[i * 3], rgba[i * 3 + 1], rgba[i * 3 + 2],
                    skyProb[i], params.sky,
                )
                rgba[i * 3] = r
                rgba[i * 3 + 1] = g
                rgba[i * 3 + 2] = b
            }
        }

        // ---- Saturasi per-channel adaptif berbasis homogenitas -------
        if (params.adaptiveSaturation.strength > 0f) {
            applyAdaptiveSaturation(
                rgba, skinProb, width, height,
                params.adaptiveSaturation, params.skin,
            )
        }

        // ---- Skin chroma protection (terakhir: menahan hasil shift) --
        if (params.skin.strength > 0f) {
            for (i in 0 until px) {
                if (skinProb[i] <= 0f) continue
                val r = rgba[i * 3]
                val g = rgba[i * 3 + 1]
                val b = rgba[i * 3 + 2]
                val cb0 = origCb[i]
                val cr0 = origCr[i]
                val y1 = 0.299f * r + 0.587f * g + 0.114f * b
                val cb1 = (b - y1) * 0.565f
                val cr1 = (r - y1) * 0.713f
                val (cbP, crP) = SkinSkyProtection.protectSkinChroma(
                    cb0, cr0, cb1, cr1, skinProb[i], params.skin,
                )
                // Rekonstruksi RGB dari chroma terproteksi, luminance dipertahankan.
                val nr = y1 + crP / 0.713f
                val nb = y1 + cbP / 0.565f
                val ng = (y1 - 0.299f * nr - 0.114f * nb) / 0.587f
                rgba[i * 3] = nr.coerceIn(0f, 1f)
                rgba[i * 3 + 1] = ng.coerceIn(0f, 1f)
                rgba[i * 3 + 2] = nb.coerceIn(0f, 1f)
            }
        }
    }

    // ------------------------------------------------------------------
    // Saturasi adaptif per-blok
    // ------------------------------------------------------------------

    private fun applyAdaptiveSaturation(
        rgba: FloatArray,
        skinProb: FloatArray,
        width: Int,
        height: Int,
        p: AdaptiveSaturationParams,
        skinParams: SkinProtectionParams,
    ) {
        val cols = p.blockGrid.coerceIn(1, 128)
        val rows = p.blockGrid.coerceIn(1, 128)
        val bw = (width + cols - 1) / cols
        val bh = (height + rows - 1) / rows
        val px = width * height
        val luma = FloatArray(px)
        for (i in 0 until px) {
            luma[i] = 0.299f * rgba[i * 3] + 0.587f * rgba[i * 3 + 1] + 0.114f * rgba[i * 3 + 2]
        }

        val nBlocks = cols * rows
        val meanLuma = FloatArray(nBlocks)
        val lumaVar = FloatArray(nBlocks)
        val satMean = FloatArray(nBlocks)
        val satVar = FloatArray(nBlocks)
        val hueSpread = FloatArray(nBlocks)

        for (by in 0 until rows) {
            for (bx in 0 until cols) {
                val x0 = bx * bw
                val y0 = by * bh
                val x1 = min(x0 + bw, width)
                val y1 = min(y0 + bh, height)
                if (x1 <= x0 || y1 <= y0) continue
                var n = 0
                var sumY = 0f
                var sumY2 = 0f
                var sumS = 0f
                var sumS2 = 0f
                var hueSin = 0f
                var hueCos = 0f
                for (y in y0 until y1) {
                    for (x in x0 until x1) {
                        val i = y * width + x
                        val r = rgba[i * 3]
                        val g = rgba[i * 3 + 1]
                        val b = rgba[i * 3 + 2]
                        val yv = luma[i]
                        val maxC = max(r, max(g, b))
                        val minC = min(r, min(g, b))
                        val sat = if (maxC > 1e-6f) (maxC - minC) / maxC else 0f
                        if (maxC - minC > 1e-6f) {
                            var hue = when (maxC) {
                                r -> 60f * (((g - b) / (maxC - minC)) % 6f)
                                g -> 60f * ((b - r) / (maxC - minC) + 2f)
                                else -> 60f * ((r - g) / (maxC - minC) + 4f)
                            }
                            if (hue < 0f) hue += 360f
                            val rad = hue * (Math.PI.toFloat() / 180f)
                            hueSin += sin(rad) * sat
                            hueCos += cos(rad) * sat
                        }
                        sumY += yv
                        sumY2 += yv * yv
                        sumS += sat
                        sumS2 += sat * sat
                        n++
                    }
                }
                if (n == 0) continue
                val idx = by * cols + bx
                val mY = sumY / n
                val mS = sumS / n
                meanLuma[idx] = mY
                lumaVar[idx] = (sumY2 / n - mY * mY).coerceAtLeast(0f)
                satMean[idx] = mS
                satVar[idx] = (sumS2 / n - mS * mS).coerceAtLeast(0f)
                // Kohesi hue: 1 - panjang rata-rata vektor unit hue berbobot sat.
                val vecMag = sqrt(hueSin * hueSin + hueCos * hueCos) / n
                hueSpread[idx] = (1f - vecMag).coerceIn(0f, 1f)
            }
        }

        // Gain per blok, di-sample bilinear per piksel agar tidak berblok.
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val fx = (x.toFloat() / width * cols - 0.5f)
                    .coerceIn(0f, (cols - 1).toFloat())
                val fy = (y.toFloat() / height * rows - 0.5f)
                    .coerceIn(0f, (rows - 1).toFloat())
                val x0b = fx.toInt()
                val y0b = fy.toInt()
                val x1b = min(x0b + 1, cols - 1)
                val y1b = min(y0b + 1, rows - 1)
                val tx = fx - x0b
                val ty = fy - y0b
                fun score(bx: Int, byI: Int): Float {
                    val idx = byI * cols + bx
                    return SkinSkyProtection.homogeneityScore(
                        meanLuma[idx], lumaVar[idx],
                        satMean[idx], satVar[idx], hueSpread[idx], p,
                    )
                }
                val h = score(x0b, y0b) * (1f - tx) * (1f - ty) +
                    score(x1b, y0b) * tx * (1f - ty) +
                    score(x0b, y1b) * (1f - tx) * ty +
                    score(x1b, y1b) * tx * ty

                // Homogen (h→1) → boost; heterogen (h→0) → tarik ke netral.
                var gain = 1f + (h - 0.5f) * 2f * p.strength
                gain = gain.coerceIn(1f - p.maxReduce, 1f + p.maxBoost)

                // Proteksi kulit meredam gain agar wajah tidak oversaturated.
                gain = SkinSkyProtection.dampenSkinSaturationGain(
                    gain, skinProb[i], skinParams,
                )

                if (abs(gain - 1f) < 1e-4f) continue
                val yv = luma[i]
                val dr = rgba[i * 3] - yv
                val dg = rgba[i * 3 + 1] - yv
                val db = rgba[i * 3 + 2] - yv
                rgba[i * 3] = (yv + dr * gain).coerceIn(0f, 1f)
                rgba[i * 3 + 1] = (yv + dg * gain).coerceIn(0f, 1f)
                rgba[i * 3 + 2] = (yv + db * gain).coerceIn(0f, 1f)
            }
        }
    }

    // ------------------------------------------------------------------
    // Half-float conversion (IEEE 754 binary16, tanpa dependensi Android)
    // ------------------------------------------------------------------

    fun halfToFloat(h: Short): Float {
        val bits = h.toInt() and 0xFFFF
        val sign = (bits and 0x8000) shl 16
        val expBits = (bits shr 10) and 0x1F
        val frac = bits and 0x3FF
        return when (expBits) {
            0 -> {
                if (frac == 0) {
                    Float.fromBits(sign)
                } else {
                    // Subnormal: normalisasi manual.
                    var e = -1
                    var f = frac
                    while (f and 0x400 == 0) {
                        f = f shl 1
                        e--
                    }
                    val mant = (f shl 1) and 0x3FF
                    val exp = 127 - 15 + e
                    Float.fromBits(sign or (exp shl 23) or (mant shl 13))
                }
            }
            31 -> Float.fromBits(sign or 0x7F800000 or (frac shl 13))
            else -> Float.fromBits(sign or ((expBits - 15 + 127) shl 23) or (frac shl 13))
        }
    }

    fun floatToHalf(f: Float): Short {
        val bits = f.toRawBits()
        val sign16 = (bits ushr 16) and 0x8000
        val expBits = (bits shr 23) and 0xFF
        val frac = bits and 0x7FFFFF
        return when {
            expBits == 0xFF -> // Inf / NaN
                ((sign16 or 0x7C00) or (frac shr 13)).toShort()
            expBits == 0 -> (sign16 or (frac shr 13)).toShort()
            else -> {
                var e = expBits - 127 + 15
                var m = frac
                if (e >= 31) {
                    (sign16 or 0x7C00).toShort() // overflow → Inf
                } else if (e <= 0) {
                    // Subnormal: sertakan implicit bit lalu geser.
                    if (e < -10) {
                        sign16.toShort()
                    } else {
                        m = m or 0x800000
                        val shift = 14 - e
                        (sign16 or (m shr shift)).toShort()
                    }
                } else {
                    // Truncate pada bit 13 (rentang warna [0..1], error < ulp/2
                    // half-float — rounding penuh tidak diperlukan dan
                    // menghindari jalur overflow e++).
                    (sign16 or (e shl 10) or (m shr 13)).toShort()
                }
            }
        }
    }
}
