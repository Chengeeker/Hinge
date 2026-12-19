package com.hinge.office

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReceivedFilePromptTest {
    @get:Rule val files = TemporaryFolder()
    @Test fun fullHistoryKeepsOlderActiveTransfersWhenAnotherFileArrives() {
        val model = HingeModel(Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        model.use {
            model.history = List(99) { mapOf("id" to "old-$it", "status" to "completed") } +
                listOf(mapOf("id" to "native-send", "status" to "transferring"))
            model.recordTransfer(mapOf("event" to "file_transfer_started", "transferId" to "receive"))
            assertEquals(100, model.history.size)
            assertEquals("lan-receive", model.history.first().text("id"))
            assertEquals("native-send", model.history.last().text("id"))
            assertFalse(model.history.any { it.text("id") == "old-98" })
        }
    }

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

    @Test fun closeAppliesOnlyToTheShownBatchesAndStillRecordsLateFiles() {
        val model = HingeModel(Robolectric.buildActivity(MainActivity::class.java).get(), NativeApi())
        model.use {
            model.foreground = true
            fun receive(id: String, path: String, pc: String = "first", batch: String = "photos") {
                model.recordTransfer(mapOf("event" to "file_received", "deviceId" to pc, "deviceName" to "电脑",
                    "batchId" to batch, "transferId" to id, "localFilePath" to "/Download/Hinge/$path"))
            }
            receive("1", "report.txt")
            receive("2", "report (1).txt")
            receive("3", "report.txt")
            assertEquals(listOf("lan-2", "lan-3"), model.receivedFiles.map { it.id })
            val shown = model.receivedFiles
            receive("4", "another.txt", pc = "second")
            model.dismissReceivedFiles(shown)
            receive("5", "late.txt")
            assertEquals("lan-4", model.receivedFiles.single().id)
            assertEquals(5, model.history.size)
            receive("6", "new.txt", batch = "other")
            assertEquals(2, model.receivedFiles.size)
            model.dismissReceivedFiles(model.receivedFiles)
            receive("7", "legacy.txt", batch = "")
            assertEquals("lan-7", model.receivedFiles.single().id)
        }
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
        val opener = ComponentName(context, ReceivedFileNotification::class.java)
        @Suppress("DEPRECATION")
        val info = context.packageManager.getActivityInfo(opener, 0)
        assertFalse(info.exported)
        assertEquals("/storage/emulated/0/Download/download.apk", notifier.notificationFilePath(intent.setComponent(opener)))
    }

    @Test fun notificationsKeepTheirOwnFilesEvenWhenPathsHaveTheSameHash() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val inbox = File(app.cacheDir, "received-notifications").apply { mkdirs() }
        val first = File(inbox, "Aa.txt").apply { writeText("first") }
        val latest = File(inbox, "BB.txt").apply { writeText("latest") }
        assertEquals(first.absolutePath.hashCode(), latest.absolutePath.hashCode())

        val manager = app.getSystemService(NotificationManager::class.java)
        HingeFileTransferNotifier.showProgress(app, first.absolutePath.hashCode(), first.name, 5, 5)
        assertEquals(1, manager.activeNotifications.size)
        assertTrue(HingeFileTransferNotifier.show(app, first.absolutePath))
        assertTrue(HingeFileTransferNotifier.show(app, latest.absolutePath))

        val posted = manager.activeNotifications
        assertEquals(2, posted.map { it.tag }.toSet().size)
        assertFalse(posted.any { it.tag == first.absolutePath || it.tag == latest.absolutePath })
        val pending = posted.associate { notification ->
            val action = notification.notification.contentIntent
            HingeFileTransferNotifier.notificationFilePath(shadowOf(action).savedIntent) to action
        }
        assertEquals(setOf(first.absolutePath, latest.absolutePath), pending.keys)
        assertNotEquals(pending[first.absolutePath], pending[latest.absolutePath])
        for (file in listOf(latest, first)) {
            val click = shadowOf(pending.getValue(file.absolutePath)).savedIntent
            assertEquals(ReceivedFileNotification::class.java.name, click.component?.className)
            assertEquals(file.absolutePath, HingeFileTransferNotifier.notificationFilePath(click))
        }
    }

    @Test fun notificationOpensTheCurrentFileDirectlyInTheSystemViewer() {
        assumeTrue("AndroidX FileProvider requires Android-style paths", File.separatorChar == '/')
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val file = File(app.cacheDir, "最新 # 文件.txt").apply { writeText("latest") }
        val manager = app.getSystemService(NotificationManager::class.java)
        val uri = registerSystemViewer(app, file)
        assertTrue(HingeFileTransferNotifier.show(app, file.absolutePath))
        val click = shadowOf(manager.activeNotifications.single().notification.contentIntent).savedIntent
        val activity = Robolectric.buildActivity(ReceivedFileNotification::class.java, click).create().get()
        assertTrue(activity.isFinishing)
        val opened = shadowOf(activity).nextStartedActivity
        assertNotNull(ShadowToast.getTextOfLatestToast(), opened)
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals(uri, opened.data)
        assertEquals(uri, opened.clipData?.getItemAt(0)?.uri)
        assertTrue(opened.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun apkNotificationSurvivesAuthorizationAndThenOpensTheInstaller() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val apk = File(app.cacheDir, "notification-update.apk").apply { writeText("APK fixture") }
        val manager = app.getSystemService(NotificationManager::class.java)
        val packageManager = shadowOf(app.packageManager)
        packageManager.setCanRequestPackageInstalls(false)
        assertTrue(HingeFileTransferNotifier.show(app, apk.absolutePath))
        val notification = manager.activeNotifications.single()
        val click = shadowOf(notification.notification.contentIntent).savedIntent

        val authorization = Robolectric.buildActivity(ReceivedFileNotification::class.java, click).create().get()
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, shadowOf(authorization).nextStartedActivity.action)
        assertEquals(notification.key, manager.activeNotifications.single().key)

        assumeTrue("AndroidX FileProvider requires Android-style paths", File.separatorChar == '/')
        packageManager.setCanRequestPackageInstalls(true)
        val uri = registerSystemViewer(app, apk)
        val install = Robolectric.buildActivity(ReceivedFileNotification::class.java, click).create().get()
        val opened = shadowOf(install).nextStartedActivity
        assertNotNull(ShadowToast.getTextOfLatestToast(), opened)
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("application/vnd.android.package-archive", opened.type)
        assertEquals(uri, opened.data)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    private fun registerSystemViewer(app: Application, file: File): Uri {
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
        val view = receivedFileViewIntent(uri, file.name, HingeMimeDetector.fromName(file.name))
        shadowOf(app.packageManager).addResolveInfoForIntent(view, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.example.viewer"
                name = "com.example.viewer.FileActivity"
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = "com.example.viewer" }
            }
        })
        return uri
    }
}
