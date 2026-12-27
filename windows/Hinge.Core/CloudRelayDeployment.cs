using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Hinge.Core;

public sealed record CloudRelayDeploymentResult(
    string Endpoint,
    string AdminToken,
    string RelayEncryptionKey,
    string WorkerName,
    string BucketName)
{
    public override string ToString() => $"Hinge Relay ({Endpoint})";
}

/// <summary>
/// One-click deployment of the unified Hinge Relay 3.0 Worker (files + real-time presence +
/// signaling + desktop remote tunnel) into a user-owned Cloudflare account via REST API.
/// Creates a private R2 bucket, SQLite Durable Object, random admin secret, and hourly cron.
/// </summary>
public sealed class CloudRelayDeployment : IDisposable
{
    private readonly HttpClient _api;

    public CloudRelayDeployment() : this(new HttpClientHandler { AllowAutoRedirect = false, UseCookies = false }) { }

    internal CloudRelayDeployment(HttpMessageHandler handler)
    {
        _api = new HttpClient(handler)
        {
            BaseAddress = new Uri("https://api.cloudflare.com/client/v4/accounts/"),
            Timeout = TimeSpan.FromSeconds(45),
            MaxResponseContentBufferSize = 1024 * 1024
        };
    }

    public void Dispose() => _api.Dispose();

    private static string RandomHex(int bytes) =>
        Convert.ToHexString(RandomNumberGenerator.GetBytes(bytes)).ToLowerInvariant();

    public async Task<CloudRelayDeploymentResult> DeployAsync(
        string accountIdOrUrl,
        string apiToken,
        IProgress<string>? progress,
        CancellationToken cancellationToken)
    {
        var account = DesktopRelayDeployment.Account(accountIdOrUrl);
        var token = apiToken.Trim();
        if (!Regex.IsMatch(token, @"\A[a-zA-Z0-9_.~-]{16,256}\z"))
            throw new InvalidOperationException("请使用授权目标账户 Workers Scripts 与 R2 Storage 编辑权限的 API 令牌。");

        var suffix = RandomHex(8);
        var name = "hinge-relay-" + suffix;
        var bucketName = name;
        var workersBase = $"{account}/workers/";
        var scriptPath = $"{workersBase}scripts/{name}";
        var bucketPath = $"{account}/r2/buckets/{bucketName}";
        bool bucketCreated = false;
        bool workerSubmitted = false;
        bool workerUploaded = false;
        try
        {
            progress?.Report("正在检查 Cloudflare 账户与 workers.dev 子域名…");
            var domain = await CallAsync(HttpMethod.Get, workersBase + "subdomain", token, null, cancellationToken);
            var subdomain = domain.GetProperty("subdomain").GetString();
            if (string.IsNullOrWhiteSpace(subdomain) ||
                !Regex.IsMatch(subdomain, @"\A[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\z"))
                throw new DeploymentFailure("请先在 Cloudflare Workers 控制台启用 workers.dev 子域名。");

            var existingScript = await CallAsync(HttpMethod.Get, scriptPath + "/settings", token, null,
                cancellationToken, allowNotFound: true);
            if (existingScript.ValueKind != JsonValueKind.Undefined)
                throw new DeploymentFailure("随机生成的 Worker 名称已存在，未覆盖原服务，请重试。");

            progress?.Report("正在创建私有 R2 存储桶…");
            var existingBucket = await CallAsync(HttpMethod.Get, bucketPath, token, null,
                cancellationToken, allowNotFound: true);
            if (existingBucket.ValueKind == JsonValueKind.Undefined)
            {
                await CallAsync(HttpMethod.Post, $"{account}/r2/buckets", token,
                    JsonContent.Create(new { name = bucketName }), cancellationToken);
                bucketCreated = true;
            }

            var adminToken = RandomHex(32);
            var encryptionKey = CloudRelayCrypto.GenerateEncryptionKey();

            progress?.Report("正在部署统一 Hinge Relay 服务（文件 + 实时状态 + 远控）…");
            using var body = BuildMultipart(bucketName, adminToken);
            workerSubmitted = true;
            await CallAsync(HttpMethod.Put, scriptPath, token, body, cancellationToken);
            workerUploaded = true;

            progress?.Report("正在配置每小时过期清理任务…");
            await CallAsync(HttpMethod.Put, scriptPath + "/schedules", token,
                JsonContent.Create(new[] { new { cron = "17 * * * *" } }), cancellationToken);

            progress?.Report("正在启用 workers.dev 地址并关闭预览链接…");
            var state = await CallAsync(HttpMethod.Post, scriptPath + "/subdomain", token,
                JsonContent.Create(new { enabled = true, previews_enabled = false }), cancellationToken);
            if (!state.GetProperty("enabled").GetBoolean())
                throw new DeploymentFailure("Cloudflare 未启用 workers.dev。");

            return new CloudRelayDeploymentResult(
                $"https://{name}.{subdomain}.workers.dev",
                adminToken,
                encryptionKey,
                name,
                bucketName);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested && !workerSubmitted && !bucketCreated)
        {
            throw;
        }
        catch (Exception error)
        {
            var reason = error switch
            {
                DeploymentFailure failure => failure.Message,
                OperationCanceledException => "部署已取消或超时。",
                HttpRequestException => "无法连接 Cloudflare，请检查网络。",
                _ => "无法确认 Cloudflare 的部署结果。"
            };
            if (workerSubmitted || bucketCreated)
            {
                var items = new List<string>();
                if (workerUploaded || workerSubmitted) items.Add($"Worker {name}");
                if (bucketCreated) items.Add($"R2 {bucketName}");
                reason += $" 请在控制台检查 {string.Join(" / ", items)}，如有未使用的资源请手动清理。";
            }
            throw new InvalidOperationException(reason);
        }
    }

