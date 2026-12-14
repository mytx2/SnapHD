package com.example.snaphq.video.timing

import org.junit.Assert.assertEquals
import org.junit.Test

class SourceFpsPolicyTest {
    @Test fun preservesCommonSourceRates() {
        assertEquals(60, SourceFpsPolicy.outputFps(60.0, 60))
        assertEquals(60, SourceFpsPolicy.outputFps(59.94, 60))
        assertEquals(50, SourceFpsPolicy.outputFps(50.0, 50))
        assertEquals(48, SourceFpsPolicy.outputFps(48.0, 48))
        assertEquals(30, SourceFpsPolicy.outputFps(30.0, 30))
        assertEquals(30, SourceFpsPolicy.outputFps(29.97, 30))
        assertEquals(25, SourceFpsPolicy.outputFps(25.0, 25))
        assertEquals(24, SourceFpsPolicy.outputFps(23.976, 24))
    }

    @Test fun measuredRateTakesPrecedenceOverDeclaredRate() {
        assertEquals(60, SourceFpsPolicy.outputFps(59.94, 30))
    }

    @Test fun fallsBackToDeclaredRateWhenMeasurementIsInvalid() {
        assertEquals(30, SourceFpsPolicy.outputFps(Double.NaN, 30))
        assertEquals(60, SourceFpsPolicy.outputFps(0.0, 60))
    }

    @Test fun clampsOnlyToEncoderPolicyRange() {
        assertEquals(60, SourceFpsPolicy.outputFps(120.0, 120))
        assertEquals(15, SourceFpsPolicy.outputFps(15.0, 15))
    }

    @Test fun usesThirtyWhenNoUsableRateExists() {
        assertEquals(30, SourceFpsPolicy.outputFps(null, null))
        assertEquals(30, SourceFpsPolicy.outputFps(Double.NaN, 0))
    }
}
