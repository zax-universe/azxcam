package com.hinnka.mycamera.ui.camera

import com.hinnka.mycamera.ui.prefs.preferenceValue
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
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
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 显示模式：变焦倍率 or 35mm等效焦距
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

private val PillBackground = Color.Black.copy(alpha = 0.55f)
internal val ZoomPillHeight = 36.dp
private val PillItemWidth = 42.dp
internal val ZoomDialHeight = 300.dp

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
        // 半球拨盘浮层（向上伸出变焦条区域）
        if (isCameraReady) {
            ZoomDialOverlay(
                visible = dialVisible,
                zoomRatio = internalZoomRatio,
                minZoom = minZoom,
                maxZoom = maxZoom,
                stopItems = stopItems,
                macroCameras = macroCameras,
                currentCameraId = currentCameraIdState,
                onZoomChange = {
                    internalZoomRatio = it
                    onZoomChange(it)
                },
                onZoomStopClick = { stop ->
                    val targetStop = if (customZoomStop != null && stop == customZoomStop) originalStopRatio else stop
                    finishContinuous(hideDial = true)
                    onZoomStopClick(targetStop)
                },
                onLensSwitch = {
                    finishContinuous(hideDial = true)
                    onLensSwitch(it)
                },
                onDragStart = {
                    isDragging = true
                    beginContinuous()
                },
                onDragEnd = { finishContinuous(hideDial = true) },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(ZoomDialHeight - ZoomPillHeight))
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

                ZoomPill(
                    zoomRatio = internalZoomRatio,
                    stopItems = stopItems,
                    macroCameras = macroCameras,
                    currentCameraId = currentCameraIdState,
                    onZoomChange = {
                        beginContinuous()
                        internalZoomRatio = it
                        onZoomChange(it)
                    },
                    onZoomStopClick = { stop ->
                        val targetStop = if (customZoomStop != null && stop == customZoomStop) originalStopRatio else stop
                        customZoomStop = null
                        replacedStopIndex = -1
                        onZoomStopClick(targetStop)
                    },
                    onLensSwitch = onLensSwitch,
                    onDragStart = {
                        isDragging = true
                    },
                    onDragEnd = {
                        finishContinuous(hideDial = false)
                    },
                    onDialOpen = {
                        beginContinuous()
                        dialVisible = true
                        lastInteractionTime = System.currentTimeMillis()
                    },
                    modifier = Modifier.align(Alignment.Center)
                )
            }
        }
    }
}

/**
 * iOS 风格变焦胶囊：档位标签 + 每个档位下方的小圆点指示器。
 * 支持点击选择档位、沿胶囊水平拖动连续变焦、向上拖动打开半球拨盘。
 */
@Composable
private fun ZoomPill(
    zoomRatio: Float,
    stopItems: List<ZoomStopItem>,
    macroCameras: List<CameraInfo>,
    currentCameraId: String,
    onZoomChange: (Float) -> Unit,
    onZoomStopClick: (Float) -> Unit,
    onLensSwitch: (String) -> Unit,
    onDragStart: () -> Unit,
    onDragEnd: () -> Unit,
    onDialOpen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeColor = AccentColor
    val itemCount = stopItems.size + macroCameras.size
    val zoomState by rememberUpdatedState(zoomRatio)

    var pillSize by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(PillBackground)
            .onSizeChanged { pillSize = it }
            .height(ZoomPillHeight)
            .pointerInput(stopItems, macroCameras, currentCameraId) {
                var dragStart: Offset? = null
                var horizontalMode = false
                var dialMode = false
                var startZoom = 1f
                val slop = 10.dp.toPx()
                val dialThreshold = 28.dp.toPx()
                detectDragGestures(
                    onDragStart = {
                        dragStart = it
                        horizontalMode = false
                        dialMode = false
                        startZoom = zoomState
                        onDragStart()
                    },
                    onDrag = { change, dragAmount ->
                        val start = dragStart ?: return@detectDragGestures
                        if (!horizontalMode && !dialMode) {
                            val dy = change.position.y - start.y
                            val dx = abs(change.position.x - start.x)
                            if (dy < 0 && abs(dy) > dialThreshold && abs(dy) > dx) {
                                dialMode = true
                                startZoom = zoomState
                                onDialOpen()
                            } else if (dx > slop) {
                                horizontalMode = true
                            }
                        }
                        if (horizontalMode) {
                            change.consume()
                            val sensitivity = 0.002f
                            val newZoom = (zoomState * exp(-dragAmount.x * sensitivity)).toFloat()
                                .coerceIn(0.5f, 100f)
                            onZoomChange(newZoom)
                        } else if (dialMode) {
                            change.consume()
                            val dy = change.position.y - start.y
                            val sensitivity = 0.004f
                            val newZoom = (startZoom * exp(-dy.toDouble() * sensitivity).toFloat())
                                .coerceIn(0.5f, 100f)
                            onZoomChange(newZoom)
                        }
                    },
                    onDragEnd = {
                        val start = dragStart
                        if (start != null && !horizontalMode && !dialMode && pillSize != IntSize.Zero && itemCount > 0) {
                            // 视为点击：根据 x 坐标定位被点中的档位
                            val itemWidth = pillSize.width.toFloat() / itemCount
                            val index = ((start.x / itemWidth).toInt()).coerceIn(0, itemCount - 1)
                            if (index < stopItems.size) {
                                val item = stopItems[index]
                                val cameraId = item.targetCameraId(currentCameraId)
                                if (cameraId != null && cameraId != currentCameraId) {
                                    onLensSwitch(cameraId)
                                } else {
                                    onZoomStopClick(item.zoomRatio)
                                }
                            } else {
                                macroCameras.getOrNull(index - stopItems.size)?.let { onLensSwitch(it.cameraId) }
                            }
                        }
                        dragStart = null
                        onDragEnd()
                    },
                    onDragCancel = {
                        dragStart = null
                        onDragEnd()
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            stopItems.forEachIndexed { index, item ->
                ZoomPillItem(
                    label = formatZoomRatioLabel(item.zoomRatio),
                    isSelected = (item.containsCamera(currentCameraId) || item.cameraIds.isEmpty()) &&
                        abs(item.zoomRatio - zoomRatio) <= 0.03f,
                    activeColor = activeColor,
                    isLensStop = item.isLensStop,
                    onClick = {
                        val cameraId = item.targetCameraId(currentCameraId)
                        if (cameraId != null && cameraId != currentCameraId) {
                            onLensSwitch(cameraId)
                        } else {
                            onZoomStopClick(item.zoomRatio)
                        }
                    }
                )
                if (index != stopItems.lastIndex || macroCameras.isNotEmpty()) {
                    Spacer(Modifier.width(2.dp))
                }
            }

            macroCameras.forEach { macroCam ->
                val isSelected = macroCam.cameraId == currentCameraId
                Column(
                    modifier = Modifier
                        .width(PillItemWidth)
                        .pointerInput(macroCam.cameraId) {
                            detectTapGestures { onLensSwitch(macroCam.cameraId) }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = AppIcons.FilterVintage,
                        contentDescription = "Macro",
                        tint = if (isSelected) activeColor else Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    ZoomPillDot(isSelected = isSelected, activeColor = activeColor)
                }
            }
        }
    }
}

@Composable
private fun ZoomPillItem(
    label: String,
    isSelected: Boolean,
    activeColor: Color,
    isLensStop: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .width(PillItemWidth)
            .pointerInput(label, onClick) {
                detectTapGestures { onClick() }
            },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontSize = if (isSelected) 15.sp else 13.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                color = if (isSelected) Color.White else Color.White.copy(alpha = 0.75f),
                textDecoration = if (isLensStop) TextDecoration.Underline else TextDecoration.None,
                shadow = ViewfinderTextShadow,
                textAlign = TextAlign.Center
            ),
            maxLines = 1
        )
        // 档位下方的小圆点指示器：标记激活档位 / 最近档位
        ZoomPillDot(isSelected = isSelected, activeColor = activeColor)
    }
}

