using Hinge.Core;
using System.Text.Json;

namespace Hinge.Tests;

public class WorkspaceOrganizerTests
{
    private static readonly DateTime Today = new(2026, 12, 16);
    private static long At(int days, int hours = 0) =>
        new DateTimeOffset(Today.AddDays(days).AddHours(hours)).ToUnixTimeMilliseconds();

    [Fact]
    public void LegacyRecordsAreUnfiledAndNewFieldsSurviveQuickActions()
    {
        var note = JsonSerializer.Deserialize<RemoteWorkspaceNote>(
            """{"id":"n","title":"title","content":"note","updatedAt":123,"pinned":true}""")!;
        Assert.Equal("", note.Notebook);
        var task = JsonSerializer.Deserialize<RemoteWorkspaceTask>(
            """{"id":"t","title":"task","updatedAt":456,"completed":false}""")!;
        Assert.False(task.Important);
        Assert.Null(task.DueAt);
        Assert.Equal("", task.Steps);
        Assert.Equal("", task.Details);

        var edited = task with { Steps = "- [ ] 试用", Details = "链接", DueAt = At(1), Important = true };
        var complete = edited with { Completed = true };
        var payload = JsonSerializer.SerializeToElement(complete);
        Assert.Equal("链接", payload.GetProperty("details").GetString());
        Assert.Equal("- [ ] 试用", payload.GetProperty("steps").GetString());
        Assert.True(payload.GetProperty("important").GetBoolean());
        Assert.True(payload.GetProperty("completed").GetBoolean());
        Assert.Equal(At(1), payload.GetProperty("dueAt").GetInt64());
        Assert.False(payload.TryGetProperty("expectedUpdatedAt", out _));
        var moved = note with { Notebook = "日记", Pinned = false };
        Assert.Equal("日记", JsonSerializer.SerializeToElement(moved).GetProperty("notebook").GetString());
    }

    [Fact]
    public void SearchAndBookFilterCombineWithPinnedFirstThenMostRecent()
    {
        var first = new RemoteWorkspaceNote { Title = "A", Content = "Travel", Pinned = true, Notebook = "出差" };
        var second = new RemoteWorkspaceNote { Title = "B", Content = "travel", UpdatedAt = 6 };
        var third = second with { Title = "C", UpdatedAt = 10, Notebook = "出差" };
        var all = new[] { second, third, first };
        Assert.Equal(new[] { first, third, second }, WorkspaceOrganizer.Notes(all, null, " travel "));
        Assert.Equal(new[] { first, third }, WorkspaceOrganizer.Notes(all, "出差", ""));
        Assert.Equal(new[] { first, third }, WorkspaceOrganizer.Notes(all, null, "出差"));
        Assert.Equal(new[] { second }, WorkspaceOrganizer.Notes(all, "", "b"));
        Assert.Empty(WorkspaceOrganizer.Notes(all, "出差", "B"));
    }

    [Fact]
    public void NotesOnlyRecognizeChecklistLinesAndToggleOneMarkerWithoutReformatting()
    {
        const string text = "  段落\r\n  - [X] 第一项\r\n\r\n\t- [ ] second\n- [ ]no-space\r普通文本";
        var lines = WorkspaceChecklist.Read(text, false).ToArray();
        Assert.Equal(2, lines.Length);
        Assert.True(lines[0].Done);
        Assert.Equal("second", lines[1].Label);
        var changed = WorkspaceChecklist.SetNoteCheck(text, lines[1], true);
        Assert.Equal(text.Replace("[ ] second", "[x] second"), changed);
        Assert.Equal(text, WorkspaceChecklist.SetNoteCheck(changed, lines[1], false));
        Assert.Empty(WorkspaceChecklist.Read("清单 - [x] 1\n- [o] 2", false));
    }

    [Fact]
    public void StepsIncludePlainLinesWithoutCountingBlankLines()
    {
        var steps = WorkspaceChecklist.Read("提交\r\n  \n- [x] 讨论\r- [ ] 核对", true).ToArray();
        Assert.Equal(new[] { "提交", "讨论", "核对" }, steps.Select(item => item.Label));
        Assert.Equal(new[] { false, true, false }, steps.Select(item => item.Done));
    }

    [Fact]
    public void LocalCalendarDayDeterminesGroupingAndImportantBreaksTies()
    {
        var past = new RemoteWorkspaceTask { Title = "昨天", DueAt = At(-1, 23) };
        var today = new RemoteWorkspaceTask { Title = "今天", DueAt = At(0), UpdatedAt = 10 };
        var star = today with { Title = "资料", Important = true, DueAt = At(0, 23), UpdatedAt = 5, Details = "Report" };
        var later = new RemoteWorkspaceTask { Title = "明天", DueAt = At(1), Steps = "- [x] 签名" };
        var undated = new RemoteWorkspaceTask { Title = "无日期" };
        var done = star with { Title = "已完成", Completed = true };
        var all = new[] { later, done, today, undated, star, past };
        var open = WorkspaceOrganizer.Tasks(all, WorkspaceTaskFilter.Open, "", Today).ToArray();
        Assert.Equal(new[] { WorkspaceTaskGroup.Overdue, WorkspaceTaskGroup.Today,
            WorkspaceTaskGroup.Later, WorkspaceTaskGroup.Undated }, open.Select(group => group.Key));
        Assert.Equal(new[] { star, today }, open[1].ToArray());
        Assert.Equal(new[] { star, today }, WorkspaceOrganizer.Tasks(all, WorkspaceTaskFilter.Today, "", Today).Single().ToArray());
        Assert.Equal(star, WorkspaceOrganizer.Tasks(all, WorkspaceTaskFilter.Important, "report", Today).Single().Single());
        Assert.Equal(later, WorkspaceOrganizer.Tasks(all, WorkspaceTaskFilter.Open, "签名", Today).Single().Single());
        Assert.Equal(done, WorkspaceOrganizer.Tasks(all, WorkspaceTaskFilter.Completed, "", Today).Single().Single());
        Assert.Equal(WorkspaceTaskGroup.Overdue, WorkspaceOrganizer.Group(star, Today.AddDays(1)));
        Assert.Equal(WorkspaceTaskGroup.Undated, WorkspaceOrganizer.Group(undated with { DueAt = long.MaxValue }, Today));
    }
}
