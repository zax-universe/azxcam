package com.hinnka.mycamera.ui.camera

import com.hinnka.mycamera.ui.prefs.preferenceValue
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.ui.icons.AppIcons
import com.hinnka.mycamera.ui.theme.AccentColor
import com.hinnka.mycamera.R
import com.hinnka.mycamera.camera.CameraInfo
import com.hinnka.mycamera.camera.LensType
import com.hinnka.mycamera.camera.MeteringMode
import com.hinnka.mycamera.viewmodel.CameraViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zoom control bar, restyled after the iOS camera zoom UI.
 *
 * Layout & behaviour:
 *  - [ZoomButtonRow]: THREE circular buttons per page (iPhone style). Page 1 shows the
 *    3 key stops (lens/intrinsic stops preferred, e.g. 1x 2x 5x; fallback: first 3 stops).
 *    The row is STATIC: only the current page's 3 buttons are rendered, always fully
 *    inside the fixed-width window, with NO horizontal drag/pagination gesture
 *    (horizontal swipes do nothing). Page changes happen only from the dome or
 *    programmatically; zooming back below 1.3x auto-returns to page 1. The active
 *    stop is marked with a WHITE RING (outline) around its circular button; other
 *    buttons are dark semi-transparent circles. While actively zooming, the active
 *    button's label shows the live zoom ratio (e.g. 1.5) instead of the stop value.
 *    The old dot indicators are removed.
 *  - [ZoomDialOverlay] (half-sphere dial): kept as-is mechanically, but it now ONLY
 *    appears when the user swipes UP from the button row. It can be dismissed by
 *    swiping down, tapping the dial (non-button area), or the pre-existing 2.5s idle
 *    timer. Horizontal swipes on the button row never open the dome.
 *  - Current zoom label: the dial's central value plus the live label on the active
 *    button (unchanged behaviour, new placement).
 *  - Display-mode toggle and [MeteringModeButton] at the bar ends are unchanged, as is
 *    the public [ZoomControlBar] signature (CameraScreen.kt call site untouched).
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
internal val ZoomDialHeight = 520.dp
/** Dome diangkat ke atas: dasarnya berada di ATAS baris tombol zoom, sehingga tidak menimpa shutter maupun mode selector. */
private val ZoomDialLift = ZoomPillHeight + 8.dp + 76.dp

