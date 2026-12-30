using System.Buffers;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace Hinge.Core;

public enum SessionState
{
    Disconnected,
    Connecting,
    Authenticating,
    Connected,
    Suspended,
    Reconnecting
}

public sealed record SessionPeerInfo(
    string DeviceId,
    string Name,
    string Platform,
    string Manufacturer = "",
    string Model = "",
    IReadOnlyList<string>? Capabilities = null,
    bool PairingRequired = false,
    int MaxPayloadSize = ProtocolFrame.LegacyMaxPayloadSize,
    bool ManualConnect = false);

public class SessionMessageEventArgs : EventArgs
{
    public ProtocolFrame Frame { get; }
    public SessionConnection Connection { get; }

    public SessionMessageEventArgs(ProtocolFrame frame, SessionConnection connection)
    {
        Frame = frame;
        Connection = connection;
    }
}

public class SessionConnection : IDisposable
{
    // Keep enough in-flight data for the 4 MiB bulk frames on a Wi-Fi link.
    // The OS may clamp or round this value; socket tuning remains best effort.
    private const int BulkSocketBufferSize = 4 * 1024 * 1024;
    private static readonly TimeSpan DefaultHeartbeatInterval = TimeSpan.FromSeconds(5);
    private static readonly TimeSpan AndroidHeartbeatInterval = TimeSpan.FromSeconds(20);
    private const int MaxMissedHeartbeats = 6;
    private const int AndroidSuspendedAfterMissedHeartbeats = 3;
    private readonly TcpClient _client;
    private readonly NetworkStream _stream;
    private readonly DeviceIdentity _localIdentity;
    private readonly string _localPairingCode;
    private readonly string _remotePairingCode;
    private const string PairingConfirmation = "pairing-confirm-v1";
    // The local code protects the listener. A background dial is never equivalent
    // to choosing a specific device locally. Require a verified target for it.
    private readonly bool _requireLocalCode;
    private readonly bool _manualConnect;
    private readonly string? _expectedDeviceId;
    private readonly string _localPairingChallenge = PairingManager.CreateChallenge();
    private readonly CancellationTokenSource _cts = new();
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private int _missedHeartbeats;
    private int _disposed;
    private bool _started;
    private bool _peerPairingRequired;
    private bool _peerPairingVerified;
    private bool _pairingProofSent;
    private bool _requiresConfirmation;
    private bool _targetConfirmed;
    private bool _peerIdentifiedRaised;
    private string _peerPairingChallenge = string.Empty;

    public Guid SessionId { get; } = Guid.NewGuid();
    internal long CreatedAtTicks { get; } = Stopwatch.GetTimestamp();
    public SessionState State { get; private set; } = SessionState.Connecting;
    public bool IsSessionReady => State is SessionState.Connected or SessionState.Suspended;
    public bool IsOutbound { get; }
    public SessionPeerInfo? PeerInfo { get; private set; }
    public SessionPeerInfo? EstablishedPeer { get; private set; }
    public string? RemoteDeviceId => PeerInfo?.DeviceId;
    public IPAddress? RemoteAddress => (_client.Client.RemoteEndPoint as IPEndPoint)?.Address;
    public bool PeerRequiresPairing => _peerPairingRequired;
    public bool IsPairingAuthenticated => _peerPairingVerified &&
        (!_peerPairingRequired || (_pairingProofSent && (!_requiresConfirmation || _targetConfirmed)));
    public bool TargetPairingConfirmed => _targetConfirmed;
    public string? PairingError { get; private set; }
    internal CancellationToken DisconnectedToken => _cts.Token;
    internal string? IntendedPeerId => RemoteDeviceId ?? _expectedDeviceId;
    internal Func<SessionPeerInfo, bool, bool>? AdmitPeer { private get; set; }
    internal Func<ProtocolFrame, Task>? IncomingFrameHandler { get; set; }

    public event EventHandler<ProtocolFrame>? FrameReceived;
    public event EventHandler<SessionState>? StateChanged;
    public event EventHandler? Resumed;
    public event EventHandler<SessionPeerInfo>? PeerIdentified;

    public SessionConnection(
        TcpClient client,
        DeviceIdentity localIdentity,
        bool isOutbound = false,
        string? localPairingCode = null,
        string? remotePairingCode = null,
        bool manualConnect = false,
        string? expectedDeviceId = null,
        bool reverseReply = false)
    {
        _client = client;
        _localIdentity = localIdentity;
        IsOutbound = isOutbound;
        _manualConnect = isOutbound && manualConnect;
        _expectedDeviceId = expectedDeviceId;
        _localPairingCode = PairingManager.NormalizePairingCode(localPairingCode);
        _remotePairingCode = PairingManager.NormalizePairingCode(remotePairingCode);
        _requireLocalCode = _localPairingCode.Length > 0 && !(isOutbound && !reverseReply &&
            !string.IsNullOrWhiteSpace(expectedDeviceId) && (manualConnect || _remotePairingCode.Length > 0));
        try
        {
            _client.NoDelay = true;
            _client.SendBufferSize = BulkSocketBufferSize;
            _client.ReceiveBufferSize = BulkSocketBufferSize;
            _client.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
        }
        catch
        {
            // Socket tuning is best effort; the session can still operate.
        }
        _stream = client.GetStream();
    }

