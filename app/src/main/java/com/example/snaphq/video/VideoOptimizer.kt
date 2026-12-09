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

private val COLOR_VERTEX_SHADER = """
uniform mat4 uMvpMatrix;
uniform mat4 uTexMatrix;
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
varying vec2 vTextureCoord;
void main() {
    gl_Position = uMvpMatrix * aPosition;
    vTextureCoord = (uTexMatrix * aTextureCoord).xy;
}
""".trimIndent()

// NOTE: keep all GLSL shaders ASCII-only (including comments) to avoid driver compile issues.
// Pass 0: External OES -> 2x2 downsample (for 4K->1080p) + C2 Highlight Roll-off HDR->SDR BT.709.
private val PRE_SDR_FRAGMENT_SHADER = """
#extension GL_OES_EGL_image_external : require
precision highp float;

varying vec2 vTextureCoord;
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

vec3 linearToDisplay(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(max(c, vec3(0.0031308)), vec3(1.0 / 2.4)) - 0.055;
    return mix(hi, lo, step(c, vec3(0.0031308)));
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
    return texture2D(sTexture, clamp(uv, uUvMin, uUvMax)).rgb;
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
            c = sampleExt(uv + vec2(-o.x, -o.y))
              + sampleExt(uv + vec2( o.x, -o.y))
              + sampleExt(uv + vec2(-o.x,  o.y))
              + sampleExt(uv + vec2( o.x,  o.y));
            c *= 0.25;
        } else {
            c = sampleExt(uv);
        }
        gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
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
    gl_FragColor = vec4(linearToDisplay(sdrLin), 1.0);
}
""".trimIndent()

private val SCREEN_VERTEX_SHADER = """
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
varying vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = aTextureCoord.xy;
}
""".trimIndent()

// Pass 1a: Self-Guided (mean, var) + (Cb, Cr) 2x2 init (full -> half) in RGBA8 (PYR_U8).
private val PYRAMID_MV_INIT_SHADER = """
precision highp float;

uniform sampler2D uSrc;
uniform vec2 uInvSrcSize;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);

void main() {
    vec2 p = (floor(gl_FragCoord.xy) * 2.0 + 0.5) * uInvSrcSize;
    vec2 d = uInvSrcSize;
    vec3 c0 = texture2D(uSrc, p).rgb;
    vec3 c1 = texture2D(uSrc, p + vec2(d.x, 0.0)).rgb;
    vec3 c2 = texture2D(uSrc, p + vec2(0.0, d.y)).rgb;
    vec3 c3 = texture2D(uSrc, p + d).rgb;

    float y0 = dot(c0, LUMA709);
    float y1 = dot(c1, LUMA709);
    float y2 = dot(c2, LUMA709);
    float y3 = dot(c3, LUMA709);

    float m = 0.25 * (y0 + y1 + y2 + y3);
    float v = 0.25 * ((y0 - m) * (y0 - m) + (y1 - m) * (y1 - m)
                    + (y2 - m) * (y2 - m) + (y3 - m) * (y3 - m));

    vec3 cm = 0.25 * (c0 + c1 + c2 + c3);
    float cb = (cm.b - m) / 1.8556 + 0.5;
    float cr = (cm.r - m) / 1.5748 + 0.5;

    gl_FragColor = vec4(clamp(m, 0.0, 1.0), clamp(sqrt(v) * 2.0, 0.0, 1.0),
                        clamp(cb, 0.0, 1.0), clamp(cr, 0.0, 1.0));
}
""".trimIndent()

// Pass 1b/1c: Self-Guided (mean, var) + (Cb, Cr) 2x2 pyramid downsample (half->quarter->eighth).
private val PYRAMID_MV_DOWN_SHADER = """
precision highp float;

uniform sampler2D uChild;
uniform vec2 uInvChildSize;

vec2 dec(vec2 t) {
    float s = t.y * 0.5;
    return vec2(t.x, s * s);
}

void main() {
    vec2 p = (floor(gl_FragCoord.xy) * 2.0 + 0.5) * uInvChildSize;
    vec2 d = uInvChildSize;
    vec4 t0 = texture2D(uChild, p);
    vec4 t1 = texture2D(uChild, p + vec2(d.x, 0.0));
    vec4 t2 = texture2D(uChild, p + vec2(0.0, d.y));
    vec4 t3 = texture2D(uChild, p + d);

    vec2 a = dec(t0.rg);
    vec2 b = dec(t1.rg);
    vec2 c = dec(t2.rg);
    vec2 e = dec(t3.rg);

    float m = 0.25 * (a.x + b.x + c.x + e.x);
    float vb = 0.25 * ((a.x - m) * (a.x - m) + (b.x - m) * (b.x - m)
                     + (c.x - m) * (c.x - m) + (e.x - m) * (e.x - m));
    float v = 0.25 * (a.y + b.y + c.y + e.y) + vb;

    float cb = 0.25 * (t0.b + t1.b + t2.b + t3.b);
    float cr = 0.25 * (t0.a + t1.a + t2.a + t3.a);

    gl_FragColor = vec4(clamp(m, 0.0, 1.0), clamp(sqrt(v) * 2.0, 0.0, 1.0),
                        clamp(cb, 0.0, 1.0), clamp(cr, 0.0, 1.0));
}
""".trimIndent()

// Pass 2A: Separable 7-tap Wiener Horizontal Pass (Prompt 1) for 1.5x downscale compensation.
// Packs RGBA8: R=Y0, G=128/255 + dYh*0.625, B=yMinH, A=yMaxH.
private val WIENER_H_FRAGMENT_SHADER = """
precision highp float;

varying vec2 vTexCoord;
uniform sampler2D uSrc;
uniform vec2 uTexel;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);

float lumaAt(float dx) {
    return dot(texture2D(uSrc, vTexCoord + vec2(dx * uTexel.x, 0.0)).rgb, LUMA709);
}

void main() {
    float ym3 = lumaAt(-3.0);
    float ym2 = lumaAt(-2.0);
    float ym1 = lumaAt(-1.0);
    float y0  = lumaAt( 0.0);
    float yp1 = lumaAt( 1.0);
    float yp2 = lumaAt( 2.0);
    float yp3 = lumaAt( 3.0);

    float yw = -0.0942965 * (ym3 + yp3)
               -0.2020387 * (ym2 + yp2)
               +0.3685577 * (ym1 + yp1)
               +0.8555550 * y0;
    float dYh = clamp(yw - y0, -0.40, 0.40);
    float encDelta = (128.0 / 255.0) + dYh * 0.625;
    float yMinH = min(y0, min(ym1, yp1));
    float yMaxH = max(y0, max(ym1, yp1));

    gl_FragColor = vec4(clamp(y0, 0.0, 1.0), clamp(encDelta, 0.0, 1.0),
                        clamp(yMinH, 0.0, 1.0), clamp(yMaxH, 0.0, 1.0));
}
""".trimIndent()

