package com.example.snaphq.video

import org.junit.Assert.*
import org.junit.Test

class TemporalAndFpsTest {
    @Test fun temporalWeightsAndInvalidation() {
        val state = TemporalState()
        assertFalse(state.step(0L, "a").valid)
        val at30 = state.step(33_333L, "a")
        assertTrue(at30.valid)
        assertEquals(0.14f, at30.alpha, 0.015f)

        val retention = listOf(100_000L, 150_000L, 200_000L, 250_000L).map { dt ->
            val probe = TemporalState()
            probe.step(0L, "a")
            1f - probe.step(dt, "a").alpha
        }
        for (i in 1 until retention.size) assertTrue(retention[i] < retention[i - 1])

        assertFalse(state.step(600_000L, "a").valid)
        assertFalse(state.step(600_000L, "a").valid)
        assertFalse(state.step(599_999L, "a").valid)
        assertFalse(state.step(633_332L, "b").valid)
        state.reset()
        assertFalse(state.step(1_000_000L, "b").valid)
    }

    @Test fun fpsEstimatorSnapsCommonRatesAndHandlesReorderedPts() {
        val rates = listOf(24, 25, 30, 50, 60)
        for (fps in rates) {
            val pts = (0 until 90).map { it * (1_000_000L / fps) }.reversed()
            val estimate = FpsEstimator.estimate(pts)!!
            assertEquals(fps.toDouble(), estimate.fps, 0.02)
            assertTrue(estimate.gridClean)
        }
        val near24 = (0 until 30).map { (it * (1_000_000.0 / 24.4)).toLong() }
        assertEquals(24.0, FpsEstimator.estimate(near24)!!.fps, 0.01)
        val near30 = (0 until 30).map { (it * (1_000_000.0 / 30.5)).toLong() }
        assertEquals(30.0, FpsEstimator.estimate(near30)!!.fps, 0.01)
        val rate27 = (0 until 30).map { (it * (1_000_000.0 / 27.0)).toLong() }
        assertEquals(27.0, FpsEstimator.estimate(rate27)!!.fps, 0.03)
    }

    @Test fun fpsEstimatorBoundsSpanAndSampleCount() {
        val longSpan = (0 until 300).map { it * 33_333L }
        val estimate = FpsEstimator.estimate(longSpan)!!
        assertEquals(30.0, estimate.fps, 0.05)
        val highRate = (0 until 400).map { it * 8_333L }
        assertEquals(120.0, FpsEstimator.estimate(highRate)!!.fps, 0.2)
        assertNull(FpsEstimator.estimate(listOf(0L, 33_333L, 66_666L, 99_999L)))
    }
}
