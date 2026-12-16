package com.hinge.office

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkspaceNoteEditor(
    enabled: Boolean, creating: Boolean,
    title: String, onTitle: (String) -> Unit,
    notebook: String, notebooks: List<String>, onNotebook: (String) -> Unit,
    body: TextFieldValue, onBody: (TextFieldValue) -> Unit,
) {
    var preview by rememberSaveable { mutableStateOf(false) }
    var chooseBook by rememberSaveable { mutableStateOf(false) }
    val bodyFocus = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val editScroll = rememberScrollState()
    val previewScroll = rememberScrollState()
    val colors = MaterialTheme.colorScheme
    if (chooseBook) {
        NotebookPicker(notebook, notebooks, onDismiss = { chooseBook = false }) {
            onNotebook(it)
            chooseBook = false
        }
    }
    fun format(checklist: Boolean) {
        onBody(formatWorkspaceList(body, checklist))
        bodyFocus.requestFocus()
    }
    val tools: @Composable () -> Unit = {
        Surface(color = colors.surfaceContainerLow) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!preview) {
                        TextButton(onClick = { format(true) }, enabled = enabled) {
                            HIcon("Symbols.checklist_rounded")
                            Spacer(Modifier.width(4.dp))
                            Text("清单")
                        }
                        TextButton(onClick = { format(false) }, enabled = enabled) {
                            HIcon("Symbols.format_list_bulleted_rounded")
                            Spacer(Modifier.width(4.dp))
                            Text("列表")
                        }
                    }
                    val count = remember(body.text) { body.text.codePointCount(0, body.text.length) }
                    Text("$count 字", Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { focus.clearFocus(); preview = !preview }, enabled = enabled) {
                    HIcon(if (preview) "Symbols.edit_rounded" else "Symbols.visibility_rounded")
                    Spacer(Modifier.width(4.dp))
                    Text(if (preview) "编辑" else "预览")
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // In a short window the software keyboard can leave room for just the caret.
        val toolsScroll = maxHeight < 200.dp
        val minimumBodyHeight = maxOf(144.dp, maxHeight - 180.dp)
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(if (preview) previewScroll else editScroll)) {
                if (toolsScroll) tools()
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                    TextButton(
                        onClick = { focus.clearFocus(); chooseBook = true }, enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 4.dp),
                    ) {
                        HIcon("Symbols.folder_rounded", "笔记本", size = 20.dp)
                        Text(
                            notebook.ifBlank { "未分类" }, Modifier.weight(1f, fill = false).padding(horizontal = 6.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        HIcon("Symbols.expand_more_rounded", size = 20.dp)
                    }
                    if (preview) {
                        if (title.isNotBlank()) Text(title, style = MaterialTheme.typography.headlineSmall)
                        Spacer(Modifier.height(12.dp))
                        NotePreview(body.text, enabled) { lineIndex ->
                            onBody(body.copy(text = toggleWorkspaceCheck(body.text, lineIndex), composition = null))
                        }
                    } else {
                        WorkspaceTitleField(title, onTitle, tasks = false, enabled = enabled, autofocus = false) {
                            bodyFocus.requestFocus()
                        }
                        Spacer(Modifier.height(8.dp))
                        BasicTextField(
                            value = body, onValueChange = { onBody(continueWorkspaceList(body, it)) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = minimumBodyHeight).focusRequester(bodyFocus)
                                .semantics { contentDescription = "笔记正文" },
                            enabled = enabled,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            decorationBox = { input ->
                                Box {
                                    if (body.text.isEmpty()) Text(
                                        "写下此刻的想法…", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant,
                                    )
                                    input()
                                }
                            },
                        )
                    }
                }
            }
            if (!toolsScroll) tools()
        }
    }
    LaunchedEffect(Unit) { if (creating && !preview && enabled) bodyFocus.requestFocus() }
}

