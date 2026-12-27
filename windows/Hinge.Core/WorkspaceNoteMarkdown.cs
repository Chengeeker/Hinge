using System.Text.RegularExpressions;

namespace Hinge.Core;

public sealed record NoteTemplate(string Id, string Label, string Title, string Body);

public enum NoteBlockKind
{
    Heading,
    Paragraph,
    CheckItem,
    BulletItem,
    OrderedItem,
    Quote,
    CodeBlock,
    Table,
    Divider,
}

public sealed record NoteBlock(
    NoteBlockKind Kind,
    string Text = "",
    int Level = 0,
    int LineIndex = -1,
    int Indent = 0,
    int Number = 0,
    bool Done = false,
    string Language = "",
    IReadOnlyList<string>? Headers = null,
    IReadOnlyList<IReadOnlyList<string>>? Rows = null);

public enum NoteSortMode
{
    UpdatedDesc,
    TitleAsc,
    UpdatedAsc,
}

public static partial class WorkspaceNoteMarkdown
{
    public static IReadOnlyList<NoteTemplate> Templates =>
    [
        new("checklist", "待办模板", "待办清单", "## 待完成\n- [ ] 第一项\n- [ ] 第二项\n- [ ] 第三项\n\n## 备注\n"),
        new("meeting", "会议纪要", "会议纪要", $"> 时间：{DateTime.Now:yyyy-MM-dd HH:mm}\n> 参会人：\n\n## 议题\n1. \n\n## 结论\n- \n\n## 行动项\n- [ ] \n"),
        new("daily", "每日复盘", "每日复盘", "## 今日重点\n- [ ] \n\n## 完成与收获\n- \n\n## 明日计划\n- [ ] \n\n#复盘\n"),
        new("reading", "读书笔记", "读书笔记", "> 作者 / 来源：\n\n## 核心观点\n- \n\n## 精彩摘录\n> \n\n## 思考\n\n#阅读\n"),
        new("packing", "出行购物", "出行清单", "## 证件与电子\n- [ ] 身份证\n- [ ] 手机与充电器\n\n## 生活用品\n- [ ] \n\n## 待购\n- [ ] \n"),
    ];

    private static readonly Regex HeadingRx = new(@"^(#{1,3})[ \t]+(.+?)[ \t]*$", RegexOptions.Compiled);
    private static readonly Regex CheckRx = new(@"^([ \t]*)-[ \t]+\[([ xX])\][ \t]?(.*)$", RegexOptions.Compiled);
    private static readonly Regex OrderedRx = new(@"^([ \t]*)(\d+)\.[ \t]+(.*)$", RegexOptions.Compiled);
    private static readonly Regex BulletRx = new(@"^([ \t]*)[-*+][ \t]+(.*)$", RegexOptions.Compiled);
    private static readonly Regex QuoteRx = new(@"^>[ \t]?(.*)$", RegexOptions.Compiled);
    private static readonly Regex DividerRx = new(@"^[ \t]*(?:[-*_][ \t]*){3,}$", RegexOptions.Compiled);
    private static readonly Regex FenceRx = new(@"^```([a-zA-Z0-9_+-]*)[ \t]*$", RegexOptions.Compiled);
    private static readonly Regex TableSepRx = new(@"^\|?[ \t]*:?-+:?[ \t]*(?:\|[ \t]*:?-+:?[ \t]*)+\|?[ \t]*$", RegexOptions.Compiled);
    private static readonly Regex TagRx = new(@"(?:^|[\s，。；！？、])#([\p{L}\p{N}_-]{1,24})", RegexOptions.Compiled);

    public static IReadOnlyList<string> ExtractTags(string? text)
    {
        if (string.IsNullOrWhiteSpace(text)) return [];
        var tags = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var inCode = false;
        foreach (var raw in text.ReplaceLineEndings("\n").Split('\n'))
        {
            var trimmed = raw.Trim();
            if (trimmed.StartsWith("```", StringComparison.Ordinal)) { inCode = !inCode; continue; }
            if (inCode || HeadingRx.IsMatch(trimmed)) continue;
            foreach (Match m in TagRx.Matches(raw))
            {
                var name = m.Groups[1].Value;
                if (name.Any(c => !char.IsDigit(c)) && seen.Add(name))
                    tags.Add(name);
            }
        }
        return tags;
    }

    public static string StripForPreview(string? line)
    {
        if (string.IsNullOrWhiteSpace(line)) return string.Empty;
        var trimmed = line.Trim();
        if (DividerRx.IsMatch(trimmed) || trimmed.StartsWith("```", StringComparison.Ordinal)) return string.Empty;
        var cm = CheckRx.Match(trimmed);
        if (cm.Success) return (cm.Groups[2].Value != " " ? "☑ " : "☐ ") + StripInline(cm.Groups[3].Value);
        var hm = HeadingRx.Match(trimmed);
        if (hm.Success) return StripInline(hm.Groups[2].Value);
        var qm = QuoteRx.Match(trimmed);
        if (qm.Success) return StripInline(qm.Groups[1].Value);
        var om = OrderedRx.Match(trimmed);
        if (om.Success) return $"{om.Groups[2].Value}. {StripInline(om.Groups[3].Value)}";
        var bm = BulletRx.Match(trimmed);
        if (bm.Success) return "• " + StripInline(bm.Groups[2].Value);
        return StripInline(trimmed);
    }

