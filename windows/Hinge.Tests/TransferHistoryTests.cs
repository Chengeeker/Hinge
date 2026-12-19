using Hinge.Core;
using Xunit;

namespace Hinge.Tests;

public sealed class TransferHistoryTests
{
    [Fact]
    public void CancellingOneWaitingFileDoesNotStopItsSiblingsOrReviveRejectedFiles()
    {
        var dir = Directory.CreateTempSubdirectory("hinge-cancel-one-");
        try
        {
            var files = new[] { "first", "second", "third" }.Select(name => Path.Combine(dir.FullName, name)).ToArray();
            foreach (var path in files) File.WriteAllText(path, "test");
            var queue = new PendingFileSendStore(Path.Combine(dir.FullName, "queue.json"));
            var history = new TransferHistoryStore(Path.Combine(dir.FullName, "history.json"));
            var batch = queue.Enqueue("phone", files, "Pictures");
            var rows = files.Select(file => new TransferHistoryRecord
            {
                Id = Path.GetFileName(file), FilePath = file, PendingId = batch.Id,
                DeviceId = "phone", State = TransferState.WaitingAccept
            }).ToArray();
            history.UpsertRange(rows);
            history.Upsert(rows[0] with { State = TransferState.Transferring });
            Assert.False(queue.CancelWaitingFile(rows[0], history));
            Assert.True(queue.CancelWaitingFile(rows[1], history));
            Assert.False(queue.CancelWaitingFile(rows[1], history));
            Assert.False(queue.ContainsPath(batch.Id, files[1]));
            Assert.True(File.Exists(files[1]));
            var queued = Assert.Single(queue.GetAll());
            Assert.Equal("Pictures", queued.DestinationPath);
            Assert.Equal(new[] { files[0], files[2] }, queued.FilePaths);
            Assert.Equal(TransferState.Cancelled, history.GetAll().Single(row => row.Id == "second").State);
            history.Upsert(rows[0] with { State = TransferState.Failed, FinalFailure = true });
            Assert.Equal(new[] { files[2] }, queued.OutstandingPaths(history.GetAll()));
        }
        finally { dir.Delete(true); }
    }

    [Fact]
    public void PublishedAndUncertainFilesCannotBeCancelledOrRequeuedAfterRestart()
    {
        var directory = Directory.CreateTempSubdirectory("hinge-history-");
        try
        {
            var path = Path.Combine(directory.FullName, "history.json");
            var store = new TransferHistoryStore(path);
            var batch = new PendingFileSend("b", "PHONE", new[] { "a", "b", "c", "d", "e" }, DateTimeOffset.UnixEpoch);
            var states = new[] { TransferState.Completed, TransferState.AwaitingPickup, TransferState.Verifying,
                TransferState.Unconfirmed, TransferState.Transferring };
            store.UpsertRange(batch.FilePaths.Select((file, index) => new TransferHistoryRecord
            {
                Id = file, DeviceId = "phone", PendingId = "b", FileName = file, FilePath = file, State = states[index],
                TransferId = "transfer-" + file, CreatedAtUtc = batch.CreatedAtUtc
            }));
            store.UpsertRange(Enumerable.Range(0, 150).Select(i => new TransferHistoryRecord
            {
                Id = $"new{i}", FileName = $"file{i}", State = TransferState.Completed
            }));
            store = new TransferHistoryStore(path);
            store.Recover(new[] { batch });
            var history = store.GetAll();
            Assert.Equal(100, history.Count);
            Assert.Equal(new[] { "e" }, batch.OutstandingPaths(history));
            Assert.False(store.Delete("b"));
            Assert.Equal(96, store.DeleteWhere(row => row.CanClear));
            var records = store.GetAll();
            Assert.Equal("e", Assert.Single(records.Where(row => row.CanCancel)).Id);
            Assert.Equal("transfer-b", Assert.Single(records.Where(row => row.WaitingForReceipt)).TransferId);
            Assert.Equal(2, records.Count(row => row.State == TransferState.Unconfirmed));
            var closed = Assert.Single(TransferHistoryDisplay.Build(records, new HashSet<string>()));
            Assert.True(closed.IsBatch);
            Assert.Equal(1, closed.Cancellable);
            Assert.Contains("待核对 2 项", closed.Summary);
            var open = TransferHistoryDisplay.Build(records, new HashSet<string> { "b" });
            Assert.Equal(5, open.Count);
            Assert.All(open.Skip(1), row => Assert.True(row.Child));
            Assert.Equal("e", Assert.Single(open.Where(row => row.Child && row.Cancellable > 0)).Record.Id);
        }
        finally { directory.Delete(true); }
    }

