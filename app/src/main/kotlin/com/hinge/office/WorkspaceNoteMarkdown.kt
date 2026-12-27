package com.hinge.office

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal data class NoteTemplate(
    val id: String,
    val label: String,
    val title: String,
    val body: String,
)

internal val workspaceNoteTemplates: List<NoteTemplate> = listOf(
    NoteTemplate(
        id = "checklist",
        label = "待办模板",
        title = "待办清单",
        body = "## 待完成\n- [ ] 第一项\n- [ ] 第二项\n- [ ] 第三项\n\n## 备注\n",
    ),
    NoteTemplate(
        id = "meeting",
        label = "会议纪要",
        title = "会议纪要",
        body = "> 时间：${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}\n> 参会人：\n\n## 议题\n1. \n\n## 结论\n- \n\n## 行动项\n- [ ] \n",
    ),
    NoteTemplate(
        id = "daily",
        label = "每日复盘",
        title = "每日复盘",
        body = "## 今日重点\n- [ ] \n\n## 完成与收获\n- \n\n## 明日计划\n- [ ] \n\n#复盘\n",
    ),
    NoteTemplate(
        id = "reading",
        label = "读书笔记",
        title = "读书笔记",
        body = "> 作者 / 来源：\n\n## 核心观点\n- \n\n## 精彩摘录\n> \n\n## 思考\n\n#阅读\n",
    ),
    NoteTemplate(
        id = "packing",
        label = "出行购物",
        title = "出行清单",
        body = "## 证件与电子\n- [ ] 身份证\n- [ ] 手机与充电器\n\n## 生活用品\n- [ ] \n\n## 待购\n- [ ] \n",
    ),
)

internal sealed interface NoteBlock {
    data class Heading(val level: Int, val text: String) : NoteBlock
    data class Paragraph(val text: String) : NoteBlock
    data class CheckItem(val lineIndex: Int, val indent: Int, val done: Boolean, val text: String) : NoteBlock
    data class BulletItem(val indent: Int, val text: String) : NoteBlock
    data class OrderedItem(val indent: Int, val number: Int, val text: String) : NoteBlock
    data class Quote(val text: String) : NoteBlock
    data class CodeBlock(val language: String, val code: String) : NoteBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : NoteBlock
    data object Divider : NoteBlock
}

internal enum class NoteSortMode(val label: String) {
    UpdatedDesc("最近编辑"),
    TitleAsc("标题 A–Z"),
    UpdatedAsc("最早编辑"),
}

private val headingRegex = Regex("""^(#{1,3})[ \t]+(.+?)[ \t]*$""")
private val orderedRegex = Regex("""^([ \t]*)(\d+)\.[ \t]+(.*)$""")
private val bulletRegex = Regex("""^([ \t]*)[-*+][ \t]+(.*)$""")
private val quoteRegex = Regex("""^>[ \t]?(.*)$""")
private val dividerRegex = Regex("""^[ \t]*(?:[-*_][ \t]*){3,}$""")
private val fenceRegex = Regex("""^```([a-zA-Z0-9_+-]*)[ \t]*$""")
private val tableSepRegex = Regex("""^\|?[ \t]*:?-+:?[ \t]*(?:\|[ \t]*:?-+:?[ \t]*)+\|?[ \t]*$""")
private val tagRegex = Regex("""(?:^|[\s，。；！？、])#([\p{L}\p{N}_-]{1,24})""")
private val lineBreakChars = charArrayOf('\r', '\n')

internal fun extractNoteTags(text: String): List<String> {
    if (text.isBlank()) return emptyList()
    val tags = linkedSetOf<String>()
    var inCode = false
    for (raw in text.lineSequence()) {
        val trimmed = raw.trim()
        if (trimmed.startsWith("```")) { inCode = !inCode; continue }
        if (inCode || headingRegex.matches(trimmed)) continue
        for (m in tagRegex.findAll(raw)) {
            val name = m.groupValues[1]
            if (name.any { !it.isDigit() }) tags.add(name)
        }
    }
    return tags.toList()
}

