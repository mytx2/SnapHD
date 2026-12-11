package com.example.snaphq.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

object QualcommEncoderConfig {
    private const val TAG = "SnapHD.QtiConfig"

    internal const val QTI_LTR_COUNT =
        "vendor.qti-ext-enc-ltr-count.num-ltr-frames"
    internal const val QTI_LTR_MARK =
        "vendor.qti-ext-enc-ltr.mark-frame"
    internal const val QTI_LTR_USE =
        "vendor.qti-ext-enc-ltr.use-frame"
    internal const val QTI_LTR_RESPONSE =
        "vendor.qti-ext-enc-info-ltr.ltr-use-mark"

    internal const val QTI_ROI_TYPE =
        "vendor.qti-ext-enc-roiinfo.type"
    internal const val QTI_ROI_RECT =
        "vendor.qti-ext-enc-roiinfo.rect-payload"
    internal const val QTI_ROI_TIMESTAMP =
        "vendor.qti-ext-enc-roiinfo.timestamp"

    internal const val QTI_INIT_I_ENABLE =
        "vendor.qti-ext-enc-initial-qp.qp-i-enable"
    internal const val QTI_INIT_I =
        "vendor.qti-ext-enc-initial-qp.qp-i"
    internal const val QTI_INIT_P_ENABLE =
        "vendor.qti-ext-enc-initial-qp.qp-p-enable"
    internal const val QTI_INIT_P =
        "vendor.qti-ext-enc-initial-qp.qp-p"

    data class Plan(
        val bitrateBps: Int,
        val downstreamBps: Int,
        val outputFps: Int,
        val qpMin: Int,
        val qpMax: Int,
        val initialIQp: Int,
        val initialPQp: Int,
        val useLtr: Boolean,
        val rho: Double,
        val luma: Double,
        val motion: Double,
        val roiPayload: String
    )

    data class VendorParameters(val names: Set<String>) {
        fun has(name: String): Boolean = names.contains(name)

        val qtiNames: List<String>
            get() = names.filter { it.startsWith("vendor.qti-ext-enc-") }.sorted()

        val ltrSupported: Boolean
            get() = has(QTI_LTR_COUNT) &&
                has(QTI_LTR_MARK) &&
                has(QTI_LTR_USE)

        val roiSupported: Boolean
            get() = has(QTI_ROI_TYPE) &&
                has(QTI_ROI_RECT) &&
                has(QTI_ROI_TIMESTAMP)

        val initialISupported: Boolean
            get() = has(QTI_INIT_I_ENABLE) && has(QTI_INIT_I)

        val initialPSupported: Boolean
            get() = has(QTI_INIT_P_ENABLE) && has(QTI_INIT_P)

        val ltrResponseAdvertised: Boolean
            get() = has(QTI_LTR_RESPONSE)
    }

    class FrameControls internal constructor(
        private val codec: MediaCodec,
        private val support: VendorParameters,
        private val plan: Plan
    ) {
        private var roiActive = support.roiSupported && plan.roiPayload.isNotEmpty()
        private var ltrActive = support.ltrSupported && plan.useLtr
        private var ltrSlotValid = false

        @Synchronized
        fun beforeFrame(frameIndex: Long, presentationTimeNs: Long, frameMotion: Double) {
            require(frameIndex >= 0L)
            val presentationTimeUs = presentationTimeNs / 1_000L
            val bundle = Bundle()
            var roiAdded = false
            var ltrAdded = false

            if (roiActive &&
                presentationTimeUs >= 0L &&
                presentationTimeUs <= Int.MAX_VALUE.toLong()
            ) {
                bundle.putString(QTI_ROI_RECT, plan.roiPayload)
                bundle.putInt(QTI_ROI_TIMESTAMP, presentationTimeUs.toInt())
                roiAdded = true
            }

            val motion = normalized(frameMotion, defaultValue = 1.0)
            if (ltrActive) {
                if (motion > 0.30) {
                    ltrSlotValid = false
                } else {
                    val refreshAtGop =
                        frameIndex > 0L &&
                            frameIndex % plan.outputFps.toLong() == 0L

                    if (!ltrSlotValid || refreshAtGop) {
                        bundle.putInt(QTI_LTR_MARK, 0)
                        ltrSlotValid = true
                    } else {
                        bundle.putInt(QTI_LTR_USE, 0)
                    }
                    ltrAdded = true
                }
            }

            if (bundle.size() == 0) return

            try {
                codec.setParameters(bundle)
            } catch (e: RuntimeException) {
                if (roiAdded) roiActive = false
                if (ltrAdded) ltrActive = false
                Log.w(TAG, "Disabling rejected per-frame QTI controls", e)
            }
        }
    }

