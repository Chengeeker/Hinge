using System.Buffers.Text;
using System.Net.WebSockets;

namespace Hinge.Core;

/// <summary>One desktop TLS session over a matched pair of WebSockets. SslStream owns the single reader and writer.</summary>
internal sealed class DesktopRelayStream(WebSocket socket) : Stream
{
    internal const int MaxMessageSize = 64 * 1024;
    internal const int AckInterval = 128 * 1024;
    internal const int WindowSize = 1024 * 1024;
    private readonly byte[] _message = new byte[MaxMessageSize];
    private int _offset, _length;
    private long _sent, _acknowledged;
    private readonly object _window = new();
    private TaskCompletionSource? _writable;
    private bool _disposed;

    private async ValueTask<WebSocketMessageType> ReceiveAsync(CancellationToken token)
    {
        _offset = _length = 0;
        while (true)
        {
            var result = await socket.ReceiveAsync(_message.AsMemory(_length), token).ConfigureAwait(false);
            if (result.MessageType == WebSocketMessageType.Close) return result.MessageType;
            _length += result.Count;
            if (result.EndOfMessage && _length > 0) return result.MessageType;
            if (_length == MaxMessageSize || result.EndOfMessage)
                throw new InvalidDataException("Invalid desktop relay message length.");
        }
    }

    internal async Task WaitForPhoneAsync(CancellationToken token)
    {
        if (await ReceiveAsync(token).ConfigureAwait(false) != WebSocketMessageType.Text ||
            !_message.AsSpan(0, _length).SequenceEqual("ready"u8))
            throw new InvalidDataException("Desktop relay pairing failed.");
        _length = 0;
    }

    private void Acknowledge(ReadOnlySpan<byte> message)
    {
        if (message.Length is < 5 or > 23 || !message.StartsWith("ack:"u8) || message[4] is < (byte)'1' or > (byte)'9' ||
            !Utf8Parser.TryParse(message[4..], out long accepted, out int count) || count != message.Length - 4)
            throw new InvalidDataException("Invalid desktop relay acknowledgement.");
        lock (_window)
        {
            if (accepted > _sent || accepted - _acknowledged < AckInterval)
                throw new InvalidDataException("Desktop relay acknowledgement outside send window.");
            _acknowledged = accepted;
            _writable?.TrySetResult();
            _writable = null;
        }
    }

    public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
    {
        if (buffer.IsEmpty) return 0;
        while (_offset == _length)
        {
            var type = await ReceiveAsync(cancellationToken).ConfigureAwait(false);
            if (type == WebSocketMessageType.Close) return 0;
            if (type == WebSocketMessageType.Text)
            {
                Acknowledge(_message.AsSpan(0, _length));
                _length = 0;
            }
        }
        int size = Math.Min(_length - _offset, buffer.Length);
        _message.AsMemory(_offset, size).CopyTo(buffer);
        _offset += size;
        return size;
    }

    private async Task ReserveAsync(int count, CancellationToken token)
    {
        while (true)
        {
            Task blocked;
            lock (_window)
            {
                ObjectDisposedException.ThrowIf(_disposed, this);
                if (_sent - _acknowledged + count <= WindowSize)
                {
                    _sent += count;
                    return;
                }
                _writable ??= new(TaskCreationOptions.RunContinuationsAsynchronously);
                blocked = _writable.Task;
            }
            // A slow or disconnected phone must not build an unbounded queue in the relay.
            await blocked.WaitAsync(TimeSpan.FromSeconds(2), token).ConfigureAwait(false);
        }
    }

    public override async ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken cancellationToken = default)
    {
        while (!buffer.IsEmpty)
        {
            int size = Math.Min(buffer.Length, MaxMessageSize);
            await ReserveAsync(size, cancellationToken).ConfigureAwait(false);
            await socket.SendAsync(buffer[..size], WebSocketMessageType.Binary, true, cancellationToken).ConfigureAwait(false);
            buffer = buffer[size..];
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            lock (_window)
            {
                if (_disposed) return;
                _disposed = true;
                _writable?.TrySetCanceled();
            }
            socket.Abort();
        }
        base.Dispose(disposing);
    }

    public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken token) =>
        ReadAsync(buffer.AsMemory(offset, count), token).AsTask();
    public override Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken token) =>
        WriteAsync(buffer.AsMemory(offset, count), token).AsTask();
    public override int Read(byte[] buffer, int offset, int count) =>
        ReadAsync(buffer, offset, count, CancellationToken.None).GetAwaiter().GetResult();
    public override void Write(byte[] buffer, int offset, int count) =>
        WriteAsync(buffer, offset, count, CancellationToken.None).GetAwaiter().GetResult();
    public override void Flush() { }
    public override Task FlushAsync(CancellationToken cancellationToken) => Task.CompletedTask;
    public override bool CanRead => !_disposed;
    public override bool CanWrite => !_disposed;
    public override bool CanSeek => false;
    public override long Length => throw new NotSupportedException();
    public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();
}
