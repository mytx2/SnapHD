package com.example.snaphq.video

import android.media.MediaCodecInfo
import kotlin.math.roundToInt

internal object LevelSelector {
    private data class Limit(val level: Int, val maxFs: Long, val maxMbps: Long)

    private val avc = listOf(
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel1, 99, 1485),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel11, 396, 3000),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel12, 396, 6000),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel13, 396, 11880),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel2, 396, 11880),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel21, 792, 19800),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel22, 1620, 20250),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel3, 1620, 40500),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel31, 3600, 108000),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel32, 5120, 216000),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel4, 8192, 245760),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel41, 8192, 245760),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel42, 8704, 522240),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel5, 22080, 589824),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel51, 36864, 983040),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel52, 36864, 2073600),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel6, 139264, 4177920),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel61, 139264, 8355840),
        Limit(MediaCodecInfo.CodecProfileLevel.AVCLevel62, 139264, 16711680)
    )

    private data class HevcLimit(val level: Int, val maxLumaPs: Long, val maxLumaSr: Long, val maxBitrateBps: Long = Long.MAX_VALUE)
    private val hevc = listOf(
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel1, 36864, 552960),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel2, 122880, 3686400),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel21, 245760, 7372800),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel3, 552960, 16588800),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31, 983040, 33177600, 10_000_000L),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4, 2228224, 66846720, 12_000_000L),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41, 2228224, 133693440, 20_000_000L),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5, 8912896, 267386880),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51, 8912896, 534773760),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52, 8912896, 1069547520),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel6, 35651584, 1069547520),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel61, 35651584, 2139095040),
        HevcLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel62, 35651584, 4278190080)
    )

    fun selectAvcLevel(width: Int, height: Int, fps: Int, advertisedLevels: Set<Int>?): Int? {
        if (width <= 0 || height <= 0 || fps <= 0) return null
        val wMb = (width + 15) / 16
        val hMb = (height + 15) / 16
        val area = wMb.toLong() * hMb
        val mbps = area * fps.toLong()
        return avc.firstOrNull { limit ->
            (advertisedLevels == null || limit.level in advertisedLevels) &&
                area <= limit.maxFs && mbps <= limit.maxMbps &&
                wMb.toLong() * wMb <= 8L * limit.maxFs &&
                hMb.toLong() * hMb <= 8L * limit.maxFs
        }?.level
    }

    fun selectHevcMainTierLevel(width: Int, height: Int, fps: Int, advertisedLevels: Set<Int>?, bitrateBps: Long = 0L): Int? {
        if (width <= 0 || height <= 0 || fps <= 0) return null
        val area = width.toLong() * height.toLong()
        val sr = area * fps.toLong()
        return hevc.firstOrNull { limit ->
            (advertisedLevels == null || limit.level in advertisedLevels) &&
                area <= limit.maxLumaPs && sr <= limit.maxLumaSr &&
                (bitrateBps <= 0L || bitrateBps <= limit.maxBitrateBps) &&
                width.toLong() * width <= 8L * limit.maxLumaPs &&
                height.toLong() * height <= 8L * limit.maxLumaPs
        }?.level
    }
}

internal fun floorTo8(value: Int): Int = (value / 8 * 8).coerceAtLeast(16)
internal fun nominalSourceFps(sourceFps: Double): Int = if (sourceFps.isFinite() && sourceFps > 0.0) sourceFps.roundToInt().coerceIn(1, 60) else 30

internal object EncoderPolicy {
    fun allowFrameDropSupported(sdkInt: Int): Boolean = sdkInt >= 31

    fun resolveMaxBFrames(requested: Int, profile: Int, isHevc: Boolean): Int? {
        if (requested !in 0..1) return null
        if (requested == 0) return 0
        val supported = if (isHevc) {
            profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        } else {
            profile == MediaCodecInfo.CodecProfileLevel.AVCProfileMain || profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        }
        return if (supported) 1 else null
    }
}

internal object ConfigureLadder {
    interface CodecHandle<F, S> {
        fun configure(format: F)
        fun reset()
        fun createInputSurface(): S
        fun start()
        fun release()
    }

    data class OptionalStep<F>(val name: String, val apply: (F) -> Unit)
    data class Result<F, S>(
        val handle: CodecHandle<F, S>,
        val surface: S,
        val acceptedKeys: Set<String>,
        val rejectedKeys: List<String>
    )

    class CreationException(cause: Throwable? = null) : RuntimeException(cause)

    fun <F, S> configureAndStart(
        createCodec: () -> CodecHandle<F, S>,
        buildFormat: (List<(F) -> Unit>) -> F,
        steps: List<OptionalStep<F>>,
        isKeyRejection: (Throwable) -> Boolean,
        releaseSurface: (S) -> Unit = {}
    ): Result<F, S> {
        var codec = createCodec()
        val accepted = mutableListOf<OptionalStep<F>>()
        val rejected = mutableListOf<String>()

        fun recreateAfterResetFailure(old: CodecHandle<F, S>): CodecHandle<F, S> {
            old.release()
            return try { createCodec() } catch (t: Throwable) { throw CreationException(t) }
        }

        for (step in steps) {
            val candidates = (accepted + step).map { it.apply }
            try {
                codec.configure(buildFormat(candidates))
                accepted.add(step)
            } catch (t: Throwable) {
                if (isKeyRejection(t)) {
                    rejected.add(step.name)
                } else {
                    codec.release()
                    throw t
                }
            }
            try {
                codec.reset()
            } catch (_: Throwable) {
                codec = recreateAfterResetFailure(codec)
            }
        }

        try {
            codec.configure(buildFormat(accepted.map { it.apply }))
        } catch (t: Throwable) {
            codec.release()
            throw t
        }
        val surface = try {
            codec.createInputSurface()
        } catch (t: Throwable) {
            codec.release()
            throw t
        }
        try {
            codec.start()
        } catch (t: Throwable) {
            try { releaseSurface(surface) } finally { codec.release() }
            throw t
        }
        return Result(codec, surface, accepted.mapTo(LinkedHashSet()) { it.name }, rejected.toList())
    }
}
