using System.Globalization;
using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Xml;

namespace Hinge.Core;

public sealed class QiliAccount
{
    public string Server { get; }
    public string Username { get; }
    public string DeviceSecret { get; }

    public QiliAccount(string server, string username, string deviceSecret)
    {
        Server = server;
        Username = username;
        DeviceSecret = deviceSecret;
    }

    public override string ToString() => "QiliAccount(…)";
}

public sealed record QiliCollection(string Id, string Path, string Name, long? Color, bool ReadOnly);

public sealed record QiliRemoteEvent(string Path, string Etag, string Ics);
public sealed record QiliImportSummary(int Added, int Skipped, int Failed);
public sealed record QiliDeviceInfo(string Id, string Name, long CreatedMs);
public sealed record QiliGoogleInfo(bool Connected, long LastSyncMs, string Error);

public sealed class QiliSyncException(string message, bool retryable = false, bool conflict = false) : Exception(message)
{
    public bool Retryable { get; } = retryable;
    public bool Conflict { get; } = conflict;
}

/// <summary>
/// Direct HTTPS CalDAV client for Qili (栖历). Mirrors Qili's DavClient.kt security rules:
/// no redirects, strict root origin, PBKDF2-HMAC-SHA256 600k web login issuing a revocable device key,
/// X-Qili-Auth header verification for 32-hex inputs, and DTD-free XML parsing.
/// </summary>
public sealed class QiliCalDavClient
{
    private const string DavNs = "DAV:";
    private const string CalDavNs = "urn:ietf:params:xml:ns:caldav";
    private const string AppleIcalNs = "http://apple.com/ns/ical/";
    private const int MaxIcsBytes = 512 * 1024;
    private static readonly Regex DeviceKeyRegex = new("^[a-f0-9]{32}$", RegexOptions.Compiled);
    private static readonly Regex Hex64Regex = new("^[0-9a-f]{64}$", RegexOptions.Compiled);
    private static readonly Regex StrongTagRegex = new("^\"[a-zA-Z0-9._-]{1,128}\"$", RegexOptions.Compiled);
    private static readonly Regex HttpsRootRegex = new(@"^https://[^/?#@\\\s]+/?$", RegexOptions.Compiled | RegexOptions.IgnoreCase);
    private static readonly Regex LocalHttpRootRegex = new(@"^http://(?:127\.0\.0\.1|localhost)(?::\d{1,5})?/?$", RegexOptions.Compiled | RegexOptions.IgnoreCase);

    private readonly HttpClient _http;
    private readonly bool _allowLocalHttp;

    public QiliCalDavClient(HttpClient? httpClient = null, bool allowLocalHttp = false)
    {
        _allowLocalHttp = allowLocalHttp;
        _http = httpClient ?? new HttpClient(new SocketsHttpHandler
        {
            AllowAutoRedirect = false,
            AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate,
            ConnectTimeout = TimeSpan.FromSeconds(15),
        })
        {
            Timeout = TimeSpan.FromSeconds(60),
        };
    }

    public string NormalizeOrigin(string input)
    {
        var raw = (input ?? string.Empty).Trim();
        if (!raw.Contains("://", StringComparison.Ordinal))
            raw = "https://" + raw;

        var ok = HttpsRootRegex.IsMatch(raw) || (_allowLocalHttp && LocalHttpRootRegex.IsMatch(raw));
        if (!ok || !Uri.TryCreate(raw, UriKind.Absolute, out var uri))
            throw new QiliSyncException("请填写栖历的 HTTPS 根地址，例如 https://qili.example.com");

        return uri.GetLeftPart(UriPartial.Authority).TrimEnd('/');
    }

    public static bool IsQiliDavMirrorName(string? name, string? configuredOrigin)
    {
        if (string.IsNullOrWhiteSpace(name)) return false;
        var lower = name.Trim().TrimEnd('/').ToLowerInvariant();
        if (!string.IsNullOrWhiteSpace(configuredOrigin))
        {
            var origin = configuredOrigin.Trim().TrimEnd('/').ToLowerInvariant();
            if (lower.StartsWith(origin + "/dav/calendars/", StringComparison.Ordinal))
                return true;
        }
        return lower.Contains("/dav/calendars/", StringComparison.Ordinal) &&
            lower.Contains("qili", StringComparison.Ordinal);
    }

