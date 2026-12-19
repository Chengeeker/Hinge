package com.hinge.office

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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

internal data class ReceivedFile(
    val id: String, val path: String, val name: String, val bytes: Long,
    val sender: String = "", val group: String = "",
)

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
    val group = if (record.text("batchId").isNotBlank() && record.text("deviceId").isNotBlank())
        record.transferGroup() else ""
    return ReceivedFile(id, path, record.text("fileName").ifBlank { File(path).name }, record.number("totalBytes"),
        record.text("deviceName"), group)
}

@Composable
internal fun ReceivedFileDialog(model: HingeModel, files: List<ReceivedFile>, history: () -> Unit) {
    val single = files.singleOrNull()
    var failed by remember { mutableStateOf<Pair<String, String>?>(null) }
    fun dismiss() = model.dismissReceivedFiles(files)
    fun locate(file: ReceivedFile) {
        model.receivedLocation = file.path
        dismiss()
    }
    fun open(file: ReceivedFile) {
        val result = model.activity.openReceivedWithSystem(file.path)
        if (result != ReceivedOpenResult.Opened) failed = file.id to result.message
        else {
            failed = null
            if (single != null) dismiss()
        }
    }
    HingeAlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(if (single != null) "文件接收完成" else "已保存 ${files.size} 个文件") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 384.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(files, key = { it.id }) { file ->
                    Column {
                        ReceivedFileInfo(model, file, compact = single == null)
                        failed?.takeIf { it.first == file.id }?.let { Text(it.second, color = MaterialTheme.colorScheme.error) }
                        if (single == null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { locate(file) }) { Text("查看位置") }
                            TextButton(onClick = { open(file) }) { Text("打开") }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (single == null) TextButton(onClick = { dismiss(); history() }) { Text("传输记录") }
            else Row {
                TextButton(onClick = ::dismiss) { Text("关闭") }
                TextButton(onClick = { locate(single) }) { Text("查看位置") }
            }
        },
        confirmButton = {
            if (single == null) HingeFilledButton(onClick = ::dismiss) { Text("完成") }
            else HingeFilledButton(onClick = { open(single) }) { Text("打开") }
        },
    )
}

@Suppress("DEPRECATION")
@Composable
private fun ReceivedFileInfo(model: HingeModel, file: ReceivedFile, compact: Boolean) {
    val activity = model.activity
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
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ReceivedFilePreview(kind, preview, compact)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(file.name, maxLines = 3, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleMedium)
            val details = listOf(file.sender, formatBytes(file.bytes)).filter(String::isNotBlank)
            Text(details.joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
            if (compact) Text(File(file.path).parent.orEmpty(), maxLines = 2, overflow = TextOverflow.MiddleEllipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ReceivedFilePreview(kind: ReceivedFileKind, preview: ImageBitmap?, compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val (background, foreground) = when (kind) {
        ReceivedFileKind.PDF -> colors.errorContainer to colors.onErrorContainer
        ReceivedFileKind.SLIDES, ReceivedFileKind.AUDIO -> colors.tertiaryContainer to colors.onTertiaryContainer
        ReceivedFileKind.EXCEL, ReceivedFileKind.APK -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.primaryContainer to colors.onPrimaryContainer
    }
    Box(Modifier.size(if (compact) 56.dp else 76.dp).clip(RoundedCornerShape(16.dp)).background(background), contentAlignment = Alignment.Center) {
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