    public static string StripInline(string text)
    {
        text = Regex.Replace(text, @"\[([^\]]+)]\(([^)]+)\)", "$1");
        text = Regex.Replace(text, @"\*\*(.+?)\*\*", "$1");
        text = Regex.Replace(text, @"__(.+?)__", "$1");
        text = Regex.Replace(text, @"~~(.+?)~~", "$1");
        text = Regex.Replace(text, @"==(.+?)==", "$1");
        text = Regex.Replace(text, @"`([^`]+)`", "$1");
        text = Regex.Replace(text, @"(?<!\*)\*([^*]+)\*(?!\*)", "$1");
        return text;
    }

    public static IReadOnlyList<NoteBlock> ParseBlocks(string? text)
    {
        if (string.IsNullOrWhiteSpace(text)) return [];
        var lines = text.ReplaceLineEndings("\n").Split('\n');
        var blocks = new List<NoteBlock>();
        var para = new List<string>();
        var quote = new List<string>();

        void FlushPara()
        {
            if (para.Count == 0) return;
            blocks.Add(new(NoteBlockKind.Paragraph, Text: string.Join("\n", para)));
            para.Clear();
        }
        void FlushQuote()
        {
            if (quote.Count == 0) return;
            blocks.Add(new(NoteBlockKind.Quote, Text: string.Join("\n", quote)));
            quote.Clear();
        }
        static int IndentLevel(string lead) => lead.Sum(c => c == '\t' ? 2 : 1) / 2;
        static string[] SplitRow(string line) => line.Trim().Trim('|').Split('|').Select(s => s.Trim()).ToArray();

        for (var i = 0; i < lines.Length;)
        {
            var raw = lines[i];
            var trimmed = raw.Trim();
            var fence = FenceRx.Match(trimmed);
            if (fence.Success)
            {
                FlushPara(); FlushQuote();
                var lang = fence.Groups[1].Value;
                var code = new List<string>();
                i++;
                while (i < lines.Length && !lines[i].Trim().StartsWith("```", StringComparison.Ordinal))
                    code.Add(lines[i++]);
                if (i < lines.Length) i++;
                blocks.Add(new(NoteBlockKind.CodeBlock, Text: string.Join("\n", code), Language: lang));
                continue;
            }
            if (trimmed.Length == 0) { FlushPara(); FlushQuote(); i++; continue; }
            if (DividerRx.IsMatch(trimmed)) { FlushPara(); FlushQuote(); blocks.Add(new(NoteBlockKind.Divider)); i++; continue; }
            if (i + 1 < lines.Length && raw.Contains('|') && TableSepRx.IsMatch(lines[i + 1].Trim()))
            {
                FlushPara(); FlushQuote();
                var headers = SplitRow(raw);
                i += 2;
                var rows = new List<IReadOnlyList<string>>();
                while (i < lines.Length && !string.IsNullOrWhiteSpace(lines[i]) && lines[i].Contains('|'))
                    rows.Add(SplitRow(lines[i++]));
                blocks.Add(new(NoteBlockKind.Table, Headers: headers, Rows: rows));
                continue;
            }
            var h = HeadingRx.Match(trimmed);
            if (h.Success) { FlushPara(); FlushQuote(); blocks.Add(new(NoteBlockKind.Heading, Text: h.Groups[2].Value, Level: h.Groups[1].Length)); i++; continue; }
            var q = QuoteRx.Match(raw);
            if (q.Success) { FlushPara(); quote.Add(q.Groups[1].Value); i++; continue; }
            FlushQuote();
            var c = CheckRx.Match(raw);
            if (c.Success) { FlushPara(); blocks.Add(new(NoteBlockKind.CheckItem, Text: c.Groups[3].Value, LineIndex: i, Indent: IndentLevel(c.Groups[1].Value), Done: c.Groups[2].Value != " ")); i++; continue; }
            var o = OrderedRx.Match(raw);
            if (o.Success) { FlushPara(); blocks.Add(new(NoteBlockKind.OrderedItem, Text: o.Groups[3].Value, Indent: IndentLevel(o.Groups[1].Value), Number: int.TryParse(o.Groups[2].Value, out var n) ? n : 1)); i++; continue; }
            var b = BulletRx.Match(raw);
            if (b.Success) { FlushPara(); blocks.Add(new(NoteBlockKind.BulletItem, Text: b.Groups[2].Value, Indent: IndentLevel(b.Groups[1].Value))); i++; continue; }
            para.Add(raw);
            i++;
        }
        FlushPara(); FlushQuote();
        return blocks;
    }