    // Start only after SessionManager has attached all lifecycle and identity
    // handlers. Starting the read loop in the constructor allowed a fast peer
    // to send SessionInit before PeerIdentified was subscribed, leaving a
    // healthy socket with a UI that still believed it was waiting for a device.
    public void Start()
    {
        if (_started || Volatile.Read(ref _disposed) != 0) return;
        _started = true;
        _ = CompleteBackgroundSendAsync(SendSessionIdentityAsync(MessageType.SessionInit));
        _ = Task.Run(() => ReadLoopAsync(_cts.Token));
        _ = Task.Run(() => HeartbeatLoopAsync(_cts.Token));
        _ = AuthenticationTimeoutAsync(_cts.Token);
    }

    public Task SendFrameAsync(MessageType type, byte[] payload, CancellationToken cancellationToken = default) =>
        WriteFrameAsync(type, payload, cancellationToken);

    // A successful write is not proof of recovery. Only the read loop can
    // resume the session. The hint contains neither a transfer nor a path.
    public Task<bool> TrySendSessionWakeAsync(string deviceId, CancellationToken cancellationToken) =>
        WriteFrameAsync(MessageType.SessionWake, Array.Empty<byte>(), cancellationToken, deviceId);

    private bool CanWakeAndroid(string? target) =>
        !string.IsNullOrWhiteSpace(target) && State == SessionState.Suspended &&
        IsPairingAuthenticated && EstablishedPeer is { } peer &&
        string.Equals(peer.Platform, "android", StringComparison.OrdinalIgnoreCase) &&
        peer.DeviceId == target && RemoteDeviceId == target;

