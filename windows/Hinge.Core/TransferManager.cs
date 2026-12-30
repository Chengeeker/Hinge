using System.Buffers;
using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Runtime;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;

namespace Hinge.Core;

public class IncomingFileContext
{
    internal SessionConnection? Owner { get; init; }
    internal CancellationTokenRegistration OnDisconnect { get; set; }
    public string DeviceId { get; set; } = string.Empty;
    public FileOfferMessage Offer { get; set; } = new();
    public string TempFilePath { get; set; } = string.Empty;
    public string FinalFilePath { get; set; } = string.Empty;
    public FileStream? FileStream { get; set; }
    public long BytesReceived { get; set; }
    public IncrementalHash? Hash { get; set; }
    public bool HashIsContiguous { get; set; } = true;
    public Stopwatch Timer { get; } = Stopwatch.StartNew();
}

public class TransferManager : IDisposable
{
    // Larger bulk frames reduce per-frame overhead. The release default is
    // 32 MiB; diagnostic variants are capped to the peer's advertised limit.
#if HINGE_FILE_CHUNK_SIZE_64M
    private const int FileChunkSize = 64 * 1024 * 1024;
#elif HINGE_FILE_CHUNK_SIZE_32M
    private const int FileChunkSize = 32 * 1024 * 1024;
#elif HINGE_FILE_CHUNK_SIZE_16M
    private const int FileChunkSize = 16 * 1024 * 1024;
#elif HINGE_FILE_CHUNK_SIZE_8M
    private const int FileChunkSize = 8 * 1024 * 1024;
#else
    // Fit HeaderSize + FileChunkMetadataSize + data into an exact 16 MiB ArrayPool bucket
    // (avoiding the 32 MiB + 80B -> 64 MiB bucket spill while preserving first-chunk stall detection).
    private const int FileChunkSize = 16 * 1024 * 1024 - ProtocolFrame.HeaderSize - ProtocolFrame.FileChunkMetadataSize;
#endif
    private const int FileReadAheadDepth = 2;
    private const long MemoryTrimThresholdBytes = 16L * 1024 * 1024;
    private readonly TimeSpan _sendIdleTimeout;
    private readonly Action<string>? _log;
    private string _downloadDirectory;
    private readonly ConcurrentDictionary<string, IncomingFileContext> _incomingTransfers = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, CancellationTokenSource> _cancellations = new();
    private readonly ConcurrentDictionary<string, string> _incomingDirectories = new(StringComparer.OrdinalIgnoreCase);
    private readonly SemaphoreSlim _incomingFrameGate = new(1, 1);
    private readonly object _trimLock = new();
    private CancellationTokenSource? _trimCts;
    private int _activeSends;
    private long _pendingReclaimBytes;
    private int _disposed;

    private sealed class PooledFileChunk
    {
        public byte[] Buffer { get; }
        public int Count { get; }
        public long Offset { get; }
        public uint ChunkIndex { get; }

        public PooledFileChunk(byte[] buffer, int count, long offset, uint chunkIndex)
        {
            Buffer = buffer;
            Count = count;
            Offset = offset;
            ChunkIndex = chunkIndex;
        }

        public void Return() => ArrayPool<byte>.Shared.Return(Buffer);
    }

    public event EventHandler<TextTransferMessage>? TextReceived;
    public event EventHandler<TransferProgress>? TransferProgressChanged;
    public event EventHandler<string>? FileReceived;
    public event EventHandler<FileReceipt>? FileReceivedFromDevice;
    public event EventHandler<TransferFailure>? TransferFailed;

    public int ActiveTransfersCount => _incomingTransfers.Count;

    /// <summary>
    /// Routes the next incoming file with this name to a temporary directory.
    /// This is used by Windows previews; ordinary incoming transfers continue
    /// to use the user's Hinge download directory.
    /// </summary>
    public IDisposable RegisterIncomingDirectory(string fileName, string directory, string? deviceId = null)
    {
        var safeName = SanitizeFileName(fileName);
        if (string.IsNullOrWhiteSpace(safeName))
        {
            throw new ArgumentException("文件名无效。", nameof(fileName));
        }

        Directory.CreateDirectory(directory);
        var key = (deviceId ?? "") + "\n" + safeName;
        _incomingDirectories[key] = directory;
        return new IncomingDirectoryRegistration(
            () => _incomingDirectories.TryRemove(key, out _));
    }

    public TransferManager(string? downloadDirectory = null, Action<string>? log = null)
        : this(downloadDirectory, log, TimeSpan.FromSeconds(30))
    {
    }

