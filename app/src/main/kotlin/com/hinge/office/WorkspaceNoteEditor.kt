package com.hinge.office

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceNoteEditor(
    enabled: Boolean, creating: Boolean,
    title: String, onTitle: (String) -> Unit,
    notebook: String, notebooks: List<String>, onNotebook: (String) -> Unit,
    body: TextFieldValue, onBody: (TextFieldValue) -> Unit,
) {
    val context = LocalContext.current
    var preview by rememberSaveable { mutableStateOf(false) }
    var chooseBook by rememberSaveable { mutableStateOf(false) }
    var showFormatSheet by rememberSaveable { mutableStateOf(false) }
    var showLinkDialog by rememberSaveable { mutableStateOf(false) }
    var showTemplates by rememberSaveable { mutableStateOf(false) }

    // Lightweight undo/redo history for body edits (up to 40 snapshots).
    val undoStack = remember { mutableStateListOf<TextFieldValue>() }
    val redoStack = remember { mutableStateListOf<TextFieldValue>() }
    var applyingHistory by remember { mutableStateOf(false) }
    var lastRecordedText by remember { mutableStateOf(body.text) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        if (uri != null) {
            runCatching {
                val md = buildString {
                    if (title.isNotBlank()) { append("# ").append(title.trim()).append("\n\n") }
                    append(body.text)
                }
                context.contentResolver.openOutputStream(uri)?.use { it.write(md.toByteArray(Charsets.UTF_8)) }
            }
        }
    }

    fun pushBody(next: TextFieldValue) {
        if (!applyingHistory && next.text != body.text) {
            if (undoStack.size >= 40) undoStack.removeAt(0)
            undoStack.add(body)
            redoStack.clear()
            lastRecordedText = next.text
        }
        onBody(next)
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        applyingHistory = true
        try {
            val prev = undoStack.removeAt(undoStack.lastIndex)
            redoStack.add(body)
            lastRecordedText = prev.text
            onBody(prev)
        } finally {
            applyingHistory = false
        }
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        applyingHistory = true
        try {
            val next = redoStack.removeAt(redoStack.lastIndex)
            undoStack.add(body)
            lastRecordedText = next.text
            onBody(next)
        } finally {
            applyingHistory = false
        }
    }

    val bodyFocus = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val editScroll = rememberScrollState()
    val previewScroll = rememberScrollState()
    val colors = MaterialTheme.colorScheme

    fun applyFormat(transform: (TextFieldValue) -> TextFieldValue) {
        pushBody(transform(body))
        bodyFocus.requestFocus()
    }

    fun format(checklist: Boolean) = applyFormat { formatWorkspaceList(it, checklist) }

    fun copyFullText() {
        val text = buildString {
            if (title.isNotBlank()) append(title.trim()).append("\n\n")
            append(body.text)
        }
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.setPrimaryClip(ClipData.newPlainText("Hinge 笔记", text))
    }

    fun shareNote() {
        val text = buildString {
            if (title.isNotBlank()) append(title.trim()).append("\n\n")
            append(body.text)
        }
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                if (title.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, title.trim())
            }
            context.startActivity(Intent.createChooser(send, "分享笔记"))
        }
    }

    if (chooseBook) {
        NotebookPicker(notebook, notebooks, onDismiss = { chooseBook = false }) {
            onNotebook(it)
            chooseBook = false
        }
    }
    if (showLinkDialog) {
        NoteLinkDialog(
            onDismiss = { showLinkDialog = false },
            onInsert = { label, url ->
                showLinkDialog = false
                val safeLabel = label.trim().ifEmpty { url.trim() }
                applyFormat { v ->
                    val snippet = "[$safeLabel](${url.trim()})"
                    TextFieldValue(
                        v.text.replaceRange(v.selection.min, v.selection.max, snippet),
                        TextRange(v.selection.min + snippet.length),
                    )
                }
            },
        )
    }
    if (showTemplates) {
        NoteTemplateSheet(
            onDismiss = { showTemplates = false },
            onSelect = { tpl ->
                showTemplates = false
                if (title.isBlank()) onTitle(tpl.title)
                pushBody(
                    if (body.text.isBlank()) TextFieldValue(tpl.body, TextRange(tpl.body.length))
                    else insertNoteBlock(body, "\n" + tpl.body),
                )
            },
        )
    }
    if (showFormatSheet) {
        NoteFormatSheet(
            onDismiss = { showFormatSheet = false },
            onHeading = { level ->
                showFormatSheet = false
                val prefix = "#".repeat(level) + " "
                applyFormat { toggleNoteLinePrefix(it, prefix, Regex("""^#{1,3}[ \t]+""")) }
            },
            onInline = { prefix, suffix, placeholder ->
                showFormatSheet = false
                applyFormat { wrapNoteSelection(it, prefix, suffix, placeholder) }
            },
            onQuote = {
                showFormatSheet = false
                applyFormat { toggleNoteLinePrefix(it, "> ") }
            },
            onCodeBlock = {
                showFormatSheet = false
                applyFormat { insertNoteBlock(it, "```\n\n```", caretOffsetFromStart = 4) }
            },
            onDivider = {
                showFormatSheet = false
                applyFormat { insertNoteBlock(it, "\n---\n") }
            },
            onLink = {
                showFormatSheet = false
                showLinkDialog = true
            },
            onTimestamp = {
                showFormatSheet = false
                val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                applyFormat { v ->
                    TextFieldValue(
                        v.text.replaceRange(v.selection.min, v.selection.max, stamp),
                        TextRange(v.selection.min + stamp.length),
                    )
                }
            },
            onTemplate = {
                showFormatSheet = false
                showTemplates = true
            },
            onCopy = {
                showFormatSheet = false
                copyFullText()
            },
            onShare = {
                showFormatSheet = false
                shareNote()
            },
            onExport = {
                showFormatSheet = false
                val safeName = title.trim().ifEmpty { "note" }.replace(Regex("""[\\/:*?"<>|]"""), "_")
                exportLauncher.launch("$safeName.md")
            },
        )
    }

    // Balanced single-row bottom dock: crisp primary tools + "Aa" format sheet + pinned Preview toggle.
    val tools: @Composable () -> Unit = {
        Surface(color = colors.surfaceContainerLow, tonalElevation = 1.dp) {
            Row(
                Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!preview) {
                        IconButton(onClick = ::undo, enabled = enabled && undoStack.isNotEmpty(), modifier = Modifier.size(40.dp)) {
                            HIcon("Symbols.undo_rounded", "撤销", size = 20.dp)
                        }
                        IconButton(onClick = ::redo, enabled = enabled && redoStack.isNotEmpty(), modifier = Modifier.size(40.dp)) {
                            HIcon("Symbols.redo_rounded", "重做", size = 20.dp)
                        }
                        VerticalDivider(Modifier.height(18.dp).padding(horizontal = 2.dp))
                        TextButton(
                            onClick = { focus.clearFocus(); showFormatSheet = true },
                            enabled = enabled,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Text("Aa", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                        }
                        TextButton(
                            onClick = { format(true) },
                            enabled = enabled,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            HIcon("Symbols.checklist_rounded", size = 18.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("清单")
                        }
                        TextButton(
                            onClick = { format(false) },
                            enabled = enabled,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            HIcon("Symbols.format_list_bulleted_rounded", size = 18.dp)
                            Spacer(Modifier.width(4.dp))
                            Text("列表")
                        }
                        IconButton(onClick = { applyFormat(::formatNoteOrderedList) }, enabled = enabled, modifier = Modifier.size(40.dp)) {
                            HIcon("Symbols.format_list_numbered_rounded", "有序列表", size = 20.dp)
                        }
                        IconButton(onClick = { applyFormat { indentNoteLines(it, outdent = true) } }, enabled = enabled, modifier = Modifier.size(40.dp)) {
                            HIcon("Symbols.format_indent_decrease_rounded", "减少缩进", size = 20.dp)
                        }
                        IconButton(onClick = { applyFormat { indentNoteLines(it, outdent = false) } }, enabled = enabled, modifier = Modifier.size(40.dp)) {
                            HIcon("Symbols.format_indent_increase_rounded", "增加缩进", size = 20.dp)
                        }
                    } else {
                        val count = remember(body.text) { body.text.codePointCount(0, body.text.length) }
                        val mins = ((count + 399) / 400).coerceAtLeast(1)
                        Text(
                            "$count 字 · 约 $mins 分钟阅读",
                            Modifier.padding(horizontal = 10.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        IconButton(onClick = ::copyFullText, modifier = Modifier.size(40.dp)) {
                            HIcon("Symbols.content_copy_rounded", "复制全文", size = 18.dp)
                        }
                        IconButton(onClick = ::shareNote, modifier = Modifier.size(40.dp)) {
                            HIcon("Symbols.share_rounded", "分享", size = 18.dp)
                        }
                    }
                }
                VerticalDivider(Modifier.height(18.dp).padding(horizontal = 2.dp))
                TextButton(
                    onClick = { focus.clearFocus(); preview = !preview },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    HIcon(if (preview) "Symbols.edit_rounded" else "Symbols.visibility_rounded", size = 18.dp)
                    Spacer(Modifier.width(4.dp))
                    Text(if (preview) "编辑" else "预览")
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val toolsScroll = maxHeight < 200.dp
        val minimumBodyHeight = maxOf(144.dp, maxHeight - 196.dp)
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(if (preview) previewScroll else editScroll)) {
                if (toolsScroll) tools()
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        TextButton(
                            onClick = { focus.clearFocus(); chooseBook = true }, enabled = enabled,
                            contentPadding = PaddingValues(horizontal = 4.dp),
                        ) {
                            HIcon("Symbols.folder_rounded", "笔记本", size = 18.dp)
                            Text(
                                workspaceBookLabel(notebook), Modifier.weight(1f, fill = false).padding(horizontal = 6.dp),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            HIcon("Symbols.expand_more_rounded", size = 18.dp)
                        }
                        Spacer(Modifier.weight(1f))
                        val count = remember(body.text) { body.text.codePointCount(0, body.text.length) }
                        if (!preview && count > 0) {
                            Text("$count 字", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        }
                    }
                    if (preview) {
                        if (title.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(title, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold))
                        }
                        Spacer(Modifier.height(14.dp))
                        NotePreview(body.text, enabled, onCopyCode = { code ->
                            (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                                ?.setPrimaryClip(ClipData.newPlainText("代码", code))
                        }) { lineIndex ->
                            pushBody(body.copy(text = toggleWorkspaceCheck(body.text, lineIndex), composition = null))
                        }
                        Spacer(Modifier.height(24.dp))
                    } else {
                        WorkspaceTitleField(title, onTitle, tasks = false, enabled = enabled, autofocus = false) {
                            bodyFocus.requestFocus()
                        }
                        // Graceful starter templates only when creating a blank note.
                        if (creating && body.text.isBlank()) {
                            Row(
                                Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp).horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                workspaceNoteTemplates.forEach { tpl ->
                                    AssistChip(
                                        onClick = {
                                            if (title.isBlank()) onTitle(tpl.title)
                                            pushBody(TextFieldValue(tpl.body, TextRange(tpl.body.length)))
                                            bodyFocus.requestFocus()
                                        },
                                        label = { Text(tpl.label, style = MaterialTheme.typography.labelMedium) },
                                    )
                                }
                            }
                        } else {
                            Spacer(Modifier.height(8.dp))
                        }
                        BasicTextField(
                            value = body,
                            onValueChange = { incoming ->
                                val processed = continueNoteMarkdown(body, incoming)
                                if (processed.text != lastRecordedText) {
                                    if (undoStack.size >= 40) undoStack.removeAt(0)
                                    undoStack.add(body)
                                    redoStack.clear()
                                    lastRecordedText = processed.text
                                }
                                onBody(processed)
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = minimumBodyHeight).focusRequester(bodyFocus)
                                .semantics { contentDescription = "笔记正文" },
                            enabled = enabled,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = colors.onSurface,
                                lineHeight = MaterialTheme.typography.bodyLarge.fontSize * 1.5f,
                            ),
                            cursorBrush = SolidColor(colors.primary),
                            decorationBox = { input ->
                                Box {
                                    if (body.text.isEmpty()) Text(
                                        "写下此刻的想法… 支持 Markdown 与 #标签",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = colors.onSurfaceVariant,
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun NoteFormatSheet(
    onDismiss: () -> Unit,
    onHeading: (Int) -> Unit,
    onInline: (String, String, String) -> Unit,
    onQuote: () -> Unit,
    onCodeBlock: () -> Unit,
    onDivider: () -> Unit,
    onLink: () -> Unit,
    onTimestamp: () -> Unit,
    onTemplate: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onExport: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier.fillMaxWidth().hingeWindowTapFeedback().navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("格式与工具", style = MaterialTheme.typography.titleLarge)

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("标题", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf(1 to "H1 大标题", 2 to "H2 副标题", 3 to "H3 小标题").forEach { (lvl, label) ->
                        FilledTonalButton(onClick = { onHeading(lvl) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)) {
                            Text(label, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("文字样式", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = { onInline("**", "**", "加粗文字") }, label = { Text("B 粗体", fontWeight = FontWeight.Bold) })
                    AssistChip(onClick = { onInline("*", "*", "斜体文字") }, label = { Text("I 斜体", fontStyle = FontStyle.Italic) })
                    AssistChip(onClick = { onInline("~~", "~~", "删除文字") }, label = { Text("S 删除线", textDecoration = TextDecoration.LineThrough) })
                    AssistChip(onClick = { onInline("==", "==", "重点") }, label = { Text("高亮") })
                    AssistChip(onClick = { onInline("`", "`", "code") }, label = { Text("</>", fontFamily = FontFamily.Monospace) })
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("插入块与快捷内容", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = onQuote, label = { Text("引用") })
                    AssistChip(onClick = onCodeBlock, label = { Text("代码块") })
                    AssistChip(onClick = onDivider, label = { Text("分割线") })
                    AssistChip(onClick = onLink, label = { Text("链接") })
                    AssistChip(onClick = onTimestamp, label = { Text("时间戳") })
                    AssistChip(onClick = onTemplate, label = { Text("插入模板") })
                }
            }

            HorizontalDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                HingeOutlinedButton(onClick = onCopy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) { Text("复制全文", maxLines = 1) }
                HingeOutlinedButton(onClick = onShare, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) { Text("分享", maxLines = 1) }
                HingeOutlinedButton(onClick = onExport, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) { Text("导出 .md", maxLines = 1) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoteTemplateSheet(onDismiss: () -> Unit, onSelect: (NoteTemplate) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().hingeWindowTapFeedback().navigationBarsPadding()
                .padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("选择模板", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 8.dp))
            workspaceNoteTemplates.forEach { tpl ->
                Surface(
                    onClick = { onSelect(tpl) },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                ) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(tpl.title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        Text(tpl.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun NoteLinkDialog(onDismiss: () -> Unit, onInsert: (String, String) -> Unit) {
    var label by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("https://") }
    HingeAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("插入链接") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HingeTextField(label, { label = it }, Modifier.fillMaxWidth(), label = { Text("显示文字（可选）") }, maxLines = 1)
                HingeTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("链接地址") }, maxLines = 1)
            }
        },
        confirmButton = {
            HingeFilledButton(enabled = url.isNotBlank(), onClick = { onInsert(label, url) }) { Text("插入") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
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
                        Text(workspaceBookLabel(book), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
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
private fun NotePreview(
    text: String,
    enabled: Boolean,
    onCopyCode: (String) -> Unit = {},
    onToggle: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    if (text.isBlank()) {
        Text("暂无正文", color = colors.onSurfaceVariant)
        return
    }
    val blocks = remember(text) { parseNoteBlocks(text) }
    val checks = remember(blocks) { blocks.filterIsInstance<NoteBlock.CheckItem>() }
    if (checks.isNotEmpty()) {
        val done = checks.count { it.done }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("已完成 $done / ${checks.size}", style = MaterialTheme.typography.labelLarge, color = colors.primary)
            HingeLinearProgressIndicator(
                progress = { done.toFloat() / checks.size.coerceAtLeast(1) },
                modifier = Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)),
            )
        }
    }
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is NoteBlock.Heading -> {
                        val style = when (block.level) {
                            1 -> MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
                            2 -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)
                            else -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(if (block.level == 1) 8.dp else 4.dp))
                        Text(renderInlineMarkdown(block.text, colors), style = style)
                    }
                    is NoteBlock.Paragraph -> Text(
                        renderInlineMarkdown(block.text, colors),
                        style = MaterialTheme.typography.bodyLarge.copy(lineHeight = MaterialTheme.typography.bodyLarge.fontSize * 1.55f),
                    )
                    is NoteBlock.CheckItem -> Row(
                        Modifier.fillMaxWidth()
                            .padding(start = (block.indent * 18).dp)
                            .toggleable(block.done, enabled, role = Role.Checkbox) { onToggle(block.lineIndex) }
                            .heightIn(min = 44.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = block.done, enabled = enabled, onCheckedChange = null)
                        Text(
                            renderInlineMarkdown(block.text, colors),
                            Modifier.padding(start = 10.dp).weight(1f),
                            style = MaterialTheme.typography.bodyLarge,
                            textDecoration = if (block.done) TextDecoration.LineThrough else null,
                            color = if (block.done) colors.onSurfaceVariant else colors.onSurface,
                        )
                    }
                    is NoteBlock.BulletItem -> Row(
                        Modifier.fillMaxWidth().padding(start = (block.indent * 18 + 6).dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(if (block.indent > 0) "◦" else "•", Modifier.width(18.dp), style = MaterialTheme.typography.bodyLarge, color = colors.primary)
                        Text(renderInlineMarkdown(block.text, colors), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    }
                    is NoteBlock.OrderedItem -> Row(
                        Modifier.fillMaxWidth().padding(start = (block.indent * 18 + 2).dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text("${block.number}.", Modifier.widthIn(min = 24.dp).padding(end = 4.dp), style = MaterialTheme.typography.bodyLarge, color = colors.primary)
                        Text(renderInlineMarkdown(block.text, colors), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    }
                    is NoteBlock.Quote -> Surface(
                        color = colors.surfaceContainerLow,
                        shape = RoundedCornerShape(topEnd = 10.dp, bottomEnd = 10.dp),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    ) {
                        Row(Modifier.height(IntrinsicSize.Min)) {
                            Box(Modifier.width(4.dp).fillMaxHeight().background(colors.primary))
                            Text(
                                renderInlineMarkdown(block.text, colors),
                                Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                    is NoteBlock.CodeBlock -> Surface(
                        color = colors.surfaceContainerHigh,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        Column {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    block.language.ifBlank { "code" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { onCopyCode(block.code) }, modifier = Modifier.size(32.dp)) {
                                    HIcon("Symbols.content_copy_rounded", "复制代码", size = 16.dp)
                                }
                            }
                            Text(
                                block.code,
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            )
                        }
                    }
                    is NoteBlock.Table -> Box(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                    ) {
                        Column(Modifier.border(1.dp, colors.outlineVariant, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp))) {
                            Row(Modifier.background(colors.surfaceContainerHigh)) {
                                block.headers.forEach { cell ->
                                    Text(
                                        renderInlineMarkdown(cell, colors),
                                        Modifier.widthIn(min = 84.dp, max = 220.dp).padding(horizontal = 10.dp, vertical = 8.dp),
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                }
                            }
                            block.rows.forEach { r ->
                                HorizontalDivider(color = colors.outlineVariant)
                                Row {
                                    block.headers.indices.forEach { idx ->
                                        Text(
                                            renderInlineMarkdown(r.getOrElse(idx) { "" }, colors),
                                            Modifier.widthIn(min = 84.dp, max = 220.dp).padding(horizontal = 10.dp, vertical = 8.dp),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    NoteBlock.Divider -> HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.outlineVariant)
                }
            }
        }
    }
}

private val inlineTokenRegex = Regex(
    """\[([^\]]+)]\((https?://[^)\s]+)\)|\*\*([^*]+)\*\*|~~([^~]+)~~|==([^=]+)==|`([^`]+)`|(?<!\*)\*([^*]+)\*(?!\*)|((?:^|[\s，。；！？、])#[\p{L}\p{N}_-]{1,24})""",
)

private fun renderInlineMarkdown(text: String, colors: ColorScheme): AnnotatedString = buildAnnotatedString {
    var cursor = 0
    for (m in inlineTokenRegex.findAll(text)) {
        if (m.range.first > cursor) append(text.substring(cursor, m.range.first))
        when {
            m.groups[1] != null && m.groups[2] != null -> {
                val label = m.groupValues[1]
                val url = m.groupValues[2]
                pushLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline))))
                append(label)
                pop()
            }
            m.groups[3] != null -> {
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                append(m.groupValues[3])
                pop()
            }
            m.groups[4] != null -> {
                pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = colors.onSurfaceVariant))
                append(m.groupValues[4])
                pop()
            }
            m.groups[5] != null -> {
                pushStyle(SpanStyle(background = colors.tertiaryContainer, color = colors.onTertiaryContainer))
                append(m.groupValues[5])
                pop()
            }
            m.groups[6] != null -> {
                pushStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = colors.surfaceContainerHighest))
                append(m.groupValues[6])
                pop()
            }
            m.groups[7] != null -> {
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                append(m.groupValues[7])
                pop()
            }
            m.groups[8] != null -> {
                val full = m.groupValues[8]
                val hash = full.indexOf('#')
                if (hash > 0) append(full.substring(0, hash))
                val tag = full.substring(hash)
                if (tag.drop(1).any { !it.isDigit() }) {
                    pushStyle(SpanStyle(color = colors.primary, fontWeight = FontWeight.Medium))
                    append(tag)
                    pop()
                } else append(tag)
            }
        }
        cursor = m.range.last + 1
    }
    if (cursor < text.length) append(text.substring(cursor))
}

private const val CHECK_PREFIX = "- [ ] "
private const val BULLET_PREFIX = "- "
private val lineBreaks = charArrayOf('\r', '\n')

// Format whole selected lines. A second tap removes the same kind of list.
internal fun formatWorkspaceList(value: TextFieldValue, checklist: Boolean): TextFieldValue {
    val text = value.text
    // A selection boundary inside CRLF must not put a marker between its two characters.
    fun boundary(index: Int) = if (index > 0 && text.startsWith("\r\n", index - 1)) index - 1 else index
    val first = boundary(value.selection.min)
    val start = text.lastIndexOfAny(lineBreaks, first - 1) + 1
    val last = boundary(maxOf(first, value.selection.max - 1))
    val end = text.indexOfAny(lineBreaks, last).let { if (it < 0) text.length else it }
    val lines = text.substring(start, end).lines()
    val prefix = if (checklist) CHECK_PREFIX else BULLET_PREFIX
    val markers = lines.map(::workspaceListMarker)
    fun matches(marker: WorkspaceListMarker?) = marker != null && (marker.checkIndex != null) == checklist
    val remove = markers.all(::matches)
    var cursor = first
    val result = buildString {
        var offset = start
        lines.forEachIndexed { index, line ->
            if (index != 0) {
                val next = offset + if (text.startsWith("\r\n", offset)) 2 else 1
                append(text, offset, next)
                offset = next
            }
            val marker = markers[index]
            if (!remove && matches(marker)) {
                append(line) // Preserve checked items when converting a mixed selection.
            } else {
                val indent = marker?.start ?: line.takeWhile { it == ' ' || it == '\t' }.length
                val body = marker?.end ?: indent
                val replacement = if (remove) "" else prefix
                append(line, 0, indent)
                append(replacement)
                append(line, body, line.length)
                if (value.selection.collapsed && first >= offset + indent) {
                    cursor = offset + indent + replacement.length + (first - offset - body).coerceAtLeast(0)
                }
            }
            offset += line.length
        }
    }
    val selection = if (value.selection.collapsed) TextRange(cursor) else TextRange(start, start + result.length)
    return TextFieldValue(text.replaceRange(start, end, result), selection)
}

// Continue only a single Return at the end of an item. Pasting and splitting text stay literal.
internal fun continueWorkspaceList(old: TextFieldValue, next: TextFieldValue): TextFieldValue {
    val cursor = old.selection.start
    val inserted = next.text.length - old.text.length
    if (!old.selection.collapsed || inserted !in 1..2 || next.selection != TextRange(cursor + inserted) ||
        (cursor < old.text.length && old.text[cursor] !in lineBreaks) ||
        (cursor > 0 && old.text.startsWith("\r\n", cursor - 1))
    ) return next
    if (inserted == 2 && !next.text.startsWith("\r\n", cursor) ||
        inserted == 1 && next.text[cursor] !in lineBreaks
    ) return next
    val start = old.text.lastIndexOfAny(lineBreaks, cursor - 1) + 1
    val line = old.text.substring(start, cursor)
    val marker = workspaceListMarker(line) ?: return next
    if (line.substring(marker.end).isBlank()) {
        return TextFieldValue(old.text.removeRange(start, cursor), TextRange(start))
    }
    val prefix = line.take(marker.end).let {
        val mark = marker.checkIndex
        if (mark == null) it else it.replaceRange(mark, mark + 1, " ")
    }
    val position = cursor + inserted
    return TextFieldValue(next.text.replaceRange(position, position, prefix), TextRange(position + prefix.length))
}