// Pass 2B: Unified SnapHD v6 Perceptual Engine:
// - Prompt 1: Vertical 7-tap Wiener + rational soft-knee zero-white-halo clamp
// - Prompt 2 (p2_a + p2_b): Single-pass 4x4 Structure Tensor + Coherence + 3x3 halo clamp
// - Prompt 3 (p3_a): CbCr Skin Ellipse + 4:2:0 +-2px luma-guided chroma de-fringing + gamut k
// - Prompt 4: Pyramid Opponent Saliency (0.03..0.14) + JND Soft Shrinkage (0.50)
// - Prompt 7 (p7_a): Self-Guided (mean, var) 3D Illumination-Reflectance Pop
// - Prompt 8: Fast sqrt-Halley OKLab + trig-free HK deepening (SNAPHD_VIVID)
private val UNIFIED_CLARITY_SHADER = """
precision highp float;

varying vec2 vTexCoord;
uniform sampler2D uFull;
uniform sampler2D uWienerH;
uniform sampler2D uHalf;
uniform sampler2D uQuarter;
uniform sampler2D uEighth;
uniform vec2 uTexel;
uniform int uColorMode;   // 0 = NATURAL, 1 = SNAPHD_VIVID
uniform int uTargetMode;  // 0 = STREAK_1080P, 1 = STORY_4K

const vec3 W709 = vec3(0.2126, 0.7152, 0.0722);
const vec3 OK_A = vec3(0.3405, -0.4653,  0.1248);
const vec3 OK_B = vec3(0.1051,  0.3189, -0.4240);

const vec2 SKIN_C  = vec2(-0.072, 0.111);
const vec2 SKIN_U  = vec2(-0.545, 0.839);
const vec2 SKIN_V  = vec2( 0.839, 0.545);
const vec2 SKIN_AB = vec2( 0.085, 0.035);

const mat3 M_LRGB_TO_LMS = mat3(
    +0.4122214708, +0.2119034982, +0.0883024619,
    +0.5363325363, +0.6806995451, +0.2817188376,
    +0.0514459929, +0.1073969566, +0.6299787005
);
const mat3 M_LMS_TO_OKLAB = mat3(
    +0.2104542553, +1.9779984951, +0.0259040371,
    +0.7936177850, -2.4285922050, +0.7827717662,
    -0.0040720468, +0.4505937099, -0.8086757660
);
const mat3 M_OKLAB_TO_LMS = mat3(
    +1.0000000000, +1.0000000000, +1.0000000000,
    +0.3963377774, -0.1055613458, -0.0894841775,
    +0.2158037573, -0.0638541728, -1.2914855480
);
const mat3 M_LMS_TO_LRGB = mat3(
    +4.0767416621, -1.2684380046, -0.0041960863,
    -3.3077115913, +2.6097574011, -0.7034186147,
    +0.2309699292, -0.3413193965, +1.7076147010
);

float lumaY(vec3 c) { return dot(c, W709); }

vec2 decMV(vec2 t) {
    float s = t.y * 0.5;
    return vec2(t.x, s * s);
}

vec2 cbcr709(vec3 c) {
    float y = dot(c, W709);
    return vec2((c.b - y) * (1.0 / 1.8556), (c.r - y) * (1.0 / 1.5748));
}

float skinWeight(vec3 rgbBlur) {
    float y = dot(rgbBlur, W709);
    vec2 p = cbcr709(rgbBlur) - SKIN_C;
    vec2 tv = vec2(dot(p, SKIN_U), dot(p, SKIN_V)) / SKIN_AB;
    float e = sqrt(dot(tv, tv));
    float wc = 1.0 - smoothstep(0.75, 1.35, e);
    float wy = smoothstep(0.10, 0.25, y) * (1.0 - smoothstep(0.90, 0.98, y));
    return wc * wy;
}

void chromaTap(vec3 c, float yTap, float yC, float spatial, inout vec3 acc, inout float wsum) {
    float dy = yTap - yC;
    float r = 1.0 / (1.0 + 400.0 * dy * dy);
    float w = spatial * r * r;
    acc += w * (c - yTap);
    wsum += w;
}

vec3 fastCbrt(vec3 x) {
    vec3 ax = abs(x);
    vec3 u = sqrt(sqrt(ax));
    vec3 p = vec3(0.46152344) + 0.53847656 * u;
    vec3 p3 = p * p * p;
    vec3 y = u * p * (p3 + 2.0 * u) / (2.0 * p3 + u);
    return sign(x) * y;
}

vec3 srgbToLinear(vec3 c) {
    vec3 lo = c / 12.92;
    vec3 hi = pow((max(c, vec3(0.04045)) + 0.055) / 1.055, vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), c));
}

vec3 linearToSrgb(vec3 c) {
    vec3 cl = clamp(c, vec3(0.0), vec3(1.0));
    vec3 lo = 12.92 * cl;
    vec3 hi = 1.055 * pow(max(cl, vec3(0.0031308)), vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), cl));
}

vec3 applyOklabVibrancyHK(vec3 srgb, float vibrancy, float hkStrength, float skin) {
    vec3 linRgb = srgbToLinear(srgb);
    vec3 lms = M_LRGB_TO_LMS * linRgb;
    vec3 lab = M_LMS_TO_OKLAB * fastCbrt(lms);
    float L = lab.x;
    vec2 ab = lab.yz;
    float C = length(ab);

    float neutralMask = smoothstep(0.012, 0.045, C);
    vec2 abDir = ab / max(C, 0.0001);

    float rgbMin = min(linRgb.r, min(linRgb.g, linRgb.b));
    float rgbMax = max(linRgb.r, max(linRgb.g, linRgb.b));
    float wallHeadroom = smoothstep(0.0, 0.03, rgbMin) * (1.0 - smoothstep(0.80, 1.0, rgbMax));
    float chromaTaper = 1.0 - smoothstep(0.06, 0.22, C);
    float lumaHeadroom = (1.0 - smoothstep(0.68, 0.98, L)) * smoothstep(0.0, 0.14, L);

    // Protect skin tones from excess vibrancy
    float skinDamp = 1.0 - 0.72 * skin;
    float chromaScale = 1.0 + vibrancy * skinDamp * neutralMask * chromaTaper * lumaHeadroom
                              * (0.35 + 0.65 * wallHeadroom);
    vec2 abNew = ab * chromaScale;
    float CNew = C * chromaScale;

    float hkHue = clamp(0.62 + dot(abDir, vec2(0.18, -0.36)), 0.25, 1.0);
    float hkLumaEnv = smoothstep(0.04, 0.32, L) * (1.0 - 0.35 * smoothstep(0.85, 1.0, L));
    float deltaL = hkStrength * skinDamp * neutralMask * hkHue * hkLumaEnv * CNew;
    float LNew = clamp(L - deltaL, 0.0, 1.0);

    vec3 lmsC = M_OKLAB_TO_LMS * vec3(LNew, abNew);
    vec3 outRgb = M_LMS_TO_LRGB * (lmsC * lmsC * lmsC);

    float g = clamp(LNew * LNew * LNew, 0.0, 1.0);
    vec3 hiRatio = max(outRgb - g, vec3(0.0)) / max(1.0 - g, 0.0001);
    vec3 loRatio = max(g - outRgb, vec3(0.0)) / max(g, 0.0001);
    float rho = max(hiRatio.r, max(hiRatio.g, max(hiRatio.b,
                   max(loRatio.r, max(loRatio.g, loRatio.b)))));

    vec3 hiIn = max(linRgb - g, vec3(0.0)) / max(1.0 - g, 0.0001);
    vec3 loIn = max(g - linRgb, vec3(0.0)) / max(g, 0.0001);
    float rhoIn = max(hiIn.r, max(hiIn.g, max(hiIn.b,
                   max(loIn.r, max(loIn.g, loIn.b)))));

    float rho0 = 0.78;
    float rhoMax = max(0.96, min(rhoIn, 0.995));
    float h = max(rhoMax - rho0, 0.0001);
    float d = max(rho - rho0, 0.0);
    float rhoSafe = rho0 + (h * d) / (h + d);
    float t = mix(1.0, rhoSafe / max(rho, rho0), step(rho0, rho));
    outRgb = mix(vec3(g), outRgb, t);

    vec3 finalLin = mix(linRgb, outRgb, neutralMask);
    return linearToSrgb(finalLin);
}

float wienerVerticalDelta(float yC) {
    vec4 wm3 = texture2D(uWienerH, vTexCoord + vec2(0.0, -3.0 * uTexel.y));
    vec4 wm2 = texture2D(uWienerH, vTexCoord + vec2(0.0, -2.0 * uTexel.y));
    vec4 wm1 = texture2D(uWienerH, vTexCoord + vec2(0.0, -1.0 * uTexel.y));
    vec4 w0  = texture2D(uWienerH, vTexCoord);
    vec4 wp1 = texture2D(uWienerH, vTexCoord + vec2(0.0,  1.0 * uTexel.y));
    vec4 wp2 = texture2D(uWienerH, vTexCoord + vec2(0.0,  2.0 * uTexel.y));
    vec4 wp3 = texture2D(uWienerH, vTexCoord + vec2(0.0,  3.0 * uTexel.y));

    float ym3 = wm3.r + (wm3.g - (128.0 / 255.0)) * 1.6;
    float ym2 = wm2.r + (wm2.g - (128.0 / 255.0)) * 1.6;
    float ym1 = wm1.r + (wm1.g - (128.0 / 255.0)) * 1.6;
    float yw0 = w0.r  + (w0.g  - (128.0 / 255.0)) * 1.6;
    float yp1 = wp1.r + (wp1.g - (128.0 / 255.0)) * 1.6;
    float yp2 = wp2.r + (wp2.g - (128.0 / 255.0)) * 1.6;
    float yp3 = wp3.r + (wp3.g - (128.0 / 255.0)) * 1.6;

    float y2d = -0.0942965 * (ym3 + yp3)
                -0.2020387 * (ym2 + yp2)
                +0.3685577 * (ym1 + yp1)
                +0.8555550 * yw0;
    float dY = y2d - yC;

    float yMin = min(w0.b, min(wm1.b, wp1.b));
    float yMax = max(w0.a, max(wm1.a, wp1.a));
    float wWhite = clamp((0.85 - yMax) / 0.30, 0.0, 1.0);
    float posLim = max(yMax - yC, 0.0) + 0.06 * wWhite;
    float negLim = max(yC - yMin, 0.0) + 0.08;
    if (dY > 0.0) {
        dY = dY * posLim / (dY + posLim + 1e-5);
    } else {
        float ad = -dY;
        dY = -(ad * negLim / (ad + negLim + 1e-5));
    }
    return dY;
}

void main() {
    vec3 cC = texture2D(uFull, vTexCoord).rgb;
    float yC = lumaY(cC);

    // NATURAL mode: clean Wiener pre-downscale for Streak, zero color grading
    if (uColorMode == 0) {
        if (uTargetMode == 0) {
            float dW = wienerVerticalDelta(yC) * 0.45;
            gl_FragColor = vec4(clamp(cC + vec3(dW), 0.0, 1.0), 1.0);
        } else {
            gl_FragColor = vec4(cC, 1.0);
        }
        return;
    }

    // 1. 3x3 + 4 far axial taps (4:2:0 chroma pitch)
    vec3 cUL = texture2D(uFull, vTexCoord + uTexel * vec2(-1.0, -1.0)).rgb;
    vec3 cU  = texture2D(uFull, vTexCoord + uTexel * vec2( 0.0, -1.0)).rgb;
    vec3 cUR = texture2D(uFull, vTexCoord + uTexel * vec2( 1.0, -1.0)).rgb;
    vec3 cL  = texture2D(uFull, vTexCoord + uTexel * vec2(-1.0,  0.0)).rgb;
    vec3 cR  = texture2D(uFull, vTexCoord + uTexel * vec2( 1.0,  0.0)).rgb;
    vec3 cDL = texture2D(uFull, vTexCoord + uTexel * vec2(-1.0,  1.0)).rgb;
    vec3 cD  = texture2D(uFull, vTexCoord + uTexel * vec2( 0.0,  1.0)).rgb;
    vec3 cDR = texture2D(uFull, vTexCoord + uTexel * vec2( 1.0,  1.0)).rgb;

    float yUL = lumaY(cUL), yU = lumaY(cU), yUR = lumaY(cUR);
    float yL  = lumaY(cL),                 yR  = lumaY(cR);
    float yDL = lumaY(cDL), yD = lumaY(cD), yDR = lumaY(cDR);

    float yMin = min(min(min(yUL, yU), min(yUR, yL)), min(min(yC, yR), min(yDL, min(yD, yDR))));
    float yMax = max(max(max(yUL, yU), max(yUR, yL)), max(max(yC, yR), max(yDL, max(yD, yDR))));

    // 2. Prompt 7 (p7_a): Self-Guided Illumination-Reflectance 3D Pop + Saliency
    vec4 hT = texture2D(uHalf, vTexCoord);
    vec4 qT = texture2D(uQuarter, vTexCoord);
    vec4 eT = texture2D(uEighth, vTexCoord);
    vec2 h = decMV(hT.rg);
    vec2 q = decMV(qT.rg);
    vec2 e = decMV(eT.rg);

    const float eps2 = 0.0025;
    vec3 a = vec3(h.y, q.y, e.y) / (vec3(h.y, q.y, e.y) + eps2);
    vec3 Ls = vec3(h.x, q.x, e.x) + a * (yC - vec3(h.x, q.x, e.x));
    float L = dot(Ls, vec3(0.45, 0.35, 0.20));

    const float delta = 1.0 / 256.0;
    float ly = log2(yC + delta);
    float ll = log2(L + delta);
    float r = ly - ll;
    float N = smoothstep(0.015, 0.06, abs(r));
    float S = smoothstep(0.03, 0.15, L);
    float gammaR = (uTargetMode == 0) ? 1.22 : 1.18;
    float dr = (gammaR - 1.0) * N * S * r;
    dr *= inversesqrt(1.0 + dr * dr * (1.0 / 0.35) * (1.0 / 0.35));

    // Illumination toe + rolloff
    float L1 = max(exp2(0.98 * ll) - pow(delta, 0.98), 0.0);
    float L2 = L1 * (0.94 + 0.06 * smoothstep(0.0, 0.18, L1));
    float ks = clamp((L2 - 0.80) / 0.20, 0.0, 1.0);
    float Lp = L2 + 0.18 * 0.20 * ks * ks * (1.0 - ks);

    float hh = max(-log2(Lp + delta) - max(r, 0.0), 0.0);
    float dp = max(dr, 0.0);
    dr = dr - dp + dp * hh / (hh + dp + 1e-4);
    float yPop = max((Lp + delta) * exp2(r + dr) - delta, 0.0);
    float dPop = clamp(yPop - yC, -0.10, 0.10);

    // 3. Prompt 4: Pyramid Opponent Saliency (0.03..0.14) + Soft JND Shrinkage (0.50)
    vec2 cbcrC = cbcr709(cC);
    float sL = abs(yC - 0.5 * (h.x + e.x));
    float sC = length(cbcrC - (0.5 * (hT.ba + eT.ba) - 0.5));
    float sRaw = sL + 1.4 * sC;
    float saliency = smoothstep(0.03, 0.14, sRaw);

    float yBlur = (yUL + yUR + yDL + yDR + 2.0 * (yU + yD + yL + yR) + 4.0 * yC) * 0.0625;
    float dDetail = yC - yBlur;
    float tBase = 0.008 + 0.012 * (1.0 - smoothstep(0.10, 0.35, yC));
    float tJnd = tBase * mix(1.0, 0.20, saliency);
    float dShrink = sign(dDetail) * max(abs(dDetail) - tJnd, 0.0) - dDetail;
    float dJnd = 0.50 * (1.0 - saliency) * dShrink;

    // 4. Prompt 2 (p2_a + p2_b): Structure Tensor Anisotropic Sharpening + Halo Clamp
    float gx = ((yUR + 2.0 * yR + yDR) - (yUL + 2.0 * yL + yDL)) * 0.25;
    float gy = ((yDL + 2.0 * yD + yDR) - (yUL + 2.0 * yU + yUR)) * 0.25;
    float G = sqrt(gx * gx + gy * gy);

    // 2x2 sub-gradient tensor from 3x3 for fast 1-pass anisotropy
    float gx0 = (yC - yL); float gy0 = (yC - yU);
    float gx1 = (yR - yC); float gy1 = (yD - yC);
    float Jxx = 0.5 * (gx0 * gx0 + gx1 * gx1) + gx * gx;
    float Jyy = 0.5 * (gy0 * gy0 + gy1 * gy1) + gy * gy;
    float Jxy = 0.5 * (gx0 * gy0 + gx1 * gy1) + gx * gy;
    float trace = Jxx + Jyy + 1e-4;
    float deltaT = (Jxx - Jyy) * (Jxx - Jyy) + 4.0 * Jxy * Jxy;
    float C = deltaT / (trace * trace);
    float gateC = smoothstep(0.15, 0.45, C);

    float kEig = sqrt(deltaT);
    vec2 nVec = (Jxx >= Jyy) ? vec2(Jxx - Jyy + kEig, 2.0 * Jxy) : vec2(2.0 * Jxy, Jyy - Jxx + kEig);
    float nLen = length(nVec);
    nVec = (nLen > 1e-5) ? nVec / nLen : vec2(1.0, 0.0);
    vec2 tVec = vec2(-nVec.y, nVec.x);

    float nMinus = lumaY(texture2D(uFull, vTexCoord - nVec * uTexel).rgb);
    float nPlus  = lumaY(texture2D(uFull, vTexCoord + nVec * uTexel).rgb);
    float tMinus = lumaY(texture2D(uFull, vTexCoord - tVec * uTexel).rgb);
    float tPlus  = lumaY(texture2D(uFull, vTexCoord + tVec * uTexel).rgb);
    float anisoStrength = (uTargetMode == 0) ? 0.35 : 0.28;
    float dAniso = gateC * (anisoStrength * (2.0 * yC - nMinus - nPlus)
                          + 0.06 * (0.5 * (tMinus + tPlus) - yC));

    // 5. Prompt 1: Wiener 7-tap (STREAK_1080P only)
    float dWiener = (uTargetMode == 0) ? wienerVerticalDelta(yC) * 0.88 : 0.0;

    // 6. Prompt 3 (p3_a): Skin Ellipse Protection + Halo-Clamped Luma + 4:2:0 De-fringing
    vec3 rgbBlur = (cUL + cUR + cDL + cDR + 2.0 * (cU + cD + cL + cR) + 4.0 * cC) * 0.0625;
    float wSkin = skinWeight(rgbBlur);
    float skinCore = smoothstep(0.015, 0.060, abs(dDetail));
    float gSkin = mix(0.25, 1.0, skinCore);
    float sharpGain = mix(1.0, gSkin, wSkin);

    float dSharp = (dWiener + dAniso) * sharpGain;
    float yS = clamp(yC + dSharp + dPop + dJnd, yMin - 0.018, yMax + 0.018);
    yS = clamp(yS, 0.0, 1.0);

    // 4:2:0 luma-guided chroma de-fringing (+-2px)
    vec3 fU = texture2D(uFull, vTexCoord + uTexel * vec2( 0.0, -2.0)).rgb;
    vec3 fD = texture2D(uFull, vTexCoord + uTexel * vec2( 0.0,  2.0)).rgb;
    vec3 fL = texture2D(uFull, vTexCoord + uTexel * vec2(-2.0,  0.0)).rgb;
    vec3 fR = texture2D(uFull, vTexCoord + uTexel * vec2( 2.0,  0.0)).rgb;

    vec3 dC = cC - vec3(yC);
    vec3 acc = dC;
    float wsum = 1.0;
    chromaTap(cU,  yU,  yC, 0.75, acc, wsum);
    chromaTap(cD,  yD,  yC, 0.75, acc, wsum);
    chromaTap(cL,  yL,  yC, 0.75, acc, wsum);
    chromaTap(cR,  yR,  yC, 0.75, acc, wsum);
    chromaTap(cUL, yUL, yC, 0.50, acc, wsum);
    chromaTap(cUR, yUR, yC, 0.50, acc, wsum);
    chromaTap(cDL, yDL, yC, 0.50, acc, wsum);
    chromaTap(cDR, yDR, yC, 0.50, acc, wsum);
    chromaTap(fU,  lumaY(fU), yC, 0.50, acc, wsum);
    chromaTap(fD,  lumaY(fD), yC, 0.50, acc, wsum);
    chromaTap(fL,  lumaY(fL), yC, 0.50, acc, wsum);
    chromaTap(fR,  lumaY(fR), yC, 0.50, acc, wsum);
    vec3 dRef = acc / wsum;

    float edgeGate = smoothstep(0.03, 0.15, G);
    vec2 diffAB = vec2(dot(dRef - dC, OK_A), dot(dRef - dC, OK_B));
    float realGate = 1.0 - smoothstep(0.12, 0.35, length(diffAB));
    vec3 dChroma = mix(dC, dRef, 0.55 * edgeGate * realGate);

    // Gamut-preserving chroma reconstruction
    vec3 head = mix(vec3(yS), vec3(1.0 - yS), step(0.0, dChroma));
    vec3 kk = head / max(abs(dChroma), vec3(1e-5));
    float kGamut = min(1.0, min(kk.x, min(kk.y, kk.z)));
    vec3 col = clamp(vec3(yS) + kGamut * dChroma, 0.0, 1.0);

    // 7. Prompt 8: OKLab Vibrancy + Helmholtz-Kohlrausch 3D Color Richness
    float vib = (uTargetMode == 0) ? 0.36 : 0.32;
    float hk  = (uTargetMode == 0) ? 0.12 : 0.11;
    col = applyOklabVibrancyHK(col, vib, hk, wSkin);

    gl_FragColor = vec4(col, 1.0);
}
""".trimIndent()