internal fun stripMarkdownForPreview(line: String): String {
    val trimmed = line.trim()
    if (trimmed.isEmpty() || dividerRegex.matches(trimmed) || trimmed.startsWith("```")) return ""
    workspaceCheckLine(trimmed)?.let { return (if (it.done) "☑ " else "☐ ") + stripInlineMarkdown(it.text) }
    headingRegex.matchEntire(trimmed)?.let { return stripInlineMarkdown(it.groupValues[2]) }
    quoteRegex.matchEntire(trimmed)?.let { return stripInlineMarkdown(it.groupValues[1]) }
    orderedRegex.matchEntire(trimmed)?.let { return "${it.groupValues[2]}. ${stripInlineMarkdown(it.groupValues[3])}" }
    bulletRegex.matchEntire(trimmed)?.let { return "• ${stripInlineMarkdown(it.groupValues[2])}" }
    return stripInlineMarkdown(trimmed)
}

internal fun stripInlineMarkdown(text: String): String = text
    .replace(Regex("""\[([^\]]+)]\(([^)]+)\)"""), "$1")
    .replace(Regex("""\*\*(.+?)\*\*"""), "$1")
    .replace(Regex("""__(.+?)__"""), "$1")
    .replace(Regex("""~~(.+?)~~"""), "$1")
    .replace(Regex("""==(.+?)=="""), "$1")
    .replace(Regex("""`([^`]+)`"""), "$1")
    .replace(Regex("""(?<!\*)\*([^*]+)\*(?!\*)"""), "$1")

internal fun parseNoteBlocks(text: String): List<NoteBlock> {
    if (text.isBlank()) return emptyList()
    val lines = text.split(Regex("\\r?\\n"))
    val blocks = mutableListOf<NoteBlock>()
    val para = mutableListOf<String>()
    val quote = mutableListOf<String>()
    fun flushPara() {
        if (para.isNotEmpty()) {
            blocks.add(NoteBlock.Paragraph(para.joinToString("\n")))
            para.clear()
        }
    }
    fun flushQuote() {
        if (quote.isNotEmpty()) {
            blocks.add(NoteBlock.Quote(quote.joinToString("\n")))
            quote.clear()
        }
    }
    fun indentLevel(leading: String): Int = leading.sumOf { if (it == '\t') 2 else 1 } / 2
    fun splitTableRow(line: String): List<String> =
        line.trim().trim('|').split('|').map { it.trim() }

    var i = 0
    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()

        val fence = fenceRegex.matchEntire(trimmed)
        if (fence != null) {
            flushPara(); flushQuote()
            val lang = fence.groupValues[1]
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                codeLines.add(lines[i])
                i++
            }
            if (i < lines.size) i++
            blocks.add(NoteBlock.CodeBlock(lang, codeLines.joinToString("\n")))
            continue
        }

        if (trimmed.isEmpty()) {
            flushPara(); flushQuote()
            i++
            continue
        }

        if (dividerRegex.matches(trimmed)) {
            flushPara(); flushQuote()
            blocks.add(NoteBlock.Divider)
            i++
            continue
        }

        // Table detection: header line followed by separator line.
        if (i + 1 < lines.size && '|' in raw && tableSepRegex.matches(lines[i + 1].trim())) {
            flushPara(); flushQuote()
            val headers = splitTableRow(raw)
            i += 2
            val tableRows = mutableListOf<List<String>>()
            while (i < lines.size && lines[i].isNotBlank() && '|' in lines[i]) {
                tableRows.add(splitTableRow(lines[i]))
                i++
            }
            blocks.add(NoteBlock.Table(headers, tableRows))
            continue
        }

        val h = headingRegex.matchEntire(trimmed)
        if (h != null) {
            flushPara(); flushQuote()
            blocks.add(NoteBlock.Heading(h.groupValues[1].length, h.groupValues[2]))
            i++
            continue
        }

        val q = quoteRegex.matchEntire(raw)
        if (q != null) {
            flushPara()
            quote.add(q.groupValues[1])
            i++
            continue
        }
        flushQuote()

        val marker = workspaceListMarker(raw)
        if (marker != null && marker.checkIndex != null) {
            flushPara()
            val lead = raw.take(marker.start)
            val done = raw[marker.checkIndex] != ' '
            blocks.add(NoteBlock.CheckItem(i, indentLevel(lead), done, raw.substring(marker.end)))
            i++
            continue
        }

        val ord = orderedRegex.matchEntire(raw)
        if (ord != null) {
            flushPara()
            blocks.add(NoteBlock.OrderedItem(indentLevel(ord.groupValues[1]), ord.groupValues[2].toIntOrNull() ?: 1, ord.groupValues[3]))
            i++
            continue
        }

        val bul = bulletRegex.matchEntire(raw)
        if (bul != null) {
            flushPara()
            blocks.add(NoteBlock.BulletItem(indentLevel(bul.groupValues[1]), bul.groupValues[2]))
            i++
            continue
        }

        para.add(raw)
        i++
    }
    flushPara(); flushQuote()
    return blocks
}

