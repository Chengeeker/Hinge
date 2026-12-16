package com.hinge.office

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class WorkspaceDataTest {
    private val today = LocalDate.of(2026, 12, 16)

    private fun task(name: String, offset: Long? = null, important: Boolean = false, done: Boolean = false): WorkspaceRow =
        mapOf("title" to name, "important" to important, "completed" to done,
            "dueAt" to offset?.let { workspaceMillis(today.plusDays(it)) })

    private val tasks = listOf(task("无日期"), task("明天", 1), task("过期", -2), task("普通", 0),
        task("重要", 0, true), task("已完成", 0, true, true))

    @Test fun existingEditsAndDeletesCannotSilentlyReplaceANewerRecord() {
        val previous = mapOf("updatedAt" to 40)
        assertTrue(workspaceVersionMatches(previous, 40L))
        assertTrue(workspaceVersionMatches(previous, null))
        assertTrue(workspaceVersionMatches(null, null))
        assertFalse(workspaceVersionMatches(previous, 39L))
        assertFalse(workspaceVersionMatches(null, 40L))
    }

    @Test fun dateAndImportanceNeverLeakCompletedItems() {
        val groups = workspaceGroups(true, tasks, today, "", null, TaskView.Open)
        assertEquals(listOf("已逾期", "今天", "以后", "无日期"), groups.keys.toList())
        assertEquals(listOf("重要", "普通"), groups["今天"]!!.map { it.text("title") })
        fun titles(view: TaskView, day: LocalDate = today) =
            workspaceGroups(true, tasks, day, "", null, view).values.flatten().map { it.text("title") }
        assertEquals(listOf("重要", "普通"), titles(TaskView.Today))
        assertEquals(listOf("重要"), titles(TaskView.Important))
        assertEquals(listOf("已完成"), titles(TaskView.Completed))
        assertEquals(listOf("明天"), titles(TaskView.Today, today.plusDays(1)))
    }

    @Test fun notebookAndSearchWorkTogetherOnOldNotes() {
        val old = mapOf("title" to "未命名笔记", "content" to "\n- [ ] 参观展览", "updatedAt" to 120)
        val later = mapOf("title" to "时间", "content" to "周六", "updatedAt" to 200, "notebook" to "旅行")
        val pin = mapOf("title" to "集合点", "content" to "Gate A", "pinned" to true, "notebook" to "旅行")
        val notes = listOf(old, later, pin)
        fun find(term: String, book: String? = null) = workspaceGroups(false, notes, today, term, book, TaskView.Open)
            .values.flatten().map { it.displayTitle() }
        assertEquals(listOf("集合点", "时间", "参观展览"), find(""))
        assertEquals(listOf("参观展览"), find("展览", ""))
        assertTrue(find("展览", "旅行").isEmpty())
        assertEquals(listOf("集合点"), find("gate a", "旅行"))
        assertEquals(listOf("集合点", "时间"), find("旅行"))
    }

    @Test fun checklistTogglePreservesProseAndLineEndings() {
        val content = "正文\r\n\r\n  - [X] 一\n- [ ] 二\r结尾"
        assertEquals(content.replace("[X]", "[ ]"), toggleWorkspaceCheck(content, 2))
        assertEquals(content.replace("[ ]", "[x]"), toggleWorkspaceCheck(content, 3))
        assertEquals(content, toggleWorkspaceCheck(content, 0))
        assertEquals(content, toggleWorkspaceCheck(content, 9))
        assertNull(workspaceCheckLine("正文 - [ ] 行中间"))
        assertEquals("- [ ] 先写\n- [x] 已完成", workspaceStepsText(workspaceSteps("先写\r\n\n- [X] 已完成")))
    }

    @Test fun legacyDesktopEditsPreserveFieldsButCanClearDueDates() {
        val old = task("采购", 0, true) + mapOf("details" to "收据", "steps" to "- [ ] 去超市")
        val updated = mergeWorkspaceRow("tasks", old, mapOf("title" to "采购", "completed" to true))
        assertTrue(updated["important"] == true)
        assertEquals("收据", updated["details"])
        assertEquals("- [ ] 去超市", updated["steps"])
        assertNull(updated.dueDate())
        val cleared = mergeWorkspaceRow("tasks", updated, mapOf("important" to false, "steps" to "", "details" to ""))
        assertEquals("", cleared["steps"])
        assertEquals(false, cleared["important"])
        assertEquals("旅行", mergeWorkspaceRow("notes", mapOf("notebook" to "旅行"), mapOf("title" to "路线"))["notebook"])
    }

    @Test fun taskSearchIncludesNotesAndSteps() {
        val records = listOf(task("聚会") + ("details" to "定餐厅"), task("打包") + ("steps" to "- [ ] 牙刷"))
        fun find(term: String) = workspaceGroups(true, records, today, term, null, TaskView.Open)
            .values.flatten().single().text("title")
        assertEquals("聚会", find("餐厅"))
        assertEquals("打包", find("牙刷"))
    }
}
