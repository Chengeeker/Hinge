using System.Threading.Channels;
using Hinge.App;

namespace Hinge.Tests;

public sealed class ShellSendPipeTests
{
    [Fact]
    public async Task SeparateLaunchesKeepQuotedPathsAndDoNotCombineRequests()
    {
        var name = "Hinge.Tests." + Guid.NewGuid().ToString("N");
        var received = Channel.CreateUnbounded<string>();
        using var server = new ShellSendPipeServer(line => received.Writer.TryWrite(line), name);
        const string prefix = "\"C:\\Hinge App\\Hinge.exe\" --silent --shell-send --device-id \"phone\" ";
        string[] commands = [prefix + "\"C:\\测试 文件\\一.zip\"", prefix + "\"C:\\测试 文件\\二.zip\""];
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        foreach (var command in commands)
            Assert.True(await ShellSendPipeServer.TryForwardAsync(command, name));
        foreach (var command in commands)
            Assert.Equal(command, await received.Reader.ReadAsync(timeout.Token));
        Assert.False(received.Reader.TryRead(out _));
    }

    [Fact]
    public async Task MissingPrimaryPipeAllowsActivationFallback()
    {
        var name = "Hinge.Tests." + Guid.NewGuid().ToString("N");
        Assert.False(await ShellSendPipeServer.TryForwardAsync(
            "--silent --shell-send --device-id phone \"C:\\sample.txt\"", name));
    }
}
