using System.Net;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json;
using Hinge.Core;

namespace Hinge.Tests;

public class CloudRelayRecoveryTests : IDisposable
{
    private readonly string _root = Directory.CreateTempSubdirectory("hinge-relay-").FullName;
    private readonly CloudRelaySettings _settings = new()
    {
        Enabled = true,
        Endpoint = "https://relay.example",
        DeviceToken = "test-device",
        RelayEncryptionKey = CloudRelayCrypto.GenerateEncryptionKey()
    };

    public void Dispose() => Directory.Delete(_root, recursive: true);

    private sealed class Handler(Func<HttpRequestMessage, HttpResponseMessage> send) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token) =>
            Task.FromResult(send(request));
    }

    private static HttpResponseMessage Json(object payload) => new(HttpStatusCode.OK)
    {
        Content = JsonContent.Create(payload)
    };

    private static HttpResponseMessage Health() => Json(new
    {
        service = "hinge-relay", apiVersion = 1, configSchemaVersion = 1,
        relayVersion = "1.1.0", serverTime = 1700000000, maxTtlHours = 2
    });

    [Fact]
    public void CredentialsAndPollIntervalsRespectIdentityAndRateLimits()
    {
        var same = _settings.WithConfiguration(_settings.Endpoint + "/", _settings.RelayEncryptionKey, false);
        Assert.Equal(_settings.DeviceToken, same.DeviceToken);
        Assert.Empty(same.WithConfiguration("https://other.example", same.RelayEncryptionKey, true).DeviceToken);
        Assert.Empty(same.WithConfiguration(same.Endpoint, CloudRelayCrypto.GenerateEncryptionKey(), true).DeviceToken);
        var schedule = new CloudRelayPollSchedule();
        Assert.Equal(new[] { 30, 60, 120, 300, 300 }, Enumerable.Range(0, 5)
            .Select(_ => (int)schedule.Next(false).TotalSeconds).ToArray());
        Assert.Equal(TimeSpan.FromSeconds(30), schedule.Next(true));
        Assert.Equal(TimeSpan.FromMinutes(5), schedule.Next(false,
            new CloudRelayException(HttpStatusCode.Unauthorized, "expired")));
        Assert.Equal(TimeSpan.FromMinutes(10), schedule.Next(true,
            new CloudRelayException(HttpStatusCode.TooManyRequests, "limited") { RetryAfter = TimeSpan.FromMinutes(10) }));
    }

    [Fact]
    public async Task HealthValidatesV1AndTransientRetriesAreBounded()
    {
        int requests = 0;
        using var http = new HttpClient(new Handler(request =>
        {
            Assert.Null(request.Headers.Authorization);
            return ++requests switch
            {
                1 => new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent("<html>ok</html>") },
                2 => Json(new { service = "hinge-relay", apiVersion = 2, configSchemaVersion = 1, relayVersion = "2" }),
                3 => Json(new { service = "hinge-relay", apiVersion = 1, configSchemaVersion = 1, relayVersion = "1.0.2" }),
                _ => new HttpResponseMessage(HttpStatusCode.ServiceUnavailable)
            };
        }));
        using var client = new CloudRelayClient(http);
        Assert.False(await client.CheckHealthAsync(_settings.Endpoint));
        Assert.False(await client.CheckHealthAsync(_settings.Endpoint));
        Assert.Equal("1.0.2", (await client.GetHealthAsync(_settings.Endpoint)).RelayVersion);
        Assert.False(await client.CheckHealthAsync(_settings.Endpoint));
        Assert.Equal(6, requests);
    }

    [Fact]
    public async Task InterruptedUploadResumesMissingPartAndReplaysOnlyCompletion()
    {
        var path = Path.Combine(_root, "send.bin");
        await File.WriteAllBytesAsync(path, new byte[CloudRelayConstants.PartSize + 1]);
        int sessions = 0, first = 0, second = 0, completions = 0;
        string? id = null, completeRequest = null;
        using var http = new HttpClient(new Handler(request =>
        {
            var route = request.RequestUri!.AbsolutePath;
            if (route == "/v1/health") return Health();
            if (route == "/v1/transfers")
            {
                using var body = JsonDocument.Parse(request.Content!.ReadAsStringAsync().GetAwaiter().GetResult());
                id ??= body.RootElement.GetProperty("transferId").GetString();
                Assert.Equal(id, body.RootElement.GetProperty("transferId").GetString());
                Assert.Equal(1700007200L, body.RootElement.GetProperty("expiresAt").GetInt64());
                sessions++;
                if (sessions == 1)
                    return Json(new { transferId = id, uploadId = "test", partSize = CloudRelayConstants.PartSize, partCount = 2 });
                return Json(new
                {
                    transferId = id, uploadId = "test", partSize = CloudRelayConstants.PartSize, partCount = 2,
                    expiresAt = 1700007200, createdAt = 1700000001, uploadedParts = new[] { new { partNumber = 1, etag = "a" } }
                });
            }
            if (route.EndsWith("/parts/1"))
            {
                first++;
                return Json(new { partNumber = 1, etag = "a" });
            }
            if (route.EndsWith("/parts/2"))
            {
                second++;
                if (second == 1) return new HttpResponseMessage(HttpStatusCode.Conflict);
                return Json(new { partNumber = 2, etag = "b" });
            }
            Assert.Equal($"/v1/transfers/{id}/complete", route);
            var json = request.Content!.ReadAsStringAsync().GetAwaiter().GetResult();
            completeRequest ??= json;
            Assert.Equal(completeRequest, json);
            if (++completions == 1) return new HttpResponseMessage(HttpStatusCode.Conflict);
            return Json(new { transferId = id, status = "delivered" });
        }));
        using var client = new CloudRelayClient(http);
        CloudRelayTransferService Restart() => new(client, _root);
        await Assert.ThrowsAsync<CloudRelayException>(() =>
            Restart().SendWithStatusAsync(_settings, "a", "b", path, pendingId: "original"));
        await Assert.ThrowsAsync<CloudRelayException>(() =>
            Restart().SendWithStatusAsync(_settings, "a", "b", path, pendingId: "retry"));
        var done = await Restart().SendWithStatusAsync(_settings, "a", "b", path, pendingId: "final");
        Assert.Equal(new[] { "original", "retry" }, done.ResumedPendingIds);
        Assert.Equal(id, done.TransferId);
        Assert.True(done.Delivered);
        Assert.Equal((2, 1, 2, 2), (sessions, first, second, completions));
        Assert.Empty(Directory.GetFiles(_root, "*.json"));
    }

    [Fact]
    public void ResumedUploadSettlesOnlyItsOwnFileAndPreviousBatches()
    {
        var file = Path.Combine(_root, "a");
        var other = Path.Combine(_root, "b");
        File.WriteAllText(file, "a");
        File.WriteAllText(other, "b");
        var path = Path.Combine(_root, "queue.json");
        var queue = new PendingFileSendStore(path);
        var first = queue.Enqueue("phone", [file, other], "Pictures");
        var retry = queue.Enqueue("phone", [file]);
        var unrelated = queue.Enqueue("phone", [file]);
        var differentDevice = queue.Enqueue("elsewhere", [file]);
        File.Delete(other);
        Assert.True(queue.SettleRelayRetry("phone", file, [first.Id, retry.Id, differentDevice.Id]));
        var remaining = new PendingFileSendStore(path).GetAll().ToDictionary(item => item.Id);
        Assert.Equal("Pictures", remaining[first.Id].DestinationPath);
        Assert.Equal(other, Assert.Single(remaining[first.Id].FilePaths));
        Assert.False(remaining.ContainsKey(retry.Id));
        Assert.Equal(file, Assert.Single(remaining[unrelated.Id].FilePaths));
        Assert.Equal(file, Assert.Single(remaining[differentDevice.Id].FilePaths));
    }

    [Fact]
    public async Task ChangedBytesWithOriginalLengthAndTimestampGetANewId()
    {
        var path = Path.Combine(_root, "source");
        var ids = new List<string>();
        using var http = new HttpClient(new Handler(request =>
        {
            if (request.RequestUri!.AbsolutePath == "/v1/health") return Health();
            using var body = JsonDocument.Parse(request.Content!.ReadAsStringAsync().GetAwaiter().GetResult());
            ids.Add(body.RootElement.GetProperty("transferId").GetString()!);
            return new HttpResponseMessage(HttpStatusCode.Conflict);
        }));
        using var client = new CloudRelayClient(http);
        foreach (var text in new[] { "same", "same", "edit" })
        {
            await File.WriteAllTextAsync(path, text);
            File.SetLastWriteTimeUtc(path, DateTime.UnixEpoch.AddDays(20000));
            var service = new CloudRelayTransferService(client, _root);
            await Assert.ThrowsAsync<CloudRelayException>(() => service.SendFileAsync(_settings, "a", "b", path));
        }
        Assert.Equal(ids[0], ids[1]);
        Assert.NotEqual(ids[1], ids[2]);
    }

    [Fact]
    public async Task InboxSkipsInvalidPageEntriesResumesAndOnlyRepeatsFailedAck()
    {
        var key = _settings.RelayEncryptionKey;
        var sender = CloudRelayCrypto.ComputeRelayDeviceId(key, "a");
        var receiver = CloudRelayCrypto.ComputeRelayDeviceId(key, "b");
        var id = Guid.NewGuid().ToString();
        var transferKey = CloudRelayCrypto.DeriveTransferKey(key, id, sender, receiver);
        byte[] data = new byte[CloudRelayConstants.PartSize + 1];
        data[^1] = 23;
        var encrypted = CloudRelayCrypto.EncryptMetadata(new CloudRelayFileMetadata
        {
            FileName = "received.bin", FileSize = data.Length,
            Sha256 = Convert.ToHexString(SHA256.HashData(data))
        }, transferKey, id, sender, receiver);
        var manifest = new CloudRelayManifest
        {
            TransferId = id, SenderRelayDeviceId = sender, ReceiverRelayDeviceId = receiver,
            PartCount = 2, PartSize = CloudRelayConstants.PartSize, CiphertextSize = data.Length + 32,
            MetadataCiphertext = encrypted.Ciphertext, MetadataNonce = encrypted.Nonce, MetadataTag = encrypted.Tag
        };
        int first = 0, second = 0, ack = 0;
        using var http = new HttpClient(new Handler(request =>
        {
            var uri = request.RequestUri!;
            if (uri.AbsolutePath == "/v1/inbox")
            {
                if (uri.Query.Length == 0)
                    return Json(new { items = new object[] { "bad", manifest with { TransferId = Guid.NewGuid().ToString() } }, cursor = "a+b/c" });
                Assert.Equal("?cursor=a%2Bb%2Fc", uri.Query);
                return Json(new { items = new[] { manifest }, cursor = "a+b/c" });
            }
            if (uri.AbsolutePath.EndsWith("/ack"))
            {
                if (++ack == 1) return new HttpResponseMessage(HttpStatusCode.Conflict);
                return Json(new { transferId = id, status = "delivered" });
            }
            int part = uri.AbsolutePath.EndsWith("/1") ? 1 : 2;
            if (part == 1) first++;
            else if (++second == 1) return new HttpResponseMessage(HttpStatusCode.Conflict);
            var plain = part == 1 ? data.AsSpan(0, CloudRelayConstants.PartSize) : data.AsSpan(CloudRelayConstants.PartSize);
            return new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new ByteArrayContent(CloudRelayCrypto.EncryptPart(plain, transferKey, id, sender, receiver, part))
            };
        }));
        using var client = new CloudRelayClient(http);
        Task<IReadOnlyList<CloudRelayReceiveResult>> Poll() => new CloudRelayTransferService(client, _root)
            .ReceiveInboxAsync(_settings, "b", _root, allowedSenderRelayDeviceIds: new HashSet<string> { sender });
        Assert.Empty(await Poll());
        var saved = Assert.Single(await Poll());
        Assert.Equal(id, saved.TransferId);
        Assert.True(data.SequenceEqual(await File.ReadAllBytesAsync(saved.FilePath)));
        Assert.Empty(await Poll());
        Assert.Single(Directory.GetFiles(_root));
        Assert.Equal((1, 2, 2), (first, second, ack));
    }
}