internal fun wrapNoteSelection(value: TextFieldValue, prefix: String, suffix: String, placeholder: String): TextFieldValue {
    val text = value.text
    val start = value.selection.min
    val end = value.selection.max
    return if (start == end) {
        val insert = prefix + placeholder + suffix
        TextFieldValue(
            text.replaceRange(start, start, insert),
            TextRange(start + prefix.length, start + prefix.length + placeholder.length),
        )
    } else {
        val selected = text.substring(start, end)
        if (selected.startsWith(prefix) && selected.endsWith(suffix) && selected.length >= prefix.length + suffix.length) {
            val inner = selected.substring(prefix.length, selected.length - suffix.length)
            TextFieldValue(text.replaceRange(start, end, inner), TextRange(start, start + inner.length))
        } else {
            val wrapped = prefix + selected + suffix
            TextFieldValue(text.replaceRange(start, end, wrapped), TextRange(start, start + wrapped.length))
        }
    }
}

internal fun toggleNoteLinePrefix(value: TextFieldValue, prefix: String, clearRegex: Regex? = null): TextFieldValue {
    val text = value.text
    val start = text.lastIndexOfAny(lineBreakChars, value.selection.min - 1) + 1
    val end = text.indexOfAny(lineBreakChars, maxOf(value.selection.min, value.selection.max - 1)).let { if (it < 0) text.length else it }
    val lines = text.substring(start, end).lines()
    val allMatch = lines.all { it.startsWith(prefix) }
    val transformed = lines.map { line ->
        when {
            allMatch -> line.removePrefix(prefix)
            clearRegex != null -> prefix + line.replaceFirst(clearRegex, "")
            else -> prefix + line
        }
    }.joinToString("\n")
    val nextText = text.replaceRange(start, end, transformed)
    val nextCursor = if (value.selection.collapsed) (start + transformed.length).coerceAtMost(nextText.length) else start + transformed.length
    return if (value.selection.collapsed) TextFieldValue(nextText, TextRange(nextCursor))
    else TextFieldValue(nextText, TextRange(start, start + transformed.length))
}

internal fun formatNoteOrderedList(value: TextFieldValue): TextFieldValue {
    val text = value.text
    val start = text.lastIndexOfAny(lineBreakChars, value.selection.min - 1) + 1
    val end = text.indexOfAny(lineBreakChars, maxOf(value.selection.min, value.selection.max - 1)).let { if (it < 0) text.length else it }
    val lines = text.substring(start, end).lines()
    val allOrdered = lines.all { orderedRegex.matches(it) }
    val transformed = lines.mapIndexed { idx, line ->
        if (allOrdered) line.replaceFirst(orderedRegex, "$1$3")
        else {
            val clean = line.replaceFirst(Regex("""^([ \t]*)(?:[-*+][ \t]+(?:\[[ xX]][ \t]+)?|\d+\.[ \t]+)"""), "$1")
            "${idx + 1}. ${clean.trimStart()}"
        }
    }.joinToString("\n")
    val nextText = text.replaceRange(start, end, transformed)
    return if (value.selection.collapsed) TextFieldValue(nextText, TextRange(start + transformed.length))
    else TextFieldValue(nextText, TextRange(start, start + transformed.length))
}