    [Fact]
    public void FileResultsAndRecipientLabelsDescribeOnlyConfirmedFacts()
    {
        var sent = new TransferHistoryRecord { State = TransferState.Completed };
        Assert.Contains("已发出", sent.StatusText);
        Assert.Equal("对方已保存", (sent with { SaveConfirmed = true }).StatusText);
        Assert.False((sent with { State = TransferState.AwaitingPickup }).CanDelete);
        Assert.False((sent with { State = TransferState.Verifying }).CanCancel);
        var a = new PhoneDeviceTarget("phone-a", "相同机型", true);
        var b = new PhoneDeviceTarget("phone-b", a.Name, true);
        Assert.Equal(a.Name, a.RecipientName(new[] { a }));
        Assert.NotEqual(a.RecipientName(new[] { a, b }), b.RecipientName(new[] { b, a }));
        Assert.DoesNotContain(a.DeviceId, a.RecipientName(new[] { a, b }));
        Assert.Equal(PhoneDeviceTarget.Label("PHONE-A"), PhoneDeviceTarget.Label("phone-a"));
    }

    [Fact]
    public void ProgressUpdates_KeepRecordsInTheSameOrderWithinABatch()
    {
        var directory = Directory.CreateTempSubdirectory("hinge-transfer-history-");
        try
        {
            var path = Path.Combine(directory.FullName, "history.json");
            var store = new TransferHistoryStore(path);
            var createdAt = DateTimeOffset.UnixEpoch;
            var first = new TransferHistoryRecord
            {
                Id = "first",
                FileName = "first.zip",
                State = TransferState.Transferring,
                TotalBytes = 100,
                CreatedAtUtc = createdAt,
                UpdatedAtUtc = createdAt
            };
            var second = first with { Id = "second", FileName = "second.zip" };
            var newer = first with { Id = "newer", CreatedAtUtc = createdAt.AddMinutes(1) };
            store.Upsert(first);
            store.Upsert(second);
            store.Upsert(newer);

            store.Upsert(second with { BytesTransferred = 50, UpdatedAtUtc = createdAt.AddMinutes(2) });
            var history = new TransferHistoryStore(path).GetAll();

            Assert.Equal(new[] { "newer", "first", "second" }, history.Select(record => record.Id));
            Assert.Equal(50, history[2].BytesTransferred);
        }
        finally
        {
            directory.Delete(recursive: true);
        }
    }

    [Fact]
    public void DeleteOperations_RemoveHistoryOnly_AndKeepActiveTransfers()
    {
        var storagePath = Path.Combine(
            Path.GetTempPath(),
            $"hinge-transfer-history-{Guid.NewGuid():N}.json");
        var completed = new TransferHistoryRecord
        {
            Id = "completed",
            FileName = "done.apk",
            State = TransferState.Completed
        };
        var failed = new TransferHistoryRecord
        {
            Id = "failed",
            FileName = "failed.apk",
            State = TransferState.Failed
        };
        var active = new TransferHistoryRecord
        {
            Id = "active",
            FileName = "sending.apk",
            State = TransferState.Transferring,
            TotalBytes = 100,
            BytesTransferred = 40
        };

        try
        {
            var store = new TransferHistoryStore(storagePath);
            store.Upsert(completed);
            store.Upsert(failed);
            store.Upsert(active);

            Assert.True(store.Delete(completed.Id));
            Assert.False(store.Delete(completed.Id));
            Assert.DoesNotContain(store.GetAll(), record => record.Id == completed.Id);

            var deleted = store.DeleteWhere(record => record.CanDelete);

            Assert.Equal(1, deleted);
            var remaining = store.GetAll();
            Assert.Contains(remaining, record => record.Id == active.Id);
            Assert.DoesNotContain(remaining, record => record.Id == failed.Id);
            Assert.False(store.DeleteWhere(record => record.CanDelete) > 0);
        }
        finally
        {
            if (File.Exists(storagePath)) File.Delete(storagePath);
            if (File.Exists(storagePath + ".tmp")) File.Delete(storagePath + ".tmp");
        }
    }
}
