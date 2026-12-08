package com.hinnka.mycamera.gyro.stabilizer

import kotlin.math.PI

/**
 * User-facing strength tiers for the real-time gyro EIS (Fase 2c / SmoothCam
 * parameter set).
 *
 * Each tier configures the knobs of [StabilizationEngine]:
 *  - [strength]: how much of the measured handshake correction is applied.
 *  - [cropScale]: zoom reserved so the warp never samples outside the frame
 *    (1.30 -> 30% margin, 1.50 -> 50% margin). SmoothCam derives its
 *    correction limit from this margin; 1.10/1.16 left corrections clamping
 *    at the frame edge, which read as "no stabilizer".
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
    /** Moderate smoothing (tauBase ~0.35 s), 30% crop margin (EIS 1.3x). */
    STANDARD(
        strength = 1.0f,
        cropScale = 1.30f,
        tauBase = 0.35f,
    ),

    /**
     * Aggressive smoothing (tauBase ~0.65 s) with a 100% crop margin (EIS 2.0x).
     * User-approved: heavy crop is acceptable as long as the result is genuinely
     * stable — the SmoothCam margin + gain-shrink bisection still guarantees no
     * corner ever snaps to the frame border, because the geometric margin is
     * derived from this same cropScale (see [StabilizationEngine.geometricMargin]).
     */
    HIGH(
        strength = 1.0f,
        cropScale = 2.0f,
        tauBase = 0.65f,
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
