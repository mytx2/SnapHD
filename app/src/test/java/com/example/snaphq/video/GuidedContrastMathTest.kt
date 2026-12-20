package com.example.snaphq.video

import org.junit.Assert.*
import org.junit.Test

class GuidedContrastMathTest {
    @Test fun effectiveCoefficientsMatchThreeBandExpansion() {
        val ps = listOf(0f, 0.03f, 0.2f, 0.5f, 0.91f, 1f)
        val coeffs = listOf(
            floatArrayOf(0.0f, 0.12f, 0.35f, 0.04f, 0.03f, 0.01f),
            floatArrayOf(0.1f, 0.0f, 0.2f, 0.15f, 0.02f, 0.04f),
            floatArrayOf(0.3f, 0.08f, 0.0f, 0.2f, 0.01f, 0.05f)
        )
        for (p in ps) for (i in coeffs[0].indices) {
            val a1 = coeffs[0][i]; val b1 = coeffs[1][i]
            val a2 = coeffs[1][i]; val b2 = coeffs[2][i]
            val a3 = coeffs[2][i]; val b3 = coeffs[0][i]
            val b1p = a1 * p + b1
            val b2p = a2 * p + b2
            val b3p = a3 * p + b3
            val expanded = W_SMALL * (p - b1p) +
                W_MED * (b1p - b2p) + W_BROAD * (b2p - b3p)
            val (aEff, bEff) = combineEffective(a1, b1, a2, b2, a3, b3)
            assertEquals(expanded, aEff * p + bEff, 1e-5f)
        }
    }

    @Test fun constantFieldsProduceZeroBandDelta() {
        for (c in listOf(0f, 0.01f, 0.1f, 0.25f, 0.5f, 0.75f, 0.99f, 1f)) {
            val (a1, b1) = guidedCoeffs(c, c * c, 0.01f)
            val (a2, b2) = guidedCoeffs(c, c * c, 0.02f)
            val (a3, b3) = guidedCoeffs(c, c * c, 0.04f)
            val (aEff, bEff) = combineEffective(a1, b1, a2, b2, a3, b3)
            assertEquals(0f, applyBroadBand(c, aEff, bEff, 1f, 1f, CAPS_MIDTONE), 1e-6f)
        }
    }

    @Test fun smoothCapsStayStrictlyInsideBoundsAndPreserveSign() {
        val caps = listOf(CAPS_MIDTONE, CAPS_SKIN, CAPS_HIGHLIGHT, CAPS_SHADOW)
        for (band in caps) {
            val positive = smoothCap(10f, band)
            val negative = smoothCap(-10f, band)
            assertTrue(positive >= 0f && positive <= band.posCap)
            assertTrue(negative <= 0f && negative >= -band.negCap)
            assertTrue(smoothCap(0.02f, band) > 0f && smoothCap(0.02f, band) < band.posCap)
            assertTrue(smoothCap(-0.02f, band) < 0f && smoothCap(-0.02f, band) > -band.negCap)
            val halfPositive = smoothCap(0.5f * band.posCap, band)
            val halfNegative = smoothCap(-0.5f * band.negCap, band)
            assertTrue(halfPositive > 0f && halfPositive < band.posCap)
            assertTrue(halfNegative < 0f && halfNegative > -band.negCap)
        }
    }

    @Test fun quarterResolutionRadiiAreExact() {
        assertEquals(QuarterRadii(2, 6, 16), quarterRadii(720, 1280))
        assertEquals(QuarterRadii(3, 9, 24), quarterRadii(1080, 1920))
    }
}
