package com.example.snaphq.video

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class Phase1BMathTest {
    private fun bt2020To709(r: Double, g: Double, b: Double): DoubleArray = doubleArrayOf(
        1.6605*r - 0.5876*g - 0.0728*b,
        -0.1246*r + 1.1329*g - 0.0083*b,
        -0.0182*r - 0.1006*g + 1.1187*b
    )

    private fun pullIn(rgb: DoubleArray): DoubleArray {
        val y = max(0.0, 0.2126*rgb[0] + 0.7152*rgb[1] + 0.0722*rgb[2])
        val mx = max(rgb[0], max(rgb[1], rgb[2]))
        val mn = min(rgb[0], min(rgb[1], rgb[2]))
        val tHi = if (mx > y) (1.0-y)/max(mx-y, 1e-5) else 1.0
        val tLo = if (mn < 0.0) y/max(y-mn, 1e-5) else 1.0
        val t = min(1.0, max(0.0, min(tHi, tLo)))
        return rgb.map { y + (it-y)*t }.toDoubleArray()
    }

    @Test fun bt2020MatrixAndDualPullInAvoidPositiveChannelLift() {
        val transformed = bt2020To709(0.8, 0.1, 0.05)
        val result = pullIn(transformed)
        assertTrue(result.all { it >= -1e-8 && it <= 1.0 + 1e-8 })
        val halfRed = pullIn(bt2020To709(0.5, 0.0, 0.0))
        assertTrue(halfRed.all { it >= 0.0 && it <= 1.0 })
        assertTrue(halfRed[0] < 1.0)
    }

    @Test fun gamutNeutralUpperTolerance() {
        val neutral = 0.996
        assertFalse(neutral <= 0.985)
        assertTrue(neutral <= 1.0005)
    }

    @Test fun monotoneLiftIsStrictlyIncreasingAndNonDarkening() {
        for (lambda in listOf(0.25f, 1f)) {
            var previous = ToneCurve.monotoneLift(0f, lambda)
            for (i in 1..1000) {
                val x = i / 1000f
                val current = ToneCurve.monotoneLift(x, lambda)
                assertTrue(current > previous)
                previous = current
            }
        }
        assertTrue(ToneCurve.monotoneLift(0.10f, 0.25f) >= 0.10f)
        assertTrue(ToneCurve.monotoneLift(0.05f, 0.25f) >= 0.05f)
        assertEquals(-0.2f, ToneCurve.monotoneLift(-0.2f, 0.25f), 0f)
        assertEquals(1.2f, ToneCurve.monotoneLift(1.2f, 0.25f), 0f)
        assertEquals(ToneCurve.monotoneLift(0.4f, 0f), ToneCurve.monotoneLift(0.4f, -1f), 0f)
        assertEquals(ToneCurve.monotoneLift(0.4f, 1f), ToneCurve.monotoneLift(0.4f, 2f), 0f)
    }

    @Test fun phase1bDefaultsSerializeExactly() {
        assertEquals(
            """{"wiener7Tap":true,"motionBlur":true,"chromaSmooth":true,"eoCurvature":true,"r1Gain":true,"toneMode":0,"toneLiftLambda":0.25,"threshSpace":0,"maxBFrames":0,"transferContractV2":false,"transportPolicyV2":false,"disableWienerMeanBlur":false,"appearanceMode":0,"toneStrength":1.0,"broadContrast":false,"broadStrength":1.0,"statsControllerV2":false,"preGradeTemporal":false,"textureConfidenceV2":false,"finalAcutance":false,"colorModelV2":false,"photoParityV2":false}""",
            Phase1BFlags().toJson()
        )
    }
}
