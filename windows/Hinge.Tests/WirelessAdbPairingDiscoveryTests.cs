using Hinge.App;

namespace Hinge.Tests;

public class WirelessAdbPairingDiscoveryTests
{
    private const string Pairing = "adb-phone _adb-tls-pairing._tcp 192.168.1.4:42100";
    private const string Other = "adb-other _adb-tls-pairing._tcp 192.168.1.5:42300";
    private const string Connection = "adb-phone _adb-tls-connect._tcp 192.168.1.4:42200";

    [Fact]
    public async Task CodeDiscoveryWaitsThroughTransientFailureAndFiltersByHost()
    {
        var reads = 0;
        var target = await WirelessAdbClient.ResolvePairingEndpointAsync("192.168.1.4", "", CancellationToken.None,
            readServices: (_, _) => (++reads) switch
            {
                1 => throw new InvalidOperationException("daemon starting"),
                2 => Task.FromResult(Other + "\n" + Connection),
                _ => Task.FromResult(Other + "\n" + Pairing)
            });
        Assert.Equal(("192.168.1.4", 42100), target);
        Assert.Equal(3, reads);
    }

    [Fact]
    public async Task QrWaitsForExactInstanceInTrackedServicesAndUsesDialogDeadline()
    {
        using var dialog = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var reads = 0;
        var target = await WirelessAdbClient.ResolvePairingEndpointAsync("", "", dialog.Token, "studio-current",
            (track, _) =>
            {
                reads++;
                return Task.FromResult(track
                    ? """service { instance: "studio-current" service: "_adb-tls-pairing._tcp" ipv4: "192.168.1.4" port: 42100 }"""
                    : "studio-current-other _adb-tls-pairing._tcp 192.168.1.5:42300\n" + Connection);
            }, discoveryTimeout: TimeSpan.FromMilliseconds(20));
        Assert.Equal(("192.168.1.4", 42100), target);
        Assert.Equal(4, reads);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("studio-current")]
    public async Task AmbiguousTargetsStopImmediately(string? instance)
    {
        var services = Pairing + "\n" + Other;
        if (instance != null) services = services.Replace("adb-phone", instance).Replace("adb-other", instance);
        var reads = 0;
        var error = await Assert.ThrowsAsync<InvalidOperationException>(() =>
            WirelessAdbClient.ResolvePairingEndpointAsync("", "", CancellationToken.None, instance,
                (_, _) => { reads++; return Task.FromResult(services); }));
        Assert.Contains("多个", error.Message);
        Assert.Equal(1, reads);
    }

    [Fact]
    public async Task ExplicitIpAndPairingPortDoNotRequireDiscovery()
    {
        var target = await WirelessAdbClient.ResolvePairingEndpointAsync(" 192.168.1.4 ", "42100", CancellationToken.None,
            readServices: (_, _) => throw new Exception("unexpected discovery"));
        Assert.Equal(("192.168.1.4", 42100), target);
    }

    [Fact]
    public async Task CodeDeadlineCancelsBlockedReadAndExplainsManualPairing()
    {
        var error = await Assert.ThrowsAsync<InvalidOperationException>(() =>
            WirelessAdbClient.ResolvePairingEndpointAsync("", "", CancellationToken.None,
                readServices: async (_, token) =>
                {
                    await Task.Delay(Timeout.InfiniteTimeSpan, token);
                    return Pairing;
                }, discoveryTimeout: TimeSpan.FromMilliseconds(80)));
        Assert.Contains("配对端口", error.Message);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("studio-current")]
    public async Task CallerCancellationWinsEvenWhenDiscoveryReturnsAnEndpoint(string? instance)
    {
        using var caller = new CancellationTokenSource();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() =>
            WirelessAdbClient.ResolvePairingEndpointAsync("", "", caller.Token, instance, (_, _) =>
            {
                caller.Cancel();
                return Task.FromResult(Pairing.Replace("adb-phone", instance ?? "adb-phone"));
            }));
    }
}
