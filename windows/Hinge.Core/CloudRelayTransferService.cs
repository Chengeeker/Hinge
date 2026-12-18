using System.Net;
using System.Security.Cryptography;
using System.Text.Json;

namespace Hinge.Core;

public sealed class CloudRelayTransferService
{
    private readonly CloudRelayClient _client;
    private readonly string _directory;
    private static readonly System.Collections.Concurrent.ConcurrentDictionary<string, byte> ActiveSends =
        new(StringComparer.OrdinalIgnoreCase);

    public CloudRelayTransferService(CloudRelayClient client, string? stateDirectory = null)
    {
        _client = client;
        _directory = stateDirectory ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Hinge", "cloud-relay");
    }

    private sealed record Upload(CloudRelayManifest Manifest, string? UploadId = null,
        CloudRelayUploadedPart[]? CompleteParts = null, string[]? PendingIds = null);

    private sealed record Download(string ManifestHash, Guid TemporaryId, string? Destination = null, bool Saved = false);

    private static string Digest(params string[] fields) =>
        Convert.ToHexString(SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(fields)));

    private static T? Load<T>(string path) where T : class
    {
        if (!File.Exists(path)) return null;
        try { return JsonSerializer.Deserialize<T>(File.ReadAllBytes(path)); }
        catch (JsonException) { return null; }
    }

    private static void Save<T>(string path, T value)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        using (var file = new FileStream(path + ".new", FileMode.Create, FileAccess.Write, FileShare.None))
        {
            JsonSerializer.Serialize(file, value);
            file.Flush(flushToDisk: true);
        }
        File.Move(path + ".new", path, overwrite: true);
    }

    public async Task<string> SendFileAsync(
        CloudRelaySettings settings, string localHingeDeviceId, string peerHingeDeviceId, string filePath,
        string? fileName = null, string? mimeType = null, IProgress<TransferProgress>? progress = null,
        CancellationToken cancellationToken = default) =>
        (await SendWithStatusAsync(settings, localHingeDeviceId, peerHingeDeviceId, filePath,
            fileName, mimeType, progress, cancellationToken).ConfigureAwait(false)).TransferId;

    public async Task<CloudRelaySendResult> SendWithStatusAsync(
        CloudRelaySettings settings, string localHingeDeviceId, string peerHingeDeviceId, string filePath,
        string? fileName = null, string? mimeType = null, IProgress<TransferProgress>? progress = null,
        CancellationToken cancellationToken = default, string? pendingId = null)
    {
        if (!settings.IsConfigured) throw new InvalidOperationException("Cloud Relay 尚未配置。");
        var sender = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        var receiver = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, peerHingeDeviceId);
        var info = new FileInfo(filePath);
        var statePath = Path.Combine(_directory, "send-" +
            Digest(settings.Endpoint.TrimEnd('/'), sender, receiver, info.FullName) + ".json");
        if (!ActiveSends.TryAdd(statePath, 0)) throw new IOException("此文件正在向同一设备发送。");
        try
        {
            return await SendCoreAsync(settings, localHingeDeviceId, peerHingeDeviceId, info, sender, receiver,
                statePath, fileName, mimeType, progress, cancellationToken, pendingId).ConfigureAwait(false);
        }
        finally { ActiveSends.TryRemove(statePath, out _); }
    }

    private async Task<CloudRelaySendResult> SendCoreAsync(
        CloudRelaySettings settings, string localHingeDeviceId, string peerHingeDeviceId, FileInfo info,
        string sender, string receiver, string statePath, string? fileName, string? mimeType,
        IProgress<TransferProgress>? progress, CancellationToken cancellationToken, string? pendingId)
    {
        // Hold a single read-only handle for both passes. The first pass binds the complete file
        // and each part to the bytes we intend to encrypt, including same-size, same-mtime edits.
        await using var input = new FileStream(info.FullName, FileMode.Open, FileAccess.Read, FileShare.Read,
            128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
        long length = input.Length;
        int count = CloudRelayConstants.GetPartCount(length);
        byte[] buffer = new byte[(int)Math.Min(length, CloudRelayConstants.PartSize)];
        var hashes = new byte[count][];
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        for (int i = 0; i < count; i++)
        {
            int size = PartLength(length, i);
            await input.ReadExactlyAsync(buffer.AsMemory(0, size), cancellationToken).ConfigureAwait(false);
            hash.AppendData(buffer, 0, size);
            hashes[i] = SHA256.HashData(buffer.AsSpan(0, size));
        }
        var metadata = new CloudRelayFileMetadata
        {
            FileName = string.IsNullOrWhiteSpace(fileName) ? info.Name : Path.GetFileName(fileName),
            MimeType = string.IsNullOrWhiteSpace(mimeType) ? "application/octet-stream" : mimeType,
            FileSize = length,
            ModifiedTime = new DateTimeOffset(info.LastWriteTimeUtc).ToUnixTimeSeconds(),
            Sha256 = Convert.ToHexString(hash.GetHashAndReset()).ToLowerInvariant()
        };

        var health = await _client.GetHealthAsync(settings.Endpoint, cancellationToken).ConfigureAwait(false);
        long now = health.ServerTime ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        long expiry = now + Math.Min(health.MaxTtlHours ?? CloudRelayConstants.DefaultTtlHours,
            CloudRelayConstants.DefaultTtlHours) * 3600L - (health.ServerTime == null ? 300 : 0);
        var upload = Load<Upload>(statePath);
        if (upload?.Manifest is not { } existing || existing.SenderRelayDeviceId != sender ||
            existing.ReceiverRelayDeviceId != receiver || existing.PartCount != count ||
            existing.ExpiresAt <= now || (existing.ExpiresAt > expiry && upload.CompleteParts == null) ||
            !SameSource(existing, settings.RelayEncryptionKey, metadata))
        {
            var id = Guid.NewGuid().ToString();
            var key = CloudRelayCrypto.DeriveTransferKey(settings.RelayEncryptionKey, id, sender, receiver);
            try
            {
                var encrypted = CloudRelayCrypto.EncryptMetadata(metadata, key, id, sender, receiver);
                upload = new Upload(new CloudRelayManifest
                {
                    TransferId = id,
                    SenderRelayDeviceId = sender,
                    ReceiverRelayDeviceId = receiver,
                    CreatedAt = now,
                    ExpiresAt = expiry,
                    PartSize = CloudRelayConstants.PartSize,
                    PartCount = count,
                    CiphertextSize = length + (long)count * CloudRelayConstants.GcmTagSize,
                    MetadataCiphertext = encrypted.Ciphertext,
                    MetadataNonce = encrypted.Nonce,
                    MetadataTag = encrypted.Tag
                }, PendingIds: string.IsNullOrEmpty(pendingId) ? [] : [pendingId]);
                Save(statePath, upload);
            }
            finally { CryptographicOperations.ZeroMemory(key); }
        }

        // Only batches that actually use this verified checkpoint can settle one another.
        // A separate LAN queue entry for the same device and path is unrelated.
        var pendingIds = upload.PendingIds ?? [];
        if (!string.IsNullOrEmpty(pendingId) && !pendingIds.Contains(pendingId))
        {
            upload = upload with { PendingIds = [.. pendingIds, pendingId] };
            Save(statePath, upload);
        }
        var manifest = upload.Manifest;
        var transferId = manifest.TransferId;
        void Report(long bytes, TransferState stage) => progress?.Report(new TransferProgress
        {
            TransferId = transferId, FileName = metadata.FileName, BytesTransferred = bytes,
            TotalBytes = length, State = stage
        });

        // Once /complete may have reached R2, replay exactly that request before trying /transfers.
        // A committed upload is no longer present in the multipart namespace.
        if (upload.CompleteParts == null)
        {
            var session = await _client.CreateTransferAsync(settings, localHingeDeviceId, peerHingeDeviceId,
                transferId, count, manifest.ExpiresAt, cancellationToken).ConfigureAwait(false);
            if (session.CreatedAt.HasValue) manifest = manifest with { CreatedAt = session.CreatedAt.Value };
            var previous = session.UploadedParts?.ToDictionary(part => part.PartNumber) ?? [];
            var parts = new CloudRelayUploadedPart[count];
            byte[] key = CloudRelayCrypto.DeriveTransferKey(settings.RelayEncryptionKey, transferId, sender, receiver);
            try
            {
                for (int i = 0; i < count; i++)
                {
                    cancellationToken.ThrowIfCancellationRequested();
                    int size = PartLength(length, i);
                    if (previous.TryGetValue(i + 1, out var cached))
                    {
                        parts[i] = cached;
                    }
                    else
                    {
                        input.Position = (long)i * CloudRelayConstants.PartSize;
                        await input.ReadExactlyAsync(buffer.AsMemory(0, size), cancellationToken).ConfigureAwait(false);
                        if (input.Length != length || !CryptographicOperations.FixedTimeEquals(
                            hashes[i], SHA256.HashData(buffer.AsSpan(0, size))))
                            throw new IOException("文件在发送中发生变化，请重新选择文件发送。");
                        byte[] encrypted = CloudRelayCrypto.EncryptPart(buffer.AsSpan(0, size), key, transferId,
                            sender, receiver, i + 1);
                        parts[i] = await _client.UploadPartAsync(settings, localHingeDeviceId, transferId,
                            session.UploadId, i + 1, encrypted, cancellationToken).ConfigureAwait(false);
                    }
                    Report((long)i * CloudRelayConstants.PartSize + size, TransferState.Transferring);
                }
            }
            finally { CryptographicOperations.ZeroMemory(key); }
            upload = upload with { Manifest = manifest, UploadId = session.UploadId, CompleteParts = parts };
            Save(statePath, upload);
        }
        bool delivered;
        try
        {
            delivered = await _client.CompleteTransferAsync(settings, localHingeDeviceId, manifest,
                upload.UploadId!, upload.CompleteParts!, cancellationToken).ConfigureAwait(false);
        }
        catch (CloudRelayException ex) when (ex.StatusCode is HttpStatusCode.NotFound or HttpStatusCode.Gone)
        {
            File.Delete(statePath);
            throw;
        }
        File.Delete(statePath);
        Report(length, delivered ? TransferState.Completed : TransferState.AwaitingPickup);
        return new CloudRelaySendResult(transferId, delivered)
        {
            ResumedPendingIds = pendingIds.Where(id => id != pendingId).ToArray()
        };
    }

    private static bool SameSource(CloudRelayManifest manifest, string key, CloudRelayFileMetadata source)
    {
        try { return CloudRelayCrypto.DecryptMetadata(manifest, key) == source; }
        catch (Exception ex) when (ex is FormatException or CryptographicException or ArgumentException or JsonException)
        {
            return false;
        }
    }

    private static int PartLength(long length, int index) =>
        (int)Math.Min(CloudRelayConstants.PartSize, length - (long)index * CloudRelayConstants.PartSize);

    public async Task<IReadOnlyList<CloudRelayReceiveResult>> ReceiveInboxAsync(
        CloudRelaySettings settings, string localHingeDeviceId, string downloadDirectory,
        IProgress<TransferProgress>? progress = null, CancellationToken cancellationToken = default,
        IReadOnlySet<string>? allowedSenderRelayDeviceIds = null, Action<Exception>? onFailure = null)
    {
        var receiver = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        var received = new List<CloudRelayReceiveResult>();
        var manifests = await _client.GetInboxAsync(settings, localHingeDeviceId, cancellationToken).ConfigureAwait(false);
        foreach (var manifest in manifests.DistinctBy(item => item.TransferId))
        {
            cancellationToken.ThrowIfCancellationRequested();
            if (manifest.ReceiverRelayDeviceId != receiver || !Guid.TryParseExact(manifest.TransferId, "D", out _) ||
                manifest.Version != 1 || manifest.PartSize != CloudRelayConstants.PartSize ||
                manifest.Encryption != "AES-256-GCM" || string.IsNullOrEmpty(manifest.SenderRelayDeviceId) ||
                (allowedSenderRelayDeviceIds != null && !allowedSenderRelayDeviceIds.Contains(manifest.SenderRelayDeviceId)))
                continue;
            try
            {
                var statePath = Path.Combine(_directory, "receive-" + Digest(settings.Endpoint.TrimEnd('/'),
                    receiver, manifest.TransferId) + ".json");
                string signature = Digest(JsonSerializer.Serialize(manifest));
                var state = Load<Download>(statePath);
                if (state != null && state.ManifestHash != signature)
                    throw new InvalidDataException("已接收的中继任务信息发生变化。");
                if (state?.Saved != true)
                {
                    var item = await DownloadAsync(settings, localHingeDeviceId, manifest, statePath,
                        state ?? new Download(signature, Guid.NewGuid()), downloadDirectory, progress,
                        cancellationToken).ConfigureAwait(false);
                    received.Add(item);
                }

                // Persisted after the move, before the ACK. A failed ACK leaves only a confirmation
                // to retry, even if the user subsequently moves the file or changes download folders.
                await _client.AcknowledgeAsync(settings, localHingeDeviceId, manifest.TransferId,
                    cancellationToken).ConfigureAwait(false);
                File.Delete(statePath);
            }
            catch (Exception ex) when (!cancellationToken.IsCancellationRequested)
            {
                onFailure?.Invoke(ex);
                if (ex is HttpRequestException or OperationCanceledException or CloudRelayException { ShouldPausePolling: true })
                    break;
                // Invalid metadata, corrupted ciphertext or a missing part affects only this item.
            }
        }
        return received;
    }

    private async Task<CloudRelayReceiveResult> DownloadAsync(
        CloudRelaySettings settings, string localId, CloudRelayManifest manifest, string statePath,
        Download state, string directory, IProgress<TransferProgress>? progress, CancellationToken token)
    {
        string id = manifest.TransferId;
        var metadata = CloudRelayCrypto.DecryptMetadata(manifest, settings.RelayEncryptionKey);
        if (manifest.PartCount != CloudRelayConstants.GetPartCount(metadata.FileSize) ||
            manifest.CiphertextSize != metadata.FileSize + (long)manifest.PartCount * CloudRelayConstants.GcmTagSize ||
            metadata.Sha256?.Length != 64)
            throw new InvalidDataException("中继文件信息不一致。");
        byte[] expected = Convert.FromHexString(metadata.Sha256);
        string name = Path.GetFileName(metadata.FileName)?.TrimEnd(' ', '.') ?? "";
        if (string.IsNullOrWhiteSpace(name) || name.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0)
            name = $"Hinge-{id}.bin";
        Directory.CreateDirectory(directory);
        string partial = Path.Combine(directory, $".hinge-{state.TemporaryId:N}.part");
        string? target = state.Destination;
        if (target == null || File.Exists(partial) || !await MatchesAsync(target, metadata.FileSize, expected, token).ConfigureAwait(false))
        {
            if (!File.Exists(statePath)) Save(statePath, state);
            var key = CloudRelayCrypto.DeriveTransferKey(settings.RelayEncryptionKey, id,
                manifest.SenderRelayDeviceId, manifest.ReceiverRelayDeviceId);
            try
            {
                await using var output = new FileStream(partial, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None,
                    128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
                if (output.Length > metadata.FileSize) output.SetLength(0);
                // Only whole authenticated chunks are reusable. Always verify the complete file before publishing.
                int done = output.Length == metadata.FileSize && output.Length > 0
                    ? manifest.PartCount : (int)(output.Length / CloudRelayConstants.PartSize);
                if (done < manifest.PartCount) output.SetLength((long)done * CloudRelayConstants.PartSize);
                output.Position = output.Length;
                for (int i = done; i < manifest.PartCount; i++)
                {
                    var bytes = await _client.DownloadPartAsync(settings, localId, id, i + 1, token).ConfigureAwait(false);
                    var plain = CloudRelayCrypto.DecryptPart(bytes, key, id, manifest.SenderRelayDeviceId,
                        manifest.ReceiverRelayDeviceId, i + 1, PartLength(metadata.FileSize, i));
                    await output.WriteAsync(plain, token).ConfigureAwait(false);
                    progress?.Report(new TransferProgress
                    {
                        TransferId = id, FileName = name, BytesTransferred = output.Length,
                        TotalBytes = metadata.FileSize, State = TransferState.Transferring
                    });
                }
                output.Position = 0;
                var digest = await SHA256.HashDataAsync(output, token).ConfigureAwait(false);
                if (output.Length != metadata.FileSize || !CryptographicOperations.FixedTimeEquals(digest, expected))
                {
                    output.SetLength(0);
                    throw new CryptographicException("中继文件 SHA-256 校验失败。");
                }
                output.Flush(flushToDisk: true);
            }
            finally { CryptographicOperations.ZeroMemory(key); }
            target = UniquePath(directory, name);
            state = state with { Destination = target };
            Save(statePath, state);
            File.Move(partial, target);
        }
        // Destination is journaled before rename so a crash between rename and commit can be recovered.
        Save(statePath, state with { Saved = true });
        progress?.Report(new TransferProgress
        {
            TransferId = id, FileName = name, BytesTransferred = metadata.FileSize,
            TotalBytes = metadata.FileSize, State = TransferState.Completed
        });
        return new CloudRelayReceiveResult(id, manifest.SenderRelayDeviceId, target, name, metadata.FileSize);
    }

    private static async Task<bool> MatchesAsync(string path, long length, byte[] expected, CancellationToken token)
    {
        if (!File.Exists(path)) return false;
        await using var file = File.OpenRead(path);
        return file.Length == length &&
            CryptographicOperations.FixedTimeEquals(await SHA256.HashDataAsync(file, token).ConfigureAwait(false), expected);
    }

    private static string UniquePath(string directory, string name)
    {
        var path = Path.Combine(directory, name);
        string stem = Path.GetFileNameWithoutExtension(name);
        string extension = Path.GetExtension(name);
        for (int i = 2; File.Exists(path) || Directory.Exists(path); i++)
            path = Path.Combine(directory, $"{stem} ({i}){extension}");
        return path;
    }
}
