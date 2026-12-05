package com.hinnka.mycamera.ui.camera

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.hinnka.mycamera.ui.icons.AppIcons
import com.hinnka.mycamera.ui.theme.AccentColor
import com.hinnka.mycamera.R
import com.hinnka.mycamera.camera.CameraInfo
import com.hinnka.mycamera.camera.LensType
import com.hinnka.mycamera.camera.MeteringMode
import com.hinnka.mycamera.ui.prefs.preferenceValue
import com.hinnka.mycamera.viewmodel.CameraViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zoom UI ditulis ulang dari nol memirr perilaku ZoomWheelView SmoothCam
 * (parameter & perilaku dari decompile, implementasi Kotlin/Compose original).
 *
 * Perilaku (identik SmoothCam):
 *  - Pill ringan (semua preset, maks. 6) selalu tampil. Tap tanpa geser = preset.
 *    Drag horizontal >8dp pada pill MEMBUKA dome dan langsung scrub:
 *    zoom *= 2^(-dx/145dp) — ARAH sesuai SmoothCam (geser kanan = zoom turun).
 *  - Dome: arcRadius = max(width*0.64, 235dp); arcCy = 8dp + radius (dari atas
 *    overlay); angle = log2(zoom/current) * 34° (zoom aktif SELALU di apex);
 *    tick ±58°; minor tiap 0.1 log2; major bila |ln(z/preset)| < 0.045;
 *    fade clamp((|ang|-42)/16); label preset 13.5sp bold @ r-38dp + focal 9.5sp
 *    @ r-52dp; pointer segitiga di apex; nilai aktif 16.5sp @ apex+40dp +
 *    focal 10sp @ apex+54dp; expand 280ms overshoot(0.6), collapse 220ms.
 *  - Haptic: detent dekat preset (|ln| < 0.035, reset > 0.08); soft tick scrub tiap
 *    0.055 log-natural & >= 28ms; detent saat preset tap & snap tap di arc.
 *  - Tap di arc = snap ke sudut tsb (snap preset bila |delta sudut| < 10°);
 *    tap di atas apex dome = tutup.
 *  - Auto-collapse 1800ms sejak buka; timer DIBATALKAN saat DOWN di dome (tidak boleh
 *    menutup selagi jari menahan) dan di-arm ulang 1500ms saat UP.
 *  - Range ala setRangeAndPresets: min = max(0.4, minZoom), max = max(min + 0.5, maxZoom).
 *  - Teks dome digambar dengan BASELINE di radius yang ditentukan (drawText y = baseline).
 *  - onExpandedChange = padanan Listener.onExpandStateChanged.
 *  - Handler pointer membaca presets/range/callback TERBARU (rememberUpdatedState),
 *    bukan snapshot komposisi pertama.
 *  - Dome terbuka MENGONSUMSI SEMUA pointer sejak DOWN di dalam bounds overlay —
 *    tidak bocor ke swipe filter/gesture preview (CameraScreen mengabaikan event
 *    yang sudah di-consume; area bar dikecualikan lewat zoomBarBounds).
 *  - Membuka dome TIDAK mengubah zoom (tidak ada pemanggilan setZoom saat expand).
 *  - 60fps: tanpa alokasi per-frame di draw (Path & TextLayoutResult di-cache).
 */
enum class ZoomDisplayMode {
    ZOOM_RATIO,      // 显示 0.6x, 1x, 2x 等
    FOCAL_LENGTH;    // 显示 35mm, 50mm, 85mm 等

    fun next(): ZoomDisplayMode {
        return if (this == ZOOM_RATIO) FOCAL_LENGTH else ZOOM_RATIO
    }

    companion object {
        fun fromPersistedName(name: String?): ZoomDisplayMode {
            return entries.firstOrNull { it.name == name } ?: FOCAL_LENGTH
        }
    }
}

internal val ZoomPillHeight = 36.dp
/** Tinggi area dome DI ATAS bar zoom (apex dome 8dp dari tepi atas area ini). */
private val ZoomWheelDomeHeight = 136.dp
/** Tinggi overlay = area dome + bar zoom (bar = "deck" yang tertutup fill dome). */
private val ZoomWheelOverlayHeight: Dp get() = ZoomWheelDomeHeight + CameraControlsLayoutDefaults.ZoomBarHeight
/** Saat dome tertutup hanya area pill (+padding hit 10dp) yang menangkap sentuhan. */
private val ZoomWheelCollapsedHitHeight = 48.dp