// Tombol zoom gaya iPhone: 3 tombol bulat per halaman
private const val ZoomButtonPageSize = 3
private val ZoomButtonSize = 44.dp
private val ZoomButtonSpacing = 6.dp
/** Lebar window satu halaman tombol (hanya halaman aktif yang terlihat). */
internal val ZoomPageWidth = ZoomButtonSize * ZoomButtonPageSize + ZoomButtonSpacing * (ZoomButtonPageSize - 1)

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
    modifier: Modifier = Modifier
) {
    val displayMode by viewModel.zoomDisplayMode.collectAsState()

    val currentCameraIdState by rememberUpdatedState(currentCameraId)

    val currentCamera = availableCameras.find { it.cameraId == currentCameraId }
    val isCameraReady = currentCamera != null

    val mainCamera =
        availableCameras.find { it.lensType == if (currentCamera?.lensType == LensType.FRONT) LensType.FRONT else LensType.BACK_MAIN }

    val customFocalLengths by preferenceValue { it.customFocalLengths }
    val hiddenFocalLengths by preferenceValue { it.hiddenFocalLengths }
    val lensZoomStops = viewModel.calculateLensZoomStops(availableCameras, currentCamera)
    val zoomStops = viewModel.allZoomStops(lensZoomStops, mainCamera, currentCamera, customFocalLengths, hiddenFocalLengths)

    val macroCameras = remember(availableCameras) {
        availableCameras.filter { it.lensType == LensType.BACK_MACRO }
    }

    val cameraState by viewModel.state.collectAsState()
    val minZoom = remember(cameraState.availableCameras) {
        cameraState.availableCameras.filter { it.lensType != LensType.FRONT }.minOfOrNull { it.minZoom * it.displayIntrinsicZoomRatio } ?: 1f
    }
    val maxZoom = remember(cameraState.availableCameras) {
        cameraState.availableCameras.filter { it.lensType != LensType.FRONT }.maxOfOrNull { it.maxZoom * it.displayIntrinsicZoomRatio } ?: 20f
    }

    var isContinuousZooming by remember { mutableStateOf(false) }
    var lastInteractionTime by remember { mutableLongStateOf(0L) }
    var internalZoomRatio by remember { mutableFloatStateOf(zoomRatio) }
    var isDragging by remember { mutableStateOf(false) }
    var dialVisible by remember { mutableStateOf(false) }

    // 离开连续变焦后显示的临时档位逻辑
    var customZoomStop by remember { mutableStateOf<Float?>(null) }
    var replacedStopIndex by remember { mutableIntStateOf(-1) }
    var originalStopRatio by remember { mutableFloatStateOf(0f) }

    val effectiveStops = remember(zoomStops, customZoomStop, replacedStopIndex, maxZoom) {
        val base = buildEffectiveZoomStops(
            zoomStops = zoomStops,
            customZoomStop = customZoomStop,
            replacedStopIndex = replacedStopIndex
        )
        val extended = EXTENDED_ZOOM_STOPS.filter { it <= maxZoom * 1.001f }
            .filter { e -> base.none { s -> abs(s - e) / e < 0.05f } }
        (base + extended).sorted()
    }
    val stopItems = remember(effectiveStops, availableCameras, currentCamera) {
        buildZoomStopItems(
            stops = effectiveStops,
            availableCameras = availableCameras,
            currentCamera = currentCamera
        )
    }

    // iPhone 风格分页：第 1 页 = 3 个关键档位，其余档位（含扩展档）填后续页
    val zoomButtonPages = remember(stopItems, macroCameras, maxZoom) {
        buildZoomButtonPages(stopItems, macroCameras, maxZoom)
    }
    var currentPage by remember { mutableIntStateOf(0) }
    LaunchedEffect(zoomButtonPages) {
        if (currentPage >= zoomButtonPages.size) currentPage = 0
    }
    // 在非第 1 页时，若变焦被拉回 1.3x 以下则自动回到第 1 页
    LaunchedEffect(zoomRatio) {
        if (currentPage != 0 && zoomRatio < 1.3f) currentPage = 0
    }

    fun beginContinuous() {
        isContinuousZooming = true
        customZoomStop = null
        replacedStopIndex = -1
        lastInteractionTime = System.currentTimeMillis()
    }

    fun finishContinuous(hideDial: Boolean) {
        isDragging = false
        lastInteractionTime = System.currentTimeMillis()
        if (hideDial) dialVisible = false
        if (!isContinuousZooming) return
        isContinuousZooming = false
        val settlement = settleContinuousZoomStop(
            zoomStops = zoomStops,
            zoomRatio = internalZoomRatio
        )
        customZoomStop = settlement.customZoomStop
        replacedStopIndex = settlement.replacedStopIndex
        originalStopRatio = settlement.originalStopRatio
        settlement.snapZoomStop?.let(onZoomChange)
    }

    // 当不处于拖拽状态且没有临时档位时，或者处于外部变焦（Pinch）过程中，同步外部变焦值
    LaunchedEffect(zoomRatio, isDragging, isContinuousZooming, viewModel.isZooming) {
        if (viewModel.isZooming || (!isDragging && !isContinuousZooming && customZoomStop == null)) {
            internalZoomRatio = zoomRatio
        }
    }

    // 监听外部变焦状态 (如预览 Pinch)
    LaunchedEffect(viewModel.isZooming) {
        if (viewModel.isZooming) {
            isContinuousZooming = true
            customZoomStop = null
            replacedStopIndex = -1
        }
        lastInteractionTime = System.currentTimeMillis()
    }

    LaunchedEffect(zoomStops, customZoomStop, replacedStopIndex) {
        if (customZoomStop != null && replacedStopIndex !in zoomStops.indices) {
            customZoomStop = null
            replacedStopIndex = -1
        }
    }

    // 自动关闭拨盘的定时器（pill 本身是常驻 UI）
    LaunchedEffect(dialVisible, isDragging, lastInteractionTime, viewModel.isZooming) {
        if (dialVisible && !isDragging && !viewModel.isZooming) {
            delay(1800)
            if (dialVisible && !isDragging && !viewModel.isZooming) {
                finishContinuous(hideDial = true)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(CameraControlsLayoutDefaults.ZoomBarHeight),
        contentAlignment = Alignment.BottomCenter
    ) {
        // 半球拨盘浮层（向上伸出变焦条区域，仅在按钮行向上滑动时出现）
        if (isCameraReady) {
            ZoomDialOverlay(
                visible = dialVisible,
                zoomRatio = internalZoomRatio,
                minZoom = minZoom,
                maxZoom = maxZoom,
                presetStops = effectiveStops,
                onZoomChange = {
                    internalZoomRatio = it
                    onZoomChange(it)
                },
                onDragStart = {
                    isDragging = true
                    beginContinuous()
                },
                onDragEnd = { finishContinuous(hideDial = true) },
                onDismiss = { finishContinuous(hideDial = true) },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
            )
        }

        // 常驻变焦条：左侧显示模式切换 / 右侧测光按钮 / 中间 iOS 风格胶囊
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(ZoomPillHeight),
            contentAlignment = Alignment.Center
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
                    onClick = {
                        viewModel.saveZoomDisplayMode(displayMode.next())
                    },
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

                ZoomButtonRow(
                    pages = zoomButtonPages,
                    currentPage = currentPage,
                    onPageChange = { currentPage = it },
                    currentCameraId = currentCameraIdState,
                    dialGestureEnabled = true,
                    onZoomStopClick = { stop ->
                        val targetStop = if (customZoomStop != null && stop == customZoomStop) originalStopRatio else stop
                        customZoomStop = null
                        replacedStopIndex = -1
                        onZoomStopClick(targetStop)
                    },
                    onLensSwitch = onLensSwitch,
                    zoomRatio = internalZoomRatio,
                    onDialOpen = {
                        beginContinuous()
                        dialVisible = true
                        lastInteractionTime = System.currentTimeMillis()
                    },
                    onDialDragStart = {
                        isDragging = true
                    },
                    onDialDragEnd = {
                        finishContinuous(hideDial = false)
                    },
                    modifier = Modifier.align(Alignment.Center)
                )
            }
        }
    }
}

