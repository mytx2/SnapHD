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

data class OptimizeOptions(
    val targetFps: Int = 30,
    val colorPreset: ColorPreset = ColorPreset.SNAPHD_VIVID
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
                mainHandler.post { callback.onSuccess(savedUri) }
            } catch (t: Throwable) {
                val error: Exception = if (t is Exception) t else RuntimeException(t)
                mainHandler.post { callback.onError(error) }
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
        optimize(sourceUri, options, object : Callback {
            override fun onProgress(percent: Int) {
                onProgress.invoke(percent)
            }

            override fun onSuccess(savedUri: Uri) {
                onSuccess.invoke(savedUri)
                try {
                    shareToSnapchat(savedUri)
                } catch (e: Exception) {
                    onError.invoke(e)
                }
            }

            override fun onError(exception: Exception) {
                onError.invoke(exception)
            }
        })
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

    private companion object {
        const val SNAPCHAT_PACKAGE = "com.snapchat.android"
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

private val COLOR_FRAGMENT_SHADER = """
#extension GL_OES_EGL_image_external : require
precision highp float;

varying vec2 vTextureCoord;
uniform samplerExternalOES sTexture;
uniform int uColorMode;   // 0 = NATURAL, 1 = SNAPHD_VIVID
uniform int uHdrType;     // 0 = SDR, 1 = HDR10 (PQ), 2 = HLG
uniform vec2 uTexelSize;  // (1/codedW, 1/codedH)

const vec3 LUMA709  = vec3(0.2126, 0.7152, 0.0722);
const vec3 LUMA2020 = vec3(0.2627, 0.6780, 0.0593);
const mat3 BT2020_TO_BT709 = mat3(
    1.660491, -0.124550, -0.018151,
   -0.587641,  1.132900, -0.100579,
   -0.072850, -0.008349,  1.118730
);

const float SNAP_LONG_SIDE = 1920.0;

// HDR -> SDR tone mapping
const float HDR_REF_WHITE  = 203.0;
const float TM_KNEE        = 0.80;
const float HLG_PEAK_NITS  = 1000.0;
const float HLG_OOTF_GAMMA = 1.2;

// Detail radii in Snapchat 1080p pixel units
const float R_FINE = 1.0;
const float R_MED  = 3.5;

// Tuned two-band detail weights for 4:2:0 survival
const float V_FINE = 0.28;
const float V_MED  = 0.56;
const float N_FINE = 0.28;
const float N_MED  = 0.22;

const float BOOST_LIMIT = 0.14;
const float CORING_LO   = 0.004;
const float CORING_HI   = 0.018;
const float CORING2_LO  = 0.002;
const float CORING2_HI  = 0.010;

// Edge overshoot / ringing limiter
const float OVERSHOOT_ABS = 0.012;
const float OVERSHOOT_REL = 0.10;
const float OVERSHOOT_MAX = 0.040;

// SNAPHD_VIVID tone curve: deep shadow protection + crisp mid punch
const float V_TOE_LIFT  = 0.015;
const float V_PUNCH     = 0.028;
const float V_SAT_BASE  = 0.10;
const float V_SAT_VIB   = 0.36;

float lumaOf(vec3 c) {
    return dot(c, LUMA709);
}

float skinMask(vec3 c) {
    float y = lumaOf(c);
    float cb = (c.b - y) / 1.8556;
    float cr = (c.r - y) / 1.5748;
    float mCb = smoothstep(-0.22, -0.14, cb) * (1.0 - smoothstep(-0.02, 0.03, cb));
    float mCr = smoothstep(0.02, 0.06, cr) * (1.0 - smoothstep(0.16, 0.22, cr));
    float mY = smoothstep(0.10, 0.25, y) * (1.0 - smoothstep(0.90, 1.0, y));
    return mCb * mCr * mY;
}

float pqEotf(float v) {
    const float m1 = 0.1593017578125;
    const float m2 = 78.84375;
    const float c1 = 0.8359375;
    const float c2 = 18.8515625;
    const float c3 = 18.6875;
    float p = pow(clamp(v, 1e-4, 1.0), 1.0 / m2);
    float n = max(p - c1, 0.0);
    float d = max(c2 - c3 * p, 1e-6);
    return 10000.0 * pow(max(n / d, 1e-4), 1.0 / m1);
}

float hlgEotf(float v) {
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float c = 0.55991073;
    float x = clamp(v, 0.0, 1.0);
    return x <= 0.5 ? (x * x) / 3.0 : (exp((x - c) / a) + b) / 12.0;
}

vec3 rec709Oetf(vec3 x) {
    x = max(x, vec3(0.0));
    vec3 low = 4.5 * x;
    vec3 high = 1.099 * pow(max(x, vec3(1e-4)), vec3(0.45)) - 0.099;
    return mix(low, high, step(vec3(0.018), x));
}

vec3 toneMap(vec3 linearNits) {
    vec3 x = max(linearNits, vec3(0.0)) / HDR_REF_WHITE;
    float Y = dot(x, LUMA709);
    float t = max(Y - TM_KNEE, 0.0) / (1.0 - TM_KNEE);
    float mappedY = min(Y, TM_KNEE) + (1.0 - TM_KNEE) * (t / (1.0 + t));
    vec3 rgb = x * (mappedY / max(Y, 1e-5));
    float mx = max(max(rgb.r, rgb.g), rgb.b);
    float fit = (1.0 - mappedY) / max(mx - mappedY, 1e-5);
    return mappedY + (rgb - mappedY) * min(fit, 1.0);
}

vec3 hdrToSdr(vec3 encoded, int hdrType) {
    vec3 linear2020;
    if (hdrType == 1) {
        linear2020 = vec3(pqEotf(encoded.r), pqEotf(encoded.g), pqEotf(encoded.b));
    } else {
        vec3 scene = vec3(hlgEotf(encoded.r), hlgEotf(encoded.g), hlgEotf(encoded.b));
        float Ys = dot(scene, LUMA2020);
        linear2020 = scene * (HLG_PEAK_NITS * pow(max(Ys, 1e-4), HLG_OOTF_GAMMA - 1.0));
    }
    vec3 linear709 = max(BT2020_TO_BT709 * linear2020, vec3(0.0));
    vec3 mapped = toneMap(linear709);
    return clamp(rec709Oetf(mapped), 0.0, 1.0);
}

vec3 fetchSdr(vec2 uv) {
    vec3 raw = texture2D(sTexture, uv).rgb;
    return (uHdrType > 0) ? hdrToSdr(raw, uHdrType) : raw;
}

// 4-tap supersampled downscale for >1080p sources (preserves 4K optical detail, cuts aliasing)
vec3 fetchCenter(vec2 uv, float k) {
    if (k <= 1.25) return fetchSdr(uv);
    vec2 h = uTexelSize * 0.5;
    vec3 s = fetchSdr(uv + vec2(-h.x, -h.y));
    s += fetchSdr(uv + vec2( h.x, -h.y));
    s += fetchSdr(uv + vec2(-h.x,  h.y));
    s += fetchSdr(uv + vec2( h.x,  h.y));
    return s * 0.25;
}

void tap(vec2 uv, inout vec3 sum, inout float lo, inout float hi) {
    vec3 s = fetchSdr(uv);
    sum += s;
    float l = lumaOf(s);
    lo = min(lo, l);
    hi = max(hi, l);
}

void ring4(vec2 uv, vec2 r, inout vec3 sum, inout float lo, inout float hi) {
    tap(uv + r * vec2( 0.7071,  0.7071), sum, lo, hi);
    tap(uv + r * vec2(-0.7071,  0.7071), sum, lo, hi);
    tap(uv + r * vec2(-0.7071, -0.7071), sum, lo, hi);
    tap(uv + r * vec2( 0.7071, -0.7071), sum, lo, hi);
}

void ring8(vec2 uv, vec2 r, inout vec3 sum, inout float lo, inout float hi) {
    tap(uv + r * vec2( 1.0000,  0.0000), sum, lo, hi);
    tap(uv + r * vec2( 0.7071,  0.7071), sum, lo, hi);
    tap(uv + r * vec2( 0.0000,  1.0000), sum, lo, hi);
    tap(uv + r * vec2(-0.7071,  0.7071), sum, lo, hi);
    tap(uv + r * vec2(-1.0000,  0.0000), sum, lo, hi);
    tap(uv + r * vec2(-0.7071, -0.7071), sum, lo, hi);
    tap(uv + r * vec2( 0.0000, -1.0000), sum, lo, hi);
    tap(uv + r * vec2( 0.7071, -0.7071), sum, lo, hi);
}

float contrastCurve(float y) {
    float toe   = V_TOE_LIFT * smoothstep(0.0, 0.06, y) * (1.0 - smoothstep(0.06, 0.38, y));
    float punch = V_PUNCH * smoothstep(0.30, 0.62, y) * (1.0 - smoothstep(0.78, 1.0, y));
    return y + toe + punch;
}

void main() {
    vec2 uv = vTextureCoord;
    bool vivid = (uColorMode == 1);

    float longSide = 1.0 / min(uTexelSize.x, uTexelSize.y);
    float k = max(longSide / SNAP_LONG_SIDE, 1.0);
    vec2 px = uTexelSize * k;

    vec3 c = fetchCenter(uv, k);
    float Y = lumaOf(c);
    float lo = Y;
    float hi = Y;

    vec3 s4 = vec3(0.0);
    ring4(uv, px * R_FINE, s4, lo, hi);
    vec3 s8 = vec3(0.0);
    ring8(uv, px * R_MED, s8, lo, hi);

    vec3 bF = (c + s4) / 5.0;
    vec3 bM = (c + s8) / 9.0;
    float Yf = lumaOf(bF);
    float Ym = lumaOf(bM);

    // Edge-aware shadow denoise: cleans grain in flat/dark areas without touching real edges
    float edgeRange = hi - lo;
    float flatMask = 1.0 - smoothstep(0.025, 0.095, edgeRange);
    float shadowMask = 1.0 - smoothstep(0.18, 0.48, Y);
    float denoiseW = (vivid ? 0.38 : 0.25) * flatMask * shadowMask;
    vec3 cClean = mix(c, bF, denoiseW);
    float Yc = mix(Y, Yf, denoiseW);

    float b1 = Y - Yf;
    float b2 = Yf - Ym;
    b1 *= smoothstep(CORING_LO, CORING_HI, abs(b1));
    b2 *= smoothstep(CORING2_LO, CORING2_HI, abs(b2));

    float aF = vivid ? V_FINE : N_FINE;
    float aM = vivid ? V_MED  : N_MED;

    float boost = aF * b1 + aM * b2;
    boost = boost / sqrt(1.0 + (boost * boost) / (BOOST_LIMIT * BOOST_LIMIT));

    float wTone = smoothstep(0.03, 0.18, Ym) * (1.0 - 0.6 * smoothstep(0.82, 0.98, Ym));
    float sk = skinMask(bM);
    float wSkin = 1.0 - (vivid ? 0.55 : 0.35) * sk;

    float slack = min(OVERSHOOT_ABS + OVERSHOOT_REL * edgeRange, OVERSHOOT_MAX);
    float Y1 = clamp(Yc + boost * wTone * wSkin, lo - slack, hi + slack);
    Y1 = clamp(Y1, 0.0, 1.0);

    float Y2 = Y1;
    if (vivid) {
        float curved = contrastCurve(Y1);
        Y2 = mix(curved, Y1, 0.35 * sk);
    }
    Y2 = clamp(Y2, 0.0, 1.0);

    vec3 d = cClean - Yc;
    float chroma = max(max(d.r, d.g), d.b) - min(min(d.r, d.g), d.b);
    float vib = 1.0 - smoothstep(0.10, 0.45, chroma);
    float satGain = vivid ? (1.0 + V_SAT_BASE + V_SAT_VIB * vib) : 1.0;
    satGain = 1.0 + (satGain - 1.0) * (1.0 - 0.85 * sk);
    d *= satGain;

    vec3 tHi = (1.0 - Y2) / max(d, vec3(1e-5));
    vec3 tLo = Y2 / max(-d, vec3(1e-5));
    float t = min(1.0, min(min(tHi.r, tHi.g), tHi.b));
    t = min(t, min(min(tLo.r, tLo.g), tLo.b));
    vec3 o = vec3(Y2) + d * t;

    gl_FragColor = vec4(clamp(o, 0.0, 1.0), 1.0);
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

            while (