@Composable
fun ZoomControlBar(
    viewModel: CameraViewModel,
    zoomRatio: Float,
    availableCameras: List<CameraInfo>,
    currentCameraId: String,
    onZoomChange: (Float) -> Unit,
    onZoomStopClick: (Float) -> Unit,
    onLensSwitch: (String) -> Unit,
    onMeteringModeChange: (MeteringMode) -> Unit,
    modifier: Modifier = Modifier,
    onExpandedChange: (Boolean) -> Unit = {}
) {
    val displayMode by viewModel.zoomDisplayMode.collectAsState()

    val currentCamera = availableCameras.find { it.cameraId == currentCameraId }
    val isCameraReady = currentCamera != null

    val mainCamera =
        availableCameras.find { it.lensType == if (currentCamera?.lensType == LensType.FRONT) LensType.FRONT else LensType.BACK_MAIN }

    val customFocalLengths by preferenceValue { it.customFocalLengths }
    val hiddenFocalLengths by preferenceValue { it.hiddenFocalLengths }
    val lensZoomStops = viewModel.calculateLensZoomStops(availableCameras, currentCamera)
    val zoomStops = viewModel.allZoomStops(lensZoomStops, mainCamera, currentCamera, customFocalLengths, hiddenFocalLengths)

    val cameraState by viewModel.state.collectAsState()
    val minZoom = remember(cameraState.availableCameras) {
        cameraState.availableCameras.filter { it.lensType != LensType.FRONT }.minOfOrNull { it.minZoom * it.displayIntrinsicZoomRatio } ?: 1f
    }
    val maxZoom = remember(cameraState.availableCameras) {
        cameraState.availableCameras.filter { it.lensType != LensType.FRONT }.maxOfOrNull { it.maxZoom * it.displayIntrinsicZoomRatio } ?: 20f
    }

    // Preset dome ala SmoothCam: setelan tetap {0.5,1,2,3,5} + stop device, dibatasi rentang lensa.
    val domePresets = remember(zoomStops, minZoom, maxZoom) {
        val safeMin = wheelSafeMin(minZoom)
        val safeMax = wheelSafeMax(safeMin, maxZoom)
        val all = (listOf(0.5f, 1f, 2f, 3f, 5f) + zoomStops)
            .distinct()
            .filter { it >= safeMin * 0.98f && it <= safeMax * 1.02f }
            .sorted()
        // Preset yang terlalu rapat (mis. 4,9 dan 5) membuat label dome saling tumpuk.
        // Yang dipertahankan stop asli perangkat (selaras dengan handlePresetTapped).
        val merged = ArrayList<Float>(all.size)
        for (z in all) {
            val last = merged.lastOrNull()
            if (last != null && z / last < WheelPresetMinRatio) {
                if (z in zoomStops && last !in zoomStops) merged[merged.lastIndex] = z
            } else {
                merged.add(z)
            }
        }
        merged
    }

    // Pill = SEMUA preset (drawCompactPill SmoothCam beranjak dari array presets yang sama
    // dengan dome). Lebih dari 6 tidak muat di samping tombol bar -> ambil yang terkecil + yang
    // terdekat ke 1x 2x 3x 5x.
    val pillStops = remember(domePresets) {
        if (domePresets.size <= 6) domePresets
        else (listOf(domePresets.first()) + listOf(1f, 2f, 3f, 5f).map { t ->
            domePresets.minByOrNull { abs(ln(it / t)) } ?: t
        }).distinct().sorted()
    }

    val stopItems = remember(zoomStops, availableCameras, currentCamera) {
        buildZoomStopItems(stops = zoomStops, availableCameras = availableCameras, currentCamera = currentCamera)
    }

    // Preset tap: pivot ke lensa lain bila stop itu milik lensa berbeda (perilaku app
    // yang dipertahankan di atas perilaku SmoothCam yang murni zoom).
    fun handlePresetTapped(value: Float) {
        val stop = stopItems.firstOrNull { abs(it.zoomRatio - value) / value < 0.05f }
        val cameraId = stop?.targetCameraId(currentCameraId)
        if (cameraId != null && cameraId != currentCameraId) {
            onLensSwitch(cameraId)
        } else {
            onZoomStopClick(value)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(CameraControlsLayoutDefaults.ZoomBarHeight),
        contentAlignment = Alignment.BottomCenter
    ) {
        if (!isCameraReady) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = AccentColor,
                strokeWidth = 2.dp
            )
        } else {
            // Display Mode Toggle (Left)
            IconButton(
                onClick = { viewModel.saveZoomDisplayMode(displayMode.next()) },
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 4.dp)
                    .size(32.dp)
            ) {
                Icon(
                    imageVector = AppIcons.SwapHoriz,
                    contentDescription = stringResource(R.string.toggle_display_mode),
                    modifier = Modifier
                        .size(32.dp)
                        .padding(8.dp),
                    tint = Color.White
                )
            }

            // Metering Mode (Right)
            MeteringModeButton(
                mode = cameraState.meteringMode,
                onModeChange = onMeteringModeChange,
                enabled = !cameraState.videoRecordingState.isRecording &&
                    !cameraState.videoRecordingState.isProcessing,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 4.dp)
            )

            // ZoomWheel (pill + dome): SATU overlay dengan satu pointer handler,
            // digambar terakhir (paling atas) persis seperti ZoomWheelView.
            ZoomWheel(
                zoomRatio = zoomRatio,
                minZoom = minZoom,
                maxZoom = maxZoom,
                presets = domePresets,
                pillStops = pillStops,
                onScrubZoom = onZoomChange,
                onPresetTapped = ::handlePresetTapped,
                onExpandedChange = onExpandedChange,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }
}

