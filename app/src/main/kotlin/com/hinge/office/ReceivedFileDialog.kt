package com.hinge.office

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.window.DialogProperties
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

internal fun compactReceivedFolder(path: String): String {
    val parent = File(path).parent.orEmpty().replace('\\', '/')
    val prefixes = listOf("/storage/emulated/0/", "/sdcard/")
    for (prefix in prefixes) {
        if (parent.startsWith(prefix, ignoreCase = true)) {
            return parent.substring(prefix.length)
        }
    }
    return parent
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReceivedFileDialog(model: HingeModel, files: List<ReceivedFile>, history: () -> Unit) {
    val single = files.singleOrNull()
    val isSingle = single != null
    var failed by remember { mutableStateOf<Pair<String, String>?>(null) }
    val listState = rememberLazyListState()
    val seenIds = remember { mutableStateListOf<String>().apply { addAll(files.map { it.id }) } }
    var previousCount by remember { mutableIntStateOf(files.size) }

    LaunchedEffect(files.size, files.lastOrNull()?.id) {
        if (files.size > previousCount && files.isNotEmpty()) {
            listState.animateScrollToItem(files.lastIndex)
        }
        previousCount = files.size
        files.forEach { file ->
            if (file.id !in seenIds) seenIds.add(file.id)
        }
    }

    fun dismiss() = model.dismissReceivedFiles(files)
    fun open(file: ReceivedFile) {
        val result = model.activity.openReceivedWithSystem(file.path)
        if (result != ReceivedOpenResult.Opened) failed = file.id to result.message
        else {
            failed = null
            if (single != null) dismiss()
        }
    }

    BasicAlertDialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp, vertical = 24.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .hingeWindowTapFeedback(),
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .animateContentSize(
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                    ),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                AnimatedContent(
                    targetState = if (isSingle) "文件接收完成" else "已保存 ${files.size} 个文件",
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                    label = "receivedTitle",
                ) { title ->
                    Text(
                        title,
                        style = MaterialTheme.typography.headlineSmall,
                        color = AlertDialogDefaults.titleContentColor,
                    )
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(files, key = { it.id }) { file ->
                        val isNewArrival = file.id !in seenIds
                        var itemVisible by remember(file.id) { mutableStateOf(!isNewArrival) }
                        LaunchedEffect(file.id) {
                            if (!itemVisible) itemVisible = true
                        }
                        AnimatedVisibility(
                            visible = itemVisible,
                            enter = fadeIn(tween(220)) + androidx.compose.animation.slideInVertically(
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMediumLow,
                                ),
                                initialOffsetY = { it / 3 },
                            ),
                            exit = fadeOut(tween(140)),
                            modifier = Modifier.animateItem(
                                fadeInSpec = tween(220),
                                placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
                                fadeOutSpec = tween(150),
                            ),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(Modifier.weight(1f)) {
                                        ReceivedFileInfo(model, file, compact = !isSingle)
                                    }
                                    AnimatedVisibility(
                                        visible = !isSingle,
                                        enter = fadeIn(tween(180)) + expandHorizontally(),
                                        exit = fadeOut(tween(120)) + shrinkHorizontally(),
                                    ) {
                                        TextButton(
                                            onClick = { open(file) },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        ) {
                                            Text("打开", maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                                failed?.takeIf { it.first == file.id }?.let {
                                    Text(it.second, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HingeTonalButton(
                        onClick = {
                            if (isSingle) dismiss()
                            else {
                                dismiss()
                                history()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        AnimatedContent(
                            targetState = if (isSingle) "关闭" else "传输记录",
                            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(110)) },
                            label = "receivedSecondaryAction",
                        ) { label ->
                            Text(label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    HingeFilledButton(
                        onClick = {
                            if (single != null) open(single)
                            else dismiss()
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        AnimatedContent(
                            targetState = if (isSingle) "打开" else "完成",
                            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(110)) },
                            label = "receivedPrimaryAction",
                        ) { label ->
                            Text(label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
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
    val folderHint = remember(file.path) { compactReceivedFolder(file.path) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ReceivedFilePreview(kind, preview, compact)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(file.name, maxLines = if (compact) 2 else 3, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.titleMedium)
            val details = listOf(file.sender, formatBytes(file.bytes)).filter(String::isNotBlank)
            Text(details.joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            if (folderHint.isNotBlank()) {
                Text(folderHint, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ReceivedFilePreview(kind: ReceivedFileKind, preview: ImageBitmap?, compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val boxSize by animateDpAsState(if (compact) 56.dp else 76.dp, label = "previewSize")
    val (background, foreground) = when (kind) {
        ReceivedFileKind.PDF -> colors.errorContainer to colors.onErrorContainer
        ReceivedFileKind.SLIDES, ReceivedFileKind.AUDIO -> colors.tertiaryContainer to colors.onTertiaryContainer
        ReceivedFileKind.EXCEL, ReceivedFileKind.APK -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.primaryContainer to colors.onPrimaryContainer
    }
    Box(Modifier.size(boxSize).clip(RoundedCornerShape(16.dp)).background(background), contentAlignment = Alignment.Center) {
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
