package com.hinnka.mycamera.ui.camera

import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.data.LivePhotoQualityMode
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import com.hinnka.mycamera.gyro.stabilizer.GyroEisLevel
import com.hinnka.mycamera.gyro.stabilizer.GyroEisIndicator
import com.hinnka.mycamera.ui.theme.AccentColor
import com.hinnka.mycamera.R
import com.hinnka.mycamera.ui.components.PhysicalButton
import com.hinnka.mycamera.ui.prefs.rememberPreference
import com.hinnka.mycamera.data.UserPreferences
import com.hinnka.mycamera.video.CaptureMode
import com.hinnka.mycamera.video.VideoCapabilities
import com.hinnka.mycamera.video.VideoConfig
import com.hinnka.mycamera.video.VideoLogProfile
import com.hinnka.mycamera.video.VideoResolutionPreset
import com.hinnka.mycamera.video.VideoStabilizationMode
import com.hinnka.mycamera.ui.icons.AppIcons

@Composable
fun CameraTopBar(
    captureMode: CaptureMode,
    isRecording: Boolean,
    recordingElapsedMs: Long,
    flashMode: Int,
    onFlashToggle: () -> Unit,
    timerSeconds: Int,
    onTimerToggle: () -> Unit,
    isFilterPanelOpen: Boolean,
    onFilterClick: () -> Unit,
    cameraSwitchEnabled: Boolean,
    onSwitchCameraClick: () -> Unit,
    useLivePhoto: Boolean,
    livePhotoToggleEnabled: Boolean,
    onLivePhotoToggle: () -> Unit,
    livePhotoQualityMode: LivePhotoQualityMode = LivePhotoQualityMode.QUALITY,
    onLivePhotoQualityModeChange: (LivePhotoQualityMode) -> Unit = {},
    videoConfig: VideoConfig,
    videoCapabilities: VideoCapabilities,
    vendorEisActive: Boolean = false,
    onVideoTorchToggle: () -> Unit,
    onVideoStabilizationModeChange: (VideoStabilizationMode) -> Unit,
    onVideoResolutionClick: () -> Unit,
    onVideoFpsClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (captureMode == CaptureMode.VIDEO) {
        Box(modifier = modifier) {
            VideoTopBar(
                isRecording = isRecording,
                recordingElapsedMs = recordingElapsedMs,
                videoConfig = videoConfig,
                videoCapabilities = videoCapabilities,
                vendorEisActive = vendorEisActive,
                cameraSwitchEnabled = cameraSwitchEnabled,
                onSwitchCameraClick = onSwitchCameraClick,
                onVideoTorchToggle = onVideoTorchToggle,
                onVideoStabilizationModeChange = onVideoStabilizationModeChange,
                onVideoResolutionClick = onVideoResolutionClick,
                onVideoFpsClick = onVideoFpsClick,
                onSettingsClick = onSettingsClick,
                modifier = Modifier.fillMaxWidth()
            )
            // Real-time gyro EIS chip (Fase 2); the composable self-hides when inactive.
            GyroEisIndicator(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(top = 6.dp, start = 168.dp)
            )
            // OEM vendor EIS chip: only visible while the device actually
            // echoes a probed vendor stabilization key back in CaptureResults.
            if (vendorEisActive) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(top = 6.dp, start = 216.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "EIS·OEM",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
        return
    }

    var showLivePhotoQualityMenu by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 32.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            PhysicalButton(
                modifier = Modifier.size(36.dp),
                onClick = onFlashToggle
            ) {
            Icon(
                imageVector = when (flashMode) {
                    0 -> AppIcons.FlashOff
                    1 -> AppIcons.FlashOn
                    2 -> AppIcons.FlashlightOn
                    else -> AppIcons.FlashOff
                },
                modifier = Modifier.size(20.dp).autoRotate(),
                contentDescription = stringResource(R.string.flash),
                tint = Color.White
            )
        }

        PhysicalButton(
            modifier = Modifier.size(36.dp),
            onClick = onTimerToggle
        ) {
            if (timerSeconds > 0) {
                Text(
                    text = "${timerSeconds}s",
                    color = AccentColor,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.autoRotate()
                )
            } else {
                Icon(
                    imageVector = AppIcons.Timer,
                    contentDescription = stringResource(R.string.timer),
                    modifier = Modifier.size(20.dp).autoRotate(),
                    tint = Color.White
                )
            }
        }

        PhysicalButton(
            modifier = Modifier.size(36.dp),
            onClick = onLivePhotoToggle,
            onLongClick = { if (livePhotoToggleEnabled) showLivePhotoQualityMenu = true },
            enabled = livePhotoToggleEnabled
        ) {
            Icon(
                painterResource(R.drawable.ic_live_photo),
                contentDescription = stringResource(R.string.settings_use_live_photo),
                modifier = Modifier.size(20.dp).autoRotate(),
                tint = when {
                    !livePhotoToggleEnabled -> Color.White.copy(alpha = 0.3f)
                    useLivePhoto -> AccentColor
                    else -> Color.White
                }
            )
        }
        // Long-press the Live Photo icon opens the still-quality chooser.
        // Single tap keeps the plain ON/OFF toggle. The menu hosts itself here
        // so it anchors under the button regardless of the bar layout.
        Box {
            LivePhotoQualityMenu(
                expanded = showLivePhotoQualityMenu,
                selected = livePhotoQualityMode,
                onDismiss = { showLivePhotoQualityMenu = false },
                onSelect = {
                    onLivePhotoQualityModeChange(it)
                    showLivePhotoQualityMenu = false
                }
            )
        }

        // Filter / LUT preset button (moved here from the right of the shutter).
        // Icon matches its top-bar neighbours (same 36dp target, 20dp glyph).
        PhysicalButton(
            modifier = Modifier.size(36.dp),
            onClick = onFilterClick
        ) {
            Icon(
                imageVector = AppIcons.ColorFilters,
                contentDescription = stringResource(R.string.filters_panel),
                modifier = Modifier.size(20.dp).autoRotate(),
                tint = if (isFilterPanelOpen) AccentColor else Color.White
            )
        }

        PhysicalButton(
            modifier = Modifier.size(36.dp),
            onClick = onSettingsClick
        ) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = stringResource(R.string.settings),
                modifier = Modifier.size(20.dp).autoRotate(),
                tint = Color.White
            )
        }
        }
        // Fase 2b: stabilized preview chip; the composable self-hides when
        // inactive (vendor OIS present, gyro missing, or preference off).
        GyroEisIndicator(
            captureMode = captureMode,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(top = 6.dp, start = 12.dp)
        )
    }
}