// ---------------------------------------------------------------------------
// ZoomWheel — perilaku ZoomWheelView SmoothCam (implementasi Compose original)
// ---------------------------------------------------------------------------

private const val WheelAnglePerDoublingDeg = 34f
private const val WheelTickSpanDeg = 58f
private const val WheelBaseFocalMm = 26f
/** Jarak minimum antar preset dome (rasio); lebih rapat dari ini labelnya saling tumpuk. */
private const val WheelPresetMinRatio = 1.15f
private val Ln2 = ln(2.0)

/** OvershootInterpolator(tension = 0.6) ala SmoothCam. */
private val WheelOvershootEasing = Easing { t ->
    val u = t - 1f
    u * u * ((0.6f + 1f) * u + 0.6f) + 1f
}
private val WheelCollapseEasing = CubicBezierEasing(0.215f, 0.61f, 0.355f, 1f)

private fun wheelClamp(v: Float, lo: Float, hi: Float) = max(lo, min(hi, v))

/** setRangeAndPresets ala SmoothCam: min >= 0.4, max >= min + 0.5. */
private fun wheelSafeMin(minZoom: Float) = max(0.4f, minZoom)
private fun wheelSafeMax(safeMin: Float, maxZoom: Float) = max(safeMin + 0.5f, maxZoom)

/** formatZoomShort ala SmoothCam: 1 desimal (koma) jika <0.98, else bulat; opsional "×". */
private fun wheelFormatZoom(z: Float, withX: Boolean): String {
    return if (z < 0.98f) {
        val s = String.format(java.util.Locale.US, "%.1f", z).replace('.', ',')
        if (withX) "$s×" else s
    } else {
        val r = z.roundToInt().toFloat()
        if (abs(z - r) < 0.06f) {
            val i = r.toInt()
            if (withX) "$i×" else i.toString()
        } else {
            val s = String.format(java.util.Locale.US, "%.1f", z).replace('.', ',')
            if (withX) "$s×" else s
        }
    }
}

/** Preset terdekat menurut jarak log natural (identik findClosestPresetIndex). */
private fun nearestPresetIndex(z: Float, presets: List<Float>): Int {
    var best = Float.MAX_VALUE
    var idx = -1
    for (i in presets.indices) {
        val d = abs(ln(max(0.1f, z) / max(0.1f, presets[i])))
        if (d < best) {
            best = d
            idx = i
        }
    }
    return idx
}

