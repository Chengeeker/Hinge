using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Hinge.Core;

namespace Hinge.Tests;

public partial class DesktopMediaServerTests
{
    // A real loopback WebSocket pair without a network dependency or a Cloudflare account.
    private static async Task<(WebSocket Host, WebSocket Phone)> SocketPairAsync(CancellationToken token)
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var host = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
        await host.ConnectAsync(listener.LocalEndpoint, token);
        var phone = await listener.AcceptSocketAsync(token);
        phone.NoDelay = true;
        return (WebSocket.CreateFromStream(new NetworkStream(host, true), false, null, Timeout.InfiniteTimeSpan),
            WebSocket.CreateFromStream(new NetworkStream(phone, true), true, null, Timeout.InfiniteTimeSpan));
    }

    private static ValueTask WriteTextAsync(WebSocket ws, string value, CancellationToken token) =>
        ws.SendAsync(Encoding.ASCII.GetBytes(value).AsMemory(), WebSocketMessageType.Text, true, token);

    private static DesktopRelayConfig TestRelay() =>
        new("hinge-desktop-0123456789abcdef.example.workers.dev", new string('1', 64), new string('2', 64));

    [Fact]
    public async Task DesktopRelayOnlyProvisionsRequestedLanPhonesAndNeverSendsHostKey()
    {
        var config = TestRelay();
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        await using var server = new DesktopMediaServer(certificate, _ => true, (_, _) => Task.FromResult(false),
            (_, _, _) => throw new InvalidOperationException(), Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")),
            relay: config, isTrustedRelayPeer: id => id == "phone");
        Assert.Null(server.RelayReply("phone", false, false, false));
        Assert.Null(server.RelayReply("removed", false, false, true));
        Assert.Null(server.RelayReply("phone", true, false, true));
        Assert.Equal(true, server.RelayReply("phone", true, true, true));
        string json = JsonSerializer.Serialize(server.RelayReply("phone", false, false, true));
        Assert.Equal(JsonSerializer.Serialize(new { host = config.Host, key = config.PhoneKey }), json);
        Assert.DoesNotContain(config.HostKey, json);
    }

    [Fact]
    public async Task DesktopRelayCarriesPinnedTlsWithoutOpeningTheManualTunnel()
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(15));
        var token = timeout.Token;
        using var certificate = CreateCertificate("server", "1.3.6.1.5.5.7.3.1");
        using var identity = CreateCertificate("client", "1.3.6.1.5.5.7.3.2");
        string path = Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N") + ".json");
        await File.WriteAllTextAsync(path, JsonSerializer.Serialize(new Dictionary<string, string>
            { ["phone"] = DesktopPeerIdentity.Fingerprint(identity.RawData) }), token);
        int captures = 0;
        try
        {
            await using var server = new DesktopMediaServer(certificate, _ => false,
                (_, _) => throw new InvalidOperationException("No pairing over relay"),
                (_, request, ct) => ValueTask.FromResult(new DesktopStreamViewer(
                    Frames(() => Interlocked.Increment(ref captures), ct), null,
                    new DesktopVideoSettings().ForProfile(request.Profile))),
                path, relay: TestRelay(), isTrustedRelayPeer: id => id == "phone");
            var pair = await SocketPairAsync(token);
            using var host = pair.Host;
            using var phone = pair.Phone;
            using var transport = new DesktopRelayStream(host);
            await WriteTextAsync(phone, "ready", token);
            await transport.WaitForPhoneAsync(token);
            var session = server.ServeRelayAsync(transport);
            using var tls = await ConnectAsync(new DesktopRelayStream(phone), identity, token);
            await SendAsync(tls, new { version = 1, deviceId = "phone", name = "Phone", tunnel = true,
                desktopRelay = true, mediaHeartbeat = true, wakeOnLan = true, profile = "dataSaver" }, token);
            using var ready = await ReadAsync(tls, token);
            Assert.True(ready.RootElement.GetProperty("desktopRelay").GetBoolean());
            Assert.True(ready.RootElement.GetProperty("tunnel").GetBoolean());
            Assert.Equal(JsonValueKind.Null, ready.RootElement.GetProperty("wakeOnLan").ValueKind);
            Assert.Equal("dataSaver", ready.RootElement.GetProperty("profile").GetString());
            Assert.True((await DesktopVideoProtocol.ReadAsync(tls, token))!.IsVideoFrame);
            Assert.False(server.TunnelListening);
            Assert.False(server.ActiveTunnel);
            Assert.Equal(1, captures);
            await SendAsync(tls, new { action = "stop" }, token);
            await session.WaitAsync(token);
            Assert.Null(server.ActiveDeviceId);
        }
        finally { File.Delete(path); }
    }

    [Fact]
    public async Task DesktopRelaySplitsMessagesAndWaitsForPhoneConsumption()
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var token = timeout.Token;
        var pair = await SocketPairAsync(token);
        using var host = pair.Host;
        using var phone = pair.Phone;
        using var stream = new DesktopRelayStream(host);
        var buffer = new byte[DesktopRelayStream.MaxMessageSize];
        Task fill = stream.WriteAsync(new byte[DesktopRelayStream.WindowSize].AsMemory(), token).AsTask();
        int total = 0;
        while (total < DesktopRelayStream.WindowSize)
        {
            var part = await phone.ReceiveAsync(buffer.AsMemory(), token);
            Assert.Equal(WebSocketMessageType.Binary, part.MessageType);
            total += part.Count;
            if (part.EndOfMessage) Assert.Equal(0, total % DesktopRelayStream.MaxMessageSize);
        }
        await fill;
        Task blocked = stream.WriteAsync(new byte[] { 4 }.AsMemory(), token).AsTask();
        Assert.False(blocked.IsCompleted);
        await WriteTextAsync(phone, "ack:131072", token);
        await phone.SendAsync(new byte[] { 1, 2 }.AsMemory(), WebSocketMessageType.Binary, false, token);
        await phone.SendAsync(new byte[] { 3 }.AsMemory(), WebSocketMessageType.Binary, true, token);
        await stream.ReadExactlyAsync(buffer.AsMemory(0, 3), token);
        Assert.Equal(new byte[] { 1, 2, 3 }, buffer[..3]);
        await blocked;
        Assert.Equal(1, (await phone.ReceiveAsync(buffer.AsMemory(), token)).Count);
        Assert.Equal(4, buffer[0]);
    }

    [Theory]
    [InlineData("ready")]
    [InlineData("ack:0")]
    [InlineData("ack:131072")]
    [InlineData("ack:-131072")]
    [InlineData("ack:131072junk")]
    public async Task DesktopRelayRejectsUnexpectedTextAndUnsentAcknowledgements(string message)
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var pair = await SocketPairAsync(timeout.Token);
        using var host = pair.Host;
        using var phone = pair.Phone;
        using var stream = new DesktopRelayStream(host);
        await WriteTextAsync(phone, message, timeout.Token);
        await Assert.ThrowsAsync<InvalidDataException>(() => stream.ReadAsync(new byte[8].AsMemory(), timeout.Token).AsTask());
    }
}
