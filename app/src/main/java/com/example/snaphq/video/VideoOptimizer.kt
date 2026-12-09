package com.example.snaphq.video

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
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
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.math.roundToInt

enum class ColorPreset(val glMode: Int) {
    NATURAL(0),
    SNAPHD_VIVID(1)
}

enum class ShareMode {
    SAVE_ONLY,
    DIRECT_CHAT_SEND
}

enum class OutputTarget(val glTarget: Int) {
    STREAK_1080P(0),
    STORY_4K(1)
}

const val FPS_AUTO = 0

data class OptimizeOptions(
    val targetFps: Int = 60,
    val colorPreset: ColorPreset = ColorPreset.SNAPHD_VIVID,
    val shareMode: ShareMode = ShareMode.SAVE_ONLY,
    val outputTarget: OutputTarget = OutputTarget.STREAK_1080P
)

class VideoOptimizer(context: Context) {

    interface Callback {
        fun onProgress(percent: Int) {}
        fun onSuccess(savedUri: Uri)
        fun onError(exception: Exception)
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SnapHD-Optimizer")
    }

    fun optimize(sourceUri: Uri, callback: Callback) {
        optimize(sourceUri, OptimizeOptions(), callback)
    }

    fun optimize(sourceUri: Uri, options: OptimizeOptions, callback: Callback) {
        executor.execute {
            try {
                val session = TranscodeSession(appContext, sourceUri, options) { percent ->
                    mainHandler.post { callback.onProgress(percent) }
                }
                val savedUri = session.execute()
                val finalUris = Mp4Splitter.splitIfNeeded(appContext, savedUri)
                mainHandler.post { callback.onSuccess(finalUris.first()) }
            } catch (t: Throwable) {
                val error: Exception = if (t is Exception) t else RuntimeException(t)
                mainHandler.post { callback.onError(error) }
            }
        }
    }

    fun optimizeBatch(
        sourceUris: List<Uri>,
        options: OptimizeOptions = OptimizeOptions(),
        onProgress: (videoIndex: Int, total: Int, percent: Int) -> Unit = { _, _, _ -> },
        onItemError: (uri: Uri, error: Exception) -> Unit = { _, _ -> },
        onComplete: (outputs: List<Uri>, failedCount: Int) -> Unit = { _, _ -> }
    ) {
        if (sourceUris.isEmpty()) {
            onComplete(emptyList(), 0)
            return
        }
        executor.execute {
            val allOutputs = ArrayList<Uri>()
            var failedCount = 0
            val total = sourceUris.size

            for ((idx, sourceUri) in sourceUris.withIndex()) {
                val humanIndex = idx + 1
                try {
                    val session = TranscodeSession(appContext, sourceUri, options) { percent ->
                        mainHandler.post { onProgress(humanIndex, total, percent.coerceIn(0, 100)) }
                    }
                    val savedUri = session.execute()
                    val parts = Mp4Splitter.splitIfNeeded(appContext, savedUri)
                    allOutputs.addAll(parts)
                } catch (t: Throwable) {
                    failedCount++
                    val err: Exception = if (t is Exception) t else RuntimeException(t)
                    mainHandler.post { onItemError(sourceUri, err) }
                }
            }

            mainHandler.post {
                if (allOutputs.isNotEmpty() && options.shareMode == ShareMode.DIRECT_CHAT_SEND) {
                    try {
                        if (allOutputs.size == 1) {
                            shareToSnapchat(allOutputs.first())
                        } else {
                            shareMultipleToSnapchat(allOutputs)
                        }
                    } catch (_: Exception) {
                    }
                }
                onComplete(allOutputs.toList(), failedCount)
            }
        }
    }

    fun optimizeAndShareToSnapchat(
        sourceUri: Uri,
        options: OptimizeOptions = OptimizeOptions(),
        onProgress: (Int) -> Unit = {},
        onError: (Exception) -> Unit = {},
        onSuccess: (Uri) -> Unit = {}
    ) {
        optimizeBatch(
            sourceUris = listOf(sourceUri),
            options = options,
            onProgress = { _, _, percent -> onProgress.invoke(percent) },
            onItemError = { _, error -> onError.invoke(error) },
            onComplete = { outputs, _ ->
                if (outputs.isNotEmpty()) {
                    onSuccess.invoke(outputs.first())
                }
            }
        )
    }

    fun shareToSnapchat(videoUri: Uri) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, videoUri)
            clipData = ClipData.newRawUri("SnapHD", videoUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(SNAPCHAT_PACKAGE)
        }
        try {
            appContext.startActivity(sendIntent)
        } catch (e: ActivityNotFoundException) {
            val generic = Intent(sendIntent).apply { setPackage(null) }
            val chooser = Intent.createChooser(generic, "SnapHD").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(chooser)
        }
    }

    fun shareMultipleToSnapchat(videoUris: List<Uri>) {
        if (videoUris.isEmpty()) return
        if (videoUris.size == 1) {
            shareToSnapchat(videoUris.first())
            return
        }
        val list = ArrayList<Uri>(videoUris)
        val clip = ClipData.newRawUri("SnapHD", list.first()).apply {
            for (i in 1 until list.size) {
                addItem(ClipData.Item(list[i]))
            }
        }
        val sendIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "video/mp4"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, list)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(SNAPCHAT_PACKAGE)
        }
        try {
            appContext.startActivity(sendIntent)
        } catch (e: ActivityNotFoundException) {
            val generic = Intent(sendIntent).apply { setPackage(null) }
            val chooser = Intent.createChooser(generic, "SnapHD").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(chooser)
        }
    }

    private companion object {
        const val SNAPCHAT_PACKAGE = "com.snapchat.android"
    }
}

private object Mp4Splitter {

    private const val MAX_SEGMENT_US = 59_000_000L
    private const val END_MARGIN_US = 250_000L

