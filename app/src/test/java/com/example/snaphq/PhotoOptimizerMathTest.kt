package com.example.snaphq

import org.junit.Assert.*
import org.junit.Test

class PhotoOptimizerMathTest {
    @Test fun gainMapSanitizesGammaToInverseAndBoundsRatios() {
        val p = PhotoHdrMath.sanitizeGainMap(
            gamma = floatArrayOf(2f, 0.05f, 9f),
            ratioMin = floatArrayOf(0.5f, 100f, 2f),
            ratioMax = floatArrayOf(0.25f, 0.01f, 128f),
            epsilonSdr = floatArrayOf(-1f, 0.05f, 1f),
            epsilonHdr = floatArrayOf(0f, 0.2f, Float.NaN),
            hdrHeadroom = 4f, sdrHeadroom = 1f
        )
        assertEquals(0.5f, p.inverseGamma[0], 1e-6f)
        assertEquals(10f, p.inverseGamma[1], 1e-5f)
        assertEquals(0.25f, p.inverseGamma[2], 1e-6f)
        assertTrue(p.logRatioMax[0] >= p.logRatioMin[0])
        assertTrue(p.logRatioMax[1] >= p.logRatioMin[1])
        assertEquals(1f / 64f, kotlin.math.exp(p.logRatioMin[1]), 1e-6f)
        assertEquals(0.1f, p.epsilonSdr[2], 1e-6f)
        assertEquals(0f, p.epsilonHdr[2], 1e-6f)
    }

    @Test fun virtualHeadroomDenominatorIsGuarded() {
        val p = PhotoHdrMath.sanitizeGainMap(
            FloatArray(3) { 1f }, FloatArray(3) { 1f }, FloatArray(3) { 2f },
            FloatArray(3), FloatArray(3), hdrHeadroom = 1.00001f, sdrHeadroom = 1f
        )
        assertEquals(0f, p.virtualSdrHeadroom, 0f)
    }

    @Test fun alpha8ExpansionDuplicatesScalarAndHonorsStride() {
        val rgba = PhotoHdrMath.expandAlpha8ToRgba(
            byteArrayOf(0x10, 0x20, 0x7f, 0x7f, 0x30, 0x40, 0x7f, 0x7f),
            width = 2, height = 2, rowStride = 4
        )
        assertArrayEquals(
            byteArrayOf(
                0x10, 0x10, 0x10, 0xff.toByte(), 0x20, 0x20, 0x20, 0xff.toByte(),
                0x30, 0x30, 0x30, 0xff.toByte(), 0x40, 0x40, 0x40, 0xff.toByte()
            ), rgba
        )
    }

    @Test fun nullGainMapUsesSdrFallbackAndApiGate() {
        assertFalse(PhotoHdrMath.shouldUseGainMap(false, 34))
        assertFalse(PhotoHdrMath.shouldUseGainMap(true, 33))
        assertTrue(PhotoHdrMath.shouldUseGainMap(true, 34))
    }

    @Test fun detailParametersAreCappedAnd50MpDisablesCoarseBand() {
        val normal = PhotoHdrMath.detailParams(100, 12_000_000L)
        val huge = PhotoHdrMath.detailParams(100, 50_000_000L)
        assertEquals(0.22f, normal.uAF, 0f)
        assertEquals(0.30f, normal.uAC, 0f)
        assertEquals(0.006f, normal.uToeA, 0f)
        assertEquals(0f, huge.uAC, 0f)
        assertTrue(normal.uAF in 0f..0.55f)
        assertTrue(normal.uAC in 0f..0.80f)
        assertTrue(normal.uToeA in 0f..0.012f)
        assertEquals(0.003f, PhotoHdrMath.detailParams(0, 1L).uSigma0, 1e-6f)
    }
}
