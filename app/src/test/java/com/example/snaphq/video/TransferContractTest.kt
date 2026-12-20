package com.example.snaphq.video

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferContractTest {
    @Test fun missingDecoderTransferIsUnresolved() {
        assertEquals(TransferState.TRANSFER_UNRESOLVED, resolveTransferState(false, null, 3, 6, 7))
    }
}
