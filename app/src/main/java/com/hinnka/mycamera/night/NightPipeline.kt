package com.hinnka.mycamera.night

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Advanced Night Mode (Phase A) — exposure stacking pipeline, pure Kotlin.
 *
 * Integration point for the parent agent:
 *  1. Query [NightPipeline.planCapture] with the current scene luminance
 *     (0..1 linear estimate, e.g. from the last AE state / preview histogram)
 *     to obtain a [NightCapturePlan] (total target exposure 2..10 s, N frames, per-frame shutter).
 *  2. Capture N frames via the existing burst capture path. For each frame pass a
 *     [NightInputFrame] (down-scaled luminance plane is enough: alignment runs on a
 *     2-level pyramid; the fusion weights use full-resolution planes if provided).
 *  3. Call [NightPipeline.align] per frame against the base frame, then
 *     [NightPipeline.fuse] on all aligned frames. Progress is reported through
 *     [NightProgressListener] so the ViewModel/UI can show a stacking indicator.
 *  4. Eligibility: [NightPipeline.isEligibleCaptureMode] — photo capture only.
 *     When a dedicated NIGHT shooting mode is introduced, gate it there and keep
 *     this function as the single switch point.
 */
object NightPipeline {

    // ---------------------------------------------------------------- planning

    /** Target total exposure window (seconds). */
    const val MIN_TOTAL_EXPOSURE_S = 2f
    const val MAX_TOTAL_EXPOSURE_S = 10f

    /** Adaptive frame count bounds. */
    const val MIN_FRAMES = 8
    const val MAX_FRAMES = 32

    /**
     * @param sceneLuminance linear scene luminance estimate in 0..1
     * @param maxSupportedShutterS longest single-frame shutter the sensor supports (clamps plan)
     */
    fun planCapture(
        sceneLuminance: Float,
        maxSupportedShutterS: Float = 30f,
    ): NightCapturePlan {
        val lum = sceneLuminance.coerceIn(1e-5f, 1f)
        // Logarithmic mapping: darker scene -> longer total exposure.
        // lum = 0.5 (bright) -> ~2 s; lum = 1e-4 (very dark) -> ~10 s.
        val t = ((ln(0.5f) - ln(lum)) / (ln(0.5f) - ln(1e-4f))).coerceIn(0f, 1f)
        val totalExposureS = MIN_TOTAL_EXPOSURE_S + t * (MAX_TOTAL_EXPOSURE_S - MIN_TOTAL_EXPOSURE_S)

        // Adaptive shutter: more frames for darker scenes (better temporal NR),
        // but keep each frame short enough to limit motion blur.
        val frameBudget = 250 // ms per frame target ceiling before stacking benefit drops
        val nByShutter = (totalExposureS * 1000f / frameBudget).toInt()
        val nByDarkness = (MIN_FRAMES + t * (MAX_FRAMES - MIN_FRAMES)).toInt()
        val frames = nByShutter.coerceIn(MIN_FRAMES, MAX_FRAMES)
            .coerceAtLeast(nByDarkness.coerceIn(MIN_FRAMES, MAX_FRAMES))

        val perFrameS = (totalExposureS / frames).coerceAtMost(maxSupportedShutterS)
        val adjustedFrames = (totalExposureS / perFrameS).toInt().coerceIn(MIN_FRAMES, MAX_FRAMES)
        return NightCapturePlan(
            totalExposureS = totalExposureS,
            frameCount = adjustedFrames,
            perFrameShutterS = perFrameS,
            sceneLuminance = lum,
        )
    }

    // --------------------------------------------------------------- alignment

    private const val PYRAMID_LEVELS = 2
    private const val GRID_CELL = 32          // px at level-0 grid resolution
    private const val RANSAC_ITERATIONS = 24
    private const val RANSAC_INLIER_PX = 1.5f
    private const val PATCH_OUTLIER_SIGMA = 2.5f

