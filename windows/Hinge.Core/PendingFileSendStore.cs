using System.Text.Json;

namespace Hinge.Core;

/// <summary>Durable file selection. Entries predating destination support came from Explorer.</summary>
public sealed record PendingFileSend(
    string Id,
    string DeviceId,
    IReadOnlyList<string> FilePaths,
    DateTimeOffset CreatedAtUtc)
{
    public string DestinationPath { get; init; } = "Download/Hinge";

    // A previous process can exit between recording a successful file and pruning
    // its batch. Never resend a completed file or an upload waiting for pickup.
    public string[] OutstandingPaths(IEnumerable<TransferHistoryRecord> history)
    {
        var settled = history.Where(record =>
                record.PendingId == Id && string.Equals(record.DeviceId, DeviceId, StringComparison.OrdinalIgnoreCase) &&
                record.SettledForQueue)
            .Select(record => record.FilePath);
        return FilePaths.Except(settled, StringComparer.OrdinalIgnoreCase).ToArray();
    }
}

public sealed class PendingFileSendStore
{
    private const int MaxItems = 128;
    private readonly string _storagePath;
    private readonly object _sync = new();
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
    };

    public PendingFileSendStore(string? storagePath = null)
    {
        _storagePath = string.IsNullOrWhiteSpace(storagePath)
            ? Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "Hinge",
                "pending-file-sends.json")
            : Path.GetFullPath(storagePath);
    }

    public IReadOnlyList<PendingFileSend> GetAll()
    {
        lock (_sync)
        {
            return LoadLocked();
        }
    }

    public PendingFileSend Enqueue(string deviceId, IEnumerable<string> filePaths,
        string destinationPath = "Download/Hinge")
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("设备标识不能为空。", nameof(deviceId));
        }

        var paths = NormalizePaths(filePaths);
        if (paths.Count == 0)
        {
            throw new ArgumentException("没有可加入队列的本地文件。", nameof(filePaths));
        }

        var item = new PendingFileSend(
            Guid.NewGuid().ToString("N"),
            deviceId.Trim(),
            paths,
            DateTimeOffset.UtcNow)
        {
            DestinationPath = destinationPath.Trim('/')
        };
        lock (_sync)
        {
            var items = LoadLocked();
            if (items.Count >= MaxItems)
                throw new InvalidOperationException("待发送队列已满，请先处理已有任务。");
            items.Add(item);
            if (!SaveLocked(items))
                throw new IOException("无法保存待发送任务，请检查本地存储。");
        }
        return item;
    }

    public bool Remove(string id)
    {
        if (string.IsNullOrWhiteSpace(id)) return false;
        lock (_sync)
        {
            var items = LoadLocked();
            var removed = items.RemoveAll(item =>
                string.Equals(item.Id, id, StringComparison.OrdinalIgnoreCase)) > 0;
            return removed && SaveLocked(items);
        }
    }

    public bool ContainsPath(string id, string path)
    {
        lock (_sync)
            return LoadLocked().Any(item => item.Id == id && item.FilePaths.Contains(path, StringComparer.OrdinalIgnoreCase));
    }

    // Called from the same UI dispatcher that claims the next row for a send, with no
    // await between the path check and the transition to Transferring on either route.
    public bool CancelWaitingFile(TransferHistoryRecord request, TransferHistoryStore history)
    {
        if (!request.CanCancelWaitingFile) return false;
        lock (_sync)
        {
            var current = history.GetAll().FirstOrDefault(row => row.Id == request.Id && row.PendingId == request.PendingId &&
                row.DeviceId == request.DeviceId && string.Equals(row.FilePath, request.FilePath, StringComparison.OrdinalIgnoreCase));
            if (current?.CanCancelWaitingFile != true || !ContainsPath(current.PendingId, current.FilePath) ||
                !SettlePaths(current.PendingId, new[] { current.FilePath })) return false;
            history.Upsert(current with { State = TransferState.Cancelled, Error = "用户取消", UpdatedAtUtc = DateTimeOffset.UtcNow });
            return true;
        }
    }

    // Prune only the marked paths. Inaccessible siblings may be on a removable drive.
    public bool SettlePaths(string id, IEnumerable<string> paths)
    {
        lock (_sync)
        {
            var items = LoadLocked();
            int index = items.FindIndex(item => item.Id == id);
            if (index < 0) return true;
            var item = items[index];
            var remaining = item.FilePaths.Except(paths, StringComparer.OrdinalIgnoreCase).ToArray();
            if (remaining.Length == 0) items.RemoveAt(index);
            else items[index] = item with { FilePaths = remaining };
            return SaveLocked(items);
        }
    }

    // Remove exactly the resumed file from the old batch, preserving even temporarily
    // inaccessible siblings. ReplacePaths normalizes away missing files, so avoid it here.
    public bool SettleRelayRetry(string deviceId, string filePath, IReadOnlyList<string> resumedPendingIds)
    {
        if (resumedPendingIds.Count == 0) return true;
        lock (_sync)
        {
            var items = LoadLocked();
            bool changed = false;
            for (int i = items.Count - 1; i >= 0; i--)
            {
                var item = items[i];
                if (!string.Equals(item.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase) || !resumedPendingIds.Contains(item.Id)) continue;
                var remaining = item.FilePaths.Where(path =>
                    !string.Equals(path, filePath, StringComparison.OrdinalIgnoreCase)).ToArray();
                if (remaining.Length == item.FilePaths.Count) continue;
                if (remaining.Length == 0) items.RemoveAt(i);
                else items[i] = item with { FilePaths = remaining };
                changed = true;
            }
            return !changed || SaveLocked(items);
        }
    }

    public bool ReplacePaths(string id, IEnumerable<string> filePaths)
    {
        if (string.IsNullOrWhiteSpace(id)) return false;
        var paths = NormalizePaths(filePaths);
        lock (_sync)
        {
            var items = LoadLocked();
            var index = items.FindIndex(item =>
                string.Equals(item.Id, id, StringComparison.OrdinalIgnoreCase));
            if (index < 0) return false;
            if (paths.Count == 0)
            {
                items.RemoveAt(index);
            }
            else
            {
                var current = items[index];
                items[index] = current with { FilePaths = paths };
            }
            return SaveLocked(items);
        }
    }

    private List<PendingFileSend> LoadLocked()
    {
        try
        {
            if (!File.Exists(_storagePath)) return new List<PendingFileSend>();
            var json = File.ReadAllText(_storagePath);
            var items = JsonSerializer.Deserialize<List<PendingFileSend>>(json);
            return items?
                .Where(item =>
                    !string.IsNullOrWhiteSpace(item.Id) &&
                    !string.IsNullOrWhiteSpace(item.DeviceId) &&
                    item.FilePaths is { Count: > 0 })
                .ToList() ?? new List<PendingFileSend>();
        }
        catch
        {
            // A corrupt optional queue must not stop Hinge from starting.
            return new List<PendingFileSend>();
        }
    }

    private bool SaveLocked(IReadOnlyList<PendingFileSend> items)
    {
        try
        {
            var directory = Path.GetDirectoryName(_storagePath);
            if (!string.IsNullOrWhiteSpace(directory)) Directory.CreateDirectory(directory);
            var temporaryPath = _storagePath + ".tmp";
            File.WriteAllText(temporaryPath, JsonSerializer.Serialize(items, JsonOptions));
            File.Move(temporaryPath, _storagePath, overwrite: true);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static List<string> NormalizePaths(IEnumerable<string> filePaths)
    {
        return filePaths
            .Where(path => !string.IsNullOrWhiteSpace(path))
            .Select(path =>
            {
                try { return Path.GetFullPath(path.Trim()); }
                catch { return string.Empty; }
            })
            .Where(path => path.Length > 0 && File.Exists(path))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();
    }
}