    class ConfiguredEncoder internal constructor(
        val codec: MediaCodec,
        val inputSurface: Surface,
        val plan: Plan,
        val vendorParameters: VendorParameters,
        val frameControls: FrameControls
    ) : AutoCloseable {
        override fun close() {
            try {
                codec.stop()
            } catch (_: RuntimeException) {
            }
            try {
                codec.release()
            } finally {
                inputSurface.release()
            }
        }
    }

    fun makePlan(
        width: Int,
        height: Int,
        outputFps: Int,
        srcFps: Double,
        pBitsP75: Double,
        rho: Double,
        luma: Double,
        motion: Double,
        downstreamBps: Int = 5_250_000
    ): Plan {
        require(width > 0 && height > 0)
        require(outputFps in 1..240)
        require(downstreamBps > 0)

        val safeRho = normalized(rho, defaultValue = 0.5)
        val safeLuma = normalized(luma, defaultValue = 0.5)
        val safeMotion = normalized(motion, defaultValue = 1.0)
        val safeSrcFps =
            if (srcFps.isFinite() && srcFps > 0.0) srcFps else outputFps.toDouble()
        val effectiveFps = min(safeSrcFps, outputFps.toDouble())
        val safePBitsP75 =
            if (pBitsP75.isFinite() && pBitsP75 > 0.0) pBitsP75 else 0.0

        val r2 = downstreamBps.toDouble()
        val rMin = 1.15 * r2
        val rMax = max(rMin, min(2.0 * r2, 12_000_000.0))

        val pixelRate = 0.055 * width.toDouble() * height.toDouble() * effectiveFps
        val p75Rate = 0.72 * safePBitsP75 * effectiveFps
        val rBase = max(rMin, max(pixelRate, p75Rate))

        val fMotion = 0.82 + 0.58 * safeMotion
        val fDark = 1.0 + 0.18 * ((0.25 - safeLuma) / 0.25).coerceIn(0.0, 1.0)
        val fCorrelation = 1.10 - 0.20 * safeRho

        val selectedBps = (rBase * fMotion * fDark * fCorrelation)
            .coerceIn(rMin, rMax)
            .roundToLong()
            .toInt()

        val qpMax = when {
            safeLuma < 0.12 -> 34
            safeLuma < 0.22 -> 35
            else -> 38
        }
        val pSeed = (
            32.0 -
                6.0 * (ln(selectedBps.toDouble() / r2) / ln(2.0)) -
                if (safeLuma < 0.22) 1.0 else 0.0
            ).roundToInt().coerceIn(20, 34)

        return Plan(
            bitrateBps = selectedBps,
            downstreamBps = downstreamBps,
            outputFps = outputFps,
            qpMin = 8,
            qpMax = qpMax,
            initialIQp = (pSeed - 2).coerceIn(18, 32),
            initialPQp = pSeed,
            useLtr = safeMotion <= 0.25 && safeRho >= 0.60,
            rho = safeRho,
            luma = safeLuma,
            motion = safeMotion,
            roiPayload = makeCenterWeightedRoi(width, height)
        )
    }

