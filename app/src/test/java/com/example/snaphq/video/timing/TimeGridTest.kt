package com.example.snaphq.video.timing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeGridTest {
    @Test fun standardRatesHaveOnlyFloorOrCeilIntervals() {
        val rates = listOf(
            24 to 1, 25 to 1, 30_000 to 1_001, 30 to 1,
            48 to 1, 50 to 1, 60_000 to 1_001, 60 to 1, 120 to 1
        )
        for ((p, q) in rates) {
            val grid = TimeGrid(p, q)
            val floor = (q.toLong() * 1_000_000L) / p
            val ceil = (q.toLong() * 1_000_000L + p - 1L) / p
            var previous = grid.ptsUs(0)
            for (k in 1L..100_000L) {
                val current = grid.ptsUs(k)
                val delta = current - previous
                assertTrue("$p/$q interval $delta not in [$floor,$ceil]", delta == floor || delta == ceil)
                previous = current
            }
        }
    }

    @Test fun doesNotAccumulateRoundingDrift() {
        val grid = TimeGrid(30_000, 1_001)
        val k = 10_000_000L
        val expected = (k * 1_001_000_000L + 15_000L) / 30_000L
        assertEquals(expected, grid.ptsUs(k))
    }

    @Test fun strictRoundedEndpointCounting() {
        val grid = TimeGrid(30_000, 1_001)
        assertEquals(0L, grid.frameCountBefore(0L))
        assertEquals(1L, grid.frameCountBefore(33_366L))
        assertEquals(1L, grid.frameCountBefore(33_367L))
        assertEquals(2L, grid.frameCountBefore(33_368L))
        assertEquals(30L, TimeGrid(30).frameCountBefore(1_000_000L))
        assertEquals(31L, TimeGrid(30).frameCountBefore(1_000_001L))
    }

    @Test fun eglNanosecondsUseLongAndRemainExact() {
        val grid = TimeGrid(30)
        assertEquals(33_333_000L, grid.eglTimestampNs(grid.ptsUs(1)))
        assertEquals(2_200_000_000_000L, grid.eglTimestampNs(2_200_000_000L))
    }

    @Test(expected = ArithmeticException::class)
    fun eglTimestampRejectsLongOverflow() {
        TimeGrid(30).eglTimestampNs(Long.MAX_VALUE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegativeFrameIndex() {
        TimeGrid(30).ptsUs(-1L)
    }
}
