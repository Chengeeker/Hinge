using Hinge.App;
using Microsoft.Win32;

namespace Hinge.Tests;

public sealed class ExplorerSendMenuTests : IDisposable
{
    // Never register a real shell verb or touch the user's device snapshot.
    private readonly string _path = @"Software\Hinge.Tests\" + Guid.NewGuid().ToString("N");
    private const string Exe = @"C:\Program Files\Hinge\Hinge.exe";
    private const string Shell = @"ExtendedSubCommandsKey\Shell";

    [Fact]
    public void SameNameFallbackMatchesTheLabelOnThePhone()
    {
        using var menu = Registry.CurrentUser.CreateSubKey(_path);
        ExplorerSendDevice[] devices = [new("first-phone", "手机"), new("second-phone", "手机")];
        ExplorerSendMenu.WriteLegacyMenu(menu, Exe, devices);
        using var shell = menu.OpenSubKey(Shell)!;
        for (var index = 0; index < devices.Length; index++)
        {
            using var child = shell.OpenSubKey(shell.GetSubKeyNames().Single(key => key.StartsWith($"device_{index}_")))!;
            Assert.Equal("手机 · " + Hinge.Core.PhoneDeviceTarget.Label(devices[index].DeviceId), child.GetValue("MUIVerb"));
        }
    }

    [Fact]
    public void UpgradesLeafToCascadeAndRepairsObsoleteCommands()
    {
        using var menu = Registry.CurrentUser.CreateSubKey(_path);
        ExplorerSendDevice[] devices = [new("abc", "手机"), new("def", "平板（离线）")];
        using (menu.CreateSubKey(Shell + @"\old\command")) { }
        menu.SetValue(string.Empty, "old");
        ExplorerSendMenu.WriteLegacyMenu(menu, Exe, devices);

        Assert.Null(menu.GetValue(string.Empty));
        Assert.Equal("Player", menu.GetValue("MultiSelectModel"));
        Assert.Equal(RegistryValueKind.String, menu.GetValueKind("ExtendedSubCommandsKey"));
        Assert.Equal(@"*\shell\HingeSend\ExtendedSubCommandsKey", menu.GetValue("ExtendedSubCommandsKey"));
        Assert.True(ExplorerSendMenu.IsLegacyMenuRegistered(menu, Exe));
        Assert.True(ExplorerSendMenu.HasCurrentCommands(menu, Exe, devices));
        using var shell = menu.OpenSubKey(Shell);
        Assert.NotNull(shell);
        Assert.Equal(2, shell.SubKeyCount);
        Assert.Null(shell.OpenSubKey("old"));
        using var child = shell.OpenSubKey(shell.GetSubKeyNames().Single(key => key.StartsWith("device_1_")));
        Assert.NotNull(child);
        Assert.Equal("平板（离线）", child.GetValue("MUIVerb"));
        using var command = child.OpenSubKey("command", writable: true);
        Assert.NotNull(command);
        var template = Assert.IsType<string>(command.GetValue(string.Empty));
        Assert.EndsWith("\"%1\"", template);
        Assert.DoesNotContain("%*", template);
        const string path = @"C:\测试 文件\第一份 & 100%.zip";
        Assert.True(ShellSendRequest.TryParse(template.Replace("%1", path), out var request));
        Assert.NotNull(request);
        Assert.Equal("def", request.DeviceId);
        Assert.Equal(path, Assert.Single(request.FilePaths));

        menu.DeleteValue("ExtendedSubCommandsKey");
        command.SetValue(string.Empty, template.Replace("\"%1\"", "%*"));
        Assert.False(ExplorerSendMenu.IsLegacyMenuRegistered(menu, Exe));
        Assert.False(ExplorerSendMenu.HasCurrentCommands(menu, Exe, devices));
        ExplorerSendMenu.WriteLegacyMenu(menu, Exe, devices);
        Assert.True(ExplorerSendMenu.IsLegacyMenuRegistered(menu, Exe));
        Assert.True(ExplorerSendMenu.HasCurrentCommands(menu, Exe, devices));
    }

