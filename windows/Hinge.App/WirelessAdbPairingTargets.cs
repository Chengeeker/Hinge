using Microsoft.Win32;
using System.Net;

namespace Hinge.App;

internal sealed record WirelessAdbPairingConnectionResult(
    bool Connected, string? Transport, string Message, string? Endpoint = null);

internal static partial class WirelessAdbClient
{
    private const string PairedGuidsSettingV2 = "WirelessAdbPairingGuids.v2";

    // ADB's own key store authorizes many devices. Keep each pairing GUID,
    // rather than replacing an existing phone's Hinge identity on every pair.
    internal static void RememberPairedGuid(RegistryKey? key, string? guid)
    {
        if (key == null || string.IsNullOrWhiteSpace(guid)) return;
        var saved = key.GetValue(PairedGuidsSettingV2) as string[] ?? [];
        var legacy = key.GetValue(PairingGuidSetting) as string;
        var values = saved.Concat(legacy == null ? [] : [legacy]).Append(guid)
            .Where(value => !string.IsNullOrWhiteSpace(value))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .Take(32).ToArray();
        key.SetValue(PairedGuidsSettingV2, values, RegistryValueKind.MultiString);

        // Migrate only an empty legacy setting, so the background manager and
        // any selected phone keep their previous identity and endpoint.
        if (string.IsNullOrWhiteSpace(legacy))
            key.SetValue(PairingGuidSetting, guid);
        key.SetValue(PairedSetting, 1);
    }

    internal static async Task<WirelessAdbPairingConnectionResult> ConnectNewlyPairedDeviceAsync(
        WirelessAdbPairingResult pairing, string connectPort, CancellationToken cancellationToken)
    {
        // adb pair already saved the key. A slow publication or "offline" transport
        // must never cause another pairing attempt or a replay of the code.
        using var window = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        window.CancelAfter(TimeSpan.FromSeconds(24));
        try
        {
            await ConnectionGate.WaitAsync(window.Token);
            try
            {
                return await WaitForPairedDeviceAsync(pairing, connectPort, RunAsync, ReadIdentityAsync,
                    Task.Delay, window.Token);
            }
            finally { ConnectionGate.Release(); }
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested && window.IsCancellationRequested)
        {
            return PairingPending();
        }
    }

    private static WirelessAdbPairingConnectionResult PairingPending() => new(false, null,
        "配对已保存，暂未连接。请保持手机无线调试开启并点「刷新」。仍未发现时，填写无线调试主页的 IP 和连接端口再连接，无需重新配对。");

    internal static string[] PairedConnectionEndpoints(WirelessAdbPairingResult pairing,
        string services, string connectPort)
    {
        var advertised = ParseMdnsEndpointEntries(services)
            .Where(s => s.ServiceType == "_adb-tls-connect._tcp" &&
                TryParseEndpoint(s.Endpoint, out _, out var port) && port != pairing.Port)
            .ToArray();
        var matching = advertised.Where(s => MatchesServiceIdentity(s.Instance, pairing.PairingGuid))
            .Select(s => s.Endpoint).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
        if (matching.Length != 0) return matching;

        // OEMs can use different suffixes for the two advertisements. A unique
        // same-host candidate must still pass the serial/GUID check below.
        var sameHost = advertised.Where(s =>
                TryParseEndpoint(s.Endpoint, out var host, out _) &&
                string.Equals(host, pairing.Host, StringComparison.OrdinalIgnoreCase))
            .Select(s => s.Endpoint).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
        if (sameHost.Length == 1) return sameHost;
        if (sameHost.Length == 0 && TryEndpoint(pairing.Host, connectPort) is { } manual &&
            TryParseEndpoint(manual, out _, out var manualPort) && manualPort != pairing.Port)
            return [manual];
        return [];
    }

    internal static async Task<WirelessAdbPairingConnectionResult> WaitForPairedDeviceAsync(
        WirelessAdbPairingResult pairing, string connectPort,
        Func<CancellationToken, string[], Task<AdbResult>> run,
        Func<string, CancellationToken, Task<string>> readIdentity,
        Func<TimeSpan, CancellationToken, Task> delay,
        CancellationToken token)
    {
        var attempted = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        var connected = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        for (var pass = 0; pass < 15; pass++)
        {
            token.ThrowIfCancellationRequested();
            if (pass > 0) await delay(TimeSpan.FromMilliseconds(Math.Min(2000, 500 * pass)), token);
            try
            {
                // ADB may have connected automatically before the first mDNS
                // snapshot. A snapshot can also disappear after a connect.
                var devices = await run(token, ["devices", "-l"]);
                EnsureSuccess(devices);
                var states = ParseDeviceStates(devices.Output);
                foreach (var (transport, state) in states)
                {
                    if (state != "device" || !IsWirelessTransport(transport)) continue;
                    var named = MatchesServiceIdentity(transport, pairing.PairingGuid);
                    var numeric = TryParseEndpoint(transport, out var host, out var port);
                    var sameHost = numeric && port != pairing.Port &&
                        string.Equals(host, pairing.Host, StringComparison.OrdinalIgnoreCase);
                    if (!named && !connected.Contains(transport) &&
                        !(sameHost && !string.IsNullOrWhiteSpace(pairing.PairingGuid))) continue;

                    var identity = await readIdentity(transport, token);
                    if (identity.Length == 0) continue;
                    // A matching IP alone is insufficient, especially after DHCP
                    // reassignment or when multiple phones are connected.
                    if (!string.IsNullOrWhiteSpace(pairing.PairingGuid) &&
                        (!named || pairing.PairingGuid.StartsWith("adb-", StringComparison.OrdinalIgnoreCase)) &&
                        !MatchesServiceIdentity(pairing.PairingGuid, identity)) continue;
                    return new(true, transport, "设备已成功通过无线 ADB 连接", numeric ? transport : null);
                }

                var mdns = await run(token, ["mdns", "services"]);
                var candidates = PairedConnectionEndpoints(pairing,
                    mdns.ExitCode == 0 ? mdns.Output : string.Empty, connectPort);
                foreach (var endpoint in candidates)
                {
                    if (states.Any(d => d.Transport == endpoint && d.State == "unauthorized"))
                        return new(false, null, "配对已保存，手机尚未授权此连接。请在手机无线调试页面确认授权。");
                    // Give the transport time to become ready. A new port is
                    // tried immediately, even if the old one was still offline.
                    if (attempted.TryGetValue(endpoint, out var previous) && pass - previous < 4) continue;
                    attempted[endpoint] = pass;
                    connected.Remove(endpoint);
                    var result = await run(token, ["connect", endpoint]);
                    if (IsAdbAuthorizationFailure(result.Output, result.Error))
                        return new(false, null, "配对已保存，连接认证失败。请在手机无线调试页面确认授权。");
                    if (result.ExitCode == 0 && !IsAdbConnectionFailure(result.Output, result.Error))
                    {
                        // A failed attempt is only a throttle entry. It must never
                        // make an unrelated cached transport eligible without a GUID.
                        connected.Add(endpoint);
                        break;
                    }
                }
            }
            catch (Exception error) when (error is InvalidOperationException or IOException or TimeoutException)
            {
                // ADB may still be starting. Keep the saved key.
            }
        }
        return PairingPending();
    }
}
