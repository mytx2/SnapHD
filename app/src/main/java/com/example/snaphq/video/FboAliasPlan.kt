package com.example.snaphq.video

import android.opengl.GLES30
import java.util.EnumMap

/**
 * Pass schedule, texture live ranges and physical FBO aliasing for the v2 pipeline.
 *
 * Transient resources (everything in [Res]) are packed into the minimum number of physical
 * RGBA16F textures per pyramid level by greedy interval colouring: two logical resources may
 * share a physical texture only if their inclusive pass ranges [first, last] are disjoint
 * (a pass that reads X while writing Y therefore never aliases X and Y).
 *
 * Persistent resources (everything in [Pers]) are double-buffered and are never aliased,
 * because they must survive across frames:
 *   PING  full-res  : temporal output / history (uHistoryFrame)
 *   G1    level-1   : Gaussian level 1 of the previous frame  (luma pyramid for optical flow)
 *   G2    level-2   : Gaussian level 2 of the previous frame
 *   SAL   level-1   : saliency map of the previous frame      (temporal stabilisation)
 *
 * Level k has size ceil(workW / 2^k) x ceil(workH / 2^k) (ceil-halving, same as the reduce pass).
 *
 * With the schedule below the packer yields (see [describe]):
 *   level 0 : 2 transient + 2 PING   (G0/G0W/R0/CG/CP/... all time-share two textures)
 *   level 1 : 4 transient (FLOW_F1, FLOW_B1, LAP1/R1)  + G1[2] + SAL[2]
 *   level 2 : 2 transient + G2[2]
 *   level 3 : 1 transient
 */
internal class FboAliasPlan(val workW: Int, val workH: Int) {

    /** Pass indices; inclusive live ranges below are expressed in these. */
    object Pass {
        const val PRE_SDR = 0       // OES -> 2x2 downsample + C2 tone curve  -> G0
        const val WIENER_H = 1      // G0   -> WTMP
        const val WIENER_V = 2      // WTMP -> G0W
        const val REDUCE_0 = 3      // G0W  -> G1[cur]
        const val REDUCE_1 = 4      // G1   -> G2[cur]
        const val REDUCE_2 = 5      // G2   -> G3
        const val FLOW_C_FWD = 6    // G2[cur], G2[prev]      -> FLOW_F2
        const val FLOW_C_BWD = 7    // G2[prev], G2[cur]      -> FLOW_B2
        const val FLOW_F_FWD = 8    // G1 pair + FLOW_F2      -> FLOW_F1
        const val FLOW_F_BWD = 9    // G1 pair swapped + FLOW_B2 -> FLOW_B1
        const val SALIENCY = 10     // G1, G2, FLOW_F1, SAL[prev] -> SAL[cur]
        const val LAP_0 = 11        // G0W - Up(G1)           -> LAP0
        const val LAP_1 = 12        // G1  - Up(G2)           -> LAP1
        const val LAP_2 = 13        // G2  - Up(G3)           -> LAP2
        const val RECON_2 = 14      // Up(G3) + g*LAP2        -> R2
        const val RECON_1 = 15      // Up(R2) + g*LAP1        -> R1
        const val RECON_0 = 16      // Up(R1) + g*LAP0        -> R0
        const val BG_SMOOTH = 17    // R0, SAL                -> R0S
        const val CLARITY = 18      // R0S                    -> CG
        const val TEMPORAL = 19     // CG, PING[prev], flows  -> PING[cur]
        const val CHROMA = 20       // PING[cur]              -> CP
        const val BLIT = 21         // CP -> MediaCodec surface
    }

    /** Transient logical resources: (pyramid level, first pass that touches it, last pass that touches it). */
    enum class Res(val level: Int, val first: Int, val last: Int) {
        G0(0, Pass.PRE_SDR, Pass.WIENER_H),
        WTMP(0, Pass.WIENER_H, Pass.WIENER_V),
        G0W(0, Pass.WIENER_V, Pass.LAP_0),
        LAP0(0, Pass.LAP_0, Pass.RECON_0),
        R0(0, Pass.RECON_0, Pass.BG_SMOOTH),
        R0S(0, Pass.BG_SMOOTH, Pass.CLARITY),
        CG(0, Pass.CLARITY, Pass.TEMPORAL),
        CP(0, Pass.CHROMA, Pass.BLIT),

        FLOW_F1(1, Pass.FLOW_F_FWD, Pass.TEMPORAL),
        FLOW_B1(1, Pass.FLOW_F_BWD, Pass.TEMPORAL),
        LAP1(1, Pass.LAP_1, Pass.RECON_1),
        R1(1, Pass.RECON_1, Pass.RECON_0),

        FLOW_F2(2, Pass.FLOW_C_FWD, Pass.FLOW_F_FWD),
        FLOW_B2(2, Pass.FLOW_C_BWD, Pass.FLOW_F_BWD),
        LAP2(2, Pass.LAP_2, Pass.RECON_2),
        R2(2, Pass.RECON_2, Pass.RECON_1),

