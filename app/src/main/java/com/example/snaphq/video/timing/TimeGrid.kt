package com.example.snaphq.video.timing

import java.math.BigInteger

/**
 * Exact, non-accumulating CFR time grid.
 *
 * Frame k is placed at roundHalfUp(k * fpsDenominator * 1_000_000 / fpsNumerator)
 * microseconds relative to the chosen output origin. This class deliberately knows
 * nothing about source-frame selection, Android clocks, EGL, or muxer behavior.
 */
class TimeGrid(
    val fpsNumerator: Int,
    val fpsDenominator: Int = 1
) {
    init {
        require(fpsNumerator > 0) { "fpsNumerator must be positive" }
        require(fpsDenominator > 0) { "fpsDenominator must be positive" }
    }

    private val numerator = BigInteger.valueOf(fpsDenominator.toLong())
        .multiply(MICROS_PER_SECOND)
    private val denominator = BigInteger.valueOf(fpsNumerator.toLong())

    /** Canonical frame PTS in microseconds, relative to grid origin. */
    fun ptsUs(frameIndex: Long): Long {
        require(frameIndex >= 0L) { "frameIndex must be non-negative" }
        val scaled = BigInteger.valueOf(frameIndex).multiply(numerator)
        val parts = scaled.divideAndRemainder(denominator)
        val rounded = if (parts[1].shiftLeft(1) >= denominator) {
            parts[0].add(BigInteger.ONE)
        } else {
            parts[0]
        }
        return rounded.longValueExact()
    }

    /**
     * Number of grid points D(k) satisfying 0 <= D(k) < durationUs.
     *
     * This counts the rounded integer-microsecond grid itself. It intentionally
     * does not substitute ceil(duration * fps), which can disagree at rounded
     * boundaries (for example 30000/1001 fps and duration 33367us).
     */
    fun frameCountBefore(durationUs: Long): Long {
        if (durationUs <= 0L) return 0L

        // Find the first k for which ptsUs(k) >= durationUs.
        var low = 0L
        var high = estimateUpperBound(durationUs)
        while (low < high) {
            val mid = low + (high - low) / 2L
            if (ptsUs(mid) < durationUs) {
                low = mid + 1L
            } else {
                high = mid
            }
        }
        return low
    }

    /** Convert a relative microsecond PTS to EGL nanoseconds without Int overflow. */
    fun eglTimestampNs(relativePtsUs: Long): Long {
        require(relativePtsUs >= 0L) { "relativePtsUs must be non-negative" }
        return Math.multiplyExact(relativePtsUs, NANOS_PER_MICRO)
    }

    private fun estimateUpperBound(durationUs: Long): Long {
        val scaled = BigInteger.valueOf(durationUs).multiply(denominator)
        val estimate = scaled.add(numerator).subtract(BigInteger.ONE).divide(numerator)
        return estimate.add(BigInteger.valueOf(2L)).longValueExact()
    }

    companion object {
        private val MICROS_PER_SECOND = BigInteger.valueOf(1_000_000L)
        private const val NANOS_PER_MICRO = 1_000L
    }
}
