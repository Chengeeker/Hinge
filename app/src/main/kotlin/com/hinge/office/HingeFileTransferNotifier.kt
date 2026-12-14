package com.hinge.office

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Base64
import java.io.File
import java.security.MessageDigest

/** Shared received-file notification path for Activity and background receiver. */
internal object HingeFileTransferNotifier {
    const val ACTION_OPEN_RECEIVED_FILE = "com.hinge.office.OPEN_RECEIVED_FILE"
    const val EXTRA_RECEIVED_FILE_PATH = "com.hinge.office.RECEIVED_FILE_PATH"
    const val CHANNEL_ID = "hinge_file_transfer"
    private const val COMPLETED_ID = 1
    private const val FILE_SCHEME = "hinge-received-file"

    fun notificationFilePath(intent: Intent): String? {
        if (intent.action != ACTION_OPEN_RECEIVED_FILE || intent.component?.className != ReceivedFileNotification::class.java.name) return null
        val uri = intent.data
        val path = if (uri == null) intent.getStringExtra(EXTRA_RECEIVED_FILE_PATH)
            else uri.takeIf { it.scheme == FILE_SCHEME }?.schemeSpecificPart
        return path?.takeIf { it.isNotBlank() }
    }

    fun showProgress(context: Context, notificationId: Int, fileName: String, received: Long, total: Long) {
        if (!hasNotificationPermission(context)) return
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(NotificationManager::class.java)
        ensureChannel(manager)
        val determinate = total > 0L
        val percent = if (determinate) {
            (received.coerceAtLeast(0L).toDouble() * 100.0 / total.toDouble()).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(appContext, CHANNEL_ID)
        } else {
            Notification.Builder(appContext)
        }
        manager.notify(
            notificationId,
            builder
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("正在接收文件")
                .setContentText(if (determinate) "$fileName · $percent%" else fileName)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, percent, !determinate)
                .build(),
        )
    }

    fun cancelProgress(context: Context, notificationId: Int) {
        context.applicationContext.getSystemService(NotificationManager::class.java)
            .cancel(notificationId)
    }

    fun show(context: Context, path: String): Boolean {
        val file = File(path)
        if (path.isBlank() || !file.isFile || !hasNotificationPermission(context)) {
            return false
        }
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(NotificationManager::class.java)
        ensureChannel(manager)
        val intent = Intent(appContext, ReceivedFileNotification::class.java).apply {
            action = ACTION_OPEN_RECEIVED_FILE
            data = Uri.fromParts(FILE_SCHEME, file.absolutePath, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pendingIntent = PendingIntent.getActivity(appContext, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(appContext, CHANNEL_ID)
        } else {
            Notification.Builder(appContext)
        }
        manager.cancel(file.absolutePath.hashCode())
        manager.notify(
            completedTag(file.absolutePath), COMPLETED_ID,
            builder
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("收到文件")
                .setContentText("${file.name} · 点击打开")
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
                .build(),
        )
        return true
    }

    fun cancelCompleted(context: Context, path: String) {
        context.getSystemService(NotificationManager::class.java).cancel(completedTag(path), COMPLETED_ID)
    }

    private fun completedTag(path: String): String =
        Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(path.toByteArray()), Base64.NO_WRAP)

    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "文件传输",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = "Hinge 接收文件提醒" },
            )
        }
    }

    private fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
}
