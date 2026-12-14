using System.Net;
using System.Net.Sockets;
using System.Buffers.Binary;
using System.Reflection;
using System.Text.Json;
using Hinge.Core;

namespace Hinge.Tests;

public class PendingFileSendTests
{
    [Fact]
    public async Task SleepingAndroidGetsOneEmptyHintAndMustReplyBeforeResuming()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var token = timeout.Token;
        using var client = new TcpClient();
        await client.ConnectAsync(IPAddress.Loopback, ((IPEndPoint)listener.LocalEndpoint).Port, token);
        using var peer = await listener.AcceptTcpClientAsync(token);
        var stream = peer.GetStream();
        using var session = new SessionConnection(client, new DeviceIdentity { DeviceId = "pc" },
            expectedDeviceId: "phone");
        async Task<ProtocolFrame> ReadAsync()
        {
            var header = new byte[ProtocolFrame.HeaderSize];
            await stream.ReadExactlyAsync(header, token);
            var size = BinaryPrimitives.ReadUInt32BigEndian(header.AsSpan(48, 4));
            var data = new byte[size];
            await stream.ReadExactlyAsync(data, token);
            Assert.True(ProtocolFrame.TryCreate(header, data, out var frame));
            return frame!;
        }
        session.Start();
        Assert.Equal(MessageType.SessionInit, (await ReadAsync()).Type);
        Assert.False(await session.TrySendSessionWakeAsync("phone", token));
        await stream.WriteAsync(new ProtocolFrame {
            Type = MessageType.SessionAck,
            Payload = JsonSerializer.SerializeToUtf8Bytes(new { deviceId = "phone", platform = "android" })
        }.Serialize(), token);
        while (!session.IsSessionReady) await Task.Delay(10, token);
        Assert.False(await session.TrySendSessionWakeAsync("phone", token));
        for (var i = 0; i < 3; i++)
        {
            await session.HeartbeatTickAsync(token);
            Assert.Equal(MessageType.HeartbeatPing, (await ReadAsync()).Type);
        }
        await session.HeartbeatTickAsync(token);
        Assert.Equal(SessionState.Suspended, session.State);
        await session.HeartbeatTickAsync(token);
        Assert.False(await session.TrySendSessionWakeAsync("other", token));
        Assert.True(await session.TrySendSessionWakeAsync("phone", token));
        var hint = await ReadAsync();
        Assert.Equal(0x0014, (int)hint.Type);
        Assert.Empty(hint.Payload);
        Assert.Equal(SessionState.Suspended, session.State);
        await stream.WriteAsync(new ProtocolFrame {
            Type = MessageType.HeartbeatPing, Payload = Array.Empty<byte>()
        }.Serialize(), token);
        Assert.Equal(MessageType.HeartbeatPong, (await ReadAsync()).Type);
        Assert.Equal(SessionState.Connected, session.State);
    }

    [Fact]
    public async Task SameSocketRecoverySignalsOnceWithoutAnotherHandshake()
    {
        var path = Path.Combine(Path.GetTempPath(), $"hinge_trust_{Guid.NewGuid():N}.json");
        using var server = new SessionManager(new DeviceIdentity { DeviceId = "phone" }, new TrustStore(path), 0);
        using var client = new SessionManager(new DeviceIdentity { DeviceId = "pc" }, new TrustStore(path), 0);
        server.StartListener();
        using var session = await client.ConnectToPeerAsync(IPAddress.Loopback,
            server.ListeningPort, expectedDeviceId: "phone");
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        while (!session.IsSessionReady || server.ConnectionForDevice("pc") == null)
            await Task.Delay(10, timeout.Token);
        var sender = server.ConnectionForDevice("pc")!;
        var resumed = 0;
        var frames = 0;
        session.Resumed += (_, _) => Interlocked.Increment(ref resumed);
        session.FrameReceived += (_, frame) =>
        {
            if (frame.Type == MessageType.TextMessage) Interlocked.Increment(ref frames);
        };
        // Skip a full minute of heartbeat misses. The two recovery frames go
        // through the normal protocol reader on the original loopback socket.
        typeof(SessionConnection).GetMethod("UpdateState", BindingFlags.Instance | BindingFlags.NonPublic)!
            .Invoke(session, new object[] { SessionState.Suspended });
        // This peer runs the Windows session protocol, not Android.
        Assert.False(await session.TrySendSessionWakeAsync("phone", timeout.Token));
        await sender.SendFrameAsync(MessageType.TextMessage, new byte[] { 1 }, timeout.Token);
        await sender.SendFrameAsync(MessageType.TextMessage, new byte[] { 2 }, timeout.Token);
        while (Volatile.Read(ref frames) < 2) await Task.Delay(10, timeout.Token);
        Assert.Equal(1, Volatile.Read(ref resumed));
        Assert.Same(session, client.ConnectionForDevice("phone"));
        Assert.Equal(SessionState.Connected, session.State);
    }

    [Fact]
    public void LegacyExplorerEntryKeepsItsDirectory()
    {
        var path = Path.GetTempFileName();
        try
        {
            File.WriteAllText(path, JsonSerializer.Serialize(new[] { new {
                Id = "old", DeviceId = "phone", FilePaths = new[] { "x" },
                CreatedAtUtc = DateTimeOffset.UtcNow
            }}));
            Assert.Equal("Download/Hinge", Assert.Single(new PendingFileSendStore(path).GetAll()).DestinationPath);
        }
        finally { File.Delete(path); }
    }

    [Theory]
    [InlineData("", "")]
    [InlineData("/Pictures/Trips/", "Pictures/Trips")]
    public void DestinationSurvivesPartialRetryAndCancellationWins(string directory, string expected)
    {
        var path = Path.GetTempFileName();
        var first = Path.GetTempFileName();
        var second = Path.GetTempFileName();
        try
        {
            var store = new PendingFileSendStore(path);
            var item = store.Enqueue("phone", new[] { first, second }, directory);
            Assert.True(store.ReplacePaths(item.Id, new[] { second }));
            var remaining = Assert.Single(new PendingFileSendStore(path).GetAll());
            Assert.Equal(expected, remaining.DestinationPath);
            Assert.Equal("phone", remaining.DeviceId);
            Assert.True(store.Remove(item.Id));
            Assert.False(store.ReplacePaths(item.Id, new[] { second }));
            Assert.Empty(store.GetAll());
        }
        finally
        {
            File.Delete(path);
            File.Delete(first);
            File.Delete(second);
        }
    }

    [Fact]
    public void ReplaySkipsAlreadyDeliveredUploadedAndCancelledFilesOnlyInThisBatch()
    {
        var item = new PendingFileSend("id", "phone", new[] { "a", "b", "c", "d", "e", "f" },
            DateTimeOffset.UtcNow);
        var done = new TransferHistoryRecord { PendingId = "id", DeviceId = "phone",
            FilePath = "a", State = TransferState.Completed };
        var outstanding = item.OutstandingPaths(new[] {
            done,
            done with { FilePath = "b", State = TransferState.AwaitingPickup },
            done with { FilePath = "c", State = TransferState.Cancelled },
            done with { FilePath = "d", DeviceId = "other" },
            done with { FilePath = "e", PendingId = "other" },
            done with { FilePath = "f", State = TransferState.Failed }
        });
        Assert.Equal(new[] { "d", "e", "f" }, outstanding);
    }

    [Fact]
    public void Enqueue_PersistsAndCanReplaceRemainingPaths()
    {
        var directory = Path.Combine(Path.GetTempPath(), $"hinge_pending_{Guid.NewGuid():N}");
        Directory.CreateDirectory(directory);
        var firstPath = Path.Combine(directory, "first.txt");
        var secondPath = Path.Combine(directory, "second.txt");
        File.WriteAllText(firstPath, "first");
        File.WriteAllText(secondPath, "second");
        var queuePath = Path.Combine(directory, "queue.json");

        try
        {
            var store = new PendingFileSendStore(queuePath);
            var item = store.Enqueue("phone-1", new[] { firstPath, secondPath, firstPath });

            var reloaded = new PendingFileSendStore(queuePath).GetAll();
            var loaded = Assert.Single(reloaded);
            Assert.Equal(item.Id, loaded.Id);
            Assert.Equal(new[] { firstPath, secondPath }, loaded.FilePaths);

            Assert.True(store.ReplacePaths(item.Id, new[] { secondPath }));
            var remaining = Assert.Single(new PendingFileSendStore(queuePath).GetAll());
            Assert.Equal(new[] { secondPath }, remaining.FilePaths);

            Assert.True(store.Remove(item.Id));
            Assert.Empty(new PendingFileSendStore(queuePath).GetAll());
        }
        finally
        {
            Directory.Delete(directory, recursive: true);
        }
    }

    [Fact]
    public void Enqueue_DoesNotPersistMissingFiles()
    {
        var queuePath = Path.Combine(
            Path.GetTempPath(),
            $"hinge_pending_{Guid.NewGuid():N}.json");
        var store = new PendingFileSendStore(queuePath);

        Assert.Throws<ArgumentException>(() => store.Enqueue(
            "phone-1",
            new[] { Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")) }));
        Assert.Empty(store.GetAll());
    }
}
