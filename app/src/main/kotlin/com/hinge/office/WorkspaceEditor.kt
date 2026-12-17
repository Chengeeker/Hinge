package com.hinge.office

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkspaceEditor(
    tasks: Boolean,
    row: Map<String, Any?>,
    notebooks: List<String>,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (Map<String, Any?>) -> Unit,
    onDelete: (() -> Unit)?,
    exitRequest: Int = 0,
    onCancelExit: () -> Unit = {},
) = key(tasks, row.text("id")) {
    val existing = row.text("id").isNotEmpty()
    val noun = if (tasks) "待办" else "笔记"
    val mark = if (tasks) "important" else "pinned"
    val textKey = if (tasks) "details" else "content"
    val originalTitle = row.text("title").let { if (!tasks && it == "未命名笔记") "" else it }
    val originalDue = (row["dueAt"] as? Number)?.toLong()
    val originalSteps = remember(row) { workspaceSteps(row.text("steps")) }
    var title by rememberSaveable { mutableStateOf(originalTitle) }
    var body by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(row.text(textKey))) }
    var marked by rememberSaveable { mutableStateOf(row[mark] == true) }
    var notebook by rememberSaveable { mutableStateOf(row.text("notebook")) }
    var due by rememberSaveable { mutableStateOf(originalDue) }
    var completed by rememberSaveable { mutableStateOf(row["completed"] == true) }
    var steps by rememberSaveable(stateSaver = draftStepsSaver) {
        mutableStateOf(originalSteps.mapIndexed { index, step -> DraftStep(index, step) })
    }
    var confirmExit by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val valid = remember(tasks, title, body.text) {
        title.isNotBlank() || (!tasks && firstWorkspaceNoteText(body.text) != null)
    }

    fun requestExit() {
        if (saving) {
            onCancelExit()
            return
        }
        val changed = title != originalTitle || body.text != row.text(textKey) || marked != (row[mark] == true) ||
            if (tasks) {
                completed != (row["completed"] == true) || due != originalDue || steps.nonEmptySteps() != originalSteps
            } else notebook != row.text("notebook")
        if (changed) {
            focus.clearFocus()
            confirmExit = true
        } else onDismiss()
    }
    fun cancelExit() {
        confirmExit = false
        onCancelExit()
    }
    BackHandler { requestExit() }
    LaunchedEffect(exitRequest) { if (exitRequest != 0) requestExit() }
    if (confirmExit) {
        HingeAlertDialog(
            onDismissRequest = ::cancelExit,
            title = { Text("放弃未保存的更改？") },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text("放弃更改", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = ::cancelExit) { Text("继续编辑") } },
        )
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::requestExit, enabled = !saving) {
                        HIcon("Symbols.close_rounded", "关闭编辑")
                    }
                    Text(
                        (if (existing) "编辑" else "新建") + noun, Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (onDelete != null) {
                        IconButton(onClick = { focus.clearFocus(); onDelete() }, enabled = !saving) {
                            HIcon("Symbols.delete_rounded", "删除$noun")
                        }
                    }
                    IconToggleButton(
                        checked = marked, onCheckedChange = { marked = it }, enabled = !saving,
                        modifier = if (marked) Modifier.background(MaterialTheme.colorScheme.secondaryContainer, CircleShape)
                            else Modifier,
                    ) {
                        HIcon(
                            if (tasks) "Symbols.star_rounded" else "Symbols.push_pin_rounded",
                            if (tasks) "重要" else "置顶", filled = marked,
                            color = if (marked) MaterialTheme.colorScheme.onSecondaryContainer else LocalContentColor.current,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    HingeFilledButton(
                        enabled = valid && !saving,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        onClick = {
                            focus.clearFocus()
                            onSave(buildMap {
                                put("title", title.trim().ifEmpty { "未命名笔记" })
                                put(mark, marked)
                                put(textKey, body.text)
                                if (tasks) {
                                    put("dueAt", due)
                                    put("completed", completed)
                                    put("steps", workspaceStepsText(steps.nonEmptySteps()))
                                } else put("notebook", notebook)
                            })
                        },
                    ) { Text(if (saving) "保存中" else "保存") }
                }
                if (tasks) {
                    WorkspaceTaskEditor(
                        !saving, !existing, title, { title = it }, completed, { completed = it },
                        due, { due = it }, steps, { steps = it }, body.text, { body = TextFieldValue(it) },
                    )
                } else {
                    WorkspaceNoteEditor(
                        !saving, !existing, title, { title = it }, notebook, notebooks, { notebook = it },
                        body, { body = it },
                    )
                }
            }
        }
    }
}

@Composable
internal fun WorkspaceTitleField(
    title: String,
    onTitle: (String) -> Unit,
    tasks: Boolean,
    enabled: Boolean,
    autofocus: Boolean,
    modifier: Modifier = Modifier,
    onNext: (() -> Unit)? = null,
) {
    val focus = remember { FocusRequester() }
    val style = MaterialTheme.typography.headlineSmall
    val colors = MaterialTheme.colorScheme
    val label = if (tasks) "待办内容" else "笔记标题"
    BasicTextField(
        value = title, onValueChange = onTitle, enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).focusRequester(focus)
            .semantics { contentDescription = label },
        textStyle = style.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = if (onNext == null) ImeAction.Done else ImeAction.Next),
        keyboardActions = KeyboardActions(onNext = { onNext?.invoke() }),
        decorationBox = { input ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (title.isEmpty()) Text(
                    if (tasks) "要做什么？" else "标题（可选）", style = style, color = colors.onSurfaceVariant,
                )
                input()
            }
        },
    )
    LaunchedEffect(Unit) { if (autofocus && enabled) focus.requestFocus() }
}
