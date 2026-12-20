package com.example.snaphq.video

import kotlin.math.max
import kotlin.math.min

const val TAU_CHROMA_SEC = 0.11f
const val TAU_LUMA_NOISY_SEC = 0.065f
const val TAU_TEXTURE_SEC = 0.035f
const val TAU_UNCERTAIN_SEC = 0.010f

const val ACUTANCE_MID_CAP = 0.012f
const val ACUTANCE_MAX_CAP = 0.020f
const val ACUTANCE_SKIN_GAIN_MIN = 0.03f
const val ACUTANCE_SKIN_GAIN_MAX = 0.07f

fun temporalAlpha(dtSec: Float, tauSec: Float): Float {
    if (dtSec <= 0f || tauSec <= 0f) return 1f
    return (1.0 - kotlin.math.exp(-dtSec.toDouble() / tauSec.toDouble()))
        .toFloat().coerceIn(0f, 1f)
}

fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    if (edge0 == edge1) return if (x >= edge1) 1f else 0f
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

fun textureConfidence(sigmaS: Float, sigmaN: Float, eps: Float = 1e-4f): Float {
    val snr = max(sigmaS, 0f) / (max(sigmaN, 0f) + max(eps, 1e-6f))
    return smoothstep(0.8f, 3.0f, snr)
}

fun acutanceDelta(
    rawDelta: Float,
    texConf: Float,
    skinWeight: Float,
    highContrastMask: Float = 1f,
    baseGain: Float = 1f
): Float {
    if (texConf <= 0f || baseGain <= 0f) return 0f
    val skin = skinWeight.coerceIn(0f, 1f)
    val skinGain = ACUTANCE_SKIN_GAIN_MAX +
        (ACUTANCE_SKIN_GAIN_MIN - ACUTANCE_SKIN_GAIN_MAX) * skin
    val gain = baseGain.coerceAtLeast(0f)
    val cap = min(ACUTANCE_MAX_CAP, ACUTANCE_MID_CAP * gain)
    if (cap <= 0f) return 0f
    val delta = rawDelta * texConf.coerceIn(0f, 1f) *
        highContrastMask.coerceIn(0f, 1f) * gain
    val capped = smoothCap(delta, BandCaps(cap, cap))
    return (capped * (skinGain / ACUTANCE_SKIN_GAIN_MAX))
        .coerceIn(-ACUTANCE_MAX_CAP, ACUTANCE_MAX_CAP)
}

/**
 * Confirms a cut only after a candidate score persists for the configured
 * number of consecutive thumbnail frames. Call reset() at explicit seek or
 * scene boundaries; decoder IDR/key frames are deliberately not involved.
 */
class ShotCutTracker(val requiredPersistFrames: Int = 2) {
    init {
        require(requiredPersistFrames > 0) { "requiredPersistFrames must be positive" }
    }

    private var candidateFrames = 0
    private var alreadyConfirmed = false

    fun update(cutScore: Float, threshold: Float): Boolean {
        if (cutScore < threshold) {
            candidateFrames = 0
            alreadyConfirmed = false
            return false
        }
        candidateFrames = (candidateFrames + 1).coerceAtMost(requiredPersistFrames)
        if (candidateFrames >= requiredPersistFrames && !alreadyConfirmed) {
            alreadyConfirmed = true
            return true
        }
        return false
    }

    fun reset() {
        candidateFrames = 0
        alreadyConfirmed = false
    }
}
