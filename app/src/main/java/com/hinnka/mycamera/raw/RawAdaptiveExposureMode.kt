package com.hinnka.mycamera.raw

/**
 * The mutually exclusive capture/development modes for adaptive RAW exposure handling.
 *
 * [QUALCOMM_ADRC] and [AZX_HDR] share Fast Moments exposure metering.
 * [QUALCOMM_ADRC] applies scene-linear TMC12 and multi-scale Guided Filter LTM.
 * [AZX_HDR] is the default and applies HDRNet bilateral tone mapping.
 * [OFF] disables adaptive exposure and local tone mapping.
 */
enum class RawAdaptiveExposureMode(val persistedValue: String) {
    QUALCOMM_ADRC("QUALCOMM_ADRC"),
    AZX_HDR("AZX_HDR"),
    OFF("OFF");

    val usesQualcommAdrc: Boolean
        get() = this == QUALCOMM_ADRC

    val usesAzxHdr: Boolean
        get() = this == AZX_HDR

    val generatesProfileGainTableMap: Boolean
        get() = usesQualcommAdrc || usesAzxHdr

    companion object {
        val DEFAULT: RawAdaptiveExposureMode = AZX_HDR

        fun resolve(
            useAzxHdr: Boolean,
            useQualcommAdrc: Boolean = false,
        ): RawAdaptiveExposureMode {
            return when {
                useQualcommAdrc -> QUALCOMM_ADRC
                useAzxHdr -> AZX_HDR
                else -> OFF
            }
        }

        fun fromPersistedValue(
            value: String?,
            fallback: RawAdaptiveExposureMode = DEFAULT,
        ): RawAdaptiveExposureMode {
            if (value == null) return fallback
            return when {
                value.equals(QUALCOMM_ADRC.persistedValue, ignoreCase = true) -> QUALCOMM_ADRC
                value.equals(AZX_HDR.persistedValue, ignoreCase = true) ||
                    value.equals("HDRNET", ignoreCase = true) ||
                    value.equals("HDR_NET", ignoreCase = true) -> AZX_HDR
                value.equals(OFF.persistedValue, ignoreCase = true) -> OFF
                else -> fallback
            }
        }
    }
}