    fun splitIfNeeded(context: Context, inputUri: Uri, maxDurationUs: Long = MAX_SEGMENT_US): List<Uri> {
        val probe = MediaExtractor()
        val videoTrackIndex: Int
        val audioTrackIndex: Int
        val videoFormat: MediaFormat
        val audioFormat: MediaFormat?
        val durationUs: Long
        val keyframePtsUs = ArrayList<Long>()

        try {
            probe.setDataSource(context, inputUri, null)
            var vIdx = -1
            var aIdx = -1
            var vFmt: MediaFormat? = null
            var aFmt: MediaFormat? = null

            for (i in 0 until probe.trackCount) {
                val fmt = probe.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (vIdx < 0 && mime.startsWith("video/")) {
                    vIdx = i
                    vFmt = fmt
                } else if (aIdx < 0 && mime.startsWith("audio/")) {
                    aIdx = i
                    aFmt = fmt
                }
            }
            if (vIdx < 0 || vFmt == null) return listOf(inputUri)
            durationUs = if (vFmt.containsKey(MediaFormat.KEY_DURATION)) {
                vFmt.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            if (durationUs <= maxDurationUs) return listOf(inputUri)

            videoTrackIndex = vIdx
            audioTrackIndex = aIdx
            videoFormat = vFmt
            audioFormat = aFmt

            probe.selectTrack(videoTrackIndex)
            probe.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            while (true) {
                val pts = probe.sampleTime
                if (pts < 0L) break
                if ((probe.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    keyframePtsUs.add(pts)
                }
                if (!probe.advance()) break
            }
        } finally {
            try { probe.release() } catch (_: Exception) {}
        }

        if (keyframePtsUs.size <= 1) return listOf(inputUri)

        data class Part(val startUs: Long, val endUs: Long)
        val parts = ArrayList<Part>()
        var partStart = keyframePtsUs.first()
        while (partStart < durationUs) {
            val limitUs = partStart + maxDurationUs
            val nextKf = keyframePtsUs.firstOrNull { it > partStart }
            if (nextKf == null) {
                parts.add(Part(partStart, Long.MAX_VALUE))
                break
            }
            val endKf = if (nextKf > limitUs) {
                nextKf
            } else {
                keyframePtsUs.lastOrNull { it > partStart && it <= limitUs } ?: nextKf
            }
            if (endKf >= durationUs - 500_000L) {
                parts.add(Part(partStart, Long.MAX_VALUE))
                break
            }
            parts.add(Part(partStart, endKf))
            partStart = endKf
        }

        if (parts.size <= 1) return listOf(inputUri)

        val createdUris = ArrayList<Uri>()
        val stamp = System.currentTimeMillis()
        try {
            for ((idx, part) in parts.withIndex()) {
                val name = "SnapHD_${stamp}_part${idx + 1}.mp4"
                val partUri = writePart(
                    context, inputUri, videoTrackIndex, audioTrackIndex,
                    videoFormat, audioFormat, part.startUs, part.endUs, name, stamp + idx
                )
                createdUris.add(partUri)
            }
            try {
                context.contentResolver.delete(inputUri, null, null)
            } catch (_: Exception) {
            }
            return createdUris
        } catch (e: Exception) {
            for (uri in createdUris) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            }
            throw e
        }
    }

    private fun writePart(
        context: Context,
        inputUri: Uri,
        videoTrackIndex: Int,
        audioTrackIndex: Int,
        videoFormat: MediaFormat,
        audioFormat: MediaFormat?,
        startUs: Long,
        endUs: Long,
        displayName: String,
        dateTakenMs: Long
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.DATE_TAKEN, dateTakenMs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SnapHD")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore insert failed")

        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(context, inputUri, null)
            extractor.selectTrack(videoTrackIndex)
            if (audioTrackIndex >= 0) extractor.selectTrack(audioTrackIndex)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("openFileDescriptor failed")
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(0)
            val videoOut = muxer.addTrack(videoFormat)
            val audioOut = if (audioFormat != null && audioTrackIndex >= 0) muxer.addTrack(audioFormat) else -1
            muxer.start()

            val bufferInfo = MediaCodec.BufferInfo()
            val maxInput = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                maxOf(videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE), 2 * 1024 * 1024)
            } else {
                4 * 1024 * 1024
            }
            val buffer = ByteBuffer.allocateDirect(maxInput)

            while (true) {
                val sampleTime = extractor.sampleTime
                if (sampleTime < 0L) break
                if (endUs != Long.MAX_VALUE && sampleTime >= endUs + END_MARGIN_US) break

                val trackIndex = extractor.sampleTrackIndex
                if (sampleTime < startUs || (endUs != Long.MAX_VALUE && sampleTime >= endUs)) {
                    if (!extractor.advance()) break
                    continue
                }

                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break

                val flags = extractor.sampleFlags
                val shiftedPts = sampleTime - startUs
                val isKey = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                bufferInfo.set(0, size, shiftedPts, if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)

                val outTrack = if (trackIndex == videoTrackIndex) videoOut else audioOut
                if (outTrack >= 0) {
                    muxer.writeSampleData(outTrack, buffer, bufferInfo)
                }
                if (!extractor.advance()) break
            }

            muxer.stop()
            muxer.release()
            muxer = null
            pfd.close()
            pfd = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            return uri
        } catch (e: Exception) {
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }
}

// NOTE: keep all GLSL ES 3.00 shaders ASCII-only (including comments) to avoid driver compile issues.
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

// Pass 0: External OES -> 2x2 downsample (for 4K->1080p) + C2 HDR->SDR + Linear-Light BT.709 (RGBA16F G0).
private val PRE_SDR_FRAGMENT_SHADER = """
#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;

in vec2 vTextureCoord;
out vec4 fragColor;

uniform samplerExternalOES sTexture;
uniform int uHdrType;     // 0 = SDR, 1 = HDR10 PQ, 2 = HLG
uniform vec2 uTexelSize;
uniform float uDownRatio;
uniform vec2 uUvMin;
uniform vec2 uUvMax;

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
    return max(BT2020_TO_709 * (nits / 203.0), vec3(0.0));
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
    return max(BT2020_TO_709 * (nits / 203.0), vec3(0.0));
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
    if (uHdrType <= 0) {
        vec3 c;
        if (uDownRatio > 1.25) {
            vec2 o = uTexelSize * 0.5;
            c = (bt709ToLinear(sampleExt(uv + vec2(-o.x, -o.y)))
               + bt709ToLinear(sampleExt(uv + vec2( o.x, -o.y)))
               + bt709ToLinear(sampleExt(uv + vec2(-o.x,  o.y)))
               + bt709ToLinear(sampleExt(uv + vec2( o.x,  o.y)))) * 0.25;
        } else {
            c = bt709ToLinear(sampleExt(uv));
        }
        fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
        return;
    }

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
    float mx = max(o.r, max(o.g, o.b));
    float t = clamp((1.0 - Y) / max(mx - Y, 1e-5), 0.0, 1.0);
    vec3 sdrLin = mix(vec3(Y), o, t);
    fragColor = vec4(clamp(sdrLin, 0.0, 1.0), 1.0);
}
""".trimIndent()

// Pass 1: Separable 5-tap Burt-Adelson Reduce (G_k -> G_{k+1} via H then V) in RGBA16F.
private val PYR_REDUCE_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uSrcTex;
uniform ivec2 uAxis; // (1, 0) for H-pass, (0, 1) for V-pass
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

// Pass 2: Exact Polyphase Laplacian Band Extraction (L_k = G_k - Expand(G_{k+1})) in RGBA16F.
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

// Pass 3: C1 Bandpass Local Laplacian Remap + Inverse-SAO + RDO Gate (R2 and R1) in RGBA16F.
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
uniform int uLevel; // 2 or 1

out vec4 fragColor;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);

