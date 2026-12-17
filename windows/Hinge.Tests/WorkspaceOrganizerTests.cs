using Hinge.Core;
using System.Text.Json;

namespace Hinge.Tests;

public class WorkspaceOrganizerTests
{
    private static readonly DateTime Today = new(2026, 12, 16);
    private static long At(int days, int hours = 0) =>
        new DateTimeOffset(Today.AddDays(days).AddHours(hours)).ToUnixTimeMilliseconds();

    [Fact]
    public void EmptyChecklistCannotCountAsNoteBodyOrLeaveTheDeletePromptBlank()
    {
        const string empty = "  - [ ] \r\n  - [x]\t  \r- [X]\n\t-   ";
        Assert.Empty(WorkspaceOrganizer.NoteLines(empty));
        var note = new RemoteWorkspaceNote { Title = "未命名笔记", Content = empty };
        Assert.Equal(("未命名笔记", ""), WorkspaceOrganizer.NoteSummary(note));
        Assert.Equal(("机票", "住宿  晚饭"), WorkspaceOrganizer.NoteSummary(note with
        {
            Content = empty + "\n  - [X] 机票\n- 住宿\r晚饭"
        }));
        Assert.Equal(new[] { "-3", "[o]", "[x]" }, WorkspaceOrganizer.NoteLines("-3\n- [o]\n[x]"));
        Assert.NotEqual(WorkspaceOrganizer.BookLabel(""), WorkspaceOrganizer.BookLabel("未分类"));
        Assert.NotEqual("全部笔记本", WorkspaceOrganizer.BookLabel("全部笔记本"));
    }

    [Fact]
    public void SavedTaskAppearsInChosenFilterIncludingExplicitCompletion()
    {
        var active = new RemoteWorkspaceTask { Title = "待办", DueAt = At(1) };
        var done = active with { Completed = true };
        foreach (var view in Enum.GetValues<WorkspaceTaskFilter>())
        {
            Assert.Equal(WorkspaceTaskFilter.Completed, WorkspaceOrganizer.FilterForSavedTask(done, view, Today));
            Assert.Equal(WorkspaceTaskFilter.Open, WorkspaceOrganizer.FilterForSavedTask(active, view, Today));
        }
        var today = active with { DueAt = At(0), Important = true };
        foreach (var view in new[] { WorkspaceTaskFilter.Today, WorkspaceTaskFilter.Important })
            Assert.Equal(view, WorkspaceOrganizer.FilterForSavedTask(today, view, Today));
    }

    [Fact]
    public void DraftIsBoundToEstablishedTrustedAndroidIdentityAcrossReconnects()
    {
        var draft = new WorkspaceDraft<RemoteWorkspaceNote>("A", null);
        var phone = new SessionPeerInfo("A", "手机", "android");
        Assert.True(draft.CanWrite(phone with { Name = "重连后名称" }, "A", true, true));
        Assert.False(draft.CanWrite(phone with { DeviceId = "B" }, "B", true, true));
        Assert.False(draft.CanWrite(phone with { DeviceId = "B" }, "A", true, true));
        Assert.False(draft.CanWrite(phone, "B", true, true));
        Assert.False(draft.CanWrite(phone, "A", false, true));
        Assert.False(draft.CanWrite(phone, "A", true, false));
        Assert.False(draft.CanWrite(phone with { Platform = "windows" }, "A", true, true));
        Assert.False(draft.CanWrite(null, null, true, true));
    }

    [Fact]
    public async Task ConflictLeavesTheOriginalUntouchedAndRetryDoesNotDuplicateTheCopy()
    {
        var original = new RemoteWorkspaceTask { Id = "task", UpdatedAt = 7 };
        var draft = new WorkspaceDraft<RemoteWorkspaceTask>("A", original);
        var edited = original with { Title = "准备", Steps = "- [x] 通知", Details = "备注" };
        Task<RemoteWorkspaceTask?> NoRead() => throw new Exception("Unexpected reload");
        await Assert.ThrowsAsync<WorkspaceConflictException>(() => draft.SaveAsync(edited, NoRead, revision =>
        {
            Assert.Equal(7L, revision);
            throw new WorkspaceConflictException();
        }));
        draft.SaveAsCopy();
        Assert.NotEqual(original.Id, draft.Id);
        var copy = edited with { Id = draft.Id, Title = "准备（副本）" };
        await Assert.ThrowsAsync<TimeoutException>(() => draft.SaveAsync(copy, NoRead, revision =>
        {
            Assert.Null(revision);
            throw new TimeoutException();
        }));
        await draft.SaveAsync(copy, () => Task.FromResult<RemoteWorkspaceTask?>(copy with { UpdatedAt = 10 }),
            _ => throw new Exception("Already saved on phone"));
        Assert.Equal(copy.Id, draft.Id);
    }

    [Fact]
    public async Task LostAcknowledgementDoesNotOverwriteSubsequentPhoneEdits()
    {
        var draft = new WorkspaceDraft<RemoteWorkspaceNote>("A", null);
        var value = new RemoteWorkspaceNote { Id = draft.Id, Content = "草稿" };
        await Assert.ThrowsAsync<IOException>(() => draft.SaveAsync(value, () => throw new Exception(),
            _ => throw new IOException()));
        var phone = value with { UpdatedAt = 42 };
        var changed = value with { Content = "继续编辑" };
        await Assert.ThrowsAsync<WorkspaceConflictException>(() => draft.SaveAsync(changed,
            () => Task.FromResult<RemoteWorkspaceNote?>(phone with { Content = "手机已修改" }),
            _ => throw new Exception("Must not overwrite")));
        await draft.SaveAsync(changed, () => Task.FromResult<RemoteWorkspaceNote?>(phone), revision =>
        {
            Assert.Equal(42L, revision);
            return Task.CompletedTask;
        });
    }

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
