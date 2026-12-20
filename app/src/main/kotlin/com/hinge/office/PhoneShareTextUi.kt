package com.hinge.office

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import java.io.DataInputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PhoneSendTextButton(model: HingeModel) {
    PhoneTextComposer(busy = model.phone.active || PhoneTileSession.busy) { text ->
        model.phone.prepare(emptyList(), text, external = false)
    }
}

@Composable
internal fun PhoneTextComposer(busy: Boolean, send: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    TextButton(onClick = { editing = true }, enabled = !busy) { Text("发送文字") }
    if (!editing) return

    // Keep drafts local to this dialog. Never read the clipboard or persist the user's text.
    var draft by remember { mutableStateOf("") }
    HingeAlertDialog(onDismissRequest = { editing = false }, dismissOnClickOutside = draft.isEmpty(),
        title = { Text("发送文字") },
        text = {
            HingeTextField(draft, { draft = it }, Modifier.fillMaxWidth(), autofocus = true,
                minLines = 3, maxLines = 8, label = { Text("文字内容") },
                supportingText = { Text(if (busy) "请先完成当前传输" else "下一步选择接收设备") },
                trailingIcon = {
                    if (draft.isNotEmpty()) {
                        IconButton(onClick = { draft = "" }) { HIcon("Symbols.close_rounded", "清空文字") }
                    }
                })
        },
        confirmButton = {
            HingeFilledButton(onClick = {
                if (editing && !busy && draft.isNotBlank()) {
                    editing = false
                    send(draft)
                }
            }, enabled = !busy && draft.isNotBlank()) { Text("发送") }
        },
        dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })
}

private const val COPY_LIMIT = 32 * 1024

internal fun phoneTextSize(file: File): Int {
    if (!file.extension.equals("txt", ignoreCase = true)) return 0
    return try {
        val length = if (file.isFile) file.length() else 0L
        if (length in 1L..COPY_LIMIT.toLong()) length.toInt() else 0
    } catch (_: SecurityException) { 0 }
}

// The file may have changed since the result sheet appeared. Never read an unbounded payload.
internal fun readPhoneText(file: File, size: Int): String {
    require(size in 1..COPY_LIMIT && phoneTextSize(file) == size)
    val bytes = ByteArray(size)
    DataInputStream(file.inputStream()).use {
        it.readFully(bytes)
        require(it.read() == -1)
    }
    val value = bytes.decodeToString(throwOnInvalidSequence = true)
    require('\u0000' !in value)
    return value
}

@Composable
internal fun PhoneCopyTextButton(file: File) {
    if (!file.extension.equals("txt", ignoreCase = true)) return
    // Do not return from a Compose key block. Some Kotlin/D8 versions
    // otherwise leave a non-local return marker in the generated class.
    key(file) { CopyReceivedText(file) }
}

@Composable
private fun CopyReceivedText(file: File) {
    val size by produceState(0, file) { value = withContext(Dispatchers.IO) { phoneTextSize(file) } }
    if (size == 0) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var copying by remember { mutableStateOf(false) }
    TextButton(enabled = !copying, modifier = Modifier.semantics {
        contentDescription = "复制「" + file.name + "」的文字"
    }, onClick = {
        if (!copying) scope.launch {
            copying = true
            try {
                val value = withContext(Dispatchers.IO) { readPhoneText(file, size) }
                val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
                clipboard.setPrimaryClip(ClipData.newPlainText("Hinge", value))
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, "无法复制文字，请打开文件查看", Toast.LENGTH_LONG).show()
            } finally {
                copying = false
            }
        }
    }) { Text(if (copying) "正在复制…" else "复制文字") }
}
