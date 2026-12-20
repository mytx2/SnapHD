package com.example.snaphq.video

internal enum class TransferState {
    SDR_CONFIRMED,
    SDR_UNTAGGED_ASSUMED,
    HDR_CONFIRMED,
    TRANSFER_UNRESOLVED
}

internal data class TransferResolution(
    val state: TransferState,
    val source: String,
    val transfer: Int?
)

/**
 * Missing profiles and unknown codecs fail closed: an untagged stream is only
 * accepted when its codec profile positively identifies an 8-bit profile.
 */
internal fun hasTenBitOrHdrCodecProfile(mimeValue: String?, profile: Int?, bitDepth: Int?): Boolean {
    val mime = mimeValue?.lowercase() ?: return false
    if (mime == "video/dolby-vision") return true
    if (bitDepth != null && bitDepth != 8) return true
    if (profile == null) return false
    return when {
        mime.contains("avc") || mime.contains("h264") -> profile in setOf(16, 32, 64, 4096, 8192)
        mime.contains("hevc") || mime.contains("h265") -> profile != 1
        mime.contains("vp9") -> profile == 4 || profile == 8
        mime.contains("av01") || mime.contains("av1") -> profile == 2 || profile >= 4096
        else -> false
    }
}

internal fun isVerifiedEightBitCodecProfile(mimeValue: String?, profile: Int?, bitDepth: Int?): Boolean {
    val mime = mimeValue?.lowercase() ?: return false
    if (mime == "video/dolby-vision" || profile == null || (bitDepth != null && bitDepth != 8)) return false
    return when {
        mime.contains("avc") || mime.contains("h264") -> profile in setOf(1, 2, 4, 8)
        mime.contains("hevc") || mime.contains("h265") -> profile == 1
        mime.contains("vp9") -> profile == 1 || profile == 2
        mime.contains("av01") || mime.contains("av1") -> profile == 1 && bitDepth == 8
        else -> false
    }
}

/**
 * Prefer decoder output metadata, then source-track metadata. Untagged SDR is
 * accepted only when the caller has verified a safe 8-bit SDR codec profile.
 * Unknown non-zero transfer values are never treated as missing metadata.
 */
internal fun resolveTransferContract(
    outputTransfer: Int?,
    inputTransfer: Int?,
    outputStandard: Int?,
    inputStandard: Int?,
    hdrType: Int,
    hdrStaticInfoPresent: Boolean,
    hasTenBitOrHdrProfile: Boolean,
    hasVerifiedEightBitProfile: Boolean,
    isDolbyVision: Boolean,
    sdrVideo: Int,
    st2084: Int,
    hlg: Int,
    bt2020: Int
): TransferResolution {
    fun known(value: Int?): Boolean =
        value == sdrVideo || value == st2084 || value == hlg

    fun isHdr(value: Int?): Boolean = value == st2084 || value == hlg

    if (outputTransfer != null && outputTransfer != 0) {
        if (!known(outputTransfer)) {
            return TransferResolution(TransferState.TRANSFER_UNRESOLVED, "unresolved", outputTransfer)
        }
        return TransferResolution(
            if (isHdr(outputTransfer)) TransferState.HDR_CONFIRMED else TransferState.SDR_CONFIRMED,
            "outputFormat",
            outputTransfer
        )
    }

    if (inputTransfer != null && inputTransfer != 0) {
        if (!known(inputTransfer)) {
            return TransferResolution(TransferState.TRANSFER_UNRESOLVED, "unresolved", inputTransfer)
        }
        if (inputTransfer == sdrVideo &&
            (hdrType != 0 || hdrStaticInfoPresent || hasTenBitOrHdrProfile || isDolbyVision ||
                outputStandard == bt2020 || inputStandard == bt2020)
        ) {
            return TransferResolution(TransferState.TRANSFER_UNRESOLVED, "unresolved", inputTransfer)
        }
        return TransferResolution(
            if (isHdr(inputTransfer)) TransferState.HDR_CONFIRMED else TransferState.SDR_CONFIRMED,
            "inputFormat",
            inputTransfer
        )
    }

    val safeUntaggedSdr = hdrType == 0 &&
        !hdrStaticInfoPresent &&
        outputStandard != bt2020 &&
        inputStandard != bt2020 &&
        !hasTenBitOrHdrProfile &&
        hasVerifiedEightBitProfile &&
        !isDolbyVision

    return if (safeUntaggedSdr) {
        TransferResolution(TransferState.SDR_UNTAGGED_ASSUMED, "untagged_policy", null)
    } else {
        TransferResolution(TransferState.TRANSFER_UNRESOLVED, "unresolved", null)
    }
}
