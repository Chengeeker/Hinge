using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;

namespace Hinge.App;

internal sealed class AdbProcessGate
{
    internal static AdbProcessGate Shared { get; } = new();

    private const int SmShuttingDown = 0x2000;
    private const uint EarlyApplicationShutdown = 0x300;
    private const uint SemFailCriticalErrors = 0x0001;
    private readonly object _lock = new();
    private readonly Func<bool> _isSystemShuttingDown;
    private bool _sessionEnding;

    internal AdbProcessGate(Func<bool>? isSystemShuttingDown = null)
    {
        _isSystemShuttingDown = isSystemShuttingDown ?? (() => GetSystemMetrics(SmShuttingDown) != 0);
    }

    internal bool SessionEnding
    {
        get { lock (_lock) return _sessionEnding || _isSystemShuttingDown(); }
        set { lock (_lock) _sessionEnding = value; }
    }

    internal static bool InitializeShutdownHandling()
    {
        // ADB clients inherit the host's critical error mode at process creation.
        SetErrorMode(GetErrorMode() | SemFailCriticalErrors);
        return SetProcessShutdownParameters(EarlyApplicationShutdown, 0);
    }

    internal void Start(Process process, CancellationToken cancellationToken, string failureMessage)
    {
        lock (_lock)
        {
            cancellationToken.ThrowIfCancellationRequested();
            if (_sessionEnding || _isSystemShuttingDown())
                throw new OperationCanceledException("Windows 正在结束会话，已暂停启动 ADB 和投屏。");
            if (!process.Start()) throw new InvalidOperationException(failureMessage);
        }
    }

    [DllImport("user32.dll", ExactSpelling = true)]
    private static extern int GetSystemMetrics(int index);

    [DllImport("kernel32.dll", ExactSpelling = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetProcessShutdownParameters(uint level, uint flags);

    [DllImport("kernel32.dll", ExactSpelling = true)]
    private static extern uint GetErrorMode();

    [DllImport("kernel32.dll", ExactSpelling = true)]
    private static extern uint SetErrorMode(uint mode);

    // The standalone ADB server outlives the adb client that starts it. When
    // Windows closes a session, stop only Hinge's private server (port 5038),
    // not another application's ADB server (normally port 5037).
    // Talking to the server directly avoids launching adb.exe during shutdown.
    internal static bool TryStopPrivateServer(int port = 5038)
    {
        if (port is < 1 or > 65535) throw new ArgumentOutOfRangeException(nameof(port));
        try
        {
            using var client = new TcpClient(AddressFamily.InterNetwork) { SendTimeout = 250 };
            using var timeout = new CancellationTokenSource(TimeSpan.FromMilliseconds(250));
            client.ConnectAsync(IPAddress.Loopback, port, timeout.Token).AsTask().GetAwaiter().GetResult();
            // ADB host service protocol: four ASCII hex length bytes + service name.
            // 'host:kill' has length 9, so the request is '0009host:kill'.
            client.GetStream().Write("0009host:kill"u8);
            return true;
        }
        catch (SocketException) { return false; }
        catch (IOException) { return false; }
        catch (OperationCanceledException) { return false; }
        catch (ObjectDisposedException) { return false; }
    }
}
