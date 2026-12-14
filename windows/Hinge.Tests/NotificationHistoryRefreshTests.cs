using Hinge.App;

namespace Hinge.Tests;

public sealed class NotificationHistoryRefreshTests
{
    private readonly Queue<Action> _posted = new();
    private bool _open;

    private NotificationHistoryRefresh Create(Func<bool, Task> load) =>
        new(() => _open, work => { _posted.Enqueue(work); return true; }, load);

    [Fact]
    public void SelectingPhoneWaitsForPopupAndNativeCallbackToFinish()
    {
        var selections = new List<string>();
        var selected = "all";
        var refresh = Create(reset =>
        {
            selections.Add(selected);
            return Task.CompletedTask;
        });

        _open = true;
        selected = "phone-a";
        refresh.RequestReset();
        Assert.Empty(_posted);
        _open = false;
        refresh.Schedule();
        Assert.Empty(selections);
        _posted.Dequeue()();
        Assert.Equal(new[] { "phone-a" }, selections);
        Assert.Empty(_posted);
    }

    [Fact]
    public void RapidKeyboardChangesAndReopeningCoalesceIntoOneReload()
    {
        var loads = 0;
        var refresh = Create(_ => { loads++; return Task.CompletedTask; });
        refresh.RequestReset();
        refresh.RequestReset();
        Assert.Single(_posted);
        _open = true;
        _posted.Dequeue()();
        Assert.Equal(0, loads);
        _open = false;
        refresh.Schedule();
        _posted.Dequeue()();
        Assert.Equal(1, loads);
        Assert.False(refresh.ResetPending);
    }

    [Fact]
    public async Task ConnectionRefreshWhileOpenDefersResetAndSkipsPagination()
    {
        var loads = new List<bool>();
        var refresh = Create(reset => { loads.Add(reset); return Task.CompletedTask; });
        _open = true;
        await refresh.LoadAsync(reset: true);
        await refresh.LoadAsync(reset: false);
        Assert.Empty(loads);
        _open = false;
        refresh.Schedule();
        _posted.Dequeue()();
        Assert.Equal(new[] { true }, loads);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task ReplyDuringPopupIsAppliedOnlyIfSelectionStayedTheSame(bool changed)
    {
        var applied = new List<bool>();
        NotificationHistoryRefresh? refresh = null;
        refresh = Create(async reset =>
        {
            if (!reset) _open = true;
            if (await refresh!.CanApplyResponseAsync()) applied.Add(reset);
        });

        var response = refresh.LoadAsync(reset: false);
        Assert.False(response.IsCompleted);
        if (changed) refresh.RequestReset();
        _open = false;
        refresh.Schedule();
        _posted.Dequeue()();
        await response.WaitAsync(TimeSpan.FromSeconds(3));
        if (changed)
        {
            Assert.Empty(applied);
            _posted.Dequeue()();
        }
        Assert.Equal(new[] { changed }, applied);
        Assert.Empty(_posted);
    }

    [Fact]
    public async Task RepliesFromOldDeviceNeverReplaceNewSelection()
    {
        var gate = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var rendered = new List<string>();
        var selected = "all";
        NotificationHistoryRefresh? refresh = null;
        refresh = Create(async reset =>
        {
            var source = selected;
            await gate.Task;
            if (await refresh!.CanApplyResponseAsync()) rendered.Add(source);
        });
        var first = refresh.LoadAsync(reset: true);
        selected = "phone-a";
        refresh.RequestReset();
        selected = "phone-b";
        refresh.RequestReset();
        gate.SetResult();
        await first.WaitAsync(TimeSpan.FromSeconds(3));
        Assert.Empty(rendered);
        _posted.Dequeue()();
        Assert.Equal(new[] { "phone-b" }, rendered);
        Assert.Empty(_posted);
    }
}