    public static string NormalizeAccountId(string input) => DesktopRelayDeployment.Account(input);

    public static string? ExtractManagedWorkerName(string? endpoint)
    {
        if (string.IsNullOrWhiteSpace(endpoint) || !Uri.TryCreate(endpoint.Trim(), UriKind.Absolute, out var uri))
            return null;
        var label = uri.Host.Split('.').FirstOrDefault();
        return label != null && Regex.IsMatch(label, @"\Ahinge-relay-[0-9a-f]{16}\z") ? label : null;
    }

    public async Task UpgradeAsync(
        string accountIdOrUrl,
        string apiToken,
        string workerName,
        IProgress<string>? progress,
        CancellationToken cancellationToken)
    {
        var account = DesktopRelayDeployment.Account(accountIdOrUrl);
        var token = apiToken.Trim();
        if (!Regex.IsMatch(token, @"\A[a-zA-Z0-9_.~-]{16,256}\z"))
            throw new InvalidOperationException("请使用授权目标账户 Workers Scripts 编辑权限的 API 令牌。");
        if (!Regex.IsMatch(workerName, @"\Ahinge-relay-[0-9a-f]{16}\z"))
            throw new InvalidOperationException("当前地址不是一键部署创建的 Worker，请使用新建或手动升级。");

        var scriptPath = $"{account}/workers/scripts/{workerName}";
        progress?.Report($"正在原地升级 Worker（{workerName}）到统一最新版…");
        // Omit RELAY_ADMIN_TOKEN so Cloudflare keeps the existing secret untouched (keep_bindings).
        using var body = BuildUpgradeMultipart(workerName);
        await CallAsync(HttpMethod.Put, scriptPath, token, body, cancellationToken);
        progress?.Report("升级完成，现有地址、R2 数据、加密密钥和已注册设备均已保留。");
    }