@Composable
private fun VideoTopBar(
    isRecording: Boolean,
    recordingElapsedMs: Long,
    videoConfig: VideoConfig,
    videoCapabilities: VideoCapabilities,
    vendorEisActive: Boolean,
    cameraSwitchEnabled: Boolean,
    onSwitchCameraClick: () -> Unit,
    onVideoTorchToggle: () -> Unit,
    onVideoStabilizationModeChange: (VideoStabilizationMode) -> Unit,
    onVideoResolutionClick: () -> Unit,
    onVideoFpsClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 24.dp, start = 8.dp, end = 8.dp)
            .height(56.dp),
        contentAlignment = Alignment.Center
    ) {
        if (isRecording) {
            RecordingHud(
                elapsedMs = recordingElapsedMs,
                videoConfig = videoConfig
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Settings Readouts (Left)
                VideoParameterCluster(
                    videoConfig = videoConfig,
                    onResolutionClick = onVideoResolutionClick,
                    onFpsClick = onVideoFpsClick,
                    modifier = Modifier.weight(1f, fill = false)
                )

                // Quick Action Toggles (Right)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    VideoActionIcon(
                        icon = if (videoConfig.torchEnabled) AppIcons.FlashlightOn else AppIcons.FlashlightOff,
                        active = videoConfig.torchEnabled,
                        enabled = videoCapabilities.supportsTorch,
                        onClick = onVideoTorchToggle,
                        contentDescription = stringResource(R.string.video_torch_chip)
                    )

                    if (videoCapabilities.availableStabilizationModes.size > 1) {
                        VideoStabilizationMenu(
                            videoConfig = videoConfig,
                            videoCapabilities = videoCapabilities,
                            vendorEisActive = vendorEisActive,
                            onVideoStabilizationModeChange = onVideoStabilizationModeChange
                        )
                    }

                    VideoActionIcon(
                        icon = AppIcons.Cameraswitch,
                        active = false,
                        enabled = cameraSwitchEnabled,
                        onClick = onSwitchCameraClick,
                        contentDescription = stringResource(R.string.switch_camera)
                    )
                    VideoActionIcon(
                        icon = Icons.Default.Settings,
                        active = false,
                        enabled = true,
                        onClick = onSettingsClick,
                        contentDescription = stringResource(R.string.settings)
                    )
                }
            }
        }
    }
}

