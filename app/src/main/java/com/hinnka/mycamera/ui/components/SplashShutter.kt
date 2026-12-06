package com.hinnka.mycamera.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.hinnka.mycamera.utils.DeviceTier
import kotlinx.coroutines.delay

/**
 * Splash shutter-aperture intro animation (6 camera iris blades opening).
 *
 * Animation ported from the MIT-licensed GSAP SVG animation
 * "svg-shutter-animation-gsap" by CodePen StudiosNineDigital
 * (https://codepen.io/StudiosNineDigital) - MIT License.
 * Recreated in Compose with Animatable + Canvas (no external libraries).
 * Light by design: all paths are parsed once and cached in `remember`
 * (no per-frame allocation), and the intro transform runs on graphicsLayer,
 * so the Canvas is never recomposed per frame.
 *
 * Skipped (static mark with quick fade) on DeviceTier LIGHT devices, where the
 * camera itself keeps initialising in parallel underneath.
 */
private const val INTRO_ROTATE_MILLIS = 900
private const val HANDLES_MILLIS = 380
private const val BLADE_SNAP_MILLIS = 200
private const val MIN_SPLASH_MILLIS = 1_900L
private const val MAX_SPLASH_MILLIS = 2_200L
private const val EXIT_MILLIS = 380

private val SplashBackground = Color(0xFF141416)
private val ShutterInk = Color(0xFF1B1C1C)
private val ShutterBlade = Color(0xFFE9E9E9)

// GSAP ease equivalents expressed as cubic-bezier easings.
private val EaseOutBack = CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)
private val EaseOutExpo = CubicBezierEasing(0.19f, 1f, 0.22f, 1f)
private val EaseOutElastic = CubicBezierEasing(0.1f, 1.25f, 0.28f, 1f)

// Blade pivots = transformOrigin from the source SVG (fractions of each
// blade's bounding box), pre-computed in shutter-local 88x58 coordinates.
private val BladePivots = arrayOf(
    0.461f to 0.102f, // b01: "6% 2%"
    0.725f to 0.228f, // b02: "75% 0%"
    0.760f to 0.636f, // b03: "102% 30%"
    0.586f to 0.895f, // b04: "110% 92%"
    0.306f to 0.771f, // b05: "30% 100%"
    0.235f to 0.383f, // b06: "-4% 76%"
)

// Blade draw order (bottom -> top) matches the source SVG stacking b06..b01.
private const val SHUTTER_W = 88f
private const val SHUTTER_H = 58f

// ---- path data, straight from the source SVG (MIT, CodePen StudiosNineDigital) ----

private const val FRAME_D =
    "M59.17,53.72A29,29 0,1 0,44 58a29.11,29.11 0,0 0,15.17 -4.28zM29.17,50.39" +
        "a26,26 0,0 1,0 -42.78q0.57,-0.39 1.16,-0.76a26,26 0,0 1,27.26 0q0.59,0.36 1.16," +
        "0.76a26,26 0,0 1,0 42.78q-0.57,0.39 -1.16,0.76a26,26 0,0 1,-27.26 0q-0.55,-0.36 -1.12,-0.76z"

private val BLADE_D = arrayOf(
    "M44.75,26.06L38,5.89c-6.56,0.67 -15.4,8.91 -16.58,15.43z",     // b06
    "M41.88,26.85L21,22.64c-2.49,6.7 0,17.25 5.12,22.07z",          // b05
    "M41.11,29.77L27,45.81c5.87,6.19 15.39,8.45 21.72,6.52z",       // b04
    "M43.25,31.87L50,52.11c7.17,-1.34 15.09,-8.78 16.52,-15.48z",   // b03
    "M46.17,31.06L67,35.32c2.62,-7.75 -0.41,-17.75 -5.13,-22.08z",  // b02
    "M39.27,5.4l7.63,22.77 14.2,-16.09A24.3,24.3 0,0 0,39.27 5.4z", // b01
)

private const val HANDLE_LEFT_D =
    "M18.86,51.24H7.57a4.19,4.19 0,0 1,-4.19 -4.19V11.92a4.19,4.19 0,0 1,4.19 -4.18" +
        "h11.29a34.07,34.07 0,0 1,3.26 -3.38H7.57A7.58,7.58 0,0 0,0 11.92v35.13a7.58,7.58 0," +
        "0 0,7.57 7.57h14.55a34.07,34.07 0,0 1,-3.26 -3.38z"

private const val HANDLE_RIGHT_D =
    "M80.43,4.35H65.88a34.07,34.07 0,0 1,3.26 3.38h11.29a4.19,4.19 0,0 1,4.19 4.19v35.13" +
        "a4.19,4.19 0,0 1,-4.19 4.19H69.14a34.07,34.07 0,0 1,3.26 3.38h14.55A7.58,7.58 0,0 0," +
        "88 47.05V11.92a7.58,7.58 0,0 0,-7.57 -7.57z"

