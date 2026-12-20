package com.example.snaphq.video

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin reference math for the opt-in perceptual color model.
 *
 * The nested OkLab type intentionally avoids colliding with the existing
 * Double-precision OkLab profile-analysis type in VideoProfileMath.kt.
 */
internal object ColorModelMath {
    data class OkLab(val l: Float, val a: Float, val b: Float)

    const val FALLBACK_SIGMA_N = 0.004f

    fun linearToOkLab(r: Float, g: Float, b: Float): OkLab {
        val l = Math.cbrt(
            0.4122214708 * r.toDouble() +
                0.5363325363 * g.toDouble() +
                0.0514459929 * b.toDouble()
        )
        val m = Math.cbrt(
            0.2119034982 * r.toDouble() +
                0.6806995451 * g.toDouble() +
                0.1073969566 * b.toDouble()
        )
        val s = Math.cbrt(
            0.0883024619 * r.toDouble() +
                0.2817188376 * g.toDouble() +
                0.6299787005 * b.toDouble()
        )
        return OkLab(
            l = (0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s).toFloat(),
            a = (1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s).toFloat(),
            b = (0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s).toFloat()
        )
    }

    fun okLabToLinear(l: Float, a: Float, b: Float): Triple<Float, Float, Float> {
        val ll = l.toDouble() + 0.3963377774 * a + 0.2158037573 * b
        val mm = l.toDouble() - 0.1055613458 * a - 0.0638541728 * b
        val ss = l.toDouble() - 0.0894841775 * a - 1.2914855480 * b
        val l3 = ll * ll * ll
        val m3 = mm * mm * mm
        val s3 = ss * ss * ss
        return Triple(
            (4.0767416621 * l3 - 3.3077115913 * m3 + 0.2309699292 * s3).toFloat(),
            (-1.2684380046 * l3 + 2.6097574011 * m3 - 0.3413193965 * s3).toFloat(),
            (-0.0041960863 * l3 - 0.7034186147 * m3 + 1.7076147010 * s3).toFloat()
        )
    }

    private fun smoothstep(edge0: Float, edge1: Float, value: Float): Float {
        val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Returns the remaining fraction of the requested saturation boost. */
    fun skinProtectionFactor(skinWeight: Float): Float =
        ParityTargets.skinSatBoostMax +
            (1f - ParityTargets.skinSatBoostMax) *
            (1f - smoothstep(0f, 1f, skinWeight.coerceIn(0f, 1f)))

    private fun inGamut(rgb: Triple<Float, Float, Float>): Boolean =
        rgb.first.isFinite() && rgb.second.isFinite() && rgb.third.isFinite() &&
            rgb.first >= 0f && rgb.first <= 1f &&
            rgb.second >= 0f && rgb.second <= 1f &&
            rgb.third >= 0f && rgb.third <= 1f

    /**
     * Finds the greatest OKLab chroma multiplier that remains in linear-sRGB gamut.
     * Scaling a and b by the same scalar preserves atan2(b, a), unlike RGB clipping.
     * Out-of-gamut source colors and requests for contraction return 1 (no expansion).
     */
    fun gamutSafeChromaScale(l: Float, a: Float, b: Float, desiredGain: Float): Float {
        if (!desiredGain.isFinite() || desiredGain <= 1f) return 1f
        if (!inGamut(okLabToLinear(l, a, b))) return 1f
        if (inGamut(okLabToLinear(l, a * desiredGain, b * desiredGain))) return desiredGain

        var lo = 1f
        var hi = desiredGain
        repeat(32) {
            val mid = (lo + hi) * 0.5f
            if (inGamut(okLabToLinear(l, a * mid, b * mid))) lo = mid else hi = mid
        }
        return lo.coerceIn(1f, desiredGain)
    }

    /** Suppresses chroma changes in deep shadows and near-specular highlights. */
    fun highlightShadowChromaGuard(pLuma: Float): Float =
        smoothstep(0.03f, 0.14f, pLuma) * (1f - smoothstep(0.84f, 0.97f, pLuma))

    fun resolveSigmaN(
        profileSigmaN: Double?,
        isValid: Boolean,
        minSigma: Float = 0.001f,
        maxSigma: Float = 0.05f
    ): Float {
        val value = profileSigmaN ?: return FALLBACK_SIGMA_N
        if (!isValid || !value.isFinite() || value <= 0.0 ||
            !minSigma.isFinite() || !maxSigma.isFinite()
        ) return FALLBACK_SIGMA_N
        val sigma = value.toFloat()
        if (!sigma.isFinite()) return FALLBACK_SIGMA_N
        val low = min(minSigma, maxSigma).coerceAtLeast(0f)
        val high = max(minSigma, maxSigma).coerceAtLeast(low)
        return sigma.coerceIn(low, high)
    }
}

internal object ParityTargets {
    const val toneMode = 2
    val broadWeights: Triple<Float, Float, Float> = Triple(W_SMALL, W_MED, W_BROAD)
    const val acutanceMidCap = 0.012f
    const val acutanceMaxCap = 0.020f
    const val skinSatBoostMax = 0.05f
}
