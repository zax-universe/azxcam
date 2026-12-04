package com.hinnka.mycamera.color

import com.hinnka.mycamera.color.NaturalColorScience.AdaptiveSaturationParams
import com.hinnka.mycamera.color.NaturalColorScience.SkinProtectionParams
import com.hinnka.mycamera.color.NaturalColorScience.SkyDesaturationParams
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Mask & protection primitives for Natural Color Science.
 *
 * Semua fungsi bekerja pada warna sRGB non-linear dalam rentang [0, 1] (atau
 * [-0.5, 0.5] untuk chroma) supaya bisa dipakai sebelum / di antara tahap LUT
 * pipeline yang ada (lihat NaturalColorScience untuk titik integrasi).
 *
 * Kepemilikan: file baru modul color — tidak menyentuh CameraScreen / cpp / res.
 */
object SkinSkyProtection {

    // ---------------------------------------------------------------------
    // Skin detection (YCbCr chroma gate + HSV hue/sat gate, digabung)
    // ---------------------------------------------------------------------

    /** Probabilitas piksel adalah kulit, [0..1]. */
    fun skinProbability(
        r: Float,
        g: Float,
        b: Float,
        skin: SkinProtectionParams,
    ): Float {
        val y = 0.299f * r + 0.587f * g + 0.114f * b
        val cb = (b - y) * 0.565f
        val cr = (r - y) * 0.713f

        // Gate chroma YCbCr (elliptical boundary model, klasik Hsu et al.)
        val cbx = cb - skin.cbCenter
        val cry = cr - skin.crCenter
        val cosA = skin.cbCrCos
        val sinA = skin.cbCrSin
        val ecx = cbx * cosA + cry * sinA
        val ecy = -cbx * sinA + cry * cosA
        val ellipse =
            (ecx * ecx) / (skin.cbCrAxisA * skin.cbCrAxisA) +
                (ecy * ecy) / (skin.cbCrAxisB * skin.cbCrAxisB)
        val chromaScore = exp(-ellipse * skin.cbCrFalloff)

        // Gate hue/sat HSV: hue kulit sekitar 10..50 derajat, sat moderat.
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        var hue = 0f
        if (delta > 1e-6f) {
            hue = when (maxC) {
                r -> 60f * (((g - b) / delta) % 6f)
                g -> 60f * ((b - r) / delta + 2f)
                else -> 60f * ((r - g) / delta + 4f)
            }
            if (hue < 0f) hue += 360f
        }
        val sat = if (maxC > 1e-6f) delta / maxC else 0f
        val hueDist = abs(hue - skin.hueCenterDegrees)
        val hueWrapped = min(hueDist, 360f - hueDist)
        val hueScore = exp(
            -(hueWrapped * hueWrapped) / (skin.hueWidthDegrees * skin.hueWidthDegrees),
        )
        val satScore = exp(
            -((sat - skin.satCenter).let { it * it }) / (skin.satWidth * skin.satWidth),
        )
        // Kulit harus cukup terang: highlight gelap / shadow pekat tidak diproteksi.
        val lumaScore = exp(
            -((y - skin.lumaCenter).let { it * it }) / (skin.lumaWidth * skin.lumaWidth),
        )

        return chromaScore * hueScore * satScore * lumaScore
    }

    /**
     * Batasi pergeseran chroma pada piksel kulit: chroma baru tidak boleh
     * menyusut lebih dari [params.chromaFloor]× chroma asli, dan perubahan
     * arah hue diredam — mencegah kulit "diputihkan" oleh LUT / tone mapping.
     *
     * @param original chroma (cb, cr) sebelum transformasi
     * @param transformed chroma hasil LUT / tone mapping
     * @param skinProb probabilitas kulit [0..1]
     * @return chroma yang sudah diproteksi
     */
    fun protectSkinChroma(
        cb: Float,
        cr: Float,
        transformedCb: Float,
        transformedCr: Float,
        skinProb: Float,
        params: SkinProtectionParams,
    ): Pair<Float, Float> {
        if (skinProb <= 0f) return transformedCb to transformedCr
        val w = skinProb * params.strength
        val floor = params.chromaFloor

        // Magnitudo chroma asli tidak boleh jatuh di bawah floor (anti-putih).
        val origMag = kotlin.math.sqrt(cb * cb + cr * cr)
        val newMag = kotlin.math.sqrt(
            transformedCb * transformedCb + transformedCr * transformedCr,
        )
        val minMag = origMag * floor
        var outCb = transformedCb
        var outCr = transformedCr
        if (newMag < minMag && newMag > 1e-6f) {
            val scale = minMag / newMag
            outCb *= scale
            outCr *= scale
        } else if (newMag < minMag) {
            // Chroma asli ~0 (piksel putih murni): jangan dibiarkan mati total.
            outCb += cb * (minMag - newMag)
            outCr += cr * (minMag - newMag)
        }

        // Blend ke arah chroma asli sebesar w — menahan hue-shift LUT pada kulit.
        outCb = outCb * (1f - w) + cb * w
        outCr = outCr * (1f - w) + cr * w
        return outCb to outCr
    }

