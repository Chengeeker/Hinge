using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Hinge.Core;

public static class CloudRelayPresenceCrypto
{
    private const string Prefix = "v1.";
    private const int NonceSize = 12;
    private const int TagSize = 16;

    public static byte[] DerivePresenceKey(string relayEncryptionKey)
    {
        byte[] master = CloudRelayCrypto.DecodeKey(relayEncryptionKey);
        return HMACSHA256.HashData(master, "Hinge-Relay-Presence-v1"u8);
    }

    public static string Seal(string relayEncryptionKey, string senderRelayDeviceId, string kind, string plaintextJson)
    {
        byte[] key = DerivePresenceKey(relayEncryptionKey);
        try
        {
            byte[] nonce = RandomNumberGenerator.GetBytes(NonceSize);
            byte[] plain = Encoding.UTF8.GetBytes(plaintextJson);
            byte[] ciphertext = new byte[plain.Length];
            byte[] tag = new byte[TagSize];
            byte[] aad = BuildAad(senderRelayDeviceId, kind);
            using var aes = new AesGcm(key, TagSize);
            aes.Encrypt(nonce, plain, ciphertext, tag, aad);
            byte[] combined = new byte[NonceSize + ciphertext.Length + TagSize];
            Buffer.BlockCopy(nonce, 0, combined, 0, NonceSize);
            Buffer.BlockCopy(ciphertext, 0, combined, NonceSize, ciphertext.Length);
            Buffer.BlockCopy(tag, 0, combined, NonceSize + ciphertext.Length, TagSize);
            return Prefix + CloudRelayCrypto.ToBase64Url(combined);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(key);
        }
    }

    public static string? TryOpen(string relayEncryptionKey, string senderRelayDeviceId, string kind, string envelope)
    {
        if (string.IsNullOrEmpty(envelope) || !envelope.StartsWith(Prefix, StringComparison.Ordinal)) return null;
        byte[] key = DerivePresenceKey(relayEncryptionKey);
        try
        {
            byte[] combined = CloudRelayCrypto.FromBase64Url(envelope[Prefix.Length..]);
            if (combined.Length < NonceSize + TagSize) return null;
            var nonce = combined.AsSpan(0, NonceSize);
            int ctLen = combined.Length - NonceSize - TagSize;
            var ciphertext = combined.AsSpan(NonceSize, ctLen);
            var tag = combined.AsSpan(NonceSize + ctLen, TagSize);
            byte[] plain = new byte[ctLen];
            byte[] aad = BuildAad(senderRelayDeviceId, kind);
            using var aes = new AesGcm(key, TagSize);
            aes.Decrypt(nonce, ciphertext, tag, plain, aad);
            return Encoding.UTF8.GetString(plain);
        }
        catch
        {
            return null;
        }
        finally
        {
            CryptographicOperations.ZeroMemory(key);
        }
    }

    private static byte[] BuildAad(string senderRelayDeviceId, string kind) =>
        Encoding.UTF8.GetBytes($"Hinge-Relay-Presence-v1|{senderRelayDeviceId}|{kind}");
}

public sealed record RelayPeerPresence(
    string RelayDeviceId,
    bool Online,
    long? LastSeenMs,
    string? DecryptedPayloadJson);

public sealed record RelayIncomingSignal(
    string FromRelayDeviceId,
    string SignalId,
    string DecryptedPayloadJson);

/// <summary>
/// Maintains an outbound WebSocket to Hinge Relay 3.0 `/v1/presence` for real-time
/// E2EE device reachability and lightweight signaling (e.g. instant inbox_hint wakeups).
/// </summary>
public sealed class CloudRelayPresenceClient : IDisposable
{
    private readonly CloudRelaySettings _settings;
    private readonly string _localRelayDeviceId;
    private readonly Func<string> _presenceJsonFactory;
    private readonly CancellationTokenSource _stop = new();
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private ClientWebSocket? _socket;
    private IReadOnlyList<string> _subscribedPeers = [];
    private long _seq = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    private Task? _loop;
    private bool _disposed;

    public bool IsConnected { get; private set; }
    public event Action<bool>? ConnectionChanged;
    public event Action<RelayPeerPresence>? PeerUpdated;
    public event Action<RelayIncomingSignal>? SignalReceived;

    public CloudRelayPresenceClient(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        Func<string> presenceJsonFactory)
    {
        _settings = settings;
        _localRelayDeviceId = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        _presenceJsonFactory = presenceJsonFactory;
    }

