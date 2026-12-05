package com.hinnka.mycamera.gyro.stabilizer

import kotlin.math.PI

/**
 * User-facing strength tiers for the real-time gyro EIS (Fase 2c / SmoothCam
 * parameter set).
 *
 * Each tier configures the knobs of [StabilizationEngine]:
 *  - [strength]: how much of the measured handshake correction is applied.
 *  - [cropScale]: zoom reserved so the warp never samples outside the frame
 *    (1.10 -> 10% margin, 1.16 -> ~16% margin).
 *  - [tauBase]: base time constant of the adaptive smoothing reference
 *    (SmoothCam-style). The engine keeps an EMA of the angular speed and
 *    derives tau = max(0.06s, tauBase * exp(-speedEma * 1.3)), so a still hand
 *    locks the reference (tau ~ tauBase) and a fast pan shrinks the time
 *    constant exponentially so the camera follows without lag.
 */
enum class GyroEisLevel(
    val strength: Float,
    val cropScale: Float,
    val tauBase: Float,
) {
    /** Moderate smoothing (tauBase ~0.35 s), 10% crop margin. */
    STANDARD(
        strength = 0.8f,
        cropScale = 1.10f,
        tauBase = 0.35f,
    ),

    /** Aggressive smoothing (tauBase ~0.55 s) with a larger ~16% crop margin. */
    HIGH(
        strength = 1.0f,
        cropScale = 1.16f,
        tauBase = 0.55f,
    );

    companion object {
        val DEFAULT = STANDARD
    }
}

/**
 * Horizon Lock mode (SmoothCam technique #3). When active, the in-plane roll
 * correction is computed separately from the accelerometer gravity direction
 * instead of the gyro-integrated roll, so the horizon stays level regardless
 * of gyro roll drift.
 */
enum class HorizonLockMode {
    /** Roll follows the gyro correction as before. */
    OFF,

    /** Roll corrected from gravity, clamped to +-30 degrees (conservative). */
    LEVEL,

    /** Roll corrected from gravity with no clamp (full 360 degree leveling). Experimental. */
    DEGREE_360;

    /** Clamp applied to the gravity-derived roll, in radians. */
    val rollClampRad: Float
        get() = when (this) {
            LEVEL -> (PI.toFloat() / 6f)
            DEGREE_360 -> PI.toFloat()
            OFF -> 0f
        }
}
