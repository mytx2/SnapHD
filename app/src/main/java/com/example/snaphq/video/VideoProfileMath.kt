package com.example.snaphq.video

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class OkLab(val l: Double, val a: Double, val b: Double)

data class VideoSceneProfile(
    val okFrames: Int,
    val targetFrames: Int,
    val l5: Double,
    val l10: Double,
    val l50: Double,
    val l90: Double,
    val l98: Double,
    val l50p75: Double,
    val dr: Double,
    val p50Code: Double,
    val p90Code: Double,
    val clipHi: Double,
    val clipLo: Double,
    val sigmaN: Double,
    val qBpp: Double,
    val starve: Double,
    val c50: Double,
    val c90: Double,
    val neutralFrac: Double,
    val tintedFrac: Double,
    val warmFrac: Double,
    val castT: Double,
    val castPerp: Double,
    val castGw: Double,
    val cMass: Double,
    val cTight: Double,
    val cCons: Double,
    val cVeto: Double,
    val castConf: Double,
    val castDelta: Double,
    val sharpFrac: Double,
    val bokehFrac: Double
) {
    companion object {
        fun empty(targetFrames: Int, pBitsP75: Double, outWidth: Int, outHeight: Int): VideoSceneProfile {
            val qBpp = if (outWidth > 0 && outHeight > 0) pBitsP75 / (outWidth.toDouble() * outHeight.toDouble()) else 0.0
            val starve = 1.0 - VideoProfileAnalyzer.smoothstep(0.04, 0.12, qBpp)
            return VideoSceneProfile(
                okFrames = 0, targetFrames = targetFrames,
                l5 = 0.0, l10 = 0.0, l50 = 0.0, l90 = 0.0, l98 = 0.0, l50p75 = 0.0, dr = 0.0,
                p50Code = 0.0, p90Code = 0.0, clipHi = 0.0, clipLo = 0.0,
                sigmaN = 0.0, qBpp = qBpp, starve = starve,
                c50 = 0.0, c90 = 0.0, neutralFrac = 0.0, tintedFrac = 0.0, warmFrac = 0.0,
                castT = 0.0, castPerp = 0.0, castGw = 0.0,
                cMass = 0.0, cTight = 0.0, cCons = 0.0, cVeto = 1.0, castConf = 0.0, castDelta = 0.0,
                sharpFrac = 0.0, bokehFrac = 0.0
            )
        }
    }
}

data class PlannedGradeParams(
    val dimF: Double,
    val noiseF: Double,
    val degrade: Double,
    val castF: Double,
    val satLoad: Double,
    val profConf: Double,
    val vib: Double,
    val micro: Double,
    val lift: Double,
    val pivot: Double,
    val sCurve: Double,
    val midGamma: Double,
    val shoulderKnee: Double,
    val castShift: Double,
    val fallback: String
)

object VideoProfileAnalyzer {
    const val BASE_VIB = 0.62
    const val BASE_MICRO = 0.48
    const val BASE_LIFT = 0.18
    const val BASE_PIVOT = 0.45
    const val BASE_SCURVE = 0.85

    private const val HIST_BINS = 256
    private const val AB_MIN = -0.25
    private const val AB_MAX = 0.25
    private const val AB_BIN = 0.004
    private const val AB_COUNT = 125 // (0.25 - (-0.25)) / 0.004
    private const val MEAN_SHIFT_RADIUS = 0.020
    private const val MEAN_SHIFT_BW = 0.012
    private const val MEAN_SHIFT_ITERS = 6

    private const val TUNGSTEN_DEG = 75.0
    private val UX = cos(TUNGSTEN_DEG * PI / 180.0)
    private val UY = sin(TUNGSTEN_DEG * PI / 180.0)
    private val PX = -UY
    private val PY = UX

    private const val CAST_TARGET_T = -0.004
    private const val CAST_MAX_SHIFT = 0.035
    private const val CAST_STRENGTH = 0.85

    fun gamToLin(v: Double): Double {
        val x = v.coerceAtLeast(0.0)
        return if (x < 0.081) x / 4.5 else ((x + 0.099) / 1.099).pow(1.0 / 0.45)
    }

    fun linToGam(x: Double): Double {
        val v = x.coerceAtLeast(0.0)
        return if (v < 0.018) 4.5 * v else 1.099 * v.pow(0.45) - 0.099
    }

    private fun cbrt1(x: Double): Double = when {
        x > 0.0 -> x.pow(1.0 / 3.0)
        x < 0.0 -> -(-x).pow(1.0 / 3.0)
        else -> 0.0
    }

