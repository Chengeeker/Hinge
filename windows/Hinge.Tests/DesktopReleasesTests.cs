using System.Text.Json;
using Hinge.Core;

namespace Hinge.Tests;

public class DesktopReleasesTests
{
    [Fact]
    public void MissingWindowsFilesUseOnlyMatchingSharedReleaseTitles()
    {
        using var page = JsonDocument.Parse("""
          [
            {"tag_name":"v3.11.2","name":"Hinge 3.11.2","draft":false,"prerelease":false,"assets":[]},
            {"tag_name":"v3.14.0","name":"Hinge 3.14.0","draft":false,"prerelease":false,"assets":[
              {"state":"uploaded","size":10,"name":"Hinge-3.14.0-Android-arm64.apk"}]},
            {"tag_name":"v3.14.1","name":"Hinge 3.14.1","draft":false,"prerelease":false,"assets":[]},
            {"tag_name":"v3.15.0","name":"Hinge 3.14.1","draft":false,"prerelease":false,"assets":[]},
            {"tag_name":"v3.16.0","name":"Hinge Android 3.16.0","draft":false,"prerelease":false,"assets":[]}
          ]
          """);
        var results = DesktopReleases.Extract(page.RootElement).ToList();
        Assert.Equal(new[] { "3.14.0", "3.14.1" }, results.Select(item => item.Version));
        Assert.Null(results[1].Download(true));
        Assert.Null(results[1].Download(false));
        Assert.Equal("https://github.com/Chengeeker/Hinge/releases/tag/v3.14.1", results[1].ReleasePage.AbsoluteUri);
    }

    [Fact]
    public void UsesWindowsAssetVersionAndExcludesDraftsAndOtherPlatforms()
    {
        using var page = JsonDocument.Parse("""
          [
            {"tag_name":"v3.11.2","draft":false,"prerelease":false,"assets":[
              {"state":"uploaded","size":100,"name":"Hinge-3.11.2-Android-arm64.apk"},
              {"state":"uploaded","size":100,"name":"Hinge-3.4.1-Windows-x64-Portable.zip"},
              {"state":"uploaded","size":100,"name":"Hinge-3.4.1-Windows-x64-Setup.exe"}]},
            {"tag_name":"v3.11.3","draft":false,"prerelease":false,"assets":[{"state":"uploaded","size":100,"name":"Hinge-3.11.3-Android-arm64.apk"}]},
            {"tag_name":"v9.9.0","draft":true,"prerelease":false,"assets":[{"state":"uploaded","size":100,"name":"Hinge-9.9.0-Windows-x64-Setup.exe"}]},
            {"tag_name":"unrelated","draft":false,"prerelease":false,"assets":[{"state":"uploaded","size":100,"name":"Hinge-5.0.0-Windows-x64-Setup.exe"}]},
            {"tag_name":"v3.5.0-pre2","draft":false,"prerelease":true,"assets":[{"state":"uploaded","size":100,"name":"Hinge-3.5.0-pre2-Windows-x64-Setup.exe"}]}
          ]
          """);
        var releases = DesktopReleases.Extract(page.RootElement).ToList();
        var stable = DesktopReleases.Latest(releases, false);
        Assert.NotNull(stable);
        Assert.Equal("3.4.1", stable.Version);
        Assert.Equal("https://github.com/Chengeeker/Hinge/releases/tag/v3.11.2", stable.ReleasePage.AbsoluteUri);
        Assert.Equal("https://github.com/Chengeeker/Hinge/releases/download/v3.11.2/Hinge-3.4.1-Windows-x64-Setup.exe",
            stable.Download(installed: true)?.AbsoluteUri);
        Assert.Equal("https://github.com/Chengeeker/Hinge/releases/download/v3.11.2/Hinge-3.4.1-Windows-x64-Portable.zip",
            stable.Download(installed: false)?.AbsoluteUri);
        Assert.Null(DesktopReleases.Latest(releases, true)?.Download(installed: false));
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

    [Fact]
    public void MissingOrUnreadyAttachmentsKeepTheWindowsReleasePage()
    {
        using var page = JsonDocument.Parse("""
          [
            {"tag_name":"windows-v4.0.0","draft":false,"prerelease":false,"assets":[
              {"state":"starter","size":0,"name":"Hinge-4.0.0-Windows-x64-Setup.exe"}]},
            {"tag_name":"v7.1.0","name":"Hinge · Android 7.1.0 / Windows 4.1.0","draft":false,"prerelease":false,
              "assets":[{"state":"uploaded","size":10,"name":"Hinge-7.1.0-Android-arm64.apk"}]}
          ]
          """);
        var versions = DesktopReleases.Extract(page.RootElement).ToList();
        Assert.Equal(2, versions.Count);
        Assert.All(versions, item => Assert.Null(item.Download(true)));
        Assert.Equal("4.1.0", DesktopReleases.Latest(versions, false)?.Version);
        Assert.Equal("https://github.com/Chengeeker/Hinge/releases/tag/v7.1.0", versions[1].ReleasePage.AbsoluteUri);
    }
}