internal fun indentNoteLines(value: TextFieldValue, outdent: Boolean): TextFieldValue {
    val text = value.text
    val start = text.lastIndexOfAny(lineBreakChars, value.selection.min - 1) + 1
    val end = text.indexOfAny(lineBreakChars, maxOf(value.selection.min, value.selection.max - 1)).let { if (it < 0) text.length else it }
    val lines = text.substring(start, end).lines()
    val transformed = lines.map { line ->
        if (outdent) when {
            line.startsWith("  ") -> line.drop(2)
            line.startsWith("\t") -> line.drop(1)
            line.startsWith(" ") -> line.drop(1)
            else -> line
        } else "  $line"
    }.joinToString("\n")
    val nextText = text.replaceRange(start, end, transformed)
    return if (value.selection.collapsed) TextFieldValue(nextText, TextRange((value.selection.start + transformed.length - (end - start)).coerceIn(start, start + transformed.length)))
    else TextFieldValue(nextText, TextRange(start, start + transformed.length))
}

internal fun insertNoteBlock(value: TextFieldValue, snippet: String, caretOffsetFromStart: Int? = null): TextFieldValue {
    val text = value.text
    val pos = value.selection.min
    val needLeadingBreak = pos > 0 && text[pos - 1] != '\n' && text[pos - 1] != '\r'
    val prefix = if (needLeadingBreak) "\n" else ""
    val full = prefix + snippet
    val nextText = text.replaceRange(value.selection.min, value.selection.max, full)
    val cursor = if (caretOffsetFromStart != null) value.selection.min + prefix.length + caretOffsetFromStart
    else value.selection.min + full.length
    return TextFieldValue(nextText, TextRange(cursor.coerceIn(0, nextText.length)))
}

/** Smart Return continuation for checklists, bullets, ordered lists (auto-increment), and blockquotes. */
internal fun continueNoteMarkdown(old: TextFieldValue, next: TextFieldValue): TextFieldValue {
    // First reuse existing checklist/bullet continuation for compatibility.
    val listContinued = continueWorkspaceList(old, next)
    if (listContinued !== next) return listContinued

    val cursor = old.selection.start
    val inserted = next.text.length - old.text.length
    if (!old.selection.collapsed || inserted !in 1..2 || next.selection != TextRange(cursor + inserted) ||
        (cursor < old.text.length && old.text[cursor] !in lineBreakChars) ||
        (cursor > 0 && old.text.startsWith("\r\n", cursor - 1))
    ) return next
    if (inserted == 2 && !next.text.startsWith("\r\n", cursor) ||
        inserted == 1 && next.text[cursor] !in lineBreakChars
    ) return next

    val start = old.text.lastIndexOfAny(lineBreakChars, cursor - 1) + 1
    val line = old.text.substring(start, cursor)
    val ord = orderedRegex.matchEntire(line)
    if (ord != null) {
        if (ord.groupValues[3].isBlank()) return TextFieldValue(old.text.removeRange(start, cursor), TextRange(start))
        val prefix = "${ord.groupValues[1]}${(ord.groupValues[2].toIntOrNull() ?: 1) + 1}. "
        val pos = cursor + inserted
        return TextFieldValue(next.text.replaceRange(pos, pos, prefix), TextRange(pos + prefix.length))
    }
    val q = quoteRegex.matchEntire(line)
    if (q != null) {
        if (q.groupValues[1].isBlank()) return TextFieldValue(old.text.removeRange(start, cursor), TextRange(start))
        val prefix = "> "
        val pos = cursor + inserted
        return TextFieldValue(next.text.replaceRange(pos, pos, prefix), TextRange(pos + prefix.length))
    }
    return next
}
