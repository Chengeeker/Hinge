using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Hinge.App;

public sealed partial class NotificationHistoryPage
{
    private Func<IReadOnlyList<SessionConnection>>? _allSessionsProvider;
    private Func<string, string>? _deviceNameProvider;
    private readonly Dictionary<string, int> _multiOffsets = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, int> _multiTotals = new(StringComparer.OrdinalIgnoreCase);
    private string? _notificationDeviceFilterId;

    /// <summary>Null means every connected phone; never an implicit fallback.</summary>
    public string? SelectedPhoneFilterId => _notificationDeviceFilterId;

    private void DeviceFilter_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        // A transient removal is not an explicit selection of all phones.
        if (_suppressFilterEvents || _allSessionsProvider == null ||
            DeviceFilter.SelectedItem is not ComboBoxItem { Tag: string tag }) return;
        var next = string.IsNullOrWhiteSpace(tag) ? null : tag;
        if (string.Equals(next, _notificationDeviceFilterId, StringComparison.OrdinalIgnoreCase)) return;
        _notificationDeviceFilterId = next;
        _refresh.RequestReset();
    }

    private void UpdateDeviceFilter(IReadOnlyList<SessionConnection> sessions)
    {
        var options = new List<(string Id, string Label)> { (string.Empty, "全部已连接手机") };
        options.AddRange(sessions
            .Where(c => c.IsSessionReady && !string.IsNullOrWhiteSpace(c.RemoteDeviceId))
            .DistinctBy(c => c.RemoteDeviceId, StringComparer.OrdinalIgnoreCase)
            .Select(c => (Id: c.RemoteDeviceId!, Label: _deviceNameProvider?.Invoke(c.RemoteDeviceId!) ??
                c.PeerInfo?.Name ?? "Android 手机"))
            .OrderBy(option => option.Label, StringComparer.OrdinalIgnoreCase));
        if (_notificationDeviceFilterId != null && !options.Any(option =>
                string.Equals(option.Id, _notificationDeviceFilterId, StringComparison.OrdinalIgnoreCase)))
            options.Add((_notificationDeviceFilterId, "当前筛选的手机（离线）"));

        UpdateFilter(DeviceFilter, options, _notificationDeviceFilterId, StringComparison.OrdinalIgnoreCase);
    }

    private async Task LoadMultiDevicePageAsync(bool reset)
    {
        var all = _allSessionsProvider?.Invoke() ?? Array.Empty<SessionConnection>();
        UpdateDeviceFilter(all);
        var sessions = all
            .Where(c => c.IsSessionReady && !string.IsNullOrWhiteSpace(c.RemoteDeviceId) &&
                (_notificationDeviceFilterId == null ||
                    string.Equals(c.RemoteDeviceId, _notificationDeviceFilterId,
                        StringComparison.OrdinalIgnoreCase)))
            .GroupBy(c => c.RemoteDeviceId!, StringComparer.OrdinalIgnoreCase)
            .Select(group => group.First())
            .ToArray();

        if (reset)
        {
            _multiOffsets.Clear();
            _multiTotals.Clear();
            _items.Clear();
            _itemIds.Clear();
            _nextOffset = 0;
            _total = 0;
            SummaryText.Text = string.Empty;
            LoadMoreButton.Visibility = Visibility.Collapsed;
            _historyScroll?.ChangeView(null, 0, null, true);
        }

        if (sessions.Length == 0 || _client == null)
        {
            ClearButton.IsEnabled = false;
            LoadMoreButton.Visibility = Visibility.Collapsed;
            SetStatus("当前手机未连接",
                _notificationDeviceFilterId == null ?
                    "请先连接至少一台 Android 手机。" :
                    "筛选的手机已离线；切换到全部设备或重新连接手机。",
                Microsoft.UI.Xaml.Controls.InfoBarSeverity.Informational);
            return;
        }

        var pending = sessions.Where(c =>
            reset || !_multiOffsets.TryGetValue(c.RemoteDeviceId!, out var offset) ||
            !_multiTotals.TryGetValue(c.RemoteDeviceId!, out var total) || offset < total)
            .ToArray();
        if (pending.Length == 0) return;

        LoadingIndicator.IsActive = true;
        LoadingIndicator.Visibility = Visibility.Visible;
        ClearButton.IsEnabled = false;
        LoadMoreButton.IsEnabled = false;
        SetStatus("正在读取通知历史", $"正在查询 {pending.Length} 台手机的通知记录。",
            Microsoft.UI.Xaml.Controls.InfoBarSeverity.Informational);
        try
        {
            var responses = await Task.WhenAll(pending.Select(async session =>
            {
                try
                {
                    var id = session.RemoteDeviceId!;
                    var offset = _multiOffsets.TryGetValue(id, out var current) ? current : 0;
                    var page = await _client.LoadNotificationHistoryAsync(session, offset,
                        PageSize, _ascending, _packageName);
                    return (Id: id, Page: page, Error: (Exception?)null);
                }
                catch (Exception exception)
                {
                    return (Id: session.RemoteDeviceId!,
                        Page: (RemoteNotificationHistoryPage?)null, Error: exception);
                }
            }));

            if (!await _refresh.CanApplyResponseAsync()) return;
            var apps = new Dictionary<string, RemoteNotificationHistoryApplication>(
                StringComparer.OrdinalIgnoreCase);
            var errors = 0;
            var noPermission = 0;
            foreach (var reply in responses)
            {
                if (reply.Page == null)
                {
                    errors++;
                    continue;
                }
                var page = reply.Page;
                if (!page.AccessEnabled || !page.Enabled) noPermission++;
                var offset = _multiOffsets.TryGetValue(reply.Id, out var last) ? last : 0;
                _multiOffsets[reply.Id] = page.Items.Count == 0 ?
                    page.Total : offset + page.Items.Count;
                _multiTotals[reply.Id] = page.Total;
                foreach (var item in page.Items)
                {
                    item.SourceDeviceId = reply.Id;
                    item.SourceDeviceName = _deviceNameProvider?.Invoke(reply.Id) ?? reply.Id;
                    if (_itemIds.Add(DeviceWorkspaceManager.CacheKey(reply.Id, item.Id)))
                        _items.Add(item);
                }
                foreach (var app in page.Applications)
                {
                    if (!apps.TryGetValue(app.PackageName, out var existing))
                    {
                        existing = new RemoteNotificationHistoryApplication
                        {
                            PackageName = app.PackageName,
                            AppName = app.AppName,
                            IconBase64 = app.IconBase64
                        };
                        apps[app.PackageName] = existing;
                    }
                    existing.Count += app.Count;
                }
            }

            var sorted = _ascending
                ? _items.OrderBy(item => item.Timestamp).ToArray()
                : _items.OrderByDescending(item => item.Timestamp).ToArray();
            _items.Clear();
            foreach (var item in sorted) _items.Add(item);

            _total = _multiTotals.Values.Sum();
            _nextOffset = _multiOffsets.Values.Sum();
            RenderApplicationFilter(apps.Values.OrderBy(a => a.AppName).ToArray());
            RenderItems();
            SetStatus(errors > 0 ? "部分手机读取失败" :
                noPermission > 0 ? "部分手机未授予通知权限" : "通知历史已更新",
                $"已汇总 {sessions.Length} 台手机的 {_total} 条通知" +
                (errors > 0 ? $"，其中 {errors} 台读取失败，可重试" : string.Empty),
                errors > 0 || noPermission > 0
                    ? Microsoft.UI.Xaml.Controls.InfoBarSeverity.Warning
                    : Microsoft.UI.Xaml.Controls.InfoBarSeverity.Success);
        }
        catch (Exception exception)
        {
            if (!_refresh.ResetPending)
                SetStatus("通知历史获取失败", exception.Message,
                    Microsoft.UI.Xaml.Controls.InfoBarSeverity.Error);
        }
        finally
        {
            LoadingIndicator.IsActive = false;
            LoadingIndicator.Visibility = Visibility.Collapsed;
            ClearButton.IsEnabled = !_refresh.ResetPending && _total > 0 && _clearItems != null;
            LoadMoreButton.IsEnabled = true;
        }
    }
}
