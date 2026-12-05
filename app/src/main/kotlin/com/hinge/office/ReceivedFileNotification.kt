package com.hinge.office

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

class ReceivedFileNotification : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val path = HingeFileTransferNotifier.notificationFilePath(intent) ?: return
            val result = openReceivedFile(path, useHingePreference = true)
            if (result == ReceivedOpenResult.Opened || result == ReceivedOpenResult.Missing) {
                HingeFileTransferNotifier.cancelCompleted(this, path)
            }
            val message = if (result == ReceivedOpenResult.Authorize) {
                "允许 Hinge 安装未知应用，然后重新点击该文件通知。"
            } else result.message
            if (message.isNotEmpty()) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        } finally {
            finish()
        }
    }
}

internal const val DEFAULT_APPS_PREFS = "default_apps"

internal fun Activity.openReceivedWithSystem(path: String): ReceivedOpenResult =
    openReceivedFile(path, useHingePreference = false)

internal fun Activity.openReceivedFile(path: String, useHingePreference: Boolean): ReceivedOpenResult {
    val file = File(path)
    if (path.isBlank() || !file.isFile) return ReceivedOpenResult.Missing
    val apk = file.extension.equals("apk", true)
    if (apk && Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
        return try {
            startActivity(unknownAppsSettingsIntent(packageName))
            ReceivedOpenResult.Authorize
        } catch (_: ActivityNotFoundException) {
            ReceivedOpenResult.PermissionUnavailable
        } catch (_: SecurityException) {
            ReceivedOpenResult.PermissionUnavailable
        }
    }

    return try {
        val mimeType = HingeMimeDetector.fromName(file.name)
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val view = receivedFileViewIntent(uri, file.name, mimeType)
        if (useHingePreference && !apk) {
            view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val category = when {
                mimeType.startsWith("image/") -> "image"
                mimeType.startsWith("video/") -> "video"
                else -> "file"
            }
            val preferred = getSharedPreferences(DEFAULT_APPS_PREFS, Context.MODE_PRIVATE)
                .getString(category, null)?.takeIf { it.isNotBlank() }
            if (preferred != null) {
                for (action in listOf(Intent.ACTION_VIEW, Intent.ACTION_EDIT)) {
                    try {
                        startActivity(Intent(view).setAction(action).setPackage(preferred))
                        return ReceivedOpenResult.Opened
                    } catch (_: ActivityNotFoundException) {
                        // A removed or incompatible preference should fall back to the system resolver.
                    }
                }
            }
        }
        startActivity(view)
        ReceivedOpenResult.Opened
    } catch (_: ActivityNotFoundException) {
        ReceivedOpenResult.Failed
    } catch (_: SecurityException) {
        ReceivedOpenResult.Failed
    } catch (_: IllegalArgumentException) {
        ReceivedOpenResult.Failed
    }
}
