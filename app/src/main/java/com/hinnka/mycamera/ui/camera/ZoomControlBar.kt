package com.hinnka.mycamera.ui.camera

import com.hinnka.mycamera.ui.prefs.preferenceValue
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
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
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zoom control bar, restyled after the iOS camera zoom UI.
 *
 * Layout & behaviour:
 *  - [ZoomButtonRow]: THREE circular buttons per page (iPhone style). Page 1 shows the
 *    3 key stops (lens/intrinsic stops preferred, e.g. 1x 2x 5x; fallback: first 3 stops).
 *    Horizontal swipe left/right pages through the remaining effective stops
 *    (including EXTENDED_ZOOM_STOPS 4/5/7.5/10/15/30) with a snapped, animated page
 *    transition. If the user zooms back below 1.3x while on a later page, the row
 *    auto-returns to page 1. The active stop is marked with a WHITE RING (outline)
 *    around its circular button; other buttons are dark semi-transparent circles.
 *    While actively zooming, the active button's label shows the live zoom ratio
 *    (e.g. 1.5) instead of the stop value. The old dot indicators are removed.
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
internal val ZoomDialHeight = 300.dp

// Tombol zoom gaya iPhone: 3 tombol bulat per halaman
private const val ZoomButtonPageSize = 3
private val ZoomButtonSize = 44.dp
private val ZoomButtonSpacing = 6.dp
private val ZoomPageGap = 20.dp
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
    val zoomButtonPages = remember(stopItems, macroCameras) {
        buildZoomButtonPages(stopItems, macroCameras)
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
            delay(2500)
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
                    zoomRatio = internalZoomRatio,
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
                    onDialOpen = {
                        beginContinuous()
                        dialVisible = true
                        lastInteractionTime = System.currentTimeMillis()
                    },
                    onDialDrag = { newZoom ->
                        internalZoomRatio = newZoom
                        onZoomChange(newZoom)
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
    macroCameras: List<CameraInfo>
): List<List<ZoomPageItem>> {
    val all: List<ZoomPageItem> =
        stopItems.map { ZoomPageItem.Stop(it) } + macroCameras.map { ZoomPageItem.Macro(it) }
    if (all.size <= 3) return listOf(all)
    val keyStops = all.filterIsInstance<ZoomPageItem.Stop>()
        .filter { it.item.isLensStop }
        .take(3)
    val firstPage = buildList {
        addAll(keyStops)
        if (size < 3) addAll(all.filterNot { it in keyStops }.take(3 - size))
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
    zoomRatio: Float,
    pages: List<List<ZoomPageItem>>,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    currentCameraId: String,
    dialGestureEnabled: Boolean,
    onZoomStopClick: (Float) -> Unit,
    onLensSwitch: (String) -> Unit,
    onDialOpen: () -> Unit,
    onDialDrag: (Float) -> Unit,
    onDialDragStart: () -> Unit,
    onDialDragEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val zoomState by rememberUpdatedState(zoomRatio)
    val pageStepPx = with(density) {
        (ZoomButtonSize * ZoomButtonPageSize + ZoomButtonSpacing * (ZoomButtonPageSize - 1) + ZoomPageGap).toPx()
    }
    val offsetPx = remember { Animatable(0f) }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }
    // Base shift: window hanya selebar 1 halaman, jadi row penuh harus digeser
    // agar halaman aktif berada tepat di tengah window (setengah total gap antar halaman)
    val pageCount = pages.size
    val interPageGapPx = with(density) { ZoomPageGap.toPx() }
    val baseShiftPx = ((pageCount - 1).coerceAtLeast(0)) * interPageGapPx / 2f

    // Snap halaman dengan animasi halus setiap kali currentPage berubah
    LaunchedEffect(currentPage, pages) {
        dragOffsetPx = 0f
        offsetPx.animateTo(-currentPage * pageStepPx, tween(220))
    }

    // Window selebar SATU halaman: hanya pages[currentPage] yang terlihat.
    // Row penuh (semua halaman) digeser dengan translationX lalu di-clip,
    // sehingga tombol halaman lain tidak "bocor" ke deretan yang tampil.
    Box(
        modifier = modifier
            .width(ZoomPageWidth)
            .clipToBounds(),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .graphicsLayer { translationX = baseShiftPx + offsetPx.value + dragOffsetPx }
                .pointerInput(pages, dialGestureEnabled, pageStepPx) {
                    var startX = 0f
                    var startY = 0f
                    var mode = 0 // 0 = belum tentu, 1 = horizontal (pindah halaman), 2 = dome
                    var dialStartZoom = 1f
                    val slop = 10.dp.toPx()
                    val dialThreshold = 28.dp.toPx()
                    detectDragGestures(
                        onDragStart = {
                            startX = it.x
                            startY = it.y
                            mode = 0
                        },
                        onDrag = { change, amount ->
                            when (mode) {
                                0 -> {
                                    val dx = change.position.x - startX
                                    val dy = change.position.y - startY
                                    if (dy < 0 && abs(dy) > dialThreshold && abs(dy) > abs(dx)) {
                                        if (dialGestureEnabled) {
                                            mode = 2
                                            dialStartZoom = zoomState
                                            onDialOpen()
                                            onDialDragStart()
                                        }
                                    } else if (abs(dx) > slop && abs(dx) > abs(dy)) {
                                        mode = 1
                                    }
                                }
                                1 -> {
                                    // Usap horizontal: geser deretan tombol antar halaman
                                    change.consume()
                                    dragOffsetPx += amount.x
                                }
                                2 -> {
                                    // Dome terbuka: lanjutkan zoom vertikal seperti pill lama
                                    change.consume()
                                    val dy = change.position.y - startY
                                    val sensitivity = 0.004f
                                    val newZoom = (dialStartZoom * exp(-dy.toDouble() * sensitivity).toFloat())
                                        .coerceIn(0.5f, 100f)
                                    onDialDrag(newZoom)
                                }
                            }
                        },
                        onDragEnd = {
                            if (mode == 2) onDialDragEnd()
                            if (mode == 1) {
                                val visual = offsetPx.value + dragOffsetPx
                                val target = ((-visual / pageStepPx).roundToInt())
                                    .coerceIn(0, (pages.size - 1).coerceAtLeast(0))
                                scope.launch {
                                    // mulai animasi snap dari posisi visual saat ini
                                    offsetPx.snapTo(visual)
                                    dragOffsetPx = 0f
                                    if (target != currentPage) onPageChange(target)
                                    else offsetPx.animateTo(-currentPage * pageStepPx, tween(220))
                                }
                            }
                            mode = 0
                        },
                        onDragCancel = {
                            if (mode == 2) onDialDragEnd()
                            if (mode == 1) {
                                scope.launch {
                                    offsetPx.snapTo(offsetPx.value + dragOffsetPx)
                                    dragOffsetPx = 0f
                                    offsetPx.animateTo(-currentPage * pageStepPx, tween(220))
                                }
                            }
                            mode = 0
                        }
                    )
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            pages.forEachIndexed { pageIndex, page ->
                page.forEachIndexed { i, entry ->
                    ZoomRoundButton(
                        entry = entry,
                        zoomRatio = zoomRatio,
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
                if (pageIndex != pages.lastIndex) Spacer(Modifier.width(ZoomPageGap))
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
 * 半球拨盘浮层：仅在按钮行向上滑动后出现，展示连续变焦大数值与刻度，
 * 沿弧线拖动进行精细变焦，松手后结算档位。
 * 关闭方式：向下拖动 / 点击浮层空白处（按钮行除外）/ 2.5 秒无操作自动关闭。
 */
@Composable
private fun ZoomDialOverlay(
    visible: Boolean,
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    onZoomChange: (Float) -> Unit,
    onDragStart: () -> Unit,
    onDragEnd: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeColor = AccentColor
    val textMeasurer = rememberTextMeasurer()
    val zoomState by rememberUpdatedState(zoomRatio)
    val dismissState by rememberUpdatedState(onDismiss)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        // requiredHeight: overlay harus 300dp penuh meski parent bar hanya 32dp
        // (height() biasa akan ter-coerce ke tinggi parent → dome jadi kecil & rusak)
        modifier = modifier
            .fillMaxWidth()
            .requiredHeight(ZoomDialHeight)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(ZoomDialHeight)
                .pointerInput(Unit) {
                    // 点击浮层（非按钮区域）关闭拨盘
                    detectTapGestures { dismissState() }
                }
                .pointerInput(minZoom, maxZoom) {
                    var downY = 0f
                    var closing = false
                    val closeThreshold = 48.dp.toPx()
                    detectDragGestures(
                        onDragStart = {
                            downY = it.y
                            closing = false
                            onDragStart()
                        },
                        onDrag = { change, dragAmount ->
                            val dy = change.position.y - downY
                            if (!closing && dy > closeThreshold && abs(dy) > abs(dragAmount.x)) {
                                // 向下拖动 → 关闭拨盘
                                closing = true
                                change.consume()
                                dismissState()
                            } else if (!closing) {
                                change.consume()
                                // 沿弧线（水平为主、垂直辅助）进行对数精细变焦
                                val total = dragAmount.x + dragAmount.y * 0.5f
                                val sensitivity = 0.0018f
                                val newZoom = (zoomState * exp(-total.toDouble() * sensitivity).toFloat())
                                    .coerceIn(minZoom.coerceAtLeast(0.1f), maxZoom)
                                onZoomChange(newZoom)
                            }
                        },
                        onDragEnd = { onDragEnd() },
                        onDragCancel = { onDragEnd() }
                    )
                }
        ) {
            // 半球 + 刻度：canvas menempel di dasar overlay, dome setengah lingkaran besar
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(ZoomDialHeight - ZoomPillHeight)
                    .align(Alignment.BottomCenter)
            ) {
                val w = size.width
                val h = size.height
                val safeMin = minZoom.coerceAtLeast(0.1f)
                val safeMax = maxZoom.coerceAtLeast(safeMin * 1.05f)
                val radius = min(min(w / 2f - 12.dp.toPx(), h), (ZoomDialHeight / 2f).toPx())
                if (radius <= 0f) return@Canvas
                val center = Offset(w / 2f, h)

                // 半球底色
                drawArc(
                    color = Color.Black.copy(alpha = 0.55f),
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = true,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2f, radius * 2f)
                )
                // 外沿
                drawArc(
                    color = Color.White.copy(alpha = 0.18f),
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2f, radius * 2f),
                    style = Stroke(width = 1.5.dp.toPx())
                )

                fun angleFor(zoom: Float): Float {
                    val clamped = zoom.coerceIn(safeMin, safeMax)
                    val t = ln(clamped.toDouble() / safeMin.toDouble()) /
                        ln(safeMax.toDouble() / safeMin.toDouble())
                    if (!t.isFinite()) return 180f
                    return (180f + 180f * t.toFloat()).coerceIn(180f, 360f)
                }

                // 主/次刻度（对数映射到 180°..360° 半圆弧）
                val majorSteps = listOf(0.5f, 1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f, 12f, 15f, 20f, 30f, 50f)
                val minorStep = if (safeMax <= 4f) 0.1f else 0.5f
                var tick = safeMin
                var guard = 0
                while (tick <= safeMax + 0.001f && guard < 200) {
                    if (!tick.isFinite()) break
                    val isMajor = majorSteps.any { abs(it - tick) < 0.01f }
                    val angle = angleFor(tick)
                    val rad = Math.toRadians(angle.toDouble())
                    val innerR = radius - (if (isMajor) 18.dp else 9.dp).toPx()
                    val outerR = radius - 3.dp.toPx()
                    drawLine(
                        color = if (isMajor) Color.White.copy(alpha = 0.8f) else Color.White.copy(alpha = 0.35f),
                        start = Offset(
                            center.x + innerR * cos(rad).toFloat(),
                            center.y + innerR * sin(rad).toFloat()
                        ),
                        end = Offset(
                            center.x + outerR * cos(rad).toFloat(),
                            center.y + outerR * sin(rad).toFloat()
                        ),
                        strokeWidth = (if (isMajor) 1.5f else 1f).dp.toPx()
                    )
                    if (isMajor) {
                        val layout = textMeasurer.measure(
                            text = formatZoomRatioLabel(tick),
                            style = TextStyle(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White.copy(alpha = 0.85f),
                                shadow = ViewfinderTextShadow
                            )
                        )
                        val labelR = innerR - 6.dp.toPx()
                        drawText(
                            textLayoutResult = layout,
                            topLeft = Offset(
                                center.x + labelR * cos(rad).toFloat() - layout.size.width / 2f,
                                center.y + labelR * sin(rad).toFloat() - layout.size.height / 2f
                            )
                        )
                    }
                    tick = ((tick + minorStep) * 10).roundToInt() / 10f
                    guard++
                }

                // 当前值弧线（高亮）
                val currentAngle = angleFor(zoomRatio)
                drawArc(
                    color = activeColor,
                    startAngle = 180f,
                    sweepAngle = (currentAngle - 180f).coerceAtLeast(0.5f),
                    useCenter = false,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2f, radius * 2f),
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            // 中央大数值（di tengah dome）
            Text(
                text = formatZoomRatioLabel(zoomRatio),
                style = TextStyle(
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    shadow = ViewfinderTextShadow,
                    textAlign = TextAlign.Center
                ),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 40.dp)
            )
        }
    }
}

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
