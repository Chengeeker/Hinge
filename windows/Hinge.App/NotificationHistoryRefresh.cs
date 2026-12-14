namespace Hinge.App;

/// <summary>
/// Serializes page loads on the UI thread. While WinUI owns a drop-down item,
/// neither the filter controls nor their parent ListView may be repopulated.
/// </summary>
internal sealed class NotificationHistoryRefresh(
    Func<bool> isFilterOpen,
    Func<Action, bool> post,
    Func<bool, Task> load)
{
    private bool _posted;
    private bool _loading;
    private TaskCompletionSource? _closed;
    internal bool ResetPending { get; private set; }

    internal void RequestReset()
    {
        ResetPending = true;
        Schedule();
    }

    internal void Schedule()
    {
        if (_posted || isFilterOpen()) return;
        if (_closed == null && (!ResetPending || _loading)) return;
        // Even if IsDropDownOpen is already false, let the native selection
        // and close callbacks finish before touching the selected container.
        _posted = post(() =>
        {
            _posted = false;
            if (isFilterOpen()) return;
            var closed = _closed;
            _closed = null;
            closed?.TrySetResult();
            if (!ResetPending || _loading) return;
            ResetPending = false;
            _ = LoadAsync(reset: true);
        });
    }

    internal async Task LoadAsync(bool reset)
    {
        if (_loading || _posted || isFilterOpen())
        {
            if (reset) RequestReset();
            return;
        }

        _loading = true;
        try { await load(reset); }
        finally
        {
            _loading = false;
            Schedule();
        }
    }

    // An in-flight reply may arrive while the user is inspecting a filter.
    // Keep it if they dismiss the popup, discard it on a new selection.
    internal async Task<bool> CanApplyResponseAsync()
    {
        while (!ResetPending && isFilterOpen())
        {
            _closed ??= new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            await _closed.Task;
        }
        return !ResetPending;
    }
}
