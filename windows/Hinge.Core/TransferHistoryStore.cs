using System.Text.Json;
using System.Text.Json.Serialization;

namespace Hinge.Core;

[JsonConverter(typeof(JsonStringEnumConverter))]
public enum TransferDirection
{
    Send,
    Receive
}

/// <summary>
/// A local history entry. Keep the final path for opening the containing folder
/// and the original queue path for correlating sends after a restart.
/// </summary>
public sealed record TransferHistoryRecord
{
    [JsonPropertyName("id")]
    public string Id { get; init; } = Guid.NewGuid().ToString("N");

    [JsonPropertyName("deviceId")]
    public string DeviceId { get; init; } = string.Empty;

    [JsonPropertyName("deviceName")]
    public string DeviceName { get; init; } = string.Empty;

    [JsonPropertyName("fileName")]
    public string FileName { get; init; } = string.Empty;

    [JsonPropertyName("filePath")]
    public string FilePath { get; init; } = string.Empty;

    [JsonPropertyName("pendingId")]
    public string PendingId { get; init; } = string.Empty;

    [JsonPropertyName("transferId")]
    public string TransferId { get; init; } = string.Empty;

    [JsonPropertyName("direction")]
    public TransferDirection Direction { get; init; } = TransferDirection.Send;

    [JsonPropertyName("state")]
    public TransferState State { get; init; } = TransferState.Idle;

    [JsonPropertyName("bytesTransferred")]
    public long BytesTransferred { get; init; }

    [JsonPropertyName("totalBytes")]
    public long TotalBytes { get; init; }

    [JsonPropertyName("createdAtUtc")]
    public DateTimeOffset CreatedAtUtc { get; init; } = DateTimeOffset.UtcNow;

    [JsonPropertyName("updatedAtUtc")]
    public DateTimeOffset UpdatedAtUtc { get; init; } = DateTimeOffset.UtcNow;

    [JsonPropertyName("error")]
    public string Error { get; init; } = string.Empty;

    [JsonPropertyName("saveConfirmed")]
    public bool SaveConfirmed { get; init; }

    [JsonPropertyName("relayExpiresAt")]
    public long RelayExpiresAt { get; init; }

    [JsonIgnore]
    public bool WaitingForReceipt => Direction == TransferDirection.Send &&
        (State == TransferState.AwaitingPickup ||
         State == TransferState.Unconfirmed && RelayExpiresAt > 0);

    [JsonIgnore]
    public bool CanCancel => Direction == TransferDirection.Send &&
        State is TransferState.Offering or TransferState.WaitingAccept or TransferState.Transferring;

    [JsonIgnore]
    public bool IsInProgress => WaitingForReceipt || State is TransferState.Offering
        or TransferState.WaitingAccept or TransferState.Transferring or TransferState.Verifying;

    [JsonIgnore]
    public bool CanDelete => !IsInProgress;

    [JsonIgnore]
    public bool CanClear => CanDelete && State != TransferState.Unconfirmed;

    [JsonPropertyName("finalFailure")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)]
    public bool FinalFailure { get; init; }

    [JsonIgnore]
    public bool CanCancelWaitingFile => CanCancel && State == TransferState.WaitingAccept && !string.IsNullOrWhiteSpace(PendingId);

    [JsonIgnore]
    public bool SettledForQueue => (State == TransferState.Failed && FinalFailure) || State is TransferState.Completed or TransferState.AwaitingPickup
        or TransferState.Cancelled or TransferState.Verifying or TransferState.Unconfirmed or TransferState.Skipped;

    [JsonIgnore]
    public string DirectionText => Direction == TransferDirection.Send ? "发送" : "接收";

    [JsonIgnore]
    public string StatusText => State switch
    {
        TransferState.WaitingAccept when !string.IsNullOrWhiteSpace(PendingId) =>
            string.IsNullOrWhiteSpace(Error) ? "已排队，等待手机上线" : $"已排队 · {Error}",
        TransferState.Offering => "正在连接",
        TransferState.WaitingAccept => "等待对方接受",
        TransferState.Transferring when TotalBytes > 0 =>
            $"正在{DirectionText} · {Math.Clamp((double)BytesTransferred / TotalBytes * 100, 0, 100):F0}%",
        TransferState.Transferring => $"正在{DirectionText}",
        TransferState.Verifying => RelayExpiresAt > 0 ? "正在确认上传" : "正在确认保存",
        TransferState.AwaitingPickup => "已上传，等待手机接收 · 无法撤回" +
            (RelayExpiresAt is > 0 and < 253402214400
                ? $" · 有效至 {DateTimeOffset.FromUnixTimeSeconds(RelayExpiresAt).ToLocalTime():MM-dd HH:mm}" : ""),
        TransferState.Unconfirmed when WaitingForReceipt => "上传结果待确认 · 请核对手机记录",
        TransferState.Unconfirmed when Error == "已过期，未收到回执" => "已过期，未收到回执 · 请核对手机记录",
        TransferState.Unconfirmed => "保存结果待核对 · 不会自动重发",
        TransferState.Completed when Direction == TransferDirection.Receive => "已保存到本机",
        TransferState.Completed => SaveConfirmed ? "对方已保存" : "已发出 · 对方未提供保存回执",
        TransferState.Failed when !string.IsNullOrWhiteSpace(Error) => $"失败 · {Error}",
        TransferState.Failed => "失败",
        TransferState.Cancelled => "已取消",
        TransferState.Skipped => "已跳过同名文件",
        _ => DirectionText
    };

    [JsonIgnore]
    public string TimeText => UpdatedAtUtc.ToLocalTime().ToString("MM-dd HH:mm");
}

