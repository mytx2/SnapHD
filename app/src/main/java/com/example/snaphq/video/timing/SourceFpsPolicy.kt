package com.example.snaphq.video.timing

import kotlin.math.roundToInt

/**
 * Chooses a nominal integer CFR output rate without intentionally reducing
 * the source's measured cadence. Fractional broadcast rates are rounded to
 * their conventional integer nominal rate (29.97 -> 30, 59.94 -> 60).
 */
object SourceFpsPolicy {
    fun outputFps(measuredFps: Double?, declaredFps: Int?): Int {
        val measured = measuredFps?.takeIf { it.isFinite() && it > 0.0 }
        val declared = declaredFps?.takeIf { it > 0 }?.toDouble()
        val source = measured ?: declared ?: 30.0
        return source.roundToInt().coerceIn(1, 60)
    }
}
