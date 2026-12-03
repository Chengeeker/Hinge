package com.hinge.office

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal const val RECEIVED_FILE_LOCATION = "文件位置"

internal enum class ReceivedOpenResult(val message: String) {
    Opened(""),
    Missing("文件已移动或删除。"),
    Authorize("允许 Hinge 安装未知应用，返回后再点「打开」。"),
    PermissionUnavailable("无法打开授权页面，请在系统设置中允许 Hinge 安装未知应用。"),
    Failed("系统无法打开此文件，请检查文件格式或可用应用。"),
}

internal fun unknownAppsSettingsIntent(packageName: String): Intent =
    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null))

internal fun receivedFileViewIntent(uri: Uri, name: String, mimeType: String): Intent =
    Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeType)
        clipData = ClipData.newRawUri(name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

internal fun receivedFolderEntries(target: File): List<File> = (target.parentFile?.listFiles() ?: arrayOf(target)).asList()
    .filter { it.isFile && (it == target || !it.name.startsWith('.') && !it.name.endsWith(".part")) }
    .sortedWith(compareBy<File> { it != target }.thenBy { it.name.lowercase() })

@Composable
internal fun ReceivedFileLocation(model: HingeModel, path: String) {
    val target = remember(path) { File(path) }
    var error by remember(path) { mutableStateOf("") }
    val entries by produceState<List<File>?>(null, path) {
        value = withContext(Dispatchers.IO) { receivedFolderEntries(target) }
    }
    LazyColumn(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            SelectionContainer { Text(target.parent.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (error.isNotEmpty()) item { Text(error, color = MaterialTheme.colorScheme.error) }
        if (entries == null) item { Text("正在读取目录…") }
        else if (entries?.contains(target) == false) item { Text("此文件已移动、删除或无法访问。") }
        items(entries.orEmpty(), key = { it.path }) { file ->
            val kind = remember(file) { receivedFileKind(file.name) }
            val open = { error = model.activity.openReceivedWithSystem(file.path).message }
            Entry(file.name, detail = if (file == target) "刚收到的文件 · ${kind.label}" else kind.label,
                onClick = if (file == target) null else open, trailing = {
                    if (file == target) TextButton(onClick = open) { Text("打开") }
                    else HIcon("Symbols.${kind.symbol}_rounded")
                })
        }
    }
}