    fun probe(codec: MediaCodec): VendorParameters {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return VendorParameters(emptySet())
        }
        val names = try {
            codec.supportedVendorParameters.orEmpty().toSet()
        } catch (e: RuntimeException) {
            Log.w(TAG, "supportedVendorParameters query failed for ${codec.name}", e)
            emptySet()
        }
        val support = VendorParameters(names)
        Log.i(TAG, "${codec.name} QTI encoder parameters: ${support.qtiNames}")
        return support
    }

    fun buildEncoderFormat(
        codec: MediaCodec,
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
        plan: Plan,
        support: VendorParameters,
        includeOptionalSettings: Boolean = true
    ): MediaFormat {
        val caps = try {
            codec.codecInfo.getCapabilitiesForType(mime)
        } catch (_: RuntimeException) {
            null
        }

        val bitrateRange = try {
            caps?.videoCapabilities?.bitrateRange
        } catch (_: RuntimeException) {
            null
        }
        val codecBitrate = bitrateRange?.let {
            plan.bitrateBps.coerceIn(it.lower, it.upper)
        } ?: plan.bitrateBps

        val encoderCaps = caps?.encoderCapabilities
        val bitrateMode = when {
            encoderCaps?.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            ) == true -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            encoderCaps?.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            ) == true -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            else -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        }

        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, codecBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            // Mandatory BT.709 colorimetry tags for Snapchat color fidelity
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }

        if (!includeOptionalSettings) return format

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            format.setInteger(MediaFormat.KEY_VIDEO_QP_MIN, plan.qpMin)
            format.setInteger(MediaFormat.KEY_VIDEO_QP_MAX, plan.qpMax)
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        }

        if (mime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) &&
            caps?.profileLevels?.any {
                it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            } == true
        ) {
            format.setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            )
            format.setInteger(
                MediaFormat.KEY_LEVEL,
                if (fps >= 60) MediaCodecInfo.CodecProfileLevel.AVCLevel42
                else MediaCodecInfo.CodecProfileLevel.AVCLevel41
            )
        }

        if (support.roiSupported && plan.roiPayload.isNotEmpty()) {
            format.setString(QTI_ROI_TYPE, "rect")
        }

        if (plan.useLtr && support.ltrSupported) {
            format.setInteger(QTI_LTR_COUNT, 1)
        }

        if (support.initialISupported) {
            format.setInteger(QTI_INIT_I_ENABLE, 1)
            format.setInteger(QTI_INIT_I, plan.initialIQp)
        }
        if (support.initialPSupported) {
            format.setInteger(QTI_INIT_P_ENABLE, 1)
            format.setInteger(QTI_INIT_P, plan.initialPQp)
        }

        return format
    }

    fun createEncoder(
        codecName: String,
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
        plan: Plan
    ): ConfiguredEncoder {
        var lastFailure: RuntimeException? = null

        for (includeOptional in listOf(true, false)) {
            val codec = MediaCodec.createByCodecName(codecName)
            var surface: Surface? = null
            val support = if (includeOptional) probe(codec) else VendorParameters(emptySet())

            try {
                val format = buildEncoderFormat(
                    codec = codec,
                    mime = mime,
                    width = width,
                    height = height,
                    fps = fps,
                    plan = plan,
                    support = support,
                    includeOptionalSettings = includeOptional
                )
                codec.configure(
                    format,
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
                surface = codec.createInputSurface()
                codec.start()

                return ConfiguredEncoder(
                    codec = codec,
                    inputSurface = surface,
                    plan = plan,
                    vendorParameters = support,
                    frameControls = FrameControls(codec, support, plan)
                )
            } catch (e: RuntimeException) {
                lastFailure = e
                Log.w(TAG, "Configure failed for $codecName with optional=$includeOptional", e)
                try { surface?.release() } catch (_: RuntimeException) {}
                try { codec.stop() } catch (_: RuntimeException) {}
                try { codec.release() } catch (_: RuntimeException) {}
            }
        }

        throw lastFailure ?: IllegalStateException("Could not configure $codecName")
    }

    private fun makeCenterWeightedRoi(width: Int, height: Int): String {
        if (width < 16 || height < 16) return ""

        val left = (width * 0.20).roundToInt().coerceIn(1, width - 2)
        val right = (width * 0.80).roundToInt().coerceIn(left + 1, width - 1)
        val top = (height * 0.20).roundToInt().coerceIn(1, height - 2)
        val bottom = (height * 0.80).roundToInt().coerceIn(top + 1, height - 1)

        return listOf(
            "0,0-$top,$width=3",
            "$bottom,0-$height,$width=3",
            "$top,0-$bottom,$left=3",
            "$top,$right-$bottom,$width=3",
            "$top,$left-$bottom,$right=-4"
        ).joinToString(";")
    }

    private fun normalized(value: Double, defaultValue: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, 1.0) else defaultValue
}