    internal TransferManager(string? downloadDirectory, Action<string>? log, TimeSpan sendIdleTimeout)
    {
        _log = log;
        _sendIdleTimeout = sendIdleTimeout;
        if (string.IsNullOrEmpty(downloadDirectory))
        {
            string userDownloads = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
                "Downloads", "Hinge"
            );
            _downloadDirectory = userDownloads;
        }
        else
        {
            _downloadDirectory = downloadDirectory;
        }
        Directory.CreateDirectory(_downloadDirectory);
    }

    /// <summary>
    /// Changes the default directory used by unsolicited incoming files while
    /// keeping the manager and its active connections alive.
    /// </summary>
    public void SetDownloadDirectory(string downloadDirectory)
    {
        if (string.IsNullOrWhiteSpace(downloadDirectory))
        {
            throw new ArgumentException("接收目录不能为空。", nameof(downloadDirectory));
        }

        Directory.CreateDirectory(downloadDirectory);
        _downloadDirectory = downloadDirectory;
    }

    public async Task SendTextAsync(SessionConnection conn, string content, string type = "text")
    {
        var msg = new TextTransferMessage
        {
            Type = type,
            Content = content,
            Timestamp = DateTimeOffset.UtcNow.ToUnixTimeSeconds()
        };
        await conn.SendJsonAsync(MessageType.TextMessage, msg);
    }

    public async Task<string> SendFileAsync(
        SessionConnection conn,
        string filePath,
        IProgress<TransferProgress>? progress = null,
        CancellationToken cancellationToken = default,
        bool precomputeHash = true,
        string? destinationPath = null,
        Action<string>? committing = null,
        bool askIfExists = false,
        string? replaceToken = null, string? batchId = null)
    {
        if (!File.Exists(filePath))
        {
            throw new FileNotFoundException("File not found", filePath);
        }

        var fileInfo = new FileInfo(filePath);
        string transferId = Guid.NewGuid().ToString();
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        using var deadline = new CancellationTokenSource();
        using var transferCts = CancellationTokenSource.CreateLinkedTokenSource(
            cts.Token, conn.DisconnectedToken, deadline.Token);
        var transferToken = transferCts.Token;

        // New peers can verify the digest carried by FILE_COMPLETE, allowing
        // the sender to hash bytes while they are read for transmission. An
        // older peer does not advertise this capability, so retain the
        // pre-scan required by the original protocol behavior.
        bool supportsStreamingHash = conn.PeerInfo?.Capabilities?.Contains(
            ProtocolCompression.StreamingFileHashCapability,
            StringComparer.Ordinal) == true;
#if HINGE_TRANSFER_DIAGNOSTICS
        var timing = new TransferSendTiming(transferId, fileInfo.Length, supportsStreamingHash);
        long phaseStart = Stopwatch.GetTimestamp();
#endif
        string sha256 = supportsStreamingHash
            ? string.Empty
            : await ComputeSha256Async(filePath, cts.Token).ConfigureAwait(false);
#if HINGE_TRANSFER_DIAGNOSTICS
        timing.PrehashTicks += Stopwatch.GetTimestamp() - phaseStart;
#endif

        var offer = new FileOfferMessage
        {
            TransferId = transferId,
            FileName = fileInfo.Name,
            FileSize = fileInfo.Length,
            Sha256 = sha256,
            DestinationPath = NormalizeDestinationPath(destinationPath),
            BatchId = Guid.TryParse(batchId, out var groupId) ? groupId.ToString() : null,
            AskIfExists = askIfExists && !string.IsNullOrWhiteSpace(destinationPath),
            ReplaceToken = string.IsNullOrWhiteSpace(destinationPath) ? null : replaceToken,
            RequireSaveResult = conn.PeerInfo?.Capabilities?.Contains("file-save-result-v1", StringComparer.Ordinal) == true
        };

        // Send FILE_OFFER
        var acceptTcs = new TaskCompletionSource<FileAcceptMessage>(TaskCreationOptions.RunContinuationsAsynchronously);
        var saveResult = offer.RequireSaveResult
            ? new TaskCompletionSource<FileSaveResultMessage>(TaskCreationOptions.RunContinuationsAsynchronously)
            : null;

        var awaitingSave = 0;
        void OnFrame(object? s, ProtocolFrame frame)
        {
            if (frame.Type == MessageType.FileAccept)
            {
                var accept = JsonSerializer.Deserialize<FileAcceptMessage>(Encoding.UTF8.GetString(frame.Payload));
                if (accept != null && accept.TransferId == transferId)
                {
                    acceptTcs.TrySetResult(accept);
                }
            }
            else if (frame.Type == MessageType.FileReject)
            {
                var rejection = JsonSerializer.Deserialize<FileAcceptMessage>(frame.Payload);
                if (rejection?.TransferId == transferId)
                {
                    if (offer.AskIfExists && Guid.TryParseExact(rejection.ConflictToken, "D", out _))
                        acceptTcs.TrySetException(new DestinationConflictException(rejection.ConflictToken!));
                    else acceptTcs.TrySetException(new TransferRejectedException($"手机拒绝接收，{rejection.Reason}"));
                }
            }
            else if (frame.Type == MessageType.FileSaveResult && saveResult != null)
            {
                try
                {
                    using var doc = JsonDocument.Parse(frame.Payload);
                    var json = doc.RootElement;
                    if (json.ValueKind != JsonValueKind.Object || !json.TryGetProperty("success", out var success) ||
                        success.ValueKind is not (JsonValueKind.True or JsonValueKind.False)) return;
                    var result = json.Deserialize<FileSaveResultMessage>();
                    if (result?.TransferId == transferId && (!result.Success || Volatile.Read(ref awaitingSave) != 0))
                        saveResult.TrySetResult(result);
                }
                catch (JsonException) { /* A malformed receipt cannot confirm delivery. */ }
            }
        }

        _cancellations[transferId] = cts;
        conn.FrameReceived += OnFrame;
        Interlocked.Increment(ref _activeSends);
        CancelPendingMemoryTrim();
        string phase = "offer";
        long bytesSent = 0;

#if HINGE_TRANSFER_DIAGNOSTICS
        bool sendCompleted = false;
#endif
        try
        {
#if HINGE_TRANSFER_DIAGNOSTICS
            phaseStart = Stopwatch.GetTimestamp();
#endif
            deadline.CancelAfter(_sendIdleTimeout);
            await conn.SendJsonAsync(MessageType.FileOffer, offer, transferToken).ConfigureAwait(false);
#if HINGE_TRANSFER_DIAGNOSTICS
            timing.OfferTicks += Stopwatch.GetTimestamp() - phaseStart;
            timing.State = "waiting_accept";
            phaseStart = Stopwatch.GetTimestamp();
#endif

            // Wait for acceptance
            phase = "accept";
            deadline.CancelAfter(_sendIdleTimeout);
            {
                var accept = await acceptTcs.Task.WaitAsync(transferToken).ConfigureAwait(false);
#if HINGE_TRANSFER_DIAGNOSTICS
                timing.AcceptWaitTicks += Stopwatch.GetTimestamp() - phaseStart;
#endif
                if (!accept.Accepted)
                {
                    throw new TransferRejectedException($"手机拒绝接收，{accept.Reason}");
                }

                int fileChunkSize = ProtocolFrame.GetNegotiatedFileChunkSize(
                    FileChunkSize,
                    ProtocolFrame.MaxPayloadSize,
                    conn.PeerInfo?.MaxPayloadSize ?? ProtocolFrame.MaxPayloadSize);

                // Begin chunk stream from accept.Offset
                long offset = Math.Clamp(accept.Offset, 0, fileInfo.Length);
                bytesSent = offset;
                phase = "chunk";
                deadline.CancelAfter(_sendIdleTimeout);
#if HINGE_TRANSFER_DIAGNOSTICS
                timing.StartOffset = offset;
                timing.BytesSent = offset;
                timing.State = "sending";
#endif
                if (string.IsNullOrEmpty(sha256))
                {
                    // Resumed transfers need the complete digest before the
                    // remainder can be verified safely.
                    if (offset > 0)
                    {
#if HINGE_TRANSFER_DIAGNOSTICS
                        phaseStart = Stopwatch.GetTimestamp();
#endif
                        deadline.CancelAfter(Timeout.InfiniteTimeSpan);
                        sha256 = await ComputeSha256Async(filePath, transferToken).ConfigureAwait(false);
                        deadline.CancelAfter(_sendIdleTimeout);
#if HINGE_TRANSFER_DIAGNOSTICS
                        timing.PrehashTicks += Stopwatch.GetTimestamp() - phaseStart;
#endif
                    }
                }

                Guid transferGuid = Guid.Parse(transferId);
                var transferTimer = Stopwatch.StartNew();
                IncrementalHash? streamingHash = string.IsNullOrEmpty(sha256)
                    ? IncrementalHash.CreateHash(HashAlgorithmName.SHA256)
                    : null;
                string? completedStreamingHash = null;
                Action resetSendDeadline = () => deadline.CancelAfter(_sendIdleTimeout);
                using var pipelineCts = CancellationTokenSource.CreateLinkedTokenSource(transferToken);
                var channel = Channel.CreateBounded<PooledFileChunk>(
                    new BoundedChannelOptions(FileReadAheadDepth)
                    {
                        SingleWriter = true,
                        SingleReader = true,
                        FullMode = BoundedChannelFullMode.Wait
                    });

                async Task ProduceChunksAsync()
                {
                    Exception? failure = null;
                    try
                    {
                        await using var fs = new FileStream(
                            filePath,
                            FileMode.Open,
                            FileAccess.Read,
                            FileShare.Read,
                            fileChunkSize,
                            FileOptions.Asynchronous | FileOptions.SequentialScan);
                        if (offset > 0) fs.Seek(offset, SeekOrigin.Begin);

                        uint chunkIndex = 0;
                        long readOffset = offset;
                        while (readOffset < fileInfo.Length)
                        {
                            pipelineCts.Token.ThrowIfCancellationRequested();
                            byte[]? buffer = ArrayPool<byte>.Shared.Rent(fileChunkSize);
                            try
                            {
#if HINGE_TRANSFER_DIAGNOSTICS
                                long readStart = Stopwatch.GetTimestamp();
#endif
                                int bytesRead = await fs.ReadAsync(
                                    buffer.AsMemory(0, fileChunkSize),
                                    pipelineCts.Token).ConfigureAwait(false);
#if HINGE_TRANSFER_DIAGNOSTICS
                                Interlocked.Add(ref timing.ReadTicks,
                                    Stopwatch.GetTimestamp() - readStart);
#endif
                                if (bytesRead == 0) break;

#if HINGE_TRANSFER_DIAGNOSTICS
                                long hashStart = Stopwatch.GetTimestamp();
#endif
                                streamingHash?.AppendData(buffer.AsSpan(0, bytesRead));
#if HINGE_TRANSFER_DIAGNOSTICS
                                Interlocked.Add(ref timing.HashTicks,
                                    Stopwatch.GetTimestamp() - hashStart);
#endif
                                var chunk = new PooledFileChunk(
                                    buffer,
                                    bytesRead,
                                    readOffset,
                                    chunkIndex++);
#if HINGE_TRANSFER_DIAGNOSTICS
                                long queueStart = Stopwatch.GetTimestamp();
#endif
                                await channel.Writer.WriteAsync(chunk, pipelineCts.Token).ConfigureAwait(false);
                                buffer = null;
#if HINGE_TRANSFER_DIAGNOSTICS
                                Interlocked.Add(ref timing.QueueWaitTicks,
                                    Stopwatch.GetTimestamp() - queueStart);
#endif
                                readOffset += bytesRead;
                            }
                            finally
                            {
                                if (buffer != null)
                                {
                                    ArrayPool<byte>.Shared.Return(buffer);
                                }
                            }
                        }
                    }
                    catch (Exception exception)
                    {
                        failure = exception;
                        throw;
                    }
                    finally
                    {
                        channel.Writer.TryComplete(failure);
                    }
                }

                var producerTask = ProduceChunksAsync();
                try
                {
                    await foreach (var chunk in channel.Reader.ReadAllAsync(pipelineCts.Token).ConfigureAwait(false))
                    {
                        try
                        {
                            pipelineCts.Token.ThrowIfCancellationRequested();
                            await conn.SendFileChunkAsync(
                                transferGuid,
                                chunk.ChunkIndex,
                                chunk.Offset,
                                chunk.Buffer.AsMemory(0, chunk.Count),
                                pipelineCts.Token,
#if HINGE_TRANSFER_DIAGNOSTICS
                                timingCallback: timing.AddSend,
#endif
                                writeProgress: resetSendDeadline
                                ).ConfigureAwait(false);
                            bytesSent += chunk.Count;
#if HINGE_TRANSFER_DIAGNOSTICS
                            timing.BytesSent = bytesSent;
                            timing.Checkpoint();
#endif

                            var prog = new TransferProgress
                            {
                                TransferId = transferId,
                                FileName = fileInfo.Name,
                                BytesTransferred = bytesSent,
                                TotalBytes = fileInfo.Length,
                                BytesPerSecond = bytesSent / Math.Max(transferTimer.Elapsed.TotalSeconds, 0.001),
                                State = TransferState.Transferring
                            };
                            progress?.Report(prog);
                            TransferProgressChanged?.Invoke(this, prog);
                        }
                        finally
                        {
                            chunk.Return();
                        }
                    }

                    await producerTask.ConfigureAwait(false);
                }
                catch
                {
                    pipelineCts.Cancel();
                    try { await producerTask.ConfigureAwait(false); } catch { }
                    throw;
                }
                finally
                {
                    pipelineCts.Cancel();
                    channel.Writer.TryComplete();
                    while (channel.Reader.TryRead(out var pendingChunk))
                    {
                        pendingChunk.Return();
                    }
                    if (streamingHash != null)
                    {
                        completedStreamingHash = Convert.ToHexString(
                            streamingHash.GetHashAndReset()).ToLowerInvariant();
                        streamingHash.Dispose();
                    }
                }

                if (string.IsNullOrEmpty(sha256) && completedStreamingHash != null)
                {
                    sha256 = completedStreamingHash;
                }

                // Send FILE_COMPLETE
#if HINGE_TRANSFER_DIAGNOSTICS
                phaseStart = Stopwatch.GetTimestamp();
#endif
                var completeMsg = new FileCompleteMessage
                {
                    TransferId = transferId,
                    Sha256 = sha256,
                    Success = true
                };
                transferToken.ThrowIfCancellationRequested();
                if (saveResult?.Task.IsCompletedSuccessfully == true && !saveResult.Task.Result.Success)
                    throw new TransferRejectedException(saveResult.Task.Result.Error ?? "手机未能写入文件。");
                committing?.Invoke(transferId);
                Volatile.Write(ref awaitingSave, 1);
                phase = "complete";
                await conn.SendJsonAsync(MessageType.FileComplete, completeMsg, transferToken).ConfigureAwait(false);
#if HINGE_TRANSFER_DIAGNOSTICS
                timing.CompleteTicks += Stopwatch.GetTimestamp() - phaseStart;
#endif

                if (saveResult != null)
                {
                    phase = "save_result";
                    deadline.CancelAfter(_sendIdleTimeout);
                    var result = await saveResult.Task.WaitAsync(transferToken).ConfigureAwait(false);
                    if (!result.Success)
                        throw new TransferRejectedException(string.IsNullOrWhiteSpace(result.Error) ? "手机未能保存文件。" : result.Error);
                }

                var finalProg = new TransferProgress
                {
                    TransferId = transferId,
                    FileName = fileInfo.Name,
                    BytesTransferred = fileInfo.Length,
                    TotalBytes = fileInfo.Length,
                    BytesPerSecond = fileInfo.Length / Math.Max(transferTimer.Elapsed.TotalSeconds, 0.001),
                    State = TransferState.Completed
                };
                progress?.Report(finalProg);
                TransferProgressChanged?.Invoke(this, finalProg);

#if HINGE_TRANSFER_DIAGNOSTICS
                sendCompleted = true;
#endif
                return transferId;
            }
        }
        catch (Exception error) when (error is OperationCanceledException or IOException or ObjectDisposedException)
        {
            var disconnected = conn.DisconnectedToken.IsCancellationRequested;
            var timedOut = deadline.IsCancellationRequested && !cts.IsCancellationRequested;
            _log?.Invoke($"file_send_interrupted transferId={transferId} phase={phase} " +
                $"bytes={bytesSent} size={fileInfo.Length} disconnected={disconnected} " +
                $"timeout={timedOut} cancelled={cts.IsCancellationRequested} error={error.GetType().Name}");
            if (phase is "complete" or "save_result")
            {
                if (phase == "complete") conn.Dispose();
                throw new TransferUnconfirmedException("未收到手机保存确认，请查看手机传输记录。", error);
            }
            if (cts.IsCancellationRequested || timedOut || disconnected) conn.Dispose();
            cts.Token.ThrowIfCancellationRequested();
            if (bytesSent == 0 && phase != "complete" && (timedOut || disconnected))
                throw new FileTransferStartException("局域网连接在开始发送文件时中断或超时。", error);
            if (timedOut) throw new TimeoutException("文件发送长时间没有进展，连接已关闭。", error);
            throw;
        }
        finally
        {
#if HINGE_TRANSFER_DIAGNOSTICS
            timing.State = sendCompleted ? "completed" :
                cts.IsCancellationRequested ? "cancelled" : "interrupted";
            timing.Write("final");
#endif
            conn.FrameReceived -= OnFrame;
            _cancellations.TryRemove(transferId, out _);
            Interlocked.Decrement(ref _activeSends);
            ScheduleMemoryTrimIfIdle(Math.Max(bytesSent, fileInfo.Length));
        }
    }

    public async Task HandleIncomingFrameAsync(SessionConnection conn, ProtocolFrame frame)
    {
        await _incomingFrameGate.WaitAsync();
        try
        {
            if (frame.Type == MessageType.TextMessage)
            {
                string json = Encoding.UTF8.GetString(frame.PayloadSpan);
                var textMsg = JsonSerializer.Deserialize<TextTransferMessage>(json);
                if (textMsg != null)
                {
                    TextReceived?.Invoke(this, textMsg);
                }
            }
            else if (frame.Type == MessageType.FileOffer)
            {
                string json = Encoding.UTF8.GetString(frame.PayloadSpan);
                var offer = JsonSerializer.Deserialize<FileOfferMessage>(json);
                if (offer != null)
                {
                    await HandleFileOfferAsync(conn, offer);
                }
            }
            else if (frame.Type == MessageType.FileChunk)
            {
                await HandleFileChunkAsync(conn, frame.PayloadMemory);
            }
            else if (frame.Type == MessageType.FileComplete)
            {
                string json = Encoding.UTF8.GetString(frame.PayloadSpan);
                var complete = JsonSerializer.Deserialize<FileCompleteMessage>(json);
                if (complete != null)
                {
                    await HandleFileCompleteAsync(conn, complete);
                }
            }
        }
        catch (Exception exception)
        {
            await HandleIncomingFrameFailureAsync(conn, frame, exception);
        }
        finally
        {
            _incomingFrameGate.Release();
        }
    }

    private async Task HandleFileOfferAsync(SessionConnection conn, FileOfferMessage offer)
    {
        if (offer.FileSize < 0 || !Guid.TryParseExact(offer.TransferId, "D", out _))
            throw new InvalidOperationException("文件信息无效。");
        if (_incomingTransfers.TryGetValue(offer.TransferId, out var existing))
        {
            if (!ReferenceEquals(existing.Owner, conn) &&
                string.Equals(existing.DeviceId, conn.RemoteDeviceId, StringComparison.OrdinalIgnoreCase))
            {
                // Same device reconnected on a faster link (e.g. 2.4G -> 5G Wi-Fi) before the old
                // socket's disconnect callback finished. Flush and release the old handle while
                // keeping the .part file so this offer resumes immediately from the saved offset.
                _incomingTransfers.TryRemove(offer.TransferId, out _);
                existing.OnDisconnect.Unregister();
                try { if (existing.FileStream != null) { await existing.FileStream.FlushAsync(); await existing.FileStream.DisposeAsync(); } } catch { }
                existing.FileStream = null;
                try { existing.Hash?.Dispose(); } catch { }
                existing.Hash = null;
            }
            else
            {
                throw new InvalidOperationException("此文件正在接收，请等待当前传输完成。");
            }
        }
        CancelPendingMemoryTrim();
        // Sanitize filename to prevent directory traversal and invalid Windows paths.
        string safeName = SanitizeFileName(offer.FileName);
        if (string.IsNullOrWhiteSpace(safeName))
        {
            throw new InvalidOperationException("收到的文件名无效。");
        }

        var deviceId = conn.RemoteDeviceId ?? string.Empty;
        var directory = (_incomingDirectories.TryRemove(deviceId + "\n" + safeName, out var registeredDirectory) ||
            _incomingDirectories.TryRemove("\n" + safeName, out registeredDirectory))
            ? registeredDirectory
            : _downloadDirectory;
        Directory.CreateDirectory(directory);
        string finalPath = Path.Combine(directory, safeName);
        string transferSuffix = SanitizeTransferId(offer.TransferId);
        string tempPath = Path.Combine(
            directory,
            $".hinge-{transferSuffix}.part");

        long existingBytes = 0;
        if (File.Exists(tempPath))
        {
            existingBytes = new FileInfo(tempPath).Length;
            if (existingBytes > offer.FileSize)
            {
                // Invalidate partial file if larger than target
                File.Delete(tempPath);
                existingBytes = 0;
            }
        }

        var stream = new FileStream(tempPath, FileMode.OpenOrCreate, FileAccess.Write, FileShare.ReadWrite);
        if (existingBytes > 0)
        {
            stream.Seek(existingBytes, SeekOrigin.Begin);
        }

        var context = new IncomingFileContext
        {
            Owner = conn,
            DeviceId = deviceId,
            Offer = offer,
            TempFilePath = tempPath,
            FinalFilePath = finalPath,
            FileStream = stream,
            BytesReceived = existingBytes,
            // A new transfer can be verified incrementally as chunks arrive.
            // Resumed partial files keep the conservative full-file fallback
            // because the existing prefix has not been fed into this digest.
            Hash = existingBytes == 0
                ? IncrementalHash.CreateHash(HashAlgorithmName.SHA256)
                : null
        };
        _incomingTransfers[offer.TransferId] = context;
        context.OnDisconnect = conn.DisconnectedToken.Register(() => _ = PauseIncomingAsync(context));

        var accept = new FileAcceptMessage
        {
            TransferId = offer.TransferId,
            Accepted = true,
            Offset = existingBytes
        };
        await conn.SendJsonAsync(MessageType.FileAccept, accept);
    }

    // Release the write handle on disconnect. Keep the partial file so the same queued task can resume.
    private async Task PauseIncomingAsync(IncomingFileContext context)
    {
        try
        {
            await _incomingFrameGate.WaitAsync().ConfigureAwait(false);
            try
            {
                var id = context.Offer.TransferId;
                if (!_incomingTransfers.TryGetValue(id, out var current) || current != context) return;
                _incomingTransfers.TryRemove(id, out _);
                context.FileStream?.Dispose();
                context.Hash?.Dispose();
                ReportTransferFailure(context, "连接中断，文件未保存。", id);
            }
            finally { _incomingFrameGate.Release(); }
        }
        catch (ObjectDisposedException) { }
        catch (Exception ex) { _log?.Invoke($"file_pause_failed error={ex.GetType().Name}"); }
    }

    private static (string TransferId, long ChunkOffset) ReadChunkHeader(ReadOnlySpan<byte> header) =>
        (ProtocolUuid.ReadNetworkBytes(header[..16]).ToString(),
         BinaryPrimitives.ReadInt64BigEndian(header.Slice(20, 8)));

    private async Task HandleFileChunkAsync(SessionConnection conn, ReadOnlyMemory<byte> payload)
    {
        if (payload.Length < ProtocolFrame.FileChunkMetadataSize) return;

        var (transferIdStr, chunkOffset) = ReadChunkHeader(payload.Span);
        if (!_incomingTransfers.TryGetValue(transferIdStr, out var context) || context.Owner != conn || context.FileStream == null)
        {
            return;
        }

        int dataLength = payload.Length - ProtocolFrame.FileChunkMetadataSize;

        if (chunkOffset < 0 || chunkOffset > context.Offer.FileSize - dataLength)
            throw new InvalidDataException("文件分块超出声明的文件大小。");
        if (context.FileStream.Position != chunkOffset)
        {
            context.FileStream.Seek(chunkOffset, SeekOrigin.Begin);
            context.HashIsContiguous = false;
        }

        var dataMemory = payload.Slice(ProtocolFrame.FileChunkMetadataSize, dataLength);
        await context.FileStream.WriteAsync(dataMemory);
        if (context.Hash != null && context.HashIsContiguous)
        {
            context.Hash.AppendData(dataMemory.Span);
        }
        context.BytesReceived += dataLength;

        var prog = new TransferProgress
        {
            TransferId = transferIdStr,
            FileName = context.Offer.FileName,
            BytesTransferred = context.BytesReceived,
            TotalBytes = context.Offer.FileSize,
            BytesPerSecond = context.BytesReceived / Math.Max(context.Timer.Elapsed.TotalSeconds, 0.001),
            State = TransferState.Transferring
        };
        TransferProgressChanged?.Invoke(this, prog);
    }

    private async Task HandleFileCompleteAsync(SessionConnection conn, FileCompleteMessage complete)
    {
        if (!_incomingTransfers.TryGetValue(complete.TransferId, out var context) || context.Owner != conn ||
            context.FileStream == null || !_incomingTransfers.TryRemove(complete.TransferId, out _))
        {
            return;
        }

        context.OnDisconnect.Unregister();
        bool published = false;
        try
        {
            await context.FileStream.FlushAsync();
            await context.FileStream.DisposeAsync();
            context.FileStream = null;

            // Verify SHA-256 without reading the completed file a second time
            // when chunks arrived contiguously. Resumed or out-of-order files
            // retain the full-file fallback for correctness.
            string localHash;
            if (context.Hash != null && context.HashIsContiguous)
            {
                localHash = Convert.ToHexString(context.Hash.GetHashAndReset()).ToLowerInvariant();
            }
            else
            {
                localHash = await ComputeSha256Async(context.TempFilePath, CancellationToken.None);
            }
            context.Hash?.Dispose();
            context.Hash = null;
            string expectedHash = string.IsNullOrWhiteSpace(complete.Sha256)
                ? context.Offer.Sha256
                : complete.Sha256;
            if (complete.Success && context.BytesReceived == context.Offer.FileSize &&
                new FileInfo(context.TempFilePath).Length == context.Offer.FileSize && !string.IsNullOrWhiteSpace(expectedHash) &&
                string.Equals(localHash, expectedHash, StringComparison.OrdinalIgnoreCase))
            {
                context.FinalFilePath = IncomingFiles.Publish(context.TempFilePath, context.FinalFilePath);
                published = true;

                var prog = new TransferProgress
                {
                    TransferId = complete.TransferId,
                    FileName = context.Offer.FileName,
                    BytesTransferred = context.Offer.FileSize,
                    TotalBytes = context.Offer.FileSize,
                    BytesPerSecond = context.Offer.FileSize / Math.Max(context.Timer.Elapsed.TotalSeconds, 0.001),
                    State = TransferState.Completed
                };
                TransferProgressChanged?.Invoke(this, prog);
                FileReceived?.Invoke(this, context.FinalFilePath);
                FileReceivedFromDevice?.Invoke(this, new FileReceipt(context.DeviceId, context.FinalFilePath, complete.TransferId)
                {
                    OfferedName = context.Offer.FileName,
                    BatchId = context.Offer.BatchId
                });
            }
            else
            {
                DeleteFileIfExists(context.TempFilePath);
                ReportTransferFailure(
                    context,
                    "文件校验失败，已丢弃不完整文件。",
                    complete.TransferId);
            }
        }
        catch (Exception exception)
        {
            context.FileStream?.Dispose();
            context.FileStream = null;
            context.Hash?.Dispose();
            context.Hash = null;
            DeleteFileIfExists(context.TempFilePath);
            if (!published) ReportTransferFailure(context, exception.Message, complete.TransferId);
        }
        finally
        {
            // Failure to return a receipt must not invalidate an already published file.
            await SendSaveResultAsync(conn, context, published);
            ScheduleMemoryTrimIfIdle(context.BytesReceived);
        }
    }

    private async Task SendSaveResultAsync(SessionConnection conn, IncomingFileContext context, bool published)
    {
        if (!context.Offer.RequireSaveResult) return;
        try
        {
            await conn.SendJsonAsync(MessageType.FileSaveResult, new FileSaveResultMessage
            {
                TransferId = context.Offer.TransferId, Success = published,
                Error = published ? null : "电脑未能校验或保存文件"
            }, conn.DisconnectedToken);
        }
        catch (Exception ex) { _log?.Invoke($"file_receipt_failed error={ex.GetType().Name}"); }
    }

    private async Task HandleIncomingFrameFailureAsync(
        SessionConnection conn,
        ProtocolFrame frame,
        Exception exception)
    {
        if (frame.Type == MessageType.FileOffer)
        {
            try
            {
                var offer = JsonSerializer.Deserialize<FileOfferMessage>(
                    Encoding.UTF8.GetString(frame.PayloadSpan));
                if (offer != null)
                {
                    await conn.SendJsonAsync(
                        MessageType.FileAccept,
                        new FileAcceptMessage
                        {
                            TransferId = offer.TransferId,
                            Accepted = false,
                            Reason = exception.Message
                        });
                }
            }
            catch
            {
                // The peer may already have disconnected; there is nothing else
                // to do, but this must never escape the network callback.
            }
        }
        else if (frame.Type == MessageType.FileChunk && frame.PayloadLength >= 16)
        {
            var transferId = ProtocolUuid.ReadNetworkBytes(frame.PayloadSpan[..16]).ToString();
            await DiscardIncomingTransferAsync(conn, transferId, exception.Message);
        }
        else if (frame.Type == MessageType.FileComplete)
        {
            try
            {
                var complete = JsonSerializer.Deserialize<FileCompleteMessage>(
                    Encoding.UTF8.GetString(frame.PayloadSpan));
                if (complete != null)
                {
                    await DiscardIncomingTransferAsync(conn, complete.TransferId, exception.Message);
                }
            }
            catch
            {
                // Ignore malformed completion frames.
            }
        }
    }

    private async Task DiscardIncomingTransferAsync(SessionConnection conn, string transferId, string error)
    {
        if (!_incomingTransfers.TryGetValue(transferId, out var context) || context.Owner != conn ||
            !_incomingTransfers.TryRemove(transferId, out _)) return;
        context.OnDisconnect.Unregister();
        context.FileStream?.Dispose();
        context.FileStream = null;
        context.Hash?.Dispose();
        context.Hash = null;
        DeleteFileIfExists(context.TempFilePath);
        ReportTransferFailure(context, error, transferId);
        await SendSaveResultAsync(conn, context, false);
    }

    private void ReportTransferFailure(
        IncomingFileContext context,
        string error,
        string transferId)
    {
        var prog = new TransferProgress
        {
            TransferId = transferId,
            FileName = context.Offer.FileName,
            BytesTransferred = 0,
            TotalBytes = context.Offer.FileSize,
            State = TransferState.Failed
        };
        try { TransferProgressChanged?.Invoke(this, prog); } catch { }
        try
        {
            TransferFailed?.Invoke(this, new TransferFailure
            {
                TransferId = transferId,
                FileName = context.Offer.FileName,
                DeviceId = context.DeviceId,
                BatchId = context.Offer.BatchId,
                Error = error
            });
        }
        catch { }
    }

    private static string SanitizeFileName(string? fileName)
    {
        var value = Path.GetFileName(fileName?.Trim() ?? string.Empty);
        if (string.IsNullOrWhiteSpace(value) || value is "." or "..") return string.Empty;

        var invalid = Path.GetInvalidFileNameChars();
        var builder = new StringBuilder(value.Length);
        foreach (var character in value)
        {
            builder.Append(invalid.Contains(character) ? '_' : character);
        }

        value = builder.ToString().Trim().TrimEnd('.');
        if (value.Length > 180) value = value[..180].TrimEnd('.', ' ');
        return value;
    }

    private static string SanitizeTransferId(string? transferId)
    {
        var value = new string((transferId ?? string.Empty).Where(char.IsLetterOrDigit).ToArray());
        if (value.Length == 0) value = Guid.NewGuid().ToString("N");
        return value.Length > 32 ? value[..32] : value;
    }

    private static void DeleteFileIfExists(string path)
    {
        try
        {
            if (File.Exists(path)) File.Delete(path);
        }
        catch { }
    }

    public void CancelTransfer(string transferId)
    {
        if (_cancellations.TryRemove(transferId, out var cts))
        {
            cts.Cancel();
        }
    }

    private static string NormalizeDestinationPath(string? destinationPath)
    {
        var value = destinationPath?.Trim() ?? string.Empty;
        if (value.Length == 0) return string.Empty;

        // The receiver interprets this as a path below shared storage. Keep
        // the protocol value portable and reject traversal instead of ever
        // sending an absolute Windows path to the phone.
        value = value.Replace('\\', '/').Trim('/');
        var parts = value.Split('/', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length == 0 || parts.Any(part => part is "." or ".." || part.Contains(':')))
        {
            throw new ArgumentException("目标保存目录无效。", nameof(destinationPath));
        }

        return string.Join('/', parts);
    }

    public static async Task<string> ComputeSha256Async(string filePath, CancellationToken token)
    {
        using var sha = SHA256.Create();
        using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read);
        byte[] hash = await sha.ComputeHashAsync(fs, token);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    private void CancelPendingMemoryTrim()
    {
        CancellationTokenSource? previous;
        lock (_trimLock)
        {
            previous = _trimCts;
            _trimCts = null;
        }
        if (previous != null)
        {
            try { previous.Cancel(); } catch { }
            previous.Dispose();
        }
    }

    private void ScheduleMemoryTrimIfIdle(long completedBytes)
    {
        if (completedBytes > 0)
        {
            Interlocked.Add(ref _pendingReclaimBytes, completedBytes);
        }
        if (Volatile.Read(ref _disposed) != 0 ||
            Volatile.Read(ref _activeSends) > 0 ||
            !_incomingTransfers.IsEmpty ||
            Interlocked.Read(ref _pendingReclaimBytes) < MemoryTrimThresholdBytes)
        {
            return;
        }

        CancellationTokenSource cts;
        lock (_trimLock)
        {
            if (Volatile.Read(ref _disposed) != 0) return;
            _trimCts?.Cancel();
            _trimCts?.Dispose();
            cts = new CancellationTokenSource();
            _trimCts = cts;
        }

        var token = cts.Token;
        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(TimeSpan.FromSeconds(2), token).ConfigureAwait(false);
                if (token.IsCancellationRequested ||
                    Volatile.Read(ref _disposed) != 0 ||
                    Volatile.Read(ref _activeSends) > 0 ||
                    !_incomingTransfers.IsEmpty)
                {
                    return;
                }
                Interlocked.Exchange(ref _pendingReclaimBytes, 0);
                GCSettings.LargeObjectHeapCompactionMode = GCLargeObjectHeapCompactionMode.CompactOnce;
                GC.Collect(GC.MaxGeneration, GCCollectionMode.Aggressive, blocking: false, compacting: true);
            }
            catch (OperationCanceledException) { }
            catch { }
        }, CancellationToken.None);
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        CancelPendingMemoryTrim();
        foreach (var ctx in _incomingTransfers.Values)
        {
            ctx.OnDisconnect.Unregister();
            try { ctx.FileStream?.Dispose(); } catch { }
            try { ctx.Hash?.Dispose(); } catch { }
        }
        _incomingTransfers.Clear();
        _incomingDirectories.Clear();
        _incomingFrameGate.Dispose();
    }

    private sealed class IncomingDirectoryRegistration : IDisposable
    {
        private Action? _release;

        public IncomingDirectoryRegistration(Action release) => _release = release;

        public void Dispose() => Interlocked.Exchange(ref _release, null)?.Invoke();
    }
}
