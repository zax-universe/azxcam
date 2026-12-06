package com.hinnka.mycamera.ui.settings

import android.content.Context
import android.hardware.CameraCharacteristics
import android.hardware.CameraManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.data.ContentRepository
import com.hinnka.mycamera.gyro.stabilizer.StabilizationEngine
import com.hinnka.mycamera.gyro.vendor.VendorEisKeys
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Diagnostik Sensor (Settings): lets the user verify on-device — without adb —
 * which IMU sensors exist, the measured gyro sampling rate, whether the real-
 * time EIS engine is actually running (tier, sensor, crop, level) and the last
 * correction-magnitude telemetry, plus which vendor EIS keys the HAL exposes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SensorDiagnosticsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    BackHandler { onBack() }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Diagnostik Sensor") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Kembali")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SensorListSection(context)
            SectionDivider()
            EngineStatusSection(context)
            SectionDivider()
            VendorEisSection(context)
        }
    }
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(color = Color.White.copy(alpha = 0.1f))
}

@Composable
private fun StatusLine(label: String, value: String, ok: Boolean? = null) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = Color.White.copy(alpha = 0.7f),
            modifier = Modifier.weight(0.45f),
        )
        Text(
            text = value,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            color = when (ok) {
                true -> Color(0xFF81C784)
                false -> Color(0xFFE57373)
                null -> Color.White
            },
            modifier = Modifier.weight(0.55f),
        )
    }
}

@Composable
private fun SensorListSection(context: Context) {
    val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    // Measured gyro rate: count delivered events over a 1.5 s window.
    var measuredGyroHz by remember { mutableStateOf<Float?>(null) }
    DisposableEffect(sensorManager) {
        val gyro = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
        var count = 0
        var windowStartNs = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (windowStartNs == 0L) windowStartNs = System.nanoTime()
                count++
                val elapsed = System.nanoTime() - windowStartNs
                if (elapsed >= 1_500_000_000L) {
                    measuredGyroHz = count * 1_000_000_000f / elapsed
                    count = 0
                    windowStartNs = System.nanoTime()
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        gyro?.let {
            try {
                sensorManager?.registerListener(listener, it, SensorManager.SENSOR_DELAY_FASTEST)
            } catch (e: Exception) {
                PLog.w("SensorDiagnostics", "gyro rate measurement failed", e)
            }
        }
        onDispose {
            gyro?.let { sensorManager?.unregisterListener(listener, it) }
        }
    }

    SectionCard(title = "Sensor terdeteksi") {
        val sensorTypes = listOf(
            "Gyroscope" to intArrayOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED),
            "Rotation Vector" to intArrayOf(Sensor.TYPE_ROTATION_VECTOR),
            "Geomagnetic Rotation Vector" to
                intArrayOf(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR),
            "Accelerometer" to intArrayOf(Sensor.TYPE_ACCELEROMETER),
        )
        for ((label, types) in sensorTypes) {
            val sensor = types.firstNotNullOfOrNull { sensorManager?.getDefaultSensor(it) }
            StatusLine(
                label = label,
                value = if (sensor != null) {
                    sensor.name + " (vendor: " + sensor.vendor + ")"
                } else {
                    "tidak ada"
                },
                ok = sensor != null,
            )
        }
        StatusLine(
            label = "Gyro rate terukur",
            value = measuredGyroHz?.let { "${it.roundToInt()} Hz" } ?: "mengukur...",
            ok = measuredGyroHz?.let { it >= 100f },
        )
    }
}

@Composable
private fun EngineStatusSection(context: Context) {
    val engine = remember {
        try {
            ContentRepository.getInstance(context).gyroEisEngine
        } catch (e: Exception) {
            PLog.w("SensorDiagnostics", "Engine unavailable", e)
            null
        }
    }
    // Poll once per second; the engine exposes volatile state, not flows.
    var stamp by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            stamp++
        }
    }
    SectionCard(title = "Status Engine EIS (GyroEis)") {
        if (engine == null) {
            StatusLine(label = "Engine", value = "tidak tersedia", ok = false)
            return@SectionCard
        }
        @Suppress("UNUSED_EXPRESSION")
        stamp // recomposition trigger
        val telemetry = engine.lastTelemetrySnapshot()
        StatusLine(
            label = "Engine",
            value = if (engine.isRunning) "RUNNING" else "mati",
            ok = engine.isRunning,
        )
        StatusLine(label = "Tier orientasi", value = engine.orientationTier.name)
        StatusLine(label = "Sensor aktif", value = engine.primarySensorName)
        StatusLine(
            label = "Sampling rate",
            value = engine.measuredRateHz.let { if (it > 0f) "${it.roundToInt()} Hz" else "-" },
            ok = engine.measuredRateHz >= 100f,
        )
        StatusLine(label = "Crop aktif", value = "%.2fx".format(engine.effectiveCropScale))
        StatusLine(
            label = "Vendor EIS dual-mode",
            value = if (engine.vendorEisActive) "aktif (rotasi saja)" else "nonaktif",
        )
        if (telemetry != null) {
            StatusLine(
                label = "Telemetri korreksi (1s)",
                value = "avgShift=%.2f%% avgRot=%.2f° clamped=%d frames=%d".format(
                    telemetry.avgShiftPercent,
                    telemetry.avgRotDeg,
                    telemetry.clampedFrames,
                    telemetry.frames,
                ),
                ok = telemetry.avgShiftPercent > 0.02f,
            )
            StatusLine(
                label = "Level / tau",
                value = (telemetry.levelName ?: "-") + " tau=%.2fs".format(telemetry.tauBaseS) +
                    " strength=%.2f".format(telemetry.strength),
            )
        } else {
            StatusLine(
                label = "Telemetri korreksi",
                value = if (engine.isRunning) "menunggu frame..." else "engine tidak berjalan",
                ok = null,
            )
        }
    }
}

@Composable
private fun VendorEisSection(context: Context) {
    var discovery by remember { mutableStateOf<VendorEisKeys.Discovery?>(null) }
    LaunchedEffect(Unit) {
        try {
            val manager =
                context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return@LaunchedEffect
            val backId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: return@LaunchedEffect
            discovery = VendorEisKeys.discover(
                backId,
                manager.getCameraCharacteristics(backId),
                recording = false,
            )
        } catch (e: Exception) {
            PLog.w("SensorDiagnostics", "vendor EIS discovery failed", e)
        }
    }
    SectionCard(title = "Vendor EIS (keys HAL)") {
        val d = discovery
        if (d == null) {
            StatusLine(label = "Discovery", value = "memeriksa...", ok = null)
        } else {
            StatusLine(label = "Famili vendor", value = d.vendorFamily)
            StatusLine(
                label = "Keys terdeteksi",
                value = if (d.detectedNames.isEmpty()) "tidak ada (mode generik)"
                else d.detectedNames.joinToString(", "),
                ok = d.detectedNames.isNotEmpty(),
            )
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = Color.White,
        )
        content()
    }
}
