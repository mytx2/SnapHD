package com.example.snaphq.video

import org.junit.Assert.assertEquals
import org.junit.Test

class TransportPolicyTest {
    @Test fun floorTo8NeverRoundsNonAlignedDimensionsUp() {
        assertEquals(16, floorTo8(17)); assertEquals(16, floorTo8(23))
        assertEquals(24, floorTo8(24)); assertEquals(24, floorTo8(31)); assertEquals(32, floorTo8(32))
    }
    @Test fun nativeCadencePreservesCommonRates() {
        assertEquals(24, nominalSourceFps(23.976)); assertEquals(24, nominalSourceFps(24.0))
        assertEquals(25, nominalSourceFps(25.0)); assertEquals(30, nominalSourceFps(29.97))
        assertEquals(30, nominalSourceFps(30.0)); assertEquals(50, nominalSourceFps(50.0))
        assertEquals(60, nominalSourceFps(59.94)); assertEquals(60, nominalSourceFps(60.0))
    }
}
