using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;

namespace Hinge.Core;

public sealed record DesktopRelayConfig(
    string Host,
    string HostKey,
    string PhoneKey,
    bool Unified = false,
    string? Endpoint = null,
    string? RelayDeviceId = null)
{
    [JsonIgnore]
    public bool IsValid => Unified
        ? Uri.TryCreate(Endpoint, UriKind.Absolute, out var uri) &&
          uri.Scheme is "https" or "http" &&
          !string.IsNullOrWhiteSpace(Host) &&
          !string.IsNullOrWhiteSpace(HostKey) &&
          !string.IsNullOrWhiteSpace(PhoneKey) &&
          !string.IsNullOrWhiteSpace(RelayDeviceId)
        : Host is { Length: <= 110 } &&
          Regex.IsMatch(Host, @"\Ahinge-desktop-[0-9a-f]{16}\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.workers\.dev\z") &&
          IsKey(HostKey) && IsKey(PhoneKey) && HostKey != PhoneKey;

    public static DesktopRelayConfig? FromUnified(CloudRelaySettings settings, string localHingeDeviceId)
    {
        if (!settings.IsConfigured || string.IsNullOrWhiteSpace(localHingeDeviceId)) return null;
        if (!Uri.TryCreate(settings.Endpoint.Trim().TrimEnd('/'), UriKind.Absolute, out var uri)) return null;
        var relayId = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, localHingeDeviceId);
        return new DesktopRelayConfig(uri.Authority, settings.DeviceToken, relayId, Unified: true,
            Endpoint: uri.ToString().TrimEnd('/'), RelayDeviceId: relayId);
    }

    private static bool IsKey(string? value) =>
        value is { Length: 64 } && Regex.IsMatch(value, @"\A[a-f0-9]+\z");

    public override string ToString() => Unified ? $"Hinge unified relay ({Host})" : $"Hinge desktop ({Host})";
}

/// <summary>One explicit deployment with an account-scoped API token. No global CLI login.</summary>
public sealed class DesktopRelayDeployment : IDisposable
{
    private readonly HttpClient _api;

    public DesktopRelayDeployment() : this(new HttpClientHandler { AllowAutoRedirect = false, UseCookies = false }) { }

    internal DesktopRelayDeployment(HttpMessageHandler handler)
    {
        _api = new HttpClient(handler)
        {
            BaseAddress = new Uri("https://api.cloudflare.com/client/v4/accounts/"),
            Timeout = TimeSpan.FromSeconds(40),
            MaxResponseContentBufferSize = 1024 * 1024
        };
    }

    public void Dispose() => _api.Dispose();

    private static string RandomHex(int bytes) => Convert.ToHexString(RandomNumberGenerator.GetBytes(bytes)).ToLowerInvariant();

    internal static string Account(string input)
    {
        var id = input.Trim();
        if (Uri.TryCreate(id, UriKind.Absolute, out var url) && url.Scheme == "https" &&
            url.IsDefaultPort && url.Host == "dash.cloudflare.com" && url.UserInfo == "")
            id = url.AbsolutePath.Split('/').ElementAtOrDefault(1) ?? "";
        if (!Regex.IsMatch(id, @"\A[0-9a-fA-F]{32}\z"))
            throw new InvalidOperationException("请粘贴 Cloudflare 的 32 位账户 ID，或进入该账户后复制控制台网址。");
        return id.ToLowerInvariant();
    }