    public static string ToggleCheckLine(string content, int lineIndex)
    {
        var normalized = content.ReplaceLineEndings("\n");
        var lines = normalized.Split('\n');
        if (lineIndex < 0 || lineIndex >= lines.Length) return content;
        var m = CheckRx.Match(lines[lineIndex]);
        if (!m.Success) return content;
        var nextMark = m.Groups[2].Value == " " ? "x" : " ";
        lines[lineIndex] = $"{m.Groups[1].Value}- [{nextMark}] {m.Groups[3].Value}";
        return string.Join("\n", lines);
    }

    public static (string Text, int SelStart, int SelLength) WrapSelection(string text, int selStart, int selLength, string prefix, string suffix, string placeholder)
    {
        selStart = Math.Clamp(selStart, 0, text.Length);
        selLength = Math.Clamp(selLength, 0, text.Length - selStart);
        if (selLength == 0)
        {
            var insert = prefix + placeholder + suffix;
            return (text.Insert(selStart, insert), selStart + prefix.Length, placeholder.Length);
        }
        var selected = text.Substring(selStart, selLength);
        if (selected.StartsWith(prefix, StringComparison.Ordinal) && selected.EndsWith(suffix, StringComparison.Ordinal) && selected.Length >= prefix.Length + suffix.Length)
        {
            var inner = selected[prefix.Length..^suffix.Length];
            return (text.Remove(selStart, selLength).Insert(selStart, inner), selStart, inner.Length);
        }
        var wrapped = prefix + selected + suffix;
        return (text.Remove(selStart, selLength).Insert(selStart, wrapped), selStart, wrapped.Length);
    }

    public static (string Text, int SelStart, int SelLength) ToggleLinePrefix(string text, int selStart, int selLength, string prefix, Regex? clearRx = null)
    {
        var norm = text.ReplaceLineEndings("\n");
        selStart = Math.Clamp(selStart, 0, norm.Length);
        selLength = Math.Clamp(selLength, 0, norm.Length - selStart);
        var lineStart = norm.LastIndexOf('\n', Math.Max(0, selStart - 1)) + 1;
        if (selStart == 0) lineStart = 0;
        var probeEnd = Math.Max(lineStart, selStart + Math.Max(0, selLength - 1));
        var lineEnd = norm.IndexOf('\n', probeEnd);
        if (lineEnd < 0) lineEnd = norm.Length;
        var segment = norm[lineStart..lineEnd].Split('\n');
        var allMatch = segment.All(l => l.StartsWith(prefix, StringComparison.Ordinal));
        var next = string.Join('\n', segment.Select(l =>
            allMatch ? l[prefix.Length..] :
            clearRx != null ? prefix + clearRx.Replace(l, string.Empty, 1) :
            prefix + l));
        var result = norm[..lineStart] + next + norm[lineEnd..];
        return (result, lineStart + next.Length, 0);
    }

    public static (string Text, int SelStart, int SelLength) ToggleOrderedList(string text, int selStart, int selLength)
    {
        var norm = text.ReplaceLineEndings("\n");
        selStart = Math.Clamp(selStart, 0, norm.Length);
        selLength = Math.Clamp(selLength, 0, norm.Length - selStart);
        var lineStart = selStart == 0 ? 0 : norm.LastIndexOf('\n', selStart - 1) + 1;
        var lineEnd = norm.IndexOf('\n', Math.Max(lineStart, selStart + Math.Max(0, selLength - 1)));
        if (lineEnd < 0) lineEnd = norm.Length;
        var segment = norm[lineStart..lineEnd].Split('\n');
        var allOrd = segment.All(l => OrderedRx.IsMatch(l));
        var next = string.Join('\n', segment.Select((l, idx) =>
            allOrd ? OrderedRx.Replace(l, "$1$3", 1) :
            $"{idx + 1}. {Regex.Replace(l, @"^[ \t]*(?:[-*+][ \t]+(?:\[[ xX]][ \t]+)?|\d+\.[ \t]+)", string.Empty).TrimStart()}"));
        return (norm[..lineStart] + next + norm[lineEnd..], lineStart + next.Length, 0);
    }

    public static (string Text, int SelStart, int SelLength) IndentLines(string text, int selStart, int selLength, bool outdent)
    {
        var norm = text.ReplaceLineEndings("\n");
        selStart = Math.Clamp(selStart, 0, norm.Length);
        selLength = Math.Clamp(selLength, 0, norm.Length - selStart);
        var lineStart = selStart == 0 ? 0 : norm.LastIndexOf('\n', selStart - 1) + 1;
        var lineEnd = norm.IndexOf('\n', Math.Max(lineStart, selStart + Math.Max(0, selLength - 1)));
        if (lineEnd < 0) lineEnd = norm.Length;
        var segment = norm[lineStart..lineEnd].Split('\n');
        var next = string.Join('\n', segment.Select(l =>
            outdent ? (l.StartsWith("  ", StringComparison.Ordinal) ? l[2..] : l.StartsWith('\t') || l.StartsWith(' ') ? l[1..] : l) :
            "  " + l));
        return (norm[..lineStart] + next + norm[lineEnd..], lineStart + next.Length, 0);
    }
}
