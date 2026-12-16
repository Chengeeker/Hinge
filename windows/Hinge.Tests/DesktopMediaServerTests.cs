using System.Buffers.Binary;
using System.Net.Security;
using System.Net.Sockets;
using System.Runtime.CompilerServices;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using Hinge.Core;
using Hinge.Platform;

namespace Hinge.Tests;

public partial class DesktopMediaServerTests
{
    [Theory]
    [InlineData(true, true, "smooth", 1280)]
    [InlineData(true, false, "clear", 1920)]
    [InlineData(false, true, "unsupported", 2560)]
    [InlineData(false, false, "dataSaver", 2560)]
    public async Task AuthorizedViewerReceivesOnlyNegotiatedMedia(bool requestsAudio, bool allowsAudio, string requestedProfile, int edge)
    {
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var identity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        string path = Path.Combine(Path.GetTempPath(), "HingeDesktop-" + Guid.NewGuid().ToString("N") + ".json");
        await File.WriteAllTextAsync(path, JsonSerializer.Serialize(new Dictionary<string, string>
            { ["phone"] = DesktopPeerIdentity.Fingerprint(identity.RawData) }));
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(6));
        var settings = new DesktopVideoSettings(LongestEdge: 2560, MonitorDeviceName: @"\\.\DISPLAY3", ShareAudio: allowsAudio);
        await using var server = new DesktopMediaServer(certificate, _ => true, (_, _) => Task.FromResult(false),
            (_, request, token) =>
            {
                var applied = settings.ForProfile(request.Profile);
                Assert.Equal(settings.MonitorDeviceName, applied.MonitorDeviceName);
                return ValueTask.FromResult(new DesktopStreamViewer(AudioFrames(token), null, applied));
            }, path);
        try
        {
            server.Start();
            Assert.False(server.TunnelListening);
            using var socket = new TcpClient();
            await socket.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
            using var tls = await ConnectAsync(socket, identity, timeout.Token);
            await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Phone", mediaHeartbeat = true, timingProbe = true,
                audio = requestsAudio, profile = requestedProfile }, timeout.Token);
            using var ready = await ReadAsync(tls, timeout.Token);
            Assert.True(ready.RootElement.GetProperty("qualityProfiles").GetBoolean());
            Assert.Equal(edge, ready.RootElement.GetProperty("longestEdge").GetInt32());
            Assert.Equal(requestedProfile is "unsupported" or "dataSaver" ? "host" : requestedProfile, ready.RootElement.GetProperty("profile").GetString());
            Assert.False(ready.RootElement.GetProperty("tunnel").GetBoolean());
            Assert.Equal(JsonValueKind.Null, ready.RootElement.GetProperty("wakeOnLan").ValueKind);
            Assert.Equal(allowsAudio, ready.RootElement.GetProperty("audioAvailable").GetBoolean());
            Assert.Equal(allowsAudio && requestsAudio, ready.RootElement.GetProperty("audio").GetBoolean());
            Assert.True((await DesktopVideoProtocol.ReadAsync(tls, timeout.Token))!.IsVideoFrame);
            var next = await DesktopVideoProtocol.ReadAsync(tls, timeout.Token);
            Assert.Equal(allowsAudio && requestsAudio ? DesktopVideoCodec.PcmStereo : DesktopVideoCodec.H264, next!.Codec);
            if (allowsAudio && requestsAudio) Assert.True((await DesktopVideoProtocol.ReadAsync(tls, timeout.Token))!.IsVideoFrame);
            await SendAsync(tls, new { action = "keepAlive", probeTimeMs = 123L }, timeout.Token);
            var echo = await DesktopVideoProtocol.ReadAsync(tls, timeout.Token);
            Assert.Equal(DesktopVideoFlags.ProbeEcho, echo!.Flags);
            Assert.Equal(123L, echo.PresentationTimeUs);
            Assert.False(echo.IsVideoFrame);
        }
        finally { File.Delete(path); }
    }

    [Fact]
    public async Task TunnelRequiresLocalPinAndRevocableTrustWithoutAnOrdinarySession()
    {
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var identity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        using var changed = CreateCertificate("changed", "1.3.6.1.5.5.7.3.2");
        string path = Path.Combine(Path.GetTempPath(), "HingeTunnel-" + Guid.NewGuid().ToString("N") + ".json");
        string pin = DesktopPeerIdentity.Fingerprint(identity.RawData);
        await File.WriteAllTextAsync(path, JsonSerializer.Serialize(new Dictionary<string, string>
            { ["phone"] = pin, ["removed"] = pin }));
        var trust = new TrustStore(path + ".trust");
        trust.AddOrUpdate(new TrustedDevice { DeviceId = "phone", Name = "Phone" });
        trust.AddOrUpdate(new TrustedDevice { DeviceId = "unpaired", Name = "Unpaired" });
        var injector = new MockInputInjector();
        using var manager = new RemoteInputManager(injector, trust, enabled: true);
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(25));
        var token = timeout.Token;
        int approvals = 0, prepared = 0;
        DesktopMediaServer CreateServer() => new(certificate, _ => false,
            (_, _) => { Interlocked.Increment(ref approvals); return Task.FromResult(false); },
            (id, request, ct) =>
            {
                Interlocked.Increment(ref prepared);
                Assert.True(request.Tunnel);
                var settings = new DesktopVideoSettings().ForProfile(request.Profile);
                return ValueTask.FromResult(new DesktopStreamViewer(Frames(() => { }, ct),
                    manager.BeginAuthenticatedControl(id), settings));
            }, path, _ => { }, isTrustedTunnelPeer: trust.IsTrusted);
        await using var server = CreateServer();
        try
        {
            server.Start();
            Assert.True(server.TunnelListening);
            Assert.NotEqual(DesktopMediaServer.TunnelPort, server.Port);
            await using (var conflict = CreateServer())
            {
                conflict.Start();
                Assert.False(conflict.TunnelListening);
                Assert.True(conflict.Port > 0);
            }

            async Task RejectAsync(string id, X509Certificate2 cert, bool tunnel = true,
                bool verifyIdentity = false, int port = DesktopMediaServer.TunnelPort)
            {
                var idle = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                void Idle(object? sender, EventArgs args) => idle.TrySetResult(true);
                server.StatusChanged += Idle;
                try
                {
                    using var socket = new TcpClient();
                    await socket.ConnectAsync("127.0.0.1", port, token);
                    using var tls = await ConnectAsync(socket, cert, token);
                    await SendAsync(tls, new { version = 1, deviceId = id, name = "Phone", tunnel, verifyIdentity }, token);
                    Assert.Equal(0, await tls.ReadAsync(new byte[1], token));
                    await idle.Task.WaitAsync(token);
                }
                finally { server.StatusChanged -= Idle; }
            }

            await RejectAsync("unpaired", identity);
            await RejectAsync("phone", changed);
            await RejectAsync("removed", identity);
            await RejectAsync("phone", identity, verifyIdentity: true);
            await RejectAsync("phone", identity, tunnel: false);
            await RejectAsync("phone", identity, port: server.Port);
            Assert.Equal(0, approvals);
            Assert.Equal(0, prepared);

            using var socket = new TcpClient();
            await socket.ConnectAsync("127.0.0.1", DesktopMediaServer.TunnelPort, token);
            using var tls = await ConnectAsync(socket, identity, token);
            await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Phone", tunnel = true,
                mediaHeartbeat = true, wakeOnLan = true, profile = "dataSaver" }, token);
            using var ready = await ReadAsync(tls, token);
            Assert.True(ready.RootElement.GetProperty("tunnel").GetBoolean());
            Assert.True(ready.RootElement.GetProperty("canControl").GetBoolean());
            Assert.Equal(JsonValueKind.Null, ready.RootElement.GetProperty("wakeOnLan").ValueKind);
            Assert.Equal("dataSaver", ready.RootElement.GetProperty("profile").GetString());
            Assert.Equal(2_000_000, ready.RootElement.GetProperty("bitrate").GetInt32());
            Assert.Equal(1280, ready.RootElement.GetProperty("longestEdge").GetInt32());
            Assert.Equal(30, ready.RootElement.GetProperty("framesPerSecond").GetInt32());
            Assert.True((await DesktopVideoProtocol.ReadAsync(tls, token))!.IsVideoFrame);
            Assert.True(server.ActiveTunnel);
            Assert.Equal(1, prepared);
            await SendAsync(tls, new { action = "input", data = Convert.ToBase64String(new RemoteInputEvent
                { ActionType = RemoteActionType.MouseMove, DeltaX = 21, DeltaY = -3 }.Serialize()) }, token);
            while (injector.LastMoveX != 21) await Task.Delay(10, token);
            Assert.Equal(-3, injector.LastMoveY);
            Assert.True(trust.Revoke("phone"));
            // The next outbound packet must re-check trust even if the viewer never sends another input.
            Assert.Null(await DesktopVideoProtocol.ReadAsync(tls, token));
            Assert.Equal(0, approvals);
        }
        finally { File.Delete(path); File.Delete(path + ".trust"); }
    }

    private static async IAsyncEnumerable<DesktopVideoPacket> AudioFrames([EnumeratorCancellation] CancellationToken token)
    {
        yield return new(DesktopVideoCodec.H264, DesktopVideoFlags.KeyFrame, 0, 0, 1280, 720, [1, 2, 3]);
        yield return new(DesktopVideoCodec.PcmStereo, DesktopVideoFlags.None, 1, 10_000, 2, 2, [0, 0, 0, 0]);
        yield return new(DesktopVideoCodec.H264, DesktopVideoFlags.None, 2, 20_000, 1280, 720, [1, 2, 3]);
        await Task.Delay(Timeout.InfiniteTimeSpan, token);
    }

    [Theory]
    [InlineData("allowed")]
    [InlineData("viewOnly")]
    [InlineData("revoked")]
    [InlineData("malformed")]
    [InlineData("unsupported")]
    [InlineData("unknown")]
    [InlineData("lock")]
    [InlineData("restart")]
    public async Task SystemActionsRequireCurrentDesktopPermissionAndFixedPayload(string scenario)
    {
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var identity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        string path = Path.Combine(Path.GetTempPath(), "HingeSystem-" + Guid.NewGuid().ToString("N") + ".json");
        string trustPath = path + ".trust";
        await File.WriteAllTextAsync(path, JsonSerializer.Serialize(new Dictionary<string,string> { ["phone"] = DesktopPeerIdentity.Fingerprint(identity.RawData) }));
        var trust = new TrustStore(trustPath);
        trust.AddOrUpdate(new TrustedDevice { DeviceId = "phone", Name = "Phone" });
        using var manager = new RemoteInputManager(new MockInputInjector(), trust, enabled: scenario != "viewOnly");
        var called = new TaskCompletionSource<DesktopSystemAction>(TaskCreationOptions.RunContinuationsAsynchronously);
        var error = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
        await using var server = new DesktopMediaServer(certificate, _ => true, (_, _) => Task.FromResult(false),
            (id, token) => new((Frames(() => {}, token), manager.BeginAuthenticatedControl(id))), path,
            scenario == "unsupported" ? null : action => called.TrySetResult(action));
        server.Error += (_, message) => error.TrySetResult(message);
        try
        {
            server.Start();
            using var socket = new TcpClient();
            await socket.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
            using var tls = await ConnectAsync(socket, identity, timeout.Token);
            await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Phone", mediaHeartbeat = true }, timeout.Token);
            using var ready = await ReadAsync(tls, timeout.Token);
            Assert.Equal(scenario != "viewOnly" && scenario != "unsupported", ready.RootElement.GetProperty("systemActions").GetBoolean());
            if (scenario == "revoked") await manager.SetEnabledAsync(false);
            var requested = scenario == "lock" ? DesktopSystemAction.Lock : scenario == "restart" ? DesktopSystemAction.Restart : DesktopSystemAction.Shutdown;
            await SendAsync(tls, new { action = "input", data = Convert.ToBase64String(new RemoteInputEvent {
                ActionType = RemoteActionType.DesktopSystemAction, ButtonOrKey = scenario == "unknown" ? (byte)255 : (byte)requested,
                DeltaX = scenario == "malformed" ? 1 : 0,
            }.Serialize()) }, timeout.Token);
            if (scenario is "allowed" or "lock" or "restart") Assert.Equal(requested, await called.Task.WaitAsync(timeout.Token));
            else
            {
                await error.Task.WaitAsync(timeout.Token);
                Assert.False(called.Task.IsCompleted);
            }
        }
        finally { File.Delete(path); File.Delete(trustPath); }
    }

    [Fact]
    public async Task HandshakeDisconnectReportsItsStageAndDoesNotBlockNextViewer()
    {
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var identity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        string path = Path.Combine(Path.GetTempPath(), "HingeHandshake-" + Guid.NewGuid().ToString("N") + ".json");
        await File.WriteAllTextAsync(path, JsonSerializer.Serialize(new Dictionary<string,string> { ["phone"] = DesktopPeerIdentity.Fingerprint(identity.RawData) }));
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
        var error = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        var idle = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        await using var server = new DesktopMediaServer(certificate, _ => true,
            (_, _) => Task.FromResult(false), (_, token) => new((Frames(() => {}, token), null)), path);
        server.Error += (_, message) => error.TrySetResult(message);
        server.StatusChanged += (_, _) => { if (error.Task.IsCompleted && server.ActiveDeviceId == null) idle.TrySetResult(true); };
        try
        {
            server.Start();
            using (var aborted = new TcpClient())
                await aborted.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
            Assert.StartsWith("TLS安全握手：", await error.Task.WaitAsync(timeout.Token));
            await idle.Task.WaitAsync(timeout.Token);
            using var socket = new TcpClient();
            await socket.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
            using var tls = await ConnectAsync(socket, identity, timeout.Token);
            await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Phone", mediaHeartbeat = true }, timeout.Token);
            using var ready = await ReadAsync(tls, timeout.Token);
            Assert.Equal("ready", ready.RootElement.GetProperty("state").GetString());
        }
        finally { File.Delete(path); }
    }

    [Fact]
    public async Task SlowViewerCannotBuildAnUnboundedVideoBacklog()
    {
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var identity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        string path = Path.Combine(Path.GetTempPath(), "HingeSlow-" + Guid.NewGuid().ToString("N") + ".json");
        await File.WriteAllTextAsync(path, JsonSerializer.Serialize(new Dictionary<string,string> { ["phone"] = DesktopPeerIdentity.Fingerprint(identity.RawData) }));
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var error = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        await using var server = new DesktopMediaServer(certificate, _ => true,
            (_, _) => Task.FromResult(false), (_, token) => new((LargeFrames(token), null)), path);
        server.Error += (_, message) => error.TrySetResult(message);
        try
        {
            server.Start(); using var socket = new TcpClient { ReceiveBufferSize = 1024 };
            await socket.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
            using var tls = await ConnectAsync(socket, identity, timeout.Token);
            await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Phone", mediaHeartbeat = true }, timeout.Token);
            using var ready = await ReadAsync(tls, timeout.Token);
            // Deliberately do not read pixels; the media write deadline must close this session.
            Assert.Contains("两秒", await error.Task.WaitAsync(timeout.Token));
        }
        finally { File.Delete(path); }
    }

    private static async IAsyncEnumerable<DesktopVideoPacket> LargeFrames([EnumeratorCancellation] CancellationToken cancellationToken)
    {
        byte[] data = new byte[DesktopVideoProtocol.MaxAccessUnitSize];
        while (!cancellationToken.IsCancellationRequested)
        {
            yield return new(DesktopVideoCodec.H264, DesktopVideoFlags.KeyFrame, 0, 0, 1280, 720, data);
            await Task.Yield();
        }
    }

    [Fact]
    public async Task StaticVideoGetsNegotiatedHeartbeatAndStopCancelsPendingSource()
    {
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var identity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        string path = Path.Combine(Path.GetTempPath(), "HingeIdle-" + Guid.NewGuid().ToString("N") + ".json");
        await File.WriteAllTextAsync(path, JsonSerializer.Serialize(new Dictionary<string,string> { ["phone"] = DesktopPeerIdentity.Fingerprint(identity.RawData) }));
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        await using var server = new DesktopMediaServer(certificate, _ => true,
            (_, _) => throw new InvalidOperationException("Persisted peer must not request confirmation"), (_, token) => new((Frames(() => {}, token), null)), path);
        try
        {
            server.Start(); using var socket = new TcpClient(); await socket.ConnectAsync(Socket.OSSupportsIPv6 ? "::1" : "127.0.0.1", server.Port, timeout.Token);
            using var tls = await ConnectAsync(socket, identity, timeout.Token);
            await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Phone", mediaHeartbeat = true }, timeout.Token);
            using var ready = await ReadAsync(tls, timeout.Token); Assert.True(ready.RootElement.GetProperty("mediaHeartbeat").GetBoolean());
            Assert.Equal(DesktopVideoFlags.KeyFrame, (await DesktopVideoProtocol.ReadAsync(tls, timeout.Token))!.Flags);
            var heartbeat = await DesktopVideoProtocol.ReadAsync(tls, timeout.Token);
            Assert.Equal(DesktopVideoFlags.Heartbeat, heartbeat!.Flags); Assert.Equal(1u, heartbeat.Sequence);
            await SendAsync(tls, new { action = "stop" }, timeout.Token);
            Assert.Equal(0, await tls.ReadAsync(new byte[1], timeout.Token));
        }
        finally { File.Delete(path); }
    }

    [Fact]
    public async Task LocalRefusalClosesBeforePhoneConfirmsWithoutStartingCapture()
    {
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var identity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        string path = Path.Combine(Path.GetTempPath(), "HingeRefused-" + Guid.NewGuid().ToString("N") + ".json");
        int captures = 0;
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        await using var server = new DesktopMediaServer(certificate, _ => true, (_, _) => Task.FromResult(false),
            (_, token) => new((Frames(() => Interlocked.Increment(ref captures), token), null)), path);
        server.Start();
        using var socket = new TcpClient(); await socket.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
        using var tls = await ConnectAsync(socket, identity, timeout.Token);
        await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Phone" }, timeout.Token);
        using var verify = await ReadAsync(tls, timeout.Token);
        Assert.Equal("verify", verify.RootElement.GetProperty("state").GetString());
        Assert.Equal(0, await tls.ReadAsync(new byte[1], timeout.Token));
        Assert.Equal(0, captures); Assert.False(File.Exists(path));
    }

    [Fact]
    public async Task MediaRequiresMutualConfirmationAndRejectsChangedClientIdentity()
    {
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var clientIdentity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        using var changedIdentity = CreateCertificate("changed", "1.3.6.1.5.5.7.3.2");
        string directory = Path.Combine(Path.GetTempPath(), "HingeDesktopTest-" + Guid.NewGuid().ToString("N"));
        string path = Path.Combine(directory, "pins.json");
        Directory.CreateDirectory(directory);
        string trustPath = Path.Combine(directory, "trust.json");
        var trust = new TrustStore(trustPath);
        trust.AddOrUpdate(new TrustedDevice { DeviceId = "phone", Name = "Test Phone" });
        var input = new MockInputInjector();
        using var manager = new RemoteInputManager(input, trust, enabled: true, encryptionRequired: true);
        int captures = 0, approvals = 0, prepared = 0;
        DesktopMonitor[] monitors = [new(0, @"\\.\DISPLAY1", 1280, 720, 0)];
        var approval = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(20));
        await using var server = new DesktopMediaServer(certificate, id => id == "phone",
            (_, _) => { Interlocked.Increment(ref approvals); return approval.Task; },
            (id, token) =>
            {
                Interlocked.Increment(ref prepared);
                var monitor = NativeDesktopVideoSource.ResolveMonitor(new DesktopVideoSettings(), monitors);
                return new((Frames(() => Interlocked.Increment(ref captures), token, monitor.Width), manager.BeginAuthenticatedControl(id)));
            }, path);
        server.Start();
        server.Error += (_, message) => Console.WriteLine("Desktop server: " + message);
        try
        {
            using (var socket = new TcpClient())
            {
                await socket.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
                using var tls = await ConnectAsync(socket, clientIdentity, timeout.Token);
                await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Test Phone" }, timeout.Token);
                using var verify = await ReadAsync(tls, timeout.Token);
                Assert.Equal("verify", verify.RootElement.GetProperty("state").GetString());
                Assert.Equal(DesktopPeerIdentity.VerificationCode(certificate.RawData, clientIdentity.RawData),
                    verify.RootElement.GetProperty("code").GetString());
                Assert.Equal(0, prepared);
                Assert.Equal(0, captures);
                Assert.False(File.Exists(path));
                approval.SetResult(true);
                await SendAsync(tls, new { action = "confirm" }, timeout.Token);
                using var ready = await ReadAsync(tls, timeout.Token);
                Assert.Equal("ready", ready.RootElement.GetProperty("state").GetString());
                Assert.True(ready.RootElement.GetProperty("canControl").GetBoolean());
                Assert.True(ready.RootElement.GetProperty("relativeMouse").GetBoolean());
                await SendAsync(tls, new { action = "input", data = Convert.ToBase64String(new RemoteInputEvent
                    { ActionType = RemoteActionType.MouseMove, DeltaX = 17, DeltaY = -9 }.Serialize()) }, timeout.Token);
                while (input.LastMoveX != 17) await Task.Delay(10, timeout.Token);
                Assert.Equal(-9, input.LastMoveY);
                var frame = await DesktopVideoProtocol.ReadAsync(tls, timeout.Token);
                Assert.Equal(new byte[] { 0, 0, 0, 1, 0x65 }, frame!.Data);
                Assert.True(File.Exists(path));
                await SendAsync(tls, new { action = "stop" }, timeout.Token);
                Assert.Equal(0, await tls.ReadAsync(new byte[1], timeout.Token));
            }
            Assert.Equal(1, approvals);
            Assert.Equal(1, captures);
            monitors = [new(0, @"\\.\DISPLAY21", 1920, 1080, 0)];
            using (var socket = new TcpClient())
            {
                await socket.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
                using var tls = await ConnectAsync(socket, clientIdentity, timeout.Token);
                await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Same Phone" }, timeout.Token);
                using var ready = await ReadAsync(tls, timeout.Token);
                Assert.Equal("ready", ready.RootElement.GetProperty("state").GetString());
                Assert.Equal(1920, (await DesktopVideoProtocol.ReadAsync(tls, timeout.Token))!.Width);
                await SendAsync(tls, new { action = "stop" }, timeout.Token);
                Assert.Equal(0, await tls.ReadAsync(new byte[1], timeout.Token));
            }
            Assert.Equal(1, approvals);
            Assert.Equal(2, captures);
            using (var socket = new TcpClient())
            {
                await socket.ConnectAsync("127.0.0.1", server.Port, timeout.Token);
                using var tls = await ConnectAsync(socket, changedIdentity, timeout.Token);
                await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Changed Phone" }, timeout.Token);
                Assert.Equal(0, await tls.ReadAsync(new byte[1], timeout.Token));
            }
            Assert.Equal(1, approvals);
            Assert.Equal(2, captures);
            Assert.Equal(2, prepared);
        }
        finally
        {
            if (File.Exists(path)) File.Delete(path);
            if (File.Exists(trustPath)) File.Delete(trustPath);
            if (Directory.Exists(directory)) Directory.Delete(directory);
        }
    }

    private static async IAsyncEnumerable<DesktopVideoPacket> Frames(Action started,
        [EnumeratorCancellation] CancellationToken cancellationToken, int width = 1280)
    {
        started();
        yield return new(DesktopVideoCodec.H264, DesktopVideoFlags.KeyFrame, 0, 0, width, 720, [0, 0, 0, 1, 0x65]);
        await Task.Delay(Timeout.Infinite, cancellationToken);
    }

    private static X509Certificate2 CreateCertificate(string name, string eku)
    {
        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var request = new CertificateRequest("CN=" + name, key, HashAlgorithmName.SHA256);
        request.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        request.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(new OidCollection { new Oid(eku) }, false));
        using var created = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddMinutes(-1), DateTimeOffset.UtcNow.AddHours(1));
        return new X509Certificate2(created.Export(X509ContentType.Pfx), (string?)null, X509KeyStorageFlags.UserKeySet);
    }

    private static Task<SslStream> ConnectAsync(TcpClient socket, X509Certificate2 identity, CancellationToken token) =>
        ConnectAsync(socket.GetStream(), identity, token);

    private static async Task<SslStream> ConnectAsync(Stream transport, X509Certificate2 identity, CancellationToken token)
    {
        var tls = new SslStream(transport, false, (_, _, _, _) => true);
        try
        {
            await tls.AuthenticateAsClientAsync(new SslClientAuthenticationOptions
            {
                TargetHost = "Hinge Desktop",
                ClientCertificates = new X509CertificateCollection { identity },
                LocalCertificateSelectionCallback = (_, _, _, _, _) => identity,
                CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
            }, token);
            return tls;
        }
        catch { tls.Dispose(); throw; }
    }

    private static async Task SendAsync(Stream stream, object value, CancellationToken token)
    {
        byte[] payload = JsonSerializer.SerializeToUtf8Bytes(value), header = new byte[4];
        BinaryPrimitives.WriteInt32BigEndian(header, payload.Length);
        await stream.WriteAsync(header, token); await stream.WriteAsync(payload, token);
    }
    private static async Task<JsonDocument> ReadAsync(Stream stream, CancellationToken token)
    {
        byte[] header = new byte[4]; await stream.ReadExactlyAsync(header, token);
        int length = BinaryPrimitives.ReadInt32BigEndian(header); Assert.InRange(length, 2, 8192);
        byte[] data = new byte[length]; await stream.ReadExactlyAsync(data, token); return JsonDocument.Parse(data);
    }
}
