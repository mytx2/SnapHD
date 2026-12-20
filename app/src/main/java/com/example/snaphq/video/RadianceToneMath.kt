package com.example.snaphq.video

import kotlin.math.sqrt

internal object RadianceToneMath {
    val KNOTS_X = floatArrayOf(0f, 0.025f, 0.05f, 0.10f, 0.15f, 0.22f, 0.35f, 0.50f, 0.65f, 0.80f, 0.90f, 0.97f, 1f)
    val KNOTS_Y = floatArrayOf(0f, 0.025f, 0.054f, 0.119f, 0.186f, 0.277f, 0.419f, 0.559f, 0.691f, 0.819f, 0.906f, 0.97f, 1f)
    val TANGENTS: FloatArray = run {
        val n = KNOTS_X.size
        val h = DoubleArray(n - 1) { (KNOTS_X[it + 1] - KNOTS_X[it]).toDouble() }
        val d = DoubleArray(n - 1) { (KNOTS_Y[it + 1] - KNOTS_Y[it]).toDouble() / h[it] }
        val m = DoubleArray(n)
        m[0] = d[0]
        m[n - 1] = d[n - 2]
        for (i in 1 until n - 1) {
            if (d[i - 1] <= 0.0 || d[i] <= 0.0) m[i] = 0.0
            else {
                val w1 = 2.0 * h[i] + h[i - 1]
                val w2 = h[i] + 2.0 * h[i - 1]
                m[i] = (w1 + w2) / (w1 / d[i - 1] + w2 / d[i])
            }
        }
        for (i in d.indices) {
            if (d[i] == 0.0) {
                m[i] = 0.0
                m[i + 1] = 0.0
            } else {
                val a = m[i] / d[i]
                val b = m[i + 1] / d[i]
                val q = a * a + b * b
                if (q > 9.0) {
                    val tau = 3.0 / sqrt(q)
                    m[i] = tau * a * d[i]
                    m[i + 1] = tau * b * d[i]
                }
            }
        }
        FloatArray(n) { m[it].toFloat() }
    }

    fun srgbOetf(y: Double): Double {
        val v = y.coerceIn(0.0, 1.0)
        return if (v <= 0.0031308) 12.92 * v else 1.055 * Math.pow(v, 1.0 / 2.4) - 0.055
    }

    fun srgbEotf(p: Double): Double {
        val v = p.coerceIn(0.0, 1.0)
        return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }

    fun evalToneSpline(p: Float): Float {
        val x = p.coerceIn(0f, 1f)
        var i = 0
        while (i < 11 && x > KNOTS_X[i + 1]) i++
        val h = KNOTS_X[i + 1] - KNOTS_X[i]
        val t = (x - KNOTS_X[i]) / h
        val t2 = t * t
        val t3 = t2 * t
        return ((2f * t3 - 3f * t2 + 1f) * KNOTS_Y[i] +
            (t3 - 2f * t2 + t) * h * TANGENTS[i] +
            (-2f * t3 + 3f * t2) * KNOTS_Y[i + 1] +
            (t3 - t2) * h * TANGENTS[i + 1]).coerceIn(0f, 1f)
    }

    fun evalScaledTone(p: Float, toneStrength: Float): Float {
        val a = toneStrength.coerceIn(0.4f, 1.2f)
        return (p + a * (evalToneSpline(p) - p)).coerceIn(0f, 1f)
    }

    fun lumaRatioForY(y: Float, toneStrength: Float): Float {
        if (y <= 1e-6f || y >= 1f) return 1f
        val p = srgbOetf(y.toDouble())
        val pNew = evalScaledTone(p.toFloat(), toneStrength)
        val yNew = srgbEotf(pNew.toDouble())
        return (yNew / y.toDouble()).toFloat()
    }
}