float lumaPerc(vec3 linRgb) {
    return sqrt(max(dot(linRgb, LUMA709), 1e-5));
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

float computeInverseSAO(sampler2D g1Tex, ivec2 g1Coord) {
    ivec2 maxG1 = textureSize(g1Tex, 0) - 1;
    float c  = lumaPerc(texelFetch(g1Tex, clamp(g1Coord, ivec2(0), maxG1), 0).rgb);
    float l  = lumaPerc(texelFetch(g1Tex, clamp(g1Coord + ivec2(-1,  0), ivec2(0), maxG1), 0).rgb);
    float r  = lumaPerc(texelFetch(g1Tex, clamp(g1Coord + ivec2( 1,  0), ivec2(0), maxG1), 0).rgb);
    float u  = lumaPerc(texelFetch(g1Tex, clamp(g1Coord + ivec2( 0, -1), ivec2(0), maxG1), 0).rgb);
    float d  = lumaPerc(texelFetch(g1Tex, clamp(g1Coord + ivec2( 0,  1), ivec2(0), maxG1), 0).rgb);
    float ul = lumaPerc(texelFetch(g1Tex, clamp(g1Coord + ivec2(-1, -1), ivec2(0), maxG1), 0).rgb);
    float dr = lumaPerc(texelFetch(g1Tex, clamp(g1Coord + ivec2( 1,  1), ivec2(0), maxG1), 0).rgb);
    float ur = lumaPerc(texelFetch(g1Tex, clamp(g1Coord + ivec2( 1, -1), ivec2(0), maxG1), 0).rgb);
    float dl = lumaPerc(texelFetch(g1Tex, clamp(g1Coord + ivec2(-1,  1), ivec2(0), maxG1), 0).rgb);

    float k = 0.25 * (
        eoCurvature(c, l, r) + eoCurvature(c, u, d) +
        eoCurvature(c, ul, dr) + eoCurvature(c, ur, dl)
    );
    return clamp(k, -uSaoTau, uSaoTau);
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxL = textureSize(uLapTex, 0) - 1;
    vec4 lap = texelFetch(uLapTex, clamp(coord, ivec2(0), maxL), 0);
    float d = dot(lap.rgb, LUMA709);

    ivec2 g1Coord = (uLevel == 2) ? (coord << 1) : coord;
    ivec2 maxG1 = textureSize(uG1Tex, 0) - 1;
    float yPerc = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord, ivec2(0), maxG1), 0).rgb);

    ivec2 l0Coord = g1Coord << 1;
    ivec2 maxL0 = textureSize(uL0Tex, 0) - 1;
    float d0 = abs(dot(texelFetch(uL0Tex, clamp(l0Coord, ivec2(0), maxL0), 0).rgb, LUMA709));

    float noiseGate = smoothstep(uNoiseFloor, 2.5 * uNoiseFloor, abs(d));
    float bitThrottle = 1.0 / (1.0 + (d0 / max(uHighClip, 1e-5)) * (d0 / max(uHighClip, 1e-5)));
    float lumMask = smoothstep(0.02, 0.14, yPerc) * smoothstep(0.98, 0.82, yPerc);
    float rdoMask = noiseGate * bitThrottle * lumMask;

    float u = abs(d) / max(uSigmaR, 1e-5);
    float phi = (u < 1.0) ? (1.0 - u * u) * (1.0 - u * u) : 0.0;
    float addLuma = d * uGain * rdoMask * phi;

    if (uLevel == 1 && uSaoLambda > 0.0) {
        float isao = uSaoLambda * rdoMask * computeInverseSAO(uG1Tex, g1Coord);
        addLuma += 2.0 * yPerc * isao;
    }

    vec3 base = expandPolyphase(uCoarseTex, coord);
    fragColor = vec4(base + lap.rgb + vec3(addLuma), lap.a);
}
""".trimIndent()

// Pass 4: Final R0 Reconstruct + Midtone Micro-Contrast + Uchimura Filmic + OKLab/HK 3D Depth (RGBA16F).
private val CLARITY_GRADE_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uL0Tex;
uniform sampler2D uR1Tex;
uniform vec2 uTexelSize;
uniform float uGain0;
uniform float uSigmaR0;
uniform float uNoiseFloor;
uniform float uMicroContrast;
uniform float uVibrancy;
uniform float uHKStrength;
uniform float uSplitDepth;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);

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

vec3 sgnCbrt(vec3 v) {
    return sign(v) * pow(abs(v), vec3(1.0 / 3.0));
}

vec3 uchimuraFilmic(vec3 x) {
    const float P = 1.0;
    const float a = 1.12;
    const float m = 0.20;
    const float l = 0.42;
    const float c = 1.32;
    const float b = 0.0;

    float l0 = ((P - m) * l) / a;
    float S0 = m + l0;
    float S1 = m + a * l0;
    float C2 = (a * P) / (P - S1);
    float CP = -C2 / P;

    vec3 w0 = vec3(1.0) - smoothstep(0.0, m, x);
    vec3 w2 = step(vec3(m + l0), x);
    vec3 w1 = vec3(1.0) - w0 - w2;

    vec3 T = m * pow(max(x / m, vec3(0.0)), vec3(c)) + b;
    vec3 S = P - (P - S1) * exp(CP * (x - S0));
    vec3 L = m + a * (x - m);

    return T * w0 + L * w1 + S * w2;
}

vec3 linearToOKLab(vec3 c) {
    float l = 0.4122214708 * c.r + 0.5363325363 * c.g + 0.0514459929 * c.b;
    float m = 0.2119034982 * c.r + 0.6806995451 * c.g + 0.1073969566 * c.b;
    float s = 0.0883024619 * c.r + 0.2817188376 * c.g + 0.6299787005 * c.b;
    vec3 lms_ = sgnCbrt(vec3(l, m, s));
    return vec3(
        0.2104542553 * lms_.x + 0.7936177850 * lms_.y - 0.0040720468 * lms_.z,
        1.9779984951 * lms_.x - 2.4285922050 * lms_.y + 0.4505937099 * lms_.z,
        0.0259040371 * lms_.x + 0.7827717662 * lms_.y - 0.8086757660 * lms_.z
    );
}

vec3 okLabToLinear(vec3 lab) {
    float l_ = lab.x + 0.3963377774 * lab.y + 0.2158037573 * lab.z;
    float m_ = lab.x - 0.1055613458 * lab.y - 0.0638541728 * lab.z;
    float s_ = lab.x - 0.0894841775 * lab.y - 1.2914855480 * lab.z;
    float l = l_ * l_ * l_;
    float m = m_ * m_ * m_;
    float s = s_ * s_ * s_;
    return vec3(
         4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
        -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
        -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
    );
}

vec3 gamutClipOKLab(vec3 lab) {
    vec3 rgb = okLabToLinear(lab);
    if (all(greaterThanEqual(rgb, vec3(0.0))) && all(lessThanEqual(rgb, vec3(1.0)))) {
        return rgb;
    }
    float lo = 0.0;
    float hi = 1.0;
    for (int i = 0; i < 4; ++i) {
        float mid = 0.5 * (lo + hi);
        vec3 testRGB = okLabToLinear(vec3(lab.x, lab.y * mid, lab.z * mid));
        bool inGamut = all(greaterThanEqual(testRGB, vec3(0.0))) && all(lessThanEqual(testRGB, vec3(1.0)));
        if (inGamut) lo = mid; else hi = mid;
    }
    return clamp(okLabToLinear(vec3(lab.x, lab.y * lo, lab.z * lo)), 0.0, 1.0);
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 max0 = textureSize(uL0Tex, 0) - 1;
    vec4 l0 = texelFetch(uL0Tex, clamp(coord, ivec2(0), max0), 0);
    vec3 base = expandPolyphase(uR1Tex, coord);

    float d0 = dot(l0.rgb, LUMA709);
    float yPerc = sqrt(max(dot(base, LUMA709), 1e-5));
    float noiseGate = smoothstep(uNoiseFloor, 2.5 * uNoiseFloor, abs(d0));
    float lumMask = smoothstep(0.03, 0.15, yPerc) * smoothstep(0.97, 0.80, yPerc);
    float u = abs(d0) / max(uSigmaR0, 1e-5);
    float phi = (u < 1.0) ? (1.0 - u * u) * (1.0 - u * u) : 0.0;
    float add0 = d0 * uGain0 * noiseGate * lumMask * phi;

    vec3 rgb = clamp(base + l0.rgb + vec3(add0), 0.0, 1.0);

    // Midtone Micro-Contrast around 1.5px local average
    float lumaC = dot(rgb, LUMA709);
    float lumaBlur = (
        lumaC * 2.0 +
        dot(expandPolyphase(uR1Tex, clamp(coord + ivec2( 2,  0), ivec2(0), max0)), LUMA709) +
        dot(expandPolyphase(uR1Tex, clamp(coord + ivec2(-2,  0), ivec2(0), max0)), LUMA709) +
        dot(expandPolyphase(uR1Tex, clamp(coord + ivec2( 0,  2), ivec2(0), max0)), LUMA709) +
        dot(expandPolyphase(uR1Tex, clamp(coord + ivec2( 0, -2), ivec2(0), max0)), LUMA709)
    ) / 6.0;
    float midMask = 4.0 * lumaC * (1.0 - clamp(lumaC, 0.0, 1.0));
    float detail = (lumaC - lumaBlur) * midMask * uMicroContrast;
    rgb *= max(0.0, (lumaC + detail) / max(lumaC, 1e-5));

    // Filmic Toe & Shoulder
    rgb = uchimuraFilmic(rgb);

    // Perceptual OKLab + HK + Skin Protection + 4:2:0 Gamut Compression
    vec3 lab = linearToOKLab(rgb);
    float C = length(lab.yz);
    float h = atan(lab.z, lab.y);
    float neutralMask = smoothstep(0.010, 0.040, C);

    float dHue = atan(sin(h - 0.75), cos(h - 0.75));
    float skinProtect = 1.0 - 0.75 * exp(-(dHue * dHue) / (2.0 * 0.35 * 0.35));

    float vibGain = uVibrancy * neutralMask * skinProtect * (1.0 - smoothstep(0.05, 0.25, C));
    float C_new = C * (1.0 + vibGain);

    float fHK = 0.122 * abs(sin(0.5 * (h - 1.5707963))) - 0.109;
    float fRed = (abs(h) <= 1.5707963) ? (-0.201 * abs(cos(h)) + 0.347) : 0.0;
    float hkFactor = max(0.0, fHK + fRed);
    lab.x = clamp(lab.x - uHKStrength * hkFactor * C_new * skinProtect * neutralMask, 0.0, 1.0);

    float shMask = 1.0 - smoothstep(0.05, 0.35, lab.x);
    float hiMask = smoothstep(0.55, 0.90, lab.x);
    vec2 splitTint = (shMask * vec2(-0.006, -0.008) + hiMask * vec2(0.004, 0.008)) * uSplitDepth * skinProtect * neutralMask;

    lab.y = C_new * cos(h) + splitTint.x;
    lab.z = C_new * sin(h) + splitTint.y;

    fragColor = vec4(gamutClipOKLab(lab), 1.0);
}
""".trimIndent()

