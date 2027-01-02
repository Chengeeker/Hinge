using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;

namespace Hinge.Core;

public enum DesktopRelayState { Disabled, Connecting, Waiting, Matched, Offline, Busy, Unauthorized, Unsupported }

internal static class DesktopRelayHost
{
    internal static async Task RunAsync(DesktopRelayConfig config, Action<DesktopRelayState> report,
        Func<DesktopRelayStream, Task> serve, CancellationToken stop)
    {
        // Use a separate HTTP handler for the upgrade. Never follow a redirect with a host credential.
        using var http = new HttpMessageInvoker(new SocketsHttpHandler
        {
            AllowAutoRedirect = false, UseCookies = false, ConnectCallback = ConnectSocketAsync
        });
        var endpoint = config.Unified
            ? BuildUnifiedEndpoint(config.Endpoint!, "/v1/desktop/host")
            : new Uri($"wss://{config.Host}/v1/host");
        int retry = 1;
        while (!stop.IsCancellationRequested)
        {
            using var socket = new ClientWebSocket();
            socket.Options.SetRequestHeader("Authorization", "Bearer " + config.HostKey);
            if (config.Unified && !string.IsNullOrWhiteSpace(config.RelayDeviceId))
                socket.Options.SetRequestHeader("X-Hinge-Relay-Device", config.RelayDeviceId);
            socket.Options.CollectHttpResponseDetails = true;
            socket.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);
            try
            {
                report(DesktopRelayState.Connecting);
                using (var connect = CancellationTokenSource.CreateLinkedTokenSource(stop))
                {
                    connect.CancelAfter(TimeSpan.FromSeconds(15));
                    await socket.ConnectAsync(endpoint, http, connect.Token).ConfigureAwait(false);
                }
                using var stream = new DesktopRelayStream(socket);
                report(DesktopRelayState.Waiting);
                await stream.WaitForPhoneAsync(stop).ConfigureAwait(false);
                report(DesktopRelayState.Matched);
                await serve(stream).ConfigureAwait(false);
                // A matched pair is single-use. Re-register promptly for desktop profile changes.
                retry = 1;
                continue;
            }
            catch (Exception ex) when (ex is WebSocketException or IOException or HttpRequestException or
                OperationCanceledException or SocketException or InvalidOperationException or TimeoutException or InvalidDataException)
            {
                if (stop.IsCancellationRequested) break;
                if (socket.HttpStatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden)
                {
                    report(DesktopRelayState.Unauthorized);
                    return;
                }
                if (config.Unified && socket.HttpStatusCode == HttpStatusCode.NotFound)
                {
                    report(DesktopRelayState.Unsupported);
                    return;
                }
                report(socket.HttpStatusCode == HttpStatusCode.Conflict ? DesktopRelayState.Busy : DesktopRelayState.Offline);
            }
            try { await Task.Delay(TimeSpan.FromSeconds(retry), stop).ConfigureAwait(false); }
            catch (OperationCanceledException) when (stop.IsCancellationRequested) { break; }
            retry = Math.Min(60, retry * 2);
        }
    }

    private static Uri BuildUnifiedEndpoint(string baseEndpoint, string path)
    {
        var uri = new Uri(baseEndpoint.TrimEnd('/'));
        return new UriBuilder(uri)
        {
            Scheme = uri.Scheme.Equals("https", StringComparison.OrdinalIgnoreCase) ? "wss" : "ws",
            Path = uri.AbsolutePath.TrimEnd('/') + path,
            Query = string.Empty
        }.Uri;
    }

    private static async ValueTask<Stream> ConnectSocketAsync(SocketsHttpConnectionContext context, CancellationToken token)
    {
        var socket = new Socket(SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
        try
        {
            // .NET 8's WebSocket keepalive is an unsolicited pong. TCP probes also detect half-open idle links.
            try
            {
                socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
                socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveTime, 30);
                socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveInterval, 5);
            }
            catch (SocketException) { }
            await socket.ConnectAsync(context.DnsEndPoint, token).ConfigureAwait(false);
            return new NetworkStream(socket, ownsSocket: true);
        }
        catch { socket.Dispose(); throw; }
    }
}
