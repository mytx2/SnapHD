package com.example.snaphq.video

import android.opengl.GLES30
import android.util.Log
import com.example.snaphq.video.FboAliasPlan.Pass
import com.example.snaphq.video.FboAliasPlan.Pers
import com.example.snaphq.video.FboAliasPlan.Res

/** Thin GLES 3.0 program wrapper with a uniform-location cache. */
internal class GlProgram(val name: String, vertexSrc: String, fragmentSrc: String) {
    val id: Int
    private val locs = HashMap<String, Int>()

    init {
        val vs = compile(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        id = GLES30.glCreateProgram()
        GLES30.glAttachShader(id, vs)
        GLES30.glAttachShader(id, fs)
        GLES30.glLinkProgram(id)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(id)
            GLES30.glDeleteProgram(id)
            throw RuntimeException("link $name failed: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(s)
            GLES30.glDeleteShader(s)
            throw RuntimeException("compile $name failed: $log")
        }
        return s
    }

    private fun loc(n: String): Int = locs.getOrPut(n) { GLES30.glGetUniformLocation(id, n) }

    fun use() = GLES30.glUseProgram(id)

    fun tex(unit: Int, uniform: String, texId: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(loc(uniform), unit)
    }

    fun f(n: String, v: Float) = GLES30.glUniform1f(loc(n), v)
    fun f2(n: String, a: Float, b: Float) = GLES30.glUniform2f(loc(n), a, b)
    fun i(n: String, v: Int) = GLES30.glUniform1i(loc(n), v)

    fun delete() = GLES30.glDeleteProgram(id)
}

/** All tunables of the v2 passes in one place. Defaults are the values the shaders were designed around. */
internal data class V2Tuning(
    // pyramid band reconstruction, index 0 = finest band (L0) ... 2 = coarsest (L2)
    val bandGain: FloatArray = floatArrayOf(1.10f, 1.18f, 1.10f),
    val bandMicroContrast: FloatArray = floatArrayOf(0.20f, 0.28f, 0.12f),
    val maxBandGain: Float = 2.2f,
    val jndScale: Float = 1.0f,
    val saoStrength: Float = 0.35f,
    val salGainSlope: Float = 0.35f,
    // optical flow
    val flowLambda: Float = 2.0e-4f,
    val flowCharbonnier: Float = 0.03f,
    val flowConfTau: Float = 2.0e-4f,
    val flowItersCoarse: Int = 4,
    val flowItersFine: Int = 2,
    val flowMaxDispCoarse: Float = 8f,
    val flowMaxDispFine: Float = 18f,
    // saliency
    val priorCenterX: Float = 0.50f,
    val priorCenterY: Float = 0.58f,     // GL uv, v up: 0.58 = a bit above the middle of the picture
    val priorSigmaX: Float = 0.32f,
    val priorSigmaY: Float = 0.30f,
    val salNoiseFloor: Float = 4.0e-4f,
    val salEdgeLo: Float = 8.0e-4f,
    val salEdgeHi: Float = 6.0e-3f,
    val salClutterLo: Float = 1.0e-3f,
    val salClutterHi: Float = 6.0e-3f,
    val salBlend: Float = 0.25f,
    // background smoothing
    val bgStrength: Float = 0.85f,
    val bgJndScale: Float = 1.0f,
    val bgMaskGain: Float = 0.75f,
    // clarity
    val shadowLift: Float = 0.35f,
    val shadowKnee: Float = 0.12f,
    val vibrance: Float = 0.18f,
    val hkComp: Float = 0.20f,
    val skinProtect: Float = 0.5f,
    // temporal
    val alphaMin: Float = 0.12f,
    val motionAlphaSlope: Float = 0.08f,
    val ssimTrust: Float = 0.92f,
    val ssimReject: Float = 0.55f,
    val clipGamma: Float = 1.5f,
    val clipFloor: Float = 0.002f,
    // chroma pre-compensation
    val chromaK: Float = 0.9f,
    val chromaKMin: Float = 0.5f,
    val chromaDeadLo: Float = 0.003f,
    val chromaDeadHi: Float = 0.012f,
    val chromaOvershoot: Float = 0.08f,
    val chromaLumaEdgeLo: Float = 0.02f,
    val chromaLumaEdgeHi: Float = 0.10f,
    val chromaLeftSited: Boolean = true,
    val chromaFlipY: Boolean = true
)

/**
 * Passes 3..20 of the pipeline (pyramid -> flow -> saliency -> recon -> bg smooth -> clarity ->
 * MCTF -> chroma pre-comp). Pass 0 (PRE_SDR), the Wiener passes and the final BLIT stay in
 * VideoOptimizer; they only need to render into / read from the targets owned by [plan].
 *
 * Must be created and used on the GL thread that owns the EGL context.
 */
internal class PassGraph(private val plan: FboAliasPlan, var tuning: V2Tuning = V2Tuning()) {

