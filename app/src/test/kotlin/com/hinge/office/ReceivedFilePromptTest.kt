package com.hinge.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReceivedFilePromptTest {
    @Test fun promptsForLiveCompletedReceivesOnly() {
        val receipt = mapOf("id" to "lan-1", "direction" to "receive", "status" to "completed",
            "localFilePath" to "/storage/emulated/0/Download/Hinge/demo.apk", "totalBytes" to 2048L)
        assertEquals(ReceivedFile("lan-1", receipt.getValue("localFilePath") as String, "demo.apk", 2048),
            receivedFilePrompt(receipt, liveForeground = true))
        assertNull(receivedFilePrompt(receipt, liveForeground = false))
        assertNull(receivedFilePrompt(receipt + ("status" to "transferring"), liveForeground = true))
        assertNull(receivedFilePrompt(receipt + ("direction" to "send"), liveForeground = true))
        assertNull(receivedFilePrompt(receipt - "localFilePath", liveForeground = true))
    }

    @Test fun previewsDistinguishMediaAndCommonDocuments() {
        assertEquals(ReceivedFileKind.IMAGE, receivedFileKind("photo.HEIC"))
        assertEquals(ReceivedFileKind.VIDEO, receivedFileKind("clip.mkv"))
        assertEquals(ReceivedFileKind.APK, receivedFileKind("app.apk"))
        assertEquals(ReceivedFileKind.WORD, receivedFileKind("notes.docx"))
        assertEquals(ReceivedFileKind.EXCEL, receivedFileKind("budget.xlsx"))
        assertEquals(ReceivedFileKind.PDF, receivedFileKind("manual.pdf"))
        assertEquals(ReceivedFileKind.SLIDES, receivedFileKind("slides.pptx"))
        assertEquals(ReceivedFileKind.ARCHIVE, receivedFileKind("backup.zip"))
    }
}