@Composable
private fun VideoParameterCluster(
    videoConfig: VideoConfig,
    onResolutionClick: () -> Unit,
    onFpsClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        color = Color.Black.copy(alpha = 0.35f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.1f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val resLabel = when (videoConfig.resolution) {
                VideoResolutionPreset.MAX -> stringResource(R.string.video_resolution_max)
                VideoResolutionPreset.UHD_2160P -> "4K"
                VideoResolutionPreset.FHD_1080P -> "1080p"
                VideoResolutionPreset.HD_720P -> "720p"
            }
            ParameterText(resLabel, onResolutionClick)

            ParameterDivider()

            ParameterText("${videoConfig.fps.fps} fps", onFpsClick)
        }
    }
}

@Composable
private fun ParameterText(
    text: String,
    onClick: () -> Unit,
    tint: Color = Color.White,
    enabled: Boolean = true
) {
    Text(
        text = text,
        color = if (enabled) tint else tint.copy(alpha = 0.4f),
        style = MaterialTheme.typography.labelLarge.copy(
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            letterSpacing = 0.sp
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .pressScale()
            .padding(horizontal = 4.dp, vertical = 2.dp)
    )
}

@Composable
private fun ParameterDivider() {
    Box(
        modifier = Modifier
            .size(1.dp, 12.dp)
            .background(Color.White.copy(alpha = 0.2f))
    )
}

@Composable
private fun VideoActionIcon(
    icon: ImageVector,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    contentDescription: String
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(36.dp).pressScale()
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(20.dp).autoRotate(),
            tint = if (enabled) {
                if (active) AccentColor else Color.White
            } else {
                Color.White.copy(alpha = 0.3f)
            }
        )
    }
}

