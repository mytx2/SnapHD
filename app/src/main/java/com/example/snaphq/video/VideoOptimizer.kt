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

const val FPS_AUTO = 0

data class OptimizeOptions(
    val targetFps: Int = 60,
    val colorPreset: ColorPreset = ColorPreset.SNAPHD_VIVID,
    val shareMode: ShareMode = ShareMode.SAVE_ONLY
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

// NOTE: keep this shader ASCII-only (including comments) to avoid driver compile issues.
private val COLOR_FRAGMENT_SHADER = """
#extension GL_OES_EGL_image_external : require
precision highp float;

varying vec2 vTextureCoord;
uniform samplerExternalOES sTexture;
uniform sampler2D sPrevTex;
uniform int uHasPrev;
uniform vec2 uInvOutSize;
uniform int uColorMode;   // 0 = NATURAL, 1 = SNAPHD_VIVID
uniform int uHdrType;     // 0 = SDR, 1 = HDR10 PQ, 2 = HLG
uniform vec2 uTexelSize;
uniform vec2 uOutTexelSize;
uniform float uDownRatio;
uniform vec2 uUvMin;
uniform vec2 uUvMax;

const float OVERSHOOT  = 0.010;
const float T_MAX      = 0.08;
const float K_FINE     = 0.65;
const float K_RCAS     = 0.75;
const float K_CLARITY  = 0.55;
const float GLEAM_POS  = 0.42;
const float GLEAM_LIFT = 0.010;
const float BILAT_K    = 250.0;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

// BT.2020 -> BT.709 primaries (column-major)
const mat3 BT2020_TO_709 = mat3(
   1.6605, -0.1246, -0.0182,
  -0.5876,  1.1329, -0.1006,
  -0.0728, -0.0083,  1.1187);

float luma(vec3 c) { return dot(c, LUMA); }

// Stage 0: transfer functions and HDR -> SDR
vec3 linearToDisplay(vec3 c) {
  c = clamp(c, 0.0, 1.0);
  vec3 lo = c * 12.92;
  vec3 hi = 1.055 * pow(max(c, vec3(0.0031308)), vec3(1.0 / 2.4)) - 0.055;
  return mix(hi, lo, step(c, vec3(0.0031308)));
}

vec3 pqToLinear(vec3 e) {
  const float m1 = 0.1593017578125;
  const float m2 = 78.84375;
  const float c1 = 0.8359375;
  const float c2 = 18.8515625;
  const float c3 = 18.6875;
  vec3 p = pow(max(e, vec3(0.0)), vec3(1.0 / m2));
  vec3 num = max(p - vec3(c1), vec3(0.0));
  vec3 den = max(vec3(c2) - c3 * p, vec3(1e-5));
  return pow(num / den, vec3(1.0 / m1));
}

vec3 hlgToScene(vec3 e) {
  const float a = 0.17883277;
  const float b = 0.28466892;
  const float c = 0.55991073;
  e = max(e, vec3(0.0));
  vec3 lo = e * e / 3.0;
  vec3 hi = (exp((e - vec3(c)) / a) + vec3(b)) / 12.0;
  return mix(hi, lo, step(e, vec3(0.5)));
}

vec3 hdrToSdr(vec3 v) {
  if (uHdrType <= 0) return v;
  vec3 lin;
  if (uHdrType == 1) {
    lin = pqToLinear(v) * (10000.0 / 203.0);
  } else {
    vec3 s = hlgToScene(v);
    float ys = dot(s, vec3(0.2627, 0.6780, 0.0593));
    lin = s * pow(max(ys, 1e-4), 0.2) * (1000.0 / 203.0);
  }
  lin = max(BT2020_TO_709 * lin, vec3(0.0));
  float m = max(max(lin.r, lin.g), lin.b);
  const float knee = 0.90;
  if (m > knee) {
    float s = (m - knee) / (1.0 - knee);
    float mapped = knee + (1.0 - knee) * s / (1.0 + s);
    lin *= mapped / m;
  }
  return linearToDisplay(lin);
}

// Stage 1: clean 2x2 downsample for 4K -> 1080p
vec3 sampleExt(vec2 uv) {
  return texture2D(sTexture, clamp(uv, uUvMin, uUvMax)).rgb;
}

vec3 fetchCenter(vec2 uv) {
  uv = clamp(uv, uUvMin, uUvMax);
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
  return hdrToSdr(c);
}

vec3 tapFast(vec2 k) {
  return hdrToSdr(sampleExt(vTextureCoord + k * uOutTexelSize));
}

float bw(vec3 a, vec3 b, float ws) {
  vec3 d = a - b;
  return ws * exp(-dot(d, d) * BILAT_K);
}

float min4(float a, float b, float c, float d) {
  return min(min(a, b), min(c, d));
}

float max4(float a, float b, float c, float d) {
  return max(max(a, b), max(c, d));
}

float casLuma(float c, float n, float s, float e, float w,
              float mn, float mx, float sharp) {
  float amp = sqrt(clamp(min(mn, 1.0 - mx) / max(mx, 0.001), 0.0, 1.0));
  float wgt = amp * (-1.0 / mix(8.0, 5.0, sharp));
  return (c + wgt * (n + s + e + w)) / (1.0 + 4.0 * wgt);
}

float rcasLuma(float e, float b, float d, float f, float h, float sharp) {
  float mn4 = min4(b, d, f, h);
  float mx4 = max4(b, d, f, h);
  float hitMin = mn4 / max(4.0 * mx4, 0.001);
  float hitMax = (1.0 - mx4) / min(4.0 * mn4 - 4.0, -0.001);
  float lobe = max(-hitMin, hitMax);
  lobe = max(-0.20, min(lobe, 0.0)) * sharp;
  return (lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0);
}

// Universal scene-safe grade: clean whites, natural skin, low-light noise guard, deep blacks.
vec3 vividGrade(vec3 c) {
  c = clamp(c, 0.0, 1.0);

  // S-curve anchored at 0 and 1: deeper shadows, zero lift.
  vec3 s = c * c * (3.0 - 2.0 * c);
  c = mix(c, s, 0.15);

  float y = luma(c);
  float mx = max(c.r, max(c.g, c.b));
  float mn = min(c.r, min(c.g, c.b));
  float chroma = mx - mn;

  // Near-neutral bright surfaces: pull off-white casts toward pure neutral.
  float hiMask = smoothstep(0.60, 0.88, y);
  float nearNeutral = 1.0 - smoothstep(0.035, 0.13, chroma);
  c = mix(c, vec3(y), hiMask * nearNeutral * 0.65);

  // Re-measure after neutralization.
  y = luma(c);
  mx = max(c.r, max(c.g, c.b));
  mn = min(c.r, min(c.g, c.b));
  chroma = mx - mn;

  // Skin-tone protection in BT.709 CbCr space (works across lighting & skin tones).
  vec2 cbcr = vec2((c.b - y) / 1.8556, (c.r - y) / 1.5748);
  float sd = length((cbcr - vec2(-0.080, 0.105)) / vec2(0.070, 0.080));
  float skin = 1.0 - smoothstep(0.75, 1.35, sd);

  // Warm non-skin textures (wood, food, coffee, autumn tones).
  float warm = step(c.g, c.r) * step(c.b, c.g);
  float warmMask = warm * smoothstep(0.10, 0.28, chroma)
                 * (1.0 - smoothstep(0.55, 0.85, y)) * (1.0 - 0.85 * skin);

  // Low-light & highlight guard on vibrance.
  float lumAd = smoothstep(0.04, 0.25, y) * (1.0 - 0.60 * smoothstep(0.85, 1.0, y));
  float vib = 0.22 * (1.0 - smoothstep(0.18, 0.65, chroma)) * lumAd * (1.0 - 0.78 * skin);
  float sat = 1.0 + vib + 0.08 * warmMask;

  // Clip guard: prevent neon channel clipping.
  vec3 dv = c - vec3(y);
  vec3 lim = vec3(1.0e4);
  if (dv.r > 1e-5) lim.r = (1.0 - y) / dv.r; else if (dv.r < -1e-5) lim.r = -y / dv.r;
  if (dv.g > 1e-5) lim.g = (1.0 - y) / dv.g; else if (dv.g < -1e-5) lim.g = -y / dv.g;
  if (dv.b > 1e-5) lim.b = (1.0 - y) / dv.b; else if (dv.b < -1e-5) lim.b = -y / dv.b;
  sat = max(1.0, min(sat, min(lim.r, min(lim.g, lim.b))));

  c = vec3(y) + dv * sat;
  return clamp(c, 0.0, 1.0);
}

void main() {
  vec2 uv = clamp(vTextureCoord, uUvMin, uUvMax);
  vec3 c0 = fetchCenter(uv);

  // 3x3 ring at 1.0 output texel.
  vec3 cN  = fetchCenter(uv + vec2( 0.0, -1.0) * uOutTexelSize);
  vec3 cS  = fetchCenter(uv + vec2( 0.0,  1.0) * uOutTexelSize);
  vec3 cE  = fetchCenter(uv + vec2( 1.0,  0.0) * uOutTexelSize);
  vec3 cW  = fetchCenter(uv + vec2(-1.0,  0.0) * uOutTexelSize);
  vec3 cNW = fetchCenter(uv + vec2(-1.0, -1.0) * uOutTexelSize);
  vec3 cNE = fetchCenter(uv + vec2( 1.0, -1.0) * uOutTexelSize);
  vec3 cSW = fetchCenter(uv + vec2(-1.0,  1.0) * uOutTexelSize);
  vec3 cSE = fetchCenter(uv + vec2( 1.0,  1.0) * uOutTexelSize);

  float y0  = luma(c0);
  float yN  = luma(cN);
  float yS  = luma(cS);
  float yE  = luma(cE);
  float yW  = luma(cW);
  float yNW = luma(cNW);
  float yNE = luma(cNE);
  float ySW = luma(cSW);
  float ySE = luma(cSE);

  float lmn = min(y0, min(min4(yN, yS, yE, yW), min4(yNW, yNE, ySW, ySE)));
  float lmx = max(y0, max(max4(yN, yS, yE, yW), max4(yNW, yNE, ySW, ySE)));
  float range = lmx - lmn;

  // Separate flat-area denoise mask from detail sharpening gate.
  float flatDenoise = 1.0 - smoothstep(0.015, 0.045, range);
  float sharpGate   = smoothstep(0.012, 0.045, range);

  // NATURAL mode: light CAS only
  if (uColorMode == 0) {
    float cas = casLuma(y0, yN, yS, yE, yW, lmn, lmx, 0.35);
    float d = clamp(cas - y0, -0.06, 0.06);
    float yT = clamp(y0 + d * sharpGate, lmn - 0.005, lmx + 0.005);
    gl_FragColor = vec4(clamp(c0 + vec3(yT - y0), 0.0, 1.0), 1.0);
    return;
  }

  // SNAPHD_VIVID mode:
  // 1) Bilateral spatial denoise in genuinely flat regions only (sky, walls, dark shadows).
  float wC = 1.5;
  float wA = bw(c0, cN, 1.0) + bw(c0, cS, 1.0) + bw(c0, cE, 1.0) + bw(c0, cW, 1.0);
  float wB = bw(c0, cNW, 0.7) + bw(c0, cNE, 0.7) + bw(c0, cSW, 0.7) + bw(c0, cSE, 0.7);
  vec3 acc = c0 * wC
    + cN  * bw(c0, cN, 1.0)  + cS  * bw(c0, cS, 1.0)
    + cE  * bw(c0, cE, 1.0)  + cW  * bw(c0, cW, 1.0)
    + cNW * bw(c0, cNW, 0.7) + cNE * bw(c0, cNE, 0.7)
    + cSW * bw(c0, cSW, 0.7) + cSE * bw(c0, cSE, 0.7);
  vec3 bilat = acc / (wC + wA + wB);
  vec3 base = mix(c0, bilat, flatDenoise * 0.70);
  float yB = luma(base);

  // 2) Fine band: AMD CAS at 1.0 texel.
  float casY = casLuma(yB, yN, yS, yE, yW, min(lmn, yB), max(lmx, yB), 0.78);
  float dFine = casY - yB;

  // 3) 720p-surviving band: FSR RCAS at 1.85 texel.
  float yRN = luma(tapFast(vec2( 0.0, -1.85)));
  float yRS = luma(tapFast(vec2( 0.0,  1.85)));
  float yRE = luma(tapFast(vec2( 1.85,  0.0)));
  float yRW = luma(tapFast(vec2(-1.85,  0.0)));
  float rcasY = rcasLuma(yB, yRN, yRW, yRE, yRS, 0.68);
  float dRcas = rcasY - yB;

  // 4) Medium structural band: DoG 3D clarity at 3.5 texel + upper-midtone gleam.
  float r = 3.5;
  float rd = 3.5 * 0.70710678;
  float yM0 = luma(tapFast(vec2( 0.0, -r)));
  float yM1 = luma(tapFast(vec2( 0.0,  r)));
  float yM2 = luma(tapFast(vec2( r,  0.0)));
  float yM3 = luma(tapFast(vec2(-r,  0.0)));
  float yM4 = luma(tapFast(vec2(-rd, -rd)));
  float yM5 = luma(tapFast(vec2( rd, -rd)));
  float yM6 = luma(tapFast(vec2(-rd,  rd)));
  float yM7 = luma(tapFast(vec2( rd,  rd)));
  float blur = (yB * 2.0 + yM0 + yM1 + yM2 + yM3 + yM4 + yM5 + yM6 + yM7) / 10.0;
  float dog = yB - blur;

  float midMask   = smoothstep(0.08, 0.30, yB) * (1.0 - smoothstep(0.82, 0.97, yB));
  float gleamMask = smoothstep(0.50, 0.64, yB) * (1.0 - smoothstep(0.84, 0.94, yB));
  float dGleam    = max(dog, 0.0) * GLEAM_POS * gleamMask;

  float dTot = (dFine * K_FINE + dRcas * K_RCAS + dog * K_CLARITY * midMask + dGleam) * sharpGate;
  dTot = clamp(dTot, -0.20, 0.20);

  // Halo guard: clamp to local neighborhood extrema.
  float gmn = min(lmn, min(min4(yRN, yRS, yRE, yRW), min(min4(yM0, yM1, yM2, yM3), min4(yM4, yM5, yM6, yM7))));
  float gmx = max(lmx, max(max4(yRN, yRS, yRE, yRW), max(max4(yM0, yM1, yM2, yM3), max4(yM4, yM5, yM6, yM7))));
  float yOut = clamp(yB + dTot, gmn - OVERSHOOT, gmx + OVERSHOOT);
  float dGleamLift = GLEAM_LIFT * gleamMask * sharpGate;

  vec3 col = clamp(base + vec3((yOut - yB) + dGleamLift), 0.0, 1.0);

  // 5) Color: clean neutral whites, natural skin, rich universal vibrance, deep blacks.
  col = vividGrade(col);

  // 6) Ultra-low temporal blend: flat and static pixels only (zero ghosting).
  if (uHasPrev > 0) {
    vec3 prev = texture2D(sPrevTex, gl_FragCoord.xy * uInvOutSize).rgb;
    vec3 ad = abs(prev - col);
    float dMax = max(ad.r, max(ad.g, ad.b));
    float motion = smoothstep(0.012, 0.05, dMax);
    float t = T_MAX * flatDenoise * (1.0 - motion);
    col = mix(col, prev, t);
  }

  // 7) Tiny static dither against 8-bit HEVC banding.
  float h = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
  col += (h - 0.5) * (0.8 / 255.0);

  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""".trimIndent()

private val BLIT_VERTEX_SHADER = """
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
varying vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = aTextureCoord.xy;
}
""".trimIndent()

private val BLIT_FRAGMENT_SHADER = """
precision mediump float;
varying vec2 vTexCoord;
uniform sampler2D sTex;
void main() {
    gl_FragColor = texture2D(sTex, vTexCoord);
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
        } catch (ignored: Exception) {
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
            try { decoder?.stop() } catch (ignored: Exception) {}
            try { decoder?.release() } catch (ignored: Exception) {}
            try { encoder?.stop() } catch (ignored: Exception) {}
            try { encoder?.release() } catch (ignored: Exception) {}
            try { extractor.release() } catch (ignored: Exception) {}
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
    private var outFps = 60
    private var bitRate = 16_000_000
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
    private var colorProgram = 0
    private var blitProgram = 0
    private var oesTextureId = 0
    private val pingFbos = IntArray(2)
    private val pingTexs = IntArray(2)
    private var pingIdx = 0
    private var hasPrevFrame = false

    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uMvpLoc = 0
    private var uTexLoc = 0
    private var uSamplerLoc = 0
    private var uPrevTexLoc = 0
    private var uHasPrevLoc = 0
    private var uInvOutSizeLoc = 0
    private var uColorModeLoc = 0
    private var uHdrTypeLoc = 0
    private var uTexelSizeLoc = 0
    private var uOutTexelSizeLoc = 0
    private var uDownRatioLoc = 0
    private var uUvMinLoc = 0
    private var uUvMaxLoc = 0

    private var bPositionLoc = 0
    private var bTexCoordLoc = 0
    private var bTexLoc = 0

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
        } catch (e: Exception) {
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

        if (displayWidth > displayHeight) {
            val scale = minOf(1f, 1920f / displayWidth.toFloat(), 1080f / displayHeight.toFloat())
            outWidth = roundTo8((displayWidth * scale).roundToInt())
            outHeight = roundTo8((displayHeight * scale).roundToInt())
        } else if (displayHeight > displayWidth) {
            val scale = minOf(1f, 1080f / displayWidth.toFloat(), 1920f / displayHeight.toFloat())
            outWidth = roundTo8((displayWidth * scale).roundToInt())
            outHeight = roundTo8((displayHeight * scale).roundToInt())
        } else {
            val side = roundTo8(minOf(displayWidth, 1080))
            outWidth = side
            outHeight = side
        }

        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.setIdentityM(texMatrix, 0)

        videoStartUs = extractor.sampleTime.coerceAtLeast(0L)
        durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L

        outFps = when {
            options.targetFps <= FPS_AUTO -> detectSourceFps(videoTrack)
            options.targetFps >= 60 -> 60
            else -> 30
        }
        bitRate = if (outFps == 60) 16_000_000 else 11_000_000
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
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "SnapHD_$now.mp4")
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
        } catch (ignored: Exception) {
        }
        outputUri = null
    }

    private fun buildEncoderFormat(mime: String, advanced: Boolean): MediaFormat {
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
            if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                val level = if (outFps >= 60) {
                    MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
                } else {
                    MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
                }
                f.setInteger(MediaFormat.KEY_LEVEL, level)
            } else {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                val level = if (outFps >= 60) {
                    MediaCodecInfo.CodecProfileLevel.AVCLevel42
                } else {
                    MediaCodecInfo.CodecProfileLevel.AVCLevel41
                }
                f.setInteger(MediaFormat.KEY_LEVEL, level)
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
        val mimesToTry = listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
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
                        codec.configure(buildEncoderFormat(mime, true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    } catch (e: Exception) {
                        codec.reset()
                        codec.configure(buildEncoderFormat(mime, false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    }
                    val surface = codec.createInputSurface()
                    codec.start()
                    encoder = codec
                    encoderInputSurface = surface
                    return
                } catch (e: Exception) {
                    try { codec?.release() } catch (_: Exception) {}
                }
            }
        }

        val fallbackMime = MediaFormat.MIMETYPE_VIDEO_AVC
        var fallback = MediaCodec.createEncoderByType(fallbackMime)
        try {
            fallback.configure(buildEncoderFormat(fallbackMime, true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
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

    private fun setupGl() {
        colorProgram = GlUtil.createProgram(COLOR_VERTEX_SHADER, COLOR_FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(colorProgram, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(colorProgram, "aTextureCoord")
        uMvpLoc = GLES20.glGetUniformLocation(colorProgram, "uMvpMatrix")
        uTexLoc = GLES20.glGetUniformLocation(colorProgram, "uTexMatrix")
        uSamplerLoc = GLES20.glGetUniformLocation(colorProgram, "sTexture")
        uPrevTexLoc = GLES20.glGetUniformLocation(colorProgram, "sPrevTex")
        uHasPrevLoc = GLES20.glGetUniformLocation(colorProgram, "uHasPrev")
        uInvOutSizeLoc = GLES20.glGetUniformLocation(colorProgram, "uInvOutSize")
        uColorModeLoc = GLES20.glGetUniformLocation(colorProgram, "uColorMode")
        uHdrTypeLoc = GLES20.glGetUniformLocation(colorProgram, "uHdrType")
        uTexelSizeLoc = GLES20.glGetUniformLocation(colorProgram, "uTexelSize")
        uOutTexelSizeLoc = GLES20.glGetUniformLocation(colorProgram, "uOutTexelSize")
        uDownRatioLoc = GLES20.glGetUniformLocation(colorProgram, "uDownRatio")
        uUvMinLoc = GLES20.glGetUniformLocation(colorProgram, "uUvMin")
        uUvMaxLoc = GLES20.glGetUniformLocation(colorProgram, "uUvMax")

        blitProgram = GlUtil.createProgram(BLIT_VERTEX_SHADER, BLIT_FRAGMENT_SHADER)
        bPositionLoc = GLES20.glGetAttribLocation(blitProgram, "aPosition")
        bTexCoordLoc = GLES20.glGetAttribLocation(blitProgram, "aTextureCoord")
        bTexLoc = GLES20.glGetUniformLocation(blitProgram, "sTex")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glGenFramebuffers(2, pingFbos, 0)
        GLES20.glGenTextures(2, pingTexs, 0)
        for (i in 0 until 2) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pingTexs[i])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, outWidth, outHeight, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, pingFbos[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, pingTexs[i], 0
            )
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                throw RuntimeException("Temporal FBO incomplete")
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

    private fun drawColorPass() {
        val prevIdx = 1 - pingIdx
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, pingFbos[pingIdx])
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(colorProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(uSamplerLoc, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pingTexs[prevIdx])
        GLES20.glUniform1i(uPrevTexLoc, 1)
        GLES20.glUniform1i(uHasPrevLoc, if (hasPrevFrame) 1 else 0)
        GLES20.glUniform2f(uInvOutSizeLoc, 1f / outWidth.toFloat(), 1f / outHeight.toFloat())

        GLES20.glUniform1i(uColorModeLoc, options.colorPreset.glMode)
        GLES20.glUniform1i(uHdrTypeLoc, hdrType)

        val texelX = 1f / codedWidth.coerceAtLeast(1).toFloat()
        val texelY = 1f / codedHeight.coerceAtLeast(1).toFloat()
        val outStep = (maxOf(codedWidth, codedHeight).toFloat() /
            maxOf(outWidth, outHeight).coerceAtLeast(1).toFloat()).coerceAtLeast(1f)
        GLES20.glUniform2f(uTexelSizeLoc, texelX, texelY)
        GLES20.glUniform2f(uOutTexelSizeLoc, texelX * outStep, texelY * outStep)
        GLES20.glUniform1f(uDownRatioLoc, outStep)
        GLES20.glUniform2f(uUvMinLoc, uvMinX, uvMinY)
        GLES20.glUniform2f(uUvMaxLoc, uvMaxX, uvMaxY)

        GLES20.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexLoc, 1, false, texMatrix, 0)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 8, quadVertices)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 8, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(blitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pingTexs[pingIdx])
        GLES20.glUniform1i(bTexLoc, 0)
        GLES20.glEnableVertexAttribArray(bPositionLoc)
        GLES20.glVertexAttribPointer(bPositionLoc, 2, GLES20.GL_FLOAT, false, 8, quadVertices)
        GLES20.glEnableVertexAttribArray(bTexCoordLoc)
        GLES20.glVertexAttribPointer(bTexCoordLoc, 2, GLES20.GL_FLOAT, false, 8, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(bPositionLoc)
        GLES20.glDisableVertexAttribArray(bTexCoordLoc)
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
                } catch (ignored: Exception) {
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
            } catch (e: IllegalArgumentException) {
                continue
            }
            inputFormat.setString(MediaFormat.KEY_MIME, normalizedMime)
            val supported = try {
                capabilities.isFormatSupported(inputFormat)
            } catch (e: Exception) {
                false
            }
            if (!supported) continue
            try {
                return MediaCodec.createByCodecName(info.name)
            } catch (e: Exception) {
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
            } catch (e: Exception) {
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
        try { frameThread?.quitSafely() } catch (ignored: Exception) {}
        try { frameThread?.join(500) } catch (ignored: Exception) {}
        frameThread = null

        try { decoder?.stop() } catch (ignored: Exception) {}
        try { decoder?.release() } catch (ignored: Exception) {}
        decoder = null
        try { encoder?.stop() } catch (ignored: Exception) {}
        try { encoder?.release() } catch (ignored: Exception) {}
        encoder = null

        try {
            if (colorProgram != 0) GLES20.glDeleteProgram(colorProgram)
            if (blitProgram != 0) GLES20.glDeleteProgram(blitProgram)
            if (oesTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            GLES20.glDeleteFramebuffers(2, pingFbos, 0)
            GLES20.glDeleteTextures(2, pingTexs, 0)
        } catch (ignored: Exception) {}
        colorProgram = 0
        blitProgram = 0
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
        } catch (ignored: Exception) {}
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE

        try { decoderSurface?.release() } catch (ignored: Exception) {}
        decoderSurface = null
        try { surfaceTexture?.release() } catch (ignored: Exception) {}
        surfaceTexture = null
        try { encoderInputSurface?.release() } catch (ignored: Exception) {}
        encoderInputSurface = null

        try { if (muxerStarted) muxer?.stop() } catch (ignored: Exception) {}
        muxerStarted = false
        try { muxer?.release() } catch (ignored: Exception) {}
        muxer = null
        try { outputPfd?.close() } catch (ignored: Exception) {}
        outputPfd = null
        try { videoExtractor?.release() } catch (ignored: Exception) {}
        videoExtractor = null
        audioSource?.release()
        audioSource = null
    }
}