interface VideoSampleSink {
    fun onOutputFormat(format: MediaFormat)
    fun onSample(data: ByteBuffer, info: MediaCodec.BufferInfo)
}

class SharedAvMuxerSink(
    private val muxer: MediaMuxer,
    private val audioFormat: MediaFormat?,
    private val writeAudioUpTo: (limitUs: Long) -> Unit,
    private val onTracksAdded: (videoTrack: Int, audioTrack: Int) -> Unit
) : VideoSampleSink {
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var started = false

    override fun onOutputFormat(format: MediaFormat) {
        check(!started) { "Video output format changed after muxer start" }
        videoTrackIndex = muxer.addTrack(format)
        if (audioFormat != null) {
            audioTrackIndex = muxer.addTrack(audioFormat)
        }
        muxer.start()
        started = true
        onTracksAdded(videoTrackIndex, audioTrackIndex)
    }

    override fun onSample(data: ByteBuffer, info: MediaCodec.BufferInfo) {
        check(started && videoTrackIndex >= 0) { "Muxer has not started" }
        muxer.writeSampleData(videoTrackIndex, data, info)
        writeAudioUpTo(info.presentationTimeUs)
    }

    fun finish() {
        if (started) {
            writeAudioUpTo(Long.MAX_VALUE)
            muxer.stop()
            started = false
        }
    }
}

class EncoderOutputDrain(
    private val codec: MediaCodec,
    private val sink: VideoSampleSink,
    private val maxInFlight: Int = 8
) : AutoCloseable {
    private val permits = Semaphore(maxInFlight, true)
    private val pendingPtsUs = ConcurrentHashMap.newKeySet<Long>()
    private val failure = AtomicReference<Throwable?>(null)
    private val eosRequested = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val outputDone = CountDownLatch(1)

    private val worker = Thread(
        { drainLoop() },
        "SnapHD-MediaCodec-drain"
    ).apply {
        isDaemon = true
    }

    init {
        require(maxInFlight >= 1)
    }

    fun start(): EncoderOutputDrain {
        check(started.compareAndSet(false, true)) { "Drain already started" }
        worker.start()
        return this
    }

    fun reserveFrame(presentationTimeUs: Long, timeoutMs: Long = 60_000L) {
        check(started.get()) { "Start drain before submitting frames" }
        require(presentationTimeUs >= 0L)
        check(!eosRequested.get()) { "EOS already requested" }

        val deadlineNs = System.nanoTime() +
            TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))

        while (true) {
            throwIfFailed()
            check(!eosRequested.get()) { "EOS already requested" }

            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) {
                throw TimeoutException("Timed out waiting for encoder capacity")
            }

            val acquired = permits.tryAcquire(
                min(remainingNs, TimeUnit.MILLISECONDS.toNanos(100L)),
                TimeUnit.NANOSECONDS
            )
            if (acquired) {
                try {
                    throwIfFailed()
                    check(!eosRequested.get()) { "EOS already requested" }
                    check(pendingPtsUs.add(presentationTimeUs)) {
                        "Duplicate submitted PTS: $presentationTimeUs us"
                    }
                    return
                } catch (t: Throwable) {
                    permits.release()
                    throw t
                }
            }
        }
    }

    fun cancelFrame(presentationTimeUs: Long) {
        if (pendingPtsUs.remove(presentationTimeUs)) {
            permits.release()
        }
    }

    fun drainVideoEncoder(endOfStream: Boolean, timeoutMs: Long = 60_000L) {
        throwIfFailed()
        if (!endOfStream) return

        check(eosRequested.compareAndSet(false, true)) {
            "signalEndOfInputStream() may be called only once"
        }

        try {
            codec.signalEndOfInputStream()
        } catch (t: RuntimeException) {
            fail(t)
            throw t
        }

        if (!outputDone.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw TimeoutException("Timed out waiting for encoder EOS")
        }
        throwIfFailed()
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()

        try {
            while (!closing.get()) {
                val index = codec.dequeueOutputBuffer(info, 10_000L)

                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        sink.onOutputFormat(codec.outputFormat)
                    }
                    index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    index >= 0 -> {
                        val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                        try {
                            val isCodecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                            if (info.size > 0 && !isCodecConfig) {
                                val raw = codec.getOutputBuffer(index)
                                    ?: throw IllegalStateException("Null encoder output buffer at index $index")

                                require(info.offset >= 0 && info.size >= 0)
                                require(info.offset <= raw.capacity() - info.size)

                                val view = raw.duplicate().apply {
                                    clear()
                                    position(info.offset)
                                    limit(info.offset + info.size)
                                }.slice()

                                val muxerInfo = MediaCodec.BufferInfo().apply {
                                    set(
                                        0,
                                        info.size,
                                        info.presentationTimeUs,
                                        info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
                                    )
                                }

                                sink.onSample(view, muxerInfo)

                                val matchedPts = takePendingPts(info.presentationTimeUs)
                                check(matchedPts) {
                                    "Encoder output PTS ${info.presentationTimeUs} us does not match submitted frame"
                                }
                                permits.release()
                            }
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }

                        if (isEos) {
                            check(pendingPtsUs.isEmpty()) {
                                "EOS with missing encoded frames; pending PTS=${pendingPtsUs.take(8)}"
                            }
                            outputDone.countDown()
                            return
                        }
                    }
                    else -> throw IllegalStateException("Unexpected dequeueOutputBuffer status: $index")
                }
            }
        } catch (t: Throwable) {
            fail(t)
        }
    }

    private fun takePendingPts(outputPtsUs: Long): Boolean {
        if (pendingPtsUs.remove(outputPtsUs)) return true
        val near = pendingPtsUs.firstOrNull { abs(it - outputPtsUs) <= 1L } ?: return false
        return pendingPtsUs.remove(near)
    }

    private fun fail(t: Throwable) {
        failure.compareAndSet(null, t)
        outputDone.countDown()
        permits.release(maxInFlight)
    }

    private fun throwIfFailed() {
        val error = failure.get() ?: return
        throw IllegalStateException("MediaCodec drain failed", error)
    }

    override fun close() {
        closing.set(true)
        worker.interrupt()
        if (Thread.currentThread() !== worker) {
            worker.join(1_000L)
        }
    }
}

