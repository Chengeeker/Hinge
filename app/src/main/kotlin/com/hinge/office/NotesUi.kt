package com.hinge.office

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.UUID

// Keep a single editor outside both navigation hosts so a resize cannot replace a draft.
internal class WorkspaceSession(
    private val model: HingeModel,
    private val noteList: WorkspaceListState,
    private val taskList: WorkspaceListState,
) {
    fun list(tasks: Boolean) = if (tasks) taskList else noteList

    data class Edit(val tasks: Boolean, val row: WorkspaceRow, val notebooks: List<String>)
    var editing by mutableStateOf<Edit?>(null)
        private set
    var saving by mutableStateOf(false)
        private set
    var pendingNavigation by mutableStateOf<(() -> Unit)?>(null)
    var conflict by mutableStateOf<WorkspaceRow?>(null)

    fun open(tasks: Boolean, row: WorkspaceRow, books: List<String>) {
        if (!saving && editing == null) editing = Edit(tasks, row, books)
    }

    fun navigate(action: () -> Unit) {
        if (editing == null) action() else if (!saving) pendingNavigation = action
    }

    fun close() {
        val next = pendingNavigation
        editing = null
        pendingNavigation = null
        conflict = null
        next?.invoke()
    }

    fun write(tasks: Boolean, row: WorkspaceRow, delete: Boolean = false) {
        if (saving) return
        val id = row.text("id")
        val version = if (id.isEmpty()) null else row.number("updatedAt")
        val payload = row + mapOf(
            "id" to id.ifEmpty { UUID.randomUUID().toString() },
            "updatedAt" to System.currentTimeMillis(),
            "expectedUpdatedAt" to version,
        )
        val method = (if (delete) "delete" else "save") + if (tasks) "Task" else "Note"
        saving = true
        model.run {
            try {
                model.api.call(method, payload)
                // Both creation and saving a conflict as a copy receive a fresh ID.
                if (!delete && id.isEmpty()) list(tasks).created(tasks, payload, LocalDate.now())
                close()
            } catch (failure: NativeFailure) {
                if (failure.code == "conflict" && editing != null && !delete) conflict = row
                else throw failure
            } finally {
                saving = false
            }
        }
    }
}

@Composable
internal fun WorkspaceEditorLayer(session: WorkspaceSession, modifier: Modifier) {
    val edit = session.editing ?: return
    val row = edit.row
    val noun = if (edit.tasks) "待办" else "笔记"
    var deleting by remember { mutableStateOf(false) }
    Surface(modifier, color = MaterialTheme.colorScheme.surface) {
        Box(Modifier.safeDrawingPadding()) {
            WorkspaceEditor(
                edit.tasks, row, edit.notebooks, session.saving, session::close,
                onSave = { session.write(edit.tasks, row + it) },
                onDelete = if (row.text("id").isEmpty()) null else ({ deleting = true }),
                exitRequest = if (session.pendingNavigation != null) 1 else 0,
                onCancelExit = { session.pendingNavigation = null },
            )
        }
    }
    if (deleting) {
        HingeAlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("删除$noun？") },
            text = { Text("将删除“${row.displayTitle().take(80)}”，此操作无法撤销。") },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    deleting = false
                    session.write(edit.tasks, row, delete = true)
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
    session.conflict?.let { draft ->
        HingeAlertDialog(
            onDismissRequest = { session.conflict = null },
            title = { Text("${noun}已在其他地方修改或删除") },
            text = { Text("可以把当前编辑的内容另存为副本，保留其他设备上的更改。") },
            dismissButton = { TextButton(onClick = { session.conflict = null }) { Text("继续编辑") } },
            confirmButton = {
                HingeFilledButton(onClick = {
                    session.conflict = null
                    session.write(edit.tasks, draft - "id" + ("title" to draft.displayTitle() + "（副本）"))
                }) { Text("另存副本") }
            },
        )
    }
}

@Composable
internal fun workspaceToday(foreground: Boolean): LocalDate {
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(foreground) {
        while (foreground) {
            today = LocalDate.now()
            delay((workspaceMillis(today.plusDays(1)) - System.currentTimeMillis()).coerceIn(1000L, 60_000L))
        }
    }
    return today
}

@Composable
internal fun OriginalNotes(
    model: HingeModel,
    tasks: Boolean,
    createAction: Int,
    session: WorkspaceSession,
    floating: Boolean,
    active: Boolean,
) {
    var rows by remember(tasks) { mutableStateOf<List<WorkspaceRow>?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    val today = workspaceToday(model.foreground)
    LaunchedEffect(tasks, model.workspaceRevision, retry, active) {
        if (!active) return@LaunchedEffect
        try {
            val data = model.api.call(if (tasks) "loadTasks" else "loadNotes")
            rows = withContext(Dispatchers.Default) { data.asRows() }
            error = ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "读取失败"
        }
    }
    val books = remember(rows, tasks) { if (tasks) emptyList() else rows.orEmpty().notebooks() }
    val open: (WorkspaceRow) -> Unit = { session.open(tasks, it, books) }
    val content = rows
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            error.isNotEmpty() -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(error, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { error = ""; retry++ }) { Text("重新读取") }
            }
            else -> {
                WorkspaceList(
                    tasks, content.orEmpty(), today, session.saving, open,
                    onChange = { session.write(tasks, it) }, onCreate = open,
                    createAction = createAction, floating = floating, loading = content == null,
                    state = session.list(tasks), active = active,
                )
            }
        }
    }
}
