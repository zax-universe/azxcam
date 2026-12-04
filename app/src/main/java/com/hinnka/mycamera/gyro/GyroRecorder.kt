package com.hinnka.mycamera.gyro

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import com.hinnka.mycamera.utils.PLog
import java.io.File
import java.util.ArrayDeque
import kotlin.math.roundToInt

/**
 * Records gyroscope + accelerometer samples while a video is being captured and
 * writes a Gyflow-compatible IMU log sidecar next to the finished video.
 *
 * The log follows the GCSV text format (first line "GYROFLOW IMU LOG") so it can
 * be loaded directly into Gyflow for post-recording stabilization.
 */
class GyroRecorder(context: Context) {

    private val appContext = context.applicationContext
    private val sensorManager =
        appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val gyroSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val sensorThread = HandlerThread("GyroRecorderThread").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    private class Sample(
        val timestampNs: Long,
        val gx: Float,
        val gy: Float,
        val gz: Float,
        var ax: Float,
        var ay: Float,
        var az: Float
    )

    private val samples = ArrayDeque<Sample>()
    private val lock = Any()
    private var startRealtimeNs = 0L
    private var startUnixSeconds = 0L
    private var videoDisplayName: String? = null

    @Volatile
    private var logging = false

    val isLogging: Boolean
        get() = logging

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!logging || event.values.size < 3) return
            val sample = when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> {
                    val biasX = if (event.values.size >= 6) event.values[3] else 0f
                    val biasY = if (event.values.size >= 6) event.values[4] else 0f
                    val biasZ = if (event.values.size >= 6) event.values[5] else 0f
                    Sample(
                        event.timestamp - startRealtimeNs,
                        event.values[0] - biasX,
                        event.values[1] - biasY,
                        event.values[2] - biasZ,
                        Float.NaN, Float.NaN, Float.NaN
                    )
                }
                Sensor.TYPE_GYROSCOPE -> Sample(
                    event.timestamp - startRealtimeNs,
                    event.values[0], event.values[1], event.values[2],
                    Float.NaN, Float.NaN, Float.NaN
                )
                Sensor.TYPE_ACCELEROMETER -> {
                    val snapshot = synchronized(lock) { samples.lastOrNull() }
                    if (snapshot != null && !snapshot.hasAccel()) {
                        // Attach acceleration to the most recent gyro sample.
                        snapshot.ax = event.values[0] / MS2_TO_G
                        snapshot.ay = event.values[1] / MS2_TO_G
                        snapshot.az = event.values[2] / MS2_TO_G
                    }
                    null
                }
                else -> null
            } ?: return
            synchronized(lock) { samples.addLast(sample) }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Begins buffering IMU samples for the upcoming recording. */
    fun start(videoDisplayName: String? = null): Boolean {
        if (logging) return true
        val gyro = gyroSensor ?: run {
            PLog.w(TAG, "Gyroscope unavailable; gyro log disabled")
            return false
        }
        synchronized(lock) {
            samples.clear()
            while (samples.size >= MAX_SAMPLES) samples.removeFirst()
        }
        startRealtimeNs = 0L
        startUnixSeconds = System.currentTimeMillis() / 1000L
        this.videoDisplayName = videoDisplayName
        logging = true
        val first = sensorManager.registerListener(
            gyroListener, gyro, SensorManager.SENSOR_DELAY_FASTEST, sensorHandler
        )
        // Fallback rate when FASTEST is rejected by the sensor HAL.
        val registered = if (first) {
            true
        } else {
            sensorManager.registerListener(
                gyroListener, gyro, SensorManager.SENSOR_DELAY_GAME, sensorHandler
            )
        }
        if (accelSensor != null) {
            sensorManager.registerListener(
                gyroListener, accelSensor, SensorManager.SENSOR_DELAY_GAME, sensorHandler
            )
        }
        if (!registered) {
            logging = false
            PLog.w(TAG, "Failed to register gyro listener")
            return false
        }
        // event.timestamp shares the elapsedRealtimeNanos time base; anchor t0 here.
        startRealtimeNs = android.os.SystemClock.elapsedRealtimeNanos()
        PLog.d(TAG, "Gyro logging started")
        return true
    }

    /**
     * Stops sampling. If [videoUri] is non-null, writes the buffered samples as a
     * Gyflow-compatible sidecar named `<videoname>.gyro` in the same folder as the
     * video. Otherwise the buffer is discarded. Call from a background dispatcher.
     */
    fun finish(videoUri: Uri?) {
        if (!logging) return
        logging = false
        sensorManager.unregisterListener(gyroListener)
        val snapshot: List<Sample> = synchronized(lock) {
            val copy = samples.toList()
            samples.clear()
            copy
        }
        if (videoUri == null || snapshot.isEmpty()) {
            PLog.d(TAG, "Gyro log discarded (uri=${videoUri != null}, samples=${snapshot.size})")
            return
        }
        try {
            val (name, folder) = resolveVideoLocation(videoUri) ?: run {
                PLog.w(TAG, "Could not resolve video location for gyro sidecar")
                return
            }
            val fileName = name.substringBeforeLast('.') + GYRO_EXTENSION
            val outFile = File(folder, fileName)
            writeGcsv(outFile, name, snapshot)
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(outFile.absolutePath),
                arrayOf("text/csv"),
                null
            )
            PLog.i(TAG, "Gyro log written: ${outFile.absolutePath} (${snapshot.size} samples)")
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to write gyro log", e)
        }
    }

    fun release() {
        logging = false
        sensorManager.unregisterListener(gyroListener)
        synchronized(lock) { samples.clear() }
        sensorThread.quitSafely()
    }

    private fun resolveVideoLocation(videoUri: Uri): Pair<String, File>? {
        return try {
            if (videoUri.scheme == "file") {
                val file = File(videoUri.path ?: return null)
                return file.name to file.parentFile ?: return null
            }
            val projection = arrayOf(
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DATA
            )
            appContext.contentResolver.query(videoUri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val dataIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                val name = cursor.getString(nameIdx) ?: return null
                val dataPath = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                val parent = if (dataPath != null) {
                    File(dataPath).parentFile
                } else {
                    null
                }
                if (parent != null) return name to parent
                return null
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to query video location", e)
            null
        }
    }

    private fun writeGcsv(outFile: File, videoName: String, snapshot: List<Sample>) {
        outFile.parentFile?.mkdirs()
        outFile.bufferedWriter().use { writer ->
            writer.appendLine("GYROFLOW IMU LOG")
            writer.appendLine("version,1.3")
            writer.appendLine("id,azxcam_gyro_logger")
            writer.appendLine("orientation,ZXY")
            writer.appendLine("timestamp,$startUnixSeconds")
            writer.appendLine("vendor,azxcam")
            writer.appendLine("videofilename,$videoName")
            writer.appendLine("lens_info,wide")
            writer.appendLine("tscale,$T_SCALE")
            writer.appendLine("gscale,$G_SCALE")
            writer.appendLine("ascale,$A_SCALE")
            writer.appendLine("t,gx,gy,gz,ax,ay,az")
            val sb = StringBuilder(64)
            for (sample in snapshot) {
                sb.setLength(0)
                sb.append(sample.timestampNs)
                sb.append(',').append(formatScaled(sample.gx, G_SCALE.toFloat()))
                sb.append(',').append(formatScaled(sample.gy, G_SCALE.toFloat()))
                sb.append(',').append(formatScaled(sample.gz, G_SCALE.toFloat()))
                if (sample.hasAccel()) {
                    sb.append(',').append(formatScaled(sample.ax, A_SCALE.toFloat()))
                    sb.append(',').append(formatScaled(sample.ay, A_SCALE.toFloat()))
                    sb.append(',').append(formatScaled(sample.az, A_SCALE.toFloat()))
                } else {
                    sb.append(",0,0,0")
                }
                writer.appendLine(sb.toString())
            }
        }
    }

    private fun Sample.hasAccel(): Boolean = !ax.isNaN()

    private fun formatScaled(value: Float, scale: Float): String {
        return (value / scale).roundToInt().toString()
    }

    private companion object {
        const val TAG = "GyroRecorder"
        const val GYRO_EXTENSION = ".gyro"
        const val MAX_SAMPLES = 262_144
        const val MS2_TO_G = 9.80665f
        const val T_SCALE = "0.000000001"
        const val G_SCALE = "0.0001"
        const val A_SCALE = "0.0001"
    }
}