// Pass 3: Prompt 5 (p5_a) 14-tap Temporal Shimmer Stabilizer (workTex + prevFilteredTex -> pingFbo).
private val TEMPORAL_STABILIZER_SHADER = """
precision highp float;

varying vec2 vTexCoord;
uniform sampler2D uCurrentTex;
uniform sampler2D uPrevFilteredTex;
uniform vec2 uTexel;
uniform float uHistoryValid;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);

float luma(vec3 c) { return dot(c, LUMA709); }

void main() {
    vec3 c = texture2D(uCurrentTex, vTexCoord).rgb;
    if (uHistoryValid < 0.5) {
        gl_FragColor = vec4(c, 1.0);
        return;
    }

    vec3 p = texture2D(uPrevFilteredTex, vTexCoord).rgb;
    vec2 tx = vec2(uTexel.x, 0.0);
    vec2 ty = vec2(0.0, uTexel.y);

    float yC  = luma(c);
    float yN  = luma(texture2D(uCurrentTex, vTexCoord - ty).rgb);
    float yS  = luma(texture2D(uCurrentTex, vTexCoord + ty).rgb);
    float yW  = luma(texture2D(uCurrentTex, vTexCoord - tx).rgb);
    float yE  = luma(texture2D(uCurrentTex, vTexCoord + tx).rgb);
    float yNW = luma(texture2D(uCurrentTex, vTexCoord - tx - ty).rgb);
    float yNE = luma(texture2D(uCurrentTex, vTexCoord + tx - ty).rgb);
    float ySW = luma(texture2D(uCurrentTex, vTexCoord - tx + ty).rgb);
    float ySE = luma(texture2D(uCurrentTex, vTexCoord + tx + ty).rgb);

    float nbMin = min(min(min(yNW, yN), min(yNE, yW)), min(min(yC, yE), min(ySW, min(yS, ySE))));
    float nbMax = max(max(max(yNW, yN), max(yNE, yW)), max(max(yC, yE), max(ySW, max(yS, ySE))));

    float pN = luma(texture2D(uPrevFilteredTex, vTexCoord - ty).rgb);
    float pS = luma(texture2D(uPrevFilteredTex, vTexCoord + ty).rgb);
    float pW = luma(texture2D(uPrevFilteredTex, vTexCoord - tx).rgb);
    float pE = luma(texture2D(uPrevFilteredTex, vTexCoord + tx).rgb);
    float yP = luma(p);

    vec3 dv = abs(c - p);
    float dC = max(dv.r, max(dv.g, dv.b));
    float dX = 0.25 * (abs(yN - pN) + abs(yS - pS) + abs(yW - pW) + abs(yE - pE));
    float motion = max(dC, 2.0 * dX);

    const float clampPad = 1.5 / 255.0;
    float excess = max((nbMin - clampPad) - yP, yP - (nbMax + clampPad));
    float gClamp = smoothstep(0.0, 1.0 / 255.0, excess);
    float gMotion = smoothstep(2.5 / 255.0, 4.0 / 255.0, motion);
    float gate = max(gMotion, gClamp);

    float busy = clamp((nbMax - nbMin) * (255.0 / 24.0), 0.0, 1.0);
    float sigma = (2.0 / 255.0) * (1.0 + 0.5 * busy);
    float r = dC / sigma;
    float wCur = max(0.15, 1.0 - exp(-r * r));
    wCur = mix(wCur, 1.0, gate);

    vec3 f = mix(p, c, wCur);
    const float maxErr = 2.5 / 255.0;
    f = clamp(f, c - maxErr, c + maxErr);
    gl_FragColor = vec4(f, 1.0);
}
""".trimIndent()

