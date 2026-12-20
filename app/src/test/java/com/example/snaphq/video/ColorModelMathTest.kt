package com.example.snaphq.video

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorModelMathTest {
    @Test fun okLabRoundTripsLinearSrgbPatches() {
        val patches = listOf(
            Triple(1f, 0f, 0f),
            Triple(0f, 1f, 0f),
            Triple(0f, 0f, 1f),
            Triple(1f, 1f, 1f),
            Triple(0f, 0f, 0f),
            Triple(0.18f, 0.18f, 0.18f),
            Triple(0.72f, 0.48f, 0.32f),
            Triple(0.30f, 0.42f, 0.61f),
            Triple(0.08f, 0.22f, 0.47f)
        )
        for ((r, g, b) in patches) {
            val lab = ColorModelMath.linearToOkLab(r, g, b)
            val rgb = ColorModelMath.okLabToLinear(lab.l, lab.a, lab.b)
            assertEquals(r, rgb.first, 1e-4f)
            assertEquals(g, rgb.second, 1e-4f)
            assertEquals(b, rgb.third, 1e-4f)
        }
    }

    @Test fun gamutSafeChromaScalePreservesHueWithoutChannelClipping() {
        val patches = listOf(
            Triple(1f, 0f, 0f),
            Triple(0f, 0f, 1f),
            Triple(0f, 1f, 1f),
            Triple(0f, 1f, 0f)
        )
        for ((r, g, b) in patches) {
            val lab = ColorModelMath.linearToOkLab(r, g, b)
            val gain = ColorModelMath.gamutSafeChromaScale(lab.l, lab.a, lab.b, 1.6f)
            assertTrue(gain in 1f..1.6f)
            val rgb = ColorModelMath.okLabToLinear(lab.l, lab.a * gain, lab.b * gain)
            assertTrue(rgb.first >= -1e-5f && rgb.first <= 1f + 1e-5f)
            assertTrue(rgb.second >= -1e-5f && rgb.second <= 1f + 1e-5f)
            assertTrue(rgb.third >= -1e-5f && rgb.third <= 1f + 1e-5f)
            val originalHue = atan2(lab.b, lab.a)
            val scaledHue = atan2(lab.b * gain, lab.a * gain)
            val hueDelta = atan2(sin(scaledHue - originalHue), cos(scaledHue - originalHue))
            assertTrue(abs(hueDelta) <= 1e-3f)
        }
    }

    @Test fun gamutScaleDoesNotExpandContractionOrOutOfGamutInput() {
        assertEquals(1f, ColorModelMath.gamutSafeChromaScale(0.5f, 0.2f, 0.1f, 0.8f), 0f)
        assertEquals(1f, ColorModelMath.gamutSafeChromaScale(0.5f, 2f, 2f, 1.6f), 0f)
    }

    @Test fun skinProtectionCapsSkinBoostAtFivePercent() {
        assertEquals(1f, ColorModelMath.skinProtectionFactor(0f), 0f)
        assertTrue(ColorModelMath.skinProtectionFactor(1f) <= 0.05f)
        assertTrue(ColorModelMath.skinProtectionFactor(1f) < ColorModelMath.skinProtectionFactor(0f))
    }

    @Test fun highlightShadowGuardProtectsBlackAndSpecularEndpoints() {
        assertEquals(0f, ColorModelMath.highlightShadowChromaGuard(0.01f), 0f)
        assertEquals(1f, ColorModelMath.highlightShadowChromaGuard(0.5f), 0f)
        assertEquals(0f, ColorModelMath.highlightShadowChromaGuard(0.99f), 0f)
    }

    @Test fun resolveSigmaNFallsBackAndClampsMeasuredValues() {
        assertEquals(ColorModelMath.FALLBACK_SIGMA_N, ColorModelMath.resolveSigmaN(null, true), 0f)
        assertEquals(ColorModelMath.FALLBACK_SIGMA_N, ColorModelMath.resolveSigmaN(Double.NaN, true), 0f)
        assertEquals(ColorModelMath.FALLBACK_SIGMA_N, ColorModelMath.resolveSigmaN(-1.0, true), 0f)
        assertEquals(ColorModelMath.FALLBACK_SIGMA_N, ColorModelMath.resolveSigmaN(0.012, false), 0f)
        assertEquals(0.012f, ColorModelMath.resolveSigmaN(0.012, true), 1e-6f)
        assertEquals(0.05f, ColorModelMath.resolveSigmaN(0.5, true), 0f)
    }

    @Test fun parityTargetsMatchExistingVideoMathConstants() {
        assertEquals(2, ParityTargets.toneMode)
        assertEquals(Triple(W_SMALL, W_MED, W_BROAD), ParityTargets.broadWeights)
        assertEquals(0.012f, ParityTargets.acutanceMidCap, 0f)
        assertEquals(0.020f, ParityTargets.acutanceMaxCap, 0f)
        assertEquals(0.05f, ParityTargets.skinSatBoostMax, 0f)
    }
}