@Composable
private fun NotebookPicker(
    current: String, notebooks: List<String>, onDismiss: () -> Unit, choose: (String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(current) }
    HingeAlertDialog(
        onDismissRequest = onDismiss, title = { Text("笔记本") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                HingeTextField(
                    name, { name = it.replace('\n', ' ').replace('\r', ' ') }, Modifier.fillMaxWidth(),
                    label = { Text("笔记本名称") }, placeholder = { Text("输入新名称或从下方选择") }, maxLines = 1,
                )
                Spacer(Modifier.height(8.dp))
                (listOf("") + notebooks).distinct().forEach { book ->
                    Row(
                        Modifier.fillMaxWidth().clickable { choose(book) }.heightIn(min = 48.dp)
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(book.ifBlank { "未分类" }, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        if (book == current) HIcon("Symbols.check_rounded", "已选中", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { choose(name.trim()) }) { Text("确定") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun NotePreview(text: String, enabled: Boolean, onToggle: (Int) -> Unit) {
    if (text.isBlank()) {
        Text("暂无正文", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    // Keep consecutive prose in one selectable text layout, even in long pasted notes.
    val checks = remember(text) {
        text.lineSequence().mapIndexedNotNull { index, line ->
            workspaceCheckLine(line)?.let { index to it }
        }.toList()
    }
    val paragraphs = remember(text) {
        text.lineSequence().map { if (it.startsWith("- ")) "• " + it.drop(2) else it }.toList()
    }
    if (checks.isNotEmpty()) {
        Text(
            "已完成 ${checks.count { it.second.done }} / ${checks.size}",
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        )
    }
    SelectionContainer {
        Column {
            var start = 0
            checks.forEach { (index, check) ->
                if (start < index) {
                    Text(paragraphs.subList(start, index).joinToString("\n"), style = MaterialTheme.typography.bodyLarge)
                }
                Row(
                    Modifier.fillMaxWidth().toggleable(check.done, enabled, role = Role.Checkbox) { onToggle(index) }
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = check.done, enabled = enabled, onCheckedChange = null)
                    Text(
                        check.text, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge,
                        textDecoration = if (check.done) TextDecoration.LineThrough else null,
                        color = if (check.done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    )
                }
                start = index + 1
            }
            if (start < paragraphs.size) {
                Text(paragraphs.subList(start, paragraphs.size).joinToString("\n"), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

private const val CHECK_PREFIX = "- [ ] "
private const val BULLET_PREFIX = "- "

// Format whole selected lines. A second tap removes the same kind of list.
internal fun formatWorkspaceList(value: TextFieldValue, checklist: Boolean): TextFieldValue {
    val text = value.text
    val start = text.lastIndexOf('\n', value.selection.min - 1) + 1
    val last = maxOf(value.selection.min, value.selection.max - 1)
    val end = text.indexOf('\n', last).let { if (it < 0) text.length else it }
    val lines = text.substring(start, end).split('\n')
    val prefix = if (checklist) CHECK_PREFIX else BULLET_PREFIX
    val markers = lines.map {
        when {
            it.startsWith(CHECK_PREFIX) || it.startsWith("- [x] ", ignoreCase = true) -> it.take(CHECK_PREFIX.length)
            it.startsWith(BULLET_PREFIX) -> BULLET_PREFIX
            else -> ""
        }
    }
    val remove = markers.all { it.length == prefix.length }
    val result = lines.mapIndexed { index, line ->
        val marker = markers[index]
        when {
            remove -> line.drop(marker.length)
            marker.length == prefix.length -> line
            else -> prefix + line.drop(marker.length)
        }
    }.joinToString("\n")
    val delta = result.length - (end - start)
    val selection = if (value.selection.collapsed) {
        TextRange((value.selection.start + delta).coerceIn(start, start + result.length))
    } else TextRange(start, start + result.length)
    return TextFieldValue(text.replaceRange(start, end, result), selection)
}

// Continue only a single Return at the end of an item. Pasting and splitting text stay literal.
internal fun continueWorkspaceList(old: TextFieldValue, next: TextFieldValue): TextFieldValue {
    val cursor = old.selection.start
    if (!old.selection.collapsed || next.text.length != old.text.length + 1 ||
        next.text.getOrNull(cursor) != '\n' || next.selection != TextRange(cursor + 1) ||
        (cursor < old.text.length && old.text[cursor] != '\n')
    ) return next
    val start = old.text.lastIndexOf('\n', cursor - 1) + 1
    val line = old.text.substring(start, cursor)
    val prefix = when {
        line.startsWith(CHECK_PREFIX) || line.startsWith("- [x] ", ignoreCase = true) -> CHECK_PREFIX
        line.startsWith(BULLET_PREFIX) -> BULLET_PREFIX
        else -> return next
    }
    if (line.drop(prefix.length).isBlank()) {
        return TextFieldValue(old.text.removeRange(start, cursor), TextRange(start))
    }
    return TextFieldValue(next.text.replaceRange(cursor + 1, cursor + 1, prefix), TextRange(cursor + 1 + prefix.length))
}
