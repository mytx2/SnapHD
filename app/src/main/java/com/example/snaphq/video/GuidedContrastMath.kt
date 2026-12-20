package com.example.snaphq.video

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

const val W_SMALL = 0.12f
const val W_MED = 0.30f
const val W_BROAD = 0.24f

data class QuarterRadii(val r1: Int, val r2: Int, val r3: Int)

fun quarterRadii(width: Int, height: Int): QuarterRadii {
    require(width > 0 && height > 0) { "dimensions must be positive" }
    val s = min(width, height) / 720.0
    fun radius(r: Double) = max(1, (r / 4.0).roundToInt())
    return QuarterRadii(radius(8.0 * s), radius(24.0 * s), radius(64.0 * s))
}

data class BandCaps(val posCap: Float, val negCap: Float)

val CAPS_MIDTONE = BandCaps(0.040f, 0.028f)
val CAPS_SKIN = BandCaps(0.022f, 0.012f)
val CAPS_HIGHLIGHT = BandCaps(0.008f, 0.012f)
val CAPS_SHADOW = BandCaps(0.012f, 0.006f)

fun guidedCoeffs(meanP: Float, meanPP: Float, eps: Float): Pair<Float, Float> {
    val variance = max(meanPP - meanP * meanP, 0f)
    val a = variance / (variance + max(eps, 1e-6f))
    val b = meanP * (1f - a)
    return a to b
}

fun combineEffective(
    a1: Float, b1: Float,
    a2: Float, b2: Float,
    a3: Float, b3: Float
): Pair<Float, Float> {
    val aEff = 0.12f + 0.18f * a1 - 0.06f * a2 - 0.24f * a3
    val bEff = 0.18f * b1 - 0.06f * b2 - 0.24f * b3
    return aEff to bEff
}

private fun tanhSafe(x: Float): Float {
    val e = exp(-2.0 * min(abs(x.toDouble()), 10.0))
    return (sign(x.toDouble()) * (1.0 - e) / (1.0 + e)).toFloat()
}

fun smoothCap(delta: Float, caps: BandCaps): Float {
    val pos = caps.posCap.coerceAtLeast(1e-6f)
    val neg = caps.negCap.coerceAtLeast(1e-6f)
    return if (delta >= 0f) pos * tanhSafe(delta / pos) else neg * tanhSafe(delta / neg)
}

fun applyBroadBand(
    p: Float,
    aEff: Float,
    bEff: Float,
    mask: Float,
    strength: Float,
    caps: BandCaps
): Float = smoothCap((aEff * p + bEff) * mask * strength, caps)
