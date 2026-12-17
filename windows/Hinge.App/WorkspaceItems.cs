using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Hinge.App;

// Quick actions stay tied to the original session. A draft can resume on the same trusted phone.
internal sealed class WorkspaceItems<T>(
    string name, ListView list, Button add, InfoBar status,
    Func<WorkspaceRemoteClient, SessionConnection, Task<IReadOnlyList<T>>> fetch,
    Func<WorkspaceRemoteClient, SessionConnection, T, long?, Task> saveItem,
    Action<IReadOnlyList<T>?, bool> display) where T : class, IWorkspaceItem<T>
{
    private WorkspaceRemoteClient? _client;
    private Func<SessionConnection?>? _selected;
    private int _version;
    private bool _writing;
    internal SessionConnection? Connection { get; private set; }
    internal IReadOnlyList<T>? Rows { get; private set; }

    internal void Configure(WorkspaceRemoteClient client, Func<SessionConnection?> selected)
    {
        _client = client;
        _selected = selected;
    }

    internal Task RefreshAsync() => LoadAsync(_selected?.Invoke());

    internal async Task LoadAsync(SessionConnection? connection)
    {
        var changed = !ReferenceEquals(connection, Connection);
        var version = ++_version;
        Connection = connection;
        add.IsEnabled = list.IsEnabled = false;
        if (changed || connection?.IsSessionReady != true)
        {
            Rows = null;
            display(null, changed);
        }
        if (_client == null || connection?.IsSessionReady != true)
        {
            Show("等待连接设备", "请先在首页连接 Android 设备。", InfoBarSeverity.Informational);
            return;
        }

        Show($"正在读取{name}", "正在从手机获取最新内容…", InfoBarSeverity.Informational);
        try
        {
            var rows = await fetch(_client, connection);
            if (version != _version) return;
            if (!IsCurrent(connection))
            {
                Rows = null;
                display(null, true);
                Show("手机连接已变化", "请刷新后重试。", InfoBarSeverity.Warning);
                return;
            }
            Rows = rows;
            display(rows, changed);
            status.IsOpen = false;
            add.IsEnabled = list.IsEnabled = !_writing;
        }
        catch (Exception error)
        {
            if (version != _version) return;
            Show($"读取{name}失败", error.Message, InfoBarSeverity.Error);
        }
    }

    private bool IsCurrent(SessionConnection target) =>
        target.IsSessionReady && ReferenceEquals(target, Connection) && ReferenceEquals(target, _selected?.Invoke());

    internal async Task<T?> EditAsync(XamlRoot root, StackPanel fields, T? original, Func<WorkspaceDraft<T>, T> read)
    {
        if (Connection is not { EstablishedPeer: { } peer } source || !IsCurrent(source) ||
            (original != null && Rows?.Any(item => ReferenceEquals(item, original)) != true)) return null;
        var draft = new WorkspaceDraft<T>(peer.DeviceId, original);
        bool Allowed(SessionConnection current) =>
            IsCurrent(current) && draft.CanWrite(current.EstablishedPeer, current.RemoteDeviceId,
                current.IsPairingAuthenticated, _client?.IsTrusted(peer.DeviceId) == true);

        var saved = await WorkspaceControls.EditAsync(root, (original == null ? "新建" : "编辑") + name, fields, async copy =>
        {
            if (copy) draft.SaveAsCopy();
            var value = read(draft);
            if (Connection is not { } current || !Allowed(current))
                throw new InvalidOperationException("请重新连接原手机，再点保存。草稿会保留在此处。");

            await WriteAsync(current, (client, connection) => draft.SaveAsync(value,
                async () => (await fetch(client, connection)).FirstOrDefault(row => row.Id == draft.Id),
                expected =>
                {
                    // The retry read can span a device switch or disconnect.
                    if (!Allowed(connection)) throw new InvalidOperationException("手机连接已变化，请连接原手机后重试。");
                    return saveItem(client, connection, value, expected);
                }));
        });
        if (!saved || Connection is not { } active || !Allowed(active)) return null;
        await LoadAsync(active);
        return Allowed(active) ? Rows?.FirstOrDefault(item => item.Id == draft.Id) : null;
    }

    private async Task WriteAsync(SessionConnection target, Func<WorkspaceRemoteClient, SessionConnection, Task> save)
    {
        if (_client == null || !IsCurrent(target))
            throw new InvalidOperationException("原手机连接已断开或已切换，请保留编辑内容并重新打开原设备。");
        if (_writing) throw new InvalidOperationException("正在保存，请稍后重试。");
        _writing = true;
        add.IsEnabled = list.IsEnabled = false;
        try
        {
            await save(_client, target);
        }
        finally
        {
            _writing = false;
            if (Rows != null && Connection?.IsSessionReady == true) add.IsEnabled = list.IsEnabled = true;
        }
    }

    internal async Task ChangeAsync(SessionConnection target, Func<WorkspaceRemoteClient, SessionConnection, Task> save)
    {
        try
        {
            await WriteAsync(target, save);
            if (IsCurrent(target)) await LoadAsync(target);
        }
        catch (Exception error)
        {
            if (!ReferenceEquals(target, Connection)) return;
            if (error is WorkspaceConflictException && IsCurrent(target))
            {
                await LoadAsync(target);
                if (IsCurrent(target) && !status.IsOpen)
                    Show($"未更新{name}", "记录已在其他设备修改或删除。已重新读取手机上的内容。", InfoBarSeverity.Warning);
                return;
            }
            display(Rows, false);
            Show($"更新{name}失败", error.Message, InfoBarSeverity.Error);
        }
    }

    private void Show(string title, string message, InfoBarSeverity severity)
    {
        status.Title = title;
        status.Message = message;
        status.Severity = severity;
        status.IsOpen = true;
    }
}
