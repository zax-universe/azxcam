package com.hinnka.mycamera.gyro.stabilizer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.R
import com.hinnka.mycamera.data.ContentRepository
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.video.CaptureMode
import com.hinnka.mycamera.video.VideoStabilizationMode

/**
 * Small top-bar chip shown while real-time gyro EIS (Fase 2) is active in
 * video mode. Reads the preference + vendor/gyro availability directly so it
 * can live in a dedicated composable without coupling to the camera screen.
 */
@Composable
fun GyroEisIndicator(modifier: Modifier = Modifier, captureMode: CaptureMode = CaptureMode.VIDEO) {
    val context = LocalContext.current
    val repository = remember {
        try {
            ContentRepository.getInstance(context).userPreferencesRepository
        } catch (e: Exception) {
            PLog.w("GyroEisIndicator", "Repository unavailable", e)
            null
        }
    }
    if (repository == null) return
    val prefEnabled by remember(repository) {
        repository.flow { it.gyroVideoEisEnabled }
    }.collectAsState(initial = false)
    val stabilizedPreviewEnabled by remember(repository) {
        repository.flow { it.stabilizedPreviewEnabled }
    }.collectAsState(initial = false)
    val stabilizationMode by remember(repository) {
        repository.flow { it.videoStabilizationMode }
    }.collectAsState(initial = VideoStabilizationMode.OIS)

    val hasGyro = remember {
        (context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
            ?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
    }
    val vendorOis = remember {
        StabilizationEngine.isVendorOpticalStabilizationAvailable(context)
    }
    // The chip is a guarantee that the warp is actually applied, so it must
    // reflect the shared engine's real state — not just the preference.
    val engine = remember {
        try {
            ContentRepository.getInstance(context).gyroEisEngine
        } catch (e: Exception) {
            PLog.w("GyroEisIndicator", "Engine unavailable", e)
            null
        }
    }
    val engineRunning = engine?.isRunning == true
    val hasUsableSensor = engine?.hasGyroSensor == true
    // Poll the engine once per second so the chip tracks start/stop (the
    // engine state is volatile, not a Compose state).
    var enginePoll by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            enginePoll++
        }
    }
    // Read the poll counter so changes recompose this composable.
    val engineStateStamp = enginePoll
    val engineRunningNow = engineStateStamp >= 0 && engine?.isRunning == true
    val hasUsableSensorNow = engineStateStamp >= 0 && engine?.hasGyroSensor == true
    val videoEisActive = prefEnabled &&
        captureMode == CaptureMode.VIDEO &&
        stabilizationMode != VideoStabilizationMode.EIS &&
        stabilizationMode != VideoStabilizationMode.ENHANCED
    // Fase 2b: photo/live-photo stabilized preview chip.
    val previewEisActive = stabilizedPreviewEnabled &&
        captureMode != CaptureMode.VIDEO &&
        !vendorOis
    val gyroEisLevelPref by remember(repository) {
        repository.flow { it.gyroEisLevel }
    }.collectAsState(initial = GyroEisLevel.DEFAULT)
    val prefsActive = videoEisActive || previewEisActive

    // Sensor missing entirely: tell the user EIS cannot work instead of a
    // fake "active" chip.
    if (prefsActive && !hasUsableSensorNow) {
        Text(
            text = stringResource(R.string.eis_unavailable),
            fontSize = 10.sp,
            color = Color(0xFFFFB74D),
            modifier = modifier
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        return
    }
    if (!prefsActive || !engineRunningNow) return
    // Effective zoom indicator: EIS reserves a proportional crop so the warp
    // never samples outside the frame (Standar 1.3x, Tinggi 1.5x). The full
    // effective zoom (crop × user zoom, clamped to maxZoom) is computed by the
    // camera screen once a user zoom is applied; this chip shows the EIS share.
    Text(
        text = stringResource(R.string.eis_indicator) +
            " " + "%.1fx".format(gyroEisLevelPref.cropScale),
        fontSize = 10.sp,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/**
 * Resolves whether the real-time gyro EIS should currently be applied for the
 * given capture mode. Shared by the indicator and the GL wiring so both agree.
 */
fun resolveGyroEisActive(context: Context, captureMode: CaptureMode): Boolean {
    if (captureMode != CaptureMode.VIDEO) return false
    val repository = try {
        ContentRepository.getInstance(context).userPreferencesRepository
    } catch (e: Exception) {
        return false
    }
    val prefs = repository.current
    if (!prefs.gyroVideoEisEnabled) return false
    if (prefs.videoStabilizationMode == VideoStabilizationMode.EIS ||
        prefs.videoStabilizationMode == VideoStabilizationMode.ENHANCED
    ) {
        // Vendor electronic stabilization (CONTROL_VIDEO_STABILIZATION_MODE / EIS+)
        // is already active for the video path; app-level EIS must stay off.
        return false
    }
    return true
}