    private static MultipartFormDataContent BuildUpgradeMultipart(string bucketName)
    {
        const string module = "hinge-relay-worker.mjs";
        using var stream = typeof(CloudRelayDeployment).Assembly.GetManifestResourceStream("Hinge.Unified.Worker.mjs")
            ?? throw new InvalidDataException("Missing embedded unified relay worker bundle.");
        using var reader = new StreamReader(stream);
        var metadata = JsonSerializer.Serialize(new
        {
            main_module = module,
            compatibility_date = "2026-09-22",
            compatibility_flags = new[] { "nodejs_compat" },
            keep_bindings = new[] { "secret_text", "plain_text", "r2_bucket", "durable_object_namespace" },
            bindings = new object[]
            {
                new { name = "BUCKET", type = "r2_bucket", bucket_name = bucketName },
                new { name = "HUB", type = "durable_object_namespace", class_name = "HingeRelayHub" },
            },
        });
        var body = new MultipartFormDataContent();
        body.Add(new StringContent(metadata, Encoding.UTF8, "application/json"), "metadata");
        var script = new ByteArrayContent(Encoding.UTF8.GetBytes(reader.ReadToEnd()));
        script.Headers.ContentType = new MediaTypeHeaderValue("application/javascript+module");
        body.Add(script, module, module);
        return body;
    }

    private static MultipartFormDataContent BuildMultipart(string bucketName, string adminToken)
    {
        const string module = "hinge-relay-worker.mjs";
        using var stream = typeof(CloudRelayDeployment).Assembly.GetManifestResourceStream("Hinge.Unified.Worker.mjs")
            ?? throw new InvalidDataException("Missing embedded unified relay worker bundle.");
        using var reader = new StreamReader(stream);
        var metadata = JsonSerializer.Serialize(new
        {
            main_module = module,
            compatibility_date = "2026-09-22",
            compatibility_flags = new[] { "nodejs_compat" },
            bindings = new object[]
            {
                new { name = "BUCKET", type = "r2_bucket", bucket_name = bucketName },
                new { name = "HUB", type = "durable_object_namespace", class_name = "HingeRelayHub" },
                new { name = "RELAY_ADMIN_TOKEN", type = "secret_text", text = adminToken },
                new { name = "DEFAULT_TTL_HOURS", type = "plain_text", text = "168" },
            },
            migrations = new
            {
                new_tag = "v1",
                steps = new[] { new { new_sqlite_classes = new[] { "HingeRelayHub" } } }
            }
        });
        var body = new MultipartFormDataContent();
        body.Add(new StringContent(metadata, Encoding.UTF8, "application/json"), "metadata");
        var script = new ByteArrayContent(Encoding.UTF8.GetBytes(reader.ReadToEnd()));
        script.Headers.ContentType = new MediaTypeHeaderValue("application/javascript+module");
        body.Add(script, module, module);
        return body;
    }

    private sealed class DeploymentFailure(string reason) : Exception(reason) { }

    private async Task<JsonElement> CallAsync(
        HttpMethod method,
        string path,
        string token,
        HttpContent? content,
        CancellationToken cancellationToken,
        bool allowNotFound = false)
    {
        using var request = new HttpRequestMessage(method, path) { Content = content };
        request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
        using var reply = await _api.SendAsync(request, cancellationToken);
        if (reply.StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden)
            throw new DeploymentFailure("请检查账户 ID、令牌有效期，以及是否授予该账户的 Workers Scripts 编辑和 R2 Storage 编辑权限。");
        if (reply.StatusCode == HttpStatusCode.TooManyRequests)
            throw new DeploymentFailure("Cloudflare 请求次数受限，请稍后重试。");
        if (reply.StatusCode == HttpStatusCode.NotFound && allowNotFound)
            return default;
        if (!reply.IsSuccessStatusCode)
            throw new DeploymentFailure($"Cloudflare 拒绝了部署请求（HTTP {(int)reply.StatusCode}）。请检查权限、R2 是否已开通及免费额度。");
        using var document = JsonDocument.Parse(await reply.Content.ReadAsByteArrayAsync(cancellationToken));
        var root = document.RootElement;
        if (!root.GetProperty("success").GetBoolean())
            throw new DeploymentFailure("Cloudflare 未完成请求，请核对账户权限和 R2 服务状态。");
        return root.TryGetProperty("result", out var result) ? result.Clone() : default;
    }
}
