package com.hinge.office

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Single-pane and split-pane lists can overlap during the transition. Keep the filters and
// position above both hosts, but let each grid own its layout and scroll machinery.
internal class WorkspaceListState {
    var query by mutableStateOf("")
    var notebook by mutableStateOf<String?>(null)
    var view by mutableStateOf(TaskView.Open)
    var firstIndex = 0
    var firstOffset = 0
    var revealId by mutableStateOf<String?>(null)

    fun created(tasks: Boolean, row: WorkspaceRow, today: LocalDate) {
        if (tasks && !view.accepts(row, today)) {
            view = if (row["completed"] == true) TaskView.Completed else TaskView.Open
        }
        if (!tasks && notebook != row.text("notebook").trim()) notebook = null
        if (query.isNotBlank() && workspaceGroups(tasks, listOf(row), today, query, notebook, view).isEmpty()) {
            query = ""
        }
        revealId = row.text("id")
    }

    companion object {
        val Saver = mapSaver(
            save = { state: WorkspaceListState ->
                mapOf("query" to state.query, "notebook" to state.notebook, "view" to state.view.name,
                    "index" to state.firstIndex, "offset" to state.firstOffset)
            },
            restore = { values ->
                WorkspaceListState().apply {
                    query = values["query"] as String
                    notebook = values["notebook"] as String?
                    view = TaskView.valueOf(values["view"] as String)
                    firstIndex = values["index"] as Int
                    firstOffset = values["offset"] as Int
                }
            },
        )
    }
}

internal fun workspaceBookLabel(book: String) = when (book) {
    "" -> "未分类"
    "未分类", "全部" -> "「$book」"
    else -> book
}

// The tools and each group heading occupy one grid item, including in two-column mode.
private fun Map<String, List<WorkspaceRow>>.gridIndexOf(id: String): Int? {
    var index = 1
    for (group in values) {
        index++
        val offset = group.indexOfFirst { it.text("id") == id }
        if (offset >= 0) return index + offset
        index += group.size
    }
    return null
}

