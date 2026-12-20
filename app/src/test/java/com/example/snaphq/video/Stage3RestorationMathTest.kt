package com.example.snaphq.video

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class Stage3RestorationMathTest {
    @Test fun temporalAlphaUsesInstantSeedAndExpectedOrdering() {
        assertEquals(1f, temporalAlpha(0f, TAU_TEXTURE_SEC), 0f)
        assertEquals(1f, temporalAlpha(1f / 30f, 0f), 0f)
        val dt = 1f / 30f
        val uncertain = temporalAlpha(dt, TAU_UNCERTAIN_SEC)
        val texture = temporalAlpha(dt, TAU_TEXTURE_SEC)
        val noisy = temporalAlpha(dt, TAU_LUMA_NOISY_SEC)
        val chroma = temporalAlpha(dt, TAU_CHROMA_SEC)
        assertTrue(uncertain > texture)
        assertTrue(texture > noisy)
        assertTrue(noisy > chroma)
    }

    @Test fun textureConfidenceProtectsCleanDarkTextureAndRejectsFlatNoise() {
        assertEquals(1f, textureConfidence(0.02f, 0.002f), 0f)
        assertEquals(0f, textureConfidence(0.001f, 0.005f), 0f)
        val values = listOf(0.8f, 1.0f, 1.5f, 2.0f, 3.0f)
            .map { textureConfidence(it, 1f) }
        for (i in 1 until values.size) assertTrue(values[i] >= values[i - 1])
        assertEquals(0f, values.first(), 0f)
        assertTrue(values.last() > 0.999f)
    }

    @Test fun acutanceIsZeroInFlatAreasAndBoundedAtExtremeInputs() {
        assertEquals(0f, acutanceDelta(1f, 0f, 0f), 0f)
        for (delta in listOf(-10f, 10f)) {
            val out = acutanceDelta(delta, 1f, 0f, 1f, 10f)
            assertTrue(out >= -ACUTANCE_MAX_CAP && out <= ACUTANCE_MAX_CAP)
        }
        val nonSkin = abs(acutanceDelta(10f, 1f, 0f))
        val skin = abs(acutanceDelta(10f, 1f, 1f))
        assertTrue(skin < nonSkin * 0.50f)
        assertTrue(skin < nonSkin)
    }

    @Test fun shotCutRequiresConsecutiveCandidatesAndResetsOnNormalFrame() {
        val tracker = ShotCutTracker(requiredPersistFrames = 2)
        assertFalse(tracker.update(0.95f, 0.80f))
        assertTrue(tracker.update(0.96f, 0.80f))
        assertFalse(tracker.update(0.97f, 0.80f))
        assertFalse(tracker.update(0.95f, 0.80f))
        assertFalse(tracker.update(0.20f, 0.80f))
        assertFalse(tracker.update(0.95f, 0.80f))
        assertTrue(tracker.update(0.95f, 0.80f))
        tracker.reset()
        assertFalse(tracker.update(0.95f, 0.80f))
    }
}