    public async Task<QiliAccount> LoginAsync(
        string server,
        string username,
        string password,
        string deviceLabel = "Hinge Windows",
        CancellationToken cancellationToken = default)
    {
        var origin = NormalizeOrigin(server);
        var user = (username ?? string.Empty).Trim().Normalize(NormalizationForm.FormC);
        if (user is "" or "." or ".." || user.Length > 40 || user.Any(c => char.IsControl(c) || c is ':' or '/' or '\\'))
            throw new QiliSyncException("请检查栖历用户名");
        if (string.IsNullOrEmpty(password))
            throw new QiliSyncException("请输入网页密码或设备密码");

        if (DeviceKeyRegex.IsMatch(password))
        {
            var candidate = new QiliAccount(origin, user, password);
            if (await IsReusableDeviceKeyAsync(candidate, cancellationToken))
                return candidate;
        }

        // Web password login: PBKDF2 -> session cookie -> issue revocable per-device password -> logout.
        var saltJson = await SendApiAsync(origin, HttpMethod.Get, "salt", null, null, cancellationToken);
        var salt = saltJson.TryGetProperty("salt", out var saltProp) ? saltProp.GetString() ?? string.Empty : string.Empty;
        if (!Hex64Regex.IsMatch(salt))
            throw new QiliSyncException("服务器未返回有效的登录参数");

        var saltBytes = Encoding.UTF8.GetBytes($"qili:v1:{salt}:{user.ToLowerInvariant()}");
        var proofBytes = Rfc2898DeriveBytes.Pbkdf2(
            Encoding.UTF8.GetBytes(password),
            saltBytes,
            600_000,
            HashAlgorithmName.SHA256,
            32);
        var proof = Convert.ToHexString(proofBytes).ToLowerInvariant();

        using var loginReq = BuildApiRequest(origin, HttpMethod.Post, "login",
            JsonSerializer.Serialize(new { username = user, password = proof }), null);
        string cookie;
        using (var loginResp = await SendSafeAsync(loginReq, cancellationToken))
        {
            EnsureStatus(loginResp, HttpStatusCode.OK, isLoginPost: true);
            var cookies = loginResp.Headers.TryGetValues("Set-Cookie", out var values)
                ? values.Select(v => v.Split(';', 2)[0]).Where(v => Regex.IsMatch(v, "^__Host-qili=[a-f0-9]{64}$")).ToList()
                : [];
            if (cookies.Count != 1)
                throw new QiliSyncException("登录失败，请确认服务器地址指向栖历");
            cookie = cookies[0];
        }

        try
        {
            var label = $"{deviceLabel} · {DateTime.Now:yyyy-MM-dd} · {Guid.NewGuid().ToString("N")[..6]}";
            var devJson = await SendApiAsync(origin, HttpMethod.Post, "devices",
                JsonSerializer.Serialize(new { name = label }), cookie, cancellationToken);
            var secret = devJson.TryGetProperty("password", out var pwProp) ? pwProp.GetString() ?? string.Empty : string.Empty;
            if (!DeviceKeyRegex.IsMatch(secret))
                throw new QiliSyncException("服务器未返回有效的设备密码");
            return new QiliAccount(origin, user, secret);
        }
        finally
        {
            try
            {
                using var logoutReq = BuildApiRequest(origin, HttpMethod.Post, "logout", "{}", cookie);
                using var _ = await _http.SendAsync(logoutReq, cancellationToken);
            }
            catch
            {
                // Best-effort session cleanup.
            }
        }
    }