    private lateinit var reduce: GlProgram
    private lateinit var laplacian: GlProgram
    private lateinit var flow: GlProgram
    private lateinit var saliency: GlProgram
    private lateinit var recon: GlProgram
    private lateinit var bgSmooth: GlProgram
    private lateinit var clarity: GlProgram
    private lateinit var temporal: GlProgram
    private lateinit var chroma: GlProgram
    private var created = false

    fun create() {
        val vs = VoShaders.FULLSCREEN_TRI_VERTEX_SHADER
        reduce = GlProgram("PYR_REDUCE", vs, VoShaders.PYR_REDUCE_FRAGMENT_SHADER)
        laplacian = GlProgram("PYR_LAPLACIAN", vs, VoShaders.PYR_LAPLACIAN_FRAGMENT_SHADER)
        flow = GlProgram("FLOW_LK", vs, VoShaders.FLOW_LK_FRAGMENT_SHADER)
        saliency = GlProgram("SALIENCY", vs, VoShaders.SALIENCY_FRAGMENT_SHADER)
        recon = GlProgram("PYR_RECON_BAND", vs, VoShaders.PYR_RECON_BAND_FRAGMENT_SHADER)
        bgSmooth = GlProgram("BG_SMOOTH", vs, VoShaders.BG_SMOOTH_FRAGMENT_SHADER)
        clarity = GlProgram("CLARITY_GRADE", vs, VoShaders.CLARITY_GRADE_FRAGMENT_SHADER)
        temporal = GlProgram("TEMPORAL_SSIM_MCTF", vs, VoShaders.TEMPORAL_SSIM_FRAGMENT_SHADER)
        chroma = GlProgram("CHROMA_PRECOMP", vs, VoShaders.CHROMA_PRECOMP_FRAGMENT_SHADER)
        created = true
        Log.i(TAG, plan.describe())
    }

    fun release() {
        if (!created) return
        listOf(reduce, laplacian, flow, saliency, recon, bgSmooth, clarity, temporal, chroma)
            .forEach { it.delete() }
        created = false
    }

    private inline fun pass(p: GlProgram, dst: FboAliasPlan.Target, setup: GlProgram.() -> Unit) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dst.fbo)
        GLES30.glViewport(0, 0, dst.width, dst.height)
        p.use()
        p.setup()
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    private fun texel(level: Int, p: GlProgram, name: String) =
        p.f2(name, 1f / plan.w(level), 1f / plan.h(level))

    /**
     * Runs passes REDUCE_0 .. CHROMA. Preconditions: plan.advance() was called for this frame and
     * G0 -> WTMP -> G0W (Pass 0 + Wiener) have been rendered into plan.target(Res.G0W).
     * @param hasHistory false on the first frame or after a scene cut / timestamp gap.
     * @return GL texture name of the final linear-light frame to feed into BLIT_OETF_DITHER.
     */
    fun run(hasHistory: Boolean): Int {
        check(created) { "PassGraph.create() not called" }
        val t = tuning
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)

