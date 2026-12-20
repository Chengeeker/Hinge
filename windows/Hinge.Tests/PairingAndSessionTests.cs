using System.Net;
using System.Net.Sockets;
using System.Text;
using Hinge.Core;
using Xunit;

namespace Hinge.Tests;

public class PairingAndSessionTests
{
    [Fact]
    public async Task StaleTargetCannotReplaceAnEstablishedSession()
    {
        var path = Path.Combine(Path.GetTempPath(), $"target_{Guid.NewGuid()}.json");
        using var server = new SessionManager(new DeviceIdentity { DeviceId = "new-phone" }, new TrustStore(path), 0);
        using var client = new SessionManager(new DeviceIdentity { DeviceId = "pc" }, new TrustStore(path), 0);
        server.StartListener();
        using var valid = await client.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort, expectedDeviceId: "new-phone");
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        while (!valid.IsSessionReady || server.ConnectionForDevice("pc") == null) await Task.Delay(10, timeout.Token);
        var original = server.ConnectionForDevice("pc");
        Assert.NotNull(original);
        using var stale = await client.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort, expectedDeviceId: "old-phone");
        while (stale.State != SessionState.Disconnected) await Task.Delay(10, timeout.Token);
        Assert.Null(stale.PeerInfo);
        Assert.Null(stale.EstablishedPeer);
        Assert.True(valid.IsSessionReady);
        Assert.Same(original, server.ConnectionForDevice("pc"));
        valid.Dispose();
        Assert.Equal(SessionState.Disconnected, valid.State);
        Assert.Equal("new-phone", valid.EstablishedPeer?.DeviceId);
    }

    [Fact]
    public void TrustStore_Add_IsTrusted_And_Revoke_Works()
    {
        string tempFile = Path.Combine(Path.GetTempPath(), $"trust_{Guid.NewGuid()}.json");
        try
        {
            var store = new TrustStore(tempFile);
            Assert.False(store.IsTrusted("dev-001"));

            var trusted = new TrustedDevice
            {
                DeviceId = "dev-001",
                Name = "Android Tablet",
                TrustState = TrustState.Trusted
            };
            store.AddOrUpdate(trusted);

            Assert.True(store.IsTrusted("dev-001"));
            Assert.Equal("Android Tablet", store.GetDevice("dev-001")?.Name);

            // Re-load from same file to test persistence
            var store2 = new TrustStore(tempFile);
            Assert.True(store2.IsTrusted("dev-001"));

            // Revoke
            Assert.True(store2.Revoke("dev-001"));
            Assert.False(store2.IsTrusted("dev-001"));
        }
        finally
        {
            if (File.Exists(tempFile)) File.Delete(tempFile);
        }
    }

    [Fact]
    public void PairingManager_Derives_Deterministic_6Digit_Pin()
    {
        string initId = "c85d7b5f-519b-4e12-8e10-3b0222a7f05a";
        string recvId = "1ab063eb-c033-46c7-b908-10763fd66229";
        string salt = "abc12345";

        int pin1 = PairingManager.DerivePin(initId, recvId, salt);
        int pin2 = PairingManager.DerivePin(initId, recvId, salt);

        Assert.Equal(pin1, pin2);
        Assert.InRange(pin1, 100000, 999999);
    }

    [Fact]
    public void PairingManager_Derives_Deterministic_6Digit_SasCode()
    {
        string secretStr = "shared-secret-key-12345";
        string nonceA = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
        string nonceB = "09f8e7d6c5b4a39281706f5e4d3c2b1a";
        string pubKeyA = "pubkey_phone_alice";
        string pubKeyB = "pubkey_pc_bob";

        string sas1 = PairingManager.DeriveSasCode(secretStr, nonceA, nonceB, pubKeyA, pubKeyB);
        string sas2 = PairingManager.DeriveSasCode(secretStr, nonceA, nonceB, pubKeyA, pubKeyB);

        Assert.Equal(sas1, sas2);
        Assert.Equal(6, sas1.Length);
        Assert.True(int.TryParse(sas1, out int code));
        Assert.InRange(code, 100000, 999999);

        // Different nonce must yield different SAS code
        string nonceBAltered = "19f8e7d6c5b4a39281706f5e4d3c2b1b";
        string sasDifferent = PairingManager.DeriveSasCode(secretStr, nonceA, nonceBAltered, pubKeyA, pubKeyB);
        Assert.NotEqual(sas1, sasDifferent);
    }

    [Fact]
    public void PairingManager_Interactive_Pairing_Flow_Works()
    {
        var localId = new DeviceIdentity { DeviceId = "pc-bob", Name = "Bob PC" };
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"ts_{Guid.NewGuid()}.json"));
        var mgr = new PairingManager(localId, store);

        var req = new PairRequestMessage
        {
            InitiatorDeviceId = "phone-alice",
            InitiatorName = "Alice Phone",
            InitiatorNonce = "a1b2c3d4e5f60718293a4b5c6d7e8f90",
            InitiatorPublicKey = "alice_pubkey_sample",
            Timestamp = DateTimeOffset.UtcNow.ToUnixTimeSeconds()
        };

        var confirm = mgr.CreatePairConfirm(req, accepted: true);
        Assert.True(confirm.Accepted);
        Assert.Equal(6, confirm.SasCode.Length);
        Assert.NotEmpty(confirm.ReceiverNonce);

        mgr.SaveTrustedPeer(req.InitiatorDeviceId, req.InitiatorName, req.InitiatorPublicKey);
        Assert.True(mgr.IsPeerTrusted("phone-alice"));
    }

    [Fact]
    public void PairingManager_LocalCode_UsesChallengeBoundProof()
    {
        const string code = "654321";
        const string challenge = "00112233445566778899aabbccddeeff";

        Assert.True(PairingManager.IsValidPairingCode(code));
        Assert.False(PairingManager.IsValidPairingCode("65432"));
        Assert.False(PairingManager.IsValidPairingCode("65432a"));

        string proof = PairingManager.CreateProof(code, challenge);
        Assert.True(PairingManager.VerifyProof(code, challenge, proof));
        Assert.False(PairingManager.VerifyProof("654320", challenge, proof));
        Assert.False(PairingManager.VerifyProof(code, "changed", proof));
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task SessionManager_LocalPairingCode_AllowsCorrectRemoteCode(bool manualConnect)
    {
        int port;
        using (var probe = new TcpListener(IPAddress.Loopback, 0))
        {
            probe.Start();
            port = ((IPEndPoint)probe.LocalEndpoint).Port;
        }

        string storePath = Path.Combine(Path.GetTempPath(), $"pairing_{Guid.NewGuid()}.json");
        try
        {
            var serverId = new DeviceIdentity { DeviceId = "pairing-server", Name = "Pairing Server" };
            using var server = new SessionManager(
                serverId,
                new TrustStore(storePath),
                port,
                localPairingCode: "654321");
            server.StartListener();

            SessionConnection? incoming = null;
            server.ClientConnected += (_, connection) => incoming = connection;

            var clientId = new DeviceIdentity { DeviceId = "pairing-client", Name = "Pairing Client" };
            using var client = new SessionManager(
                clientId,
                new TrustStore(Path.Combine(Path.GetTempPath(), $"pairing_client_{Guid.NewGuid()}.json")),
                port + 1);
            using var outgoing = await client.ConnectToPeerAsync(
                IPAddress.Loopback,
                port,
                remotePairingCode: "654321",
                manualConnect: manualConnect);

            var deadline = DateTime.UtcNow.AddSeconds(3);
            while (DateTime.UtcNow < deadline &&
                   (outgoing.State != SessionState.Connected ||
                    incoming?.State != SessionState.Connected))
            {
                await Task.Delay(20);
            }

            Assert.Equal(SessionState.Connected, outgoing.State);
            Assert.Equal(SessionState.Connected, incoming?.State);
            Assert.True(outgoing.IsPairingAuthenticated);
            Assert.True(incoming?.IsPairingAuthenticated);
            Assert.Equal(manualConnect, incoming?.PeerInfo?.ManualConnect);
            Assert.False(outgoing.PeerInfo?.ManualConnect);
        }
        finally
        {
            if (File.Exists(storePath)) File.Delete(storePath);
        }
    }

    [Theory]
    [InlineData("", "", "", true)]
    [InlineData("111111", "", "", true)]
    [InlineData("", "222222", "222222", true)]
    [InlineData("111111", "222222", "222222", true)]
    [InlineData("222222", "222222", "222222", true)]
    [InlineData("111111", "222222", "222222", false)]
    public async Task ASelectedTargetOnlyRequestsItsOwnCode(string callerCode, string targetCode,
        string supplied, bool manual)
    {
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"codes_{Guid.NewGuid()}.json"));
        using var target = new SessionManager(new DeviceIdentity { DeviceId = "phone" }, store, 0, targetCode);
        using var caller = new SessionManager(new DeviceIdentity { DeviceId = "desktop" }, store, 0, callerCode);
        target.StartListener();
        using var dial = await caller.ConnectToPeerAsync(IPAddress.Loopback, target.ListeningPort, supplied,
            manualConnect: manual, expectedDeviceId: "PHONE");
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(4));
        while (!dial.IsSessionReady || target.ConnectionForDevice("DESKTOP") == null)
            await Task.Delay(15, timeout.Token);
        var accepted = target.ConnectionForDevice("desktop")!;
        Assert.True(accepted.IsPairingAuthenticated);
        Assert.True(dial.IsPairingAuthenticated);
        Assert.Equal(targetCode.Length > 0, dial.TargetPairingConfirmed);
        Assert.Equal(callerCode.Length > 0, accepted.EstablishedPeer!.PairingRequired);
        Assert.Equal(targetCode.Length > 0, dial.EstablishedPeer!.PairingRequired);
        Assert.Equal(callerCode, caller.LocalPairingCode);
        Assert.Equal(targetCode, target.LocalPairingCode);
    }

    [Theory]
    [InlineData("", "")]
    [InlineData("", "999999")]
    [InlineData("111111", "111111")]
    public async Task UnconfirmedCodeNeverMarksEitherSideReady(string callerCode, string supplied)
    {
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"denied_{Guid.NewGuid()}.json"));
        using var target = new SessionManager(new DeviceIdentity { DeviceId = "phone" }, store, 0, "222222");
        using var caller = new SessionManager(new DeviceIdentity { DeviceId = "desktop" }, store, 0, callerCode);
        target.StartListener();
        using var dial = await caller.ConnectToPeerAsync(IPAddress.Loopback, target.ListeningPort, supplied,
            manualConnect: true, expectedDeviceId: "phone");
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(4));
        while (dial.State != SessionState.Disconnected) await Task.Delay(10, timeout.Token);
        Assert.False(dial.IsPairingAuthenticated);
        Assert.False(dial.TargetPairingConfirmed);
        Assert.NotNull(dial.PairingError);
        Assert.Null(dial.EstablishedPeer);
        Assert.Null(target.ConnectionForDevice("desktop"));
    }

    [Theory]
    [InlineData(true, true)]
    [InlineData(false, false)]
    public async Task AReverseOrAutomaticRequestCannotActAsALocalChoice(bool manual, bool reverse)
    {
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"reverse_{Guid.NewGuid()}.json"));
        using var target = new SessionManager(new DeviceIdentity { DeviceId = "phone" }, store, 0);
        using var caller = new SessionManager(new DeviceIdentity { DeviceId = "desktop" }, store, 0, "111111");
        target.StartListener();
        using var dial = await caller.ConnectToPeerAsync(IPAddress.Loopback, target.ListeningPort,
            manualConnect: manual, expectedDeviceId: "phone", reverseReply: reverse);
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(4));
        while (dial.PairingError == null) await Task.Delay(10, timeout.Token);
        Assert.False(dial.IsSessionReady);
        Assert.Null(target.ConnectionForDevice("desktop"));
    }

    [Theory]
    [InlineData(true, "")]
    [InlineData(false, "")]
    [InlineData(true, "222222")]
    [InlineData(false, "222222")]
    public async Task OnlySuccessfulManualVerificationResumesTheDisconnectedDevice(bool disconnectOnCaller, string code)
    {
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"resume_{Guid.NewGuid()}.json"));
        using var target = new SessionManager(new DeviceIdentity { DeviceId = "phone" }, store, 0, code);
        using var caller = new SessionManager(new DeviceIdentity { DeviceId = "desktop" }, store, 0);
        using var other = new SessionManager(new DeviceIdentity { DeviceId = "other" }, store, 0);
        target.StartListener();
        other.StartListener();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(6));
        var local = disconnectOnCaller ? caller : target;
        string id = disconnectOnCaller ? "PHONE" : "DESKTOP";
        Task<SessionConnection> Dial(string supplied, bool manual) =>
            caller.ConnectToPeerAsync(IPAddress.Loopback, target.ListeningPort, supplied, timeout.Token,
                manualConnect: manual, expectedDeviceId: "phone");

        using var independent = await local.ConnectToPeerAsync(IPAddress.Loopback, other.ListeningPort,
            manualConnect: true, expectedDeviceId: "other");
        using var initial = await Dial(code, true);
        while (!independent.IsSessionReady || !initial.IsSessionReady || target.ConnectionForDevice("desktop") == null)
            await Task.Delay(10, timeout.Token);
        local.DisconnectDevice(id);
        while (initial.State != SessionState.Disconnected) await Task.Delay(10, timeout.Token);

        if (code.Length > 0)
        {
            using var wrong = await Dial("111111", true);
            while (wrong.State != SessionState.Disconnected) await Task.Delay(10, timeout.Token);
            Assert.Null(wrong.EstablishedPeer);
        }
        Assert.True(local.IsManuallyDisconnected(id.ToLowerInvariant()));
        Assert.Null(local.ConnectionForDevice(id));
        using var automatic = await Dial(code, false);
        while (automatic.State != SessionState.Disconnected) await Task.Delay(10, timeout.Token);
        Assert.True(local.IsManuallyDisconnected(id));
        Assert.Null(local.ConnectionForDevice(id));
        if (disconnectOnCaller || code.Length > 0) Assert.Null(automatic.EstablishedPeer);

        using var resumed = await Dial(code, true);
        while (!resumed.IsSessionReady || target.ConnectionForDevice("desktop") == null)
            await Task.Delay(10, timeout.Token);
        Assert.Equal(code.Length > 0, resumed.TargetPairingConfirmed);
        Assert.False(local.IsManuallyDisconnected(id));
        Assert.Same(independent, local.ConnectionForDevice("other"));
    }

    [Fact]
    public async Task ManualHandshakeStartedBeforeDisconnectCannotClearIt()
    {
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"pending_{Guid.NewGuid()}.json"));
        using var target = new SessionManager(new DeviceIdentity { DeviceId = "desktop" }, store, 0);
        target.StartListener();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        using var socket = new TcpClient();
        await socket.ConnectAsync(IPAddress.Loopback, target.ListeningPort, timeout.Token);
        while (target.ActiveConnections.Count == 0) await Task.Delay(10, timeout.Token);
        var pending = Assert.Single(target.ActiveConnections);
        target.DisconnectDevice("phone");
        using var delayed = new SessionConnection(socket, new DeviceIdentity { DeviceId = "phone" },
            isOutbound: true, manualConnect: true, expectedDeviceId: "desktop");
        delayed.Start();
        while (pending.State != SessionState.Disconnected) await Task.Delay(10, timeout.Token);
        Assert.Null(pending.EstablishedPeer);
        Assert.True(target.IsManuallyDisconnected("PHONE"));
        Assert.Null(target.ConnectionForDevice("phone"));
    }

    [Fact]
    public async Task ChangingPairingCodeRevokesOldSessionsAndRequiresNewProof()
    {
        string path = Path.Combine(Path.GetTempPath(), $"pairing_rotation_{Guid.NewGuid()}.json");
        var store = new TrustStore(path);
        using var server = new SessionManager(new DeviceIdentity { DeviceId = "rotation-host" }, store, 0,
            localPairingCode: "123456");
        using var client = new SessionManager(new DeviceIdentity { DeviceId = "rotation-peer" }, store, 0);
        server.StartListener();

        using var first = await client.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort, "123456");
        await WaitFor(() => server.ConnectionForDevice("rotation-peer") != null);
        var original = server.ConnectionForDevice("rotation-peer")!;
        server.LocalPairingCode = "123456";
        Assert.Same(original, server.ConnectionForDevice("rotation-peer"));

        using var pending = new TcpClient();
        await pending.ConnectAsync(IPAddress.Loopback, server.ListeningPort);
        await WaitFor(() => server.ActiveConnections.Count == 2);

        server.LocalPairingCode = "654321";
        Assert.Empty(server.ActiveConnections);
        Assert.Equal(SessionState.Disconnected, original.State);
        using var stale = await client.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort, "123456");
        await WaitFor(() => stale.State == SessionState.Disconnected);
        Assert.NotNull(stale.PairingError);
        Assert.Null(stale.EstablishedPeer);
        Assert.Null(server.ConnectionForDevice("rotation-peer"));
        using var fresh = await client.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort, "654321");
        await WaitFor(() => server.ConnectionForDevice("rotation-peer") != null);
        server.LocalPairingCode = "";
        await WaitFor(() => fresh.State == SessionState.Disconnected);
        using var cleared = await client.ConnectToPeerAsync(IPAddress.Loopback, server.ListeningPort);
        await WaitFor(() => cleared.IsSessionReady && server.ConnectionForDevice("rotation-peer") != null);
        Assert.False(cleared.EstablishedPeer!.PairingRequired);

        static async Task WaitFor(Func<bool> predicate)
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(3));
            while (!predicate()) await Task.Delay(15, timeout.Token);
        }
    }

    [Fact]
    public async Task SessionManager_Loopback_Connection_Transfers_Frame()
    {
        int port = 52860;
        var localId = new DeviceIdentity { DeviceId = "server-dev", Name = "Server" };
        var store = new TrustStore(Path.Combine(Path.GetTempPath(), $"ts_{Guid.NewGuid()}.json"));
        using var server = new SessionManager(localId, store, port);
        server.StartListener();

        var tcs = new TaskCompletionSource<ProtocolFrame>();
        SessionConnection? incomingConnection = null;
        server.ClientConnected += (_, connection) => incomingConnection = connection;
        server.MessageReceived += (s, e) =>
        {
            tcs.TrySetResult(e.Frame);
        };

        var clientId = new DeviceIdentity { DeviceId = "client-dev", Name = "Client" };
        using var clientSession = new SessionManager(clientId, store, port + 1);
        using var connection = await clientSession.ConnectToPeerAsync(IPAddress.Loopback, port);

        var handshakeDeadline = DateTime.UtcNow.AddSeconds(3);
        while ((incomingConnection?.RemoteDeviceId == null || connection.RemoteDeviceId == null) &&
               DateTime.UtcNow < handshakeDeadline)
        {
            await Task.Delay(20);
        }
        Assert.Equal("client-dev", incomingConnection?.RemoteDeviceId);
        Assert.Equal("server-dev", connection.RemoteDeviceId);
        Assert.Contains(
            ProtocolCompression.Capability,
            incomingConnection?.PeerInfo?.Capabilities ?? Array.Empty<string>());
        Assert.Contains(
            ProtocolCompression.Capability,
            connection.PeerInfo?.Capabilities ?? Array.Empty<string>());

        byte[] payload = Encoding.UTF8.GetBytes(
            string.Concat(Enumerable.Repeat("Hello Secure World ", 300)));
        await connection.SendFrameAsync(MessageType.TextMessage, payload);

        var received = await Task.WhenAny(tcs.Task, Task.Delay(3000));
        Assert.Equal(tcs.Task, received);

        var frame = await tcs.Task;
        Assert.Equal(MessageType.TextMessage, frame.Type);
        Assert.Equal(payload, frame.Payload);
    }

    [Fact]
    public void SessionManager_Uses_Ephemeral_Port_When_Default_Is_Occupied()
    {
        using var blocker = new TcpListener(IPAddress.Any, 0);
        blocker.Start();
        int blockedPort = ((IPEndPoint)blocker.LocalEndpoint).Port;

        var localId = new DeviceIdentity { DeviceId = "fallback-server", Name = "Fallback Server" };
        var storePath = Path.Combine(Path.GetTempPath(), $"ts_{Guid.NewGuid()}.json");
        try
        {
            using var session = new SessionManager(
                localId,
                new TrustStore(storePath),
                blockedPort);
            session.StartListener();

            Assert.True(session.IsListening);
            Assert.NotEqual(blockedPort, session.ListeningPort);
            Assert.InRange(session.ListeningPort, 1, 65535);
        }
        finally
        {
            if (File.Exists(storePath)) File.Delete(storePath);
        }
    }
}