    public void Start(IReadOnlyList<string> peerRelayDeviceIds)
    {
        _subscribedPeers = peerRelayDeviceIds.Distinct(StringComparer.Ordinal).Take(32).ToArray();
        _loop ??= Task.Run(() => RunLoopAsync(_stop.Token));
    }

    public Task UpdateSubscriptionsAsync(IReadOnlyList<string> peerRelayDeviceIds)
    {
        _subscribedPeers = peerRelayDeviceIds.Distinct(StringComparer.Ordinal).Take(32).ToArray();
        if (!IsConnected) return Task.CompletedTask;
        return SendJsonAsync(new { type = "subscribe", peers = _subscribedPeers }, _stop.Token);
    }

    public Task PublishPresenceAsync()
    {
        if (!IsConnected) return Task.CompletedTask;
        long seq = Interlocked.Increment(ref _seq);
        string sealedPayload = CloudRelayPresenceCrypto.Seal(
            _settings.RelayEncryptionKey, _localRelayDeviceId, "presence", _presenceJsonFactory());
        return SendJsonAsync(new { type = "presence", seq, payload = sealedPayload }, _stop.Token);
    }

    public Task SendSignalAsync(string targetRelayDeviceId, string signalPayloadJson)
    {
        if (!IsConnected) return Task.CompletedTask;
        string signalId = Guid.NewGuid().ToString("N")[..16];
        string sealedPayload = CloudRelayPresenceCrypto.Seal(
            _settings.RelayEncryptionKey, _localRelayDeviceId, "signal", signalPayloadJson);
        return SendJsonAsync(new { type = "signal", to = targetRelayDeviceId, signalId, payload = sealedPayload }, _stop.Token);
    }

    private Uri BuildWebSocketUri()
    {
        var baseUri = new Uri(_settings.Endpoint.TrimEnd('/'));
        var builder = new UriBuilder(baseUri)
        {
            Scheme = baseUri.Scheme.Equals("https", StringComparison.OrdinalIgnoreCase) ? "wss" : "ws",
            Path = baseUri.AbsolutePath.TrimEnd('/') + "/v1/presence",
            Query = string.Empty,
        };
        return builder.Uri;
    }

    private async Task RunLoopAsync(CancellationToken token)
    {
        int delaySeconds = 2;
        using var http = new HttpMessageInvoker(new SocketsHttpHandler { AllowAutoRedirect = false, UseCookies = false });
        while (!token.IsCancellationRequested)
        {
            using var ws = new ClientWebSocket();
            ws.Options.SetRequestHeader("Authorization", "Bearer " + _settings.DeviceToken);
            ws.Options.SetRequestHeader("X-Hinge-Relay-Device", _localRelayDeviceId);
            ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(25);
            try
            {
                using (var connectCts = CancellationTokenSource.CreateLinkedTokenSource(token))
                {
                    connectCts.CancelAfter(TimeSpan.FromSeconds(15));
                    await ws.ConnectAsync(BuildWebSocketUri(), http, connectCts.Token).ConfigureAwait(false);
                }
                _socket = ws;
                delaySeconds = 2;
                SetConnected(true);
                await SendJsonAsync(new { type = "subscribe", peers = _subscribedPeers }, token).ConfigureAwait(false);
                await PublishPresenceAsync().ConfigureAwait(false);

                using var pingCts = CancellationTokenSource.CreateLinkedTokenSource(token);
                var pingTask = RunPingLoopAsync(ws, pingCts.Token);
                try
                {
                    await ReceiveLoopAsync(ws, token).ConfigureAwait(false);
                }
                finally
                {
                    pingCts.Cancel();
                    try { await pingTask.ConfigureAwait(false); } catch { }
                }
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested)
            {
                break;
            }
            catch
            {
                // Transient drop; retry with bounded backoff.
            }
            finally
            {
                _socket = null;
                SetConnected(false);
            }
            try { await Task.Delay(TimeSpan.FromSeconds(delaySeconds), token).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }
            delaySeconds = Math.Min(60, delaySeconds * 2);
        }
    }

    private async Task RunPingLoopAsync(ClientWebSocket ws, CancellationToken token)
    {
        byte[] ping = "ping"u8.ToArray();
        while (!token.IsCancellationRequested && ws.State == WebSocketState.Open)
        {
            await Task.Delay(TimeSpan.FromSeconds(30), token).ConfigureAwait(false);
            await SendRawAsync(ws, ping, token).ConfigureAwait(false);
        }
    }

