using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using Hinge.Core;

namespace Hinge.Tests;

public class DesktopRelayDeploymentTests
{
    private const string Id = "0123456789abcdef0123456789abcdef";
    private const string Credential = "demo-only-not-a-real-account-token";

    private sealed class Api(Func<HttpRequestMessage, Task<HttpResponseMessage>> reply) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Assert.Equal("https", request.RequestUri!.Scheme);
            Assert.Equal("api.cloudflare.com", request.RequestUri.Host);
            Assert.StartsWith($"/client/v4/accounts/{Id}/workers/", request.RequestUri.AbsolutePath);
            Assert.Equal("Bearer " + Credential, request.Headers.Authorization!.ToString());
            Assert.DoesNotContain(Credential, request.RequestUri.AbsoluteUri);
            return reply(request);
        }
    }

    private static HttpResponseMessage Ok(object result) =>
        new(HttpStatusCode.OK) { Content = JsonContent.Create(new { success = true, result }) };

    [Fact]
    public async Task CreatesOneDedicatedWorkerWithTwoSecretsAndSqliteNamespace()
    {
        var calls = new List<string>();
        string? phone = null, host = null;
        using var api = new DesktopRelayDeployment(new Api(async request =>
        {
            var relative = request.RequestUri!.AbsolutePath.Split("/workers/")[1];
            calls.Add(request.Method + " " + relative);
            switch (calls.Count)
            {
                case 1: return Ok(new { subdomain = "example" });
                case 2: return new HttpResponseMessage(HttpStatusCode.NotFound);
                case 3:
                {
                    var parts = Assert.IsType<MultipartFormDataContent>(request.Content).ToArray();
                    Assert.Equal(2, parts.Length);
                    var metadata = await parts[0].ReadAsStringAsync();
                    Assert.DoesNotContain(Credential, metadata);
                    using var document = JsonDocument.Parse(metadata);
                    var root = document.RootElement;
                    Assert.Equal("desktop.mjs", root.GetProperty("main_module").GetString());
                    Assert.Equal("HingeDesktop", root.GetProperty("migrations").GetProperty("steps")[0]
                        .GetProperty("new_sqlite_classes")[0].GetString());
                    var bindings = root.GetProperty("bindings").EnumerateArray()
                        .ToDictionary(item => item.GetProperty("name").GetString()!);
                    Assert.Equal("durable_object_namespace", bindings["DESKTOP"].GetProperty("type").GetString());
                    Assert.Equal("secret_text", bindings["HOST_KEY"].GetProperty("type").GetString());
                    Assert.Equal("secret_text", bindings["PHONE_KEY"].GetProperty("type").GetString());
                    host = bindings["HOST_KEY"].GetProperty("text").GetString();
                    phone = bindings["PHONE_KEY"].GetProperty("text").GetString();
                    var script = await parts[1].ReadAsStringAsync();
                    Assert.Equal("application/javascript+module", parts[1].Headers.ContentType?.MediaType);
                    Assert.Contains("export class HingeDesktop", script);
                    Assert.DoesNotContain(Credential, script);
                    Assert.DoesNotContain(phone!, script);
                    Assert.DoesNotContain(host!, script);
                    return Ok(new { id = relative.Split('/')[1] });
                }
                case 4:
                    using (var state = JsonDocument.Parse(await request.Content!.ReadAsStringAsync()))
                    {
                        Assert.True(state.RootElement.GetProperty("enabled").GetBoolean());
                        Assert.False(state.RootElement.GetProperty("previews_enabled").GetBoolean());
                    }
                    return Ok(new { enabled = true });
                default: throw new InvalidOperationException();
            }
        }));
        var result = await api.DeployAsync($"https://dash.cloudflare.com/{Id}/workers-and-pages", Credential, null, default);
        Assert.True(result.IsValid);
        Assert.Equal(phone, result.PhoneKey);
        Assert.Equal(host, result.HostKey);
        Assert.DoesNotContain(result.PhoneKey, result.ToString());
        Assert.DoesNotContain(result.HostKey, result.ToString());
        Assert.False((result with { Host = result.Host + ".other.com" }).IsValid);
        Assert.False((result with { HostKey = result.PhoneKey }).IsValid);
        var scriptPath = "scripts/" + result.Host.Split('.')[0];
        Assert.Equal(new[] { "GET subdomain", $"GET {scriptPath}/settings", $"PUT {scriptPath}", $"POST {scriptPath}/subdomain" }, calls);
    }

    [Theory]
    [InlineData("https://dash.cloudflare.com.example/0123456789abcdef0123456789abcdef")]
    [InlineData("../workers")]
    [InlineData("https://example@dash.cloudflare.com/0123456789abcdef0123456789abcdef")]
    public void RejectsAmbiguousAccounts(string invalid) =>
        Assert.Throws<InvalidOperationException>(() => DesktopRelayDeployment.Account(invalid));

    [Theory]
    [InlineData(403)]
    [InlineData(302)]
    [InlineData(429)]
    [InlineData(200)]
    public async Task NeverReplacesExistingWorkerOrDisclosesFailureBody(int status)
    {
        int calls = 0;
        using var api = new DesktopRelayDeployment(new Api(request =>
        {
            calls++;
            Assert.Equal(HttpMethod.Get, request.Method);
            return Task.FromResult(calls == 1 ? Ok(new { subdomain = "example" }) : status == 200
                ? Ok(new { id = "already-exists" })
                : new HttpResponseMessage((HttpStatusCode)status) { Content = new StringContent(Credential) });
        }));
        var failure = await Assert.ThrowsAsync<InvalidOperationException>(() => api.DeployAsync(Id, Credential, null, default));
        Assert.DoesNotContain(Credential, failure.ToString());
        Assert.Equal(2, calls);
        if (status == 200) Assert.Contains("已存在", failure.Message);
    }

    [Fact]
    public async Task PartialDeploymentShowsNameForCleanupAndNeverRecordsApiToken()
    {
        int calls = 0;
        using var api = new DesktopRelayDeployment(new Api(request => Task.FromResult(++calls switch
        {
            1 => Ok(new { subdomain = "example" }),
            2 => new HttpResponseMessage(HttpStatusCode.NotFound),
            3 => Ok(new { id = "new" }),
            _ => new HttpResponseMessage(HttpStatusCode.Forbidden) { Content = new StringContent(Credential) }
        })));
        var failure = await Assert.ThrowsAsync<InvalidOperationException>(() => api.DeployAsync(Id, Credential, null, default));
        Assert.Equal(4, calls);
        Assert.Contains("hinge-desktop-", failure.Message);
        Assert.DoesNotContain(Credential, failure.ToString());
    }
}