    public async Task<IReadOnlyList<QiliCollection>> ListCollectionsAsync(
        QiliAccount account,
        CancellationToken cancellationToken = default)
    {
        var origin = NormalizeOrigin(account.Server);
        var home = $"/dav/calendars/{EncodeComponent(account.Username)}/";
        var body = """<D:propfind xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav" xmlns:A="http://apple.com/ns/ical/"><D:prop><D:displayname/><D:resourcetype/><D:current-user-privilege-set/><A:calendar-color/></D:prop></D:propfind>""";
        using var req = BuildDavRequest(origin, home, new HttpMethod("PROPFIND"), body, account, depth: "1");
        using var resp = await SendSafeAsync(req, cancellationToken);
        EnsureStatus(resp, (HttpStatusCode)207);
        var xml = await resp.Content.ReadAsStringAsync(cancellationToken);
        var doc = ParseXmlSafe(xml);

        var result = new List<QiliCollection>();
        foreach (var node in doc.GetElementsByTagName("response", DavNs).Cast<XmlElement>())
        {
            var href = ChildText(node, "href", DavNs);
            if (string.IsNullOrWhiteSpace(href) || !href.StartsWith(home, StringComparison.Ordinal) || href == home)
                continue;
            var prop = FindOkProp(node);
            if (prop == null) continue;
            var resourceType = ChildElement(prop, "resourcetype", DavNs);
            if (resourceType == null || ChildElement(resourceType, "calendar", CalDavNs) == null)
                continue;

            var id = Uri.UnescapeDataString(href[home.Length..].TrimEnd('/'));
            var name = ChildText(prop, "displayname", DavNs);
            var privs = ChildElement(prop, "current-user-privilege-set", DavNs);
            var canWrite = privs != null && privs.GetElementsByTagName("write", DavNs).Count > 0;
            var color = ParseHexColor(ChildText(prop, "calendar-color", AppleIcalNs));
            result.Add(new QiliCollection(
                id,
                href.EndsWith('/') ? href : href + "/",
                string.IsNullOrWhiteSpace(name) ? id : name.Trim(),
                color,
                !canWrite));
        }
        return result.OrderBy(c => c.ReadOnly).ThenBy(c => c.Id, StringComparer.Ordinal).ToList();
    }

    public async Task<IReadOnlyList<QiliRemoteEvent>> ListEventsAsync(
        QiliAccount account,
        QiliCollection collection,
        CancellationToken cancellationToken = default)
    {
        var origin = NormalizeOrigin(account.Server);
        var body = """<D:sync-collection xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav"><D:sync-token/><D:sync-level>1</D:sync-level><D:prop><D:getetag/><C:calendar-data/></D:prop></D:sync-collection>""";
        using var req = BuildDavRequest(origin, collection.Path, new HttpMethod("REPORT"), body, account, depth: "1");
        using var resp = await SendSafeAsync(req, cancellationToken);
        EnsureStatus(resp, (HttpStatusCode)207);
        var xml = await resp.Content.ReadAsStringAsync(cancellationToken);
        var doc = ParseXmlSafe(xml);

        var items = new List<QiliRemoteEvent>();
        foreach (var node in doc.GetElementsByTagName("response", DavNs).Cast<XmlElement>())
        {
            var href = ChildText(node, "href", DavNs);
            if (string.IsNullOrWhiteSpace(href) || !href.StartsWith(collection.Path, StringComparison.Ordinal))
                continue;
            var prop = FindOkProp(node);
            if (prop == null) continue;
            var etag = ChildText(prop, "getetag", DavNs);
            var data = ChildText(prop, "calendar-data", CalDavNs);
            if (string.IsNullOrWhiteSpace(data)) continue;
            items.Add(new QiliRemoteEvent(href, etag, data));
        }
        return items;
    }

