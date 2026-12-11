package com.hinnka.mycamera.gyro.stabilizer


/**
 * Static gyro correction for a single captured frame (Fase 2b).
 *
 * Sampled from the shared [StabilizationEngine] at shutter time so the still
 * photo / live photo pipeline can apply the exact warp the viewfinder showed.
 * Stores both the legacy normalized shifts and the projective orientation
 * needed to reproduce the preview warp in the still-image pipeline.
 */
data class GyroWarpPose(
    val dx: Float,
    val dy: Float,
    val rotation: Float,
    val scale: Float = StabilizationEngine.CROP_SCALE,
    val yaw: Float = 0f,
    val pitch: Float = 0f,
    val tanHalfHorizontalFov: Float = 0f,
) {
    val isValid: Boolean
        get() = dx.isFinite() && dy.isFinite() && rotation.isFinite() && scale in 1.02f..2f &&
            yaw.isFinite() && pitch.isFinite() && tanHalfHorizontalFov.isFinite() &&
            (dx != 0f || dy != 0f || rotation != 0f || yaw != 0f || pitch != 0f)

    val hasProjectiveData: Boolean
        get() = yaw.isFinite() && pitch.isFinite() && rotation.isFinite() &&
            tanHalfHorizontalFov.isFinite() &&
            tanHalfHorizontalFov > 0f

    /** Encodes into [com.hinnka.mycamera.gallery.MediaMetadata].customProperties. */
    fun toCustomProperties(prefix: String = KEY_PREFIX): Map<String, String> = mapOf(
        "${prefix}dx" to dx.toString(),
        "${prefix}dy" to dy.toString(),
        "${prefix}rot" to rotation.toString(),
        "${prefix}scale" to scale.toString(),
        "${prefix}yaw" to yaw.toString(),
        "${prefix}pitch" to pitch.toString(),
        "${prefix}tan_half_fov" to tanHalfHorizontalFov.toString(),
    )

    companion object {
        const val KEY_PREFIX = "gyro_warp_"

        /** Reads back what [toCustomProperties] wrote; null when absent/corrupt. */
        fun fromCustomProperties(
            properties: Map<String, String>,
            prefix: String = KEY_PREFIX,
        ): GyroWarpPose? {
            val dx = properties["${prefix}dx"]?.toFloatOrNull() ?: return null
            val dy = properties["${prefix}dy"]?.toFloatOrNull() ?: return null
            val rot = properties["${prefix}rot"]?.toFloatOrNull() ?: return null
            val scale = properties["${prefix}scale"]?.let { it.toFloatOrNull() ?: return null }
                ?: StabilizationEngine.CROP_SCALE
            if (scale !in 1.02f..2f) return null
            val yaw = properties["${prefix}yaw"]?.let { it.toFloatOrNull() ?: return null } ?: 0f
            val pitch = properties["${prefix}pitch"]?.let { it.toFloatOrNull() ?: return null } ?: 0f
            val tanHalfFov =
                properties["${prefix}tan_half_fov"]?.let { it.toFloatOrNull() ?: return null } ?: 0f
            if (!yaw.isFinite() || !pitch.isFinite() ||
                (tanHalfFov != 0f && (!tanHalfFov.isFinite() || tanHalfFov <= 0f))
            ) {
                return null
            }
            return GyroWarpPose(
                dx = dx,
                dy = dy,
                rotation = rot,
                scale = scale,
                yaw = yaw,
                pitch = pitch,
                tanHalfHorizontalFov = tanHalfFov,
            )
        }
    }
}