/** Halaman tombol zoom: satu stop zoom atau kamera makro. */
internal sealed interface ZoomPageItem {
    data class Stop(val item: ZoomStopItem) : ZoomPageItem
    data class Macro(val camera: CameraInfo) : ZoomPageItem
}

/**
 * Membagi seluruh stop efektif (+ makro) menjadi halaman berisi 3 tombol bulat.
 * Halaman pertama = 3 stop paling penting (lens/intrinsic stops seperti 1x 2x 5x);
 * fallback: 3 stop pertama. Sisanya (termasuk extended 4/5/7.5/10/15/30) masuk
 * halaman-halaman berikutnya, diakses dengan usap horizontal.
 */
internal fun buildZoomButtonPages(
    stopItems: List<ZoomStopItem>,
    macroCameras: List<CameraInfo>,
    maxZoom: Float = 20f
): List<List<ZoomPageItem>> {
    val all: List<ZoomPageItem> =
        stopItems.map { ZoomPageItem.Stop(it) } + macroCameras.map { ZoomPageItem.Macro(it) }
    if (all.size <= 3) return listOf(all)
    val stops = all.filterIsInstance<ZoomPageItem.Stop>()
    // Halaman pertama WAJIB {1x, 2x, 5x} ala iPhone: ambil stop yang cocok dengan
    // urutan preferensi itu (toleransi 5%, di-clamp maxZoom lensa). Jika salah satu
    // tidak tersedia (mis. lensa tanpa 5x), isi sisanya dengan stop berikutnya.
    // Halaman kedua dst. berisi stop lanjutan (4x, 7.5x, ...) + makro.
    val preferred = listOf(1f, 2f, 5f).mapNotNull { target ->
        stops.firstOrNull {
            abs(it.item.zoomRatio - target) / target < 0.05f &&
                it.item.zoomRatio <= maxZoom * 1.001f
        }
    }.distinctBy { it.item.zoomRatio }
    val firstPage = buildList {
        addAll(preferred)
        if (size < 3) addAll(stops.filterNot { it in preferred }.take(3 - size))
    }
    val remaining = all.filterNot { it in firstPage }
    return listOf(firstPage) + remaining.chunked(3)
}