@Composable
internal fun WorkspaceList(
    tasks: Boolean,
    rows: List<WorkspaceRow>,
    today: LocalDate,
    saving: Boolean,
    onEdit: (WorkspaceRow) -> Unit,
    onChange: (WorkspaceRow) -> Unit,
    onCreate: (WorkspaceRow) -> Unit,
    createAction: Int = 0,
    floating: Boolean = false,
    loading: Boolean = false,
    state: WorkspaceListState = rememberSaveable(tasks, saver = WorkspaceListState.Saver) { WorkspaceListState() },
    active: Boolean = true,
) {
    var query by state::query
    var notebook by state::notebook
    var view by state::view
    var selectedTag by rememberSaveable(tasks) { mutableStateOf<String?>(null) }
    var sortMode by rememberSaveable(tasks) { mutableStateOf(NoteSortMode.UpdatedDesc) }
    var showSortMenu by remember { mutableStateOf(false) }
    val books = remember(rows, tasks) { if (tasks) emptyList() else rows.notebooks() }
    val allTags = remember(rows, tasks) {
        if (tasks) emptyList() else rows.flatMap { extractNoteTags(it.text("content")) }.distinct().sorted()
    }
    val focus = LocalFocusManager.current
    fun create() {
        focus.clearFocus()
        val defaults = when {
            !tasks -> mapOf("notebook" to notebook.orEmpty())
            view == TaskView.Today -> mapOf("dueAt" to workspaceMillis(today))
            view == TaskView.Important -> mapOf("important" to true)
            else -> emptyMap()
        }
        onCreate(defaults)
    }
    var lastAction by remember(tasks) { mutableIntStateOf(createAction) }
    LaunchedEffect(createAction, loading, active) {
        if (active && !loading && lastAction != createAction) {
            lastAction = createAction
            create()
        }
    }
    if (loading) {
        Box(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
            HingeLinearProgressIndicator(Modifier.fillMaxWidth())
        }
        return
    }
    val scroll = rememberLazyGridState(state.firstIndex, state.firstOffset)
    val groups = remember(tasks, rows, today, query, notebook, view, selectedTag, sortMode) {
        val raw = workspaceGroups(tasks, rows, today, query, notebook, view)
        if (tasks) raw else raw.mapValues { (_, list) ->
            val filtered = if (selectedTag == null) list else list.filter { selectedTag in extractNoteTags(it.text("content")) }
            when (sortMode) {
                NoteSortMode.UpdatedDesc -> filtered
                NoteSortMode.TitleAsc -> filtered.sortedWith(compareByDescending<WorkspaceRow> { it["pinned"] == true }.thenBy { it.displayTitle().lowercase() })
                NoteSortMode.UpdatedAsc -> filtered.sortedWith(compareByDescending<WorkspaceRow> { it["pinned"] == true }.thenBy { it.number("updatedAt") })
            }
        }.filterValues { it.isNotEmpty() }
    }
    if (active) {
        LaunchedEffect(scroll, state) {
            snapshotFlow { scroll.firstVisibleItemIndex to scroll.firstVisibleItemScrollOffset }.collect { (index, offset) ->
                state.firstIndex = index
                state.firstOffset = offset
            }
        }
        LaunchedEffect(rows) {
            if (rows.isEmpty()) {
                query = ""
                view = TaskView.Open
            }
            if (notebook != null && rows.none { it.text("notebook").trim() == notebook }) notebook = null
        }
        val revealId = state.revealId
        LaunchedEffect(groups, revealId) {
            if (revealId == null) return@LaunchedEffect
            // A write can finish before the refreshed snapshot arrives. Wait for the actual ID.
            val index = groups.gridIndexOf(revealId) ?: return@LaunchedEffect
            val layout = scroll.layoutInfo
            if (layout.visibleItemsInfo.none { it.key == "item:$revealId" &&
                    it.offset.y >= 0 && it.offset.y + it.size.height <= layout.viewportEndOffset }) {
                scroll.requestScrollToItem(if (index == 2) 0 else index)
            }
            state.revealId = null
        }
    }
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val extra = if (floating) 108.dp + with(density) { WindowInsets.navigationBars.getBottom(this).toDp() } else 0.dp
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = if (!tasks && maxWidth >= 640.dp && density.fontScale <= 1.35f) 2 else 1
        val gutter = maxOf(16.dp, (maxWidth - if (columns == 2) 1060.dp else 760.dp) / 2)
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns), state = scroll, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = gutter, end = gutter, top = 8.dp, bottom = 32.dp + extra),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "tools", span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    if (rows.isNotEmpty() || query.isNotEmpty()) {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it }, singleLine = true,
                            leadingIcon = { HIcon("Symbols.search_rounded") },
                            placeholder = { Text(if (tasks) "搜索待办、备注或步骤" else "搜索标题、正文或笔记本",
                                maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = if (query.isEmpty()) null else ({
                                IconButton(onClick = { query = "" }) { HIcon("Symbols.close_rounded", "清空搜索") }
                            }),
                            shape = MaterialTheme.shapes.extraLarge,
                            colors = OutlinedTextFieldDefaults.colors(
                                unfocusedContainerColor = colors.surfaceContainerHigh,
                                focusedContainerColor = colors.surfaceContainerHigh,
                                unfocusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                            modifier = Modifier.fillMaxWidth().semantics {
                                contentDescription = if (tasks) "搜索待办" else "搜索笔记"
                            },
                        )
                        if ((tasks && rows.isNotEmpty()) || books.isNotEmpty() || allTags.isNotEmpty()) {
                            Row(
                                Modifier.fillMaxWidth().padding(top = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    if (tasks) {
                                        TaskView.entries.forEach { filter ->
                                            val count = remember(filter, rows, today) { rows.count { filter.accepts(it, today) } }
                                            WorkspaceFilter(filter.label, count, view == filter) {
                                                focus.clearFocus()
                                                view = filter
                                            }
                                        }
                                    } else {
                                        val bookCounts = remember(rows) { rows.groupingBy { it.text("notebook").trim() }.eachCount() }
                                        WorkspaceFilter("全部", rows.size, notebook == null && selectedTag == null) {
                                            focus.clearFocus()
                                            notebook = null
                                            selectedTag = null
                                        }
                                        (books + "").forEach { book ->
                                            val count = bookCounts[book] ?: 0
                                            if (count > 0) WorkspaceFilter(workspaceBookLabel(book), count, notebook == book) {
                                                focus.clearFocus()
                                                notebook = book
                                            }
                                        }
                                        allTags.forEach { tag ->
                                            FilterChip(
                                                selected = selectedTag == tag,
                                                onClick = {
                                                    focus.clearFocus()
                                                    selectedTag = if (selectedTag == tag) null else tag
                                                },
                                                shape = MaterialTheme.shapes.large,
                                                label = { Text("#$tag", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                            )
                                        }
                                    }
                                }
                                if (!tasks && rows.size > 1) {
                                    Box {
                                        IconButton(onClick = { showSortMenu = true }) {
                                            HIcon("Symbols.sort_rounded", "排序方式", size = 20.dp)
                                        }
                                        DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }, modifier = Modifier.hingeWindowTapFeedback()) {
                                            NoteSortMode.entries.forEach { mode ->
                                                DropdownMenuItem(
                                                    text = { Text(mode.label) },
                                                    trailingIcon = if (sortMode == mode) ({ HIcon("Symbols.check_rounded", size = 18.dp, color = colors.primary) }) else null,
                                                    onClick = { sortMode = mode; showSortMenu = false },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (groups.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    val searching = query.isNotBlank()
                    val empty = when {
                        searching -> "没有找到匹配的内容"
                        !tasks -> "记下第一个想法"
                        view == TaskView.Completed -> "还没有已完成的待办"
                        view == TaskView.Today -> "今天没有到期的待办"
                        view == TaskView.Important -> "还没有标为重要的待办"
                        rows.isNotEmpty() -> "待办都完成了"
                        else -> "接下来想做什么？"
                    }
                    Column(Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        HIcon(if (searching) "Symbols.search_off_rounded" else if (tasks) "Symbols.checklist_rounded"
                            else "Symbols.edit_note_rounded", size = 44.dp, color = colors.primary)
                        Text(empty, style = MaterialTheme.typography.titleMedium)
                        if (searching) {
                            TextButton(onClick = { query = ""; notebook = null; view = TaskView.Open; focus.clearFocus() }) {
                                Text("清除搜索和筛选")
                            }
                        } else if (!tasks || view != TaskView.Completed) {
                            HingeFilledButton(onClick = ::create, enabled = !saving) { Text(if (tasks) "添加待办" else "写笔记") }
                        }
                    }
                }
            }
            groups.forEach { (section, entries) ->
                item(key = "header:$section", span = { GridItemSpan(maxLineSpan) }) {
                    Text("$section  ${entries.size}", style = MaterialTheme.typography.titleSmall,
                        color = if (section == "已逾期") colors.error else colors.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp, top = 18.dp, bottom = 8.dp).semantics { heading() })
                }
                itemsIndexed(entries, key = { _, row -> "item:" + row.text("id") }) { index, row ->
                    val open = { focus.clearFocus(); onEdit(row) }
                    if (tasks) {
                        TaskRow(row, today, index == 0, index == entries.lastIndex, saving, open, onChange)
                    } else {
                        NotebookPreview(row, today, query.trim(), saving, open, onChange)
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceFilter(label: String, count: Int, selected: Boolean, choose: () -> Unit) {
    FilterChip(
        selected = selected, onClick = choose, shape = MaterialTheme.shapes.large,
        label = {
            Text("$label  $count", modifier = Modifier.widthIn(max = 200.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
    )
}

@Composable
private fun NotebookPreview(
    row: WorkspaceRow, today: LocalDate, query: String, saving: Boolean, edit: () -> Unit, change: (WorkspaceRow) -> Unit,
) {
    val pinned = row["pinned"] == true
    val content = row.text("content")
    val colors = MaterialTheme.colorScheme
    val title = remember(row) { row.displayTitle() }
    val preview = remember(content, title, query) {
        val lines = content.lineSequence()
            .map(::stripMarkdownForPreview)
            .filter { it.isNotBlank() }
            .dropWhile { it == title }
        val found = if (query.isBlank()) null else lines.firstOrNull { it.contains(query, true) }
        if (found == null) lines.take(3).joinToString("\n")
        else found.drop((found.indexOf(query, ignoreCase = true) - 16).coerceAtLeast(0))
    }
    val tags = remember(content) { extractNoteTags(content).take(3) }
    val checks = remember(content) { content.lineSequence().mapNotNull(::workspaceCheckLine).toList() }
    val updated = remember(row, today) {
        row.number("updatedAt").takeIf { it > 0 }?.let {
            val date = Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())
            date.format(DateTimeFormatter.ofPattern(when {
                date.toLocalDate() == today -> "HH:mm"
                date.year == today.year -> "M月d日"
                else -> "yyyy年M月d日"
            }))
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp), shape = MaterialTheme.shapes.large,
        color = if (pinned) colors.secondaryContainer else colors.surfaceContainer,
        contentColor = if (pinned) colors.onSecondaryContainer else colors.onSurface,
    ) {
        Column(Modifier.fillMaxWidth().clickable(enabled = !saving, onClick = edit)
            .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                IconToggleButton(checked = pinned, enabled = !saving, onCheckedChange = { change(row + ("pinned" to it)) }) {
                    HIcon("Symbols.push_pin_rounded", if (pinned) "取消置顶" else "置顶笔记", size = 20.dp, filled = pinned)
                }
            }
            if (preview.isNotBlank()) {
                Text(preview, Modifier.padding(end = 10.dp, bottom = 10.dp), maxLines = 3, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium)
            }
            val meta = listOfNotNull(
                row.text("notebook").takeIf { it.isNotBlank() },
                updated,
                if (checks.isEmpty()) null else "清单 ${checks.count { it.done }}/${checks.size}",
                tags.takeIf { it.isNotEmpty() }?.joinToString(" ") { "#$it" },
            )
            if (meta.isNotEmpty()) Text(meta.joinToString("  ·  "), Modifier.padding(end = 10.dp),
                style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (pinned) colors.onSecondaryContainer else colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun TaskRow(
    row: WorkspaceRow, today: LocalDate, first: Boolean, last: Boolean, saving: Boolean,
    edit: () -> Unit, change: (WorkspaceRow) -> Unit,
) {
    val title = row.text("title")
    val done = row["completed"] == true
    val important = row["important"] == true
    val colors = MaterialTheme.colorScheme
    val due = row.dueDate()
    val overdue = due != null && due < today && !done
    val steps = remember(row) { workspaceSteps(row.text("steps")) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val top = if (first) 20.dp else 4.dp
    val bottom = if (last) 20.dp else 4.dp
    Surface(Modifier.fillMaxWidth().padding(bottom = 2.dp),
        color = colors.surfaceContainer, shape = RoundedCornerShape(top, top, bottom, bottom)) {
        Column {
            Row(Modifier.fillMaxWidth().clickable(enabled = !saving, onClick = edit)
                .padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.Top) {
                Checkbox(done, { change(row + ("completed" to it)) }, enabled = !saving,
                    modifier = Modifier.semantics { contentDescription = (if (done) "重新打开" else "完成") + title })
                Column(Modifier.weight(1f).padding(top = 12.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        textDecoration = if (done) TextDecoration.LineThrough else null,
                        color = if (done) colors.onSurfaceVariant else colors.onSurface)
                    val details = row.text("details")
                    if (details.isNotBlank()) Text(details, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (due != null) {
                        val label = when (due) {
                            today -> "今天"
                            today.plusDays(1) -> "明天"
                            else -> due.format(DateTimeFormatter.ofPattern(if (due.year == today.year) "M月d日" else "yyyy年M月d日"))
                        }
                        Text(if (overdue) "$label · 已逾期" else "${label}截止",
                            Modifier.padding(top = 4.dp, bottom = if (steps.isEmpty()) 6.dp else 0.dp),
                            style = MaterialTheme.typography.labelMedium, color = if (overdue) colors.error else colors.onSurfaceVariant)
                    }
                    if (steps.isNotEmpty()) {
                        val count = steps.count { it.done }
                        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("步骤 $count/${steps.size}", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                            HingeLinearProgressIndicator(progress = { count.toFloat() / steps.size },
                                modifier = Modifier.weight(1f).height(4.dp))
                            HIcon(if (expanded) "Symbols.expand_less_rounded" else "Symbols.expand_more_rounded",
                                if (expanded) "收起步骤" else "展开步骤", size = 18.dp)
                        }
                    }
                }
                IconToggleButton(checked = important, enabled = !saving, onCheckedChange = { change(row + ("important" to it)) }) {
                    HIcon("Symbols.star_rounded", if (important) "取消重要标记" else "标为重要",
                        color = if (important) colors.primary else colors.onSurfaceVariant, filled = important)
                }
            }
            if (expanded) {
                steps.forEachIndexed { index, step ->
                    Row(Modifier.fillMaxWidth().padding(start = 32.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(step.done, { checked ->
                            val updated = steps.toMutableList()
                            updated[index] = step.copy(done = checked)
                            change(row + ("steps" to workspaceStepsText(updated)))
                        }, enabled = !saving, modifier = Modifier.semantics { contentDescription = step.text })
                        Text(step.text, style = MaterialTheme.typography.bodyMedium,
                            textDecoration = if (step.done) TextDecoration.LineThrough else null)
                    }
                }
            }
        }
    }
}
