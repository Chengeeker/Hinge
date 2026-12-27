using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using Hinge.Core;

namespace Hinge.Tests;

public class CloudRelayUnifiedTests
{
    private const string AccountId = "0123456789abcdef0123456789abcdef";
    private const string ApiToken = "demo-only-unified-relay-api-token";

    private sealed class MockCloudflareApi(Func<HttpRequestMessage, Task<HttpResponseMessage>> reply) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Assert.Equal("https", request.RequestUri!.Scheme);
            Assert.Equal("api.cloudflare.com", request.RequestUri.Host);
            Assert.Equal("Bearer " + ApiToken, request.Headers.Authorization!.ToString());
            return reply(request);
        }
    }

    private static HttpResponseMessage Ok(object result) =>
        new(HttpStatusCode.OK) { Content = JsonContent.Create(new { success = true, result }) };

    [Fact]
    public async Task UnifiedDeploymentCreatesPrivateBucketWorkerDoSecretCronAndSubdomain()
    {
        var steps = new List<string>();
        string? adminSecret = null;
        string? bucketName = null;
        using var deployer = new CloudRelayDeployment(new MockCloudflareApi(async req =>
        {
            var path = req.RequestUri!.AbsolutePath.Replace($"/client/v4/accounts/{AccountId}/", "");
            steps.Add($"{req.Method} {path}");
            return steps.Count switch
            {
                1 => Ok(new { subdomain = "example" }),
                2 => new HttpResponseMessage(HttpStatusCode.NotFound),
                3 => new HttpResponseMessage(HttpStatusCode.NotFound),
                4 => Ok(new { name = bucketName = (await req.Content!.ReadFromJsonAsync<JsonElement>()).GetProperty("name").GetString() }),
                5 => await VerifyWorkerUpload(req, bucketName!, outSecret => adminSecret = outSecret),
                6 => Ok(new[] { new { cron = "17 * * * *" } }),
                7 => Ok(new { enabled = true }),
                _ => throw new InvalidOperationException($"Unexpected call: {req.Method} {path}")
            };
        }));

        var result = await deployer.DeployAsync($"https://dash.cloudflare.com/{AccountId}/workers-and-pages", ApiToken, null, default);
        Assert.StartsWith("https://hinge-relay-", result.Endpoint);
        Assert.EndsWith(".example.workers.dev", result.Endpoint);
        Assert.Equal(result.WorkerName, result.BucketName);
        Assert.Equal(bucketName, result.BucketName);
        Assert.Equal(adminSecret, result.AdminToken);
        Assert.Equal(32, CloudRelayCrypto.DecodeKey(result.RelayEncryptionKey).Length);
        Assert.DoesNotContain(result.AdminToken, result.ToString());
        Assert.Equal(7, steps.Count);
    }

    private static async Task<HttpResponseMessage> VerifyWorkerUpload(
        HttpRequestMessage req, string expectedBucket, Action<string> captureAdmin)
    {
        var parts = Assert.IsType<MultipartFormDataContent>(req.Content).ToArray();
        Assert.Equal(2, parts.Length);
        var metadata = await parts[0].ReadAsStringAsync();
        Assert.DoesNotContain(ApiToken, metadata);
        using var doc = JsonDocument.Parse(metadata);
        var root = doc.RootElement;
        Assert.Equal("hinge-relay-worker.mjs", root.GetProperty("main_module").GetString());
        Assert.Equal("HingeRelayHub", root.GetProperty("migrations").GetProperty("steps")[0]
            .GetProperty("new_sqlite_classes")[0].GetString());
        var bindings = root.GetProperty("bindings").EnumerateArray()
            .ToDictionary(b => b.GetProperty("name").GetString()!);
        Assert.Equal("r2_bucket", bindings["BUCKET"].GetProperty("type").GetString());
        Assert.Equal(expectedBucket, bindings["BUCKET"].GetProperty("bucket_name").GetString());
        Assert.Equal("durable_object_namespace", bindings["HUB"].GetProperty("type").GetString());
        Assert.Equal("secret_text", bindings["RELAY_ADMIN_TOKEN"].GetProperty("type").GetString());
        captureAdmin(bindings["RELAY_ADMIN_TOKEN"].GetProperty("text").GetString()!);
        var script = await parts[1].ReadAsStringAsync();
        Assert.Contains("HingeRelayHub", script);
        Assert.DoesNotContain(ApiToken, script);
        return Ok(new { id = expectedBucket });
    }

    [Fact]
    public void PresenceCryptoRoundTripsAndRejectsWrongKeyOrSenderOrKind()
    {
        var key = CloudRelayCrypto.GenerateEncryptionKey();
        var otherKey = CloudRelayCrypto.GenerateEncryptionKey();
        var sender = CloudRelayCrypto.ComputeRelayDeviceId(key, "win-device-1");
        var json = "{\"v\":1,\"online\":true,\"platform\":\"windows\"}";

        var sealedEnvelope = CloudRelayPresenceCrypto.Seal(key, sender, "presence", json);
        Assert.StartsWith("v1.", sealedEnvelope);
        Assert.DoesNotContain("windows", sealedEnvelope);
        Assert.Equal(json, CloudRelayPresenceCrypto.TryOpen(key, sender, "presence", sealedEnvelope));
        Assert.Null(CloudRelayPresenceCrypto.TryOpen(otherKey, sender, "presence", sealedEnvelope));
        Assert.Null(CloudRelayPresenceCrypto.TryOpen(key, "other-sender-id", "presence", sealedEnvelope));
        Assert.Null(CloudRelayPresenceCrypto.TryOpen(key, sender, "signal", sealedEnvelope));
        Assert.Null(CloudRelayPresenceCrypto.TryOpen(key, sender, "presence", sealedEnvelope[..^2] + "AA"));
    }

    [Fact]
    public void UnifiedDesktopRelayConfigReusesCloudRelayWithoutLeakingDeviceToken()
    {
        var key = CloudRelayCrypto.GenerateEncryptionKey();
        var settings = new CloudRelaySettings
        {
            Enabled = true,
            Endpoint = "https://hinge-relay-abc123.example.workers.dev",
            DeviceToken = "secret-device-token-123456",
            RelayEncryptionKey = key
        };
        var unified = DesktopRelayConfig.FromUnified(settings, "win-pc-01");
        Assert.NotNull(unified);
        Assert.True(unified!.Unified);
        Assert.True(unified.IsValid);
        Assert.Equal("hinge-relay-abc123.example.workers.dev", unified.Host);
        Assert.Equal(CloudRelayCrypto.ComputeRelayDeviceId(key, "win-pc-01"), unified.PhoneKey);
        Assert.DoesNotContain(settings.DeviceToken, unified.ToString());
        Assert.DoesNotContain(settings.DeviceToken, unified.PhoneKey);
    }

    [Fact]
    public async Task UpgradeAsyncReplacesWorkerInPlaceAndPreservesExistingBindings()
    {
        Assert.Equal("hinge-relay-0123456789abcdef",
            CloudRelayDeployment.ExtractManagedWorkerName("https://hinge-relay-0123456789abcdef.example.workers.dev"));
        Assert.Null(CloudRelayDeployment.ExtractManagedWorkerName("https://custom.example.com"));

        var calls = new List<string>();
        using var deployer = new CloudRelayDeployment(new MockCloudflareApi(async req =>
        {
            var path = req.RequestUri!.AbsolutePath.Replace($"/client/v4/accounts/{AccountId}/", "");
            calls.Add($"{req.Method} {path}");
            var parts = Assert.IsType<MultipartFormDataContent>(req.Content).ToArray();
            var metadata = await parts[0].ReadAsStringAsync();
            Assert.DoesNotContain("RELAY_ADMIN_TOKEN", metadata);
            Assert.Contains("keep_bindings", metadata);
            return Ok(new { id = "hinge-relay-0123456789abcdef" });
        }));

        await deployer.UpgradeAsync(AccountId, ApiToken, "hinge-relay-0123456789abcdef", null, default);
        Assert.Equal(new[] { "PUT workers/scripts/hinge-relay-0123456789abcdef" }, calls);
    }
}