    public async Task<DesktopRelayConfig> DeployAsync(string accountId, string apiToken,
        IProgress<string>? progress, CancellationToken cancellationToken)
    {
        var account = Account(accountId);
        var token = apiToken.Trim();
        if (!Regex.IsMatch(token, @"\A[a-zA-Z0-9_.~-]{16,256}\z"))
            throw new InvalidOperationException("请使用只授权目标账户的 Workers Scripts 编辑令牌。");
        var path = $"{account}/workers/";
        var name = "hinge-desktop-" + RandomHex(8);
        var script = path + "scripts/" + name;
        var uploaded = false;
        var submitted = false;
        try
        {
            progress?.Report("正在检查账户和 workers.dev 地址…");
            var domain = await CallAsync(HttpMethod.Get, path + "subdomain", token, null, cancellationToken);
            var subdomain = domain.GetProperty("subdomain").GetString();
            var config = new DesktopRelayConfig($"{name}.{subdomain}.workers.dev", RandomHex(32), RandomHex(32));
            if (!config.IsValid) throw new DeploymentFailure("请先在 Cloudflare Workers 控制台启用 workers.dev 子域名。");

            // Never replace an existing Worker. A new local installation gets a separate pair of keys.
            var existing = await CallAsync(HttpMethod.Get, script + "/settings", token, null, cancellationToken, checkName: true);
            if (existing.ValueKind != JsonValueKind.Undefined)
                throw new DeploymentFailure("随机生成的服务名已存在，未覆盖原服务，请重试。");
            progress?.Report("正在创建专属 Worker 和桌面会话…");
            using var body = Multipart(config);
            submitted = true;
            await CallAsync(HttpMethod.Put, script, token, body, cancellationToken);
            uploaded = true;
            progress?.Report("正在启用 workers.dev 并关闭预览链接…");
            var state = await CallAsync(HttpMethod.Post, script + "/subdomain", token,
                JsonContent.Create(new { enabled = true, previews_enabled = false }), cancellationToken);
            if (!state.GetProperty("enabled").GetBoolean())
                throw new DeploymentFailure("Cloudflare 未启用 workers.dev。");
            return config;
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested && !submitted) { throw; }
        catch (Exception error)
        {
            // Never surface account responses, request headers, or unsanitized transport exceptions.
            var reason = error switch
            {
                DeploymentFailure failure => failure.Message,
                OperationCanceledException => "部署已取消或超时。",
                HttpRequestException => "无法连接 Cloudflare，请检查网络。",
                _ => "无法确认 Cloudflare 的部署结果。"
            };
            if (submitted && (uploaded || error is not DeploymentFailure))
                reason += $" 请在控制台检查 {name}，如有未使用的服务请手动清理。";
            throw new InvalidOperationException(reason);
        }
    }

    private static MultipartFormDataContent Multipart(DesktopRelayConfig config)
    {
        const string module = "desktop.mjs";
        using var stream = typeof(DesktopRelayDeployment).Assembly.GetManifestResourceStream("Hinge.Desktop.Worker.mjs")
            ?? throw new InvalidDataException();
        using var reader = new StreamReader(stream);
        var metadata = JsonSerializer.Serialize(new
        {
            main_module = module,
            compatibility_date = "2026-09-01",
            bindings = new object[] {
                new { name = "DESKTOP", type = "durable_object_namespace", class_name = "HingeDesktop" },
                new { name = "HOST_KEY", type = "secret_text", text = config.HostKey },
                new { name = "PHONE_KEY", type = "secret_text", text = config.PhoneKey }
            },
            migrations = new {
                new_tag = "v1",
                steps = new[] { new { new_sqlite_classes = new[] { "HingeDesktop" } } }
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

    private async Task<JsonElement> CallAsync(HttpMethod method, string path, string token, HttpContent? content,
        CancellationToken cancellationToken, bool checkName = false)
    {
        using var request = new HttpRequestMessage(method, path) { Content = content };
        request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
        using var reply = await _api.SendAsync(request, cancellationToken);
        if (reply.StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden)
            throw new DeploymentFailure("请检查账户 ID、令牌有效期以及该账户的 Workers Scripts 编辑权限。");
        if (reply.StatusCode == HttpStatusCode.TooManyRequests)
            throw new DeploymentFailure("Cloudflare 请求次数受限，请稍后重试。");
        if (reply.StatusCode == HttpStatusCode.NotFound)
        {
            if (checkName) return default;
            if (method == HttpMethod.Get)
                throw new DeploymentFailure("请核对账户并在 Workers 控制台启用 workers.dev 子域名。");
        }
        if (!reply.IsSuccessStatusCode)
            throw new DeploymentFailure($"Cloudflare 拒绝了部署请求（HTTP {(int)reply.StatusCode}）。请检查账户权限和 Workers 免费计划用量。");
        using var document = JsonDocument.Parse(await reply.Content.ReadAsByteArrayAsync(cancellationToken));
        var root = document.RootElement;
        if (!root.GetProperty("success").GetBoolean())
            throw new DeploymentFailure("Cloudflare 未完成请求，请核对账户和 Workers 权限。");
        return root.GetProperty("result").Clone();
    }
}
