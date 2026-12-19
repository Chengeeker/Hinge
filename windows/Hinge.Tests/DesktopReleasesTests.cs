using System.Text.Json;
using Hinge.Core;

namespace Hinge.Tests;

public class DesktopReleasesTests
{
    [Fact]
    public void UsesWindowsAssetVersionAndExcludesDraftsAndOtherPlatforms()
    {
        using var page = JsonDocument.Parse("""
          [
            {"tag_name":"v3.11.2","draft":false,"prerelease":false,"assets":[
              {"name":"Hinge-3.11.2-Android-arm64.apk"},
              {"name":"Hinge-3.4.1-Windows-x64-Portable.zip"},
              {"name":"Hinge-3.4.1-Windows-x64-Setup.exe"}]},
            {"tag_name":"v3.11.3","draft":false,"prerelease":false,"assets":[{"name":"Hinge-3.11.3-Android-arm64.apk"}]},
            {"tag_name":"v9.9.0","draft":true,"prerelease":false,"assets":[{"name":"Hinge-9.9.0-Windows-x64-Setup.exe"}]},
            {"tag_name":"unrelated","draft":false,"prerelease":false,"assets":[{"name":"Hinge-5.0.0-Windows-x64-Setup.exe"}]},
            {"tag_name":"v3.5.0-pre2","draft":false,"prerelease":true,"assets":[{"name":"Hinge-3.5.0-pre2-Windows-x64-Setup.exe"}]}
          ]
          """);
        var releases = DesktopReleases.Extract(page.RootElement).ToList();
        var stable = DesktopReleases.Latest(releases, false);
        Assert.NotNull(stable);
        Assert.Equal("3.4.1", stable.Version);
        Assert.Equal("https://github.com/Chengeeker/Hinge/releases/tag/v3.11.2", stable.ReleasePage.AbsoluteUri);
        Assert.False(stable.IsNewerThan("3.4.1"));
        Assert.False(stable.IsNewerThan("3.5.0"));
        Assert.True(stable.IsNewerThan("3.3.9"));
        Assert.Equal("3.5.0-pre2", DesktopReleases.Latest(releases, true)?.Version);
    }

    [Fact]
    public void SortsNumericallyAndDoesNotMixChannels()
    {
        DesktopRelease[] versions = [
            new("v1.9.0", "1.9.0", false),
            new("v1.10.0", "1.10.0", false),
            new("v2.0.0-pre2", "2.0.0-pre2", true),
            new("v2.0.0-pre10", "2.0.0-pre10", true)
        ];
        Assert.Equal("1.10.0", DesktopReleases.Latest(versions, false)?.Version);
        var preview = DesktopReleases.Latest(versions, true);
        Assert.NotNull(preview);
        Assert.Equal("2.0.0-pre10", preview.Version);
        Assert.False(preview.IsNewerThan("2.0.0"));
        Assert.Null(DesktopReleases.Latest(versions.Take(2), true));
        Assert.Null(DesktopReleases.Latest(Array.Empty<DesktopRelease>(), false));
    }
}