    /** Redam boost saturation pada kulit; kembalikan gain efektif. */
    fun dampenSkinSaturationGain(gain: Float, skinProb: Float, params: SkinProtectionParams): Float {
        val w = skinProb * params.strength
        return gain + (1f - gain) * w * params.gainDamping
    }

    // ---------------------------------------------------------------------
    // Sky detection (hue biru + luminance tinggi)
    // ---------------------------------------------------------------------

    /** Probabilitas piksel adalah langit, [0..1]. */
    fun skyProbability(
        r: Float,
        g: Float,
        b: Float,
        sky: SkyDesaturationParams,
    ): Float {
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        if (delta <= 1e-6f) return 0f
        var hue = when (maxC) {
            r -> 60f * (((g - b) / delta) % 6f)
            g -> 60f * ((b - r) / delta + 2f)
            else -> 60f * ((r - g) / delta + 4f)
        }
        if (hue < 0f) hue += 360f
        val sat = delta / maxC

        // Gate hue biru (default 190..240 derajat, gaussian di center).
        val hueDist = abs(hue - sky.hueCenterDegrees)
        val hueWrapped = min(hueDist, 360f - hueDist)
        val hueScore = exp(
            -(hueWrapped * hueWrapped) / (sky.hueWidthDegrees * sky.hueWidthDegrees),
        )

        // Gate luminance: hanya area cerah (langit), bukan benda biru gelap.
        val luma = 0.299f * r + 0.587f * g + 0.114f * b
        val lumaScore = exp(
            -((luma - sky.lumaCenter).let { it * it }) / (sky.lumaWidth * sky.lumaWidth),
        )

        // Gate sat rendah-menengah: langit pekat neon justru perlu diturunkan,
        // jadi skor saturasi dibuat lebar.
        val satScore = exp(
            -((sat - sky.satCenter).let { it * it }) / (sky.satWidth * sky.satWidth),
        )

        // Dominasi biru: b harus jelas menang atas r (bukan magenta/abu).
        val dominance = ((b - r) / (maxC + 1e-6f)).coerceIn(0f, 1f)

        return hueScore * lumaScore * satScore * dominance
    }

    /**
     * Desaturasi adaptif langit + rolloff highlight untuk menghapus bercak
     * (patchy highlight). Mengembalikan warna baru.
     */
    fun desaturateSky(
        r: Float,
        g: Float,
        b: Float,
        skyProb: Float,
        params: SkyDesaturationParams,
    ): Triple<Float, Float, Float> {
        if (skyProb <= 0f) return Triple(r, g, b)
        val w = (skyProb * params.strength).coerceIn(0f, 1f)

        val y = 0.299f * r + 0.587f * g + 0.114f * b
        // Kurangi saturasi menuju luminance asli (preserve brightness).
        val desat = 1f - w * params.maxDesaturation
        var nr = y + (r - y) * desat
        var ng = y + (g - y) * desat
        var nb = y + (b - y) * desat

        // Highlight rolloff lembut: kompres nilai di atas knee ke target max.
        if (y > params.highlightKnee) {
            val over = (y - params.highlightKnee) / (1f - params.highlightKnee)
            val rolloff = over * over * w * params.highlightCompression
            val compress = 1f - rolloff.coerceIn(0f, params.highlightCompression)
            nr *= compress
            ng *= compress
            nb *= compress
        }
        return Triple(
            nr.coerceIn(0f, 1f),
            ng.coerceIn(0f, 1f),
            nb.coerceIn(0f, 1f),
        )
    }

    // ---------------------------------------------------------------------
    // Region homogeneity (untuk saturasi per-channel adaptif)
    // ---------------------------------------------------------------------

    /**
     * Skor keseragaman blok [0..1]: 1 = sangat homogen (flat wall / langit
     * bersih), 0 = sangat heterogen (detail tekstur / tepi objek).
     */
    fun homogeneityScore(
        meanLuma: Float,
        lumaVariance: Float,
        satMean: Float,
        satVariance: Float,
        hueSpread: Float,
        params: AdaptiveSaturationParams,
    ): Float {
        val lumaTerm = exp(-(lumaVariance) / (params.lumaVarScale * params.lumaVarScale))
        val satTerm = exp(-(satVariance) / (params.satVarScale * params.satVarScale))
        val hueTerm = exp(-(hueSpread) / (params.hueSpreadScale * params.hueSpreadScale))
        val base = lumaTerm * 0.45f + satTerm * 0.30f + hueTerm * 0.25f
        // Blok sangat gelap/terang ekstrem: homogenitas kurang bisa dipercaya.
        val lumaTrust = exp(
            -((meanLuma - 0.45f).let { it * it }) / (0.35f * 0.35f),
        )
        return (base * (0.6f + 0.4f * lumaTrust)).coerceIn(0f, 1f)
    }
}
