package com.hinnka.mycamera.gyro.vendor

import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.os.Build
import com.hinnka.mycamera.utils.DeviceUtil

/**
 * Undocumented vendor EIS ("Super Stabilization") CaptureRequest keys.
 *
 * Inspired by SmoothCam: on many devices the OEM exposes extra stabilization
 * through vendor tags that are NOT part of CaptureResult.RequestAvailableCapabilities
 * and are never advertised in the settings descriptions. We probe a list of
 * known key names (Qualcomm EISv3/EIS-Realtime, Samsung VDIS, OPPO/Oplus,
 * Motorola, Sony) and try to set each one with the correct value type inside
 * a try/catch — devices that do not know a key simply ignore it, never crash.
 *
 * Every applied key is verified against subsequent CaptureResults: if the HAL
 * echoes the key back with a non-null value we consider it truly accepted;
 * if not, the UI chip disappears and the feature is reported unsupported.
 */
object VendorEisKeys {

    private const val TAG = "VendorEisKeys"

    enum class ValueType { INT, BYTE }

    data class Candidate(
        val keyName: String,
        val type: ValueType,
        val value: Int,
        val vendor: String,
        val priority: Int,
    )

    /**
     * Probed keys sorted so the current device's vendor family comes first.
     * Unknown keys are harmless: the framework drops values for tag names the
     * HAL never registered, and type mismatches throw inside our try/catch.
     */
    private fun candidatesFor(manufacturer: String, brand: String): List<Candidate> {
        val man = manufacturer.lowercase().trim()
        val brd = brand.lowercase().trim()
        fun is(vararg names: String): Boolean = names.any { man.contains(it) || brd.contains(it) }

        val qualcomm = listOf(
            Candidate("org.quic.camera2.EISnamespace.CaptureRequestEISV3ENABLE", ValueType.BYTE, 1, "Qualcomm EISv3", 0),
            Candidate("org.quic.camera2.EISnamespace.CaptureRequestEISV3EISMODE", ValueType.BYTE, 1, "Qualcomm EISv3", 0),
            Candidate("org.quic.camera2.EISnamespace.CaptureRequestEISMODE", ValueType.BYTE, 1, "Qualcomm EISv3", 0),
            Candidate("org.quic.camera2.realtime.CaptureRequestEISRTENABLE", ValueType.BYTE, 1, "Qualcomm EIS Realtime", 0),
            Candidate("org.codeaurora.camera.CaptureRequestEISV3ENABLE", ValueType.BYTE, 1, "Qualcomm EISv3", 0),
            Candidate("org.codeaurora.photosystem.CaptureRequestEISMODE", ValueType.INT, 1, "Qualcomm EIS (codeaurora)", 0),
        )
        val samsung = listOf(
            Candidate("com.samsung.android.vdis.mode", ValueType.INT, 1, "Samsung VDIS", 0),
            Candidate("com.samsung.android.vdis.enable", ValueType.INT, 1, "Samsung VDIS", 0),
            Candidate("com.samsung.vdis.mode", ValueType.INT, 1, "Samsung VDIS", 0),
        )
        val oppo = listOf(
            Candidate("vendor.oppo.camera.eis.enable", ValueType.INT, 1, "OPPO/OnePlus/Realme", 0),
            Candidate("vendor.oppo.camera.super.stabilization.enable", ValueType.INT, 1, "OPPO/OnePlus/Realme", 0),
            Candidate("vendor.oplus.camera.eis.enable", ValueType.INT, 1, "OPPO/OnePlus/Realme", 0),
            Candidate("com.oppo.camera.eis.super.enable", ValueType.INT, 1, "OPPO/OnePlus/Realme", 0),
        )
        val motorola = listOf(
            Candidate("com.motorola.camera.stabilization.mode", ValueType.INT, 1, "Motorola", 0),
            Candidate("vendor.motorola.camera.eis.enable", ValueType.INT, 1, "Motorola", 0),
        )
        val sony = listOf(
            Candidate("com.sony.mobile.steadyshot.mode", ValueType.INT, 1, "Sony SteadyShot", 0),
            Candidate("com.sonyericsson.steadyshot.enable", ValueType.INT, 1, "Sony SteadyShot", 0),
        )

        // Device-family first, everything else after as a fallback probe.
        val byFamily = when {
            DeviceUtil.isQualcomm -> qualcomm + samsung + oppo + motorola + sony
            is("samsung") -> samsung + qualcomm + oppo + motorola + sony
            is("oppo", "oneplus", "realme", "oplus") -> oppo + qualcomm + samsung + motorola + sony
            is("motorola", "moto") -> motorola + qualcomm + samsung + oppo + sony
            is("sony") -> sony + qualcomm + samsung + oppo + motorola
            else -> qualcomm + samsung + oppo + motorola + sony
        }
        return byFamily
    }

    /** Human-readable vendor family of the current device (for UI/logging). */
    fun detectedVendor(): String {
        val man = Build.MANUFACTURER ?: ""
        return when {
            DeviceUtil.isQualcomm -> "Qualcomm"
            man.contains("samsung", ignoreCase = true) -> "Samsung"
            man.contains("oppo", true) || man.contains("oplus", true) ||
                man.contains("oneplus", true) || man.contains("realme", true) -> "OPPO/Oplus"
            man.contains("motorola", true) -> "Motorola"
            man.contains("sony", true) -> "Sony"
            else -> man.ifBlank { "Unknown" }
        }
    }

    /** One vendor key that was accepted by the request builder (no exception). */
    data class AppliedKey(val keyName: String, val type: ValueType)

    /**
     * Try to apply every candidate vendor EIS key to the request builder.
     * Returns the [AppliedKey]s that were set without throwing —
     * this is "applied", NOT yet "accepted" (the HAL may still drop them;
     * verify with [isAccepted] on CaptureResults).
     */
    fun apply(builder: CaptureRequest.Builder): List<AppliedKey> {
        val applied = mutableListOf<AppliedKey>()
        for (candidate in candidatesFor(Build.MANUFACTURER ?: "", Build.BRAND ?: "")) {
            try {
                when (candidate.type) {
                    ValueType.INT -> builder.set(
                        CaptureRequest.Key<Int>(candidate.keyName, Int::class.java),
                        candidate.value
                    )
                    ValueType.BYTE -> builder.set(
                        CaptureRequest.Key<Byte>(candidate.keyName, Byte::class.java),
                        candidate.value.toByte()
                    )
                }
                applied += AppliedKey(candidate.keyName, candidate.type)
            } catch (e: Exception) {
                // Key not recognized by this HAL or wrong type — safe to skip.
            }
        }
        return applied
    }

    /**
     * True when at least one applied key came back in a CaptureResult with a
     * non-null value — i.e. the device actually honored it.
     */
    fun isAccepted(result: CaptureResult, applied: List<AppliedKey>): Boolean =
        applied.any { entry ->
            try {
                when (entry.type) {
                    ValueType.INT -> result.get(CaptureResult.Key<Int>(entry.keyName, Int::class.java))
                    ValueType.BYTE -> result.get(CaptureResult.Key<Byte>(entry.keyName, Byte::class.java))
                } != null
            } catch (e: Exception) {
                false
            }
        }
}