@Composable
fun SplashShutterOverlay(
    cameraReady: Boolean,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val animate = DeviceTier.recommendedUiEffects() != DeviceTier.UiEffects.LIGHT

    // Cached paths - allocated once, never per frame. Authored in 88x58 space;
    // the Canvas scales them via withTransform, so no per-size re-parse either.
    val framePath = remember {
        ShutterPathParser.createPath(FRAME_D).apply { fillType = PathFillType.EvenOdd }
    }
    val bladePaths = remember { BLADE_D.map { ShutterPathParser.createPath(it) } }
    val blindPath = remember {
        Path().apply {
            fillType = PathFillType.EvenOdd
            addOval(Rect(20f, 5f, 68f, 53f))
        }
    }
    val handleLeftPath = remember { ShutterPathParser.createPath(HANDLE_LEFT_D) }
    val handleRightPath = remember { ShutterPathParser.createPath(HANDLE_RIGHT_D) }

    val introProgress = remember { Animatable(0f) }   // logo rotation/scale entrance
    val handlesProgress = remember { Animatable(0f) } // side handles slide in
    val bladeSnap = remember { Animatable(0f) }       // blades snap open (yoyo)
    val blindAlpha = remember { Animatable(1f) }      // aperture blind cover
    val exitProgress = remember { Animatable(0f) }    // overlay fade/zoom out

    LaunchedEffect(cameraReady) {
        if (animate) {
            // 1) logo enters: rotate -90 -> 0, scale 0.2 -> 1 (Back.easeOut)
            introProgress.animateTo(1f, tween(INTRO_ROTATE_MILLIS, easing = EaseOutBack))
            // 2) handles slide in from +/-8 (Elastic.easeOut)
            handlesProgress.animateTo(1f, tween(HANDLES_MILLIS, easing = EaseOutElastic))
            // 3) aperture opens: blind fades, blades snap -30deg (Expo.easeOut), yoyo back
            blindAlpha.animateTo(0f, tween(BLADE_SNAP_MILLIS, easing = LinearEasing))
            bladeSnap.animateTo(1f, tween(BLADE_SNAP_MILLIS, easing = EaseOutExpo))
            bladeSnap.animateTo(0f, tween(BLADE_SNAP_MILLIS, easing = EaseOutExpo))
            blindAlpha.animateTo(1f, tween(BLADE_SNAP_MILLIS, easing = LinearEasing))
            // 4) hold until the camera is ready or the hard cap (~2.2s)
            val elapsed = (INTRO_ROTATE_MILLIS + HANDLES_MILLIS + BLADE_SNAP_MILLIS * 4).toLong()
            val readyAt = if (cameraReady) MIN_SPLASH_MILLIS else MAX_SPLASH_MILLIS
            if (readyAt > elapsed) delay(readyAt - elapsed)
        } else {
            // LIGHT tier: static mark, brief hold only.
            delay(if (cameraReady) 400L else 900L)
        }
        // 5) fade/zoom out into the camera UI
        exitProgress.animateTo(1f, tween(EXIT_MILLIS))
        onFinished()
    }

    if (exitProgress.value >= 1f) return

    val exit = exitProgress.value
    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = 1f - exit
                scaleX = 1f + 0.12f * exit
                scaleY = 1f + 0.12f * exit
            }
            .background(SplashBackground),
        contentAlignment = Alignment.Center
    ) {
        val intro = introProgress.value
        val handles = handlesProgress.value
        val snap = bladeSnap.value
        val blind = blindAlpha.value

        // Whole-mark entrance transform lives on graphicsLayer: the Canvases
        // below are not recomposed while the intro runs.
        Box(
            modifier = Modifier
                .size(width = 264.dp, height = 174.dp)
                .graphicsLayer {
                    scaleX = 0.2f + 0.8f * intro
                    scaleY = 0.2f + 0.8f * intro
                    rotationZ = -90f * (1f - intro)
                    alpha = intro.coerceIn(0f, 1f)
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val sx = size.width / SHUTTER_W
                val sy = size.height / SHUTTER_H
                withTransform({ scale(sx, sy, pivot = Offset.Zero) }) {
                    // Blades behind the ring; each rotated around its own pivot.
                    bladePaths.forEachIndexed { index, bladePath ->
                        val (pfx, pfy) = BladePivots[index]
                        rotate(degrees = -30f * snap, pivot = Offset(pfx * SHUTTER_W, pfy * SHUTTER_H)) {
                            drawPath(bladePath, ShutterBlade)
                        }
                    }
                    // Blind circle covering the aperture while "closed".
                    if (blind > 0f) {
                        drawPath(blindPath, ShutterInk.copy(alpha = blind))
                    }
                    // Iris ring frame.
                    drawPath(framePath, ShutterInk)
                }
            }
            // Side handles slide in with elastic ease; separate Canvas layers so
            // their translation never recomposes the Canvas above.
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = handles.coerceIn(0f, 1f) }
            ) {
                drawShutterPath(handleLeftPath, offsetX = 8f * (1f - handles))
            }
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = handles.coerceIn(0f, 1f) }
            ) {
                drawShutterPath(handleRightPath, offsetX = -8f * (1f - handles))
            }
        }
    }
}

