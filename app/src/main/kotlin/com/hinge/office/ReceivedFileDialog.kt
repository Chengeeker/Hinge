package com.hinge.office

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal data class ReceivedFile(val id: String, val path: String, val name: String, val bytes: Long)

internal enum class ReceivedFileKind(val symbol: String, val label: String) {
    APK("android", "APK"), IMAGE("image", "图片"), VIDEO("movie", "视频"),
    WORD("description", "Word"), EXCEL("table_chart", "Excel"), PDF("picture_as_pdf", "PDF"),
    SLIDES("slideshow", "PPT"), ARCHIVE("folder_zip", "压缩包"), AUDIO("audio_file", "音频"),
    TEXT("article", "文本"), CODE("code", "代码"), OTHER("insert_drive_file", "文件"),
}

internal fun receivedFileKind(name: String): ReceivedFileKind = when (File(name).extension.lowercase()) {
    "apk" -> ReceivedFileKind.APK
    "doc", "docx", "docm", "dot", "dotx", "odt", "rtf" -> ReceivedFileKind.WORD
    "xls", "xlsx", "xlsm", "xlt", "xltx", "ods", "csv", "tsv" -> ReceivedFileKind.EXCEL
    "pdf" -> ReceivedFileKind.PDF
    "ppt", "pptx", "pptm", "pps", "ppsx", "odp" -> ReceivedFileKind.SLIDES
    "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> ReceivedFileKind.ARCHIVE
    "txt", "md", "log" -> ReceivedFileKind.TEXT
    "json", "xml", "html", "htm", "js", "ts", "py", "kt", "java", "css", "yaml", "yml" -> ReceivedFileKind.CODE
    else -> when (HingeMimeDetector.fromName(name).substringBefore('/')) {
        "image" -> ReceivedFileKind.IMAGE
        "video" -> ReceivedFileKind.VIDEO
        "audio" -> ReceivedFileKind.AUDIO
        else -> ReceivedFileKind.OTHER
    }
}

internal fun receivedFilePrompt(record: Map<String, Any?>, liveForeground: Boolean): ReceivedFile? {
    if (!liveForeground || record.text("direction") != "receive" || record.text("status") != "completed") return null
    val id = record.text("id")
    val path = record.text("localFilePath")
    if (id.isBlank() || path.isBlank()) return null
    return ReceivedFile(id, path, record.text("fileName").ifBlank { File(path).name }, record.number("totalBytes"))
}

@Suppress("DEPRECATION")
@Composable
internal fun ReceivedFileDialog(model: HingeModel, file: ReceivedFile) {
    val activity = model.activity
    var error by remember(file) { mutableStateOf("") }
    val kind = remember(file) { receivedFileKind(file.name) }
    val preview by produceState<ImageBitmap?>(null, file) {
        value = null
        value = withContext(Dispatchers.IO) {
            runCatching {
                when (kind) {
                    ReceivedFileKind.APK -> {
                        val manager = activity.packageManager
                        val info = manager.getPackageArchiveInfo(file.path, 0)?.applicationInfo ?: return@runCatching null
                        info.sourceDir = file.path
                        info.publicSourceDir = file.path
                        info.loadIcon(manager).toBitmap(128, 128)
                    }
                    ReceivedFileKind.IMAGE -> imageThumbnail(File(file.path))
                    ReceivedFileKind.VIDEO -> videoThumbnail(file.path)
                    else -> null
                }?.asImageBitmap()
            }.getOrNull()
        }
    }
    fun dismiss() = model.dismissReceivedFile(file)
    HingeAlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("文件接收完成") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ReceivedFilePreview(kind, preview)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(file.name, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        Text(formatBytes(file.bytes), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = ::dismiss) { Text("取消") }
                TextButton(onClick = {
                    if (activity.openReceivedDirectory(file.path)) dismiss()
                    else error = "无法定位目录。文件位于 ${File(file.path).parent.orEmpty()}"
                }) { Text("查看") }
            }
        },
        confirmButton = {
            HingeFilledButton(onClick = {
                if (activity.openReceivedWithSystem(file.path)) dismiss()
                else error = "文件已移动，或系统没有可用的打开方式。"
            }) { Text("打开") }
        },
    )
}

@Composable
private fun ReceivedFilePreview(kind: ReceivedFileKind, preview: ImageBitmap?) {
    val colors = MaterialTheme.colorScheme
    val (background, foreground) = when (kind) {
        ReceivedFileKind.PDF -> colors.errorContainer to colors.onErrorContainer
        ReceivedFileKind.SLIDES, ReceivedFileKind.AUDIO -> colors.tertiaryContainer to colors.onTertiaryContainer
        ReceivedFileKind.EXCEL, ReceivedFileKind.APK -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.primaryContainer to colors.onPrimaryContainer
    }
    Box(Modifier.size(76.dp).clip(RoundedCornerShape(16.dp)).background(background), contentAlignment = Alignment.Center) {
        if (preview != null) {
            Image(preview, contentDescription = if (kind == ReceivedFileKind.VIDEO) "视频封面" else null,
                modifier = if (kind == ReceivedFileKind.APK) Modifier.size(48.dp) else Modifier.fillMaxSize(),
                contentScale = if (kind == ReceivedFileKind.APK) ContentScale.Fit else ContentScale.Crop)
            if (kind == ReceivedFileKind.VIDEO) {
                Surface(shape = CircleShape, color = colors.inverseSurface) {
                    Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                        HIcon("Symbols.play_arrow_rounded", size = 24.dp, color = colors.inverseOnSurface, filled = true)
                    }
                }
            }
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                HIcon("Symbols.${kind.symbol}_rounded", size = 25.dp, color = foreground)
                Text(kind.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall, color = foreground)
            }
        }
    }
}

private fun imageThumbnail(file: File): Bitmap? {
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val scale = 256.0 / maxOf(info.size.width, info.size.height, 256)
            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                (info.size.height * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 256) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    return BitmapFactory.decodeFile(file.path, options)
}

private fun videoThumbnail(path: String): Bitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(path)
        if (Build.VERSION.SDK_INT >= 27) {
            retriever.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 256)
        } else {
            // shortcut: older Android decodes a full frame, so large videos use the type icon there.
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toLongOrNull() ?: return null
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toLongOrNull() ?: return null
            if (width !in 1L..4096L || height !in 1L..4096L || width * height > 2_100_000) return null
            val frame = retriever.frameAtTime ?: return null
            val scale = 256.0 / maxOf(frame.width, frame.height, 256)
            val scaled = Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1),
                (frame.height * scale).toInt().coerceAtLeast(1), true)
            if (scaled !== frame) frame.recycle()
            scaled
        }
    } finally {
        retriever.release()
    }
}
