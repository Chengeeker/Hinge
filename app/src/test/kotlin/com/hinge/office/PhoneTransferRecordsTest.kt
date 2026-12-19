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
        assertEquals(100, all.size)
        assertTrue(all.containsAll(queued))
        assertFalse(all.contains(terminal.last()))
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

    @Test fun replacingNeedsTheExactFileAndUnchangedContentsAfterConfirmation() {
        val directory = java.nio.file.Files.createTempDirectory("hinge-folder").toFile().canonicalFile
        try {
            val original = java.io.File(directory, "a.jpg").apply { writeText("keep") }
            val other = java.io.File(directory, "b.jpg").apply { writeText("keep") }
            val temp = java.io.File(directory, ".partial").apply { writeText("new") }
            val conflict = FolderConflict(original)
            assertFalse(conflict.matches(other, conflict.token))
            assertFalse(conflict.matches(original, "wrong"))
            assertFalse(conflict.matches(original, conflict.token, conflict.issuedAt + 121_000_000_000L))
            assertTrue(conflict.matches(original, conflict.token))
            original.appendText(" modified")
            assertFalse(conflict.replaceIfUnchanged(temp, original))
            assertEquals("keep modified", original.readText())
            val renamed = PhoneWire.publish(temp, directory, original.name)
            assertEquals("a (1).jpg", renamed.name)
            assertEquals("new", renamed.readText())
            assertTrue(FolderConflict(original).replaceIfUnchanged(renamed, original))
            assertEquals("new", original.readText())
            assertEquals("keep", other.readText())
        } finally { directory.deleteRecursively() }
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
