package com.example.snaphq.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class VideoProfileMathTest {

    private fun solidFrame(w: Int, h: Int, rByte: Int, gByte: Int, bByte: Int): ByteArray {
        val buf = ByteArray(w * h * 4)
        var i = 0
        while (i < buf.size) {
            buf[i] = rByte.coerceIn(0, 255).toByte()
            buf[i + 1] = gByte.coerceIn(0, 255).toByte()
            buf[i + 2] = bByte.coerceIn(0, 255).toByte()
            buf[i + 3] = 255.toByte()
            i += 4
        }
        return buf
    }

    private fun solidOkLabFrame(w: Int, h: Int, lab: OkLab): ByteArray {
        val (rl, gl, bl) = VideoProfileAnalyzer.okLabToLinear(lab)
        val r = (VideoProfileAnalyzer.linToGam(rl).coerceIn(0.0, 1.0) * 255.0).roundToInt()
        val g = (VideoProfileAnalyzer.linToGam(gl).coerceIn(0.0, 1.0) * 255.0).roundToInt()
        val b = (VideoProfileAnalyzer.linToGam(bl).coerceIn(0.0, 1.0) * 255.0).roundToInt()
        return solidFrame(w, h, r, g, b)
    }

    private fun noisyGrayFrame(w: Int, h: Int, base: Int, amp: Int, seed: Long): ByteArray {
        val buf = ByteArray(w * h * 4)
        var state = seed
        val span = amp * 2 + 1
        var i = 0
        while (i < buf.size) {
            state = state * 6364136223846793005L + 1442695040888963407L
            val delta = (((state ushr 33) % span.toLong()).toInt()) - amp
            val v = (base + delta).coerceIn(0, 255).toByte()
            buf[i] = v
            buf[i + 1] = v
            buf[i + 2] = v
            buf[i + 3] = 255.toByte()
            i += 4
        }
        return buf
    }

    @Test
    fun warmTungstenGrayCardRecoversPositiveCastAndDelta() {
        val rad = 75.0 * PI / 180.0
        val targetT = 0.032
        val lab = OkLab(0.55, targetT * cos(rad), targetT * sin(rad))
        val frame = solidOkLabFrame(64, 64, lab)

        val profile = VideoProfileAnalyzer.analyze(
            frames = List(12) { frame },
            profW = 64,
            profH = 64,
            pBitsP75 = 120_000.0,
            outWidth = 1920,
            outHeight = 1080,
            hdrType = 0
        )

        assertEquals(targetT, profile.castT, 0.005)
        assertTrue("Expected positive delta, got ${profile.castDelta}", profile.castDelta > 0.0)
        assertTrue("Expected high confidence, got ${profile.castConf}", profile.castConf > 0.70)
    }

    @Test
    fun saturatedWoodCoffeeFrameHasLowMassAndZeroDelta() {
        val frame = solidFrame(64, 64, 160, 85, 25)
        val profile = VideoProfileAnalyzer.analyze(
            frames = List(12) { frame },
            profW = 64,
            profH = 64,
            pBitsP75 = 180_000.0,
            outWidth = 1920,
            outHeight = 1080,
            hdrType = 0
        )

        assertTrue("Expected low cMass, got ${profile.cMass}", profile.cMass < 0.05)
        assertEquals(0.0, profile.castDelta, 0.0)
    }

    @Test
    fun neutralAndCoolGrayFramesYieldZeroDelta() {
        val neutral = solidFrame(64, 64, 128, 128, 128)
        val cool = solidFrame(64, 64, 118, 128, 140)

        val pNeutral = VideoProfileAnalyzer.analyze(List(12) { neutral }, 64, 64, 200_000.0, 1920, 1080, 0)
        val pCool = VideoProfileAnalyzer.analyze(List(12) { cool }, 64, 64, 200_000.0, 1920, 1080, 0)

        assertEquals(0.0, pNeutral.castDelta, 0.0)
        assertEquals(0.0, pCool.castDelta, 0.0)
    }

    @Test
    fun noisyFlatFrameRaisesSigmaNAndNoiseF() {
        val clean = solidFrame(64, 64, 128, 128, 128)
        val noisy = noisyGrayFrame(64, 64, 128, 10, seed = 42L)

        val pClean = VideoProfileAnalyzer.analyze(List(12) { clean }, 64, 64, 200_000.0, 1920, 1080, 0)
        val pNoisy = VideoProfileAnalyzer.analyze(List(12) { noisy }, 64, 64, 200_000.0, 1920, 1080, 0)
        val gClean = VideoProfileAnalyzer.resolvePlannedGrade(pClean)
        val gNoisy = VideoProfileAnalyzer.resolvePlannedGrade(pNoisy)

        assertTrue("Expected noisy sigmaN > clean sigmaN (${pNoisy.sigmaN} vs${pClean.sigmaN})", pNoisy.sigmaN > pClean.sigmaN)
        assertTrue("Expected noisy noiseF > clean noiseF (${gNoisy.noiseF} vs${gClean.noiseF})", gNoisy.noiseF > gClean.noiseF)
    }

    @Test
    fun analysisAndPlanAreDeterministic() {
        val frames = listOf(
            noisyGrayFrame(64, 64, 110, 4, seed = 1L),
            solidOkLabFrame(64, 64, OkLab(0.55, 0.008, 0.030))
        )

        val p1 = VideoProfileAnalyzer.analyze(frames, 64, 64, 150_000.0, 1920, 1080, 0, targetFrames = 12)
        val p2 = VideoProfileAnalyzer.analyze(frames, 64, 64, 150_000.0, 1920, 1080, 0, targetFrames = 12)
        val g1 = VideoProfileAnalyzer.resolvePlannedGrade(p1)
        val g2 = VideoProfileAnalyzer.resolvePlannedGrade(p2)
        val l1 = VideoProfileAnalyzer.formatLogLine(p1, g1, 2, 12, 120L, 64, 64, 0)
        val l2 = VideoProfileAnalyzer.formatLogLine(p2, g2, 2, 12, 120L, 64, 64, 0)

        assertEquals(p1, p2)
        assertEquals(g1, g2)
        assertEquals(l1, l2)
    }
}