    private async Task<bool> WriteFrameAsync(MessageType type, byte[] payload,
        CancellationToken cancellationToken, string? wakeTarget = null)
    {
        if (type == MessageType.SessionWake && !CanWakeAndroid(wakeTarget)) return false;
        ObjectDisposedException.ThrowIf(Volatile.Read(ref _disposed) != 0, this);

        var outgoingType = type;
        var outgoingPayload = payload;
        if (PeerInfo?.Capabilities?.Contains(ProtocolCompression.Capability) == true &&
            ProtocolCompression.TryCompress(type, payload, out var compressedPayload))
        {
            outgoingType = MessageType.CompressedControl;
            outgoingPayload = compressedPayload;
        }

        var frame = new ProtocolFrame
        {
            Version = 1,
            Type = outgoingType,
            SessionId = SessionId,
            Payload = outgoingPayload
        };
        byte[] data = frame.Serialize();

        if (!cancellationToken.CanBeCanceled) cancellationToken = _cts.Token;
        if (type == MessageType.SessionWake)
        {
            // Never queue a wake behind an active transfer.
            if (!await _sendLock.WaitAsync(0, cancellationToken).ConfigureAwait(false)) return false;
        }
        else await _sendLock.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            if (type == MessageType.SessionWake && !CanWakeAndroid(wakeTarget)) return false;
            await _stream.WriteAsync(data, cancellationToken).ConfigureAwait(false);
            // NetworkStream writes are not buffered like a file stream. A
            // flush after every 2 MiB FILE_CHUNK only adds an await without
            // improving delivery; retain the flush for small control frames.
            if (type != MessageType.FileChunk)
            {
                await _stream.FlushAsync(cancellationToken).ConfigureAwait(false);
            }
            return true;
        }
        catch
        {
            // A canceled or failed TCP write may have delivered part of the frame.
            Dispose();
            throw;
        }
        finally
        {
            _sendLock.Release();
        }
    }

    /// <summary>
    /// Sends a FILE_CHUNK without first creating a separate chunk payload.
    /// The complete frame is rented from the shared array pool and returned
    /// only after NetworkStream.WriteAsync has finished using it.
    /// </summary>
    public async Task SendFileChunkAsync(
        Guid transferId,
        uint chunkIndex,
        long offset,
        ReadOnlyMemory<byte> data,
        CancellationToken cancellationToken = default,
        Action<long, long, long>? timingCallback = null,
        Action? writeProgress = null)
    {
        ObjectDisposedException.ThrowIf(Volatile.Read(ref _disposed) != 0, this);

        long frameStart = timingCallback == null ? 0 : Stopwatch.GetTimestamp();
        int payloadLength = checked(ProtocolFrame.FileChunkMetadataSize + data.Length);
        int frameLength = checked(ProtocolFrame.HeaderSize + payloadLength);
        byte[] frame = ArrayPool<byte>.Shared.Rent(frameLength);
        try
        {
            ProtocolFrame.WriteFileChunkFrame(
                frame,
                SessionId,
                transferId,
                chunkIndex,
                offset,
                data);

            long lockStart = timingCallback == null ? 0 : Stopwatch.GetTimestamp();
            await _sendLock.WaitAsync(cancellationToken).ConfigureAwait(false);
            try
            {
                long writeStart = timingCallback == null ? 0 : Stopwatch.GetTimestamp();
                // A slow link can keep moving bytes even when a full 32 MiB frame takes much longer.
                int writeSize = writeProgress == null ? frameLength : 1024 * 1024;
                for (int written = 0; written < frameLength; written += writeSize)
                {
                    int count = Math.Min(writeSize, frameLength - written);
                    await _stream.WriteAsync(frame.AsMemory(written, count), cancellationToken).ConfigureAwait(false);
                    writeProgress?.Invoke();
                }
                timingCallback?.Invoke(lockStart - frameStart, writeStart - lockStart,
                    Stopwatch.GetTimestamp() - writeStart);
            }
            catch
            {
                Dispose();
                throw;
            }
            finally
            {
                _sendLock.Release();
            }
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(frame);
        }
    }

    public Task SendJsonAsync<T>(MessageType type, T obj, CancellationToken cancellationToken = default)
    {
        byte[] bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(obj));
        return SendFrameAsync(type, bytes, cancellationToken);
    }

    private Task SendSessionIdentityAsync(MessageType type, string proof = "", bool? accepted = null) => SendJsonAsync(type, new
    {
        deviceId = _localIdentity.DeviceId,
        name = _localIdentity.Name,
        manufacturer = string.Empty,
        model = string.Empty,
        platform = "windows",
        capabilities = new[]
        {
            ProtocolCompression.Capability,
            ProtocolCompression.StreamingFileHashCapability, "file-save-result-v1", PairingConfirmation
        },
        maxPayloadSize = ProtocolFrame.MaxPayloadSize,
        manualConnect = _manualConnect,
        targetDeviceId = _expectedDeviceId,
        pairingEnabled = _localPairingCode.Length > 0,
        pairingRequired = _requireLocalCode,
        pairingChallenge = _localPairingChallenge,
        pairingProof = proof,
        pairingAccepted = accepted
    });

    private async Task SendSessionAckAsync(bool? accepted = null)
    {
        // A protected listener only replies to the caller's challenge after
        // verifying its proof. Legacy peers still exchange their normal ACK.
        string proof = accepted == true
            ? PairingManager.CreateProof(_localPairingCode, _peerPairingChallenge)
            : _peerPairingRequired && accepted == null
                ? PairingManager.CreateProof(_remotePairingCode, _peerPairingChallenge)
                : string.Empty;
        await SendSessionIdentityAsync(MessageType.SessionAck, proof, accepted);
        if (accepted == false)
        {
            Dispose();
            return;
        }
        if (_peerPairingRequired && accepted == null && proof.Length > 0) _pairingProofSent = true;
        TryCompleteAuthentication();
    }

    private async Task ReadLoopAsync(CancellationToken token)
    {
        byte[] headerBuffer = new byte[ProtocolFrame.HeaderSize];
        try
        {
            while (!token.IsCancellationRequested)
            {
                int headerRead = 0;
                while (headerRead < ProtocolFrame.HeaderSize)
                {
                    int read = await _stream.ReadAsync(
                        headerBuffer.AsMemory(headerRead, ProtocolFrame.HeaderSize - headerRead), token);
                    if (read == 0) return;
                    headerRead += read;
                }

                uint frameTypeRaw = System.Buffers.Binary.BinaryPrimitives.ReadUInt16BigEndian(headerBuffer.AsSpan(6, 2));
                uint payloadLength = System.Buffers.Binary.BinaryPrimitives.ReadUInt32BigEndian(headerBuffer.AsSpan(48, 4));
                if (payloadLength > ProtocolFrame.MaxPayloadSize) return;

                int payloadLengthInt = (int)payloadLength;
                bool usePooledBuffer = IncomingFrameHandler != null &&
                    (MessageType)frameTypeRaw == MessageType.FileChunk &&
                    payloadLengthInt > 0;
                byte[] payload = usePooledBuffer
                    ? ArrayPool<byte>.Shared.Rent(payloadLengthInt)
                    : new byte[payloadLengthInt];
                try
                {
                    int payloadRead = 0;
                    while (payloadRead < payloadLengthInt)
                    {
                        int read = await _stream.ReadAsync(
                            payload.AsMemory(payloadRead, payloadLengthInt - payloadRead), token);
                        if (read == 0) return;
                        payloadRead += read;
                    }

                    if (ProtocolFrame.TryCreate(headerBuffer, payload, payloadLengthInt, out var frame) && frame != null)
                    {
                        if (frame.Type is MessageType.SessionInit or MessageType.SessionAck)
                            await AcceptPeerIdentityAsync(frame.Payload, frame.Type == MessageType.SessionAck).ConfigureAwait(false);
                        else
                            await HandleIncomingFrameAsync(frame).ConfigureAwait(false);
                    }
                }
                finally
                {
                    if (usePooledBuffer)
                    {
                        ArrayPool<byte>.Shared.Return(payload);
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch
        {
            // A broken socket is surfaced through the state transition below.
        }
        finally
        {
            Dispose();
        }
    }

    private async Task HandleIncomingFrameAsync(ProtocolFrame frame)
    {
        Interlocked.Exchange(ref _missedHeartbeats, 0);
        if (State == SessionState.Suspended)
        {
            UpdateState(SessionState.Connected);
            // PeerIdentified fires only for the initial handshake. An existing socket
            // can become usable again long after the file-wake wait has timed out.
            if (EstablishedPeer != null && State == SessionState.Connected)
                Resumed?.Invoke(this, EventArgs.Empty);
        }

        if (frame.Type == MessageType.HeartbeatPing)
        {
            _ = CompleteBackgroundSendAsync(
                SendFrameAsync(MessageType.HeartbeatPong, Array.Empty<byte>()));
            return;
        }

        if (frame.Type == MessageType.HeartbeatPong)
        {
            Interlocked.Exchange(ref _missedHeartbeats, 0);
            return;
        }

        if (!IsSessionReady || !IsPairingAuthenticated) return;
        if (frame.Type == MessageType.CompressedControl)
        {
            if (!ProtocolCompression.TryDecompress(
                    frame.PayloadSpan.ToArray(),
                    out var innerType,
                    out var innerPayload))
            {
                return;
            }

            await HandleIncomingFrameAsync(new ProtocolFrame
            {
                Version = frame.Version,
                Type = innerType,
                MessageId = frame.MessageId,
                Timestamp = frame.Timestamp,
                SessionId = frame.SessionId,
                Payload = innerPayload
            }).ConfigureAwait(false);
            return;
        }

        FrameReceived?.Invoke(this, frame);
        if (IncomingFrameHandler is { } handler)
        {
            try
            {
                await handler(frame).ConfigureAwait(false);
            }
            catch
            {
                // Never let a frame subscriber exception tear down the socket read loop.
            }
        }
    }

    private async Task AcceptPeerIdentityAsync(byte[] payload, bool ack)
    {
        try
        {
            using JsonDocument document = JsonDocument.Parse(payload);
            JsonElement root = document.RootElement;
            string deviceId = root.TryGetProperty("deviceId", out var idValue) ? idValue.GetString() ?? string.Empty : string.Empty;
            if (string.IsNullOrWhiteSpace(deviceId) || deviceId == _localIdentity.DeviceId) return;
            string? targetId = root.TryGetProperty("targetDeviceId", out var target) ? target.GetString() : null;
            if ((!string.IsNullOrEmpty(_expectedDeviceId) && !string.Equals(deviceId, _expectedDeviceId, StringComparison.OrdinalIgnoreCase)) ||
                (PeerInfo != null && !string.Equals(deviceId, PeerInfo.DeviceId, StringComparison.OrdinalIgnoreCase)) ||
                (!string.IsNullOrEmpty(targetId) && !string.Equals(targetId, _localIdentity.DeviceId, StringComparison.OrdinalIgnoreCase)))
            {
                PairingError = "目标设备身份已变化，请重新发现并连接。";
                Dispose();
                return;
            }


            if (IsSessionReady) return;
            bool pairingRequired = root.TryGetProperty("pairingRequired", out var requiredValue) &&
                requiredValue.ValueKind == JsonValueKind.True;
            string pairingChallenge = root.TryGetProperty("pairingChallenge", out var challengeValue)
                ? challengeValue.GetString() ?? string.Empty
                : string.Empty;
            string pairingProof = root.TryGetProperty("pairingProof", out var proofValue)
                ? proofValue.GetString() ?? string.Empty
                : string.Empty;

            var peer = new SessionPeerInfo(
                deviceId,
                root.TryGetProperty("name", out var nameValue) ? nameValue.GetString() ?? "未命名设备" : "未命名设备",
                root.TryGetProperty("platform", out var platformValue) ? platformValue.GetString() ?? "unknown" : "unknown",
                root.TryGetProperty("manufacturer", out var manufacturerValue) ? manufacturerValue.GetString() ?? string.Empty : string.Empty,
                root.TryGetProperty("model", out var modelValue) ? modelValue.GetString() ?? string.Empty : string.Empty,
                ReadCapabilities(root),
                pairingRequired || (root.TryGetProperty("pairingEnabled", out var enabled) && enabled.ValueKind == JsonValueKind.True),
                ReadMaxPayloadSize(root),
                root.TryGetProperty("manualConnect", out var manual) && manual.ValueKind == JsonValueKind.True);

            bool confirms = peer.Capabilities?.Contains(PairingConfirmation) == true;
            if ((PeerInfo != null && (_peerPairingRequired != pairingRequired ||
                    _requiresConfirmation != confirms || _peerPairingChallenge != pairingChallenge.Trim().ToLowerInvariant())) ||
                (IsOutbound && _remotePairingCode.Length > 0 && !pairingRequired) ||
                (IsOutbound && _localPairingCode.Length > 0 && !_requireLocalCode && !_manualConnect && !confirms))
            {
                PairingError = "配对设置已变化，请刷新后重新连接。";
                Dispose();
                return;
            }
            // A suppressed automatic dial must not receive a positive ACK.
            // An eligible manual dial still has to finish normal verification.
            if (AdmitPeer?.Invoke(peer, false) == false)
            {
                Dispose();
                return;
            }
            PeerInfo = peer;
            _peerPairingRequired = pairingRequired;
            _requiresConfirmation = confirms;
            _peerPairingChallenge = pairingChallenge.Trim().ToLowerInvariant();
            _peerPairingVerified = !_requireLocalCode ||
                PairingManager.VerifyProof(_localPairingCode, _localPairingChallenge, pairingProof);
            if (!_peerPairingVerified)
            {
                PairingError = "本机已设置配对码，但对方未提供正确配对码。";
            }
            else if (_peerPairingRequired && _remotePairingCode.Length == 0)
            {
                PairingError = "目标设备需要输入 6 位配对码。";
            }

            if (!IsOutbound && _requireLocalCode && confirms)
            {
                if (ack) await SendSessionAckAsync(_peerPairingVerified).ConfigureAwait(false);
                return;
            }
            if (!ack)
            {
                await SendSessionAckAsync().ConfigureAwait(false);
                return;
            }
            if (IsOutbound && pairingRequired && confirms)
            {
                _targetConfirmed = root.TryGetProperty("pairingAccepted", out var accepted) &&
                    accepted.ValueKind == JsonValueKind.True &&
                    PairingManager.VerifyProof(_remotePairingCode, _localPairingChallenge, pairingProof);
                if (!_targetConfirmed)
                {
                    PairingError = _remotePairingCode.Length == 0 ? "请连接并输入对方的配对码。" : "配对码不正确，请重新输入。";
                    Dispose();
                    return;
                }
            }
            TryCompleteAuthentication();
        }
        catch (JsonException)
        {
            // Ignore malformed identity frames without dropping a healthy socket.
        }
    }

    private static int ReadMaxPayloadSize(JsonElement root)
    {
        if (!root.TryGetProperty("maxPayloadSize", out var value) ||
            !value.TryGetInt32(out int maxPayloadSize) ||
            maxPayloadSize <= ProtocolFrame.FileChunkMetadataSize)
        {
            // Older peers do not advertise a limit. Their documented protocol
            // ceiling is 16 MiB, so use that conservative compatibility value.
            return ProtocolFrame.LegacyMaxPayloadSize;
        }

        return maxPayloadSize;
    }

    private void TryCompleteAuthentication()
    {
        if (PeerInfo == null || Volatile.Read(ref _disposed) != 0 || IsSessionReady) return;

        if (!IsPairingAuthenticated) return;
        if (AdmitPeer?.Invoke(PeerInfo, true) == false)
        {
            Dispose();
            return;
        }

        PairingError = null;
        EstablishedPeer ??= PeerInfo;
        UpdateState(SessionState.Connected);
        if (!_peerIdentifiedRaised)
        {
            _peerIdentifiedRaised = true;
            PeerIdentified?.Invoke(this, PeerInfo);
        }
    }

    private async Task AuthenticationTimeoutAsync(CancellationToken token)
    {
        try
        {
            await Task.Delay(TimeSpan.FromSeconds(8), token);
            if (!IsSessionReady)
            {
                PairingError ??= "设备身份或配对码验证超时。";
                Dispose();
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
    }

    private static IReadOnlyList<string> ReadCapabilities(JsonElement root)
    {
        if (!root.TryGetProperty("capabilities", out var value) ||
            value.ValueKind != JsonValueKind.Array)
        {
            return Array.Empty<string>();
        }

        return value.EnumerateArray()
            .Where(item => item.ValueKind == JsonValueKind.String)
            .Select(item => item.GetString()?.Trim() ?? string.Empty)
            .Where(item => item.Length > 0)
            .Distinct(StringComparer.Ordinal)
            .ToArray();
    }

    private bool IsAndroid => string.Equals(PeerInfo?.Platform, "android", StringComparison.OrdinalIgnoreCase);

    internal async Task HeartbeatTickAsync(CancellationToken token)
    {
        if (IsAndroid)
        {
            if (State == SessionState.Suspended) return;
            // Three unanswered pings precede suspension. The sleeping socket
            // still accepts real data and an explicit file wake.
            if (Interlocked.Increment(ref _missedHeartbeats) > AndroidSuspendedAfterMissedHeartbeats &&
                State == SessionState.Connected)
            {
                UpdateState(SessionState.Suspended);
                return;
            }
        }
        else if (Interlocked.Increment(ref _missedHeartbeats) > MaxMissedHeartbeats)
        {
            UpdateState(SessionState.Reconnecting);
            Dispose();
            return;
        }
        await SendFrameAsync(MessageType.HeartbeatPing, Array.Empty<byte>(), token);
    }

    private async Task WaitForResumeAsync(CancellationToken token)
    {
        var ready = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        void OnState(object? sender, SessionState state)
        {
            if (state != SessionState.Suspended) ready.TrySetResult();
        }
        StateChanged += OnState;
        try
        {
            // Subscribe before checking again so a prompt reply cannot be lost.
            if (State == SessionState.Suspended) await ready.Task.WaitAsync(token);
        }
        finally { StateChanged -= OnState; }
    }

    private async Task HeartbeatLoopAsync(CancellationToken token)
    {
        try
        {
            while (!token.IsCancellationRequested)
            {
                if (IsAndroid && State == SessionState.Suspended)
                    await WaitForResumeAsync(token);
                await Task.Delay(IsAndroid ? AndroidHeartbeatInterval : DefaultHeartbeatInterval, token);
                await HeartbeatTickAsync(token);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch
        {
            UpdateState(SessionState.Disconnected);
            Dispose();
        }
    }

    private static async Task CompleteBackgroundSendAsync(Task sendTask)
    {
        try
        {
            await sendTask.ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // The connection closed while a protocol acknowledgement was queued.
        }
        catch (ObjectDisposedException)
        {
            // A state check and the send itself are not atomic; disconnect wins.
        }
        catch (SocketException)
        {
            // The read/heartbeat loops publish the disconnected state.
        }
        catch (IOException)
        {
            // Socket shutdown races are expected for best-effort control frames.
        }
    }

    private void UpdateState(SessionState newState)
    {
        if (State == newState) return;
        State = newState;
        StateChanged?.Invoke(this, newState);
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        try { _client.Close(); } catch { }
        try { UpdateState(SessionState.Disconnected); }
        finally { try { _cts.Cancel(); } catch { } }
    }
}

public class SessionManager : IDisposable
{
    private readonly DeviceIdentity _localIdentity;
    private readonly TrustStore _trustStore;
    private readonly int _listenPort;
    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private readonly List<SessionConnection> _connections = new();
    private readonly Dictionary<string, long> _manualDisconnects = new(StringComparer.OrdinalIgnoreCase);
    private readonly object _lock = new();

    public bool IsListening { get; private set; }
    public string? LastError { get; private set; }
    public int ListeningPort => (_listener?.LocalEndpoint as IPEndPoint)?.Port ?? _listenPort;

    public event EventHandler<SessionConnection>? ClientConnected;
    public event EventHandler<SessionMessageEventArgs>? MessageReceived;
    public Func<SessionMessageEventArgs, Task>? IncomingFrameHandler { get; set; }

    public IReadOnlyList<SessionConnection> ActiveConnections
    {
        get { lock (_lock) return _connections.Where(connection => connection.State != SessionState.Disconnected).ToList(); }
    }

    public SessionManager(
        DeviceIdentity localIdentity,
        TrustStore trustStore,
        int listenPort = Constants.SessionTcpPort,
        string? localPairingCode = null)
    {
        _localIdentity = localIdentity;
        _trustStore = trustStore;
        _listenPort = listenPort;
        _localPairingCode = PairingManager.NormalizePairingCode(localPairingCode);
    }

    private string _localPairingCode;

    public string LocalPairingCode
    {
        get { lock (_lock) return _localPairingCode; }
        set
        {
            var code = PairingManager.NormalizePairingCode(value);
            SessionConnection[] previous;
            lock (_lock)
            {
                if (_localPairingCode == code) return;
                _localPairingCode = code;
                previous = _connections.ToArray();
                _connections.Clear();
            }
            foreach (var connection in previous) connection.Dispose();
        }
    }

    public bool IsManuallyDisconnected(string? deviceId)
    {
        lock (_lock) return !string.IsNullOrWhiteSpace(deviceId) && _manualDisconnects.ContainsKey(deviceId);
    }

    public void DisconnectDevice(string deviceId)
    {
        if (string.IsNullOrWhiteSpace(deviceId)) return;
        SessionConnection[] closing;
        lock (_lock)
        {
            _manualDisconnects[deviceId] = Stopwatch.GetTimestamp();
            closing = _connections.Where(connection =>
                string.Equals(connection.IntendedPeerId, deviceId, StringComparison.OrdinalIgnoreCase)).ToArray();
            foreach (var connection in closing) _connections.Remove(connection);
        }
        foreach (var connection in closing) connection.Dispose();
    }

    public void StartListener()
    {
        if (_listener != null || IsListening) return;

        var cancellation = new CancellationTokenSource();
        var listener = new TcpListener(IPAddress.Any, _listenPort);
        try
        {
            listener.Start();
            _cts = cancellation;
            _listener = listener;
            IsListening = true;
            LastError = null;
            _ = Task.Run(() => AcceptLoopAsync(cancellation.Token), cancellation.Token);
        }
        catch (Exception exception)
        {
            try { listener.Stop(); } catch { }
            cancellation.Dispose();
            _listener = null;
            _cts = null;

            // A stale Hinge process or another local service may still own
            // the well-known port. Keep the device reachable by binding an
            // ephemeral port and advertising that actual port over UDP.
            var fallbackCancellation = new CancellationTokenSource();
            var fallbackListener = new TcpListener(IPAddress.Any, 0);
            try
            {
                fallbackListener.Start();
                _cts = fallbackCancellation;
                _listener = fallbackListener;
                IsListening = true;
                LastError = $"标准端口 {_listenPort} 被占用，已切换到临时端口 {ListeningPort}";
                _ = Task.Run(() => AcceptLoopAsync(fallbackCancellation.Token), fallbackCancellation.Token);
            }
            catch (Exception fallbackException)
            {
                try { fallbackListener.Stop(); } catch { }
                fallbackCancellation.Dispose();
                _listener = null;
                _cts = null;
                IsListening = false;
                LastError = $"无法监听 TCP {_listenPort}：{exception.Message}；临时端口也不可用：{fallbackException.Message}";
            }
        }
    }

    public async Task<SessionConnection> ConnectToPeerAsync(
        IPAddress remoteIp,
        int port = Constants.SessionTcpPort,
        string? remotePairingCode = null,
        CancellationToken cancellationToken = default,
        bool manualConnect = false,
        string? expectedDeviceId = null,
        bool reverseReply = false)
    {
        long startedAt = Stopwatch.GetTimestamp();
        var matchingIp = NetworkInterfaceHelper.FindMatchingLocalPhysicalAddress(remoteIp);
        if (matchingIp != null)
        {
            var boundClient = new TcpClient(AddressFamily.InterNetwork) { NoDelay = true };
            try
            {
                boundClient.Client.Bind(new IPEndPoint(matchingIp, 0));
                await ConnectWithTimeoutAsync(boundClient, remoteIp, port, cancellationToken);
                return RegisterConnection(boundClient, isOutbound: true, startedAt, remotePairingCode, manualConnect, expectedDeviceId, reverseReply);
            }
            catch
            {
                boundClient.Dispose();
                // Fall back to unbound connection below
            }
        }

        var client = new TcpClient(AddressFamily.InterNetwork) { NoDelay = true };
        try
        {
            await ConnectWithTimeoutAsync(client, remoteIp, port, cancellationToken);
            return RegisterConnection(client, isOutbound: true, startedAt, remotePairingCode, manualConnect, expectedDeviceId, reverseReply);
        }
        catch
        {
            client.Dispose();
            throw;
        }
    }

    private static async Task ConnectWithTimeoutAsync(
        TcpClient client,
        IPAddress remoteIp,
        int port,
        CancellationToken cancellationToken)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(3));
        try
        {
            await client.ConnectAsync(remoteIp, port, timeout.Token);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (OperationCanceledException) when (timeout.IsCancellationRequested)
        {
            throw new TimeoutException($"连接 {remoteIp}:{port} 超时。");
        }
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested && _listener != null)
        {
            try
            {
                var client = await _listener.AcceptTcpClientAsync(token);
                RegisterConnection(client, isOutbound: false, Stopwatch.GetTimestamp(), remotePairingCode: null);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
                if (token.IsCancellationRequested) break;
            }
        }
    }

    private SessionConnection RegisterConnection(
        TcpClient client,
        bool isOutbound,
        long startedAt,
        string? remotePairingCode,
        bool manualConnect = false,
        string? expectedDeviceId = null,
        bool reverseReply = false)
    {
        SessionConnection connection;
        lock (_lock)
        {
            connection = new SessionConnection(client, _localIdentity, isOutbound,
                _localPairingCode, remotePairingCode, manualConnect, expectedDeviceId, reverseReply);
            connection.AdmitPeer = (peer, verified) =>
            {
                lock (_lock)
                {
                    if (!_connections.Contains(connection)) return false;
                    if (!_manualDisconnects.TryGetValue(peer.DeviceId, out var blockedAt)) return true;
                    bool manual = isOutbound ? manualConnect : peer.ManualConnect;
                    if (startedAt <= blockedAt || !manual) return false;
                    // A prompt, a TCP connection, or a failed code must not undo
                    // the user's disconnect. Only this verified peer can resume.
                    if (verified) _manualDisconnects.Remove(peer.DeviceId);
                    return true;
                }
            };
            connection.FrameReceived += (_, frame) =>
                MessageReceived?.Invoke(this, new SessionMessageEventArgs(frame, connection));
            connection.IncomingFrameHandler = IncomingFrameHandler is { } handler
                ? frame => handler(new SessionMessageEventArgs(frame, connection))
                : null;
            connection.PeerIdentified += (_, _) => RemoveDuplicateConnections(connection);
            connection.StateChanged += (_, state) =>
            {
                if (state != SessionState.Disconnected) return;
                lock (_lock) _connections.Remove(connection);
                connection.Dispose();
            };
            _connections.Add(connection);
        }

        if (connection.PeerInfo != null) RemoveDuplicateConnections(connection);

        ClientConnected?.Invoke(this, connection);
        connection.Start();
        return connection;
    }

    private void RemoveDuplicateConnections(SessionConnection identifiedConnection)
    {
        string? remoteId = identifiedConnection.RemoteDeviceId;
        if (string.IsNullOrWhiteSpace(remoteId)) return;

        List<SessionConnection> duplicatesToClose;
        lock (_lock)
        {
            // Deduplicate atomically. Two simultaneous PeerIdentified events
            // previously ran independent elections and could *each* elect
            // their own newly identified socket as winner, closing BOTH.
            var ready = _connections
                .Where(connection => connection.IsSessionReady &&
                    string.Equals(connection.RemoteDeviceId, remoteId, StringComparison.OrdinalIgnoreCase))
                .ToList();
            if (ready.Count <= 1) return;

            bool preferOutbound = string.CompareOrdinal(_localIdentity.DeviceId, remoteId) < 0;
            // Prefer responsive Connected sockets over Suspended ones, then prefer
            // the freshest cohort (>3s apart) so a newly established 5G Wi-Fi socket
            // replaces a stale 2.4G zombie even if the old socket had canonical direction.
            var responsive = ready.Where(connection => connection.State == SessionState.Connected).ToList();
            var candidates = responsive.Count > 0 ? responsive : ready;
            long newestTicks = candidates.Max(connection => connection.CreatedAtTicks);
            var fresh = candidates
                .Where(connection => Stopwatch.GetElapsedTime(connection.CreatedAtTicks, newestTicks) <= TimeSpan.FromSeconds(3))
                .ToList();
            if (fresh.Count == 0) fresh = candidates;
            var keep = fresh.FirstOrDefault(connection => connection.IsOutbound == preferOutbound)
                ?? fresh[^1];
            duplicatesToClose = ready
                .Where(connection => !ReferenceEquals(connection, keep))
                .ToList();
            // Remove losers while still under the lock so another callback
            // cannot consider an already discarded socket a new winner.
            foreach (var loser in duplicatesToClose)
                _connections.Remove(loser);
        }

        // Disposal raises StateChanged; do it outside the manager lock.
        foreach (var duplicate in duplicatesToClose)
            duplicate.Dispose();
    }

    public SessionConnection? ConnectionForDevice(string deviceId)
    {
        lock (_lock)
        {
            return _connections.FirstOrDefault(connection =>
                connection.IsSessionReady && connection.IsPairingAuthenticated &&
                    string.Equals(connection.RemoteDeviceId, deviceId, StringComparison.OrdinalIgnoreCase));
        }
    }

    public void StopListener()
    {
        _cts?.Cancel();
        try { _listener?.Stop(); } catch { }
        _listener = null;
        IsListening = false;

        SessionConnection[] connections;
        lock (_lock)
        {
            connections = _connections.ToArray();
            _connections.Clear();
        }
        foreach (var connection in connections) connection.Dispose();
        _cts?.Dispose();
        _cts = null;
    }

    public void Dispose() => StopListener();
}