    private async Task ReceiveLoopAsync(ClientWebSocket ws, CancellationToken token)
    {
        var buffer = new byte[16 * 1024];
        using var ms = new MemoryStream();
        while (!token.IsCancellationRequested && ws.State == WebSocketState.Open)
        {
            ms.SetLength(0);
            WebSocketReceiveResult result;
            do
            {
                result = await ws.ReceiveAsync(buffer, token).ConfigureAwait(false);
                if (result.MessageType == WebSocketMessageType.Close) return;
                if (ms.Length + result.Count > 128 * 1024) return;
                ms.Write(buffer, 0, result.Count);
            } while (!result.EndOfMessage);

            if (result.MessageType != WebSocketMessageType.Text || ms.Length == 0) continue;
            var text = Encoding.UTF8.GetString(ms.GetBuffer(), 0, (int)ms.Length);
            if (text == "pong") continue;
            HandleFrame(text);
        }
    }

    private void HandleFrame(string text)
    {
        try
        {
            using var doc = JsonDocument.Parse(text);
            var root = doc.RootElement;
            if (!root.TryGetProperty("type", out var typeProp)) return;
            switch (typeProp.GetString())
            {
                case "snapshot":
                    if (root.TryGetProperty("peers", out var peers) && peers.ValueKind == JsonValueKind.Object)
                    {
                        foreach (var prop in peers.EnumerateObject())
                        {
                            EmitPeerUpdate(prop.Name, prop.Value);
                        }
                    }
                    break;
                case "peer_update":
                    if (root.TryGetProperty("relayDeviceId", out var idProp) && idProp.GetString() is { } id)
                        EmitPeerUpdate(id, root);
                    break;
                case "signal":
                    if (root.TryGetProperty("from", out var fromProp) && fromProp.GetString() is { } from &&
                        root.TryGetProperty("signalId", out var sigProp) && sigProp.GetString() is { } sigId &&
                        root.TryGetProperty("payload", out var payloadProp) && payloadProp.GetString() is { } sealedPayload)
                    {
                        var decrypted = CloudRelayPresenceCrypto.TryOpen(
                            _settings.RelayEncryptionKey, from, "signal", sealedPayload);
                        if (decrypted != null) SignalReceived?.Invoke(new RelayIncomingSignal(from, sigId, decrypted));
                    }
                    break;
            }
        }
        catch
        {
            // Ignore malformed push frames safely.
        }
    }

    private void EmitPeerUpdate(string peerRelayDeviceId, JsonElement element)
    {
        bool online = element.TryGetProperty("online", out var on) && on.ValueKind == JsonValueKind.True;
        long? lastSeen = element.TryGetProperty("lastSeen", out var ls) && ls.TryGetInt64(out var lsv) ? lsv : null;
        string? decrypted = null;
        if (element.TryGetProperty("payload", out var payload) && payload.ValueKind == JsonValueKind.String &&
            payload.GetString() is { } envStr)
        {
            decrypted = CloudRelayPresenceCrypto.TryOpen(_settings.RelayEncryptionKey, peerRelayDeviceId, "presence", envStr);
        }
        PeerUpdated?.Invoke(new RelayPeerPresence(peerRelayDeviceId, online, lastSeen, decrypted));
    }

    private Task SendJsonAsync(object payload, CancellationToken token)
    {
        var ws = _socket;
        if (ws == null || ws.State != WebSocketState.Open) return Task.CompletedTask;
        return SendRawAsync(ws, JsonSerializer.SerializeToUtf8Bytes(payload), token);
    }

    private async Task SendRawAsync(ClientWebSocket ws, ReadOnlyMemory<byte> bytes, CancellationToken token)
    {
        await _sendLock.WaitAsync(token).ConfigureAwait(false);
        try
        {
            if (ws.State == WebSocketState.Open)
                await ws.SendAsync(bytes, WebSocketMessageType.Text, true, token).ConfigureAwait(false);
        }
        catch
        {
            // Receive loop will handle disconnect and reconnect.
        }
        finally
        {
            _sendLock.Release();
        }
    }

    private void SetConnected(bool value)
    {
        if (IsConnected == value) return;
        IsConnected = value;
        ConnectionChanged?.Invoke(value);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _stop.Cancel();
        try { _socket?.Abort(); } catch { }
        _stop.Dispose();
        _sendLock.Dispose();
    }
}
