using Hinge.Core;

namespace Hinge.Tests;

public class WorkspaceNoteMarkdownTests
{
    [Fact]
    public void ParsesHeadingsListsQuotesCodeTablesAndTags()
    {
        var md = """
            # 标题一
            ## 标题二

            这是一段 **加粗** 和 #工作 标签。

            - [ ] 待办 A
              - [x] 子项 B
            - 无序项
            1. 第一条
            2. 第二条

            > 引用第一行

            ```csharp
            var x = 1;
            ```

            | 名称 | 数量 |
            | --- | --- |
            | 苹果 | 3 |

            ---
            """;
        var blocks = WorkspaceNoteMarkdown.ParseBlocks(md);
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.Heading && b.Level == 1 && b.Text == "标题一");
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.Heading && b.Level == 2 && b.Text == "标题二");
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.CheckItem && !b.Done && b.Indent == 0 && b.Text == "待办 A");
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.CheckItem && b.Done && b.Indent == 1 && b.Text == "子项 B");
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.OrderedItem && b.Number == 2 && b.Text == "第二条");
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.Quote && b.Text.Contains("引用第一行"));
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.CodeBlock && b.Language == "csharp");
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.Table && b.Headers?.Count == 2 && b.Rows?.Count == 1);
        Assert.Contains(blocks, b => b.Kind == NoteBlockKind.Divider);
        Assert.Equal(["工作"], WorkspaceNoteMarkdown.ExtractTags(md));
    }

    [Fact]
    public void QiliIcalRoundTripsRRuleValarmAndSplitMerge()
    {
        var start = new DateTimeOffset(2026, 12, 27, 6, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var end = start + 3_600_000L;
        var a = QiliIcal.BuildSimpleEvent("u1@hinge", "周会", start, end, false, "A室", "议程", rrule: "FREQ=WEEKLY", reminderMinutes: [15]);
        var withCustom = a.Replace("END:VEVENT", "X-CUSTOM:keep\r\nEND:VEVENT");
        var updated = QiliIcal.BuildSimpleEvent("u1@hinge", "周会2", start, end, false, "B室", "新议程", previousIcs: withCustom, rrule: "FREQ=WEEKLY", reminderMinutes: [30]);
        Assert.Contains("X-CUSTOM:keep", updated);
        Assert.Contains("SEQUENCE:1", updated);
        var parsed = QiliIcal.Parse(updated);
        Assert.Equal("周会2", parsed.Title);
        Assert.Equal([30], parsed.ReminderMinutes);
        Assert.Equal("每周重复", QiliIcal.DescribeRRule(parsed.RRule));

        var b = QiliIcal.BuildSimpleEvent("u2@hinge", "第二条", start + 7_200_000L, start + 10_800_000L, false, "", "");
        var merged = QiliIcal.MergeCalendarIcs([a, b]);
        var split = QiliIcal.SplitCalendarIcs(merged);
        Assert.Equal(2, split.Count);
    }
}
