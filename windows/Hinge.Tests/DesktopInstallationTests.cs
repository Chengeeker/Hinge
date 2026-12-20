using Hinge.Core;
using Hinge.Platform;

namespace Hinge.Tests;

public class DesktopInstallationTests
{
    private const string Directory = @"C:\Apps\Hinge\";
    private static readonly DesktopRelease Update = new("v3.14.0", "3.14.0", false,
        "Hinge-3.14.0-Windows-x64-Setup.exe", "Hinge-3.14.0-Windows-x64-Portable.zip");

    [Theory]
    [InlineData(@"C:\Apps\Hinge", false, true)]
    [InlineData(" \"c:/apps/Hinge/\" \r\n", false, true)]
    [InlineData(@"C:\Apps\.\Hinge\HINGE.exe", true, true)]
    [InlineData(@"C:\Apps\Hinge\Other.exe", true, false)]
    [InlineData(@"C:\Apps\Hinge2", false, false)]
    [InlineData(@"D:\Apps\Hinge", false, false)]
    [InlineData(@"C:\Apps\Hinge\Portable", false, false)]
    [InlineData(@"C:Apps\Hinge", false, false)]
    [InlineData(@"\Apps\Hinge", false, false)]
    [InlineData(@"Hinge.exe", true, false)]
    [InlineData(null, true, false)]
    public void OnlyMatchingInstallRecordsSelectSetup(string? record, bool isExe, bool expected)
    {
        var installed = DesktopInstallation.IsInstalled(Directory, [(record, isExe)]);
        Assert.Equal(expected, installed);
        Assert.EndsWith(expected ? "-Setup.exe" : "-Portable.zip", Update.Download(installed)!.AbsolutePath);
    }

    [Fact]
    public void IgnoresInvalidOrUnrelatedRecordsAndHandlesMissingPackages()
    {
        Assert.False(DesktopInstallation.IsInstalled(Directory, []));
        Assert.True(DesktopInstallation.IsInstalled(Directory,
            [("C:\\bad\0path", false), (@"D:\Other\Hinge.exe", true), (Directory, false)]));
        var portable = DesktopInstallation.IsInstalled(@"D:\Portable", [(Directory, false)]);
        Assert.False(portable);
        Assert.Null((Update with { Portable = null }).Download(portable));
        var installed = DesktopInstallation.IsInstalled(Directory, [(Directory, false)]);
        Assert.Null((Update with { Setup = null }).Download(installed));
    }
}
