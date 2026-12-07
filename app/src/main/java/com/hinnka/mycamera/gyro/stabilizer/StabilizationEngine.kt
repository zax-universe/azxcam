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
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * Real-time gyro-based 2D stabilization engine (Fase 2 / SmoothCam upgrade).
 *
 * Orientation sources, in tier order:
 *  - [OrientationTier.QUATERNION]: a TYPE_ROTATION_VECTOR (15) or
 *    TYPE_GEOMAGNETIC_ROTATION_VECTOR (11) sensor provides the orientation
 *    directly as a quaternion (SensorManager.getQuaternionFromVector); no
 *    integration drift. The reference is tracked with a critically damped
 *    (ζ=1.0) spring on the gap rotation vector — never overshoots.
 *  - [OrientationTier.GYRO_INTEGRATION]: small-angle Euler integration of the
 *    gyroscope (previous behavior); smoothing is a critically damped (ζ=1.0)
 *    second-order spring, never overshooting.
 *  - [OrientationTier.GRAVITY_FALLBACK]: accelerometer gravity only (roll and
 *    pitch observable, yaw unobservable) when neither a rotation vector nor a
 *    gyroscope exists.
 *
 * Anti-pendulum safeguards (field feedback: slow "hanging/pendulum" swing in
 * recorded video):
 *  - critically damped smoothing (above) removes the phase-lag overshoot;
 *  - only [CORRECTION_GAIN] (85%) of the correction is applied;
 *  - a ~0.2 degree soft deadband ignores gyro noise at rest.
 *
 * Warp sign audit: the correction is (measured − smoothed); GyroEisWarpPass
 * samples the source at `uv = rotated − shift + 0.5`, i.e. opposite the
 * measured motion, which is the compensating direction — single correction,
 * no positive feedback loop (preview and recording share one engine instance,
 * so there is no double correction between paths).
 *
 * Adaptive smoothing (SmoothCam technique #1): the engine keeps an EMA of the
 * angular speed (tau 0.12 s) and derives the per-sample smoothing alpha as
 *   tau = max(0.06, tauBase * exp(-speedEma * 1.3))
 *   alpha = 1 - exp(-dt / tau)
 * so a still hand locks the reference (tau ~ tauBase, per tier) and a fast
 * pan shrinks the time constant exponentially, letting the camera follow
 * without lag. This replaces the fixed complementary low-pass alpha.
 *
 * Horizon Lock (SmoothCam technique #3): in LEVEL/360 modes the in-plane roll
 * correction is computed separately from the accelerometer gravity direction
 * (roll = atan2(-ax, az)), gated by a gravity-quality factor
 * (gate = clamp((hypot(ax,az)/norm - 0.94) / 0.22): linear acceleration
 * dominant => gate 0 => roll not updated), then run through a fast filter
 * (tau 0.004 s) and applied to the warp as rot = -(roll_filtered), replacing
 * the gyro-derived roll entirely.
 *
 * Rolling shutter: the correction is evaluated per strip (see
 * [computeStripTransforms]) with the configured readout time (default 10 ms).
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

        /** Extra zoom reserved so the warp never samples outside the frame.
         *  SmoothCam study: the correction limit is derived from the crop margin
         *  (lim = (atan(halfFov) - atan(halfFov*crop)) * 0.8). With the old 1.10
         *  crop the margin (~9%) was smaller than typical handheld shake after
         *  gain, so corrections clamped at the edge and the video still shook.
         *  1.30 keeps the GPU warp inside the frame at full gain. */
        const val CROP_SCALE = 1.3f

        /** Default sensor readout time used for rolling-shutter interpolation. */
        const val DEFAULT_READOUT_TIME_NS: Long = 10_000_000L // 10 ms

        /** Default horizontal field of view used to map rotation to pixel shift. */
        const val DEFAULT_HORIZONTAL_FOV_DEG = 60f

        /** EMA time constant of the angular speed used by adaptive smoothing. */
        private const val SPEED_EMA_TAU_S = 0.12f

        /** Minimum adaptive smoothing time constant (fast-pan floor). */
        private const val ADAPTIVE_TAU_MIN_S = 0.06f

        /** Adaptive tau responsiveness to the smoothed angular speed. */
        private const val ADAPTIVE_TAU_SPEED_GAIN = 2.5f

        /**
         * Horizon Lock gravity filter time constant. Field feedback: 0.004 s was
         * too jerky — slowed to 0.01 s so the roll correction never fights the
         * yaw/pitch warp.
         */
        private const val HORIZON_ROLL_TAU_S = 0.01f

        /**
         * Conservative gravity-quality gate (field feedback): the accelerometer
         * norm must sit within 0.98–1.02 g before roll updates are accepted at
         * all, with a narrow ramp outside that band.
         */
        private const val HORIZON_GATE_RAMP_G = 0.02f

        /**
         * Standard gravity (m/s^2) used to normalize the accelerometer magnitude.
         */
        private const val GRAVITY_MS2 = 9.81f

        /**
         * Smooth-blend between the horizon roll correction and the main warp
         * (lerp 0.5): only half of the gravity roll is applied so the horizon
         * channel never fights the yaw/pitch correction.
         */
        private const val HORIZON_ROLL_BLEND = 0.5f

        /**
         * Full correction (SmoothCam SoftEis applies 100% of the measured
         * delta; its "smoothness" comes from the adaptive low-pass reference
         * and crop-derived limits, not from attenuating the correction). The
         * previous 0.85 gain left 15% of the handshake in every frame — the
         * main "seperti tidak ada stabilizer" complaint.
         */
        private const val CORRECTION_GAIN = 1.0f

        /**
         * Soft deadband (0.05 degrees): SmoothCam has no deadband at all and
         * relies on the low-pass reference to reject noise; 0.2° was eating
         * real low-amplitude handheld corrections. 0.05° still suppresses
         * resting gyro noise without cutting real shake.
         */
        private const val DEADBAND_RAD = 0.00087f

        /**
         * Dual-mode (vendor EIS + gyro): when the OEM/vendor EIS key is
         * actually accepted by the HAL, the vendor pipeline owns translation
         * stabilization — the GPU gyro warp must NOT correct dx/dy again
         * (double stabilization = over-smoothed, laggy "jelly"). Only the
         * rotation/horizon channel stays, at reduced gain, with a minimal
         * crop margin for the rotation.
         */
        private const val VENDOR_MODE_ROTATION_GAIN = 0.5f
        private const val VENDOR_MODE_CROP = 1.05f

        /** Magnitude logging window (verification, logcat tag "GyroEis"). */
        private const val MAGNITUDE_LOG_INTERVAL_NS = 1_000_000_000L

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

    /** Orientation source tier actually in use for the current session. */
    enum class OrientationTier { QUATERNION, GYRO_INTEGRATION, GRAVITY_FALLBACK }

    private val gyroSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    /** Rotation-vector sensors (tier 2): direct orientation, no integration drift. */
    private val rotationVectorSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)

    private val accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val sensorThread = HandlerThread("GyroStabilizerThread").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    /** Number of orientation samples received since start(); replaces the unused Sample deque. */
    @Volatile private var sampleCount = 0
    private val lock = Any()

    /** Gap (measured - smoothed) history so the warp uses the frame's own timestamp, not "now". */
    private val gapT = LongArray(MAX_SAMPLES)
    private val gapYaw = FloatArray(MAX_SAMPLES)
    private val gapPitch = FloatArray(MAX_SAMPLES)
    private val gapRoll = FloatArray(MAX_SAMPLES)
    private var gapHead = 0
    private var gapCount = 0
    private val gapTmp = Orientation(0f, 0f, 0f)

    private fun pushGap(t: Long, yaw: Float, pitch: Float, roll: Float) {
        val i = gapHead
        gapT[i] = t; gapYaw[i] = yaw; gapPitch[i] = pitch; gapRoll[i] = roll
        gapHead = if (i + 1 == MAX_SAMPLES) 0 else i + 1
        if (gapCount < MAX_SAMPLES) gapCount++
    }

    // ---- sensor rate measurement (for diagnostics screen + verification) ----
    private var rateWindowStartNs = 0L
    private var rateWindowSamples = 0

    @Volatile
    private var measuredSampleRateHz = 0f

    /** Measured orientation-sample rate (Hz, EMA over 1 s windows); 0 until data flows. */
    val measuredRateHz: Float
        get() = measuredSampleRateHz

    /** Integrated orientation (yaw = about sensor Y, pitch = about X, roll = about Z). */
    private class Orientation(var yaw: Float, var pitch: Float, var roll: Float)

    private var currentOrientation = Orientation(0f, 0f, 0f)

    /** Adaptively-smoothed orientation used as the stabilizing reference (Euler tiers). */
    private var smoothedOrientation = Orientation(0f, 0f, 0f)

    // Quaternion tier state (w, x, y, z).
    private val qMeasured = FloatArray(4) { i -> if (i == 0) 1f else 0f }
    private val qSmoothed = FloatArray(4) { i -> if (i == 0) 1f else 0f }
    private val qDelta = FloatArray(4)
    private val quatTmp = FloatArray(4)
    private var qPrevSampleValid = false
    private val qPrevSample = FloatArray(4) { i -> if (i == 0) 1f else 0f }

    private var lastSampleNs = 0L

    /** Tracks the delivered sensor rate over 1 s windows (diagnostics + verification). */
    private fun trackSampleRate(tNs: Long) {
        if (rateWindowStartNs == 0L) {
            rateWindowStartNs = tNs
            rateWindowSamples = 1
            return
        }
        rateWindowSamples++
        val windowNs = tNs - rateWindowStartNs
        if (windowNs >= 1_000_000_000L) {
            val hz = rateWindowSamples * 1_000_000_000f / windowNs
            measuredSampleRateHz = if (measuredSampleRateHz <= 0f) hz
            else measuredSampleRateHz + (hz - measuredSampleRateHz) * 0.5f
            PLog.i(
                TAG,
                "sensor rate: " + "%.0f Hz".format(measuredSampleRateHz) +
                    " (tier=$orientationTier sensor=${primarySensorName})",
            )
            rateWindowStartNs = tNs
            rateWindowSamples = 0
        }
    }
    private var readoutTimeNs = DEFAULT_READOUT_TIME_NS
    private var horizontalFovRad = Math.toRadians(DEFAULT_HORIZONTAL_FOV_DEG.toDouble()).toFloat()
    private var strength = 1f

    /** Adaptive smoothing base time constant (per tier, SmoothCam parameter). */
    private var tauBase = 0.35f

    /** EMA of the angular speed magnitude (rad/s) driving the adaptive tau. */
    private var speedEma = 0f

    /** Critically damped spring velocity for the Euler smoothing tiers. */
    private val smoothVel = FloatArray(3)

    /** Critically damped spring velocity for the quaternion smoothing tier. */
    private var smoothVelQuat = FloatArray(3)

    private var horizonLockMode = HorizonLockMode.OFF
    private var lastAccelNs = 0L

    /** Gravity-derived, gated, fast-filtered roll (radians) used by Horizon Lock. */
    private var horizonRollFiltered = 0f

    /** Last gravity-quality gate value (0 = linear-acceleration dominated). */
    private var horizonGate = 0f

    @Volatile
    private var running = false

    /** Orientation tier resolved from the available sensor set. */
    val orientationTier: OrientationTier = when {
        gyroSensor != null -> OrientationTier.GYRO_INTEGRATION
        rotationVectorSensor != null -> OrientationTier.QUATERNION
        accelerometerSensor != null -> OrientationTier.GRAVITY_FALLBACK
        else -> OrientationTier.GYRO_INTEGRATION
    }

    /** True when the device has a usable orientation source (gyro/rot-vector/accel). */
    val hasGyroSensor: Boolean
        get() = gyroSensor != null || rotationVectorSensor != null || accelerometerSensor != null

    /** True when a direct-orientation (quaternion) sensor drives the engine. */
    val hasQuaternionSource: Boolean
        get() = rotationVectorSensor != null

    /** Vendor name of the sensor currently chosen as the primary orientation source. */
    val primarySensorName: String
        get() = when (orientationTier) {
            OrientationTier.QUATERNION -> rotationVectorSensor?.name ?: "none"
            OrientationTier.GYRO_INTEGRATION -> gyroSensor?.name ?: "none"
            OrientationTier.GRAVITY_FALLBACK -> accelerometerSensor?.name ?: "none"
        }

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

    // ---- correction-magnitude telemetry (logcat tag "GyroEis", 1 s window) ----
    private var magWindowStartNs = 0L
    private var magWindowFrames = 0
    private var magSumShift = 0f
    private var magSumRotDeg = 0f
    private var magClampedFrames = 0

    /** Immutable snapshot of the engine's last correction-magnitude telemetry. */
    data class TelemetrySnapshot(
        val running: Boolean,
        val tier: OrientationTier,
        val sensorName: String,
        val sampleRateHz: Float,
        val frames: Int,
        val avgShiftPercent: Float,
        val avgRotDeg: Float,
        val clampedFrames: Int,
        val cropScale: Float,
        val strength: Float,
        val vendorEisActive: Boolean,
        val tauBaseS: Float,
        val levelName: String?,
    )

    @Volatile
    private var lastTelemetry: TelemetrySnapshot? = null

    /** Last telemetry window (updated once per second while frames are warped). */
    fun lastTelemetrySnapshot(): TelemetrySnapshot? = lastTelemetry

    /** Applies a user-facing stabilization tier (see [GyroEisLevel]). */
    fun setLevel(level: GyroEisLevel) {
        strength = level.strength.coerceIn(0f, 1f)
        cropScale = level.cropScale.coerceIn(1.02f, 1.6f)
        tauBase = level.tauBase.coerceIn(0.06f, 2f)
        levelName = level.name
    }

    @Volatile
    private var levelName: String? = null

    /**
     * Dual-mode integration (SmoothCam-style): call with true once the
     * OEM/vendor EIS key (e.g. com.mediatek.eisfeature.*) is applied AND
     * echoed back in CaptureResults — i.e. the HAL actually honors it.
     * While active the GPU gyro warp suppresses the translation channels
     * (dx/dy = 0: the vendor owns translation) and keeps only a reduced
     * rotation/horizon correction with a minimal 1.05x crop.
     */
    @Volatile
    var vendorEisActive: Boolean = false
        private set

    fun setVendorEisActive(active: Boolean) {
        if (vendorEisActive != active) {
            vendorEisActive = active
            PLog.i(
                "GyroEis",
                "dual-mode: vendor EIS " + if (active) "accepted -> gyro warp ROTATION-ONLY " +
                    "(dx/dy suppressed, rotation gain $VENDOR_MODE_ROTATION_GAIN, crop $VENDOR_MODE_CROP)"
                else "inactive -> full GPU warp",
            )
        }
    }

    /**
     * Crop scale currently used by the warp: the tier crop normally, or the
     * minimal vendor-mode crop when the OEM EIS owns translation.
     */
    val effectiveCropScale: Float
        get() = if (vendorEisActive) VENDOR_MODE_CROP else cropScale

    /**
     * Enables/disables Horizon Lock (SmoothCam technique #3). When anything but
     * [HorizonLockMode.OFF], the engine registers an accelerometer listener and
     * overrides the in-plane rotation with the gravity-derived roll.
     */
    fun setHorizonLockMode(mode: HorizonLockMode) {
        val wasOff: Boolean
        synchronized(lock) {
            wasOff = horizonLockMode == HorizonLockMode.OFF
            horizonLockMode = mode
            if (mode == HorizonLockMode.OFF) {
                horizonRollFiltered = 0f
                horizonGate = 0f
            }
        }
        try {
            if (mode != HorizonLockMode.OFF) {
                accelerometerSensor?.let {
                    sensorManager.registerListener(accelListener, it, SensorManager.SENSOR_DELAY_GAME, sensorHandler)
                }
            } else if (!wasOff) {
                accelerometerSensor?.let { sensorManager.unregisterListener(accelListener, it) }
            }
        } catch (e: Exception) {
            PLog.w(TAG, "Failed to (un)register horizon-lock accelerometer listener", e)
        }
    }

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!running || event.values.size < 3) return
            val v = event.values
            val subtractBias = event.sensor.type == Sensor.TYPE_GYROSCOPE_UNCALIBRATED && v.size >= 6
            val wx = if (subtractBias) v[0] - v[3] else v[0]
            val wy = if (subtractBias) v[1] - v[4] else v[1]
            val wz = if (subtractBias) v[2] - v[5] else v[2]
            val t = event.timestamp
            trackSampleRate(t)
            synchronized(lock) {
                if (lastSampleNs != 0L && t > lastSampleNs) {
                    val dt = (t - lastSampleNs) * 1e-9f
                    integrate(dt, wx, wy, wz)
                    pushGap(
                        t,
                        currentOrientation.yaw - smoothedOrientation.yaw,
                        currentOrientation.pitch - smoothedOrientation.pitch,
                        currentOrientation.roll - smoothedOrientation.roll,
                    )
                }
                lastSampleNs = t
                if (sampleCount < Int.MAX_VALUE) sampleCount++
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Quaternion (rotation-vector) listener: tier-2 direct orientation. */
    private val rotationListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!running || event.values.size < 3) return
            val t = event.timestamp
            trackSampleRate(t)
            synchronized(lock) {
                SensorManager.getQuaternionFromVector(quatTmp, event.values)
                normalizeQuat(quatTmp)
                // Shortest-path sign alignment so the spring never takes the long way.
                if (dotQuat(qMeasured, quatTmp) < 0f) negateQuat(quatTmp)
                System.arraycopy(quatTmp, 0, qMeasured, 0, 4)

                // Angular speed for the adaptive tau (rad/s).
                if (qPrevSampleValid && t > lastSampleNs) {
                    val dt = (t - lastSampleNs) * 1e-9f
                    val angle = quatAngleBetween(qPrevSample, qMeasured)
                    val speed = hypot(hypot(smoothVelQuat[0], smoothVelQuat[1]), smoothVelQuat[2])
                    updateSpeedEma(dt, speed)
                }
                System.arraycopy(qMeasured, 0, qPrevSample, 0, 4)
                qPrevSampleValid = true

                if (lastSampleNs != 0L && t > lastSampleNs) {
                    val dt = (t - lastSampleNs) * 1e-9f
                    criticallyDampQuaternion(dt)
                    quaternionDeltaEuler(gapTmp)
                    pushGap(t, gapTmp.yaw, gapTmp.pitch, gapTmp.roll)
                }
                lastSampleNs = t
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Accelerometer listener: Horizon Lock gravity roll + tier-3 fallback. */
    private val accelListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!running || event.values.size < 3) return
            val ax = event.values[0]
            val ay = event.values[1]
            val az = event.values[2]
            val t = event.timestamp
            synchronized(lock) {
                // Tier-3 fallback: orientation from gravity alone (yaw unobservable).
                if (orientationTier == OrientationTier.GRAVITY_FALLBACK) {
                    val o = currentOrientation
                    o.yaw = 0f
                    o.pitch = atan2(ay, az)
                    o.roll = atan2(-ax, az)
                }
                val norm = hypot(hypot(ax, ay), az).coerceAtLeast(1e-6f)
                // Conservative gravity-quality gate (field feedback): accept roll
                // updates only when |accel| sits in the 0.98–1.02 g band (a pure
                // gravity reading), with a narrow ramp outside it. The horizontal
                // fraction still gates on top: linear acceleration dominated
                // readings never update the roll.
                val normG = norm / GRAVITY_MS2
                val deviationG = kotlin.math.abs(normG - 1f)
                val magnitudeGate =
                    ((HORIZON_GATE_RAMP_G - deviationG) / HORIZON_GATE_RAMP_G).coerceIn(0f, 1f)
                val horizontalFraction = hypot(ax, az) / norm
                val horizontalGate =
                    ((horizontalFraction - 0.94f) / 0.22f).coerceIn(0f, 1f)
                horizonGate = magnitudeGate * horizontalGate
                val dt = if (lastAccelNs != 0L && t > lastAccelNs) (t - lastAccelNs) * 1e-9f else 0f
                if (dt > 0f) {
                    if (orientationTier == OrientationTier.GRAVITY_FALLBACK) {
                        // Critically damped smoothing (ζ=1.0), same as gyro tier.
                        val omega = 1f / adaptiveTau()
                        val s = smoothedOrientation
                        val o = currentOrientation
                        springAxes(s, o, omega, dt)
                    }
                    if (horizonGate > 0f) {
                        // Fast gravity roll filter (tau 0.01 s), weighted by the gate.
                        val a = (1f - exp(-dt / HORIZON_ROLL_TAU_S)) * horizonGate
                        val raw = atan2(-ax, az)
                        val delta = wrapPi(raw - horizonRollFiltered)
                        horizonRollFiltered = wrapPi(horizonRollFiltered + delta * a)
                    }
                }
                lastAccelNs = t
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    // ---------- adaptive smoothing (SmoothCam technique #1) ----------

    /**
     * Adaptive smoothing time constant for one sensor step (speed-aware).
     * At rest (speedEma ~ 0) tau ~ tauBase: maximum smoothing. A fast pan
     * shrinks tau exponentially so the camera follows without lag.
     */
    private fun adaptiveTau(): Float {
        // SmoothCam: in 360° horizon mode the reference locks harder
        // (tau >= 0.5 s) and reacts slower to speed (0.65) so the leveling
        // channel never fights an intentional fast pan.
        val horizon360 = horizonLockMode == HorizonLockMode.DEGREE_360
        val base = if (horizon360) maxOf(tauBase, 0.5f) else tauBase
        val speedGain = if (horizon360) 0.65f else ADAPTIVE_TAU_SPEED_GAIN
        return (base * exp(-speedEma * speedGain))
            .coerceAtLeast(ADAPTIVE_TAU_MIN_S)
    }

    private fun updateSpeedEma(dt: Float, speed: Float) {
        val a = 1f - exp(-dt / SPEED_EMA_TAU_S)
        speedEma += (speed.coerceAtLeast(0f) - speedEma) * a
    }

    /**
     * Quaternion-tier critically damped smoothing: the gap between qSmoothed
     * and qMeasured (axis-angle rotation vector) is driven to zero by a ζ=1.0
     * spring, and the spring step is applied as an incremental rotation.
     * Same no-overshoot guarantee as the Euler tiers.
     */
    private fun criticallyDampQuaternion(dt: Float) {
        val omega = 1f / adaptiveTau()
        // Gap: qSmoothed^-1 ⊗ qMeasured as a rotation vector.
        val w = qSmoothed[0]; val x = qSmoothed[1]; val y = qSmoothed[2]; val z = qSmoothed[3]
        val iw = w; val ix = -x; val iy = -y; val iz = -z
        val mx = qMeasured[0]; val my = qMeasured[1]; val mz = qMeasured[2]; val mzz = qMeasured[3]
        val dw = iw * mx - ix * my - iy * mz - iz * mzz
        val dx = iw * my + ix * mx + iy * mzz - iz * mz
        val dy = iw * mz - ix * mzz + iy * mx + iz * my
        val dz = iw * mzz + ix * mz - iy * my + iz * mx
        // Rotation vector of the gap: angle = 2*atan2(|vector|, w), axis = vector/|vector|.
        val gapNorm = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        val angle = 2f * atan2(gapNorm, dw)
        val gx = if (gapNorm > 1e-9f) dx / gapNorm * angle else 0f
        val gy = if (gapNorm > 1e-9f) dy / gapNorm * angle else 0f
        val gz = if (gapNorm > 1e-9f) dz / gapNorm * angle else 0f

        var v0 = smoothVelQuat[0]; var v1 = smoothVelQuat[1]; var v2 = smoothVelQuat[2]
        v0 += (gx * omega * omega - 2f * omega * v0) * dt
        v1 += (gy * omega * omega - 2f * omega * v1) * dt
        v2 += (gz * omega * omega - 2f * omega * v2) * dt
        val s0 = v0 * dt; val s1 = v1 * dt; val s2 = v2 * dt
        smoothVelQuat[0] = v0; smoothVelQuat[1] = v1; smoothVelQuat[2] = v2

        // Apply the spring step as an incremental rotation: qSmoothed = exp(step/2) ⊗ qSmoothed.
        val stepNorm = kotlin.math.sqrt(s0 * s0 + s1 * s1 + s2 * s2)
        if (stepNorm > 1e-12f) {
            val half = stepNorm * 0.5f
            val hw = cos(half)
            val hs = sin(half) / stepNorm
            val rx = s0 * hs; val ry = s1 * hs; val rz = s2 * hs
            // Quaternion multiply (hw, rx, ry, rz) ⊗ qSmoothed.
            val nw = hw * w - rx * x - ry * y - rz * z
            val nx = hw * x + rx * w + ry * z - rz * y
            val ny = hw * y - rx * z + ry * w + rz * x
            val nz = hw * z + rx * y - ry * x + rz * w
            qSmoothed[0] = nw; qSmoothed[1] = nx; qSmoothed[2] = ny; qSmoothed[3] = nz
            normalizeQuat(qSmoothed)
        }
    }

    /**
     * One critically damped spring step (damping ratio ζ = 1.0, no overshoot).
     * Replaces the pure first-order low-pass whose phase lag caused the slow
     * "pendulum" swing observed in the field: the lagging correction overshot
     * the target and swung back. A critically damped second-order filter
     * reaches the target as fast as possible without ever passing it.
     */
    private val springOut = FloatArray(2)

    /** One spring step written to [springOut] as (position, velocity); no Pair/boxing. */
    private fun springStep(pos: Float, vel: Float, err: Float, omega: Float, dt: Float) {
        val nv = vel + (err * omega * omega - 2f * omega * vel) * dt
        springOut[0] = pos + nv * dt
        springOut[1] = nv
    }

    private fun springAxes(s: Orientation, o: Orientation, omega: Float, dt: Float) {
        springStep(s.yaw, smoothVel[0], o.yaw - s.yaw, omega, dt)
        s.yaw = springOut[0]; smoothVel[0] = springOut[1]
        springStep(s.pitch, smoothVel[1], o.pitch - s.pitch, omega, dt)
        s.pitch = springOut[0]; smoothVel[1] = springOut[1]
        springStep(s.roll, smoothVel[2], o.roll - s.roll, omega, dt)
        s.roll = springOut[0]; smoothVel[2] = springOut[1]
    }

    /**
     * Integrates one gyro step into the measured and critically damped smoothed
     * orientation (Euler tiers). The adaptive tau sets the spring natural
     * frequency; damping ratio is always 1.0, so a still hand converges to a
     * rock (no overshoot, no residual swing) and a pan tracks fast.
     */
    private fun integrate(dt: Float, wx: Float, wy: Float, wz: Float) {
        // Intent speed = velocity of the smoothed reference (low-passed), NOT the raw
        // gyro magnitude: raw speed includes the handshake itself and was shrinking
        // tau exactly when the hand shook, so smoothing collapsed.
        val speed = hypot(hypot(smoothVel[0], smoothVel[1]), smoothVel[2])
        updateSpeedEma(dt, speed)
        val omega = 1f / adaptiveTau()

        val o = currentOrientation
        o.yaw += wy * dt
        o.pitch += wx * dt
        o.roll += wz * dt

        val s = smoothedOrientation
        springAxes(s, o, omega, dt)
        if (s.yaw.isNaN() || s.pitch.isNaN() || s.roll.isNaN()) {
            s.yaw = o.yaw; s.pitch = o.pitch; s.roll = o.roll
            smoothVel[0] = 0f; smoothVel[1] = 0f; smoothVel[2] = 0f
        }
    }

    // ---------- quaternion helpers ----------

    private fun normalizeQuat(q: FloatArray) {
        val n = kotlin.math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (n > 1e-9f) {
            q[0] /= n; q[1] /= n; q[2] /= n; q[3] /= n
        } else {
            q[0] = 1f; q[1] = 0f; q[2] = 0f; q[3] = 0f
        }
    }

    private fun dotQuat(a: FloatArray, b: FloatArray): Float =
        a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]

    private fun negateQuat(q: FloatArray) {
        q[0] = -q[0]; q[1] = -q[1]; q[2] = -q[2]; q[3] = -q[3]
    }

    private fun quatAngleBetween(a: FloatArray, b: FloatArray): Float {
        val d = dotQuat(a, b).coerceIn(-1f, 1f)
        return 2f * acos(min(1f, kotlin.math.abs(d)))
    }

    private fun wrapPi(angle: Float): Float {
        var a = angle
        val twoPi = 2f * PI.toFloat()
        while (a > PI.toFloat()) a -= twoPi
        while (a < -PI.toFloat()) a += twoPi
        return a
    }

    /**
     * Trajectory reference used for stabilization: the adaptively smoothed
     * reference tracks the slow camera intent (panning) via the speed-aware
     * time constant; the residual above it is what gets cancelled.
     */
    private fun quaternionDeltaEuler(out: Orientation) {
        // Gap qSmoothed^-1 ⊗ qMeasured as small-angle euler in device axes:
        // pitch = rotation about X, yaw = about Y, roll = about Z (matches
        // the gyro mapping wx→pitch, wy→yaw, wz→roll used in integrate()).
        val w = qSmoothed[0]; val x = qSmoothed[1]; val y = qSmoothed[2]; val z = qSmoothed[3]
        val iw = w; val ix = -x; val iy = -y; val iz = -z
        val mx = qMeasured[0]; val my = qMeasured[1]; val mz = qMeasured[2]; val mzz = qMeasured[3]
        val dw = iw * mx - ix * my - iy * mz - iz * mzz
        val dx = iw * my + ix * mx + iy * mzz - iz * mz
        val dy = iw * mz - ix * mzz + iy * mx + iz * my
        val dz = iw * mzz + ix * mz - iy * my + iz * mx
        val gapNorm = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        val angle = 2f * atan2(gapNorm, dw)
        val s = if (gapNorm > 1e-9f) angle / gapNorm else 0f
        out.pitch = dx * s
        out.yaw = dy * s
        out.roll = dz * s
    }

    private fun correctionInto(tNs: Long, c: Orientation) {
        synchronized(lock) {
            if (tNs > 0L && gapCount >= 2) {
                // Walk back from the newest sample to the first one at/before tNs, then lerp.
                var newer = -1
                var k = 0
                while (k < gapCount) {
                    val idx = (gapHead - 1 - k + MAX_SAMPLES) % MAX_SAMPLES
                    if (gapT[idx] <= tNs) {
                        if (newer < 0 || gapT[newer] == gapT[idx]) {
                            c.yaw = gapYaw[idx]; c.pitch = gapPitch[idx]; c.roll = gapRoll[idx]
                        } else {
                            val a = (tNs - gapT[idx]).toFloat() / (gapT[newer] - gapT[idx]).toFloat()
                            c.yaw = gapYaw[idx] + (gapYaw[newer] - gapYaw[idx]) * a
                            c.pitch = gapPitch[idx] + (gapPitch[newer] - gapPitch[idx]) * a
                            c.roll = gapRoll[idx] + (gapRoll[newer] - gapRoll[idx]) * a
                        }
                        return
                    }
                    newer = idx
                    k++
                }
                if (newer >= 0) {
                    c.yaw = gapYaw[newer]; c.pitch = gapPitch[newer]; c.roll = gapRoll[newer]
                }
                return
            }
            // Fallback (no timestamp / no history yet): latest state.
            when (orientationTier) {
                OrientationTier.QUATERNION -> quaternionDeltaEuler(c)
                else -> {
                    val sm = smoothedOrientation
                    val o = currentOrientation
                    c.yaw = o.yaw - sm.yaw
                    c.pitch = o.pitch - sm.pitch
                    c.roll = o.roll - sm.roll
                }
            }
        }
    }

    /**
     * Soft deadband: corrections smaller than ~0.2° (gyro noise at rest) are
     * zeroed, and the deadband is subtracted above it so the transition stays
     * continuous — prevents the lagging filter from turning sensor noise into
     * a slow pendulum swing.
     */
    private fun deadband(angle: Float): Float {
        val m = kotlin.math.abs(angle)
        return if (m <= DEADBAND_RAD) 0f else angle - kotlin.math.sign(angle) * DEADBAND_RAD
    }

    /**
     * Maps an angular correction to a normalized image-plane shift. The engine
     * does not need real intrinsics: [horizontalFovRad] converts the yaw/pitch
     * angle into a fraction of the frame dimension. Corrections pass through
     * the noise deadband and only [CORRECTION_GAIN] (85%) of the computed
     * correction is applied — the remainder stays as intentional camera motion.
     */
    private fun shiftX(o: Orientation): Float {
        val halfFov = horizontalFovRad / 2f
        val yaw = deadband(o.yaw)
        return (atan2(sin(yaw), cos(yaw)) / (2f * tan(halfFov))).coerceIn(-0.5f, 0.5f) * CORRECTION_GAIN
    }

    private fun shiftY(o: Orientation): Float {
        val halfFov = horizontalFovRad / 2f
        return (deadband(o.pitch) / (2f * tan(halfFov))).coerceIn(-0.5f, 0.5f) * CORRECTION_GAIN
    }

    /** Rotation component used by the warp, honoring Horizon Lock modes. */
    private fun rotationCorrection(corr: Orientation): Float {
        synchronized(lock) {
            return when (horizonLockMode) {
                HorizonLockMode.OFF -> deadband(corr.roll) * CORRECTION_GAIN
                else -> {
                    // Horizon Lock: roll is replaced by the gravity-derived
                    // (gated, fast-filtered) roll, applied as -(roll), blended
                    // 50% into the warp so it never fights the yaw/pitch
                    // correction.
                    val clamped = wrapPi(horizonRollFiltered).coerceIn(
                        -horizonLockMode.rollClampRad,
                        horizonLockMode.rollClampRad,
                    )
                    -clamped * HORIZON_ROLL_BLEND
                }
            }
        }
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
     * orientation data yet.
     */
    private fun recordMagnitude(frameTimestampNs: Long, dx: Float, dy: Float, rot: Float, clamped: Boolean) {
        val now = System.nanoTime()
        if (magWindowStartNs == 0L) magWindowStartNs = now
        magWindowFrames++
        magSumShift += hypot(dx, dy)
        magSumRotDeg += Math.toDegrees(kotlin.math.abs(rot).toDouble()).toFloat()
        if (clamped) magClampedFrames++
        val elapsed = now - magWindowStartNs
        if (elapsed >= MAGNITUDE_LOG_INTERVAL_NS) {
            val n = magWindowFrames.coerceAtLeast(1)
            lastTelemetry = TelemetrySnapshot(
                running = running,
                tier = orientationTier,
                sensorName = primarySensorName,
                sampleRateHz = measuredSampleRateHz,
                frames = n,
                avgShiftPercent = magSumShift / n * 100f,
                avgRotDeg = magSumRotDeg / n,
                clampedFrames = magClampedFrames,
                cropScale = effectiveCropScale,
                strength = strength,
                vendorEisActive = vendorEisActive,
                tauBaseS = tauBase,
                levelName = levelName,
            )
            PLog.i(
                "GyroEis",
                "correction magnitude: frames=$n avgShift=" +
                    "%.2f%%".format(magSumShift / n * 100f) +
                    " avgRot=" + "%.2f°".format(magSumRotDeg / n) +
                    " clamped=$magClampedFrames crop=" + "%.2fx".format(effectiveCropScale) +
                    " vendorEis=$vendorEisActive strength=" + "%.2f".format(strength) +
                    " ts=$frameTimestampNs",
            )
            magWindowStartNs = now
            magWindowFrames = 0
            magSumShift = 0f
            magSumRotDeg = 0f
            magClampedFrames = 0
        }
    }

    fun computeFrameTransform(frameTimestampNs: Long): FrameTransform? {
        if (!running) return null
        val t = synchronized(lock) {
            when {
                sampleCount == 0 && orientationTier == OrientationTier.GYRO_INTEGRATION -> return null
                else -> lastSampleNs
            }
        }
        val queryNs = resolveQueryTime(frameTimestampNs, t)
        val corr = Orientation(0f, 0f, 0f)
        correctionInto(queryNs, corr)
        var dx = shiftX(corr)
        var dy = shiftY(corr)
        val rotation = rotationCorrection(corr) * strength
        dx *= strength
        dy *= strength
        // Dual-mode: vendor EIS owns translation — keep rotation/horizon only.
        if (vendorEisActive) {
            dx = 0f
            dy = 0f
        }
        // Clamp to the crop margin so the warp never reveals black borders.
        val effectiveCrop = effectiveCropScale
        val margin = 0.5f * (1f - 1f / effectiveCrop)
        val clamped = vendorEisActive.not() &&
            (kotlin.math.abs(dx) > margin || kotlin.math.abs(dy) > margin)
        dx = dx.coerceIn(-margin, margin)
        dy = dy.coerceIn(-margin, margin)
        recordMagnitude(frameTimestampNs, dx, dy, rotation, clamped)
        return FrameTransform(
            frameTimestampNs = frameTimestampNs,
            dx = dx,
            dy = dy,
            rotation = rotation * (if (vendorEisActive) VENDOR_MODE_ROTATION_GAIN else 1f),
            scale = effectiveCrop,
        )
    }

    /**
     * Rolling-shutter aware per-strip transforms: rotation is interpolated
     * linearly across the readout window, so each strip (row fraction 0..1)
     * gets the orientation correction at its own scan time.
     *
     * @return interleaved [dx, dy, rot] per strip, length = stripCount * 3,
     * or null when no orientation data is available.
     */
    fun computeStripTransforms(frameTimestampNs: Long, stripCount: Int): FloatArray? {
        val out = FloatArray(stripCount * 3)
        return if (computeStripTransforms(frameTimestampNs, stripCount, out)) out else null
    }

    /**
     * Allocation-free variant: writes [stripCount]*3 floats into [out] (caller-owned, so the
     * preview and encoder threads, which share this engine, never share a scratch array).
     */
    fun computeStripTransforms(frameTimestampNs: Long, stripCount: Int, out: FloatArray): Boolean {
        if (!running || out.size < stripCount * 3) return false
        val lastNs = synchronized(lock) {
            if (sampleCount == 0 && orientationTier == OrientationTier.GYRO_INTEGRATION) {
                return false
            }
            lastSampleNs
        }
        val queryNs = resolveQueryTime(frameTimestampNs, lastNs)
        val corr = Orientation(0f, 0f, 0f)
        val effectiveCrop = effectiveCropScale
        val margin = 0.5f * (1f - 1f / effectiveCrop)
        val vendorRotGain = if (vendorEisActive) VENDOR_MODE_ROTATION_GAIN else 1f
        var anyClamped = false
        for (i in 0 until stripCount) {
            val rowFraction = (i + 0.5f) / stripCount
            // Row 0 is read first: it happens closest to the frame timestamp,
            // later rows trail by up to readoutTimeNs.
            val rowNs = queryNs + ((rowFraction - 0.5f) * readoutTimeNs).toLong()
            correctionInto(rowNs, corr)
            var dx = shiftX(corr)
            var dy = shiftY(corr)
            dx *= strength
            dy *= strength
            if (vendorEisActive) {
                // Dual-mode: vendor EIS owns translation; rotation only.
                dx = 0f
                dy = 0f
            } else if (kotlin.math.abs(dx) > margin || kotlin.math.abs(dy) > margin) {
                anyClamped = true
            }
            dx = dx.coerceIn(-margin, margin)
            dy = dy.coerceIn(-margin, margin)
            out[i * 3] = dx
            out[i * 3 + 1] = dy
            out[i * 3 + 2] = rotationCorrection(corr) * strength * vendorRotGain
        }
        recordMagnitude(frameTimestampNs, out[0], out[1], out[2], anyClamped)
        return true
    }

    /** Clamps/anchors the frame timestamp onto the sensor sample timeline. */
    private fun resolveQueryTime(frameTimestampNs: Long, lastSampleNs: Long): Long {
        return if (frameTimestampNs in 1..lastSampleNs) frameTimestampNs else lastSampleNs
    }

    /** Starts orientation sampling. Returns false when no usable sensor exists. */
    fun start(): Boolean {
        if (running) return true
        val primary = when (orientationTier) {
            OrientationTier.QUATERNION -> rotationVectorSensor
            OrientationTier.GYRO_INTEGRATION -> gyroSensor
            OrientationTier.GRAVITY_FALLBACK -> accelerometerSensor
        } ?: run {
            PLog.w(TAG, "No orientation sensor; real-time EIS unavailable")
            return false
        }
        val listener = when (orientationTier) {
            OrientationTier.QUATERNION -> rotationListener
            OrientationTier.GYRO_INTEGRATION -> gyroListener
            OrientationTier.GRAVITY_FALLBACK -> accelListener
        }
        synchronized(lock) {
            sampleCount = 0
            gapHead = 0; gapCount = 0
            currentOrientation = Orientation(0f, 0f, 0f)
            smoothedOrientation = Orientation(0f, 0f, 0f)
            resetQuat(qMeasured)
            resetQuat(qSmoothed)
            resetQuat(qPrevSample)
            qPrevSampleValid = false
            speedEma = 0f
            smoothVel[0] = 0f; smoothVel[1] = 0f; smoothVel[2] = 0f
            smoothVelQuat[0] = 0f; smoothVelQuat[1] = 0f; smoothVelQuat[2] = 0f
            horizonRollFiltered = 0f
            horizonGate = 0f
            lastSampleNs = 0L
            lastAccelNs = 0L
            magWindowStartNs = 0L
            magWindowFrames = 0
            magSumShift = 0f
            magSumRotDeg = 0f
            magClampedFrames = 0
        }
        rateWindowStartNs = 0L
        rateWindowSamples = 0
        measuredSampleRateHz = 0f
        val registered = try {
            sensorManager.registerListener(listener, primary, SensorManager.SENSOR_DELAY_FASTEST, sensorHandler) ||
                sensorManager.registerListener(listener, primary, SensorManager.SENSOR_DELAY_GAME, sensorHandler)
        } catch (e: Exception) {
            PLog.w(TAG, "registerListener threw for gyro EIS", e)
            false
        }
        if (!registered) {
            PLog.w(TAG, "Failed to register orientation listener for EIS")
            return false
        }
        // Horizon Lock needs gravity even on the quaternion/gyro tiers; the
        // tier-3 fallback reuses its listener as the primary source, so skip
        // the second registration there.
        if (orientationTier != OrientationTier.GRAVITY_FALLBACK &&
            synchronized(lock) { horizonLockMode != HorizonLockMode.OFF }
        ) {
            accelerometerSensor?.let {
                try {
                    sensorManager.registerListener(accelListener, it, SensorManager.SENSOR_DELAY_GAME, sensorHandler)
                } catch (e: Exception) {
                    PLog.w(TAG, "Failed to register horizon-lock accelerometer", e)
                }
            }
        }
        running = true
        PLog.i(TAG, "Real-time gyro EIS started (tier=$orientationTier, quaternion=${hasQuaternionSource})")
        return true
    }

    private fun resetQuat(q: FloatArray) {
        q[0] = 1f; q[1] = 0f; q[2] = 0f; q[3] = 0f
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager.unregisterListener(gyroListener)
        sensorManager.unregisterListener(rotationListener)
        // Keep the accel listener registered only while Horizon Lock is active;
        // unregistering is safe either way and start() re-registers as needed.
        accelerometerSensor?.let { sensorManager.unregisterListener(accelListener, it) }
        synchronized(lock) { sampleCount = 0 }
        PLog.i(TAG, "Real-time gyro EIS stopped")
    }

    fun release() {
        stop()
        sensorThread.quitSafely()
    }
}
