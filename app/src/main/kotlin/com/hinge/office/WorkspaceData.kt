package com.hinge.office

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal typealias WorkspaceRow = Map<String, Any?>
internal const val WORKSPACE_CHANGED = "这条记录已在其他地方修改或删除，请重新打开后再试"

// Null means a new record or a legacy client without conditional writes.
internal fun workspaceVersionMatches(stored: WorkspaceRow?, expected: Long?): Boolean =
    expected == null || stored?.number("updatedAt") == expected

internal fun workspaceDate(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()

internal fun workspaceMillis(date: LocalDate): Long =
    date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

internal fun WorkspaceRow.dueDate() = (get("dueAt") as? Number)?.let { workspaceDate(it.toLong()) }

internal data class WorkspaceStep(val text: String, val done: Boolean)

// Keep marker offsets into the original line. Null checkIndex denotes a plain bullet.
internal data class WorkspaceListMarker(val start: Int, val end: Int, val checkIndex: Int?)

private val listPrefix = Regex("""^([ \t]*)-(?: \[([ xX])\])?(?:[ \t]|$)""")

internal fun workspaceListMarker(line: String): WorkspaceListMarker? {
    val match = listPrefix.find(line) ?: return null
    return WorkspaceListMarker(match.groupValues[1].length, match.value.length, match.groups[2]?.range?.first)
}

internal fun workspaceCheckLine(line: String): WorkspaceStep? {
    val marker = workspaceListMarker(line) ?: return null
    val index = marker.checkIndex ?: return null
    return WorkspaceStep(line.substring(marker.end), line[index] != ' ')
}

// Replace just the check mark. Keep indentation, blank lines and Windows line endings.
internal fun toggleWorkspaceCheck(content: String, lineIndex: Int): String {
    if (lineIndex < 0) return content
    var offset = 0
    content.lineSequence().forEachIndexed { index, line ->
        if (index == lineIndex) {
            val position = offset + (workspaceListMarker(line)?.checkIndex ?: return content)
            return content.replaceRange(position, position + 1, if (content[position] == ' ') "x" else " ")
        }
        offset += line.length
        offset += if (content.startsWith("\r\n", offset)) 2 else 1
    }
    return content
}

internal fun workspaceSteps(raw: String): List<WorkspaceStep> = raw.lineSequence()
    .filter { it.isNotBlank() }
    .map { workspaceCheckLine(it) ?: WorkspaceStep(it, false) }.toList()

internal fun workspaceStepsText(steps: List<WorkspaceStep>) =
    steps.joinToString("\n") { (if (it.done) "- [x] " else "- [ ] ") + it.text }

// Empty toolbar markers don't count as text, including when an old note starts with one.
internal fun firstWorkspaceNoteText(content: String): String? = content.lineSequence()
    .map { line -> line.substring(workspaceListMarker(line)?.end ?: 0).trim() }
    .firstOrNull { it.isNotEmpty() }

internal fun WorkspaceRow.displayTitle(): String {
    val title = text("title").trim()
    if (title.isNotEmpty() && title != "未命名笔记") return title
    return firstWorkspaceNoteText(text("content")) ?: "未命名笔记"
}

internal fun List<WorkspaceRow>.notebooks(): List<String> =
    map { it.text("notebook").trim() }.filter { it.isNotEmpty() }.distinct().sorted()

internal enum class TaskView(val label: String) {
    Open("未完成"), Today("今天"), Important("重要"), Completed("已完成");

    fun accepts(row: WorkspaceRow, today: LocalDate): Boolean {
        if (row["completed"] == true) return this == Completed
        return when (this) {
            Open -> true
            Today -> row.dueDate() == today
            Important -> row["important"] == true
            Completed -> false
        }
    }
}

internal fun workspaceGroups(
    tasks: Boolean,
    rows: List<WorkspaceRow>,
    today: LocalDate,
    query: String,
    notebook: String?,
    view: TaskView,
): Map<String, List<WorkspaceRow>> {
    val needle = query.trim()
    val fields = if (tasks) listOf("title", "details", "steps") else listOf("title", "content", "notebook")
    val matches = rows.filter { row ->
        val included = if (tasks) view.accepts(row, today)
            else notebook == null || row.text("notebook").trim() == notebook
        included && (needle.isEmpty() || fields.any { row.text(it).contains(needle, ignoreCase = true) })
    }
    if (!tasks) {
        return matches.sortedWith(compareByDescending<WorkspaceRow> { it["pinned"] == true }
            .thenByDescending { it.number("updatedAt") })
            .groupBy { if (it["pinned"] == true) "置顶" else "最近编辑" }
    }
    if (view == TaskView.Completed) {
        return matches.sortedByDescending { it.number("updatedAt") }.groupBy { "已完成" }
    }
    return matches.sortedWith(compareBy<WorkspaceRow> { it.dueDate() ?: LocalDate.MAX }
        .thenByDescending { it["important"] == true }.thenByDescending { it.number("updatedAt") })
        .groupBy {
            val due = it.dueDate()
            when {
                due == null -> "无日期"
                due < today -> "已逾期"
                due == today -> "今天"
                else -> "以后"
            }
        }
}

// Older desktop builds send complete legacy records. Missing optional fields must
// survive, but an omitted legacy dueAt still means "clear the date".
internal fun mergeWorkspaceRow(key: String, old: WorkspaceRow, incoming: WorkspaceRow): WorkspaceRow {
    val extras = if (key == "notes") setOf("notebook") else setOf("important", "details", "steps")
    return old.filterKeys { it in extras } + incoming
}

// Called on the serial workspace worker. The phone owns revision times, even for desktop edits.
internal fun prepareWorkspaceSave(
    key: String,
    previous: WorkspaceRow?,
    incoming: WorkspaceRow,
    now: Long = System.currentTimeMillis(),
): WorkspaceRow? {
    if (incoming["expectMissing"] == true && previous != null) return null
    val expected = (incoming["expectedUpdatedAt"] as? Number)?.toLong()
    if (!workspaceVersionMatches(previous, expected)) return null
    val last = previous?.number("updatedAt") ?: 0L
    val revision = if (last >= now && last < Long.MAX_VALUE) last + 1 else now
    val data = incoming - "expectedUpdatedAt" - "expectMissing" + ("updatedAt" to revision)
    return mergeWorkspaceRow(key, previous.orEmpty(), data)
}
