package com.hinnka.mycamera.ui.camera

import com.hinnka.mycamera.ui.prefs.preferenceValue
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import kotlin.math.min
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
private val ZoomDialLift = ZoomPillHeight + 8.dp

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
    val zoomState by rememberUpdatedState(zoomRatio)
    var dialStartZoom by remember { mutableFloatStateOf(1f) }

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
                        if (!started && dialGestureEnabled) {
                            // Usap ke atas dari tombol → buka dome
                            if (change.position.y - startY < -28.dp.toPx()) {
                                started = true
                                dialStartZoom = zoomState
                                onDialOpen()
                                onDialDragStart()
                            }
                        }
                        if (started) {
                            change.consume()
                            val dy = change.position.y - startY
                            val newZoom = (dialStartZoom * exp(-dy.toDouble() * 0.004f).toFloat())
                                .coerceIn(0.5f, 100f)
                            onDialDrag(newZoom)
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
                // Dome besar & dominan: radius mengikuti ketinggian canvas (dan lebar/2),
                // sehingga dome mengisi hampir seluruh overlay 420dp.
                // Dome edge-to-edge: radius = lebar/2 sehingga busur menyentuh KEDUA
                // tepi layar (dikurangi setengah stroke agar tidak ter-clip 1px).
                val radius = min(w / 2f, h) - 1.5f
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

                // Skala bergerak ala iOS: zoom saat ini SELALU di 270° (puncak dome).
                // Saat nilai zoom berubah (drag), TICK bergeser mulus sepanjang busur
                // (skala logaritmik → jarak antar tick konsisten, tanpa jitter).
                val degPerLog2 = 48f // 1 stop (2x) = 48° busur
                val majorStops = listOf(0.5f, 1f, 2f, 3f, 4f, 5f, 6f, 8f, 10f, 15f, 30f)
                val angleOfZoom: (Float) -> Float = { z ->
                    270f + degPerLog2 * (Math.log((z / zoomRatio).toDouble()) / Math.log(2.0)).toFloat()
                }
                val minLabelSeparation = 16f
                val apexClearance = 22f
                var lastLabelAngle = Float.NaN

                // Tick MINOR: tiap 1.2° konstan → rapat & merata sepanjang busur
                var a = 180f
                var guard = 0
                while (a <= 360f && guard < 400) {
                    val nearMajor = majorStops.any { s ->
                        val sa = angleOfZoom(s)
                        sa in 178f..362f && abs(sa - a) < 0.9f
                    }
                    if (!nearMajor) {
                        val rad = Math.toRadians(a.toDouble())
                        val cosA = cos(rad).toFloat()
                        val sinA = sin(rad).toFloat()
                        val outerR = radius - 2.dp.toPx()
                        val innerR = radius - 9.dp.toPx()
                        drawLine(
                            color = Color.White.copy(alpha = 0.35f),
                            start = Offset(center.x + innerR * cosA, center.y + innerR * sinA),
                            end = Offset(center.x + outerR * cosA, center.y + outerR * sinA),
                            strokeWidth = 1.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                    a += 1.2f
                    guard++
                }

                // Tick MAYOR + label: di stop eksak (0.5 1 2 3 4 5 6 8 10 15 30),
                // digambar SETELAH minor agar tidak tertutup.
                for (stop in majorStops) {
                    if (stop < safeMin * 0.98f || stop > safeMax * 1.02f) continue
                    val angle = angleOfZoom(stop)
                    if (angle < 178f || angle > 362f) continue
                    val rad = Math.toRadians(angle.toDouble())
                    val cosA = cos(rad).toFloat()
                    val sinA = sin(rad).toFloat()
                    val outerR = radius - 2.dp.toPx()
                    val innerR = radius - 16.dp.toPx()
                    drawLine(
                        color = Color.White.copy(alpha = 0.8f),
                        start = Offset(center.x + innerR * cosA, center.y + innerR * sinA),
                        end = Offset(center.x + outerR * cosA, center.y + outerR * sinA),
                        strokeWidth = 2.5f.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    val angularDistFromApex = abs(angle - 270f)
                    val angularDistFromLast =
                        if (lastLabelAngle.isNaN()) Float.MAX_VALUE else abs(angle - lastLabelAngle)
                    // Jangan label di dekat apex (angka utama) atau di tepi layar
                    val atEdge = angle < 186f || angle > 354f
                    if (angularDistFromApex >= apexClearance &&
                        angularDistFromLast >= minLabelSeparation && !atEdge
                    ) {
                        lastLabelAngle = angle
                        val label = formatZoomRatioLabel(stop)
                        val layout = textMeasurer.measure(
                            text = label,
                            style = TextStyle(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                shadow = ViewfinderTextShadow
                            )
                        )
                        val labelR = innerR - 8.dp.toPx()
                        drawText(
                            textLayoutResult = layout,
                            topLeft = Offset(
                                center.x + labelR * cosA - layout.size.width / 2f,
                                center.y + labelR * sinA - layout.size.height / 2f
                            )
                        )
                    }
                }

                // Penanda posisi saat ini: busur aksen pendek tetap di puncak dome
                drawArc(
                    color = activeColor,
                    startAngle = 258f,
                    sweepAngle = 24f,
                    useCenter = false,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2f, radius * 2f),
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            // 中央大数值（di tengah dome）— digambar TERAKHIR sehingga tidak pernah
            // tertutup tick; besar, bold, kontras tinggi.
            Text(
                text = formatZoomRatioLabel(zoomRatio),
                style = TextStyle(
                    fontSize = 52.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    shadow = ViewfinderTextShadow,
                    textAlign = TextAlign.Center
                ),
                maxLines = 1,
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