/**
 * Deretan tombol zoom gaya iPhone: 3 tombol bulat per halaman.
 * Usap horizontal → pindah halaman (snap + animasi halus); usap ke atas → buka dome
 * (hanya bila [dialGestureEnabled]); tombol aktif ditandai ring putih; tanpa dot.
 */
@Composable
private fun ZoomButtonRow(
    pages: List<List<ZoomPageItem>>,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    currentCameraId: String,
    dialGestureEnabled: Boolean,
    onZoomStopClick: (Float) -> Unit,
    onLensSwitch: (String) -> Unit,
    onDialOpen: () -> Unit,
    onDialDragStart: () -> Unit,
    onDialDragEnd: () -> Unit,
    zoomRatio: Float,
    modifier: Modifier = Modifier
) {
    // Row STATIS: hanya halaman aktif yang dirender di dalam window selebar satu
    // halaman. Tidak ada geser horizontal / pagination drag — usap horizontal tidak
    // melakukan apa pun, dan 3 tombol selalu utuh (tidak terpotong) karena halaman
    // lain tidak pernah masuk ke dalam window sama sekali.
    val page = pages.getOrElse(currentPage) { pages.firstOrNull().orEmpty() }

    Box(
        modifier = modifier
            .width(ZoomPageWidth)
            .pointerInput(dialGestureEnabled) {
                var startY = 0f
                var started = false
                detectDragGestures(
                    onDragStart = {
                        startY = it.y
                        started = false
                    },
                    onDrag = { change, _ ->
                        // Konsumsi SEMUA perubahan setelah slop: gesture pada baris
                        // tombol milik zoom, jangan biarkan bocor ke handler lain.
                        change.consume()
                        if (!started && dialGestureEnabled) {
                            // Usap ke atas dari tombol → buka dome. Zoom TIDAK diubah
                            // di sini: dome harus tampil dengan zoom saat-itu (puncak
                            // = nilai sekarang). Perubahan zoom hanya lewat drag dome.
                            if (change.position.y - startY < -28.dp.toPx()) {
                                started = true
                                onDialOpen()
                                onDialDragStart()
                            }
                        }
                    },
                    onDragEnd = { if (started) onDialDragEnd() },
                    onDragCancel = { if (started) onDialDragEnd() }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            page.forEachIndexed { i, entry ->
                ZoomRoundButton(
                    entry = entry,
                    zoomRatio = internalZoomRatio,
                    currentCameraId = currentCameraId,
                    onClick = {
                        when (entry) {
                            is ZoomPageItem.Stop -> {
                                val cameraId = entry.item.targetCameraId(currentCameraId)
                                if (cameraId != null && cameraId != currentCameraId) {
                                    onLensSwitch(cameraId)
                                } else {
                                    onZoomStopClick(entry.item.zoomRatio)
                                }
                            }
                            is ZoomPageItem.Macro -> onLensSwitch(entry.camera.cameraId)
                        }
                    }
                )
                if (i != page.lastIndex) Spacer(Modifier.width(ZoomButtonSpacing))
            }
        }
    }
}

/** Tombol bulat satu stop: ring putih saat aktif, bulatan gelap semi-transparan saat tidak. */
@Composable
private fun ZoomRoundButton(
    entry: ZoomPageItem,
    zoomRatio: Float,
    currentCameraId: String,
    onClick: () -> Unit
) {
    val selected = when (entry) {
        is ZoomPageItem.Stop ->
            (entry.item.containsCamera(currentCameraId) || entry.item.cameraIds.isEmpty()) &&
                abs(entry.item.zoomRatio - zoomRatio) <= 0.03f
        is ZoomPageItem.Macro -> entry.camera.cameraId == currentCameraId
    }
    // Saat aktif dan sedang di antara stop, tampilkan nilai zoom saat ini (mis. 1.5)
    val label = when (entry) {
        is ZoomPageItem.Stop ->
            if (selected) formatZoomRatioLabel(zoomRatio) else formatZoomRatioLabel(entry.item.zoomRatio)
        is ZoomPageItem.Macro -> null
    }

    Box(
        modifier = Modifier.size(ZoomButtonSize),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            // Ring putih (outline) di sekeliling tombol bulat aktif
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(1.5.dp, Color.White, CircleShape)
            )
        }
        Box(
            modifier = Modifier
                .size(ZoomButtonSize - 8.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = if (selected) 0.65f else 0.55f))
                .pointerInput(entry, onClick) {
                    detectTapGestures { onClick() }
                },
            contentAlignment = Alignment.Center
        ) {
            if (entry is ZoomPageItem.Macro) {
                Icon(
                    imageVector = AppIcons.FilterVintage,
                    contentDescription = "Macro",
                    tint = if (selected) AccentColor else Color.White,
                    modifier = Modifier.size(18.dp)
                )
            } else {
                Text(
                    text = label.orEmpty(),
                    style = TextStyle(
                        fontSize = if (selected) 14.sp else 13.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) Color.White else Color.White.copy(alpha = 0.75f),
                        shadow = ViewfinderTextShadow,
                        textAlign = TextAlign.Center
                    ),
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * 半球拨盘浮层（SmoothCam ZoomWheelView 风格重制）：
 *  - 几何：arcCx = width/2；arcRadius = max(width*0.64, 235dp)（弧超过屏幕边缘被裁剪）；
 *    arcCy = 8dp + radius；compact pill 圆心 = max(24dp, height-24dp)。
 *  - 映射：angle = log2(zoom/current) * 34°，当前 zoom 始终在弧顶（0°），tick 范围 ±58°。
 *  - tick：每 0.1 log2 步进一个 minor；距 preset 的 log 距离 < 0.045 为 major；
 *    ±42°..58° 之外线性淡出。major 1.6dp/α235，minor 1dp/α82，圆帽；
 *    tick 半径：outer = r-6dp，major inner = r-21dp，minor inner = r-15dp。
 *  - preset 标签：13.5sp bold 在 r-38dp，焦距子标签 '26MM'（26mm×zoom）9.5sp 在 r-52dp，
 *    ±10°..52° 之外淡出，随弧旋转（canvas.rotate）。
 *  - 指针：弧顶 accent 小三角（3.2dp × 15dp，距弧顶 3dp）。
 *  - 活动数值：16.5sp bold accent 在弧顶内侧 r-40dp + 'MM' 子标签 10sp α200 在 r-54dp。
 *  - 手势：水平拖动 zoom *= 2^(dx/110dp)（向右增大 zoom，刻度随手指右移）；靠近 preset（log 距离 <0.035，>0.08 重置）触觉
 *    棘轮；点击弧上方（y < arcCy - radius）收起；1800ms 无操作自动收起。
 */
@Composable
private fun ZoomDialOverlay(
    visible: Boolean,
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    presetStops: List<Float>,
    onZoomChange: (Float) -> Unit,
    onDragStart: () -> Unit,
    onDragEnd: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accentColor = AccentColor
    val textMeasurer = rememberTextMeasurer()
    val haptics = LocalHapticFeedback.current
    val zoomState by rememberUpdatedState(zoomRatio)
    val dismissState by rememberUpdatedState(onDismiss)
    val dragStartState by rememberUpdatedState(onDragStart)
    val dragEndState by rememberUpdatedState(onDragEnd)
    // Gesture state dibaca lewat rememberUpdatedState, BUKAN sebagai key pointerInput:
    // beginContinuous() mereset customZoomStop → effectiveStops/presets berubah instansi →
    // jika presets jadi key, pointerInput restart di TENGAH gesture (down event hilang) →
    // drag dome sering mati sebelum mulai. Dengan key Unit, gesture tak pernah dibatalkan.
    val safeMinState by rememberUpdatedState(minZoom.coerceAtLeast(0.1f))
    val safeMaxState by rememberUpdatedState(maxZoom)
    // Preset tick/label: stop device + preset tetap SmoothCam (0.5/1/2/3/5), dibatasi rentang lensa
    val presets = remember(presetStops, minZoom, maxZoom) {
        val safeMin = minZoom.coerceAtLeast(0.1f)
        val safeMax = maxZoom.coerceAtLeast(safeMin * 1.05f)
        (listOf(0.5f, 1f, 2f, 3f, 5f) + presetStops)
            .distinct()
            .filter { it >= safeMin * 0.98f && it <= safeMax * 1.02f }
            .sorted()
    }
    val presetsState by rememberUpdatedState(presets)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        // height() (bukan requiredHeight): memaksa node AnimatedVisibility sendiri
        // berukuran penuh 300dp TANPA peduli constraint parent bar 32dp. Sebelumnya
        // node ter-coerce ke tinggi parent lalu konten 300dp meluber KE BAWAH dari
        // atas node → dome menimpa shutter & mode selector. Sekarang node 300dp
        // di-align BottomCenter (mengembang ke atas) dan di-offset ke atas
        // ZoomDialLift, sehingga dasar dome berada di atas baris tombol zoom dan
        // tidak menutupi shutter/mode sama sekali.
        modifier = modifier
            .offset(y = -ZoomDialLift)
            .fillMaxWidth()
            .height(ZoomDialHeight)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(ZoomDialHeight)
                .pointerInput(Unit) {
                    // SATU handler untuk seluruh gesture dome. Saat dome terbuka, ia
                    // MEMILIKI semua pointer: setiap perubahan dikonsumsi sejak event
                    // DOWN, sehingga drag samping / pinch / tap TIDAK bocor ke handler
                    // filter (LUT swipe) atau gesture preview lain di bawahnya
                    // (area dome berada di luar zoomBarBounds yang dikecualikan di
                    // CameraScreen, jadi konsumsi dini wajib).
                    val touchSlopPx = viewConfiguration.touchSlop
                    awaitEachGesture {
                        var downPos: Offset? = null
                        var downY = 0f
                        var closing = false
                        var inDetent = false
                        val closeThreshold = 48.dp.toPx()
                        val pxPerDoubling = 110.dp.toPx()
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.firstOrNull { it.pressed }
                            if (pressed == null) {
                                // Semua pointer dilepas: perlakukan sebagai tap bila
                                // gerakan minimal → tap di atas busur (y < arcCy - r)
                                // menutup dome.
                                val down = downPos
                                val up = event.changes.firstOrNull()
                                if (down != null && up != null &&
                                    (up.position - down).getDistance() < touchSlopPx
                                ) {
                                    val r = max(size.width * 0.64f, 235.dp.toPx())
                                    val arcCy = 8.dp.toPx() + r
                                    if (up.position.y < arcCy - r) dismissState()
                                }
                                break
                            }
                            // Konsumsi SEMUA pointer sejak DOWN — kepemilikan penuh.
                            event.changes.forEach { it.consume() }
                            val down = downPos
                            if (down == null) {
                                downPos = pressed.position
                                downY = pressed.position.y
                                dragStartState()
                                continue
                            }
                            val dy = pressed.position.y - downY
                            val dxTotal = pressed.position.x - down.x
                            if (!closing && dy > closeThreshold && abs(dy) > abs(dxTotal)) {
                                // 向下拖动 → 收起拨盘
                                closing = true
                                dismissState()
                            } else if (!closing) {
                                // 对数变焦：zoom *= 2^(dx/110dp)（geser kanan = zoom naik）
                                val dx = pressed.position.x - pressed.previousPosition.x
                                val newZoom = (zoomState * 2f.pow(dx / pxPerDoubling))
                                    .coerceIn(safeMinState, safeMaxState)
                                // 触觉棘轮：靠近 preset（log 距离 <0.035）时一次触觉，>0.08 重置
                                val logDist = presetsState.minOfOrNull { p ->
                                    abs(ln(newZoom / p) / ln(2f))
                                } ?: Float.MAX_VALUE
                                if (logDist < 0.035f && !inDetent) {
                                    inDetent = true
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                } else if (logDist > 0.08f) {
                                    inDetent = false
                                }
                                onZoomChange(newZoom)
                            }
                        }
                        dragEndState()
                    }
                }
        ) {
            // Busur SmoothCam edge-to-edge: arcCx = w/2, arcRadius = max(0.64×w, 235dp),
            // arcCy = 8dp + radius (pusat bisa di bawah canvas → bagian bawah ter-clip alami).
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(ZoomDialHeight - ZoomPillHeight)
                    .align(Alignment.BottomCenter)
            ) {
                val w = size.width
                val safeMin = minZoom.coerceAtLeast(0.1f)
                val safeMax = maxZoom.coerceAtLeast(safeMin * 1.05f)
                val radius = max(w * 0.64f, 235.dp.toPx())
                if (radius <= 0f) return@Canvas
                val cx = w / 2f
                val cy = 8.dp.toPx() + radius
                val ln2 = ln(2f)
                val px6 = 6.dp.toPx()
                val px15 = 15.dp.toPx()
                val px21 = 21.dp.toPx()

                fun tickPoint(r: Float, angDeg: Float): Offset {
                    val rad = Math.toRadians(angDeg.toDouble())
                    return Offset(cx + r * sin(rad).toFloat(), cy - r * cos(rad).toFloat())
                }
                // angle = log2(z/current) × 34° → zoom aktif SELALU di puncak (0°);
                // zoom LEBIH BESAR → sudut POSITIF → menghadap KANAN (x = cx + sin·r),
                // ala iOS/SmoothCam: geser kanan = zoom naik, 2x di kanan 1x, 0.5x di kiri.
                fun angleOf(z: Float): Float = (ln(z / zoomRatio) / ln2) * 34f
                fun fadeAlpha(angDeg: Float): Float =
                    1f - ((abs(angDeg) - 42f) / 16f).coerceIn(0f, 1f)

                // 半球底色 + 外沿
                drawArc(
                    color = Color.Black.copy(alpha = 0.55f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = true,
                    topLeft = Offset(cx - radius, cy - radius),
                    size = Size(radius * 2f, radius * 2f)
                )
                drawArc(
                    color = Color.White.copy(alpha = 0.18f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(cx - radius, cy - radius),
                    size = Size(radius * 2f, radius * 2f),
                    style = Stroke(width = 1.5.dp.toPx())
                )

                // TICK MINOR: tiap 0.1 step log2 (≈3.4°) dalam rentang ±58°
                val tickStepDeg = 3.4f
                val maxSteps = (58f / tickStepDeg).toInt()
                for (step in -maxSteps..maxSteps) {
                    val ang = step * tickStepDeg
                    // ang positif → sisi KANAN → zoom lebih besar (konsisten dengan angleOf)
                    val z = zoomRatio * 2f.pow(ang / 34f)
                    if (z < safeMin * 0.98f || z > safeMax * 1.02f) continue
                    val isMajor = presets.any { abs(ln(z / it) / ln2) < 0.045f }
                    if (isMajor) continue
                    val alpha = 82f / 255f * fadeAlpha(ang)
                    if (alpha <= 0.01f) continue
                    drawLine(
                        color = Color.White.copy(alpha = alpha),
                        start = tickPoint(radius - px15, ang),
                        end = tickPoint(radius - px6, ang),
                        strokeWidth = 1.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
                // TICK MAYOR: dekat preset (log-dist < 0.045), digambar setelah minor
                for (step in -maxSteps..maxSteps) {
                    val ang = step * tickStepDeg
                    val z = zoomRatio * 2f.pow(ang / 34f)
                    if (z < safeMin * 0.98f || z > safeMax * 1.02f) continue
                    if (!presets.any { abs(ln(z / it) / ln2) < 0.045f }) continue
                    val alpha = 235f / 255f * fadeAlpha(ang)
                    if (alpha <= 0.01f) continue
                    drawLine(
                        color = Color.White.copy(alpha = alpha),
                        start = tickPoint(radius - px21, ang),
                        end = tickPoint(radius - px6, ang),
                        strokeWidth = 1.6.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                // LABEL PRESET: 13.5sp bold di radius-38dp + focal '26MM' 9.5sp di radius-52dp,
                // hanya untuk preset, diputar mengikuti busur, fade di luar ±10..52°
                for (preset in presets) {
                    val ang = angleOf(preset)
                    if (abs(ang) > 58f) continue
                    val a = abs(ang)
                    val alpha = when {
                        a < 10f -> a / 10f
                        a > 52f -> ((58f - a) / 6f).coerceIn(0f, 1f)
                        else -> 1f
                    }
                    if (alpha < 0.05f) continue
                    val labelLayout = textMeasurer.measure(
                        text = formatZoomShort(preset),
                        style = TextStyle(
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White.copy(alpha = alpha),
                            shadow = ViewfinderTextShadow
                        )
                    )
                    val focalLayout = textMeasurer.measure(
                        text = "${(26f * preset).roundToInt()}MM",
                        style = TextStyle(
                            fontSize = 9.5.sp,
                            color = Color.White.copy(alpha = alpha * 0.7f),
                            shadow = ViewfinderTextShadow
                        )
                    )
                    withTransform({
                        rotate(degrees = ang, pivot = Offset(cx, cy))
                    }) {
                        drawText(
                            textLayoutResult = labelLayout,
                            topLeft = Offset(
                                cx - labelLayout.size.width / 2f,
                                cy - (radius - 38.dp.toPx()) - labelLayout.size.height / 2f
                            )
                        )
                        drawText(
                            textLayoutResult = focalLayout,
                            topLeft = Offset(
                                cx - focalLayout.size.width / 2f,
                                cy - (radius - 52.dp.toPx()) - focalLayout.size.height / 2f
                            )
                        )
                    }
                }

                // POINTER: segitiga accent kecil di apex (3.2dp × 15dp, 3dp dari atas busur)
                val tipY = cy - radius - 3.dp.toPx()
                val baseY = tipY - 15.dp.toPx()
                val halfW = 3.2.dp.toPx() / 2f
                drawPath(
                    path = Path().apply {
                        moveTo(cx, tipY)
                        lineTo(cx - halfW, baseY)
                        lineTo(cx + halfW, baseY)
                        close()
                    },
                    color = accentColor
                )

                // ANGKA AKTIF: 16.5sp bold accent di radius-40dp dari puncak
                // + sub-label 'MM' 10sp alpha 200 di radius-54dp
                val activeLayout = textMeasurer.measure(
                    text = formatZoomShort(zoomRatio),
                    style = TextStyle(
                        fontSize = 16.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = accentColor,
                        shadow = ViewfinderTextShadow
                    )
                )
                val mmLayout = textMeasurer.measure(
                    text = "MM",
                    style = TextStyle(
                        fontSize = 10.sp,
                        color = Color.White.copy(alpha = 200f / 255f),
                        shadow = ViewfinderTextShadow
                    )
                )
                drawText(
                    textLayoutResult = activeLayout,
                    topLeft = Offset(
                        cx - activeLayout.size.width / 2f,
                        cy - (radius - 40.dp.toPx()) - activeLayout.size.height / 2f
                    )
                )
                drawText(
                    textLayoutResult = mmLayout,
                    topLeft = Offset(
                        cx - mmLayout.size.width / 2f,
                        cy - (radius - 54.dp.toPx()) - mmLayout.size.height / 2f
                    )
                )
            }
        }
    }
}

/** formatZoomShort ala SmoothCam: 1 desimal jika <0.98, else dibulatkan. */
internal fun formatZoomShort(z: Float): String =
    if (z < 0.98f) String.format(java.util.Locale.US, "%.1f", z) else z.roundToInt().toString()

/** Extended zoom stops revealed when dragging the pill further left (4x..30x, capped by lens max). */
private val EXTENDED_ZOOM_STOPS = listOf(4f, 5f, 7.5f, 10f, 15f, 30f)

private fun buildEffectiveZoomStops(
    zoomStops: List<Float>,
    customZoomStop: Float?,
    replacedStopIndex: Int
): List<Float> {
    if (customZoomStop == null || replacedStopIndex !in zoomStops.indices) {
        return zoomStops
    }

    return zoomStops.toMutableList().apply {
        this[replacedStopIndex] = customZoomStop
    }
}
