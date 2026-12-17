namespace Hinge.Core;

public interface IWorkspaceItem<T>
{
    string Id { get; }
    long UpdatedAt { get; }
    bool SameContent(T other);
}

public sealed class WorkspaceConflictException() : InvalidOperationException("这条记录已在其他设备修改或删除。") { }

// Each editor owns its target and its write ID, even after a lost acknowledgement.
public sealed class WorkspaceDraft<T>(string deviceId, T? original) where T : class, IWorkspaceItem<T>
{
    public string Id { get; private set; } = original?.Id ?? Guid.NewGuid().ToString("N");
    public bool IsCopy { get; private set; }
    private long? _expected = original?.UpdatedAt;
    private T? _pending;

    public bool CanWrite(SessionPeerInfo? established, string? currentId, bool authenticated, bool trusted) =>
        authenticated && trusted && !string.IsNullOrWhiteSpace(deviceId) &&
        established != null && established.DeviceId == deviceId && currentId == deviceId &&
        string.Equals(established.Platform, "android", StringComparison.OrdinalIgnoreCase);

    public void SaveAsCopy()
    {
        IsCopy = true;
        Id = Guid.NewGuid().ToString("N");
        _pending = null;
        _expected = null;
    }

    public async Task SaveAsync(T value, Func<Task<T?>> reload, Func<long?, Task> write)
    {
        if (value.Id != Id) throw new InvalidOperationException("编辑目标已变化。");
        if (_pending is { } last)
        {
            // The phone may have committed just before the response was lost.
            var remote = await reload();
            if (remote != null && value.SameContent(remote)) return;
            if (remote != null && last.SameContent(remote)) _expected = remote.UpdatedAt;
            else if (remote?.UpdatedAt != _expected) throw new WorkspaceConflictException();
        }
        _pending = value;
        await write(_expected);
        _pending = null;
    }
}
