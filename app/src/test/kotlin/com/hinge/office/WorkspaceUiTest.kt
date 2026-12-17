package com.hinge.office

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "zh-rCN-w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceUiTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val register = TestRule { base, _ -> object : Statement() {
        override fun evaluate() {
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            org.robolectric.Shadows.shadowOf(context.packageManager)
                .addActivityIfNotPresent(android.content.ComponentName(context, ComponentActivity::class.java))
            base.evaluate()
        }
    } }
    @get:Rule val rules: TestRule = RuleChain.outerRule(register).around(compose)

    // Synthetic workspace only. These previews are uploaded to Actions.
    private val today = LocalDate.of(2026, 12, 16)
    private fun day(offset: Long) = today.plusDays(offset).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val notes = listOf(
        mapOf("id" to "n1", "title" to "周末露营", "pinned" to true, "notebook" to "生活",
            "content" to "周六早上八点出发，湖边集合。\n- [x] 预订营地\n- [ ] 带好折叠椅", "updatedAt" to day(-1)),
        mapOf("id" to "n2", "title" to "分享会准备", "pinned" to false, "notebook" to "工作",
            "content" to "先演示手机和电脑互传，再留十分钟答疑。\n记得带投影转接头。", "updatedAt" to day(0)),
        mapOf("id" to "n3", "title" to "街角的面包店", "content" to "桂花米酿吐司每天下午四点出炉。", "updatedAt" to day(-3)),
        mapOf("id" to "n4", "title" to "冬日散步路线", "notebook" to "生活",
            "content" to "从老车站出发，沿河走到图书馆。", "updatedAt" to day(-4)),
    )
    private val tasks = listOf(
        mapOf("id" to "t1", "title" to "寄出样书", "completed" to false, "dueAt" to day(-1),
            "important" to true, "details" to "把签收单放进信封", "steps" to "- [x] 核对地址\n- [ ] 预约取件"),
        mapOf("id" to "t2", "title" to "整理会议纪要", "completed" to false, "dueAt" to day(0),
            "steps" to "- [ ] 汇总反馈\n- [ ] 发给参会人"),
        mapOf("id" to "t3", "title" to "还书", "completed" to false, "dueAt" to day(1)),
        mapOf("id" to "t4", "title" to "挑选照片", "completed" to false),
        mapOf("id" to "t5", "title" to "购买邮票", "completed" to true, "important" to true, "dueAt" to day(0)),
    )

    @Test fun noteBodySearchOpensTheMatchingRecord() {
        var opened: String? = null
        show {
            WorkspaceList(false, notes, today, false, onEdit = { opened = it["id"] as String },
                onChange = {}, onCreate = {})
        }
        compose.onNodeWithText("周末露营").assertIsDisplayed()
        compose.onNodeWithText("分享会准备").assertIsDisplayed()
        capture("notes")
        compose.onNode(hasSetTextAction()).performTextReplacement("转接头")
        compose.onNodeWithText("周末露营").assertDoesNotExist()
        compose.onNodeWithText("分享会准备").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("n2", opened) }
    }

    @Test fun emptyChecklistNeedsRealContentOrATitle() {
        show { WorkspaceEditor(false, emptyMap(), emptyList(), false, {}, {}, null) }
        compose.onNodeWithText("清单").performClick()
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithContentDescription("笔记标题").performTextReplacement("购物清单")
        compose.onNodeWithText("保存").assertIsEnabled()
    }

    @Test fun changingListHostKeepsSearchAndNotebookAcrossLoading() {
        val state = WorkspaceListState()
        var split by mutableStateOf(false)
        var loading by mutableStateOf(false)
        show {
            key(split) {
                WorkspaceList(false, if (loading) emptyList() else notes, today, false, {}, {}, {},
                    state = state, loading = loading)
            }
        }
        compose.onNodeWithText("工作  1").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("转接头")
        compose.runOnIdle { split = true; loading = true }
        compose.runOnIdle { loading = false }
        compose.onNodeWithText("分享会准备").assertIsDisplayed()
        compose.onNodeWithText("周末露营").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("转接头", state.query)
            assertEquals("工作", state.notebook)
        }
    }

    @Test fun creationWaitsForItsRowThenRevealsItBeyondTheFirstScreen() {
        val state = WorkspaceListState().apply { view = TaskView.Completed; query = "邮票" }
        val overdue = (1..24).map { tasks.first() + ("id" to "due-$it") }
        var rows by mutableStateOf<List<WorkspaceRow>>(tasks + overdue)
        val added = mapOf("id" to "new", "title" to "新建待办", "completed" to false)
        show { WorkspaceList(true, rows, today, false, {}, {}, {}, state = state) }
        compose.onNodeWithText("购买邮票").assertIsDisplayed()
        compose.runOnIdle { state.created(true, added, today) }
        compose.runOnIdle {
            assertEquals(TaskView.Open, state.view)
            assertEquals("", state.query)
            assertEquals("new", state.revealId)
            rows = rows + added
        }
        compose.onNodeWithText("新建待办").assertIsDisplayed()
        compose.runOnIdle { assertNull(state.revealId) }
    }

    @Test fun creatingOnlyClearsIncompatibleFilters() {
        val state = WorkspaceListState().apply { view = TaskView.Today; query = "反馈" }
        state.created(true, tasks[1], today)
        assertEquals(TaskView.Today, state.view)
        assertEquals("反馈", state.query)
        state.created(true, tasks.last(), today)
        assertEquals(TaskView.Completed, state.view)
        assertEquals("", state.query)
        val books = WorkspaceListState().apply { notebook = "生活"; query = "露营" }
        books.created(false, notes.first(), today)
        assertEquals("生活", books.notebook)
        assertEquals("露营", books.query)
        books.created(false, notes[1], today)
        assertNull(books.notebook)
        assertEquals("", books.query)
        assertNotEquals(workspaceBookLabel("未分类"), workspaceBookLabel(""))
        assertNotEquals(workspaceBookLabel("全部"), "全部")
    }

    @Test fun deletingTheLastTaskDoesNotLeaveAnInvisibleCompletedFilter() {
        val state = WorkspaceListState().apply { view = TaskView.Completed }
        var rows by mutableStateOf(listOf(tasks.last()))
        show { WorkspaceList(true, rows, today, false, {}, {}, {}, state = state) }
        compose.onNodeWithText("购买邮票").assertIsDisplayed()
        compose.runOnIdle { rows = emptyList() }
        compose.onNodeWithText("添加待办").assertIsDisplayed()
        compose.runOnIdle { assertEquals(TaskView.Open, state.view) }
    }

    @Test fun importantViewExcludesCompletedTasksAndKeepsStepsWhenCheckingOff() {
        var changed: Map<String, Any?>? = null
        show {
            WorkspaceList(true, tasks, today, false, onEdit = {}, onChange = { changed = it }, onCreate = {})
        }
        compose.onNodeWithText("整理会议纪要").assertIsDisplayed()
        compose.onNodeWithText("寄出样书").assertIsDisplayed()
        capture("tasks")
        compose.onNode(hasText("重要", substring = true) and hasClickAction()).performClick()
        compose.onNodeWithText("整理会议纪要").assertDoesNotExist()
        compose.onNodeWithText("购买邮票").assertDoesNotExist()
        compose.onNodeWithContentDescription("完成寄出样书").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals("t1", changed?.get("id"))
            assertEquals(true, changed?.get("completed"))
            assertEquals(tasks.first()["steps"], changed?.get("steps"))
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
    fun narrowLargeTextListsStillExposeContentAndCompletion() {
        var todo by mutableStateOf(false)
        show(dark = true, scale = 1.5f) {
            key(todo) {
                WorkspaceList(todo, if (todo) tasks else notes, today, false, {}, {}, {})
            }
        }
        compose.onNodeWithText("周末露营").assertIsDisplayed()
        capture("notes-narrow-dark")
        compose.runOnIdle { todo = true }
        compose.onNodeWithContentDescription("完成寄出样书").assertIsDisplayed().assertHasClickAction()
        val title = compose.onNodeWithText("寄出样书", useUnmergedTree = true).assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(title.left.value >= 0f && title.right > title.left && title.right.value <= 320f)
        capture("tasks-narrow-dark")
    }

    @Test fun continuingADraftPreservesNotebookAndMultilineBody() {
        var saved: Map<String, Any?>? = null
        show {
            WorkspaceEditor(false, notes.first(), listOf("生活", "工作"), false,
                onDismiss = { fail("Dismissed a dirty draft") }, onSave = { saved = it }, onDelete = {})
        }
        compose.onNodeWithContentDescription("笔记正文").assertIsDisplayed()
        capture("note-editor")
        val body = "周六早上八点出发。\n\n- [x] 预订营地\n- [ ] 带好折叠椅"
        compose.onNodeWithContentDescription("笔记正文").performTextReplacement(body)
        compose.onNodeWithText("预览").performClick()
        compose.onNodeWithText("已完成 1 / 2").assertIsDisplayed()
        capture("note-preview")
        compose.onNodeWithText("带好折叠椅").performClick()
        compose.onNodeWithText("已完成 2 / 2").assertIsDisplayed()
        compose.onNodeWithContentDescription("关闭编辑").performClick()
        compose.onNodeWithText("继续编辑").assertIsDisplayed().performClick()
        compose.runOnIdle { assertNull(saved) }
        compose.onNodeWithText("保存").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(body.replace("[ ]", "[x]"), saved?.get("content"))
            assertEquals("生活", saved?.get("notebook"))
            assertEquals(true, saved?.get("pinned"))
        }
    }

    @Test fun checklistFormattingAndReturnOnlyChangeSelectedLines() {
        val selected = TextFieldValue("起点\n相机\n地图\n终点", TextRange(3, 8))
        val formatted = formatWorkspaceList(selected, checklist = true)
        assertEquals("起点\n- [ ] 相机\n- [ ] 地图\n终点", formatted.text)
        assertEquals(selected, formatWorkspaceList(formatted, checklist = true))

        fun atEnd(text: String) = TextFieldValue(text, TextRange(text.length))
        val checked = atEnd("- [x] 核对地址")
        val next = continueWorkspaceList(checked, atEnd(checked.text + "\n"))
        assertEquals(atEnd(checked.text + "\n- [ ] "), next)
        assertEquals(atEnd(checked.text + "\n"), continueWorkspaceList(next, atEnd(next.text + "\n")))
        val pasted = atEnd(checked.text + "\n其他内容")
        assertEquals(pasted, continueWorkspaceList(checked, pasted))
    }

    @Test fun taskEditorUpdatesIndividualStepsWithoutCompletingTheParent() {
        var saved: Map<String, Any?>? = null
        show(dark = true) {
            WorkspaceEditor(true, tasks.first(), emptyList(), false, {}, { saved = it }, {})
        }
        compose.onNodeWithContentDescription("待办内容").assertIsDisplayed()
        capture("task-editor-dark")
        compose.onNodeWithContentDescription("完成步骤 2").performScrollTo().performClick()
        compose.onNodeWithText("保存").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals("- [x] 核对地址\n- [x] 预约取件", saved?.get("steps"))
            assertEquals(false, saved?.get("completed"))
            assertEquals(true, saved?.get("important"))
            assertEquals(day(-1), saved?.get("dueAt"))
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w960dp-h540dp-land-mdpi")
    fun landscapeCanOpenANoteAndReturnToTheList() {
        var editing by mutableStateOf<Map<String, Any?>?>(null)
        var todo by mutableStateOf(false)
        show {
            val note = editing
            if (note == null) {
                WorkspaceList(todo, if (todo) tasks else notes, today, false,
                    onEdit = { editing = it }, onChange = {}, onCreate = {})
            } else {
                WorkspaceEditor(false, note, listOf("生活", "工作"), false, { editing = null }, {}, {})
            }
        }
        compose.onNodeWithText("周末露营").assertIsDisplayed()
        capture("notes-landscape")
        compose.onNodeWithText("周末露营").performClick()
        compose.onNodeWithContentDescription("笔记正文").assertIsDisplayed()
        compose.onNodeWithText("保存").assertIsDisplayed()
        capture("note-editor-landscape")
        compose.onNodeWithContentDescription("关闭编辑").performClick()
        compose.onNodeWithText("周末露营").assertIsDisplayed()
        compose.runOnIdle { todo = true }
        compose.onNodeWithContentDescription("完成寄出样书").assertIsDisplayed()
        capture("tasks-landscape")
    }

    private fun show(dark: Boolean = false, scale: Float = 1f, content: @Composable () -> Unit) {
        compose.setContent {
            val colors = originalPalette(0xff6750a4L, dark)
            CompositionLocalProvider(LocalDensity provides hingeFontDensity(LocalDensity.current, scale)) {
                MaterialTheme(colorScheme = colors, typography = hingeTypography(0, colors, 0)) {
                    Surface(Modifier.fillMaxSize(), content = content)
                }
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        compose.runOnUiThread {
            val root = WindowInspector.getGlobalWindowViews().last { it.width > 0 && it.height > 0 }
            val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            try {
                root.draw(Canvas(image))
                val file = java.io.File("build/parity/workspace-$name.png")
                file.parentFile?.mkdirs()
                file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
    }
}