    /**
     * Robust alignment of [frame] against [base]: 2-level pyramid, grid-based
     * block matching on the coarse level, RANSAC global homography fit,
     * then per-patch outlier rejection on the fine level.
     */
    fun align(base: NightInputFrame, frame: NightInputFrame): AlignmentResult {
        val baseL0 = base.luminance
        val w = base.width
        val h = base.height
        if (frame.width != w || frame.height != h) {
            return AlignmentResult.identity()
        }

        // Down-sample to the coarse level for the global motion estimate.
        val cw = max(1, w shr (PYRAMID_LEVELS - 1))
        val ch = max(1, h shr (PYRAMID_LEVELS - 1))
        val baseC = downsample(baseL0, w, h, cw, ch)
        val frameC = downsample(frame.luminance, w, h, cw, ch)

        val candidates = ArrayList<FloatArray>(RANSAC_ITERATIONS + 1)
        candidates.add(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f))

        // Collect grid correspondences on the coarse level.
        val pairs = ArrayList<Correspondence>()
        var cy = GRID_CELL / 2
        while (cy < ch) {
            var cx = GRID_CELL / 2
            while (cx < cw) {
                val best = searchPatch(baseC, cw, ch, frameC, cx, cy, searchRadius = 8)
                if (best != null) pairs.add(Correspondence(cx.toFloat(), cy.toFloat(), best[0], best[1]))
                cx += GRID_CELL
            }
            cy += GRID_CELL
        }
        if (pairs.size >= 4) {
            val model = ransacAffine(pairs, cw, ch)
            candidates.add(model)
        }

        // Refine candidate models on the fine level (half resolution) and pick lowest error.
        val fw = max(1, w shr 1)
        val fh = max(1, h shr 1)
        val baseF = downsample(baseL0, w, h, fw, fh)
        val frameF = downsample(frame.luminance, w, h, fw, fh)
        var bestModel = candidates.first()
        var bestErr = Float.MAX_VALUE
        for (model in candidates) {
            val err = evaluateModel(baseF, fw, fh, frameF, model)
            if (err < bestErr) {
                bestErr = err
                bestModel = model
            }
        }

        // Per-patch outlier rejection: final quality map at the fine grid.
        val gridCols = (fw / GRID_CELL).coerceAtLeast(1)
        val gridRows = (fh / GRID_CELL).coerceAtLeast(1)
        val quality = FloatArray(gridCols * gridRows)
        val errors = FloatArray(gridCols * gridRows)
        var idx = 0
        for (gy in 0 until gridRows) {
            for (gx in 0 until gridCols) {
                val e = patchError(baseF, fw, fh, frameF, bestModel, gx, gy, gridCols, gridRows)
                errors[idx] = e
                idx++
            }
        }
        val mean = errors.average().toFloat()
        val std = sqrt(errors.map { (it - mean) * (it - mean) }.average()).toFloat()
        val threshold = mean + PATCH_OUTLIER_SIGMA * std
        for (i in errors.indices) quality[i] = if (errors[i] <= threshold) 1f else 0f

