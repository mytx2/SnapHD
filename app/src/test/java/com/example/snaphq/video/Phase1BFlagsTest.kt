package com.example.snaphq.video

import org.junit.Assert.*
import org.junit.Test

class Phase1BFlagsTest {
    @Test fun legacyDefaultsRemainUnchangedAndNewFlagsAreOff() {
        val f = Phase1BFlags.LEGACY
        assertTrue(f.wiener7Tap); assertTrue(f.motionBlur); assertTrue(f.chromaSmooth)
        assertTrue(f.eoCurvature); assertTrue(f.r1Gain)
        assertEquals(0, f.toneMode); assertEquals(0.25f, f.toneLiftLambda, 0f)
        assertEquals(0, f.threshSpace); assertEquals(0, f.maxBFrames)
        assertFalse(f.transferContractV2); assertFalse(f.transportPolicyV2); assertFalse(f.disableWienerMeanBlur)
        assertFalse(f.broadContrast); assertEquals(1.0f, f.broadStrength, 0f)
        assertFalse(f.statsControllerV2); assertFalse(f.preGradeTemporal)
        assertFalse(f.textureConfidenceV2); assertFalse(f.finalAcutance)
        assertFalse(f.colorModelV2); assertFalse(f.photoParityV2)
    }
    @Test fun jsonIncludesNewFlagsAndPresetsAreExact() {
        val json = Phase1BFlags.PILOT_V1.toJson()
        assertTrue(json.contains("\"transferContractV2\":true"))
        assertTrue(json.contains("\"transportPolicyV2\":true"))
        assertTrue(json.contains("\"disableWienerMeanBlur\":true"))
        assertTrue(json.contains("\"appearanceMode\":0"))
        assertTrue(json.contains("\"toneStrength\":1.0"))
        assertEquals(1, Phase1BFlags.DIAG_TONE1.toneMode)
        assertEquals(0.25f, Phase1BFlags.DIAG_TONE1.toneLiftLambda, 0f)
        assertEquals(1, Phase1BFlags.PILOT_TONE2.appearanceMode)
        assertEquals(2, Phase1BFlags.PILOT_TONE2.toneMode)
        assertEquals(1.0f, Phase1BFlags.PILOT_TONE2.toneStrength, 0f)
        assertFalse(Phase1BFlags.PILOT_TONE2.broadContrast)
        assertEquals(1.0f, Phase1BFlags.PILOT_TONE2.broadStrength, 0f)
        assertTrue(Phase1BFlags.PILOT_V2.broadContrast)
        assertEquals(1.0f, Phase1BFlags.PILOT_V2.broadStrength, 0f)
        assertEquals(1, Phase1BFlags.PILOT_V2.appearanceMode)
        assertEquals(2, Phase1BFlags.PILOT_V2.toneMode)
        assertEquals(1.0f, Phase1BFlags.PILOT_V2.toneStrength, 0f)
        assertFalse(Phase1BFlags.PILOT_V2.statsControllerV2)
        assertFalse(Phase1BFlags.PILOT_V2.preGradeTemporal)
        assertFalse(Phase1BFlags.PILOT_V2.textureConfidenceV2)
        assertFalse(Phase1BFlags.PILOT_V2.finalAcutance)
        assertTrue(Phase1BFlags.PILOT_V3.statsControllerV2)
        assertTrue(Phase1BFlags.PILOT_V3.preGradeTemporal)
        assertTrue(Phase1BFlags.PILOT_V3.textureConfidenceV2)
        assertTrue(Phase1BFlags.PILOT_V3.finalAcutance)
        assertTrue(Phase1BFlags.PILOT_V3.broadContrast)
        assertEquals(1.0f, Phase1BFlags.PILOT_V3.broadStrength, 0f)
        assertEquals(2, Phase1BFlags.PILOT_V3.toneMode)
        assertEquals(1, Phase1BFlags.PILOT_V3.appearanceMode)
        assertFalse(Phase1BFlags.PILOT_V3.colorModelV2)
        assertFalse(Phase1BFlags.PILOT_V3.photoParityV2)
        assertTrue(Phase1BFlags.PILOT_V4.colorModelV2)
        assertTrue(Phase1BFlags.PILOT_V4.photoParityV2)
        assertEquals(Phase1BFlags.PILOT_V3, Phase1BFlags.PILOT_V4.copy(colorModelV2 = false, photoParityV2 = false))
        assertTrue(Phase1BFlags.PILOT_V4.toJson().contains("\"colorModelV2\":true"))
        assertTrue(Phase1BFlags.PILOT_V4.toJson().contains("\"photoParityV2\":true"))
        listOf(
            Phase1BFlags.LEGACY,
            Phase1BFlags.DIAG_TONE1,
            Phase1BFlags.PILOT_V1,
            Phase1BFlags.PILOT_TONE2,
            Phase1BFlags.PILOT_V2,
            Phase1BFlags.PILOT_V3
        ).forEach { prior ->
            assertFalse(prior.colorModelV2)
            assertFalse(prior.photoParityV2)
        }
    }
}
