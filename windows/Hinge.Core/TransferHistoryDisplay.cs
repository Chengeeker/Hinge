namespace Hinge.Core;

/// <summary>Stable list rows. Summary rows never enter the durable history or queue.</summary>
public sealed record TransferHistoryDisplay(TransferHistoryRecord Record, string Summary = "",
    int Cancellable = 0, bool Expanded = false, bool Child = false)
{
    public bool IsBatch => Summary.Length > 0;

    public static IReadOnlyList<TransferHistoryDisplay> Build(IReadOnlyList<TransferHistoryRecord> history,
        IReadOnlySet<string> expanded)
    {
        var rows = new List<TransferHistoryDisplay>();
        foreach (var group in history.GroupBy(item => item.PendingId.Length == 0
                     ? "file:" + item.Id : "batch:" + item.PendingId))
        {
            var items = group.ToArray();
            if (items.Length == 1)
            {
                rows.Add(new(items[0], Cancellable: items[0].CanCancel ? 1 : 0));
                continue;
            }

            var running = items.FirstOrDefault(item => item.State == TransferState.Transferring);
            var primary = running ?? items.FirstOrDefault(item => item.CanCancel) ?? items[0];
            var summary = items.GroupBy(item => item.State switch
            {
                TransferState.Completed when item.Direction == TransferDirection.Receive => "已保存",
                TransferState.Completed => item.SaveConfirmed ? "对方已保存" : "已发出",
                TransferState.AwaitingPickup => "已上传待接收",
                TransferState.Unconfirmed => "待核对",
                TransferState.WaitingAccept => "排队",
                TransferState.Transferring => "发送中",
                TransferState.Verifying => "确认中",
                TransferState.Cancelled => "已取消",
                TransferState.Skipped => "已跳过",
                TransferState.Failed => "失败",
                _ => "准备中"
            }).Select(section => $"{section.Key} {section.Count()} 项");
            var row = primary with
            {
                Id = group.Key,
                FileName = $"{items.Length} 项 · {items[0].FileName} 等",
                BytesTransferred = items.Sum(item => item.BytesTransferred),
                TotalBytes = items.Sum(item => item.TotalBytes),
                UpdatedAtUtc = items.Max(item => item.UpdatedAtUtc)
            };
            bool open = expanded.Contains(row.PendingId);
            var text = string.Join("，", summary);
            if (running != null && row.TotalBytes > 0)
                text += $" · {Math.Clamp(100d * row.BytesTransferred / row.TotalBytes, 0, 100):F0}%";
            rows.Add(new(row, text, items.Count(item => item.CanCancel), open));
            if (open) rows.AddRange(items.Select(item =>
                new TransferHistoryDisplay(item, Cancellable: item.CanCancelWaitingFile ? 1 : 0, Child: true)));
        }
        return rows;
    }
}