    [Fact]
    public void LastDeviceDisappearingLeavesOnlyAnOpenAppCommand()
    {
        using var menu = Registry.CurrentUser.CreateSubKey(_path);
        ExplorerSendDevice[] devices = [new("abc", "手机")];
        ExplorerSendMenu.WriteLegacyMenu(menu, Exe, devices);
        ExplorerSendMenu.WriteLegacyMenu(menu, Exe, []);
        using var shell = menu.OpenSubKey(Shell);
        Assert.NotNull(shell);
        Assert.Equal("connect", Assert.Single(shell.GetSubKeyNames()));
        using (var connect = shell.OpenSubKey(@"connect\command"))
            Assert.Equal($"\"{Exe}\"", connect?.GetValue(string.Empty));

        ExplorerSendMenu.WriteLegacyMenu(menu, Exe, devices);
        Assert.Null(shell.OpenSubKey("connect"));
        Assert.True(ExplorerSendMenu.HasCurrentCommands(menu, Exe, devices));
    }

    [Fact]
    public void OfflinePhoneKeepsLanFirstAndRequiresAnExplicitRelayChoice()
    {
        Assert.False(Assert.Single(ExplorerSendMenu.ActionsFor("id", "手机", true, true)).AllowRelay);
        Assert.False(Assert.Single(ExplorerSendMenu.ActionsFor("id", "手机", false, false)).AllowRelay);
        var options = ExplorerSendMenu.ActionsFor("id", "手机", false, true).ToArray();
        Assert.Equal(2, options.Length);
        Assert.Contains("等上线发送", options[0].Name);
        Assert.False(options[0].AllowRelay);
        Assert.Contains("尝试云中转", options[1].Name);
        Assert.True(options[1].AllowRelay);
        using var menu = Registry.CurrentUser.CreateSubKey(_path);
        ExplorerSendMenu.WriteLegacyMenu(menu, Exe, options);
        Assert.True(ExplorerSendMenu.HasCurrentCommands(menu, Exe, options));
        using var shell = menu.OpenSubKey(Shell)!;
        Assert.Equal(2, shell.SubKeyCount);
        foreach (var key in shell.GetSubKeyNames())
        {
            using var command = shell.OpenSubKey(key + @"\command")!;
            var template = Assert.IsType<string>(command.GetValue(string.Empty));
            Assert.True(ShellSendRequest.TryParse(template.Replace("%1", @"C:\sample.txt"), out var parsed));
            Assert.Equal("id", parsed!.DeviceId);
            Assert.Equal(key.StartsWith("device_1_"), parsed.AllowRelay);
        }
    }

    [Fact]
    public void OnlyAnExplicitlyLabelledOfflineVerbEnablesRelay()
    {
        using var menu = Registry.CurrentUser.CreateSubKey(_path);
        ExplorerSendDevice[] devices = [new("phone", "手机（离线，尝试云中转）", AllowRelay: true)];
        ExplorerSendMenu.WriteLegacyMenu(menu, Exe, devices);
        using var shell = menu.OpenSubKey(Shell)!;
        using var command = shell.OpenSubKey(shell.GetSubKeyNames().Single() + @"\command")!;
        var template = Assert.IsType<string>(command.GetValue(string.Empty));
        const string path = @"C:\测试 文件\文档.zip";
        Assert.True(ShellSendRequest.TryParse(template.Replace("%1", path), out var request));
        Assert.True(request!.AllowRelay);
        Assert.Equal(path, Assert.Single(request.FilePaths));
        Assert.True(ShellSendRequest.TryParse(
            "--silent --shell-send --device-id phone \"C:\\a b.zip\" \"C:\\二.txt\"", out var old));
        Assert.False(old!.AllowRelay);
        Assert.False(ExplorerSendMenu.HasCurrentCommands(menu, Exe, [devices[0] with { AllowRelay = false }]));
    }

    [Fact]
    public void NativeMultiSelectKeepsPathsAndRejectsMissingSelections()
    {
        const string prefix = "--silent --shell-send --device-id \"phone\"";
        Assert.False(ShellSendRequest.TryParse(prefix, out _));
        Assert.True(ShellSendRequest.TryParse(
            prefix + " \"C:\\a b.zip\" \"C:\\二.txt\" \"C:\\A B.zip\"", out var request));
        Assert.NotNull(request);
        Assert.Equal(new[] { @"C:\a b.zip", @"C:\二.txt" }, request.FilePaths);
    }

    public void Dispose() => Registry.CurrentUser.DeleteSubKeyTree(_path, throwOnMissingSubKey: false);
}
