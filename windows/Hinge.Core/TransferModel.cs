using System.Text.Json.Serialization;

namespace Hinge.Core;

[JsonConverter(typeof(JsonStringEnumConverter))]
public enum TransferState
{
    Idle,
    Offering,
    WaitingAccept,
    Transferring,
    Verifying,
    AwaitingPickup,
    Completed,
    Failed,
    Cancelled,
    Unconfirmed,
    Skipped
}

public class TextTransferMessage
{
    [JsonPropertyName("transferId")]
    public string TransferId { get; set; } = Guid.NewGuid().ToString();

    [JsonPropertyName("type")]
    public string Type { get; set; } = "text"; // "text" or "url"

    [JsonPropertyName("content")]
    public string Content { get; set; } = string.Empty;

    [JsonPropertyName("timestamp")]
    public long Timestamp { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
}

public class FileOfferMessage
{
    [JsonPropertyName("transferId")]
    public string TransferId { get; set; } = Guid.NewGuid().ToString();

    [JsonPropertyName("fileName")]
    public string FileName { get; set; } = string.Empty;

    [JsonPropertyName("fileSize")]
    public long FileSize { get; set; }

    [JsonPropertyName("mimeType")]
    public string MimeType { get; set; } = "application/octet-stream";

    [JsonPropertyName("modifiedTime")]
    public long ModifiedTime { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeSeconds();

    [JsonPropertyName("sha256")]
    public string Sha256 { get; set; } = string.Empty;

    [JsonPropertyName("destinationPath")]
    public string DestinationPath { get; set; } = string.Empty;

    [JsonPropertyName("requireSaveResult")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)]
    public bool RequireSaveResult { get; set; }

    [JsonPropertyName("askIfExists")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)]
    public bool AskIfExists { get; set; }

    [JsonPropertyName("batchId")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? BatchId { get; set; }

    [JsonPropertyName("replaceToken")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? ReplaceToken { get; set; }
}

public class FileAcceptMessage
{
    [JsonPropertyName("transferId")]
    public string TransferId { get; set; } = string.Empty;

    [JsonPropertyName("accepted")]
    public bool Accepted { get; set; } = true;

    [JsonPropertyName("offset")]
    public long Offset { get; set; } = 0; // For resume

    [JsonPropertyName("reason")]
    public string Reason { get; set; } = string.Empty;

    [JsonPropertyName("conflictToken")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? ConflictToken { get; set; }
}

public class FileCompleteMessage
{
    [JsonPropertyName("transferId")]
    public string TransferId { get; set; } = string.Empty;

    [JsonPropertyName("sha256")]
    public string Sha256 { get; set; } = string.Empty;

    [JsonPropertyName("success")]
    public bool Success { get; set; } = true;

    [JsonPropertyName("error")]
    public string Error { get; set; } = string.Empty;
}

public sealed class FileSaveResultMessage
{
    [JsonPropertyName("transferId")]
    public string TransferId { get; set; } = string.Empty;

    [JsonPropertyName("success")]
    public bool Success { get; set; }

    [JsonPropertyName("error")]
    public string? Error { get; set; }
}

public class TransferProgress
{
    public string TransferId { get; set; } = string.Empty;
    public string FileName { get; set; } = string.Empty;
    public long BytesTransferred { get; set; }
    public long TotalBytes { get; set; }
    /// <summary>Measured payload throughput since this transfer started.</summary>
    public double BytesPerSecond { get; set; }
    public double Percentage => TotalBytes > 0 ? (double)BytesTransferred / TotalBytes * 100.0 : 0.0;
    public TransferState State { get; set; }
}

public sealed class TransferFailure
{
    public string? BatchId { get; init; }
    public string DeviceId { get; init; } = string.Empty;
    public string TransferId { get; init; } = string.Empty;
    public string FileName { get; init; } = string.Empty;
    public string Error { get; init; } = string.Empty;
}

public sealed record FileReceipt(string DeviceId, string FilePath, string TransferId)
{
    public string? OfferedName { get; init; }
    public string? BatchId { get; init; }
}

public sealed class DestinationConflictException(string token) : IOException("目标文件夹已有同名文件。")
{
    public string Token { get; } = token;
}

public sealed class TransferRejectedException(string message) : InvalidOperationException(message);

public sealed class TransferUnconfirmedException(string message, Exception cause) : IOException(message, cause);

public sealed class FileTransferStartException(string message, Exception cause) : IOException(message, cause);
