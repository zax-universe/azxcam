package com.hinnka.mycamera.gyro.stabilizer

/**
 * User-facing strength tiers for the real-time gyro EIS (Fase 2c).
 *
 * Each tier configures three knobs of [StabilizationEngine]:
 *  - [strength]: how much of the measured handshake correction is applied.
 *  - [cropScale]: zoom reserved so the warp never samples outside the frame
 *    (1.10 -> 10% margin, 1.16 -> ~16% margin).
 *  - [lowPassAlpha]: complementary-filter alpha; a smaller alpha tracks the
 *    smoothed reference more slowly, i.e. more aggressive smoothing.
 */
enum class GyroEisLevel(
    val strength: Float,
    val cropScale: Float,
    val lowPassAlpha: Float,
) {
    /** Moderate smoothing, 10% crop margin. */
    STANDARD(
        strength = 0.8f,
        cropScale = 1.10f,
        lowPassAlpha = 0.25f,
    ),

    /** Aggressive smoothing (stronger low-pass) with a larger ~16% crop margin. */
    HIGH(
        strength = 1.0f,
        cropScale = 1.16f,
        lowPassAlpha = 0.08f,
    );

    companion object {
        val DEFAULT = STANDARD
    }
}
