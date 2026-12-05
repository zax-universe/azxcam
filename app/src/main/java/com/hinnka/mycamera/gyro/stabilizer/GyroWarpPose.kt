package com.hinnka.mycamera.gyro.stabilizer


/**
 * Static gyro correction for a single captured frame (Fase 2b).
 *
 * Sampled from the shared [StabilizationEngine] at shutter time so the still
 * photo / live photo pipeline can apply the exact warp the viewfinder showed.
 * Values are normalized image-plane shifts, exactly as produced by
 * [StabilizationEngine.computeFrameTransform].
 */
data class GyroWarpPose(
    val dx: Float,
    val dy: Float,
    val rotation: Float,
    val scale: Float = StabilizationEngine.CROP_SCALE,
) {
    val isValid: Boolean
        get() = dx != 0f || dy != 0f || rotation != 0f

    /** Encodes into [com.hinnka.mycamera.gallery.MediaMetadata].customProperties. */
    fun toCustomProperties(prefix: String = KEY_PREFIX): Map<String, String> = mapOf(
        "${prefix}dx" to dx.toString(),
        "${prefix}dy" to dy.toString(),
        "${prefix}rot" to rotation.toString(),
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
            return GyroWarpPose(dx, dy, rot)
        }
    }
}
