package com.example.snaphq.video

import android.media.MediaCodecInfo
import org.junit.Assert.*
import org.junit.Test

class EncoderPolicyTest {
    @Test fun avcLevelSelectionAndDimensionLimits() {
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, LevelSelector.selectAvcLevel(1080, 1920, 30, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel42, LevelSelector.selectAvcLevel(1080, 1920, 60, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel5, LevelSelector.selectAvcLevel(1080, 2400, 30, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel51, LevelSelector.selectAvcLevel(1080, 2400, 60, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel51, LevelSelector.selectAvcLevel(3840, 2160, 30, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel31, LevelSelector.selectAvcLevel(2048, 16, 30, null))
        assertNull(LevelSelector.selectAvcLevel(16384, 16384, 120, null))
    }

    @Test fun hevcMainTierSelectionAndExactAdvertisedLevel() {
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4, LevelSelector.selectHevcMainTierLevel(1080, 1920, 30, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41, LevelSelector.selectHevcMainTierLevel(1080, 1920, 60, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5, LevelSelector.selectHevcMainTierLevel(1080, 2400, 30, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5, LevelSelector.selectHevcMainTierLevel(1080, 2400, 60, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5, LevelSelector.selectHevcMainTierLevel(3840, 2160, 30, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31, LevelSelector.selectHevcMainTierLevel(2560, 16, 30, null))
        assertNull(LevelSelector.selectHevcMainTierLevel(1920, 1080, 30, setOf(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel5)))
        assertNull(LevelSelector.selectHevcMainTierLevel(1920, 1080, 30, emptySet()))
    }

    @Test fun hevcMainTierBitrateCapPromotes720p60At15MbpsToLevel41() {
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41,
            LevelSelector.selectHevcMainTierLevel(720, 1280, 60, null, 15_000_000L))
    }

    @Test fun exactAvcAdvertisedMatchAndNoFit() {
        val selected = LevelSelector.selectAvcLevel(1920, 1080, 30, setOf(MediaCodecInfo.CodecProfileLevel.AVCLevel4, MediaCodecInfo.CodecProfileLevel.AVCLevel42))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, selected)
        assertNull(LevelSelector.selectAvcLevel(1920, 1080, 30, setOf(MediaCodecInfo.CodecProfileLevel.AVCLevel1)))
    }

    @Test fun frameDropAndBFramePolicy() {
        assertFalse(EncoderPolicy.allowFrameDropSupported(30))
        assertTrue(EncoderPolicy.allowFrameDropSupported(31))
        assertNull(EncoderPolicy.resolveMaxBFrames(-1, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, false))
        assertEquals(0, EncoderPolicy.resolveMaxBFrames(0, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, false))
        assertEquals(1, EncoderPolicy.resolveMaxBFrames(1, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, false))
        assertNull(EncoderPolicy.resolveMaxBFrames(1, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, false))
        assertEquals(1, EncoderPolicy.resolveMaxBFrames(1, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, true))
        assertNull(EncoderPolicy.resolveMaxBFrames(1, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, false))
        assertNull(EncoderPolicy.resolveMaxBFrames(2, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, false))
    }

    private class Fake(
        private val failConfigure: (MutableList<String>) -> Throwable? = { null },
        private val failReset: Boolean = false,
        private val failSurface: Boolean = false,
        private val failStart: Boolean = false
    ) : ConfigureLadder.CodecHandle<MutableList<String>, String> {
        var releaseCount = 0
        var resetCount = 0
        var surfaceReleaseCount = 0
        override fun configure(format: MutableList<String>) {
            failConfigure(format)?.let { throw it }
        }
        override fun reset() {
            resetCount++
            if (failReset) throw IllegalStateException("reset")
        }
        override fun createInputSurface(): String {
            if (failSurface) throw IllegalStateException("surface")
            return "surface"
        }
        override fun start() {
            if (failStart) throw IllegalStateException("start")
        }
        override fun release() { releaseCount++ }
    }

    @Test fun ladderRejectsKeyThenAcceptsNext() {
        val first = Fake(failConfigure = { if ("reject" in it) IllegalArgumentException("key") else null })
        val result = ConfigureLadder.configureAndStart(
            createCodec = { first },
            buildFormat = { steps -> mutableListOf<String>().also { f -> steps.forEach { it(f) } } },
            steps = listOf(
                ConfigureLadder.OptionalStep("reject") { it.add("reject") },
                ConfigureLadder.OptionalStep("accept") { it.add("accept") }
            ),
            isKeyRejection = { it is IllegalArgumentException }
        )
        assertEquals(setOf("accept"), result.acceptedKeys)
        assertEquals(listOf("reject"), result.rejectedKeys)
        assertEquals(0, first.releaseCount)
    }

    @Test fun resetFailureRecreatesAndReleasesOldCodecOnce() {
        val old = Fake(failReset = true)
        val replacement = Fake()
        var creates = 0
        val result = ConfigureLadder.configureAndStart(
            createCodec = { if (creates++ == 0) old else replacement },
            buildFormat = { steps -> mutableListOf<String>().also { f -> steps.forEach { it(f) } } },
            steps = listOf(ConfigureLadder.OptionalStep("optional") { it.add("ok") }),
            isKeyRejection = { false }
        )
        assertSame(replacement, result.handle)
        assertEquals(1, old.releaseCount)
        assertEquals(0, replacement.releaseCount)
    }

    @Test fun recreateFailureDoesNotDoubleReleaseOldCodec() {
        val old = Fake(failReset = true)
        var creates = 0
        try {
            ConfigureLadder.configureAndStart(
                createCodec = {
                    if (creates++ == 0) old else throw IllegalArgumentException("create")
                },
                buildFormat = { steps -> mutableListOf<String>().also { f -> steps.forEach { it(f) } } },
                steps = listOf(ConfigureLadder.OptionalStep("optional") { it.add("ok") }),
                isKeyRejection = { false }
            )
            fail("expected CreationException")
        } catch (e: ConfigureLadder.CreationException) {
            assertEquals(1, old.releaseCount)
        }
    }

    @Test fun surfaceCreationFailureReleasesCodecOnce() {
        val fake = Fake(failSurface = true)
        try {
            ConfigureLadder.configureAndStart(
                createCodec = { fake },
                buildFormat = { mutableListOf() },
                steps = emptyList(),
                isKeyRejection = { false }
            )
            fail("expected failure")
        } catch (_: IllegalStateException) {
            assertEquals(1, fake.releaseCount)
        }
    }

    @Test fun startFailureReleasesSurfaceAndCodecOnce() {
        val fake = Fake(failStart = true)
        try {
            ConfigureLadder.configureAndStart(
                createCodec = { fake },
                buildFormat = { mutableListOf() },
                steps = emptyList(),
                isKeyRejection = { false },
                releaseSurface = { fake.surfaceReleaseCount++ }
            )
            fail("expected failure")
        } catch (_: IllegalStateException) {
            assertEquals(1, fake.releaseCount)
            assertEquals(1, fake.surfaceReleaseCount)
        }
    }
}