    fun linearToOKLab(r: Double, g: Double, b: Double): OkLab {
        val l = cbrt1(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt1(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt1(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return OkLab(
            l = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
            a = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
            b = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
        )
    }

    fun okLabToLinear(lab: OkLab): Triple<Double, Double, Double> {
        val l = lab.l + 0.3963377774 * lab.a + 0.2158037573 * lab.b
        val m = lab.l - 0.1055613458 * lab.a - 0.0638541728 * lab.b
        val s = lab.l - 0.0894841775 * lab.a - 1.2914855480 * lab.b
        val l3 = l * l * l
        val m3 = m * m * m
        val s3 = s * s * s
        return Triple(
            4.0767416621 * l3 - 3.3077115913 * m3 + 0.2309699292 * s3,
            -1.2684380046 * l3 + 2.6097574011 * m3 - 0.3413193965 * s3,
            -0.0041960863 * l3 - 0.7034186147 * m3 + 1.7076147010 * s3
        )
    }

    fun smoothstep(edge0: Double, edge1: Double, x: Double): Double {
        if (edge1 == edge0) return if (x >= edge1) 1.0 else 0.0
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    fun analyze(
        frames: List<ByteArray>,
        profW: Int,
        profH: Int,
        pBitsP75: Double,
        outWidth: Int,
        outHeight: Int,
        hdrType: Int,
        targetFrames: Int = frames.size
    ): VideoSceneProfile {
        if (frames.isEmpty() || profW <= 0 || profH <= 0) {
            return VideoSceneProfile.empty(targetFrames, pBitsP75, outWidth, outHeight)
        }
        val expectedBytes = profW * profH * 4
        val validFrames = frames.filter { it.size >= expectedBytes }
        if (validFrames.isEmpty()) {
            return VideoSceneProfile.empty(targetFrames, pBitsP75, outWidth, outHeight)
        }

        val qBpp = if (outWidth > 0 && outHeight > 0) pBitsP75 / (outWidth.toDouble() * outHeight.toDouble()) else 0.0
        val starve = 1.0 - smoothstep(0.04, 0.12, qBpp)

        val maxSide = maxOf(profW, profH)
        val dsScale = if (maxSide > 120) 120.0 / maxSide.toDouble() else 1.0
        val dsW = maxOf(1, (profW * dsScale).roundToInt())
        val dsH = maxOf(1, (profH * dsScale).roundToInt())
        val dsPixels = dsW * dsH
        val fullPixels = profW * profH

        val lHist = LongArray(HIST_BINS)
        val yCodeHist = LongArray(HIST_BINS)
        val cHist = LongArray(HIST_BINS)
        val frameL50 = ArrayList<Double>(validFrames.size)
        val frameSigmas = ArrayList<Double>(validFrames.size)
        val frameY = DoubleArray(fullPixels)
        val yFullList = ArrayList<DoubleArray>(validFrames.size)

        val tfList = ArrayList<Double>(validFrames.size)
        val perpList = ArrayList<Double>(validFrames.size)
        val madList = ArrayList<Double>(validFrames.size)
        val massFracs = ArrayList<Double>(validFrames.size)

        val gwPixels = ArrayList<GwPixel>(validFrames.size * dsPixels)

        var totalDsCount = 0L
        var totalFullCount = 0L
        var clipHiCount = 0L
        var clipLoCount = 0L
        var neutralCount = 0L
        var tintedCount = 0L
        var warmCount = 0L

        val binW = DoubleArray(AB_COUNT * AB_COUNT)
        val binSumA = DoubleArray(AB_COUNT * AB_COUNT)
        val binSumB = DoubleArray(AB_COUNT * AB_COUNT)

        for (frame in validFrames) {
            for (i in 0 until fullPixels) {
                val p = i * 4
                val r = (frame[p].toInt() and 0xFF) / 255.0
                val g = (frame[p + 1].toInt() and 0xFF) / 255.0
                val b = (frame[p + 2].toInt() and 0xFF) / 255.0
                frameY[i] = 0.2126 * r + 0.7152 * g + 0.0722 * b
                if (maxOf(r, g, b) >= 0.98) clipHiCount++
            }
            totalFullCount += fullPixels.toLong()
            frameSigmas.add(computeImmerkaerSigma(frameY, profW, profH))
            yFullList.add(frameY.copyOf())

            val frameLHist = LongArray(HIST_BINS)
            binW.fill(0.0)
            binSumA.fill(0.0)
            binSumB.fill(0.0)
            var frameMass = 0.0
            val candA = ArrayList<Double>()
            val candB = ArrayList<Double>()
            val candW = ArrayList<Double>()

            for (dy in 0 until dsH) {
                val y0 = (dy * profH) / dsH
                val y1 = maxOf(y0 + 1, ((dy + 1) * profH) / dsH).coerceAtMost(profH)
                for (dx in 0 until dsW) {
                    val x0 = (dx * profW) / dsW
                    val x1 = maxOf(x0 + 1, ((dx + 1) * profW) / dsW).coerceAtMost(profW)

                    var sr = 0.0
                    var sg = 0.0
                    var sb = 0.0
                    var cnt = 0
                    for (yy in y0 until y1) {
                        val rowOff = yy * profW
                        for (xx in x0 until x1) {
                            val p = (rowOff + xx) * 4
                            sr += (frame[p].toInt() and 0xFF) / 255.0
                            sg += (frame[p + 1].toInt() and 0xFF) / 255.0
                            sb += (frame[p + 2].toInt() and 0xFF) / 255.0
                            cnt++
                        }
                    }
                    val inv = 1.0 / cnt.toDouble()
                    val rg = sr * inv
                    val gg = sg * inv
                    val bg = sb * inv

                    val yCode = (0.2126 * rg + 0.7152 * gg + 0.0722 * bg).coerceIn(0.0, 1.0)
                    val rl = gamToLin(rg)
                    val gl = gamToLin(gg)
                    val bl = gamToLin(bg)
                    val lab = linearToOKLab(rl, gl, bl)
                    val lClamped = lab.l.coerceIn(0.0, 1.0)
                    val c = hypot(lab.a, lab.b)

                    val lBin = (lClamped * (HIST_BINS - 1)).roundToInt().coerceIn(0, HIST_BINS - 1)
                    val yBin = (yCode * (HIST_BINS - 1)).roundToInt().coerceIn(0, HIST_BINS - 1)
                    val cBin = ((c / 0.40).coerceIn(0.0, 1.0) * (HIST_BINS - 1)).roundToInt().coerceIn(0, HIST_BINS - 1)
                    lHist[lBin]++
                    frameLHist[lBin]++
                    yCodeHist[yBin]++
                    cHist[cBin]++
                    totalDsCount++

                    if (lab.l < 0.04) clipLoCount++
                    when {
                        c < 0.02 -> neutralCount++
                        c < 0.05 -> tintedCount++
                    }
                    var hueDeg = atan2(lab.b, lab.a) * (180.0 / PI)
                    if (hueDeg < 0.0) hueDeg += 360.0
                    if (hueDeg in 40.0..110.0 && c > 0.05) warmCount++

                    gwPixels.add(GwPixel(lab.l, rl, gl, bl))

                    if (lab.l in 0.40..0.90 && maxOf(rg, gg, bg) < 0.96 && c <= 0.085) {
                        val ratio = c / 0.06
                        val w = smoothstep(0.40, 0.60, lab.l) * exp(-(ratio * ratio))
                        if (w > 1e-6) {
                            val bi = ((lab.a - AB_MIN) / AB_BIN).toInt()
                            val bj = ((lab.b - AB_MIN) / AB_BIN).toInt()
                            if (bi in 0 until AB_COUNT && bj in 0 until AB_COUNT) {
                                val idx = bj * AB_COUNT + bi
                                binW[idx] += w
                                binSumA[idx] += w * lab.a
                                binSumB[idx] += w * lab.b
                                frameMass += w
                                candA.add(lab.a)
                                candB.add(lab.b)
                                candW.add(w)
                            }
                        }
                    }
                }
            }

            frameL50.add(histPercentile(frameLHist, dsPixels.toLong(), 0.50, 1.0))
            massFracs.add(frameMass / dsPixels.toDouble())

            if (frameMass > 1e-6) {
                val (modeA, modeB) = findDominantMode(binW, binSumA, binSumB)
                tfList.add(modeA * UX + modeB * UY)
                perpList.add(modeA * PX + modeB * PY)
                madList.add(weightedMedianDist(candA, candB, candW, modeA, modeB))
            }
        }

        val l5 = histPercentile(lHist, totalDsCount, 0.05, 1.0)
        val l10 = histPercentile(lHist, totalDsCount, 0.10, 1.0)
        val l50 = histPercentile(lHist, totalDsCount, 0.50, 1.0)
        val l90 = histPercentile(lHist, totalDsCount, 0.90, 1.0)
        val l98 = histPercentile(lHist, totalDsCount, 0.98, 1.0)
        val l50p75 = percentileLinear(frameL50, 0.75)
        val p50Code = histPercentile(yCodeHist, totalDsCount, 0.50, 1.0)
        val p90Code = histPercentile(yCodeHist, totalDsCount, 0.90, 1.0)

        val sigmaN = percentileLinear(frameSigmas, 0.75)

        var sharpSum = 0.0
        var bokehSum = 0.0
        for (yBuf in yFullList) {
            val (s, b) = computeFocusFractions(yBuf, profW, profH, sigmaN)
            sharpSum += s
            bokehSum += b
        }
        val invFrames = 1.0 / yFullList.size.toDouble()
        val sharpFrac = sharpSum * invFrames
        val bokehFrac = bokehSum * invFrames

        val c50 = histPercentile(cHist, totalDsCount, 0.50, 0.40)
        val c90 = histPercentile(cHist, totalDsCount, 0.90, 0.40)

        val avgMassFrac = massFracs.average()
        val cMass = smoothstep(0.02, 0.08, avgMassFrac)

        val tGw = computeTrimmedGrayWorldT(gwPixels, l10, l90)
        val castT: Double
        val castPerp: Double
        val cTight: Double
        val cCons: Double
        val cVeto: Double
        val castConf: Double
        val castDelta: Double

        if (tfList.isEmpty()) {
            castT = 0.0
            castPerp = 0.0
            cTight = 0.0
            cCons = 0.0
            cVeto = 1.0
            castConf = 0.0
            castDelta = 0.0
        } else {
            castT = percentileLinear(tfList, 0.50)
            castPerp = percentileLinear(perpList, 0.50)
            val medMad = percentileLinear(madList, 0.50)
            val iqrTf = if (tfList.size <= 1) 0.0 else percentileLinear(tfList, 0.75) - percentileLinear(tfList, 0.25)
            cTight = 1.0 - smoothstep(0.010, 0.040, medMad)
            cCons = 1.0 - smoothstep(0.008, 0.030, iqrTf)
            cVeto = if (abs(tGw) > 0.004 && abs(castT) > 1e-9 && (tGw > 0.0) != (castT > 0.0)) 0.3 else 1.0
            castConf = cMass * cTight * cCons * cVeto
            val warmGate = smoothstep(0.004, 0.010, castT)
            val rawShift = (castT - CAST_TARGET_T).coerceIn(0.0, CAST_MAX_SHIFT)
            castDelta = rawShift * warmGate * CAST_STRENGTH * smoothstep(0.25, 0.70, castConf)
        }

        return VideoSceneProfile(
            okFrames = validFrames.size,
            targetFrames = targetFrames,
            l5 = l5,
            l10 = l10,
            l50 = l50,
            l90 = l90,
            l98 = l98,
            l50p75 = l50p75,
            dr = (l98 - l5).coerceAtLeast(0.0),
            p50Code = p50Code,
            p90Code = p90Code,
            clipHi = clipHiCount.toDouble() / totalFullCount.toDouble(),
            clipLo = clipLoCount.toDouble() / totalDsCount.toDouble(),
            sigmaN = sigmaN,
            qBpp = qBpp,
            starve = starve,
            c50 = c50,
            c90 = c90,
            neutralFrac = neutralCount.toDouble() / totalDsCount.toDouble(),
            tintedFrac = tintedCount.toDouble() / totalDsCount.toDouble(),
            warmFrac = warmCount.toDouble() / totalDsCount.toDouble(),
            castT = castT,
            castPerp = castPerp,
            castGw = tGw,
            cMass = cMass,
            cTight = cTight,
            cCons = cCons,
            cVeto = cVeto,
            castConf = castConf,
            castDelta = castDelta,
            sharpFrac = sharpFrac,
            bokehFrac = bokehFrac
        )
    }

    fun resolvePlannedGrade(profile: VideoSceneProfile): PlannedGradeParams {
        if (profile.okFrames <= 0) {
            return PlannedGradeParams(
                dimF = 0.0, noiseF = 0.0, degrade = 0.0, castF = 0.0, satLoad = 0.0, profConf = 0.0,
                vib = BASE_VIB, micro = BASE_MICRO, lift = BASE_LIFT, pivot = BASE_PIVOT,
                sCurve = BASE_SCURVE, midGamma = 1.0, shoulderKnee = 1.0, castShift = 0.0,
                fallback = "fail"
            )
        }

        val dimF = 1.0 - smoothstep(0.40, 0.65, profile.l50p75)
        val noiseF = smoothstep(0.004, 0.014, profile.sigmaN)
        val starveF = profile.starve.coerceIn(0.0, 1.0)
        val degrade = 1.0 - (1.0 - noiseF) * (1.0 - 0.60 * starveF)
        val castF = smoothstep(0.008, 0.035, profile.castDelta)
        val satLoad = smoothstep(0.10, 0.18, profile.c90)
        val profConf = (profile.okFrames.toDouble() / 12.0).coerceIn(0.0, 1.0) * profile.cCons

        val rawLift = BASE_LIFT * (1.0 + 0.35 * dimF) * (1.0 - 0.65 * degrade)
        val p50Clamped = profile.p50Code.coerceIn(0.30, 0.45)
        val rawPivot = BASE_PIVOT - 0.50 * dimF * (0.45 - p50Clamped)
        val rawSCurve = BASE_SCURVE * (1.0 - 0.50 * dimF) * (1.0 - 0.40 * degrade)
        val gamma0 = if (profile.p50Code in 0.01..0.99) {
            (ln(0.50) / ln(profile.p50Code)).coerceIn(0.80, 1.00)
        } else {
            1.0
        }
        val rawMidGamma = 1.0 - (1.0 - gamma0) * (1.0 - 0.60 * degrade) * (1.0 - 0.70 * smoothstep(0.003, 0.020, profile.clipHi))
        val rawKnee = 0.86 - 0.14 * smoothstep(0.002, 0.020, profile.clipHi) - 0.06 * smoothstep(0.80, 0.95, profile.p90Code)
        val rawVib = (BASE_VIB * (1.0 - 0.45 * dimF) * (1.0 - 0.50 * noiseF) * (1.0 - 0.25 * castF) * (1.0 - 0.40 * satLoad))
            .coerceAtLeast(0.30 * BASE_VIB)
        val rawMicro = (BASE_MICRO * (1.0 - 0.50 * noiseF) * (1.0 - 0.30 * starveF) * (1.0 - 0.20 * dimF))
            .coerceAtLeast(0.35 * BASE_MICRO)

        return when {
            profConf < 0.50 -> {
                val blend = (profConf / 0.50).coerceIn(0.0, 1.0)
                val vib = (0.50 + blend * (rawVib - 0.50)).coerceAtMost(rawVib.coerceAtLeast(0.30 * BASE_VIB))
                val micro = (0.40 + blend * (rawMicro - 0.40)).coerceAtMost(rawMicro.coerceAtLeast(0.35 * BASE_MICRO))
                val lift = (0.15 + blend * (rawLift - 0.15)).coerceAtMost(if (degrade > 0.5) rawLift else 0.18)
                val pivot = BASE_PIVOT + blend * (rawPivot - BASE_PIVOT)
                val sCurve = 0.70 + blend * (rawSCurve - 0.70)
                val midGamma = 1.0 + blend * (rawMidGamma - 1.0)
                val knee = 0.90 + blend * (rawKnee - 0.90)
                PlannedGradeParams(
                    dimF = dimF, noiseF = noiseF, degrade = degrade, castF = castF, satLoad = satLoad,
                    profConf = profConf, vib = vib, micro = micro, lift = lift, pivot = pivot,
                    sCurve = sCurve, midGamma = midGamma, shoulderKnee = knee, castShift = 0.0,
                    fallback = "profConf"
                )
            }
            profile.castConf < 0.25 -> PlannedGradeParams(
                dimF = dimF, noiseF = noiseF, degrade = degrade, castF = castF, satLoad = satLoad,
                profConf = profConf, vib = rawVib, micro = rawMicro, lift = rawLift, pivot = rawPivot,
                sCurve = rawSCurve, midGamma = rawMidGamma, shoulderKnee = rawKnee, castShift = 0.0,
                fallback = "conf"
            )
            else -> PlannedGradeParams(
                dimF = dimF, noiseF = noiseF, degrade = degrade, castF = castF, satLoad = satLoad,
                profConf = profConf, vib = rawVib, micro = rawMicro, lift = rawLift, pivot = rawPivot,
                sCurve = rawSCurve, midGamma = rawMidGamma, shoulderKnee = rawKnee, castShift = profile.castDelta,
                fallback = "none"
            )
        }
    }

    fun formatLogLine(
        profile: VideoSceneProfile,
        plan: PlannedGradeParams,
        okFrames: Int,
        targetFrames: Int,
        elapsedMs: Long,
        profW: Int,
        profH: Int,
        hdrType: Int
    ): String = String.format(
        Locale.US,
        "SnapHD-profile: v=1 mode=shadow ok=%d/%d ms=%d size=%dx%d hdr=%d " +
            "L5/10/50/90/98=%.3f/%.3f/%.3f/%.3f/%.3f L50p75=%.3f dr=%.3f clipHi=%.4f clipLo=%.4f " +
            "sigN=%.5f qBpp=%.4f starve=%.3f C50/90=%.3f/%.3f nF=%.3f tF=%.3f wF=%.3f " +
            "cast(t=%.4f,perp=%.4f,gw=%.4f,mass=%.3f,tight=%.3f,cons=%.3f,veto=%.2f,conf=%.3f,delta=%.4f) " +
            "focus(sharp=%.3f,bokeh=%.3f) " +
            "plan(vib=%.3f,micro=%.3f,lift=%.3f,piv=%.3f,sc=%.3f,gam=%.3f,knee=%.3f,shift=%.4f) fb=%s",
        okFrames, targetFrames, elapsedMs, profW, profH, hdrType,
        profile.l5, profile.l10, profile.l50, profile.l90, profile.l98,
        profile.l50p75, profile.dr, profile.clipHi, profile.clipLo,
        profile.sigmaN, profile.qBpp, profile.starve,
        profile.c50, profile.c90, profile.neutralFrac, profile.tintedFrac, profile.warmFrac,
        profile.castT, profile.castPerp, profile.castGw,
        profile.cMass, profile.cTight, profile.cCons, profile.cVeto, profile.castConf, profile.castDelta,
        profile.sharpFrac, profile.bokehFrac,
        plan.vib, plan.micro, plan.lift, plan.pivot, plan.sCurve, plan.midGamma, plan.shoulderKnee, plan.castShift,
        plan.fallback
    )

    private data class GwPixel(val l: Double, val r: Double, val g: Double, val b: Double)
    private data class BlockGrad(val idx: Int, val grad: Double, val sigma: Double)

    private fun computeImmerkaerSigma(y: DoubleArray, w: Int, h: Int): Double {
        if (w < 3 || h < 3) return 0.0
        val bw = minOf(16, w)
        val bh = minOf(16, h)
        val scale = sqrt(PI / 2.0) / (6.0 * (bw - 2).toDouble() * (bh - 2).toDouble())
        val blocks = ArrayList<BlockGrad>()
        var blockIdx = 0
        var by0 = 0
        while (by0 + bh <= h) {
            var bx0 = 0
            while (bx0 + bw <= w) {
                var gradSum = 0.0
                var gradCnt = 0
                for (yy in by0 until by0 + bh - 1) {
                    val row = yy * w
                    val rowN = row + w
                    for (xx in bx0 until bx0 + bw - 1) {
                        val c = y[row + xx]
                        gradSum += 0.5 * (abs(y[row + xx + 1] - c) + abs(y[rowN + xx] - c))
                        gradCnt++
                    }
                }
                var lapSum = 0.0
                for (yy in by0 + 1 until by0 + bh - 1) {
                    val rowU = (yy - 1) * w
                    val rowC = yy * w
                    val rowD = (yy + 1) * w
                    for (xx in bx0 + 1 until bx0 + bw - 1) {
                        val k = y[rowU + xx - 1] - 2.0 * y[rowU + xx] + y[rowU + xx + 1] -
                            2.0 * y[rowC + xx - 1] + 4.0 * y[rowC + xx] - 2.0 * y[rowC + xx + 1] +
                            y[rowD + xx - 1] - 2.0 * y[rowD + xx] + y[rowD + xx + 1]
                        lapSum += abs(k)
                    }
                }
                blocks.add(BlockGrad(blockIdx++, if (gradCnt > 0) gradSum / gradCnt else 0.0, lapSum * scale))
                bx0 += bw
            }
            by0 += bh
        }
        if (blocks.isEmpty()) return 0.0
        blocks.sortWith(compareBy({ it.grad }, { it.idx }))
        val keep = maxOf(1, ceil(blocks.size * 0.20).toInt())
        val sigmas = blocks.subList(0, keep).map { it.sigma }
        return percentileLinear(sigmas, 0.50)
    }

    private fun computeFocusFractions(y: DoubleArray, w: Int, h: Int, sigmaN: Double): Pair<Double, Double> {
        if (w < 3 || h < 3) return 0.0 to 0.0
        val tmp = DoubleArray(w * h)
        val blur1 = DoubleArray(w * h)
        val blur2 = DoubleArray(w * h)

        for (yy in 0 until h) {
            val row = yy * w
            for (xx in 0 until w) {
                val xm = (xx - 1).coerceAtLeast(0)
                val xp = (xx + 1).coerceAtMost(w - 1)
                tmp[row + xx] = 0.25 * y[row + xm] + 0.50 * y[row + xx] + 0.25 * y[row + xp]
            }
        }
        for (yy in 0 until h) {
            val ym = (yy - 1).coerceAtLeast(0) * w
            val yc = yy * w
            val yp = (yy + 1).coerceAtMost(h - 1) * w
            for (xx in 0 until w) {
                blur1[yc + xx] = 0.25 * tmp[ym + xx] + 0.50 * tmp[yc + xx] + 0.25 * tmp[yp + xx]
            }
        }

        for (yy in 0 until h) {
            val row = yy * w
            for (xx in 0 until w) {
                val xm2 = (xx - 2).coerceAtLeast(0)
                val xm1 = (xx - 1).coerceAtLeast(0)
                val xp1 = (xx + 1).coerceAtMost(w - 1)
                val xp2 = (xx + 2).coerceAtMost(w - 1)
                tmp[row + xx] = 0.10 * blur1[row + xm2] + 0.20 * blur1[row + xm1] +
                    0.40 * blur1[row + xx] + 0.20 * blur1[row + xp1] + 0.10 * blur1[row + xp2]
            }
        }
        for (yy in 0 until h) {
            val ym2 = (yy - 2).coerceAtLeast(0) * w
            val ym1 = (yy - 1).coerceAtLeast(0) * w
            val yc = yy * w
            val yp1 = (yy + 1).coerceAtMost(h - 1) * w
            val yp2 = (yy + 2).coerceAtMost(h - 1) * w
            for (xx in 0 until w) {
                blur2[yc + xx] = 0.10 * tmp[ym2 + xx] + 0.20 * tmp[ym1 + xx] +
                    0.40 * tmp[yc + xx] + 0.20 * tmp[yp1 + xx] + 0.10 * tmp[yp2 + xx]
            }
        }

        val bw = minOf(16, w)
        val bh = minOf(16, h)
        val noiseVar = sigmaN * sigmaN
        val noiseDen = maxOf(sigmaN, 1e-4)
        var totalBlocks = 0
        var sharpBlocks = 0
        var bokehBlocks = 0

        var by0 = 0
        while (by0 + bh <= h) {
            var bx0 = 0
            while (bx0 + bw <= w) {
                var eHiSum = 0.0
                var eBandSum = 0.0
                for (yy in by0 until by0 + bh) {
                    val row = yy * w
                    for (xx in bx0 until bx0 + bw) {
                        val i = row + xx
                        val hi = y[i] - blur1[i]
                        val band = blur1[i] - blur2[i]
                        eHiSum += hi * hi
                        eBandSum += band * band
                    }
                }
                val invN = 1.0 / (bw * bh).toDouble()
                val eHiClean = (eHiSum * invN - noiseVar).coerceAtLeast(0.0)
                val eBand = eBandSum * invN
                val stdBand = sqrt(eBand)
                if (stdBand > 0.008 && stdBand / noiseDen > 3.0) {
                    if (eHiClean / (eBand + 1e-6) >= 0.45) sharpBlocks++ else bokehBlocks++
                }
                totalBlocks++
                bx0 += bw
            }
            by0 += bh
        }
        if (totalBlocks == 0) return 0.0 to 0.0
        val invT = 1.0 / totalBlocks.toDouble()
        return (sharpBlocks * invT) to (bokehBlocks * invT)
    }

    private fun findDominantMode(binW: DoubleArray, binSumA: DoubleArray, binSumB: DoubleArray): Pair<Double, Double> {
        var bestScore = -1.0
        var bestI = AB_COUNT / 2
        var bestJ = AB_COUNT / 2
        for (j in 0 until AB_COUNT) {
            for (i in 0 until AB_COUNT) {
                var sum = 0.0
                for (dj in -1..1) {
                    val jj = j + dj
                    if (jj !in 0 until AB_COUNT) continue
                    val row = jj * AB_COUNT
                    for (di in -1..1) {
                        val ii = i + di
                        if (ii !in 0 until AB_COUNT) continue
                        sum += binW[row + ii]
                    }
                }
                if (sum > bestScore) {
                    bestScore = sum
                    bestI = i
                    bestJ = j
                }
            }
        }
        val seedIdx = bestJ * AB_COUNT + bestI
        var cx = if (binW[seedIdx] > 0.0) binSumA[seedIdx] / binW[seedIdx] else AB_MIN + (bestI + 0.5) * AB_BIN
        var cy = if (binW[seedIdx] > 0.0) binSumB[seedIdx] / binW[seedIdx] else AB_MIN + (bestJ + 0.5) * AB_BIN

        val winBins = ceil(MEAN_SHIFT_RADIUS / AB_BIN).toInt()
        val r2 = MEAN_SHIFT_RADIUS * MEAN_SHIFT_RADIUS
        val invTwoBw2 = 1.0 / (2.0 * MEAN_SHIFT_BW * MEAN_SHIFT_BW)

        repeat(MEAN_SHIFT_ITERS) {
            val ci = ((cx - AB_MIN) / AB_BIN).toInt().coerceIn(0, AB_COUNT - 1)
            val cj = ((cy - AB_MIN) / AB_BIN).toInt().coerceIn(0, AB_COUNT - 1)
            var wSum = 0.0
            var aSum = 0.0
            var bSum = 0.0
            for (jj in (cj - winBins).coerceAtLeast(0)..(cj + winBins).coerceAtMost(AB_COUNT - 1)) {
                val row = jj * AB_COUNT
                for (ii in (ci - winBins).coerceAtLeast(0)..(ci + winBins).coerceAtMost(AB_COUNT - 1)) {
                    val idx = row + ii
                    val w = binW[idx]
                    if (w <= 0.0) continue
                    val ba = binSumA[idx] / w
                    val bb = binSumB[idx] / w
                    val da = ba - cx
                    val db = bb - cy
                    val d2 = da * da + db * db
                    if (d2 <= r2) {
                        val kw = w * exp(-d2 * invTwoBw2)
                        wSum += kw
                        aSum += kw * ba
                        bSum += kw * bb
                    }
                }
            }
            if (wSum > 0.0) {
                cx = aSum / wSum
                cy = bSum / wSum
            }
        }
        return cx to cy
    }

    private fun weightedMedianDist(
        candA: List<Double>,
        candB: List<Double>,
        candW: List<Double>,
        cx: Double,
        cy: Double
    ): Double {
        if (candW.isEmpty()) return 0.0
        val pairs = ArrayList<Pair<Double, Double>>(candW.size)
        var totalW = 0.0
        for (i in candW.indices) {
            val d = hypot(candA[i] - cx, candB[i] - cy)
            val w = candW[i]
            pairs.add(d to w)
            totalW += w
        }
        pairs.sortBy { it.first }
        val half = 0.5 * totalW
        var cum = 0.0
        for ((d, w) in pairs) {
            cum += w
            if (cum >= half) return d
        }
        return pairs.last().first
    }

    private fun computeTrimmedGrayWorldT(pixels: List<GwPixel>, l10: Double, l90: Double): Double {
        var sr = 0.0
        var sg = 0.0
        var sb = 0.0
        var cnt = 0
        for (p in pixels) {
            if (p.l >= l10 && p.l <= l90) {
                sr += p.r
                sg += p.g
                sb += p.b
                cnt++
            }
        }
        if (cnt == 0) return 0.0
        val inv = 1.0 / cnt.toDouble()
        val gwLab = linearToOKLab(sr * inv, sg * inv, sb * inv)
        return gwLab.a * UX + gwLab.b * UY
    }

    private fun histPercentile(bins: LongArray, total: Long, p: Double, maxVal: Double): Double {
        if (total <= 0L) return 0.0
        val target = (p * total.toDouble()).coerceAtLeast(1.0)
        var cum = 0L
        for (i in bins.indices) {
            cum += bins[i]
            if (cum.toDouble() >= target) {
                return ((i + 0.5) / bins.size.toDouble()) * maxVal
            }
        }
        return maxVal
    }

    private fun percentileLinear(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        if (sorted.size == 1) return sorted[0]
        val pos = p.coerceIn(0.0, 1.0) * (sorted.size - 1).toDouble()
        val lo = pos.toInt()
        val hi = (lo + 1).coerceAtMost(sorted.size - 1)
        val frac = pos - lo.toDouble()
        return sorted[lo] + frac * (sorted[hi] - sorted[lo])
    }
}