    public async Task<IReadOnlyList<UnifiedCalendarEvent>> LoadAllEventsAsync(
        QiliAccount account,
        bool includePersonal,
        bool includeGoogle,
        long rangeStartMs,
        long rangeEndMs,
        CancellationToken cancellationToken = default)
    {
        var collections = await ListCollectionsAsync(account, cancellationToken);
        var expanded = new List<UnifiedCalendarEvent>();
        foreach (var col in collections)
        {
            var isPersonal = string.Equals(col.Id, "personal", StringComparison.OrdinalIgnoreCase);
            var isGoogle = string.Equals(col.Id, "google", StringComparison.OrdinalIgnoreCase);
            if (isPersonal && !includePersonal) continue;
            if (isGoogle && !includeGoogle) continue;

            var sourceKind = isGoogle || col.ReadOnly
                ? CalendarSourceKinds.QiliGoogle
                : CalendarSourceKinds.QiliPersonal;
            var displayName = isPersonal ? "个人日历" : isGoogle ? "Google 订阅" : col.Name;
            var color = col.Color ?? (isGoogle ? 0xFF4285F4L : 0xFF185846L);

            var remotes = await ListEventsAsync(account, col, cancellationToken);
            foreach (var remote in remotes)
            {
                try
                {
                    var parsed = QiliIcal.Parse(remote.Ics);
                    expanded.AddRange(QiliIcal.ExpandToRange(
                        parsed,
                        $"qili:{col.Id}",
                        sourceKind,
                        displayName,
                        col.ReadOnly,
                        color,
                        remote.Etag,
                        remote.Path,
                        rangeStartMs,
                        rangeEndMs));
                }
                catch
                {
                    // Skip single malformed ICS resource instead of failing the whole calendar.
                }
            }
        }
        return expanded;
    }

