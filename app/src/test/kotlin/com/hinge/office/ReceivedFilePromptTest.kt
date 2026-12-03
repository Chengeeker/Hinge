package com.hinge.office

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReceivedFilePromptTest {
    @get:Rule val files = TemporaryFolder()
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

    @Test fun viewListsTheExactDirectoryWithTheReceivedFileFirst() {
        files.newFile("a.txt")
        files.newFile("incomplete.part")
        val target = files.newFile("download.apk")
        assertEquals(listOf("download.apk", "a.txt"), receivedFolderEntries(target).map { it.name })
    }

    @Test fun apkActionsGrantReadAccessAndUseTheAppSpecificSystemSetting() {
        val uri = Uri.parse("content://com.hinge.office.fileprovider/download.apk")
        val open = receivedFileViewIntent(uri, "download.apk", HingeMimeDetector.fromName("download.apk"))
        assertEquals(Intent.ACTION_VIEW, open.action)
        assertEquals("application/vnd.android.package-archive", open.type)
        assertEquals(uri, open.clipData?.getItemAt(0)?.uri)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, open.flags)
        val settings = unknownAppsSettingsIntent("com.hinge.office")
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, settings.action)
        assertEquals("package:com.hinge.office", settings.dataString)
    }

    @Test fun receivedNotificationPathRequiresThePrivateEntryPoint() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val notifier = HingeFileTransferNotifier
        val intent = Intent(notifier.ACTION_OPEN_RECEIVED_FILE)
            .putExtra(notifier.EXTRA_RECEIVED_FILE_PATH, "/storage/emulated/0/Download/download.apk")
        assertNull(notifier.notificationFilePath(intent.setClass(context, MainActivity::class.java)))
        val alias = ComponentName(context, notifier.ACTIVITY_ALIAS)
        @Suppress("DEPRECATION")
        val info = context.packageManager.getActivityInfo(alias, 0)
        assertFalse(info.exported)
        assertEquals("/storage/emulated/0/Download/download.apk", notifier.notificationFilePath(intent.setComponent(alias)))
    }
}