        G3(3, Pass.REDUCE_2, Pass.RECON_2)
    }

    /** Persistent, double-buffered resources. */
    enum class Pers(val level: Int) { PING(0), G1(1), G2(2), SAL(1) }

    class Target(val level: Int, val width: Int, val height: Int) {
        var tex = 0
        var fbo = 0
        val tenants = ArrayList<String>()
    }

    private val levelW = IntArray(4)
    private val levelH = IntArray(4)
    private val transientAssign = EnumMap<Res, Target>(Res::class.java)
    private val transientTargets = ArrayList<Target>()
    private val persistent = EnumMap<Pers, Array<Target>>(Pers::class.java)

    /** Flips every frame. cur(p) = persistent[p][parity], prev(p) = persistent[p][1 - parity]. */
    private var parity = 0
    private var allocated = false

    init {
        require(workW > 0 && workH > 0) { "bad working size ${workW}x${workH}" }
        var w = workW
        var h = workH
        for (k in 0..3) {
            levelW[k] = w
            levelH[k] = h
            w = maxOf(1, (w + 1) / 2)
            h = maxOf(1, (h + 1) / 2)
        }
        packTransients()
        for (p in Pers.values()) {
            persistent[p] = arrayOf(
                Target(p.level, levelW[p.level], levelH[p.level]).also { it.tenants.add("${p.name}[0]") },
                Target(p.level, levelW[p.level], levelH[p.level]).also { it.tenants.add("${p.name}[1]") }
            )
        }
    }

    fun w(level: Int) = levelW[level]
    fun h(level: Int) = levelH[level]

    private fun conflicts(a: Res, b: Res) = a.first <= b.last && b.first <= a.last

    private fun packTransients() {
        for (level in 0..3) {
            val bins = ArrayList<MutableList<Res>>()
            val items = Res.values().filter { it.level == level }.sortedBy { it.first }
            for (r in items) {
                val bin = bins.firstOrNull { b -> b.none { conflicts(it, r) } }
                if (bin != null) bin.add(r) else bins.add(mutableListOf(r))
            }
            for (bin in bins) {
                val t = Target(level, levelW[level], levelH[level])
                for (r in bin) {
                    t.tenants.add(r.name)
                    transientAssign[r] = t
                }
                transientTargets.add(t)
            }
        }
    }

    // ---- accessors --------------------------------------------------------------------------
    fun target(r: Res): Target = transientAssign.getValue(r)
    fun cur(p: Pers): Target = persistent.getValue(p)[parity]
    fun prev(p: Pers): Target = persistent.getValue(p)[1 - parity]

    /** Call once at the start of every frame, before Pass 0. */
    fun advance() { parity = parity xor 1 }

    // ---- GL lifetime ------------------------------------------------------------------------
    fun allocate() {
        check(!allocated) { "already allocated" }
        transientTargets.forEach { createGl(it) }
        persistent.values.forEach { pair -> pair.forEach { createGl(it) } }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        allocated = true
    }

    fun release() {
        if (!allocated) return
        val all = ArrayList<Target>(transientTargets)
        persistent.values.forEach { all.addAll(it) }
        val tex = IntArray(all.size) { all[it].tex }
        val fbo = IntArray(all.size) { all[it].fbo }
        GLES30.glDeleteFramebuffers(fbo.size, fbo, 0)
        GLES30.glDeleteTextures(tex.size, tex, 0)
        all.forEach { it.tex = 0; it.fbo = 0 }
        allocated = false
    }

    /** Zero all history (scene cut, first frame, surface re-creation). */
    fun clearHistory() {
        persistent.values.forEach { pair ->
            pair.forEach {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, it.fbo)
                GLES30.glViewport(0, 0, it.width, it.height)
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun createGl(t: Target) {
        val id = IntArray(1)
        GLES30.glGenTextures(1, id, 0)
        t.tex = id[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t.tex)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, t.width, t.height)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glGenFramebuffers(1, id, 0)
        t.fbo = id[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, t.fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, t.tex, 0
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "FBO ${t.tenants} ${t.width}x${t.height} incomplete: 0x${Integer.toHexString(status)}"
        }
        GLES30.glViewport(0, 0, t.width, t.height)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    }

    /** Human readable allocation table for logcat. */
    fun describe(): String = buildString {
        append("FboAliasPlan ${workW}x${workH}\n")
        var bytes = 0L
        for (t in transientTargets) {
            append("  L${t.level} ${t.width}x${t.height}  <- ${t.tenants.joinToString(" | ")}\n")
            bytes += t.width.toLong() * t.height * 8
        }
        for (p in Pers.values()) {
            val pair = persistent.getValue(p)
            append("  L${p.level} ${pair[0].width}x${pair[0].height}  persistent ${p.name} x2\n")
            bytes += 2L * pair[0].width * pair[0].height * 8
        }
        append("  total ~${bytes / (1024 * 1024)} MiB RGBA16F, ${transientTargets.size} transient + ${persistent.size * 2} persistent textures")
    }
}