    public async Task<QiliRemoteEvent> PutEventAsync(
        QiliAccount account,
        string? existingPath,
        string? existingEtag,
        string uid,
        string ics,
        CancellationToken cancellationToken = default)
    {
        var origin = NormalizeOrigin(account.Server);
        var bytes = Encoding.UTF8.GetBytes(ics);
        if (bytes.Length > MaxIcsBytes)
            throw new QiliSyncException("单条日程超过 512 KiB，未上传");

        var collection = $"/dav/calendars/{EncodeComponent(account.Username)}/personal/";
        string path;
        if (string.IsNullOrEmpty(existingPath) && string.IsNullOrEmpty(existingEtag))
        {
            var hash = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(uid))).ToLowerInvariant();
            path = collection + hash + ".ics";
        }
        else
        {
            if (string.IsNullOrEmpty(existingPath) || !existingPath.StartsWith(collection, StringComparison.Ordinal) ||
                string.IsNullOrEmpty(existingEtag) || !StrongTagRegex.IsMatch(existingEtag))
                throw new QiliSyncException("缺少日程版本，请重新刷新后再试");
            path = existingPath;
        }

        using var req = new HttpRequestMessage(HttpMethod.Put, origin + path);
        AttachBasicAuth(req, account);
        req.Headers.TryAddWithoutValidation(
            existingEtag is null ? "If-None-Match" : "If-Match",
            existingEtag ?? "*");
        req.Content = new StringContent(ics, Encoding.UTF8, "text/calendar");

        using var resp = await SendSafeAsync(req, cancellationToken);
        EnsureStatus(resp, existingEtag is null ? HttpStatusCode.Created : HttpStatusCode.NoContent);
        var newEtag = resp.Headers.ETag?.ToString() ?? string.Empty;
        return new QiliRemoteEvent(path, newEtag, ics);
    }

    public async Task<QiliRemoteEvent> GetEventAsync(
        QiliAccount account,
        string davPath,
        CancellationToken cancellationToken = default)
    {
        var origin = NormalizeOrigin(account.Server);
        using var req = new HttpRequestMessage(HttpMethod.Get, origin + davPath);
        AttachBasicAuth(req, account);
        using var resp = await SendSafeAsync(req, cancellationToken);
        EnsureStatus(resp, HttpStatusCode.OK);
        var etag = resp.Headers.ETag?.ToString() ?? string.Empty;
        var ics = await resp.Content.ReadAsStringAsync(cancellationToken);
        return new QiliRemoteEvent(davPath, etag, ics);
    }

    public async Task DeleteEventAsync(
        QiliAccount account,
        string davPath,
        string? etag,
        CancellationToken cancellationToken = default)
    {
        var origin = NormalizeOrigin(account.Server);
        using var req = new HttpRequestMessage(HttpMethod.Delete, origin + davPath);
        AttachBasicAuth(req, account);
        if (!string.IsNullOrWhiteSpace(etag))
            req.Headers.TryAddWithoutValidation("If-Match", etag);
        using var resp = await SendSafeAsync(req, cancellationToken);
        if (resp.StatusCode is HttpStatusCode.OK or HttpStatusCode.NoContent or HttpStatusCode.NotFound) return;
        EnsureStatus(resp, HttpStatusCode.NoContent);
    }

    public async Task<string> ExportCalendarIcsAsync(
        QiliAccount account,
        string collectionId,
        CancellationToken cancellationToken = default)
    {
        var collections = await ListCollectionsAsync(account, cancellationToken);
        var col = collections.FirstOrDefault(c => string.Equals(c.Id, collectionId, StringComparison.OrdinalIgnoreCase))
            ?? throw new QiliSyncException($"未找到目标日历集合：{collectionId}");
        var events = await ListEventsAsync(account, col, cancellationToken);
        return QiliIcal.MergeCalendarIcs(events.Select(e => e.Ics));
    }

    public async Task<QiliImportSummary> ImportIcsEventsAsync(
        QiliAccount account,
        string icsText,
        CancellationToken cancellationToken = default)
    {
        var items = QiliIcal.SplitCalendarIcs(icsText);
        int added = 0, skipped = 0, failed = 0;
        foreach (var (uid, eventIcs) in items)
        {
            try
            {
                await PutEventAsync(account, null, null, uid, eventIcs, cancellationToken);
                added++;
            }
            catch (QiliSyncException ex) when (ex.Conflict)
            {
                skipped++;
            }
            catch
            {
                failed++;
            }
        }
        return new QiliImportSummary(added, skipped, failed);
    }

    public async Task<T> WithWebSessionAsync<T>(
        string server,
        string username,
        string webPassword,
        Func<string, string, Task<T>> action,
        CancellationToken cancellationToken = default)
    {
        var origin = NormalizeOrigin(server);
        var user = (username ?? string.Empty).Trim().Normalize(NormalizationForm.FormC);
        if (string.IsNullOrEmpty(webPassword))
            throw new QiliSyncException("请输入栖历网页密码");

        var saltJson = await SendApiAsync(origin, HttpMethod.Get, "salt", null, null, cancellationToken);
        var salt = saltJson.TryGetProperty("salt", out var sp) ? sp.GetString() ?? string.Empty : string.Empty;
        if (!Hex64Regex.IsMatch(salt))
            throw new QiliSyncException("服务器未返回有效的登录参数");

        var saltBytes = Encoding.UTF8.GetBytes($"qili:v1:{salt}:{user.ToLowerInvariant()}");
        var proofBytes = Rfc2898DeriveBytes.Pbkdf2(Encoding.UTF8.GetBytes(webPassword), saltBytes, 600_000, HashAlgorithmName.SHA256, 32);
        var proof = Convert.ToHexString(proofBytes).ToLowerInvariant();

        using var loginReq = BuildApiRequest(origin, HttpMethod.Post, "login", JsonSerializer.Serialize(new { username = user, password = proof }), null);
        string cookie;
        using (var loginResp = await SendSafeAsync(loginReq, cancellationToken))
        {
            EnsureStatus(loginResp, HttpStatusCode.OK, isLoginPost: true);
            var cookies = loginResp.Headers.TryGetValues("Set-Cookie", out var values) ? values : [];
            cookie = cookies.Select(v => v.Split(';')[0])
                .SingleOrDefault(v => Regex.IsMatch(v, "^__Host-qili=[a-f0-9]{64}$"))
                ?? throw new QiliSyncException("网页登录失败，请确认填写的是网页密码");
        }
        try
        {
            return await action(origin, cookie);
        }
        finally
        {
            try
            {
                using var logoutReq = BuildApiRequest(origin, HttpMethod.Post, "logout", "{}", cookie);
                using var _ = await SendSafeAsync(logoutReq, CancellationToken.None);
            }
            catch { }
        }
    }

    public async Task<(QiliGoogleInfo Google, List<QiliDeviceInfo> Devices)> FetchWebStateAsync(
        string origin,
        string cookie,
        CancellationToken cancellationToken = default)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var data = await SendApiAsync(origin, HttpMethod.Get, $"state?start={now}&end={now + 86_400_000L}", null, cookie, cancellationToken);
        var google = new QiliGoogleInfo(false, 0, string.Empty);
        if (data.TryGetProperty("google", out var gEl) && gEl.ValueKind == JsonValueKind.Object)
        {
            var last = gEl.TryGetProperty("lastSync", out var ls) && ls.ValueKind == JsonValueKind.Number ? ls.GetInt64() : 0L;
            var err = gEl.TryGetProperty("error", out var er) && er.ValueKind == JsonValueKind.String ? er.GetString() ?? string.Empty : string.Empty;
            google = new QiliGoogleInfo(true, last, err);
        }
        var devices = new List<QiliDeviceInfo>();
        if (data.TryGetProperty("devices", out var dArr) && dArr.ValueKind == JsonValueKind.Array)
        {
            foreach (var d in dArr.EnumerateArray())
            {
                var id = d.TryGetProperty("id", out var idEl) ? idEl.GetString() ?? string.Empty : string.Empty;
                var name = d.TryGetProperty("name", out var nEl) ? nEl.GetString() ?? string.Empty : string.Empty;
                var created = d.TryGetProperty("created", out var cEl) && cEl.ValueKind == JsonValueKind.Number ? cEl.GetInt64() : 0L;
                if (id.Length > 0) devices.Add(new QiliDeviceInfo(id, name, created));
            }
        }
        return (google, devices);
    }

    public async Task WebActionAsync(
        string origin,
        string cookie,
        string action,
        string jsonPayload = "{}",
        CancellationToken cancellationToken = default)
    {
        using var req = BuildApiRequest(origin, HttpMethod.Post, action, jsonPayload, cookie);
        using var resp = await SendSafeAsync(req, cancellationToken);
        EnsureStatus(resp, HttpStatusCode.OK);
    }

    private async Task<bool> IsReusableDeviceKeyAsync(QiliAccount account, CancellationToken cancellationToken)
    {
        var collection = $"/dav/calendars/{EncodeComponent(account.Username)}/personal/";
        var body = """<D:propfind xmlns:D="DAV:"><D:prop><D:sync-token/></D:prop></D:propfind>""";
        using var req = BuildDavRequest(account.Server, collection, new HttpMethod("PROPFIND"), body, account, depth: "0");
        using var resp = await SendSafeAsync(req, cancellationToken);
        if (resp.StatusCode == HttpStatusCode.Unauthorized) return false;
        EnsureStatus(resp, (HttpStatusCode)207);
        if (!resp.Headers.TryGetValues("X-Qili-Auth", out var headers)) return true;
        var list = headers.ToList();
        return list.Count == 0 || (list.Count == 1 && list[0] == "device");
    }

    private async Task<JsonElement> SendApiAsync(
        string origin,
        HttpMethod method,
        string path,
        string? jsonBody,
        string? cookie,
        CancellationToken cancellationToken)
    {
        using var req = BuildApiRequest(origin, method, path, jsonBody, cookie);
        using var resp = await SendSafeAsync(req, cancellationToken);
        EnsureStatus(resp, HttpStatusCode.OK, isLoginPost: path == "login");
        var raw = await resp.Content.ReadAsStringAsync(cancellationToken);
        using var doc = JsonDocument.Parse(raw);
        return doc.RootElement.Clone();
    }

    private static HttpRequestMessage BuildApiRequest(
        string origin,
        HttpMethod method,
        string path,
        string? jsonBody,
        string? cookie)
    {
        var req = new HttpRequestMessage(method, $"{origin}/api/{path}");
        if (jsonBody != null)
        {
            req.Headers.TryAddWithoutValidation("Origin", origin);
            req.Content = new StringContent(jsonBody, Encoding.UTF8, "application/json");
        }
        if (!string.IsNullOrEmpty(cookie))
            req.Headers.TryAddWithoutValidation("Cookie", cookie);
        return req;
    }

    private static HttpRequestMessage BuildDavRequest(
        string origin,
        string path,
        HttpMethod method,
        string xmlBody,
        QiliAccount account,
        string depth)
    {
        var req = new HttpRequestMessage(method, origin + path);
        AttachBasicAuth(req, account);
        req.Headers.TryAddWithoutValidation("Depth", depth);
        req.Content = new StringContent(xmlBody, Encoding.UTF8, "application/xml");
        return req;
    }

    private static void AttachBasicAuth(HttpRequestMessage req, QiliAccount account)
    {
        var token = Convert.ToBase64String(Encoding.UTF8.GetBytes($"{account.Username}:{account.DeviceSecret}"));
        req.Headers.Authorization = new AuthenticationHeaderValue("Basic", token);
    }

    private async Task<HttpResponseMessage> SendSafeAsync(HttpRequestMessage req, CancellationToken ct)
    {
        try
        {
            return await _http.SendAsync(req, ct);
        }
        catch (TaskCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new QiliSyncException("连接栖历超时，请检查网络", retryable: true);
        }
        catch (HttpRequestException)
        {
            throw new QiliSyncException("无法连接栖历服务器，请检查地址、证书和网络", retryable: true);
        }
    }

    private static void EnsureStatus(HttpResponseMessage resp, HttpStatusCode expected, bool isLoginPost = false)
    {
        if (resp.StatusCode == expected) return;
        var code = (int)resp.StatusCode;
        throw code switch
        {
            400 => new QiliSyncException("服务器拒绝了该请求（400）"),
            401 => new QiliSyncException(isLoginPost ? "栖历用户名或密码不正确" : "栖历设备授权无效，请重新登录"),
            403 => new QiliSyncException("栖历拒绝访问或写入，请检查授权和站点防护"),
            409 or 412 => new QiliSyncException("其他设备已修改该日程，请刷新后重试", retryable: false, conflict: true),
            429 => new QiliSyncException("请求过于频繁，请稍后再试", retryable: true),
            >= 300 and < 400 => new QiliSyncException("服务器发生重定向，请填写最终的 HTTPS 地址"),
            >= 500 and < 600 => new QiliSyncException("栖历服务暂时不可用，请稍后重试", retryable: true),
            _ => new QiliSyncException($"栖历返回异常状态（{code}）"),
        };
    }

    private static XmlDocument ParseXmlSafe(string xml)
    {
        var settings = new XmlReaderSettings
        {
            DtdProcessing = DtdProcessing.Prohibit,
            XmlResolver = null,
            MaxCharactersFromEntities = 1024,
            MaxCharactersInDocument = 32 * 1024 * 1024,
        };
        using var reader = XmlReader.Create(new StringReader(xml), settings);
        var doc = new XmlDocument { XmlResolver = null };
        doc.Load(reader);
        return doc;
    }

    private static XmlElement? FindOkProp(XmlElement response)
    {
        foreach (var propstat in response.GetElementsByTagName("propstat", DavNs).Cast<XmlElement>())
        {
            var status = ChildText(propstat, "status", DavNs);
            if (status.Contains("200", StringComparison.Ordinal))
                return ChildElement(propstat, "prop", DavNs);
        }
        return null;
    }

    private static XmlElement? ChildElement(XmlElement parent, string localName, string ns) =>
        parent.ChildNodes.OfType<XmlElement>()
            .FirstOrDefault(e => e.LocalName == localName && e.NamespaceURI == ns);

    private static string ChildText(XmlElement parent, string localName, string ns) =>
        ChildElement(parent, localName, ns)?.InnerText?.Trim() ?? string.Empty;

    private static long? ParseHexColor(string value)
    {
        if (string.IsNullOrWhiteSpace(value)) return null;
        var hex = value.Trim().TrimStart('#');
        if (hex.Length == 6 && uint.TryParse(hex, NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var rgb))
            return 0xFF000000L | rgb;
        if (hex.Length == 8 && uint.TryParse(hex, NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var rgba))
        {
            // Apple calendar-color uses #RRGGBBAA
            var r = (rgba >> 24) & 0xFF;
            var g = (rgba >> 16) & 0xFF;
            var b = (rgba >> 8) & 0xFF;
            var a = rgba & 0xFF;
            return (long)((a << 24) | (r << 16) | (g << 8) | b);
        }
        return null;
    }

    private static string EncodeComponent(string value) =>
        Uri.EscapeDataString(value)
            .Replace("%21", "!", StringComparison.Ordinal)
            .Replace("%27", "'", StringComparison.Ordinal)
            .Replace("%28", "(", StringComparison.Ordinal)
            .Replace("%29", ")", StringComparison.Ordinal)
            .Replace("%7E", "~", StringComparison.Ordinal);
}