@Composable
private fun ZoomPillDot(isSelected: Boolean, activeColor: Color) {
    val dotSize by animateDpAsState(
        targetValue = if (isSelected) 5.dp else 3.dp,
        animationSpec = tween(120),
        label = "zoomPillDot"
    )
    Box(
        modifier = Modifier
            .padding(top = 1.dp)
            .size(6.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(dotSize)
                .clip(CircleShape)
                .background(if (isSelected) activeColor else Color.White.copy(alpha = 0.45f))
        )
    }
}

/**
 * 半球拨盘浮层：向上拖动变焦胶囊后出现，展示连续变焦大数值与刻度，
 * 沿弧线拖动进行精细变焦，松手后结算档位。
 */
@Composable
private fun ZoomDialOverlay(
    visible: Boolean,
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    stopItems: List<ZoomStopItem>,
    macroCameras: List<CameraInfo>,
    currentCameraId: String,
    onZoomChange: (Float) -> Unit,
    onZoomStopClick: (Float) -> Unit,
    onLensSwitch: (String) -> Unit,
    onDragStart: () -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeColor = AccentColor
    val textMeasurer = rememberTextMeasurer()
    val zoomState by rememberUpdatedState(zoomRatio)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(ZoomDialHeight)
                .pointerInput(minZoom, maxZoom) {
                    detectDragGestures(
                        onDragStart = { onDragStart() },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            // 沿弧线（水平为主、垂直辅助）进行对数精细变焦
                            val total = dragAmount.x + dragAmount.y * 0.5f
                            val sensitivity = 0.0018f
                            val newZoom = (zoomState * exp(-total.toDouble() * sensitivity).toFloat())
                                .coerceIn(minZoom, maxZoom)
                            onZoomChange(newZoom)
                        },
                        onDragEnd = { onDragEnd() },
                        onDragCancel = { onDragEnd() }
                    )
                }
        ) {
            // 半球 + 刻度
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(ZoomDialHeight - ZoomPillHeight)
            ) {
                val w = size.width
                val h = size.height
                val radius = min(w / 2f - 12.dp.toPx(), h)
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
                    val clamped = zoom.coerceIn(minZoom, maxZoom)
                    val t = ln(clamped.toDouble() / minZoom.toDouble()) /
                        ln(maxZoom.toDouble() / minZoom.toDouble())
                    return (180f + 180f * t.toFloat()).coerceIn(180f, 360f)
                }

                // 主/次刻度（对数映射到 180°..360° 半圆弧）
                val majorSteps = listOf(0.5f, 1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f, 12f, 15f, 20f, 30f, 50f)
                val minorStep = if (maxZoom <= 4f) 0.1f else 0.5f
                var tick = minZoom
                var guard = 0
                while (tick <= maxZoom + 0.001f && guard < 200) {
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

            // 中央大数值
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
                    .padding(bottom = 20.dp)
            )

            // 底部档位胶囊（与 iOS 拨盘一致，可点击直接跳档）
            ZoomPill(
                zoomRatio = zoomRatio,
                stopItems = stopItems,
                macroCameras = macroCameras,
                currentCameraId = currentCameraId,
                onZoomChange = onZoomChange,
                onZoomStopClick = onZoomStopClick,
                onLensSwitch = onLensSwitch,
                onDragStart = onDragStart,
                onDragEnd = onDragEnd,
                onDialOpen = {},
                modifier = Modifier
                    .align(Alignment.BottomCenter)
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
