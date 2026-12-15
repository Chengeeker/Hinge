using System.Net;
using System.Text.Json;
using Hinge.Core;

namespace Hinge.Tests;

public class DesktopWakeTargetTests
{
    [Fact]
    public void SendsActualNetworkPrefixAndUnicastAddress()
    {
        var target = DesktopWakeTarget.Create(IPAddress.Parse("172.20.3.17"), IPAddress.Parse("172.20.2.31"),
            23, [0x00, 0x11, 0x22, 0x33, 0x44, 0xAA]);
        Assert.NotNull(target);
        using var json = JsonDocument.Parse(JsonSerializer.Serialize(target));
        Assert.Equal("00:11:22:33:44:AA", json.RootElement.GetProperty("mac").GetString());
        Assert.Equal("172.20.3.17", json.RootElement.GetProperty("address").GetString());
        Assert.Equal(23, json.RootElement.GetProperty("prefixLength").GetInt32());
    }

    [Theory]
    [InlineData("192.168.3.20", "192.168.3.20", 24)]
    [InlineData("192.168.3.0", "192.168.3.20", 24)]
    [InlineData("192.168.3.20", "192.168.3.255", 24)]
    [InlineData("192.168.3.20", "192.168.3.220", 25)]
    [InlineData("172.31.3.20", "172.31.3.21", 11)]
    [InlineData("10.2.3.20", "10.2.3.21", 31)]
    [InlineData("127.0.0.1", "127.0.0.2", 8)]
    [InlineData("172.32.3.20", "172.32.3.21", 24)]
    [InlineData("2001:db8::1", "2001:db8::2", 64)]
    public void RejectsNonLocalOrNonBroadcastLinks(string local, string remote, int prefix) =>
        Assert.Null(DesktopWakeTarget.Create(IPAddress.Parse(local), IPAddress.Parse(remote), prefix,
            [0x00, 0x11, 0x22, 0x33, 0x44, 0x55]));

    [Theory]
    [InlineData("000000000000")]
    [InlineData("FFFFFFFFFFFF")]
    [InlineData("011122334455")]
    [InlineData("0011223344")]
    public void RejectsInvalidHardwareAddresses(string hex) =>
        Assert.Null(DesktopWakeTarget.Create(IPAddress.Parse("10.2.3.4"), IPAddress.Parse("10.2.3.5"),
            24, Convert.FromHexString(hex)));
}
