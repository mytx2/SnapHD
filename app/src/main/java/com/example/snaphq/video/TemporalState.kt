package com.example.snaphq.video

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.abs

internal class TemporalState {
    companion object {
        const val MAX_GAP_US = 250_000L
        val TAU_SEC: Double = -(1.0 / 30.0) / ln(0.86)
    }

    data class Step(val alpha: Float, val valid: Boolean, val dtSec: Float = 0f)

    private var previousPtsUs: Long? = null
    private var previousFormatKey: Any? = null

    fun reset() {
        previousPtsUs = null
        previousFormatKey = null
    }

    fun step(presentationTimeUs: Long, formatKey: Any? = null): Step {
        val previous = previousPtsUs
        val formatChanged = previous != null && previousFormatKey != formatKey
        previousPtsUs = presentationTimeUs
        previousFormatKey = formatKey
        if (previous == null || formatChanged) return Step(0.14f, false, 0f)
        val dtUs = presentationTimeUs - previous
        if (dtUs <= 0L || dtUs > MAX_GAP_US) return Step(0.14f, false, 0f)
        val dtSec = dtUs / 1_000_000.0
        val alpha = (1.0 - exp(-dtSec / TAU_SEC)).toFloat().coerceIn(0f, 1f)
        return Step(alpha, true, dtSec.toFloat())
    }
}

internal object FpsEstimator {
    const val MAX_N = 120
    const val MAX_SPAN_US = 2_000_000L
    data class Estimate(val stepUs: Double, val fps: Double, val gridClean: Boolean)

    fun estimate(presentationTimesUs: List<Long>): Estimate? {
        if (presentationTimesUs.size < 5) return null
        val sorted = presentationTimesUs.sorted()
        val newest = sorted.last()
        val bounded = sorted.filter { newest - it <= MAX_SPAN_US }.takeLast(MAX_N)
        if (bounded.size < 5) return null
        val deltas = ArrayList<Long>(bounded.size - 1)
        for (i in 1 until bounded.size) {
            val d = bounded[i] - bounded[i - 1]
            if (d > 0L) deltas.add(d)
        }
        if (deltas.size < 4) return null
        deltas.sort()
        val rawStep = if (deltas.size % 2 == 0) {
            (deltas[deltas.size / 2 - 1].toDouble() + deltas[deltas.size / 2].toDouble()) * 0.5
        } else deltas[deltas.size / 2].toDouble()
        if (rawStep <= 0.0) return null
        val rawFps = 1_000_000.0 / rawStep
        val clean = deltas.count { abs(it.toDouble() - rawStep) <= rawStep * 0.03 }
        val gridClean = clean.toDouble() / deltas.size >= 0.85
        val standard = doubleArrayOf(24.0, 25.0, 30.0, 50.0, 60.0)
        val snapped = standard.firstOrNull { abs(rawFps - it) / it <= 0.03 }
        val fps = snapped ?: rawFps
        val step = if (snapped != null) 1_000_000.0 / snapped else rawStep
        return Estimate(step, fps, gridClean)
    }
}