// Pass 5: 3x3 Patch SSIM + YCoCg Variance Clipping Temporal Stabilizer (RGBA16F).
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

float getLuma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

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

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uCurrentFrame, 0) - 1;
    vec3 currCenter = texelFetch(uCurrentFrame, clamp(coord, ivec2(0), maxCoord), 0).rgb;

    if (uHistoryValid < 0.5) {
        fragColor = vec4(max(currCenter, vec3(0.0)), 1.0);
        return;
    }

    vec3 histCenter = texelFetch(uHistoryFrame, clamp(coord, ivec2(0), maxCoord), 0).rgb;

    float sumX = 0.0, sumY = 0.0;
    float sumXX = 0.0, sumYY = 0.0, sumXY = 0.0;
    float sad = 0.0;
    vec3 m1 = vec3(0.0);
    vec3 m2 = vec3(0.0);

    for (int j = -1; j <= 1; ++j) {
        for (int i = -1; i <= 1; ++i) {
            ivec2 sc = clamp(coord + ivec2(i, j), ivec2(0), maxCoord);
            vec3 c = texelFetch(uCurrentFrame, sc, 0).rgb;
            vec3 h = texelFetch(uHistoryFrame, sc, 0).rgb;

            float lx = getLuma(c);
            float ly = getLuma(h);

            sumX  += lx;
            sumY  += ly;
            sumXX += lx * lx;
            sumYY += ly * ly;
            sumXY += lx * ly;
            sad   += abs(lx - ly);

            vec3 ycc = rgbToYCoCg(c);
            m1 += ycc;
            m2 += ycc * ycc;
        }
    }

    const float invN = 1.0 / 9.0;
    float muX = sumX * invN;
    float muY = sumY * invN;
    float varX = max(0.0, sumXX * invN - muX * muX);
    float varY = max(0.0, sumYY * invN - muY * muY);
    float covXY = sumXY * invN - muX * muY;
    sad *= invN;

    const float C1 = 0.0001;
    const float C2 = 0.0009;
    float ssim = ((2.0 * muX * muY + C1) * (2.0 * covXY + C2)) /
                 ((muX * muX + muY * muY + C1) * (varX + varY + C2));

    vec3 muC = m1 * invN;
    vec3 sigmaC = sqrt(max(vec3(0.0), m2 * invN - muC * muC));
    vec3 boxMin = muC - uVarianceGamma * sigmaC;
    vec3 boxMax = muC + uVarianceGamma * sigmaC;

    vec3 histYCC = clamp(rgbToYCoCg(histCenter), boxMin, boxMax);
    vec3 clippedHist = yCoCgToRgb(histYCC);

    float ssimWeight = smoothstep(0.75, 0.96, ssim);
    float sadWeight  = 1.0 - smoothstep(0.015, 0.06, sad);
    float staticConf = ssimWeight * sadWeight;

    float alpha = mix(1.0, uMinAlpha, staticConf);
    vec3 outColor = mix(clippedHist, currCenter, alpha);
    fragColor = vec4(max(outColor, vec3(0.0)), 1.0);
}
""".trimIndent()

// Pass 6: Linear BT.709 -> BT.709 OETF + 1-sample TPDF IGN +-0.50 LSB Monochrome Dither -> FBO 0.
private val BLIT_OETF_DITHER_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D sTex;
uniform float uFrame;

vec3 linearToBt709(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = 4.5 * c;
    vec3 hi = 1.099 * pow(c, vec3(0.45)) - 0.099;
    return mix(lo, hi, greaterThanEqual(c, vec3(0.018)));
}

float ign(vec2 p) {
    float f = mod(uFrame, 64.0) * 5.588238;
    return fract(52.9829189 * fract(dot(p + vec2(f), vec2(0.06711056, 0.00583715))));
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
    float d = 0.50 * triRemap(ign(vec2(coord)));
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
    val startUs: Long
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
    override val startUs: Long

    init {
        extractor.setDataSource(context, uri, null)
        format = extractor.getTrackFormat(trackIndex)
        extractor.selectTrack(trackIndex)
        startUs = extractor.sampleTime.coerceAtLeast(0L)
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
    override val startUs: Long,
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
            val firstSampleUs = extractor.sampleTime.coerceAtLeast(0L)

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
                        val inBuf = dec.getInputBuffer(inIdx)!!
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
            val startUs = if (basePtsUs >= 0L) basePtsUs else firstSampleUs
            return BufferedAudioSource(finalFormat, startUs, samples)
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
            val buf = enc.getInputBuffer(idx)!!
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
    private val options: OptimizeOptions,
    private val onProgress: (Int) -> Unit
) {

    private companion object {
        const val TAG = "SnapHD-v7"
        const val TIMEOUT_US = 10_000L
        const val MAX_IDLE_LOOPS = 1_000
        const val FRAME_WAIT_SECONDS = 5L
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        const val NS_PER_SECOND = 1_000_000_000L
        val QUALCOMM_HINTS = listOf("qti", "qcom", "c2.qti", "omx.qcom")
    }

    private var videoExtractor: MediaExtractor? = null
    private var audioTrackInSource = -1
    private lateinit var inputVideoFormat: MediaFormat
    private var audioSource: AudioSource? = null
    private var videoStartUs = 0L
    private var durationUs = 0L
    private var hdrType = 0
    private var lastReportedPercent = -2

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
    private var bitRate = 22_000_000
    private var timeBaseUs = 0L
    private var gridOriginUs = -1L
    private var lastFrameUs = Long.MIN_VALUE
    private var emittedFrames = 0L
    private val mvpMatrix = FloatArray(16)
    private val texMatrix = FloatArray(16)

    private var uvMinX = 0f
    private var uvMinY = 0f
    private var uvMaxX = 1f
    private var uvMaxY = 1f
    private val uvTmpIn = FloatArray(4)
    private val uvTmpA = FloatArray(4)
    private val uvTmpB = FloatArray(4)

    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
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
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var preSdrProgram = 0
    private var pyrReduceProgram = 0
    private var pyrLapProgram = 0
    private var pyrReconProgram = 0
    private var clarityGradeProgram = 0
    private var temporalSsimProgram = 0
    private var blitProgram = 0

    private var oesTextureId = 0
    private var g0Fbo = 0; private var g0Tex = 0
    private var g1TmpFbo = 0; private var g1TmpTex = 0
    private var g1Fbo = 0; private var g1Tex = 0
    private var g2TmpFbo = 0; private var g2TmpTex = 0
    private var g2Fbo = 0; private var g2Tex = 0
    private var g3TmpFbo = 0; private var g3TmpTex = 0
    private var g3Fbo = 0; private var g3Tex = 0
    private var l0Fbo = 0; private var l0Tex = 0
    private var l1Fbo = 0; private var l1Tex = 0
    private var l2Fbo = 0; private var l2Tex = 0
    private var r2Fbo = 0; private var r2Tex = 0
    private var r1Fbo = 0; private var r1Tex = 0
    private var workFbo = 0; private var workTex = 0
    private val pingFbos = IntArray(2)
    private val pingTexs = IntArray(2)
    private var pingIdx = 0
    private var hasPrevFrame = false

    private var pPositionLoc = 0
    private var pTexCoordLoc = 0
    private var pMvpLoc = 0
    private var pTexLoc = 0
    private var pSamplerLoc = 0
    private var pHdrTypeLoc = 0
    private var pTexelSizeLoc = 0
    private var pDownRatioLoc = 0
    private var pUvMinLoc = 0
    private var pUvMaxLoc = 0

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
    private var cgTexelLoc = 0
    private var cgGain0Loc = 0
    private var cgSigma0Loc = 0
    private var cgNoiseLoc = 0
    private var cgMicroLoc = 0
    private var cgVibLoc = 0
    private var cgHkLoc = 0
    private var cgSplitLoc = 0

    private var tsPosLoc = 0
    private var tsTexLoc = 0
    private var tsCurrLoc = 0
    private var tsHistLoc = 0
    private var tsMinAlphaLoc = 0
    private var tsGammaLoc = 0
    private var tsValidLoc = 0

    private var bPositionLoc = 0
    private var bTexCoordLoc = 0
    private var bTexLoc = 0
    private var bFrameLoc = 0

    private val invalidateAttachments = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)
    private val quadVertices = GlUtil.createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val quadTexCoords = GlUtil.createFloatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    fun execute(): Uri {
        var succeeded = false
        try {
            openSource()
            prepareAudio()
            createOutput()
            createEncoder()
            setupEgl()
            setupGl()
            createDecoder()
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

    private fun detectSourceFps(trackIndex: Int): Int {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, sourceUri, null)
            ex.selectTrack(trackIndex)
            val pts = ArrayList<Long>(8192)
            while (true) {
                val t = ex.sampleTime
                if (t < 0L) break
                pts.add(t)
                if (!ex.advance()) break
            }
            if (pts.size < 4) return 60
            pts.sort()
            var total = 0L
            var fast = 0L
            for (i in 1 until pts.size) {
                val dt = pts[i] - pts[i - 1]
                if (dt <= 0L) continue
                total += dt
                if (dt < 22_000L) fast += dt
            }
            if (total <= 0L) return 60
            return if (fast * 2L >= total) 60 else 30
        } catch (_: Exception) {
            return 60
        } finally {
            try { ex.release() } catch (_: Exception) {}
        }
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
        audioTrackInSource = audioTrack
        extractor.selectTrack(videoTrack)

        val format = extractor.getTrackFormat(videoTrack)
        inputVideoFormat = format

        val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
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

        val isStory4k = options.outputTarget == OutputTarget.STORY_4K
        val maxLong = if (isStory4k) 3840f else 1920f
        val maxShort = if (isStory4k) 2160f else 1080f

        if (displayWidth > displayHeight) {
            val scale = minOf(1f, maxLong / displayWidth.toFloat(), maxShort / displayHeight.toFloat())
            outWidth = roundTo8((displayWidth * scale).roundToInt())
            outHeight = roundTo8((displayHeight * scale).roundToInt())
        } else if (displayHeight > displayWidth) {
            val scale = minOf(1f, maxShort / displayWidth.toFloat(), maxLong / displayHeight.toFloat())
            outWidth = roundTo8((displayWidth * scale).roundToInt())
            outHeight = roundTo8((displayHeight * scale).roundToInt())
        } else {
            val side = roundTo8(minOf(displayWidth, maxShort.toInt()))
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

        outFps = when {
            options.targetFps <= FPS_AUTO -> detectSourceFps(videoTrack)
            options.targetFps >= 60 -> 60
            else -> 30
        }

        bitRate = if (isStory4k && maxOf(outWidth, outHeight) > 2200) {
            if (outFps == 60) 40_000_000 else 25_000_000
        } else {
            if (outFps == 60) 22_000_000 else 14_000_000
        }
    }

    private fun prepareAudio() {
        val track = audioTrackInSource
        if (track < 0) return
        val format = videoExtractor!!.getTrackFormat(track)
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
        val now = System.currentTimeMillis()
        val resolver = context.contentResolver
        val prefix = if (options.outputTarget == OutputTarget.STORY_4K) "SnapHD_Story4K" else "SnapHD"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "${prefix}_$now.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.DATE_TAKEN, now)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SnapHD")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore insert failed")
        outputUri = uri
        val pfd = resolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("Cannot open the output file")
        outputPfd = pfd
        val mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        mux.setOrientationHint(0)
        muxer = mux
    }

    private fun startMuxer(videoOutputFormat: MediaFormat) {
        if (muxerStarted) throw IllegalStateException("Encoder output format changed twice")
        val mux = muxer!!
        videoTrackIndex = mux.addTrack(videoOutputFormat)
        val audio = audioSource
        if (audio != null) audioTrackIndex = mux.addTrack(audio.format)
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
        encoder!!.signalEndOfInputStream()
        drainVideoEncoder(true)
        if (!muxerStarted) throw IllegalStateException("No video frames were encoded")
        writeAudioUpTo(Long.MAX_VALUE)

        val mux = muxer!!
        mux.stop()
        muxerStarted = false
        mux.release()
        muxer = null
        outputPfd?.close()
        outputPfd = null

        val uri = outputUri!!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            }
            context.contentResolver.update(uri, done, null, null)
        }
        return uri
    }

    private fun discardOutput() {
        val uri = outputUri ?: return
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
        outputUri = null
    }

    private fun buildEncoderFormat(
        mime: String,
        advanced: Boolean,
        info: MediaCodecInfo? = null
    ): MediaFormat {
        val f = MediaFormat.createVideoFormat(mime, outWidth, outHeight)
        f.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, outFps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        if (advanced) {
            f.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            val is4k = maxOf(outWidth, outHeight) > 2200
            if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                val level = when {
                    is4k -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                    outFps >= 60 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
                    else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
                }
                f.setInteger(MediaFormat.KEY_LEVEL, level)
            } else {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                val level = when {
                    is4k -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
                    outFps >= 60 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                    else -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
                }
                f.setInteger(MediaFormat.KEY_LEVEL, level)
            }
            f.setInteger(MediaFormat.KEY_PRIORITY, 1)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, outFps)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                f.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
            if (info != null) {
                applyEncoderQualityKeys(info, mime, f)
            }
        }
        return f
    }

    private fun applyEncoderQualityKeys(info: MediaCodecInfo, mime: String, format: MediaFormat) {
        try {
            val caps = info.getCapabilitiesForType(mime) ?: return
            val encCaps = caps.encoderCapabilities
            if (encCaps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val range = encCaps.complexityRange
                if (range != null && range.upper > range.lower) {
                    format.setInteger(MediaFormat.KEY_COMPLEXITY, range.upper)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_QpBounds)
            ) {
                format.setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 16)
                format.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 30)
                format.setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 18)
                format.setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 34)
            }
            if (isQualcommCodec(info.name)) {
                val def = caps.defaultFormat ?: return
                val camKey = "vendor.qti-ext-enc-content-adaptive-mode.value"
                if (def.containsKey(camKey)) format.setInteger(camKey, 0)
                val ltrKey = "vendor.qti-ext-enc-ltr-count.num-ltr-frames"
                if (def.containsKey(ltrKey)) format.setInteger(ltrKey, 0)
                val bKey = "vendor.qti-ext-enc-intra-period.n-bframes"
                if (def.containsKey(bKey)) format.setInteger(bKey, 0)
                val initIEn = "vendor.qti-ext-enc-initial-qp.qp-i-enable"
                val initI = "vendor.qti-ext-enc-initial-qp.qp-i"
                if (def.containsKey(initIEn) && def.containsKey(initI)) {
                    format.setInteger(initIEn, 1)
                    format.setInteger(initI, 22)
                }
                val initPEn = "vendor.qti-ext-enc-initial-qp.qp-p-enable"
                val initP = "vendor.qti-ext-enc-initial-qp.qp-p"
                if (def.containsKey(initPEn) && def.containsKey(initP)) {
                    format.setInteger(initPEn, 1)
                    format.setInteger(initP, 24)
                }
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    val qtiKeys = def.keys.filter { it.startsWith("vendor.qti-ext-enc-") }
                    Log.d(TAG, "Supported QTI keys on ${info.name}: $qtiKeys")
                }
            }
        } catch (_: Exception) {
        }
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
        val mimesToTry = if (options.outputTarget == OutputTarget.STORY_4K) {
            listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        } else {
            listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
        }

        val allInfos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { isHardwareEncoderInfo(it) }
            .sortedBy { if (isQualcommCodec(it.name)) 0 else 1 }

        for (mime in mimesToTry) {
            val candidates = allInfos.filter { info ->
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
            for (info in candidates) {
                var codec: MediaCodec? = null
                try {
                    codec = MediaCodec.createByCodecName(info.name)
                    try {
                        codec.configure(buildEncoderFormat(mime, true, info), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    } catch (_: Exception) {
                        codec.reset()
                        codec.configure(buildEncoderFormat(mime, false, info), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    }
                    val surface = codec.createInputSurface()
                    codec.start()
                    encoder = codec
                    encoderInputSurface = surface
                    return
                } catch (_: Exception) {
                    try { codec?.release() } catch (_: Exception) {}
                }
            }
        }

        val fallbackMime = MediaFormat.MIMETYPE_VIDEO_AVC
        var fallback = MediaCodec.createEncoderByType(fallbackMime)
        try {
            fallback.configure(buildEncoderFormat(fallbackMime, true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (_: Exception) {
            fallback.release()
            fallback = MediaCodec.createEncoderByType(fallbackMime)
            fallback.configure(buildEncoderFormat(fallbackMime, false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        encoder = fallback
        encoderInputSurface = fallback.createInputSurface()
        fallback.start()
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
                    muxer!!.writeSampleData(videoTrackIndex, data, encoderInfo)
                    writeAudioUpTo(encoderInfo.presentationTimeUs)
                }
                val eos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                enc.releaseOutputBuffer(idx, false)
                if (eos) return
            }
        }
    }

    private fun setupEgl() {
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
        val config = configs[0]

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (ctx == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext ES3 failed")
        eglContext = ctx

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val surface = EGL14.eglCreateWindowSurface(display, config, encoderInputSurface, surfaceAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface failed")
        eglSurface = surface

        if (!EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
            throw RuntimeException("eglMakeCurrent failed")
        }
    }

    private fun createFloatFboTarget(w: Int, h: Int): Pair<Int, Int> {
        val t = IntArray(1)
        val f = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0,
            GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
        )
        GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, t[0], 0
        )
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            // Fallback to RGBA8 if device driver does not support RGBA16F render target
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw RuntimeException("FBO incomplete for ${w}x${h}")
            }
        }
        return Pair(f[0], t[0])
    }

    private fun setupGl() {
        preSdrProgram = GlUtil.createProgram(COLOR_VERTEX_SHADER, PRE_SDR_FRAGMENT_SHADER)
        pPositionLoc = GLES20.glGetAttribLocation(preSdrProgram, "aPosition")
        pTexCoordLoc = GLES20.glGetAttribLocation(preSdrProgram, "aTextureCoord")
        pMvpLoc = GLES20.glGetUniformLocation(preSdrProgram, "uMvpMatrix")
        pTexLoc = GLES20.glGetUniformLocation(preSdrProgram, "uTexMatrix")
        pSamplerLoc = GLES20.glGetUniformLocation(preSdrProgram, "sTexture")
        pHdrTypeLoc = GLES20.glGetUniformLocation(preSdrProgram, "uHdrType")
        pTexelSizeLoc = GLES20.glGetUniformLocation(preSdrProgram, "uTexelSize")
        pDownRatioLoc = GLES20.glGetUniformLocation(preSdrProgram, "uDownRatio")
        pUvMinLoc = GLES20.glGetUniformLocation(preSdrProgram, "uUvMin")
        pUvMaxLoc = GLES20.glGetUniformLocation(preSdrProgram, "uUvMax")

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

        clarityGradeProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, CLARITY_GRADE_SHADER)
        cgPosLoc = GLES20.glGetAttribLocation(clarityGradeProgram, "aPosition")
        cgTexLoc = GLES20.glGetAttribLocation(clarityGradeProgram, "aTextureCoord")
        cgL0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uL0Tex")
        cgR1Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uR1Tex")
        cgTexelLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uTexelSize")
        cgGain0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uGain0")
        cgSigma0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uSigmaR0")
        cgNoiseLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uNoiseFloor")
        cgMicroLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uMicroContrast")
        cgVibLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uVibrancy")
        cgHkLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uHKStrength")
        cgSplitLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uSplitDepth")

        temporalSsimProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, TEMPORAL_SSIM_SHADER)
        tsPosLoc = GLES20.glGetAttribLocation(temporalSsimProgram, "aPosition")
        tsTexLoc = GLES20.glGetAttribLocation(temporalSsimProgram, "aTextureCoord")
        tsCurrLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uCurrentFrame")
        tsHistLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uHistoryFrame")
        tsMinAlphaLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uMinAlpha")
        tsGammaLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uVarianceGamma")
        tsValidLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uHistoryValid")

        blitProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, BLIT_OETF_DITHER_SHADER)
        bPositionLoc = GLES20.glGetAttribLocation(blitProgram, "aPosition")
        bTexCoordLoc = GLES20.glGetAttribLocation(blitProgram, "aTextureCoord")
        bTexLoc = GLES20.glGetUniformLocation(blitProgram, "sTex")
        bFrameLoc = GLES20.glGetUniformLocation(blitProgram, "uFrame")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        createFloatFboTarget(outWidth, outHeight).also { g0Fbo = it.first; g0Tex = it.second }
        createFloatFboTarget(w1, outHeight).also { g1TmpFbo = it.first; g1TmpTex = it.second }
        createFloatFboTarget(w1, h1).also { g1Fbo = it.first; g1Tex = it.second }
        createFloatFboTarget(w2, h1).also { g2TmpFbo = it.first; g2TmpTex = it.second }
        createFloatFboTarget(w2, h2).also { g2Fbo = it.first; g2Tex = it.second }
        createFloatFboTarget(w3, h2).also { g3TmpFbo = it.first; g3TmpTex = it.second }
        createFloatFboTarget(w3, h3).also { g3Fbo = it.first; g3Tex = it.second }

        createFloatFboTarget(outWidth, outHeight).also { l0Fbo = it.first; l0Tex = it.second }
        createFloatFboTarget(w1, h1).also { l1Fbo = it.first; l1Tex = it.second }
        createFloatFboTarget(w2, h2).also { l2Fbo = it.first; l2Tex = it.second }
        createFloatFboTarget(w2, h2).also { r2Fbo = it.first; r2Tex = it.second }
        createFloatFboTarget(w1, h1).also { r1Fbo = it.first; r1Tex = it.second }
        createFloatFboTarget(outWidth, outHeight).also { workFbo = it.first; workTex = it.second }

        for (i in 0 until 2) {
            createFloatFboTarget(outWidth, outHeight).also {
                pingFbos[i] = it.first
                pingTexs[i] = it.second
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        val thread = HandlerThread("SnapHD-FrameListener").apply { start() }
        frameThread = thread

        val st = SurfaceTexture(oesTextureId)
        st.setOnFrameAvailableListener(
            SurfaceTexture.OnFrameAvailableListener { _ -> frameSignal.release() },
            Handler(thread.looper)
        )
        surfaceTexture = st
        decoderSurface = Surface(st)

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

    private fun bindTargetFbo(fbo: Int, w: Int, h: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, invalidateAttachments, 0)
        GLES30.glViewport(0, 0, w, h)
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

    private fun runReducePass(srcTex: Int, dstFbo: Int, dstW: Int, dstH: Int, ax: Int, ay: Int) {
        bindTargetFbo(dstFbo, dstW, dstH)
        GLES20.glUseProgram(pyrReduceProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
        GLES20.glUniform1i(redSrcLoc, 0)
        GLES30.glUniform2i(redAxisLoc, ax, ay)
        drawQuad(redPosLoc, redTexLoc)
    }

    private fun runLaplacianPass(fineTex: Int, coarseTex: Int, dstFbo: Int, dstW: Int, dstH: Int) {
        bindTargetFbo(dstFbo, dstW, dstH)
        GLES20.glUseProgram(pyrLapProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fineTex)
        GLES20.glUniform1i(lapFineLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, coarseTex)
        GLES20.glUniform1i(lapCoarseLoc, 1)
        drawQuad(lapPosLoc, lapTexLoc)
    }

    private fun drawColorPass() {
        val prevIdx = 1 - pingIdx
        val isStreak = options.outputTarget == OutputTarget.STREAK_1080P

        // Pass 0: External OES -> Linear-Light BT.709 RGBA16F (g0Fbo)
        bindTargetFbo(g0Fbo, outWidth, outHeight)
        GLES20.glUseProgram(preSdrProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(pSamplerLoc, 0)
        GLES20.glUniform1i(pHdrTypeLoc, hdrType)

        val texelX = 1f / codedWidth.coerceAtLeast(1).toFloat()
        val texelY = 1f / codedHeight.coerceAtLeast(1).toFloat()
        val outStep = (maxOf(codedWidth, codedHeight).toFloat() /
            maxOf(outWidth, outHeight).coerceAtLeast(1).toFloat()).coerceAtLeast(1f)
        GLES20.glUniform2f(pTexelSizeLoc, texelX, texelY)
        GLES20.glUniform1f(pDownRatioLoc, outStep)
        GLES20.glUniform2f(pUvMinLoc, uvMinX, uvMinY)
        GLES20.glUniform2f(pUvMaxLoc, uvMaxX, uvMaxY)
        GLES20.glUniformMatrix4fv(pMvpLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(pTexLoc, 1, false, texMatrix, 0)
        drawQuad(pPositionLoc, pTexCoordLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        // NATURAL mode: clean linear-to-BT.709 OETF + TPDF dither directly to FBO 0
        if (options.colorPreset == ColorPreset.NATURAL) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, outWidth, outHeight)
            GLES20.glUseProgram(blitProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, g0Tex)
            GLES20.glUniform1i(bTexLoc, 0)
            GLES20.glUniform1f(bFrameLoc, emittedFrames.toFloat())
            drawQuad(bPositionLoc, bTexCoordLoc)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            return
        }

        // Pass 1: 4-Level Linear-Light Gaussian Pyramid (G0 -> G1 -> G2 -> G3)
        runReducePass(g0Tex, g1TmpFbo, w1, outHeight, 1, 0)
        runReducePass(g1TmpTex, g1Fbo, w1, h1, 0, 1)
        runReducePass(g1Tex, g2TmpFbo, w2, h1, 1, 0)
        runReducePass(g2TmpTex, g2Fbo, w2, h2, 0, 1)
        runReducePass(g2Tex, g3TmpFbo, w3, h2, 1, 0)
        runReducePass(g3TmpTex, g3Fbo, w3, h3, 0, 1)

        // Pass 2: Exact Polyphase Laplacian Bands (L0, L1, L2)
        runLaplacianPass(g0Tex, g1Tex, l0Fbo, outWidth, outHeight)
        runLaplacianPass(g1Tex, g2Tex, l1Fbo, w1, h1)
        runLaplacianPass(g2Tex, g3Tex, l2Fbo, w2, h2)

        // Pass 3A: Reconstruct R2 = remap(L2) + Expand(G3)
        bindTargetFbo(r2Fbo, w2, h2)
        GLES20.glUseProgram(pyrReconProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, l2Tex)
        GLES20.glUniform1i(recLapLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, g3Tex)
        GLES20.glUniform1i(recCoarseLoc, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, l0Tex)
        GLES20.glUniform1i(recL0Loc, 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, g1Tex)
        GLES20.glUniform1i(recG1Loc, 3)
        GLES20.glUniform1f(recGainLoc, 0.24f)
        GLES20.glUniform1f(recSigmaLoc, 0.10f)
        GLES20.glUniform1f(recSaoLamLoc, 0.0f)
        GLES20.glUniform1f(recSaoTauLoc, 0.035f)
        GLES20.glUniform1f(recNoiseLoc, 0.008f)
        GLES20.glUniform1f(recClipLoc, 0.08f)
        GLES30.glUniform1i(recLevelLoc, 2)
        drawQuad(recPosLoc, recTexLoc)

        // Pass 3B: Reconstruct R1 = remap(L1) + Inverse-SAO(G1) + Expand(R2)
        bindTargetFbo(r1Fbo, w1, h1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, l1Tex)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, r2Tex)
        GLES20.glUniform1f(recGainLoc, if (isStreak) 0.45f else 0.36f)
        GLES20.glUniform1f(recSigmaLoc, 0.08f)
        GLES20.glUniform1f(recSaoLamLoc, if (isStreak) 0.18f else 0.06f)
        GLES30.glUniform1i(recLevelLoc, 1)
        drawQuad(recPosLoc, recTexLoc)

        // Pass 4: R0 Reconstruct + Midtone Micro-Contrast + Uchimura Filmic + OKLab/HK -> workFbo
        bindTargetFbo(workFbo, outWidth, outHeight)
        GLES20.glUseProgram(clarityGradeProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, l0Tex)
        GLES20.glUniform1i(cgL0Loc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, r1Tex)
        GLES20.glUniform1i(cgR1Loc, 1)
        GLES20.glUniform2f(cgTexelLoc, 1f / outWidth.toFloat(), 1f / outHeight.toFloat())
        GLES20.glUniform1f(cgGain0Loc, if (isStreak) 0.10f else 0.16f)
        GLES20.glUniform1f(cgSigma0Loc, 0.04f)
        GLES20.glUniform1f(cgNoiseLoc, 0.008f)
        GLES20.glUniform1f(cgMicroLoc, if (isStreak) 0.40f else 0.32f)
        GLES20.glUniform1f(cgVibLoc, 0.36f)
        GLES20.glUniform1f(cgHkLoc, 0.14f)
        GLES20.glUniform1f(cgSplitLoc, 0.50f)
        drawQuad(cgPosLoc, cgTexLoc)

        // Pass 5: 3x3 Patch SSIM + YCoCg Variance Clipping Temporal Stabilizer -> pingFbos[pingIdx]
        bindTargetFbo(pingFbos[pingIdx], outWidth, outHeight)
        GLES20.glUseProgram(temporalSsimProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, workTex)
        GLES20.glUniform1i(tsCurrLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pingTexs[prevIdx])
        GLES20.glUniform1i(tsHistLoc, 1)
        GLES20.glUniform1f(tsMinAlphaLoc, 0.15f)
        GLES20.glUniform1f(tsGammaLoc, 1.15f)
        GLES20.glUniform1f(tsValidLoc, if (hasPrevFrame) 1f else 0f)
        drawQuad(tsPosLoc, tsTexLoc)

        for (u in 3 downTo 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + u)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }

        // Pass 6: Linear -> BT.709 OETF + 1-sample TPDF IGN +-0.50 LSB Dither -> FBO 0
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(blitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pingTexs[pingIdx])
        GLES20.glUniform1i(bTexLoc, 0)
        GLES20.glUniform1f(bFrameLoc, emittedFrames.toFloat())
        drawQuad(bPositionLoc, bTexCoordLoc)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        pingIdx = prevIdx
        hasPrevFrame = true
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
        val dec = decoder!!
        val extractor = videoExtractor!!
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var idleLoops = 0

        while (!outputDone) {
            if (!inputDone) {
                val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = dec.getInputBuffer(inIdx)!!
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
                val outFmt = dec.outputFormat
                if (outFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    val outTransfer = outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    hdrType = when (outTransfer) {
                        MediaFormat.COLOR_TRANSFER_ST2084 -> 1
                        MediaFormat.COLOR_TRANSFER_HLG -> 2
                        else -> 0
                    }
                }
            } else if (outIdx >= 0) {
                idleLoops = 0
                val render = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                if (render) {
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

    private fun handleDecodedFrame(decoderPtsUs: Long) {
        awaitFrame()
        val st = surfaceTexture!!
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        updateUvBounds()

        val textureNs = st.timestamp
        val frameUs = if (textureNs > 0L) textureNs / 1_000L else decoderPtsUs
        if (frameUs <= lastFrameUs) return
        lastFrameUs = frameUs

        if (gridOriginUs < 0L) {
            gridOriginUs = frameUs
            timeBaseUs = frameUs
            audioSource?.skipBefore(frameUs)
        }

        val relativeNs = (frameUs - gridOriginUs).coerceAtLeast(0L) * 1_000L
        val slotDurationNs = NS_PER_SECOND / outFps
        val targetSlot = (relativeNs + slotDurationNs / 2L - slotDurationNs / 100L) / slotDurationNs
        while (emittedFrames <= targetSlot) {
            val gridNs = emittedFrames * NS_PER_SECOND / outFps
            emitFrame(gridNs)
            emittedFrames++
        }
        reportProgress(frameUs)
    }

    private fun emitFrame(gridNs: Long) {
        drawColorPass()
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, gridNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        drainVideoEncoder(false)
    }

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
                preSdrProgram, pyrReduceProgram, pyrLapProgram, pyrReconProgram,
                clarityGradeProgram, temporalSsimProgram, blitProgram
            )
            for (p in progs) if (p != 0) GLES20.glDeleteProgram(p)
            if (oesTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            val fbos = intArrayOf(
                g0Fbo, g1TmpFbo, g1Fbo, g2TmpFbo, g2Fbo, g3TmpFbo, g3Fbo,
                l0Fbo, l1Fbo, l2Fbo, r2Fbo, r1Fbo, workFbo, pingFbos[0], pingFbos[1]
            )
            val texs = intArrayOf(
                g0Tex, g1TmpTex, g1Tex, g2TmpTex, g2Tex, g3TmpTex, g3Tex,
                l0Tex, l1Tex, l2Tex, r2Tex, r1Tex, workTex, pingTexs[0], pingTexs[1]
            )
            GLES20.glDeleteFramebuffers(fbos.size, fbos, 0)
            GLES20.glDeleteTextures(texs.size, texs, 0)
        } catch (_: Exception) {}
        preSdrProgram = 0; pyrReduceProgram = 0; pyrLapProgram = 0; pyrReconProgram = 0
        clarityGradeProgram = 0; temporalSsimProgram = 0; blitProgram = 0
        oesTextureId = 0

        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
        } catch (_: Exception) {}
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE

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
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        try { videoExtractor?.release() } catch (_: Exception) {}
        videoExtractor = null
        audioSource?.release()
        audioSource = null
    }
}