        return AlignmentResult(homography = bestModel, patchQuality = quality, gridCols = gridCols, gridRows = gridRows)
    }

    private class Correspondence(val x: Float, val y: Float, val mx: Float, val my: Float)

    private fun searchPatch(
        base: FloatArray, w: Int, h: Int,
        frame: FloatArray, cx: Int, cy: Int, searchRadius: Int,
    ): FloatArray? {
        var bestScore = Float.MAX_VALUE
        var bestDx = 0
        var bestDy = 0
        val cell = (GRID_CELL / 2).coerceAtLeast(4)
        for (dy in -searchRadius..searchRadius) {
            for (dx in -searchRadius..searchRadius) {
                var sum = 0f
                var count = 0
                var sy = cy - cell / 2
                while (sy < cy + cell / 2) {
                    var sx = cx - cell / 2
                    while (sx < cx + cell / 2) {
                        val bx = sx.coerceIn(0, w - 1)
                        val by = sy.coerceIn(0, h - 1)
                        val fx = (sx + dx).coerceIn(0, w - 1)
                        val fy = (sy + dy).coerceIn(0, h - 1)
                        val d = base[by * w + bx] - frame[fy * w + fx]
                        sum += d * d
                        count++
                        sx += 4
                    }
                    sy += 4
                }
                val score = if (count > 0) sum / count else Float.MAX_VALUE
                if (score < bestScore) {
                    bestScore = score
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return if (bestScore == Float.MAX_VALUE) null else floatArrayOf(cx + bestDx.toFloat(), cy + bestDy.toFloat())
    }

    /** Affine model fit via RANSAC over grid correspondences (3-point minimal samples). */
    private fun ransacAffine(pairs: List<Correspondence>, w: Int, h: Int): FloatArray {
        var best = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        var bestInliers = -1
        val rng = java.util.Random(0x4E16)
        val threshold = RANSAC_INLIER_PX * (w.coerceAtLeast(h) / 1024f).coerceAtLeast(0.5f)
        val scale = (w.coerceAtLeast(h) / 1024f).coerceAtLeast(1f) // coarse-level px budget

        repeat(RANSAC_ITERATIONS) {
            val a = pairs[rng.nextInt(pairs.size)]
            val b = pairs[rng.nextInt(pairs.size)]
            val c = pairs[rng.nextInt(pairs.size)]
            val model = fitAffine(a, b, c) ?: return@repeat
            var inliers = 0
            for (p in pairs) {
                val px = model[0] * p.x + model[1] * p.y + model[2]
                val py = model[3] * p.x + model[4] * p.y + model[5]
                val dx = px - p.mx
                val dy = py - p.my
                if (dx * dx + dy * dy <= threshold * threshold * scale) inliers++
            }
            if (inliers > bestInliers) {
                bestInliers = inliers
                best = model
            }
        }
        return best
    }

    private fun fitAffine(a: Correspondence, b: Correspondence, c: Correspondence): FloatArray? {
        val det = (b.x - a.x) * (c.y - a.y) - (c.x - a.x) * (b.y - a.y)
        if (det == 0f) return null
        val s = floatArrayOf(a.mx, b.mx, c.mx)
        val t = floatArrayOf(a.my, b.my, c.my)
        val xs = floatArrayOf(a.x, b.x, c.x)
        val ys = floatArrayOf(a.y, b.y, c.y)
        // Solve least squares for the 6 affine coefficients given 3 exact points.
        val m00 = floatArrayOf(1f, xs[0], ys[0])
        val m01 = floatArrayOf(1f, xs[1], ys[1])
        val m02 = floatArrayOf(1f, xs[2], ys[2])
        val sx = solve3(m00, m01, m02, s) ?: return null
        val sy = solve3(m00, m01, m02, t) ?: return null
        return floatArrayOf(sx[1], sx[2], sx[0], sy[1], sy[2], sy[0], 0f, 0f, 1f)
    }

    private fun solve3(r0: FloatArray, r1: FloatArray, r2: FloatArray, rhs: FloatArray): FloatArray? {
        val a = arrayOf(r0, r1, r2)
        val b = rhs.copyOf()
        for (col in 0 until 3) {
            var piv = col
            for (row in col + 1 until 3) if (kotlin.math.abs(a[row][col]) > kotlin.math.abs(a[piv][col])) piv = row
            if (kotlin.math.abs(a[piv][col]) < 1e-8f) return null
            if (piv != col) {
                val tmp = a[piv]; a[piv] = a[col]; a[col] = tmp
                val tb = b[piv]; b[piv] = b[col]; b[col] = tb
            }
            for (row in 0 until 3) {
                if (row == col) continue
                val f = a[row][col] / a[col][col]
                for (k in col until 3) a[row][k] -= f * a[col][k]
                b[row] -= f * b[col]
            }
        }
        return floatArrayOf(b[0] / a[0][0], b[1] / a[1][1], b[2] / a[2][2])
    }

    private fun evaluateModel(base: FloatArray, w: Int, h: Int, frame: FloatArray, model: FloatArray): Float {
        val gridCols = (w / GRID_CELL).coerceAtLeast(1)
        val gridRows = (h / GRID_CELL).coerceAtLeast(1)
        var sum = 0f
        var n = 0
        for (gy in 0 until gridRows) {
            for (gx in 0 until gridCols) {
                sum += patchError(base, w, h, frame, model, gx, gy, gridCols, gridRows)
                n++
            }
        }
        return if (n > 0) sum / n else Float.MAX_VALUE
    }

    private fun patchError(
        base: FloatArray, w: Int, h: Int, frame: FloatArray, model: FloatArray,
        gx: Int, gy: Int, gridCols: Int, gridRows: Int,
    ): Float {
        val cellW = w / gridCols
        val cellH = h / gridRows
        val x0 = gx * cellW
        val y0 = gy * cellH
        var sum = 0f
        var count = 0
        var y = y0
        while (y < min(y0 + cellH, h)) {
            var x = x0
            while (x < min(x0 + cellW, w)) {
                val sx = model[0] * x + model[1] * y + model[2]
                val sy = model[3] * x + model[4] * y + model[5]
                val v = bilinear(frame, w, h, sx, sy)
                if (!v.isNaN()) {
                    val d = base[y * w + x] - v
                    sum += d * d
                    count++
                }
                x += 4
            }
            y += 4
        }
        return if (count > 0) sum / count else Float.MAX_VALUE
    }

    private fun bilinear(img: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        if (x < 0f || y < 0f || x >= w - 1 || y >= h - 1) return Float.NaN
        val xi = x.toInt(); val yi = y.toInt()
        val fx = x - xi; val fy = y - yi
        val i = yi * w + xi
        val top = img[i] * (1 - fx) + img[i + 1] * fx
        val bottom = img[i + w] * (1 - fx) + img[i + w + 1] * fx
        return top * (1 - fy) + bottom * fy
    }

    private fun downsample(src: FloatArray, w: Int, h: Int, dw: Int, dh: Int): FloatArray {
        if (dw == w && dh == h) return src.copyOf()
        val out = FloatArray(dw * dh)
        val stepX = w.toFloat() / dw
        val stepY = h.toFloat() / dh
        for (dy in 0 until dh) {
            val sy0 = (dy * stepY).toInt()
            val sy1 = ((dy + 1) * stepY).toInt().coerceAtMost(h)
            for (dx in 0 until dw) {
                val sx0 = (dx * stepX).toInt()
                val sx1 = ((dx + 1) * stepX).toInt().coerceAtMost(w)
                var sum = 0f
                var count = 0
                var sy = sy0
                while (sy < sy1) {
                    var sx = sx0
                    while (sx < sx1) {
                        sum += src[sy * w + sx]
                        count++
                        sx += 2
                    }
                    sy += 2
                }
                out[dy * dw + dx] = if (count > 0) sum / count else 0f
            }
        }
        return out
    }

    // ------------------------------------------------------------------- fusion

    /**
     * Temporal weighted fusion: each frame contributes with a weight from its
     * sharpness (Laplacian energy) and mid-tone luma, modulated by per-patch
     * alignment quality so rejected patches fall back to the base frame.
     */
    fun fuse(
        base: NightInputFrame,
        aligned: List<AlignedFrame>,
        progress: NightProgressListener? = null,
    ): NightOutputFrame {
        val w = base.width
        val h = base.height
        val n = aligned.size + 1
        val acc = FloatArray(w * h)
        val wsum = FloatArray(w * h)

        val baseSharp = sharpness(base.luminance, w, h)
        val baseW = baseSharp * lumaWeight(base.meanLuma) * n.coerceAtLeast(2)
        var i = 0
        while (i < acc.size) {
            acc[i] = base.luminance[i] * baseW
            wsum[i] = baseW
            i++
        }
        progress?.onStage(NightStage.FUSING, 0, aligned.size)

        aligned.forEachIndexed { index, frame ->
            val sharp = sharpness(frame.frame.luminance, w, h)
            val frameW = sharp * lumaWeight(frame.frame.meanLuma)
            val img = frame.frame.luminance
            val q = frame.alignment.patchQuality
            val cols = frame.alignment.gridCols
            val rows = frame.alignment.gridRows
            val cellW = (w / cols).coerceAtLeast(1)
            val cellH = (h / rows).coerceAtLeast(1)
            for (y in 0 until h) {
                val gy = min(y / cellH, rows - 1)
                val rowBase = y * w
                for (x in 0 until w) {
                    val gx = min(x / cellW, cols - 1)
                    val quality = q[gy * cols + gx]
                    val weight = frameW * quality
                    acc[rowBase + x] += img[rowBase + x] * weight
                    wsum[rowBase + x] += weight
                }
            }
            progress?.onStage(NightStage.FUSING, index + 1, aligned.size)
        }

        val out = FloatArray(w * h)
        i = 0
        while (i < out.size) {
            val ws = wsum[i]
            out[i] = if (ws > 1e-6f) acc[i] / ws else base.luminance[i]
            i++
        }
        return NightOutputFrame(luminance = out, width = w, height = h, framesMerged = n)
    }

    private fun lumaWeight(meanLuma: Float): Float {
        // Penalize clipped frames; favor well-exposed mid-tones.
        val m = meanLuma.coerceIn(0f, 1f)
        return exp(-((m - 0.35f) * (m - 0.35f)) / 0.06f)
    }

    private fun sharpness(img: FloatArray, w: Int, h: Int): Float {
        var sum = 0f
        var count = 0
        var y = 1
        while (y < h - 1) {
            var x = 1
            while (x < w - 1) {
                val i = y * w + x
                val lap = 4f * img[i] - img[i - 1] - img[i + 1] - img[i - w] - img[i + w]
                sum += lap * lap
                count++
                x += 2
            }
            y += 2
        }
        return if (count > 0) sqrt(sum / count) + 1e-3f else 1e-3f
    }

    /** Simple 3x3 temporal noise reduction pass over the fused result (mild edge-preserving). */
    fun denoise(frame: NightOutputFrame, strength: Float = 0.35f): NightOutputFrame {
        val w = frame.width
        val h = frame.height
        val src = frame.luminance
        val out = FloatArray(src.size)
        val s = strength.coerceIn(0f, 1f)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val c = src[i]
                var sum = c
                var n = 1
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val ny = y + dy
                        val nx = x + dx
                        if (ny < 0 || ny >= h || nx < 0 || nx >= w) continue
                        val v = src[ny * w + nx]
                        // bilateral-ish: skip pixels too different from center
                        if (kotlin.math.abs(v - c) < 0.08f) {
                            sum += v
                            n++
                        }
                    }
                }
                val avg = sum / n
                out[i] = c * (1 - s) + avg * s
            }
        }
        return frame.copy(luminance = out)
    }
}

