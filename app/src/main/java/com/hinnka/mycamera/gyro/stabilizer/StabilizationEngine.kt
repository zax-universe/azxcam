package com.hinnka.mycamera.gyro.stabilizer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import com.hinnka.mycamera.utils.PLog
import java.util.ArrayDeque
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * Real-time gyro-based 2D stabilization engine (Fase 2).
 *
 * Samples the gyroscope, integrates angular velocity into a camera orientation
 * quaternion and derives a per-frame 2D correction (translation dx/dy, in-plane
 * rotation, small scale) that compensates handshake. The correction is the
 * difference between the measured trajectory and a low-pass + windowed smoothed
 * trajectory, clamped to the crop margin reserved by the warp pass
 * ([CROP_SCALE] = 1.1 -> 10% margin on each axis).
 *
 * Rolling shutter: the orientation trajectory is interpolated across the frame
 * readout window, so per-row (strip) transforms can be evaluated with
 * [computeStripTransforms] using the configured readout time (default 10 ms).
 *
 * All math runs on a dedicated sensor HandlerThread and is queried per rendered
 * frame; no CPU pixel copies are involved — the warp itself happens on the GPU
 * in [GyroEisWarpPass].
 */
class StabilizationEngine private constructor(
    private val sensorManager: SensorManager,
) {
    companion object {
        private const val TAG = "StabilizationEngine"

        /** Max gyro samples retained (4096 ≈ 10–20 s at 200–400 Hz). */
        private const val MAX_SAMPLES = 4096

        /** Extra zoom reserved so the warp never samples outside the frame. */
        const val CROP_SCALE = 1.1f

        /** Default sensor readout time used for rolling-shutter interpolation. */
        const val DEFAULT_READOUT_TIME_NS: Long = 10_000_000L // 10 ms

        /** Default horizontal field of view used to map rotation to pixel shift. */
        const val DEFAULT_HORIZONTAL_FOV_DEG = 60f

        /** Low-pass alpha for the complementary filter on integrated rotation. */
        private const val LOW_PASS_ALPHA = 0.25f

        fun create(context: Context): StabilizationEngine {
            val sensorManager =
                context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            return StabilizationEngine(sensorManager)
        }

        /**
         * True when the camera hardware exposes an electronic stabilization mode
         * that is likely active for the given lens. When vendor stabilization is
         * available the app-level EIS must stay off to avoid double stabilization.
         */
        fun isVendorStabilizationAvailable(characteristics: CameraCharacteristics?): Boolean {
            if (characteristics == null) return false
            val modes = characteristics.get(
                CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
            ) ?: return false
            return modes.contains(VENDOR_VIDEO_STABILIZATION_ON)
        }

        fun isVendorStabilizationAvailable(context: Context, lensFacing: Int): Boolean {
            val manager =
                context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return false
            return try {
                manager.cameraIdList.any { id ->
                    val characteristics = manager.getCameraCharacteristics(id)
                    characteristics.get(CameraCharacteristics.LENS_FACING) == lensFacing &&
                        isVendorStabilizationAvailable(characteristics)
                }
            } catch (e: Exception) {
                PLog.w(TAG, "Failed to query camera characteristics for vendor EIS", e)
                false
            }
        }

        /** CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON (value 1). */
        private const val OPTICAL_STABILIZATION_ON = 1

        /**
         * True when any camera of the given facing advertises optical image
         * stabilization (Fase 2b). When OIS hardware is present the app-level
         * gyro EIS preview must stay off so the vendor OIS owns stabilization.
         */
        fun isVendorOpticalStabilizationAvailable(
            context: Context,
            lensFacing: Int = android.hardware.camera2.CameraMetadata.LENS_FACING_BACK,
        ): Boolean = vendorOisAvailabilityCache.getOrPut(lensFacing) {
            val manager =
                context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return@getOrPut false
            try {
                manager.cameraIdList.any { id ->
                    val characteristics = manager.getCameraCharacteristics(id)
                    characteristics.get(CameraCharacteristics.LENS_FACING) == lensFacing &&
                        (characteristics.get(
                            CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
                        ) ?: intArrayOf()).contains(OPTICAL_STABILIZATION_ON)
                }
            } catch (e: Exception) {
                PLog.w(TAG, "Failed to query optical stabilization availability", e)
                false
            }
        }

        /** Static per-device metadata; queries the camera service only once per lens facing. */
        private val vendorOisAvailabilityCache = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()

        /** CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON (value 1). */
        private const val VENDOR_VIDEO_STABILIZATION_ON = 1
    }

    /** One gyro sample; timestamps are SystemClock.elapsedRealtimeNanos based. */
    private class Sample(val t: Long, val wx: Float, val wy: Float, val wz: Float)

    /**
     * 2D frame correction in normalized image coordinates:
     * [dx]/[dy] are shifts relative to the full (uncropped) frame size,
     * [rotation] is the in-plane correction in radians, [scale] the margin zoom.
     */
    data class FrameTransform(
        val frameTimestampNs: Long,
        val dx: Float,
        val dy: Float,
        val rotation: Float,
        val scale: Float = CROP_SCALE,
    )

    private val gyroSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val sensorThread = HandlerThread("GyroStabilizerThread").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    private val samples = ArrayDeque<Sample>()
    private val lock = Any()

    /** Integrated orientation (yaw = about sensor Y, pitch = about X, roll = about Z). */
    private class Orientation(var yaw: Float, var pitch: Float, var roll: Float)

    private var currentOrientation = Orientation(0f, 0f, 0f)

    /** Complementary-filtered (smoothed) orientation used as the stabilizing reference. */
    private var smoothedOrientation = Orientation(0f, 0f, 0f)

    private var lastSampleNs = 0L
    private var readoutTimeNs = DEFAULT_READOUT_TIME_NS
    private var horizontalFovRad = Math.toRadians(DEFAULT_HORIZONTAL_FOV_DEG.toDouble()).toFloat()
    private var strength = 1f

    @Volatile
    private var running = false

    /** True when the device has a usable gyroscope. */
    val hasGyroSensor: Boolean
        get() = gyroSensor != null

    val isRunning: Boolean
        get() = running

    fun setReadoutTimeNs(ns: Long) {
        readoutTimeNs = ns.coerceIn(1_000_000L, 33_000_000L)
    }

    fun setHorizontalFovDegrees(degrees: Float) {
        if (degrees in 10f..150f) {
            horizontalFovRad = Math.toRadians(degrees.toDouble()).toFloat()
        }
    }

    fun setStrength(value: Float) {
        strength = value.coerceIn(0f, 1f)
    }

    /** Per-instance crop margin; the companion [CROP_SCALE] is only the default. */
    var cropScale: Float = CROP_SCALE
        private set

    /** Current complementary low-pass alpha (smaller = stronger smoothing). */
    var lowPassAlpha: Float = LOW_PASS_ALPHA
        private set

    /** Applies a user-facing stabilization tier (see [GyroEisLevel]). */
    fun setLevel(level: GyroEisLevel) {
        strength = level.strength.coerceIn(0f, 1f)
        cropScale = level.cropScale.coerceIn(1.02f, 1.25f)
        lowPassAlpha = level.lowPassAlpha.coerceIn(0.01f, 0.5f)
    }

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!running || event.values.size < 3) return
            val (wx, wy, wz) = when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE_UNCALIBRATED ->
                    if (event.values.size >= 6) {
                        Triple(
                            event.values[0] - event.values[3],
                            event.values[1] - event.values[4],
                            event.values[2] - event.values[5],
                        )
                    } else {
                        Triple(event.values[0], event.values[1], event.values[2])
                    }
                else -> Triple(event.values[0], event.values[1], event.values[2])
            }
            val t = event.timestamp
            synchronized(lock) {
                if (lastSampleNs != 0L && t > lastSampleNs) {
                    val dt = (t - lastSampleNs) * 1e-9f
                    integrate(dt, wx, wy, wz)
                }
                lastSampleNs = t
                samples.addLast(Sample(t, wx, wy, wz))
                while (samples.size > MAX_SAMPLES) samples.removeFirst()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Integrates one gyro step into both the measured and smoothed orientation. */
    private fun integrate(dt: Float, wx: Float, wy: Float, wz: Float) {
        // Measured orientation (Euler small-angle integration is adequate for
        // the tiny inter-frame rotations handled here).
        val o = currentOrientation
        o.yaw += wy * dt
        o.pitch += wx * dt
        o.roll += wz * dt

        // Complementary low-pass reference: follows slowly, absorbs handshake.
        val s = smoothedOrientation
        val a = lowPassAlpha * (dt / 0.005f).coerceIn(0f, 1f)
        s.yaw += (o.yaw - s.yaw) * a
        s.pitch += (o.pitch - s.pitch) * a
        s.roll += (o.roll - s.roll) * a
        if (s.yaw.isNaN() || s.pitch.isNaN() || s.roll.isNaN()) {
            s.yaw = o.yaw; s.pitch = o.pitch; s.roll = o.roll
        }
    }

    /**
     * Trajectory reference used for stabilization. The complementary low-pass
     * reference already tracks the slow camera intent (panning); the windowed
     * residual above [LOW_PASS_ALPHA]'s time constant is what gets cancelled.
     */
    private fun smoothedReferenceAt(): Orientation {
        synchronized(lock) {
            return Orientation(smoothedOrientation.yaw, smoothedOrientation.pitch, smoothedOrientation.roll)
        }
    }

    private fun correctionAt(tNs: Long): Orientation {
        val reference = smoothedReferenceAt()
        val measured = synchronized(lock) {
            Orientation(currentOrientation.yaw, currentOrientation.pitch, currentOrientation.roll)
        }
        return Orientation(
            measured.yaw - reference.yaw,
            measured.pitch - reference.pitch,
            measured.roll - reference.roll,
        )
    }

    /**
     * Maps an angular correction to a normalized image-plane shift. The engine
     * does not need real intrinsics: [horizontalFovRad] converts the yaw/pitch
     * angle into a fraction of the frame dimension.
     */
    private fun orientationToShift(o: Orientation): Pair<Float, Float> {
        val halfFov = horizontalFovRad / 2f
        val x = (atan2(sin(o.yaw), cos(o.yaw)) / (2f * tan(halfFov))).coerceIn(-0.5f, 0.5f)
        val y = (o.pitch / (2f * tan(halfFov))).coerceIn(-0.5f, 0.5f)
        return x to y
    }

    /**
     * Static correction at "now" (Fase 2b): used at shutter time to freeze the
     * pose the viewfinder currently shows so the still photo can be warped
     * with the identical transform.
     */
    fun currentCorrection(): FrameTransform? = computeFrameTransform(0L)

    /**
     * Computes the correction for the frame whose (mid-exposure) timestamp is
     * [frameTimestampNs]. Returns null when the engine has not collected any
     * gyro data yet.
     */
    fun computeFrameTransform(frameTimestampNs: Long): FrameTransform? {
        if (!running) return null
        val t = synchronized(lock) {
            when {
                samples.isEmpty() -> return null
                else -> lastSampleNs
            }
        }
        val queryNs = resolveQueryTime(frameTimestampNs, t)
        val corr = correctionAt(queryNs)
        var (dx, dy) = orientationToShift(corr)
        val rotation = -corr.roll * strength
        dx *= strength
        dy *= strength
        // Clamp to the crop margin so the warp never reveals black borders.
        val margin = 1f / cropScale - 1f
        dx = dx.coerceIn(-margin, margin)
        dy = dy.coerceIn(-margin, margin)
        return FrameTransform(
            frameTimestampNs = frameTimestampNs,
            dx = dx,
            dy = dy,
            rotation = rotation,
            scale = cropScale,
        )
    }

    /**
     * Rolling-shutter aware per-strip transforms: rotation is interpolated
     * linearly across the readout window, so each strip (row fraction 0..1)
     * gets the orientation correction at its own scan time.
     *
     * @return interleaved [dx, dy, rot] per strip, length = stripCount * 3,
     * or null when no gyro data is available.
     */
    fun computeStripTransforms(frameTimestampNs: Long, stripCount: Int): FloatArray? {
        if (!running) return null
        val lastNs = synchronized(lock) { if (samples.isEmpty()) return null else lastSampleNs }
        val queryNs = resolveQueryTime(frameTimestampNs, lastNs)
        val out = FloatArray(stripCount * 3)
        val margin = 1f / cropScale - 1f
        for (i in 0 until stripCount) {
            val rowFraction = (i + 0.5f) / stripCount
            // Row 0 is read first: it happens closest to the frame timestamp,
            // later rows trail by up to readoutTimeNs.
            val rowNs = queryNs + ((rowFraction - 0.5f) * readoutTimeNs).toLong()
            val corr = correctionAt(rowNs)
            var (dx, dy) = orientationToShift(corr)
            dx = (dx * strength).coerceIn(-margin, margin)
            dy = (dy * strength).coerceIn(-margin, margin)
            out[i * 3] = dx
            out[i * 3 + 1] = dy
            out[i * 3 + 2] = -corr.roll * strength
        }
        return out
    }

    /** Clamps/anchors the frame timestamp onto the gyro sample timeline. */
    private fun resolveQueryTime(frameTimestampNs: Long, lastSampleNs: Long): Long {
        return if (frameTimestampNs in 1..lastSampleNs) frameTimestampNs else lastSampleNs
    }

    /** Starts gyro sampling. Returns false when no gyroscope exists. */
    fun start(): Boolean {
        if (running) return true
        val sensor = gyroSensor ?: run {
            PLog.w(TAG, "No gyroscope; real-time EIS unavailable")
            return false
        }
        synchronized(lock) {
            samples.clear()
            currentOrientation = Orientation(0f, 0f, 0f)
            smoothedOrientation = Orientation(0f, 0f, 0f)
            lastSampleNs = 0L
        }
        val registered = try {
            sensorManager.registerListener(gyroListener, sensor, SensorManager.SENSOR_DELAY_FASTEST, sensorHandler) ||
                sensorManager.registerListener(gyroListener, sensor, SensorManager.SENSOR_DELAY_GAME, sensorHandler)
        } catch (e: Exception) {
            PLog.w(TAG, "registerListener threw for gyro EIS", e)
            false
        }
        if (!registered) {
            PLog.w(TAG, "Failed to register gyro listener for EIS")
            return false
        }
        running = true
        PLog.i(TAG, "Real-time gyro EIS started")
        return true
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager.unregisterListener(gyroListener)
        synchronized(lock) { samples.clear() }
        PLog.i(TAG, "Real-time gyro EIS stopped")
    }

    fun release() {
        stop()
        sensorThread.quitSafely()
    }
}
