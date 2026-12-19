package com.hinge.office

import org.junit.Assert.*
import org.junit.Test

class PhoneTransferRecordsTest {
    @Test fun limitsApplyOnlyToFinishedBatchesAndNeverStopPolling() {
        val terminal = (1..160).map { mapOf("status" to "completed", "id" to "done-$it") }
        val queued = listOf("queued", "transferring", "publishing", "awaitingPickup", "unconfirmed", "completed")
            .mapIndexed { index, state ->
                mapOf("batchId" to "old", "id" to "native-$index", "status" to state, "expiresAt" to 5678L)
            }
        val all = trimTransfers(terminal + queued)
        assertEquals(106, all.size)
        val kept = all.filterNot { it.canClearTransfer() }
        assertEquals(5, kept.size)
        assertEquals(2, kept.count { it.waitingForReceipt() })
        val reconciled = reconcileTransferHistory(kept, setOf("native-0", "native-1"))
        assertEquals("unconfirmed", reconciled[2].text("status"))
        assertTrue(reconciled[2].waitingForReceipt())
        assertEquals(256, trimTransfers((1..256).map {
            mapOf("status" to "completed", "batchId" to "bulk", "id" to "$it")
        }).size)
    }

    @Test fun legacyPeersAndMissingReceiptsCannotProduceConfirmedSaves() {
        val sent = mapOf("direction" to "send", "status" to transferStatus("transfer_sent"))
        assertTrue(historyStatus(sent).contains("已发出"))
        assertFalse(sent.isConfirmedSave())
        val legacy = sent + ("status" to "completed")
        assertFalse(legacy.isConfirmedSave())
        val confirmed = legacy + ("saveConfirmed" to true)
        assertTrue(confirmed.isConfirmedSave())
        assertEquals("对方已保存", historyStatus(confirmed))
        assertEquals("queued", transferStatus("transfer_failed"))
        assertEquals("failed", transferStatus("transfer_rejected"))
        assertEquals("unconfirmed", transferStatus("phone_transfer_unconfirmed"))
        assertEquals("cancelled", transferStatus("transfer_cancelled"))
        val uncertain = sent + ("status" to "unconfirmed")
        assertFalse(uncertain.canClearTransfer())
        assertFalse(uncertain.waitingForReceipt())
        assertTrue(batchStatus(listOf(confirmed, uncertain, sent)).contains("待核对 1 项"))
    }
}
