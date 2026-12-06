package com.hinnka.mycamera.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.hinnka.mycamera.utils.DeviceTier
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * Splash shutter-aperture intro animation (6 camera iris blades opening).
 *
 * Animation ported from the MIT-licensed GSAP SVG animation
 * "svg-shutter-animation-gsap" by CodePen StudiosNineDigital
 * (https://codepen.io/StudiosNineDigital) - MIT License.
 *
 * The whole intro is driven by ONE linear clock (0..2400 ms) that mirrors the
 * GSAP timeline 1:1; every property is a pure function of that clock, evaluated
 * in draw / graphicsLayer lambdas only, so nothing recomposes per frame.
 *
 * GSAP timeline being reproduced (seconds -> ms):
 *   0.0 - 1.0  logo   rotation -90 -> 0, scale 0.2 -> 1        Back.easeOut
 *   0.0 - 0.5  logo   opacity 0 -> 1                           Power1.easeOut (GSAP default)
 *   1.0 - 2.0  handles slide in from +/-8 (visible from t=0)   Elastic.easeOut
 *   2.0        blind hidden instantly (no fade)
 *   2.0 - 2.2  blades rotate -30deg around their own pivots    Expo.easeOut
 *   2.2 - 2.4  yoyo back to 0 (same tween played in reverse)
 *   2.4        blind visible again instantly
 *
 * Skipped (static mark with quick fade) on DeviceTier LIGHT devices, where the
 * camera itself keeps initialising in parallel underneath.
 */

// ---- timeline (milliseconds) ----
private const val INTRO_MILLIS = 1_000f
private const val FADE_IN_MILLIS = 500f
private const val HANDLES_START_MILLIS = 1_000f
private const val HANDLES_MILLIS = 1_000f
private const val BLADES_START_MILLIS = 2_000f
private const val BLADE_SNAP_MILLIS = 200f
private const val BLADES_MID_MILLIS = 2_200f   // BLADES_START + BLADE_SNAP
private const val BLADES_END_MILLIS = 2_400f   // BLADES_START + 2 * BLADE_SNAP
private const val TIMELINE_MILLIS = 2_400

private const val INTRO_START_ROTATION = -90f
private const val INTRO_START_SCALE = 0.2f
private const val HANDLE_SLIDE = 8f
private const val APERTURE_DEG = 30f

// Not part of the GSAP source: how long we may wait for the camera after the
// intro has finished, and the fade/zoom out into the camera UI.
private const val MAX_SPLASH_MILLIS = 2_800L
private const val EXIT_MILLIS = 380

private val SplashBackground = Color(0xFF141416)
private val ShutterInk = Color(0xFF1B1C1C)
private val ShutterBlade = Color(0xFFE9E9E9)

// ---- GSAP eases (exact formulas from GSAP 1.18, not cubic-bezier approximations) ----
private const val BACK_OVERSHOOT = 1.70158f

/** Back.easeOut */
private val EaseOutBack = Easing { f ->
    val p = f - 1f
    p * p * ((BACK_OVERSHOOT + 1f) * p + BACK_OVERSHOOT) + 1f
}

/** Elastic.easeOut (amplitude 1, period 0.3) */
private val EaseOutElastic = Easing { f ->
    when {
        f <= 0f -> 0f
        f >= 1f -> 1f
        else -> 2f.pow(-10f * f) * sin((f - 0.075f) * (2f * PI.toFloat()) / 0.3f) + 1f
    }
}

/** Expo.easeOut */
private val EaseOutExpo = Easing { f -> if (f >= 1f) 1f else 1f - 2f.pow(-10f * f) }

/** Power1.easeOut = GSAP's default ease (used by the autoAlpha fade-in) */
private val EaseOutPower1 = Easing { f -> 1f - (1f - f) * (1f - f) }

// Blade pivots = GSAP transformOrigin of each blade, resolved against the blade's
// real bounding box, in shutter-local 88x58 coordinates.
// IMPORTANT: same order as BLADE_D below (b06 -> b01 = bottom -> top).
private val BladePivots = arrayOf(
    Offset(20.487f, 21.219f), // b06: "-4% 76%"
    Offset(26.582f, 44.710f), // b05: "30% 100%"
    Offset(50.892f, 51.142f), // b04: "110% 92%"
    Offset(66.985f, 37.942f), // b03: "102% 30%"
    Offset(62.518f, 13.240f), // b02: "75% 0%"
    Offset(40.580f, 5.418f),  // b01: "6% 2%"
)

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
    // b01: source is "l7.63 22.77 14.2-16.09" (implicit 2nd lineto) - written out explicitly
    "M39.27,5.4l7.63,22.77l14.2,-16.09A24.3,24.3 0,0 0,39.27 5.4z", // b01
)