@Composable
private fun ZoomWheel(
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    presets: List<Float>,
    pillStops: List<Float>,
    onScrubZoom: (Float) -> Unit,
    onPresetTapped: (Float) -> Unit,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val accentColor = AccentColor
    val textMeasurer = rememberTextMeasurer()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val safeMin = wheelSafeMin(minZoom)
    val safeMax = wheelSafeMax(safeMin, maxZoom)

    // Nilai TERBARU untuk handler pointer: pointerInput(Unit) tidak ikut recompose, jadi tanpa ini
    // ia memegang presets/pillStops/callback dari komposisi pertama (stale setelah lens switch).
    // Padanan field mutable ZoomWheelView yang di-update lewat setRangeAndPresets().
    val latestPresets by rememberUpdatedState(presets)
    val latestPillStops by rememberUpdatedState(pillStops)
    val latestSafeMin by rememberUpdatedState(safeMin)
    val latestSafeMax by rememberUpdatedState(safeMax)
    val latestOnScrubZoom by rememberUpdatedState(onScrubZoom)
    val latestOnPresetTapped by rememberUpdatedState(onPresetTapped)
    val latestOnExpandedChange by rememberUpdatedState(onExpandedChange)

    // currentZoom internal: di-update langsung saat scrub agar drag 1:1 tanpa
    // menunggu round-trip recomposition; di-sync dari luar hanya saat TIDAK
    // scrubbing (pinch preview, preset tap, lens switch).
    var currentZoom by remember { mutableFloatStateOf(zoomRatio) }
    var expanded by remember { mutableStateOf(false) }
    val expandProgress = remember { Animatable(0f) }
    var scrubbing by remember { mutableStateOf(false) }
    // Waktu scrub terakhir selesai; zoomRatio dari VM biasanya tertinggal beberapa frame di
    // belakang nilai scrub, jadi sinkron dari luar ditahan sebentar agar dome tidak melompat.
    var lastScrubEndMs by remember { mutableLongStateOf(0L) }
    // Deadline auto-collapse (uptimeMillis); 0 = tidak dijadwalkan.
    var collapseAt by remember { mutableLongStateOf(0L) }
    val pointerPath = remember { Path() }

    LaunchedEffect(zoomRatio, safeMin, safeMax) {
        if (scrubbing) return@LaunchedEffect
        val wait = lastScrubEndMs + 250L - SystemClock.uptimeMillis()
        if (wait > 0) delay(wait)
        if (!scrubbing) currentZoom = wheelClamp(zoomRatio, safeMin, safeMax)
    }

    fun setExpanded(target: Boolean) {
        if (expanded == target) {
            if (target) collapseAt = SystemClock.uptimeMillis() + 1500L
            return
        }
        expanded = target
        latestOnExpandedChange(target)
        collapseAt = if (target) SystemClock.uptimeMillis() + 1800L else 0L
        scope.launch {
            expandProgress.animateTo(
                targetValue = if (target) 1f else 0f,
                animationSpec = tween(
                    durationMillis = if (target) 280 else 220,
                    easing = if (target) WheelOvershootEasing else WheelCollapseEasing
                )
            )
        }
    }

    // Auto-collapse ala SmoothCam (1800ms buka, 1500ms re-arm).
    LaunchedEffect(collapseAt) {
        if (collapseAt == 0L || !expanded) return@LaunchedEffect
        val wait = collapseAt - SystemClock.uptimeMillis()
        if (wait > 0) delay(wait)
        if (expanded && !scrubbing) setExpanded(false)
    }

    val density = LocalDensity.current
    // Java: paint.setTextSize(dp * n) => ukuran dalam dp, tidak dipengaruhi font scale sistem.
    fun wheelSp(dpValue: Float): TextUnit = with(density) { dpValue.dp.toSp() }
    // Cache layout teks: tidak ada measure/alokasi ulang untuk teks yang sudah pernah.
    // Key ikut density/fontScale agar cache tidak basi saat konfigurasi berubah.
    val textCache = remember(density.density, density.fontScale) { HashMap<String, TextLayoutResult>() }
    // Pre-compute px shadow di scope composable (bukan di dalam fun biasa).
    val shadowOffsetY = with(LocalDensity.current) { 1.dp.toPx() }
    val shadowBlurPx = with(LocalDensity.current) { 2.5.dp.toPx() }
    fun layout(text: String, size: TextUnit, shadowed: Boolean, bold: Boolean): TextLayoutResult {
        val key = "$text|$size|$shadowed|$bold"
        return textCache.getOrPut(key) {
            textMeasurer.measure(
                text = text,
                style = TextStyle(
                    fontSize = size,
                    fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
                    shadow = if (shadowed) Shadow(
                        color = Color.Black.copy(alpha = 0.66f),
                        offset = Offset(0f, shadowOffsetY),
                        blurRadius = shadowBlurPx
                    ) else null
                )
            )
        }
    }

    // Overlay SETINGGI dome+bar, menempel di bawah dan MELUBER ke atas. Tanpa
    // wrapContentHeight(unbounded = true), height() di-coerce ke constraint parent (tinggi bar)
    // sehingga dome tergambar dari tepi atas bar ke bawah (menimpa shutter).
    Box(
        modifier = modifier
            .fillMaxWidth()
            .wrapContentHeight(align = Alignment.Bottom, unbounded = true)
            .height(ZoomWheelOverlayHeight)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            if (w <= 0f || size.height <= 0f) return@Canvas
            val dpPx = 1.dp.toPx()
            val e = expandProgress.value
            val ea = wheelClamp(e, 0f, 1f) // alpha tidak boleh > 1 saat overshoot
            val cx = w / 2f
            val r = max(w * 0.64f, 235f * dpPx)
            val cy = 8f * dpPx + r
            val deckTopY = size.height - CameraControlsLayoutDefaults.ZoomBarHeight.toPx()
            val pillCenterY = size.height - ZoomPillHeight.toPx() / 2f
            val zoom = currentZoom

            // ---- Dome (drawRadialArc) ----
            if (e > 0.01f) {
                val fill = Color(0xFF141416)
                withTransform({ translate(0f, (1f - e) * 48f * dpPx) }) {
                    clipRect(0f, 0f, w, deckTopY) {
                        drawCircle(
                            color = fill,
                            radius = r,
                            center = Offset(cx, cy),
                            alpha = 204f / 255f * ea
                        )
                        drawCircle(
                            color = Color.White,
                            radius = r - 0.6f * dpPx,
                            center = Offset(cx, cy),
                            alpha = 58f / 255f * ea,
                            style = Stroke(width = 1.2f * dpPx)
                        )
                    }
                    if (deckTopY < size.height) {
                        drawRect(
                            color = fill,
                            topLeft = Offset(0f, deckTopY),
                            size = Size(w, size.height - deckTopY),
                            alpha = 204f / 255f * ea
                        )
                    }

                    // Ticks: minor tiap 0.1 log2, major bila |ln(z/preset)| < 0.045.
                    val logMin = ln(safeMin) / Ln2
                    val logMax = ln(safeMax) / Ln2
                    var d = ceil(logMin / 0.1) * 0.1
                    while (d <= logMax + 1e-4) {
                        val z = exp(d * Ln2).toFloat()
                        val ang = (ln(max(0.1f, z) / max(0.1f, zoom)) / Ln2 * WheelAnglePerDoublingDeg).toFloat()
                        if (abs(ang) <= WheelTickSpanDeg) {
                            val fade = 1f - wheelClamp((abs(ang) - 42f) / 16f, 0f, 1f)
                            val isMajor = presets.any { abs(ln(max(0.1f, z) / max(0.1f, it))) < 0.045f }
                            val alpha = (if (isMajor) 235f else 82f) / 255f * ea * fade
                            if (alpha > 0.004f) {
                                val rad = Math.toRadians((ang - 90).toDouble())
                                val cosV = cos(rad).toFloat()
                                val sinV = sin(rad).toFloat()
                                val outer = r - 6f * dpPx
                                val inner = if (isMajor) r - 21f * dpPx else r - 15f * dpPx
                                drawLine(
                                    color = Color.White,
                                    start = Offset(cx + outer * cosV, cy + outer * sinV),
                                    end = Offset(cx + inner * cosV, cy + inner * sinV),
                                    strokeWidth = (if (isMajor) 1.6f else 1f) * dpPx,
                                    cap = StrokeCap.Round,
                                    alpha = alpha
                                )
                            }
                        }
                        d += 0.1
                    }

                    // Label preset: 13.5sp bold @ r-38dp + focal 9.5sp @ r-52dp, ikut rotasi arc.
                    for (p in presets) {
                        val ang = (ln(max(0.1f, p) / max(0.1f, zoom)) / Ln2 * WheelAnglePerDoublingDeg).toFloat()
                        if (abs(ang) <= 52f) {
                            val fade = wheelClamp((abs(ang) - 10f) / 8f, 0f, 1f) * ea *
                                (1f - wheelClamp((abs(ang) - 38f) / 14f, 0f, 1f))
                            if (fade >= 0.04f) {
                                val label = layout(wheelFormatZoom(p, false), wheelSp(13.5f), shadowed = false, bold = true)
                                val focalText = "${max(10, (WheelBaseFocalMm * p).roundToInt())}MM"
                                val sub = layout(focalText, wheelSp(9.5f), shadowed = false, bold = false)
                                withTransform({ rotate(degrees = ang, pivot = Offset(cx, cy)) }) {
                                    drawText(
                                        textLayoutResult = label,
                                        color = Color.White,
                                        alpha = 230f / 255f * fade,
                                        topLeft = Offset(
                                            cx - label.size.width / 2f,
                                            cy - (r - 38f * dpPx) - label.firstBaseline
                                        )
                                    )
                                    drawText(
                                        textLayoutResult = sub,
                                        color = Color.White,
                                        alpha = 122f / 255f * fade,
                                        topLeft = Offset(
                                            cx - sub.size.width / 2f,
                                            cy - (r - 52f * dpPx) - sub.firstBaseline
                                        )
                                    )
                                }
                            }
                        }
                    }

                    // Pointer: segitiga accent di apex (persis geometri SmoothCam).
                    pointerPath.reset()
                    pointerPath.moveTo(cx, cy - r + 15f * dpPx)
                    pointerPath.lineTo(cx - 3.2f * dpPx, cy - r + 3f * dpPx)
                    pointerPath.lineTo(cx + 3.2f * dpPx, cy - r + 3f * dpPx)
                    pointerPath.close()
                    drawPath(pointerPath, accentColor, alpha = ea)

                    // Nilai aktif: 16.5sp bold accent @ apex+40dp + focal 10sp @ apex+54dp.
                    val active = layout(wheelFormatZoom(zoom, true), wheelSp(16.5f), shadowed = false, bold = true)
                    drawText(
                        textLayoutResult = active,
                        color = accentColor,
                        alpha = ea,
                        topLeft = Offset(
                            cx - active.size.width / 2f,
                            cy - r + 40f * dpPx - active.firstBaseline
                        )
                    )
                    val mmText = "${max(10, (WheelBaseFocalMm * zoom).roundToInt())}MM"
                    val mm = layout(mmText, wheelSp(10f), shadowed = false, bold = false)
                    drawText(
                        textLayoutResult = mm,
                        color = accentColor,
                        alpha = 200f / 255f * ea,
                        topLeft = Offset(
                            cx - mm.size.width / 2f,
                            cy - r + 54f * dpPx - mm.firstBaseline
                        )
                    )
                }
            }

            // ---- Pill ringan (drawCompactPill) ----
            val fade = 1f - min(1f, e * 1.8f)
            if (fade > 0.02f && pillStops.isNotEmpty()) {
                val spacing = 40f * dpPx
                val circleR = 17f * dpPx
                val span = (pillStops.size - 1) * spacing
                val firstX = cx - span * 0.5f
                val closest = nearestPresetIndex(zoom, pillStops)
                for (i in pillStops.indices) {
                    val x = firstX + i * spacing
                    if (i == closest) {
                        drawCircle(
                            color = Color(0xFF222224),
                            radius = circleR,
                            center = Offset(x, pillCenterY),
                            alpha = 217f / 255f * fade
                        )
                        val t = layout(wheelFormatZoom(zoom, true), wheelSp(13f), shadowed = true, bold = true)
                        drawText(
                            textLayoutResult = t,
                            color = accentColor,
                            alpha = fade,
                            topLeft = Offset(x - t.size.width / 2f, pillCenterY - t.size.height / 2f)
                        )
                    } else {
                        val t = layout(wheelFormatZoom(pillStops[i], false), wheelSp(13f), shadowed = true, bold = true)
                        drawText(
                            textLayoutResult = t,
                            color = Color.White,
                            alpha = 245f / 255f * fade,
                            topLeft = Offset(x - t.size.width / 2f, pillCenterY - t.size.height / 2f)
                        )
                    }
                }
            }
        }
        // Permukaan gesture terpisah dari kanvas: saat tertutup hanya setinggi area pill, jadi
        // area dome di atas bar tidak memblokir gesture preview. Hanya tinggi yang berubah
        // (tumbuh ke atas), x tetap, sehingga scrub yang sedang berjalan tidak melompat.
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(if (expanded) ZoomWheelOverlayHeight else ZoomWheelCollapsedHitHeight)
            .pointerInput(Unit) {
                val dpPx = 1.dp.toPx()
                val slopPx = 8f * dpPx
                val pillPadX = 12f * dpPx
                val pillPadY = 10f * dpPx
                val dragPerDoublingPx = 145f * dpPx
                val bandPadPx = 16f * dpPx
                val pillSnapPx = 26f * dpPx
                val arcTapSnapDeg = 10f
                val zoomBarPx = CameraControlsLayoutDefaults.ZoomBarHeight.toPx()

                fun pillCenterY(): Float = size.height.toFloat() - ZoomPillHeight.toPx() / 2f

                fun isInsidePill(x: Float, y: Float, w: Float): Boolean {
                    val count = latestPillStops.size
                    if (count == 0) return false
                    val spacing = 40f * dpPx
                    val circleR = 17f * dpPx
                    val span = (count - 1) * spacing
                    val total = 2f * circleR + span + 12f * dpPx
                    val left = w / 2f - total * 0.5f
                    val right = left + total
                    val half = 19f * dpPx // pillRect 38dp ala ZoomWheelView
                    val cy = pillCenterY()
                    return x >= left - pillPadX && x <= right + pillPadX &&
                        y >= cy - half - pillPadY && y <= cy + half + pillPadY
                }

                fun arcGeometry(w: Float): Triple<Float, Float, Float> {
                    val r = max(w * 0.64f, 235f * dpPx)
                    return Triple(w / 2f, 8f * dpPx + r, r)
                }

                awaitEachGesture {
                    var downPos: Offset? = null
                    var lastX = 0f
                    var dragging = false
                    var owned = false // dome/pill memegang gesture ini → konsumsi semua
                    var movedEnough = false
                    var pressedPresetIdx = -1
                    var lastHapticPreset = -1
                    var lastScrubHapticMs = 0L
                    var lastScrubLog = 0f

                    try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.firstOrNull { it.pressed }
                        if (pressed == null) {
                            // Semua pointer lepas (UP atau CANCEL) — sama seperti ACTION_UP.
                            if (owned) {
                                val up = event.changes.firstOrNull()
                                val pos = up?.position ?: downPos
                                if (!movedEnough && downPos != null && pos != null) {
                                    if (!expanded) {
                                        if (pressedPresetIdx in latestPillStops.indices) {
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            latestOnPresetTapped(latestPillStops[pressedPresetIdx])
                                        }
                                    } else {
                                        val w = size.width.toFloat()
                                        val (cx, cy, _) = arcGeometry(w)
                                        val degrees = Math.toDegrees(
                                            atan2(pos.x - cx, cy - pos.y).toDouble()
                                        ).toFloat()
                                        var target = wheelClamp(
                                            currentZoom * 2f.pow(degrees / WheelAnglePerDoublingDeg),
                                            latestSafeMin, latestSafeMax
                                        )
                                        val nearest = nearestPresetIndex(target, latestPresets)
                                        if (nearest >= 0) {
                                            val presetAngle = (
                                                ln(max(0.1f, latestPresets[nearest]) / max(0.1f, currentZoom)) /
                                                    Ln2 * WheelAnglePerDoublingDeg
                                                ).toFloat()
                                            if (abs(presetAngle - degrees) < arcTapSnapDeg) {
                                                target = latestPresets[nearest]
                                            }
                                        }
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        latestOnPresetTapped(target)
                                    }
                                }
                                // scrubbing & re-arm auto-collapse (1500ms) dibereskan di finally.
                            }
                            break
                        }

                        val pos = pressed.position
                        // DOWN = pointer baru turun (previousPressed == false); selain itu
                        // MOVE/drag. UP/CANCEL ditangani di atas (tidak ada pointer pressed).
                        val isDown = !pressed.previousPressed
                        when {
                            isDown -> {
                                val w = size.width.toFloat()
                                val (cx, cy, r) = arcGeometry(w)
                                val deckTopY = size.height.toFloat() - zoomBarPx
                                val inBand = pos.y <= deckTopY && pos.y >= 0f &&
                                    hypot(pos.x - cx, pos.y - cy) <= r + bandPadPx
                                if (expanded) {
                                    owned = true
                                    event.changes.forEach { it.consume() }
                                    if (pos.y < cy - r) {
                                        // Tap di atas apex dome → tutup (SmoothCam).
                                        setExpanded(false)
                                        dragging = false
                                        collapseAt = 0L
                                    } else if (inBand) {
                                        dragging = true
                                        downPos = pos
                                        lastX = pos.x
                                        movedEnough = false
                                        pressedPresetIdx = -1
                                        collapseAt = 0L // removeCallbacks(autoCollapseTask)
                                    } else {
                                        // Di luar band saat dome terbuka: konsumsi diam-diam
                                        // agar tidak bocor ke gesture lain.
                                        dragging = false
                                    }
                                } else if (isInsidePill(pos.x, pos.y, w)) {
                                    owned = true
                                    dragging = true
                                    downPos = pos
                                    lastX = pos.x
                                    movedEnough = false
                                    val spacing = 40f * dpPx
                                    val span = (latestPillStops.size - 1) * spacing
                                    val firstX = w / 2f - span * 0.5f
                                    var best = pillSnapPx
                                    pressedPresetIdx = -1
                                    for (i in latestPillStops.indices) {
                                        val d = abs(pos.x - (firstX + i * spacing))
                                        if (d < best) {
                                            best = d
                                            pressedPresetIdx = i
                                        }
                                    }
                                    event.changes.forEach { it.consume() }
                                } else {
                                    owned = false
                                    dragging = false
                                }
                            }

                            else -> {
                                if (!owned) continue
                                event.changes.forEach { it.consume() }
                                if (!dragging) continue
                                val down = downPos ?: continue
                                if (!movedEnough && abs(pos.x - down.x) > slopPx) {
                                    movedEnough = true
                                    scrubbing = true
                                    // Expand TIDAK mengubah zoom; scrub mulai dari
                                    // posisi saat-itu (lastX sudah di posisi down).
                                    if (!expanded) setExpanded(true)
                                }
                                if (movedEnough) {
                                    val dx = pos.x - lastX
                                    lastX = pos.x
                                    // ARAH sesuai SmoothCam: zoom *= 2^(-dx/145dp).
                                    val z = wheelClamp(
                                        currentZoom * 2f.pow(-dx / dragPerDoublingPx),
                                        latestSafeMin, latestSafeMax
                                    )
                                    currentZoom = z
                                    // Haptic detent/scrub ala SmoothCam (log natural).
                                    val nearest = nearestPresetIndex(z, latestPresets)
                                    val logDist = if (nearest >= 0) {
                                        abs(ln(z / latestPresets[nearest]))
                                    } else Float.MAX_VALUE
                                    val now = SystemClock.uptimeMillis()
                                    if (logDist < 0.035f && nearest != lastHapticPreset) {
                                        lastHapticPreset = nearest
                                        lastScrubHapticMs = now
                                        lastScrubLog = ln(z).toFloat()
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    } else {
                                        if (logDist > 0.08f) lastHapticPreset = -1
                                        val logZ = ln(z).toFloat()
                                        if (abs(logZ - lastScrubLog) >= 0.055f &&
                                            now - lastScrubHapticMs >= 28
                                        ) {
                                            lastScrubLog = logZ
                                            lastScrubHapticMs = now
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                    }
                                    latestOnScrubZoom(z)
                                }
                            }
                        }
                    }
                    } finally {
                        // Jalan juga saat gesture dibatalkan / coroutine dihentikan.
                        if (owned) {
                            if (scrubbing) lastScrubEndMs = SystemClock.uptimeMillis()
                            scrubbing = false
                            if (expanded) collapseAt = SystemClock.uptimeMillis() + 1500L
                        }
                    }
                }
            }
        )
    }
}