class SurfaceFrameEmitter(
    private val display: EGLDisplay,
    private val eglSurface: EGLSurface,
    private val fps: Int,
    private val controls: QualcommEncoderConfig.FrameControls,
    private val drain: EncoderOutputDrain
) {
    private val ownerThread = Thread.currentThread()
    private var nextFrameIndex = 0L
    private var lastPtsNs = -1L

    init {
        require(fps in 1..240)
    }

    fun emitFrame(
        motion: Double,
        drawFrame: () -> Unit
    ) {
        check(Thread.currentThread() === ownerThread) {
            "EGL surface must have a single producer thread"
        }

        val frameIndex = nextFrameIndex
        val ptsNs = framePtsNs(frameIndex, fps)
        check(ptsNs > lastPtsNs) { "Non-monotonic input PTS" }
        val ptsUs = ptsNs / 1_000L

        drain.reserveFrame(ptsUs)
        var swapped = false

        try {
            drawFrame()
            controls.beforeFrame(frameIndex, ptsNs, motion)

            if (!EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsNs)) {
                throw eglFailure("eglPresentationTimeANDROID")
            }
            if (!EGL14.eglSwapBuffers(display, eglSurface)) {
                throw eglFailure("eglSwapBuffers")
            }

            swapped = true
            lastPtsNs = ptsNs
            nextFrameIndex++
        } finally {
            if (!swapped) {
                drain.cancelFrame(ptsUs)
            }
        }
    }

    private fun framePtsNs(frameIndex: Long, frameRate: Int): Long {
        val rate = frameRate.toLong()
        val wholeSeconds = frameIndex / rate
        val remainderFrames = frameIndex % rate
        return Math.addExact(
            Math.multiplyExact(wholeSeconds, 1_000_000_000L),
            remainderFrames * 1_000_000_000L / rate
        )
    }

    private fun eglFailure(operation: String): IllegalStateException {
        val error = EGL14.eglGetError()
        return IllegalStateException("$operation failed, EGL error=0x${error.toString(16)}")
    }
}
