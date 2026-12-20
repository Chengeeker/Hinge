package com.hinge.office

import android.content.Context
import android.media.MediaScannerConnection
import java.io.File

/** Index only the final path. Receipts describe the saved file and never wait for the system index. */
internal fun Context.indexReceivedFile(saved: File) {
    requestReceivedFileScan(saved) { path ->
        MediaScannerConnection.scanFile(applicationContext, arrayOf(path), null, null)
    }
}

internal fun requestReceivedFileScan(saved: File, scan: (String) -> Unit) {
    try {
        if (!saved.isFile || saved.isHidden) return
        var directory = saved.parentFile
        while (directory != null) {
            if (directory.isHidden || File(directory, ".nomedia").exists()) return
            directory = directory.parentFile
        }
        scan(saved.absolutePath)
    } catch (_: RuntimeException) {
        // Storage access or the scanner can disappear after a successful save.
    }
}
