package com.hinnka.mycamera.raw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawToneMappingParametersTest {
    @Test
    fun engineExposureCompensationIsNeutralForEveryEngine() {
        for (engine in RawRenderingEngine.entries) {
            assertEquals(
                0f,
                RawToneMappingParameters.DEFAULT.engineExposureCompensationEv(engine), 0f,
            )
            assertEquals(
                0f,
                RawToneMappingParameters.DEFAULT.copy(canonExposureCompensationEv = 0.75f)
                    .engineExposureCompensationEv(engine), 0f,
            )
        }
    }

    @Test
    fun colorMatchingOnlyAppliesToCalibratedEngines() {
        for (engine in RawRenderingEngine.entries) {
            if (engine.isHncs || engine.isLeica) continue
            assertEquals(false, RawToneMappingParameters.DEFAULT.colorMatchingEnabled(engine))
        }
    }

    @Test
    fun profileAndAcr3ToneMapsRemainDistinctSelections() {
        val profile = RawToneMappingParameters.DEFAULT
            .withProfileToneMapMode(RawProfileToneMapMode.Profile)
        val acr3 = profile.withProfileToneMapMode(RawProfileToneMapMode.Default)

        assertTrue(profile.useProfileToneMap)
        assertEquals(RawProfileToneMapMode.Profile, profile.profileToneMapMode)
        assertEquals(false, acr3.useProfileToneMap)
        assertEquals(RawProfileToneMapMode.Default, acr3.profileToneMapMode)
    }
}
