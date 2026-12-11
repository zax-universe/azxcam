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
import kotlin.math.asin
import kotlin.math.atan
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
 *    integration drift. The reference is an adaptive first-order exponential
 *    low-pass on the quaternion (SmoothCam updateSmoothingAndStore).
 *  - [OrientationTier.GYRO_INTEGRATION]: the gyroscope is fused Mahony-style
 *    with the accelerometer (SoftEis handleGyroSample): a gravity-direction
 *    cross-product correction (adaptive kp: horizon ON 2.1/0.95, OFF 0.6/0.1)
 *    plus a bias estimator is added to omega before small-angle quaternion
 *    integration. Both measured and smoothed poses remain quaternions, and the
 *    reference uses the same adaptive first-order exponential low-pass.
 *  - [OrientationTier.GRAVITY_FALLBACK]: accelerometer gravity only (roll and
 *    pitch observable, yaw unobservable) when neither a rotation vector nor a
 *    gyroscope exists.
 *
 * Anti-pendulum safeguards (field feedback: slow "hanging/pendulum" swing in
 * recorded video):
 *  - critically damped smoothing (above) removes the phase-lag overshoot;
 *  - only [CORRECTION_GAIN] (100%) of the correction is applied;
 *  - a ~0.05 degree soft deadband ignores gyro noise at rest.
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

        /** Adaptive tau responsiveness to the smoothed-reference speed (SmoothCam 1.3). */
        private const val ADAPTIVE_TAU_SPEED_GAIN = 1.3f

        /**
         * Horizon Lock gravity filter time constant (SmoothCam SoftEis uses a very
         * fast 0.004 s roll filter; the roll channel is then fully replaced).
         */
        private const val HORIZON_ROLL_TAU_S = 0.004f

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
         * Horizon Lock roll: SmoothCam SoftEis applies the gravity roll at FULL
         * strength (no blending) — its limits are geometric (limZ from crop) so
         * the roll channel never fights the yaw/pitch warp.
         */
        private const val HORIZON_ROLL_BLEND = 1.0f

        // ---- Mahony-style gravity fusion (SmoothCam SoftEis handleGyroSample) ----

        /** Accel magnitude must stay near 1 g before it can correct gyro drift. */
        private const val FUSION_ACCEL_NORM_TOLERANCE_MS2 = 1.4f
        private const val FUSION_ACCEL_NORM_MIN = GRAVITY_MS2 - FUSION_ACCEL_NORM_TOLERANCE_MS2
        private const val FUSION_ACCEL_NORM_MAX = GRAVITY_MS2 + FUSION_ACCEL_NORM_TOLERANCE_MS2

        /** Quasi-static detection: |omega| <= 1.4 rad/s and |norm - g| <= 1.4. */
        private const val FUSION_QUASI_STATIC_OMEGA = 1.4f
        private const val FUSION_QUASI_STATIC_NORM_DEV = FUSION_ACCEL_NORM_TOLERANCE_MS2

        /** Adaptive Mahony kp gains: horizon ON 2.1/0.95, horizon OFF 0.6/0.1. */
        private const val FUSION_KP_STATIC_HORIZON = 2.1f
        private const val FUSION_KP_DYNAMIC_HORIZON = 0.95f
        private const val FUSION_KP_STATIC = 0.6f
        private const val FUSION_KP_DYNAMIC = 0.1f

        /** Bias estimator: update only when |omega| < 0.08 rad/s, clamp +-0.08 rad/s. */
        private const val BIAS_UPDATE_OMEGA_MAX = 0.08f
        private const val BIAS_CLAMP_RAD_S = 0.08f
        private const val BIAS_ALPHA_MAX = 0.05f

        /** SmoothCam dt clamp for gyro integration (rejects stalls larger than 50 ms). */
        private const val INTEGRATION_DT_MAX_S = 0.05f

        /** Geometric correction margin factor (SmoothCam: (atan margin) * 0.8). */
        private const val GEOMETRIC_MARGIN_FACTOR = 0.8f

        /** Binary-search iterations for the smooth gain shrink at the crop margin. */
        private const val BISECTION_ITERATIONS = 9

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
     * [yaw] and [pitch] retain the projective orientation used by still-photo EIS.
     */
    data class FrameTransform(
        val frameTimestampNs: Long,
        val dx: Float,
        val dy: Float,
        val rotation: Float,
        val scale: Float = CROP_SCALE,
        val yaw: Float = 0f,
        val pitch: Float = 0f,
        val tanHalfHorizontalFov: Float = 0f,
    )

    /** Orientation source tier actually in use for the current session. */
    enum class OrientationTier { QUATERNION, GYRO_INTEGRATION, GRAVITY_FALLBACK }

    private val gyroSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    /** Game rotation vector is preferred because it avoids magnetic-heading jumps. */
    private val gameRotationVectorSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    /** Direct orientation fallback when the game rotation vector is unavailable. */
    private val rotationVectorSensor = gameRotationVectorSensor
        ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        ?: sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)

    /** Filtered gravity source for the final roll-only fallback tier. */
    private val gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // SmoothCam registers its sensor listeners on a HandlerThread at priority -8.
    private val sensorThread = HandlerThread("GyroStabilizerThread", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    /** Number of samples from the active orientation source since start(). */
    @Volatile private var sampleCount = 0
    /** Arrival time uses elapsed-realtime, independent of the sensor timestamp clock domain. */
    @Volatile private var lastOrientationEventElapsedMs = 0L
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

    /** Euler representation of the smoothed reference, retained for fallback and diagnostics. */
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
    private var rateLogWindows = 0
    private var lastLoggedRateHz = 0f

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
            // Log anti-spam: only when the rate moved >10% since the last log,
            // or once every 10 windows (10 s) as a heartbeat. Zero-alloc.
            rateLogWindows++
            val changed = lastLoggedRateHz <= 0f ||
                kotlin.math.abs(hz - lastLoggedRateHz) > lastLoggedRateHz * 0.1f
            if (changed || rateLogWindows >= 10) {
                PLog.i(
                    TAG,
                    "sensor rate: " + "%.0f Hz".format(measuredSampleRateHz) +
                        " (tier=$orientationTier sensor=${primarySensorName})",
                )
                lastLoggedRateHz = measuredSampleRateHz
                rateLogWindows = 0
            }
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

    /** Fused gyro-tier orientation quaternion (body->world, w,x,y,z). */
    private val qGyro = FloatArray(4) { i -> if (i == 0) 1f else 0f }

    // ---- Mahony-style gravity fusion state (zero-allocation, preallocated) ----

    /** Last accelerometer sample (device frame) usable as gravity reference. */
    private var accelX = 0f
    private var accelY = 0f
    private var accelZ = 0f
    private var accelValid = false

    /** Estimated gyro bias (rad/s), per axis, clamped to +-0.08. */
    private val gyroBias = FloatArray(3)

    /** Scratch arrays for the quaternion math (no allocation on the hot path). */
    private val quatTmpA = FloatArray(4)
    private val quatTmpB = FloatArray(4)

    /** True once the fused quaternion has been seeded (gravity seed or first gyro sample). */
    private var gyroSeedValid = false

    private var horizonLockMode = HorizonLockMode.OFF
    private var lastAccelNs = 0L
    @Volatile private var fusionAccelRegistered = false

    /**
     * True when the engine's primary orientation source is the accelerometer
     * (gravity only) even though the tier says otherwise — set by start()'s
     * fallback chain when neither the gyro nor a rotation vector could be
     * registered. The accel listener then drives the Euler orientation and
     * the gyro integration stays idle.
     */
    @Volatile
    private var usingGravityFallback = false

    /** Re-seed the active filter from its first sample after a source switch. */
    @Volatile private var gyroReseedPending = false
    @Volatile private var quaternionReseedPending = false
    @Volatile private var gravityReseedPending = false

    /** Count of gyro samples rejected by the sanity check (diagnostics, GyroEis). */
    private var rejectedSampleCount = 0

    /** Human-readable reason the engine is off / degraded (shown in diagnostics, tag GyroEis). */
    @Volatile
    var offReason: String? = null
        private set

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
        gravitySensor != null || accelerometerSensor != null -> OrientationTier.GRAVITY_FALLBACK
        else -> OrientationTier.GYRO_INTEGRATION
    }

    /** True when the device has a usable orientation source. */
    val hasGyroSensor: Boolean
        get() = gyroSensor != null || rotationVectorSensor != null || gravitySensor != null || accelerometerSensor != null

    /**
     * Tier actually driving corrections right now. [orientationTier] is the
     * best tier the hardware offers; after a watchdog fallback the effective
     * source can be lower (e.g. GYRO_INTEGRATION -> GRAVITY_FALLBACK).
     */
    val effectiveOrientationTier: OrientationTier
        get() {
            val active = candidates.getOrNull(activeCandidateIndex) ?: return orientationTier
            return when {
                active.gravityOnly -> OrientationTier.GRAVITY_FALLBACK
                active.listener === rotationListener -> OrientationTier.QUATERNION
                else -> OrientationTier.GYRO_INTEGRATION
            }
        }

    /** True when a direct-orientation (quaternion) sensor drives the engine. */
    val hasQuaternionSource: Boolean
        get() = rotationVectorSensor != null

    /** Vendor name of the sensor currently chosen as the primary orientation source. */
    val primarySensorName: String
        get() = candidates.getOrNull(activeCandidateIndex)?.sensor?.name ?: when (orientationTier) {
            OrientationTier.QUATERNION -> rotationVectorSensor?.name ?: "none"
            OrientationTier.GYRO_INTEGRATION -> gyroSensor?.name ?: "none"
            OrientationTier.GRAVITY_FALLBACK -> gravitySensor?.name ?: accelerometerSensor?.name ?: "none"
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

    /**
     * Horizontal FOV (degrees) computed from the active lens intrinsics:
     * LENS_INFO_AVAILABLE_FOCAL_LENGTHS (mm) + SENSOR_INFO_PHYSICAL_SIZE (mm),
     * fov = 2 * atan(sensorWidth / (2 * focal)). Null when the characteristics
     * do not carry enough information. NOTE: the caller (camera-open path, e.g.
     * Camera2Controller — outside this file) must invoke
     * [setFovFromCharacteristics] on lens switch/zoom so the warp scale follows
     * the real lens; otherwise the default 60° is wrong per-lens.
     */
    fun horizontalFovDegreesFromCharacteristics(characteristics: CameraCharacteristics?): Float? {
        if (characteristics == null) return null
        val focalMm = characteristics.get(
            CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
        )?.firstOrNull() ?: return null
        val size = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            ?: return null
        if (focalMm <= 0f || size.width <= 0f) return null
        val rad = 2f * atan(size.width / (2f * focalMm))
        val deg = Math.toDegrees(rad.toDouble()).toFloat()
        return deg.takeIf { it in 10f..150f }
    }

    /** Convenience: apply the intrinsics-derived FOV (no-op when unavailable). */
    fun setFovFromCharacteristics(characteristics: CameraCharacteristics?) {
        horizontalFovDegreesFromCharacteristics(characteristics)?.let { setHorizontalFovDegrees(it) }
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
        cropScale = level.cropScale.coerceIn(1.02f, 2.0f)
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

    val tanHalfHorizontalFov: Float
        get() = tan(horizontalFovRad / 2f)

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
            // Before start() the registration state is unknown; start() recomputes
            // it from horizonLockMode, so registering here would create a stale
            // listener that start() cannot attribute.
            if (!running) return
            if (mode != HorizonLockMode.OFF) {
                // On the gravity-fallback tier the primary listener already
                // delivers the gravity vector; registering the same listener on
                // the accelerometer too would mix two timestamp streams.
                if (!usingGravityFallback) {
                    accelerometerSensor?.let {
                        val registered = sensorManager.registerListener(
                            accelListener,
                            it,
                            SensorManager.SENSOR_DELAY_GAME,
                            sensorHandler,
                        )
                        if (registered) fusionAccelRegistered = true
                    }
                }
            } else if (!wasOff && !usingGravityFallback && orientationTier != OrientationTier.GYRO_INTEGRATION) {
                // The gyro tier keeps the accelerometer for gravity fusion even
                // with horizon lock off. On the quaternion tier the only reason
                // it was registered was horizon lock.
                accelerometerSensor?.let { sensorManager.unregisterListener(accelListener, it) }
                fusionAccelRegistered = false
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
            // SmoothCam sanity check: reject non-finite or implausible samples.
            val speed = hypot(hypot(wx, wy), wz)
            if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite() || speed > 25f) {
                // Never silently: a virtual/vendor gyro that constantly emits
                // implausible samples is invisible without this counter.
                rejectedSampleCount++
                if (rejectedSampleCount == 1 || rejectedSampleCount % 500 == 0) {
                    PLog.w(
                        "GyroEis",
                        "sanity check: rejected gyro sample #$rejectedSampleCount " +
                            "(speed=$speed rad/s, finite=${wx.isFinite() && wy.isFinite() && wz.isFinite()})",
                    )
                }
                return
            }
            trackSampleRate(t)
            synchronized(lock) {
                if (gyroReseedPending) {
                    System.arraycopy(qSmoothed, 0, qGyro, 0, 4)
                    System.arraycopy(qSmoothed, 0, qMeasured, 0, 4)
                    eulerFromQuat(qGyro, currentOrientation)
                    eulerFromQuat(qSmoothed, smoothedOrientation)
                    gyroSeedValid = true
                    gyroReseedPending = false
                }
                if (lastSampleNs != 0L && t > lastSampleNs) {
                    val dt = (t - lastSampleNs) * 1e-9f
                    integrate(dt, wx, wy, wz)
                    quaternionDeltaEuler(gapTmp)
                    pushGap(t, gapTmp.yaw, gapTmp.pitch, gapTmp.roll)
                }
                lastSampleNs = t
            }
            recordOrientationDelivery(event.sensor)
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

                if (quaternionReseedPending) {
                    // A replacement quaternion sensor may use a different world
                    // reference. Rebase on its first sample instead of applying
                    // the old sensor's absolute orientation as a sudden warp.
                    System.arraycopy(qMeasured, 0, qSmoothed, 0, 4)
                    System.arraycopy(qMeasured, 0, qPrevSample, 0, 4)
                    qPrevSampleValid = true
                    eulerFromQuat(qMeasured, currentOrientation)
                    eulerFromQuat(qSmoothed, smoothedOrientation)
                    quaternionReseedPending = false
                    lastSampleNs = t
                    pushGap(t, 0f, 0f, 0f)
                } else {

                    // Angular speed for the adaptive tau is taken from the smoothed
                    // reference step itself (see lowPassQuaternion), not from the
                    // raw sensor delta: raw speed includes the handshake and was
                    // collapsing tau exactly when the hand shook.
                    System.arraycopy(qMeasured, 0, qPrevSample, 0, 4)
                    qPrevSampleValid = true

                    if (lastSampleNs != 0L && t > lastSampleNs) {
                        val dt = (t - lastSampleNs) * 1e-9f
                        lowPassQuaternion(dt)
                        quaternionDeltaEuler(gapTmp)
                        pushGap(t, gapTmp.yaw, gapTmp.pitch, gapTmp.roll)
                    }
                    lastSampleNs = t
                }
            }
            recordOrientationDelivery(event.sensor)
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
                if (usingGravityFallback) {
                    val o = currentOrientation
                    o.yaw = 0f
                    o.pitch = 0f
                    o.roll = atan2(-ax, hypot(ay, az))
                    if (gravityReseedPending) {
                        smoothedOrientation.yaw = 0f
                        smoothedOrientation.pitch = 0f
                        smoothedOrientation.roll = o.roll
                        gravityReseedPending = false
                    }
                }
                val norm = hypot(hypot(ax, ay), az).coerceAtLeast(1e-6f)
                // Publish the latest accel sample to the Mahony fusion (the gyro
                // integration reuses it at every gyro sample — no lock juggling).
                accelX = ax; accelY = ay; accelZ = az
                accelValid = norm in FUSION_ACCEL_NORM_MIN..FUSION_ACCEL_NORM_MAX
                // SmoothCam seedOrientationFromGravity: before the first gyro
                // sample, seed the fused orientation (pitch/roll) from gravity.
                if (accelValid && orientationTier == OrientationTier.GYRO_INTEGRATION && !gyroSeedValid) {
                    seedFromGravity(ax, ay, az)
                }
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
                    if (usingGravityFallback) {
                        lowPassAxes(smoothedOrientation, currentOrientation, dt)
                    }
                    if (horizonGate > 0f) {
                        // Fast gravity roll filter (tau 0.01 s), weighted by the gate.
                        val a = (1f - exp(-dt / HORIZON_ROLL_TAU_S)) * horizonGate
                        val raw = atan2(-ax, az)
                        val delta = wrapPi(raw - horizonRollFiltered)
                        horizonRollFiltered = wrapPi(horizonRollFiltered + delta * a)
                    }
                }
                if (usingGravityFallback) {
                    lastSampleNs = t
                    pushGap(t, 0f, 0f, wrapPi(currentOrientation.roll - smoothedOrientation.roll))
                }
                lastAccelNs = t
            }
            recordOrientationDelivery(event.sensor)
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
     * Quaternion-tier smoothing: SmoothCam SoftEis low-pass (first-order
     * exponential) on the quaternion, NOT a spring:
     *   alpha = 1 - exp(-dt / tau),  tau = max(0.06, tauBase * exp(-speedEma * gain))
     * The smoothed reference moves by alpha of the gap per sample; the speedEma
     * is taken from the smoothed reference step (already-smoothed speed, not
     * the raw gyro handshake).
     */
    private fun lowPassQuaternion(dt: Float) {
        // Gap: qSmoothed^-1 ⊗ qMeasured as a rotation vector.
        val w = qSmoothed[0]; val x = qSmoothed[1]; val y = qSmoothed[2]; val z = qSmoothed[3]
        val mx = qMeasured[0]; val my = qMeasured[1]; val mz = qMeasured[2]; val mzz = qMeasured[3]
        val dw = w * mx + x * my + y * mz + z * mzz
        val dx = w * my - x * mx - y * mzz + z * mz
        val dy = w * mz + x * mzz - y * mx + z * my
        val dz = w * mzz - x * mz + y * my + z * mx
        // Rotation vector of the gap: angle = 2*atan2(|vector|, w), axis = vector/|vector|.
        val gapNorm = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        val angle = 2f * atan2(gapNorm, dw)
        val gx = if (gapNorm > 1e-9f) dx / gapNorm * angle else 0f
        val gy = if (gapNorm > 1e-9f) dy / gapNorm * angle else 0f
        val gz = if (gapNorm > 1e-9f) dz / gapNorm * angle else 0f

        // SmoothCam: in 360° horizon mode the reference locks harder
        // (tau >= 0.5 s) and reacts slower to speed (0.65) so the leveling
        // channel never fights an intentional fast pan.
        val tau = adaptiveTau()
        val alpha = 1f - exp(-dt / tau)
        val s0 = gx * alpha; val s1 = gy * alpha; val s2 = gz * alpha

        // Apply the step as an incremental rotation: qSmoothed = exp(step/2) ⊗ qSmoothed.
        val stepNorm = kotlin.math.sqrt(s0 * s0 + s1 * s1 + s2 * s2)
        if (dt > 0f) updateSpeedEma(dt, if (stepNorm > 1e-12f) stepNorm / dt else 0f)
        if (stepNorm > 1e-12f) {
            val half = stepNorm * 0.5f
            val hw = cos(half)
            val hs = sin(half) / stepNorm
            val rx = s0 * hs; val ry = s1 * hs; val rz = s2 * hs
            val nw = hw * w - rx * x - ry * y - rz * z
            val nx = hw * x + rx * w + ry * z - rz * y
            val ny = hw * y - rx * z + ry * w + rz * x
            val nz = hw * z + rx * y - ry * x + rz * w
            qSmoothed[0] = nw; qSmoothed[1] = nx; qSmoothed[2] = ny; qSmoothed[3] = nz
            normalizeQuat(qSmoothed)
        }
    }

    /** First-order Euler low-pass used only by the gravity-only fallback. */
    private fun lowPassAxes(s: Orientation, o: Orientation, dt: Float) {
        val dYaw = wrapPi(o.yaw - s.yaw)
        val dPitch = wrapPi(o.pitch - s.pitch)
        val dRoll = wrapPi(o.roll - s.roll)
        if (dt > 0f) {
            updateSpeedEma(dt, hypot(hypot(dYaw, dPitch), dRoll) / dt)
        }
        val alpha = 1f - exp(-dt / adaptiveTau())
        s.yaw = wrapPi(s.yaw + dYaw * alpha)
        s.pitch = wrapPi(s.pitch + dPitch * alpha)
        s.roll = wrapPi(s.roll + dRoll * alpha)
        if (s.yaw.isNaN() || s.pitch.isNaN() || s.roll.isNaN()) {
            s.yaw = o.yaw; s.pitch = o.pitch; s.roll = o.roll
        }
    }

    /** Quaternion multiply out = a ⊗ b (preallocated arrays; no allocation). */
    private fun quatMul(out: FloatArray, a: FloatArray, b: FloatArray) {
        val aw = a[0]; val ax = a[1]; val ay = a[2]; val az = a[3]
        val bw = b[0]; val bx = b[1]; val by = b[2]; val bz = b[3]
        out[0] = aw * bw - ax * bx - ay * by - az * bz
        out[1] = aw * bx + ax * bw + ay * bz - az * by
        out[2] = aw * by - ax * bz + ay * bw + az * bx
        out[3] = aw * bz + ax * by - ay * bx + az * bw
    }

    /**
     * Gravity direction predicted from the fused quaternion, written into
     * [out3] (body frame; (0,0,1) at identity, matching the accelerometer's
     * flat-on-table reading of +9.81 in z).
     */
    private fun gravityFromQuat(q: FloatArray, out3: FloatArray) {
        // g_body = q* ⊗ (0,0,1) ⊗ q; expanded inline (no allocation).
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        // t = q* ⊗ (0,0,0,1): t = (z, -y, x, w).
        val tw = z; val tx = -y; val ty = x; val tz = w
        // out = t ⊗ q (vector part into out3).
        val ow = tw * w - tx * x - ty * y - tz * z
        val ox = tw * x + tx * w + ty * z - tz * y
        val oy = tw * y - tx * z + ty * w + tz * x
        val oz = tw * z + tx * y - ty * x + tz * w
        out3[0] = ox
        out3[1] = oy
        out3[2] = oz
        if (ow.isNaN() || ox.isNaN() || oy.isNaN() || oz.isNaN()) {
            out3[0] = 0f; out3[1] = 0f; out3[2] = 1f
        }
    }

    /** Euler (pitch about X, yaw about Y, roll about Z) from the fused quaternion. */
    private fun eulerFromQuat(q: FloatArray, out: Orientation) {
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        out.pitch = atan2(2f * (w * x + y * z), 1f - 2f * (x * x + y * y))
        val sinp = 2f * (w * y - z * x)
        out.yaw = if (kotlin.math.abs(sinp) >= 1f)
            kotlin.math.sign(sinp) * (PI.toFloat() / 2f)
        else asin(sinp)
        out.roll = atan2(2f * (w * z + x * y), 1f - 2f * (y * y + z * z))
    }

    /** SmoothCam seedOrientationFromGravity: seed pitch/roll (yaw unobservable) before gyro. */
    private fun seedFromGravity(ax: Float, ay: Float, az: Float) {
        val norm = hypot(hypot(ax, ay), az)
        if (norm < 1e-3f || !norm.isFinite()) return
        val pitch = atan2(ay, az)
        val roll = atan2(-ax, az)
        // Build q = qz(roll) ⊗ qy(0) ⊗ qx(pitch).
        val hp = pitch * 0.5f
        val hr = roll * 0.5f
        val qx = quatTmpA
        qx[0] = cos(hp); qx[1] = sin(hp); qx[2] = 0f; qx[3] = 0f
        val qz = quatTmpB
        qz[0] = cos(hr); qz[1] = 0f; qz[2] = 0f; qz[3] = sin(hr)
        quatMul(qGyro, qz, qx)
        normalizeQuat(qGyro)
        System.arraycopy(qGyro, 0, qMeasured, 0, 4)
        System.arraycopy(qGyro, 0, qSmoothed, 0, 4)
        eulerFromQuat(qGyro, currentOrientation)
        eulerFromQuat(qSmoothed, smoothedOrientation)
        gyroSeedValid = true
    }

    /**
     * Integrates one gyro step (SmoothCam SoftEis handleGyroSample):
     *  - Mahony-style gravity correction: cross(measured gravity, predicted
     *    gravity from the fused quaternion) added to omega with an adaptive
     *    kp (horizon ON 2.1 quasi-static / 0.95 dynamic; OFF 0.6 / 0.1);
     *  - gyro bias estimator (alpha = min(0.05, dt/1.5), clamp +-0.08 rad/s),
     *    updated only while |omega| < 0.08 rad/s;
     *  - small-angle Euler quaternion integration, dt clamped to 50 ms;
     *  - raw and smoothed poses stay as separate quaternions; the reference
     *    follows the measured pose through the adaptive exponential low-pass.
     */
    private fun integrate(dtRaw: Float, wxRaw: Float, wyRaw: Float, wzRaw: Float) {
        val dt = dtRaw.coerceIn(0f, INTEGRATION_DT_MAX_S)
        if (dt <= 0f) return

        var wx = wxRaw
        var wy = wyRaw
        var wz = wzRaw
        val speedRaw = hypot(hypot(wx, wy), wz)

        if (accelValid && gyroSeedValid) {
            gravityFromQuat(qGyro, quatTmpA) // quatTmpA <- predicted gravity (body)
            val inv = 1f / hypot(hypot(accelX, accelY), accelZ)
            val ax = accelX * inv; val ay = accelY * inv; val az = accelZ * inv
            val gx = quatTmpA[0]; val gy = quatTmpA[1]; val gz = quatTmpA[2]
            // e = a × g_pred (MahonyAHRS convention).
            val ex = ay * gz - az * gy
            val ey = az * gx - ax * gz
            val ez = ax * gy - ay * gx
            val normDev = kotlin.math.abs(hypot(hypot(accelX, accelY), accelZ) - GRAVITY_MS2)
            val quasiStatic = speedRaw <= FUSION_QUASI_STATIC_OMEGA &&
                normDev <= FUSION_QUASI_STATIC_NORM_DEV
            val horizonOn = horizonLockMode != HorizonLockMode.OFF
            val kp = when {
                horizonOn && quasiStatic -> FUSION_KP_STATIC_HORIZON
                horizonOn -> FUSION_KP_DYNAMIC_HORIZON
                quasiStatic -> FUSION_KP_STATIC
                else -> FUSION_KP_DYNAMIC
            }
            if (speedRaw < BIAS_UPDATE_OMEGA_MAX) {
                val a = min(BIAS_ALPHA_MAX, dt / 1.5f)
                for (i in 0..2) {
                    val e = when (i) { 0 -> ex; 1 -> ey; else -> ez }
                    val b = (gyroBias[i] + a * e).coerceIn(-BIAS_CLAMP_RAD_S, BIAS_CLAMP_RAD_S)
                    gyroBias[i] = b
                }
            }
            wx += kp * ex + gyroBias[0]
            wy += kp * ey + gyroBias[1]
            wz += kp * ez + gyroBias[2]
        }

        // Small-angle Euler quaternion integration: q += 0.5 * (q ⊗ (0, ω)) * dt.
        val w = qGyro[0]; val x = qGyro[1]; val y = qGyro[2]; val z = qGyro[3]
        val hw = -x * wx - y * wy - z * wz
        val hx = w * wx + y * wz - z * wy
        val hy = w * wy - x * wz + z * wx
        val hz = w * wz + x * wy - y * wx
        val nw = w + 0.5f * hw * dt
        val nx = x + 0.5f * hx * dt
        val ny = y + 0.5f * hy * dt
        val nz = z + 0.5f * hz * dt
        qGyro[0] = nw; qGyro[1] = nx; qGyro[2] = ny; qGyro[3] = nz
        if (nw.isNaN() || nx.isNaN() || ny.isNaN() || nz.isNaN()) {
            qGyro[0] = 1f; qGyro[1] = 0f; qGyro[2] = 0f; qGyro[3] = 0f
        }
        normalizeQuat(qGyro)
        gyroSeedValid = true

        System.arraycopy(qGyro, 0, qMeasured, 0, 4)
        eulerFromQuat(qGyro, currentOrientation)
        lowPassQuaternion(dt)
        eulerFromQuat(qSmoothed, smoothedOrientation)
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
            if (usingGravityFallback || orientationTier == OrientationTier.GRAVITY_FALLBACK) {
                val sm = smoothedOrientation
                val o = currentOrientation
                c.yaw = 0f
                c.pitch = 0f
                c.roll = wrapPi(o.roll - sm.roll)
            } else {
                quaternionDeltaEuler(c)
            }
        }
    }

    /**
     * SmoothCam geometric per-axis correction margin, in normalized frame units:
     *   lim = (atan(halfFov) - atan(halfFov * crop)) * 0.8, mapped through the
     * same rotation->shift conversion used by [shiftX]/[shiftY].
     */
    private fun geometricMargin(crop: Float): Float {
        val hf = horizontalFovRad / 2f
        val limRad = (atan(hf) - atan(hf * crop)) * GEOMETRIC_MARGIN_FACTOR
        return (limRad / (2f * tan(hf))).coerceIn(0.005f, 0.5f)
    }

    /**
     * SmoothCam margin handling: instead of a hard clamp (which snaps to the
     * border on strong shake), shrink the correction gain with a 9-iteration
     * binary search until all crop corners stay inside the frame. dx/dy and the
     * rotation are scaled together, so the correction decays smoothly and never
     * snaps. Returns the gain in [0, 1] (1 = no reduction needed).
     */
    private fun gainShrink(dx: Float, dy: Float, rot: Float, margin: Float): Float {
        // Small-angle rotation displaces a corner by |rot| * half-extent (0.5 in
        // normalized units on both axes).
        val rotDisp = kotlin.math.abs(rot) * 0.5f
        fun feasible(g: Float): Boolean =
            kotlin.math.abs(dx) * g + rotDisp * g <= margin &&
                kotlin.math.abs(dy) * g + rotDisp * g <= margin
        if (feasible(1f)) return 1f
        var lo = 0f
        var hi = 1f
        repeat(BISECTION_ITERATIONS) {
            val mid = (lo + hi) * 0.5f
            if (feasible(mid)) lo = mid else hi = mid
        }
        return lo
    }

    /**
     * Soft deadband: corrections smaller than ~0.05° (gyro noise at rest) are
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
     * the noise deadband and [CORRECTION_GAIN] (100%) of the computed correction
     * is applied; adaptive smoothing and crop limits preserve intentional motion.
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
                    // (gated, fast-filtered) roll, applied as -(roll) at full
                    // strength; crop limits keep it within the safe frame.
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
                sampleCount == 0 -> return null
                else -> lastSampleNs
            }
        }
        val queryNs = resolveQueryTime(frameTimestampNs, t)
        val corr = Orientation(0f, 0f, 0f)
        correctionInto(queryNs, corr)
        var dx = shiftX(corr)
        var dy = shiftY(corr)
        var rotation = rotationCorrection(corr) * strength
        var warpYaw = if (vendorEisActive) 0f else deadband(corr.yaw) * strength
        var warpPitch = if (vendorEisActive) 0f else deadband(corr.pitch) * strength
        dx *= strength
        dy *= strength
        // Dual-mode: vendor EIS owns translation — keep rotation/horizon only.
        if (vendorEisActive) {
            dx = 0f
            dy = 0f
        }
        // SmoothCam margin: binary-search gain shrink, never a hard clamp.
        val margin = geometricMargin(effectiveCropScale)
        var clamped = false
        if (!vendorEisActive) {
            val g = gainShrink(dx, dy, rotation, margin)
            if (g < 1f) clamped = true
            dx *= g
            dy *= g
            rotation *= g
            warpYaw *= g
            warpPitch *= g
        }
        if (vendorEisActive) rotation *= VENDOR_MODE_ROTATION_GAIN
        recordMagnitude(frameTimestampNs, dx, dy, rotation, clamped)
        return FrameTransform(
            frameTimestampNs = frameTimestampNs,
            dx = dx,
            dy = dy,
            rotation = rotation,
            scale = effectiveCropScale,
            yaw = warpYaw,
            pitch = warpPitch,
            tanHalfHorizontalFov = tanHalfHorizontalFov,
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
            if (sampleCount == 0) {
                return false
            }
            lastSampleNs
        }
        val queryNs = resolveQueryTime(frameTimestampNs, lastNs)
        val corr = Orientation(0f, 0f, 0f)
        val margin = geometricMargin(effectiveCropScale)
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
            var rot = rotationCorrection(corr) * strength * vendorRotGain
            dx *= strength
            dy *= strength
            if (vendorEisActive) {
                // Dual-mode: vendor EIS owns translation; rotation only.
                dx = 0f
                dy = 0f
            } else {
                // SmoothCam margin: binary-search gain shrink, never a hard clamp.
                val g = gainShrink(dx, dy, rot, margin)
                if (g < 1f) anyClamped = true
                dx *= g
                dy *= g
                rot *= g
            }
            out[i * 3] = dx
            out[i * 3 + 1] = dy
            out[i * 3 + 2] = rot
        }
        recordMagnitude(frameTimestampNs, out[0], out[1], out[2], anyClamped)
        return true
    }

    /**
     * Computes projective camera-rotation warps for the top, center, and bottom
     * of a rolling-shutter frame. Each matrix is column-major and maps output
     * camera rays back into the source frame.
     */
    fun computeRollingShutterWarpMatrices(
        frameTimestampNs: Long,
        aspectRatio: Float,
        out: FloatArray,
    ): Boolean {
        if (!running || out.size < 27 || aspectRatio <= 0f || !aspectRatio.isFinite()) return false
        val lastNs = synchronized(lock) {
            if (sampleCount == 0) return false
            lastSampleNs
        }
        val queryNs = resolveQueryTime(frameTimestampNs, lastNs)
        val angles = warpAngleScratch.get()
        val correction = Orientation(0f, 0f, 0f)
        for (row in 0..2) {
            val rowNs = when (row) {
                0 -> queryNs - readoutTimeNs / 2L
                1 -> queryNs
                else -> queryNs + readoutTimeNs / 2L
            }
            correctionInto(rowNs, correction)
            val offset = row * 3
            angles[offset] = if (vendorEisActive) 0f else deadband(correction.yaw) * strength
            angles[offset + 1] = if (vendorEisActive) 0f else deadband(correction.pitch) * strength
            angles[offset + 2] = rotationCorrection(correction) * strength *
                (if (vendorEisActive) VENDOR_MODE_ROTATION_GAIN else 1f)
        }
        if (angles.any { !it.isFinite() }) return false

        val tanHalfX = tan(horizontalFovRad / 2f)
        val tanHalfY = tanHalfX / aspectRatio
        val crop = effectiveCropScale
        writeWarpMatrices(angles, 1f, out)
        var gain = 1f
        var clamped = false
        if (!cornersInsideWarp(out, tanHalfX, tanHalfY, crop)) {
            var low = 0f
            var high = 1f
            repeat(BISECTION_ITERATIONS) {
                val candidate = (low + high) * 0.5f
                writeWarpMatrices(angles, candidate, out)
                if (cornersInsideWarp(out, tanHalfX, tanHalfY, crop)) low = candidate
                else high = candidate
            }
            gain = low
            clamped = true
            writeWarpMatrices(angles, gain, out)
        }

        val yaw = (angles[0] + angles[3] + angles[6]) / 3f
        val pitch = (angles[1] + angles[4] + angles[7]) / 3f
        val roll = (angles[2] + angles[5] + angles[8]) / 3f
        val dx = (atan2(sin(yaw), cos(yaw)) / (2f * tanHalfX)).coerceIn(-0.5f, 0.5f) * gain
        val dy = (pitch / (2f * tanHalfY)).coerceIn(-0.5f, 0.5f) * gain
        recordMagnitude(frameTimestampNs, dx, dy, roll * gain, clamped)
        return true
    }

    private fun writeWarpMatrices(angles: FloatArray, gain: Float, out: FloatArray) {
        for (row in 0..2) {
            val offset = row * 3
            val yaw = angles[offset] * gain
            val pitch = angles[offset + 1] * gain
            val roll = angles[offset + 2] * gain
            val cy = cos(yaw)
            val sy = sin(yaw)
            val cx = cos(pitch)
            val sx = sin(pitch)
            val cz = cos(roll)
            val sz = sin(roll)

            // R = Ry(yaw) * Rx(pitch) * Rz(roll); store R^-1 = R^T
            // column-major for GLES so the shader maps output rays to source.
            val base = row * 9
            out[base] = cy * cz + sy * sx * sz
            out[base + 1] = -cy * sz + sy * sx * cz
            out[base + 2] = sy * cx
            out[base + 3] = cx * sz
            out[base + 4] = cx * cz
            out[base + 5] = -sx
            out[base + 6] = -sy * cz + cy * sx * sz
            out[base + 7] = sy * sz + cy * sx * cz
            out[base + 8] = cy * cx
        }
    }

    private fun cornersInsideWarp(
        matrices: FloatArray,
        tanHalfX: Float,
        tanHalfY: Float,
        crop: Float,
    ): Boolean {
        for (step in 0..4) {
            val rowT = 1f - step * 0.5f
            val first = 1
            val second = if (rowT >= 0f) 0 else 2
            val amount = kotlin.math.abs(rowT)
            for (corner in 0..3) {
                val ndcX = if ((corner and 1) == 0) -1f else 1f
                val ndcY = if ((corner and 2) == 0) -1f else 1f
                val rayX = ndcX * tanHalfX / crop
                val rayY = -ndcY * tanHalfY / crop
                val x = interpolateWarpComponent(matrices, first, second, amount, 0, rayX, rayY)
                val y = interpolateWarpComponent(matrices, first, second, amount, 1, rayX, rayY)
                val z = interpolateWarpComponent(matrices, first, second, amount, 2, rayX, rayY)
                if (!x.isFinite() || !y.isFinite() || !z.isFinite() || z <= 0.2f) return false
                val u = x / z / (2f * tanHalfX) + 0.5f
                val v = 0.5f - y / z / (2f * tanHalfY)
                if (u < 0f || u > 1f || v < 0f || v > 1f) return false
            }
        }
        return true
    }

    private fun interpolateWarpComponent(
        matrices: FloatArray,
        first: Int,
        second: Int,
        amount: Float,
        component: Int,
        rayX: Float,
        rayY: Float,
    ): Float {
        val firstBase = first * 9
        val secondBase = second * 9
        val firstValue = matrices[firstBase + component] * rayX +
            matrices[firstBase + 3 + component] * rayY +
            matrices[firstBase + 6 + component]
        val secondValue = matrices[secondBase + component] * rayX +
            matrices[secondBase + 3 + component] * rayY +
            matrices[secondBase + 6 + component]
        return firstValue + (secondValue - firstValue) * amount
    }

    private val warpAngleScratch = ThreadLocal.withInitial { FloatArray(9) }

    /** Clamps/anchors the frame timestamp onto the sensor sample timeline. */
    private fun resolveQueryTime(frameTimestampNs: Long, lastSampleNs: Long): Long {
        return if (frameTimestampNs in 1..lastSampleNs) frameTimestampNs else lastSampleNs
    }

    /** One registration candidate for the orientation source (in fallback order). */
    private class Candidate(
        val sensor: Sensor,
        val listener: SensorEventListener,
        val label: String,
        /** True when this candidate drives orientation from gravity alone (yaw unobservable). */
        val gravityOnly: Boolean,
    )

    /**
     * Fallback candidates in priority order for the current tier. The engine
     * must ALWAYS start when any orientation source exists: a rejected accel
     * registration only disables the gravity fusion (gyro-only mode), never
     * the engine itself.
     */
    private fun fallbackCandidates(): List<Candidate> {
        val candidates = ArrayList<Candidate>(4)
        val gyro = gyroSensor
        val rv = rotationVectorSensor
        val gravity = gravitySensor
        val accel = accelerometerSensor
        when (orientationTier) {
            OrientationTier.GYRO_INTEGRATION -> {
                if (gyro != null) candidates.add(Candidate(gyro, gyroListener, "gyro", false))
                if (rv != null) candidates.add(Candidate(rv, rotationListener, rotationSensorLabel(rv), false))
            }
            OrientationTier.QUATERNION -> {
                if (rv != null) candidates.add(Candidate(rv, rotationListener, rotationSensorLabel(rv), false))
                if (gyro != null) candidates.add(Candidate(gyro, gyroListener, "gyro", false))
            }
            OrientationTier.GRAVITY_FALLBACK -> {
                if (gravity != null) candidates.add(Candidate(gravity, accelListener, "gravity", true))
                if (accel != null) candidates.add(Candidate(accel, accelListener, "accelerometer", true))
            }
        }
        // Last resort on the gyro/quaternion tiers: gravity-derived roll only.
        if (orientationTier != OrientationTier.GRAVITY_FALLBACK) {
            gravity?.let { candidates.add(Candidate(it, accelListener, "gravity (roll-only fallback)", true)) }
            accel?.let { candidates.add(Candidate(it, accelListener, "accelerometer (gravity-only fallback)", true)) }
        }
        return candidates
    }

    private fun rotationSensorLabel(sensor: Sensor): String =
        if (sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR) "game-rotation-vector" else "rotation-vector"

    /** Registers [candidate] at decreasing delivery rates; returns true on success. */
    private fun tryRegister(candidate: Candidate): Boolean {
        for (rate in intArrayOf(
            SensorManager.SENSOR_DELAY_FASTEST,
            SensorManager.SENSOR_DELAY_GAME,
            SensorManager.SENSOR_DELAY_NORMAL,
        )) {
            val ok = try {
                sensorManager.registerListener(candidate.listener, candidate.sensor, rate, sensorHandler)
            } catch (e: Exception) {
                PLog.w("GyroEis", "registerListener threw (${candidate.label}, rate=$rate)", e)
                false
            }
            if (ok) return true
        }
        return false
    }

    /** Records only the selected orientation sensor; a fusion accelerometer cannot mask a gyro stall. */
    private fun recordOrientationDelivery(sensor: Sensor) {
        val active = candidates.getOrNull(activeCandidateIndex) ?: return
        if (active.sensor != sensor) return
        lastOrientationEventElapsedMs = android.os.SystemClock.elapsedRealtime()
        if (sampleCount < Int.MAX_VALUE) sampleCount++
    }

    /** Downgrades the orientation source when it stops delivering samples. */
    private val stallWatchdog: Runnable = Runnable {
        if (!running) return@Runnable
        val elapsedSinceDelivery = android.os.SystemClock.elapsedRealtime() - lastOrientationEventElapsedMs
        if (elapsedSinceDelivery < WATCHDOG_DELAY_MS) {
            sensorHandler.postDelayed(stallWatchdog, WATCHDOG_DELAY_MS)
            return@Runnable
        }
        val failed = activeCandidateIndex
        PLog.w(
            "GyroEis",
            "watchdog: orientation source #${failed + 1} has delivered no sample for " +
                "${elapsedSinceDelivery}ms; trying fallback",
        )
        offReason = "stall watchdog: sensor #${failed + 1} delivered no samples; falling back"
        unregisterCandidate(failed)
        val next = registerFrom(failed + 1)
        if (next >= 0) {
            PLog.i("GyroEis", "watchdog: switched to candidate #${next + 1} (${candidates[next].label})")
            sensorHandler.postDelayed(stallWatchdog, WATCHDOG_DELAY_MS)
            if (next > 0) schedulePrimaryProbe()
        } else {
            running = false
            sensorManager.unregisterListener(gyroListener)
            sensorManager.unregisterListener(rotationListener)
            sensorManager.unregisterListener(accelListener)
            fusionAccelRegistered = false
            activeCandidateIndex = -1
            offReason = "watchdog: no sensor delivered samples; engine stopped"
            PLog.w("GyroEis", "watchdog: all candidates failed; engine off")
        }
    }

    private val WATCHDOG_DELAY_MS = 1_200L
    private val PRIMARY_PROBE_WINDOW_MS = 1_000L
    private val PRIMARY_PROBE_RETRY_MS = 8_000L
    private var probeDeliveredSamples = 0
    private var probeTargetSensor: Sensor? = null

    /** Passive listener: only counts primary-sensor events, never feeds corrections. */
    private val primaryProbeListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            probeDeliveredSamples++
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val primaryProbeFinish = Runnable {
        val target = probeTargetSensor
        probeTargetSensor = null
        if (target != null) {
            try {
                sensorManager.unregisterListener(primaryProbeListener, target)
            } catch (_: Exception) {
            }
        }
        if (!running || activeCandidateIndex == 0) return@Runnable
        if (probeDeliveredSamples > 0) {
            val failed = activeCandidateIndex
            unregisterCandidate(failed)
            val recovered = registerFrom(0)
            if (recovered == 0) {
                // Coming from a different tier: reseed even the gyro source.
                val c = candidates[0]
                gyroReseedPending = c.listener === gyroListener
                quaternionReseedPending = c.listener === rotationListener
                gravityReseedPending = c.gravityOnly
                lastOrientationEventElapsedMs = android.os.SystemClock.elapsedRealtime()
                offReason = null
                PLog.i("GyroEis", "primary sensor recovered: back to candidate #1 (${c.label})")
                sensorHandler.removeCallbacks(stallWatchdog)
                sensorHandler.postDelayed(stallWatchdog, WATCHDOG_DELAY_MS)
                return@Runnable
            }
        }
        schedulePrimaryProbe(PRIMARY_PROBE_RETRY_MS)
    }

    private val primaryProbeStart = Runnable {
        if (!running || activeCandidateIndex == 0) return@Runnable
        val primary = candidates.getOrNull(0) ?: return@Runnable
        probeDeliveredSamples = 0
        probeTargetSensor = primary.sensor
        val ok = try {
            sensorManager.registerListener(
                primaryProbeListener,
                primary.sensor,
                SensorManager.SENSOR_DELAY_GAME,
                sensorHandler,
            )
        } catch (e: Exception) {
            PLog.w("GyroEis", "primary probe registration failed (${primary.label})", e)
            false
        }
        if (!ok) {
            probeTargetSensor = null
            schedulePrimaryProbe(PRIMARY_PROBE_RETRY_MS)
            return@Runnable
        }
        sensorHandler.postDelayed(primaryProbeFinish, PRIMARY_PROBE_WINDOW_MS)
    }

    private fun schedulePrimaryProbe(delayMs: Long = PRIMARY_PROBE_RETRY_MS) {
        sensorHandler.removeCallbacks(primaryProbeStart)
        sensorHandler.postDelayed(primaryProbeStart, delayMs)
    }

    private fun cancelPrimaryProbe() {
        sensorHandler.removeCallbacks(primaryProbeStart)
        sensorHandler.removeCallbacks(primaryProbeFinish)
        probeTargetSensor?.let {
            try {
                sensorManager.unregisterListener(primaryProbeListener, it)
            } catch (_: Exception) {
            }
        }
        probeTargetSensor = null
        probeDeliveredSamples = 0
    }

    private fun unregisterCandidate(index: Int) {
        if (index < 0 || index >= candidates.size) return
        val c = candidates[index]
        try {
            sensorManager.unregisterListener(c.listener, c.sensor)
        } catch (e: Exception) {
            PLog.w("GyroEis", "unregisterListener failed for ${c.label}", e)
        }
        if (activeCandidateIndex == index) {
            activeCandidateIndex = -1
            synchronized(lock) {
                gapHead = 0
                gapCount = 0
                lastSampleNs = 0L
                lastAccelNs = 0L
                sampleCount = 0
            }
        }
    }

    /** Registers the first working candidate from [fromIndex]; returns its index or -1. */
    private fun registerFrom(fromIndex: Int): Int {
        for (i in fromIndex until candidates.size) {
            val c = candidates[i]
            if (c.gravityOnly && fusionAccelRegistered) {
                // The same listener cannot feed both the fusion accelerometer
                // and a gravity-only candidate: stale accel callbacks would
                // otherwise overwrite the selected Gravity sensor's roll.
                accelerometerSensor?.let { sensorManager.unregisterListener(accelListener, it) }
                fusionAccelRegistered = false
                synchronized(lock) {
                    accelValid = false
                    lastAccelNs = 0L
                }
            }
            if (tryRegister(c)) {
                // The reference must start at the first delivered sample. On the
                // quaternion and gravity tiers the sample is an absolute
                // orientation; without this seed the next sample would push the
                // full absolute tilt as a correction warp. The gyro tier only
                // reseeds when switching sensors because it integrates deltas.
                gyroReseedPending = i > 0 && c.listener === gyroListener
                quaternionReseedPending = c.listener === rotationListener
                gravityReseedPending = c.gravityOnly
                activeCandidateIndex = i
                usingGravityFallback = c.gravityOnly
                lastOrientationEventElapsedMs = android.os.SystemClock.elapsedRealtime()
                return i
            }
            PLog.w("GyroEis", "listener rejected for ${c.label} (${c.sensor.name}); trying next candidate")
        }
        activeCandidateIndex = -1
        return -1
    }

    private var candidates: List<Candidate> = emptyList()
    @Volatile private var activeCandidateIndex = -1

    /** Starts orientation sampling. Returns false when no usable sensor exists. */
    fun start(): Boolean {
        if (running) return true
        offReason = null
        rejectedSampleCount = 0
        val candidates = fallbackCandidates()
        if (candidates.isEmpty()) {
            offReason = "no orientation sensor (gyro/rotation-vector/accelerometer all missing)"
            PLog.w("GyroEis", "start failed: $offReason")
            return false
        }
        this.candidates = candidates
        // Drop any accelerometer registration inherited from a previous session
        // (or from setHorizonLockMode() called while stopped) before recomputing
        // the primary/fusion/horizon-lock registration below.
        try {
            sensorManager.unregisterListener(accelListener)
        } catch (e: Exception) {
            PLog.w("GyroEis", "clear accelerometer registrations failed", e)
        }
        fusionAccelRegistered = false
        synchronized(lock) {
            sampleCount = 0
            gapHead = 0; gapCount = 0
            currentOrientation = Orientation(0f, 0f, 0f)
            smoothedOrientation = Orientation(0f, 0f, 0f)
            resetQuat(qMeasured)
            resetQuat(qSmoothed)
            resetQuat(qGyro)
            qPrevSampleValid = false
            speedEma = 0f
            accelValid = false
            gyroSeedValid = false
            gyroBias[0] = 0f; gyroBias[1] = 0f; gyroBias[2] = 0f
            horizonRollFiltered = 0f
            horizonGate = 0f
            lastSampleNs = 0L
            gyroReseedPending = false
            quaternionReseedPending = false
            gravityReseedPending = false
            lastOrientationEventElapsedMs = 0L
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
        val chosen = registerFrom(0)
        if (chosen < 0) {
            offReason = "registerListener rejected by every candidate sensor " +
                candidates.joinToString { it.label }
            PLog.w("GyroEis", "start failed: $offReason")
            return false
        }
        val primary = candidates[chosen]
        // The Mahony gravity fusion needs the accelerometer on the gyro tier
        // (always registered when present), and horizon lock needs it on the
        // quaternion tier. Accelerometer failure is NEVER fatal: the engine
        // keeps running gyro-only (accelValid stays false, fusion disabled).
        val primaryIsAccel = primary.listener === accelListener
        val needsAccel = !primaryIsAccel &&
            (orientationTier == OrientationTier.GYRO_INTEGRATION ||
                (orientationTier != OrientationTier.GRAVITY_FALLBACK &&
                    synchronized(lock) { horizonLockMode != HorizonLockMode.OFF }))
        if (needsAccel && accelerometerSensor != null) {
            val accelOk = try {
                sensorManager.registerListener(
                    accelListener,
                    accelerometerSensor,
                    SensorManager.SENSOR_DELAY_GAME,
                    sensorHandler,
                )
            } catch (e: Exception) {
                PLog.w("GyroEis", "registerListener threw for the fusion accelerometer", e)
                false
            }
            if (!accelOk) {
                PLog.w(
                    "GyroEis",
                    "accelerometer listener rejected (${accelerometerSensor.name}); " +
                        "continuing GYRO-ONLY (gravity fusion + horizon lock disabled)",
                )
            }
            fusionAccelRegistered = accelOk
        } else if (needsAccel && accelerometerSensor == null) {
            PLog.w("GyroEis", "no accelerometer on this device; continuing GYRO-ONLY (no gravity fusion)")
        }
        running = true
        sensorHandler.removeCallbacks(stallWatchdog)
        cancelPrimaryProbe()
        sensorHandler.postDelayed(stallWatchdog, WATCHDOG_DELAY_MS)
        PLog.i(
            "GyroEis",
            "Real-time gyro EIS started (tier=$orientationTier, candidate #${chosen + 1}=" +
                "${primary.label}, sensor=${primary.sensor.name}, quaternion=${hasQuaternionSource}, " +
                "gravityFusion=${!primaryIsAccel && accelerometerSensor != null})",
        )
        return true
    }

    private fun resetQuat(q: FloatArray) {
        q[0] = 1f; q[1] = 0f; q[2] = 0f; q[3] = 0f
    }

    fun stop() {
        sensorHandler.removeCallbacks(stallWatchdog)
        cancelPrimaryProbe()
        if (!running) return
        running = false
        lastOrientationEventElapsedMs = 0L
        offReason = "stopped via stop()"
        sensorManager.unregisterListener(gyroListener)
        sensorManager.unregisterListener(rotationListener)
        // Keep the accel listener registered only while Horizon Lock is active;
        // unregistering is safe either way and start() re-registers as needed.
        sensorManager.unregisterListener(accelListener)
        fusionAccelRegistered = false
        synchronized(lock) { sampleCount = 0 }
        PLog.i(TAG, "Real-time gyro EIS stopped")
    }

    fun release() {
        stop()
        sensorThread.quitSafely()
    }
}