@Composable
private fun VideoStabilizationMenu(
    videoConfig: VideoConfig,
    videoCapabilities: VideoCapabilities,
    vendorEisActive: Boolean,
    onVideoStabilizationModeChange: (VideoStabilizationMode) -> Unit
) {
    // State lives in UserPreferences (same source SettingsScreen uses); the UI only shows it
    // and sends actions. Gyro level + vendor keys have no ViewModel setter yet (backend agent
    // to add); writing through the preference repository matches SettingsScreen's mechanism.
    var gyroEnabled by rememberPreference(UserPreferences::gyroVideoEisEnabled)
    var gyroLevel by rememberPreference(UserPreferences::gyroEisLevel)
    var vendorEnabled by rememberPreference(UserPreferences::vendorEisEnabled)
    val context = LocalContext.current
    val hasGyro = remember(context) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
    }
    var expanded by remember { mutableStateOf(false) }
    val legacyMode = videoConfig.stabilizationMode

    Box {
        VideoActionIcon(
            icon = AppIcons.Stabilization,
            active = gyroEnabled || vendorEnabled || legacyMode != VideoStabilizationMode.OFF,
            enabled = true,
            onClick = { expanded = true },
            contentDescription = stringResource(R.string.settings_video_stabilization_default)
        )
        // Active-mode chip on the icon, e.g. "EIS 2×".
        val chip = when {
            gyroEnabled && gyroLevel == GyroEisLevel.HIGH -> "EIS 2×"
            gyroEnabled -> "GYRO"
            vendorEnabled -> "OEM"
            legacyMode == VideoStabilizationMode.EIS -> "EIS"
            legacyMode == VideoStabilizationMode.OIS -> "OIS"
            legacyMode == VideoStabilizationMode.ENHANCED -> "MGC"
            else -> null
        }
        if (chip != null) {
            Text(
                text = chip,
                color = if (gyroEnabled || vendorEnabled) AccentColor else Color.White,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 4.dp)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            // 1) OFF
            DropdownMenuItem(
                text = { Text(videoStabilizationModeLabel(VideoStabilizationMode.OFF)) },
                onClick = {
                    expanded = false
                    gyroEnabled = false
                    vendorEnabled = false
                    onVideoStabilizationModeChange(VideoStabilizationMode.OFF)
                },
                trailingIcon = if (
                    !gyroEnabled && !vendorEnabled &&
                    legacyMode == VideoStabilizationMode.OFF
                ) {
                    { Icon(Icons.Default.Check, contentDescription = null) }
                } else null
            )
            HorizontalDivider()
            // 2) Gyro EIS AzxCam + sub-pilihan Normal / Tinggi (2×)
            DropdownMenuItem(
                text = { Text(stringResource(R.string.settings_stabilizer_menu_gyro)) },
                onClick = {
                    expanded = false
                    vendorEnabled = false
                    onVideoStabilizationModeChange(VideoStabilizationMode.OFF)
                    gyroEnabled = true
                },
                enabled = hasGyro,
                trailingIcon = if (gyroEnabled) {
                    { Icon(Icons.Default.Check, contentDescription = null) }
                } else null
            )
            GyroEisLevel.entries.forEach { level ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (level == GyroEisLevel.HIGH) stringResource(R.string.settings_stabilizer_menu_gyro_level_high) else stringResource(R.string.settings_stabilizer_menu_gyro_level_normal),
                            color = if (gyroEnabled) Color.White else Color.White.copy(alpha = 0.38f)
                        )
                    },
                    onClick = {
                        expanded = false
                        vendorEnabled = false
                        onVideoStabilizationModeChange(VideoStabilizationMode.OFF)
                        gyroLevel = level
                        gyroEnabled = true
                    },
                    enabled = hasGyro,
                    trailingIcon = if (gyroEnabled && gyroLevel == level) {
                        { Icon(Icons.Default.Check, contentDescription = null) }
                    } else null
                )
            }
            HorizontalDivider()
            // 3) EIS OEM / Vendor — hanya bila device mendukung (vendor key diterima).
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(R.string.settings_stabilizer_menu_vendor),
                        color = if (vendorEisActive) Color.White else Color.White.copy(alpha = 0.38f)
                    )
                },
                onClick = {
                    expanded = false
                    gyroEnabled = false
                    onVideoStabilizationModeChange(VideoStabilizationMode.OFF)
                    vendorEnabled = true
                },
                enabled = vendorEisActive,
                trailingIcon = if (vendorEnabled) {
                    { Icon(Icons.Default.Check, contentDescription = null) }
                } else null
            )
            HorizontalDivider()
            // 4) Mode bawaan Photon (OIS / MGC / EIS) — tetap tersedia.
            videoCapabilities.availableStabilizationModes
                .filter { it != VideoStabilizationMode.OFF }
                .forEach { mode ->
                    DropdownMenuItem(
                        text = { Text(videoStabilizationModeLabel(mode)) },
                        onClick = {
                            expanded = false
                            gyroEnabled = false
                            vendorEnabled = false
                            onVideoStabilizationModeChange(mode)
                        },
                        trailingIcon = if (!gyroEnabled && !vendorEnabled && legacyMode == mode) {
                            { Icon(Icons.Default.Check, contentDescription = null) }
                        } else null
                    )
                }
            HorizontalDivider()
            Text(
                text = stringResource(R.string.settings_stabilizer_menu_exclusive_hint),
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun videoStabilizationModeLabel(mode: VideoStabilizationMode): String {
    return when (mode) {
        VideoStabilizationMode.OFF ->
            stringResource(R.string.settings_video_stabilization_mode_off)
        VideoStabilizationMode.EIS ->
            stringResource(R.string.settings_video_stabilization_mode_eis)
        VideoStabilizationMode.OIS ->
            stringResource(R.string.settings_video_stabilization_mode_ois)
        VideoStabilizationMode.ENHANCED ->
            stringResource(R.string.settings_video_stabilization_mode_enhanced)
    }
}

@Composable
private fun RecordingHud(
    elapsedMs: Long,
    videoConfig: VideoConfig,
    modifier: Modifier = Modifier
) {
    val infiniteTransition = rememberInfiniteTransition(label = "recBlink")
    val dotAlpha by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.3f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800),
            repeatMode = RepeatMode.Reverse
        ),
        label = "recDotAlpha"
    )
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            color = Color.Black.copy(alpha = 0.5f),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.1f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(Color.Red.copy(alpha = dotAlpha))
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = formatRecordingDuration(elapsedMs),
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.5.sp
                    )
                )
            }
        }

        Row(
            modifier = Modifier.padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (videoConfig.resolution == VideoResolutionPreset.MAX) {
                    stringResource(R.string.video_resolution_max)
                } else {
                    videoConfig.resolution.displayName
                },
                color = Color.White.copy(alpha = 0.6f),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold
            )
            Box(Modifier.size(3.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.4f)))
            Text(
                text = "${videoConfig.fps.fps} FPS",
                color = Color.White.copy(alpha = 0.6f),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold
            )
            if (videoConfig.logProfile != VideoLogProfile.OFF) {
                Box(Modifier.size(3.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.4f)))
                Text(
                    text = "LOG",
                    color = AccentColor.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}


