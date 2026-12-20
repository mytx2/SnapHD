package com.example.snaphq.video

internal enum class TransferState { SDR_CONFIRMED, HDR_CONFIRMED, TRANSFER_UNRESOLVED }

internal fun resolveTransferState(hasColorTransfer: Boolean, colorTransfer: Int?, sdrVideo: Int, st2084: Int, hlg: Int): TransferState {
    if (!hasColorTransfer || colorTransfer == null) return TransferState.TRANSFER_UNRESOLVED
    return when (colorTransfer) {
        st2084, hlg -> TransferState.HDR_CONFIRMED
        sdrVideo -> TransferState.SDR_CONFIRMED
        else -> TransferState.TRANSFER_UNRESOLVED
    }
}
