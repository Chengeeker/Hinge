using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Hinge.Core;
using Xunit;

namespace Hinge.Tests;

public class TransferTests
{
    [Fact]
    public async Task OnlyTheOfferingConnectionMayWriteOrFinishAnIncomingFile()
    {
        var directory = Directory.CreateTempSubdirectory("hinge-incoming-owner-");
        try
        {
            var store = new TrustStore(Path.Combine(directory.FullName, "trust.json"));
            using var server = new SessionManager(new DeviceIdentity { DeviceId = "computer", Name = "Computer" }, store, 0);
            using var receiver = new TransferManager(directory.FullName);
            using var phoneA = new SessionManager(new DeviceIdentity { DeviceId = "a", Name = "Phone" }, store, 0);
            using var phoneB = new SessionManager(new DeviceIdentity { DeviceId = "b", Name = "Phone" }, store, 0);
            server.StartListener();
            using var clientA = await phoneA.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort);
            using var clientB = await phoneB.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort);
            var deadline = DateTime.UtcNow.AddSeconds(5);
            while ((server.ConnectionForDevice("a") == null || server.ConnectionForDevice("b") == null) &&
                   DateTime.UtcNow < deadline) await Task.Delay(20);
            var a = server.ConnectionForDevice("a")!;
            var b = server.ConnectionForDevice("b")!;
            Assert.NotNull(a);
            Assert.NotNull(b);
            var id = Guid.NewGuid();
            var bytes = Encoding.UTF8.GetBytes("from A");
            var offer = new FileOfferMessage { TransferId = id.ToString(), FileName = "note.txt",
                BatchId = Guid.NewGuid().ToString(), FileSize = bytes.Length, RequireSaveResult = true };
            var done = new FileCompleteMessage { TransferId = id.ToString(), Sha256 = Convert.ToHexString(SHA256.HashData(bytes)) };
            Task Json(SessionConnection owner, MessageType type, object value) =>
                receiver.HandleIncomingFrameAsync(owner, new ProtocolFrame { Type = type, Payload = JsonSerializer.SerializeToUtf8Bytes(value) });
            Task Chunk(SessionConnection owner, Guid key, byte[] data)
            {
                Assert.True(ProtocolFrame.TryParse(ProtocolFrame.SerializeFileChunk(Guid.Empty, key, 0, 0, data), out var frame));
                return receiver.HandleIncomingFrameAsync(owner, frame!);
            }
            var saved = new TaskCompletionSource<FileSaveResultMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
            phoneA.MessageReceived += (_, ev) =>
            {
                if (ev.Frame.Type == MessageType.FileSaveResult)
                    saved.TrySetResult(JsonSerializer.Deserialize<FileSaveResultMessage>(ev.Frame.Payload)!);
            };
            await Json(a, MessageType.FileOffer, offer);
            await Json(b, MessageType.FileOffer, offer);
            await Chunk(b, id, Encoding.UTF8.GetBytes("from B"));
            await Json(b, MessageType.FileComplete, done);
            Assert.Equal(1, receiver.ActiveTransfersCount);
            await Chunk(a, id, bytes);
            await Json(a, MessageType.FileComplete, done);
            Assert.True((await saved.Task.WaitAsync(TimeSpan.FromSeconds(3))).Success);
            Assert.Equal(bytes, File.ReadAllBytes(Path.Combine(directory.FullName, "note.txt")));
            var failed = new TaskCompletionSource<TransferFailure>(TaskCreationOptions.RunContinuationsAsynchronously);
            receiver.TransferFailed += (_, failure) => failed.TrySetResult(failure);
            saved = new TaskCompletionSource<FileSaveResultMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
            id = Guid.NewGuid();
            offer.TransferId = id.ToString();
            await Json(a, MessageType.FileOffer, offer);
            await Chunk(a, id, new byte[bytes.Length + 1]);
            Assert.False((await saved.Task.WaitAsync(TimeSpan.FromSeconds(3))).Success);
            Assert.Equal(offer.BatchId, (await failed.Task.WaitAsync(TimeSpan.FromSeconds(3))).BatchId);
            Assert.Equal(0, receiver.ActiveTransfersCount);
            id = Guid.NewGuid();
            offer.TransferId = id.ToString();
            await Json(a, MessageType.FileOffer, offer);
            await Chunk(a, id, new byte[] { 1, 2 });
            a.Dispose();
            Assert.Equal(0, receiver.ActiveTransfersCount);
            var partial = Assert.Single(directory.GetFiles("*.part"));
            using var handle = partial.Open(FileMode.Open, FileAccess.Read, FileShare.None);
            Assert.Equal(2, handle.Length);
        }
        finally { directory.Delete(recursive: true); }
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    [InlineData(null)]
    public async Task SendingToSaveResultPeerWaitsForMatchingReceipt(bool? saved)
    {
        var directory = Directory.CreateTempSubdirectory("hinge-save-result-");
        try
        {
            string file = Path.Combine(directory.FullName, "test.txt");
            File.WriteAllText(file, "verify the saved file");
            var store = new TrustStore(Path.Combine(directory.FullName, "trust.json"));
            using var sender = new SessionManager(new DeviceIdentity { DeviceId = "sender", Name = "Sender" }, store, 0);
            using var receiver = new SessionManager(new DeviceIdentity { DeviceId = "receiver", Name = "Receiver" }, store, 0);
            using var transfer = new TransferManager(directory.FullName, null, TimeSpan.FromSeconds(3));
            var complete = new TaskCompletionSource<(SessionConnection Connection, string TransferId)>(
                TaskCreationOptions.RunContinuationsAsynchronously);
            var offerReceived = new TaskCompletionSource<FileOfferMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
            receiver.MessageReceived += async (_, e) =>
            {
                if (e.Frame.Type == MessageType.FileOffer)
                {
                    var offer = JsonSerializer.Deserialize<FileOfferMessage>(e.Frame.Payload)!;
                    offerReceived.TrySetResult(offer);
                    await e.Connection.SendJsonAsync(MessageType.FileSaveResult,
                        new FileSaveResultMessage { TransferId = offer.TransferId, Success = true });
                    await e.Connection.SendJsonAsync(MessageType.FileAccept, new FileAcceptMessage { TransferId = offer.TransferId });
                }
                else if (e.Frame.Type == MessageType.FileComplete)
                {
                    var message = JsonSerializer.Deserialize<FileCompleteMessage>(e.Frame.Payload)!;
                    complete.TrySetResult((e.Connection, message.TransferId));
                }
            };
            receiver.StartListener();
            using var connection = await sender.ConnectToPeerAsync(IPAddress.Loopback, receiver.ListeningPort);
            var handshakeDeadline = DateTime.UtcNow.AddSeconds(5);
            while ((!connection.IsSessionReady || receiver.ConnectionForDevice("sender") == null) &&
                DateTime.UtcNow < handshakeDeadline)
                await Task.Delay(20);
            Assert.True(connection.IsSessionReady);
            typeof(SessionConnection).GetProperty(nameof(SessionConnection.PeerInfo))!.SetValue(connection,
                connection.PeerInfo! with { Capabilities = new[] { "file-save-result-v1" } });
            var sending = transfer.SendFileAsync(connection, file);
            var (peer, transferId) = await complete.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.True((await offerReceived.Task).RequireSaveResult);
            Assert.False(sending.IsCompleted);

            await peer.SendJsonAsync(MessageType.FileSaveResult,
                new FileSaveResultMessage { TransferId = Guid.NewGuid().ToString(), Success = true });
            if (saved.HasValue)
            {
                await peer.SendJsonAsync(MessageType.FileSaveResult,
                    new FileSaveResultMessage { TransferId = transferId, Success = saved.Value, Error = "文件保存失败" });
                if (saved.Value)
                    Assert.Equal(transferId, await sending.WaitAsync(TimeSpan.FromSeconds(5)));
                else
                    Assert.Equal("文件保存失败", (await Assert.ThrowsAsync<TransferRejectedException>(() => sending)).Message);
            }
            else
            {
                Assert.Contains("未收到手机保存确认", (await Assert.ThrowsAsync<TransferUnconfirmedException>(() => sending)).Message);
                Assert.Equal(SessionState.Connected, connection.State);
            }
        }
        finally
        {
            directory.Delete(recursive: true);
        }
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task FileOfferWithoutAcceptance_ClosesStaleSessionAndAllowsFreshSend(bool disconnect)
    {
        var directory = Directory.CreateTempSubdirectory("hinge-transfer-");
        try
        {
            string file = Path.Combine(directory.FullName, "test.txt");
            File.WriteAllText(file, "data after reconnect");
            var store = new TrustStore(Path.Combine(directory.FullName, "trust.json"));
            using var sender = new SessionManager(new DeviceIdentity { DeviceId = "sender", Name = "Sender" }, store, 0);
            using var receiver = new SessionManager(new DeviceIdentity { DeviceId = "receiver", Name = "Receiver" }, store, 0);
            using var receiveTransfer = new TransferManager(Path.Combine(directory.FullName, "received"));
            var logs = new List<string>();
            using var sendTransfer = new TransferManager(directory.FullName, logs.Add, TimeSpan.FromSeconds(1));
            var received = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
            receiveTransfer.FileReceived += (_, path) => received.TrySetResult(path);
            receiver.MessageReceived += (_, e) =>
            {
                if (e.Frame.Type == MessageType.FileOffer && disconnect) e.Connection.Dispose();
            };
            receiver.StartListener();
            using var stale = await sender.ConnectToPeerAsync(IPAddress.Loopback, receiver.ListeningPort);

            await Assert.ThrowsAsync<FileTransferStartException>(
                () => sendTransfer.SendFileAsync(stale, file).WaitAsync(TimeSpan.FromSeconds(5)));
            Assert.Equal(SessionState.Disconnected, stale.State);
            Assert.Contains("phase=accept bytes=0", Assert.Single(logs));
            Assert.Contains($"timeout={!disconnect}", logs[0]);

            // Only the newly authenticated socket is allowed to carry the retry.
            receiver.MessageReceived += async (_, e) => await receiveTransfer.HandleIncomingFrameAsync(e.Connection, e.Frame);
            disconnect = false;
            using var recovered = await sender.ConnectToPeerAsync(IPAddress.Loopback, receiver.ListeningPort);
            await sendTransfer.SendFileAsync(recovered, file);
            string receivedPath = await received.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal(File.ReadAllText(file), File.ReadAllText(receivedPath));
        }
        finally
        {
            directory.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task AcceptedFileWithBlockedFirstChunk_TimesOutAndClosesSocket()
    {
        var directory = Directory.CreateTempSubdirectory("hinge-stalled-transfer-");
        using var resumeReceiver = new ManualResetEventSlim();
        try
        {
            string file = Path.Combine(directory.FullName, "large.bin");
            using (var stream = File.Create(file)) stream.SetLength(24 * 1024 * 1024);
            var store = new TrustStore(Path.Combine(directory.FullName, "trust.json"));
            using var sender = new SessionManager(new DeviceIdentity { DeviceId = "sender", Name = "Sender" }, store, 0);
            using var receiver = new SessionManager(new DeviceIdentity { DeviceId = "receiver", Name = "Receiver" }, store, 0);
            var logs = new List<string>();
            using var transfer = new TransferManager(directory.FullName, logs.Add, TimeSpan.FromSeconds(2));
            receiver.MessageReceived += (_, e) =>
            {
                if (e.Frame.Type != MessageType.FileOffer) return;
                var offer = JsonSerializer.Deserialize<FileOfferMessage>(e.Frame.Payload)!;
#pragma warning disable xUnit1031 // The receiver must stop reading immediately after sending acceptance.
                e.Connection.SendJsonAsync(MessageType.FileAccept, new FileAcceptMessage
                {
                    TransferId = offer.TransferId,
                    Accepted = true
                }).GetAwaiter().GetResult();
#pragma warning restore xUnit1031
                resumeReceiver.Wait(TimeSpan.FromSeconds(8));
            };
            receiver.StartListener();
            using var connection = await sender.ConnectToPeerAsync(IPAddress.Loopback, receiver.ListeningPort);

            await Assert.ThrowsAsync<FileTransferStartException>(
                () => transfer.SendFileAsync(connection, file).WaitAsync(TimeSpan.FromSeconds(6)));
            Assert.Contains("phase=chunk bytes=0", Assert.Single(logs));
            Assert.Contains("timeout=True", logs[0]);
            Assert.Equal(SessionState.Disconnected, connection.State);
        }
        finally
        {
            resumeReceiver.Set();
            directory.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task FolderConflictExchangesOnlyAnOfferUntilAnExplicitChoice()
    {
        var directory = Directory.CreateTempSubdirectory("hinge-folder-");
        try
        {
            string file = Path.Combine(directory.FullName, "test.txt");
            File.WriteAllText(file, "new contents");
            var store = new TrustStore(Path.Combine(directory.FullName, "trust.json"));
            using var sender = new SessionManager(new DeviceIdentity { DeviceId = "sender", Name = "Sender" }, store, 0);
            using var receiver = new SessionManager(new DeviceIdentity { DeviceId = "receiver", Name = "Receiver" }, store, 0);
            using var transfer = new TransferManager(directory.FullName, null, TimeSpan.FromSeconds(3));
            var token = Guid.NewGuid().ToString();
            var batch = Guid.NewGuid();
            var offers = new System.Collections.Concurrent.ConcurrentQueue<FileOfferMessage>();
            int chunks = 0;
            receiver.MessageReceived += async (_, e) =>
            {
                if (e.Frame.Type == MessageType.FileOffer)
                {
                    var offer = JsonSerializer.Deserialize<FileOfferMessage>(e.Frame.Payload)!;
                    offers.Enqueue(offer);
                    await e.Connection.SendJsonAsync(offer.AskIfExists ? MessageType.FileReject : MessageType.FileAccept,
                        new FileAcceptMessage { TransferId = offer.TransferId, Accepted = !offer.AskIfExists, ConflictToken = token });
                }
                if (e.Frame.Type == MessageType.FileChunk) Interlocked.Increment(ref chunks);
                if (e.Frame.Type == MessageType.FileComplete)
                {
                    var message = JsonSerializer.Deserialize<FileCompleteMessage>(e.Frame.Payload)!;
                    await e.Connection.SendJsonAsync(MessageType.FileSaveResult,
                        new FileSaveResultMessage { TransferId = message.TransferId, Success = true });
                }
            };
            receiver.StartListener();
            using var conn = await sender.ConnectToPeerAsync(IPAddress.Loopback, receiver.ListeningPort);
            var until = DateTime.UtcNow.AddSeconds(5);
            while ((!conn.IsSessionReady || receiver.ConnectionForDevice("sender") == null) && DateTime.UtcNow < until)
                await Task.Delay(20);
            Assert.True(conn.IsSessionReady);
            var issue = await Assert.ThrowsAsync<DestinationConflictException>(() =>
                transfer.SendFileAsync(conn, file, destinationPath: "Documents", askIfExists: true));
            Assert.Equal(token, issue.Token);
            Assert.Equal(0, chunks);
            await transfer.SendFileAsync(conn, file, destinationPath: "Documents", replaceToken: issue.Token, batchId: batch.ToString("N"));
            await transfer.SendFileAsync(conn, file, destinationPath: "", askIfExists: true, replaceToken: issue.Token);
            var records = offers.ToArray();
            Assert.Equal(3, records.Length);
            Assert.Equal(token, records[1].ReplaceToken);
            Assert.Equal(batch.ToString(), records[1].BatchId);
            Assert.False(records[2].AskIfExists);
            Assert.Null(records[2].ReplaceToken);
            Assert.Equal(2, chunks);
        }
        finally { directory.Delete(true); }
    }

    [Fact]
    public async Task TransferManager_SendText_Dispatches_TextReceived()
    {
        int port = 0;
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"ts_{Guid.NewGuid()}.json"));
        var serverId = new DeviceIdentity { DeviceId = "server", Name = "Server" };
        using var serverSession = new SessionManager(serverId, store, port);
        serverSession.StartListener();

        string tempDir = Path.Combine(Path.GetTempPath(), $"trans_{Guid.NewGuid()}");
        using var receiverTransfer = new TransferManager(tempDir);
        var textTcs = new TaskCompletionSource<TextTransferMessage>();
        receiverTransfer.TextReceived += (s, msg) => textTcs.TrySetResult(msg);

        serverSession.MessageReceived += async (s, e) =>
        {
            await receiverTransfer.HandleIncomingFrameAsync(e.Connection, e.Frame);
        };

        var clientId = new DeviceIdentity { DeviceId = "client", Name = "Client" };
        using var clientSession = new SessionManager(clientId, store, 0);
        using var clientConn = await clientSession.ConnectToPeerAsync(IPAddress.Loopback, serverSession.ListeningPort);

        using var senderTransfer = new TransferManager();
        var handshakeDeadline = DateTime.UtcNow.AddSeconds(5);
        while ((!clientConn.IsSessionReady || serverSession.ConnectionForDevice("client") == null) && DateTime.UtcNow < handshakeDeadline)
            await Task.Delay(20);
        Assert.True(clientConn.IsSessionReady);
        Assert.NotNull(serverSession.ConnectionForDevice("client"));
        await senderTransfer.SendTextAsync(clientConn, "Hello from Android to Windows 🚀", "text");

        var received = await Task.WhenAny(textTcs.Task, Task.Delay(3000));
        Assert.Equal(textTcs.Task, received);

        var msg = await textTcs.Task;
        Assert.Equal("text", msg.Type);
        Assert.Equal("Hello from Android to Windows 🚀", msg.Content);
    }

    [Fact]
    public async Task TransferManager_StreamFile_Verifies_Sha256_And_Saves_File()
    {
        int port = 52885;
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"ts_{Guid.NewGuid()}.json"));
        var serverId = new DeviceIdentity { DeviceId = "server-file", Name = "Server" };
        using var serverSession = new SessionManager(serverId, store, port);
        serverSession.StartListener();

        string downloadDir = Path.Combine(Path.GetTempPath(), $"dl_{Guid.NewGuid()}");
        using var receiverTransfer = new TransferManager(downloadDir);
        string? offeredHash = null;
        string? completedHash = null;

        serverSession.MessageReceived += async (s, e) =>
        {
            if (e.Frame.Type == MessageType.FileOffer)
            {
                offeredHash = JsonSerializer.Deserialize<FileOfferMessage>(
                    Encoding.UTF8.GetString(e.Frame.Payload))?.Sha256;
            }
            else if (e.Frame.Type == MessageType.FileComplete)
            {
                completedHash = JsonSerializer.Deserialize<FileCompleteMessage>(
                    Encoding.UTF8.GetString(e.Frame.Payload))?.Sha256;
            }
            await receiverTransfer.HandleIncomingFrameAsync(e.Connection, e.Frame);
        };

        var clientId = new DeviceIdentity { DeviceId = "client-file", Name = "Client" };
        using var clientSession = new SessionManager(clientId, store, port + 1);
        using var clientConn = await clientSession.ConnectToPeerAsync(IPAddress.Loopback, port);

        using var senderTransfer = new TransferManager();

        // This assertion exercises negotiated streaming-hash capability, not
        // the deliberately conservative pre-handshake compatibility path.
        var handshakeDeadline = DateTime.UtcNow.AddSeconds(5);
        while ((!clientConn.IsSessionReady || serverSession.ConnectionForDevice("client-file") == null) && DateTime.UtcNow < handshakeDeadline)
            await Task.Delay(20);
        Assert.True(clientConn.IsSessionReady);
        Assert.NotNull(serverSession.ConnectionForDevice("client-file"));

        // Create a test file of 128KB (spanning multiple 64KB chunks)
        string testFile = Path.Combine(Path.GetTempPath(), $"sample_{Guid.NewGuid()}.bin");
        byte[] testBytes = new byte[128 * 1024];
        RandomNumberGenerator.Fill(testBytes);
        File.WriteAllBytes(testFile, testBytes);

        try
        {
            var fileReceivedTcs = new TaskCompletionSource<string>();
            receiverTransfer.FileReceived += (s, path) => fileReceivedTcs.TrySetResult(path);

            // Send file
            string transferId = await senderTransfer.SendFileAsync(clientConn, testFile);
            Assert.False(string.IsNullOrEmpty(transferId));

            var completed = await Task.WhenAny(fileReceivedTcs.Task, Task.Delay(5000));
            Assert.Equal(fileReceivedTcs.Task, completed);
            Assert.Equal(ProtocolFrame.MaxPayloadSize, clientConn.PeerInfo?.MaxPayloadSize);

            string receivedPath = await fileReceivedTcs.Task;
            Assert.True(File.Exists(receivedPath));
            Assert.True(string.IsNullOrEmpty(offeredHash));
            Assert.False(string.IsNullOrWhiteSpace(completedHash));

            byte[] receivedBytes = File.ReadAllBytes(receivedPath);
            Assert.Equal(testBytes.Length, receivedBytes.Length);
            Assert.Equal(testBytes, receivedBytes);
        }
        finally
        {
            if (File.Exists(testFile)) File.Delete(testFile);
            if (Directory.Exists(downloadDir)) Directory.Delete(downloadDir, true);
        }
    }

    [Fact]
    public async Task TransferManager_ConcurrentSameNameTransfers_DoNotSharePartialFile()
    {
        int port = 52890;
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"ts_{Guid.NewGuid()}.json"));
        var serverId = new DeviceIdentity { DeviceId = "server-concurrent", Name = "Server" };
        using var serverSession = new SessionManager(serverId, store, port);
        serverSession.StartListener();

        string downloadDir = Path.Combine(Path.GetTempPath(), $"dl_{Guid.NewGuid()}");
        using var receiverTransfer = new TransferManager(downloadDir);
        var receivedCount = 0;
        var receivedTcs = new TaskCompletionSource<bool>(
            TaskCreationOptions.RunContinuationsAsynchronously);
        receiverTransfer.FileReceived += (_, _) =>
        {
            if (Interlocked.Increment(ref receivedCount) >= 2)
            {
                receivedTcs.TrySetResult(true);
            }
        };

        serverSession.MessageReceived += async (_, args) =>
        {
            await receiverTransfer.HandleIncomingFrameAsync(args.Connection, args.Frame);
        };

        var clientId = new DeviceIdentity { DeviceId = "client-concurrent", Name = "Client" };
        using var clientSession = new SessionManager(clientId, store, port + 1);
        using var clientConn = await clientSession.ConnectToPeerAsync(IPAddress.Loopback, port);
        using var senderTransfer = new TransferManager();

        string sourceDirectory = Path.Combine(Path.GetTempPath(), $"src_{Guid.NewGuid()}");
        string firstFile = Path.Combine(sourceDirectory, "same-name.jpg");
        string secondFile = Path.Combine(sourceDirectory, "nested", "same-name.jpg");
        Directory.CreateDirectory(Path.GetDirectoryName(secondFile)!);
        byte[] firstBytes = new byte[128 * 1024];
        byte[] secondBytes = new byte[128 * 1024];
        RandomNumberGenerator.Fill(firstBytes);
        RandomNumberGenerator.Fill(secondBytes);
        File.WriteAllBytes(firstFile, firstBytes);
        File.WriteAllBytes(secondFile, secondBytes);

        try
        {
            await Task.WhenAll(
                senderTransfer.SendFileAsync(clientConn, firstFile),
                senderTransfer.SendFileAsync(clientConn, secondFile));

            var completed = await Task.WhenAny(receivedTcs.Task, Task.Delay(10000));
            Assert.Equal(receivedTcs.Task, completed);
            string receivedPath = Path.Combine(downloadDir, "same-name.jpg");
            Assert.True(File.Exists(receivedPath));
            byte[] receivedBytes = File.ReadAllBytes(receivedPath);
            var otherBytes = File.ReadAllBytes(Path.Combine(downloadDir, "same-name (1).jpg"));
            Assert.True(
                (receivedBytes.SequenceEqual(firstBytes) && otherBytes.SequenceEqual(secondBytes)) ||
                (receivedBytes.SequenceEqual(secondBytes) && otherBytes.SequenceEqual(firstBytes)));
            Assert.Equal(2, Directory.GetFiles(downloadDir).Length);
        }
        finally
        {
            if (Directory.Exists(sourceDirectory)) Directory.Delete(sourceDirectory, true);
            if (Directory.Exists(downloadDir)) Directory.Delete(downloadDir, true);
        }
    }

    [Fact]
    public void ProtocolFrame_PooledPayloadSlice_UsesExplicitPayloadLength()
    {
        var raw = ProtocolFrame.SerializeFileChunk(Guid.NewGuid(), Guid.NewGuid(), 1, 0, new byte[] { 1, 2, 3, 4 });
        var header = raw.AsSpan(0, ProtocolFrame.HeaderSize);
        var actualPayloadLength = raw.Length - ProtocolFrame.HeaderSize;
        var oversizedPoolBuffer = new byte[actualPayloadLength + 1024];
        raw.AsSpan(ProtocolFrame.HeaderSize, actualPayloadLength).CopyTo(oversizedPoolBuffer);
        Array.Fill(oversizedPoolBuffer, (byte)0xAB, actualPayloadLength, 1024);

        Assert.True(ProtocolFrame.TryCreate(header, oversizedPoolBuffer, actualPayloadLength, out var frame));
        Assert.NotNull(frame);
        Assert.Equal(actualPayloadLength, frame!.PayloadLength);
        Assert.Equal(actualPayloadLength, frame.PayloadMemory.Length);
        Assert.Equal(actualPayloadLength, frame.PayloadSpan.Length);
        Assert.Equal(new byte[] { 1, 2, 3, 4 }, frame.PayloadSpan[^4..].ToArray());
    }

    [Fact]
    public async Task HandleFileOffer_SameDeviceNewConnection_ReplacesStaleIncomingTransferAndResumesFromOffset()
    {
        var directory = Directory.CreateTempSubdirectory("hinge-incoming-resume-");
        try
        {
            var store = new TrustStore(Path.Combine(directory.FullName, "trust.json"));
            using var server = new SessionManager(new DeviceIdentity { DeviceId = "computer", Name = "PC" }, store, 0);
            using var receiver = new TransferManager(directory.FullName);
            using var phoneOld = new SessionManager(new DeviceIdentity { DeviceId = "same-phone", Name = "Phone" }, store, 0);
            using var phoneNew = new SessionManager(new DeviceIdentity { DeviceId = "same-phone", Name = "Phone" }, store, 0);
            server.StartListener();

            using var clientOld = await phoneOld.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort);
            var deadline = DateTime.UtcNow.AddSeconds(5);
            while (server.ConnectionForDevice("same-phone") == null && DateTime.UtcNow < deadline)
                await Task.Delay(20);
            var oldServerConn = server.ConnectionForDevice("same-phone")!;
            Assert.NotNull(oldServerConn);

            var id = Guid.NewGuid();
            var content = Encoding.UTF8.GetBytes("hello-5g-resume");
            var offer = new FileOfferMessage
            {
                TransferId = id.ToString(),
                FileName = "resume.txt",
                FileSize = content.Length,
                Sha256 = Convert.ToHexString(SHA256.HashData(content)).ToLowerInvariant()
            };

            Task SendFrameAsync(SessionConnection owner, MessageType type, object value) =>
                receiver.HandleIncomingFrameAsync(owner, new ProtocolFrame { Type = type, Payload = JsonSerializer.SerializeToUtf8Bytes(value) });
            Task SendChunkAsync(SessionConnection owner, long offset, byte[] data)
            {
                Assert.True(ProtocolFrame.TryParse(ProtocolFrame.SerializeFileChunk(Guid.Empty, id, 0, offset, data), out var frame));
                return receiver.HandleIncomingFrameAsync(owner, frame!);
            }

            await SendFrameAsync(oldServerConn, MessageType.FileOffer, offer);
            await SendChunkAsync(oldServerConn, 0, content[..5]);
            Assert.Equal(1, receiver.ActiveTransfersCount);

            // Second connection from the same DeviceId after >3s (simulated by backdating old connection).
            var createdField = typeof(SessionConnection).GetField("<CreatedAtTicks>k__BackingField",
                System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic);
            createdField?.SetValue(oldServerConn, System.Diagnostics.Stopwatch.GetTimestamp() - System.Diagnostics.Stopwatch.Frequency * 10);

            var accepted = new TaskCompletionSource<FileAcceptMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
            phoneNew.MessageReceived += (_, ev) =>
            {
                if (ev.Frame.Type == MessageType.FileAccept)
                {
                    var msg = JsonSerializer.Deserialize<FileAcceptMessage>(ev.Frame.PayloadSpan)!;
                    if (msg.TransferId == offer.TransferId) accepted.TrySetResult(msg);
                }
            };

            using var clientNew = await phoneNew.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort);
            deadline = DateTime.UtcNow.AddSeconds(5);
            while ((server.ConnectionForDevice("same-phone") == null ||
                    ReferenceEquals(server.ConnectionForDevice("same-phone"), oldServerConn)) &&
                   DateTime.UtcNow < deadline)
                await Task.Delay(20);
            var newServerConn = server.ConnectionForDevice("same-phone")!;
            Assert.NotSame(oldServerConn, newServerConn);

            // Re-offer the same TransferId on the new connection; must resume from offset 5 instead of rejecting.
            await SendFrameAsync(newServerConn, MessageType.FileOffer, offer);
            var accept = await accepted.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.True(accept.Accepted);
            Assert.Equal(5, accept.Offset);

            await SendChunkAsync(newServerConn, 5, content[5..]);
            await SendFrameAsync(newServerConn, MessageType.FileComplete, new FileCompleteMessage
            {
                TransferId = offer.TransferId,
                Sha256 = offer.Sha256,
                Success = true
            });
            Assert.Equal(content, File.ReadAllBytes(Path.Combine(directory.FullName, "resume.txt")));
        }
        finally { directory.Delete(recursive: true); }
    }
}