        val g0w = plan.target(Res.G0W)
        val g1 = plan.cur(Pers.G1)
        val g2 = plan.cur(Pers.G2)
        val g1p = plan.prev(Pers.G1)
        val g2p = plan.prev(Pers.G2)
        val g3 = plan.target(Res.G3)
        val sal = plan.cur(Pers.SAL)
        val salP = plan.prev(Pers.SAL)

        // ---- Pass 3-5: Gaussian pyramid (G1/G2 are persistent so next frame can use them as history)
        pass(reduce, g1) { tex(0, "uSrc", g0w.tex); texel(0, this, "uSrcTexel") }
        pass(reduce, g2) { tex(0, "uSrc", g1.tex); texel(1, this, "uSrcTexel") }
        pass(reduce, g3) { tex(0, "uSrc", g2.tex); texel(2, this, "uSrcTexel") }

        // ---- Pass 6-9: coarse-to-fine LK flow, forward (cur->prev) and backward (prev->cur)
        val fF2 = plan.target(Res.FLOW_F2)
        val fB2 = plan.target(Res.FLOW_B2)
        val fF1 = plan.target(Res.FLOW_F1)
        val fB1 = plan.target(Res.FLOW_B1)
        if (hasHistory) {
            flowPass(fF2, cur = g2, ref = g2p, coarse = null, level = 2)
            flowPass(fB2, cur = g2p, ref = g2, coarse = null, level = 2)
            flowPass(fF1, cur = g1, ref = g1p, coarse = fF2, level = 1)
            flowPass(fB1, cur = g1p, ref = g1, coarse = fB2, level = 1)
        }

        // ---- Pass 10: saliency map (uses the flow to stabilise itself over time)
        pass(saliency, sal) {
            tex(0, "uG1", g1.tex)
            tex(1, "uG2", g2.tex)
            tex(2, "uFlowF1", fF1.tex)
            tex(3, "uSalHist", salP.tex)
            f("uHasHist", if (hasHistory) 1f else 0f)
            texel(1, this, "uTexel1")
            texel(2, this, "uTexel2")
            f2("uPriorCenter", t.priorCenterX, t.priorCenterY)
            f2("uPriorSigma", t.priorSigmaX, t.priorSigmaY)
            f("uNoiseFloor", t.salNoiseFloor)
            f2("uEdgeRange", t.salEdgeLo, t.salEdgeHi)
            f2("uClutterRange", t.salClutterLo, t.salClutterHi)
            f("uSalBlend", t.salBlend)
        }

        // ---- Pass 11-13: Laplacian bands
        val lap0 = plan.target(Res.LAP0)
        val lap1 = plan.target(Res.LAP1)
        val lap2 = plan.target(Res.LAP2)
        pass(laplacian, lap0) { tex(0, "uFine", g0w.tex); tex(1, "uCoarse", g1.tex) }
        pass(laplacian, lap1) { tex(0, "uFine", g1.tex); tex(1, "uCoarse", g2.tex) }
        pass(laplacian, lap2) { tex(0, "uFine", g2.tex); tex(1, "uCoarse", g3.tex) }

        // ---- Pass 14-16: saliency-modulated reconstruction  R2 -> R1 -> R0
        val r2 = plan.target(Res.R2)
        val r1 = plan.target(Res.R1)
        val r0 = plan.target(Res.R0)
        reconPass(r2, coarse = g3, band = lap2, sal = sal, level = 2)
        reconPass(r1, coarse = r2, band = lap1, sal = sal, level = 1)
        reconPass(r0, coarse = r1, band = lap0, sal = sal, level = 0)

        // ---- Pass 17: JND-bounded anisotropic background smoothing
        val r0s = plan.target(Res.R0S)
        pass(bgSmooth, r0s) {
            tex(0, "uSrc", r0.tex)
            tex(1, "uSal", sal.tex)
            texel(0, this, "uTexel")
            f("uBgStrength", t.bgStrength)
            f("uJndScale", t.bgJndScale)
            f("uMaskGain", t.bgMaskGain)
        }