/// <summary>
/// Small recoverable history store. It is intentionally separate from the
/// pending-send queue: completed and cancelled records remain visible while
/// the queue only contains work that still needs delivery.
/// </summary>
public sealed class TransferHistoryStore
{
    private const int MaxItems = 100;
    private readonly string _storagePath;
    private readonly object _sync = new();
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
    };

    public TransferHistoryStore(string? storagePath = null)
    {
        _storagePath = string.IsNullOrWhiteSpace(storagePath)
            ? Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "Hinge",
                "transfer-history.json")
            : Path.GetFullPath(storagePath);
    }

    public IReadOnlyList<TransferHistoryRecord> GetAll()
    {
        lock (_sync)
        {
            return LoadLocked();
        }
    }

    public void Upsert(TransferHistoryRecord record) => UpsertRange(new[] { record });

    public void UpsertRange(IEnumerable<TransferHistoryRecord> changes)
    {
        lock (_sync)
        {
            var items = LoadLocked();
            var indices = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
            for (int i = 0; i < items.Count; ++i) indices[items[i].Id] = i;
            foreach (var record in changes)
            {
                if (string.IsNullOrWhiteSpace(record.Id)) continue;
                var normalized = record with
                {
                    FileName = string.IsNullOrWhiteSpace(record.FileName) ? Path.GetFileName(record.FilePath) : record.FileName,
                    UpdatedAtUtc = record.UpdatedAtUtc == default ? DateTimeOffset.UtcNow : record.UpdatedAtUtc
                };
                if (indices.TryGetValue(record.Id, out var index)) items[index] = normalized;
                else
                {
                    indices[record.Id] = items.Count;
                    items.Add(normalized);
                }
            }
            SaveLocked(Trim(items));
        }
    }

    // Protect all unfinished batches, including their already delivered siblings.
    // Keep the latest completed batch intact even when it contains over 100 files.
    private static List<TransferHistoryRecord> Trim(IEnumerable<TransferHistoryRecord> items)
    {
        var ordered = items.OrderByDescending(item => item.CreatedAtUtc).ToList();
        if (ordered.Count <= MaxItems) return ordered;
        var keep = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var groups = ordered.GroupBy(item => item.PendingId.Length > 0 ? item.PendingId : item.Id).ToArray();
        foreach (var group in groups.Where(group => group.Any(item => !item.CanClear)))
            foreach (var item in group) keep.Add(item.Id);
        foreach (var group in groups)
        {
            if (keep.Count >= MaxItems) break;
            foreach (var item in group) keep.Add(item.Id);
        }
        return ordered.Where(item => keep.Contains(item.Id)).ToList();
    }

    // A crash after sending the final frame can lose the receipt. Such a file
    // must never be picked up by LAN replay, even when the queue still holds it.
    public void Recover(IReadOnlyList<PendingFileSend> pending)
    {
        var records = GetAll();
        var changes = records.Where(item => item.State == TransferState.Verifying || item.CanCancel)
            .Select(item => item with
            {
                State = item.State == TransferState.Verifying ? TransferState.Unconfirmed :
                    pending.Any(batch => batch.Id == item.PendingId &&
                        batch.FilePaths.Contains(item.FilePath, StringComparer.OrdinalIgnoreCase))
                    ? TransferState.WaitingAccept : TransferState.Failed,
                Error = item.State == TransferState.Verifying ? "" : "上次传输中断"
            }).ToArray();
        if (changes.Length > 0) UpsertRange(changes);
    }

    public bool Delete(string id)
    {
        if (string.IsNullOrWhiteSpace(id)) return false;

        lock (_sync)
        {
            var items = LoadLocked();
            var remaining = items
                .Where(item => !item.CanDelete || !string.Equals(item.Id, id, StringComparison.OrdinalIgnoreCase))
                .ToList();
            if (remaining.Count == items.Count) return false;

            SaveLocked(remaining);
            return true;
        }
    }

    public int DeleteWhere(Func<TransferHistoryRecord, bool> predicate)
    {
        ArgumentNullException.ThrowIfNull(predicate);

        lock (_sync)
        {
            var items = LoadLocked();
            var remaining = items.Where(item => !predicate(item)).ToList();
            var deleted = items.Count - remaining.Count;
            if (deleted == 0) return 0;

            SaveLocked(remaining);
            return deleted;
        }
    }

    private List<TransferHistoryRecord> LoadLocked()
    {
        try
        {
            if (!File.Exists(_storagePath)) return new List<TransferHistoryRecord>();
            var json = File.ReadAllText(_storagePath);
            var items = JsonSerializer.Deserialize<List<TransferHistoryRecord>>(json);
            return items == null ? new List<TransferHistoryRecord>() : Trim(items
                .Where(item =>
                    !string.IsNullOrWhiteSpace(item.Id) &&
                    !string.IsNullOrWhiteSpace(item.FileName)));
        }
        catch
        {
            // History is optional. A corrupt file must never block Hinge startup.
            return new List<TransferHistoryRecord>();
        }
    }

    private void SaveLocked(IReadOnlyList<TransferHistoryRecord> items)
    {
        try
        {
            var directory = Path.GetDirectoryName(_storagePath);
            if (!string.IsNullOrWhiteSpace(directory)) Directory.CreateDirectory(directory);
            var temporaryPath = _storagePath + ".tmp";
            File.WriteAllText(temporaryPath, JsonSerializer.Serialize(items, JsonOptions));
            File.Move(temporaryPath, _storagePath, overwrite: true);
        }
        catch
        {
            // A locked profile should not affect transfers or the main UI.
        }
    }
}
