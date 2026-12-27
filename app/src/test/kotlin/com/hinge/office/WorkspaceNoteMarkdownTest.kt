package com.hinge.office

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class WorkspaceNoteMarkdownTest {
    @Test
    fun parsesHeadingsListsQuotesCodeTablesAndDividers() {
        val md = """
            # 标题一
            ## 标题二

            这是一段 **加粗** 和 #工作 标签。

            - [ ] 待办 A
              - [x] 子项 B
            - 无序项
            1. 第一条
            2. 第二条

            > 引用第一行
            > 引用第二行

            ```kotlin
            val x = 1
            ```

            | 名称 | 数量 |
            | --- | --- |
            | 苹果 | 3 |

            ---
        """.trimIndent()
        val blocks = parseNoteBlocks(md)
        assertTrue(blocks.any { it is NoteBlock.Heading && it.level == 1 && it.text == "标题一" })
        assertTrue(blocks.any { it is NoteBlock.Heading && it.level == 2 && it.text == "标题二" })
        assertTrue(blocks.any { it is NoteBlock.CheckItem && !it.done && it.indent == 0 && it.text == "待办 A" })
        assertTrue(blocks.any { it is NoteBlock.CheckItem && it.done && it.indent == 1 && it.text == "子项 B" })
        assertTrue(blocks.any { it is NoteBlock.BulletItem && it.text == "无序项" })
        assertTrue(blocks.any { it is NoteBlock.OrderedItem && it.number == 2 && it.text == "第二条" })
        assertTrue(blocks.any { it is NoteBlock.Quote && it.text.contains("引用第一行") })
        assertTrue(blocks.any { it is NoteBlock.CodeBlock && it.language == "kotlin" && it.code == "val x = 1" })
        assertTrue(blocks.any { it is NoteBlock.Table && it.headers == listOf("名称", "数量") && it.rows.first() == listOf("苹果", "3") })
        assertTrue(blocks.any { it === NoteBlock.Divider })
        assertEquals(listOf("工作"), extractNoteTags(md))
    }

    @Test
    fun stripsMarkdownForCardPreviewsAndIgnoresCodeBlockTags() {
        assertEquals("重点内容", stripMarkdownForPreview("## **重点**内容"))
        assertEquals("☑ 已完成", stripMarkdownForPreview("- [x] 已完成"))
        assertEquals("", stripMarkdownForPreview("---"))
        val codeOnly = "```\n#notATag\n```\n正文 #真实标签 #123"
        assertEquals(listOf("真实标签"), extractNoteTags(codeOnly))
    }

    @Test
    fun orderedListAndQuoteContinueSmartly() {
        val oldOrd = TextFieldValue("1. 第一项", TextRange(6))
        val nextOrd = TextFieldValue("1. 第一项\n", TextRange(7))
        val contOrd = continueNoteMarkdown(oldOrd, nextOrd)
        assertEquals("1. 第一项\n2. ", contOrd.text)

        val oldQuote = TextFieldValue("> 摘录", TextRange(4))
        val nextQuote = TextFieldValue("> 摘录\n", TextRange(5))
        val contQuote = continueNoteMarkdown(oldQuote, nextQuote)
        assertEquals("> 摘录\n> ", contQuote.text)

        val oldEmptyOrd = TextFieldValue("2. ", TextRange(3))
        val nextEmptyOrd = TextFieldValue("2. \n", TextRange(4))
        assertEquals("", continueNoteMarkdown(oldEmptyOrd, nextEmptyOrd).text)
    }

    @Test
    fun wrapSelectionAndIndentWork() {
        val v = TextFieldValue("你好世界", TextRange(2, 4))
        val bold = wrapNoteSelection(v, "**", "**", "加粗")
        assertEquals("你好**世界**", bold.text)
        val unbold = wrapNoteSelection(bold, "**", "**", "加粗")
        assertEquals("你好世界", unbold.text)

        val indented = indentNoteLines(TextFieldValue("- 项", TextRange(3)), outdent = false)
        assertEquals("  - 项", indented.text)
        val outdented = indentNoteLines(indented, outdent = true)
        assertEquals("- 项", outdented.text)
    }
}