        // ---- Pass 18: clarity grade
        val cg = plan.target(Res.CG)
        pass(clarity, cg) {
            tex(0, "uSrc", r0s.tex)
            f("uShadowLift", t.shadowLift)
            f("uShadowKnee", t.shadowKnee)
            f("uVibrance", t.vibrance)
            f("uHkComp", t.hkComp)
            f("uSkinProtect", t.skinProtect)
        }

        // ---- Pass 19: motion-compensated temporal filter
        val ping = plan.cur(Pers.PING)
        val pingPrev = plan.prev(Pers.PING)
        pass(temporal, ping) {
            tex(0, "uCurrent", cg.tex)
            tex(1, "uHistoryFrame", pingPrev.tex)
            tex(2, "uFlowF", fF1.tex)
            tex(3, "uFlowB", fB1.tex)
            texel(0, this, "uTexel")
            f2("uHistSize", plan.w(0).toFloat(), plan.h(0).toFloat())
            texel(1, this, "uFlowTexel")
            f("uHasHistory", if (hasHistory) 1f else 0f)
            f("uAlphaMin", t.alphaMin)
            f("uMotionAlphaSlope", t.motionAlphaSlope)
            f2("uSsimRange", t.ssimTrust, t.ssimReject)
            f("uClipGamma", t.clipGamma)
            f("uClipFloor", t.clipFloor)
        }

        // ---- Pass 20: 4:2:0 chroma pre-compensation (history above stays un-sharpened)
        val cp = plan.target(Res.CP)
        pass(chroma, cp) {
            tex(0, "uSrc", ping.tex)
            f("uK", t.chromaK)
            f("uKMin", t.chromaKMin)
            f2("uDeadzone", t.chromaDeadLo, t.chromaDeadHi)
            f("uOvershoot", t.chromaOvershoot)
            f2("uLumaEdge", t.chromaLumaEdgeLo, t.chromaLumaEdgeHi)
            i("uLeftSited", if (t.chromaLeftSited) 1 else 0)
            i("uFlipY", if (t.chromaFlipY) 1 else 0)
        }
        return cp.tex
    }

    private fun flowPass(
        dst: FboAliasPlan.Target,
        cur: FboAliasPlan.Target,
        ref: FboAliasPlan.Target,
        coarse: FboAliasPlan.Target?,
        level: Int
    ) {
        val t = tuning
        pass(flow, dst) {
            tex(0, "uCur", cur.tex)
            tex(1, "uRef", ref.tex)
            // A sampler must always have a valid texture bound; reuse 'cur' when there is no prior.
            tex(2, "uCoarseFlow", coarse?.tex ?: cur.tex)
            f("uHasCoarse", if (coarse != null) 1f else 0f)
            texel(level, this, "uTexel")
            texel(if (coarse != null) level + 1 else level, this, "uCoarseTexel")
            f("uLambda", t.flowLambda)
            f("uCharb", t.flowCharbonnier)
            f("uConfTau", t.flowConfTau)
            f("uMaxDisp", if (level == 2) t.flowMaxDispCoarse else t.flowMaxDispFine)
            i("uIters", if (level == 2) t.flowItersCoarse else t.flowItersFine)
        }
    }

    private fun reconPass(
        dst: FboAliasPlan.Target,
        coarse: FboAliasPlan.Target,
        band: FboAliasPlan.Target,
        sal: FboAliasPlan.Target,
        level: Int
    ) {
        val t = tuning
        pass(recon, dst) {
            tex(0, "uCoarse", coarse.tex)
            tex(1, "uBand", band.tex)
            tex(2, "uSal", sal.tex)
            texel(level, this, "uTexel")
            f("uGain", t.bandGain[level])
            f("uMicroContrast", t.bandMicroContrast[level])
            f("uMaxGain", t.maxBandGain)
            f("uJndScale", t.jndScale)
            f("uSaoStrength", t.saoStrength)
            f("uSalGainSlope", t.salGainSlope)
        }
    }

    private companion object {
        const val TAG = "SnapHQ.PassGraph"
    }
}
