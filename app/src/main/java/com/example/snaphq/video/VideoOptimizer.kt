package com.example.snaphq

import com.example.snaphq.video.RadianceToneMath
import com.example.snaphq.video.temporalAlpha
import com.example.snaphq.video.TAU_CHROMA_SEC
import com.example.snaphq.video.TAU_LUMA_NOISY_SEC
import com.example.snaphq.video.TAU_TEXTURE_SEC
import com.example.snaphq.video.TAU_UNCERTAIN_SEC
import com.example.snaphq.video.quarterRadii
import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import com.example.snaphq.video.ConfigureLadder
import com.example.snaphq.video.EncoderPolicy
import com.example.snaphq.video.LevelSelector
import com.example.snaphq.video.FpsEstimator
import com.example.snaphq.video.Phase1BFlags
import com.example.snaphq.video.TemporalState
import com.example.snaphq.video.ShotCutTracker
import com.example.snaphq.video.TransferState
import com.example.snaphq.video.resolveTransferContract
import com.example.snaphq.video.hasTenBitOrHdrCodecProfile
import com.example.snaphq.video.isVerifiedEightBitCodecProfile
import com.example.snaphq.video.floorTo8
import com.example.snaphq.video.nominalSourceFps
import com.example.snaphq.video.ColorModelMath
import com.example.snaphq.video.VideoSceneProfile
import com.example.snaphq.video.VideoProfileAnalyzer

enum class ColorPreset {
    NATURAL,
    SNAPHD_VIVID
}

data class OptimizeOptions(
    val colorPreset: ColorPreset = ColorPreset.SNAPHD_VIVID,
    val phase1b: Phase1BFlags = Phase1BFlags(),
    val sceneProfile: VideoSceneProfile? = null
)

object VideoOptimizer {
    fun optimize(
        context: Context,
        sourceUri: Uri,
        options: OptimizeOptions = OptimizeOptions(),
        onProgress: (Int) -> Unit = {}
    ): Uri {
        return TranscodeSession(context, sourceUri, options, onProgress).execute()
    }
}

private object SpoofPublisher {
    fun publishToReadyFolder(
        context: Context,
        rawFile: File,
        displayName: String,
        dateTakenMs: Long
    ): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SnapHD")
                put(MediaStore.Video.Media.DATE_TAKEN, dateTakenMs)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create MediaStore entry")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(rawFile).use { input ->
                        input.copyTo(out)
                    }
                } ?: throw IllegalStateException("Failed to open output stream")

                val done = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                return uri
            } catch (e: Exception) {
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            } finally {
                try { if (rawFile.exists()) rawFile.delete() } catch (_: Exception) {}
            }
        } else {
            @Suppress("DEPRECATION")
            val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            val outDir = File(moviesDir, "SnapHD").apply { if (!exists()) mkdirs() }
            val outFile = File(outDir, displayName)
            try {
                FileInputStream(rawFile).use { input ->
                    FileOutputStream(outFile).use { out ->
                        input.copyTo(out)
                    }
                }
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(outFile.absolutePath),
                    arrayOf("video/mp4"),
                    null
                )
                return Uri.fromFile(outFile)
            } finally {
                try { if (rawFile.exists()) rawFile.delete() } catch (_: Exception) {}
            }
        }
    }
}

private data class StreamStats(
    val firstPtsUs: Long,
    val stepUs: Double,
    val srcFps: Double,
    val gridClean: Boolean,
    val pBitsP75: Double,
    val syncTimesUs: LongArray = LongArray(0)
)

private object StreamScan {
    private data class FrameSample(val ptsUs: Long, val bits: Double, val isSync: Boolean)

    fun run(context: Context, uri: Uri, videoTrack: Int): StreamStats? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            extractor.selectTrack(videoTrack)
            val samples = ArrayList<FrameSample>(FpsEstimator.MAX_N + 8)
            val syncPtsList = ArrayList<Long>()
            var minPtsUs = Long.MAX_VALUE
            var maxPtsUs = Long.MIN_VALUE
            var extraSamples = 0

            while (true) {
                val pts = extractor.sampleTime
                if (pts < 0L) break
                val size = extractor.sampleSize
                val flags = extractor.sampleFlags
                val isSync = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                val bits = if (size > 0L) size * 8.0 else 0.0
                samples.add(FrameSample(pts, bits, isSync))
                if (isSync) syncPtsList.add(pts)
                if (pts < minPtsUs) minPtsUs = pts
                if (pts > maxPtsUs) maxPtsUs = pts
                val reachedBound = samples.size >= FpsEstimator.MAX_N ||
                    (samples.size >= 5 && maxPtsUs - minPtsUs >= FpsEstimator.MAX_SPAN_US)
                if (reachedBound) extraSamples++
                if (extraSamples >= 8) {
                    break
                }
                if (!extractor.advance()) break
            }

            if (samples.size < 5) return null
            val estimate = FpsEstimator.estimate(samples.map { it.ptsUs }) ?: return null
            val bitSamples = samples.filter { !it.isSync && it.bits > 0.0 }.ifEmpty {
                samples.filter { it.bits > 0.0 }
            }.map { it.bits }.sorted()
            val pBitsP75 = if (bitSamples.isEmpty()) 0.0 else
                bitSamples[((bitSamples.size - 1) * 0.75).toInt()]

            StreamStats(
                firstPtsUs = samples.minOf { it.ptsUs },
                stepUs = estimate.stepUs.coerceAtLeast(1_000.0),
                srcFps = estimate.fps,
                gridClean = estimate.gridClean,
                pBitsP75 = pBitsP75,
                syncTimesUs = syncPtsList.distinct().sorted().toLongArray()
            )
        } catch (_: Exception) {
            null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }
}
private class TemporalProbe(private val size: Int, private val detectCuts: Boolean = false) {
    data class Result(
        val luma: Double,
        val rho: Double,
        val motion: Double,
        val sadMedian: Float
    )

    private var prevLuma: FloatArray? = null
    private var lumaSum = 0.0
    private var frameCount = 0
    private val sads = ArrayList<Float>()
    private companion object {
        const val CUT_SCORE_THRESHOLD = 0.18f
    }
    private val cutTracker = if (detectCuts) ShotCutTracker(requiredPersistFrames = 2) else null
    private var lastStableLuma: FloatArray? = null
    private var candidatePtsUs: Long? = null
    private val cutPts = if (detectCuts) ArrayList<Long>() else null

    fun confirmedCutPtsUs(): List<Long> = cutPts?.toList() ?: emptyList()

    fun push(rgba: ByteArray, ptsUs: Long = -1L) {
        val pixels = size * size
        if (rgba.size < pixels * 4) return
        val curr = FloatArray(pixels)
        var frameLumaSum = 0.0
        if (detectCuts) {
            for (i in 0 until pixels) {
                val base = i * 4
                val r = (rgba[base].toInt() and 0xFF) / 255.0f
                val g = (rgba[base + 1].toInt() and 0xFF) / 255.0f
                val b = (rgba[base + 2].toInt() and 0xFF) / 255.0f
                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                curr[i] = y
                frameLumaSum += y
            }
        } else {
            for (i in 0 until pixels) {
                val y = (rgba[i * 4].toInt() and 0xFF) / 255.0f
                curr[i] = y
                frameLumaSum += y
            }
        }
        if (detectCuts) {
            val stable = lastStableLuma
            if (stable == null) {
                lastStableLuma = curr.copyOf()
            } else if (ptsUs >= 0L) {
                var cutDiff = 0.0
                for (i in 0 until pixels) cutDiff += abs(curr[i] - stable[i])
                val cutScore = (cutDiff / pixels.toDouble()).toFloat().coerceIn(0f, 1f)
                val tracker = requireNotNull(cutTracker) { "Cut detection enabled without a ShotCutTracker" }
                if (cutScore >= CUT_SCORE_THRESHOLD) {
                    if (candidatePtsUs == null) candidatePtsUs = ptsUs
                    if (tracker.update(cutScore, CUT_SCORE_THRESHOLD)) {
                        val firstCandidatePts = requireNotNull(candidatePtsUs) { "Confirmed cut has no candidate presentation timestamp" }
                        val cuts = requireNotNull(cutPts) { "Cut detection enabled without a cut timestamp collection" }
                        if (firstCandidatePts !in cuts) {
                            cuts.add(firstCandidatePts)
                            cuts.sort()
                        }
                        lastStableLuma = curr.copyOf()
                        candidatePtsUs = null
                        tracker.reset()
                    }
                } else {
                    tracker.update(cutScore, CUT_SCORE_THRESHOLD)
                    candidatePtsUs = null
                    lastStableLuma = curr.copyOf()
                }
            } else {
                requireNotNull(cutTracker) { "Cut detection enabled without a ShotCutTracker" }.reset()
                candidatePtsUs = null
                lastStableLuma = curr.copyOf()
            }
        }
        lumaSum += frameLumaSum / pixels.toDouble()
        frameCount++

        val prev = prevLuma
        if (prev != null) {
            var diffSum = 0.0
            for (i in 0 until pixels) {
                diffSum += abs(curr[i] - prev[i])
            }
            sads.add((diffSum / pixels.toDouble()).toFloat())
        }
        prevLuma = curr
    }

    fun result(): Result {
        if (frameCount == 0) {
            return Result(luma = 0.5, rho = 0.75, motion = 0.5, sadMedian = 0.02f)
        }
        val avgLuma = (lumaSum / frameCount.toDouble()).coerceIn(0.0, 1.0)
        if (sads.isEmpty()) {
            return Result(luma = avgLuma, rho = 0.75, motion = 0.5, sadMedian = 0.02f)
        }
        val sorted = sads.sorted()
        val med = sorted[sorted.size / 2]
        val motion = (med / 0.08).coerceIn(0.0, 1.0)
        val rho = (1.0 - 0.45 * motion).coerceIn(0.5, 1.0)
        return Result(
            luma = avgLuma,
            rho = rho,
            motion = motion,
            sadMedian = med
        )
    }
}

private object FpsAuto {
    const val TARGET_BPS = 5_800_000.0
    private const val DARK_LUMA = 0.22
    private const val DARK_MAX_BIAS = 0.45
    private const val RES_EXP = 0.85
    private const val QUALITY_RELAX = 0.85
    private const val QP_PER_DOUBLE = 6.0
    private const val DROP_MIN_QP = 1.5
    private const val JUDDER_QP_MOT = 4.5

    fun codecFactorFor(mime: String?): Double {
        val m = mime?.lowercase(Locale.ROOT) ?: return 1.0
        return when {
            m.contains("av01") || m.contains("av1") -> 0.60
            m.contains("hevc") || m.contains("h265") -> 0.68
            m.contains("vp9") -> 0.72
            else -> 1.0
        }
    }

    fun decide(
        stats: StreamStats,
        srcW: Int,
        srcH: Int,
        outW: Int,
        outH: Int,
        codecFactor: Double,
        probe: TemporalProbe.Result,
        targetBps: Double = TARGET_BPS
    ): Int {
        if (stats.srcFps < 50.0) return 30
        if (!stats.gridClean) return 60

        val budget60 = targetBps / 60.0
        val budget30 = targetBps / 30.0

        val dark = if (probe.luma < DARK_LUMA) {
            1.0 + (DARK_LUMA - probe.luma) / DARK_LUMA * DARK_MAX_BIAS
        } else {
            1.0
        }
        val outPixels = (outW.toDouble() * outH.toDouble()).coerceAtLeast(1.0)
        val srcPixels = (srcW.toDouble() * srcH.toDouble()).coerceAtLeast(1.0)
        val need60 = stats.pBitsP75 * codecFactor *
            (outPixels / srcPixels).pow(RES_EXP) *
            QUALITY_RELAX * dark

        val rho = probe.rho.coerceIn(0.5, 1.0)
        val need30 = need60 / rho

        val d60 = need60 / budget60
        val d30 = need30 / budget30
        val qp60 = QP_PER_DOUBLE * ln(max(d60, 1.0)) / ln(2.0)
        val qp30 = QP_PER_DOUBLE * ln(max(d30, 1.0)) / ln(2.0)
        val gain = qp60 - qp30

        val judderCost = DROP_MIN_QP + JUDDER_QP_MOT * probe.motion
        return if (gain > judderCost) 30 else 60
    }
}

private class FrameGrid2to1(
    private val basePtsUs: Long,
    private val stepUs: Double,
    private val phase: Int = 0
) {
    class Out(val keep: Boolean, val outPtsUs: Long)

    private var lastSlot = Long.MIN_VALUE

    fun map(srcPtsUs: Long): Out {
        val n = Math.round((srcPtsUs - basePtsUs) / stepUs)
        val e = n - phase
        if (e < 0) return Out(false, -1L)
        val slot = Math.floorDiv(e, 2L)
        if (slot <= lastSlot) return Out(false, -1L)
        lastSlot = slot
        return Out(true, (slot * 2.0 * stepUs).toLong())
    }
}

internal data class AliasPass(val id: String, val reads: List<String>, val write: String)

internal fun buildPreGradeTemporalPasses(
    legacyPasses: List<AliasPass>,
    temporalSeeds: List<AliasPass>,
    useWiener: Boolean,
    finalAcutance: Boolean
): List<AliasPass> {
    val producerIds = if (useWiener) setOf("cvt", "wienerH", "wienerV") else setOf("cvt")
    val producers = legacyPasses.filter { it.id in producerIds }
    val excludedIds = producerIds + setOf("wienerH", "wienerV", "post0")
    val downstream = legacyPasses.filter { it.id !in excludedIds }
        .map { pass ->
            pass.copy(reads = pass.reads.map { if (it == "G0" || it == "G0W") "ping0" else it })
        }
    return producers + temporalSeeds + downstream + if (finalAcutance) {
        listOf(AliasPass("finalAcutance", listOf("work"), "acutOut"))
    } else emptyList()
}

internal class V8FboAliasPlan private constructor(
    val slotOf: Map<String, Int>,
    val slotDims: List<IntArray>,
    val slotLinear: BooleanArray
) {
    companion object {
        fun build(
            passes: List<AliasPass>,
            dims: Map<String, IntArray>,
            pinned: Set<String> = emptySet(),
            linearSlots: Set<String> = emptySet()
        ): V8FboAliasPlan {
            val first = HashMap<String, Int>()
            val last = HashMap<String, Int>()
            passes.forEachIndexed { i, p ->
                require(p.write !in p.reads) { "feedback loop in pass " + p.id }
                if (p.write in dims) {
                    first.putIfAbsent(p.write, i)
                    last[p.write] = maxOf(last[p.write] ?: i, i)
                }
                for (r in p.reads) {
                    if (r in dims) last[r] = maxOf(last[r] ?: i, i)
                }
            }
            for (p in pinned) {
                if (p in dims) {
                    first.putIfAbsent(p, 0)
                    last[p] = Int.MAX_VALUE
                }
            }

            for (pass in passes) {
                for (read in pass.reads) {
                    require(read !in dims || read in first) {
                        "V8 FBO alias pass '${pass.id}' reads '$read' without a planned producer"
                    }
                }
            }
            val order = first.keys.sortedWith(
                compareBy<String>(
                    { requireNotNull(first[it]) { "V8 FBO alias plan has no first-use index for '$it'" } },
                    {
                        val d = requireNotNull(dims[it]) { "V8 FBO alias plan has no dimensions for '$it'" }
                        d[0] * d[1]
                    }
                )
            )
            val slotLast = ArrayList<Int>()
            val slotDims = ArrayList<IntArray>()
            val slotLinear = ArrayList<Boolean>()
            val slotOf = HashMap<String, Int>()

            for (name in order) {
                val d = requireNotNull(dims[name]) { "V8 FBO alias plan has no dimensions for '$name'" }
                val f = requireNotNull(first[name]) { "V8 FBO alias plan has no first-use index for '$name'" }
                var best = -1
                for (s in slotDims.indices) {
                    if (slotDims[s][0] != d[0] || slotDims[s][1] != d[1]) continue
                    if (slotLinear[s] != (name in linearSlots)) continue
                    if (slotLast[s] >= f) continue
                    if (best < 0 || slotLast[s] > slotLast[best]) best = s
                }
                if (best < 0) {
                    best = slotDims.size
                    slotDims += d
                    slotLinear += (name in linearSlots)
                    slotLast += -1
                }
                slotLast[best] = requireNotNull(last[name]) { "V8 FBO alias plan has no last-use index for '$name'" }
                slotOf[name] = best
            }
            return V8FboAliasPlan(slotOf, slotDims, BooleanArray(slotLinear.size) { slotLinear[it] })
        }
    }
}

private class FboPool(private val plan: V8FboAliasPlan) {
    private val n = plan.slotDims.size
    private val tex = IntArray(n)
    private val fbo = IntArray(n)
    private val discard = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)
    private var created = false

    fun create() {
        if (n == 0) return
        GLES30.glGenTextures(n, tex, 0)
        GLES30.glGenFramebuffers(n, fbo, 0)
        for (s in 0 until n) {
            val w = plan.slotDims[s][0]
            val h = plan.slotDims[s][1]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[s])
            val filter = if (plan.slotLinear[s]) GLES30.GL_LINEAR else GLES30.GL_NEAREST
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0,
                GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[s])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, tex[s], 0
            )
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw RuntimeException("RGBA16F FBO incomplete for ${w}x${h}")
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        created = true
    }

    private fun slotFor(name: String): Int =
        plan.slotOf[name] ?: throw IllegalStateException(
            "V8 FBO alias plan has no slot for '$name'; allocated=${plan.slotOf.keys.sorted()}"
        )

    fun texOf(name: String): Int = tex[slotFor(name)]

    fun beginWrite(name: String) {
        val s = slotFor(name)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[s])
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, discard, 0)
        GLES30.glViewport(0, 0, plan.slotDims[s][0], plan.slotDims[s][1])
    }

    fun release() {
        if (!created) return
        try { GLES30.glDeleteFramebuffers(n, fbo, 0) } catch (_: Exception) {}
        try { GLES30.glDeleteTextures(n, tex, 0) } catch (_: Exception) {}
        created = false
    }
}

private val COLOR_VERTEX_SHADER = """
#version 300 es
uniform mat4 uMvpMatrix;
uniform mat4 uTexMatrix;
in vec4 aPosition;
in vec4 aTextureCoord;
out vec2 vTextureCoord;
void main() {
    gl_Position = uMvpMatrix * aPosition;
    vTextureCoord = (uTexMatrix * aTextureCoord).xy;
}
""".trimIndent()

private val SCREEN_VERTEX_SHADER = """
#version 300 es
in vec4 aPosition;
in vec4 aTextureCoord;
out vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = aTextureCoord.xy;
}
""".trimIndent()

private val TEMPORAL_PROBE_SHADER = """
#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
in vec2 vTexCoord;
out vec4 o;
void main() {
    vec2 uv = (uTexMatrix * vec4(vTexCoord, 0.0, 1.0)).xy;
    vec3 c = texture(uTex, clamp(uv, 0.0, 1.0)).rgb;
    float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
    o = vec4(y, y, y, 1.0);
}
""".trimIndent()

private val PRE_SDR_FRAGMENT_SHADER = """
#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;

in vec2 vTextureCoord;
out vec4 fragColor;

uniform samplerExternalOES sTexture;
uniform sampler2D uHoldTex;
uniform int uHdrType;
uniform int uUseBlend;
uniform vec2 uBlendTau;
uniform vec2 uTexelSize;
uniform float uDownRatio;
uniform vec2 uUvMin;
uniform vec2 uUvMax;
uniform int uOutGamma;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
const mat3 BT2020_TO_709 = mat3(
   1.6605, -0.1246, -0.0182,
  -0.5876,  1.1329, -0.1006,
  -0.0728, -0.0083,  1.1187);

vec3 bt709ToLinear(vec3 c) {
    c = max(c, vec3(0.0));
    vec3 lo = c / 4.5;
    vec3 hi = pow((c + 0.099) / 1.099, vec3(1.0 / 0.45));
    return mix(lo, hi, greaterThanEqual(c, vec3(0.081)));
}

vec3 pqToLinear709(vec3 e) {
    const float m1 = 0.1593017578125;
    const float m2 = 78.84375;
    const float c1 = 0.8359375;
    const float c2 = 18.8515625;
    const float c3 = 18.6875;
    vec3 p = pow(max(e, vec3(0.0)), vec3(1.0 / m2));
    vec3 num = max(p - vec3(c1), vec3(0.0));
    vec3 den = max(vec3(c2) - c3 * p, vec3(1e-5));
    vec3 nits = 10000.0 * pow(num / den, vec3(1.0 / m1));
    return BT2020_TO_709 * (nits / 203.0);
}

vec3 hlgToLinear709(vec3 e) {
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float c = 0.55991073;
    e = max(e, vec3(0.0));
    vec3 lo = e * e / 3.0;
    vec3 hi = (exp((e - vec3(c)) / a) + vec3(b)) / 12.0;
    vec3 s = mix(hi, lo, step(e, vec3(0.5)));
    float ys = dot(s, vec3(0.2627, 0.6780, 0.0593));
    vec3 nits = 1000.0 * pow(max(ys, 1e-4), 0.2) * s;
    return BT2020_TO_709 * (nits / 203.0);
}

float toneCurveC2(float x) {
    const float s = 0.85;
    const float m = 1.10;
    const float x0 = 0.10;
    const float y0 = 0.10 * (2.0 * 1.10 + 0.85) / 3.0;
    const float y1 = 0.80;
    const float x1 = x0 + (y1 - y0) / m;
    const float h = 0.96 - y1;
    x = max(x, 0.0);
    float a = (m - s) / x0;
    float xt = min(x, x0);
    float toe = xt * (s + xt * (a - a * xt / (3.0 * x0)));
    float u = max(m * (x - x1) / h, 0.0);
    float sh = h * u * inversesqrt(1.0 + u * u);
    float mid = y0 + m * (min(x, x1) - x0) + sh;
    return (x < x0) ? toe : mid;
}

float shoulderWeight(float x) {
    const float m = 1.10;
    const float x0 = 0.10;
    const float y0 = 0.10 * (2.0 * 1.10 + 0.85) / 3.0;
    const float x1 = x0 + (0.80 - y0) / m;
    const float h = 0.16;
    float u = max(m * (x - x1) / h, 0.0);
    float q = 1.0 + u * u;
    return 1.0 - 1.0 / (q * sqrt(q));
}

vec3 sampleExt(vec2 uv) {
    return texture(sTexture, clamp(uv, uUvMin, uUvMax)).rgb;
}

vec3 fetchLinearHdr(vec2 uv) {
    vec3 raw = sampleExt(uv);
    return (uHdrType == 1) ? pqToLinear709(raw) : hlgToLinear709(raw);
}

void main() {
    vec2 uv = clamp(vTextureCoord, uUvMin, uUvMax);
    vec3 outLin;
    if (uHdrType <= 0) {
        if (uDownRatio > 1.25) {
            vec2 o = uTexelSize * 0.5;
            outLin = (bt709ToLinear(sampleExt(uv + vec2(-o.x, -o.y)))
                    + bt709ToLinear(sampleExt(uv + vec2( o.x, -o.y)))
                    + bt709ToLinear(sampleExt(uv + vec2(-o.x,  o.y)))
                    + bt709ToLinear(sampleExt(uv + vec2( o.x,  o.y)))) * 0.25;
        } else {
            outLin = bt709ToLinear(sampleExt(uv));
        }
    } else {
        vec3 hdr;
        if (uDownRatio > 1.25) {
            vec2 o = uTexelSize * 0.5;
            hdr = (fetchLinearHdr(uv + vec2(-o.x, -o.y))
                 + fetchLinearHdr(uv + vec2( o.x, -o.y))
                 + fetchLinearHdr(uv + vec2(-o.x,  o.y))
                 + fetchLinearHdr(uv + vec2( o.x,  o.y))) * 0.25;
        } else {
            hdr = fetchLinearHdr(uv);
        }

        float L = max(dot(hdr, LUMA709), 1e-6);
        vec2 bd = uTexelSize * (uDownRatio > 1.25 ? 2.5 : 1.75);
        float B = (4.0 * L
                 + 2.0 * dot(fetchLinearHdr(uv + vec2( bd.x, 0.0)), LUMA709)
                 + 2.0 * dot(fetchLinearHdr(uv + vec2(-bd.x, 0.0)), LUMA709)
                 + 2.0 * dot(fetchLinearHdr(uv + vec2(0.0,  bd.y)), LUMA709)
                 + 2.0 * dot(fetchLinearHdr(uv + vec2(0.0, -bd.y)), LUMA709)) * (1.0 / 12.0);
        B = max(B, 1e-6);

        float TL = toneCurveC2(L);
        float TB = toneCurveC2(B);
        float w = shoulderWeight(min(L, B));
        float z = 8.0 * log2(L / B);
        float D = 0.90 * (1.0 - TB) * z * inversesqrt(1.0 + z * z);
        float Y = mix(TL, TB + D, w);

        vec3 o = hdr * (Y / L);
        o = mix(o, vec3(Y), 0.20 * w * w);
        float ySafe = max(Y, 0.0);
        float mx = max(o.r, max(o.g, o.b));
        float mn = min(o.r, min(o.g, o.b));
        float tHi = (mx > ySafe) ? (1.0 - ySafe) / max(mx - ySafe, 1e-5) : 1.0;
        float tLo = (mn < 0.0) ? ySafe / max(ySafe - mn, 1e-5) : 1.0;
        float t = clamp(min(tHi, tLo), 0.0, 1.0);
        outLin = mix(vec3(ySafe), o, t);
    }

    outLin = clamp(outLin, 0.0, 1.0);
    if (uUseBlend > 0) {
        ivec2 coord = ivec2(gl_FragCoord.xy);
        ivec2 maxH = textureSize(uHoldTex, 0) - 1;
        vec3 holdLin = texelFetch(uHoldTex, clamp(coord, ivec2(0), maxH), 0).rgb;
        float d = abs(sqrt(max(dot(outLin, LUMA709), 1e-5)) - sqrt(max(dot(holdLin, LUMA709), 1e-5)));
        float w = 0.5 * (1.0 - smoothstep(uBlendTau.x, uBlendTau.y, d));
        outLin = mix(outLin, holdLin, w);
    }
    if (uOutGamma > 0) {
        vec3 lo = 4.5 * outLin;
        vec3 hi = 1.099 * pow(max(outLin, vec3(0.0)), vec3(0.45)) - 0.099;
        outLin = mix(lo, hi, greaterThanEqual(outLin, vec3(0.018)));
    }
    fragColor = vec4(outLin, 1.0);
}
""".trimIndent()

private val WIENER_7TAP_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uSrcTex;
uniform sampler2D uOrigTex;
uniform ivec2 uAxis;
uniform int uUseLimit;
uniform int uDisableMeanBlur;
out vec4 fragColor;

const float W_C0 =  0.8988885;
const float W_C1 =  0.2579904;
const float W_C2 = -0.1414271;
const float W_C3 = -0.0660076;
const float W_ROOM_SOFT = 0.005;