private const val HANDLE_LEFT_D =
    "M18.86,51.24H7.57a4.19,4.19 0,0 1,-4.19 -4.19V11.92a4.19,4.19 0,0 1,4.19 -4.18" +
        "h11.29a34.07,34.07 0,0 1,3.26 -3.38H7.57A7.58,7.58 0,0 0,0 11.92v35.13a7.58,7.58 0," +
        "0 0,7.57 7.57h14.55a34.07,34.07 0,0 1,-3.26 -3.38z"

private const val HANDLE_RIGHT_D =
    "M80.43,4.35H65.88a34.07,34.07 0,0 1,3.26 3.38h11.29a4.19,4.19 0,0 1,4.19 4.19v35.13" +
        "a4.19,4.19 0,0 1,-4.19 4.19H69.14a34.07,34.07 0,0 1,-3.26 3.38h14.55A7.58,7.58 0,0 0," +
        "88 47.05V11.92a7.58,7.58 0,0 0,-7.57 -7.57z"

// ---- timeline helpers: every value is a pure function of the clock (ms) ----

private fun progress(t: Float, start: Float, duration: Float): Float =
    ((t - start) / duration).coerceIn(0f, 1f)

/** 0..1 blade rotation amount (multiply by -APERTURE_DEG). */
private fun bladeSnap(t: Float): Float = when {
    t < BLADES_START_MILLIS -> 0f
    t < BLADES_MID_MILLIS ->
        EaseOutExpo.transform(progress(t, BLADES_START_MILLIS, BLADE_SNAP_MILLIS))
    t < BLADES_END_MILLIS ->
        // GSAP yoyo plays the tween backwards in TIME, so the ease is mirrored
        // (slow start, fast finish) - not a fresh ease-out from 1 to 0.
        EaseOutExpo.transform(1f - progress(t, BLADES_MID_MILLIS, BLADE_SNAP_MILLIS))
    else -> 0f
}

/** The blind is a hard on/off (autoAlpha with duration 0), never a fade. */
private fun blindVisible(t: Float): Boolean =
    t < BLADES_START_MILLIS || t >= BLADES_END_MILLIS

@Composable
fun SplashShutterOverlay(
    cameraReady: Boolean,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val animate = DeviceTier.recommendedUiEffects() != DeviceTier.UiEffects.LIGHT
    val cameraReadyState = rememberUpdatedState(cameraReady)

    // Cached paths - allocated once, never per frame. Authored in 88x58 space;
    // the Canvas scales them via withTransform, so no per-size re-parse either.
    val framePath = remember {
        ShutterPathParser.createPath(FRAME_D).apply { fillType = PathFillType.EvenOdd }
    }
    val bladePaths = remember { BLADE_D.map { ShutterPathParser.createPath(it) } }
    // Aperture circle (cx=44 cy=29 r=24): used as the blind AND as the mask that
    // clips the blades (the source SVG masks #blades with this same circle).
    val aperturePath = remember {
        Path().apply {
            fillType = PathFillType.EvenOdd
            addOval(Rect(20f, 5f, 68f, 53f))
        }
    }
    val handleLeftPath = remember { ShutterPathParser.createPath(HANDLE_LEFT_D) }
    val handleRightPath = remember { ShutterPathParser.createPath(HANDLE_RIGHT_D) }

    val clock = remember { Animatable(0f) }          // GSAP timeline time, in ms
    val exitProgress = remember { Animatable(0f) }   // overlay fade/zoom out

    // Keyed on Unit on purpose: keying on cameraReady restarted the whole intro
    // whenever the camera became ready mid-animation.
    LaunchedEffect(Unit) {
        if (animate) {
            clock.animateTo(
                TIMELINE_MILLIS.toFloat(),
                tween(TIMELINE_MILLIS, easing = LinearEasing)
            )
            // Hold the finished mark until the camera is ready (hard cap).
            if (!cameraReadyState.value) {
                withTimeoutOrNull(MAX_SPLASH_MILLIS - TIMELINE_MILLIS) {
                    snapshotFlow { cameraReadyState.value }.first { it }
                }
            }
        } else {
            // LIGHT tier: static finished mark (clock at the end), brief hold only.
            clock.snapTo(TIMELINE_MILLIS.toFloat())
            delay(400L)
            if (!cameraReadyState.value) {
                withTimeoutOrNull(500L) { snapshotFlow { cameraReadyState.value }.first { it } }
            }
        }
        // fade/zoom out into the camera UI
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
        // Whole-mark entrance (rotation / scale / fade) lives on graphicsLayer and
        // reads the clock inside the lambda: no recomposition while it runs.
        Box(
            modifier = Modifier
                .size(width = 264.dp, height = 174.dp)
                .graphicsLayer {
                    val t = clock.value
                    val intro = EaseOutBack.transform(progress(t, 0f, INTRO_MILLIS))
                    val s = INTRO_START_SCALE + (1f - INTRO_START_SCALE) * intro
                    scaleX = s
                    scaleY = s
                    rotationZ = INTRO_START_ROTATION * (1f - intro)
                    alpha = EaseOutPower1.transform(progress(t, 0f, FADE_IN_MILLIS))
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val t = clock.value
                val handles = EaseOutElastic.transform(
                    progress(t, HANDLES_START_MILLIS, HANDLES_MILLIS)
                )
                val snap = bladeSnap(t)

                withTransform({
                    scale(size.width / SHUTTER_W, size.height / SHUTTER_H, pivot = Offset.Zero)
                }) {
                    // Side handles: visible from the very first frame, parked at
                    // +/-8 until t = 1 s, then springing in with the elastic ease.
                    translate(left = HANDLE_SLIDE * (1f - handles)) {
                        drawPath(handleLeftPath, ShutterInk)
                    }
                    translate(left = -HANDLE_SLIDE * (1f - handles)) {
                        drawPath(handleRightPath, ShutterInk)
                    }
                    // Iris ring frame.
                    drawPath(framePath, ShutterInk)
                    // Blades, clipped to the aperture circle, each rotated around
                    // its own pivot.
                    clipPath(aperturePath) {
                        bladePaths.forEachIndexed { index, bladePath ->
                            rotate(degrees = -APERTURE_DEG * snap, pivot = BladePivots[index]) {
                                drawPath(bladePath, ShutterBlade)
                            }
                        }
                    }
                    // Blind: covers the aperture while "closed". Hard on/off.
                    if (blindVisible(t)) {
                        drawPath(aperturePath, ShutterInk)
                    }
                }
            }
        }
    }
}

