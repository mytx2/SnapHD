package com.example.snaphq.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferContractTest {
    private val sdr = 3
    private val pq = 6
    private val hlg = 7
    private val bt2020 = 6

    private fun resolve(
        output: Int? = null,
        input: Int? = null,
        outStandard: Int? = null,
        inStandard: Int? = null,
        hdrType: Int = 0,
        hdrStatic: Boolean = false,
        tenBit: Boolean = false,
        verified8Bit: Boolean = true,
        dolbyVision: Boolean = false
    ) = resolveTransferContract(
        output, input, outStandard, inStandard, hdrType, hdrStatic,
        tenBit, verified8Bit, dolbyVision, sdr, pq, hlg, bt2020
    )

    @Test fun outputFormatExplicitTransferWins() {
        assertEquals(TransferResolution(TransferState.HDR_CONFIRMED, "outputFormat", pq), resolve(output = pq))
        assertEquals(TransferResolution(TransferState.HDR_CONFIRMED, "outputFormat", hlg), resolve(output = hlg))
        assertEquals(TransferResolution(TransferState.SDR_CONFIRMED, "outputFormat", sdr), resolve(output = sdr))
    }

    @Test fun missingOutputTransferFallsBackToExplicitInputSdr() {
        assertEquals(TransferResolution(TransferState.SDR_CONFIRMED, "inputFormat", sdr), resolve(input = sdr))
    }

    @Test fun missingOutputTransferFallsBackToExplicitInputPq() {
        assertEquals(TransferResolution(TransferState.HDR_CONFIRMED, "inputFormat", pq), resolve(input = pq))
    }

    @Test fun bothMissingOnVerifiedEightBitSdrUsesDistinctAssumedState() {
        assertEquals(
            TransferResolution(TransferState.SDR_UNTAGGED_ASSUMED, "untagged_policy", null),
            resolve()
        )
    }

    @Test fun unspecifiedZeroIsTreatedAsMissing() {
        assertEquals(TransferState.SDR_UNTAGGED_ASSUMED, resolve(output = 0, input = 0).state)
    }

    @Test fun missingTransferWithTenBitMain10ProfileRemainsUnresolved() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(tenBit = true).state)
    }

    @Test fun missingTransferWithBt2020RemainsUnresolved() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(inStandard = bt2020).state)
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(outStandard = bt2020).state)
    }

    @Test fun missingTransferWithHdrStaticInfoRemainsUnresolved() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(hdrStatic = true).state)
    }

    @Test fun unknownNonZeroOutputTransferRemainsUnresolved() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(output = 99, input = sdr).state)
    }

    @Test fun unknownNonZeroInputTransferRemainsUnresolved() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(input = 99).state)
    }

    @Test fun dolbyVisionAndHdrTypeRemainUnresolvedWhenUntagged() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(dolbyVision = true).state)
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(hdrType = 2).state)
    }

    @Test fun untaggedSdrRequiresPositiveEightBitProfileEvidence() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(verified8Bit = false).state)
        assertEquals(TransferState.SDR_CONFIRMED, resolve(input = sdr, verified8Bit = false).state)
    }

    @Test fun explicitInputSdrCannotOverrideHdrIndicators() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(input = sdr, hdrStatic = true).state)
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(input = sdr, tenBit = true).state)
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolve(input = sdr, inStandard = bt2020).state)
    }

    @Test fun codecProfileClassifierRejectsHevcMain10() {
        assertTrue(hasTenBitOrHdrCodecProfile("video/hevc", 2, 10))
        assertFalse(hasTenBitOrHdrCodecProfile("video/hevc", 1, 8))
        assertTrue(isVerifiedEightBitCodecProfile("video/hevc", 1, 8))
    }

    @Test fun codecProfileClassifierAcceptsKnownEightBitProfiles() {
        assertFalse(hasTenBitOrHdrCodecProfile("video/avc", 8, 8))
        assertFalse(hasTenBitOrHdrCodecProfile("video/hevc", 1, 8))
        assertFalse(hasTenBitOrHdrCodecProfile("video/x-vnd.on2.vp9", 1, 8))
        assertTrue(isVerifiedEightBitCodecProfile("video/avc", 8, 8))
        assertTrue(isVerifiedEightBitCodecProfile("video/x-vnd.on2.vp9", 1, 8))
    }

    @Test fun codecProfileClassifierRejectsVp9Profile2AndAv1Main10() {
        assertTrue(hasTenBitOrHdrCodecProfile("video/x-vnd.on2.vp9", 4, 10))
        assertTrue(hasTenBitOrHdrCodecProfile("video/av01", 2, 10))
    }

    @Test fun codecProfileClassifierFailsClosedForUnknownOrMissingProfile() {
        assertFalse(hasTenBitOrHdrCodecProfile("video/avc", null, null))
        assertFalse(hasTenBitOrHdrCodecProfile("video/unknown", 1, 8))
        assertTrue(hasTenBitOrHdrCodecProfile("video/dolby-vision", 1, 8))
        assertFalse(isVerifiedEightBitCodecProfile("video/avc", null, null))
        assertFalse(isVerifiedEightBitCodecProfile("video/unknown", 1, 8))
        assertFalse(isVerifiedEightBitCodecProfile("video/av01", 1, null))
    }
}