vec3 limitDeltaWiener(vec3 delta, vec3 base) {
    vec3 room = mix(base, vec3(1.0) - base, greaterThanEqual(delta, vec3(0.0)));
    room = max(room, vec3(0.0)) + W_ROOM_SOFT;
    vec3 safe = max(room, vec3(1.0e-5));
    return sign(delta) * room * (1.0 - exp(-abs(delta) / safe));
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uSrcTex, 0) - 1;

    vec4 c0  = texelFetch(uSrcTex, clamp(coord,             ivec2(0), maxCoord), 0);
    vec3 cm1 = texelFetch(uSrcTex, clamp(coord -     uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cp1 = texelFetch(uSrcTex, clamp(coord +     uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cm2 = texelFetch(uSrcTex, clamp(coord - 2 * uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cp2 = texelFetch(uSrcTex, clamp(coord + 2 * uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cm3 = texelFetch(uSrcTex, clamp(coord - 3 * uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cp3 = texelFetch(uSrcTex, clamp(coord + 3 * uAxis, ivec2(0), maxCoord), 0).rgb;

    vec3 filtered = W_C0 * c0.rgb
                  + W_C1 * (cm1 + cp1)
                  + W_C2 * (cm2 + cp2)
                  + W_C3 * (cm3 + cp3);
    vec3 localMean = (c0.rgb + cm1 + cp1 + cm2 + cp2 + cm3 + cp3) * (1.0 / 7.0);
    float y0 = dot(c0.rgb, vec3(0.2126, 0.7152, 0.0722));
    float ym = dot(localMean, vec3(0.2126, 0.7152, 0.0722));
    float localVar = (abs(y0 - ym)
                    + abs(dot(cm1, vec3(0.2126, 0.7152, 0.0722)) - ym)
                    + abs(dot(cp1, vec3(0.2126, 0.7152, 0.0722)) - ym)
                    + abs(dot(cm2, vec3(0.2126, 0.7152, 0.0722)) - ym)
                    + abs(dot(cp2, vec3(0.2126, 0.7152, 0.0722)) - ym)
                    + abs(dot(cm3, vec3(0.2126, 0.7152, 0.0722)) - ym)
                    + abs(dot(cp3, vec3(0.2126, 0.7152, 0.0722)) - ym)) * (1.0 / 7.0);
    float lvNoise = 0.003 + 0.004 * sqrt(clamp(ym, 0.0, 1.0));
    float flatW   = 1.0 - smoothstep(lvNoise, 0.028, localVar);
    if (uDisableMeanBlur == 0) {
        filtered = mix(filtered, localMean, 0.45 * flatW);
    }

    if (uUseLimit > 0) {
        ivec2 maxOrig = textureSize(uOrigTex, 0) - 1;
        vec3 orig = clamp(texelFetch(uOrigTex, clamp(coord, ivec2(0), maxOrig), 0).rgb, 0.0, 1.0);
        filtered = clamp(orig + limitDeltaWiener(filtered - orig, orig), 0.0, 1.0);
    }

    fragColor = vec4(filtered, c0.a);
}
""".trimIndent()

private val PYR_REDUCE_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uSrcTex;
uniform ivec2 uAxis;
out vec4 fragColor;

void main() {
    ivec2 dstCoord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uSrcTex, 0) - 1;
    ivec2 base = dstCoord * (ivec2(1) + uAxis);

    vec4 c0 = texelFetch(uSrcTex, clamp(base - 2 * uAxis, ivec2(0), maxCoord), 0);
    vec4 c1 = texelFetch(uSrcTex, clamp(base -     uAxis, ivec2(0), maxCoord), 0);
    vec4 c2 = texelFetch(uSrcTex, clamp(base,             ivec2(0), maxCoord), 0);
    vec4 c3 = texelFetch(uSrcTex, clamp(base +     uAxis, ivec2(0), maxCoord), 0);
    vec4 c4 = texelFetch(uSrcTex, clamp(base + 2 * uAxis, ivec2(0), maxCoord), 0);

    fragColor = 0.0625 * (c0 + c4) + 0.25 * (c1 + c3) + 0.375 * c2;
}
""".trimIndent()

private val PYR_LAPLACIAN_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uFineTex;
uniform sampler2D uCoarseTex;
out vec4 fragColor;

vec4 expandPolyphase(sampler2D coarseTex, ivec2 dstCoord) {
    ivec2 m = dstCoord >> 1;
    ivec2 p = dstCoord & 1;
    ivec2 maxC = textureSize(coarseTex, 0) - 1;

    vec3 wx = (p.x == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);
    vec3 wy = (p.y == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);

    vec4 acc = vec4(0.0);
    for (int ky = -1; ky <= 1; ++ky) {
        float wy_k = wy[ky + 1];
        if (wy_k == 0.0) continue;
        for (int kx = -1; kx <= 1; ++kx) {
            float wx_k = wx[kx + 1];
            if (wx_k == 0.0) continue;
            ivec2 sc = clamp(m + ivec2(kx, ky), ivec2(0), maxC);
            acc += (wx_k * wy_k) * texelFetch(coarseTex, sc, 0);
        }
    }
    return acc;
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxF = textureSize(uFineTex, 0) - 1;
    vec4 fine = texelFetch(uFineTex, clamp(coord, ivec2(0), maxF), 0);
    vec4 expanded = expandPolyphase(uCoarseTex, coord);
    fragColor = fine - expanded;
}
""".trimIndent()

private val PYR_RECON_BAND_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uLapTex;
uniform sampler2D uCoarseTex;
uniform sampler2D uL0Tex;
uniform sampler2D uG1Tex;

uniform float uGain;
uniform float uSigmaR;
uniform float uSaoLambda;
uniform float uSaoTau;
uniform float uNoiseFloor;
uniform float uHighClip;
uniform int uLevel;
uniform int uEoEnabled;
uniform int uThreshSpace;

out vec4 fragColor;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
const float K_JND_SCALE = 0.45;
const float K_EPS = 2.0e-4;
const float K_ROOM_SOFT = 0.02;
const float P3_FLAT_LO = 0.35;
const float P3_FLAT_HI = 1.40;
const float P3_CORE = 0.028;
const float P3_CORE_FLAT = 0.40;
const float P3_SAO_FLAT = 0.35;

float lumaPerc(vec3 linRgb) {
    return sqrt(max(dot(linRgb, LUMA709), 1e-5));
}

float jndLuma(float L) {
    L = clamp(L, 0.0, 1.0);
    float dark = 0.0667 * (1.0 - sqrt(L / 0.498)) + 0.0118;
    float bright = 0.0234 * (L - 0.498) + 0.0118;
    return mix(dark, bright, step(0.498, L));
}

float jndThreshold(float neighbourhoodLuma) {
    return K_JND_SCALE * jndLuma(neighbourhoodLuma);
}

float flatnessOf(float sigma, float T, float lo, float hi) {
    return 1.0 - smoothstep(lo * T, hi * T, sigma);
}

float deadZoneWeight(float mag, float T, float flatK) {
    float teff = T * max(flatK, 0.25) + K_EPS;
    return smoothstep(0.9 * teff, 2.4 * teff, mag);
}

float limitDelta(float delta, float base) {
    float room = (delta >= 0.0) ? (1.0 - base) : base;
    room = max(room, 0.0) + K_ROOM_SOFT;
    return sign(delta) * room * (1.0 - exp(-abs(delta) / room));
}

vec3 expandPolyphase(sampler2D tex, ivec2 dstCoord) {
    ivec2 m = dstCoord >> 1;
    ivec2 p = dstCoord & 1;
    ivec2 maxC = textureSize(tex, 0) - 1;
    vec3 wx = (p.x == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);
    vec3 wy = (p.y == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);

    vec3 acc = vec3(0.0);
    for (int ky = -1; ky <= 1; ++ky) {
        float wy_k = wy[ky + 1];
        if (wy_k == 0.0) continue;
        for (int kx = -1; kx <= 1; ++kx) {
            float wx_k = wx[kx + 1];
            if (wx_k == 0.0) continue;
            acc += (wx_k * wy_k) * texelFetch(tex, clamp(m + ivec2(kx, ky), ivec2(0), maxC), 0).rgb;
        }
    }
    return acc;
}

float eoCurvature(float c, float a, float b) {
    float dp = a - c;
    float dm = b - c;
    return (dp * dm > 0.0) ? (-sign(dp) * min(abs(dp), abs(dm))) : 0.0;
}

vec3 linearSrgbToOklab(vec3 c) {
    float l = dot(c, vec3(0.4122214708, 0.5363325363, 0.0514459929));
    float m = dot(c, vec3(0.2119034982, 0.6806995451, 0.1073969566));
    float s = dot(c, vec3(0.0883024619, 0.2817188376, 0.6299787005));
    l = (l == 0.0) ? 0.0 : sign(l) * pow(abs(l), 1.0 / 3.0);
    m = (m == 0.0) ? 0.0 : sign(m) * pow(abs(m), 1.0 / 3.0);
    s = (s == 0.0) ? 0.0 : sign(s) * pow(abs(s), 1.0 / 3.0);
    return vec3(
        0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
        1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
    );
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxL = textureSize(uLapTex, 0) - 1;
    vec4 lap = texelFetch(uLapTex, clamp(coord, ivec2(0), maxL), 0);
    float d = dot(lap.rgb, LUMA709);

    ivec2 g1Coord = (uLevel == 2) ? (coord << 1) : coord;
    ivec2 maxG1 = textureSize(uG1Tex, 0) - 1;

    vec3 g1CenterRgb = texelFetch(uG1Tex, clamp(g1Coord, ivec2(0), maxG1), 0).rgb;
    float yC = lumaPerc(g1CenterRgb);
    float yL = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2(-1,  0), ivec2(0), maxG1), 0).rgb);
    float yR = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 1,  0), ivec2(0), maxG1), 0).rgb);
    float yU = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 0, -1), ivec2(0), maxG1), 0).rgb);
    float yD = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 0,  1), ivec2(0), maxG1), 0).rgb);

    float meanY = (yC + yL + yR + yU + yD) * 0.2;
    vec4 dv = vec4(yL, yR, yU, yD) - meanY;
    float dc = yC - meanY;
    float sigma = sqrt((dot(dv, dv) + dc * dc) * 0.2);

    float T = max(jndThreshold(meanY), uNoiseFloor);
    float flatK = flatnessOf(sigma, T, P3_FLAT_LO, P3_FLAT_HI);

    ivec2 l0Coord = g1Coord << 1;
    ivec2 maxL0 = textureSize(uL0Tex, 0) - 1;
    float d0 = abs(dot(texelFetch(uL0Tex, clamp(l0Coord, ivec2(0), maxL0), 0).rgb, LUMA709));

    float bitThrottle = 1.0 / (1.0 + (d0 / max(uHighClip, 1e-5)) * (d0 / max(uHighClip, 1e-5)));
    float lumMask = smoothstep(0.02, 0.14, yC) * (1.0 - smoothstep(0.82, 0.98, yC));
    float rdoMask = bitThrottle * lumMask;

    float u = abs(d) / max(uSigmaR, 1e-5);
    float phi = (u < 1.0) ? (1.0 - u * u) * (1.0 - u * u) : 0.0;

    float dPerc;
    if (uThreshSpace != 0) {
        vec3 okCenter = linearSrgbToOklab(g1CenterRgb);
        vec3 okL = linearSrgbToOklab(texelFetch(uG1Tex, clamp(g1Coord + ivec2(-1, 0), ivec2(0), maxG1), 0).rgb);
        vec3 okR = linearSrgbToOklab(texelFetch(uG1Tex, clamp(g1Coord + ivec2(1, 0), ivec2(0), maxG1), 0).rgb);
        vec3 okU = linearSrgbToOklab(texelFetch(uG1Tex, clamp(g1Coord + ivec2(0, -1), ivec2(0), maxG1), 0).rgb);
        vec3 okD = linearSrgbToOklab(texelFetch(uG1Tex, clamp(g1Coord + ivec2(0, 1), ivec2(0), maxG1), 0).rgb);
        vec3 okMean = (okCenter + okL + okR + okU + okD) * 0.2;
        vec3 q0 = okCenter - okMean;
        vec3 q1 = okL - okMean;
        vec3 q2 = okR - okMean;
        vec3 q3 = okU - okMean;
        vec3 q4 = okD - okMean;
        float varL = (q0.x*q0.x + q1.x*q1.x + q2.x*q2.x + q3.x*q3.x + q4.x*q4.x) * 0.2;
        float varC = (q0.y*q0.y + q0.z*q0.z + q1.y*q1.y + q1.z*q1.z +
            q2.y*q2.y + q2.z*q2.z + q3.y*q3.y + q3.z*q3.z +
            q4.y*q4.y + q4.z*q4.z) * 0.2;
        dPerc = length(okCenter - okMean) / max(2.0 * sqrt(varL + varC), 0.05);
    } else {
        dPerc = abs(d) / max(2.0 * yC, 0.05);
    }
    float w = deadZoneWeight(dPerc, T, flatK);
    float shadowFineGate = smoothstep(0.18, 0.42, yC);
    float coreK = mix(P3_CORE, P3_CORE_FLAT, flatK);
    float g = mix(-coreK, uGain * rdoMask * phi * shadowFineGate, w);

    vec3 base = expandPolyphase(uCoarseTex, coord);
    vec3 lapC = lap.rgb - vec3(d);
    float cKeep = 1.0 - 0.60 * flatK * (1.0 - w)
                * (1.0 - smoothstep(0.012, 0.045, length(lapC)));
    vec3 recon = base + vec3(d) + lapC * cKeep;
    float yBase = clamp(dot(recon, LUMA709), 0.0, 1.0);
    float addLuma = limitDelta(d * g, yBase);

    if (uLevel == 1 && uSaoLambda > 0.0 && uEoEnabled != 0) {
        float yUL = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2(-1, -1), ivec2(0), maxG1), 0).rgb);
        float yDR = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 1,  1), ivec2(0), maxG1), 0).rgb);
        float yUR = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 1, -1), ivec2(0), maxG1), 0).rgb);
        float yDL = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2(-1,  1), ivec2(0), maxG1), 0).rgb);
        float k = 0.25 * (
            eoCurvature(yC, yL, yR) + eoCurvature(yC, yU, yD) +
            eoCurvature(yC, yUL, yDR) + eoCurvature(yC, yUR, yDL)
        );
        float isao = clamp(k, -uSaoTau, uSaoTau);
        float saoDelta = 2.0 * yC * uSaoLambda * rdoMask * mix(1.0, P3_SAO_FLAT, flatK) * isao;
        addLuma += limitDelta(saoDelta, clamp(yBase + addLuma, 0.0, 1.0));
    }

    vec3 outRgb = (yBase > 1.0e-4) ? (recon * ((yBase + addLuma) / yBase)) : (recon + vec3(addLuma));
    fragColor = vec4(outRgb, lap.a);
}
""".trimIndent()


private val GUIDED_BF_INIT_SHADER = """
#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uSrc;
const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
float srgbOetf(float y) {
    float v = clamp(y, 0.0, 1.0);
    return v <= 0.0031308 ? 12.92 * v : 1.055 * pow(v, 1.0 / 2.4) - 0.055;
}
void main() {
    vec3 c = texture(uSrc, vTexCoord).rgb;
    float P = srgbOetf(clamp(dot(c, LUMA709), 0.0, 1.0));
    fragColor = vec4(P, P * P, 0.0, 1.0);
}
""".trimIndent()

private val GUIDED_BF_BOX_SHADER = """
#version 300 es
precision highp float;
precision highp int;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uSrc;
uniform int uDir;
uniform int uRadius;
uniform int uSolveAB;
uniform float uEps;
void main() {
    ivec2 size = textureSize(uSrc, 0);
    int r = clamp(uRadius, 0, 32);
    vec2 texel = 1.0 / vec2(size);
    vec4 sum = vec4(0.0);
    float count = 0.0;
    for (int i = -32; i <= 32; ++i) {
        if (abs(i) > r) continue;
        vec2 offset = (uDir == 0)
            ? vec2(float(i) * texel.x, 0.0)
            : vec2(0.0, float(i) * texel.y);
        sum += texture(uSrc, clamp(vTexCoord + offset, vec2(0.0), vec2(1.0)));
        count += 1.0;
    }
    vec4 mean = sum / max(count, 1.0);
    if (uSolveAB == 1) {
        float variance = max(mean.y - mean.x * mean.x, 0.0);
        float a = variance / (variance + max(uEps, 1.0e-6));
        float b = mean.x * (1.0 - a);
        fragColor = vec4(a, b, 0.0, 1.0);
    } else {
        fragColor = vec4(mean.xy, 0.0, 1.0);
    }
}
""".trimIndent()

private val GUIDED_BF_COMBINE_SHADER = """
#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uM1;
uniform sampler2D uM2;
uniform sampler2D uM3;
void main() {
    vec2 m1 = texture(uM1, vTexCoord).xy;
    vec2 m2 = texture(uM2, vTexCoord).xy;
    vec2 m3 = texture(uM3, vTexCoord).xy;
    float aEff = 0.12 + 0.18 * m1.x - 0.06 * m2.x - 0.24 * m3.x;
    float bEff = 0.18 * m1.y - 0.06 * m2.y - 0.24 * m3.y;
    fragColor = vec4(aEff, bEff, 0.0, 1.0);
}
""".trimIndent()

private val CLARITY_GRADE_LEGACY_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uL0Tex;
uniform sampler2D uR1Tex;
uniform float uGain0;
uniform float uSigmaR0;
uniform float uNoiseFloor;
uniform float uMicroContrast;
uniform float uVibrancy;
uniform float uShadowLift;
uniform int uChromaSmoothEnabled;
uniform int uToneMode;
uniform float uToneLiftLambda;
uniform int uAppearanceMode;
uniform float uToneStrength;
uniform float uToneKnotsX[13];
uniform float uToneKnotsY[13];
uniform float uToneTangents[13];
uniform int uThreshSpace;
uniform int uBroadContrast;
uniform float uBroadStrength;
uniform sampler2D uBfEff;

const vec3  LUMA709       = vec3(0.2126, 0.7152, 0.0722);
const float K_JND_SCALE   = 0.45;
const float K_EPS         = 2.0e-4;
const float K_ROOM_SOFT   = 0.02;
const float P4_FLAT_LO    = 0.60;
const float P4_FLAT_HI    = 2.20;
const float P4_CORE       = 0.028;
const float P4_CORE_FLAT  = 0.50;
const float K_SHADOW_MC   = 0.10;
const float K_SCURVE      = 0.85;
const float K_PIVOT       = 0.45;
const float K_DETAIL_KNEE = 0.12;

const float K_MAX_DC      = 0.085;
const float K_HK_GAIN     = 0.20;
const float K_CHROMA_PRE  = 0.25;
const float RING_ROOM     = 0.015;

float linToGam(float x) {
    x = max(x, 0.0);
    return (x < 0.018) ? 4.5 * x : 1.099 * pow(x, 0.45) - 0.099;
}

float gamToLin(float v) {
    v = max(v, 0.0);
    return (v < 0.081) ? v / 4.5 : pow((v + 0.099) / 1.099, 1.0 / 0.45);
}

vec3 expandPolyphase(sampler2D tex, ivec2 dstCoord) {
    ivec2 m = dstCoord >> 1;
    ivec2 p = dstCoord & 1;
    ivec2 maxC = textureSize(tex, 0) - 1;
    vec3 wx = (p.x == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);
    vec3 wy = (p.y == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);

    vec3 acc = vec3(0.0);
    for (int ky = -1; ky <= 1; ++ky) {
        float wy_k = wy[ky + 1];
        if (wy_k == 0.0) continue;
        for (int kx = -1; kx <= 1; ++kx) {
            float wx_k = wx[kx + 1];
            if (wx_k == 0.0) continue;
            acc += (wx_k * wy_k) * texelFetch(tex, clamp(m + ivec2(kx, ky), ivec2(0), maxC), 0).rgb;
        }
    }
    return max(acc, vec3(0.0));
}

float jndLuma(float L) {
    L = clamp(L, 0.0, 1.0);
    float dark   = 0.0667 * (1.0 - sqrt(L / 0.498)) + 0.0118;
    float bright = 0.0234 * (L - 0.498) + 0.0118;
    return mix(dark, bright, step(0.498, L));
}

float jndThreshold(float neighbourhoodLuma) {
    return K_JND_SCALE * jndLuma(neighbourhoodLuma);
}

float flatnessOf(float sigma, float T, float lo, float hi) {
    return 1.0 - smoothstep(lo * T, hi * T, sigma);
}

float deadZoneWeight(float mag, float T, float flatK) {
    float teff = T * max(flatK, 0.25) + K_EPS;
    return smoothstep(0.9 * teff, 2.4 * teff, mag);
}

float limitDelta(float delta, float base) {
    float room = (delta >= 0.0) ? (1.0 - base) : base;
    room = max(room, 0.0) + K_ROOM_SOFT;
    return sign(delta) * room * (1.0 - exp(-abs(delta) / room));
}

float shadowWindow(float Lb) {
    return smoothstep(0.03, 0.12, Lb) * (1.0 - smoothstep(0.18, 0.45, Lb));
}

float srgbOetf(float y) {
    float v = clamp(y, 0.0, 1.0);
    return v <= 0.0031308 ? 12.92 * v : 1.055 * pow(v, 1.0 / 2.4) - 0.055;
}
float srgbEotf(float p) {
    float v = clamp(p, 0.0, 1.0);
    return v <= 0.04045 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4);
}
float tanhSafe(float x) {
    float e = exp(-2.0 * min(abs(x), 10.0));
    return sign(x) * (1.0 - e) / (1.0 + e);
}
float smoothCap(float d, float posCap, float negCap) {
    return (d >= 0.0)
        ? (posCap * tanhSafe(d / max(posCap, 1.0e-6)))
        : (negCap * tanhSafe(d / max(negCap, 1.0e-6)));
}
float evalToneSpline(float p) {
    float x = clamp(p, 0.0, 1.0);
    int i = 0;
    for (int j = 0; j < 12; ++j) { if (x > uToneKnotsX[j + 1]) i = j + 1; }
    i = min(i, 11);
    float h = uToneKnotsX[i + 1] - uToneKnotsX[i];
    float t = (x - uToneKnotsX[i]) / h;
    float t2 = t * t;
    float t3 = t2 * t;
    return clamp((2.0*t3 - 3.0*t2 + 1.0)*uToneKnotsY[i] +
        (t3 - 2.0*t2 + t)*h*uToneTangents[i] +
        (-2.0*t3 + 3.0*t2)*uToneKnotsY[i + 1] +
        (t3 - t2)*h*uToneTangents[i + 1], 0.0, 1.0);
}

float adaptiveLumaGrade(float L, float lumaBlur, float lumaFine, float sigma, float thresholdMag, float thresholdLuma) {
    float win       = shadowWindow(lumaBlur);
    float T         = max(jndThreshold(thresholdLuma), max(uNoiseFloor, thresholdMag));
    float flatK     = flatnessOf(sigma, T, P4_FLAT_LO, P4_FLAT_HI);
    float edgeGuard = 1.0 - 0.75 * smoothstep(min(0.5 * uSigmaR0, P4_FLAT_HI * T), max(1.5 * uSigmaR0, P4_FLAT_HI * T + 1.0e-4), sigma);

    float detailRaw = L - lumaBlur;
    float detail    = detailRaw / (1.0 + abs(detailRaw) / K_DETAIL_KNEE);
    float w         = deadZoneWeight(abs(detailRaw), T, flatK);

    float midMask   = 4.0 * L * (1.0 - L);
    float shadowDetailGate = smoothstep(0.10, 0.30, L);
    float mcGain    = (uMicroContrast * midMask + K_SHADOW_MC * win) * edgeGuard * shadowDetailGate;
    float g         = mix(-mix(P4_CORE, P4_CORE_FLAT, flatK), mcGain, w);

    float fine      = L - lumaFine;
    fine            = fine / (1.0 + abs(fine) / 0.04);
    float flatFineGate = mix(0.08, 1.0, 1.0 - flatK);
    float fineGain  = uGain0 * midMask * w * edgeGuard * flatFineGate * shadowDetailGate;

    float sCurve;
    float lift;
    float liftedL = L;
    if (uToneMode == 0) {
        sCurve = K_SCURVE * L * (1.0 - L) * (L - K_PIVOT);
        lift = uShadowLift * win * smoothstep(0.02, 0.07, L);
    } else if (uAppearanceMode == 1 && uToneMode == 2) {
        sCurve = 0.0;
        lift = 0.0;
        float y = gamToLin(L);
        if (y > 1.0e-6 && y < 1.0) {
            float a = clamp(uToneStrength, 0.4, 1.2);
            float p = srgbOetf(y);
            float pNew = clamp(p + a * (evalToneSpline(p) - p), 0.0, 1.0);
            liftedL = linToGam(srgbEotf(pNew));
        }
    } else {
        sCurve = 0.0;
        lift = 0.0;
        float _lam = clamp(uToneLiftLambda, 0.0, 1.0);
        float _om = 1.0 - L;
        liftedL = clamp(L + _lam * L * _om * _om, 0.0, 1.0);
    }
    float dY = detail * g + fine * fineGain + L * lift + sCurve;
    return clamp(liftedL + limitDelta(dY, L), 0.0, 1.0);
}

float cbrt1(float x) {
    return sign(x) * pow(abs(x), 1.0 / 3.0);
}

vec3 linearToOKLab(vec3 c) {
    float l = dot(c, vec3(0.4122214708, 0.5363325363, 0.0514459929));
    float m = dot(c, vec3(0.2119034982, 0.6806995451, 0.1073969566));
    float s = dot(c, vec3(0.0883024619, 0.2817188376, 0.6299787005));
    l = cbrt1(l); m = cbrt1(m); s = cbrt1(s);
    return vec3(
        0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
        1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
    );
}

vec3 okLabToLinear(vec3 c) {
    float l = c.x + 0.3963377774 * c.y + 0.2158037573 * c.z;
    float m = c.x - 0.1055613458 * c.y - 0.0638541728 * c.z;
    float s = c.x - 0.0894841775 * c.y - 1.2914855480 * c.z;
    l = l * l * l; m = m * m * m; s = s * s * s;
    return vec3(
         4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
        -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
        -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
    );
}

float hueDist(float h, float c) {
    float d = h - c;
    return atan(sin(d), cos(d));
}

float hueBump(float h, float centerDeg, float widthDeg) {
    float d = hueDist(h, radians(centerDeg)) / radians(widthDeg);
    return exp(-d * d);
}

float skinWeight(float L, float C, float h) {
    float hueW = hueBump(h, 50.0, 24.0);
    float cW   = smoothstep(0.025, 0.05, C) * (1.0 - smoothstep(0.10, 0.145, C));
    float lW   = smoothstep(0.34, 0.50, L) * (1.0 - smoothstep(0.93, 0.99, L));
    return hueW * cW * lW;
}

float yellowKeep(float L, float h) {
    float yb  = hueBump(h, 100.0, 30.0);
    float hiL = smoothstep(0.80, 0.94, L);
    return 1.0 - 0.60 * yb * hiL;
}

float hueGain(float h) {
    return 1.0
        + 0.16 * hueBump(h, 258.0, 40.0)
        + 0.10 * hueBump(h, 145.0, 35.0)
        + 0.06 * hueBump(h, 200.0, 25.0)
        - 0.14 * hueBump(h,  29.0, 18.0)
        - 0.12 * hueBump(h, 335.0, 22.0);
}

float hueCap(float h) {
    return 1.0
        - 0.30 * hueBump(h,  29.0, 22.0)
        - 0.20 * hueBump(h, 335.0, 25.0)
        - 0.10 * hueBump(h, 264.0, 25.0);
}

bool inGamut(vec3 c) {
    return all(greaterThanEqual(c, vec3(-0.0005))) && all(lessThanEqual(c, vec3(1.0005)));
}

vec3 gamutClipOKLab(vec3 lab) {
    lab.x = clamp(lab.x, 0.0, 1.0);
    vec3 rgb = okLabToLinear(lab);
    if (inGamut(rgb)) return rgb;
    float lo = 0.0, hi = 1.0;
    for (int i = 0; i < 8; i++) {
        float mid = 0.5 * (lo + hi);
        if (inGamut(okLabToLinear(vec3(lab.x, lab.yz * mid)))) lo = mid; else hi = mid;
    }
    return okLabToLinear(vec3(lab.x, lab.yz * lo));
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 max0  = textureSize(uL0Tex, 0) - 1;

    vec3 lap0 = texelFetch(uL0Tex, clamp(coord, ivec2(0), max0), 0).rgb;
    vec3 base = expandPolyphase(uR1Tex, coord);
    vec3 c0   = max(base + lap0, vec3(0.0));

    float Y  = dot(c0, LUMA709);
    float L  = linToGam(Y);
    float Lb = linToGam(dot(base, LUMA709));

    vec3 sR = max(expandPolyphase(uR1Tex, coord + ivec2( 1,  0)) + texelFetch(uL0Tex, clamp(coord + ivec2( 1,  0), ivec2(0), max0), 0).rgb, vec3(0.0));
    vec3 sL = max(expandPolyphase(uR1Tex, coord + ivec2(-1,  0)) + texelFetch(uL0Tex, clamp(coord + ivec2(-1,  0), ivec2(0), max0), 0).rgb, vec3(0.0));
    vec3 sD = max(expandPolyphase(uR1Tex, coord + ivec2( 0,  1)) + texelFetch(uL0Tex, clamp(coord + ivec2( 0,  1), ivec2(0), max0), 0).rgb, vec3(0.0));
    vec3 sU = max(expandPolyphase(uR1Tex, coord + ivec2( 0, -1)) + texelFetch(uL0Tex, clamp(coord + ivec2( 0, -1), ivec2(0), max0), 0).rgb, vec3(0.0));

    float n1 = linToGam(dot(sR, LUMA709));
    float n2 = linToGam(dot(sL, LUMA709));
    float n3 = linToGam(dot(sD, LUMA709));
    float n4 = linToGam(dot(sU, LUMA709));

    float lumaFine = 0.25 * (n1 + n2 + n3 + n4);
    float m5       = (L + n1 + n2 + n3 + n4) * 0.2;
    float v5       = (L*L + n1*n1 + n2*n2 + n3*n3 + n4*n4) * 0.2 - m5 * m5;
    float sigma = sqrt(max(v5, 0.0));
    float thresholdMag = 0.0;
    if (uThreshSpace != 0) {
        vec3 okCenter = linearToOKLab(c0);
        vec3 okR = linearToOKLab(sR);
        vec3 okL = linearToOKLab(sL);
        vec3 okD = linearToOKLab(sD);
        vec3 okU = linearToOKLab(sU);
        vec3 okMean = (okCenter + okR + okL + okD + okU) * 0.2;
        vec3 od0 = okCenter - okMean;
        vec3 od1 = okR - okMean;
        vec3 od2 = okL - okMean;
        vec3 od3 = okD - okMean;
        vec3 od4 = okU - okMean;
        float varL = (od0.x * od0.x + od1.x * od1.x + od2.x * od2.x + od3.x * od3.x + od4.x * od4.x) * 0.2;
        float varC = (od0.y * od0.y + od0.z * od0.z + od1.y * od1.y + od1.z * od1.z +
            od2.y * od2.y + od2.z * od2.z + od3.y * od3.y + od3.z * od3.z +
            od4.y * od4.y + od4.z * od4.z) * 0.2;
        thresholdMag = sqrt(varL + varC);
    }
    float Lg = adaptiveLumaGrade(L, Lb, lumaFine, sigma, thresholdMag, L);
    float ratio = clamp(gamToLin(Lg) / max(Y, 1.0e-4), 0.5, 3.0);
    if (uBroadContrast == 1 && Y > 1.0e-6 && Y < 1.0) {
        float P = srgbOetf(clamp(Y, 0.0, 1.0));
        vec2 broadAB = texture(uBfEff, vTexCoord).xy;
        float hiM = 1.0 - smoothstep(0.84, 0.98, P);
        float toeM = smoothstep(0.02, 0.10, P);
        float edgeM = 1.0 - smoothstep(0.10, 0.30, sigma);
        float M = hiM * toeM * edgeM;
        vec3 broadLab = linearToOKLab(c0);
        float broadC = length(broadLab.yz);
        float broadH = atan(broadLab.z, broadLab.y + 1.0e-7);
        float skinMask = skinWeight(broadLab.x, broadC, broadH);
        float highlightBlend = smoothstep(0.65, 0.88, P);
        float shadowBlend = 1.0 - smoothstep(0.10, 0.28, P);
        vec2 regionCaps = mix(vec2(0.040, 0.028), vec2(0.012, 0.006), shadowBlend);
        regionCaps = mix(regionCaps, vec2(0.008, 0.012), highlightBlend);
        regionCaps = mix(regionCaps, vec2(0.022, 0.012), skinMask);
        float dP = smoothCap((broadAB.x * P + broadAB.y) * M *
            clamp(uBroadStrength, 0.0, 2.0), regionCaps.x, regionCaps.y);
        float pNew = clamp(P + dP, 0.0, 1.0);
        ratio = clamp(ratio * (srgbEotf(pNew) / max(Y, 1.0e-6)), 0.5, 3.0);
    }

    vec3 mnN = min(min(sR, sL), min(sD, sU)) * ratio;
    vec3 mxN = max(max(sR, sL), max(sD, sU)) * ratio;
    vec3 rgbG  = clamp(c0 * ratio, max(mnN - RING_ROOM, vec3(0.0)), mxN + RING_ROOM);
    vec3 baseG = base * ratio;

    vec3 lab  = linearToOKLab(rgbG);
    vec3 labB = linearToOKLab(baseG);

    vec2  ab = lab.yz;
    float C  = length(ab);
    float h  = atan(ab.y, ab.x + 1.0e-7);

    float chromaEdge = length(ab - labB.yz);
    if (uChromaSmoothEnabled != 0) {
        float pre = K_CHROMA_PRE * smoothstep(0.04, 0.12, chromaEdge);
        float cTol = 0.010 + 0.025 * (1.0 - smoothstep(0.08, 0.50, lab.x));
        float cNoise = 0.80 * (1.0 - smoothstep(cTol, 3.0 * cTol, chromaEdge));
        ab = mix(ab, labB.yz, max(pre, cNoise));
    }
    C  = length(ab);
    h  = atan(ab.y, ab.x + 1.0e-7);

    float skin   = skinWeight(lab.x, C, h);
    float yk     = yellowKeep(lab.x, h);
    float skinK  = mix(1.0, 0.35, skin);
    float bleedG = 1.0 - 0.70 * smoothstep(0.03, 0.10, chromaEdge);
    float lMask  = smoothstep(0.10, 0.30, lab.x) * (1.0 - smoothstep(0.85, 0.97, lab.x));
    float vibM   = 1.0 - smoothstep(0.04, 0.22, C);

    float k    = uVibrancy * mix(0.30, 1.0, vibM) * lMask * skinK * yk * bleedG * hueGain(h);
    float capD = K_MAX_DC * hueCap(h) * mix(1.0, 0.45, skin);
    float safeCap = max(capD, 1.0e-5);
    float dC = C * max(k, -0.5);
    dC = sign(dC) * safeCap * (1.0 - exp(-abs(dC) / safeCap));

    float dh = -radians(3.0) * hueBump(h, 100.0, 30.0)
             - 0.08 * hueDist(h, radians(50.0)) * skin;
    float cs = cos(dh), sn = sin(dh);
    vec2 dir = ab / max(C, 1.0e-6);
    dir = vec2(cs * dir.x - sn * dir.y, sn * dir.x + cs * dir.y);

    float Cn = C + dC;
    float Ln = lab.x - K_HK_GAIN * dC;

    vec3 rgb = gamutClipOKLab(vec3(Ln, dir * Cn));
    fragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
}
""".trimIndent()



private val CLARITY_GRADE_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uL0Tex;
uniform sampler2D uR1Tex;
uniform float uGain0;
uniform float uSigmaR0;
uniform float uNoiseFloor;
uniform float uMicroContrast;
uniform float uVibrancy;
uniform float uShadowLift;
uniform int uChromaSmoothEnabled;
uniform int uToneMode;
uniform float uToneLiftLambda;
uniform int uAppearanceMode;
uniform float uToneStrength;
uniform float uToneKnotsX[13];
uniform float uToneKnotsY[13];
uniform float uToneTangents[13];
uniform int uThreshSpace;
uniform int uBroadContrast;
uniform float uBroadStrength;
uniform sampler2D uBfEff;
uniform int uTextureConfidenceV2;
uniform float uSigmaN;
uniform int uColorModelV2;

const vec3  LUMA709       = vec3(0.2126, 0.7152, 0.0722);
const float K_JND_SCALE   = 0.45;
const float K_EPS         = 2.0e-4;
const float K_ROOM_SOFT   = 0.02;
const float P4_FLAT_LO    = 0.60;
const float P4_FLAT_HI    = 2.20;
const float P4_CORE       = 0.028;
const float P4_CORE_FLAT  = 0.50;
const float K_SHADOW_MC   = 0.10;
const float K_SCURVE      = 0.85;
const float K_PIVOT       = 0.45;
const float K_DETAIL_KNEE = 0.12;

const float K_MAX_DC      = 0.085;
const float K_HK_GAIN     = 0.20;
const float K_CHROMA_PRE  = 0.25;
const float RING_ROOM     = 0.015;

float linToGam(float x) {
    x = max(x, 0.0);
    return (x < 0.018) ? 4.5 * x : 1.099 * pow(x, 0.45) - 0.099;
}

float gamToLin(float v) {
    v = max(v, 0.0);
    return (v < 0.081) ? v / 4.5 : pow((v + 0.099) / 1.099, 1.0 / 0.45);
}

vec3 expandPolyphase(sampler2D tex, ivec2 dstCoord) {
    ivec2 m = dstCoord >> 1;
    ivec2 p = dstCoord & 1;
    ivec2 maxC = textureSize(tex, 0) - 1;
    vec3 wx = (p.x == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);
    vec3 wy = (p.y == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);

    vec3 acc = vec3(0.0);
    for (int ky = -1; ky <= 1; ++ky) {
        float wy_k = wy[ky + 1];
        if (wy_k == 0.0) continue;
        for (int kx = -1; kx <= 1; ++kx) {
            float wx_k = wx[kx + 1];
            if (wx_k == 0.0) continue;
            acc += (wx_k * wy_k) * texelFetch(tex, clamp(m + ivec2(kx, ky), ivec2(0), maxC), 0).rgb;
        }
    }
    return max(acc, vec3(0.0));
}

float jndLuma(float L) {
    L = clamp(L, 0.0, 1.0);
    float dark   = 0.0667 * (1.0 - sqrt(L / 0.498)) + 0.0118;
    float bright = 0.0234 * (L - 0.498) + 0.0118;
    return mix(dark, bright, step(0.498, L));
}

float jndThreshold(float neighbourhoodLuma) {
    return K_JND_SCALE * jndLuma(neighbourhoodLuma);
}

float flatnessOf(float sigma, float T, float lo, float hi) {
    return 1.0 - smoothstep(lo * T, hi * T, sigma);
}

float deadZoneWeight(float mag, float T, float flatK) {
    float teff = T * max(flatK, 0.25) + K_EPS;
    return smoothstep(0.9 * teff, 2.4 * teff, mag);
}

float limitDelta(float delta, float base) {
    float room = (delta >= 0.0) ? (1.0 - base) : base;
    room = max(room, 0.0) + K_ROOM_SOFT;
    return sign(delta) * room * (1.0 - exp(-abs(delta) / room));
}

float shadowWindow(float Lb) {
    return smoothstep(0.03, 0.12, Lb) * (1.0 - smoothstep(0.18, 0.45, Lb));
}

float srgbOetf(float y) {
    float v = clamp(y, 0.0, 1.0);
    return v <= 0.0031308 ? 12.92 * v : 1.055 * pow(v, 1.0 / 2.4) - 0.055;
}
float srgbEotf(float p) {
    float v = clamp(p, 0.0, 1.0);
    return v <= 0.04045 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4);
}
float tanhSafe(float x) {
    float e = exp(-2.0 * min(abs(x), 10.0));
    return sign(x) * (1.0 - e) / (1.0 + e);
}
float smoothCap(float d, float posCap, float negCap) {
    return (d >= 0.0)
        ? (posCap * tanhSafe(d / max(posCap, 1.0e-6)))
        : (negCap * tanhSafe(d / max(negCap, 1.0e-6)));
}
float evalToneSpline(float p) {
    float x = clamp(p, 0.0, 1.0);
    int i = 0;
    for (int j = 0; j < 12; ++j) { if (x > uToneKnotsX[j + 1]) i = j + 1; }
    i = min(i, 11);
    float h = uToneKnotsX[i + 1] - uToneKnotsX[i];
    float t = (x - uToneKnotsX[i]) / h;
    float t2 = t * t;
    float t3 = t2 * t;
    return clamp((2.0*t3 - 3.0*t2 + 1.0)*uToneKnotsY[i] +
        (t3 - 2.0*t2 + t)*h*uToneTangents[i] +
        (-2.0*t3 + 3.0*t2)*uToneKnotsY[i + 1] +
        (t3 - t2)*h*uToneTangents[i + 1], 0.0, 1.0);
}

float adaptiveLumaGrade(float L, float lumaBlur, float lumaFine, float sigma, float thresholdMag, float thresholdLuma) {
    float win       = shadowWindow(lumaBlur);
    float T         = max(jndThreshold(thresholdLuma), max(uNoiseFloor, thresholdMag));
    float flatK     = flatnessOf(sigma, T, P4_FLAT_LO, P4_FLAT_HI);
    float edgeGuard = 1.0 - 0.75 * smoothstep(min(0.5 * uSigmaR0, P4_FLAT_HI * T), max(1.5 * uSigmaR0, P4_FLAT_HI * T + 1.0e-4), sigma);

    float detailRaw = L - lumaBlur;
    float detail    = detailRaw / (1.0 + abs(detailRaw) / K_DETAIL_KNEE);
    float w         = deadZoneWeight(abs(detailRaw), T, flatK);

    float midMask   = 4.0 * L * (1.0 - L);
    float legacyShadowDetailGate = smoothstep(0.10, 0.30, L);
    float textureSNR = smoothstep(0.8, 3.0, sigma / (max(uSigmaN, 0.0) + 1.0e-4));
    float shadowDetailGate = (uTextureConfidenceV2 == 1)
        ? max(legacyShadowDetailGate, textureSNR) : legacyShadowDetailGate;
    float mcGain    = (uMicroContrast * midMask + K_SHADOW_MC * win) * edgeGuard * shadowDetailGate;
    float g         = mix(-mix(P4_CORE, P4_CORE_FLAT, flatK), mcGain, w);

    float fine      = L - lumaFine;
    fine            = fine / (1.0 + abs(fine) / 0.04);
    float flatFineGate = mix(0.08, 1.0, 1.0 - flatK);
    float fineGain  = uGain0 * midMask * w * edgeGuard * flatFineGate * shadowDetailGate;

    float sCurve;
    float lift;
    float liftedL = L;
    if (uToneMode == 0) {
        sCurve = K_SCURVE * L * (1.0 - L) * (L - K_PIVOT);
        lift = uShadowLift * win * smoothstep(0.02, 0.07, L);
    } else if (uAppearanceMode == 1 && uToneMode == 2) {
        sCurve = 0.0;
        lift = 0.0;
        float y = gamToLin(L);
        if (y > 1.0e-6 && y < 1.0) {
            float a = clamp(uToneStrength, 0.4, 1.2);
            float p = srgbOetf(y);
            float pNew = clamp(p + a * (evalToneSpline(p) - p), 0.0, 1.0);
            liftedL = linToGam(srgbEotf(pNew));
        }
    } else {
        sCurve = 0.0;
        lift = 0.0;
        float _lam = clamp(uToneLiftLambda, 0.0, 1.0);
        float _om = 1.0 - L;
        liftedL = clamp(L + _lam * L * _om * _om, 0.0, 1.0);
    }
    float dY = detail * g + fine * fineGain + L * lift + sCurve;
    return clamp(liftedL + limitDelta(dY, L), 0.0, 1.0);
}

float cbrt1(float x) {
    return sign(x) * pow(abs(x), 1.0 / 3.0);
}

vec3 linearToOKLab(vec3 c) {
    float l = dot(c, vec3(0.4122214708, 0.5363325363, 0.0514459929));
    float m = dot(c, vec3(0.2119034982, 0.6806995451, 0.1073969566));
    float s = dot(c, vec3(0.0883024619, 0.2817188376, 0.6299787005));
    l = cbrt1(l); m = cbrt1(m); s = cbrt1(s);
    return vec3(
        0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
        1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
    );
}

vec3 okLabToLinear(vec3 c) {
    float l = c.x + 0.3963377774 * c.y + 0.2158037573 * c.z;
    float m = c.x - 0.1055613458 * c.y - 0.0638541728 * c.z;
    float s = c.x - 0.0894841775 * c.y - 1.2914855480 * c.z;
    l = l * l * l; m = m * m * m; s = s * s * s;
    return vec3(
         4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
        -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
        -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
    );
}

float hueDist(float h, float c) {
    float d = h - c;
    return atan(sin(d), cos(d));
}

float hueBump(float h, float centerDeg, float widthDeg) {
    float d = hueDist(h, radians(centerDeg)) / radians(widthDeg);
    return exp(-d * d);
}

float skinWeight(float L, float C, float h) {
    float hueW = hueBump(h, 50.0, 24.0);
    float cW   = smoothstep(0.025, 0.05, C) * (1.0 - smoothstep(0.10, 0.145, C));
    float lW   = smoothstep(0.34, 0.50, L) * (1.0 - smoothstep(0.93, 0.99, L));
    return hueW * cW * lW;
}

float yellowKeep(float L, float h) {
    float yb  = hueBump(h, 100.0, 30.0);
    float hiL = smoothstep(0.80, 0.94, L);
    return 1.0 - 0.60 * yb * hiL;
}

float hueGain(float h) {
    return 1.0
        + 0.16 * hueBump(h, 258.0, 40.0)
        + 0.10 * hueBump(h, 145.0, 35.0)
        + 0.06 * hueBump(h, 200.0, 25.0)
        - 0.14 * hueBump(h,  29.0, 18.0)
        - 0.12 * hueBump(h, 335.0, 22.0);
}

float hueCap(float h) {
    return 1.0
        - 0.30 * hueBump(h,  29.0, 22.0)
        - 0.20 * hueBump(h, 335.0, 25.0)
        - 0.10 * hueBump(h, 264.0, 25.0);
}

bool inGamut(vec3 c) {
    return all(greaterThanEqual(c, vec3(-0.0005))) && all(lessThanEqual(c, vec3(1.0005)));
}

vec3 gamutClipOKLab(vec3 lab) {
    lab.x = clamp(lab.x, 0.0, 1.0);
    vec3 rgb = okLabToLinear(lab);
    if (inGamut(rgb)) return rgb;
    float lo = 0.0, hi = 1.0;
    for (int i = 0; i < 8; i++) {
        float mid = 0.5 * (lo + hi);
        if (inGamut(okLabToLinear(vec3(lab.x, lab.yz * mid)))) lo = mid; else hi = mid;
    }
    return okLabToLinear(vec3(lab.x, lab.yz * lo));
}

bool inGamutStrict(vec3 c) {
    return all(greaterThanEqual(c, vec3(0.0))) && all(lessThanEqual(c, vec3(1.0)));
}

vec3 gamutClipOKLabStrict(vec3 lab) {
    lab.x = clamp(lab.x, 0.0, 1.0);
    vec3 rgb = okLabToLinear(lab);
    if (inGamutStrict(rgb)) return rgb;
    float lo = 0.0, hi = 1.0;
    for (int i = 0; i < 10; ++i) {
        float mid = 0.5 * (lo + hi);
        if (inGamutStrict(okLabToLinear(vec3(lab.x, lab.yz * mid)))) lo = mid; else hi = mid;
    }
    return okLabToLinear(vec3(lab.x, lab.yz * lo));
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 max0  = textureSize(uL0Tex, 0) - 1;

    vec3 lap0 = texelFetch(uL0Tex, clamp(coord, ivec2(0), max0), 0).rgb;
    vec3 base = expandPolyphase(uR1Tex, coord);
    vec3 c0   = max(base + lap0, vec3(0.0));

    float Y  = dot(c0, LUMA709);
    float L  = linToGam(Y);
    float Lb = linToGam(dot(base, LUMA709));

    vec3 sR = max(expandPolyphase(uR1Tex, coord + ivec2( 1,  0)) + texelFetch(uL0Tex, clamp(coord + ivec2( 1,  0), ivec2(0), max0), 0).rgb, vec3(0.0));
    vec3 sL = max(expandPolyphase(uR1Tex, coord + ivec2(-1,  0)) + texelFetch(uL0Tex, clamp(coord + ivec2(-1,  0), ivec2(0), max0), 0).rgb, vec3(0.0));
    vec3 sD = max(expandPolyphase(uR1Tex, coord + ivec2( 0,  1)) + texelFetch(uL0Tex, clamp(coord + ivec2( 0,  1), ivec2(0), max0), 0).rgb, vec3(0.0));
    vec3 sU = max(expandPolyphase(uR1Tex, coord + ivec2( 0, -1)) + texelFetch(uL0Tex, clamp(coord + ivec2( 0, -1), ivec2(0), max0), 0).rgb, vec3(0.0));

    float n1 = linToGam(dot(sR, LUMA709));
    float n2 = linToGam(dot(sL, LUMA709));
    float n3 = linToGam(dot(sD, LUMA709));
    float n4 = linToGam(dot(sU, LUMA709));

    float lumaFine = 0.25 * (n1 + n2 + n3 + n4);
    float m5       = (L + n1 + n2 + n3 + n4) * 0.2;
    float v5       = (L*L + n1*n1 + n2*n2 + n3*n3 + n4*n4) * 0.2 - m5 * m5;
    float sigma = sqrt(max(v5, 0.0));
    float thresholdMag = 0.0;
    if (uThreshSpace != 0) {
        vec3 okCenter = linearToOKLab(c0);
        vec3 okR = linearToOKLab(sR);
        vec3 okL = linearToOKLab(sL);
        vec3 okD = linearToOKLab(sD);
        vec3 okU = linearToOKLab(sU);
        vec3 okMean = (okCenter + okR + okL + okD + okU) * 0.2;
        vec3 od0 = okCenter - okMean;
        vec3 od1 = okR - okMean;
        vec3 od2 = okL - okMean;
        vec3 od3 = okD - okMean;
        vec3 od4 = okU - okMean;
        float varL = (od0.x * od0.x + od1.x * od1.x + od2.x * od2.x + od3.x * od3.x + od4.x * od4.x) * 0.2;
        float varC = (od0.y * od0.y + od0.z * od0.z + od1.y * od1.y + od1.z * od1.z +
            od2.y * od2.y + od2.z * od2.z + od3.y * od3.y + od3.z * od3.z +
            od4.y * od4.y + od4.z * od4.z) * 0.2;
        thresholdMag = sqrt(varL + varC);
    }
    float Lg = adaptiveLumaGrade(L, Lb, lumaFine, sigma, thresholdMag, L);
    float ratio = clamp(gamToLin(Lg) / max(Y, 1.0e-4), 0.5, 3.0);
    if (uBroadContrast == 1 && Y > 1.0e-6 && Y < 1.0) {
        float P = srgbOetf(clamp(Y, 0.0, 1.0));
        vec2 broadAB = texture(uBfEff, vTexCoord).xy;
        float hiM = 1.0 - smoothstep(0.84, 0.98, P);
        float toeM = smoothstep(0.02, 0.10, P);
        float edgeM = 1.0 - smoothstep(0.10, 0.30, sigma);
        float M = hiM * toeM * edgeM;
        vec3 broadLab = linearToOKLab(c0);
        float broadC = length(broadLab.yz);
        float broadH = atan(broadLab.z, broadLab.y + 1.0e-7);
        float skinMask = skinWeight(broadLab.x, broadC, broadH);
        float highlightBlend = smoothstep(0.65, 0.88, P);
        float shadowBlend = 1.0 - smoothstep(0.10, 0.28, P);
        vec2 regionCaps = mix(vec2(0.040, 0.028), vec2(0.012, 0.006), shadowBlend);
        regionCaps = mix(regionCaps, vec2(0.008, 0.012), highlightBlend);
        regionCaps = mix(regionCaps, vec2(0.022, 0.012), skinMask);
        float dP = smoothCap((broadAB.x * P + broadAB.y) * M *
            clamp(uBroadStrength, 0.0, 2.0), regionCaps.x, regionCaps.y);
        float pNew = clamp(P + dP, 0.0, 1.0);
        ratio = clamp(ratio * (srgbEotf(pNew) / max(Y, 1.0e-6)), 0.5, 3.0);
    }

    vec3 mnN = min(min(sR, sL), min(sD, sU)) * ratio;
    vec3 mxN = max(max(sR, sL), max(sD, sU)) * ratio;
    vec3 rgbG  = clamp(c0 * ratio, max(mnN - RING_ROOM, vec3(0.0)), mxN + RING_ROOM);
    vec3 baseG = base * ratio;

    vec3 lab  = linearToOKLab(rgbG);
    vec3 labB = linearToOKLab(baseG);

    vec2  ab = lab.yz;
    float C  = length(ab);
    float h  = atan(ab.y, ab.x + 1.0e-7);

    float chromaEdge = length(ab - labB.yz);
    if (uChromaSmoothEnabled != 0) {
        float pre = K_CHROMA_PRE * smoothstep(0.04, 0.12, chromaEdge);
        float cTol = 0.010 + 0.025 * (1.0 - smoothstep(0.08, 0.50, lab.x));
        float cNoise = 0.80 * (1.0 - smoothstep(cTol, 3.0 * cTol, chromaEdge));
        ab = mix(ab, labB.yz, max(pre, cNoise));
    }
    C  = length(ab);
    h  = atan(ab.y, ab.x + 1.0e-7);

    float skin   = skinWeight(lab.x, C, h);
    float yk     = yellowKeep(lab.x, h);
    float bleedG = 1.0 - 0.70 * smoothstep(0.03, 0.10, chromaEdge);
    float vibM   = 1.0 - smoothstep(0.04, 0.22, C);
    vec3 rgb;
    if (uColorModelV2 == 0) {
        float skinK  = mix(1.0, 0.35, skin);
        float lMask  = smoothstep(0.10, 0.30, lab.x) * (1.0 - smoothstep(0.85, 0.97, lab.x));
        float k    = uVibrancy * mix(0.30, 1.0, vibM) * lMask * skinK * yk * bleedG * hueGain(h);
        float capD = K_MAX_DC * hueCap(h) * mix(1.0, 0.45, skin);
        float safeCap = max(capD, 1.0e-5);
        float dC = C * max(k, -0.5);
        dC = sign(dC) * safeCap * (1.0 - exp(-abs(dC) / safeCap));
        float dh = -radians(3.0) * hueBump(h, 100.0, 30.0)
                 - 0.08 * hueDist(h, radians(50.0)) * skin;
        float cs = cos(dh), sn = sin(dh);
        vec2 dir = ab / max(C, 1.0e-6);
        dir = vec2(cs * dir.x - sn * dir.y, sn * dir.x + cs * dir.y);
        float Cn = C + dC;
        float Ln = lab.x - K_HK_GAIN * dC;
        rgb = gamutClipOKLab(vec3(Ln, dir * Cn));
    } else {
        float pLuma = srgbOetf(clamp(Y, 0.0, 1.0));
        float neutralGuard = 1.0 - smoothstep(0.008, 0.035, C);
        float hsGuard = smoothstep(0.03, 0.14, pLuma) * (1.0 - smoothstep(0.84, 0.97, pLuma));
        float skinK = mix(1.0, 0.05, skin);
        float k = uVibrancy * mix(0.30, 1.0, vibM) * hsGuard * skinK * yk * bleedG *
            (1.0 - 0.96 * neutralGuard) * hueGain(h);
        float capD = K_MAX_DC * hueCap(h) * mix(1.0, 0.15, skin);
        float safeCap = max(capD, 1.0e-5);
        float dC = C * max(k, -0.5);
        dC = sign(dC) * safeCap * (1.0 - exp(-abs(dC) / safeCap));
        float dh = (-radians(3.0) * hueBump(h, 100.0, 30.0)
                 - 0.08 * hueDist(h, radians(50.0)) * skin) * (1.0 - neutralGuard);
        float cs = cos(dh), sn = sin(dh);
        vec2 dir = ab / max(C, 1.0e-6);
        dir = vec2(cs * dir.x - sn * dir.y, sn * dir.x + cs * dir.y);
        float Cn = C + dC;
        float Ln = lab.x - K_HK_GAIN * dC;
        rgb = gamutClipOKLabStrict(vec3(Ln, dir * Cn));
    }
    fragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
}
""".trimIndent()

private val TEMPORAL_SSIM_LEGACY_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uCurrentFrame;
uniform sampler2D uHistoryFrame;
uniform float uMinAlpha;
uniform float uVarianceGamma;
uniform float uHistoryValid;
uniform int uMotionBlurEnabled;
uniform int uThreshSpace;

const vec3  LUMA709     = vec3(0.2126, 0.7152, 0.0722);
const float MAX_HALF    = 65000.0;

const float C1          = 0.0001;
const float C2          = 0.0030;

const float SSIM_LO     = 0.65;
const float SSIM_HI     = 0.92;
const float SAD_LO      = 0.022;
const float SAD_HI      = 0.075;
const float CSAD_LO     = 0.030;
const float CSAD_HI     = 0.100;

const float SIGMA_FLOOR = 0.004;
const float GAMMA_MOVE  = 0.80;
const float GAMMA_STILL = 1.30;

vec3 sanitize(vec3 c)     { return clamp(c, 0.0, MAX_HALF); }
vec3 toPerceptual(vec3 c) { return sqrt(max(c, vec3(0.0))); }
vec3 toLinear(vec3 p)     { p = max(p, vec3(0.0)); return p * p; }

vec3 rgbToYCoCg(vec3 c) {
    return vec3(
         0.25 * c.r + 0.5 * c.g + 0.25 * c.b,
         0.50 * c.r             - 0.50 * c.b,
        -0.25 * c.r + 0.5 * c.g - 0.25 * c.b
    );
}

vec3 yCoCgToRgb(vec3 ycc) {
    float tmp = ycc.x - ycc.z;
    return vec3(tmp + ycc.y, ycc.x + ycc.z, tmp - ycc.y);
}

vec3 linearSrgbToOklab(vec3 c) {
    float l = dot(c, vec3(0.4122214708, 0.5363325363, 0.0514459929));
    float m = dot(c, vec3(0.2119034982, 0.6806995451, 0.1073969566));
    float s = dot(c, vec3(0.0883024619, 0.2817188376, 0.6299787005));
    l = (l == 0.0) ? 0.0 : sign(l) * pow(abs(l), 1.0 / 3.0);
    m = (m == 0.0) ? 0.0 : sign(m) * pow(abs(m), 1.0 / 3.0);
    s = (s == 0.0) ? 0.0 : sign(s) * pow(abs(s), 1.0 / 3.0);
    return vec3(
        0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
        1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
    );
}

void main() {
    ivec2 coord    = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uCurrentFrame, 0) - 1;
    ivec2 c0       = clamp(coord, ivec2(0), maxCoord);

    vec3 currLin = sanitize(texelFetch(uCurrentFrame, c0, 0).rgb);
    if (uMotionBlurEnabled == 0) {
        fragColor = vec4(currLin, 1.0);
        return;
    }
    if (uHistoryValid < 0.5) {
        fragColor = vec4(currLin, 1.0);
        return;
    }
    vec3 histLin = sanitize(texelFetch(uHistoryFrame, c0, 0).rgb);

    vec3 pcC  = toPerceptual(currLin);
    vec3 phC  = toPerceptual(histLin);
    float lxC = dot(pcC, LUMA709);
    float lyC = dot(phC, LUMA709);
    vec3 yccC = rgbToYCoCg(pcC);

    float sX = 0.0, sY = 0.0, sXX = 0.0, sYY = 0.0, sXY = 0.0;
    float sad = 0.0, csad = 0.0;
    vec3 m1 = vec3(0.0);
    vec3 m2 = vec3(0.0);

    for (int j = -1; j <= 1; ++j) {
        for (int i = -1; i <= 1; ++i) {
            ivec2 sc = clamp(coord + ivec2(i, j), ivec2(0), maxCoord);
            vec3 pc = toPerceptual(sanitize(texelFetch(uCurrentFrame, sc, 0).rgb));
            vec3 ph = toPerceptual(sanitize(texelFetch(uHistoryFrame, sc, 0).rgb));

            float lx = dot(pc, LUMA709);
            float ly = dot(ph, LUMA709);
            float dx = lx - lxC;
            float dy = ly - lyC;

            sX  += dx;      sY  += dy;
            sXX += dx * dx; sYY += dy * dy;
            sXY += dx * dy;
            sad += abs(lx - ly);

            vec3 yc = rgbToYCoCg(pc);
            vec3 yh = rgbToYCoCg(ph);
            if (uThreshSpace != 0) {
                vec3 okCurr = linearSrgbToOklab(sanitize(texelFetch(uCurrentFrame, sc, 0).rgb));
                vec3 okHist = linearSrgbToOklab(sanitize(texelFetch(uHistoryFrame, sc, 0).rgb));
                csad += length(okCurr.yz - okHist.yz);
            } else {
                csad += length(yc.yz - yh.yz);
            }

            vec3 d = yc - yccC;
            m1 += d;
            m2 += d * d;
        }
    }

    const float invN = 1.0 / 9.0;
    float dMuX  = sX * invN;
    float dMuY  = sY * invN;
    float muX   = lxC + dMuX;
    float muY   = lyC + dMuY;
    float varX  = max(0.0, sXX * invN - dMuX * dMuX);
    float varY  = max(0.0, sYY * invN - dMuY * dMuY);
    float covXY = sXY * invN - dMuX * dMuY;
    sad  *= invN;
    csad *= invN;

    if (sad == 0.0 && csad == 0.0 && all(equal(currLin, histLin))) {
        fragColor = vec4(currLin, 1.0);
        return;
    }
    float dark = 1.0 - smoothstep(0.05, 0.35, muX);
    float nk   = 1.0 + dark;
    float c2e  = C2 * mix(1.0, 3.0, dark);

    float ssim = ((2.0 * muX * muY + C1) * (2.0 * covXY + c2e)) /
                 ((muX * muX + muY * muY + C1) * (varX + varY + c2e));

    float ssimW = smoothstep(SSIM_LO, SSIM_HI, ssim);
    float sadW  = 1.0 - smoothstep(SAD_LO * nk,  SAD_HI * nk,  sad);
    float chrW  = 1.0 - smoothstep(CSAD_LO * nk, CSAD_HI * nk, csad);
    float staticConf = min(ssimW, min(sadW, chrW));

    vec3 dMu    = m1 * invN;
    vec3 muC    = yccC + dMu;
    vec3 sigmaC = sqrt(max(vec3(0.0), m2 * invN - dMu * dMu));
    sigmaC = max(sigmaC, vec3(SIGMA_FLOOR));

    float gam    = uVarianceGamma * mix(GAMMA_MOVE, GAMMA_STILL, staticConf);
    vec3 boxMin  = muC - gam * sigmaC;
    vec3 boxMax  = muC + gam * sigmaC;

    vec3 histYCC        = clamp(rgbToYCoCg(phC), boxMin, boxMax);
    vec3 clippedHistLin = toLinear(yCoCgToRgb(histYCC));

    float alpha   = mix(1.0, uMinAlpha, staticConf);
    vec3 outColor = mix(clippedHistLin, currLin, alpha);

    vec3 nL = sanitize(texelFetch(uCurrentFrame, clamp(c0 + ivec2(-1, 0), ivec2(0), maxCoord), 0).rgb);
    vec3 nR = sanitize(texelFetch(uCurrentFrame, clamp(c0 + ivec2( 1, 0), ivec2(0), maxCoord), 0).rgb);
    vec3 nU = sanitize(texelFetch(uCurrentFrame, clamp(c0 + ivec2(0, -1), ivec2(0), maxCoord), 0).rgb);
    vec3 nD = sanitize(texelFetch(uCurrentFrame, clamp(c0 + ivec2(0,  1), ivec2(0), maxCoord), 0).rgb);
    vec3 localMean = 0.25 * (nL + nR + nU + nD);
    float yL = dot(toPerceptual(nL), LUMA709);
    float yR = dot(toPerceptual(nR), LUMA709);
    float yU = dot(toPerceptual(nU), LUMA709);
    float yD = dot(toPerceptual(nD), LUMA709);
    float localGrad = 0.5 * length(vec2(yR - yL, yD - yU));
    float flatMotionGate = 1.0 - smoothstep(0.006, 0.040, localGrad);
    float darkMotionGate = 1.0 - smoothstep(0.08, 0.24, lxC);
    float motionFineGate = (1.0 - staticConf) * flatMotionGate
                         * (0.30 + 0.25 * darkMotionGate);
    outColor = mix(outColor, localMean, clamp(motionFineGate, 0.0, 0.55));

    fragColor = vec4(clamp(outColor, 0.0, MAX_HALF), 1.0);
}
""".trimIndent()



private val TEMPORAL_SSIM_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uCurrentFrame;
uniform sampler2D uHistoryFrame;
uniform float uMinAlpha;
uniform float uVarianceGamma;
uniform float uHistoryValid;
uniform int uMotionBlurEnabled;
uniform int uThreshSpace;
uniform int uPreGradeTemporal;
uniform float uAlphaChroma;
uniform float uAlphaLumaNoisy;
uniform float uAlphaTexture;
uniform float uAlphaUncertain;
uniform int uTextureConfidenceV2;
uniform float uSigmaN;

const vec3  LUMA709     = vec3(0.2126, 0.7152, 0.0722);
const float MAX_HALF    = 65000.0;

const float C1          = 0.0001;
const float C2          = 0.0030;

const float SSIM_LO     = 0.65;
const float SSIM_HI     = 0.92;
const float SAD_LO      = 0.022;
const float SAD_HI      = 0.075;
const float CSAD_LO     = 0.030;
const float CSAD_HI     = 0.100;

const float SIGMA_FLOOR = 0.004;
const float GAMMA_MOVE  = 0.80;
const float GAMMA_STILL = 1.30;

vec3 sanitize(vec3 c)     { return clamp(c, 0.0, MAX_HALF); }
float rec709Oetf(float y) {
    float v = clamp(y, 0.0, 1.0);
    return v < 0.018 ? 4.5 * v : 1.099 * pow(v, 0.45) - 0.099;
}
vec3 toPerceptual(vec3 c) { return sqrt(max(c, vec3(0.0))); }
vec3 toLinear(vec3 p)     { p = max(p, vec3(0.0)); return p * p; }

vec3 rgbToYCoCg(vec3 c) {
    return vec3(
         0.25 * c.r + 0.5 * c.g + 0.25 * c.b,
         0.50 * c.r             - 0.50 * c.b,
        -0.25 * c.r + 0.5 * c.g - 0.25 * c.b
    );
}

vec3 yCoCgToRgb(vec3 ycc) {
    float tmp = ycc.x - ycc.z;
    return vec3(tmp + ycc.y, ycc.x + ycc.z, tmp - ycc.y);
}

vec3 linearSrgbToOklab(vec3 c) {
    float l = dot(c, vec3(0.4122214708, 0.5363325363, 0.0514459929));
    float m = dot(c, vec3(0.2119034982, 0.6806995451, 0.1073969566));
    float s = dot(c, vec3(0.0883024619, 0.2817188376, 0.6299787005));
    l = (l == 0.0) ? 0.0 : sign(l) * pow(abs(l), 1.0 / 3.0);
    m = (m == 0.0) ? 0.0 : sign(m) * pow(abs(m), 1.0 / 3.0);
    s = (s == 0.0) ? 0.0 : sign(s) * pow(abs(s), 1.0 / 3.0);
    return vec3(
        0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
        1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
        0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
    );
}

void main() {
    ivec2 coord    = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uCurrentFrame, 0) - 1;
    ivec2 c0       = clamp(coord, ivec2(0), maxCoord);

    vec3 currLin = sanitize(texelFetch(uCurrentFrame, c0, 0).rgb);
    if (uMotionBlurEnabled == 0) {
        fragColor = vec4(currLin, 1.0);
        return;
    }
    if (uHistoryValid < 0.5) {
        fragColor = vec4(currLin, 1.0);
        return;
    }
    vec3 histLin = sanitize(texelFetch(uHistoryFrame, c0, 0).rgb);

    vec3 pcC  = toPerceptual(currLin);
    vec3 phC  = toPerceptual(histLin);
    float lxC = dot(pcC, LUMA709);
    float lyC = dot(phC, LUMA709);
    vec3 yccC = rgbToYCoCg(pcC);

    float sX = 0.0, sY = 0.0, sXX = 0.0, sYY = 0.0, sXY = 0.0;
    float sad = 0.0, csad = 0.0;
    float sigmaSum = 0.0, sigmaSumSq = 0.0;
    vec3 m1 = vec3(0.0);
    vec3 m2 = vec3(0.0);

    for (int j = -1; j <= 1; ++j) {
        for (int i = -1; i <= 1; ++i) {
            ivec2 sc = clamp(coord + ivec2(i, j), ivec2(0), maxCoord);
            vec3 pc = toPerceptual(sanitize(texelFetch(uCurrentFrame, sc, 0).rgb));
            vec3 ph = toPerceptual(sanitize(texelFetch(uHistoryFrame, sc, 0).rgb));

            float lx = dot(pc, LUMA709);
            float ly = dot(ph, LUMA709);
            if (uPreGradeTemporal == 1) {
                float sigmaLuma = rec709Oetf(dot(toLinear(pc), LUMA709));
                sigmaSum += sigmaLuma;
                sigmaSumSq += sigmaLuma * sigmaLuma;
            }
            float dx = lx - lxC;
            float dy = ly - lyC;

            sX  += dx;      sY  += dy;
            sXX += dx * dx; sYY += dy * dy;
            sXY += dx * dy;
            sad += abs(lx - ly);

            vec3 yc = rgbToYCoCg(pc);
            vec3 yh = rgbToYCoCg(ph);
            if (uThreshSpace != 0) {
                vec3 okCurr = linearSrgbToOklab(sanitize(texelFetch(uCurrentFrame, sc, 0).rgb));
                vec3 okHist = linearSrgbToOklab(sanitize(texelFetch(uHistoryFrame, sc, 0).rgb));
                csad += length(okCurr.yz - okHist.yz);
            } else {
                csad += length(yc.yz - yh.yz);
            }

            vec3 d = yc - yccC;
            m1 += d;
            m2 += d * d;
        }
    }

    const float invN = 1.0 / 9.0;
    float dMuX  = sX * invN;
    float dMuY  = sY * invN;
    float muX   = lxC + dMuX;
    float muY   = lyC + dMuY;
    float varX  = max(0.0, sXX * invN - dMuX * dMuX);
    float varY  = max(0.0, sYY * invN - dMuY * dMuY);
    float covXY = sXY * invN - dMuX * dMuY;
    sad  *= invN;
    csad *= invN;

    if (sad == 0.0 && csad == 0.0 && all(equal(currLin, histLin))) {
        fragColor = vec4(currLin, 1.0);
        return;
    }
    float dark = 1.0 - smoothstep(0.05, 0.35, muX);
    float nk   = 1.0 + dark;
    float c2e  = C2 * mix(1.0, 3.0, dark);

    float ssim = ((2.0 * muX * muY + C1) * (2.0 * covXY + c2e)) /
                 ((muX * muX + muY * muY + C1) * (varX + varY + c2e));

    float ssimW = smoothstep(SSIM_LO, SSIM_HI, ssim);
    float sadW  = 1.0 - smoothstep(SAD_LO * nk,  SAD_HI * nk,  sad);
    float chrW  = 1.0 - smoothstep(CSAD_LO * nk, CSAD_HI * nk, csad);
    float staticConf = min(ssimW, min(sadW, chrW));

    vec3 dMu    = m1 * invN;
    vec3 muC    = yccC + dMu;
    vec3 sigmaC = sqrt(max(vec3(0.0), m2 * invN - dMu * dMu));
    sigmaC = max(sigmaC, vec3(SIGMA_FLOOR));

    float gam    = uVarianceGamma * mix(GAMMA_MOVE, GAMMA_STILL, staticConf);
    vec3 boxMin  = muC - gam * sigmaC;
    vec3 boxMax  = muC + gam * sigmaC;

    vec3 histYCC        = clamp(rgbToYCoCg(phC), boxMin, boxMax);
    vec3 clippedHistLin = toLinear(yCoCgToRgb(histYCC));

    float alpha = mix(1.0, uMinAlpha, staticConf);
    vec3 outColor;
    if (uPreGradeTemporal == 0) {
        outColor = mix(clippedHistLin, currLin, alpha);
    } else {
        float sigmaS = sqrt(max(0.0, sigmaSumSq * invN - (sigmaSum * invN) * (sigmaSum * invN)));
        float texConf = (uTextureConfidenceV2 == 1)
            ? smoothstep(0.8, 3.0, sigmaS / (max(uSigmaN, 0.0) + 1.0e-4))
            : clamp(sad * 10.0, 0.0, 1.0);
        vec3 currYCC = rgbToYCoCg(pcC);
        float alphaY = mix(uAlphaUncertain,
            mix(uAlphaLumaNoisy, uAlphaTexture, texConf), staticConf);
        float alphaC = mix(uAlphaUncertain, uAlphaChroma, staticConf);
        vec3 outYCC = vec3(
            mix(histYCC.x, currYCC.x, alphaY),
            mix(histYCC.yz, currYCC.yz, alphaC)
        );
        outColor = toLinear(yCoCgToRgb(outYCC));
    }

    vec3 nL = sanitize(texelFetch(uCurrentFrame, clamp(c0 + ivec2(-1, 0), ivec2(0), maxCoord), 0).rgb);
    vec3 nR = sanitize(texelFetch(uCurrentFrame, clamp(c0 + ivec2( 1, 0), ivec2(0), maxCoord), 0).rgb);
    vec3 nU = sanitize(texelFetch(uCurrentFrame, clamp(c0 + ivec2(0, -1), ivec2(0), maxCoord), 0).rgb);
    vec3 nD = sanitize(texelFetch(uCurrentFrame, clamp(c0 + ivec2(0,  1), ivec2(0), maxCoord), 0).rgb);
    vec3 localMean = 0.25 * (nL + nR + nU + nD);
    float yL = dot(toPerceptual(nL), LUMA709);
    float yR = dot(toPerceptual(nR), LUMA709);
    float yU = dot(toPerceptual(nU), LUMA709);
    float yD = dot(toPerceptual(nD), LUMA709);
    float localGrad = 0.5 * length(vec2(yR - yL, yD - yU));
    float flatMotionGate = 1.0 - smoothstep(0.006, 0.040, localGrad);
    float darkMotionGate = 1.0 - smoothstep(0.08, 0.24, lxC);
    float motionFineGate = (1.0 - staticConf) * flatMotionGate
                         * (0.30 + 0.25 * darkMotionGate);
    outColor = mix(outColor, localMean, clamp(motionFineGate, 0.0, 0.55));

    fragColor = vec4(clamp(outColor, 0.0, MAX_HALF), 1.0);
}
""".trimIndent()


private val FINAL_ACUTANCE_SHADER = """
#version 300 es
precision highp float;
precision highp int;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uSrc;
uniform float uSigmaN;
const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
const float W_C0 = 0.8988885;
const float W_C1 = 0.2579904;
const float W_C2 = -0.1414271;
const float W_C3 = -0.0660076;
float srgbOetf(float y) {
    float v = clamp(y, 0.0, 1.0);
    return v <= 0.0031308 ? 12.92 * v : 1.055 * pow(v, 1.0 / 2.4) - 0.055;
}
float rec709Oetf(float y) {
    float v = clamp(y, 0.0, 1.0);
    return v < 0.018 ? 4.5 * v : 1.099 * pow(v, 0.45) - 0.099;
}
float srgbEotf(float p) {
    float v = clamp(p, 0.0, 1.0);
    return v <= 0.04045 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4);
}
float tanhSafe(float x) {
    float e = exp(-2.0 * min(abs(x), 10.0));
    return sign(x) * (1.0 - e) / (1.0 + e);
}
float smoothCap(float d, float cap) {
    return sign(d) * cap * tanhSafe(abs(d) / max(cap, 1.0e-6));
}
vec3 linearToOKLab(vec3 c) {
    float l = dot(c, vec3(0.4122214708, 0.5363325363, 0.0514459929));
    float m = dot(c, vec3(0.2119034982, 0.6806995451, 0.1073969566));
    float s = dot(c, vec3(0.0883024619, 0.2817188376, 0.6299787005));
    l = sign(l) * pow(abs(l), 1.0 / 3.0);
    m = sign(m) * pow(abs(m), 1.0 / 3.0);
    s = sign(s) * pow(abs(s), 1.0 / 3.0);
    return vec3(
        0.2104542553*l + 0.7936177850*m - 0.0040720468*s,
        1.9779984951*l - 2.4285922050*m + 0.4505937099*s,
        0.0259040371*l + 0.7827717662*m - 0.8086757660*s
    );
}
float hueDist(float h, float c) { return atan(sin(h-c), cos(h-c)); }
float hueBump(float h, float centerDeg, float widthDeg) {
    float d = hueDist(h, radians(centerDeg)) / radians(widthDeg);
    return exp(-d*d);
}
float skinWeight(float L, float C, float h) {
    float hueW = hueBump(h, 50.0, 24.0);
    float cW = smoothstep(0.025, 0.05, C) * (1.0 - smoothstep(0.10, 0.145, C));
    float lW = smoothstep(0.34, 0.50, L) * (1.0 - smoothstep(0.93, 0.99, L));
    return hueW * cW * lW;
}
void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uSrc, 0) - 1;
    vec3 c0 = texelFetch(uSrc, clamp(coord, ivec2(0), maxCoord), 0).rgb;
    float Y = dot(c0, LUMA709);
    float P = srgbOetf(clamp(Y, 0.0, 1.0));
    float pH = W_C0 * P;
    float pV = W_C0 * P;
    float sigmaCenter = rec709Oetf(Y);
    float sum = sigmaCenter;
    float sumSq = sigmaCenter * sigmaCenter;
    for (int k = 1; k <= 3; ++k) {
        ivec2 dx = ivec2(k, 0), dy = ivec2(0, k);
        float h1 = srgbOetf(clamp(dot(texelFetch(uSrc, clamp(coord + dx, ivec2(0), maxCoord), 0).rgb, LUMA709), 0.0, 1.0));
        float hm1 = srgbOetf(clamp(dot(texelFetch(uSrc, clamp(coord - dx, ivec2(0), maxCoord), 0).rgb, LUMA709), 0.0, 1.0));
        float v1 = srgbOetf(clamp(dot(texelFetch(uSrc, clamp(coord + dy, ivec2(0), maxCoord), 0).rgb, LUMA709), 0.0, 1.0));
        float vm1 = srgbOetf(clamp(dot(texelFetch(uSrc, clamp(coord - dy, ivec2(0), maxCoord), 0).rgb, LUMA709), 0.0, 1.0));
        float sh1 = rec709Oetf(clamp(dot(texelFetch(uSrc, clamp(coord + dx, ivec2(0), maxCoord), 0).rgb, LUMA709), 0.0, 1.0));
        float shm1 = rec709Oetf(clamp(dot(texelFetch(uSrc, clamp(coord - dx, ivec2(0), maxCoord), 0).rgb, LUMA709), 0.0, 1.0));
        float sv1 = rec709Oetf(clamp(dot(texelFetch(uSrc, clamp(coord + dy, ivec2(0), maxCoord), 0).rgb, LUMA709), 0.0, 1.0));
        float svm1 = rec709Oetf(clamp(dot(texelFetch(uSrc, clamp(coord - dy, ivec2(0), maxCoord), 0).rgb, LUMA709), 0.0, 1.0));
        float w = (k == 1) ? W_C1 : ((k == 2) ? W_C2 : W_C3);
        pH += w * (h1 + hm1);
        pV += w * (v1 + vm1);
        sum += sh1 + shm1 + sv1 + svm1;
        sumSq += sh1*sh1 + shm1*shm1 + sv1*sv1 + svm1*svm1;
    }
    float sigmaS = sqrt(max(0.0, sumSq / 13.0 - (sum / 13.0) * (sum / 13.0)));
    float texConf = smoothstep(0.8, 3.0, sigmaS / (max(uSigmaN, 0.0) + 1.0e-4));
    float rawDelta = 0.5 * ((pH - P) + (pV - P));
    vec3 lab = linearToOKLab(max(c0, vec3(0.0)));
    float C = length(lab.yz);
    float H = atan(lab.z, lab.y + 1.0e-7);
    float skinMask = skinWeight(lab.x, C, H);
    float dP = smoothCap(rawDelta * texConf * mix(1.0, 0.05, skinMask), 0.012);
    dP = clamp(dP, -0.020, 0.020);
    vec3 outColor = c0;
    if (Y > 1.0e-6 && Y < 1.0) {
        float ratio = srgbEotf(clamp(P + dP, 0.0, 1.0)) / max(Y, 1.0e-6);
        outColor = c0 * ratio;
    }
    fragColor = vec4(outColor, 1.0);
}
""".trimIndent()

private val BLIT_OETF_DITHER_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D sTex;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);

vec3 linearToBt709(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = 4.5 * c;
    vec3 hi = 1.099 * pow(c, vec3(0.45)) - 0.099;
    return mix(lo, hi, greaterThanEqual(c, vec3(0.018)));
}

float ign(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

float triRemap(float u) {
    float s = 2.0 * u - 1.0;
    return sign(s) * (1.0 - sqrt(max(0.0, 1.0 - abs(s))));
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(sTex, 0) - 1;
    vec3 lin = texelFetch(sTex, clamp(coord, ivec2(0), maxCoord), 0).rgb;
    vec3 col = linearToBt709(lin);
    float luma = dot(col, LUMA709);
    float grad = length(vec2(dFdx(luma), dFdy(luma)));
    float flatM = 1.0 - smoothstep(0.004, 0.02, grad);
    float amp = mix(0.25, 0.40, flatM);
    float d = amp * triRemap(ign(vec2(coord)));
    col = clamp(col + vec3(d / 255.0), 0.0, 1.0);
    fragColor = vec4(col, 1.0);
}
""".trimIndent()

private object GlUtil {

    fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        if (program == 0) throw RuntimeException("glCreateProgram failed")
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw RuntimeException("Program link failed: $log")
        }
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw RuntimeException("glCreateShader failed")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Shader compile failed: $log")
        }
        return shader
    }

    fun createFloatBuffer(values: FloatArray): FloatBuffer {
        val buffer = ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buffer.put(values)
        buffer.position(0)
        return buffer
    }
}

private interface AudioSource {
    val format: MediaFormat
    fun skipBefore(targetUs: Long)
    fun peekPtsUs(): Long
    fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean
    fun release()
}

private class EncodedSample(val data: ByteArray, val ptsUs: Long, val flags: Int)

private class PassthroughAudioSource(context: Context, uri: Uri, trackIndex: Int) : AudioSource {

    private val extractor = MediaExtractor()
    private val buffer: ByteBuffer
    private val bufferInfo = MediaCodec.BufferInfo()
    override val format: MediaFormat

    init {
        extractor.setDataSource(context, uri, null)
        format = extractor.getTrackFormat(trackIndex)
        extractor.selectTrack(trackIndex)
        val declared = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else {
            0
        }
        buffer = ByteBuffer.allocate(maxOf(declared, 512 * 1024))
    }

    override fun skipBefore(targetUs: Long) {
        if (targetUs > 0L) {
            extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }
        while (true) {
            val pts = extractor.sampleTime
            if (pts < 0L || pts >= targetUs) return
            if (!extractor.advance()) return
        }
    }

    override fun peekPtsUs(): Long = extractor.sampleTime

    override fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean {
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) return false
            val rawPts = extractor.sampleTime
            val sampleFlags = extractor.sampleFlags
            extractor.advance()
            val ptsUs = rawPts - timeBaseUs
            if (ptsUs < 0L) continue
            val flags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }
            bufferInfo.set(0, size, ptsUs, flags)
            muxer.writeSampleData(trackIndex, buffer, bufferInfo)
            return true
        }
    }

    override fun release() {
        try {
            extractor.release()
        } catch (_: Exception) {
        }
    }
}

private class BufferedAudioSource(
    override val format: MediaFormat,
    private val samples: List<EncodedSample>
) : AudioSource {

    private var index = 0
    private val bufferInfo = MediaCodec.BufferInfo()

    override fun skipBefore(targetUs: Long) {
        while (index < samples.size && samples[index].ptsUs < targetUs) {
            index++
        }
    }

    override fun peekPtsUs(): Long = if (index < samples.size) samples[index].ptsUs else -1L

    override fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean {
        while (index < samples.size) {
            val sample = samples[index]
            index++
            val ptsUs = sample.ptsUs - timeBaseUs
            if (ptsUs < 0L) continue
            bufferInfo.set(0, sample.data.size, ptsUs, sample.flags)
            muxer.writeSampleData(trackIndex, ByteBuffer.wrap(sample.data), bufferInfo)
            return true
        }
        return false
    }

    override fun release() {}
}

private class LinearResampler(inRate: Int, outRate: Int) {

    private val step = inRate.toDouble() / outRate.toDouble()
    private var nextPos = 0.0
    private var base = 0L
    private var prevL = 0f
    private var prevR = 0f

    fun process(input: ShortArray, frames: Int): ShortArray {
        if (frames <= 0) return ShortArray(0)
        val out = ShortArray(((frames / step).toInt() + 4) * 2)
        var n = 0
        while (true) {
            val i0 = floor(nextPos).toLong()
            if (i0 + 1 > base + frames - 1) break
            if (n + 2 > out.size) break
            val frac = (nextPos - i0).toFloat()
            val aL: Float
            val aR: Float
            if (i0 < base) {
                aL = prevL
                aR = prevR
            } else {
                val idx = (i0 - base).toInt() * 2
                aL = input[idx].toFloat()
                aR = input[idx + 1].toFloat()
            }
            val bIdx = (i0 + 1 - base).toInt() * 2
            val bL = input[bIdx].toFloat()
            val bR = input[bIdx + 1].toFloat()
            out[n++] = (aL + (bL - aL) * frac).toInt().toShort()
            out[n++] = (aR + (bR - aR) * frac).toInt().toShort()
            nextPos += step
        }
        prevL = input[(frames - 1) * 2].toFloat()
        prevR = input[(frames - 1) * 2 + 1].toFloat()
        base += frames
        return out.copyOf(n)
    }
}

private class StereoAacTranscoder(
    private val context: Context,
    private val uri: Uri,
    private val trackIndex: Int
) {

    private companion object {
        const val TIMEOUT_US = 10_000L
        const val OUT_SAMPLE_RATE = 48_000
        const val OUT_CHANNELS = 2
        const val OUT_BIT_RATE = 192_000
        const val MAX_WAIT_LOOPS = 1_000
        const val DOWNMIX_ROW_SUM = 1.45f
    }

    private val samples = ArrayList<EncodedSample>()
    private val encoderInfo = MediaCodec.BufferInfo()
    private var encoder: MediaCodec? = null
    private var encoderOutputFormat: MediaFormat? = null
    private var basePtsUs = -1L
    private var framesFed = 0L

    fun transcode(): BufferedAudioSource? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            extractor.selectTrack(trackIndex)
            val inFormat = extractor.getTrackFormat(trackIndex)
            val mime = inFormat.getString(MediaFormat.KEY_MIME) ?: return null

            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var pcmFloat = false
            var matrix = buildDownmixMatrix(channels)
            var resampler: LinearResampler? =
                if (sampleRate != OUT_SAMPLE_RATE) LinearResampler(sampleRate, OUT_SAMPLE_RATE) else null

            val dec = MediaCodec.createDecoderByType(mime)
            decoder = dec
            dec.configure(inFormat, null, null, 0)
            dec.start()

            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = enc
            val encFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, OUT_SAMPLE_RATE, OUT_CHANNELS
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, OUT_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65_536)
            }
            enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var idleLoops = 0

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = requireNotNull(dec.getInputBuffer(inIdx)) {
                            "TemporalProbe decoder returned a null input buffer for index=$inIdx"
                        }
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFormat = dec.outputFormat
                    if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    pcmFloat = outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    matrix = buildDownmixMatrix(channels)
                    resampler = if (sampleRate != OUT_SAMPLE_RATE) {
                        LinearResampler(sampleRate, OUT_SAMPLE_RATE)
                    } else {
                        null
                    }
                } else if (outIdx >= 0) {
                    idleLoops = 0
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val outBuf = dec.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            if (basePtsUs < 0L) basePtsUs = maxOf(info.presentationTimeUs, 0L)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val pcm = convertToStereoPcm(outBuf, info.size, channels, pcmFloat, matrix, resampler)
                            feedEncoder(enc, pcm)
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (inputDone) {
                        idleLoops++
                        if (idleLoops > MAX_WAIT_LOOPS) throw IllegalStateException("Audio decoder stalled")
                    }
                }
                drainEncoder(enc, 0L)
            }

            queueEncoderEndOfStream(enc)
            var waitLoops = 0
            while (!drainEncoder(enc, TIMEOUT_US)) {
                waitLoops++
                if (waitLoops > MAX_WAIT_LOOPS) throw IllegalStateException("Audio encoder did not finish")
            }

            val finalFormat = encoderOutputFormat
            if (finalFormat == null || samples.isEmpty()) return null
            return BufferedAudioSource(finalFormat, samples)
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun feedEncoder(enc: MediaCodec, pcm: ByteArray) {
        var offset = 0
        var spins = 0
        while (offset < pcm.size) {
            val idx = enc.dequeueInputBuffer(TIMEOUT_US)
            if (idx < 0) {
                drainEncoder(enc, 0L)
                spins++
                if (spins > MAX_WAIT_LOOPS) throw IllegalStateException("Audio encoder input stalled")
                continue
            }
            spins = 0
            val buf = requireNotNull(enc.getInputBuffer(idx)) { "Audio encoder returned a null input buffer for index=$idx" }
            buf.clear()
            var chunk = minOf(buf.remaining(), pcm.size - offset)
            chunk -= chunk % 4
            if (chunk <= 0) {
                enc.queueInputBuffer(idx, 0, 0, 0L, 0)
                break
            }
            buf.put(pcm, offset, chunk)
            val ptsUs = basePtsUs + framesFed * 1_000_000L / OUT_SAMPLE_RATE
            enc.queueInputBuffer(idx, 0, chunk, ptsUs, 0)
            framesFed += (chunk / 4).toLong()
            offset += chunk
        }
    }

    private fun queueEncoderEndOfStream(enc: MediaCodec) {
        var spins = 0
        val endPtsUs = maxOf(basePtsUs, 0L) + framesFed * 1_000_000L / OUT_SAMPLE_RATE
        while (true) {
            val idx = enc.dequeueInputBuffer(TIMEOUT_US)
            if (idx >= 0) {
                enc.queueInputBuffer(idx, 0, 0, endPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return
            }
            drainEncoder(enc, 0L)
            spins++
            if (spins > MAX_WAIT_LOOPS) throw IllegalStateException("Audio encoder end-of-stream stalled")
        }
    }

    private fun drainEncoder(enc: MediaCodec, timeoutUs: Long): Boolean {
        while (true) {
            val idx = enc.dequeueOutputBuffer(encoderInfo, timeoutUs)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                encoderOutputFormat = enc.outputFormat
            } else if (idx >= 0) {
                val data = enc.getOutputBuffer(idx)
                val isConfig = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (data != null && encoderInfo.size > 0 && !isConfig) {
                    data.position(encoderInfo.offset)
                    data.limit(encoderInfo.offset + encoderInfo.size)
                    val bytes = ByteArray(encoderInfo.size)
                    data.get(bytes)
                    samples.add(
                        EncodedSample(
                            bytes,
                            encoderInfo.presentationTimeUs,
                            encoderInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
                        )
                    )
                }
                val eos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                enc.releaseOutputBuffer(idx, false)
                if (eos) return true
            }
        }
    }

    private fun convertToStereoPcm(
        buf: ByteBuffer,
        size: Int,
        channels: Int,
        pcmFloat: Boolean,
        matrix: Array<FloatArray>,
        resampler: LinearResampler?
    ): ByteArray {
        buf.order(ByteOrder.nativeOrder())
        val shorts: ShortArray
        if (pcmFloat) {
            val floats = FloatArray(size / 4)
            buf.asFloatBuffer().get(floats)
            shorts = ShortArray(floats.size) { i ->
                (floats[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
            }
        } else {
            shorts = ShortArray(size / 2)
            buf.asShortBuffer().get(shorts)
        }

        val ch = maxOf(channels, 1)
        val frames = shorts.size / ch
        val stereo = ShortArray(frames * 2)
        if (ch == 2) {
            System.arraycopy(shorts, 0, stereo, 0, frames * 2)
        } else {
            val left = matrix[0]
            val right = matrix[1]
            for (f in 0 until frames) {
                var sl = 0f
                var sr = 0f
                val base = f * ch
                for (c in 0 until ch) {
                    val s = shorts[base + c].toFloat()
                    sl += s * left[c]
                    sr += s * right[c]
                }
                stereo[f * 2] = sl.coerceIn(-32768f, 32767f).toInt().toShort()
                stereo[f * 2 + 1] = sr.coerceIn(-32768f, 32767f).toInt().toShort()
            }
        }

        val finalSamples = resampler?.process(stereo, frames) ?: stereo
        val bytes = ByteBuffer.allocate(finalSamples.size * 2).order(ByteOrder.nativeOrder())
        bytes.asShortBuffer().put(finalSamples)
        return bytes.array()
    }

    private fun buildDownmixMatrix(channels: Int): Array<FloatArray> {
        val ch = maxOf(channels, 1)
        val left = FloatArray(ch)
        val right = FloatArray(ch)
        val c = 0.7071f
        when (ch) {
            1 -> { left[0] = 1f; right[0] = 1f }
            2 -> { left[0] = 1f; right[1] = 1f }
            3 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[2] = c }
            4 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[3] = c }
            5 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[2] = c; left[3] = c; right[4] = c }
            6 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[2] = c; left[4] = c; right[5] = c }
            8 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[2] = c; left[4] = c; right[5] = c; left[6] = c; right[7] = c }
            else -> {
                for (i in 0 until ch) {
                    if (i % 2 == 0) left[i] = 1f else right[i] = 1f
                }
            }
        }
        if (ch > 2) {
            val sumL = left.sum()
            val sumR = right.sum()
            for (i in 0 until ch) {
                if (sumL > 0f) left[i] = left[i] / sumL * DOWNMIX_ROW_SUM
                if (sumR > 0f) right[i] = right[i] / sumR * DOWNMIX_ROW_SUM
            }
        }
        return arrayOf(left, right)
    }
}

private class TranscodeSession(
    private val context: Context,
    private val sourceUri: Uri,
    private var options: OptimizeOptions,
    private val onProgress: (Int) -> Unit
) {
    private val profile: VideoSceneProfile? get() = options.sceneProfile
    private val resolvedSigmaN: Float get() {
        val activeProfile = options.sceneProfile
        return ColorModelMath.resolveSigmaN(
            profileSigmaN = activeProfile?.sigmaN,
            isValid = activeProfile != null && activeProfile.okFrames > 0
        )
    }

    private companion object {
        const val TAG = "SnapHD-v8"
        const val TIMEOUT_US = 10_000L
        const val MAX_IDLE_LOOPS = 1_000
        const val FRAME_WAIT_SECONDS = 5L
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        const val NS_PER_SECOND = 1_000_000_000L
        const val PROBE_SIZE = 16
        const val PROBE_FRAMES = 9
        val QUALCOMM_HINTS = listOf("qti", "qcom", "c2.qti", "omx.qcom")
    }

    private var videoExtractor: MediaExtractor? = null
    private var videoTrackInSource = -1
    private var audioTrackInSource = -1
    private lateinit var inputVideoFormat: MediaFormat
    private var audioSource: AudioSource? = null
    private var videoStartUs = 0L
    private var durationUs = 0L
    private var hdrType = 0
    private var sourceTransfer: Int? = null
    private var sourceStandard: Int? = null
    private var sourceRange: Int? = null
    private var decoderTransferState = TransferState.TRANSFER_UNRESOLVED
    private var decoderTransferSource = "unresolved"
    private var decoderTransferProvenanceLogged = false
    private var decoderOutputFormat: MediaFormat? = null
    private var configuredEncoderMime = "unknown"
    private var configuredEncoderProfile = "unspecified"
    private var configuredEncoderTier = "unspecified"
    private var configuredEncoderLevel = "unspecified"
    private var configuredBitrateMode = "unspecified"
    private var configuredBitrate = 0
    private var lastSourcePtsUs = Long.MIN_VALUE
    private var ptsDeltaCount = 0L
    private var ptsDeltaSumUs = 0L
    private var ptsDeltaMinUs = Long.MAX_VALUE
    private var ptsDeltaMaxUs = Long.MIN_VALUE
    private var lastReportedPercent = -2

    private var streamStats: StreamStats? = null
    private var frameGrid2to1: FrameGrid2to1? = null
    private var useDropBlend = false
    private var holdValid = false
    private var blendTauX = 0.01f
    private var blendTauY = 0.03f

    private var codedWidth = 1080
    private var codedHeight = 1920
    private var outWidth = 1080
    private var outHeight = 1920
    private var w1 = 540
    private var h1 = 960
    private var w2 = 270
    private var h2 = 480
    private var w3 = 135
    private var h3 = 240
    private var outFps = 60
    private var bitRate = 9_500_000
    private var timeBaseUs = 0L
    private var gridOriginUs = -1L
    private var lastFrameUs = Long.MIN_VALUE
    private var emittedFrames = 0L
    private var encodedVideoFrames = 0L
    private var firstEncodedPtsUs = Long.MIN_VALUE
    private var lastEncodedPtsUs = Long.MIN_VALUE
    private var encodedOutputLevel = "unknown"
    private val mvpMatrix = FloatArray(16)
    private val texMatrix = FloatArray(16)

    private var uvMinX = 0f
    private var uvMinY = 0f
    private var uvMaxX = 1f
    private var uvMaxY = 1f
    private val uvTmpIn = FloatArray(4)
    private val uvTmpA = FloatArray(4)
    private val uvTmpB = FloatArray(4)

    private var rawOutputFile: File? = null
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1

    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private val encoderInfo = MediaCodec.BufferInfo()
    private var encoderInputSurface: Surface? = null
    private var decoderSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var frameThread: HandlerThread? = null
    private val frameSignal = Semaphore(0)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglDummySurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var probeProgram = 0
    private var preSdrProgram = 0
    private var wienerProgram = 0
    private var pyrReduceProgram = 0
    private var pyrLapProgram = 0
    private var pyrReconProgram = 0
    private var clarityGradeProgram = 0
    private var bfInitProgram = 0
    private var bfBoxProgram = 0
    private var bfCombineProgram = 0
    private var temporalSsimProgram = 0
    private var finalAcutanceProgram = 0
    private var blitProgram = 0

    private var oesTextureId = 0
    private var probeFbo = 0
    private var probeTex = 0
    private var fboPool: FboPool? = null
    private var pingIdx = 0
    private var hasPrevFrame = false
    private val temporalState = TemporalState()
    private var confirmedCutPtsUs: List<Long> = emptyList()
    private var nextCutIdx = 0

    private var prPosLoc = 0
    private var prTexLoc = 0
    private var prSamplerLoc = 0
    private var prTexMatLoc = 0

    private var pPositionLoc = 0
    private var pTexCoordLoc = 0
    private var pMvpLoc = 0
    private var pTexLoc = 0
    private var pSamplerLoc = 0
    private var pHoldLoc = 0
    private var pHdrTypeLoc = 0
    private var pUseBlendLoc = 0
    private var pBlendTauLoc = 0
    private var pTexelSizeLoc = 0
    private var pDownRatioLoc = 0
    private var pUvMinLoc = 0
    private var pUvMaxLoc = 0
    private var pOutGammaLoc = -1

    private var wPosLoc = 0
    private var wTexLoc = 0
    private var wSrcLoc = 0
    private var wOrigLoc = 0
    private var wAxisLoc = 0
    private var wLimitLoc = 0
    private var wMeanBlurLoc = -1

    private var redPosLoc = 0
    private var redTexLoc = 0
    private var redSrcLoc = 0
    private var redAxisLoc = 0

    private var lapPosLoc = 0
    private var lapTexLoc = 0
    private var lapFineLoc = 0
    private var lapCoarseLoc = 0

    private var recPosLoc = 0
    private var recTexLoc = 0
    private var recLapLoc = 0
    private var recCoarseLoc = 0
    private var recL0Loc = 0
    private var recG1Loc = 0
    private var recGainLoc = 0
    private var recSigmaLoc = 0
    private var recSaoLamLoc = 0
    private var recSaoTauLoc = 0
    private var recNoiseLoc = 0
    private var recClipLoc = 0
    private var recLevelLoc = 0

    private var cgPosLoc = 0
    private var cgTexLoc = 0
    private var cgL0Loc = 0
    private var cgR1Loc = 0
    private var cgGain0Loc = 0
    private var cgSigma0Loc = 0
    private var cgNoiseLoc = 0
    private var cgMicroLoc = 0
    private var cgVibLoc = 0
    private var cgShadowLoc = 0
    private var cgBroadContrastLoc = -1
    private var cgBroadStrengthLoc = -1
    private var cgBfEffLoc = -1
    private var bfInitPosLoc = 0
    private var bfInitTexLoc = 0
    private var bfInitSrcLoc = 0
    private var bfBoxPosLoc = 0
    private var bfBoxTexLoc = 0
    private var bfBoxSrcLoc = 0
    private var bfBoxDirLoc = 0
    private var bfBoxRadiusLoc = 0
    private var bfBoxSolveLoc = 0
    private var bfBoxEpsLoc = 0
    private var bfCombinePosLoc = 0
    private var bfCombineTexLoc = 0
    private var bfCombineM1Loc = 0
    private var bfCombineM2Loc = 0
    private var bfCombineM3Loc = 0

    private var tsPosLoc = 0
    private var tsTexLoc = 0
    private var tsCurrLoc = 0
    private var tsHistLoc = 0
    private var tsMinAlphaLoc = 0
    private var tsGammaLoc = 0
    private var tsValidLoc = 0
    private var tsMotionBlurEnabledLoc = -1
    private var tsThreshSpaceLoc = -1
    private var recEoEnabledLoc = -1
    private var recThreshSpaceLoc = -1
    private var cgChromaSmoothEnabledLoc = -1
    private var cgToneModeLoc = -1
    private var cgToneLiftLambdaLoc = -1
    private var cgAppearanceModeLoc = -1
    private var cgToneStrengthLoc = -1
    private var cgToneKnotsXLoc = -1
    private var cgToneKnotsYLoc = -1
    private var cgToneTangentsLoc = -1
    private var cgThreshSpaceLoc = -1
    private var cgTextureConfidenceLoc = -1
    private var cgSigmaNLoc = -1
    private var cgColorModelV2Loc = -1
    private var tsPreGradeLoc = -1
    private var tsAlphaChromaLoc = -1
    private var tsAlphaLumaNoisyLoc = -1
    private var tsAlphaTextureLoc = -1
    private var tsAlphaUncertainLoc = -1
    private var tsTextureConfidenceLoc = -1
    private var tsSigmaNLoc = -1
    private var acutSrcLoc = -1
    private var acutSigmaNLoc = -1
    private var acutPosLoc = -1
    private var acutTexLoc = -1
    private var requestedMaxBFrames: Int = 0

    private var bPositionLoc = 0
    private var bTexCoordLoc = 0
    private var bTexLoc = 0

    private val quadVertices = GlUtil.createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val quadTexCoords = GlUtil.createFloatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    fun execute(): Uri {
        var succeeded = false
        try {
            openSource()
            setupEglContextOnly()
            setupDecoderSurface()
            createDecoder()
            var profileFallbackReason: String? = null
            if (options.sceneProfile == null &&
                (options.phase1b.textureConfidenceV2 || options.phase1b.finalAcutance)
            ) {
                when {
                    hdrType > 0 -> profileFallbackReason = "hdr_unmapped"
                    sourceTransfer == null || sourceTransfer == 0 ->
                        profileFallbackReason = "sdr_transfer_untagged"
                    sourceTransfer != MediaFormat.COLOR_TRANSFER_SDR_VIDEO ->
                        profileFallbackReason = "sdr_not_rec709"
                    sourceStandard != null && sourceStandard != MediaFormat.COLOR_STANDARD_BT709 ->
                        profileFallbackReason = "sdr_not_rec709"
                    else -> {
                        val sampledProfile = try {
                            sampleVideoSceneProfile()
                        } catch (t: Throwable) {
                            profileFallbackReason = "sampling_failed"
                            Log.w("SnapHD", "VideoProfileAnalyzer skipped: ${t.javaClass.simpleName} - ${t.message}")
                            null
                        }
                        if (sampledProfile != null && sampledProfile.okFrames > 0) {
                            options = options.copy(sceneProfile = sampledProfile)
                        } else {
                            profileFallbackReason = "no_valid_frames"
                        }
                    }
                }
            } else if (options.sceneProfile == null) {
                profileFallbackReason = "not_requested"
            }
            val activeProfile = options.sceneProfile
            val profileDims = profileDimensions()
            val profileSource = if (activeProfile != null && activeProfile.okFrames > 0) "profile" else "fallback"
            val reasonSuffix = if (profileSource == "fallback") " reason=${profileFallbackReason ?: "invalid_supplied_profile"}" else ""
            Log.i(
                "SnapHD",
                "VideoProfile sigmaN=$resolvedSigmaN okFrames=${activeProfile?.okFrames ?: 0} resolution=${profileDims.first}x${profileDims.second} source=$profileSource$reasonSuffix"
            )
            if (options.phase1b.statsControllerV2) runTemporalProbe()
            resolveAdaptiveFps()
            prepareAudio()
            createOutput()
            Log.i(TAG, "phase1b=${options.phase1b.toJson()}")
            requestedMaxBFrames = options.phase1b.maxBFrames
            createEncoder()
            attachEncoderEglSurface()
            setupGlProgramsAndPool()
            runDecodeLoop()
            val savedUri = finishOutput()
            succeeded = true
            onProgress(100)
            return savedUri
        } finally {
            releaseAll()
            if (!succeeded) discardOutput()
        }
    }

    private fun roundTo8(value: Int): Int {
        return (((value + 4) / 8) * 8).coerceAtLeast(16)
    }

    private fun openSource() {
        val extractor = MediaExtractor()
        videoExtractor = extractor
        extractor.setDataSource(context, sourceUri, null)

        var videoTrack = -1
        var audioTrack = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (videoTrack < 0 && mime.startsWith("video/")) {
                videoTrack = i
            } else if (audioTrack < 0 && mime.startsWith("audio/")) {
                audioTrack = i
            }
        }
        if (videoTrack < 0) throw IllegalArgumentException("No video track found in the selected file")
        videoTrackInSource = videoTrack
        audioTrackInSource = audioTrack
        extractor.selectTrack(videoTrack)

        val format = extractor.getTrackFormat(videoTrack)
        inputVideoFormat = format

        if (options.phase1b.transferContractV2) {
            sourceTransfer = safeFormatInteger(format, MediaFormat.KEY_COLOR_TRANSFER)
            sourceStandard = safeFormatInteger(format, MediaFormat.KEY_COLOR_STANDARD)
            sourceRange = safeFormatInteger(format, MediaFormat.KEY_COLOR_RANGE)
        } else {
            // Preserve the pre-6a LEGACY metadata path exactly.
            sourceTransfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else null
            sourceStandard = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else null
            sourceRange = if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else null
        }
        Log.i(TAG, "source_color transfer=$sourceTransfer standard=$sourceStandard range=$sourceRange path=inline_v8")
        val transfer = if (options.phase1b.transferContractV2) {
            sourceTransfer ?: 0
        } else if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
            format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        } else {
            0
        }
        hdrType = when (transfer) {
            MediaFormat.COLOR_TRANSFER_ST2084 -> 1
            MediaFormat.COLOR_TRANSFER_HLG -> 2
            else -> 0
        }

        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
        } else {
            0
        }
        codedWidth = format.getInteger(MediaFormat.KEY_WIDTH)
        codedHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
        val swap = rotation == 90 || rotation == 270
        val displayWidth = if (swap) codedHeight else codedWidth
        val displayHeight = if (swap) codedWidth else codedHeight

        val maxLong = 1920f
        val maxShort = 1080f

        if (displayWidth > displayHeight) {
            val scale = minOf(1f, maxLong / displayWidth.toFloat(), maxShort / displayHeight.toFloat())
            outWidth = if (options.phase1b.transportPolicyV2) floorTo8((displayWidth * scale).roundToInt()) else roundTo8((displayWidth * scale).roundToInt())
            outHeight = if (options.phase1b.transportPolicyV2) floorTo8((displayHeight * scale).roundToInt()) else roundTo8((displayHeight * scale).roundToInt())
        } else if (displayHeight > displayWidth) {
            val scale = minOf(1f, maxShort / displayWidth.toFloat(), maxLong / displayHeight.toFloat())
            outWidth = if (options.phase1b.transportPolicyV2) floorTo8((displayWidth * scale).roundToInt()) else roundTo8((displayWidth * scale).roundToInt())
            outHeight = if (options.phase1b.transportPolicyV2) floorTo8((displayHeight * scale).roundToInt()) else roundTo8((displayHeight * scale).roundToInt())
        } else {
            val side = if (options.phase1b.transportPolicyV2) floorTo8(minOf(displayWidth, maxShort.toInt())) else roundTo8(minOf(displayWidth, maxShort.toInt()))
            outWidth = side
            outHeight = side
        }

        w1 = ((outWidth + 1) / 2).coerceAtLeast(1)
        h1 = ((outHeight + 1) / 2).coerceAtLeast(1)
        w2 = ((w1 + 1) / 2).coerceAtLeast(1)
        h2 = ((h1 + 1) / 2).coerceAtLeast(1)
        w3 = ((w2 + 1) / 2).coerceAtLeast(1)
        h3 = ((h2 + 1) / 2).coerceAtLeast(1)

        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.setIdentityM(texMatrix, 0)

        videoStartUs = extractor.sampleTime.coerceAtLeast(0L)
        durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        streamStats = StreamScan.run(context, sourceUri, videoTrack)
    }

    private fun fpsKeyOrNeg(f: MediaFormat): Double {
        if (!f.containsKey(MediaFormat.KEY_FRAME_RATE)) return -1.0
        return try {
            f.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
        } catch (_: ClassCastException) {
            try { f.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() } catch (_: Exception) { -1.0 }
        }
    }

    private fun resolveAdaptiveFps() {
        val declaredFps = fpsKeyOrNeg(inputVideoFormat).coerceAtLeast(0.0)
        val measuredFps = streamStats?.srcFps ?: 0.0
        val sourceFps = if (measuredFps > 0.0 && measuredFps.isFinite()) measuredFps else declaredFps

        frameGrid2to1 = null
        useDropBlend = false
        if (options.phase1b.transportPolicyV2) {
            outFps = nominalSourceFps(sourceFps)
            val is720p = maxOf(outWidth, outHeight) <= 1280 && minOf(outWidth, outHeight) <= 720
            bitRate = when {
                is720p && outFps <= 30 -> 9_500_000
                is720p -> 15_000_000
                outFps <= 30 -> 15_000_000
                else -> 18_000_000
            }
        } else {
            outFps = if (sourceFps >= 50.0) 60 else 30
            bitRate = if (outFps == 60) 9_500_000 else 7_500_000
        }
    }

    private fun profileDimensions(): Pair<Int, Int> {
        val maxSide = maxOf(outWidth, outHeight).coerceAtLeast(1)
        val scale = minOf(1.0, 160.0 / maxSide.toDouble())
        return maxOf(1, (outWidth * scale).roundToInt()) to
            maxOf(1, (outHeight * scale).roundToInt())
    }

    private fun sampleVideoSceneProfile(): VideoSceneProfile? {
        val dec = decoder ?: return null
        val ex = videoExtractor ?: return null
        if (hdrType > 0 || durationUs <= 0L) return null

        val (profW, profH) = profileDimensions()
        var program = 0
        var tex = 0
        var fbo = 0
        val frames = ArrayList<ByteArray>(12)
        val sampledPts = HashSet<Long>()
        val pixelBuffer = ByteBuffer.allocateDirect(profW * profH * 4).order(ByteOrder.nativeOrder())
        val texMat = FloatArray(16)
        val info = MediaCodec.BufferInfo()
        try {
            program = GlUtil.createProgram(COLOR_VERTEX_SHADER, PRE_SDR_FRAGMENT_SHADER)
            val texArr = IntArray(1)
            GLES20.glGenTextures(1, texArr, 0)
            tex = texArr[0]
            check(tex != 0) { "Video profile texture allocation failed" }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, profW, profH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            val fboArr = IntArray(1)
            GLES30.glGenFramebuffers(1, fboArr, 0)
            fbo = fboArr[0]
            check(fbo != 0) { "Video profile framebuffer allocation failed" }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex, 0
            )
            check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) {
                "Video profile framebuffer incomplete"
            }

            val aPos = GLES20.glGetAttribLocation(program, "aPosition")
            val aTex = GLES20.glGetAttribLocation(program, "aTextureCoord")
            val uMvp = GLES20.glGetUniformLocation(program, "uMvpMatrix")
            val uTexMat = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val uSampler = GLES20.glGetUniformLocation(program, "sTexture")
            val uHold = GLES20.glGetUniformLocation(program, "uHoldTex")
            val uHdr = GLES20.glGetUniformLocation(program, "uHdrType")
            val uBlend = GLES20.glGetUniformLocation(program, "uUseBlend")
            val uTau = GLES20.glGetUniformLocation(program, "uBlendTau")
            val uTexel = GLES20.glGetUniformLocation(program, "uTexelSize")
            val uDown = GLES20.glGetUniformLocation(program, "uDownRatio")
            val uUvMin = GLES20.glGetUniformLocation(program, "uUvMin")
            val uUvMax = GLES20.glGetUniformLocation(program, "uUvMax")
            val uOutGamma = GLES20.glGetUniformLocation(program, "uOutGamma")
            GLES20.glUseProgram(program)
            GLES20.glUniformMatrix4fv(uMvp, 1, false, mvpMatrix, 0)
            GLES20.glUniform1i(uSampler, 0)
            GLES20.glUniform1i(uHold, 1)
            GLES20.glUniform1i(uHdr, 0)
            GLES20.glUniform1i(uBlend, 0)
            GLES20.glUniform2f(uTau, 0.01f, 0.03f)
            GLES20.glUniform2f(uTexel, 1f / profW.toFloat(), 1f / profH.toFloat())
            GLES20.glUniform1f(uDown, 1f)
            GLES20.glUniform2f(uUvMin, 0f, 0f)
            GLES20.glUniform2f(uUvMax, 1f, 1f)
            GLES20.glUniform1i(uOutGamma, 1)

            val st = surfaceTexture ?: return null
            val targetCount = 12
            for (sampleIndex in 0 until targetCount) {
                val targetUs = (durationUs * (sampleIndex + 0.5) / targetCount.toDouble()).toLong()
                dec.flush()
                ex.seekTo(targetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                frameSignal.drainPermits()
                var inputDone = false
                var foundFrame = false
                var attempts = 0
                while (!foundFrame && attempts < 120) {
                    attempts++
                    if (!inputDone) {
                        val inIdx = dec.dequeueInputBuffer(2_000L)
                        if (inIdx >= 0) {
                            val inBuf = dec.getInputBuffer(inIdx)
                                ?: throw IllegalStateException("Profile decoder input buffer unavailable")
                            val size = ex.readSampleData(inBuf, 0)
                            if (size < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, size, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                    val outIdx = dec.dequeueOutputBuffer(info, 2_000L)
                    when {
                        outIdx >= 0 -> {
                            val render = info.size > 0 &&
                                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                info.presentationTimeUs >= targetUs
                            if (render) {
                                dec.releaseOutputBuffer(outIdx, true)
                                if (!frameSignal.tryAcquire(2L, TimeUnit.SECONDS)) {
                                    throw IllegalStateException("Timed out waiting for profile frame")
                                }
                                st.updateTexImage()
                                st.getTransformMatrix(texMat)
                                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                                GLES30.glViewport(0, 0, profW, profH)
                                GLES20.glUseProgram(program)
                                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                                GLES20.glUniformMatrix4fv(uTexMat, 1, false, texMat, 0)
                                drawQuad(aPos, aTex)
                                pixelBuffer.clear()
                                GLES30.glReadPixels(
                                    0, 0, profW, profH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixelBuffer
                                )
                                pixelBuffer.rewind()
                                if (sampledPts.add(info.presentationTimeUs)) {
                                    val rgba = ByteArray(profW * profH * 4)
                                    pixelBuffer.get(rgba)
                                    frames.add(rgba)
                                }
                                foundFrame = true
                            } else {
                                dec.releaseOutputBuffer(outIdx, false)
                            }
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    }
                }
            }
            if (frames.size < targetCount) return null
            return VideoProfileAnalyzer.analyze(
                frames = frames,
                profW = profW,
                profH = profH,
                pBitsP75 = streamStats?.pBitsP75 ?: 0.0,
                outWidth = outWidth,
                outHeight = outHeight,
                hdrType = 0,
                targetFrames = 12
            )
        } finally {
            try { GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0) } catch (_: Throwable) {}
            try { GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0) } catch (_: Throwable) {}
            if (fbo != 0) try { GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0) } catch (_: Throwable) {}
            if (tex != 0) try { GLES20.glDeleteTextures(1, intArrayOf(tex), 0) } catch (_: Throwable) {}
            try { GLES20.glDeleteProgram(program) } catch (_: Throwable) {}
            try { dec.flush() } catch (_: Throwable) {}
            try { ex.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) } catch (_: Throwable) {}
            temporalState.reset()
            hasPrevFrame = false
            pingIdx = 0
            frameSignal.drainPermits()
        }
    }

    private fun runTemporalProbe(): TemporalProbe.Result {
        val detectCuts = options.phase1b.statsControllerV2
        val probe = TemporalProbe(PROBE_SIZE, detectCuts = detectCuts)
        val dec = decoder ?: return probe.result()
        val ex = videoExtractor ?: return probe.result()
        val info = MediaCodec.BufferInfo()
        var decoded = 0
        var inputDone = false
        var idle = 0

        try {
            val prog = GlUtil.createProgram(SCREEN_VERTEX_SHADER, TEMPORAL_PROBE_SHADER)
            probeProgram = prog
            prPosLoc = GLES20.glGetAttribLocation(prog, "aPosition")
            prTexLoc = GLES20.glGetAttribLocation(prog, "aTextureCoord")
            prSamplerLoc = GLES20.glGetUniformLocation(prog, "uTex")
            prTexMatLoc = GLES20.glGetUniformLocation(prog, "uTexMatrix")

            val texArr = IntArray(1)
            GLES30.glGenTextures(1, texArr, 0)
            probeTex = texArr[0]
            if (probeTex != 0) {
                GLES30.glBindTexture(GLES20.GL_TEXTURE_2D, probeTex)
                GLES30.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, PROBE_SIZE, PROBE_SIZE, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
                )
            }
            val fboArr = IntArray(1)
            GLES30.glGenFramebuffers(1, fboArr, 0)
            probeFbo = fboArr[0]
            if (probeFbo != 0) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, probeFbo)
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, probeTex, 0
                )
            }

            val pixelBuf = ByteBuffer.allocateDirect(PROBE_SIZE * PROBE_SIZE * 4).order(ByteOrder.nativeOrder())
            val rgba = ByteArray(PROBE_SIZE * PROBE_SIZE * 4)
            if (durationUs > 3_000_000L) {
                ex.seekTo(durationUs / 3L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }
            while (decoded < PROBE_FRAMES && idle < 200) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = requireNotNull(dec.getInputBuffer(inIdx)) {
                            "TemporalProbe decoder returned a null input buffer for index=$inIdx"
                        }
                        val sz = ex.readSampleData(inBuf, 0)
                        if (sz < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx >= 0) {
                    idle = 0
                    val render = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    if (render) {
                        frameSignal.drainPermits()
                        dec.releaseOutputBuffer(outIdx, true)
                        awaitFrame()
                        val st = requireNotNull(surfaceTexture) {
                            "TemporalProbe received a rendered frame before SurfaceTexture initialization"
                        }
                        st.updateTexImage()
                        st.getTransformMatrix(texMatrix)
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, probeFbo)
                        GLES30.glViewport(0, 0, PROBE_SIZE, PROBE_SIZE)
                        GLES20.glUseProgram(prog)
                        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                        GLES20.glUniform1i(prSamplerLoc, 0)
                        GLES20.glUniformMatrix4fv(prTexMatLoc, 1, false, texMatrix, 0)
                        drawQuad(prPosLoc, prTexLoc)
                        pixelBuf.clear()
                        GLES30.glReadPixels(0, 0, PROBE_SIZE, PROBE_SIZE, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixelBuf)
                        pixelBuf.rewind()
                        pixelBuf.get(rgba)
                        probe.push(rgba, info.presentationTimeUs)
                        decoded++
                    } else {
                        dec.releaseOutputBuffer(outIdx, false)
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    idle++
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "TemporalProbe skipped: ${t.javaClass.simpleName} - ${t.message}")
        } finally {
            try { GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0) } catch (_: Throwable) {}
            try { GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0) } catch (_: Throwable) {}
            if (probeFbo != 0) {
                try { GLES30.glDeleteFramebuffers(1, intArrayOf(probeFbo), 0) } catch (_: Throwable) {}
                probeFbo = 0
            }
            if (probeTex != 0) {
                try { GLES30.glDeleteTextures(1, intArrayOf(probeTex), 0) } catch (_: Throwable) {}
                probeTex = 0
            }
            if (probeProgram != 0) {
                try { GLES20.glDeleteProgram(probeProgram) } catch (_: Throwable) {}
                probeProgram = 0
            }
            try { dec.flush() } catch (_: Throwable) {}
            try { ex.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) } catch (_: Throwable) {}
            temporalState.reset()
            hasPrevFrame = false
            pingIdx = 0
            frameSignal.drainPermits()
        }
        confirmedCutPtsUs = if (detectCuts) probe.confirmedCutPtsUs() else emptyList()
        return probe.result()
    }

    private fun prepareAudio() {
        val track = audioTrackInSource
        if (track < 0) return
        val format = requireNotNull(videoExtractor) { "Audio preparation requested before source extractor initialization" }.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
        val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else {
            2
        }
        val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else {
            48_000
        }
        val aacProfile = if (format.containsKey(MediaFormat.KEY_AAC_PROFILE)) {
            format.getInteger(MediaFormat.KEY_AAC_PROFILE)
        } else {
            MediaCodecInfo.CodecProfileLevel.AACObjectLC
        }
        val needsTranscode = !mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) ||
            channels != 2 ||
            sampleRate != 48_000 ||
            aacProfile != MediaCodecInfo.CodecProfileLevel.AACObjectLC

        audioSource = if (needsTranscode) {
            StereoAacTranscoder(context, sourceUri, track).transcode()
        } else {
            PassthroughAudioSource(context, sourceUri, track)
        }
    }

    private fun createOutput() {
        val rawFile = File(context.cacheDir, "snaphd_raw_${System.nanoTime()}.mp4")
        rawOutputFile = rawFile
        val mux = MediaMuxer(rawFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        mux.setOrientationHint(0)
        muxer = mux
    }

    private fun startMuxer(videoOutputFormat: MediaFormat) {
        Log.i(TAG, "encoder output format: $videoOutputFormat")
        if (muxerStarted) throw IllegalStateException("Encoder output format changed twice")
        val mux = requireNotNull(muxer) { "Muxer output format arrived before output muxer initialization" }
        videoTrackIndex = mux.addTrack(videoOutputFormat)
        val audio = audioSource
        if (audio != null) audioTrackIndex = mux.addTrack(audio.format)
        encodedOutputLevel = if (videoOutputFormat.containsKey(MediaFormat.KEY_LEVEL)) videoOutputFormat.getInteger(MediaFormat.KEY_LEVEL).toString() else configuredEncoderLevel
        val actualMime = videoOutputFormat.getString(MediaFormat.KEY_MIME) ?: configuredEncoderMime
        val actualProfile = if (videoOutputFormat.containsKey(MediaFormat.KEY_PROFILE)) videoOutputFormat.getInteger(MediaFormat.KEY_PROFILE).toString() else configuredEncoderProfile
        val actualBitrate = if (videoOutputFormat.containsKey(MediaFormat.KEY_BIT_RATE)) videoOutputFormat.getInteger(MediaFormat.KEY_BIT_RATE) else configuredBitrate
        val actualFps = if (videoOutputFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) videoOutputFormat.getInteger(MediaFormat.KEY_FRAME_RATE) else outFps
        val actualWidth = if (videoOutputFormat.containsKey(MediaFormat.KEY_WIDTH)) videoOutputFormat.getInteger(MediaFormat.KEY_WIDTH) else outWidth
        val actualHeight = if (videoOutputFormat.containsKey(MediaFormat.KEY_HEIGHT)) videoOutputFormat.getInteger(MediaFormat.KEY_HEIGHT) else outHeight
        val actualBitrateMode = if (videoOutputFormat.containsKey(MediaFormat.KEY_BITRATE_MODE)) videoOutputFormat.getInteger(MediaFormat.KEY_BITRATE_MODE).toString() else configuredBitrateMode
        Log.i(TAG, "encoder_actual mime=$actualMime profile=$actualProfile tier=$configuredEncoderTier level=$encodedOutputLevel bitrateMode=$actualBitrateMode bitrate=$actualBitrate fps=$actualFps size=${actualWidth}x$actualHeight codec=${encoder?.name}")
        mux.start()
        muxerStarted = true
    }

    private fun writeAudioUpTo(limitUs: Long) {
        val audio = audioSource ?: return
        val mux = muxer ?: return
        if (!muxerStarted || audioTrackIndex < 0) return
        while (true) {
            val pts = audio.peekPtsUs()
            if (pts < 0L) return
            if (pts - timeBaseUs > limitUs) return
            if (!audio.writeNext(mux, audioTrackIndex, timeBaseUs)) return
        }
    }

    private fun finishOutput(): Uri {
        requireNotNull(encoder) { "Output finalization requested before encoder initialization" }.signalEndOfInputStream()
        drainVideoEncoder(true)
        val inputKeyFrameRate = fpsKeyOrNeg(inputVideoFormat)
        val encodedSpanUs = if (
            encodedVideoFrames > 1L &&
            firstEncodedPtsUs != Long.MIN_VALUE &&
            lastEncodedPtsUs > firstEncodedPtsUs
        ) {
            lastEncodedPtsUs - firstEncodedPtsUs
        } else {
            0L
        }
        val actualEncodedFps = if (encodedSpanUs > 0L) {
            (encodedVideoFrames - 1L) * 1_000_000.0 / encodedSpanUs.toDouble()
        } else {
            0.0
        }
        val encodedDurationUs = if (encodedSpanUs > 0L) {
            encodedSpanUs + encodedSpanUs / (encodedVideoFrames - 1L)
        } else if (encodedVideoFrames == 1L) {
            1_000_000L / outFps
        } else {
            0L
        }
        Log.i(TAG, "pts_delta_stats count=$ptsDeltaCount minUs=${if (ptsDeltaCount > 0) ptsDeltaMinUs else 0L} maxUs=${if (ptsDeltaCount > 0) ptsDeltaMaxUs else 0L} meanUs=${if (ptsDeltaCount > 0) ptsDeltaSumUs.toDouble() / ptsDeltaCount else 0.0}")
        Log.i(
            "SnapHD-fps",
            "preset=${options.colorPreset} inputKeyFrameRate=$inputKeyFrameRate " +
                "measuredExtractorFps=${streamStats?.srcFps ?: 0.0} " +
                "stepUs=${streamStats?.stepUs ?: 0.0} gridClean=${streamStats?.gridClean} " +
                "outFps=$outFps encoder=${encoder?.name} encoderLevel=$encodedOutputLevel " +
                "emittedFrames=$emittedFrames encodedOutputFrames=$encodedVideoFrames " +
                "firstEncodedPtsUs=$firstEncodedPtsUs lastEncodedPtsUs=$lastEncodedPtsUs " +
                "encodedSpanUs=$encodedSpanUs encodedOutputDurationUs=$encodedDurationUs " +
                "actualEncodedFps=$actualEncodedFps"
        )
        if (!muxerStarted) throw IllegalStateException("No video frames were encoded")
        writeAudioUpTo(Long.MAX_VALUE)

        val mux = requireNotNull(muxer) { "Muxer lifecycle invariant violated: muxer is unavailable" }
        mux.stop()
        muxerStarted = false
        mux.release()
        muxer = null

        val rawFile = rawOutputFile ?: throw IllegalStateException("Missing raw output file")
        val now = System.currentTimeMillis()
        val savedUri = SpoofPublisher.publishToReadyFolder(
            context = context,
            rawFile = rawFile,
            displayName = "SnapHD_$now.mp4",
            dateTakenMs = now
        )
        rawOutputFile = null
        return savedUri
    }

    private fun discardOutput() {
        val rawFile = rawOutputFile ?: return
        try {
            if (rawFile.exists()) rawFile.delete()
        } catch (_: Exception) {
        }
        rawOutputFile = null
    }

    private fun buildEncoderFormat(
        mime: String,
        advanced: Boolean,
        info: MediaCodecInfo? = null
    ): MediaFormat {
        val isHevc = mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)

        val caps: MediaCodecInfo.CodecCapabilities? = try {
            info?.getCapabilitiesForType(mime)
        } catch (_: Exception) {
            null
        }
        fun hasProfile(profile: Int): Boolean =
            caps?.profileLevels?.any { it.profile == profile } ?: true

        val advertisedHevcLevels = caps?.profileLevels?.filter { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }?.map { it.level }?.toSet()
        val selectedHevcLevel = if (isHevc && advanced) {
            LevelSelector.selectHevcMainTierLevel(outWidth, outHeight, outFps, advertisedHevcLevels,
                if (options.phase1b.transportPolicyV2) bitRate.toLong() else 0L)
        } else null
        if (options.phase1b.transportPolicyV2 && isHevc && advanced && selectedHevcLevel == null) {
            throw IllegalStateException("No advertised HEVC Main Tier level conforms to ${outWidth}x${outHeight}@${outFps}/${bitRate}bps")
        }
        val levelBitrateCap = when (selectedHevcLevel) {
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31 -> 10_000_000
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4 -> 12_000_000
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41 -> 20_000_000
            else -> Int.MAX_VALUE
        }
        val bitrateRange = caps?.videoCapabilities?.bitrateRange
        val requestedBps = if (bitrateRange == null) {
            if (options.phase1b.transportPolicyV2 && isHevc) minOf(bitRate, levelBitrateCap) else bitRate
        } else {
            val upper = minOf(bitrateRange.upper, if (options.phase1b.transportPolicyV2 && isHevc) levelBitrateCap else Int.MAX_VALUE)
            if (options.phase1b.transportPolicyV2 && upper < bitrateRange.lower) throw IllegalStateException("Codec bitrate range exceeds HEVC Main Tier level cap")
            bitRate.coerceIn(bitrateRange.lower, upper)
        }
        configuredEncoderMime = mime
        configuredBitrate = requestedBps
        configuredBitrateMode = if (advanced) "VBR" else "unspecified"
        configuredEncoderTier = if (isHevc && advanced) "Main" else "n/a"

        val f = MediaFormat.createVideoFormat(mime, outWidth, outHeight)
        f.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        f.setInteger(MediaFormat.KEY_BIT_RATE, requestedBps)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, outFps)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, outFps)
        }
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)


        if (advanced) {
            f.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            if (isHevc) {
                val profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                val level = selectedHevcLevel
                if (hasProfile(profile)) {
                    f.setInteger(MediaFormat.KEY_PROFILE, profile)
                    if (level != null) f.setInteger(MediaFormat.KEY_LEVEL, level)
                    configuredEncoderProfile = "HEVC Main"
                    configuredEncoderLevel = level?.toString() ?: "unspecified"
                }
            } else {
                val profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                val advertisedLevels = caps?.profileLevels?.filter { it.profile == profile }?.map { it.level }?.toSet()
                val level = LevelSelector.selectAvcLevel(outWidth, outHeight, outFps, advertisedLevels)
                if (hasProfile(profile)) {
                    f.setInteger(MediaFormat.KEY_PROFILE, profile)
                    if (level != null) f.setInteger(MediaFormat.KEY_LEVEL, level)
                    configuredEncoderProfile = "AVC High"
                    configuredEncoderLevel = level?.toString() ?: "unspecified"
                }
            }
            f.setInteger(MediaFormat.KEY_PRIORITY, 1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                f.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
        }
        return f
    }

    private fun isHardwareEncoderInfo(info: MediaCodecInfo): Boolean {
        if (!info.isEncoder) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            !info.isAlias && info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            !isSoftwareCodec(info)
        }
    }

    private fun createEncoder() {
        fun fitsSizeAndRate(info: MediaCodecInfo, mime: String): Boolean = try {
            info.getCapabilitiesForType(mime).videoCapabilities
                ?.areSizeAndRateSupported(outWidth, outHeight, outFps.toDouble()) ?: true
        } catch (_: Exception) { true }

        fun startWithLadder(info: MediaCodecInfo, mime: String, advanced: Boolean): Boolean {
            val isHevc = mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            val chosenProfile = if (advanced) {
                if (isHevc) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                else MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            } else 0
            val codecRef = arrayOfNulls<MediaCodec>(1)
            val optional = buildList {
                if (EncoderPolicy.allowFrameDropSupported(Build.VERSION.SDK_INT)) {
                    add(ConfigureLadder.OptionalStep<MediaFormat>("allow-frame-drop") {
                        it.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
                    })
                }
                val maxB = EncoderPolicy.resolveMaxBFrames(requestedMaxBFrames, chosenProfile, isHevc)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && maxB != null) {
                    add(ConfigureLadder.OptionalStep<MediaFormat>("max-b-frames") {
                        it.setInteger(MediaFormat.KEY_MAX_B_FRAMES, maxB)
                    })
                }
            }
            return try {
                val result = ConfigureLadder.configureAndStart(
                    createCodec = {
                        val c = MediaCodec.createByCodecName(info.name)
                        codecRef[0] = c
                        object : ConfigureLadder.CodecHandle<MediaFormat, Surface> {
                            override fun configure(format: MediaFormat) {
                                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            }
                            override fun reset() = c.reset()
                            override fun createInputSurface(): Surface = c.createInputSurface()
                            override fun start() = c.start()
                            override fun release() = c.release()
                        }
                    },
                    buildFormat = { accepted ->
                        buildEncoderFormat(mime, advanced, info).also { format ->
                            accepted.forEach { apply -> apply(format) }
                        }
                    },
                    steps = optional,
                    isKeyRejection = { t ->
                        t is IllegalArgumentException || t is UnsupportedOperationException
                    },
                    releaseSurface = { it.release() }
                )
                encoder = codecRef[0] ?: throw IllegalStateException("Encoder adapter lost codec")
                encoderInputSurface = result.surface
                Log.i(TAG, "Encoder ${info.name} up: $mime ${outWidth}x${outHeight}@${outFps} ${bitRate}bps accepted=${result.acceptedKeys} rejected=${result.rejectedKeys}")
                true
            } catch (e: Exception) {
                Log.w(TAG, "Encoder ${info.name} advanced=$advanced failed: $e")
                false
            }
        }

        val mimesToTry = if (options.phase1b.transportPolicyV2) listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
            else listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
        val allInfos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { isHardwareEncoderInfo(it) }
            .sortedBy { if (isQualcommCodec(it.name)) 0 else 1 }
        for (mime in mimesToTry) {
            val candidates = allInfos
                .filter { info -> info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
                .filter { fitsSizeAndRate(it, mime) }
            for (info in candidates) {
                if (startWithLadder(info, mime, true)) return
                if (startWithLadder(info, mime, false)) return
            }
        }
        throw IllegalStateException("No compatible hardware AVC/HEVC encoder could be configured")
    }

    private fun drainVideoEncoder(endOfStream: Boolean) {
        val enc = encoder ?: return
        var idleCount = 0
        while (true) {
            val idx = enc.dequeueOutputBuffer(encoderInfo, if (endOfStream) TIMEOUT_US else 0L)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return
                idleCount++
                if (idleCount > MAX_IDLE_LOOPS) throw IllegalStateException("Video encoder did not finish")
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                startMuxer(enc.outputFormat)
            } else if (idx >= 0) {
                idleCount = 0
                val data = enc.getOutputBuffer(idx)
                if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    encoderInfo.size = 0
                }
                if (data != null && encoderInfo.size > 0 && muxerStarted) {
                    data.position(encoderInfo.offset)
                    data.limit(encoderInfo.offset + encoderInfo.size)
                    requireNotNull(muxer) { "Encoded video sample arrived before muxer initialization" }.writeSampleData(videoTrackIndex, data, encoderInfo)
                    encodedVideoFrames++
                    if (firstEncodedPtsUs == Long.MIN_VALUE) firstEncodedPtsUs = encoderInfo.presentationTimeUs
                    lastEncodedPtsUs = encoderInfo.presentationTimeUs
                    writeAudioUpTo(encoderInfo.presentationTimeUs)
                }
                val eos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                enc.releaseOutputBuffer(idx, false)
                if (eos) return
            }
        }
    }

    private fun setupEglContextOnly() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) throw RuntimeException("No EGL display")
        eglDisplay = display
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw RuntimeException("eglInitialize failed")
        }

        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw RuntimeException("No suitable EGL ES3 config")
        }
        val config = requireNotNull(configs[0]) { "EGL returned a positive config count but no config object" }
        eglConfig = config

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (ctx == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext ES3 failed")
        eglContext = ctx

        val pbufAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        val dummy = EGL14.eglCreatePbufferSurface(display, config, pbufAttribs, 0)
        if (dummy == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreatePbufferSurface failed")
        eglDummySurface = dummy

        if (!EGL14.eglMakeCurrent(display, dummy, dummy, ctx)) {
            throw RuntimeException("eglMakeCurrent (pbuffer) failed")
        }
        Log.i(TAG, "GL_RENDERER=${GLES20.glGetString(GLES20.GL_RENDERER)} path=inline_v8")
    }

    private fun attachEncoderEglSurface() {
        val display = eglDisplay
        val config = requireNotNull(eglConfig) { "Encoder EGL surface requested before EGL config initialization" }
        val ctx = eglContext
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val surface = EGL14.eglCreateWindowSurface(display, config, encoderInputSurface, surfaceAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface failed")
        eglSurface = surface

        if (!EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
            throw RuntimeException("eglMakeCurrent (window) failed")
        }
        if (eglDummySurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, eglDummySurface)
            eglDummySurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun setupDecoderSurface() {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val thread = HandlerThread("SnapHD-FrameListener").apply { start() }
        frameThread = thread

        val st = SurfaceTexture(oesTextureId)
        st.setOnFrameAvailableListener(
            SurfaceTexture.OnFrameAvailableListener { _ -> frameSignal.release() },
            Handler(thread.looper)
        )
        surfaceTexture = st
        decoderSurface = Surface(st)
    }

    private fun setupGlProgramsAndPool() {
        preSdrProgram = GlUtil.createProgram(COLOR_VERTEX_SHADER, PRE_SDR_FRAGMENT_SHADER)
        pPositionLoc = GLES20.glGetAttribLocation(preSdrProgram, "aPosition")
        pTexCoordLoc = GLES20.glGetAttribLocation(preSdrProgram, "aTextureCoord")
        pMvpLoc = GLES20.glGetUniformLocation(preSdrProgram, "uMvpMatrix")
        pTexLoc = GLES20.glGetUniformLocation(preSdrProgram, "uTexMatrix")
        pSamplerLoc = GLES20.glGetUniformLocation(preSdrProgram, "sTexture")
        pHoldLoc = GLES20.glGetUniformLocation(preSdrProgram, "uHoldTex")
        pHdrTypeLoc = GLES20.glGetUniformLocation(preSdrProgram, "uHdrType")
        pUseBlendLoc = GLES20.glGetUniformLocation(preSdrProgram, "uUseBlend")
        pBlendTauLoc = GLES20.glGetUniformLocation(preSdrProgram, "uBlendTau")
        pTexelSizeLoc = GLES20.glGetUniformLocation(preSdrProgram, "uTexelSize")
        pDownRatioLoc = GLES20.glGetUniformLocation(preSdrProgram, "uDownRatio")
        pUvMinLoc = GLES20.glGetUniformLocation(preSdrProgram, "uUvMin")
        pUvMaxLoc = GLES20.glGetUniformLocation(preSdrProgram, "uUvMax")
        pOutGammaLoc = GLES20.glGetUniformLocation(preSdrProgram, "uOutGamma")

        wienerProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, WIENER_7TAP_SHADER)
        wPosLoc = GLES20.glGetAttribLocation(wienerProgram, "aPosition")
        wTexLoc = GLES20.glGetAttribLocation(wienerProgram, "aTextureCoord")
        wSrcLoc = GLES20.glGetUniformLocation(wienerProgram, "uSrcTex")
        wOrigLoc = GLES20.glGetUniformLocation(wienerProgram, "uOrigTex")
        wAxisLoc = GLES20.glGetUniformLocation(wienerProgram, "uAxis")
        wLimitLoc = GLES20.glGetUniformLocation(wienerProgram, "uUseLimit")
        wMeanBlurLoc = GLES20.glGetUniformLocation(wienerProgram, "uDisableMeanBlur")

        pyrReduceProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, PYR_REDUCE_SHADER)
        redPosLoc = GLES20.glGetAttribLocation(pyrReduceProgram, "aPosition")
        redTexLoc = GLES20.glGetAttribLocation(pyrReduceProgram, "aTextureCoord")
        redSrcLoc = GLES20.glGetUniformLocation(pyrReduceProgram, "uSrcTex")
        redAxisLoc = GLES20.glGetUniformLocation(pyrReduceProgram, "uAxis")

        pyrLapProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, PYR_LAPLACIAN_SHADER)
        lapPosLoc = GLES20.glGetAttribLocation(pyrLapProgram, "aPosition")
        lapTexLoc = GLES20.glGetAttribLocation(pyrLapProgram, "aTextureCoord")
        lapFineLoc = GLES20.glGetUniformLocation(pyrLapProgram, "uFineTex")
        lapCoarseLoc = GLES20.glGetUniformLocation(pyrLapProgram, "uCoarseTex")

        pyrReconProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, PYR_RECON_BAND_SHADER)
        recPosLoc = GLES20.glGetAttribLocation(pyrReconProgram, "aPosition")
        recTexLoc = GLES20.glGetAttribLocation(pyrReconProgram, "aTextureCoord")
        recLapLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uLapTex")
        recCoarseLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uCoarseTex")
        recL0Loc = GLES20.glGetUniformLocation(pyrReconProgram, "uL0Tex")
        recG1Loc = GLES20.glGetUniformLocation(pyrReconProgram, "uG1Tex")
        recGainLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uGain")
        recSigmaLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uSigmaR")
        recSaoLamLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uSaoLambda")
        recSaoTauLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uSaoTau")
        recNoiseLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uNoiseFloor")
        recClipLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uHighClip")
        recLevelLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uLevel")

        clarityGradeProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER,
            if (options.phase1b.textureConfidenceV2 || options.phase1b.colorModelV2) CLARITY_GRADE_SHADER else CLARITY_GRADE_LEGACY_SHADER)
        cgPosLoc = GLES20.glGetAttribLocation(clarityGradeProgram, "aPosition")
        cgTexLoc = GLES20.glGetAttribLocation(clarityGradeProgram, "aTextureCoord")
        cgL0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uL0Tex")
        cgR1Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uR1Tex")
        cgGain0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uGain0")
        cgSigma0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uSigmaR0")
        cgNoiseLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uNoiseFloor")
        cgMicroLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uMicroContrast")
        cgVibLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uVibrancy")
        cgShadowLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uShadowLift")
        cgBroadContrastLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uBroadContrast")
        cgBroadStrengthLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uBroadStrength")
        cgBfEffLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uBfEff")
        if (options.phase1b.broadContrast) {
            bfInitProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, GUIDED_BF_INIT_SHADER)
            bfInitPosLoc = GLES20.glGetAttribLocation(bfInitProgram, "aPosition")
            bfInitTexLoc = GLES20.glGetAttribLocation(bfInitProgram, "aTextureCoord")
            bfInitSrcLoc = GLES20.glGetUniformLocation(bfInitProgram, "uSrc")
            bfBoxProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, GUIDED_BF_BOX_SHADER)
            bfBoxPosLoc = GLES20.glGetAttribLocation(bfBoxProgram, "aPosition")
            bfBoxTexLoc = GLES20.glGetAttribLocation(bfBoxProgram, "aTextureCoord")
            bfBoxSrcLoc = GLES20.glGetUniformLocation(bfBoxProgram, "uSrc")
            bfBoxDirLoc = GLES20.glGetUniformLocation(bfBoxProgram, "uDir")
            bfBoxRadiusLoc = GLES20.glGetUniformLocation(bfBoxProgram, "uRadius")
            bfBoxSolveLoc = GLES20.glGetUniformLocation(bfBoxProgram, "uSolveAB")
            bfBoxEpsLoc = GLES20.glGetUniformLocation(bfBoxProgram, "uEps")
            bfCombineProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, GUIDED_BF_COMBINE_SHADER)
            bfCombinePosLoc = GLES20.glGetAttribLocation(bfCombineProgram, "aPosition")
            bfCombineTexLoc = GLES20.glGetAttribLocation(bfCombineProgram, "aTextureCoord")
            bfCombineM1Loc = GLES20.glGetUniformLocation(bfCombineProgram, "uM1")
            bfCombineM2Loc = GLES20.glGetUniformLocation(bfCombineProgram, "uM2")
            bfCombineM3Loc = GLES20.glGetUniformLocation(bfCombineProgram, "uM3")
        }

        temporalSsimProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER,
            if (options.phase1b.preGradeTemporal) TEMPORAL_SSIM_SHADER else TEMPORAL_SSIM_LEGACY_SHADER)
        tsPosLoc = GLES20.glGetAttribLocation(temporalSsimProgram, "aPosition")
        tsTexLoc = GLES20.glGetAttribLocation(temporalSsimProgram, "aTextureCoord")
        tsCurrLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uCurrentFrame")
        tsHistLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uHistoryFrame")
        tsMinAlphaLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uMinAlpha")
        tsGammaLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uVarianceGamma")
        tsValidLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uHistoryValid")
        tsMotionBlurEnabledLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uMotionBlurEnabled")
        tsThreshSpaceLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uThreshSpace")
        tsPreGradeLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uPreGradeTemporal")
        tsAlphaChromaLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uAlphaChroma")
        tsAlphaLumaNoisyLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uAlphaLumaNoisy")
        tsAlphaTextureLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uAlphaTexture")
        tsAlphaUncertainLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uAlphaUncertain")
        tsTextureConfidenceLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uTextureConfidenceV2")
        tsSigmaNLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uSigmaN")
        recEoEnabledLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uEoEnabled")
        recThreshSpaceLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uThreshSpace")
        cgChromaSmoothEnabledLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uChromaSmoothEnabled")
        cgToneModeLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uToneMode")
        cgToneLiftLambdaLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uToneLiftLambda")
        cgAppearanceModeLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uAppearanceMode")
        cgToneStrengthLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uToneStrength")
        cgToneKnotsXLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uToneKnotsX[0]")
        cgToneKnotsYLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uToneKnotsY[0]")
        cgToneTangentsLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uToneTangents[0]")
        cgThreshSpaceLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uThreshSpace")
        cgTextureConfidenceLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uTextureConfidenceV2")
        cgSigmaNLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uSigmaN")
        cgColorModelV2Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uColorModelV2")
        if (options.phase1b.finalAcutance) {
            finalAcutanceProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, FINAL_ACUTANCE_SHADER)
            acutPosLoc = GLES20.glGetAttribLocation(finalAcutanceProgram, "aPosition")
            acutTexLoc = GLES20.glGetAttribLocation(finalAcutanceProgram, "aTextureCoord")
            acutSrcLoc = GLES20.glGetUniformLocation(finalAcutanceProgram, "uSrc")
            acutSigmaNLoc = GLES20.glGetUniformLocation(finalAcutanceProgram, "uSigmaN")
        }

        blitProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, BLIT_OETF_DITHER_SHADER)
        bPositionLoc = GLES20.glGetAttribLocation(blitProgram, "aPosition")
        bTexCoordLoc = GLES20.glGetAttribLocation(blitProgram, "aTextureCoord")
        bTexLoc = GLES20.glGetUniformLocation(blitProgram, "sTex")

        val useWiener = options.colorPreset == ColorPreset.SNAPHD_VIVID && options.phase1b.wiener7Tap

        val dims = HashMap<String, IntArray>().apply {
            put("G0", intArrayOf(outWidth, outHeight))
            if (useWiener) {
                put("WTmp", intArrayOf(outWidth, outHeight))
                put("G0W", intArrayOf(outWidth, outHeight))
            }
            put("G1Tmp", intArrayOf(w1, outHeight))
            put("G1", intArrayOf(w1, h1))
            put("G2Tmp", intArrayOf(w2, h1))
            put("G2", intArrayOf(w2, h2))
            put("G3Tmp", intArrayOf(w3, h2))
            put("G3", intArrayOf(w3, h3))
            put("L2", intArrayOf(w2, h2))
            put("L1", intArrayOf(w1, h1))
            put("L0", intArrayOf(outWidth, outHeight))
            put("R2", intArrayOf(w2, h2))
            put("R1", intArrayOf(w1, h1))
            put("work", intArrayOf(outWidth, outHeight))
            put("ping0", intArrayOf(outWidth, outHeight))
            put("ping1", intArrayOf(outWidth, outHeight))
            if (options.phase1b.finalAcutance) put("acutOut", intArrayOf(outWidth, outHeight))
            if (useDropBlend) put("hold", intArrayOf(outWidth, outHeight))
            if (options.phase1b.broadContrast) {
                val qw = maxOf(1, outWidth / 4)
                val qh = maxOf(1, outHeight / 4)
                for (name in listOf("bfSrc", "bfTmp", "bfAB", "bfM1", "bfM2", "bfM3", "bfEff")) {
                    put(name, intArrayOf(qw, qh))
                }
            }
        }

        val bfPasses = if (options.phase1b.broadContrast) listOf(
            AliasPass("bf_init", listOf(if (useWiener) "G0W" else "G0"), "bfSrc"),
            AliasPass("bf_ph1", listOf("bfSrc"), "bfTmp"),
            AliasPass("bf_pv1", listOf("bfTmp"), "bfAB"),
            AliasPass("bf_ah1", listOf("bfAB"), "bfTmp"),
            AliasPass("bf_av1", listOf("bfTmp"), "bfM1"),
            AliasPass("bf_ph2", listOf("bfSrc"), "bfTmp"),
            AliasPass("bf_pv2", listOf("bfTmp"), "bfAB"),
            AliasPass("bf_ah2", listOf("bfAB"), "bfTmp"),
            AliasPass("bf_av2", listOf("bfTmp"), "bfM2"),
            AliasPass("bf_ph3", listOf("bfSrc"), "bfTmp"),
            AliasPass("bf_pv3", listOf("bfTmp"), "bfAB"),
            AliasPass("bf_ah3", listOf("bfAB"), "bfTmp"),
            AliasPass("bf_av3", listOf("bfTmp"), "bfM3"),
            AliasPass("bf_combine", listOf("bfM1", "bfM2", "bfM3"), "bfEff")
        ) else emptyList()

        val legacyPasses = if (useWiener) {
            listOf(
                AliasPass("cvt", emptyList(), "G0"),
                AliasPass("wienerH", listOf("G0"), "WTmp"),
                AliasPass("wienerV", listOf("WTmp", "G0"), "G0W"),
                AliasPass("g1h", listOf("G0W"), "G1Tmp"),
                AliasPass("g1v", listOf("G1Tmp"), "G1"),
                AliasPass("g2h", listOf("G1"), "G2Tmp"),
                AliasPass("g2v", listOf("G2Tmp"), "G2"),
                AliasPass("g3h", listOf("G2"), "G3Tmp"),
                AliasPass("g3v", listOf("G3Tmp"), "G3"),
                AliasPass("L2", listOf("G2", "G3"), "L2"),
                AliasPass("L1", listOf("G1", "G2"), "L1"),
                AliasPass("L0", listOf("G0W", "G1"), "L0"),
                AliasPass("R2", listOf("L2", "G3", "L0", "G1"), "R2"),
                AliasPass("R1", listOf("L1", "R2", "L0", "G1"), "R1")
            ) + bfPasses + listOf(
                AliasPass("R0", listOf("L0", "R1"), "work"),
                AliasPass("post0", listOf("work", "ping0"), "ping1")
            )
        } else {
            listOf(
                AliasPass("cvt", emptyList(), "G0"),
                AliasPass("g1h", listOf("G0"), "G1Tmp"),
                AliasPass("g1v", listOf("G1Tmp"), "G1"),
                AliasPass("g2h", listOf("G1"), "G2Tmp"),
                AliasPass("g2v", listOf("G2Tmp"), "G2"),
                AliasPass("g3h", listOf("G2"), "G3Tmp"),
                AliasPass("g3v", listOf("G3Tmp"), "G3"),
                AliasPass("L2", listOf("G2", "G3"), "L2"),
                AliasPass("L1", listOf("G1", "G2"), "L1"),
                AliasPass("L0", listOf("G0", "G1"), "L0"),
                AliasPass("R2", listOf("L2", "G3", "L0", "G1"), "R2"),
                AliasPass("R1", listOf("L1", "R2", "L0", "G1"), "R1")
            ) + bfPasses + listOf(
                AliasPass("R0", listOf("L0", "R1"), "work"),
                AliasPass("post0", listOf("work", "ping0"), "ping1")
            )
        }
        val preGradeTemporal = options.phase1b.preGradeTemporal
        val preTempSrc = if (useWiener) "G0W" else "G0"
        val passes = if (preGradeTemporal) {
            val temporalSeeds = listOf(
                AliasPass("preTemporal0", listOf(preTempSrc, "ping1"), "ping0"),
                AliasPass("preTemporal1", listOf(preTempSrc, "ping0"), "ping1")
            )
            buildPreGradeTemporalPasses(
                legacyPasses = legacyPasses,
                temporalSeeds = temporalSeeds,
                useWiener = useWiener,
                finalAcutance = options.phase1b.finalAcutance
            )
        } else {
            legacyPasses + if (options.phase1b.finalAcutance) {
                listOf(AliasPass("finalAcutance", listOf("ping1", "ping0"), "acutOut"))
            } else emptyList()
        }
        val pinned = HashSet<String>().apply {
            add("ping0")
            add("ping1")
            if (useDropBlend) add("hold")
            if (options.phase1b.broadContrast) add("bfEff")
        }
        val linearSlots = if (options.phase1b.broadContrast) setOf("bfEff") else emptySet()
        val plan = V8FboAliasPlan.build(passes, dims, pinned, linearSlots)
        fboPool = FboPool(plan).also { it.create() }

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun updateUvBounds() {
        uvTmpIn[0] = 0f; uvTmpIn[1] = 0f; uvTmpIn[2] = 0f; uvTmpIn[3] = 1f
        Matrix.multiplyMV(uvTmpA, 0, texMatrix, 0, uvTmpIn, 0)
        uvTmpIn[0] = 1f; uvTmpIn[1] = 1f
        Matrix.multiplyMV(uvTmpB, 0, texMatrix, 0, uvTmpIn, 0)
        uvMinX = minOf(uvTmpA[0], uvTmpB[0])
        uvMaxX = maxOf(uvTmpA[0], uvTmpB[0])
        uvMinY = minOf(uvTmpA[1], uvTmpB[1])
        uvMaxY = maxOf(uvTmpA[1], uvTmpB[1])
    }

    private fun drawQuad(posLoc: Int, texLoc: Int) {
        quadVertices.position(0)
        quadTexCoords.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 8, quadVertices)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 8, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
    }

    private fun runWienerPass(
        srcName: String,
        origName: String,
        dstName: String,
        ax: Int,
        ay: Int,
        useLimit: Boolean
    ) {
        val pool = requireNotNull(fboPool) { "V4 color pass invoked before FBO pool initialization" }
        pool.beginWrite(dstName)
        GLES20.glUseProgram(wienerProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(srcName))
        GLES20.glUniform1i(wSrcLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useLimit) pool.texOf(origName) else 0)
        GLES20.glUniform1i(wOrigLoc, 1)
        GLES30.glUniform2i(wAxisLoc, ax, ay)
        GLES30.glUniform1i(wLimitLoc, if (useLimit) 1 else 0)
        GLES30.glUniform1i(wMeanBlurLoc, if (options.phase1b.disableWienerMeanBlur) 1 else 0)
        drawQuad(wPosLoc, wTexLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun runReducePass(srcName: String, dstName: String, ax: Int, ay: Int) {
        val pool = requireNotNull(fboPool) { "V4 color pass invoked before FBO pool initialization" }
        pool.beginWrite(dstName)
        GLES20.glUseProgram(pyrReduceProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(srcName))
        GLES20.glUniform1i(redSrcLoc, 0)
        GLES30.glUniform2i(redAxisLoc, ax, ay)
        drawQuad(redPosLoc, redTexLoc)
    }

    private fun runLaplacianPass(fineName: String, coarseName: String, dstName: String) {
        val pool = requireNotNull(fboPool) { "V4 color pass invoked before FBO pool initialization" }
        pool.beginWrite(dstName)
        GLES20.glUseProgram(pyrLapProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(fineName))
        GLES20.glUniform1i(lapFineLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(coarseName))
        GLES20.glUniform1i(lapCoarseLoc, 1)
        drawQuad(lapPosLoc, lapTexLoc)
    }

    private fun captureHoldFrame() {
        runPreSdrTo("hold", blendWithHold = false)
        holdValid = true
    }

    private fun runPreSdrTo(dstName: String, blendWithHold: Boolean) {
        val pool = requireNotNull(fboPool) { "V4 color pass invoked before FBO pool initialization" }
        pool.beginWrite(dstName)
        GLES20.glUseProgram(preSdrProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(pSamplerLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (blendWithHold) pool.texOf("hold") else 0)
        GLES20.glUniform1i(pHoldLoc, 1)
        if (blendWithHold) {
            GLES20.glUniform1i(pUseBlendLoc, 1)
            GLES20.glUniform2f(pBlendTauLoc, blendTauX, blendTauY)
        } else {
            GLES20.glUniform1i(pUseBlendLoc, 0)
            GLES20.glUniform2f(pBlendTauLoc, 0.01f, 0.03f)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(pHdrTypeLoc, hdrType)

        val texelX = 1f / codedWidth.coerceAtLeast(1).toFloat()
        val texelY = 1f / codedHeight.coerceAtLeast(1).toFloat()
        val outStep = (maxOf(codedWidth, codedHeight).toFloat() /
            maxOf(outWidth, outHeight).coerceAtLeast(1).toFloat()).coerceAtLeast(1f)
        GLES20.glUniform2f(pTexelSizeLoc, texelX, texelY)
        GLES20.glUniform1f(pDownRatioLoc, outStep)
        GLES20.glUniform2f(pUvMinLoc, uvMinX, uvMinY)
        GLES20.glUniform2f(pUvMaxLoc, uvMaxX, uvMaxY)
        GLES20.glUniform1i(pOutGammaLoc, 0)
        GLES20.glUniformMatrix4fv(pMvpLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(pTexLoc, 1, false, texMatrix, 0)
        drawQuad(pPositionLoc, pTexCoordLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }


    private fun runGuidedContrastPasses(sourceName: String) {
        val pool = requireNotNull(fboPool) { "V4 color pass invoked before FBO pool initialization" }
        val radii = quarterRadii(outWidth, outHeight)
        pool.beginWrite("bfSrc")
        GLES20.glUseProgram(bfInitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(sourceName))
        GLES20.glUniform1i(bfInitSrcLoc, 0)
        drawQuad(bfInitPosLoc, bfInitTexLoc)
        fun boxPass(srcName: String, dstName: String, dir: Int, radius: Int, solveAB: Boolean) {
            pool.beginWrite(dstName)
            GLES20.glUseProgram(bfBoxProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(srcName))
            GLES20.glUniform1i(bfBoxSrcLoc, 0)
            GLES20.glUniform1i(bfBoxDirLoc, dir)
            GLES20.glUniform1i(bfBoxRadiusLoc, radius.coerceIn(0, 32))
            GLES20.glUniform1i(bfBoxSolveLoc, if (solveAB) 1 else 0)
            GLES20.glUniform1f(bfBoxEpsLoc, 0.01f)
            drawQuad(bfBoxPosLoc, bfBoxTexLoc)
        }
        fun scale(radius: Int, dst: String) {
            boxPass("bfSrc", "bfTmp", 0, radius, false)
            boxPass("bfTmp", "bfAB", 1, radius, true)
            boxPass("bfAB", "bfTmp", 0, radius, false)
            boxPass("bfTmp", dst, 1, radius, false)
        }
        scale(radii.r1, "bfM1")
        scale(radii.r2, "bfM2")
        scale(radii.r3, "bfM3")
        pool.beginWrite("bfEff")
        GLES20.glUseProgram(bfCombineProgram)
        for (i in 0..2) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("bfM" + (i + 1)))
        }
        GLES20.glUniform1i(bfCombineM1Loc, 0)
        GLES20.glUniform1i(bfCombineM2Loc, 1)
        GLES20.glUniform1i(bfCombineM3Loc, 2)
        drawQuad(bfCombinePosLoc, bfCombineTexLoc)
        for (i in 0..2) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun drawFinalAcutance(srcName: String) {
        val pool = requireNotNull(fboPool) { "V4 color pass invoked before FBO pool initialization" }
        pool.beginWrite("acutOut")
        GLES20.glUseProgram(finalAcutanceProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(srcName))
        GLES20.glUniform1i(acutSrcLoc, 0)
        GLES20.glUniform1f(acutSigmaNLoc, resolvedSigmaN)
        drawQuad(acutPosLoc, acutTexLoc)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun drawColorPass(blendWithHold: Boolean, temporalStep: TemporalState.Step) {
        val pool = requireNotNull(fboPool) { "V4 color pass invoked before FBO pool initialization" }
        val currPingName = if (pingIdx == 0) "ping0" else "ping1"
        val prevPingName = if (pingIdx == 0) "ping1" else "ping0"
        val preGradeTemporal = options.phase1b.preGradeTemporal
        val textureConfidenceV2 = options.phase1b.textureConfidenceV2
        val finalAcutance = options.phase1b.finalAcutance
        val sigmaN = resolvedSigmaN

        runPreSdrTo("G0", blendWithHold)
        if (options.colorPreset == ColorPreset.NATURAL) {
            GLES20.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, outWidth, outHeight)
            GLES20.glUseProgram(blitProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("G0"))
            GLES20.glUniform1i(bTexLoc, 0)
            drawQuad(bPositionLoc, bTexCoordLoc)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            return
        }

        val useWiener = options.colorPreset == ColorPreset.SNAPHD_VIVID && options.phase1b.wiener7Tap
        val preTempSrc = if (useWiener) {
            runWienerPass(srcName = "G0", origName = "G0", dstName = "WTmp", ax = 1, ay = 0, useLimit = false)
            runWienerPass(srcName = "WTmp", origName = "G0", dstName = "G0W", ax = 0, ay = 1, useLimit = true)
            "G0W"
        } else "G0"

        fun runTemporalPass(srcName: String) {
            pool.beginWrite(currPingName)
            GLES20.glUseProgram(temporalSsimProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(srcName))
            GLES20.glUniform1i(tsCurrLoc, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(prevPingName))
            GLES20.glUniform1i(tsHistLoc, 1)
            GLES20.glUniform1f(tsMinAlphaLoc, temporalStep.alpha)
            GLES20.glUniform1f(tsGammaLoc, 1.20f)
            GLES20.glUniform1i(tsMotionBlurEnabledLoc, if (options.phase1b.motionBlur) 1 else 0)
            GLES20.glUniform1i(tsThreshSpaceLoc, options.phase1b.threshSpace)
            GLES20.glUniform1f(tsValidLoc, if (temporalStep.valid && hasPrevFrame) 1f else 0f)
            GLES20.glUniform1i(tsPreGradeLoc, if (preGradeTemporal) 1 else 0)
            GLES20.glUniform1f(tsAlphaChromaLoc, temporalAlpha(temporalStep.dtSec, TAU_CHROMA_SEC))
            GLES20.glUniform1f(tsAlphaLumaNoisyLoc, temporalAlpha(temporalStep.dtSec, TAU_LUMA_NOISY_SEC))
            GLES20.glUniform1f(tsAlphaTextureLoc, temporalAlpha(temporalStep.dtSec, TAU_TEXTURE_SEC))
            GLES20.glUniform1f(tsAlphaUncertainLoc, temporalAlpha(temporalStep.dtSec, TAU_UNCERTAIN_SEC))
            GLES20.glUniform1i(tsTextureConfidenceLoc, if (textureConfidenceV2) 1 else 0)
            GLES20.glUniform1f(tsSigmaNLoc, sigmaN)
            drawQuad(tsPosLoc, tsTexLoc)
            for (u in 3 downTo 0) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + u)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            }
        }

        val pyramidSource = if (preGradeTemporal) {
            runTemporalPass(preTempSrc)
            currPingName
        } else preTempSrc

        runReducePass(pyramidSource, "G1Tmp", 1, 0)
        runReducePass("G1Tmp", "G1", 0, 1)
        runReducePass("G1", "G2Tmp", 1, 0)
        runReducePass("G2Tmp", "G2", 0, 1)
        runReducePass("G2", "G3Tmp", 1, 0)
        runReducePass("G3Tmp", "G3", 0, 1)
        runLaplacianPass(pyramidSource, "G1", "L0")
        runLaplacianPass("G1", "G2", "L1")
        runLaplacianPass("G2", "G3", "L2")

        pool.beginWrite("R2")
        GLES20.glUseProgram(pyrReconProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("L2"))
        GLES20.glUniform1i(recLapLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("G3"))
        GLES20.glUniform1i(recCoarseLoc, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("L0"))
        GLES20.glUniform1i(recL0Loc, 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("G1"))
        GLES20.glUniform1i(recG1Loc, 3)
        GLES20.glUniform1f(recGainLoc, if (options.phase1b.broadContrast) 0.10f else 0.26f)
        GLES20.glUniform1i(recEoEnabledLoc, if (options.phase1b.eoCurvature) 1 else 0)
        GLES20.glUniform1i(recThreshSpaceLoc, options.phase1b.threshSpace)
        GLES20.glUniform1f(recSigmaLoc, 0.12f)
        GLES20.glUniform1f(recSaoLamLoc, 0.0f)
        GLES20.glUniform1f(recSaoTauLoc, 0.035f)
        GLES20.glUniform1f(recNoiseLoc, 0.008f)
        GLES20.glUniform1f(recClipLoc, 0.055f)
        GLES30.glUniform1i(recLevelLoc, 2)
        drawQuad(recPosLoc, recTexLoc)

        pool.beginWrite("R1")
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("L1"))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("R2"))
        GLES20.glUniform1f(recGainLoc, if (!options.phase1b.r1Gain) 0.0f else if (options.phase1b.broadContrast) 0.05f else 0.06f)
        GLES20.glUniform1f(recSigmaLoc, 0.08f)
        GLES20.glUniform1f(recSaoLamLoc, 0.024f)
        GLES20.glUniform1f(recClipLoc, 0.055f)
        GLES30.glUniform1i(recLevelLoc, 1)
        drawQuad(recPosLoc, recTexLoc)

        if (options.phase1b.broadContrast) runGuidedContrastPasses(pyramidSource)
        pool.beginWrite("work")
        GLES20.glUseProgram(clarityGradeProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("L0"))
        GLES20.glUniform1i(cgL0Loc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("R1"))
        GLES20.glUniform1i(cgR1Loc, 1)
        GLES20.glUniform1i(cgBroadContrastLoc, if (options.phase1b.broadContrast) 1 else 0)
        GLES20.glUniform1f(cgBroadStrengthLoc, options.phase1b.broadStrength)
        if (options.phase1b.broadContrast) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("bfEff"))
            GLES20.glUniform1i(cgBfEffLoc, 2)
        }
        GLES20.glUniform1f(cgGain0Loc, if (options.phase1b.broadContrast) 0.06f else 0.09f)
        GLES20.glUniform1f(cgSigma0Loc, 0.14f)
        GLES20.glUniform1f(cgNoiseLoc, 0.012f)
        GLES20.glUniform1f(cgMicroLoc, if (options.phase1b.broadContrast) 0.16f else 0.48f)
        GLES20.glUniform1f(cgVibLoc, 0.62f)
        GLES20.glUniform1f(cgShadowLoc, 0.18f)
        GLES20.glUniform1i(cgChromaSmoothEnabledLoc, if (options.phase1b.chromaSmooth) 1 else 0)
        GLES20.glUniform1i(cgToneModeLoc, options.phase1b.toneMode)
        GLES20.glUniform1f(cgToneLiftLambdaLoc, options.phase1b.toneLiftLambda.coerceIn(0f, 1f))
        GLES20.glUniform1i(cgAppearanceModeLoc, options.phase1b.appearanceMode)
        GLES20.glUniform1f(cgToneStrengthLoc, options.phase1b.toneStrength)
        GLES20.glUniform1fv(cgToneKnotsXLoc, 13, RadianceToneMath.KNOTS_X, 0)
        GLES20.glUniform1fv(cgToneKnotsYLoc, 13, RadianceToneMath.KNOTS_Y, 0)
        GLES20.glUniform1fv(cgToneTangentsLoc, 13, RadianceToneMath.TANGENTS, 0)
        GLES20.glUniform1i(cgThreshSpaceLoc, options.phase1b.threshSpace)
        GLES20.glUniform1i(cgTextureConfidenceLoc, if (textureConfidenceV2) 1 else 0)
        GLES20.glUniform1f(cgSigmaNLoc, sigmaN)
        if (cgColorModelV2Loc >= 0) {
            GLES20.glUniform1i(cgColorModelV2Loc, if (options.phase1b.colorModelV2) 1 else 0)
        }
        drawQuad(cgPosLoc, cgTexLoc)

        if (!preGradeTemporal) runTemporalPass("work")
        val finalOut = if (finalAcutance) {
            drawFinalAcutance(if (preGradeTemporal) "work" else currPingName)
            "acutOut"
        } else if (preGradeTemporal) "work" else currPingName

        GLES20.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(blitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(finalOut))
        GLES20.glUniform1i(bTexLoc, 0)
        drawQuad(bPositionLoc, bTexCoordLoc)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        pingIdx = 1 - pingIdx
        hasPrevFrame = true
    }

    private fun safeFormatInteger(format: MediaFormat, key: String): Int? = try {
        if (format.containsKey(key)) format.getInteger(key) else null
    } catch (_: Throwable) {
        null
    }

    private fun hasHdrStaticInfo(format: MediaFormat): Boolean = try {
        if (!format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) false
        else format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.duplicate()?.hasRemaining() == true
    } catch (_: Throwable) {
        true
    }

    private fun hasTenBitOrHdrCodecProfile(format: MediaFormat): Boolean {
        val mime = try { format.getString(MediaFormat.KEY_MIME) } catch (_: Throwable) { null }
        return hasTenBitOrHdrCodecProfile(
            mime,
            safeFormatInteger(format, MediaFormat.KEY_PROFILE),
            safeFormatInteger(format, "bit-depth")
        )
    }

    private fun isVerifiedEightBitCodecProfile(format: MediaFormat): Boolean {
        val mime = try { format.getString(MediaFormat.KEY_MIME) } catch (_: Throwable) { null }
        return isVerifiedEightBitCodecProfile(
            mime,
            safeFormatInteger(format, MediaFormat.KEY_PROFILE),
            safeFormatInteger(format, "bit-depth")
        )
    }

    private fun transferDiagnostic(outFmt: MediaFormat): String {
        val input = inputVideoFormat
        val mime = try { input.getString(MediaFormat.KEY_MIME) ?: "missing" } catch (_: Throwable) { "missing" }
        val profile = safeFormatInteger(input, MediaFormat.KEY_PROFILE)?.toString() ?: "missing"
        fun value(format: MediaFormat, key: String): String =
            safeFormatInteger(format, key)?.toString() ?: "missing"
        val hdrStatic = hasHdrStaticInfo(input) || hasHdrStaticInfo(outFmt)
        val width = safeFormatInteger(outFmt, MediaFormat.KEY_WIDTH)
            ?: safeFormatInteger(input, MediaFormat.KEY_WIDTH)
        val height = safeFormatInteger(outFmt, MediaFormat.KEY_HEIGHT)
            ?: safeFormatInteger(input, MediaFormat.KEY_HEIGHT)
        return "mime=$mime profile=$profile hdrType=$hdrType " +
            "in(std=${value(input, MediaFormat.KEY_COLOR_STANDARD)},tr=${value(input, MediaFormat.KEY_COLOR_TRANSFER)},rng=${value(input, MediaFormat.KEY_COLOR_RANGE)}) " +
            "out(std=${value(outFmt, MediaFormat.KEY_COLOR_STANDARD)},tr=${value(outFmt, MediaFormat.KEY_COLOR_TRANSFER)},rng=${value(outFmt, MediaFormat.KEY_COLOR_RANGE)}) " +
            "hdrStatic=$hdrStatic wxh=${width ?: "missing"}x${height ?: "missing"}"
    }

    private fun logTransferProvenance(diagnostic: String) {
        if (decoderTransferProvenanceLogged) return
        decoderTransferProvenanceLogged = true
        val reason = if (decoderTransferState == TransferState.SDR_UNTAGGED_ASSUMED) {
            " reason=untagged_8bit_sdr"
        } else ""
        Log.i(TAG, "B0 transfer=$decoderTransferState source=$decoderTransferSource$reason $diagnostic")
    }

    private fun resolveDecoderTransfer(outFmt: MediaFormat) {
        decoderOutputFormat = outFmt
        val input = inputVideoFormat
        val outputTransfer = safeFormatInteger(outFmt, MediaFormat.KEY_COLOR_TRANSFER)
        val inputTransfer = safeFormatInteger(input, MediaFormat.KEY_COLOR_TRANSFER)
        val outputStandard = safeFormatInteger(outFmt, MediaFormat.KEY_COLOR_STANDARD)
        val inputStandard = safeFormatInteger(input, MediaFormat.KEY_COLOR_STANDARD)
        // The source track carries the encoded codec profile. Decoder output is
        // commonly raw video and may omit KEY_PROFILE entirely.
        val profileRisk = hasTenBitOrHdrCodecProfile(input)
        val dolbyVision = try {
            input.getString(MediaFormat.KEY_MIME)?.equals("video/dolby-vision", true) == true
        } catch (_: Throwable) { false }
        val resolution = resolveTransferContract(
            outputTransfer = outputTransfer,
            inputTransfer = inputTransfer,
            outputStandard = outputStandard,
            inputStandard = inputStandard,
            hdrType = hdrType,
            hdrStaticInfoPresent = hasHdrStaticInfo(input) || hasHdrStaticInfo(outFmt),
            hasTenBitOrHdrProfile = profileRisk,
            hasVerifiedEightBitProfile = isVerifiedEightBitCodecProfile(input),
            isDolbyVision = dolbyVision,
            sdrVideo = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            st2084 = MediaFormat.COLOR_TRANSFER_ST2084,
            hlg = MediaFormat.COLOR_TRANSFER_HLG,
            bt2020 = MediaFormat.COLOR_STANDARD_BT2020
        )
        decoderTransferState = resolution.state
        decoderTransferSource = resolution.source
        hdrType = when (resolution.state) {
            TransferState.SDR_CONFIRMED, TransferState.SDR_UNTAGGED_ASSUMED -> 0
            TransferState.HDR_CONFIRMED -> when (resolution.transfer) {
                MediaFormat.COLOR_TRANSFER_ST2084 -> 1
                MediaFormat.COLOR_TRANSFER_HLG -> 2
                else -> -1
            }
            TransferState.TRANSFER_UNRESOLVED -> -1
        }
        if (decoderTransferState != TransferState.TRANSFER_UNRESOLVED) {
            logTransferProvenance(transferDiagnostic(outFmt))
        }
    }

    private fun buildCleanDecoderFormat(src: MediaFormat): MediaFormat {
        val mime = src.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalArgumentException("Video track has no MIME type")
        val width = src.getInteger(MediaFormat.KEY_WIDTH)
        val height = src.getInteger(MediaFormat.KEY_HEIGHT)
        val clean = MediaFormat.createVideoFormat(mime, width, height)

        val intKeys = listOf(
            MediaFormat.KEY_ROTATION,
            MediaFormat.KEY_FRAME_RATE,
            MediaFormat.KEY_COLOR_STANDARD,
            MediaFormat.KEY_COLOR_RANGE,
            MediaFormat.KEY_COLOR_TRANSFER,
            MediaFormat.KEY_PROFILE,
            MediaFormat.KEY_LEVEL
        )
        for (key in intKeys) {
            if (src.containsKey(key)) {
                try {
                    clean.setInteger(key, src.getInteger(key))
                } catch (_: Exception) {
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hdrType > 0) {
            clean.setInteger(
                MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            )
        }
        val declaredMax = if (src.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            src.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else {
            0
        }
        clean.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(declaredMax, width * height * 2))

        for (i in 0..3) {
            val csdKey = "csd-$i"
            if (src.containsKey(csdKey)) {
                val buf = src.getByteBuffer(csdKey)
                if (buf != null) {
                    val copy = ByteBuffer.allocateDirect(buf.remaining())
                    val dup = buf.duplicate()
                    copy.put(dup)
                    copy.flip()
                    clean.setByteBuffer(csdKey, copy)
                }
            }
        }
        return clean
    }

    private fun createDecoder() {
        val format = buildCleanDecoderFormat(inputVideoFormat)
        val codec = createHardwareVideoDecoder(format)
        decoder = codec
        codec.configure(format, decoderSurface, null, 0)
        codec.start()
    }

    private fun mimeAliases(mime: String): List<String> {
        return when (mime.lowercase(Locale.ROOT)) {
            "video/apv", "video/x-apv" -> listOf("video/apv", "video/x-apv")
            else -> listOf(mime)
        }
    }

    private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isSoftwareOnly
        } else {
            val name = info.name.lowercase(Locale.ROOT)
            name.startsWith("omx.google.") || name.startsWith("c2.android.")
        }
    }

    private fun isHardwareDecoderInfo(info: MediaCodecInfo): Boolean {
        if (info.isEncoder) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            !info.isAlias && info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            !isSoftwareCodec(info)
        }
    }

    private fun isQualcommCodec(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return QUALCOMM_HINTS.any { lower.contains(it) }
    }

    private fun createHardwareVideoDecoder(inputFormat: MediaFormat): MediaCodec {
        val rawMime = inputFormat.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalArgumentException("Video track has no MIME type")
        val candidates = mimeAliases(rawMime)

        val hardware = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { isHardwareDecoderInfo(it) }
            .sortedBy { if (isQualcommCodec(it.name)) 0 else 1 }

        for (info in hardware) {
            val normalizedMime = info.supportedTypes.firstOrNull { type ->
                candidates.any { it.equals(type, ignoreCase = true) }
            } ?: continue
            val capabilities = try {
                info.getCapabilitiesForType(normalizedMime)
            } catch (_: IllegalArgumentException) {
                continue
            }
            inputFormat.setString(MediaFormat.KEY_MIME, normalizedMime)
            val supported = try {
                capabilities.isFormatSupported(inputFormat)
            } catch (_: Exception) {
                false
            }
            if (!supported) continue
            try {
                return MediaCodec.createByCodecName(info.name)
            } catch (_: Exception) {
            }
        }

        for (mime in candidates) {
            try {
                val codec = MediaCodec.createDecoderByType(mime)
                if (!isSoftwareCodec(codec.codecInfo)) {
                    inputFormat.setString(MediaFormat.KEY_MIME, mime)
                    return codec
                }
                codec.release()
            } catch (_: Exception) {
            }
        }

        inputFormat.setString(MediaFormat.KEY_MIME, rawMime)
        throw IllegalStateException("No hardware video decoder available for $rawMime")
    }

    private fun awaitFrame() {
        if (!frameSignal.tryAcquire(FRAME_WAIT_SECONDS, TimeUnit.SECONDS)) {
            throw IllegalStateException("Timed out waiting for a decoded frame")
        }
    }

    private fun runDecodeLoop() {
        temporalState.reset()
        nextCutIdx = 0
        val dec = requireNotNull(decoder) { "Video decode loop started before decoder initialization" }
        val extractor = requireNotNull(videoExtractor) { "Video decode loop started before extractor initialization" }
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var idleLoops = 0

        while (!outputDone) {
            if (!inputDone) {
                val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = requireNotNull(dec.getInputBuffer(inIdx)) {
                        "Video decoder returned a null input buffer for index=$inIdx"
                    }
                    val size = extractor.readSampleData(inBuf, 0)
                    if (size < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                temporalState.reset()
                hasPrevFrame = false
                pingIdx = 0
                val outFmt = dec.outputFormat
                if (options.phase1b.transferContractV2) {
                    resolveDecoderTransfer(outFmt)
                } else if (outFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    val outTransfer = outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    hdrType = when (outTransfer) {
                        MediaFormat.COLOR_TRANSFER_ST2084 -> 1
                        MediaFormat.COLOR_TRANSFER_HLG -> 2
                        else -> 0
                    }
                }
            } else if (outIdx >= 0) {
                idleLoops = 0
                val validFrame = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                if (validFrame && options.phase1b.transferContractV2) {
                    if (decoderTransferState == TransferState.TRANSFER_UNRESOLVED) {
                        // Some codec implementations expose their final format without
                        // delivering INFO_OUTPUT_FORMAT_CHANGED before the first frame.
                        resolveDecoderTransfer(dec.outputFormat)
                    }
                    if (decoderTransferState == TransferState.TRANSFER_UNRESOLVED) {
                        val diagnostic = transferDiagnostic(decoderOutputFormat ?: dec.outputFormat)
                        logTransferProvenance(diagnostic)
                        throw IllegalStateException(
                            "Decoder output transfer is unresolved; refusing an assumed SDR/HDR conversion; $diagnostic"
                        )
                    }
                }
                val framePtsUs = resolveFramePtsUs(info.presentationTimeUs, 0L)
                val grid = frameGrid2to1
                if (validFrame && grid != null) {
                    val gridOut = grid.map(framePtsUs)
                    if (useDropBlend) {
                        frameSignal.drainPermits()
                        dec.releaseOutputBuffer(outIdx, true)
                        awaitFrame()
                        val st = requireNotNull(surfaceTexture) { "Decoded frame arrived before SurfaceTexture initialization" }
                        st.updateTexImage()
                        st.getTransformMatrix(texMatrix)
                        updateUvBounds()
                        val textureNs = st.timestamp
                        val frameUs = resolveFramePtsUs(info.presentationTimeUs, textureNs)
                        if (frameUs > lastFrameUs) {
                            lastFrameUs = frameUs
                            if (gridOriginUs < 0L) {
                                gridOriginUs = frameUs
                                timeBaseUs = frameUs
                                audioSource?.skipBefore(frameUs)
                            }
                            if (!gridOut.keep) {
                                captureHoldFrame()
                            } else {
                                emitFrame(gridOut.outPtsUs * 1_000L, blendWithHold = holdValid, sourcePtsUs = frameUs)
                                holdValid = false
                                emittedFrames++
                                reportProgress(frameUs)
                            }
                        }
                    } else if (gridOut.keep) {
                        frameSignal.drainPermits()
                        dec.releaseOutputBuffer(outIdx, true)
                        handleGridDecodedFrame(framePtsUs, gridOut.outPtsUs * 1_000L)
                    } else {
                        dec.releaseOutputBuffer(outIdx, false)
                    }
                } else if (validFrame) {
                    frameSignal.drainPermits()
                    dec.releaseOutputBuffer(outIdx, true)
                    handleDecodedFrame(info.presentationTimeUs)
                } else {
                    dec.releaseOutputBuffer(outIdx, false)
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
            } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (inputDone) {
                    idleLoops++
                    if (idleLoops > MAX_IDLE_LOOPS) throw IllegalStateException("Video decoder stalled")
                }
            }
            drainVideoEncoder(false)
        }

        if (emittedFrames == 0L) throw IllegalStateException("The decoder produced no frames")
    }

    private fun handleGridDecodedFrame(decoderPtsUs: Long, gridNs: Long) {
        awaitFrame()
        val st = requireNotNull(surfaceTexture) { "Decoded frame arrived before SurfaceTexture initialization" }
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        updateUvBounds()

        val textureNs = st.timestamp
        val frameUs = resolveFramePtsUs(decoderPtsUs, textureNs)
        if (frameUs <= lastFrameUs) return
        lastFrameUs = frameUs

        if (gridOriginUs < 0L) {
            gridOriginUs = frameUs
            timeBaseUs = frameUs
            audioSource?.skipBefore(frameUs)
        }
        emitFrame(gridNs, blendWithHold = false, sourcePtsUs = frameUs)
        emittedFrames++
        reportProgress(frameUs)
    }

    private fun handleDecodedFrame(decoderPtsUs: Long) {
        awaitFrame()
        val st = requireNotNull(surfaceTexture) { "Decoded frame arrived before SurfaceTexture initialization" }
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        updateUvBounds()

        val textureNs = st.timestamp
        val frameUs = resolveFramePtsUs(decoderPtsUs, textureNs)
        if (frameUs <= lastFrameUs) return
        lastFrameUs = frameUs

        if (gridOriginUs < 0L) {
            gridOriginUs = frameUs
            timeBaseUs = frameUs
            audioSource?.skipBefore(frameUs)
        }

        val relativeNs = (frameUs - gridOriginUs).coerceAtLeast(0L) * 1_000L
        emitFrame(relativeNs, blendWithHold = false, sourcePtsUs = frameUs)
        emittedFrames++
        reportProgress(frameUs)
    }

    private fun emitFrame(gridNs: Long, blendWithHold: Boolean, sourcePtsUs: Long) {
        val rotation = if (::inputVideoFormat.isInitialized && inputVideoFormat.containsKey(MediaFormat.KEY_ROTATION)) inputVideoFormat.getInteger(MediaFormat.KEY_ROTATION) else 0
        if (lastSourcePtsUs != Long.MIN_VALUE) {
            val deltaUs = sourcePtsUs - lastSourcePtsUs
            ptsDeltaCount++
            ptsDeltaSumUs += deltaUs
            ptsDeltaMinUs = minOf(ptsDeltaMinUs, deltaUs)
            ptsDeltaMaxUs = maxOf(ptsDeltaMaxUs, deltaUs)
            Log.v("SnapHD-pts", "ptsUs=$sourcePtsUs deltaUs=$deltaUs")
        }
        lastSourcePtsUs = sourcePtsUs
        if (options.phase1b.statsControllerV2 && confirmedCutPtsUs.isNotEmpty()) {
            var crossedCut = false
            while (nextCutIdx < confirmedCutPtsUs.size &&
                sourcePtsUs >= confirmedCutPtsUs[nextCutIdx]) {
                crossedCut = true
                nextCutIdx++
            }
            if (crossedCut) temporalState.reset()
        }
        val temporalStep = temporalState.step(sourcePtsUs, "$codedWidth:$codedHeight:$outWidth:$outHeight:$rotation:$hdrType")
        drawColorPass(blendWithHold, temporalStep)
        check(EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, gridNs)) {
            "eglPresentationTimeANDROID failed: 0x${EGL14.eglGetError().toString(16)}"
        }
        check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            "eglSwapBuffers failed: 0x${EGL14.eglGetError().toString(16)}"
        }
        drainVideoEncoder(false)
    }

    private fun resolveFramePtsUs(decoderPtsUs: Long, textureNs: Long): Long =
        if (decoderPtsUs >= 0L) decoderPtsUs else textureNs / 1_000L

    private fun reportProgress(currentPtsUs: Long) {
        if (durationUs <= 0L) return
        val percent = ((currentPtsUs - videoStartUs) * 100L / durationUs).coerceIn(0L, 100L).toInt()
        if (percent >= lastReportedPercent + 2) {
            lastReportedPercent = percent
            onProgress(percent)
        }
    }

    private fun releaseAll() {
        try { frameThread?.quitSafely() } catch (_: Exception) {}
        try { frameThread?.join(500) } catch (_: Exception) {}
        frameThread = null

        try { decoder?.stop() } catch (_: Exception) {}
        try { decoder?.release() } catch (_: Exception) {}
        decoder = null
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null

        try {
            val progs = intArrayOf(
                probeProgram, preSdrProgram, wienerProgram, pyrReduceProgram, pyrLapProgram,
                pyrReconProgram, clarityGradeProgram, bfInitProgram, bfBoxProgram,
                bfCombineProgram, temporalSsimProgram, finalAcutanceProgram, blitProgram
            )
            for (p in progs) if (p != 0) GLES20.glDeleteProgram(p)
            if (oesTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            if (probeFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(probeFbo), 0)
            if (probeTex != 0) GLES30.glDeleteTextures(1, intArrayOf(probeTex), 0)
            fboPool?.release()
        } catch (_: Exception) {}
        fboPool = null
        probeProgram = 0; preSdrProgram = 0; wienerProgram = 0; pyrReduceProgram = 0
        pyrLapProgram = 0; pyrReconProgram = 0; clarityGradeProgram = 0
        bfInitProgram = 0; bfBoxProgram = 0; bfCombineProgram = 0
        temporalSsimProgram = 0; finalAcutanceProgram = 0; blitProgram = 0
        oesTextureId = 0; probeFbo = 0; probeTex = 0

        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglDummySurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglDummySurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
        } catch (_: Exception) {}
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        eglDummySurface = EGL14.EGL_NO_SURFACE

        try { decoderSurface?.release() } catch (_: Exception) {}
        decoderSurface = null
        try { surfaceTexture?.release() } catch (_: Exception) {}
        surfaceTexture = null
        try { encoderInputSurface?.release() } catch (_: Exception) {}
        encoderInputSurface = null

        try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
        muxerStarted = false
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        try { videoExtractor?.release() } catch (_: Exception) {}
        videoExtractor = null
        audioSource?.release()
        audioSource = null
    }
}