/** Photo capture only; a dedicated NIGHT shooting mode should gate through here once introduced. */
fun isEligibleCaptureMode(mode: com.hinnka.mycamera.video.CaptureMode): Boolean =
    mode == com.hinnka.mycamera.video.CaptureMode.PHOTO

enum class NightStage { CAPTURING, ALIGNING, FUSING, DONE }

/** Progress snapshot surfaced to the capture UI while stacking runs. */
data class NightStackingProgress(
    val stage: NightStage,
    val completed: Int,
    val total: Int,
)

fun interface NightProgressListener {
    fun onStage(stage: NightStage, completed: Int, total: Int)
}

data class NightCapturePlan(
    val totalExposureS: Float,
    val frameCount: Int,
    val perFrameShutterS: Float,
    val sceneLuminance: Float,
)

/** A single captured frame. [luminance] is a linear 0..1 float plane of width x height. */
data class NightInputFrame(
    val luminance: FloatArray,
    val width: Int,
    val height: Int,
) {
    val meanLuma: Float by lazy {
        var sum = 0.0
        var i = 0
        while (i < luminance.size) {
            sum += luminance[i]
            i++
        }
        (sum / luminance.size).toFloat()
    }

    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

data class AlignedFrame(
    val frame: NightInputFrame,
    val alignment: AlignmentResult,
)

data class AlignmentResult(
    /** 3x3 row-major affine/homography mapping base coords -> frame coords. */
    val homography: FloatArray,
    val patchQuality: FloatArray,
    val gridCols: Int,
    val gridRows: Int,
) {
    companion object {
        fun identity() = AlignmentResult(
            homography = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            patchQuality = FloatArray(1) { 1f },
            gridCols = 1,
            gridRows = 1,
        )
    }
}

data class NightOutputFrame(
    val luminance: FloatArray,
    val width: Int,
    val height: Int,
    val framesMerged: Int,
)