/**
 * Minimal SVG path -> Compose [Path] converter for the shutter artwork
 * (M/L/H/V/C/Q/A/Z, absolute and relative, with implicit command repetition).
 * Runs once per path at composition time (remembered), never per frame.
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
        var cmd = ' '
        fun num(): Float = toks[i++].toFloat()
        while (i < toks.size) {
            // A number where a command is expected repeats the previous command
            // (SVG implicit repetition; after M/m it becomes L/l).
            if (toks[i][0].isLetter()) cmd = toks[i++][0]
            when (cmd) {
                'M' -> { x = num(); y = num(); startX = x; startY = y; path.moveTo(x, y); cmd = 'L' }
                'm' -> { x += num(); y += num(); startX = x; startY = y; path.moveTo(x, y); cmd = 'l' }
                'L' -> { x = num(); y = num(); path.lineTo(x, y) }
                'l' -> { x += num(); y += num(); path.lineTo(x, y) }
                'H' -> { x = num(); path.lineTo(x, y) }
                'h' -> { x += num(); path.lineTo(x, y) }
                'V' -> { y = num(); path.lineTo(x, y) }
                'v' -> { y += num(); path.lineTo(x, y) }
                'C' -> {
                    val a = num(); val b = num(); val c = num(); val e = num()
                    x = num(); y = num(); path.cubicTo(a, b, c, e, x, y)
                }
                'c' -> {
                    val a = x + num(); val b = y + num(); val c = x + num(); val e = y + num()
                    x += num(); y += num(); path.cubicTo(a, b, c, e, x, y)
                }
                'Q' -> { val a = num(); val b = num(); x = num(); y = num(); path.quadraticBezierTo(a, b, x, y) }
                'q' -> {
                    val a = x + num(); val b = y + num()
                    x += num(); y += num(); path.quadraticBezierTo(a, b, x, y)
                }
                'A', 'a' -> {
                    val rel = cmd == 'a'
                    val rx = num(); val ry = num()
                    num() // x-axis rotation, unused by this artwork
                    val laf = num(); val sf = num()
                    val nx = if (rel) x + num() else num()
                    val ny = if (rel) y + num() else num()
                    arcTo(path, x, y, rx, ry, laf, sf, nx, ny)
                    x = nx; y = ny
                }
                'Z', 'z' -> { path.close(); x = startX; y = startY }
                else -> i++ // unsupported command: skip a token so we always advance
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
        var rx = kotlin.math.abs(rxIn)
        var ry = kotlin.math.abs(ryIn)
        if (rx == 0f || ry == 0f) { path.lineTo(x1, y1); return }
        val x1p = (x0 - x1) / 2f
        val y1p = (y0 - y1) / 2f
        // Radii too small to span the chord are scaled up (SVG spec F.6.6).
        val lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
        if (lambda > 1f) {
            val s = kotlin.math.sqrt(lambda)
            rx *= s; ry *= s
        }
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
        // ~3.75 degrees per segment: the 330-degree outer ring of the frame needs far
        // more than 16 segments to look round.
        val steps = kotlin.math.ceil(kotlin.math.abs(dth) / (Math.PI.toFloat() / 48f)).toInt().coerceAtLeast(4)
        for (k in 1..steps) {
            val t = th1 + dth * k / steps
            path.lineTo(cx0 + rx * kotlin.math.cos(t), cy0 + ry * kotlin.math.sin(t))
        }
    }
}
