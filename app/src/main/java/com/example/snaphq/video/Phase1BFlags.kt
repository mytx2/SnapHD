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
    val maxBFrames: Int = 0,
    val transferContractV2: Boolean = false,
    val transportPolicyV2: Boolean = false,
    val disableWienerMeanBlur: Boolean = false,
    val appearanceMode: Int = 0,
    val toneStrength: Float = 1.0f,
    val broadContrast: Boolean = false,
    val broadStrength: Float = 1.0f,
    val statsControllerV2: Boolean = false,
    val preGradeTemporal: Boolean = false,
    val textureConfidenceV2: Boolean = false,
    val finalAcutance: Boolean = false,
    val colorModelV2: Boolean = false,
    val photoParityV2: Boolean = false
) {
    companion object {
        val LEGACY = Phase1BFlags()
        val DIAG_TONE1 = Phase1BFlags(toneMode = 1, toneLiftLambda = 0.25f)
        val PILOT_V1 = Phase1BFlags(toneMode = 1, toneLiftLambda = 0.25f, transferContractV2 = true, transportPolicyV2 = true, disableWienerMeanBlur = true)
        val PILOT_TONE2 = PILOT_V1.copy(appearanceMode = 1, toneMode = 2, toneStrength = 1.0f)
        val PILOT_V2 = PILOT_TONE2.copy(broadContrast = true, broadStrength = 1.0f)
        val PILOT_V3 = PILOT_V2.copy(
            statsControllerV2 = true,
            preGradeTemporal = true,
            textureConfidenceV2 = true,
            finalAcutance = true
        )
        val PILOT_V4 = PILOT_V3.copy(colorModelV2 = true, photoParityV2 = true)
    }

    fun toJson(): String {
        val lambda = toneLiftLambda.coerceIn(0f, 1f)
        return """{"wiener7Tap":$wiener7Tap,"motionBlur":$motionBlur,"chromaSmooth":$chromaSmooth,"eoCurvature":$eoCurvature,"r1Gain":$r1Gain,"toneMode":$toneMode,"toneLiftLambda":$lambda,"threshSpace":$threshSpace,"maxBFrames":$maxBFrames,"transferContractV2":$transferContractV2,"transportPolicyV2":$transportPolicyV2,"disableWienerMeanBlur":$disableWienerMeanBlur,"appearanceMode":$appearanceMode,"toneStrength":$toneStrength,"broadContrast":$broadContrast,"broadStrength":$broadStrength,"statsControllerV2":$statsControllerV2,"preGradeTemporal":$preGradeTemporal,"textureConfidenceV2":$textureConfidenceV2,"finalAcutance":$finalAcutance,"colorModelV2":$colorModelV2,"photoParityV2":$photoParityV2}"""
    }
}

internal object ToneCurve {
    fun monotoneLift(x: Float, lambda: Float): Float {
        if (x < 0f || x > 1f) return x
        val lam = lambda.coerceIn(0f, 1f)
        return x + lam * x * (1f - x) * (1f - x)
    }
}
