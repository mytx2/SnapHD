package com.example.snaphq.video

public data class Phase1BFlags(
    val wiener7Tap: Boolean = true,
    val motionBlur: Boolean = true,
    val chromaSmooth: Boolean = true,
    val eoCurvature: Boolean = true,
    val r1Gain: Boolean = true,
    val toneMode: Int = 0,
    val toneLiftLambda: Float = 0.25f,
    val threshSpace: Int = 0,
    val maxBFrames: Int = 0
) {
    fun toJson(): String {
        val lambda = toneLiftLambda.coerceIn(0f, 1f)
        return """{"wiener7Tap":$wiener7Tap,"motionBlur":$motionBlur,"chromaSmooth":$chromaSmooth,"eoCurvature":$eoCurvature,"r1Gain":$r1Gain,"toneMode":$toneMode,"toneLiftLambda":$lambda,"threshSpace":$threshSpace,"maxBFrames":$maxBFrames}"""
    }
}

internal object ToneCurve {
    fun monotoneLift(x: Float, lambda: Float): Float {
        if (x < 0f || x > 1f) return x
        val lam = lambda.coerceIn(0f, 1f)
        return x + lam * x * (1f - x) * (1f - x)
    }
}
