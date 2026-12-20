package com.example.snaphq.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadianceToneMathTest {
    @Test fun strictMonotonicityForStrengths() {
        for (strength in floatArrayOf(0.4f, 0.8f, 1.0f, 1.2f)) {
            var previous = RadianceToneMath.evalScaledTone(0f, strength)
            for (i in 1..1000) {
                val current = RadianceToneMath.evalScaledTone(i / 1000f, strength)
                assertTrue("non-monotone at $i for strength=$strength", current > previous)
                previous = current
            }
        }
    }

    @Test fun endpointsAndKnotCheckpoints() {
        assertEquals(0f, RadianceToneMath.evalToneSpline(0f), 1e-5f)
        assertEquals(1f, RadianceToneMath.evalToneSpline(1f), 1e-5f)
        assertEquals(0.277f, RadianceToneMath.evalToneSpline(0.22f), 1e-3f)
        assertEquals(0.419f, RadianceToneMath.evalToneSpline(0.35f), 1e-3f)
    }

    @Test fun hdrAndNegativeLumaAreIdentity() {
        assertEquals(1f, RadianceToneMath.lumaRatioForY(1f, 1f), 0f)
        assertEquals(1f, RadianceToneMath.lumaRatioForY(1.5f, 1f), 0f)
        assertEquals(1f, RadianceToneMath.lumaRatioForY(-0.1f, 1f), 0f)
    }
}