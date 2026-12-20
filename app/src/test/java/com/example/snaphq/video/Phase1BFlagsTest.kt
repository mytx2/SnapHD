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
    }
}
