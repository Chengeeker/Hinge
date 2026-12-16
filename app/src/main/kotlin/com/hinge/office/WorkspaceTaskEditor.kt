@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.hinge.office

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// An empty row is useful while editing but should never become a saved step.
internal data class DraftStep(val id: Int, val value: WorkspaceStep)

internal fun List<DraftStep>.nonEmptySteps() = map { it.value }.filter { it.text.isNotBlank() }

internal val draftStepsSaver = listSaver<List<DraftStep>, Any>(
    save = { rows -> rows.flatMap { listOf(it.value.text, it.value.done) } },
    restore = { values ->
        values.chunked(2).mapIndexed { i, fields -> DraftStep(i, WorkspaceStep(fields[0] as String, fields[1] as Boolean)) }
    },
)

@Composable
internal fun WorkspaceTaskEditor(
    enabled: Boolean, creating: Boolean,
    title: String, onTitle: (String) -> Unit,
    completed: Boolean, onCompleted: (Boolean) -> Unit,
    due: Long?, onDue: (Long?) -> Unit,
    steps: List<DraftStep>, onSteps: (List<DraftStep>) -> Unit,
    details: String, onDetails: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = completed, onCheckedChange = onCompleted, enabled = enabled,
                modifier = Modifier.semantics { contentDescription = "完成待办" },
            )
            WorkspaceTitleField(title, onTitle, tasks = true, enabled = enabled, autofocus = creating,
                modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(20.dp))
        TaskDateChoices(due, onDue, enabled)
        Spacer(Modifier.height(24.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("步骤", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = colors.primary)
            val valid = steps.nonEmptySteps()
            if (valid.isNotEmpty()) {
                Text("已完成 ${valid.count { it.done }} / ${valid.size}", style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(4.dp))
        TaskSteps(steps, onSteps, enabled)
        Spacer(Modifier.height(16.dp))
        HingeTextField(
            value = details, onValueChange = onDetails, enabled = enabled, minLines = 4,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "备注" },
            label = { Text("备注") }, placeholder = { Text("补充说明、地址或链接") },
        )
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun TaskSteps(steps: List<DraftStep>, onSteps: (List<DraftStep>) -> Unit, enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    var autofocus by remember { mutableStateOf<Int?>(null) }
    fun nextId() = (steps.maxOfOrNull { it.id } ?: -1) + 1
    fun insertStep() {
        val blank = steps.firstOrNull { it.value.text.isBlank() }
        if (blank != null) {
            autofocus = blank.id
        } else {
            val item = DraftStep(nextId(), WorkspaceStep("", false))
            onSteps(steps + item)
            autofocus = item.id
        }
    }
    steps.forEachIndexed { index, item ->
        key(item.id) {
            val step = item.value
            val number = index + 1
            val focus = remember { FocusRequester() }
            fun replace(updated: WorkspaceStep) {
                onSteps(steps.toMutableList().apply { this[index] = item.copy(value = updated) })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = step.done, onCheckedChange = { replace(step.copy(done = it)) }, enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = "完成步骤 $number" },
                )
                BasicTextField(
                    value = step.text,
                    onValueChange = { text ->
                        if (text.endsWith('\n') && text.dropLast(1) == step.text) {
                            if (step.text.isBlank()) {
                                focusManager.clearFocus()
                            } else {
                                val added = DraftStep(nextId(), WorkspaceStep("", false))
                                onSteps(steps.toMutableList().apply { add(number, added) })
                                autofocus = added.id
                            }
                        } else if ('\n' in text || '\r' in text) {
                            val firstId = nextId()
                            val pasted = workspaceSteps(text).mapIndexed { i, part ->
                                if (i == 0) item.copy(value = part.copy(done = step.done || part.done))
                                else DraftStep(firstId + i - 1, part)
                            }
                            onSteps(steps.take(index) + pasted + steps.drop(index + 1))
                        } else replace(step.copy(text = text))
                    },
                    enabled = enabled,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).focusRequester(focus)
                        .semantics { contentDescription = "步骤 $number" },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = {
                        if (number < steps.size) autofocus = steps[number].id else insertStep()
                    }),
                    cursorBrush = SolidColor(colors.primary),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = if (step.done) colors.onSurfaceVariant else colors.onSurface,
                        textDecoration = if (step.done) TextDecoration.LineThrough else null,
                    ),
                    decorationBox = { input ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (step.text.isEmpty()) Text("步骤 $number", color = colors.onSurfaceVariant)
                            input()
                        }
                    },
                )
                IconButton(onClick = { onSteps(steps.filterNot { it.id == item.id }) }, enabled = enabled) {
                    HIcon("Symbols.close_rounded", "移除步骤 $number", size = 20.dp)
                }
            }
            if (autofocus == item.id) LaunchedEffect(item.id) {
                focus.requestFocus()
                autofocus = null
            }
        }
    }
    TextButton(onClick = ::insertStep, enabled = enabled) {
        HIcon("Symbols.add_rounded")
        Spacer(Modifier.width(8.dp))
        Text("添加步骤")
    }
}

@Composable
private fun TaskDateChoices(due: Long?, onDue: (Long?) -> Unit, enabled: Boolean) {
    var picking by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val date = due?.let(::workspaceDate)
    val today = LocalDate.now()
    val tomorrow = today.plusDays(1)
    val custom = date != null && date != today && date != tomorrow
    val colors = MaterialTheme.colorScheme
    Text(
        "截止日期", Modifier.padding(horizontal = 8.dp),
        style = MaterialTheme.typography.titleSmall, color = colors.primary,
    )
    Spacer(Modifier.height(4.dp))
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DateChoice("今天", date == today, enabled) { onDue(workspaceMillis(LocalDate.now())) }
        DateChoice("明天", date == tomorrow, enabled) { onDue(workspaceMillis(LocalDate.now().plusDays(1))) }
        DateChoice(
            if (custom && date != null) date.format(DateTimeFormatter.ofPattern("yyyy/M/d")) else "自选日期",
            custom, enabled,
        ) {
            focus.clearFocus()
            picking = true
        }
        DateChoice("无日期", date == null, enabled) { onDue(null) }
    }
    if (picking) {
        // Material selects a UTC calendar day. The workspace stores local midnight.
        val years = 1900..2100
        val initial = date?.takeIf { it.year in years } ?: today
        val picker = rememberDatePickerState(
            initialSelectedDateMillis = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            yearRange = years,
        )
        DatePickerDialog(
            modifier = Modifier.hingeWindowTapFeedback(), onDismissRequest = { picking = false },
            dismissButton = { TextButton(onClick = { picking = false }) { Text("取消") } },
            confirmButton = {
                TextButton(enabled = picker.selectedDateMillis != null, onClick = {
                    picker.selectedDateMillis?.let {
                        onDue(workspaceMillis(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()))
                    }
                    picking = false
                }) { Text("确定") }
            },
        ) { DatePicker(picker) }
    }
}

@Composable
private fun DateChoice(label: String, selected: Boolean, enabled: Boolean, action: () -> Unit) {
    FilterChip(
        selected = selected, enabled = enabled, onClick = action, label = { Text(label) },
        leadingIcon = if (selected) ({ HIcon("Symbols.check_rounded", size = 18.dp) }) else null,
    )
}