// Pass 4: Blit + Prompt 6 (1-sample TPDF IGN +-0.50 LSB monochrome dither into MediaCodec Surface).
private val BLIT_DITHER_FRAGMENT_SHADER = """
precision highp float;

varying vec2 vTexCoord;
uniform sampler2D sTex;
uniform float uFrame;

float ign(vec2 p) {
    float f = mod(uFrame, 64.0) * 5.588238;
    return fract(52.9829189 * fract(dot(p + vec2(f), vec2(0.06711056, 0.00583715))));
}

float triRemap(float u) {
    float s = 2.0 * u - 1.0;
    return sign(s) * (1.0 - sqrt(max(0.0, 1.0 - abs(s))));
}

void main() {
    vec3 col = texture2D(sTex, vTexCoord).rgb;
    float d = 0.50 * triRemap(ign(floor(gl_FragCoord.xy)));
    col = clamp(col + vec3(d / 255.0), 0.0, 1.0);
    gl_FragColor = vec4(col, 1.0);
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
        const val TAG = "SnapHD-v6"
        const val TIMEOUT_US = 10_000L
        const val MAX_IDLE_LOOPS = 1_000
        const val FRAME_WAIT_SECONDS = 5L
        const val EGL_RECORDABLE_ANDROID = 0x3142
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
    private var halfWidth = 540
    private var halfHeight = 960
    private var quarterWidth = 270
    private var quarterHeight = 480
    private var eighthWidth = 135
    private var eighthHeight = 240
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
    private var pyrInitProgram = 0
    private var pyrDownProgram = 0
    private var wienerHProgram = 0
    private var clarityProgram = 0
    private var temporalProgram = 0
    private var blitProgram = 0

    private var oesTextureId = 0
    private var sdrFbo = 0
    private var sdrTex = 0
    private var halfFbo = 0
    private var halfTex = 0
    private var quarterFbo = 0
    private var quarterTex = 0
    private var eighthFbo = 0
    private var eighthTex = 0
    private var wienerHFbo = 0
    private var wienerHTex = 0
    private var workFbo = 0
    private var workTex = 0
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

    private var piPositionLoc = 0
    private var piTexCoordLoc = 0
    private var piSrcLoc = 0
    private var piInvSrcSizeLoc = 0

    private var pdPositionLoc = 0
    private var pdTexCoordLoc = 0
    private var pdChildLoc = 0
    private var pdInvChildSizeLoc = 0

    private var whPositionLoc = 0
    private var whTexCoordLoc = 0
    private var whSrcLoc = 0
    private var whTexelLoc = 0

    private var cPositionLoc = 0
    private var cTexCoordLoc = 0
    private var cFullLoc = 0
    private var cWienerHLoc = 0
    private var cHalfLoc = 0
    private var cQuarterLoc = 0
    private var cEighthLoc = 0
    private var cTexelLoc = 0
    private var cColorModeLoc = 0
    private var cTargetModeLoc = 0

    private var tPositionLoc = 0
    private var tTexCoordLoc = 0
    private var tCurrentLoc = 0
    private var tPrevLoc = 0
    private var tTexelLoc = 0
    private var tHistoryValidLoc = 0

    private var bPositionLoc = 0
    private var bTexCoordLoc = 0
    private var bTexLoc = 0
    private var bFrameLoc = 0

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

        halfWidth = ((outWidth + 1) / 2).coerceAtLeast(1)
        halfHeight = ((outHeight + 1) / 2).coerceAtLeast(1)
        quarterWidth = ((halfWidth + 1) / 2).coerceAtLeast(1)
        quarterHeight = ((halfHeight + 1) / 2).coerceAtLeast(1)
        eighthWidth = ((quarterWidth + 1) / 2).coerceAtLeast(1)
        eighthHeight = ((quarterHeight + 1) / 2).coerceAtLeast(1)

        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.setIdentityM(texMatrix, 0)

        videoStartUs = extractor.sampleTime.coerceAtLeast(0L)
        durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L

        outFps = when {
            options.targetFps <= FPS_AUTO -> detectSourceFps(videoTrack)
            options.targetFps >= 60 -> 60
            else -> 30
        }

        // Prompt 10: Streak uses 22 Mbps H.264 High L4.2 to avoid double-HEVC SAO smoothing;
        // Story 4K uses 40 Mbps HEVC Main L5.1.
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
            // Prompt 11: Non-Realtime priority + exact operating rate + QTI defensive probe
            f.setInteger(MediaFormat.KEY_PRIORITY, 1)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, outFps)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                f.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
            if (info != null && isQualcommCodec(info.name)) {
                applyQtiQualityKeys(info, mime, f)
            }
        }
        return f
    }

    private fun applyQtiQualityKeys(info: MediaCodecInfo, mime: String, format: MediaFormat) {
        try {
            val caps = info.getCapabilitiesForType(mime) ?: return
            val def = caps.defaultFormat ?: return
            // Disable content-adaptive smearing and LTR frames to preserve fine micro-grain
            val camKey = "vendor.qti-ext-enc-content-adaptive-mode.value"
            if (def.containsKey(camKey)) {
                format.setInteger(camKey, 0)
            }
            val ltrKey = "vendor.qti-ext-enc-ltr-count.num-ltr-frames"
            if (def.containsKey(ltrKey)) {
                format.setInteger(ltrKey, 0)
            }
            val bKey = "vendor.qti-ext-enc-intra-period.n-bframes"
            if (def.containsKey(bKey)) {
                format.setInteger(bKey, 0)
            }
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                val qtiKeys = def.keys.filter { it.startsWith("vendor.qti-ext-enc-") }
                Log.d(TAG, "Supported QTI keys on ${info.name}: $qtiKeys")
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
        // Prompt 10: Streak uses AVC High L4.2 @ 22 Mbps first to eliminate Double-HEVC SAO;
        // Story 4K uses HEVC Main L5.1 @ 40 Mbps first.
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
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw RuntimeException("No suitable EGL config")
        }
        val config = configs[0]

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (ctx == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext failed")
        eglContext = ctx

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val surface = EGL14.eglCreateWindowSurface(display, config, encoderInputSurface, surfaceAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface failed")
        eglSurface = surface

        if (!EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
            throw RuntimeException("eglMakeCurrent failed")
        }
    }

    private fun createFboTarget(w: Int, h: Int, filter: Int): Pair<Int, Int> {
        val t = IntArray(1)
        val f = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, t[0], 0
        )
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("FBO incomplete for ${w}x${h}")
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

        pyrInitProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, PYRAMID_MV_INIT_SHADER)
        piPositionLoc = GLES20.glGetAttribLocation(pyrInitProgram, "aPosition")
        piTexCoordLoc = GLES20.glGetAttribLocation(pyrInitProgram, "aTextureCoord")
        piSrcLoc = GLES20.glGetUniformLocation(pyrInitProgram, "uSrc")
        piInvSrcSizeLoc = GLES20.glGetUniformLocation(pyrInitProgram, "uInvSrcSize")

        pyrDownProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, PYRAMID_MV_DOWN_SHADER)
        pdPositionLoc = GLES20.glGetAttribLocation(pyrDownProgram, "aPosition")
        pdTexCoordLoc = GLES20.glGetAttribLocation(pyrDownProgram, "aTextureCoord")
        pdChildLoc = GLES20.glGetUniformLocation(pyrDownProgram, "uChild")
        pdInvChildSizeLoc = GLES20.glGetUniformLocation(pyrDownProgram, "uInvChildSize")

        wienerHProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, WIENER_H_FRAGMENT_SHADER)
        whPositionLoc = GLES20.glGetAttribLocation(wienerHProgram, "aPosition")
        whTexCoordLoc = GLES20.glGetAttribLocation(wienerHProgram, "aTextureCoord")
        whSrcLoc = GLES20.glGetUniformLocation(wienerHProgram, "uSrc")
        whTexelLoc = GLES20.glGetUniformLocation(wienerHProgram, "uTexel")

        clarityProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, UNIFIED_CLARITY_SHADER)
        cPositionLoc = GLES20.glGetAttribLocation(clarityProgram, "aPosition")
        cTexCoordLoc = GLES20.glGetAttribLocation(clarityProgram, "aTextureCoord")
        cFullLoc = GLES20.glGetUniformLocation(clarityProgram, "uFull")
        cWienerHLoc = GLES20.glGetUniformLocation(clarityProgram, "uWienerH")
        cHalfLoc = GLES20.glGetUniformLocation(clarityProgram, "uHalf")
        cQuarterLoc = GLES20.glGetUniformLocation(clarityProgram, "uQuarter")
        cEighthLoc = GLES20.glGetUniformLocation(clarityProgram, "uEighth")
        cTexelLoc = GLES20.glGetUniformLocation(clarityProgram, "uTexel")
        cColorModeLoc = GLES20.glGetUniformLocation(clarityProgram, "uColorMode")
        cTargetModeLoc = GLES20.glGetUniformLocation(clarityProgram, "uTargetMode")

        temporalProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, TEMPORAL_STABILIZER_SHADER)
        tPositionLoc = GLES20.glGetAttribLocation(temporalProgram, "aPosition")
        tTexCoordLoc = GLES20.glGetAttribLocation(temporalProgram, "aTextureCoord")
        tCurrentLoc = GLES20.glGetUniformLocation(temporalProgram, "uCurrentTex")
        tPrevLoc = GLES20.glGetUniformLocation(temporalProgram, "uPrevFilteredTex")
        tTexelLoc = GLES20.glGetUniformLocation(temporalProgram, "uTexel")
        tHistoryValidLoc = GLES20.glGetUniformLocation(temporalProgram, "uHistoryValid")

        blitProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, BLIT_DITHER_FRAGMENT_SHADER)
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

        val sdrTarget = createFboTarget(outWidth, outHeight, GLES20.GL_LINEAR)
        sdrFbo = sdrTarget.first; sdrTex = sdrTarget.second

        val halfTarget = createFboTarget(halfWidth, halfHeight, GLES20.GL_LINEAR)
        halfFbo = halfTarget.first; halfTex = halfTarget.second

        val quarterTarget = createFboTarget(quarterWidth, quarterHeight, GLES20.GL_LINEAR)
        quarterFbo = quarterTarget.first; quarterTex = quarterTarget.second

        val eighthTarget = createFboTarget(eighthWidth, eighthHeight, GLES20.GL_LINEAR)
        eighthFbo = eighthTarget.first; eighthTex = eighthTarget.second

        val wienerTarget = createFboTarget(outWidth, outHeight, GLES20.GL_NEAREST)
        wienerHFbo = wienerTarget.first; wienerHTex = wienerTarget.second

        val workTarget = createFboTarget(outWidth, outHeight, GLES20.GL_NEAREST)
        workFbo = workTarget.first; workTex = workTarget.second

        for (i in 0 until 2) {
            val pTarget = createFboTarget(outWidth, outHeight, GLES20.GL_NEAREST)
            pingFbos[i] = pTarget.first
            pingTexs[i] = pTarget.second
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

    private fun drawColorPass() {
        val prevIdx = 1 - pingIdx
        val invW = 1f / outWidth.toFloat()
        val invH = 1f / outHeight.toFloat()

        // Pass 0: External OES -> upright SDR BT.709 FBO (sdrFbo)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, sdrFbo)
        GLES20.glViewport(0, 0, outWidth, outHeight)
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

        // Pass 1: Self-Guided (mean, var) Pyramid (only needed for SNAPHD_VIVID)
        if (options.colorPreset.glMode != 0) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, halfFbo)
            GLES20.glViewport(0, 0, halfWidth, halfHeight)
            GLES20.glUseProgram(pyrInitProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sdrTex)
            GLES20.glUniform1i(piSrcLoc, 0)
            GLES20.glUniform2f(piInvSrcSizeLoc, invW, invH)
            drawQuad(piPositionLoc, piTexCoordLoc)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, quarterFbo)
            GLES20.glViewport(0, 0, quarterWidth, quarterHeight)
            GLES20.glUseProgram(pyrDownProgram)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, halfTex)
            GLES20.glUniform1i(pdChildLoc, 0)
            GLES20.glUniform2f(pdInvChildSizeLoc, 1f / halfWidth.toFloat(), 1f / halfHeight.toFloat())
            drawQuad(pdPositionLoc, pdTexCoordLoc)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, eighthFbo)
            GLES20.glViewport(0, 0, eighthWidth, eighthHeight)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, quarterTex)
            GLES20.glUniform1i(pdChildLoc, 0)
            GLES20.glUniform2f(pdInvChildSizeLoc, 1f / quarterWidth.toFloat(), 1f / quarterHeight.toFloat())
            drawQuad(pdPositionLoc, pdTexCoordLoc)
        }

        // Pass 2A: Wiener 7-tap Horizontal (needed for STREAK_1080P)
        if (options.outputTarget == OutputTarget.STREAK_1080P) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, wienerHFbo)
            GLES20.glViewport(0, 0, outWidth, outHeight)
            GLES20.glUseProgram(wienerHProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sdrTex)
            GLES20.glUniform1i(whSrcLoc, 0)
            GLES20.glUniform2f(whTexelLoc, invW, invH)
            drawQuad(whPositionLoc, whTexCoordLoc)
        }

        // Pass 2B: Unified Clarity + 3D Pop + Skin/4:2:0 + OKLab/HK -> workFbo
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, workFbo)
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(clarityProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sdrTex)
        GLES20.glUniform1i(cFullLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wienerHTex)
        GLES20.glUniform1i(cWienerHLoc, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, halfTex)
        GLES20.glUniform1i(cHalfLoc, 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, quarterTex)
        GLES20.glUniform1i(cQuarterLoc, 3)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE4)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, eighthTex)
        GLES20.glUniform1i(cEighthLoc, 4)

        GLES20.glUniform2f(cTexelLoc, invW, invH)
        GLES20.glUniform1i(cColorModeLoc, options.colorPreset.glMode)
        GLES20.glUniform1i(cTargetModeLoc, options.outputTarget.glTarget)
        drawQuad(cPositionLoc, cTexCoordLoc)

        for (u in 4 downTo 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + u)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }

        // Pass 3: 14-tap Temporal Shimmer Stabilizer -> pingFbos[pingIdx] (dither-free history)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, pingFbos[pingIdx])
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(temporalProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, workTex)
        GLES20.glUniform1i(tCurrentLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pingTexs[prevIdx])
        GLES20.glUniform1i(tPrevLoc, 1)
        GLES20.glUniform2f(tTexelLoc, invW, invH)
        GLES20.glUniform1f(tHistoryValidLoc, if (hasPrevFrame) 1f else 0f)
        drawQuad(tPositionLoc, tTexCoordLoc)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        // Pass 4: Blit + 1-sample TPDF IGN +-0.50 LSB Dither -> encoder Surface (FBO 0)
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
            if (preSdrProgram != 0) GLES20.glDeleteProgram(preSdrProgram)
            if (pyrInitProgram != 0) GLES20.glDeleteProgram(pyrInitProgram)
            if (pyrDownProgram != 0) GLES20.glDeleteProgram(pyrDownProgram)
            if (wienerHProgram != 0) GLES20.glDeleteProgram(wienerHProgram)
            if (clarityProgram != 0) GLES20.glDeleteProgram(clarityProgram)
            if (temporalProgram != 0) GLES20.glDeleteProgram(temporalProgram)
            if (blitProgram != 0) GLES20.glDeleteProgram(blitProgram)
            if (oesTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            if (sdrFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(sdrFbo), 0)
            if (sdrTex != 0) GLES20.glDeleteTextures(1, intArrayOf(sdrTex), 0)
            if (halfFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(halfFbo), 0)
            if (halfTex != 0) GLES20.glDeleteTextures(1, intArrayOf(halfTex), 0)
            if (quarterFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(quarterFbo), 0)
            if (quarterTex != 0) GLES20.glDeleteTextures(1, intArrayOf(quarterTex), 0)
            if (eighthFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(eighthFbo), 0)
            if (eighthTex != 0) GLES20.glDeleteTextures(1, intArrayOf(eighthTex), 0)
            if (wienerHFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(wienerHFbo), 0)
            if (wienerHTex != 0) GLES20.glDeleteTextures(1, intArrayOf(wienerHTex), 0)
            if (workFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(workFbo), 0)
            if (workTex != 0) GLES20.glDeleteTextures(1, intArrayOf(workTex), 0)
            GLES20.glDeleteFramebuffers(2, pingFbos, 0)
            GLES20.glDeleteTextures(2, pingTexs, 0)
        } catch (_: Exception) {}
        preSdrProgram = 0
        pyrInitProgram = 0
        pyrDownProgram = 0
        wienerHProgram = 0
        clarityProgram = 0
        temporalProgram = 0
        blitProgram = 0
        oesTextureId = 0
        sdrFbo = 0; sdrTex = 0
        halfFbo = 0; halfTex = 0
        quarterFbo = 0; quarterTex = 0
        eighthFbo = 0; eighthTex = 0
        wienerHFbo = 0; wienerHTex = 0
        workFbo = 0; workTex = 0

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
```
