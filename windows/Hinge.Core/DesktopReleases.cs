using System.Text.Json;
using System.Text.RegularExpressions;

namespace Hinge.Core;

public sealed record DesktopRelease(string Tag, string Version, bool Preview)
{
    public Uri ReleasePage => new("https://github.com/Chengeeker/Hinge/releases/tag/" + Uri.EscapeDataString(Tag));
    public bool IsNewerThan(string installed) => DesktopReleases.Compare(Version, installed) > 0;
}

public static class DesktopReleases
{
    private const string VersionPattern = @"\d+(?:\.\d+){1,3}(?:-[a-zA-Z0-9]+(?:[.-][a-zA-Z0-9]+)*)?";
    private static readonly Regex Asset = new(
        @"^Hinge-v?(?<version>" + VersionPattern + @")-Windows-x64-(?:Portable\.zip|Setup\.exe)$",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    private static readonly Regex Tag = new(@"^(?:windows-)?v?" + VersionPattern + @"(?:\+[\w.-]+)?$",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    private static readonly Regex Parts = new(@"[0-9]+|[a-zA-Z]+");

    internal static int Compare(string left, string right)
    {
        var a = left.Split('-', 2);
        var b = right.Split('-', 2);
        var x = Version.Parse(a[0]);
        var y = Version.Parse(b[0]);
        static Version Normalize(Version v) => new(v.Major, v.Minor, Math.Max(v.Build, 0), Math.Max(v.Revision, 0));
        int result = Normalize(x).CompareTo(Normalize(y));
        if (result != 0) return result;
        if (a.Length != b.Length) return b.Length.CompareTo(a.Length);
        if (a.Length == 1) return 0;
        var p = Parts.Matches(a[1]);
        var q = Parts.Matches(b[1]);
        for (int i = 0; i < Math.Min(p.Count, q.Count); ++i)
        {
            string l = p[i].Value, r = q[i].Value;
            bool ln = char.IsDigit(l[0]), rn = char.IsDigit(r[0]);
            if (ln != rn) return ln ? -1 : 1;
            if (ln && l.Length != r.Length) return l.Length.CompareTo(r.Length);
            result = StringComparer.OrdinalIgnoreCase.Compare(l, r);
            if (result != 0) return result;
        }
        return p.Count.CompareTo(q.Count);
    }

    // Android and Windows packages in one release can have different versions.
    internal static IEnumerable<DesktopRelease> Extract(JsonElement page)
    {
        foreach (var row in page.EnumerateArray())
        {
            if (row.GetProperty("draft").GetBoolean()) continue;
            string tag = row.GetProperty("tag_name").GetString() ?? "";
            if (!Tag.IsMatch(tag)) continue;
            bool preview = row.GetProperty("prerelease").GetBoolean();
            foreach (var file in row.GetProperty("assets").EnumerateArray())
            {
                var match = Asset.Match(file.GetProperty("name").GetString() ?? "");
                if (!match.Success) continue;
                string version = match.Groups["version"].Value;
                if (Version.TryParse(version.Split('-', 2)[0], out _))
                    yield return new DesktopRelease(tag, version, preview);
            }
        }
    }

    public static DesktopRelease? Latest(IEnumerable<DesktopRelease> releases, bool preview) =>
        releases.Where(x => x.Preview == preview)
            .MaxBy(x => x.Version, Comparer<string>.Create(Compare));

    public static async Task<IReadOnlyList<DesktopRelease>> FetchAsync(CancellationToken cancellation)
    {
        using var handler = new HttpClientHandler { UseCookies = false, AllowAutoRedirect = false };
        using var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(20) };
        client.DefaultRequestHeaders.UserAgent.ParseAdd("Windows-Release-Check");
        client.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.github+json");
        var releases = new List<DesktopRelease>();
        for (int page = 1; ; page++)
        {
            var uri = $"https://api.github.com/repos/Chengeeker/Hinge/releases?per_page=100&page={page}";
            using var response = await client.GetAsync(uri, cancellation).ConfigureAwait(false);
            response.EnsureSuccessStatusCode();
            using var json = JsonDocument.Parse(await response.Content.ReadAsByteArrayAsync(cancellation).ConfigureAwait(false));
            releases.AddRange(Extract(json.RootElement));
            if (json.RootElement.GetArrayLength() < 100) return releases;
        }
    }
}
