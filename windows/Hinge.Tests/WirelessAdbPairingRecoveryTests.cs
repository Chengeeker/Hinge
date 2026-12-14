using Hinge.App;
using Result = Hinge.App.WirelessAdbClient.AdbResult;

namespace Hinge.Tests;

public class WirelessAdbPairingRecoveryTests
{
    private static readonly WirelessAdbPairingResult Phone = new("192.168.1.4", 42100, "adb-phone-key");
    private const string Endpoint = "192.168.1.4:42200";
    private const string Service = "adb-phone-key _adb-tls-connect._tcp " + Endpoint;
    private const string Other = "192.168.1.8:42300";

    private static Task<WirelessAdbPairingConnectionResult> Probe(
        Func<string[], string> run, string port = "", string identity = "serial:phone",
        CancellationToken token = default, WirelessAdbPairingResult? target = null) =>
        WirelessAdbClient.WaitForPairedDeviceAsync(target ?? Phone, port,
            (_, args) => Task.FromResult(new Result(0, run(args), "")),
            (_, _) => Task.FromResult(identity), (_, _) => Task.CompletedTask, token);

    [Fact]
    public async Task DelayedAdvertisementThenOfflineThenReadyDoesNotRepeatPairOrConnect()
    {
        var round = 0;
        var connects = 0;
        var result = await Probe(args => args[0] switch
        {
            "devices" => (++round) switch
            {
                1 or 2 => $"{Other} device",
                3 => $"{Endpoint} offline",
                _ => $"{Endpoint} device"
            },
            "mdns" => round == 1 ? "" : Service,
            "connect" when args[1] == Endpoint => (++connects).ToString(),
            _ => throw new Exception("Unexpected ADB command")
        });
        Assert.True(result.Connected);
        Assert.Equal(Endpoint, result.Endpoint);
        Assert.Equal(4, round);
        Assert.Equal(1, connects);
    }

    [Fact]
    public async Task AlreadyConnectedMatchingSerialNeedsNoDiscovery()
    {
        var result = await Probe(args => args[0] == "devices"
            ? $"{Other} device\n{Endpoint} device" : throw new Exception("Unexpected command"));
        Assert.True(result.Connected);
        Assert.Equal(Endpoint, result.Transport);
    }

    [Fact]
    public async Task DifferentPhoneAtRecycledIpIsNotAccepted()
    {
        var result = await Probe(args => args[0] == "devices" ? $"{Endpoint} device" : "",
            identity: "serial:phone2");
        Assert.False(result.Connected);
        Assert.Null(result.Transport);
        Assert.Contains("已保存", result.Message);
    }

    [Fact]
    public async Task ManualConnectionPortWorksWithoutMdnsAndWithoutReturnedGuid()
    {
        var connected = false;
        var result = await Probe(args =>
        {
            if (args[0] == "devices") return connected ? $"{Endpoint} device" : "";
            if (args[0] == "mdns") return "";
            Assert.Equal(new[] { "connect", Endpoint }, args);
            connected = true;
            return "connected";
        }, port: "42200", target: Phone with { PairingGuid = null });
        Assert.True(result.Connected);
        Assert.Equal(Endpoint, result.Endpoint);
    }

    [Fact]
    public void TemporaryPairingAndLegacyPortsDoNotBecomeConnectionCandidates()
    {
        var invalid = "adb-phone-key _adb-tls-pairing._tcp 192.168.1.4:42100\n" +
            "adb-phone-key _adb._tcp 192.168.1.4:8256\n" +
            "adb-phone-key _adb-tls-connect._tcp 192.168.1.4:42100\n" +
            "adb-another _adb-tls-connect._tcp " + Other;
        Assert.Empty(WirelessAdbClient.PairedConnectionEndpoints(Phone, invalid, "42100"));
        Assert.Equal(new[] { Endpoint }, WirelessAdbClient.PairedConnectionEndpoints(
            Phone, invalid + "\n" + Service, "42000"));
    }

    [Fact]
    public async Task FailedConnectCannotAdoptCachedTransportWhenGuidIsMissing()
    {
        var result = await Probe(args => args[0] switch
        {
            "devices" => $"{Endpoint} device",
            "mdns" => "",
            "connect" => "failed to connect",
            _ => throw new Exception("Unexpected command")
        }, port: "42200", target: Phone with { PairingGuid = null });
        Assert.False(result.Connected);
        Assert.Null(result.Endpoint);
    }

    [Fact]
    public async Task MatchingServiceNameCannotOverrideConflictingSerial()
    {
        var result = await Probe(args => args[0] == "devices"
            ? "adb-phone-key._adb-tls-connect._tcp device" : "", identity: "serial:other");
        Assert.False(result.Connected);
    }

    [Fact]
    public async Task UnauthorizedStopsWithoutResendingAnySecret()
    {
        var result = await Probe(args => args[0] switch
        {
            "devices" => $"{Endpoint} unauthorized",
            "mdns" => Service,
            _ => throw new Exception("Unexpected command")
        });
        Assert.False(result.Connected);
        Assert.Contains("授权", result.Message);
    }

    [Fact]
    public async Task LeavingPageStopsRetryBeforeAnotherAdbCommand()
    {
        using var source = new CancellationTokenSource();
        var calls = 0;
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() =>
            WirelessAdbClient.WaitForPairedDeviceAsync(Phone, "", (_, _) =>
            {
                calls++;
                return Task.FromResult(new Result(0, "", ""));
            }, (_, _) => Task.FromResult("serial:phone"), (_, token) =>
            {
                source.Cancel();
                return Task.FromCanceled(token);
            }, source.Token));
        Assert.Equal(2, calls);
    }

    [Fact]
    public void StaleOfflineAddressDoesNotHideNewVerifiedServiceTransport()
    {
        var live = "adb-phone-key._adb-tls-connect._tcp";
        var devices = $"{Endpoint} offline\n{Other} device\n{live} device";
        Assert.Equal((live, "device"), WirelessAdbClient.FindDeviceForCandidate(
            devices, Endpoint, "serial:phone", Phone.PairingGuid));
    }
}
