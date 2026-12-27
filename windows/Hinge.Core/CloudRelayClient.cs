using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Text.Json;

namespace Hinge.Core;

public sealed class CloudRelayException : Exception
{
    public HttpStatusCode StatusCode { get; }
    public bool ShouldPausePolling => StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden
        or HttpStatusCode.TooManyRequests || (int)StatusCode >= 500;

    public TimeSpan? RetryAfter { get; init; }

    public CloudRelayException(HttpStatusCode statusCode, string message)
        : base(message)
    {
        StatusCode = statusCode;
    }
}

public sealed class CloudRelayClient : IDisposable
{
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);
    private readonly HttpClient _httpClient;
    private readonly bool _ownsHttpClient;

    public CloudRelayClient(HttpClient? httpClient = null)
    {
        _httpClient = httpClient ?? new HttpClient(new HttpClientHandler
        {
            AllowAutoRedirect = false,
            UseCookies = false
        });
        _ownsHttpClient = httpClient == null;
        _httpClient.Timeout = TimeSpan.FromMinutes(10);
        _httpClient.MaxResponseContentBufferSize = CloudRelayConstants.PartSize + CloudRelayConstants.GcmTagSize;
    }

    public async Task<CloudRelayHealth> GetHealthAsync(string endpoint, CancellationToken cancellationToken = default)
    {
        using var response = await RequestAsync(HttpMethod.Get, BuildUri(endpoint, "/v1/health"), null, null,
            null, cancellationToken);
        try
        {
            using var document = await ReadJsonOrThrowAsync(response);
            var health = document.RootElement.Deserialize<CloudRelayHealth>(JsonOptions);
            if (health is not { Service: "hinge-relay", ApiVersion: CloudRelayConstants.ApiVersion, ConfigSchemaVersion: 1 }
                || string.IsNullOrWhiteSpace(health.RelayVersion) || health.RelayVersion.Length > 64
                || health.ServerTime is <= 0 or > 253402300799 || health.MaxTtlHours is < 1 or > 720)
                throw new InvalidDataException("此地址没有返回兼容的 Hinge Relay v1 服务信息。");
            return health with { ServerTime = health.ServerTime ?? response.Headers.Date?.ToUnixTimeSeconds() };
        }
        catch (JsonException ex)
        {
            throw new InvalidDataException("服务返回的内容不是有效的 Hinge Relay 版本信息。", ex);
        }
    }

    public async Task<bool> CheckHealthAsync(string endpoint, CancellationToken cancellationToken = default)
    {
        try { await GetHealthAsync(endpoint, cancellationToken); return true; }
        catch (Exception ex) when (ex is InvalidDataException or CloudRelayException) { return false; }
    }

    public async Task<CloudRelayCredentials> RegisterAsync(
        string endpoint,
        string adminToken,
        string relayDeviceId,
        string deviceName,
        string platform,
        string clientVersion,
        CancellationToken cancellationToken = default)
    {
        using var request = new HttpRequestMessage(
            HttpMethod.Post,
            BuildUri(endpoint, "/v1/register"));
        request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", adminToken.Trim());
        request.Content = JsonContent.Create(new
        {
            relayDeviceId,
            name = deviceName,
            platform,
            clientVersion,
        }, options: JsonOptions);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(30));
        using var response = await _httpClient.SendAsync(request, timeout.Token);
        using var document = await ReadJsonOrThrowAsync(response);
        string token = RequiredString(document.RootElement, "deviceToken");
        string returnedId = RequiredString(document.RootElement, "relayDeviceId");
        if (relayDeviceId != returnedId)
            throw new InvalidDataException("服务返回的注册身份不一致。");
        return new CloudRelayCredentials(returnedId, token);
    }

    public async Task<CloudRelayInvite> CreateInviteAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        int ttlSeconds = 600,
        CancellationToken cancellationToken = default)
    {
        string issuerRelay = CloudRelayCrypto.ComputeRelayDeviceId(
            settings.RelayEncryptionKey,
            localHingeDeviceId);
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Post,
            settings,
            issuerRelay,
            "/v1/invites",
            JsonContent.Create(new { ttlSeconds }, options: JsonOptions),
            cancellationToken);
        using var document = await ReadJsonOrThrowAsync(response);
        string inviteCode = RequiredString(document.RootElement, "inviteCode");
        long expiresAt = document.RootElement.TryGetProperty("expiresAt", out var exp) && exp.TryGetInt64(out var val)
            ? val : DateTimeOffset.UtcNow.ToUnixTimeSeconds() + ttlSeconds;
        return new CloudRelayInvite(inviteCode, expiresAt);
    }

    public async Task<string> CreateAdminWebTicketAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        CancellationToken cancellationToken = default)
    {
        string issuerRelay = CloudRelayCrypto.ComputeRelayDeviceId(
            settings.RelayEncryptionKey,
            localHingeDeviceId);
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Post,
            settings,
            issuerRelay,
            "/v1/admin/web-ticket",
            JsonContent.Create(new { }, options: JsonOptions),
            cancellationToken);
        using var document = await ReadJsonOrThrowAsync(response);
        return RequiredString(document.RootElement, "ticket");
    }

    public async Task<CloudRelayCredentials> RegisterWithInviteAsync(
        string endpoint,
        string inviteCode,
        string relayDeviceId,
        string deviceName,
        string platform,
        string clientVersion,
        CancellationToken cancellationToken = default)
    {
        using var request = new HttpRequestMessage(
            HttpMethod.Post,
            BuildUri(endpoint, "/v1/register/invite"));
        request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", inviteCode.Trim());
        request.Content = JsonContent.Create(new
        {
            relayDeviceId,
            name = deviceName,
            platform,
            clientVersion,
        }, options: JsonOptions);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(15));
        using var response = await _httpClient.SendAsync(request, timeout.Token);
        using var document = await ReadJsonOrThrowAsync(response);
        string token = RequiredString(document.RootElement, "deviceToken");
        string returnedId = RequiredString(document.RootElement, "relayDeviceId");
        if (relayDeviceId != returnedId)
            throw new InvalidDataException("服务返回的注册身份不一致。");
        return new CloudRelayCredentials(returnedId, token);
    }

    public async Task<bool> IsPeerRegisteredAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        string peerHingeDeviceId,
        CancellationToken cancellationToken = default)
    {
        string localRelay = CloudRelayCrypto.ComputeRelayDeviceId(
            settings.RelayEncryptionKey,
            localHingeDeviceId);
        string peerRelay = CloudRelayCrypto.ComputeRelayDeviceId(
            settings.RelayEncryptionKey,
            peerHingeDeviceId);
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Get,
            settings,
            localRelay,
            $"/v1/devices/{Uri.EscapeDataString(peerRelay)}",
            null,
            cancellationToken);
        using var document = await ReadJsonOrThrowAsync(response);
        return document.RootElement.TryGetProperty("registered", out var registered) &&
            registered.ValueKind == JsonValueKind.True;
    }

    public async Task<CloudRelayUploadSession> CreateTransferAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        string peerHingeDeviceId,
        string transferId,
        int partCount,
        long expiresAt,
        CancellationToken cancellationToken = default)
    {
        string senderRelay = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        string receiverRelay = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, peerHingeDeviceId);
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Post,
            settings,
            senderRelay,
            "/v1/transfers",
            JsonContent.Create(new
            {
                transferId,
                receiverRelayDeviceId = receiverRelay,
                partSize = CloudRelayConstants.PartSize,
                partCount,
                expiresAt,
            }, options: JsonOptions),
            cancellationToken);
        using var document = await ReadJsonOrThrowAsync(response);
        var session = document.RootElement.Deserialize<CloudRelayUploadSession>(JsonOptions);
        if (session == null || session.TransferId != transferId || string.IsNullOrWhiteSpace(session.UploadId)
            || session.PartSize != CloudRelayConstants.PartSize || session.PartCount != partCount
            || (session.ExpiresAt.HasValue && session.ExpiresAt != expiresAt)
            || session.CreatedAt is <= 0 || session.CreatedAt >= expiresAt
            || session.UploadedParts?.Any(part => part == null || part.PartNumber < 1 || part.PartNumber > partCount
                || string.IsNullOrWhiteSpace(part.Etag) || part.Etag.Length > 256) == true
            || session.UploadedParts?.DistinctBy(part => part.PartNumber).Count() != session.UploadedParts?.Length)
            throw new InvalidDataException("服务返回的分块会话与发送任务不一致。");
        return session;
    }

    public async Task<CloudRelayUploadedPart> UploadPartAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        string transferId,
        string uploadId,
        int partNumber,
        ReadOnlyMemory<byte> encryptedPart,
        CancellationToken cancellationToken = default)
    {
        string senderRelay = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        using var content = new ByteArrayContent(encryptedPart.ToArray());
        content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Put,
            settings,
            senderRelay,
            $"/v1/transfers/{Uri.EscapeDataString(transferId)}/parts/{partNumber}?uploadId={Uri.EscapeDataString(uploadId)}",
            content,
            cancellationToken);
        using var document = await ReadJsonOrThrowAsync(response);
        if (document.RootElement.GetProperty("partNumber").GetInt32() != partNumber)
            throw new InvalidDataException("中继返回的分块序号不一致。");
        return new CloudRelayUploadedPart(partNumber, RequiredString(document.RootElement, "etag"));
    }

    public async Task<bool> CompleteTransferAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        CloudRelayManifest manifest,
        string uploadId,
        IReadOnlyList<CloudRelayUploadedPart> parts,
        CancellationToken cancellationToken = default)
    {
        string senderRelay = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Post,
            settings,
            senderRelay,
            $"/v1/transfers/{Uri.EscapeDataString(manifest.TransferId)}/complete",
            JsonContent.Create(new
            {
                uploadId,
                parts = parts.Select(part => new { partNumber = part.PartNumber, etag = part.Etag }),
                manifest,
            }, options: JsonOptions),
            cancellationToken);
        return await ValidateStatusAsync(response, manifest.TransferId, allowStored: true);
    }

    public Task<IReadOnlyList<CloudRelayManifest>> GetInboxAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        CancellationToken cancellationToken = default) =>
        GetPagesAsync<CloudRelayManifest>(settings, localHingeDeviceId, "/v1/inbox", cancellationToken);

    public async Task<byte[]> DownloadPartAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        string transferId,
        int partNumber,
        CancellationToken cancellationToken = default)
    {
        string receiverRelay = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Get,
            settings,
            receiverRelay,
            $"/v1/transfers/{Uri.EscapeDataString(transferId)}/parts/{partNumber}",
            null,
            cancellationToken);
        await EnsureSuccessAsync(response);
        return await response.Content.ReadAsByteArrayAsync(cancellationToken);
    }

    public async Task AcknowledgeAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        string transferId,
        CancellationToken cancellationToken = default)
    {
        string receiverRelay = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Post,
            settings,
            receiverRelay,
            $"/v1/transfers/{Uri.EscapeDataString(transferId)}/ack",
            JsonContent.Create(new { }, options: JsonOptions),
            cancellationToken);
        await ValidateStatusAsync(response, transferId, allowStored: false);
    }

    private static async Task<bool> ValidateStatusAsync(HttpResponseMessage response, string transferId, bool allowStored)
    {
        using var document = await ReadJsonOrThrowAsync(response);
        var status = RequiredString(document.RootElement, "status");
        if (RequiredString(document.RootElement, "transferId") != transferId ||
            !(status == "delivered" || (allowStored && status == "stored")))
            throw new InvalidDataException("中继没有确认本次操作。");
        return status == "delivered";
    }

    public Task<IReadOnlyList<CloudRelayReceipt>> GetReceiptsAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        CancellationToken cancellationToken = default) =>
        GetPagesAsync<CloudRelayReceipt>(settings, localHingeDeviceId, "/v1/receipts", cancellationToken);

    public async Task DeleteReceiptAsync(
        CloudRelaySettings settings,
        string localHingeDeviceId,
        string transferId,
        CancellationToken cancellationToken = default)
    {
        string senderRelay = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        using var response = await SendAuthenticatedAsync(
            HttpMethod.Delete,
            settings,
            senderRelay,
            $"/v1/receipts/{Uri.EscapeDataString(transferId)}",
            null,
            cancellationToken);
        await EnsureSuccessAsync(response);
    }

    private async Task<IReadOnlyList<T>> GetPagesAsync<T>(CloudRelaySettings settings, string localId,
        string path, CancellationToken token) where T : class
    {
        string device = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localId);
        var result = new List<T>();
        var visited = new HashSet<string>(StringComparer.Ordinal);
        string? cursor = null;
        do
        {
            string page = cursor == null ? path : $"{path}?cursor={Uri.EscapeDataString(cursor)}";
            using var response = await SendAuthenticatedAsync(HttpMethod.Get, settings, device, page, null, token);
            using var document = await ReadJsonOrThrowAsync(response);
            var root = document.RootElement;
            foreach (var item in root.GetProperty("items").EnumerateArray())
            {
                try
                {
                    if (item.Deserialize<T>(JsonOptions) is { } entry) result.Add(entry);
                }
                catch (JsonException) { /* A malformed entry must not hide the rest of the page. */ }
            }
            cursor = root.TryGetProperty("cursor", out var next) && next.ValueKind == JsonValueKind.String
                ? next.GetString() : null;
        } while (!string.IsNullOrEmpty(cursor) && cursor.Length <= 8192 && visited.Add(cursor) && visited.Count < 100);
        return result;
    }

    private Task<HttpResponseMessage> SendAuthenticatedAsync(
        HttpMethod method,
        CloudRelaySettings settings,
        string relayDeviceId,
        string path,
        HttpContent? content,
        CancellationToken cancellationToken)
    {
        if (!settings.IsConfigured) throw new InvalidOperationException("Cloud Relay 尚未配置。");
        return RequestAsync(method, BuildUri(settings.Endpoint, path), settings.DeviceToken,
            relayDeviceId, content, cancellationToken);
    }

    // Registration rotates a credential, so it deliberately never uses this retry loop.
    // Buffer the response under the request timeout to cover drops in the middle of a part.
    private async Task<HttpResponseMessage> RequestAsync(HttpMethod method, Uri uri,
        string? deviceToken, string? relayDeviceId, HttpContent? content, CancellationToken token)
    {
        using (content)
        {
            for (int attempt = 0; ; attempt++)
            {
                using var request = new HttpRequestMessage(method, uri) { Content = content };
                if (deviceToken != null)
                {
                    request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", deviceToken);
                    request.Headers.TryAddWithoutValidation("X-Hinge-Relay-Device", relayDeviceId);
                }
                var delay = TimeSpan.FromMilliseconds((500 << attempt) + Random.Shared.Next(200));
                try
                {
                    using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
                    timeout.CancelAfter(method == HttpMethod.Put || uri.AbsolutePath.Contains("/parts/")
                        ? TimeSpan.FromMinutes(10) : TimeSpan.FromSeconds(30));
                    var response = await _httpClient.SendAsync(request, HttpCompletionOption.ResponseContentRead, timeout.Token);
                    if (attempt >= 2 || (int)response.StatusCode is not (408 or 425 or 429 or 500 or 502 or 503 or 504 or 520 or 522 or 524))
                        return response;
                    var retry = response.Headers.RetryAfter;
                    var wait = retry?.Delta ?? (retry?.Date - DateTimeOffset.UtcNow);
                    if (wait > TimeSpan.FromSeconds(10)) return response;
                    if (wait is { } retryDelay && retryDelay > delay) delay = retryDelay;
                    response.Dispose();
                }
                catch (Exception ex) when (attempt < 2 && !token.IsCancellationRequested &&
                    ex is HttpRequestException { HttpRequestError: not HttpRequestError.SecureConnectionError }
                        or IOException or OperationCanceledException) { }
                finally
                {
                    // The same immutable JSON or encrypted byte buffer is safe to resend.
                    request.Content = null;
                }
                await Task.Delay(delay, token);
            }
        }
    }

    private static async Task EnsureSuccessAsync(HttpResponseMessage response)
    {
        if (response.IsSuccessStatusCode) return;
        string body = await response.Content.ReadAsStringAsync();
        string message = response.StatusCode switch
        {
            HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden => "中继拒绝访问，请检查地址与注册信息。",
            HttpStatusCode.TooManyRequests => "中继请求受限，请稍后重试并检查 Cloudflare 用量。",
            HttpStatusCode.Gone => "中继任务已过期。",
            _ when body.Contains("error code: 1027", StringComparison.OrdinalIgnoreCase) => "Cloudflare 提示请求额度已用尽，请检查账户用量。",
            _ when body.Contains("error code: 1102", StringComparison.OrdinalIgnoreCase) => "Cloudflare 提示中继运行超出资源限制。",
            _ => $"中继请求失败（HTTP {(int)response.StatusCode}）。"
        };
        var retry = response.Headers.RetryAfter;
        throw new CloudRelayException(response.StatusCode, message)
        {
            RetryAfter = retry?.Delta ?? (retry?.Date - DateTimeOffset.UtcNow)
        };
    }

    private static async Task<JsonDocument> ReadJsonOrThrowAsync(HttpResponseMessage response)
    {
        await EnsureSuccessAsync(response);
        await using var stream = await response.Content.ReadAsStreamAsync();
        return await JsonDocument.ParseAsync(stream);
    }

    private static string RequiredString(JsonElement root, string property)
    {
        if (root.TryGetProperty(property, out var value) && value.ValueKind == JsonValueKind.String)
        {
            string result = value.GetString() ?? string.Empty;
            if (!string.IsNullOrWhiteSpace(result)) return result;
        }
        throw new CloudRelayException(HttpStatusCode.BadGateway, $"Cloud Relay response is missing {property}.");
    }

    private static Uri BuildUri(string endpoint, string path)
    {
        if (!Uri.TryCreate(endpoint.TrimEnd('/') + "/", UriKind.Absolute, out var baseUri) ||
            baseUri.Scheme is not ("https" or "http") || baseUri.UserInfo.Length > 0 ||
            baseUri.Query.Length > 0 || baseUri.Fragment.Length > 0)
        {
            throw new ArgumentException("请输入有效的 HTTP(S) Relay 地址。", nameof(endpoint));
        }
        return new Uri(baseUri, path.TrimStart('/'));
    }

    public void Dispose()
    {
        if (_ownsHttpClient) _httpClient.Dispose();
    }
}