private fun DrawScope.drawShutterPath(path: Path, offsetX: Float = 0f) {
    val sx = size.width / SHUTTER_W
    val sy = size.height / SHUTTER_H
    withTransform({
        scale(sx, sy, pivot = Offset.Zero)
        translate(left = offsetX, top = 0f)
    }) {
        drawPath(path, ShutterInk)
    }
}

/**
 * Minimal SVG path -> Compose [Path] converter for the shutter artwork
 * (M/L/H/V/C/Q/A/Z, absolute and relative). Runs once per path at composition
 * time (remembered), never per frame.
 */
private object ShutterPathParser {
    private val TOKEN = Regex("[MLHVCSQTAZmlhvcsqtaz]|-?\\d*\\.?\\d+")

    fun createPath(d: String): Path {
        val path = Path()
        val toks = TOKEN.findAll(d).map { it.value }.toList()
        var x = 0f
        var y = 0f
        var startX = 0f
        var startY = 0f
        var i = 0
        fun num(): Float = toks[i++].toFloat()
        while (i < toks.size) {
            when (toks[i++]) {
                "M" -> { x = num(); y = num(); startX = x; startY = y; path.moveTo(x, y) }
                "m" -> { x += num(); y += num(); startX = x; startY = y; path.moveTo(x, y) }
                "L" -> { x = num(); y = num(); path.lineTo(x, y) }
                "l" -> { x += num(); y += num(); path.lineTo(x, y) }
                "H" -> { x = num(); path.lineTo(x, y) }
                "h" -> { x += num(); path.lineTo(x, y) }
                "V" -> { y = num(); path.lineTo(x, y) }
                "v" -> { y += num(); path.lineTo(x, y) }
                "C" -> {
                    val a = num(); val b = num(); val c = num(); val e = num()
                    x = num(); y = num(); path.cubicTo(a, b, c, e, x, y)
                }
                "c" -> {
                    val a = x + num(); val b = y + num(); val c = x + num(); val e = y + num()
                    x += num(); y += num(); path.cubicTo(a, b, c, e, x, y)
                }
                "Q" -> { val a = num(); val b = num(); x = num(); y = num(); path.quadraticBezierTo(a, b, x, y) }
                "q" -> {
                    val a = x + num(); val b = y + num()
                    x += num(); y += num(); path.quadraticBezierTo(a, b, x, y)
                }
                "A", "a" -> {
                    val rel = toks[i - 1] == "a"
                    val rx = num(); val ry = num()
                    num() // x-axis rotation, unused by this artwork
                    val laf = num(); val sf = num()
                    val nx = if (rel) x + num() else num()
                    val ny = if (rel) y + num() else num()
                    arcTo(path, x, y, rx, ry, laf, sf, nx, ny)
                    x = nx; y = ny
                }
                "Z", "z" -> { path.close(); x = startX; y = startY }
            }
        }
        return path
    }

    /** Endpoint-to-center arc conversion, flattened into line segments. */
    private fun arcTo(
        path: Path, x0: Float, y0: Float,
        rxIn: Float, ryIn: Float,
        largeArc: Float, sweep: Float, x1: Float, y1: Float,
    ) {
        val rx = kotlin.math.abs(rxIn)
        val ry = kotlin.math.abs(ryIn)
        if (rx == 0f || ry == 0f) { path.lineTo(x1, y1); return }
        val dx2 = (x0 - x1) / 2f
        val dy2 = (y0 - y1) / 2f
        val x1p = dx2
        val y1p = dy2
        val num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
        val den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
        if (den == 0f) { path.lineTo(x1, y1); return }
        var c = kotlin.math.sqrt((num / den).coerceAtLeast(0f))
        if (largeArc == sweep) c = -c
        val cxp = c * rx * y1p / ry
        val cyp = -c * ry * x1p / rx
        val cx0 = cxp + (x0 + x1) / 2f
        val cy0 = cyp + (y0 + y1) / 2f
        val th1 = kotlin.math.atan2((y1p - cyp) / ry, (x1p - cxp) / rx)
        var dth = kotlin.math.atan2((-y1p - cyp) / ry, (-x1p - cxp) / rx) - th1
        if (sweep == 0f && dth > 0) dth -= (2 * Math.PI).toFloat()
        if (sweep == 1f && dth < 0) dth += (2 * Math.PI).toFloat()
        val steps = 16
        for (k in 1..steps) {
            val t = th1 + dth * k / steps
            path.lineTo(cx0 + rx * kotlin.math.cos(t), cy0 + ry * kotlin.math.sin(t))
        }
    }
}
