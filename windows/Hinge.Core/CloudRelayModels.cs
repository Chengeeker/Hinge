using System.Text.Json.Serialization;

namespace Hinge.Core;

public static class CloudRelayConstants
{
    public const int ApiVersion = 1;
    public const int PartSize = 8 * 1024 * 1024;
    public const int MaxPartCount = 10000;
    public static int GetPartCount(long fileSize)
    {
        if (fileSize < 0 || fileSize > (long)PartSize * MaxPartCount)
            throw new ArgumentOutOfRangeException(nameof(fileSize), "Cloud Relay 单个文件最多支持 10,000 个 8 MiB 分块（约 78.1 GiB）。");
        return Math.Max(1, (int)((fileSize + PartSize - 1) / PartSize));
    }
    public const int GcmTagSize = 16;
    public const int GcmNonceSize = 12;
    public const int RelayKeySize = 32;
    public const int DefaultTtlHours = 168;
}

/// <summary>
/// User-owned relay configuration. The admin token is deliberately not part
/// of this persisted model; it is needed only for one-time device registration.
/// </summary>
public sealed record CloudRelaySettings
{
    public bool Enabled { get; init; }
    public string Endpoint { get; init; } = string.Empty;
    public string DeviceToken { get; init; } = string.Empty;
    public string RelayEncryptionKey { get; init; } = string.Empty;

    // A device credential belongs to one deployment and one derived device ID.
    public CloudRelaySettings WithConfiguration(string endpoint, string encryptionKey, bool enabled)
    {
        endpoint = endpoint.Trim().TrimEnd('/');
        encryptionKey = encryptionKey.Trim();
        return this with
        {
            Endpoint = endpoint,
            RelayEncryptionKey = encryptionKey,
            Enabled = enabled,
            DeviceToken = Endpoint.Trim().TrimEnd('/') == endpoint && RelayEncryptionKey == encryptionKey
                ? DeviceToken : string.Empty
        };
    }

    [JsonIgnore]
    public bool IsConfigured => Enabled &&
        Uri.TryCreate(Endpoint, UriKind.Absolute, out var endpoint) &&
        endpoint.Scheme is "https" or "http" &&
        !string.IsNullOrWhiteSpace(DeviceToken) &&
        !string.IsNullOrWhiteSpace(RelayEncryptionKey);
}

public sealed record CloudRelayCredentials(
    string RelayDeviceId,
    string DeviceToken);

public sealed record CloudRelayInvite(
    string InviteCode,
    long ExpiresAt);

public sealed record CloudRelayUploadSession(
    string TransferId,
    string UploadId,
    int PartSize,
    int PartCount,
    CloudRelayUploadedPart[]? UploadedParts = null,
    long? CreatedAt = null,
    long? ExpiresAt = null);

public sealed record CloudRelayHealth(
    string Service, string RelayVersion, int ApiVersion, int ConfigSchemaVersion,
    long? ServerTime = null, int? MaxTtlHours = null, string[]? Capabilities = null)
{
    public bool HasCapability(string capability) =>
        Capabilities != null && Array.Exists(Capabilities, c => string.Equals(c, capability, StringComparison.Ordinal));
}

public sealed class CloudRelayPollSchedule
{
    private int _idle;

    public TimeSpan Next(bool active, Exception? failure = null)
    {
        if (failure is CloudRelayException { StatusCode: System.Net.HttpStatusCode.Unauthorized
                or System.Net.HttpStatusCode.Forbidden or System.Net.HttpStatusCode.TooManyRequests } error)
        {
            _idle = 3;
            return TimeSpan.FromSeconds(Math.Clamp(error.RetryAfter?.TotalSeconds ?? 300, 300, 86400));
        }
        if (active && failure == null) _idle = 0;
        int seconds = _idle switch { 0 => 30, 1 => 60, 2 => 120, _ => 300 };
        _idle = Math.Min(3, _idle + 1);
        return TimeSpan.FromSeconds(seconds);
    }
}

public sealed record CloudRelaySendResult(string TransferId, bool Delivered)
{
    public IReadOnlyList<string> ResumedPendingIds { get; init; } = [];
}

public sealed record CloudRelayUploadedPart(
    int PartNumber,
    string Etag);

public sealed record CloudRelayManifest
{
    [JsonPropertyName("version")]
    public int Version { get; init; } = 1;

    [JsonPropertyName("transferId")]
    public string TransferId { get; init; } = string.Empty;

    [JsonPropertyName("senderRelayDeviceId")]
    public string SenderRelayDeviceId { get; init; } = string.Empty;

    [JsonPropertyName("receiverRelayDeviceId")]
    public string ReceiverRelayDeviceId { get; init; } = string.Empty;

    [JsonPropertyName("createdAt")]
    public long CreatedAt { get; init; }

    [JsonPropertyName("expiresAt")]
    public long ExpiresAt { get; init; }

    [JsonPropertyName("partSize")]
    public int PartSize { get; init; }

    [JsonPropertyName("partCount")]
    public int PartCount { get; init; }

    [JsonPropertyName("ciphertextSize")]
    public long CiphertextSize { get; init; }

    [JsonPropertyName("encryption")]
    public string Encryption { get; init; } = "AES-256-GCM";

    [JsonPropertyName("metadataCiphertext")]
    public string MetadataCiphertext { get; init; } = string.Empty;

    [JsonPropertyName("metadataNonce")]
    public string MetadataNonce { get; init; } = string.Empty;

    [JsonPropertyName("metadataTag")]
    public string MetadataTag { get; init; } = string.Empty;
}

public sealed record CloudRelayReceipt
{
    [JsonPropertyName("version")]
    public int Version { get; init; }

    [JsonPropertyName("transferId")]
    public string TransferId { get; init; } = string.Empty;

    [JsonPropertyName("senderRelayDeviceId")]
    public string SenderRelayDeviceId { get; init; } = string.Empty;

    [JsonPropertyName("receiverRelayDeviceId")]
    public string ReceiverRelayDeviceId { get; init; } = string.Empty;

    [JsonPropertyName("status")]
    public string Status { get; init; } = string.Empty;

    [JsonPropertyName("deliveredAt")]
    public long DeliveredAt { get; init; }
}

public sealed record CloudRelayFileMetadata
{
    [JsonPropertyName("fileName")]
    public string FileName { get; init; } = string.Empty;

    [JsonPropertyName("mimeType")]
    public string MimeType { get; init; } = "application/octet-stream";

    [JsonPropertyName("fileSize")]
    public long FileSize { get; init; }

    [JsonPropertyName("modifiedTime")]
    public long ModifiedTime { get; init; }

    [JsonPropertyName("sha256")]
    public string Sha256 { get; init; } = string.Empty;
}

public sealed record CloudRelayReceiveResult(
    string TransferId,
    string SenderRelayDeviceId,
    string FilePath,
    string FileName,
    long FileSize);