/**
 * Mini menu shown on long-press of the Live Photo top-bar icon: pick the still
 * quality mode ('Kualitas Tinggi' = full-res single frame, 'Hemat' = legacy
 * preview-slot path). The selected entry carries a check indicator.
 */
@Composable
private fun LivePhotoQualityMenu(
    expanded: Boolean,
    selected: LivePhotoQualityMode,
    onDismiss: () -> Unit,
    onSelect: (LivePhotoQualityMode) -> Unit
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss
    ) {
        Text(
            text = stringResource(R.string.live_photo_quality_title),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
        LivePhotoQualityMenuItem(
            label = stringResource(R.string.live_photo_quality_high),
            isSelected = selected == LivePhotoQualityMode.QUALITY,
            onClick = { onSelect(LivePhotoQualityMode.QUALITY) }
        )
        LivePhotoQualityMenuItem(
            label = stringResource(R.string.live_photo_quality_economy),
            isSelected = selected == LivePhotoQualityMode.ECONOMY,
            onClick = { onSelect(LivePhotoQualityMode.ECONOMY) }
        )
    }
}

@Composable
private fun LivePhotoQualityMenuItem(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        text = {
            Text(
                text = label,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isSelected) AccentColor else MaterialTheme.colorScheme.onSurface
            )
        },
        trailingIcon = {
            if (isSelected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = AccentColor,
                    modifier = Modifier.size(16.dp)
                )
            }
        },
        onClick = onClick
    )
}

private fun formatRecordingDuration(elapsedMs: Long): String {
    val totalSeconds = (elapsedMs / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d".format(minutes, seconds)
}
