using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Text;
using Microsoft.Win32;
using Windows.ApplicationModel.DataTransfer;
using Windows.Graphics;
using Windows.Foundation;
using Microsoft.UI;
using Microsoft.UI.Input;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Microsoft.UI.Xaml.Navigation;
using Hinge.Core;
using Hinge.Platform;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.Storage.Streams;
using Windows.System;
using WinRT.Interop;

namespace Hinge.App;

public sealed partial class MainWindow : Window
{
    private const uint WmDropFiles = 0x0233;
    private const uint WmQueryEndSession = 0x0011;
    private const uint WmEndSession = 0x0016;
    private const uint WmNcLButtonDown = 0x00A1;
    private const uint WmNcLButtonUp = 0x00A2;
    private const uint GuiInMoveSize = 0x0002;
    private const int VkLButton = 0x01;
    private const int GwlpWndProc = -4;
    private const int DefaultWindowWidth = 1555;
    private const int DefaultWindowHeight = 1000;
    private const uint GwOwner = 4;
    private const int GwlStyle = -16;
    private const long WsCaption = 0x00C00000L;
    private const uint WmSetIcon = 0x0080;
    private const int GclpHicon = -14;
    private const int GclpHiconSm = -34;
    private const nint IconSmall = 0;
    private const nint IconBig = 1;
    private const uint ImageIcon = 1;
    private const uint LrLoadFromFile = 0x00000010;
    private const uint LrDefaultSize = 0x00000040;
    private const uint ElectronNotifyIconMessage = 0x8001;
    private const int WmLeftButtonDown = 0x0201;
    private const uint ElectronFirstNotifyIconId = 3;
    private const uint MaxNotifyIconIdProbe = 32;
    private const string StartupRegistryPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string StartupRegistryValueName = "Hinge";
    private const string UserSettingsRegistryPath = @"Software\Hinge";
    private const string ReceiveDirectorySettingName = "ReceiveDirectory";
    private const string PairingCodeSettingName = "PairingCode";
    private const string RemoteInputEnabledSettingName = "RemoteInputEnabled";
    private const string RemoteInputEncryptionRequiredSettingName = "RemoteInputEncryptionRequired";
    private const string WirelessAdbHostSettingName = "WirelessAdbHost";
    private const string WirelessAdbConnectPortSettingName = "WirelessAdbConnectPort";
    private const string WirelessAdbClipboardSyncSettingName = "WirelessAdbClipboardSync";
    private const string CloudRelayEnabledSettingName = "CloudRelayEnabled";
    private const string CloudRelayEndpointSettingName = "CloudRelayEndpoint";
    private const string CloudRelayDeviceTokenSettingName = "CloudRelayDeviceToken";
    private const string CloudRelayEncryptionKeySettingName = "CloudRelayEncryptionKey";
    private const string ShowTrayBackgroundNoticeSettingName = "ShowTrayBackgroundNotice";
    private const string StartupArgument = "--startup";

    private readonly DeviceIdentity _localIdentity;
    private readonly TrustStore _trustStore;
    private readonly TransferManager _transferManager;
    private readonly Win32ClipboardAdapter _clipboardAdapter;
    private readonly PairingManager _pairingManager;
    private readonly Win32InputInjector _inputInjector;
    private readonly RemoteInputManager _remoteInputManager;
    private readonly Win32NotificationPresenter _notificationPresenter;
    private readonly NotificationManager _notificationManager;
    private readonly SessionManager _sessionManager;
    private readonly DeviceRegistry _registry;
    private readonly DiscoveryService _discoveryService;
    private readonly Win32TrayManager _trayManager;
    private readonly BluetoothWakeAdvertiser _wakeAdvertiser;
    private (string DeviceId, CancellationTokenSource Cancellation)? _bleRecovery;
    private long? _lastBleRecoveryAt;
    private bool _fileWakeActive;
    private readonly WorkspaceRemoteClient _workspaceRemoteClient;
    private readonly PreviewCache _previewCache;
    private readonly CloudRelayClient _cloudRelayClient;
    private readonly CloudRelayTransferService _cloudRelayTransferService;
    private const int InitialFileBatchSize = 200;
    private const int AdditionalFileBatchSize = 200;
    private readonly SemaphoreSlim _fileThumbnailGate = new(GetFileThumbnailConcurrency());
    private readonly SemaphoreSlim _wirelessAdbClipboardSyncGate = new(1, 1);
    private WirelessAdbConnectionManager? _wirelessAdbConnectionManager;
    // Screen sessions are per phone; the current screen page only displays
    // the session belonging to the selected Hinge DeviceId.
    private CancellationTokenSource? _screenCancellation =>
        _deviceWorkspace.SelectedDeviceId is { } id &&
        _screenSessions.TryGetValue(id, out var session) ? session : null;
    private bool _wirelessAdbBusy;
    private string _screenStatus = "投屏尚未启动。";
    private string _screenFrameRate = "实时渲染帧率：未运行";
    private readonly HashSet<SessionConnection> _observedConnections = new();
    private readonly Dictionary<string, DateTime> _automaticConnectAttempts = new(StringComparer.OrdinalIgnoreCase);
    private Microsoft.UI.Dispatching.DispatcherQueueTimer? _historicalReconnectTimer;
    private CancellationTokenSource? _wirelessAdbClipboardSyncCancellation;
    private CancellationTokenSource? _wirelessAdbRecoveryCancellation;
    private string _wirelessAdbRecoveryStatus = "局域网会话掉线后，通过已连接的无线 ADB 尝试唤醒手机。";
    private CancellationTokenSource? _adbConsoleCancellation;
    private CancellationTokenSource? _wirelessAdbQrCancellation;
    private int _adbConsoleRevision;
    private Task? _wirelessAdbClipboardSyncTask;
    private WirelessAdbClipboardBridge? _wirelessAdbClipboardBridge;
    private string? _lastAndroidClipboardText;
    private string _wirelessAdbConnectionStatus = "尚未配对无线 ADB 设备。";
    private string _wirelessAdbClipboardStatus = "剪贴板同步已关闭。";
    private int _wirelessAdbClipboardGeneration;
    private int _desktopClipboardChangeGeneration;
    private readonly DeviceConnectionAttemptTracker _connectionAttempts = new();
    // Preserve a distinct UI row for each device across asynchronous discovery refreshes.
    private readonly Dictionary<string, ListViewItem> _nearbyDeviceRows = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, string> _nearbyDeviceFingerprints = new(StringComparer.OrdinalIgnoreCase);
    private int _deviceRefreshQueued;
    private Device? _activeDevice;
    private SessionConnection? _activeConnection;
    private string _fileCategory = "recent";
    private string _filePath = string.Empty;
    private sealed record PhoneBrowserState(string Category, string Path, int View, int Type, int Document, int Sort);
    private sealed class FileThumbnailRequestState
    {
        public FileThumbnailRequestState(
            RemoteFileEntry entry,
            int generation,
            CancellationToken cancellation)
        {
            Entry = entry;
            Generation = generation;
            Cancellation = cancellation;
        }

        public RemoteFileEntry Entry { get; }
        public int Generation { get; }
        public CancellationToken Cancellation { get; }
        public bool Started { get; set; }
    }

    private readonly Dictionary<string, PhoneBrowserState> _phoneBrowserStates = new(StringComparer.OrdinalIgnoreCase);
    private string? _filePhoneDeviceId;
    private bool _restoringFilePhone;
    private IReadOnlyList<RemoteFileEntry> _visibleFileEntries = Array.Empty<RemoteFileEntry>();
    private int _loadedFileCount;
    private int _remoteFileOffset;
    private int _remoteFileTotal;
    private int _fileLoadGeneration;
    private bool _fileBatchLoading;
    private bool _fileThumbnailResumeQueued;
    private CancellationTokenSource? _fileLoadingCancellation;
    private HomePage? _homePage;
    private FileManagementPage? _filePage;
    private WindowsSettingsPage? _windowsSettingsPage;
    private TransferSettingsPage? _transferSettingsPage;
    private bool _blePairingRunning;
    private string? _blePairingStatus;
    private RemoteSettingsPage? _remoteSettingsPage;
    private ScreenControlPage? _screenControlPage;
    private CloudRelaySettingsPage? _cloudRelaySettingsPage;
    private NotesPage? _notesPage;
    private TodoPage? _todoPage;
    private CalendarPage? _calendarPage;
    private PhotosPage? _photosPage;
    private NotificationHistoryPage? _notificationHistoryPage;
    private PersonalizationPage? _personalizationPage;
    private SettingsPage? _settingsPage;
    private RemoteInputSettingsPage? _remoteInputSettingsPage;
    private readonly HashSet<Page> _configuredPages = new();
    private bool _resizingPane;
    private uint _resizePointerId;
    private AppWindow? _appWindow;
    private InputNonClientPointerSource? _titleBarInput;
    private XamlRoot? _windowXamlRoot;
    private long _paneOpenChangedToken;
    private bool _allowClose;
    private bool _minimizeToTray;
    private bool _showTrayBackgroundNotice;
    private string _receiveDirectory;
    private string _localPairingCode;
    private CloudRelaySettings _cloudRelaySettings;
    private Microsoft.UI.Dispatching.DispatcherQueueTimer? _cloudRelayPollTimer;
    private bool _cloudRelayPollInFlight;
    private readonly CloudRelayPollSchedule _cloudRelaySchedule = new();
    private CancellationTokenSource _cloudRelayConfiguration = new();
    private CloudRelayPresenceClient? _cloudRelayPresenceClient;
    private readonly System.Collections.Concurrent.ConcurrentDictionary<string, RelayPeerPresence> _cloudRelayPeerPresence = new(StringComparer.Ordinal);
    private bool _cloudRelayPresenceSupported;
    private readonly Dictionary<string, string> _remotePairingCodes = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, ContentDialog> _pairingPrompts = new(StringComparer.OrdinalIgnoreCase);
    private static readonly SemaphoreSlim _contentDialogGate = new(1, 1);
    private readonly SemaphoreSlim _remoteMediaReceiveGate = new(1, 1);
    private TaskCompletionSource<string>? _pendingRemoteMedia;
    private string? _pendingRemoteMediaName;
    private string? _pendingRemoteMediaDeviceId;
    private bool _fileSaveInProgress;
    private bool _photoSaveInProgress;
    private IntPtr _nativeDropWindowHandle;
    private IntPtr _originalWindowProc;
    private WindowProcDelegate? _windowProcDelegate;
    private Microsoft.UI.Dispatching.DispatcherQueueTimer? _nativeDragPoller;
    private bool _nativeWindowMoveActive;
    private bool _localPointerGestureActive;
    private bool _nativeInternalRemoteDragActive;
    private bool _nativeWebDavRemoteDragActive;
    private bool _nativeExternalDragActive;
    private DateTime _nativeExternalDragCandidateSince;
    private CancellationTokenSource? _computerDropCancellation;
    private readonly SemaphoreSlim _shellSendGate = new(1, 1);
    private readonly PendingFileSendStore _pendingFileSendStore = new();
    private readonly TransferHistoryStore _transferHistoryStore = new();
    private readonly ConcurrentDictionary<string, CancellationTokenSource> _pendingSendCancellations = new(StringComparer.OrdinalIgnoreCase);
    private static readonly TimeSpan TransferProgressUpdateInterval = TimeSpan.FromMilliseconds(100);
    private readonly ShellSendPipeServer _shellSendPipeServer;
    private IntPtr _windowIconLarge;
    private IntPtr _windowIconSmall;
    private IntPtr _windowIconClassWindowHandle;
    private IntPtr _previousClassIconLarge;
    private IntPtr _previousClassIconSmall;
    private bool _classIconLargeApplied;
    private bool _classIconSmallApplied;

    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate IntPtr WindowProcDelegate(
        IntPtr hWnd,
        uint message,
        IntPtr wParam,
        IntPtr lParam);

    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate bool EnumWindowsProc(
        IntPtr hWnd,
        IntPtr lParam);

    [StructLayout(LayoutKind.Sequential)]
    private struct NativePoint
    {
        public int X;
        public int Y;
    }

    [DllImport("shell32.dll", SetLastError = true)]
    private static extern void DragAcceptFiles(IntPtr hWnd, bool accept);

    [DllImport("shell32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern uint DragQueryFile(
        IntPtr hDrop,
        uint fileIndex,
        [Out] StringBuilder? fileName,
        uint characterCount);

    [DllImport("shell32.dll", SetLastError = true)]
    private static extern bool DragQueryPoint(IntPtr hDrop, out NativePoint point);

    [DllImport("shell32.dll", SetLastError = true)]
    private static extern void DragFinish(IntPtr hDrop);

    [DllImport("user32.dll", EntryPoint = "SetWindowLongPtrW", SetLastError = true)]
    private static extern IntPtr SetWindowLongPtr(
        IntPtr hWnd,
        int index,
        IntPtr newLong);

    [DllImport("user32.dll", EntryPoint = "SetClassLongPtrW", SetLastError = true)]
    private static extern IntPtr SetClassLongPtr(
        IntPtr hWnd,
        int index,
        IntPtr newLong);

    [DllImport("user32.dll", EntryPoint = "CallWindowProcW")]
    private static extern IntPtr CallWindowProc(
        IntPtr previousProc,
        IntPtr hWnd,
        uint message,
        IntPtr wParam,
        IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern short GetAsyncKeyState(int virtualKey);

    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(
        IntPtr hWnd,
        out uint processId);

    [DllImport("user32.dll")]
    private static extern bool EnumWindows(
        EnumWindowsProc callback,
        IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern bool IsWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(IntPtr hWnd);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetClassName(
        IntPtr hWnd,
        StringBuilder className,
        int maxCount);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(
        IntPtr hWnd,
        StringBuilder text,
        int maxCount);

    [DllImport("user32.dll")]
    private static extern IntPtr GetWindow(
        IntPtr hWnd,
        uint command);

    [DllImport("user32.dll")]
    private static extern int GetWindowTextLength(IntPtr hWnd);

    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW", SetLastError = true)]
    private static extern IntPtr GetWindowLongPtr(
        IntPtr hWnd,
        int index);

    [DllImport("user32.dll", EntryPoint = "SendMessageW")]
    private static extern IntPtr SendMessage(
        IntPtr hWnd,
        uint message,
        nint wParam,
        IntPtr lParam);

    [DllImport("user32.dll", EntryPoint = "LoadImageW", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr LoadImage(
        IntPtr hInstance,
        string name,
        uint imageType,
        int width,
        int height,
        uint loadFlags);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool DestroyIcon(IntPtr hIcon);

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool PostMessage(
        IntPtr hWnd,
        uint message,
        IntPtr wParam,
        IntPtr lParam);

    [DllImport("shell32.dll")]
    private static extern int Shell_NotifyIconGetRect(
        ref NotifyIconIdentifier identifier,
        out NativeRect iconLocation);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool GetGUIThreadInfo(
        uint threadId,
        ref NativeGuiThreadInfo guiThreadInfo);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool GetCursorPos(out NativePoint point);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool GetWindowRect(IntPtr hWnd, out NativeRect rect);

    [DllImport("user32.dll")]
    private static extern bool ScreenToClient(IntPtr hWnd, ref NativePoint point);

    [StructLayout(LayoutKind.Sequential)]
    private struct NativeRect
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NotifyIconIdentifier
    {
        public uint Size;
        public IntPtr WindowHandle;
        public uint IconId;
        public Guid GuidItem;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NativeGuiThreadInfo
    {
        public uint Size;
        public uint Flags;
        public IntPtr ActiveWindow;
        public IntPtr FocusWindow;
        public IntPtr CaptureWindow;
        public IntPtr MenuOwnerWindow;
        public IntPtr MoveSizeWindow;
        public IntPtr CaretWindow;
        public NativeRect CaretRect;
    }

    private HomePage Home => _homePage ?? throw new InvalidOperationException("首页尚未加载");
    private ListView DeviceListView => Home.DeviceList;
    private TextBlock DeviceCountText => Home.DeviceCountTextBlock;
    private TextBlock HeroDeviceName => Home.HeroDeviceNameText;
    private TextBlock HeroDeviceDetail => Home.HeroDeviceDetailText;
    private ContentControl HeroDeviceLogo => Home.HeroDeviceLogoControl;
    private TextBlock LocalDeviceInfo => Home.LocalDeviceInfoText;
    private InfoBar ActivityInfoBar => Home.DiscoveryStatus;
    private ListView FileCategoryList => _filePage?.Categories ?? throw new InvalidOperationException("文件管理页面尚未加载");
    private ListView FileListView => _filePage?.Files ?? throw new InvalidOperationException("文件管理页面尚未加载");
    private TextBlock FilePathText => _filePage?.PathText ?? throw new InvalidOperationException("文件管理页面尚未加载");
    private TextBlock FileManagementStatusText => _filePage?.StatusText ?? throw new InvalidOperationException("文件管理页面尚未加载");
    private TextBlock SettingsStatusText => _windowsSettingsPage?.Status ?? throw new InvalidOperationException("Windows 设置页面尚未加载");
    private TextBlock TransferSettingsStatusText => _transferSettingsPage?.Status ?? throw new InvalidOperationException("传输与连接设置页面尚未加载");

    public MainWindow()
    {
        App.LogLifecycle("main-window-constructor-enter");
        InitializeComponent();
        App.LogLifecycle("main-window-initialize-component-complete");
        ApplyWindowFont(LoadWindowFont());
        PageRoot.AddHandler(
            UIElement.PointerPressedEvent,
            new PointerEventHandler(PageRoot_PointerPressed),
            true);
        PageRoot.AddHandler(
            UIElement.PointerReleasedEvent,
            new PointerEventHandler(PageRoot_PointerReleased),
            true);
        _minimizeToTray = LoadMinimizeToTray();
        _showTrayBackgroundNotice = LoadShowTrayBackgroundNotice();
        _receiveDirectory = LoadReceiveDirectory();
        _localPairingCode = LoadPairingCode();
        _cloudRelaySettings = LoadCloudRelaySettings();
        AppNavigation.OpenPaneLength = 200;
        _paneOpenChangedToken = AppNavigation.RegisterPropertyChangedCallback(
            NavigationView.IsPaneOpenProperty, (_, _) => UpdatePaneResizeHandle());
        ThemeBrushes.ApplyPalette(LoadWindowPalette());
        var initialWindowTheme = LoadWindowTheme();
        ApplyWindowTheme(initialWindowTheme);
        ApplyWindowMaterial(LoadWindowMaterial());
        ApplyBackgroundImage(LoadWindowBackgroundPath());
        App.LogLifecycle("configure-app-window-begin");
        ConfigureAppWindow();
        App.LogLifecycle("configure-app-window-complete");
        ApplyAppWindowTitleBarTheme(initialWindowTheme);
        ExtendsContentIntoTitleBar = true;
        SetTitleBar(null);
        if (_appWindow is { } window)
        {
            window.TitleBar.PreferredHeightOption = TitleBarHeightOption.Standard;
            window.TitleBar.IconShowOptions = IconShowOptions.HideIconAndSystemMenu;
            _titleBarInput = InputNonClientPointerSource.GetForWindowId(window.Id);
            window.Changed += IntegratedTitleBar_WindowChanged;
        }
        ThemeBrushes.PaletteChanged += IntegratedTitleBar_PaletteChanged;
        ContentFrame.Navigated += ContentFrame_Navigated;
        ContentFrame.Navigate(typeof(HomePage));
        AppNavigation.SelectedItem = AppNavigation.MenuItems[0];
        App.LogLifecycle("main-window-navigation-complete");

        var identityManager = new DeviceIdentityManager();
        _localIdentity = identityManager.GetOrCreateIdentity();
        _trustStore = new TrustStore();
        _pairingManager = new PairingManager(_localIdentity, _trustStore);
        _transferManager = new TransferManager(_receiveDirectory, App.LogLifecycle);
        _clipboardAdapter = new Win32ClipboardAdapter();
        _inputInjector = new Win32InputInjector();
        _remoteInputManager = new RemoteInputManager(_inputInjector, _trustStore, LoadRemoteInputEnabled(), LoadRemoteInputEncryptionRequired());
        _remoteInputManager.StatusChanged += RemoteInputManager_StatusChanged;
        _notificationPresenter = new Win32NotificationPresenter(
            text => _ = _clipboardAdapter.SetTextAsync(text));
        _notificationManager = new NotificationManager(_notificationPresenter, _trustStore);
        _sessionManager = new SessionManager(
            _localIdentity,
            _trustStore,
            localPairingCode: _localPairingCode);
        _registry = new DeviceRegistry();
        _discoveryService = new DiscoveryService(
            _localIdentity,
            _registry,
            sessionPortProvider: () => _sessionManager.ListeningPort)
        {
            PairingRequired = _localPairingCode.Length > 0
        };
        _trayManager = new Win32TrayManager();
        _wakeAdvertiser = new BluetoothWakeAdvertiser();
        _workspaceRemoteClient = new WorkspaceRemoteClient(_trustStore);
        _previewCache = new PreviewCache();
        _cloudRelayClient = new CloudRelayClient();
        _cloudRelayTransferService = new CloudRelayTransferService(_cloudRelayClient);
        RestoreDeviceWorkspace();
        App.LogLifecycle("main-window-services-created");

        SetHeroDevice(null);
        LocalDeviceInfo.Text = $"本机：{_localIdentity.Name}\nID：{ShortId(_localIdentity.DeviceId)}";

        _registry.DevicesChanged += OnDevicesChanged;
        _discoveryService.ConnectionRequested += OnReverseConnectionRequested;
        _sessionManager.ClientConnected += OnClientConnected;
        _sessionManager.IncomingFrameHandler = OnIncomingFrameAsync;
        _transferManager.TransferProgressChanged += OnTransferProgress;
        _transferManager.FileReceivedFromDevice += OnFileReceived;
        _transferManager.TransferFailed += OnTransferFailed;
        _notificationManager.NotificationReceived += OnNotificationReceived;
        Closed += OnClosed;

        var savedAdbHost = ReadUserSetting(WirelessAdbHostSettingName) as string ?? string.Empty;
        var savedAdbPort = ReadUserSetting(WirelessAdbConnectPortSettingName) as string ?? string.Empty;
        if (WirelessAdbClient.IsPaired(savedAdbHost, savedAdbPort))
        {
            StartWirelessAdbConnectionManager();
            if (_deviceWorkspace.SelectedDeviceId is { } id &&
                IsDeviceClipboardEnabled(id))
            {
                var endpoint = GetDeviceAdbEndpoint(id);
                _ = ConfigureWirelessAdbClipboardSyncAsync(true, endpoint.Host,
                    endpoint.Port, id);
            }
        }

        try
        {
            _trayManager.Initialize("Hinge Work", "Hinge — 局域网智能协同平台已就绪");
            _trayManager.OpenRequested += (_, _) => DispatcherQueue.TryEnqueue(() =>
            {
                _appWindow?.Show();
                Activate();
            });
            _trayManager.TransferRequested += (_, _) => DispatcherQueue.TryEnqueue(async () =>
            {
                _appWindow?.Show();
                Activate();
                try { await PickAndSendFileAsync(); }
                catch (Exception exception)
                {
                    await ShowDialogAsync("无法打开文件选择器", exception.Message, false);
                }
            });
            _trayManager.ExitRequested += (_, _) => DispatcherQueue.TryEnqueue(() =>
            {
                App.LogLifecycle("tray-exit-requested");
                _allowClose = true;
                _appWindow?.Show();
                Close();
            });
        }
        catch
        {
            // The tray is optional; the main WinUI window remains usable without it.
        }

        // Reconcile only work persisted by the previous instance, before accepting new work.
        var pendingFiles = _pendingFileSendStore.GetAll();
        _transferHistoryStore.Recover(pendingFiles);
        foreach (var pending in pendingFiles)
        {
            var paths = pending.OutstandingPaths(_transferHistoryStore.GetAll());
            if (paths.Length < pending.FilePaths.Count)
                _pendingFileSendStore.SettlePaths(pending.Id, pending.FilePaths.Except(paths, StringComparer.OrdinalIgnoreCase));
            if (paths.Length > 0) EnsurePendingTransferHistory(pending with { FilePaths = paths });
        }

        _sessionManager.StartListener();
        App.LogLifecycle($"session-listener-started listening={_sessionManager.IsListening}");
        _discoveryService.Start();
        App.LogLifecycle($"discovery-started listening={_discoveryService.IsListening}");
        if (!_sessionManager.IsListening)
        {
            DiscoveryInfoBar.Severity = InfoBarSeverity.Error;
            DiscoveryInfoBar.Title = "设备会话未监听";
            DiscoveryInfoBar.Message = _sessionManager.LastError ??
                $"TCP {Constants.SessionTcpPort} 被占用；请关闭旧版 Hinge 后重试。";
            HeaderStatusText.Text = "会话服务异常";
        }
        else if (!_discoveryService.IsListening)
        {
            DiscoveryInfoBar.Severity = InfoBarSeverity.Error;
            DiscoveryInfoBar.Title = "设备发现服务未监听标准端口";
            DiscoveryInfoBar.Message = _discoveryService.LastError ?? "请检查 UDP 52830 是否被其他程序占用。";
            HeaderStatusText.Text = "发现服务异常";
        }
        Home.ApplyThemePalette();
        RefreshDeviceList(_registry.GetAllDevices());
        RefreshExplorerSendMenu();
        App.LogLifecycle("explorer-menu-refreshed");
        _shellSendPipeServer = new ShellSendPipeServer(arguments =>
        {
            HandleActivationArguments(arguments);
        });
        RefreshTransferHistory();
        StartCloudRelayPolling();
        App.LogLifecycle("main-window-constructor-complete");
        if (_desktopSharingEnabled)
            DispatcherQueue.TryEnqueue(() => _ = RestoreDesktopSharingPreferenceAsync());
    }

    public bool HandleActivationArguments(string? arguments)
    {
        if (!ShellSendRequest.IsMarked(arguments)) return false;

        if (!ShellSendRequest.TryParse(arguments, out var request) || request == null)
        {
            _trayManager.ShowNotification("Hinge", "无法读取资源管理器选中的文件。请重试。");
            return true;
        }

        DispatcherQueue.TryEnqueue(() => _ = SendShellFilesAsync(request));
        return true;
    }

    private void ContentFrame_Navigated(object sender, NavigationEventArgs e)
    {
        // 页面标题和设备发现提示不再作为全局内容层显示；各页面只保留自己的
        // 内容布局，避免每次切换都重复占用顶部空间。
        DiscoveryInfoBar.Visibility = Visibility.Collapsed;
        HeaderBackButton.Visibility = Visibility.Collapsed;
        switch (e.Content)
        {
            case HomePage home:
                _homePage = home;
                ConfigureHomePage(home);
                RefreshTransferHistory();
                break;
            case FileManagementPage files:
                _filePage = files;
                ConfigureFileManagementPage(files);
                break;
            case SettingsPage settings:
                _settingsPage = settings;
                ConfigureSettingsPage(settings);
                break;
            case WindowsSettingsPage windowsSettings:
                _windowsSettingsPage = windowsSettings;
                ConfigureWindowsSettingsPage(windowsSettings);
                break;
            case TransferSettingsPage transferSettings:
                _transferSettingsPage = transferSettings;
                ConfigureTransferSettingsPage(transferSettings);
                break;
            case RemoteSettingsPage remoteSettings:
                _remoteSettingsPage = remoteSettings;
                remoteSettings.RemoteStatus.Text = GetRemoteInputSettingsSummary();
                remoteSettings.PhoneStatus.Text = _screenCancellation != null ? "正在投屏" : "未运行";
                if (_configuredPages.Add(remoteSettings))
                {
                    remoteSettings.Back.Click += (_, _) => ContentFrame.Navigate(typeof(SettingsPage));
                    remoteSettings.PhoneScreen.Click += (_, _) => ContentFrame.Navigate(typeof(ScreenControlPage));
                    remoteSettings.RemoteInput.Click += (_, _) => ContentFrame.Navigate(typeof(RemoteInputSettingsPage));
                }
                break;
            case ScreenControlPage screenControl:
                if (!ReferenceEquals(_screenControlPage, screenControl))
                {
                    _screenControlPage = screenControl;
                    ConfigureScreenControlPage(screenControl);
                }
                UpdateScreenStatus(_screenStatus);
                break;
            case RemoteInputSettingsPage remoteInputSettings:
                _remoteInputSettingsPage = remoteInputSettings;
                ConfigureRemoteInputSettingsPage(remoteInputSettings);
                break;
            case GameLayoutSettingsPage gameLayoutSettings:
                ConfigureGameLayoutSettingsPage(gameLayoutSettings);
                break;
            case CloudRelaySettingsPage cloudRelaySettings:
                _cloudRelaySettingsPage = cloudRelaySettings;
                ConfigureCloudRelaySettingsPage(cloudRelaySettings);
                break;
            case PersonalizationPage personalization:
                _personalizationPage = personalization;
                ConfigurePersonalizationPage(personalization);
                break;
            case NotesPage notes:
                _notesPage = notes;
                ConfigureNotesPage(notes);
                _ = notes.LoadAsync(SelectedWorkspaceConnection());
                break;
            case TodoPage todo:
                _todoPage = todo;
                ConfigureTodoPage(todo);
                _ = todo.LoadAsync(SelectedWorkspaceConnection());
                break;
            case CalendarPage calendar:
                _calendarPage = calendar;
                ConfigureCalendarPage(calendar);
                _ = calendar.LoadAsync(SelectedWorkspaceConnection());
                break;
            case PhotosPage photos:
                _photosPage = photos;
                ConfigurePhotosPage(photos);
                _ = photos.LoadAsync(SelectedWorkspaceConnection());
                break;
            case NotificationHistoryPage notificationHistory:
                _notificationHistoryPage = notificationHistory;
                ConfigureNotificationHistoryPage(notificationHistory);
                _ = notificationHistory.LoadAsync(SelectedWorkspaceConnection());
                break;
            case FeaturePage feature:
                ConfigureFeaturePage(feature);
                break;
        }

        ApplyCurrentFontToVisualTree();
        DispatcherQueue.TryEnqueue(ApplyCurrentFontToVisualTree);
    }

    private void PageRoot_DragOver(object sender, DragEventArgs e)
    {
        RouteExternalDragOver(e);
    }

    private void PageRoot_DragLeave(object sender, DragEventArgs e)
    {
        RouteExternalDragLeave(e);
    }

    private void PageRoot_Drop(object sender, DragEventArgs e)
    {
        RouteExternalDrop(e);
    }

    private void ContentFrame_DragOver(object sender, DragEventArgs e)
    {
        RouteExternalDragOver(e);
    }

    private void RouteExternalDragOver(DragEventArgs e)
    {
        if (!_nativeInternalRemoteDragActive && IsNavigationPanePoint(e.GetPosition(PageRoot).X))
        {
            HideNativeDragFeedback();
            e.AcceptedOperation = DataPackageOperation.None;
            e.Handled = true;
            return;
        }

        // While a Hinge file is being dragged out, the only valid in-app drop
        // target is the visible cancel zone. Do not let page-level handlers
        // reinterpret that drag as a new computer-to-phone upload.
        if (_nativeInternalRemoteDragActive)
        {
            e.AcceptedOperation = DataPackageOperation.None;
            e.Handled = true;
            return;
        }

        switch (ContentFrame.Content)
        {
            case FileManagementPage files:
                files.HandleExternalDragOver(e);
                break;
            case PhotosPage photos:
                photos.HandleExternalDragOver(e);
                break;
            default:
                e.AcceptedOperation = DataPackageOperation.None;
                break;
        }
    }

    private void ContentFrame_DragLeave(object sender, DragEventArgs e)
    {
        RouteExternalDragLeave(e);
    }

    private void RouteExternalDragLeave(DragEventArgs e)
    {
        switch (ContentFrame.Content)
        {
            case FileManagementPage files:
                files.HandleExternalDragLeave(e);
                break;
            case PhotosPage photos:
                photos.HandleExternalDragLeave(e);
                break;
        }
    }

    private void ContentFrame_Drop(object sender, DragEventArgs e)
    {
        RouteExternalDrop(e);
    }

    private void RouteExternalDrop(DragEventArgs e)
    {
        if (!_nativeInternalRemoteDragActive && IsNavigationPanePoint(e.GetPosition(PageRoot).X))
        {
            HideNativeDragFeedback();
            e.AcceptedOperation = DataPackageOperation.None;
            e.Handled = true;
            return;
        }

        if (_nativeInternalRemoteDragActive)
        {
            e.AcceptedOperation = DataPackageOperation.None;
            e.Handled = true;
            return;
        }

        switch (ContentFrame.Content)
        {
            case FileManagementPage files:
                files.HandleExternalDrop(e);
                break;
            case PhotosPage photos:
                photos.HandleExternalDrop(e);
                break;
            default:
                e.AcceptedOperation = DataPackageOperation.None;
                break;
        }
    }

    private void ShowInternalRemoteDragCancelZone(bool isWebDavFile = false)
    {
        _nativeInternalRemoteDragActive = true;
        _nativeWebDavRemoteDragActive = isWebDavFile;
        DragCancelTitle.Text = isWebDavFile ? "取消下载" : "取消发送";
        DragCancelDescription.Text = isWebDavFile ? "松开鼠标取消本次下载" : "松开鼠标取消本次发送";
        DragCancelZone.Visibility = Visibility.Visible;
        DragCancelZone.IsHitTestVisible = true;
    }

    private void HideInternalRemoteDragCancelZone()
    {
        _nativeInternalRemoteDragActive = false;
        _nativeWebDavRemoteDragActive = false;
        DragCancelZone.IsHitTestVisible = false;
        DragCancelZone.Visibility = Visibility.Collapsed;
    }

    private void PageRoot_PointerPressed(object sender, PointerRoutedEventArgs e)
    {
        if (!e.GetCurrentPoint(PageRoot).Properties.IsLeftButtonPressed) return;

        // This press originated inside our own window. Keep it distinct from
        // an Explorer drag that enters the window with the button already held.
        _localPointerGestureActive = true;
        _nativeExternalDragCandidateSince = default;
        if (_nativeExternalDragActive)
        {
            _nativeExternalDragActive = false;
            HideNativeDragFeedback();
        }
    }

    private void PageRoot_PointerReleased(object sender, PointerRoutedEventArgs e)
    {
        _localPointerGestureActive = false;
    }

    private void DragCancelZone_DragOver(object sender, DragEventArgs e)
    {
        // The zone is made visible only by DragStarting for a Hinge remote
        // file. Use that local state as the authority instead of relying on a
        // custom DataPackage property surviving the WinUI/OLE hand-off.
        if (!_nativeInternalRemoteDragActive)
        {
            e.AcceptedOperation = DataPackageOperation.None;
            return;
        }

        e.AcceptedOperation = DataPackageOperation.Copy;
        e.DragUIOverride.Caption = _nativeWebDavRemoteDragActive ? "松开以取消下载" : "松开以取消发送";
        e.DragUIOverride.IsGlyphVisible = true;
        e.Handled = true;
    }

    private void DragCancelZone_DragLeave(object sender, DragEventArgs e)
    {
        // Keep the zone visible while the current drag is outside the app so
        // that the user can bring the file back and cancel it deliberately.
    }

    private void DragCancelZone_Drop(object sender, DragEventArgs e)
    {
        if (!_nativeInternalRemoteDragActive)
        {
            e.AcceptedOperation = DataPackageOperation.None;
            return;
        }

        bool cancelWebDavDownload = _nativeWebDavRemoteDragActive;
        HideInternalRemoteDragCancelZone();
        if (cancelWebDavDownload)
        {
            _filePage?.CancelWebDavRemoteDrag();
            StatusText.Text = "已取消 WebDAV 文件拖出";
            if (_filePage != null) _filePage.StatusText.Text = "已取消 WebDAV 文件拖出";
        }
        else
        {
            _computerDropCancellation?.Cancel();
            StatusText.Text = "已取消发送";
            if (_filePage != null) _filePage.StatusText.Text = "已取消发送";
        }
        e.AcceptedOperation = DataPackageOperation.Copy;
        e.Handled = true;
    }

    private void ConfigureHomePage(HomePage page)
    {
        if (!_configuredPages.Add(page)) return;
        page.DeviceList.ItemClick += DeviceListView_ItemClick;
        page.Refresh.Click += BtnRefresh_Click;
        page.FindByIp.Click += FindByIp_Click;
        page.SendFile.Click += BtnFiles_Click;
        page.TransferCancelRequested += Home_TransferCancelRequested;
        page.TransferHistoryDeleteRequested += Home_TransferHistoryDeleteRequested;
        page.TransferHistoryClearRequested += Home_TransferHistoryClearRequested;
        page.TransferLocationRequested += Home_TransferLocationRequested;
    }

    private void ConfigureFileManagementPage(FileManagementPage page)
    {
        if (_configuredPages.Add(page))
        {
            _filePhoneDeviceId = null;
            page.NearEndReached += FilePage_NearEndReached;
            page.PhoneSelected += (_, _) => SelectFilePhone(page);
            page.ConnectPhoneRequested += (_, _) => NavigateTo("首页", 0);
            page.SourceSelected += (_, _) =>
            {
                Interlocked.Increment(ref _fileLoadGeneration);
                _fileLoadingCancellation?.Cancel();
            };
            page.WebDavRemoteDragStarted += (_, _) => ShowInternalRemoteDragCancelZone(isWebDavFile: true);
            page.SourceTabDragStarted += (_, _) =>
            {
                _nativeExternalDragCandidateSince = default;
                _nativeExternalDragActive = false;
                HideNativeDragFeedback();
            };
            page.Categories.SelectionChanged += FileCategory_SelectionChanged;
            page.Files.ItemClick += FileListView_ItemClick;
            page.GridFiles.ItemClick += FileListView_ItemClick;
            ConfigureRemoteFileBackgroundMenu(page);
            page.GridFiles.Loaded += FileGridView_Loaded;
            page.GridFiles.SizeChanged += FileGridView_SizeChanged;
            page.ViewMode.SelectionChanged += FileViewMode_SelectionChanged;
            page.ApplyViewMode();
            page.SelectionStateChanged += FileSelectionStateChanged;
            page.SelectFiles.Click += SelectFilesButton_Click;
            page.SelectAllFiles.Click += (_, _) => _filePage?.ToggleSelectAll();
            page.SaveSelectedFiles.Click += SaveSelectedFilesButton_Click;
            page.DeleteSelectedFiles.Click += DeleteSelectedFilesButton_Click;
            page.CancelSelection.Click += CancelSelectionButton_Click;
            page.ImportFile.Click += BtnFiles_Click;
            page.ReconnectPhone.Click += ReconnectFilePhone_Click;
            page.RefreshFiles.Click += BtnRefreshFiles_Click;
            page.NavigateBack.Click += BtnBackRemoteFolder_Click;
            page.TypeFilter.SelectionChanged += FileFilter_SelectionChanged;
            page.DocumentFilter.SelectionChanged += FileFilter_SelectionChanged;
            page.SortOptions.SelectionChanged += FileFilter_SelectionChanged;
            page.FilesDropped += ComputerFilesDropped;
        }

        // Navigated is the one lifecycle callback guaranteed to run for both
        // a new page and the cached page. Never leave the XAML placeholder on
        // screen while waiting for an unrelated selection/Loaded event.
        page.StatusText.Text = "正在检查设备连接…";
        RefreshFilePhoneSources();
        if (page.IsPhoneSelected && page.SelectedPhoneDeviceId == null && _activeDevice != null)
            page.SelectPhone(_activeDevice.DeviceId);
        QueueFileManagementRefresh();
    }

    private async void ReconnectFilePhone_Click(object sender, RoutedEventArgs e)
    {
        if (_filePage?.SelectedPhoneDeviceId is not { } id) return;
        if (!_registry.TryGetDevice(id, out var device) || device == null || device.NetworkAddresses.Count == 0)
        {
            await ShowStatusAsync("暂未发现此手机", "请打开手机上的 Hinge 并连接到同一局域网，然后在首页连接此手机。");
            return;
        }
        _filePage.ReconnectPhone.IsEnabled = false;
        try { await ConnectDeviceAsync(device, automatic: false); }
        finally
        {
            if (_filePage != null) _filePage.ReconnectPhone.IsEnabled = true;
            QueueFileManagementRefresh();
        }
    }

    private IReadOnlyList<PhoneDeviceTarget> GetPhoneTargets(bool connectedOnly = false)
    {
        var live = _sessionManager.ActiveConnections.Where(c => c.IsSessionReady &&
            !string.IsNullOrWhiteSpace(c.RemoteDeviceId) &&
            string.Equals(c.PeerInfo?.Platform, "android", StringComparison.OrdinalIgnoreCase))
            .Select(c => new PhoneDeviceTarget(c.RemoteDeviceId!,
                _registry.TryGetDevice(c.RemoteDeviceId!, out var device) && device != null
                    ? device.Name : c.PeerInfo?.Name ?? "Android 手机", true));
        var known = _trustStore.GetAllTrustedDevices().Where(d => d.TrustState == TrustState.Trusted &&
            (!_registry.TryGetDevice(d.DeviceId, out var device) || device?.Platform == DevicePlatform.Android))
            .Select(d => new PhoneDeviceTarget(d.DeviceId, d.Name, false));
        return PhoneDeviceTarget.Merge(live.Concat(known), connectedOnly);
    }

    private void RefreshFilePhoneSources() => _filePage?.UpdatePhones(GetPhoneTargets(connectedOnly: true));

    private void SelectFilePhone(FileManagementPage page)
    {
        var id = page.SelectedPhoneDeviceId;
        if (!string.Equals(id, _filePhoneDeviceId, StringComparison.OrdinalIgnoreCase))
        {
            if (_filePhoneDeviceId != null)
                _phoneBrowserStates[_filePhoneDeviceId] = new(_fileCategory, _filePath, page.ViewMode.SelectedIndex,
                    page.TypeFilter.SelectedIndex, page.DocumentFilter.SelectedIndex, page.SortOptions.SelectedIndex);
            _filePhoneDeviceId = id;
            var state = id != null && _phoneBrowserStates.TryGetValue(id, out var saved)
                ? saved : new PhoneBrowserState("recent", "", 0, 0, 0, 5);
            _restoringFilePhone = true;
            try
            {
                _fileCategory = state.Category; _filePath = state.Path;
                page.Categories.SelectedItem = page.Categories.Items.OfType<ListViewItem>()
                    .FirstOrDefault(item => (string)item.Tag == state.Category);
                ConfigureFileFilters(state.Category);
                page.ViewMode.SelectedIndex = state.View;
                page.TypeFilter.SelectedIndex = state.Type;
                page.DocumentFilter.SelectedIndex = state.Document;
                page.SortOptions.SelectedIndex = state.Sort;
                page.ApplyViewMode();
                page.ExitSelectionMode();
                Interlocked.Increment(ref _fileLoadGeneration);
                _fileLoadingCancellation?.Cancel();
                ClearFileItemViews();
                // Browsing another phone is page-local, not a global workspace change.
            }
            finally { _restoringFilePhone = false; }
        }
        // The files page retains its own selected phone and must not silently
        // redirect notes, calendar, notifications or outgoing transfers.
        QueueFileManagementRefresh();
    }

    private void QueueFileManagementRefresh(bool forceRefresh = false)
    {
        if (_filePage == null) return;
        DispatcherQueue.TryEnqueue(async () =>
        {
            try
            {
                await RefreshRemoteFilesAsync(_fileCategory, _filePath, forceRefresh);
            }
            catch (Exception exception)
            {
                if (_filePage == null) return;
                _filePage.StatusText.Text = "文件管理初始化失败";
                ShowFileErrorState(exception.Message);
            }
        });
    }

    private void FilePage_NearEndReached(object? sender, EventArgs e)
    {
        if (_filePage?.IsPhoneSelected != true) return;
        _ = AppendNextFileBatchAsync();
    }

    private void FileGridView_Loaded(object sender, RoutedEventArgs e) =>
        ScheduleFileThumbnailResume();

    private void FileGridView_SizeChanged(object sender, SizeChangedEventArgs e) =>
        ScheduleFileThumbnailResume();

    private void ScheduleFileThumbnailResume()
    {
        if (_fileThumbnailResumeQueued) return;
        _fileThumbnailResumeQueued = true;
        if (!DispatcherQueue.TryEnqueue(() =>
            {
                _fileThumbnailResumeQueued = false;
                if (_filePage is not { IsPhoneSelected: true, IsGridMode: true } page ||
                    page.GridFiles.Visibility != Visibility.Visible)
                {
                    return;
                }

                ResumeFileThumbnails(page.GridFiles);
            }))
        {
            _fileThumbnailResumeQueued = false;
        }
    }

    private void ResumeFileThumbnails(DependencyObject root)
    {
        if (root is Image image)
        {
            StartFileThumbnailRequest(image);
            return;
        }

        for (var index = 0; index < VisualTreeHelper.GetChildrenCount(root); index++)
        {
            ResumeFileThumbnails(VisualTreeHelper.GetChild(root, index));
        }
    }

    private void FileThumbnail_Loaded(object sender, RoutedEventArgs e)
    {
        if (sender is Image image) StartFileThumbnailRequest(image);
    }

    private void StartFileThumbnailRequest(Image image)
    {
        if (!image.IsLoaded || image.Source != null ||
            image.Tag is not FileThumbnailRequestState request || request.Started ||
            request.Generation != _fileLoadGeneration || request.Cancellation.IsCancellationRequested)
        {
            return;
        }

        request.Started = true;
        _ = LoadRemoteFileThumbnailAsync(
            image,
            request.Entry,
            request.Generation,
            request.Cancellation);
    }

    private void FileSelectionStateChanged(object? sender, EventArgs e)
    {
        if (_filePage == null) return;
        var hasSelection = _filePage.GetSelectedEntries().Count > 0;
        _filePage.SaveSelectedFiles.IsEnabled = !_fileSaveInProgress && hasSelection;
        _filePage.DeleteSelectedFiles.IsEnabled = hasSelection;
    }

    private void SelectFilesButton_Click(object sender, RoutedEventArgs e)
    {
        _filePage?.EnterSelectionMode();
    }

    private void CancelSelectionButton_Click(object sender, RoutedEventArgs e)
    {
        _filePage?.ExitSelectionMode();
    }

    private async void SaveSelectedFilesButton_Click(object sender, RoutedEventArgs e)
    {
        if (_filePage == null || _fileSaveInProgress) return;
        var entries = _filePage.GetSelectedEntries();
        if (entries.Count == 0) return;

        _fileSaveInProgress = true;
        _filePage.SaveSelectedFiles.IsEnabled = false;
        try
        {
            await SaveSelectedFilesAsync(entries);
        }
        finally
        {
            _fileSaveInProgress = false;
            FileSelectionStateChanged(this, EventArgs.Empty);
        }
    }

    private async void DeleteSelectedFilesButton_Click(object sender, RoutedEventArgs e)
    {
        if (_filePage == null) return;
        var entries = _filePage.GetSelectedEntries();
        if (entries.Count == 0) return;
        var connection = GetFileConnection(entries[0]);
        var generation = _fileLoadGeneration;

        if (!await ConfirmFileActionAsync(((FrameworkElement)Content).XamlRoot, "删除选中文件？",
            $"将从手机中删除 {entries.Count} 个文件。此操作无法撤销。", "删除", destructive: true)) return;

        if (connection == null)
        {
            await ShowDialogAsync("无法删除", "设备会话已断开，请重新连接手机。", false);
            return;
        }

        try
        {
            FileManagementStatusText.Text = $"正在删除 {entries.Count} 个文件…";
            var deleted = await _workspaceRemoteClient.DeleteFilesAsync(
                connection,
                entries.Select(entry => entry.Uri).ToArray());
            if (generation == _fileLoadGeneration)
            {
                _filePage.ExitSelectionMode();
                await RefreshRemoteFilesAsync(_fileCategory, _filePath, forceRefresh: true);
                FileManagementStatusText.Text = $"已删除 {deleted} 个文件";
            }
        }
        catch (Exception exception)
        {
            await ShowDialogAsync("删除失败", exception.Message, false);
        }
    }

    private void ConfigureSettingsPage(SettingsPage page)
    {
        _settingsPage = page;
        page.ScreenControl.Click -= OpenScreenControl_Click;
        page.ScreenControl.Click += OpenScreenControl_Click;
        if (!_configuredPages.Add(page)) return;
        page.Personalization.Click += BtnPersonalization_Click;
        page.WindowsSettings.Click += (_, _) => ContentFrame.Navigate(typeof(WindowsSettingsPage));
        page.TransferSettings.Click += (_, _) => ContentFrame.Navigate(typeof(TransferSettingsPage));
        page.CloudRelaySettings.Click += (_, _) => ContentFrame.Navigate(typeof(CloudRelaySettingsPage));
        page.WebDavSettings.Click += (_, _) => ContentFrame.Navigate(typeof(WebDavSettingsPage));
        page.CheckUpdates.Click += CheckUpdates_Click;
        page.Licenses.Click += (_, _) => ContentFrame.Navigate(typeof(AppDocumentPage), "licenses");
        page.Privacy.Click += (_, _) => ContentFrame.Navigate(typeof(AppDocumentPage), "privacy");
        page.About.Click += (_, _) => ContentFrame.Navigate(typeof(AboutPage));
    }

    private void ConfigureGameLayoutSettingsPage(GameLayoutSettingsPage page)
    {
        page.Configure(_sessionManager, _trustStore);
        if (!_configuredPages.Add(page)) return;
        page.BackToSettings.Click += (_, _) => ContentFrame.Navigate(typeof(RemoteInputSettingsPage));
    }

    private Task? _remoteControlKeyLoad;
    private string? _remoteControlToken;
    private async Task InitializeRemoteControlKeyAsync(bool rotate = false)
    {
        var key = await RemoteControlKeyStore.LoadOrCreateAsync(rotate);
        _remoteInputManager.SetControlKey(key);
        _remoteControlToken = "HRC1-" + Convert.ToBase64String(key);
        System.Security.Cryptography.CryptographicOperations.ZeroMemory(key);
    }

    private async void ConfigureRemoteInputSettingsPage(RemoteInputSettingsPage page)
    {
        page.AllowRemoteInput.IsOn = _remoteInputManager.Enabled;
        page.RequireEncryption.IsOn = _remoteInputManager.EncryptionRequired;
        UpdateRemoteInputSettingsUi();
        if (!_configuredPages.Add(page)) return;
        page.BackToSettings.Click += HeaderBackButton_Click;
        page.GameLayoutSettings.Click += (_, _) => ContentFrame.Navigate(typeof(GameLayoutSettingsPage));
        ConfigureDesktopSharing(page);
        page.AllowRemoteInput.Toggled += RemoteInputEnabled_Toggled;
        page.RequireEncryption.Toggled += RemoteInputEncryption_Toggled;
        async Task LoadControlKey(bool rotate)
        {
            page.RotateToken.IsEnabled = false;
            try
            {
                if (rotate) await _remoteInputManager.SetEnabledAsync(false);
                if (rotate || _remoteControlKeyLoad == null || _remoteControlKeyLoad.IsFaulted)
                    _remoteControlKeyLoad = InitializeRemoteControlKeyAsync(rotate);
                await _remoteControlKeyLoad;
                page.ControlToken.Text = _remoteControlToken ?? string.Empty;
            }
            catch (Exception) { page.ControlToken.Text = "无法读取远控密钥，请检查本机用户数据权限。"; }
            finally { page.RotateToken.IsEnabled = true; UpdateRemoteInputSettingsUi(); }
        }
        page.RotateToken.Click += async (_, _) => await LoadControlKey(true);
        if (_remoteInputManager.EncryptionRequired)
            await LoadControlKey(false);
    }

    private async void RemoteInputEnabled_Toggled(object sender, RoutedEventArgs e)
    {
        bool enabled = _remoteInputSettingsPage?.AllowRemoteInput.IsOn == true;
        WriteUserSetting(RemoteInputEnabledSettingName, enabled ? 1 : 0);
        await _remoteInputManager.SetEnabledAsync(enabled);
        UpdateRemoteInputSettingsUi();
    }

    private async void RemoteInputEncryption_Toggled(object sender, RoutedEventArgs e)
    {
        var toggle = _remoteInputSettingsPage?.RequireEncryption;
        if (toggle == null) return;
        bool required = toggle.IsOn;
        toggle.IsEnabled = false;
        WriteUserSetting(RemoteInputEncryptionRequiredSettingName, required ? 1 : 0);
        try
        {
            if (required)
            {
                _remoteControlKeyLoad ??= InitializeRemoteControlKeyAsync();
                await _remoteControlKeyLoad;
                if (_remoteInputSettingsPage is { } page)
                    page.ControlToken.Text = _remoteControlToken ?? string.Empty;
            }
            await _remoteInputManager.SetEncryptionRequiredAsync(required);
        }
        catch
        {
            WriteUserSetting(RemoteInputEncryptionRequiredSettingName, required ? 0 : 1);
            toggle.IsOn = !required;
        }
        finally
        {
            toggle.IsEnabled = true;
            UpdateRemoteInputSettingsUi();
        }
    }

    private void RemoteInputManager_StatusChanged(object? sender, EventArgs e) =>
        DispatcherQueue.TryEnqueue(UpdateRemoteInputSettingsUi);

    private void UpdateRemoteInputSettingsUi()
    {
        var deviceName = _remoteInputManager.ActiveDeviceName;
        string summary = GetRemoteInputSettingsSummary();
        if (_remoteSettingsPage != null) _remoteSettingsPage.RemoteStatus.Text = summary;
        if (_remoteInputSettingsPage is not { } page) return;

        page.AllowRemoteInput.IsOn = _remoteInputManager.Enabled;
        page.RequireEncryption.IsOn = _remoteInputManager.EncryptionRequired;
        page.TokenPanel.Visibility = _remoteInputManager.EncryptionRequired
            ? Visibility.Visible
            : Visibility.Collapsed;
        page.Status.Text = summary;
        page.StatusDetails.Text = !_remoteInputManager.Enabled
            ? "手机无法操作电脑。桌面共享开启时，已获授权的手机仍可观看。"
            : deviceName != null && _remoteInputManager.ActiveControlEncrypted
                ? $"“{deviceName}”正在通过加密连接控制电脑。关闭远控会结束控制。"
            : !_remoteInputManager.EncryptionRequired
                ? "独立触控板和游戏模式的指令未加密，请仅在可信局域网使用。电脑桌面的画面和操作始终加密。"
                : "远控已允许，等待手机打开电脑桌面或触控板。";
    }

    private string GetRemoteInputSettingsSummary() =>
        !_remoteInputManager.Enabled
            ? "已关闭"
            : _remoteInputManager.ActiveDeviceName is { } deviceName
                ? $"正在由 {deviceName} 控制{(_remoteInputManager.ActiveControlEncrypted ? "（已加密）" : "（局域网未加密）")}"
                : $"已开启，等待手机控制{(_remoteInputManager.EncryptionRequired ? string.Empty : "（独立触控板未加密）")}";

    private void ConfigureWindowsSettingsPage(WindowsSettingsPage page)
    {
        if (!_configuredPages.Add(page)) return;
        page.BackToSettings.Click += HeaderBackButton_Click;
        page.NotificationStatus.Text = _notificationPresenter.SystemNotificationStatus;
        page.OpenNotificationSettings.Click += OpenNotificationSettings_Click;
        page.MinimizeToTray.IsOn = _minimizeToTray;
        page.MinimizeToTray.Toggled += MinimizeToTray_Toggled;
        page.ShowTrayBackgroundNotice.IsOn = _showTrayBackgroundNotice;
        page.ShowTrayBackgroundNotice.IsEnabled = _minimizeToTray;
        page.ShowTrayBackgroundNotice.Toggled += ShowTrayBackgroundNotice_Toggled;
        page.StartWithWindows.IsOn = LoadStartWithWindows();
        page.SilentStartup.IsOn = LoadSilentStartup();
        page.SilentStartup.IsEnabled = page.StartWithWindows.IsOn;
        page.StartWithWindows.Toggled += StartWithWindows_Toggled;
        page.SilentStartup.Toggled += SilentStartup_Toggled;
    }

    private void ConfigureTransferSettingsPage(TransferSettingsPage page)
    {
        page.LocalServiceInfo.Text = $"设备名称：{_localIdentity.Name}\n本机 ID：{ShortId(_localIdentity.DeviceId)}";
        if (!_configuredPages.Add(page)) return;
        page.BackToSettings.Click += HeaderBackButton_Click;
        page.StoragePath.Text = _receiveDirectory;
        page.Storage.Click += BtnStorage_Click;
        RefreshPairingSettings(page);
        page.PairingCode.PasswordChanged += (_, _) =>
        {
            var code = page.PairingCode.Password;
            page.SavePairingCode.IsEnabled = PairingManager.IsValidPairingCode(code) && code != _localPairingCode;
        };
        page.SavePairingCode.Click += SavePairingCode_Click;
        page.ClearPairingCode.Click += ClearPairingCode_Click;
        page.StartBlePairing.Click += StartBlePairing_Click;
        page.StartBlePairing.IsEnabled = !_blePairingRunning;
        if (_blePairingStatus != null) page.BlePairingStatus.Text = _blePairingStatus;
        page.CleanDeviceHistory.Click += CleanDeviceHistory_Click;
        page.WirelessAdbHost.Text = ReadUserSetting(WirelessAdbHostSettingName) as string ?? string.Empty;
        page.WirelessAdbConnectPort.Text = ReadUserSetting(WirelessAdbConnectPortSettingName) as string ?? string.Empty;
        page.WirelessAdbHost.LostFocus += (_, _) =>
        {
            if (page.WirelessAdbHost.Text.Trim() is { Length: > 0 } editedHost)
                SaveWirelessAdbEndpoint(editedHost, page.WirelessAdbConnectPort.Text.Trim());
        };
        page.WirelessAdbConnectPort.LostFocus += (_, _) =>
        {
            if (page.WirelessAdbConnectPort.Text.Trim() is { Length: > 0 } editedPort)
                SaveWirelessAdbEndpoint(page.WirelessAdbHost.Text.Trim(), editedPort);
        };
        RefreshScopedWirelessAdbSettings();
        page.SetWirelessAdbStatus(_wirelessAdbConnectionStatus);
        page.SetWirelessAdbClipboardStatus(_wirelessAdbClipboardStatus);
        page.WirelessAdbClipboardSync.Toggled += WirelessAdbClipboardSync_Toggled;
        page.WirelessAdbRecovery.Click += WirelessAdbRecovery_Click;
        UpdateWirelessAdbRecoveryPage();
        page.WirelessAdbPair.Click += WirelessAdbPair_Click;
        page.WirelessAdbQrPair.Click += WirelessAdbQrPair_Click;
        page.WirelessAdbConnect.Click += WirelessAdbConnect_Click;
        ConfigureWirelessAdbInventory(page);
        page.WirelessAdbPullLogs.Click += WirelessAdbPullLogs_Click;
        page.WirelessAdbCommandRun.Click += WirelessAdbCommandRun_Click;
        page.WirelessAdbCommandStop.Click += (_, _) => _adbConsoleCancellation?.Cancel();
        page.Unloaded += (_, _) =>
        {
            _adbConsoleCancellation?.Cancel();
            _wirelessAdbQrCancellation?.Cancel();
        };
        UpdateScreenStatus(_screenStatus);
    }

    private void OpenScreenControl_Click(object sender, RoutedEventArgs e) => ContentFrame.Navigate(typeof(RemoteSettingsPage));

    private void ConfigureScreenControlPage(ScreenControlPage page)
    {
        var options = new ScreenControlOptions();
        try
        {
            options = System.Text.Json.JsonSerializer.Deserialize<ScreenControlOptions>(
                ReadUserSetting("ScreenControlOptions") as string ?? "{}") ?? options;
            options.Validate();
        }
        catch { options = new ScreenControlOptions(); }
        page.SetOptions(options);
        page.Back.Click += (_, _) => ContentFrame.Navigate(typeof(RemoteSettingsPage));
        page.Pairing.Click += (_, _) => ContentFrame.Navigate(typeof(TransferSettingsPage));
        page.Mirror.Click += async (_, _) => await StartScreenAsync(false);
        page.Control.Click += async (_, _) => await StartScreenAsync(true);
        page.Stop.Click += (_, _) => _screenCancellation?.Cancel();
        page.Codec.SelectionChanged += (_, _) => SaveScreenOptions();
        page.MaxFps.ValueChanged += (_, _) => ScheduleScreenOptionsSave();
        page.VideoBufferMs.ValueChanged += (_, _) => ScheduleScreenOptionsSave();
        page.BitRate.ValueChanged += (_, _) => ScheduleScreenOptionsSave();
        page.MaxSize.ValueChanged += (_, _) => ScheduleScreenOptionsSave();
        page.HardwareDecoding.Toggled += (_, _) => SaveScreenOptions();
    }

    private DispatcherTimer? _screenOptionsSaveTimer;
    private void ScheduleScreenOptionsSave()
    {
        if (_screenOptionsSaveTimer == null)
        {
            _screenOptionsSaveTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(300) };
            _screenOptionsSaveTimer.Tick += (_, _) => { _screenOptionsSaveTimer.Stop(); SaveScreenOptions(); };
        }
        _screenOptionsSaveTimer.Stop();
        _screenOptionsSaveTimer.Start();
    }

    private void SaveScreenOptions()
    {
        if (_screenControlPage is not { } page || _screenCancellation != null) return;
        try
        {
            WriteUserSetting("ScreenControlOptions", System.Text.Json.JsonSerializer.Serialize(page.Options));
            UpdateScreenStatus("画面设置已保存，下次启动投屏时生效。");
        }
        catch (ArgumentException exception) { UpdateScreenStatus(exception.Message); }
    }

    private Task StartScreenAsync(bool control) => StartScreenForDeviceAsync(control);

    private void UpdateScreenStatus(string message)
    {
        _screenStatus = message;
        if (_remoteSettingsPage != null) _remoteSettingsPage.PhoneStatus.Text =
            _screenSessions.Count > 0 ? $"有 {_screenSessions.Count} 台手机正在投屏" : "未运行";
        var running = _screenCancellation != null;
        if (_transferSettingsPage is { } diagnostics)
        {
            diagnostics.WirelessAdbPair.IsEnabled = !running && !_wirelessAdbBusy;
            diagnostics.WirelessAdbQrPair.IsEnabled = !running && !_wirelessAdbBusy;
            diagnostics.WirelessAdbConnect.IsEnabled = !running && !_wirelessAdbBusy;
        }
        if (_screenControlPage is not { } page) return;
        RefreshScreenTargetLabel();
        page.Status.Text = message;
        page.FrameRate.Text = _screenFrameRate;
        page.Mirror.IsEnabled = !running && !_wirelessAdbBusy;
        page.Control.IsEnabled = !running && !_wirelessAdbBusy;
        page.Stop.IsEnabled = running;
        page.Codec.IsEnabled = !running;
        page.MaxFps.IsEnabled = !running;
        page.VideoBufferMs.IsEnabled = !running;
        page.BitRate.IsEnabled = !running;
        page.MaxSize.IsEnabled = !running;
        page.HardwareDecoding.IsEnabled = !running;
        page.Pairing.IsEnabled = !running && !_wirelessAdbBusy;
    }

    private async void WirelessAdbPair_Click(object sender, RoutedEventArgs e)
    {
        if (_transferSettingsPage is not { } page || _wirelessAdbBusy || AdbProcessGate.Shared.SessionEnding) return;
        var token = _adbInventoryCancellation?.Token ?? CancellationToken.None;
        var host = page.WirelessAdbHost.Text.Trim();
        var connectPort = page.WirelessAdbConnectPort.Text.Trim();
        var pairingPort = page.WirelessAdbPairingPort.Text.Trim();
        page.WirelessAdbPairingPort.Text = string.Empty;
        var code = page.WirelessAdbPairingCode.Password;
        page.WirelessAdbPairingCode.Password = string.Empty;
        page.SetWirelessAdbPairResult("正在查找配对服务，请保持手机上的配对弹窗开启…");
        SetWirelessAdbBusy(page, true);
        try
        {
            App.LogLifecycle("adb-pair start method=code");
            var pairing = await WirelessAdbClient.PairAsync(host, pairingPort, code, token);
            await CompleteWirelessAdbPairingAsync(page, pairing,
                host.Equals(pairing.Host, StringComparison.OrdinalIgnoreCase) ? connectPort : string.Empty, token);
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested || AdbProcessGate.Shared.SessionEnding) { }
        catch (Exception exception)
        {
            App.LogLifecycle("adb-pair failed method=code");
            SetWirelessAdbConnectionStatus($"无线 ADB 配对失败：{exception.Message}");
            page.SetWirelessAdbPairResult($"配对阶段失败：{exception.Message}");
        }
        finally
        {
            SetWirelessAdbBusy(page, false);
        }
    }

    private async void WirelessAdbQrPair_Click(object sender, RoutedEventArgs e)
    {
        if (_transferSettingsPage is not { } page || _wirelessAdbBusy || AdbProcessGate.Shared.SessionEnding) return;
        using var cancellation = new CancellationTokenSource();
        _wirelessAdbQrCancellation = cancellation;
        // Closing the QR dialog cancels discovery, not the subsequent connection.
        var pageToken = _adbInventoryCancellation?.Token ?? CancellationToken.None;
        page.SetWirelessAdbPairResult("正在等待手机扫码及广播配对服务…");
        SetWirelessAdbBusy(page, true);
        Task? pairingTask = null;
        try
        {
            var (instance, secret, payload) = WirelessAdbClient.CreateQrPairing();
            var qr = Net.Codecrete.QrCodeGenerator.QrCode.EncodeText(
                payload, Net.Codecrete.QrCodeGenerator.QrCode.Ecc.Medium);
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(qr.ToPngBitmap(border: 4, scale: 8).AsBuffer());
            stream.Seek(0);
            var bitmap = new BitmapImage();
            await bitmap.SetSourceAsync(stream);
            if (cancellation.IsCancellationRequested) return;

            var image = new Image { Source = bitmap, Width = 244, Height = 244 };
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(image, "无线 ADB 配对二维码");
            var status = new TextBlock
            {
                Text = "等待扫码 · 二维码 2 分钟内有效",
                TextWrapping = TextWrapping.Wrap
            };
            var dialog = new ContentDialog
            {
                Title = "扫描二维码配对",
                CloseButtonText = "关闭",
                XamlRoot = page.XamlRoot,
                Content = new StackPanel
                {
                    Spacing = 12,
                    Children =
                    {
                        new TextBlock
                        {
                            Text = "手机打开「开发者选项 → 无线调试 → 使用二维码配对设备」，扫描下方二维码。手机和电脑需处于可互通的局域网。",
                            TextWrapping = TextWrapping.Wrap
                        },
                        image,
                        status
                    }
                }
            };
            dialog.Opened += (_, _) =>
            {
                if (cancellation.IsCancellationRequested) dialog.Hide();
                else pairingTask = WaitForScanAsync();
            };
            dialog.Closing += (_, _) => cancellation.Cancel();
            await ShowContentDialogAsync(dialog);

            async Task WaitForScanAsync()
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellation.Token);
                timeout.CancelAfter(TimeSpan.FromMinutes(2));
                try
                {
                    App.LogLifecycle("adb-pair start method=qr");
                    var pairing = await WirelessAdbClient.PairUsingQrAsync(instance, secret, timeout.Token);
                    if (!cancellation.IsCancellationRequested) dialog.Hide();
                    page.WirelessAdbPairingCode.Password = string.Empty;
                    page.WirelessAdbPairingPort.Text = string.Empty;
                    page.WirelessAdbConnectPort.Text = string.Empty;
                    await CompleteWirelessAdbPairingAsync(page, pairing, string.Empty, pageToken);
                }
                catch (OperationCanceledException) when (cancellation.IsCancellationRequested || AdbProcessGate.Shared.SessionEnding) { }
                catch (Exception exception)
                {
                    App.LogLifecycle("adb-pair failed method=qr");
                    var message = exception is OperationCanceledException
                        ? "二维码已过期。请关闭窗口重新生成，或使用手机上的六位配对码。"
                        : $"扫码配对失败：{exception.Message}";
                    image.Visibility = Visibility.Collapsed;
                    status.Text = message;
                    SetWirelessAdbConnectionStatus(message);
                    page.SetWirelessAdbPairResult(message);
                }
            }
        }
        catch (Exception exception)
        {
            SetWirelessAdbConnectionStatus($"无法显示配对二维码：{exception.Message}");
            page.SetWirelessAdbPairResult($"二维码创建失败：{exception.Message}");
        }
        finally
        {
            cancellation.Cancel();
            if (pairingTask != null) await pairingTask;
            _wirelessAdbQrCancellation = null;
            SetWirelessAdbBusy(page, false);
        }
    }

    private async Task CompleteWirelessAdbPairingAsync(
        TransferSettingsPage page, WirelessAdbPairingResult pairing, string connectPort, CancellationToken token)
    {
        // Pairing saves a key; it does not guarantee that ADB connected.
        // Verify the new target independently, leaving the previous phone's
        // background connection and clipboard session untouched.
        page.WirelessAdbHost.Text = pairing.Host;
        App.LogLifecycle("adb-pair key-saved");
        page.SetWirelessAdbPairResult("配对已保存，正在等待无线调试连接就绪，无需重复配对…");
        WirelessAdbPairingConnectionResult result;
        try
        {
            result = await WirelessAdbClient.ConnectNewlyPairedDeviceAsync(pairing, connectPort, token);
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested || AdbProcessGate.Shared.SessionEnding)
        {
            if (!AdbProcessGate.Shared.SessionEnding) StartWirelessAdbConnectionManager();
            return;
        }
        catch (Exception exception)
        {
            result = new(false, null, $"配对已保存，连接检查失败：{exception.Message}");
        }
        App.LogLifecycle($"adb-pair connected={result.Connected}");
        if (result.Connected)
        {
            var host = pairing.Host;
            var port = string.Empty;
            if (result.Endpoint is { } endpoint && Uri.TryCreate("tcp://" + endpoint, UriKind.Absolute, out var address))
            {
                host = address.Host.Trim('[', ']');
                port = address.Port.ToString();
                page.WirelessAdbHost.Text = host;
            }
            page.WirelessAdbConnectPort.Text = port;
            SaveWirelessAdbEndpoint(host, port);
            if (FindTrustedAndroidDeviceId(host) is { } hingeDeviceId)
            {
                if (_deviceWorkspace.IsSelected(hingeDeviceId) &&
                    page.WirelessAdbClipboardSync.IsOn &&
                    !AdbProcessGate.Shared.SessionEnding)
                    _ = RebindClipboardToSelectedPhoneAsync();
            }
            page.SetWirelessAdbPairResult($"配对成功且已连接：{result.Transport}");
        }
        else
        {
            SaveWirelessAdbEndpoint(pairing.Host, string.Empty);
            page.SetWirelessAdbPairResult(result.Message);
        }
        if (_wirelessAdbConnectionManager is { } manager) manager.NotifyNetworkChanged();
        else StartWirelessAdbConnectionManager();
        SetWirelessAdbConnectionStatus(result.Connected
            ? "无线 ADB 配对和连接成功。" : "无线 ADB 配对成功；设备尚未建立连接。");
        _ = RefreshWirelessAdbInventoryAsync();
    }

    private async void WirelessAdbConnect_Click(object sender, RoutedEventArgs e)
    {
        if (_transferSettingsPage == null) return;
        var page = _transferSettingsPage;
        var host = page.WirelessAdbHost.Text.Trim();
        var port = page.WirelessAdbConnectPort.Text.Trim();
        SetWirelessAdbBusy(page, true);
        try
        {
            SetWirelessAdbConnectionStatus("正在连接或重新建立无线 ADB 连接…");
            var connectedEndpoint = await WirelessAdbClient.ConnectAsync(host, port, CancellationToken.None,
                GetWirelessAdbTrustedHosts(), WirelessAdbClient.LoadHingeDeviceId(), reconnectExisting: true);
            if (WirelessAdbClient.TryParseEndpoint(connectedEndpoint, out var resolvedHost, out var resolvedPort))
            {
                host = resolvedHost;
                port = resolvedPort.ToString();
            }
            page.WirelessAdbHost.Text = host;
            page.WirelessAdbConnectPort.Text = port;
            SaveWirelessAdbEndpoint(host, port);
            SetWirelessAdbConnectionStatus("无线 ADB 已连接；主机密钥由 Android Platform-Tools 保存。");
            StartWirelessAdbConnectionManager();
            _wirelessAdbConnectionManager?.NotifyNetworkChanged();
            if (page.WirelessAdbClipboardSync.IsOn)
            {
                await ConfigureWirelessAdbClipboardSyncAsync(true,
                    page.WirelessAdbHost.Text.Trim(), page.WirelessAdbConnectPort.Text.Trim());
            }
        }
        catch (Exception exception)
        {
            SetWirelessAdbConnectionStatus($"无线 ADB 连接失败：{exception.Message}");
        }
        finally
        {
            SetWirelessAdbBusy(page, false);
        }
    }

    private async void WirelessAdbPullLogs_Click(object sender, RoutedEventArgs e)
    {
        if (_transferSettingsPage == null) return;
        var page = _transferSettingsPage;
        var host = page.WirelessAdbHost.Text.Trim();
        var port = page.WirelessAdbConnectPort.Text.Trim();
        SetWirelessAdbBusy(page, true);
        try
        {
            var transport = _wirelessAdbConnectionManager?.CurrentTransport ??
                await WirelessAdbClient.ConnectAsync(host, port, CancellationToken.None,
                    GetWirelessAdbTrustedHosts(), WirelessAdbClient.LoadHingeDeviceId());
            SaveWirelessAdbEndpoint(host, port);
            var path = await WirelessAdbClient.PullDiagnosticsFromTransportAsync(transport);
            SetWirelessAdbConnectionStatus($"Hinge 手机连接诊断日志已保存：{path}");
        }
        catch (Exception exception)
        {
            SetWirelessAdbConnectionStatus($"提取 Hinge 日志失败：{exception.Message}");
        }
        finally
        {
            SetWirelessAdbBusy(page, false);
        }
    }

    private void SaveWirelessAdbEndpoint(string host, string port)
    {
        if (string.IsNullOrWhiteSpace(host) && string.IsNullOrWhiteSpace(port)) return;
        try
        {
            if (!string.IsNullOrWhiteSpace(host))
                ApplicationData.Current.LocalSettings.Values[WirelessAdbHostSettingName] = host;
            if (!string.IsNullOrWhiteSpace(port))
                ApplicationData.Current.LocalSettings.Values[WirelessAdbConnectPortSettingName] = port;
        }
        catch
        {
            // The registry copy below persists settings for the unpackaged build.
        }
        if (!string.IsNullOrWhiteSpace(host)) WriteUserSetting(WirelessAdbHostSettingName, host);
        if (!string.IsNullOrWhiteSpace(port)) WriteUserSetting(WirelessAdbConnectPortSettingName, port);
        RememberDeviceAdbEndpoint(host, port);
    }

    private async void WirelessAdbCommandRun_Click(object sender, RoutedEventArgs e)
    {
        if (_transferSettingsPage is not { } page || _adbConsoleCancellation != null) return;
        using var cancellation = new CancellationTokenSource();
        _adbConsoleCancellation = cancellation;
        var revision = ++_adbConsoleRevision;
        page.WirelessAdbCommandRun.IsEnabled = false;
        page.WirelessAdbCommandStop.IsEnabled = true;
        page.WirelessAdbCommand.IsEnabled = false;
        page.WirelessAdbCommandOutput.Text = string.Empty;
        try
        {
            var transport = _wirelessAdbConnectionManager?.CurrentTransport;
            if (string.IsNullOrWhiteSpace(transport))
                throw new InvalidOperationException("请先使用上方的“连接 / 重连”连接已配对手机。");
            var startInfo = WirelessAdbClient.CreateConsoleStartInfo(transport, page.WirelessAdbCommand.Text);
            page.WirelessAdbCommandStatus.Text = $"正在运行 · {transport}";
            var output = new Progress<string>(text => DispatcherQueue.TryEnqueue(() =>
            {
                if (_adbConsoleRevision == revision && text.Length >= page.WirelessAdbCommandOutput.Text.Length)
                    page.WirelessAdbCommandOutput.Text = text;
            }));
            var code = await WirelessAdbClient.RunConsoleProcessAsync(startInfo, output, cancellation.Token);
            page.WirelessAdbCommandStatus.Text = $"运行结束 · 退出码 {code} · {transport}";
        }
        catch (OperationCanceledException)
        {
            page.WirelessAdbCommandStatus.Text = "已停止本次指令。已在手机上执行的操作不会撤销。";
        }
        catch (Exception exception)
        {
            page.WirelessAdbCommandStatus.Text = exception.Message;
        }
        finally
        {
            _adbConsoleCancellation = null;
            page.WirelessAdbCommandRun.IsEnabled = true;
            page.WirelessAdbCommandStop.IsEnabled = false;
            page.WirelessAdbCommand.IsEnabled = true;
        }
    }

    private async void WirelessAdbClipboardSync_Toggled(object sender, RoutedEventArgs e)
    {
        if (_updatingDeviceClipboardSettings ||
            sender is not ToggleSwitch toggle ||
            _transferSettingsPage is not { } page) return;
        var deviceId = _deviceWorkspace.SelectedDeviceId;
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            _updatingDeviceClipboardSettings = true;
            try { toggle.IsOn = false; }
            finally { _updatingDeviceClipboardSettings = false; }
            SetWirelessAdbClipboardStatus("请先选择目标手机。");
            return;
        }

        var enabled = toggle.IsOn;
        var host = page.WirelessAdbHost.Text.Trim();
        var port = page.WirelessAdbConnectPort.Text.Trim();
        // Enabling is an explicit, per-device opt-in. Transport verification
        // happens before any clipboard data is forwarded.
        SetDeviceClipboardEnabled(deviceId, enabled);
        if (enabled) SaveWirelessAdbEndpoint(host, port);
        await ConfigureWirelessAdbClipboardSyncAsync(enabled, host, port, deviceId);
    }

    private async Task ConfigureWirelessAdbClipboardSyncAsync(
        bool enabled, string host, string port, string? deviceId = null)
    {
        deviceId ??= _deviceWorkspace.SelectedDeviceId ??
            WirelessAdbClient.LoadHingeDeviceId();
        await _wirelessAdbClipboardSyncGate.WaitAsync();
        try
        {
            await StopWirelessAdbClipboardSyncAsync();
            if (!enabled || string.IsNullOrWhiteSpace(deviceId))
            {
                SetWirelessAdbClipboardStatus("当前工作设备的剪贴板同步已关闭。");
                return;
            }

            _clipboardBridgeDeviceId = deviceId;
            var cancellation = new CancellationTokenSource();
            _wirelessAdbClipboardSyncCancellation = cancellation;
            Clipboard.ContentChanged += DesktopClipboard_ContentChanged;
            SetWirelessAdbClipboardStatus("等待无线 ADB 连接后启动剪贴板桥…");
            _wirelessAdbClipboardSyncTask = RunWirelessAdbClipboardSyncAsync(
                host, port, deviceId, cancellation.Token);
        }
        finally
        {
            _wirelessAdbClipboardSyncGate.Release();
        }
    }

    private async Task StopWirelessAdbClipboardSyncAsync()
    {
        Clipboard.ContentChanged -= DesktopClipboard_ContentChanged;
        Interlocked.Increment(ref _wirelessAdbClipboardGeneration);
        _lastAndroidClipboardText = null;
        var cancellation = _wirelessAdbClipboardSyncCancellation;
        var syncTask = _wirelessAdbClipboardSyncTask;
        _wirelessAdbClipboardSyncCancellation = null;
        _wirelessAdbClipboardSyncTask = null;
        _clipboardBridgeDeviceId = null;
        cancellation?.Cancel();
        _wirelessAdbClipboardBridge?.Dispose();
        _wirelessAdbClipboardBridge = null;
        if (syncTask != null)
        {
            try { await syncTask; }
            catch { }
        }
        cancellation?.Dispose();
    }

    private async Task RunWirelessAdbClipboardSyncAsync(
        string host, string port, string deviceId, CancellationToken cancellationToken)
    {
        var bridgeFailures = 0;
        while (!cancellationToken.IsCancellationRequested)
        {
            try
            {
                // Never use the globally last-paired transport for a different
                // phone. Require the exact Hinge DeviceId over ADB first.
                var transport = await WirelessAdbClient.FindTransportForHingeDeviceAsync(
                    deviceId, cancellationToken, host, port);
                if (transport == null)
                {
                    SetWirelessAdbClipboardStatus("等待当前工作手机的无线 ADB 身份验证…");
                    await Task.Delay(TimeSpan.FromSeconds(2), cancellationToken);
                    continue;
                }
                var generation = Interlocked.Increment(ref _wirelessAdbClipboardGeneration);
                var bridge = await WirelessAdbClient.StartClipboardBridgeAsync(
                    transport,
                    text => OnAndroidClipboardTextReceived(generation, text),
                    cancellationToken);
                _wirelessAdbClipboardBridge = bridge;
                _lastAndroidClipboardText = null;
                var bridgeStarted = DateTime.UtcNow;
                SetWirelessAdbClipboardStatus("无线 ADB 剪贴板同步已连接。");
                await bridge.Completion.WaitAsync(cancellationToken);
                if (DateTime.UtcNow - bridgeStarted >= TimeSpan.FromMinutes(1)) bridgeFailures = 0;
                SetWirelessAdbClipboardStatus("无线 ADB 剪贴板桥已断开，正在重连…");
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                break;
            }
            catch (Exception exception)
            {
                SetWirelessAdbClipboardStatus($"剪贴板桥暂不可用，正在重试：{exception.Message}");
            }
            finally
            {
                _wirelessAdbClipboardBridge?.Dispose();
                _wirelessAdbClipboardBridge = null;
                _lastAndroidClipboardText = null;
                Interlocked.Increment(ref _wirelessAdbClipboardGeneration);
            }

            var delay = TimeSpan.FromSeconds(Math.Min(30, 1 << Math.Min(bridgeFailures++, 5)));
            try { await Task.Delay(delay, cancellationToken); }
            catch (OperationCanceledException) { break; }
        }
    }

    private async void DesktopClipboard_ContentChanged(object? sender, object e)
    {
        var bridge = _wirelessAdbClipboardBridge;
        var cancellation = _wirelessAdbClipboardSyncCancellation;
        if (bridge == null || cancellation == null) return;
        var generation = Interlocked.Increment(ref _desktopClipboardChangeGeneration);
        try
        {
            var content = Clipboard.GetContent();
            if (!content.Contains(StandardDataFormats.Text)) return;
            var text = await content.GetTextAsync();
            if (generation != Volatile.Read(ref _desktopClipboardChangeGeneration) ||
                !ReferenceEquals(bridge, _wirelessAdbClipboardBridge) ||
                text == _lastAndroidClipboardText ||
                Encoding.UTF8.GetByteCount(text) > 1_048_576)
            {
                return;
            }

            await bridge.SendTextAsync(text, cancellation.Token);
        }
        catch
        {
            // Clipboard access and bridge writes are best effort while the ADB connection changes.
        }
    }

    private void OnAndroidClipboardTextReceived(int generation, string text)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (generation != Volatile.Read(ref _wirelessAdbClipboardGeneration) ||
                _wirelessAdbClipboardBridge == null ||
                Encoding.UTF8.GetByteCount(text) > 1_048_576)
            {
                return;
            }

            _lastAndroidClipboardText = text;
            var data = new DataPackage();
            data.SetText(text);
            Clipboard.SetContent(data);
        });
    }

    private void SetWirelessAdbClipboardStatus(string status)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            _wirelessAdbClipboardStatus = status;
            if (_transferSettingsPage != null) _transferSettingsPage.SetWirelessAdbClipboardStatus(status);
        });
    }

    private void SetWirelessAdbConnectionStatus(string status)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            _wirelessAdbConnectionStatus = status;
            if (_transferSettingsPage != null) _transferSettingsPage.SetWirelessAdbStatus(status);
        });
    }

    private void StartWirelessAdbConnectionManager()
    {
        if (_wirelessAdbConnectionManager != null || AdbProcessGate.Shared.SessionEnding) return;
        var manager = new WirelessAdbConnectionManager(async cancellationToken =>
        {
            var host = ReadUserSetting(WirelessAdbHostSettingName) as string ?? string.Empty;
            var port = ReadUserSetting(WirelessAdbConnectPortSettingName) as string ?? string.Empty;
            return await WirelessAdbClient.ConnectAsync(host, port, cancellationToken,
                GetWirelessAdbTrustedHosts(), WirelessAdbClient.LoadHingeDeviceId());
        });
        WirelessAdbConnectionState? lastResult = null;
        manager.StatusChanged += status =>
        {
            SetWirelessAdbConnectionStatus(status.Message);
            if (status.State == WirelessAdbConnectionState.WaitingForDevice || lastResult == status.State) return;
            lastResult = status.State;
            App.LogLifecycle($"adb-recovery state={status.State}");
            if (status.State == WirelessAdbConnectionState.Connected)
                DispatcherQueue.TryEnqueue(() => _ = RefreshWirelessAdbInventoryAsync());
        };
        _wirelessAdbConnectionManager = manager;
        manager.Start();
    }

    private async void WirelessAdbRecovery_Click(object sender, RoutedEventArgs e)
    {
        if (_wirelessAdbRecoveryCancellation is { } running)
        {
            running.Cancel();
            return;
        }

        var manager = _wirelessAdbConnectionManager;
        var transport = manager?.CurrentTransport;
        var phoneId = WirelessAdbClient.LoadHingeDeviceId();
        if (transport == null || !WirelessAdbClient.IsWirelessTransport(transport) || AdbProcessGate.Shared.SessionEnding)
        {
            SetWirelessAdbRecoveryStatus("请先连接无线 ADB。");
            return;
        }
        if (phoneId == null || !_trustStore.IsTrusted(phoneId))
        {
            SetWirelessAdbRecoveryStatus("请先连接手机的 Hinge，再通过本页配对无线 ADB，以关联同一台手机。");
            return;
        }

        using var phase = new CancellationTokenSource(TimeSpan.FromMinutes(10));
        _wirelessAdbRecoveryCancellation = phase;
        SetWirelessAdbRecoveryStatus("辅助重连已开启。");
        try
        {
            while (!phase.IsCancellationRequested)
            {
                if (AdbProcessGate.Shared.SessionEnding || !ReferenceEquals(manager, _wirelessAdbConnectionManager) ||
                    !string.Equals(transport, manager?.CurrentTransport, StringComparison.Ordinal))
                {
                    SetWirelessAdbRecoveryStatus("无线 ADB 已断开，辅助重连已结束。");
                    return;
                }
                if (IsHistoricalReconnectSuppressed(phoneId) || !_trustStore.IsTrusted(phoneId))
                {
                    SetWirelessAdbRecoveryStatus("设备已断开或取消信任，辅助重连已结束。");
                    return;
                }

                if (_sessionManager.ConnectionForDevice(phoneId)?.State == SessionState.Connected)
                {
                    SetWirelessAdbRecoveryStatus("辅助重连已开启，局域网已连接。");
                }
                else
                {
                    var requested = await WirelessAdbClient.RequestHingeWakeAsync(
                        transport, phoneId, _localIdentity.DeviceId, phase.Token);
                    SetWirelessAdbRecoveryStatus(requested
                        ? "已尝试唤醒，等待局域网会话恢复…"
                        : "手机暂未响应，稍后重试…");
                }
                await Task.Delay(TimeSpan.FromSeconds(3), phase.Token);
            }
            SetWirelessAdbRecoveryStatus("辅助重连已结束。");
        }
        catch (OperationCanceledException) when (phase.IsCancellationRequested)
        {
            SetWirelessAdbRecoveryStatus("辅助重连已结束。");
        }
        catch (Exception exception)
        {
            SetWirelessAdbRecoveryStatus($"辅助重连已结束。{exception.Message}");
        }
        finally
        {
            _wirelessAdbRecoveryCancellation = null;
            UpdateWirelessAdbRecoveryPage();
        }
    }

    private void SetWirelessAdbRecoveryStatus(string message)
    {
        if (_wirelessAdbRecoveryStatus == message) return;
        _wirelessAdbRecoveryStatus = message;
        UpdateWirelessAdbRecoveryPage();
    }

    private void UpdateWirelessAdbRecoveryPage()
    {
        if (_transferSettingsPage is not { } page) return;
        page.WirelessAdbRecovery.Content = _wirelessAdbRecoveryCancellation == null
            ? "开启 10 分钟辅助重连" : "停止辅助重连";
        page.WirelessAdbRecoveryStatus.Text = _wirelessAdbRecoveryStatus;
    }

    private string[] GetWirelessAdbTrustedHosts()
    {
        var hingeDeviceId = WirelessAdbClient.LoadHingeDeviceId();
        if (string.IsNullOrWhiteSpace(hingeDeviceId)) return [];
        var hosts = _sessionManager.ActiveConnections
            .Where(connection => connection.IsSessionReady && connection.IsPairingAuthenticated &&
                string.Equals(connection.RemoteDeviceId, hingeDeviceId, StringComparison.OrdinalIgnoreCase) &&
                connection.PeerInfo?.Platform.Equals("android", StringComparison.OrdinalIgnoreCase) == true)
            .Select(connection => connection.RemoteAddress?.ToString() ?? string.Empty)
            .Where(address => address.Length > 0)
            .ToList();
        if (_trustStore.IsTrusted(hingeDeviceId) && _registry.TryGetDevice(hingeDeviceId, out var device) &&
            device?.Platform == DevicePlatform.Android)
            hosts.AddRange(device.NetworkAddresses);
        return hosts.Distinct(StringComparer.OrdinalIgnoreCase).Take(4).ToArray();
    }

    private string? FindTrustedAndroidDeviceId(string host)
    {
        if (string.IsNullOrWhiteSpace(host)) return null;
        var ids = _sessionManager.ActiveConnections
            .Where(connection => connection.IsSessionReady && connection.IsPairingAuthenticated &&
                connection.PeerInfo?.Platform.Equals("android", StringComparison.OrdinalIgnoreCase) == true &&
                string.Equals(connection.RemoteAddress?.ToString(), host, StringComparison.OrdinalIgnoreCase) &&
                connection.RemoteDeviceId != null && _trustStore.IsTrusted(connection.RemoteDeviceId))
            .Select(connection => connection.RemoteDeviceId!);
        var knownIds = _registry.GetAllDevices()
            .Where(device => device.Platform == DevicePlatform.Android && device.TrustState == TrustState.Trusted &&
                device.NetworkAddresses.Contains(host, StringComparer.OrdinalIgnoreCase))
            .Select(device => device.DeviceId);
        var matches = ids.Concat(knownIds).Distinct(StringComparer.OrdinalIgnoreCase).Take(2).ToArray();
        return matches.Length == 1 ? matches[0] : null;
    }

    private static bool LoadWirelessAdbClipboardSync()
    {
        if (ReadUserSetting(WirelessAdbClipboardSyncSettingName) is int registryValue)
        {
            return registryValue != 0;
        }
        try
        {
            if (ApplicationData.Current.LocalSettings.Values[WirelessAdbClipboardSyncSettingName] is bool value)
            {
                WriteUserSetting(WirelessAdbClipboardSyncSettingName, value ? 1 : 0);
                return value;
            }
        }
        catch { }
        return false;
    }

    private static void SaveWirelessAdbClipboardSync(bool enabled)
    {
        try { ApplicationData.Current.LocalSettings.Values[WirelessAdbClipboardSyncSettingName] = enabled; }
        catch { }
        WriteUserSetting(WirelessAdbClipboardSyncSettingName, enabled ? 1 : 0);
    }

    private void SetWirelessAdbBusy(TransferSettingsPage page, bool busy)
    {
        _wirelessAdbBusy = busy;
        page.WirelessAdbPullLogs.IsEnabled = !busy;
        UpdateScreenStatus(_screenStatus);
    }

    private IEnumerable<string> ProtectedHistoryDeviceIds() =>
        _sessionManager.ActiveConnections.Select(connection => connection.RemoteDeviceId ?? "")
            .Append(_desktopMediaServer?.ActiveDeviceId ?? "")
            .Concat(_pendingFileSendStore.GetAll().Select(task => task.DeviceId))
            .Concat(_transferHistoryStore.GetAll().Where(record => record.CanCancel).Select(record => record.DeviceId));

    private async void CleanDeviceHistory_Click(object sender, RoutedEventArgs e)
    {
        var protectedIds = ProtectedHistoryDeviceIds().ToArray();
        var candidates = _trustStore.GetRemovableDevices(protectedIds);
        if (candidates.Count == 0)
        {
            await ShowStatusAsync("无需清理", "没有可移除的历史设备。当前连接和未完成传输目标不会被移除。");
            return;
        }
        var duplicateIds = _trustStore.GetDuplicateHistory(protectedIds)
            .Select(device => device.DeviceId)
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        var content = new StackPanel { Spacing = 12 };
        content.Children.Add(new TextBlock
        {
            Text = "勾选不再使用的历史手机。移除仅清理本机信任记录，不影响文件或传输历史；当前连接及未完成任务会保留，并在移除前自动备份。",
            TextWrapping = TextWrapping.Wrap
        });
        var choices = candidates.Select(device =>
        {
            var shortId = device.DeviceId.Length > 8 ? device.DeviceId[..8] : device.DeviceId;
            var lastSeen = DateTimeOffset.FromUnixTimeSeconds(device.LastSeen).LocalDateTime.ToString("yyyy-MM-dd HH:mm");
            var duplicateTag = duplicateIds.Contains(device.DeviceId) ? " · 重复旧记录" : "";
            return new HandCursorCheckBox
            {
                Content = $"{device.Name}（ID {shortId} · 上次活跃 {lastSeen}{duplicateTag}）",
                Tag = device.DeviceId
            };
        }).ToArray();
        foreach (var choice in choices) content.Children.Add(choice);
        var dialog = new ContentDialog
        {
            Title = "管理历史设备", Content = new ScrollViewer { Content = content, MaxHeight = 420 },
            PrimaryButtonText = "移除并备份", CloseButtonText = "取消", DefaultButton = ContentDialogButton.Close,
            IsPrimaryButtonEnabled = false, XamlRoot = ((FrameworkElement)Content).XamlRoot
        };
        foreach (var choice in choices)
        {
            choice.Checked += (_, _) => dialog.IsPrimaryButtonEnabled = choices.Any(item => item.IsChecked == true);
            choice.Unchecked += (_, _) => dialog.IsPrimaryButtonEnabled = choices.Any(item => item.IsChecked == true);
        }
        if (await ShowContentDialogAsync(dialog) != ContentDialogResult.Primary) return;
        try
        {
            var selectedIds = choices.Where(item => item.IsChecked == true).Select(item => (string)item.Tag).ToArray();
            var result = _trustStore.RemoveDevices(selectedIds, ProtectedHistoryDeviceIds());
            RefreshDeviceList(_registry.GetAllDevices());
            RefreshExplorerSendMenu();
            await ShowStatusAsync("历史设备已更新", result.Removed > 0
                ? $"已移除 {result.Removed} 台历史设备。备份保存于：{result.BackupPath}"
                : "记录状态已变化，没有需要移除的历史设备。");
        }
        catch (Exception)
        {
            await ShowStatusAsync("未完成移除", "无法备份或保存信任记录，未移除内存中的历史设备。请检查本机存储权限。");
        }
    }

    private void ConfigureCloudRelaySettingsPage(CloudRelaySettingsPage page)
    {
        if (!_configuredPages.Add(page)) return;
        page.BackToSettings.Click += HeaderBackButton_Click;
        page.Enabled.IsOn = _cloudRelaySettings.Enabled;
        page.Endpoint.Text = _cloudRelaySettings.Endpoint;
        page.Key.Text = _cloudRelaySettings.RelayEncryptionKey;
        page.AdminToken.Password = string.Empty;
        page.Status.Text = _cloudRelaySettings.IsConfigured
            ? "已配置，局域网不可用时可使用异步中转。"
            : _cloudRelaySettings.DeviceToken.Length > 0 ? "已注册，Cloud Relay 已关闭。" : "未配置 Cloud Relay";
        void ShowRelayDraftStatus()
        {
            var draft = _cloudRelaySettings.WithConfiguration(page.Endpoint.Text, page.Key.Text, page.Enabled.IsOn);
            page.Status.Text = draft.DeviceToken.Length > 0
                ? "当前地址和密钥已注册。"
                : "请在核对地址和密钥后注册此设备。保存更改将清除旧设备令牌。";
        }
        page.Endpoint.TextChanged += (_, _) =>
        {
            page.AdminToken.Password = string.Empty;
            ShowRelayDraftStatus();
        };
        page.Key.TextChanged += (_, _) => ShowRelayDraftStatus();
        page.Enabled.Toggled += CloudRelayEnabled_Toggled;
        page.GenerateKey.Click += GenerateCloudRelayKey_Click;
        page.CopyKey.Click += CopyCloudRelayKey_Click;
        page.Save.Click += SaveCloudRelay_Click;
        page.Register.Click += RegisterCloudRelay_Click;
        page.Test.Click += TestCloudRelay_Click;
        page.OneClickDeploy.Click += OneClickDeployCloudRelay_Click;
        page.AuthorizePeer.Click += AuthorizePeerCloudRelay_Click;
        page.SyncToPhone.Click += SyncToPhoneCloudRelay_Click;
        page.OpenWebPanel.Click += OpenWebPanelCloudRelay_Click;
        page.PasteInvite.Click += PasteInviteCloudRelay_Click;
        UpdateCloudRelayPresenceUi();
    }

    private void StartBlePairing_Click(object sender, RoutedEventArgs e)
    {
        _ = StartBlePairingBeaconAsync();
    }

    private async Task StartBlePairingBeaconAsync()
    {
        if (_blePairingRunning) return;
        _blePairingRunning = true;
        _bleRecovery?.Cancellation.Cancel();
        UpdateBlePairingStatus("正在启动蓝牙广播…");
        try
        {
            var published = await _wakeAdvertiser.PublishAsync(
                _localIdentity.DeviceId,
                WakeAdvertisementKind.Pairing,
                TimeSpan.FromSeconds(60),
                CancellationToken.None,
                () => DispatcherQueue.TryEnqueue(() =>
                {
                    UpdateBlePairingStatus("正在广播（60 秒）：请在手机 Hinge → 保活设置 → Windows 自动唤醒中开始绑定，并完成系统确认。局域网已连接不代表绑定完成。");
                }));
            UpdateBlePairingStatus(published
                ? "广播已结束。绑定结果请查看手机的“Windows 自动唤醒”；未完成绑定可再次开启广播。"
                : "蓝牙广播未能启动或已中断。请确认电脑蓝牙已开启且支持 BLE 广播，然后重试。");
            _trayManager.ShowNotification("Hinge", _blePairingStatus!);
        }
        catch (Exception)
        {
            UpdateBlePairingStatus("蓝牙广播失败，请检查电脑蓝牙后重试。");
        }
        finally
        {
            _blePairingRunning = false;
            if (_transferSettingsPage != null) _transferSettingsPage.StartBlePairing.IsEnabled = true;
        }
    }

    private void UpdateBlePairingStatus(string message)
    {
        _blePairingStatus = message;
        if (_transferSettingsPage == null) return;
        _transferSettingsPage.BlePairingStatus.Text = message;
        _transferSettingsPage.StartBlePairing.IsEnabled = !_blePairingRunning;
    }

    private void CloudRelayEnabled_Toggled(object sender, RoutedEventArgs e)
    {
        if (_cloudRelaySettingsPage == null) return;
        if (!SaveCloudRelayFromPage()) return;
        _cloudRelaySettingsPage.Status.Text = _cloudRelaySettings.Enabled
            ? _cloudRelaySettings.IsConfigured ? "Cloud Relay 已开启，局域网连接仍然优先。" : "请先注册此设备。"
            : "Cloud Relay 已关闭，文件只走原有局域网路径。";
    }

    private void GenerateCloudRelayKey_Click(object sender, RoutedEventArgs e)
    {
        if (_cloudRelaySettingsPage == null) return;
        _cloudRelaySettingsPage.Key.Text = CloudRelayCrypto.GenerateEncryptionKey();
        _cloudRelaySettingsPage.Status.Text = "已生成新密钥。请在已信任的两台设备使用同一密钥并分别重新注册。";
    }

    private void CopyCloudRelayKey_Click(object sender, RoutedEventArgs e)
    {
        if (_cloudRelaySettingsPage == null || string.IsNullOrWhiteSpace(_cloudRelaySettingsPage.Key.Text)) return;
        var data = new DataPackage();
        data.SetText(_cloudRelaySettingsPage.Key.Text.Trim());
        Clipboard.SetContent(data);
        _cloudRelaySettingsPage.Status.Text = "Relay 密钥已复制到系统剪贴板。";
    }

    private void SaveCloudRelay_Click(object sender, RoutedEventArgs e)
    {
        if (!SaveCloudRelayFromPage()) return;
        if (_cloudRelaySettingsPage != null)
        {
            _cloudRelaySettingsPage.Status.Text = _cloudRelaySettings.DeviceToken.Length > 0
                ? "Cloud Relay 配置已保存。"
                : "已保存配置。首次使用或更改地址、密钥后，需重新注册此设备。";
        }
    }

    private bool SaveCloudRelayFromPage()
    {
        var page = _cloudRelaySettingsPage;
        if (page == null) return false;
        try
        {
            string key = page.Key.Text.Trim();
            if (key.Length > 0) CloudRelayCrypto.DecodeKey(key);
            ApplyCloudRelaySettings(_cloudRelaySettings.WithConfiguration(page.Endpoint.Text, key, page.Enabled.IsOn));
            return true;
        }
        catch (Exception exception)
        {
            page.Enabled.Toggled -= CloudRelayEnabled_Toggled;
            page.Enabled.IsOn = _cloudRelaySettings.Enabled;
            page.Enabled.Toggled += CloudRelayEnabled_Toggled;
            page.Status.Text = $"保存失败：{exception.Message}";
            return false;
        }
    }

    private void ApplyCloudRelaySettings(CloudRelaySettings settings)
    {
        if (settings == _cloudRelaySettings) return;
        SaveCloudRelaySettings(settings);
        _cloudRelaySettings = settings;
        _cloudRelayConfiguration.Cancel();
        _cloudRelayConfiguration.Dispose();
        _cloudRelayConfiguration = new CancellationTokenSource();
        _cloudRelayPollTimer?.Stop();
        StopCloudRelayPresence();
        if (settings.IsConfigured)
        {
            _ = PollCloudRelayAsync();
            _ = StartCloudRelayPresenceAsync(settings, _cloudRelayConfiguration.Token);
        }
        if (_desktopSharingEnabled && _desktopRelayEnabled && !_desktopSharingClosed)
        {
            _ = Task.Run(async () =>
            {
                try
                {
                    await StopDesktopSharingAsync();
                    await StartDesktopSharingAsync();
                }
                catch { }
            });
        }
        else
        {
            DispatcherQueue.TryEnqueue(UpdateDesktopSharingUi);
        }
    }

    private async void RegisterCloudRelay_Click(object sender, RoutedEventArgs e)
    {
        var page = _cloudRelaySettingsPage;
        if (page == null) return;
        string endpoint = page.Endpoint.Text.Trim();
        string adminToken = page.AdminToken.Password.Trim();
        string key = page.Key.Text.Trim();
        if (endpoint.Length == 0 || adminToken.Length == 0 || key.Length == 0)
        {
            page.Status.Text = "注册前请填写 Relay 地址、部署 Token 和 Relay 密钥。";
            return;
        }

        page.IsEnabled = false;
        try
        {
            string relayDeviceId = CloudRelayCrypto.ComputeRelayDeviceId(key, _localIdentity.DeviceId);
            page.Status.Text = "正在注册此设备…";
            var credentials = await _cloudRelayClient.RegisterAsync(
                endpoint,
                adminToken,
                relayDeviceId,
                _localIdentity.Name,
                "windows",
                Constants.AppVersion);
            ApplyCloudRelaySettings(new CloudRelaySettings
            {
                Enabled = true,
                Endpoint = endpoint,
                DeviceToken = credentials.DeviceToken,
                RelayEncryptionKey = key
            });
            page.Enabled.Toggled -= CloudRelayEnabled_Toggled;
            page.Enabled.IsOn = true;
            page.Enabled.Toggled += CloudRelayEnabled_Toggled;
            page.AdminToken.Password = string.Empty;
            page.Status.Text = "设备已注册；部署 Token 已从输入框清除。";
        }
        catch (Exception exception)
        {
            page.Status.Text = $"注册失败：{exception.Message}";
        }
        finally { page.IsEnabled = true; }
    }

    private async void TestCloudRelay_Click(object sender, RoutedEventArgs e)
    {
        if (_cloudRelaySettingsPage == null) return;
        string endpoint = _cloudRelaySettingsPage.Endpoint.Text.Trim();
        if (endpoint.Length == 0)
        {
            _cloudRelaySettingsPage.Status.Text = "请先填写 Relay 地址。";
            return;
        }
        try
        {
            _cloudRelaySettingsPage.Status.Text = "正在检查 Relay 版本…";
            var health = await _cloudRelayClient.GetHealthAsync(endpoint);
            if (_cloudRelaySettingsPage.Endpoint.Text.Trim() != endpoint) return;
            string caps = health.Capabilities is { Length: > 0 } ? $" · 能力：{string.Join(", ", health.Capabilities)}" : string.Empty;
            _cloudRelaySettingsPage.Status.Text = $"Hinge Relay {health.RelayVersion} · API v{health.ApiVersion} 可用{caps}。";
        }
        catch (Exception exception)
        {
            if (_cloudRelaySettingsPage.Endpoint.Text.Trim() == endpoint)
                _cloudRelaySettingsPage.Status.Text = $"测试失败：{exception.Message}";
        }
    }

    private const string CloudRelayCfAccountIdSettingName = "CloudRelayCfAccountId";
    private const string CloudRelayCfApiTokenSettingName = "CloudRelayCfApiTokenProtectedV1";

    private static async Task<(string AccountId, string ApiToken)> LoadSavedCloudflareDeployCredentialsAsync()
    {
        string accountId = ReadUserSetting(CloudRelayCfAccountIdSettingName) as string ?? string.Empty;
        string apiToken = string.Empty;
        if (ReadUserSetting(CloudRelayCfApiTokenSettingName) is string protectedText && !string.IsNullOrWhiteSpace(protectedText))
        {
            try
            {
                var raw = await new Windows.Security.Cryptography.DataProtection.DataProtectionProvider()
                    .UnprotectAsync(Windows.Security.Cryptography.CryptographicBuffer.DecodeFromBase64String(protectedText));
                apiToken = Windows.Security.Cryptography.CryptographicBuffer.ConvertBinaryToString(
                    Windows.Security.Cryptography.BinaryStringEncoding.Utf8, raw);
            }
            catch { apiToken = string.Empty; }
        }
        return (accountId, apiToken);
    }

    private static async Task SaveCloudflareDeployCredentialsAsync(string accountId, string apiToken)
    {
        WriteUserSetting(CloudRelayCfAccountIdSettingName, accountId.Trim());
        var plain = Windows.Security.Cryptography.CryptographicBuffer.ConvertStringToBinary(
            apiToken.Trim(), Windows.Security.Cryptography.BinaryStringEncoding.Utf8);
        var protectedData = await new Windows.Security.Cryptography.DataProtection.DataProtectionProvider("LOCAL=user")
            .ProtectAsync(plain);
        WriteUserSetting(CloudRelayCfApiTokenSettingName,
            Windows.Security.Cryptography.CryptographicBuffer.EncodeToBase64String(protectedData));
    }

    private static void ClearSavedCloudflareDeployCredentials()
    {
        using var key = Registry.CurrentUser.OpenSubKey(@"Software\Hinge", writable: true);
        key?.DeleteValue(CloudRelayCfAccountIdSettingName, throwOnMissingValue: false);
        key?.DeleteValue(CloudRelayCfApiTokenSettingName, throwOnMissingValue: false);
    }

    private async void OneClickDeployCloudRelay_Click(object sender, RoutedEventArgs e)
    {
        var page = _cloudRelaySettingsPage;
        if (page == null) return;
        var (savedAccountId, savedApiToken) = await LoadSavedCloudflareDeployCredentialsAsync();
        var existingWorker = CloudRelayDeployment.ExtractManagedWorkerName(_cloudRelaySettings.Endpoint);

        var accountBox = new TextBox
        {
            Header = "Cloudflare 控制台地址或账户 ID",
            MaxLength = 2048,
            PlaceholderText = "粘贴浏览器完整地址或 32 位账户 ID",
            Text = savedAccountId
        };
        var tokenBox = new PasswordBox
        {
            Header = "Cloudflare API 令牌",
            MaxLength = 512,
            PlaceholderText = "需授权 Workers Scripts 编辑 + R2 Storage 编辑",
            Password = savedApiToken,
            PasswordRevealMode = PasswordRevealMode.Hidden,
            HorizontalAlignment = HorizontalAlignment.Stretch
        };
        var tokenRow = new Grid { ColumnSpacing = 8 };
        tokenRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        tokenRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        tokenRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(tokenBox, 0);
        var revealTokenButton = new Button
        {
            Content = new FontIcon { Glyph = "\uE7B3", FontSize = 16 },
            VerticalAlignment = VerticalAlignment.Bottom,
            Padding = new Thickness(10, 7, 10, 7)
        };
        ToolTipService.SetToolTip(revealTokenButton, "显示或隐藏 API 令牌");
        revealTokenButton.Click += (_, _) =>
        {
            bool showing = tokenBox.PasswordRevealMode == PasswordRevealMode.Visible;
            tokenBox.PasswordRevealMode = showing ? PasswordRevealMode.Hidden : PasswordRevealMode.Visible;
            revealTokenButton.Content = new FontIcon { Glyph = showing ? "\uE7B3" : "\uED1A", FontSize = 16 };
        };
        Grid.SetColumn(revealTokenButton, 1);
        var copyApiTokenBtn = new Button
        {
            Content = "复制",
            VerticalAlignment = VerticalAlignment.Bottom,
            IsEnabled = !string.IsNullOrEmpty(tokenBox.Password)
        };
        ToolTipService.SetToolTip(copyApiTokenBtn, "复制 API 令牌（请妥善保管，用完及时清理剪贴板）");
        copyApiTokenBtn.Click += (_, _) =>
        {
            if (string.IsNullOrEmpty(tokenBox.Password)) return;
            var pkg = new DataPackage();
            pkg.SetText(tokenBox.Password);
            Clipboard.SetContent(pkg);
            page.Status.Text = "已复制 Cloudflare API 令牌（请妥善保管）。";
        };
        Grid.SetColumn(copyApiTokenBtn, 2);
        tokenRow.Children.Add(tokenBox);
        tokenRow.Children.Add(revealTokenButton);
        tokenRow.Children.Add(copyApiTokenBtn);
        var rememberBox = new CheckBox
        {
            Content = "记住账户 ID 与 API 令牌（使用 Windows DPAPI 加密保存在本机）",
            IsChecked = true
        };
        var clearSavedButton = new Button
        {
            Content = "清除已保存凭据",
            Visibility = string.IsNullOrEmpty(savedAccountId) && string.IsNullOrEmpty(savedApiToken)
                ? Visibility.Collapsed : Visibility.Visible
        };
        clearSavedButton.Click += (_, _) =>
        {
            ClearSavedCloudflareDeployCredentials();
            accountBox.Text = string.Empty;
            tokenBox.Password = string.Empty;
            clearSavedButton.Visibility = Visibility.Collapsed;
        };

        var panel = new StackPanel { Spacing = 10 };
        void AddNote(string text) => panel.Children.Add(new TextBlock
        {
            Text = text,
            TextWrapping = TextWrapping.Wrap,
            Style = (Style)Application.Current.Resources["HingeM3BodyVariantStyle"]
        });
        AddNote(existingWorker != null
            ? $"检测到现有统一服务：{existingWorker}。点击主按钮可原地升级到最新版（保留原地址、数据、密钥与已注册设备）；如需全新部署可点「新建全新服务」。"
            : "将在你的 Cloudflare 账户中自动创建私有 R2 存储桶和统一 Hinge Relay Worker（含 Durable Object 实时状态/远控与每小时清理任务），完成后自动注册本机。");
        panel.Children.Add(new HyperlinkButton
        {
            Content = "打开 Cloudflare Workers 控制台",
            NavigateUri = new Uri("https://dash.cloudflare.com/?to=/:account/workers-and-pages"),
            Padding = new Thickness(0, 2, 0, 2)
        });
        panel.Children.Add(accountBox);
        panel.Children.Add(new HyperlinkButton
        {
            Content = "创建 API 令牌（仅限本账户）",
            NavigateUri = new Uri("https://dash.cloudflare.com/profile/api-tokens"),
            Padding = new Thickness(0, 2, 0, 2)
        });
        panel.Children.Add(tokenRow);
        panel.Children.Add(rememberBox);
        panel.Children.Add(clearSavedButton);

        var dialog = new ContentDialog
        {
            Title = existingWorker != null ? "升级或部署统一 Hinge Relay" : "一键部署统一 Hinge Relay",
            Content = new ScrollViewer
            {
                Content = panel,
                VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled
            },
            PrimaryButtonText = existingWorker != null ? "原地升级现有 Worker" : "部署并注册本机",
            SecondaryButtonText = existingWorker != null ? "新建全新服务" : null,
            CloseButtonText = "取消",
            IsPrimaryButtonEnabled = !string.IsNullOrWhiteSpace(accountBox.Text) && !string.IsNullOrWhiteSpace(tokenBox.Password),
            IsSecondaryButtonEnabled = !string.IsNullOrWhiteSpace(accountBox.Text) && !string.IsNullOrWhiteSpace(tokenBox.Password),
            DefaultButton = ContentDialogButton.Close,
            XamlRoot = page.XamlRoot
        };
        void UpdateEnabled()
        {
            bool ready = !string.IsNullOrWhiteSpace(accountBox.Text) && !string.IsNullOrWhiteSpace(tokenBox.Password);
            dialog.IsPrimaryButtonEnabled = ready;
            dialog.IsSecondaryButtonEnabled = ready;
            copyApiTokenBtn.IsEnabled = !string.IsNullOrEmpty(tokenBox.Password);
        }
        accountBox.TextChanged += (_, _) => UpdateEnabled();
        tokenBox.PasswordChanged += (_, _) => UpdateEnabled();
        var choice = await ShowContentDialogAsync(dialog);
        if (choice != ContentDialogResult.Primary && choice != ContentDialogResult.Secondary) return;
        bool isUpgrade = existingWorker != null && choice == ContentDialogResult.Primary;

        page.IsEnabled = false;
        page.DeployProgress.Visibility = Visibility.Visible;
        try
        {
            var progress = new Progress<string>(msg => DispatcherQueue.TryEnqueue(() => page.Status.Text = msg));
            using var deployer = new CloudRelayDeployment();
            var accountInput = accountBox.Text.Trim();
            var apiToken = tokenBox.Password.Trim();
            if (rememberBox.IsChecked == true)
            {
                try { await SaveCloudflareDeployCredentialsAsync(CloudRelayDeployment.NormalizeAccountId(accountInput), apiToken); }
                catch { /* Invalid account ID will be surfaced cleanly by Deploy/Upgrade below. */ }
            }
            else
            {
                ClearSavedCloudflareDeployCredentials();
            }
            tokenBox.Password = string.Empty;

            if (isUpgrade)
            {
                await deployer.UpgradeAsync(accountInput, apiToken, existingWorker!, progress, CancellationToken.None);
                page.Status.Text = $"已原地升级 {existingWorker} 到最新版！原地址、密钥和已注册设备保持不变，现在可以直接点「授权新设备」。";
                return;
            }
            var deployed = await deployer.DeployAsync(accountInput, apiToken, progress, CancellationToken.None);

            page.Status.Text = "正在自动注册当前 Windows 设备…";
            string relayDeviceId = CloudRelayCrypto.ComputeRelayDeviceId(deployed.RelayEncryptionKey, _localIdentity.DeviceId);
            var creds = await _cloudRelayClient.RegisterAsync(
                deployed.Endpoint,
                deployed.AdminToken,
                relayDeviceId,
                _localIdentity.Name,
                "windows",
                Constants.AppVersion);

            page.Endpoint.Text = deployed.Endpoint;
            page.Key.Text = deployed.RelayEncryptionKey;
            page.AdminToken.Password = deployed.AdminToken;
            page.Enabled.Toggled -= CloudRelayEnabled_Toggled;
            page.Enabled.IsOn = true;
            page.Enabled.Toggled += CloudRelayEnabled_Toggled;
            ApplyCloudRelaySettings(new CloudRelaySettings
            {
                Enabled = true,
                Endpoint = deployed.Endpoint,
                DeviceToken = creds.DeviceToken,
                RelayEncryptionKey = deployed.RelayEncryptionKey
            });
            page.Status.Text = $"部署并注册成功！地址：{deployed.Endpoint}。";
            string? inviteBundle = null;
            try
            {
                var invite = await _cloudRelayClient.CreateInviteAsync(new CloudRelaySettings
                {
                    Enabled = true,
                    Endpoint = deployed.Endpoint,
                    DeviceToken = creds.DeviceToken,
                    RelayEncryptionKey = deployed.RelayEncryptionKey
                }, _localIdentity.DeviceId);
                var inviteJson = System.Text.Json.JsonSerializer.Serialize(new
                {
                    endpoint = deployed.Endpoint,
                    key = deployed.RelayEncryptionKey,
                    inviteCode = invite.InviteCode,
                    expiresAt = invite.ExpiresAt
                });
                inviteBundle = "hinge-relay-setup://v2/" + CloudRelayCrypto.ToBase64Url(System.Text.Encoding.UTF8.GetBytes(inviteJson));
            }
            catch { /* Fall back to v1 bundle if invite creation fails transiently. */ }
            var setupJson = System.Text.Json.JsonSerializer.Serialize(new
            {
                endpoint = deployed.Endpoint,
                key = deployed.RelayEncryptionKey,
                adminToken = deployed.AdminToken
            });
            var setupBundle = inviteBundle ?? ("hinge-relay-setup://v1/" + CloudRelayCrypto.ToBase64Url(System.Text.Encoding.UTF8.GetBytes(setupJson)));
            var copyPanel = new StackPanel { Spacing = 10 };
            void CopyText(string value, string tip)
            {
                var pkg = new DataPackage();
                pkg.SetText(value);
                Clipboard.SetContent(pkg);
                page.Status.Text = tip;
            }
            copyPanel.Children.Add(new TextBlock
            {
                Text = inviteBundle != null
                    ? "Windows 已部署并完成本机注册。打开手机 Hinge → 设置 → Cloud Relay → 点击「粘贴导入/授权包」即可一键自动完成接入（10 分钟有效、用完即废）。\n\n之后随时可点页面顶部的「授权新设备」再次生成授权包，无需再找部署 Token。"
                    : "Windows 已部署并完成本机注册。打开手机 Hinge → 设置 → Cloud Relay → 点击「粘贴导入/授权包」再点「注册此设备」即可完成。\n\n临时部署 Token 仅在本次弹窗与输入框中保留，不会写入磁盘。",
                TextWrapping = TextWrapping.Wrap,
                Style = (Style)Application.Current.Resources["HingeM3BodyVariantStyle"]
            });
            var row1 = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
            var copyBundleBtn = new Button { Content = inviteBundle != null ? "复制一次性授权包" : "复制手机导入包", Style = (Style)Application.Current.Resources["HingeM3FilledButtonStyle"] };
            copyBundleBtn.Click += (_, _) => CopyText(setupBundle, inviteBundle != null ? "已复制一次性授权包（10 分钟有效、用完即废）。" : "已复制手机导入包（含临时部署 Token）。请在手机端粘贴导入后及时清空剪贴板。");
            var copyEndpointBtn = new Button { Content = "复制地址" };
            copyEndpointBtn.Click += (_, _) => CopyText(deployed.Endpoint, "已复制 Relay 服务地址。");
            var copyKeyBtn = new Button { Content = "复制密钥" };
            copyKeyBtn.Click += (_, _) => CopyText(deployed.RelayEncryptionKey, "已复制 Relay 加密密钥。");
            var copyTokenBtn = new Button { Content = "复制部署 Token" };
            copyTokenBtn.Click += (_, _) => CopyText(deployed.AdminToken, "已复制临时部署 Token。");
            row1.Children.Add(copyBundleBtn);
            row1.Children.Add(copyEndpointBtn);
            var row2 = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
            row2.Children.Add(copyKeyBtn);
            row2.Children.Add(copyTokenBtn);
            copyPanel.Children.Add(row1);
            copyPanel.Children.Add(row2);
            var doneDialog = new ContentDialog
            {
                Title = "统一 Hinge Relay 部署成功",
                Content = copyPanel,
                CloseButtonText = "完成",
                DefaultButton = ContentDialogButton.Close,
                XamlRoot = page.XamlRoot
            };
            await ShowContentDialogAsync(doneDialog);
        }
        catch (Exception ex)
        {
            page.Status.Text = $"一键部署失败：{ex.Message}";
        }
        finally
        {
            tokenBox.Password = string.Empty;
            page.DeployProgress.Visibility = Visibility.Collapsed;
            page.IsEnabled = true;
        }
    }

    private void ConfigurePersonalizationPage(PersonalizationPage page)
    {
        if (!_configuredPages.Add(page)) return;

        page.ThemeOptionsControl.SelectedIndex = WindowThemeIndex(LoadWindowTheme());
        page.PaletteOptionsControl.SelectedValue = LoadWindowPalette();
        page.MaterialOptionsControl.SelectedValue = LoadWindowMaterial();
        page.SetPreview(LoadWindowBackgroundPath());
        var selectedFont = LoadWindowFont();
        page.SetFonts(CustomFontLibrary.GetFonts(), selectedFont, CustomFontLibrary.Find(selectedFont)?.FontFamilySource);
        page.ThemeOptionsControl.SelectionChanged += PersonalizationTheme_SelectionChanged;
        page.PaletteOptionsControl.SelectionChanged += PersonalizationPalette_SelectionChanged;
        page.MaterialOptionsControl.SelectionChanged += PersonalizationMaterial_SelectionChanged;
        page.FontOptionsControl.SelectionChanged += PersonalizationFontFamily_SelectionChanged;
        page.FontWeightOptionsControl.SelectionChanged += PersonalizationFont_SelectionChanged;
        page.ImportBackground.Click += ImportBackground_Click;
        page.ClearBackground.Click += ClearBackground_Click;
        page.BackToSettings.Click += HeaderBackButton_Click;
    }

    private void HeaderBackButton_Click(object sender, RoutedEventArgs e)
    {
        if (ContentFrame.Content is RemoteInputSettingsPage or ScreenControlPage)
        {
            ContentFrame.Navigate(typeof(RemoteSettingsPage));
        }
        else if (ContentFrame.Content is GameLayoutSettingsPage)
        {
            ContentFrame.Navigate(typeof(RemoteInputSettingsPage));
        }
        else if (ContentFrame.Content is PersonalizationPage or WindowsSettingsPage or TransferSettingsPage or CloudRelaySettingsPage or RemoteSettingsPage)
        {
            NavigateTo("设置", 0);
        }
    }

    private void ConfigureNotesPage(NotesPage page) =>
        page.Configure(_workspaceRemoteClient, SelectedWorkspaceConnection);

    private void ConfigureTodoPage(TodoPage page) =>
        page.Configure(_workspaceRemoteClient, SelectedWorkspaceConnection);

    private void ConfigureCalendarPage(CalendarPage page) =>
        page.Configure(_workspaceRemoteClient, SelectedWorkspaceConnection);

    private void ConfigurePhotosPage(PhotosPage page)
    {
        if (_configuredPages.Add(page))
        {
            page.FilesDropped += ComputerFilesDropped;
            page.InternalRemoteDragStarted += (_, _) => ShowInternalRemoteDragCancelZone();
            page.PhotoSelectionStateChanged += PhotoSelectionStateChanged;
            page.SelectPhotos.Click += SelectPhotosButton_Click;
            page.SaveSelectedPhotos.Click += SaveSelectedPhotosButton_Click;
            page.CancelPhotoSelection.Click += CancelPhotoSelectionButton_Click;
        }

        page.Configure(
            _workspaceRemoteClient,
            SelectedWorkspaceConnection,
            OpenRemotePhotoWithDefaultAppAsync);
    }

    private void ConfigureNotificationHistoryPage(NotificationHistoryPage page)
    {
        if (!_configuredPages.Add(page)) return;
        page.Configure(
            _workspaceRemoteClient,
            SelectedWorkspaceConnection,
            OpenRemoteNotificationAsync,
            DeleteRemoteNotificationAsync,
            CopyNotificationVerificationCodeAsync,
            ClearRemoteNotificationHistoryAsync,
            () => _sessionManager.ActiveConnections.Where(c =>
                c.IsSessionReady && c.RemoteDeviceId != null &&
                string.Equals(c.PeerInfo?.Platform, "android", StringComparison.OrdinalIgnoreCase)).ToArray(),
            id => GetPhoneTargets().FirstOrDefault(phone =>
                string.Equals(phone.DeviceId, id, StringComparison.OrdinalIgnoreCase))?.Name ??
                "Android 手机");
    }

    private async Task<bool> CopyNotificationVerificationCodeAsync(RemoteNotificationHistoryItem item)
    {
        if (!item.IsVerificationCode || string.IsNullOrWhiteSpace(item.VerificationCode))
        {
            return false;
        }

        await _clipboardAdapter.SetTextAsync(item.VerificationCode);
        return true;
    }

    private async Task<bool> OpenRemoteNotificationAsync(RemoteNotificationHistoryItem item)
    {
        // QQ/Weixin notifications intentionally have a very small action:
        // wake the desktop client and leave navigation to that client. Do not
        // send an Android PendingIntent or a deep link after the client is
        // found; both can make a multi-process client create another window or
        // enter an unauthenticated login surface.
        if (IsDesktopChatPackage(item.PackageName))
        {
            return TryWakeOrStartDesktopChatApp(item.PackageName);
        }

        var connection = string.IsNullOrWhiteSpace(item.SourceDeviceId)
            ? SelectedWorkspaceConnection()
            : _sessionManager.ConnectionForDevice(item.SourceDeviceId);
        if (connection != null)
        {
            try
            {
                if (await _workspaceRemoteClient.OpenNotificationHistoryItemAsync(connection, item))
                {
                    return true;
                }
            }
            catch
            {
                // The Android notification listener may have stopped or the
                // original PendingIntent may have expired. Continue to the
                // local launcher below rather than surfacing a transport error.
            }
        }

        return false;
    }

    private async Task<bool> DeleteRemoteNotificationAsync(RemoteNotificationHistoryItem item)
    {
        var connection = string.IsNullOrWhiteSpace(item.SourceDeviceId)
            ? SelectedWorkspaceConnection()
            : _sessionManager.ConnectionForDevice(item.SourceDeviceId);
        if (connection == null) return false;
        return await _workspaceRemoteClient.DeleteNotificationHistoryItemAsync(connection, item.Id);
    }

    private async Task<bool> ClearRemoteNotificationHistoryAsync()
    {
        // Null filter means the user explicitly confirmed clearing ALL connected
        // phones in the notification history dialog. Never use the first socket.
        var filter = _notificationHistoryPage?.SelectedPhoneFilterId;
        var targets = _sessionManager.ActiveConnections.Where(c =>
            c.IsSessionReady && c.RemoteDeviceId != null &&
            (filter == null || string.Equals(c.RemoteDeviceId, filter,
                StringComparison.OrdinalIgnoreCase)))
            .GroupBy(c => c.RemoteDeviceId!, StringComparer.OrdinalIgnoreCase)
            .Select(g => g.First()).ToArray();
        if (targets.Length == 0) return false;
        var allSucceeded = true;
        foreach (var target in targets)
        {
            try
            {
                if (!await _workspaceRemoteClient.ClearNotificationHistoryAsync(target))
                    allSucceeded = false;
            }
            catch { allSucceeded = false; }
        }
        return allSucceeded;
    }

    private static bool IsDesktopChatPackage(string packageName) =>
        packageName.Equals("com.tencent.mm", StringComparison.OrdinalIgnoreCase) ||
        packageName.Equals("com.tencent.mobileqq", StringComparison.OrdinalIgnoreCase);

    private enum DesktopChatWakeResult
    {
        NotRunning,
        Activated,
        AlreadyRunning,
    }

    private static bool TryWakeOrStartDesktopChatApp(string packageName)
    {
        // QQ and Weixin are single-instance applications. If a matching
        // process is resident, never start its executable: doing so can open
        // a second login surface when the client's main window is hidden.
        var wakeResult = TryWakeExistingDesktopChatProcess(packageName);
        if (wakeResult == DesktopChatWakeResult.Activated)
        {
            return true;
        }

        if (wakeResult == DesktopChatWakeResult.AlreadyRunning)
        {
            return false;
        }

        // Discovery and process startup are separate operations. Re-check
        // immediately before launching so a client that appeared during the
        // first scan cannot be mistaken for a missing client and started a
        // second time.
        var recheckResult = TryWakeExistingDesktopChatProcess(packageName);
        if (recheckResult != DesktopChatWakeResult.NotRunning)
        {
            return recheckResult == DesktopChatWakeResult.Activated;
        }

        var candidates = DesktopChatExecutableCandidates(packageName).ToArray();
        foreach (var executable in candidates)
        {
            if (!File.Exists(executable)) continue;
            try
            {
                using var process = System.Diagnostics.Process.Start(
                    new System.Diagnostics.ProcessStartInfo
                    {
                        FileName = executable,
                        WorkingDirectory = Path.GetDirectoryName(executable) ?? string.Empty,
                        UseShellExecute = true,
                    });
                if (process != null) return true;
            }
            catch
            {
                // Try the next installation location.
            }
        }
        return false;
    }

    private static DesktopChatWakeResult TryWakeExistingDesktopChatProcess(
        string packageName)
    {
        var processNames = DesktopChatProcessNames(packageName);
        if (processNames.Length == 0) return DesktopChatWakeResult.NotRunning;

        var foundProcess = false;

        foreach (var processName in processNames)
        {
            System.Diagnostics.Process[] processes;
            try
            {
                processes = System.Diagnostics.Process.GetProcessesByName(processName);
            }
            catch
            {
                continue;
            }

            foreach (var process in processes)
            {
                foundProcess = true;
                using (process)
                {
                    try
                    {
                        process.Refresh();
                        var processId = unchecked((uint)process.Id);
                        var preferredWindow = process.MainWindowHandle;
                        foreach (var windowHandle in FindDesktopChatWindows(
                            packageName,
                            processId,
                            preferredWindow))
                        {
                            if (TryActivateDesktopChatWindow(windowHandle))
                            {
                                return DesktopChatWakeResult.Activated;
                            }
                        }

                        // Tray-hidden Electron clients keep internal Chromium
                        // windows that are not taskbar windows. Never show
                        // those HWNDs directly. Deliver the same callback as a
                        // real click on the client's notification-area icon so
                        // the client creates/restores its own UI correctly.
                        if (TryInvokeElectronTrayIcon(processId))
                        {
                            return DesktopChatWakeResult.Activated;
                        }
                    }
                    catch
                    {
                        // A process can exit between enumeration and window
                        // inspection. Continue with the other processes; if
                        // it remains resident, the caller will keep the
                        // no-second-instance guard in place.
                    }
                }
            }
        }

        // Current Qt-based Weixin ignores the legacy Electron tray callback,
        // while directly showing its hidden HWND produces an unresponsive
        // shell window. Ask Windows to activate the registered Start-menu app
        // instead; Weixin then routes the request to its existing instance.
        if (foundProcess && TryActivateRegisteredWeixinApp(packageName))
        {
            return DesktopChatWakeResult.Activated;
        }

        return foundProcess
            ? DesktopChatWakeResult.AlreadyRunning
            : DesktopChatWakeResult.NotRunning;
    }

    private static bool TryActivateRegisteredWeixinApp(string packageName)
    {
        if (!packageName.Equals("com.tencent.mm", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        object? shell = null;
        object? appsFolder = null;
        object? items = null;
        object? item = null;

        try
        {
            var shellType = Type.GetTypeFromProgID("Shell.Application");
            if (shellType == null) return false;

            shell = Activator.CreateInstance(shellType);
            if (shell == null) return false;

            appsFolder = ((dynamic)shell).NameSpace("shell:AppsFolder");
            if (appsFolder == null) return false;

            items = ((dynamic)appsFolder).Items();
            var count = (int)((dynamic)items).Count;
            for (var index = 0; index < count; index++)
            {
                item = ((dynamic)items).Item(index);
                var displayName = (string?)((dynamic)item).Name;
                var appId = (string?)((dynamic)item).Path;
                if (!DesktopChatAppRegistrationRules.IsWeixinEntry(displayName, appId))
                {
                    ReleaseComObject(ref item);
                    continue;
                }

                using var activation = System.Diagnostics.Process.Start(
                    new System.Diagnostics.ProcessStartInfo
                    {
                        FileName = "explorer.exe",
                        Arguments = $"shell:AppsFolder\\{appId}",
                        UseShellExecute = true,
                    });
                return true;
            }
        }
        catch
        {
            // The AppsFolder registration can be missing or temporarily
            // unavailable during a client update. Preserve the no-second-
            // instance guard and fail without launching Weixin.exe directly.
        }
        finally
        {
            ReleaseComObject(ref item);
            ReleaseComObject(ref items);
            ReleaseComObject(ref appsFolder);
            ReleaseComObject(ref shell);
        }

        return false;
    }

    private static void ReleaseComObject(ref object? value)
    {
        if (value != null && Marshal.IsComObject(value))
        {
            _ = Marshal.FinalReleaseComObject(value);
        }
        value = null;
    }

    private static string[] DesktopChatProcessNames(string packageName) =>
        packageName.Equals("com.tencent.mm", StringComparison.OrdinalIgnoreCase)
            ? new[] { "Weixin", "WeChat", "WeixinAppEx", "WeChatAppEx" }
            : packageName.Equals("com.tencent.mobileqq", StringComparison.OrdinalIgnoreCase)
                ? new[] { "QQ", "QQNT", "QQEX" }
                : Array.Empty<string>();

    private static IReadOnlyList<IntPtr> FindDesktopChatWindows(
        string packageName,
        uint processId,
        IntPtr preferredWindow)
    {
        var windows = new List<IntPtr>();

        void AddWindow(IntPtr windowHandle)
        {
            if (windowHandle == IntPtr.Zero ||
                !IsWindow(windowHandle) ||
                windows.Contains(windowHandle))
            {
                return;
            }

            windows.Add(windowHandle);
        }

        // Process.MainWindowHandle is the best signal when the client is
        // minimized normally. Keep it first, then inspect only top-level
        // windows owned by that process for tray-hidden/multi-process clients.
        AddWindowIfUsable(preferredWindow);
        EnumWindows((windowHandle, _) =>
        {
            if (GetWindowThreadProcessId(windowHandle, out var ownerProcessId) == 0 ||
                ownerProcessId != processId ||
                GetWindow(windowHandle, GwOwner) != IntPtr.Zero)
            {
                return true;
            }

            // EnumWindows never returns child controls. Only accept a
            // user-facing top-level window here. Chromium clients also create
            // titleless Chrome_WidgetWin_0 surfaces for rendering and login
            // plumbing; showing those surfaces produces a blank/black window.
            AddWindowIfUsable(windowHandle);
            return true;
        }, IntPtr.Zero);

        return OrderDesktopChatWindows(packageName, windows, preferredWindow).ToArray();

        void AddWindowIfUsable(IntPtr windowHandle)
        {
            if (!IsUsableDesktopChatWindow(packageName, windowHandle)) return;
            AddWindow(windowHandle);
        }
    }

    private static IEnumerable<IntPtr> OrderDesktopChatWindows(
        string packageName,
        IEnumerable<IntPtr> windows,
        IntPtr preferredWindow = default)
    {
        return windows
            .OrderByDescending(windowHandle => windowHandle == preferredWindow)
            .ThenByDescending(IsWindowVisible)
            .ThenByDescending(windowHandle => HasExpectedDesktopChatTitle(
                packageName,
                windowHandle))
            .ThenByDescending(HasSubstantialDesktopChatWindow)
            .ThenByDescending(GetDesktopChatWindowArea)
            .ThenByDescending(GetWindowTextLength);
    }

    private static bool IsUsableDesktopChatWindow(
        string packageName,
        IntPtr windowHandle)
    {
        if (windowHandle == IntPtr.Zero ||
            !IsWindow(windowHandle) ||
            GetWindow(windowHandle, GwOwner) != IntPtr.Zero)
        {
            return false;
        }

        var className = GetWindowString(windowHandle, getClassName: true);
        var title = GetWindowString(windowHandle, getClassName: false);
        if (string.IsNullOrWhiteSpace(className) || string.IsNullOrWhiteSpace(title))
        {
            return false;
        }

        // Never surface Chromium's titleless renderer/host surface. The
        // visible QQ/Weixin application window is a captioned top-level window.
        if (className.Equals("Chrome_WidgetWin_0", StringComparison.OrdinalIgnoreCase) ||
            className.Equals("Electron_NotifyIconHostWindow", StringComparison.OrdinalIgnoreCase) ||
            className.Equals("Base_PowerMessageWindow", StringComparison.OrdinalIgnoreCase) ||
            className.Equals("IME", StringComparison.OrdinalIgnoreCase) ||
            className.Equals("MSCTFIME UI", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        var style = GetWindowLongPtr(windowHandle, GwlStyle).ToInt64();
        if ((style & WsCaption) == 0) return false;

        if (packageName.Equals("com.tencent.mobileqq", StringComparison.OrdinalIgnoreCase) &&
            (!className.Equals("Chrome_WidgetWin_1", StringComparison.OrdinalIgnoreCase) ||
             !title.Equals("QQ", StringComparison.OrdinalIgnoreCase)))
        {
            return false;
        }

        if (packageName.Equals("com.tencent.mm", StringComparison.OrdinalIgnoreCase) &&
            !className.Equals("WeChatMainWndForPC", StringComparison.OrdinalIgnoreCase) &&
            (!className.Equals("Chrome_WidgetWin_1", StringComparison.OrdinalIgnoreCase) ||
             (!title.Contains("微信", StringComparison.OrdinalIgnoreCase) &&
              !title.Contains("WeChat", StringComparison.OrdinalIgnoreCase) &&
              !title.Contains("Weixin", StringComparison.OrdinalIgnoreCase))))
        {
            return false;
        }

        // Hidden Electron BrowserWindows are implementation details rather
        // than user-facing taskbar windows. They must be restored by the
        // client's own tray handler instead of ShowWindow/ShowWindowAsync.
        return IsWindowVisible(windowHandle);
    }

    private static bool TryInvokeElectronTrayIcon(uint processId)
    {
        var trayWindows = new List<IntPtr>();
        EnumWindows((windowHandle, _) =>
        {
            if (GetWindowThreadProcessId(windowHandle, out var ownerProcessId) != 0 &&
                ownerProcessId == processId &&
                GetWindowString(windowHandle, getClassName: true).Equals(
                    "Electron_NotifyIconHostWindow",
                    StringComparison.OrdinalIgnoreCase))
            {
                trayWindows.Add(windowHandle);
            }

            return true;
        }, IntPtr.Zero);

        foreach (var trayWindow in trayWindows)
        {
            var iconId = FindNotifyIconId(trayWindow);
            if (iconId == 0)
            {
                // Electron's first tray icon is ID 3. Keep this fallback for
                // clients using a GUID icon that Shell_NotifyIconGetRect
                // cannot identify by numeric ID.
                iconId = ElectronFirstNotifyIconId;
            }

            if (PostMessage(
                trayWindow,
                ElectronNotifyIconMessage,
                new IntPtr(iconId),
                new IntPtr(WmLeftButtonDown)))
            {
                return true;
            }
        }

        return false;
    }

    private static uint FindNotifyIconId(IntPtr trayWindow)
    {
        for (uint iconId = 1; iconId <= MaxNotifyIconIdProbe; iconId++)
        {
            var identifier = new NotifyIconIdentifier
            {
                Size = unchecked((uint)Marshal.SizeOf<NotifyIconIdentifier>()),
                WindowHandle = trayWindow,
                IconId = iconId,
                GuidItem = Guid.Empty,
            };

            if (Shell_NotifyIconGetRect(ref identifier, out _) == 0)
            {
                return iconId;
            }
        }

        return 0;
    }

    private static string GetWindowString(IntPtr windowHandle, bool getClassName)
    {
        var buffer = new StringBuilder(256);
        var length = getClassName
            ? GetClassName(windowHandle, buffer, buffer.Capacity)
            : GetWindowText(windowHandle, buffer, buffer.Capacity);
        return length > 0 ? buffer.ToString() : string.Empty;
    }

    private static bool HasExpectedDesktopChatTitle(
        string packageName,
        IntPtr windowHandle)
    {
        var title = GetWindowString(windowHandle, getClassName: false);
        if (packageName.Equals("com.tencent.mobileqq", StringComparison.OrdinalIgnoreCase))
        {
            return title.Equals("QQ", StringComparison.OrdinalIgnoreCase);
        }

        return title.Contains("微信", StringComparison.OrdinalIgnoreCase) ||
            title.Contains("WeChat", StringComparison.OrdinalIgnoreCase) ||
            title.Contains("Weixin", StringComparison.OrdinalIgnoreCase);
    }

    private static bool HasSubstantialDesktopChatWindow(IntPtr windowHandle)
    {
        if (!GetWindowRect(windowHandle, out var rect)) return false;
        var width = rect.Right - rect.Left;
        var height = rect.Bottom - rect.Top;
        return width >= 320 && height >= 240;
    }

    private static long GetDesktopChatWindowArea(IntPtr windowHandle)
    {
        if (!GetWindowRect(windowHandle, out var rect)) return 0;
        var width = Math.Max(0, rect.Right - rect.Left);
        var height = Math.Max(0, rect.Bottom - rect.Top);
        return (long)width * height;
    }

    private static bool TryActivateDesktopChatWindow(IntPtr windowHandle)
    {
        if (windowHandle == IntPtr.Zero ||
            !IsWindow(windowHandle) ||
            !IsWindowVisible(windowHandle))
        {
            return false;
        }

        // The client has already made this window visible, so foregrounding
        // it is safe. Hidden windows are handled exclusively through the
        // client's own tray callback above.
        _ = SetForegroundWindow(windowHandle);
        return true;
    }

    private static IEnumerable<string> DesktopChatExecutableCandidates(string packageName)
    {
        var candidates = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        void AddCandidate(string? path)
        {
            var normalized = NormalizeExecutablePath(path);
            if (!string.IsNullOrWhiteSpace(normalized)) candidates.Add(normalized);
        }

        var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var roaming = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
        var programFiles = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles);
        var programFilesX86 = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86);
        var executableNames = Array.Empty<string>();
        var registryTerms = Array.Empty<string>();

        if (packageName.Equals("com.tencent.mm", StringComparison.OrdinalIgnoreCase))
        {
            executableNames = new[] { "Weixin.exe", "WeChat.exe" };
            registryTerms = new[] { "微信", "微信桌面版", "Weixin", "WeChat" };
            AddCandidate(Path.Combine(local, "Tencent", "Weixin", "Weixin.exe"));
            AddCandidate(Path.Combine(local, "Tencent", "WeChat", "WeChat.exe"));
            AddCandidate(Path.Combine(local, "Programs", "Tencent", "Weixin", "Weixin.exe"));
            AddCandidate(Path.Combine(local, "Programs", "Tencent", "WeChat", "WeChat.exe"));
            AddCandidate(Path.Combine(roaming, "Tencent", "Weixin", "Weixin.exe"));
            AddCandidate(Path.Combine(roaming, "Tencent", "WeChat", "WeChat.exe"));
            AddCandidate(Path.Combine(programFiles, "Tencent", "Weixin", "Weixin.exe"));
            AddCandidate(Path.Combine(programFiles, "Tencent", "WeChat", "WeChat.exe"));
            AddCandidate(Path.Combine(programFilesX86, "Tencent", "Weixin", "Weixin.exe"));
            AddCandidate(Path.Combine(programFilesX86, "Tencent", "WeChat", "WeChat.exe"));
        }
        else if (packageName.Equals("com.tencent.mobileqq", StringComparison.OrdinalIgnoreCase))
        {
            executableNames = new[] { "QQ.exe", "QQNT.exe" };
            registryTerms = new[] { "QQ", "QQNT", "腾讯QQ", "Tencent QQ" };
            AddCandidate(Path.Combine(local, "Tencent", "QQNT", "QQ.exe"));
            AddCandidate(Path.Combine(local, "Tencent", "QQ", "Bin", "QQ.exe"));
            AddCandidate(Path.Combine(local, "Programs", "Tencent", "QQNT", "QQ.exe"));
            AddCandidate(Path.Combine(local, "Programs", "Tencent", "QQ", "Bin", "QQ.exe"));
            AddCandidate(Path.Combine(roaming, "Tencent", "QQNT", "QQ.exe"));
            AddCandidate(Path.Combine(roaming, "Tencent", "QQ", "Bin", "QQ.exe"));
            AddCandidate(Path.Combine(programFiles, "Tencent", "QQNT", "QQ.exe"));
            AddCandidate(Path.Combine(programFiles, "Tencent", "QQ", "Bin", "QQ.exe"));
            AddCandidate(Path.Combine(programFilesX86, "Tencent", "QQNT", "QQ.exe"));
            AddCandidate(Path.Combine(programFilesX86, "Tencent", "QQ", "Bin", "QQ.exe"));
        }

        if (executableNames.Length == 0) return candidates;

        AddCandidatesFromAppPaths(executableNames, AddCandidate);
        AddCandidatesFromUninstallEntries(executableNames, registryTerms, AddCandidate);
        AddCandidatesFromRunningProcesses(
            DesktopChatProcessNames(packageName),
            AddCandidate);
        return candidates;
    }

    private static string? NormalizeExecutablePath(string? rawPath)
    {
        if (string.IsNullOrWhiteSpace(rawPath)) return null;
        var value = rawPath.Trim();
        if (value.StartsWith('"'))
        {
            var closingQuote = value.IndexOf('"', 1);
            value = closingQuote > 1 ? value[1..closingQuote] : value.Trim('"');
        }
        else
        {
            var comma = value.IndexOf(',');
            if (comma > 0) value = value[..comma];
        }

        value = Environment.ExpandEnvironmentVariables(value.Trim().Trim('"'));
        return value.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) ? value : null;
    }

    private static void AddCandidatesFromAppPaths(
        IReadOnlyList<string> executableNames,
        Action<string?> addCandidate)
    {
        foreach (var view in new[] { RegistryView.Registry64, RegistryView.Registry32 })
        {
            foreach (var hive in new[] { RegistryHive.CurrentUser, RegistryHive.LocalMachine })
            {
                try
                {
                    using var baseKey = RegistryKey.OpenBaseKey(hive, view);
                    using var appPaths = baseKey.OpenSubKey(
                        @"Software\Microsoft\Windows\CurrentVersion\App Paths",
                        writable: false);
                    if (appPaths == null) continue;

                    foreach (var executableName in executableNames)
                    {
                        using var executableKey = appPaths.OpenSubKey(executableName, writable: false);
                        addCandidate(executableKey?.GetValue(string.Empty) as string);
                    }
                }
                catch
                {
                    // Registry access is only an optional discovery source.
                }
            }
        }
    }

    private static void AddCandidatesFromUninstallEntries(
        IReadOnlyList<string> executableNames,
        IReadOnlyList<string> displayNameTerms,
        Action<string?> addCandidate)
    {
        foreach (var view in new[] { RegistryView.Registry64, RegistryView.Registry32 })
        {
            foreach (var hive in new[] { RegistryHive.CurrentUser, RegistryHive.LocalMachine })
            {
                try
                {
                    using var baseKey = RegistryKey.OpenBaseKey(hive, view);
                    using var uninstall = baseKey.OpenSubKey(
                        @"Software\Microsoft\Windows\CurrentVersion\Uninstall",
                        writable: false);
                    if (uninstall == null) continue;

                    foreach (var subKeyName in uninstall.GetSubKeyNames())
                    {
                        using var appKey = uninstall.OpenSubKey(subKeyName, writable: false);
                        if (appKey == null) continue;
                        var displayName = appKey.GetValue("DisplayName") as string;
                        if (string.IsNullOrWhiteSpace(displayName) ||
                            !displayNameTerms.Any(term => string.Equals(
                                displayName.Trim(),
                                term,
                                StringComparison.OrdinalIgnoreCase)))
                        {
                            continue;
                        }

                        addCandidate(appKey.GetValue("DisplayIcon") as string);
                        var installLocation = NormalizeExecutablePath(
                            appKey.GetValue("InstallLocation") as string);
                        if (installLocation != null)
                        {
                            addCandidate(installLocation);
                            continue;
                        }

                        var rawLocation = appKey.GetValue("InstallLocation") as string;
                        if (string.IsNullOrWhiteSpace(rawLocation)) continue;
                        rawLocation = Environment.ExpandEnvironmentVariables(
                            rawLocation.Trim().Trim('"'));
                        foreach (var executableName in executableNames)
                        {
                            addCandidate(Path.Combine(rawLocation, executableName));
                        }
                    }
                }
                catch
                {
                    // Registry access is only an optional discovery source.
                }
            }
        }
    }

    private static void AddCandidatesFromRunningProcesses(
        IReadOnlyList<string> executableNames,
        Action<string?> addCandidate)
    {
        foreach (var processName in executableNames.Select(Path.GetFileNameWithoutExtension).Distinct(
            StringComparer.OrdinalIgnoreCase))
        {
            foreach (var process in System.Diagnostics.Process.GetProcessesByName(processName))
            {
                using (process)
                {
                    try
                    {
                        addCandidate(process.MainModule?.FileName);
                    }
                    catch
                    {
                        // Some processes deny MainModule access; continue with
                        // registry and conventional installation locations.
                    }
                }
            }
        }
    }

    private void PhotoSelectionStateChanged(object? sender, EventArgs e)
    {
        if (_photosPage == null) return;
        _photosPage.SaveSelectedPhotos.IsEnabled =
            !_photoSaveInProgress && _photosPage.GetSelectedPhotos().Count > 0;
    }

    private void SelectPhotosButton_Click(object sender, RoutedEventArgs e)
    {
        _photosPage?.EnterPhotoSelectionMode();
    }

    private void CancelPhotoSelectionButton_Click(object sender, RoutedEventArgs e)
    {
        _photosPage?.ExitPhotoSelectionMode();
    }

    private async void SaveSelectedPhotosButton_Click(object sender, RoutedEventArgs e)
    {
        if (_photosPage == null || _photoSaveInProgress) return;

        var photos = _photosPage.GetSelectedPhotos();
        if (photos.Count == 0) return;

        _photoSaveInProgress = true;
        _photosPage.SaveSelectedPhotos.IsEnabled = false;
        try
        {
            await SaveSelectedPhotosAsync(_photosPage, photos);
        }
        finally
        {
            _photoSaveInProgress = false;
            PhotoSelectionStateChanged(this, EventArgs.Empty);
        }
    }

    private async Task SaveSelectedPhotosAsync(
        PhotosPage page,
        IReadOnlyList<RemotePhotoItem> photos)
    {
        if (GetConnectedConnection() == null)
        {
            await ShowDialogAsync("无法保存", "设备会话已断开，请重新连接手机。", false);
            return;
        }

        var completed = 0;
        var failures = new List<string>();
        for (var index = 0; index < photos.Count; index++)
        {
            var photo = photos[index];
            try
            {
                StatusText.Text = $"正在保存图片 {index + 1}/{photos.Count}…";
                var entry = ToRemotePhotoFileEntry(photo);
                await ReceiveRemoteFileAsync(entry, StatusText.Text);
                completed++;
            }
            catch (Exception exception)
            {
                failures.Add($"{photo.Name}：{exception.Message}");
            }
        }

        page.ExitPhotoSelectionMode();
        var destination = _receiveDirectory;
        StatusText.Text = failures.Count == 0
            ? $"已保存 {completed} 张图片到 {destination}"
            : $"已保存 {completed} 张图片，{failures.Count} 张失败";

        if (failures.Count > 0)
        {
            await ShowDialogAsync(
                "部分图片保存失败",
                string.Join("\n", failures.Take(6)),
                false);
        }
    }

    private static RemoteFileEntry ToRemotePhotoFileEntry(RemotePhotoItem photo)
    {
        var extension = Path.GetExtension(photo.Name).ToLowerInvariant();
        var mimeType = extension switch
        {
            ".png" => "image/png",
            ".gif" => "image/gif",
            ".webp" => "image/webp",
            ".heic" or ".heif" => "image/heic",
            ".bmp" => "image/bmp",
            ".tif" or ".tiff" => "image/tiff",
            _ => "image/jpeg"
        };
        return new RemoteFileEntry
        {
            Id = photo.Id,
            Name = string.IsNullOrWhiteSpace(photo.Name) ? "手机图片.jpg" : photo.Name,
            Uri = photo.Uri,
            SizeBytes = photo.SizeBytes,
            ModifiedAt = photo.TakenAt,
            MimeType = mimeType,
            Category = "images",
            SourceDeviceId = photo.SourceDeviceId
        };
    }

    private async Task OpenRemotePhotoWithDefaultAppAsync(RemotePhotoItem photo)
    {
        var extension = Path.GetExtension(photo.Name).ToLowerInvariant();
        if (extension is not (".jpg" or ".jpeg" or ".jpe" or ".jfif" or ".png" or ".webp" or ".gif" or
            ".heic" or ".heif" or ".avif" or ".bmp" or ".dib" or ".tif" or ".tiff" or ".ico" or ".dng" or ".jxl" or ".jxr" or ".wdp"))
        {
            throw new InvalidOperationException("此照片的文件扩展名无法用于 Windows 图片预览。");
        }

        var entry = new RemoteFileEntry
        {
            Id = photo.Id,
            Name = Path.GetFileName(photo.Name),
            Uri = photo.Uri,
            SizeBytes = photo.SizeBytes,
            ModifiedAt = photo.TakenAt,
            MimeType = extension is ".jpg" or ".jpeg" or ".jpe" or ".jfif" ? "image/jpeg" : $"image/{extension[1..]}"
        };
        var connection = !string.IsNullOrWhiteSpace(photo.SourceDeviceId)
            ? _sessionManager.ConnectionForDevice(photo.SourceDeviceId)
            : SelectedWorkspaceConnection();
        if (connection?.IsSessionReady != true || string.IsNullOrEmpty(connection.RemoteDeviceId))
            throw new InvalidOperationException("照片所属手机已经断开，请重新连接该手机。");
        entry.SourceDeviceId = connection.RemoteDeviceId;

        var receivedPath = await ReceiveRemotePreviewFileAsync(entry, "正在读取图片预览…", readPhotoDirectly: true);
        if (!string.Equals(Path.GetExtension(receivedPath), extension, StringComparison.OrdinalIgnoreCase))
            throw new IOException("收到的文件类型与所选照片不一致。");

        App.LogLifecycle("album-photo-launch-begin");
        try
        {
            var file = await StorageFile.GetFileFromPathAsync(receivedPath);
            if (await Launcher.LaunchFileAsync(file))
            {
                App.LogLifecycle("album-photo-launch-complete method=launcher");
                return;
            }
        }
        catch (Exception exception)
        {
            App.LogLifecycle($"album-photo-launch-fallback type={exception.GetType().Name}");
        }

        using var process = System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo
        {
            FileName = receivedPath,
            UseShellExecute = true
        });
        App.LogLifecycle("album-photo-launch-complete method=shell");
    }

    private void ConfigureFeaturePage(FeaturePage page)
    {
        if (!_configuredPages.Add(page)) return;
        if (page.PrimaryActionButton?.Content?.ToString() == "选择文件并发送")
        {
            page.PrimaryActionButton.Click += BtnFiles_Click;
        }
        if (page.SecondaryActionButton?.Content?.ToString() == "发送文字或链接")
        {
            page.SecondaryActionButton.Click += BtnQuickTransfer_Click;
        }
    }

    private void AppNavigation_Loaded(object sender, RoutedEventArgs e)
    {
        if (_windowXamlRoot == null && PageRoot.XamlRoot is { } root)
        {
            _windowXamlRoot = root;
            root.Changed += IntegratedTitleBar_RootChanged;
        }
        UpdatePaneResizeHandle();
    }

    private void PageRoot_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateIntegratedTitleBar();

    private void PageRoot_ActualThemeChanged(FrameworkElement sender, object args)
    {
        ApplyAppWindowTitleBarTheme(LoadWindowTheme());
        // Home device cards are constructed in code; refresh their M3 theme
        // resources when light/dark or dynamic accent colors change.
        _homeDeviceCardsFingerprint = string.Empty;
        if (_homePage != null && _sessionManager != null)
            DispatcherQueue.TryEnqueue(RefreshWorkspaceSelectorAndCards);
    }

    private void IntegratedTitleBar_PaletteChanged() => ApplyAppWindowTitleBarTheme(LoadWindowTheme());

    private void IntegratedTitleBar_RootChanged(XamlRoot sender, XamlRootChangedEventArgs args) =>
        UpdateIntegratedTitleBar();

    private void IntegratedTitleBar_WindowChanged(AppWindow sender, AppWindowChangedEventArgs args)
    {
        if (args.DidSizeChange || args.DidPresenterChange) UpdateIntegratedTitleBar();
    }

    private void UpdateIntegratedTitleBar()
    {
        if (_appWindow?.TitleBar is not { } titleBar || _titleBarInput == null ||
            PageRoot.XamlRoot is not { } root || PageRoot.ActualWidth <= 0) return;

        var scale = root.RasterizationScale;
        var height = Math.Max(titleBar.Height / scale, 32);
        var leftInset = titleBar.LeftInset / scale;
        var rightInset = titleBar.RightInset / scale;
        AppNavigation.Margin = new Thickness(leftInset, 0, 0, 0);
        WorkspaceSurface.Margin = new Thickness(0, height + 4, 8, 8);
        Canvas.SetLeft(PaneResizeHandle, leftInset + Math.Max(0, AppNavigation.OpenPaneLength - 4));

        // Only empty top space is caption input; the menu and resize handle stay client input.
        var paneEdge = leftInset + (AppNavigation.IsPaneOpen
            ? AppNavigation.OpenPaneLength : AppNavigation.CompactPaneLength);
        var rightEdge = Math.Max(leftInset, PageRoot.ActualWidth - rightInset);
        var menuEdge = leftInset + AppNavigation.CompactPaneLength;
        var regions = new List<RectInt32>(2);
        AddRegion(menuEdge, Math.Min(paneEdge - 8, rightEdge));
        AddRegion(Math.Max(menuEdge, paneEdge + 8), rightEdge);
        System.Diagnostics.Debug.Assert(regions.All(region => region.Width > 0 && region.Height > 0 &&
            region.X >= menuEdge * scale && region.X + region.Width <= rightEdge * scale));
        _titleBarInput.SetRegionRects(NonClientRegionKind.Caption, regions.ToArray());

        void AddRegion(double left, double right)
        {
            if (right <= left) return;
            var x = (int)Math.Ceiling(left * scale);
            var width = (int)Math.Floor(right * scale) - x;
            if (width > 0) regions.Add(new RectInt32(x, 0, width, (int)Math.Ceiling(height * scale)));
        }
    }

    private void AppNavigation_PaneStateChanged(NavigationView sender, object args) => UpdatePaneResizeHandle();

    private void AppNavigation_DisplayModeChanged(NavigationView sender, NavigationViewDisplayModeChangedEventArgs args) =>
        UpdatePaneResizeHandle();

    private void PaneResizeCanvas_SizeChanged(object sender, SizeChangedEventArgs e) => UpdatePaneResizeHandle();

    private void UpdatePaneResizeHandle()
    {
        UpdateWorkspaceDeviceFooterLayout();
        PaneResizeHandle.Value = AppNavigation.OpenPaneLength;
        PaneResizeHandle.Height = PaneResizeCanvas.ActualHeight;
        var canResize = AppNavigation.IsPaneOpen && AppNavigation.DisplayMode == NavigationViewDisplayMode.Expanded;
        // A drawer transition must retire its resize target before PaneClosed fires.
        PaneResizeCanvas.Visibility = canResize ? Visibility.Visible : Visibility.Collapsed;
        PaneResizeCanvas.IsHitTestVisible = canResize;
        PaneResizeHandle.IsHitTestVisible = canResize;
        PaneResizeHandle.Visibility = canResize ? Visibility.Visible : Visibility.Collapsed;
        Canvas.SetLeft(PaneResizeHandle, Math.Max(0, AppNavigation.OpenPaneLength - 4));
        Canvas.SetTop(PaneResizeHandle, 0);
        UpdateIntegratedTitleBar();
    }

    private void PaneResizeHandle_PointerPressed(object sender, PointerRoutedEventArgs e)
    {
        var point = e.GetCurrentPoint(PaneResizeCanvas);
        if (!point.Properties.IsLeftButtonPressed) return;
        PaneResizeHandle.Focus(FocusState.Pointer);
        _resizingPane = true;
        _resizePointerId = point.PointerId;
        PaneResizeHandle.CapturePointer(e.Pointer);
        e.Handled = true;
    }

    private void PaneResizeHandle_PointerMoved(object sender, PointerRoutedEventArgs e)
    {
        var point = e.GetCurrentPoint(PaneResizeCanvas);
        if (!_resizingPane || point.PointerId != _resizePointerId) return;

        SetPaneWidth(point.Position.X - AppNavigation.Margin.Left);
        UpdatePaneResizeHandle();
        e.Handled = true;
    }

    private void PaneResizeHandle_PointerReleased(object sender, PointerRoutedEventArgs e)
    {
        if (_resizingPane && e.GetCurrentPoint(PaneResizeCanvas).PointerId == _resizePointerId)
        {
            _resizingPane = false;
            PaneResizeHandle.ReleasePointerCapture(e.Pointer);
            e.Handled = true;
        }
    }

    private void PaneResizeHandle_PointerCaptureLost(object sender, PointerRoutedEventArgs e)
    {
        _resizingPane = false;
    }

    private void SetPaneWidth(double width)
    {
        AppNavigation.OpenPaneLength = Math.Clamp(width, 200, 420);
    }

    private void PaneResizeHandle_ValueChanged(object sender, RangeBaseValueChangedEventArgs e)
    {
        if (AppNavigation == null || PaneResizeCanvas == null) return;
        SetPaneWidth(e.NewValue);
        UpdatePaneResizeHandle();
    }

    private static double LoadPaneWidth()
    {
        try
        {
            if (ApplicationData.Current.LocalSettings.Values["PaneWidth"] is double value)
            {
                return Math.Clamp(value, 200, 420);
            }
            if (ApplicationData.Current.LocalSettings.Values["PaneWidth"] is int integer)
            {
                return Math.Clamp(integer, 200, 420);
            }
        }
        catch
        {
            // Use the native default when local settings are unavailable.
        }
        return 248;
    }

    private void ConfigureAppWindow()
    {
        try
        {
            var hwnd = WindowNative.GetWindowHandle(this);
            ConfigureWindowIcon(hwnd);
            InitializeNativeFileDrop(hwnd);
            var windowId = Win32Interop.GetWindowIdFromWindow(hwnd);
            _appWindow = AppWindow.GetFromWindowId(windowId);
            ConfigureAppWindowIcons(_appWindow);
            ApplyDefaultWindowSize(_appWindow, windowId);
            _appWindow.Closing += AppWindow_Closing;
        }
        catch
        {
            // Unpackaged test hosts may not expose an AppWindow until activation.
        }
    }

    private void ConfigureAppWindowIcons(AppWindow appWindow)
    {
        var iconPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app_icon.ico");
        if (!File.Exists(iconPath)) return;

        TaskbarIdentity.SetWindowProperties(WindowNative.GetWindowHandle(this), iconPath);

        // Prefer the packaged ICO path for both the title bar and taskbar.
        // Passing a HICON-derived IconId first can succeed at the API level
        // but still leave an unpackaged AUMID taskbar button on the generic
        // Windows placeholder icon. The ICO contains the full size set the
        // shell needs for taskbar, preview and high-DPI surfaces.
        try { appWindow.SetIcon(iconPath); }
        catch
        {
            // Fall back to the native handle below for older runtimes.
        }

        try
        {
            appWindow.SetTaskbarIcon(iconPath);
            return;
        }
        catch
        {
            // Fall back to the native handle below for older runtimes.
        }

        if (_windowIconSmall != IntPtr.Zero)
        {
            try
            {
                var iconId = Win32Interop.GetIconIdFromIcon(_windowIconSmall);
                appWindow.SetIcon(iconId);
                appWindow.SetTaskbarIcon(iconId);
                return;
            }
            catch
            {
                // Fall back to the documented .ico path for older runtimes.
            }
        }

        // The native WM_SETICON path remains available for unpackaged hosts;
        // the embedded EXE icon is the final fallback if all AppWindow calls
        // are unavailable.
    }

    private void ConfigureWindowIcon(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero) return;

        var iconPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app_icon.ico");
        if (!File.Exists(iconPath)) return;

        var large = LoadImage(
            IntPtr.Zero,
            iconPath,
            ImageIcon,
            32,
            32,
            LrLoadFromFile | LrDefaultSize);
        var small = LoadImage(
            IntPtr.Zero,
            iconPath,
            ImageIcon,
            16,
            16,
            LrLoadFromFile | LrDefaultSize);

        _windowIconClassWindowHandle = hwnd;

        if (large != IntPtr.Zero)
        {
            _previousClassIconLarge = SetClassLongPtr(hwnd, GclpHicon, large);
            _classIconLargeApplied = true;
            SendMessage(hwnd, WmSetIcon, IconBig, large);
            _windowIconLarge = large;
        }
        if (small != IntPtr.Zero)
        {
            _previousClassIconSmall = SetClassLongPtr(hwnd, GclpHiconSm, small);
            _classIconSmallApplied = true;
            SendMessage(hwnd, WmSetIcon, IconSmall, small);
            _windowIconSmall = small;
        }
    }

    private void ReleaseWindowIcons()
    {
        if (_windowIconClassWindowHandle != IntPtr.Zero)
        {
            if (_classIconLargeApplied)
            {
                SetClassLongPtr(_windowIconClassWindowHandle, GclpHicon, _previousClassIconLarge);
                _classIconLargeApplied = false;
            }
            if (_classIconSmallApplied)
            {
                SetClassLongPtr(_windowIconClassWindowHandle, GclpHiconSm, _previousClassIconSmall);
                _classIconSmallApplied = false;
            }
            _windowIconClassWindowHandle = IntPtr.Zero;
        }

        if (_windowIconLarge != IntPtr.Zero)
        {
            DestroyIcon(_windowIconLarge);
            _windowIconLarge = IntPtr.Zero;
        }
        if (_windowIconSmall != IntPtr.Zero)
        {
            DestroyIcon(_windowIconSmall);
            _windowIconSmall = IntPtr.Zero;
        }
    }

    private void InitializeNativeFileDrop(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero || _nativeDropWindowHandle != IntPtr.Zero) return;

        _nativeDropWindowHandle = hwnd;
        DragAcceptFiles(hwnd, true);
        _windowProcDelegate = NativeWindowProc;
        var replacement = Marshal.GetFunctionPointerForDelegate(_windowProcDelegate);
        _originalWindowProc = SetWindowLongPtr(hwnd, GwlpWndProc, replacement);
        if (_originalWindowProc == IntPtr.Zero)
        {
            DragAcceptFiles(hwnd, false);
            _nativeDropWindowHandle = IntPtr.Zero;
            _windowProcDelegate = null;
            return;
        }

        _nativeDragPoller = DispatcherQueue.CreateTimer();
        _nativeDragPoller.Interval = TimeSpan.FromMilliseconds(32);
        _nativeDragPoller.Tick += NativeDragPoller_Tick;
        _nativeDragPoller.Start();
    }

    private IntPtr NativeWindowProc(
        IntPtr hWnd,
        uint message,
        IntPtr wParam,
        IntPtr lParam)
    {
        if (message == WmQueryEndSession)
        {
            AdbProcessGate.Shared.SessionEnding = true;
            App.LogLifecycle("session-query-end");
            _bleRecovery?.Cancellation.Cancel();
            // Stop the persistent server before Windows starts tearing down
            // networking. This does not launch adb.exe or affect port 5037.
            AdbProcessGate.TryStopPrivateServer();
            return new IntPtr(1);
        }
        if (message == WmEndSession)
        {
            bool ending = wParam != IntPtr.Zero;
            AdbProcessGate.Shared.SessionEnding = ending;
            App.LogLifecycle($"session-end confirmed={ending}");
            if (ending)
            {
                _allowClose = true;
                _bleRecovery?.Cancellation.Cancel();
                StopAdbWork();
                AdbProcessGate.TryStopPrivateServer();
            }
            else
            {
                _wirelessAdbConnectionManager?.NotifyNetworkChanged();
            }
            return IntPtr.Zero;
        }

        if (message == WmNcLButtonDown)
        {
            _nativeWindowMoveActive = true;
            _nativeExternalDragCandidateSince = default;
            DispatcherQueue.TryEnqueue(HideNativeDragFeedback);
        }
        else if (message == WmNcLButtonUp)
        {
            _nativeWindowMoveActive = false;
            _nativeExternalDragCandidateSince = default;
            HideInternalRemoteDragCancelZone();
            DispatcherQueue.TryEnqueue(HideNativeDragFeedback);
        }

        if (message == WmDropFiles)
        {
            var pointAvailable = DragQueryPoint(wParam, out var point);
            var paths = ReadNativeDropFiles(wParam);
            DragFinish(wParam);
            if (paths.Count > 0)
            {
                DispatcherQueue.TryEnqueue(() =>
                    HandleNativeFileDrop(paths, pointAvailable ? point : new NativePoint()));
            }
            return IntPtr.Zero;
        }

        return _originalWindowProc == IntPtr.Zero
            ? IntPtr.Zero
            : CallWindowProc(_originalWindowProc, hWnd, message, wParam, lParam);
    }

    private void NativeDragPoller_Tick(Microsoft.UI.Dispatching.DispatcherQueueTimer sender, object args)
    {
        var leftButtonDown = (GetAsyncKeyState(VkLButton) & 0x8000) != 0;
        if (!leftButtonDown)
        {
            // PointerReleased/WM_NCLBUTTONUP can occur outside our HWND. The
            // physical button state is the final authority for ending every
            // local drag gesture.
            _nativeWindowMoveActive = false;
            _localPointerGestureActive = false;
            _nativeExternalDragCandidateSince = default;
            HideInternalRemoteDragCancelZone();
            if (_nativeExternalDragActive)
            {
                _nativeExternalDragActive = false;
                HideNativeDragFeedback();
            }
            return;
        }

        if (_nativeWindowMoveActive ||
            ContentFrame.Content is FileManagementPage { IsSourceTabDragActive: true } ||
            _localPointerGestureActive ||
            _nativeInternalRemoteDragActive ||
            IsExternalWindowMoveOrResizeActive())
        {
            _nativeExternalDragCandidateSince = default;
            if (_nativeExternalDragActive)
            {
                _nativeExternalDragActive = false;
                HideNativeDragFeedback();
            }
            return;
        }

        if (!GetCursorPos(out var screenPoint) ||
            !GetWindowRect(_nativeDropWindowHandle, out var windowRect))
        {
            return;
        }

        var insideWindow = screenPoint.X >= windowRect.Left &&
            screenPoint.X < windowRect.Right &&
            screenPoint.Y >= windowRect.Top &&
            screenPoint.Y < windowRect.Bottom;
        if (!insideWindow)
        {
            _nativeExternalDragCandidateSince = default;
            if (_nativeExternalDragActive)
            {
                _nativeExternalDragActive = false;
                HideNativeDragFeedback();
            }
            return;
        }

        // Explorer drags do not send a button-down message to the target
        // window. A short hold filters ordinary cross-window clicks while
        // still giving the user a live destination preview before release.
        _nativeExternalDragCandidateSince = _nativeExternalDragCandidateSince == default
            ? DateTime.UtcNow
            : _nativeExternalDragCandidateSince;
        if (DateTime.UtcNow - _nativeExternalDragCandidateSince < TimeSpan.FromMilliseconds(120))
        {
            return;
        }

        if (!ScreenToClient(_nativeDropWindowHandle, ref screenPoint)) return;
        _nativeExternalDragActive = true;
        HandleNativeDragOver(screenPoint);
    }

    private static bool IsExternalWindowMoveOrResizeActive()
    {
        var foregroundWindow = GetForegroundWindow();
        if (foregroundWindow == IntPtr.Zero) return false;

        var foregroundThread = GetWindowThreadProcessId(foregroundWindow, out _);
        if (foregroundThread == 0) return false;

        var guiThreadInfo = new NativeGuiThreadInfo
        {
            Size = (uint)Marshal.SizeOf<NativeGuiThreadInfo>(),
        };
        return GetGUIThreadInfo(foregroundThread, ref guiThreadInfo) &&
            (guiThreadInfo.Flags & GuiInMoveSize) != 0;
    }

    private void HandleNativeDragOver(NativePoint point)
    {
        if (ContentFrame.Content is FileManagementPage { IsSourceTabDragActive: true })
        {
            HideNativeDragFeedback();
            return;
        }
        if ((GetAsyncKeyState(VkLButton) & 0x8000) == 0) return;

        if (!_nativeInternalRemoteDragActive && IsNavigationPanePoint(point))
        {
            HideNativeDragFeedback();
            return;
        }

        if (ContentFrame.Content is PhotosPage photos)
        {
            var scale = photos.XamlRoot?.RasterizationScale ?? 1;
            var windowPoint = new Point(point.X / scale, point.Y / scale);
            try
            {
                var pagePoint = PageRoot.TransformToVisual(photos).TransformPoint(windowPoint);
                if (!photos.UpdateExternalDragPreview(pagePoint))
                {
                    photos.ClearExternalDragPreview();
                }
            }
            catch
            {
                photos.ClearExternalDragPreview();
            }
        }
        else if (ContentFrame.Content is FileManagementPage files)
        {
            var scale = files.XamlRoot?.RasterizationScale ?? 1;
            var windowPoint = new Point(point.X / scale, point.Y / scale);
            try
            {
                var pagePoint = PageRoot.TransformToVisual(files).TransformPoint(windowPoint);
                if (!files.UpdateExternalDragPreview(pagePoint))
                {
                    files.ClearExternalDragPreview();
                }
            }
            catch
            {
                files.ClearExternalDragPreview();
            }
        }
    }

    private void HideNativeDragFeedback()
    {
        if (ContentFrame.Content is PhotosPage photos)
        {
            photos.ClearExternalDragPreview();
        }
        else if (ContentFrame.Content is FileManagementPage files)
        {
            files.ClearExternalDragPreview();
        }
    }

    private static IReadOnlyList<string> ReadNativeDropFiles(IntPtr hDrop)
    {
        const uint allFiles = 0xFFFFFFFF;
        var count = DragQueryFile(hDrop, allFiles, null, 0);
        if (count == 0) return Array.Empty<string>();

        var paths = new List<string>((int)count);
        for (uint index = 0; index < count; index++)
        {
            var length = DragQueryFile(hDrop, index, null, 0);
            if (length == 0) continue;
            var buffer = new StringBuilder((int)length + 1);
            DragQueryFile(hDrop, index, buffer, (uint)buffer.Capacity);
            var path = buffer.ToString();
            if (File.Exists(path)) paths.Add(path);
        }

        return paths
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToArray();
    }

    private void HandleNativeFileDrop(
        IReadOnlyList<string> paths,
        NativePoint point)
    {
        if (ContentFrame.Content is FileManagementPage { IsSourceTabDragActive: true }) return;
        if (paths.Count == 0) return;

        // The navigation pane is deliberately not a file drop target. This
        // guard covers the WM_DROPFILES fallback used when Explorer cannot
        // participate in the WinUI drag event, so sidebar drops never start a
        // transfer or report a misleading success message.
        if (!_nativeInternalRemoteDragActive && IsNavigationPanePoint(point))
        {
            HideNativeDragFeedback();
            return;
        }

        var destination = string.Empty;
        if (ContentFrame.Content is FileManagementPage webDavPage && !webDavPage.IsPhoneSelected)
        {
            _ = webDavPage.UploadNativeDropAsync(paths);
            return;
        }
        if (ContentFrame.Content is PhotosPage photos)
        {
            var scale = photos.XamlRoot?.RasterizationScale ?? 1;
            var windowPoint = new Point(point.X / scale, point.Y / scale);
            try
            {
                var pagePoint = PageRoot.TransformToVisual(photos).TransformPoint(windowPoint);
                destination = photos.ResolveExternalDropDestination(pagePoint);
            }
            catch
            {
                // Navigation can replace the page between WM_DROPFILES and
                // the dispatcher callback. Keep the generic Pictures target
                // instead of losing the drop completely.
                destination = "Pictures";
            }
            photos.ShowExternalDropFeedback(destination);
        }
        else if (ContentFrame.Content is FileManagementPage files)
        {
            var scale = files.XamlRoot?.RasterizationScale ?? 1;
            var windowPoint = new Point(point.X / scale, point.Y / scale);
            try
            {
                var pagePoint = PageRoot.TransformToVisual(files).TransformPoint(windowPoint);
                destination = files.ResolveExternalDropDestination(pagePoint);
            }
            catch
            {
                destination = string.Empty;
            }
            files.ShowExternalDropFeedback(destination);
        }

        // This is the Win32 shell-drop fallback for desktop/Explorer drags.
        // It uses the same transfer pipeline as the XAML Drop event.
        ComputerFilesDropped(
            this,
            new ComputerFilesDroppedEventArgs(paths, destination, ContentFrame.Content switch
            {
                FileManagementPage filePage => filePage.SelectedPhoneDeviceId,
                PhotosPage albumPage => albumPage.AlbumDeviceId,
                _ => null
            }));
    }

    private bool IsNavigationPanePoint(NativePoint point)
    {
        var scale = PageRoot.XamlRoot?.RasterizationScale ?? 1;
        return IsNavigationPanePoint(point.X / scale);
    }

    private bool IsNavigationPanePoint(double xDip)
    {
        if (xDip < 0) return false;
        var paneWidth = AppNavigation.IsPaneOpen
            ? AppNavigation.OpenPaneLength
            : AppNavigation.CompactPaneLength;
        return xDip < paneWidth;
    }

    private void UninitializeNativeFileDrop()
    {
        if (_nativeDropWindowHandle == IntPtr.Zero) return;

        if (_nativeDragPoller != null)
        {
            _nativeDragPoller.Stop();
            _nativeDragPoller.Tick -= NativeDragPoller_Tick;
            _nativeDragPoller = null;
        }

        if (_originalWindowProc != IntPtr.Zero)
        {
            SetWindowLongPtr(
                _nativeDropWindowHandle,
                GwlpWndProc,
                _originalWindowProc);
        }
        DragAcceptFiles(_nativeDropWindowHandle, false);
        _nativeDropWindowHandle = IntPtr.Zero;
        _originalWindowProc = IntPtr.Zero;
        _windowProcDelegate = null;
    }

    private static void ApplyDefaultWindowSize(AppWindow appWindow, WindowId windowId)
    {
        try
        {
            var displayArea = DisplayArea.GetFromWindowId(windowId, DisplayAreaFallback.Nearest);
            var workArea = displayArea.WorkArea;
            double scale = Math.Min(
                1,
                Math.Min(
                    (double)workArea.Width / DefaultWindowWidth,
                    (double)workArea.Height / DefaultWindowHeight));
            int width = Math.Max(1, (int)Math.Round(DefaultWindowWidth * scale));
            int height = Math.Max(1, (int)Math.Round(DefaultWindowHeight * scale));

            appWindow.Resize(new SizeInt32(width, height));
            appWindow.Move(new PointInt32(
                workArea.X + Math.Max(0, (workArea.Width - width) / 2),
                workArea.Y + Math.Max(0, (workArea.Height - height) / 2)));
        }
        catch
        {
            // Keep the platform-provided size when the window is not attached to
            // a display yet (for example, in an unpackaged test host).
        }
    }

    private void AppWindow_Closing(AppWindow sender, AppWindowClosingEventArgs args)
    {
        if (_allowClose)
        {
            App.LogLifecycle("window-close-explicit");
            return;
        }

        if (!_minimizeToTray)
        {
            App.LogLifecycle("window-close-setting-allows-exit");
            return;
        }

        args.Cancel = true;
        sender.Hide();
        App.LogLifecycle("window-close-hidden-to-tray");
        if (_showTrayBackgroundNotice)
        {
            _trayManager.ShowNotification("Hinge", "应用仍在后台运行，可从系统托盘恢复或退出。");
        }
    }

    private static string DefaultReceiveDirectory() => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
        "Downloads",
        "Hinge");

    private static string LoadReceiveDirectory()
    {
        if (TryNormalizeReceiveDirectory(
                ReadUserSetting(ReceiveDirectorySettingName) as string,
                out var registryDirectory))
        {
            return registryDirectory;
        }

        try
        {
            if (ApplicationData.Current.LocalSettings.Values[ReceiveDirectorySettingName] is string localDirectory &&
                TryNormalizeReceiveDirectory(localDirectory, out var normalizedDirectory))
            {
                SaveReceiveDirectory(normalizedDirectory);
                return normalizedDirectory;
            }
        }
        catch
        {
            // Fall back to the stable default when LocalSettings is unavailable.
        }

        return DefaultReceiveDirectory();
    }

    private static bool TryNormalizeReceiveDirectory(string? value, out string directory)
    {
        directory = string.Empty;
        if (string.IsNullOrWhiteSpace(value)) return false;

        try
        {
            var fullPath = Path.GetFullPath(value.Trim());
            if (!Path.IsPathRooted(fullPath)) return false;

            var root = Path.GetPathRoot(fullPath);
            directory = string.Equals(fullPath, root, StringComparison.OrdinalIgnoreCase)
                ? root ?? fullPath
                : fullPath.TrimEnd(
                    Path.DirectorySeparatorChar,
                    Path.AltDirectorySeparatorChar);
            return true;
        }
        catch (ArgumentException)
        {
            return false;
        }
        catch (NotSupportedException)
        {
            return false;
        }
    }

    private static void SaveReceiveDirectory(string directory)
    {
        try
        {
            ApplicationData.Current.LocalSettings.Values[ReceiveDirectorySettingName] = directory;
        }
        catch
        {
            // The registry copy below is the durable fallback for unpackaged
            // EXE updates and for environments without ApplicationData.
        }
        WriteUserSetting(ReceiveDirectorySettingName, directory);
    }

    private static string LoadPairingCode()
    {
        try
        {
            if (ReadUserSetting(PairingCodeSettingName) is string registryCode)
            {
                var normalized = PairingManager.NormalizePairingCode(registryCode);
                if (normalized.Length > 0) return normalized;
            }

            if (ApplicationData.Current.LocalSettings.Values[PairingCodeSettingName] is string localCode)
            {
                var normalized = PairingManager.NormalizePairingCode(localCode);
                if (normalized.Length > 0)
                {
                    WriteUserSetting(PairingCodeSettingName, normalized);
                    return normalized;
                }
            }
        }
        catch
        {
            // Keep pairing optional if the settings store is unavailable.
        }
        return string.Empty;
    }

    private static void SavePairingCode(string? code)
    {
        var normalized = PairingManager.NormalizePairingCode(code);
        try
        {
            if (normalized.Length == 0)
            {
                ApplicationData.Current.LocalSettings.Values.Remove(PairingCodeSettingName);
            }
            else
            {
                ApplicationData.Current.LocalSettings.Values[PairingCodeSettingName] = normalized;
            }
        }
        catch
        {
            // The registry fallback below keeps the setting available in the
            // unpackaged desktop build when LocalSettings is unavailable.
        }

        WriteUserSetting(PairingCodeSettingName, normalized.Length == 0 ? null : normalized);
    }

    private static CloudRelaySettings LoadCloudRelaySettings()
    {
        bool enabled = ReadUserSetting(CloudRelayEnabledSettingName) is int enabledValue && enabledValue != 0;
        string endpoint = ReadUserSetting(CloudRelayEndpointSettingName) as string ?? string.Empty;
        string deviceToken = ReadUserSetting(CloudRelayDeviceTokenSettingName) as string ?? string.Empty;
        string encryptionKey = ReadUserSetting(CloudRelayEncryptionKeySettingName) as string ?? string.Empty;
        return new CloudRelaySettings
        {
            Enabled = enabled,
            Endpoint = endpoint.Trim(),
            DeviceToken = deviceToken.Trim(),
            RelayEncryptionKey = encryptionKey.Trim()
        };
    }

    private static bool LoadRemoteInputEnabled() =>
        ReadUserSetting(RemoteInputEnabledSettingName) is int enabled && enabled != 0;

    private static bool LoadRemoteInputEncryptionRequired() =>
        ReadUserSetting(RemoteInputEncryptionRequiredSettingName) is int required && required != 0;

    private static void SaveCloudRelaySettings(CloudRelaySettings settings)
    {
        // Invalidate the credential first. A partial write cannot bind an old token to a new URL.
        using var key = Registry.CurrentUser.CreateSubKey(UserSettingsRegistryPath, writable: true)
            ?? throw new IOException("无法保存 Cloud Relay 配置。");
        key.DeleteValue(CloudRelayDeviceTokenSettingName, throwOnMissingValue: false);
        key.SetValue(CloudRelayEndpointSettingName, settings.Endpoint.Trim());
        key.SetValue(CloudRelayEncryptionKeySettingName, settings.RelayEncryptionKey.Trim());
        key.SetValue(CloudRelayEnabledSettingName, settings.Enabled ? 1 : 0);
        if (settings.DeviceToken.Length > 0)
            key.SetValue(CloudRelayDeviceTokenSettingName, settings.DeviceToken.Trim());
    }

    private static string LoadWindowTheme()
    {
        try
        {
            if (ReadUserSetting("WindowTheme") is string registryTheme &&
                registryTheme is "system" or "light" or "dark")
            {
                return registryTheme;
            }
            if (ApplicationData.Current.LocalSettings.Values["WindowTheme"] is string theme &&
                theme is "system" or "light" or "dark")
            {
                WriteUserSetting("WindowTheme", theme);
                return theme;
            }
        }
        catch { }
        return "system";
    }

    private static void SaveWindowTheme(string theme)
    {
        try { ApplicationData.Current.LocalSettings.Values["WindowTheme"] = theme; }
        catch { }
        WriteUserSetting("WindowTheme", theme);
    }

    private static string LoadWindowPalette()
    {
        try
        {
            if (ApplicationData.Current.LocalSettings.Values["WindowPalette"] is string palette)
                return ThemeBrushes.NormalizePaletteName(palette);
        }
        catch { }
        return "sage";
    }

    private static void SaveWindowPalette(string palette)
    {
        try { ApplicationData.Current.LocalSettings.Values["WindowPalette"] = palette; }
        catch { }
    }

    private void ApplyWindowTheme(string theme)
    {
        PageRoot.RequestedTheme = theme switch
        {
            "light" => ElementTheme.Light,
            "dark" => ElementTheme.Dark,
            _ => ElementTheme.Default
        };
        ApplyAppWindowTitleBarTheme(theme);
        _homePage?.ApplyThemePalette();
    }

    private void ApplyAppWindowTitleBarTheme(string theme)
    {
        if (_appWindow?.TitleBar is not { } titleBar) return;

        var foreground = ThemeBrushes.Color(PageRoot, "HingeM3OnSurfaceBrush");
        var inactiveForeground = ThemeBrushes.Color(PageRoot, "HingeM3OnSurfaceVariantBrush");
        var surface = ThemeBrushes.Color(PageRoot, "HingeM3SurfaceContainerBrush");
        var hoverBackground = CompositeState("HingeM3StateHoverBrush");
        var pressedBackground = CompositeState("HingeM3StatePressedBrush");

        titleBar.ButtonForegroundColor = foreground;
        titleBar.ButtonInactiveForegroundColor = inactiveForeground;
        titleBar.ButtonBackgroundColor = Colors.Transparent;
        titleBar.ButtonInactiveBackgroundColor = Colors.Transparent;
        titleBar.ButtonHoverForegroundColor = foreground;
        titleBar.ButtonHoverBackgroundColor = hoverBackground;
        titleBar.ButtonPressedForegroundColor = foreground;
        titleBar.ButtonPressedBackgroundColor = pressedBackground;

        // Native caption hover/pressed colors do not reliably blend their alpha channel.
        Windows.UI.Color CompositeState(string resourceKey)
        {
            var state = ThemeBrushes.Color(PageRoot, resourceKey);
            var opacity = ((SolidColorBrush)Application.Current.Resources[resourceKey]).Opacity * state.A / 255;
            byte Blend(byte channel, byte background) =>
                (byte)Math.Round(channel * opacity + background * (1 - opacity));
            return Windows.UI.Color.FromArgb(255,
                Blend(state.R, surface.R), Blend(state.G, surface.G), Blend(state.B, surface.B));
        }
    }

    private static int WindowThemeIndex(string theme) => theme switch
    {
        "light" => 1,
        "dark" => 2,
        _ => 0
    };

    private static string WindowThemeName(string theme) => theme switch
    {
        "light" => "浅色模式",
        "dark" => "深色模式",
        _ => "跟随系统"
    };

    private static string LoadWindowMaterial()
    {
        try
        {
            if (ReadUserSetting("WindowMaterial") is string registryMaterial &&
                registryMaterial is "mica" or "micaAlt" or "acrylic" or "acrylicThin")
            {
                return registryMaterial;
            }
            if (ApplicationData.Current.LocalSettings.Values["WindowMaterial"] is string material &&
                material is "mica" or "micaAlt" or "acrylic" or "acrylicThin")
            {
                WriteUserSetting("WindowMaterial", material);
                return material;
            }
        }
        catch { }
        return "mica";
    }

    private static void SaveWindowMaterial(string material)
    {
        try { ApplicationData.Current.LocalSettings.Values["WindowMaterial"] = material; }
        catch { }
        WriteUserSetting("WindowMaterial", material);
    }

    private static string WindowMaterialName(string material) => material switch
    {
        "micaAlt" => "MICA Alt · 层次云母",
        "acrylic" => "亚克力 · 磨砂玻璃",
        "acrylicThin" => "细亚克力 · 更透亮的磨砂",
        _ => "MICA · 柔和云母"
    };

    private void ApplyWindowMaterial(string material)
    {
        try
        {
            SystemBackdrop = material switch
            {
                "micaAlt" => new MicaBackdrop { Kind = Microsoft.UI.Composition.SystemBackdrops.MicaKind.BaseAlt },
                "acrylic" => new DesktopAcrylicBackdrop(),
                "acrylicThin" => new DesktopAcrylicBackdrop(),
                _ => new MicaBackdrop { Kind = Microsoft.UI.Composition.SystemBackdrops.MicaKind.Base }
            };
        }
        catch
        {
            SystemBackdrop = new MicaBackdrop();
        }
    }

    private static string? LoadWindowBackgroundPath()
    {
        try
        {
            if (ReadUserSetting("WindowBackgroundPath") is string registryPath &&
                !string.IsNullOrWhiteSpace(registryPath))
            {
                return registryPath;
            }
            if (ApplicationData.Current.LocalSettings.Values["WindowBackgroundPath"] is string localPath &&
                !string.IsNullOrWhiteSpace(localPath))
            {
                WriteUserSetting("WindowBackgroundPath", localPath);
                return localPath;
            }
            return null;
        }
        catch
        {
            return null;
        }
    }

    private static void SaveWindowBackgroundPath(string? path)
    {
        try
        {
            if (string.IsNullOrWhiteSpace(path))
            {
                ApplicationData.Current.LocalSettings.Values.Remove("WindowBackgroundPath");
            }
            else
            {
                ApplicationData.Current.LocalSettings.Values["WindowBackgroundPath"] = path;
            }
        }
        catch { }
        WriteUserSetting("WindowBackgroundPath", path);
    }

    private void ApplyBackgroundImage(string? path)
    {
        if (string.IsNullOrWhiteSpace(path) || !File.Exists(path))
        {
            WindowBackgroundImage.Source = null;
            WindowBackgroundImage.Visibility = Visibility.Collapsed;
            return;
        }

        try
        {
            WindowBackgroundImage.Source = new BitmapImage(new Uri(path));
            WindowBackgroundImage.Visibility = Visibility.Visible;
        }
        catch
        {
            WindowBackgroundImage.Source = null;
            WindowBackgroundImage.Visibility = Visibility.Collapsed;
        }
    }

    private static bool LoadMinimizeToTray()
    {
        try
        {
            if (ReadUserSetting("MinimizeToTray") is int registryValue)
            {
                return registryValue != 0;
            }
            if (ApplicationData.Current.LocalSettings.Values["MinimizeToTray"] is bool value)
            {
                WriteUserSetting("MinimizeToTray", value ? 1 : 0);
                return value;
            }
            // Hinge is designed to remain available for Explorer sends and
            // device reconnection. Package identity replacement can clear
            // LocalSettings during an update, so a missing value must not turn
            // a normal window close into an unexpected process exit.
            SaveMinimizeToTray(true);
            return true;
        }
        catch
        {
            return ReadUserSetting("MinimizeToTray") is not int registryValue || registryValue != 0;
        }
    }

    private static void SaveMinimizeToTray(bool value)
    {
        try { ApplicationData.Current.LocalSettings.Values["MinimizeToTray"] = value; }
        catch { }
        WriteUserSetting("MinimizeToTray", value ? 1 : 0);
    }

    private static bool LoadShowTrayBackgroundNotice()
    {
        try
        {
            if (ReadUserSetting(ShowTrayBackgroundNoticeSettingName) is int registryValue)
            {
                return registryValue != 0;
            }
            if (ApplicationData.Current.LocalSettings.Values[ShowTrayBackgroundNoticeSettingName] is bool value)
            {
                WriteUserSetting(ShowTrayBackgroundNoticeSettingName, value ? 1 : 0);
                return value;
            }
            return false;
        }
        catch
        {
            return ReadUserSetting(ShowTrayBackgroundNoticeSettingName) is int registryValue && registryValue != 0;
        }
    }

    private static void SaveShowTrayBackgroundNotice(bool value)
    {
        try { ApplicationData.Current.LocalSettings.Values[ShowTrayBackgroundNoticeSettingName] = value; }
        catch { }
        WriteUserSetting(ShowTrayBackgroundNoticeSettingName, value ? 1 : 0);
    }

    public static bool ShouldStartSilently(string? arguments)
    {
        return !string.IsNullOrWhiteSpace(arguments) &&
            arguments.Contains(StartupArgument, StringComparison.OrdinalIgnoreCase) &&
            LoadSilentStartup();
    }

    private static bool LoadStartWithWindows()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(StartupRegistryPath, writable: false);
            return key?.GetValue(StartupRegistryValueName) is string value &&
                !string.IsNullOrWhiteSpace(value);
        }
        catch
        {
            return false;
        }
    }

    private static bool TrySaveStartWithWindows(bool value)
    {
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(StartupRegistryPath, writable: true);
            if (key == null) return false;

            if (!value)
            {
                key.DeleteValue(StartupRegistryValueName, throwOnMissingValue: false);
                return true;
            }

            var executablePath = Environment.ProcessPath;
            if (string.IsNullOrWhiteSpace(executablePath)) return false;
            key.SetValue(
                StartupRegistryValueName,
                $"\"{executablePath}\" {StartupArgument}",
                RegistryValueKind.String);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static bool LoadSilentStartup()
    {
        try
        {
            if (ReadUserSetting("SilentStartup") is int registryValue)
            {
                return registryValue != 0;
            }
            if (ApplicationData.Current.LocalSettings.Values["SilentStartup"] is bool value)
            {
                WriteUserSetting("SilentStartup", value ? 1 : 0);
                return value;
            }
            return false;
        }
        catch
        {
            return ReadUserSetting("SilentStartup") is int registryValue && registryValue != 0;
        }
    }

    private static void SaveSilentStartup(bool value)
    {
        try { ApplicationData.Current.LocalSettings.Values["SilentStartup"] = value; }
        catch { }
        WriteUserSetting("SilentStartup", value ? 1 : 0);
    }

    private static object? ReadUserSetting(string valueName)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(UserSettingsRegistryPath, writable: false);
            return key?.GetValue(valueName);
        }
        catch
        {
            return null;
        }
    }

    private static void WriteUserSetting(string valueName, object? value)
    {
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(UserSettingsRegistryPath, writable: true);
            if (key == null) return;
            if (value == null)
            {
                key.DeleteValue(valueName, throwOnMissingValue: false);
            }
            else
            {
                key.SetValue(valueName, value);
            }
        }
        catch
        {
            // Registry mirroring is a compatibility layer; LocalSettings is
            // still the primary store when the registry is unavailable.
        }
    }

    private void OnDevicesChanged(object? sender, IReadOnlyList<Device> devices)
    {
        // Many discoveries and session transitions can arrive within a few
        // milliseconds. Never queue an unbounded number of UI tree changes
        // while WinUI is processing the connect button's pointer event.
        if (Interlocked.Exchange(ref _deviceRefreshQueued, 1) != 0) return;
        if (!DispatcherQueue.TryEnqueue(() =>
        {
            Interlocked.Exchange(ref _deviceRefreshQueued, 0);
            // Always obtain the latest state, not an old one-phone snapshot.
            var current = _registry.GetAllDevices();
            RefreshDeviceList(current);
            RefreshExplorerSendMenu();
            _ = TryAutoConnectHistoricalDeviceAsync(current);
        }))
            Interlocked.Exchange(ref _deviceRefreshQueued, 0);
    }

    private void OnReverseConnectionRequested(
        object? sender,
        DiscoveryConnectionRequestEventArgs args)
    {
        DispatcherQueue.TryEnqueue(async () =>
        {
            // A datagram cannot authorize a connection or open a password dialog.
            if (args.Message.PairingRequired || _localPairingCode.Length > 0) return;
            // A reverse request marked as automatic is only valid for a peer
            // already present in this installation's trust store. Requests
            // without the marker remain manual-connect compatibility paths.
            if (args.Message.AutomaticReconnect &&
                (!_trustStore.IsTrusted(args.Message.DeviceId) ||
                 IsHistoricalReconnectSuppressed(args.Message.DeviceId)))
            {
                return;
            }

            if (_sessionManager.ConnectionForDevice(args.Message.DeviceId) != null)
            {
                return;
            }

            var deadline = DateTime.UtcNow + TimeSpan.FromSeconds(4);
            while (_connectionAttempts.IsConnecting(args.Message.DeviceId) && DateTime.UtcNow < deadline)
            {
                await Task.Delay(120);
                if (_sessionManager.ConnectionForDevice(args.Message.DeviceId) != null)
                {
                    return;
                }
            }
            if (_connectionAttempts.IsConnecting(args.Message.DeviceId)) return;

            if (!_registry.TryGetDevice(args.Message.DeviceId, out var device) || device == null)
            {
                string remoteIp = args.RemoteAddress.ToString();
                _registry.UpsertDevice(args.Message, remoteIp);
                _registry.TryGetDevice(args.Message.DeviceId, out device);
            }

            if (device != null)
            {
                await ConnectDeviceAsync(
                    device,
                    automatic: args.Message.AutomaticReconnect, reverseReply: true);
            }
        });
    }

    private async Task TryAutoConnectHistoricalDeviceAsync(IReadOnlyList<Device> devices)
    {
        DateTime now = DateTime.UtcNow;
        // A single first-match candidate starved every other trusted phone
        // until the previous connection completed (or timed out).
        var candidates = devices.Where(device =>
            device.ConnectionState != ConnectionState.Disconnected &&
            device.NetworkAddresses.Count > 0 &&
            _trustStore.IsTrusted(device.DeviceId) &&
            _sessionManager.ConnectionForDevice(device.DeviceId) == null &&
            !_connectionAttempts.IsConnecting(device.DeviceId) &&
            !_pairingPrompts.ContainsKey(device.DeviceId) &&
            (device.PairingRequired ? _remotePairingCodes.ContainsKey(device.DeviceId) : _localPairingCode.Length == 0) &&
            !IsHistoricalReconnectSuppressed(device.DeviceId) &&
            (!_automaticConnectAttempts.TryGetValue(device.DeviceId, out var lastAttempt) ||
             now - lastAttempt >= TimeSpan.FromSeconds(5)))
            .GroupBy(device => device.DeviceId, StringComparer.OrdinalIgnoreCase)
            .Select(group => group.First())
            .ToArray();
        if (candidates.Length == 0) return;

        var tasks = candidates.Select(async device =>
        {
            _automaticConnectAttempts[device.DeviceId] = now;
            if (!GetPhoneTargets(connectedOnly: true).Any())
                HeaderStatusText.Text = "自动连接中...";
            StatusText.Text = $"正在自动连接历史设备：{device.Name}";
            await ConnectDeviceAsync(device, automatic: true);
            if (_sessionManager.ConnectionForDevice(device.DeviceId) != null)
                _automaticConnectAttempts.Remove(device.DeviceId);
            ScheduleHistoricalReconnect(device.DeviceId);
        });
        await Task.WhenAll(tasks);
    }

    private void ScheduleHistoricalReconnect(string? deviceId = null)
    {
        if (deviceId != null &&
            (!_trustStore.IsTrusted(deviceId) ||
             IsHistoricalReconnectSuppressed(deviceId)))
        {
            return;
        }
        if (_historicalReconnectTimer != null) return;

        var timer = DispatcherQueue.CreateTimer();
        timer.Interval = TimeSpan.FromSeconds(5);
        timer.IsRepeating = false;
        timer.Tick += (_, _) =>
        {
            timer.Stop();
            if (ReferenceEquals(_historicalReconnectTimer, timer))
            {
                _historicalReconnectTimer = null;
            }

            _ = TryAutoConnectHistoricalDeviceAsync(_registry.GetAllDevices());
        };
        _historicalReconnectTimer = timer;
        timer.Start();
    }

    private void CancelHistoricalReconnect()
    {
        _historicalReconnectTimer?.Stop();
        _historicalReconnectTimer = null;
    }

    private bool IsHistoricalReconnectSuppressed(string? deviceId) =>
        _sessionManager.IsManuallyDisconnected(deviceId);

    private void OnClientConnected(object? sender, SessionConnection connection)
    {
        AttachConnection(connection);
        DispatcherQueue.TryEnqueue(() =>
        {
            HeaderStatusText.Text = "正在确认设备身份";
            StatusText.Text = "已建立网络连接，正在完成双向握手";
        });
    }

    private long _lastTransferStatusTick;

    private async Task OnIncomingFrameAsync(SessionMessageEventArgs args)
    {
        try
        {
            if (args.Frame.Type == MessageType.DesktopControl)
            {
                if (!await TryHandleRemotePcControlAsync(args.Connection, args.Frame))
                    await HandleDesktopDescriptionAsync(args.Connection, args.Frame);
                return;
            }
            await _transferManager.HandleIncomingFrameAsync(args.Connection, args.Frame);
            if (_remoteInputManager.EncryptionRequired &&
                args.Frame.Type is (MessageType.RemoteInput or MessageType.SecureRemoteInput))
            {
                _remoteControlKeyLoad ??= InitializeRemoteControlKeyAsync();
                await _remoteControlKeyLoad;
            }
            await _remoteInputManager.HandleIncomingFrameAsync(args.Connection, args.Frame);
            await _notificationManager.HandleIncomingFrameAsync(args.Connection, args.Frame);
        }
        catch (Exception exception)
        {
            // Network frames are raised from the socket read loop. Never allow a
            // malformed or failed frame to escape and terminate the WinUI process.
            DispatcherQueue.TryEnqueue(() =>
                StatusText.Text = $"网络数据处理失败：{exception.Message}");
        }
    }

    private void OnTransferProgress(object? sender, TransferProgress progress)
    {
        long now = Environment.TickCount64;
        if (progress.State == TransferState.Transferring &&
            progress.BytesTransferred < progress.TotalBytes &&
            now - Interlocked.Read(ref _lastTransferStatusTick) < 100)
        {
            return;
        }
        Interlocked.Exchange(ref _lastTransferStatusTick, now);
        var rate = progress.BytesPerSecond > 0
            ? $" · {FormatBytes((long)progress.BytesPerSecond)}/s"
            : string.Empty;
        DispatcherQueue.TryEnqueue(() =>
            StatusText.Text = $"正在传输：{progress.FileName} · {progress.Percentage:F0}%{rate}");
    }

    private void OnFileReceived(object? sender, FileReceipt receipt)
    {
        var path = receipt.FilePath;
        if (_pendingRemoteMedia != null &&
            string.Equals(receipt.DeviceId, _pendingRemoteMediaDeviceId, StringComparison.OrdinalIgnoreCase) &&
            string.Equals(
                Path.GetFileName(receipt.OfferedName ?? path),
                Path.GetFileName(_pendingRemoteMediaName),
                StringComparison.OrdinalIgnoreCase))
        {
            _pendingRemoteMedia.TrySetResult(path);
        }
        DispatcherQueue.TryEnqueue(() =>
        {
            RecordReceivedTransfer(path, receipt.DeviceId, receipt.TransferId, receipt.BatchId);
            StatusText.Text = $"已接收文件：{Path.GetFileName(path)}";
        });
    }

    private void OnTransferFailed(object? sender, TransferFailure failure)
    {
        if (_pendingRemoteMedia != null &&
            string.Equals(failure.DeviceId, _pendingRemoteMediaDeviceId, StringComparison.OrdinalIgnoreCase) &&
            string.Equals(
                Path.GetFileName(failure.FileName),
                Path.GetFileName(_pendingRemoteMediaName),
                StringComparison.OrdinalIgnoreCase))
        {
            _pendingRemoteMedia.TrySetException(
                new IOException($"接收 {failure.FileName} 失败：{failure.Error}"));
        }

        DispatcherQueue.TryEnqueue(() =>
        {
            _transferHistoryStore.Upsert(new TransferHistoryRecord
            {
                Id = $"receive-{failure.TransferId}",
                PendingId = Guid.TryParse(failure.BatchId, out var group) ? $"receive-{failure.DeviceId}-{group:N}" : string.Empty,
                DeviceId = failure.DeviceId,
                DeviceName = TransferDeviceName(failure.DeviceId),
                FileName = failure.FileName,
                TransferId = failure.TransferId,
                Direction = TransferDirection.Receive,
                State = TransferState.Failed,
                Error = failure.Error,
                CreatedAtUtc = DateTimeOffset.UtcNow,
                UpdatedAtUtc = DateTimeOffset.UtcNow
            });
            RefreshTransferHistory();
            StatusText.Text = $"文件接收失败：{failure.FileName} · {failure.Error}";
        });
    }

    private void RefreshTransferHistory()
    {
        var records = _transferHistoryStore.GetAll();
        DispatcherQueue.TryEnqueue(() => _homePage?.SetTransferHistory(records));
    }

    private void RecordReceivedTransfer(string path, string deviceId, string transferId, string? batchId)
    {
        if (!File.Exists(path)) return;
        var fileInfo = new FileInfo(path);
        _transferHistoryStore.Upsert(new TransferHistoryRecord
        {
            Id = $"receive-{transferId}",
            PendingId = Guid.TryParse(batchId, out var group) ? $"receive-{deviceId}-{group:N}" : string.Empty,
            TransferId = transferId,
            DeviceId = deviceId,
            DeviceName = TransferDeviceName(deviceId),
            FileName = fileInfo.Name,
            FilePath = path,
            Direction = TransferDirection.Receive,
            State = TransferState.Completed,
            BytesTransferred = fileInfo.Length,
            TotalBytes = fileInfo.Length,
            CreatedAtUtc = DateTimeOffset.UtcNow,
            UpdatedAtUtc = DateTimeOffset.UtcNow
        });
        RefreshTransferHistory();
    }

    private void Home_TransferCancelRequested(object? sender, TransferHistoryDisplay row)
    {
        if (row.Child)
        {
            StatusText.Text = _pendingFileSendStore.CancelWaitingFile(row.Record, _transferHistoryStore)
                ? $"已取消「{row.Record.FileName}」排队，其他文件不受影响。"
                : "文件已开始发送或队列已变化，请查看最新记录。";
            RefreshTransferHistory();
            return;
        }
        _ = CancelTransferHistoryAsync(row.Record);
    }

    private void Home_TransferLocationRequested(object? sender, TransferHistoryRecord record)
    {
        try
        {
            if (record.Direction != TransferDirection.Receive || !File.Exists(record.FilePath))
            {
                StatusText.Text = "文件已移动或删除，请查看接收目录。";
                return;
            }
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo
            {
                FileName = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "explorer.exe"),
                Arguments = $"/select,\"{Path.GetFullPath(record.FilePath)}\"",
                UseShellExecute = false
            });
        }
        catch (Exception ex) { StatusText.Text = $"无法打开文件位置，{ex.Message}"; }
    }

    private void Home_TransferHistoryDeleteRequested(object? sender, TransferHistoryRecord record)
    {
        if (!record.CanDelete) return;
        if (!_transferHistoryStore.Delete(record.Id)) return;

        RefreshTransferHistory();
        StatusText.Text = $"已删除传输记录：{record.FileName}";
    }

    private async void Home_TransferHistoryClearRequested(object? sender, EventArgs e)
    {
        var deletable = _transferHistoryStore.GetAll().Where(record => record.CanClear)
            .Select(record => record.Id).ToHashSet(StringComparer.OrdinalIgnoreCase);
        var deletableCount = deletable.Count;
        if (deletableCount == 0)
        {
            StatusText.Text = "没有可清理的记录，排队、传输中和待确认的任务已保留。";
            return;
        }

        if (!await ConfirmFileActionAsync(
                ((FrameworkElement)Content).XamlRoot,
                "清理已结束的记录？",
                "已保存的文件、排队中、传输中和待确认的任务都会保留。",
                $"清理 {deletableCount} 条", destructive: true, dismissText: "保留记录")) return;

        var deleted = _transferHistoryStore.DeleteWhere(record => record.CanClear && deletable.Contains(record.Id));
        RefreshTransferHistory();
        StatusText.Text = deleted > 0
            ? $"已清理 {deleted} 条传输记录"
            : "没有可清理的记录，排队、传输中和待确认的任务已保留。";
    }

    private void OnNotificationReceived(object? sender, NotificationEventMessage notification)
    {
        var isSmsNotification = string.Equals(notification.Source, "sms", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(notification.Source, "mms", StringComparison.OrdinalIgnoreCase);
        var useTrayNotification = isSmsNotification ||
            !_notificationPresenter.IsSystemNotificationAvailable;
        var originLabel = string.IsNullOrWhiteSpace(notification.SourceDeviceName)
            ? string.Empty : notification.SourceDeviceName + " · ";
        var presenterTitle = originLabel +
            (string.IsNullOrWhiteSpace(notification.AppName) ? "Hinge" : notification.AppName);

        // SMS/MMS always uses the tray balloon so it is useful while Hinge is
        // minimized. Only a recognized SMS/MMS verification code gets a
        // copy-on-click action; all other notifications keep the normal open
        // behavior.
        if (useTrayNotification)
        {
            var hasVerificationCode = isSmsNotification &&
                notification.IsVerificationCode &&
                !string.IsNullOrWhiteSpace(notification.VerificationCode);
            var fallbackText = hasVerificationCode
                ? $"{notification.Title}\n{notification.Content}\n点击此通知复制验证码"
                : $"{notification.Title}\n{notification.Content}";

            if (hasVerificationCode)
            {
                _trayManager.ShowNotification(
                    presenterTitle,
                    fallbackText,
                    () =>
                    {
                        if (!_notificationPresenter.TryCopyVerificationCode(notification.NotificationId))
                        {
                            _ = _clipboardAdapter.SetTextAsync(notification.VerificationCode!);
                        }
                    });
            }
            else
            {
                _trayManager.ShowNotification(
                    presenterTitle,
                    fallbackText);
            }
        }
        DispatcherQueue.TryEnqueue(() =>
            StatusText.Text = $"已收到远程通知：{notification.Title}");
    }

    private async void OpenNotificationSettings_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            await Launcher.LaunchUriAsync(new Uri("ms-settings:notifications"));
        }
        catch
        {
            SettingsStatusText.Text = "无法打开 Windows 通知设置，请手动搜索“通知”。";
        }
    }

    private void RefreshDeviceList(IReadOnlyList<Device> devices)
    {
        RefreshFilePhoneSources();
        var visibleDevices = NearbyDevicePresentation.Visible(
            NearbyDeviceSnapshot.Build(devices,
                _sessionManager.ActiveConnections
                    .Where(connection => connection.IsSessionReady && connection.PeerInfo != null)
                    .Select(connection => connection.PeerInfo!)),
            _localIdentity.DeviceId);
        foreach (var (id, prompt) in _pairingPrompts.ToArray())
        {
            if (prompt.IsLoaded && !visibleDevices.Any(row => string.Equals(row.DeviceId, id, StringComparison.OrdinalIgnoreCase) &&
                row.PairingRequired && row.ConnectionState != ConnectionState.Disconnected && !IsDeviceSessionConnected(row)))
                prompt.Hide();
        }
        var connectedCount = visibleDevices.Count(IsDeviceSessionConnected);
        // Once two distinct identities have live sessions, the old copied-ID
        // warning is no longer relevant to the current device list.
        var identityConflict = connectedCount >= 2 ? null : _registry.IdentityConflictWarning;
        DeviceCountText.Text = identityConflict != null
            ? $"发现设备身份冲突 · {connectedCount} 台已连接 · 请更新两台 Android 手机"
            : visibleDevices.Count == 0 ? "正在搜索附近设备"
            : $"发现 {visibleDevices.Count} 台设备 · {connectedCount} 台已连接";
        DiscoveryInfoBar.Title = identityConflict != null ? "两台手机的设备 ID 冲突"
            : visibleDevices.Count == 0 ? "正在搜索附近设备"
            : $"已发现 {visibleDevices.Count} 台设备";
        DiscoveryInfoBar.Message = identityConflict ?? (visibleDevices.Count == 0
            ? "请确认两台设备在同一局域网，并允许 Hinge 通过 Windows 防火墙。"
            : "每台手机独立连接。点击设备行可选择文件管理目标，不会切断其他手机。");

        if (visibleDevices.Count == 0)
        {
            RefreshWorkspaceSelectorAndCards();
            _nearbyDeviceRows.Clear();
            _nearbyDeviceFingerprints.Clear();
            if (DeviceListView.Items.Count == 1 &&
                DeviceListView.Items[0] is ListViewItem { Tag: "empty-nearby-placeholder" })
            {
                return;
            }
            DeviceListView.Items.Clear();
            DeviceListView.Items.Add(new ListViewItem
            {
                Tag = "empty-nearby-placeholder",
                IsHitTestVisible = false,
                Content = new StackPanel
                {
                    Spacing = 8,
                    Padding = new Thickness(12, 18, 12, 18),
                    Children =
                    {
                        new ProgressRing { IsActive = true, Width = 24, Height = 24 },
                        ThemeBrushes.Text(new TextBlock
                        {
                            Text = "请让手机和电脑连接同一网络。找不到手机时，可按 IP 查找。",
                            TextWrapping = TextWrapping.Wrap,
                            Foreground = ThemeBrushes.Secondary(PageRoot)
                        })
                    }
                }
            });
            return;
        }

        var visibleIds = visibleDevices.Select(device => device.DeviceId)
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        foreach (var oldId in _nearbyDeviceRows.Keys.Where(id => !visibleIds.Contains(id)).ToArray())
        {
            DeviceListView.Items.Remove(_nearbyDeviceRows[oldId]);
            _nearbyDeviceRows.Remove(oldId);
            _nearbyDeviceFingerprints.Remove(oldId);
        }
        // Only clear the initial empty-state placeholder, not the actual phone rows.
        if (_nearbyDeviceRows.Count == 0 && DeviceListView.Items.Count > 0)
            DeviceListView.Items.Clear();

        foreach (var device in visibleDevices)
        {
            bool online = device.ConnectionState != ConnectionState.Disconnected;
            bool connected = IsDeviceSessionConnected(device);
            bool suspended = connected && device.ConnectionState == ConnectionState.Suspended;
            bool canRemoveHistory = !online && !connected && _trustStore.IsTrusted(device.DeviceId) &&
                !ProtectedHistoryDeviceIds().Contains(device.DeviceId, StringComparer.OrdinalIgnoreCase);
            var stateText = !online && !connected ? "离线" :
                (suspended ? "后台休眠" : connected ? "已连接" : device.PairingRequired ? "需要配对码" : "在线") +
                $" · {NearbyDevicePresentation.DisplayAddresses(device.NetworkAddresses)}";
            var fingerprint = string.Join("|", device.DeviceId, device.Name, device.Manufacturer,
                device.Model, device.Platform, device.ConnectionState, connected, canRemoveHistory, device.PairingRequired,
                string.Join(",", device.NetworkAddresses));
            if (_nearbyDeviceRows.TryGetValue(device.DeviceId, out var stableRow) &&
                _nearbyDeviceFingerprints.TryGetValue(device.DeviceId, out var previousFingerprint) &&
                previousFingerprint == fingerprint)
                continue;

            // Never replace a live ListViewItem's visual tree while its
            // connect button is pressed or a network callback arrives. The
            // previous stableRow.Content = new Grid destroyed a button being
            // used by WinUI/CoreMessaging and could crash the entire process
            // when the connection flapped. Update the text and button in place.
            if (stableRow?.Content is Grid existingRow &&
                existingRow.Children.OfType<StackPanel>()
                    .FirstOrDefault(panel => Grid.GetColumn(panel) == 1) is { } existingDetails &&
                existingDetails.Children.Count >= 2 &&
                existingDetails.Children[0] is TextBlock existingTitle &&
                existingDetails.Children[1] is TextBlock existingState &&
                existingRow.Children.OfType<StackPanel>()
                    .FirstOrDefault(panel => Grid.GetColumn(panel) == 2) is { } existingActions &&
                existingActions.Children.OfType<Button>().FirstOrDefault() is { } existingButton)
            {
                existingTitle.Text = device.Name;
                existingState.Text = stateText;
                existingState.Foreground = online
                    ? ThemeBrushes.AccentText(PageRoot)
                    : ThemeBrushes.Secondary(PageRoot);
                existingButton.Content = connected ? "断开连接" : online ? "连接" : "重试";
                existingButton.IsEnabled = connected || online;
                existingButton.Tag = device;
                AutomationProperties.SetName(existingButton, $"{existingButton.Content}：{device.Name}");
                if (existingActions.Children.OfType<Button>()
                    .FirstOrDefault(button => AutomationProperties.GetAutomationId(button).StartsWith("Device.Remove.", StringComparison.Ordinal)) is { } existingRemove)
                {
                    existingRemove.Visibility = canRemoveHistory ? Visibility.Visible : Visibility.Collapsed;
                    existingRemove.Tag = device;
                }
                stableRow.Tag = device;
                _nearbyDeviceFingerprints[device.DeviceId] = fingerprint;
                continue;
            }

            var row = new Grid
            {
                MinHeight = 72,
                HorizontalAlignment = HorizontalAlignment.Stretch
            };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(56) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            FrameworkElement icon = device.Platform == DevicePlatform.Android
                ? BuildOfficialBrandLogo(device.Manufacturer, $"{device.Model} {device.Name}", 40, 30)
                : new SymbolIcon { Symbol = Symbol.AllApps, Width = 28, Height = 28 };
            if (icon is SymbolIcon phoneIcon)
                phoneIcon.Foreground = ThemeBrushes.AccentText(PageRoot);
            var logoSlot = new Grid
            {
                Width = 56,
                Height = 56,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center
            };
            icon.HorizontalAlignment = HorizontalAlignment.Center;
            icon.VerticalAlignment = VerticalAlignment.Center;
            logoSlot.Children.Add(icon);
            Grid.SetColumn(logoSlot, 0);
            row.Children.Add(logoSlot);

            var details = new StackPanel
            {
                Spacing = 3,
                Margin = new Thickness(12, 0, 8, 0),
                VerticalAlignment = VerticalAlignment.Center
            };
            details.Children.Add(new TextBlock { Text = device.Name, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold });
            details.Children.Add(ThemeBrushes.Text(new TextBlock
            {
                Text = stateText,
                FontSize = 14,
                TextWrapping = TextWrapping.Wrap,
                Foreground = online
                    ? ThemeBrushes.AccentText(PageRoot)
                    : ThemeBrushes.Secondary(PageRoot)
            }));
            Grid.SetColumn(details, 1);
            row.Children.Add(details);

            var actions = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                Spacing = 6,
                HorizontalAlignment = HorizontalAlignment.Right,
                VerticalAlignment = VerticalAlignment.Center
            };

            var connectButton = new HandCursorButton
            {
                Content = connected ? "断开连接" : online ? "连接" : "重试",
                Tag = device,
                IsEnabled = connected || online,

                MinHeight = 36,
                VerticalAlignment = VerticalAlignment.Center,
                HorizontalContentAlignment = HorizontalAlignment.Center,
                VerticalContentAlignment = VerticalAlignment.Center,
                Style = (Style)Application.Current.Resources["HingeM3FilledButtonStyle"]
            };
            AutomationProperties.SetAutomationId(connectButton, $"Device.Connect.{device.DeviceId}");
            AutomationProperties.SetName(connectButton, $"{connectButton.Content}：{device.Name}");
            connectButton.Click += DeviceConnect_Click;
            actions.Children.Add(connectButton);

            var removeButton = new HandCursorButton
            {
                Content = "移除",
                Tag = device,
                Visibility = canRemoveHistory ? Visibility.Visible : Visibility.Collapsed,
                MinHeight = 36,
                VerticalAlignment = VerticalAlignment.Center,
                HorizontalContentAlignment = HorizontalAlignment.Center,
                VerticalContentAlignment = VerticalAlignment.Center,
                Style = (Style)Application.Current.Resources["HingeM3OutlinedButtonStyle"]
            };
            AutomationProperties.SetAutomationId(removeButton, $"Device.Remove.{device.DeviceId}");
            AutomationProperties.SetName(removeButton, $"移除历史设备：{device.Name}");
            removeButton.Click += async (s, _) =>
            {
                if (s is not Button { Tag: Device target }) return;
                var confirm = new ContentDialog
                {
                    Title = "移除历史设备？",
                    Content = $"将从已保存列表移除 {target.Name}。移除前会自动备份信任记录，不影响文件或传输历史；之后可随时重新连接。",
                    PrimaryButtonText = "移除",
                    CloseButtonText = "取消",
                    DefaultButton = ContentDialogButton.Close,
                    XamlRoot = ((FrameworkElement)Content).XamlRoot
                };
                if (await ShowContentDialogAsync(confirm) != ContentDialogResult.Primary) return;
                try
                {
                    var res = _trustStore.RemoveDevices([target.DeviceId], ProtectedHistoryDeviceIds());
                    RefreshDeviceList(_registry.GetAllDevices());
                    RefreshExplorerSendMenu();
                    if (res.Removed > 0)
                        SettingsStatusText.Text = $"已移除历史设备：{target.Name}";
                }
                catch (Exception)
                {
                    await ShowStatusAsync("未完成移除", "无法备份或保存信任记录，请检查本机存储权限。");
                }
            };
            actions.Children.Add(removeButton);

            Grid.SetColumn(actions, 2);
            row.Children.Add(actions);
            row.Children.Add(new Border
            {
                Height = 1,
                Margin = new Thickness(56, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Bottom,
                Background = ThemeBrushes.Border(PageRoot),
                Opacity = 0.45,
                IsHitTestVisible = false
            });

            if (_nearbyDeviceRows.TryGetValue(device.DeviceId, out stableRow))
            {
                // Update only this phone's content. Other items, scroll position
                // and actions stay mounted while their connection states change.
                stableRow.Content = row;
                stableRow.Tag = device;
            }
            else
            {
                stableRow = new ListViewItem
                {
                    Content = row,
                    Tag = device,
                    HorizontalAlignment = HorizontalAlignment.Stretch,
                    HorizontalContentAlignment = HorizontalAlignment.Stretch,
                    Padding = new Thickness(0),
                    Margin = new Thickness(0)
                };
                _nearbyDeviceRows.Add(device.DeviceId, stableRow);
                DeviceListView.Items.Add(stableRow);
            }
            _nearbyDeviceFingerprints[device.DeviceId] = fingerprint;
        }
        RefreshWorkspaceSelectorAndCards();
    }

    private bool IsDeviceSessionConnected(Device device)
    {
        if (_activeConnection?.IsSessionReady == true &&
            string.Equals(
                _activeConnection.RemoteDeviceId,
                device.DeviceId,
                StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }

        return _sessionManager.ActiveConnections.Any(connection =>
            connection.IsSessionReady &&
            string.Equals(
                connection.RemoteDeviceId,
                device.DeviceId,
                StringComparison.OrdinalIgnoreCase));
    }

    private async void DeviceConnect_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: Device device }) return;
        try
        {
            App.LogLifecycle($"device-action-click connected={IsDeviceSessionConnected(device)}");
            if (IsDeviceSessionConnected(device))
                DisconnectDevice(device);
            else
                await ConnectDeviceAsync(device, automatic: false);
        }
        catch (Exception exception)
        {
            // An async void event handler must never leak a managed exception
            // to the WinUI dispatcher, which otherwise terminates Hinge.exe.
            App.LogLifecycle($"device-action-error type={exception.GetType().Name} message={exception.Message}");
            try { await ShowStatusAsync("连接操作失败", exception.Message); }
            catch { /* The window may already be closing. */ }
        }
    }

    private void DisconnectDevice(Device device)
    {
        if (_wirelessAdbRecoveryCancellation is { } recovery &&
            string.Equals(device.DeviceId, WirelessAdbClient.LoadHingeDeviceId(), StringComparison.OrdinalIgnoreCase))
            recovery.Cancel();
        _connectionAttempts.Cancel(device.DeviceId);
        _sessionManager.DisconnectDevice(device.DeviceId);
        if (_desktopMediaServer is { } server &&
            string.Equals(server.ActiveDeviceId, device.DeviceId, StringComparison.OrdinalIgnoreCase))
            server.DisconnectViewer();
        if (_bleRecovery is { } bleRecovery &&
            string.Equals(bleRecovery.DeviceId, device.DeviceId, StringComparison.OrdinalIgnoreCase))
        {
            bleRecovery.Cancellation.Cancel();
        }
        _automaticConnectAttempts.Remove(device.DeviceId);
        // Do not cancel the shared reconnect timer: other phones are independent.

        _registry.MarkSessionDisconnected(device.DeviceId);
        StatusText.Text = $"已断开 {device.Name}";
        var connectedCount = GetPhoneTargets().Count(phone => phone.IsConnected);
        HeaderStatusText.Text = connectedCount > 0 ? $"已连接 {connectedCount} 台手机" : "局域网就绪";
        RefreshDeviceList(_registry.GetAllDevices());
    }

    private bool ReuseEstablishedConnection(Device device)
    {
        if (_sessionManager.ConnectionForDevice(device.DeviceId) is not { } session) return false;
        AttachConnection(session);
        RefreshDeviceList(_registry.GetAllDevices());
        StatusText.Text = $"已连接到 {device.Name}";
        return true;
    }

    private async Task ConnectDeviceAsync(Device device, bool automatic, bool reverseReply = false)
    {
        if (automatic && IsHistoricalReconnectSuppressed(device.DeviceId)) return;
        if (ReuseEstablishedConnection(device)) return;
        if (reverseReply && (device.PairingRequired || _localPairingCode.Length > 0)) return;
        if (device.NetworkAddresses.Count == 0)
        {
            if (!automatic && !reverseReply) await ShowStatusAsync("无法连接", $"未找到 {device.Name} 的局域网地址。");
            return;
        }

        string? remotePairingCode = null;
        if (device.PairingRequired)
        {
            if (automatic)
            {
                if (!_remotePairingCodes.TryGetValue(device.DeviceId, out remotePairingCode)) return;
            }
            else
            {
                if (_pairingPrompts.ContainsKey(device.DeviceId)) return;
                remotePairingCode = await PromptPairingCodeAsync(device);
                if (ReuseEstablishedConnection(device) || string.IsNullOrEmpty(remotePairingCode)) return;
            }
        }
        else if (automatic && _localPairingCode.Length > 0) return;

        var allowReverse = !device.PairingRequired && _localPairingCode.Length == 0 && !reverseReply;
        if (!_connectionAttempts.TryBegin(device.DeviceId, out var attemptGeneration))
        {
            if (!automatic) await ShowStatusAsync("正在连接", "这台设备已经在连接中，请稍候。");
            return;
        }
        SessionConnection? connection = null;
        var cts = new CancellationTokenSource();
        Task reverseConnectionWatcher = Task.CompletedTask;
        Task reverseConnectionRequest = Task.CompletedTask;
        Task directConnectionAttempt = Task.CompletedTask;
        try
        {
            StatusText.Text = automatic
                ? $"正在自动连接：{device.Name}"
                : $"正在连接：{device.Name}";
            // Keep showing connected phones while another phone is connecting.
            if (!GetPhoneTargets(connectedOnly: true).Any())
                HeaderStatusText.Text = automatic ? "自动连接中..." : "连接中...";
            Exception? lastError = null;
            var addresses = OrderAddresses(device.NetworkAddresses).ToArray();

            // Ask Android to connect back, but STOP asking as soon as a live
            // session is observed. The former fire-and-forget loop continued
            // sending requests to all historical IPs even after success,
            // producing dozens of redundant sockets/WinUI state transitions.
            if (allowReverse)
            {
                reverseConnectionRequest = Task.Run(async () =>
                {
                    foreach (var address in addresses)
                    {
                        if (cts.IsCancellationRequested || !_connectionAttempts.IsCurrent(device.DeviceId, attemptGeneration) ||
                            _sessionManager.ConnectionForDevice(device.DeviceId) != null)
                            break;
                        try
                        {
                            await _discoveryService.RequestReverseConnectionAsync(
                                address,
                                device.DiscoveryPort,
                                automaticReconnect: automatic,
                                targetDeviceId: device.DeviceId);
                        }
                        catch { }
                        try { await Task.Delay(350, cts.Token); }
                        catch (OperationCanceledException) { break; }
                    }
                });
            }

            // Parallel race between inbound reverse connection and direct outbound TCP.
            // On standalone mobile VPNs, direct inbound TCP SYN is dropped by Android's kernel,
            // but the reverse connection from Android to PC arrives in ~50-150ms.
            var tcs = new TaskCompletionSource<SessionConnection>(TaskCreationOptions.RunContinuationsAsynchronously);

            // Path 1: High-sensitivity reverse connection watcher
            if (allowReverse)
            {
                reverseConnectionWatcher = Task.Run(async () =>
                {
                    DateTime deadline = DateTime.UtcNow.AddSeconds(6);
                    while (DateTime.UtcNow < deadline && !cts.Token.IsCancellationRequested)
                    {
                        var rev = _sessionManager.ConnectionForDevice(device.DeviceId);
                        if (rev is { IsSessionReady: true })
                        {
                            if (tcs.TrySetResult(rev))
                            {
                                cts.Cancel();
                                return;
                            }
                        }
                        try
                        {
                            await Task.Delay(50, cts.Token);
                        }
                        catch (OperationCanceledException)
                        {
                            break;
                        }
                    }
                });
            }

            // Path 2: Direct outbound TCP connection attempts
            directConnectionAttempt = Task.Run(async () =>
            {
                foreach (var address in addresses)
                {
                    if (cts.Token.IsCancellationRequested) break;
                    foreach (var port in new[] { device.SessionPort, Constants.SessionTcpPort }.Distinct())
                    {
                        if (cts.Token.IsCancellationRequested || !_connectionAttempts.IsCurrent(device.DeviceId, attemptGeneration)) return;
                        try
                        {
                            var direct = await _sessionManager.ConnectToPeerAsync(
                                address,
                                port,
                                remotePairingCode,
                                cts.Token,
                                manualConnect: !automatic,
                                expectedDeviceId: device.DeviceId, reverseReply: reverseReply);
                            if (tcs.TrySetResult(direct))
                            {
                                cts.Cancel();
                                return;
                            }
                            else
                            {
                                // Preserve the winner, including a replacement kept by deduplication.
                                if (!ReferenceEquals(direct, tcs.Task.Result) &&
                                    !ReferenceEquals(direct, _sessionManager.ConnectionForDevice(device.DeviceId)))
                                {
                                    direct.Dispose();
                                }
                                return;
                            }
                        }
                        catch (Exception exception)
                        {
                            lastError = exception;
                        }
                    }
                }
            });

            try
            {
                connection = await tcs.Task.WaitAsync(TimeSpan.FromSeconds(6.5));
            }
            catch (TimeoutException)
            {
                connection = _sessionManager.ConnectionForDevice(device.DeviceId);
            }

            if (connection == null)
            {
                connection = await WaitForReverseConnectionAsync(device.DeviceId, TimeSpan.FromSeconds(1));
            }
            if (connection == null)
            {
                throw lastError ?? new SocketException((int)SocketError.HostUnreachable);
            }

            if (!GetPhoneTargets(connectedOnly: true).Any())
                HeaderStatusText.Text = "正在确认设备身份";
            SessionPeerInfo peer = await WaitForPeerInfoAsync(connection);
            if (!string.Equals(peer.DeviceId, device.DeviceId, StringComparison.OrdinalIgnoreCase))
            {
                connection.Dispose();
                throw new InvalidOperationException("目标设备身份不匹配，已拒绝连接。");
            }
            await Task.Delay(20);
            connection = _sessionManager.ConnectionForDevice(device.DeviceId) ?? connection;

            if (!_connectionAttempts.IsCurrent(device.DeviceId, attemptGeneration) ||
                (automatic && IsHistoricalReconnectSuppressed(device.DeviceId)))
            {
                connection.Dispose();
                return;
            }

            // Only register and persist the peer after the hello identity has
            // matched the device discovered on the network. This prevents an
            // unexpected endpoint from becoming a historical trusted device.
            if (!connection.IsSessionReady || !connection.IsPairingAuthenticated)
                throw new InvalidOperationException(connection.PairingError ?? "连接已中断，请重试。");
            if (connection.TargetPairingConfirmed && !string.IsNullOrEmpty(remotePairingCode))
                _remotePairingCodes[device.DeviceId] = remotePairingCode;
            AttachConnection(connection);
            StatusText.Text = $"已连接到 {peer.Name}";
        }
        catch (Exception exception)
        {
            // A connection that did not complete identity validation must not
            // remain alive in the background.
            if (connection is { State: not SessionState.Disconnected })
            {
                connection.Dispose();
            }
            if (!string.IsNullOrWhiteSpace(connection?.PairingError) &&
                _sessionManager.ConnectionForDevice(device.DeviceId) == null)
                _remotePairingCodes.Remove(device.DeviceId);
            var connectedPhones = GetPhoneTargets(connectedOnly: true);
            HeaderStatusText.Text = connectedPhones.Count switch
            {
                > 1 => $"已连接 {connectedPhones.Count} 台手机",
                1 => $"已连接 {connectedPhones[0].Name}",
                _ => "局域网就绪"
            };
            if (automatic || reverseReply)
            {
                StatusText.Text = device.PairingRequired && !_remotePairingCodes.ContainsKey(device.DeviceId)
                    ? $"{device.Name} 需要配对码，点“连接”后输入。" : $"暂时无法连接 {device.Name}";
            }
            else
            {
                await ShowStatusAsync(
                    "连接失败",
                    $"无法连接到 {device.Name}：{connection?.PairingError ?? exception.Message}");
            }
        }
        finally
        {
            // Both connection paths are fire-and-forget workers within this
            // attempt. Cancel and observe them before the CTS is disposed;
            // otherwise a late token read becomes an unobserved
            // ObjectDisposedException and can destabilize the resident app.
            cts.Cancel();
            try
            {
                await Task.WhenAll(reverseConnectionRequest, reverseConnectionWatcher, directConnectionAttempt);
            }
            catch (OperationCanceledException)
            {
                // Expected when the winning path cancels the race.
            }
            catch
            {
                // The connection result has already been handled above; the
                // workers must still be observed so they cannot escape as
                // unobserved task exceptions.
            }

            cts.Dispose();

            _connectionAttempts.End(device.DeviceId, attemptGeneration);
        }
    }

    private async Task<string?> PromptPairingCodeAsync(Device device)
    {
        var input = new PasswordBox
        {
            MaxLength = 6,
            PlaceholderText = "手机上设置的 6 位数字",
            PasswordRevealMode = PasswordRevealMode.Peek,
            HorizontalAlignment = HorizontalAlignment.Stretch
        };
        AutomationProperties.SetName(input, "手机的配对码");
        var dialog = new ContentDialog
        {
            Title = $"连接 {device.Name}",
            Content = input,
            PrimaryButtonText = "连接",
            IsPrimaryButtonEnabled = false,
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
            XamlRoot = ((FrameworkElement)Content).XamlRoot
        };
        input.PasswordChanged += (_, _) => dialog.IsPrimaryButtonEnabled = PairingManager.IsValidPairingCode(input.Password);
        _pairingPrompts[device.DeviceId] = dialog;
        try
        {
            var choice = await ShowContentDialogAsync(dialog, () =>
                _sessionManager.ConnectionForDevice(device.DeviceId) == null &&
                device.PairingRequired && device.ConnectionState != ConnectionState.Disconnected);
            return choice == ContentDialogResult.Primary ? PairingManager.NormalizePairingCode(input.Password) : null;
        }
        finally
        {
            _pairingPrompts.Remove(device.DeviceId);
            input.Password = string.Empty;
        }
    }

    private async Task<SessionConnection?> WaitForReverseConnectionAsync(
        string deviceId,
        TimeSpan? timeout = null)
    {
        DateTime deadline = DateTime.UtcNow + (timeout ?? TimeSpan.FromSeconds(5));
        while (DateTime.UtcNow < deadline)
        {
            var connection = _sessionManager.ConnectionForDevice(deviceId);
            if (connection != null) return connection;
            await Task.Delay(50);
        }
        return _sessionManager.ConnectionForDevice(deviceId);
    }

    private static async Task<SessionPeerInfo> WaitForPeerInfoAsync(
        SessionConnection connection,
        TimeSpan? timeout = null)
    {
        if (connection.IsSessionReady && connection.EstablishedPeer is { } identified) return identified;
        var completion = new TaskCompletionSource<SessionPeerInfo>(TaskCreationOptions.RunContinuationsAsynchronously);
        void Identified(object? _, SessionPeerInfo peer) => completion.TrySetResult(peer);
        void StateChanged(object? _, SessionState state)
        {
            if (state == SessionState.Disconnected)
                completion.TrySetException(new InvalidOperationException(connection.PairingError ?? "连接已中断，请重试。"));
        }
        connection.PeerIdentified += Identified;
        connection.StateChanged += StateChanged;
        try
        {
            if (connection.IsSessionReady && connection.EstablishedPeer is { } raced) return raced;
            StateChanged(connection, connection.State);
            return await completion.Task.WaitAsync(timeout ?? TimeSpan.FromSeconds(4));
        }
        catch (TimeoutException) when (!string.IsNullOrWhiteSpace(connection.PairingError))
        {
            throw new TimeoutException(connection.PairingError);
        }
        finally
        {
            connection.PeerIdentified -= Identified;
            connection.StateChanged -= StateChanged;
        }
    }

    private void DeviceListView_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is not ListViewItem { Tag: Device device })
        {
            return;
        }

        var connection = _sessionManager.ConnectionForDevice(device.DeviceId);
        if (connection != null)
        {
            _activeConnection = connection;
            _activeDevice = device;
            ShowFileManagement();
            _filePage?.SelectPhone(device.DeviceId);
        }
        else
        {
            _ = ShowStatusAsync("设备尚未连接", $"请先点击“连接”建立 {device.Name} 的会话。");
        }
    }

    private void NavHome_Click(object sender, RoutedEventArgs e) => NavigateTo("首页", 0);
    private void NavTransfer_Click(object sender, RoutedEventArgs e) => NavigateTo("设备操作", 0);

    private void SearchBox_QuerySubmitted(AutoSuggestBox sender, AutoSuggestBoxQuerySubmittedEventArgs args)
    {
        string query = args.QueryText.Trim();
        if (string.IsNullOrWhiteSpace(query))
        {
            RefreshDeviceList(_registry.GetAllDevices());
            return;
        }

        var destinations = new (string Keyword, string Title)[]
        {
            ("连接", "首页"),
            ("文件", "文件管理"),
            ("笔记", "笔记"),
            ("待办", "待办"),
            ("日历", "日历"),
            ("相册", "相册"),
            ("设置", "设置")
        };
        var destination = destinations.FirstOrDefault(item =>
            query.Contains(item.Keyword, StringComparison.CurrentCultureIgnoreCase));
        if (!string.IsNullOrWhiteSpace(destination.Keyword))
        {
            NavigateTo(destination.Title, 0);
            return;
        }

        var matches = _registry.GetAllDevices().Where(device =>
            device.Name.Contains(query, StringComparison.CurrentCultureIgnoreCase) ||
            device.NetworkAddresses.Any(address => address.Contains(query, StringComparison.OrdinalIgnoreCase)))
            .ToList();
        RefreshDeviceList(matches);
        StatusText.Text = matches.Count == 0 ? $"没有找到“{query}”" : $"找到 {matches.Count} 台匹配设备";
    }

    private void AppNavigation_SelectionChanged(NavigationView sender, NavigationViewSelectionChangedEventArgs args)
    {
        if (args.SelectedItem is not NavigationViewItem item || item.Tag is not string tag)
        {
            return;
        }

        switch (tag)
        {
            case "home":
                NavigateTo("首页", 0);
                break;
            case "files":
                NavigateTo("文件管理", 0);
                break;
            case "notes":
                NavigateTo("笔记", 0);
                break;
            case "todo":
                NavigateTo("待办", 0);
                break;
            case "calendar":
                NavigateTo("日历", 0);
                break;
            case "photos":
                NavigateTo("相册", 0);
                break;
            case "notificationHistory":
                NavigateTo("手机历史通知", 0);
                break;
            case "settings":
                NavigateTo("设置", 0);
                break;
            case "transfers":
                NavigateTo("设备操作", 0);
                break;
        }
    }

    private async void BtnRefresh_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button button || !button.IsEnabled) return;
        button.IsEnabled = false;
        button.Content = "搜索中…";
        try
        {
            await _discoveryService.BroadcastOnceAsync();
            await Task.Delay(1000);
        }
        catch (Exception exception)
        {
            await ShowStatusAsync("设备发现失败", exception.Message);
        }
        finally
        {
            button.Content = "重新搜索";
            button.IsEnabled = true;
        }
    }

    private void BtnFiles_Click(object sender, RoutedEventArgs e) => _ = PickAndSendFileAsync();
    private void BtnQuickTransfer_Click(object sender, RoutedEventArgs e) => _ = ShowQuickTransferAsync();

    private async void FindByIp_Click(object sender, RoutedEventArgs e)
    {
        var input = new TextBox { PlaceholderText = "例如 192.168.1.105" };
        AutomationProperties.SetName(input, "手机的局域网 IPv4 地址");
        var error = new TextBlock { Foreground = ThemeBrushes.Error(PageRoot), TextWrapping = TextWrapping.Wrap };
        var dialog = new ContentDialog
        {
            Title = "按 IP 查找手机",
            Content = new StackPanel
            {
                Spacing = 8,
                Children =
                {
                    new TextBlock { Text = "输入手机 Wi-Fi 详情中的 IPv4 地址。", TextWrapping = TextWrapping.Wrap },
                    input,
                    ThemeBrushes.Text(new TextBlock
                    {
                        Text = "找到后，在「附近设备」中核对手机名称再连接。",
                        Foreground = ThemeBrushes.Secondary(PageRoot),
                        TextWrapping = TextWrapping.Wrap
                    }),
                    error
                }
            },
            PrimaryButtonText = "查找",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
            XamlRoot = ((FrameworkElement)Content).XamlRoot
        };
        IPAddress? target = null;
        dialog.PrimaryButtonClick += (_, args) =>
        {
            var value = input.Text.Trim();
            if (!IPAddress.TryParse(value, out var address) || address.AddressFamily != AddressFamily.InterNetwork ||
                address.ToString() != value || NetworkInterfaceHelper.IsReservedOrVirtualIp(address) ||
                (!NetworkInterfaceHelper.IsPrivateIPv4(address) &&
                 NetworkInterfaceHelper.FindMatchingPhysicalLanEndpoint(address) == null))
            {
                error.Text = "请输入手机的局域网 IPv4 地址，例如 192.168.1.105。";
                args.Cancel = true;
                return;
            }
            target = address;
        };
        try
        {
            if (await ShowContentDialogAsync(dialog) != ContentDialogResult.Primary || target == null) return;
            // IP is a discovery hint. Keep pairing and target selection on the normal device row.
            DeviceCountText.Text = $"正在查找 {target}";
            await _discoveryService.ProbeManualIpAsync(target);
            await Task.Delay(2500);
            if (DeviceCountText.Text == $"正在查找 {target}")
                DeviceCountText.Text = "暂未收到回应，请核对手机 IP 和 Wi-Fi。";
        }
        catch (Exception exception)
        {
            await ShowStatusAsync("查找失败", exception.Message);
        }
    }

    private void NavigateTo(string title, double unusedOffset)
    {
        // Keep only the product name in the native title bar. Page names belong
        // to the navigation/content area and must not replace the app title.
        switch (title)
        {
            case "首页":
                ContentFrame.Navigate(typeof(HomePage));
                break;
            case "文件管理":
                ShowFileManagement();
                return;
            case "设置":
                ContentFrame.Navigate(typeof(SettingsPage));
                break;
            case "个性化":
                ContentFrame.Navigate(typeof(PersonalizationPage));
                break;
            case "笔记":
                ContentFrame.Navigate(typeof(NotesPage));
                break;
            case "待办":
                ContentFrame.Navigate(typeof(TodoPage));
                break;
            case "日历":
                ContentFrame.Navigate(typeof(CalendarPage));
                break;
            case "相册":
                ContentFrame.Navigate(typeof(PhotosPage));
                break;
            case "手机历史通知":
                ContentFrame.Navigate(typeof(NotificationHistoryPage));
                break;
            case "设备操作":
                NavigateToFeature("设备操作", "把常用的跨设备操作集中在这里，避免把入口堆到标题栏。", "请选择一项操作", "\uE72D", "选择文件并发送", "发送文字或链接");
                return;
        }

        PageTitle.Text = title;
    }

    private void NavigateToFeature(string title, string description, string status, string glyph, string? primary = null, string? secondary = null)
    {
        ContentFrame.Navigate(typeof(FeaturePage), new FeaturePageOptions(title, description, status, glyph, primary, secondary));
        PageTitle.Text = title;
    }

    private void AttachConnection(SessionConnection connection)
    {
        _notificationManager.RegisterConnection(connection);
        if (_observedConnections.Add(connection))
        {
            connection.StateChanged += OnConnectionStateChanged;
            connection.Resumed += (_, _) => DispatcherQueue.TryEnqueue(() =>
                ProcessPendingForConnection(connection));
            connection.PeerIdentified += OnPeerIdentified;
        }
        if (_activeConnection?.IsSessionReady != true) _activeConnection = connection;
        if (connection.IsSessionReady && connection.EstablishedPeer is { } peer)
        {
            OnPeerIdentified(connection, peer);
        }
    }

    private void OnPeerIdentified(object? sender, SessionPeerInfo peer)
    {
        if (!DispatcherQueue.HasThreadAccess)
        {
            DispatcherQueue.TryEnqueue(() => OnPeerIdentified(sender, peer));
            return;
        }
        if (_allowClose || sender is not SessionConnection connection || !connection.IsSessionReady) return;
        // Handshakes can complete in parallel after a BLE wake and shell send.
        // Only the session selected by the manager may update WinUI; stale
        // duplicate callbacks must not mutate a disappearing device card.
        if (_sessionManager.ConnectionForDevice(peer.DeviceId) is { } selected &&
            !ReferenceEquals(selected, connection)) return;

        // A disconnect may have happened while this callback waited for WinUI.
        if (IsHistoricalReconnectSuppressed(peer.DeviceId)) return;

        // 用户主动建立的局域网连接即视为授权。保留 TrustStore 作为底层
        // 兼容层，使通知等现有敏感通道继续沿用信任检查。
        _pairingManager.SaveTrustedPeer(peer.DeviceId, peer.Name);
        if (!peer.PairingRequired) _remotePairingCodes.Remove(peer.DeviceId);
        if (_pairingPrompts.TryGetValue(peer.DeviceId, out var prompt) && prompt.IsLoaded) prompt.Hide();

        string remoteAddress = connection.RemoteAddress?.ToString() ?? string.Empty;
        if (!string.IsNullOrWhiteSpace(remoteAddress))
        {
            _registry.UpsertDevice(new DiscoveryMessage
            {
                DeviceId = peer.DeviceId,
                Name = peer.Name,
                Manufacturer = peer.Manufacturer,
                Model = peer.Model,
                Platform = peer.Platform,
                Version = Constants.AppVersion,
                ProtocolVersion = Constants.ProtocolVersion,
                Port = Constants.SessionTcpPort,
                PairingRequired = peer.PairingRequired
            }, remoteAddress);
            _registry.MarkSessionConnected(peer.DeviceId);
        }

        DispatcherQueue.TryEnqueue(() =>
        {
            if (_allowClose || !connection.IsSessionReady) return;
            // The queued work may run after another socket won the race.
            if (_sessionManager.ConnectionForDevice(peer.DeviceId) is { } selected &&
                !ReferenceEquals(selected, connection)) return;
            Device? device = FindDeviceForConnection(connection);
            if (device == null)
            {
                device = new Device
                {
                    DeviceId = peer.DeviceId,
                    Name = string.IsNullOrWhiteSpace(peer.Name) ? "Android 设备" : peer.Name,
                    Manufacturer = peer.Manufacturer,
                    Model = peer.Model,
                    Platform = Enum.TryParse<DevicePlatform>(peer.Platform, true, out var platform)
                        ? platform
                        : DevicePlatform.Android,
                    NetworkAddresses = string.IsNullOrWhiteSpace(remoteAddress)
                        ? new List<string>()
                        : new List<string> { remoteAddress },
                    ConnectionState = ConnectionState.Connected,
                    TrustState = TrustState.Trusted,
                    PairingRequired = peer.PairingRequired
                };
            }
            device.TrustState = TrustState.Trusted;
            device.PairingRequired = peer.PairingRequired;

            // A newly connected phone does not steal focus from a user's
            // selected workspace. First connection is the initial default.
            _deviceWorkspace.AdoptFirstConnected(peer.DeviceId);
            if (_deviceWorkspace.IsSelected(peer.DeviceId))
            {
                _activeConnection = connection;
                SetActiveDevice(device);
                SetHeroDevice(device);
            }
            else RefreshDeviceList(_registry.GetAllDevices());
            var connectedCount = GetPhoneTargets().Count(phone => phone.IsConnected);
            HeaderStatusText.Text = connectedCount > 1 ? $"已连接 {connectedCount} 台手机" : $"已连接 {device.Name}";
            StatusText.Text = $"已建立局域网会话 · {DateTime.Now:HH:mm:ss}";
            ActivityInfoBar.Title = "设备连接正常";
            ActivityInfoBar.Message = $"已连接到 {device.Name}，双向身份握手已完成。";
            ActivityInfoBar.Severity = InfoBarSeverity.Success;
            Home.ApplyThemePalette();
            RefreshExplorerSendMenu();
            if (ReferenceEquals(_activeConnection, connection))
                RefreshCurrentWorkspacePage(connection);
            else if (ContentFrame.Content is NotificationHistoryPage notificationHistory)
                _ = notificationHistory.LoadAsync(SelectedWorkspaceConnection());
            ProcessPendingForConnection(connection);
        });

        // 握手名称可能来自 Android 上一次启动时保存的身份文件。连接真正建立后，
        // 再读取一次 Android 原生设备信息，确保首页显示的是当前手机的市场名称。
        _ = RefreshRemoteDeviceInfoAsync(connection);
    }

    private async Task RefreshRemoteDeviceInfoAsync(SessionConnection connection)
    {
        try
        {
            var info = await _workspaceRemoteClient.LoadDeviceInfoAsync(connection);
            var deviceId = connection.RemoteDeviceId;
            var remoteAddress = connection.RemoteAddress?.ToString();
            if (info == null || string.IsNullOrWhiteSpace(deviceId) ||
                string.IsNullOrWhiteSpace(remoteAddress) ||
                string.IsNullOrWhiteSpace(info.Name))
            {
                return;
            }

            _registry.UpsertDevice(new DiscoveryMessage
            {
                DeviceId = deviceId,
                Name = info.Name,
                Manufacturer = info.Manufacturer,
                Model = info.Model,
                Platform = "android",
                Version = Constants.AppVersion,
                ProtocolVersion = Constants.ProtocolVersion,
                Port = Constants.SessionTcpPort,
                PairingRequired = connection.PeerInfo?.PairingRequired ?? false
            }, remoteAddress);

            DispatcherQueue.TryEnqueue(() =>
            {
                if (!connection.IsSessionReady ||
                    _activeConnection != connection)
                {
                    return;
                }

                var device = FindDeviceForConnection(connection);
                if (device == null) return;
                SetActiveDevice(device);
                SetHeroDevice(device);
                HeaderStatusText.Text = $"已连接 {device.Name}";
                StatusText.Text = $"已建立局域网会话 · {DateTime.Now:HH:mm:ss}";
                ActivityInfoBar.Message = $"已连接到 {device.Name}，已刷新设备名称。";
            });
        }
        catch
        {
            // 旧版本 Android 不支持该工作区命令时，继续使用握手中的名称。
        }
    }

    private void OnConnectionStateChanged(object? sender, SessionState state)
    {
        if (!DispatcherQueue.HasThreadAccess)
        {
            DispatcherQueue.TryEnqueue(() => OnConnectionStateChanged(sender, state));
            return;
        }
        if (sender is not SessionConnection connection)
        {
            return;
        }

        if (_allowClose) return;
        // Queued notifications may describe a state the connection has already left.
        state = connection.State;
        var deviceId = connection.RemoteDeviceId ?? string.Empty;
        if ((state is SessionState.Connected or SessionState.Suspended) &&
            !string.IsNullOrWhiteSpace(deviceId) &&
            _sessionManager.ConnectionForDevice(deviceId) is { } selected &&
            !ReferenceEquals(selected, connection)) return;

        DispatcherQueue.TryEnqueue(() => UpdateHomeSendFileAvailability());
        if (state == SessionState.Suspended)
        {
            _registry.MarkSessionSuspended(deviceId);
            if (ReferenceEquals(_activeConnection, connection))
            {
                DispatcherQueue.TryEnqueue(() =>
                {
                    HeaderStatusText.Text = "后台休眠，等待手机恢复";
                    StatusText.Text = "连接仍保留 · 等待 Android 网络恢复";
                    ActivityInfoBar.Title = "手机暂时休眠";
                    ActivityInfoBar.Message = "手机屏幕关闭或系统进入省电状态，连接会在网络恢复后自动继续。";
                    ActivityInfoBar.Severity = InfoBarSeverity.Informational;
                });
            }
            return;
        }

        if (state == SessionState.Connected)
        {
            _registry.MarkSessionConnected(deviceId);
            if (ReferenceEquals(_activeConnection, connection))
            {
                DispatcherQueue.TryEnqueue(() =>
                {
                    var device = FindDeviceForConnection(connection);
                    if (device == null) return;
                    HeaderStatusText.Text = $"已连接 {device.Name}";
                    StatusText.Text = $"已恢复局域网会话 · {DateTime.Now:HH:mm:ss}";
                    ActivityInfoBar.Title = "设备连接正常";
                    ActivityInfoBar.Message = $"已恢复与 {device.Name} 的局域网会话。";
                    ActivityInfoBar.Severity = InfoBarSeverity.Success;
                });
            }
            return;
        }

        if (state != SessionState.Disconnected)
        {
            return;
        }

        // An unauthenticated/anonymous socket must never be attributed to the
        // currently selected phone; it may belong to another handset.
        var disconnectedDeviceId =
            connection.RemoteDeviceId ?? connection.EstablishedPeer?.DeviceId ?? string.Empty;
        var replacement = string.IsNullOrWhiteSpace(disconnectedDeviceId)
            ? null
            : _sessionManager.ConnectionForDevice(disconnectedDeviceId);
        if (replacement != null && !ReferenceEquals(replacement, connection))
        {
            if (ReferenceEquals(_activeConnection, connection) ||
                string.Equals(
                    _activeDevice?.DeviceId,
                    disconnectedDeviceId,
                    StringComparison.OrdinalIgnoreCase))
            {
                AttachConnection(replacement);
            }
            DispatcherQueue.TryEnqueue(() =>
                RefreshDeviceList(_registry.GetAllDevices()));
            DispatcherQueue.TryEnqueue(RefreshExplorerSendMenu);
            return;
        }

        _registry.MarkSessionDisconnected(disconnectedDeviceId);
        _ = TryAdvertiseBleReconnectAsync(connection);
        DispatcherQueue.TryEnqueue(() =>
        {
            RefreshDeviceList(_registry.GetAllDevices());
            RefreshExplorerSendMenu();
            ScheduleHistoricalReconnect(disconnectedDeviceId);
        });

        var wasActiveConnection = ReferenceEquals(_activeConnection, connection) ||
            string.Equals(
                _activeDevice?.DeviceId,
                disconnectedDeviceId,
                StringComparison.OrdinalIgnoreCase);
        if (!wasActiveConnection)
        {
            // Disconnecting phone B must update the count without changing
            // the selected phone A or its file/notification workspace.
            var remainingPhones = GetPhoneTargets(connectedOnly: true);
            HeaderStatusText.Text = remainingPhones.Count switch
            {
                > 1 => $"已连接 {remainingPhones.Count} 台手机",
                1 => $"已连接 {remainingPhones[0].Name}",
                _ => "局域网就绪"
            };
            RefreshFilePhoneSources();
            if (ContentFrame.Content is NotificationHistoryPage notificationHistory)
                _ = notificationHistory.LoadAsync(SelectedWorkspaceConnection());
        }
        if (wasActiveConnection)
        {
            DispatcherQueue.TryEnqueue(() =>
                ScheduleHistoricalReconnect(disconnectedDeviceId));

            DispatcherQueue.TryEnqueue(() =>
            {
                if (_activeConnection != null && !ReferenceEquals(_activeConnection, connection)) return;
                _activeConnection = null;
                _activeDevice = null;
                // Keep the user's selected phone even when it goes offline.
                // Auto-switching to any remaining connection risks writing
                // the user's notes/tasks to the wrong physical device.
                if (!string.IsNullOrWhiteSpace(_deviceWorkspace.SelectedDeviceId) &&
                    _registry.TryGetDevice(_deviceWorkspace.SelectedDeviceId, out var chosen))
                    _activeDevice = chosen;
                SetHeroDevice(_activeDevice);
                var connectedCount = GetPhoneTargets().Count(phone => phone.IsConnected);
                HeaderStatusText.Text = connectedCount > 0 ? $"已连接 {connectedCount} 台手机" : "局域网就绪";
                StatusText.Text = "设备连接已断开";
                ActivityInfoBar.Title = connectedCount > 0 ? "其他手机仍已连接" : "等待设备连接";
                ActivityInfoBar.Message = "仅断开此手机，不影响其他手机；设备会继续在局域网内被发现。";
                ActivityInfoBar.Severity = InfoBarSeverity.Informational;
                Home.ApplyThemePalette();
                RefreshCurrentWorkspacePage(_activeConnection);
            });
        }
    }

    private async Task TryAdvertiseBleReconnectAsync(SessionConnection connection)
    {
        var peer = connection.EstablishedPeer;
        if (_allowClose || AdbProcessGate.Shared.SessionEnding || _fileWakeActive || _bleRecovery != null ||
            peer == null || !string.Equals(peer.Platform, "android", StringComparison.OrdinalIgnoreCase) ||
            !_trustStore.IsTrusted(peer.DeviceId) || IsHistoricalReconnectSuppressed(peer.DeviceId) ||
            _sessionManager.ConnectionForDevice(peer.DeviceId) != null)
        {
            return;
        }

        var now = Environment.TickCount64;
        // One host beacon can reach multiple associated phones.
        if (_lastBleRecoveryAt is { } last && now - last < 60_000) return;
        using var cancellation = new CancellationTokenSource();
        _bleRecovery = (peer.DeviceId, cancellation);
        try
        {
            // Cover the low-power scan interval while the phone screen is off.
            await _wakeAdvertiser.PublishAsync(_localIdentity.DeviceId,
                WakeAdvertisementKind.Reconnect, TimeSpan.FromSeconds(15), cancellation.Token,
                onStarted: () => _lastBleRecoveryAt = Environment.TickCount64, skipIfBusy: true);
        }
        catch (OperationCanceledException)
        {
            // Manual disconnect or Windows session end.
        }
        finally
        {
            _bleRecovery = null;
        }
    }

    private void RefreshCurrentWorkspacePage(SessionConnection? connection)
    {
        switch (ContentFrame.Content)
        {
            case FileManagementPage:
                _ = RefreshRemoteFilesAsync(_fileCategory, _filePath);
                break;
            case NotesPage notes:
                _ = notes.LoadAsync(connection);
                break;
            case TodoPage todo:
                _ = todo.LoadAsync(connection);
                break;
            case CalendarPage calendar:
                _ = calendar.LoadAsync(connection);
                break;
            case PhotosPage photos:
                _ = photos.LoadAsync(connection);
                break;
            case NotificationHistoryPage notifications:
                _ = notifications.LoadAsync(SelectedWorkspaceConnection());
                break;
        }
    }

    private Device? FindDeviceForConnection(SessionConnection connection)
    {
        if (!string.IsNullOrWhiteSpace(connection.RemoteDeviceId) &&
            _registry.TryGetDevice(connection.RemoteDeviceId, out var identifiedDevice))
        {
            return identifiedDevice;
        }

        string? remoteAddress = connection.RemoteAddress?.ToString();
        if (string.IsNullOrWhiteSpace(remoteAddress))
        {
            return null;
        }

        return _registry.GetAllDevices().FirstOrDefault(device =>
            device.NetworkAddresses.Contains(remoteAddress, StringComparer.OrdinalIgnoreCase));
    }

    private void SetActiveDevice(Device device)
    {
        _activeDevice = device;
        device.ConnectionState = ConnectionState.Connected;
        if (_filePage?.IsPhoneSelected == true &&
            string.Equals(_filePage.SelectedPhoneDeviceId, device.DeviceId, StringComparison.OrdinalIgnoreCase))
        {
            _filePage.StatusText.Text = $"已连接 · {device.Name}";
        }
        RefreshDeviceList(_registry.GetAllDevices());
    }

    private void SetHeroDevice(Device? device)
    {
        RefreshFilePhoneSources();
        RefreshWorkspaceSelectorAndCards();
        UpdateHomeSendFileAvailability();
        if (device == null)
        {
            HeroDeviceName.Text = _localIdentity.Name;
            HeroDeviceDetail.Text = $"本机设备 ID：{ShortId(_localIdentity.DeviceId)} · 局域网服务已启动";
            const string defaultAssetKey = "android-default.jpg";
            if (!Equals(HeroDeviceLogo.Tag, defaultAssetKey))
            {
                HeroDeviceLogo.Tag = defaultAssetKey;
                HeroDeviceLogo.Content = BuildOfficialBrandLogo(string.Empty, string.Empty);
            }
            return;
        }

        HeroDeviceName.Text = device.Name;
        var hasSession = IsDeviceSessionConnected(device);
        var connectionLabel = hasSession && device.ConnectionState == ConnectionState.Suspended
            ? "后台休眠"
            : hasSession
                ? "已连接"
                : device.ConnectionState == ConnectionState.Disconnected
                    ? "离线"
                    : "局域网已发现，尚未建立会话";
        HeroDeviceDetail.Text =
            $"手机设备 · {connectionLabel} · {string.Join(", ", device.NetworkAddresses)}";
        var heroAssetKey = ResolveBrandAsset(device.Manufacturer, $"{device.Model} {device.Name}") ?? "android-default.jpg";
        if (!Equals(HeroDeviceLogo.Tag, heroAssetKey))
        {
            HeroDeviceLogo.Tag = heroAssetKey;
            HeroDeviceLogo.Content = BuildOfficialBrandLogo(device.Manufacturer, $"{device.Model} {device.Name}");
        }
    }

    private void UpdateHomeSendFileAvailability()
    {
        Home.SendFile.IsEnabled = GetPhoneTargets().Any(phone => _trustStore.IsTrusted(phone.DeviceId));
    }

    internal static FrameworkElement BuildOfficialBrandLogo(string manufacturer, string model, double width = 40, double height = 30)
    {
        string assetName = ResolveBrandAsset(manufacturer, model) ?? "android-default.jpg";
        try
        {
            var assetUri = new Uri($"ms-appx:///Assets/Brands/{assetName}");
            ImageSource source = assetName.EndsWith(".svg", StringComparison.OrdinalIgnoreCase)
                ? new SvgImageSource(assetUri)
                : new BitmapImage(assetUri);
            return new Image
            {
                Width = width,
                Height = height,
                Stretch = Stretch.Uniform,
                Source = source
            };
        }
        catch
        {
            // The package can still run if a brand or fallback asset is absent.
        }

        return new SymbolIcon { Symbol = Symbol.Phone, Width = 24, Height = 24 };
    }

    private static string? ResolveBrandAsset(string manufacturer, string model)
    {
        var name = $"{manufacturer} {model}".Trim();
        if (string.IsNullOrWhiteSpace(name)) return null;
        if (name.Contains("honor", StringComparison.OrdinalIgnoreCase)) return "honor.svg";
        if (name.Contains("vivo", StringComparison.OrdinalIgnoreCase)) return "vivo.svg";
        if (name.Contains("xiaomi", StringComparison.OrdinalIgnoreCase) ||
            name.Contains("redmi", StringComparison.OrdinalIgnoreCase) ||
            name.Contains("poco", StringComparison.OrdinalIgnoreCase)) return "xiaomi.svg";
        if (name.Contains("samsung", StringComparison.OrdinalIgnoreCase) ||
            name.Contains("galaxy", StringComparison.OrdinalIgnoreCase)) return "samsung.svg";
        if (name.Contains("huawei", StringComparison.OrdinalIgnoreCase)) return "huawei.svg";
        if (name.Contains("oppo", StringComparison.OrdinalIgnoreCase)) return "oppo.svg";
        return null;
    }

    private void ShowFileManagement()
    {
        // 首页的设备卡片和会话管理器都可能先于窗口字段完成更新。
        // 进入文件管理前把当前可用会话重新绑定，避免出现“首页已连接、
        // 文件管理却认为未连接”的分裂状态。
        _activeConnection = GetConnectedConnection();

        ContentFrame.Navigate(typeof(FileManagementPage));
        PageTitle.Text = "文件管理";
        if (_activeDevice != null) _filePage?.SelectPhone(_activeDevice.DeviceId);
    }

    private void FileCategory_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_restoringFilePhone) return;
        if (FileCategoryList.SelectedItem is not ListViewItem { Tag: string category })
        {
            return;
        }

        _fileCategory = category;
        _filePath = string.Empty;
        ConfigureFileFilters(category);
        _ = RefreshRemoteFilesAsync(category, _filePath);
    }

    private void BtnRefreshFiles_Click(object sender, RoutedEventArgs e)
    {
        _ = RefreshRemoteFilesAsync(_fileCategory, _filePath, forceRefresh: true);
    }

    private void BtnBackRemoteFolder_Click(object sender, RoutedEventArgs e)
    {
        if (_fileCategory != "storage" || string.IsNullOrWhiteSpace(_filePath)) return;

        var normalized = _filePath.Trim('/');
        var separator = normalized.LastIndexOf('/');
        _filePath = separator < 0 ? string.Empty : normalized[..separator];
        _ = RefreshRemoteFilesAsync(_fileCategory, _filePath);
    }

    private void FileFilter_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_restoringFilePhone) return;
        if (_filePage == null || string.IsNullOrWhiteSpace(_fileCategory)) return;
        _ = RefreshRemoteFilesAsync(_fileCategory, _filePath);
    }

    private void ConfigureFileFilters(string category)
    {
        if (_filePage == null) return;
        bool documents = string.Equals(category, "documents", StringComparison.OrdinalIgnoreCase);
        _filePage.TypeFilter.Visibility = documents ? Visibility.Collapsed : Visibility.Visible;
        _filePage.DocumentFilter.Visibility = documents ? Visibility.Visible : Visibility.Collapsed;
        if (documents)
        {
            _filePage.DocumentFilter.SelectedIndex = 0;
        }
        else
        {
            _filePage.TypeFilter.SelectedIndex = 0;
        }
    }

    private void FileViewMode_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_restoringFilePhone) return;
        _filePage?.ApplyViewMode();
        _ = RefreshRemoteFilesAsync(_fileCategory, _filePath);
    }

    private async Task RefreshRemoteFilesAsync(string category, string path, bool forceRefresh = false)
    {
        var filePage = _filePage;
        if (filePage == null) return;

        if (!filePage.IsPhoneSelected) return;

        if (filePage.SelectedPhoneDeviceId is { } sourceId)
            _phoneBrowserStates[sourceId] = new(category, path, filePage.ViewMode.SelectedIndex,
                filePage.TypeFilter.SelectedIndex, filePage.DocumentFilter.SelectedIndex, filePage.SortOptions.SelectedIndex);

        filePage.SetLocation(category, path);

        // Update the visible status before any control-state mutation. This
        // also makes lifecycle failures observable instead of silently leaving
        // the original "等待连接" placeholder forever.
        filePage.StatusText.Text = "正在检查设备连接…";
        filePage.ExitSelectionMode();
        var generation = Interlocked.Increment(ref _fileLoadGeneration);
        _fileLoadingCancellation?.Cancel();
        _fileLoadingCancellation?.Dispose();
        var cancellation = new CancellationTokenSource();
        _fileLoadingCancellation = cancellation;
        _visibleFileEntries = Array.Empty<RemoteFileEntry>();
        _loadedFileCount = 0;
        _remoteFileOffset = 0;
        _remoteFileTotal = 0;
        _fileBatchLoading = false;

        var connection = GetConnectedConnection();
        if (connection == null)
        {
            ClearFileItemViews();
            filePage.ShowPhoneDisconnectedState();
            filePage.ReconnectPhone.Visibility = filePage.SelectedPhoneDeviceId == null ? Visibility.Collapsed : Visibility.Visible;
            FileManagementStatusText.Text = filePage.SelectedPhoneDeviceId == null ? "请先连接手机"
                : _cloudRelaySettings.IsConfigured ? "此手机已离线，发送时可等它上线或尝试云中转。"
                : "此手机已离线，发送的文件会排队等待它上线。";
            return;
        }
        filePage.HidePhoneDisconnectedState();
        filePage.ReconnectPhone.Visibility = Visibility.Collapsed;

        _activeConnection = connection;

        FileManagementStatusText.Text = "正在读取手机文件…";
        FilePathText.Text = category == "storage"
            ? string.IsNullOrWhiteSpace(path)
                ? "手机存储 · /storage/emulated/0/"
                : "手机存储 · /storage/emulated/0/" + path + "/"
            : FileCategoryName(category);
        if (_filePage != null)
        {
            _filePage.NavigateBack.Visibility = category == "storage" &&
                !string.IsNullOrWhiteSpace(path)
                ? Visibility.Visible
                : Visibility.Collapsed;
        }
        ShowFileLoadingState();

        try
        {
            var page = await _workspaceRemoteClient.BrowseFilesPageAsync(
                connection,
                category,
                path,
                offset: 0,
                limit: InitialFileBatchSize,
                forceRefresh);
            cancellation.Token.ThrowIfCancellationRequested();
            if (generation != _fileLoadGeneration) return;

            _remoteFileOffset = Math.Max(page.ScannedCount, page.Entries.Count);
            _remoteFileTotal = page.Total;
            var visibleEntries = ApplyFileFilters(page.Entries, category);
            _visibleFileEntries = visibleEntries;
            _loadedFileCount = 0;
            ClearFileItemViews();

            if (page.Total == 0 || (visibleEntries.Count == 0 && _remoteFileOffset >= _remoteFileTotal))
            {
                string message = "这个分类暂时没有可显示的内容。";
                ShowEmptyFileState(message);
                FileManagementStatusText.Text = "已识别 0 项";
                return;
            }

            await AppendNextFileBatchAsync(generation, cancellation.Token);
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested)
        {
            // A newer category/filter request owns the UI now.
        }
        catch (Exception exception)
        {
            if (generation != _fileLoadGeneration) return;
            ShowFileErrorState(exception.Message);
            FileManagementStatusText.Text = "读取手机文件失败";
        }
    }

    private void ShowFileLoadingState()
    {
        ClearFileItemViews();
        FileListView.Items.Add(new HandCursorListViewItem
        {
            IsHitTestVisible = false,
            Content = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                Spacing = 10,
                Padding = new Thickness(12, 18, 12, 18),
                Children =
                {
                    new ProgressRing { IsActive = true, Width = 22, Height = 22 },
                    new TextBlock
                    {
                        Text = "正在从手机读取文件清单…",
                        VerticalAlignment = VerticalAlignment.Center
                    }
                }
            }
        });
        _filePage?.GridFiles.Items.Add(new HandCursorGridViewItem
        {
            IsHitTestVisible = false,
            Content = new StackPanel
            {
                Spacing = 8,
                Padding = new Thickness(20),
                Children =
                {
                    new ProgressRing { IsActive = true, Width = 22, Height = 22 },
                    new TextBlock { Text = "正在读取…" }
                }
            }
        });
    }

    private void ClearFileItemViews()
    {
        FileListView.Items.Clear();
        _filePage?.GridFiles.Items.Clear();
    }

    private void ShowEmptyFileState(string message)
    {
        FileListView.Items.Add(new HandCursorListViewItem
        {
            IsHitTestVisible = false,
            Content = ThemeBrushes.Text(new TextBlock
            {
                Text = message,
                TextWrapping = TextWrapping.Wrap,
                Padding = new Thickness(12, 18, 12, 18),
                Foreground = ThemeBrushes.Secondary(PageRoot)
            })
        });
        _filePage?.GridFiles.Items.Add(new HandCursorGridViewItem
        {
            IsHitTestVisible = false,
            Content = ThemeBrushes.Text(new TextBlock
            {
                Text = message,
                TextWrapping = TextWrapping.Wrap,
                Padding = new Thickness(20),
                Foreground = ThemeBrushes.Secondary(PageRoot)
            })
        });
    }

    private void ShowFileErrorState(string message)
    {
        ClearFileItemViews();
        FileListView.Items.Add(new HandCursorListViewItem
        {
            IsHitTestVisible = false,
            Content = new TextBlock
            {
                Text = $"读取失败：{message}",
                TextWrapping = TextWrapping.Wrap,
                Padding = new Thickness(12, 18, 12, 18),
                Foreground = (Brush)Application.Current.Resources["SystemFillColorCriticalBrush"]
            }
        });
        _filePage?.GridFiles.Items.Add(new HandCursorGridViewItem
        {
            IsHitTestVisible = false,
            Content = new TextBlock
            {
                Text = $"读取失败：{message}",
                TextWrapping = TextWrapping.Wrap,
                Padding = new Thickness(20),
                Foreground = (Brush)Application.Current.Resources["SystemFillColorCriticalBrush"]
            }
        });
    }

    private async Task AppendNextFileBatchAsync(
        int? expectedGeneration = null,
        CancellationToken? expectedCancellation = null)
    {
        var generation = expectedGeneration ?? _fileLoadGeneration;
        var cancellation = expectedCancellation ?? _fileLoadingCancellation?.Token ?? default;
        if (_fileBatchLoading ||
            generation != _fileLoadGeneration ||
            cancellation.IsCancellationRequested ||
            (_loadedFileCount >= _visibleFileEntries.Count &&
                _remoteFileOffset >= _remoteFileTotal))
        {
            return;
        }

        _fileBatchLoading = true;
        try
        {
            while (_loadedFileCount >= _visibleFileEntries.Count &&
                _remoteFileOffset < _remoteFileTotal)
            {
                var connection = GetConnectedConnection();
                if (connection == null) return;

                var nextPage = await _workspaceRemoteClient.BrowseFilesPageAsync(
                    connection,
                    _fileCategory,
                    _filePath,
                    _remoteFileOffset,
                    AdditionalFileBatchSize);
                cancellation.ThrowIfCancellationRequested();
                if (generation != _fileLoadGeneration) return;

                var scannedCount = Math.Max(nextPage.ScannedCount, nextPage.Entries.Count);
                if (scannedCount <= 0)
                {
                    _remoteFileOffset = _remoteFileTotal;
                    break;
                }

                _remoteFileTotal = Math.Max(_remoteFileTotal, nextPage.Total);
                _remoteFileOffset = Math.Min(_remoteFileTotal, _remoteFileOffset + scannedCount);
                _visibleFileEntries = _visibleFileEntries
                    .Concat(ApplyFileFilters(nextPage.Entries, _fileCategory))
                    .ToArray();
            }

            var start = _loadedFileCount;
            var batchSize = start == 0 ? InitialFileBatchSize : AdditionalFileBatchSize;
            var batch = _visibleFileEntries
                .Skip(start)
                .Take(batchSize)
                .ToList();
            var gridMode = _filePage?.IsGridMode == true;
            var appended = 0;

            foreach (var entry in batch)
            {
                cancellation.ThrowIfCancellationRequested();
                if (generation != _fileLoadGeneration) return;

                if (!gridMode)
                {
                    var listItem = new HandCursorListViewItem
                    {
                        Tag = entry,
                        Content = BuildRemoteFileRow(entry)
                    };
                    ConfigureRemoteFileItem(listItem, entry);
                    FileListView.Items.Add(listItem);
                }
                else
                {
                    var tile = BuildRemoteFileTile(entry);
                    if (tile.Thumbnail != null)
                    {
                        tile.Thumbnail.Tag = new FileThumbnailRequestState(
                            entry,
                            generation,
                            cancellation);
                        tile.Thumbnail.Loaded += FileThumbnail_Loaded;
                    }
                    var gridItem = new HandCursorGridViewItem
                    {
                        Tag = entry,
                        Content = tile.Tile
                    };
                    ConfigureRemoteFileItem(gridItem, entry);
                    _filePage?.GridFiles.Items.Add(gridItem);
                }

                appended++;
                if (appended % 40 == 0)
                {
                    // Allow WinUI to measure the newly appended virtualized
                    // containers before the next chunk is added.
                    await Task.Yield();
                }
            }

            _loadedFileCount += batch.Count;
            if (batch.Count == 0 && _loadedFileCount == 0 && _remoteFileOffset >= _remoteFileTotal)
            {
                var recentFilterSummary = GetRecentFileFilterSummary();
                ShowEmptyFileState(recentFilterSummary.Length > 0
                    ? $"没有可显示的文件（{recentFilterSummary}）。"
                    : "这个分类暂时没有可显示的内容。");
            }
            var loadingSuffix = _remoteFileOffset < _remoteFileTotal
                ? $" · 已扫描 {_remoteFileOffset}/{_remoteFileTotal} 项，继续滚动加载"
                : " · 已加载全部";
            var recentFileFilterSummary = GetRecentFileFilterSummary();
            FileManagementStatusText.Text =
                $"已显示 {_visibleFileEntries.Count} 项" +
                (recentFileFilterSummary.Length > 0 ? $" · {recentFileFilterSummary}" : string.Empty) +
                loadingSuffix;
            _filePage?.ResetNearEndTrigger();
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested)
        {
            // The current listing was replaced by another category/filter.
        }
        finally
        {
            if (generation == _fileLoadGeneration) _fileBatchLoading = false;
        }
    }

    private Grid BuildRemoteFileRow(RemoteFileEntry entry)
    {
        var row = new Grid
        {
            MinHeight = 58,
            ColumnSpacing = 12,
            Padding = new Thickness(4, 6, 4, 6)
        };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(42) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var icon = new FontIcon
        {
            Glyph = FileGlyph(entry),
            FontSize = 22,
            Foreground = entry.IsDirectory
                ? FolderBrush()
                : ThemeBrushes.Primary(PageRoot),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        };
        Grid.SetColumn(icon, 0);
        row.Children.Add(icon);

        var details = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
        details.Children.Add(new TextBlock
        {
            Text = entry.Name,
            FontSize = 14,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            TextTrimming = TextTrimming.CharacterEllipsis
        });
        details.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = entry.IsDirectory
                ? "文件夹"
                : $"{entry.MimeType} · {FormatBytes(entry.SizeBytes)}",
            FontSize = 12,
            Foreground = ThemeBrushes.Secondary(PageRoot),
            TextTrimming = TextTrimming.CharacterEllipsis
        }));
        Grid.SetColumn(details, 1);
        row.Children.Add(details);

        var date = ThemeBrushes.Text(new TextBlock
        {
            Text = FormatUnixMilliseconds(entry.ModifiedAt),
            FontSize = 12,
            Foreground = ThemeBrushes.Secondary(PageRoot),
            VerticalAlignment = VerticalAlignment.Center
        });
        Grid.SetColumn(date, 2);
        row.Children.Add(date);
        return row;
    }

    private (Grid Tile, Image? Thumbnail) BuildRemoteFileTile(RemoteFileEntry entry)
    {
        Image? thumbnail = null;
        FrameworkElement visual;
        if (!entry.IsDirectory && IsPreviewableMediaEntry(entry))
        {
            thumbnail = new Image
            {
                Width = 116,
                Height = 78,
                Stretch = Stretch.UniformToFill,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center
            };
            visual = new Border
            {
                Width = 124,
                Height = 86,
                CornerRadius = ThemeBrushes.CornerRadius,
                Background = ThemeBrushes.MutedSurface(PageRoot),
                Child = thumbnail
            };
        }
        else
        {
            var icon = new FontIcon
            {
                Glyph = FileGlyph(entry),
                FontSize = entry.IsDirectory ? 38 : 28,
                Foreground = entry.IsDirectory
                    ? FolderBrush()
                    : ThemeBrushes.Primary(PageRoot)
            };
            visual = entry.IsDirectory
                ? icon
                : new Border
                {
                    Width = 56,
                    Height = 56,
                    CornerRadius = ThemeBrushes.CornerRadius,
                    // 文件图标使用 Windows 的中性图标底，不把音频文件渲染成
                    // 一块突兀的蓝色卡片；文件类型仍由 glyph 区分。
                    Background = ThemeBrushes.MutedSurface(PageRoot),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Child = icon
                };
        }
        var panel = new StackPanel
        {
            Width = 148,
            Spacing = 8,
            Padding = new Thickness(8),
            HorizontalAlignment = HorizontalAlignment.Center
        };
        panel.Children.Add(visual);
        panel.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = entry.Name,
            FontSize = 14,
            TextAlignment = TextAlignment.Center,
            TextTrimming = TextTrimming.CharacterEllipsis
        }));
        panel.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = entry.IsDirectory ? "文件夹" : FormatBytes(entry.SizeBytes),
            FontSize = 12,
            Foreground = ThemeBrushes.Secondary(PageRoot),
            TextAlignment = TextAlignment.Center
        }));
        return (new Grid { MinHeight = 144, Children = { panel } }, thumbnail);
    }

    private static bool IsImageEntry(RemoteFileEntry entry) =>
        entry.MimeType.StartsWith("image/", StringComparison.OrdinalIgnoreCase) ||
        new[] { ".jpg", ".jpeg", ".png", ".webp", ".gif", ".heic", ".heif" }
            .Contains(Path.GetExtension(entry.Name), StringComparer.OrdinalIgnoreCase);

    private static bool IsVideoEntry(RemoteFileEntry entry) =>
        entry.MimeType.StartsWith("video/", StringComparison.OrdinalIgnoreCase) ||
        new[] { ".mp4", ".mkv", ".mov", ".avi", ".webm", ".3gp", ".m4v" }
            .Contains(Path.GetExtension(entry.Name), StringComparer.OrdinalIgnoreCase);

    private static bool IsPreviewableMediaEntry(RemoteFileEntry entry) =>
        IsImageEntry(entry) || IsVideoEntry(entry);

    private static bool IsMp3Entry(RemoteFileEntry entry) =>
        entry.MimeType.Equals("audio/mpeg", StringComparison.OrdinalIgnoreCase) ||
        string.Equals(Path.GetExtension(entry.Name), ".mp3", StringComparison.OrdinalIgnoreCase);

    private static string FileGlyph(RemoteFileEntry entry) =>
        entry.IsDirectory
            ? "\uE8B7"
            : IsMp3Entry(entry)
                ? "\uE8D6"
                : "\uE7C3";

    private void ConfigureRemoteFileItem(FrameworkElement item, RemoteFileEntry entry)
    {
        item.DoubleTapped += RemoteFileItem_DoubleTapped;
        item.ContextFlyout = BuildRemoteFileContextMenu(entry);
        if (entry.IsDirectory && _fileCategory == "storage")
        {
            _filePage?.ConfigureFolderDrop(item, entry);
        }
        else if (!entry.IsDirectory && IsImageEntry(entry))
        {
            // The item provides a real StorageFile to Explorer instead of a
            // custom text payload, so it can be dropped on the desktop or any
            // other Windows folder.
            item.CanDrag = true;
            item.DragStarting += RemoteFileItem_DragStarting;
        }
    }

    private async void RemoteFileItem_DoubleTapped(object sender, DoubleTappedRoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: RemoteFileEntry entry }) return;
        e.Handled = true;
        if (_filePage?.IsSelectionMode == true) return;
        if (entry.IsDirectory && _fileCategory == "storage")
        {
            _filePath = entry.RelativePath;
            await RefreshRemoteFilesAsync(_fileCategory, _filePath);
            return;
        }

        if (IsImageEntry(entry))
        {
            await ShowRemoteImagePreviewAsync(entry);
            return;
        }

        if (IsVideoEntry(entry))
        {
            await ShowRemoteVideoPreviewAsync(entry);
            return;
        }

        if (IsAudioEntry(entry))
        {
            await ShowRemoteAudioPreviewAsync(entry);
        }
    }

    private void RemoteFileItem_DragStarting(UIElement sender, DragStartingEventArgs args)
    {
        if (sender is not FrameworkElement { Tag: RemoteFileEntry entry } ||
            entry.IsDirectory ||
            !IsImageEntry(entry))
        {
            args.Cancel = true;
            return;
        }

        var connection = GetFileConnection(entry);
        if (connection == null || string.IsNullOrWhiteSpace(entry.Uri))
        {
            args.Cancel = true;
            return;
        }

        try
        {
            ShowInternalRemoteDragCancelZone();
            args.Data.Properties[HingeDragMetadata.InternalRemoteFile] = true;
            args.Data.RequestedOperation = DataPackageOperation.Copy;
            args.Data.Properties.Title = entry.Name;
            args.Data.SetDataProvider(
                StandardDataFormats.StorageItems,
                request => ProvideRemoteStorageItemsAsync(
                    request,
                    connection,
                    entry.Uri,
                    entry.Name));
        }
        catch
        {
            HideInternalRemoteDragCancelZone();
            args.Cancel = true;
        }
    }

    private async void ProvideRemoteStorageItemsAsync(
        DataProviderRequest request,
        SessionConnection connection,
        string uri,
        string displayName)
    {
        var deferral = request.GetDeferral();
        try
        {
            var bytes = await _workspaceRemoteClient.LoadPhotoBytesAsync(connection, uri);
            if (bytes is not { Length: > 0 })
            {
                request.SetData(Array.Empty<StorageFile>());
                return;
            }

            var cacheDirectory = Path.Combine(Path.GetTempPath(), "Hinge", "DragCache");
            Directory.CreateDirectory(cacheDirectory);
            var safeName = string.Join("_", displayName.Split(Path.GetInvalidFileNameChars()));
            if (string.IsNullOrWhiteSpace(safeName)) safeName = "手机图片.jpg";
            var tempPath = Path.Combine(cacheDirectory, $"{Guid.NewGuid():N}_{safeName}");
            await File.WriteAllBytesAsync(tempPath, bytes);
            var file = await StorageFile.GetFileFromPathAsync(tempPath);
            request.SetData(new[] { file });
        }
        catch (Exception exception)
        {
            request.SetData(Array.Empty<StorageFile>());
            DispatcherQueue.TryEnqueue(() => StatusText.Text = $"文件拖出失败：{exception.Message}");
        }
        finally
        {
            deferral.Complete();
        }
    }

    private async Task ShowRemoteImagePreviewAsync(RemoteFileEntry entry)
    {
        try
        {
            var receivedPath = await ReceiveRemotePreviewFileAsync(entry, "正在读取图片预览…");
            await LaunchMediaFileAsync(entry, receivedPath, "图片");
        }
        catch (Exception exception)
        {
            await ShowDialogAsync("图片打开失败", exception.Message, false);
        }
    }

    private async Task<string> ReceiveRemoteFileAsync(
        RemoteFileEntry entry,
        string progressText,
        string? destinationDirectory = null)
    {
        var connection = GetFileConnection(entry);
        await _remoteMediaReceiveGate.WaitAsync();
        try
        {
            if (connection?.IsSessionReady != true)
            {
                throw new InvalidOperationException("设备会话已断开，请重新连接手机。");
            }
            if (string.IsNullOrWhiteSpace(entry.Uri))
            {
                throw new InvalidOperationException("手机没有返回这个文件的有效地址。");
            }
            if (_pendingRemoteMedia != null)
            {
                throw new InvalidOperationException("另一个文件正在接收，请稍后再试。");
            }

            if (_filePage?.IsPhoneSelected == true &&
                string.Equals(_filePage.SelectedPhoneDeviceId, connection.RemoteDeviceId, StringComparison.OrdinalIgnoreCase))
            {
                _filePage.StatusText.Text = progressText;
            }
            var completion = new TaskCompletionSource<string>(
                TaskCreationOptions.RunContinuationsAsynchronously);
            _pendingRemoteMedia = completion;
            _pendingRemoteMediaName = entry.Name;
            _pendingRemoteMediaDeviceId = connection.RemoteDeviceId;
            var targetDirectory = destinationDirectory ?? _receiveDirectory;
            using var incomingDirectory = _transferManager.RegisterIncomingDirectory(
                entry.Name,
                targetDirectory,
                connection.RemoteDeviceId);
            try
            {
                await _workspaceRemoteClient.SendMediaToComputerAsync(
                    connection,
                    entry.Uri,
                    entry.Name,
                    entry.MimeType);
                return await completion.Task.WaitAsync(TimeSpan.FromMinutes(2));
            }
            finally
            {
                if (ReferenceEquals(_pendingRemoteMedia, completion))
                {
                    _pendingRemoteMedia = null;
                    _pendingRemoteMediaName = null;
                    _pendingRemoteMediaDeviceId = null;
                }
            }
        }
        finally
        {
            _remoteMediaReceiveGate.Release();
        }
    }

    private async Task<string> ReceiveRemotePreviewFileAsync(
        RemoteFileEntry entry,
        string progressText,
        bool readPhotoDirectly = false)
    {
        var location = _previewCache.GetLocation(new RemoteFileEntry
        {
            Name = entry.Name, Uri = (entry.SourceDeviceId.Length > 0 ? entry.SourceDeviceId : GetFileConnection(entry)?.RemoteDeviceId) + ":" + entry.Uri,
            SizeBytes = entry.SizeBytes, ModifiedAt = entry.ModifiedAt
        });
        if (_previewCache.IsUsable(location, entry.SizeBytes))
        {
            return location.FilePath;
        }

        _previewCache.Prepare(location);
        try
        {
            // Leave room for base64 and the JSON envelope on legacy 16 MiB sessions.
            if (readPhotoDirectly && entry.SizeBytes is > 0 and <= 8 * 1024 * 1024 &&
                GetFileConnection(entry) is { IsSessionReady: true } connection)
            {
                byte[]? bytes = null;
                App.LogLifecycle("album-photo-read-begin method=preview");
                try
                {
                    bytes = await _workspaceRemoteClient.LoadPhotoPreviewBytesAsync(connection, entry.Uri);
                }
                catch (Exception exception)
                {
                    App.LogLifecycle($"album-photo-read-fallback type={exception.GetType().Name}");
                }

                if (bytes?.LongLength == entry.SizeBytes)
                {
                    var stagingPath = location.FilePath + "." + Guid.NewGuid().ToString("N") + ".part";
                    await File.WriteAllBytesAsync(stagingPath, bytes);
                    File.Move(stagingPath, location.FilePath, overwrite: true);
                    _previewCache.Prune(location.Directory);
                    App.LogLifecycle("album-photo-read-complete method=preview");
                    return location.FilePath;
                }
            }

            if (readPhotoDirectly) App.LogLifecycle("album-photo-read-begin method=transfer");
            var receivedPath = await ReceiveRemoteFileAsync(
                entry,
                progressText,
                location.Directory);
            _previewCache.Prune(location.Directory);
            return receivedPath;
        }
        catch
        {
            _previewCache.Remove(location);
            throw;
        }
    }

    private async Task SaveSelectedFilesAsync(IReadOnlyList<RemoteFileEntry> entries)
    {
        var generation = _fileLoadGeneration;
        var connection = entries.Count > 0 ? GetFileConnection(entries[0]) : null;
        if (connection == null)
        {
            await ShowDialogAsync("无法保存", "设备会话已断开，请重新连接手机。", false);
            return;
        }

        var completed = 0;
        var failures = new List<string>();
        foreach (var entry in entries)
        {
            try
            {
                await ReceiveRemoteFileAsync(
                    entry,
                    $"正在保存 {completed + 1}/{entries.Count} 个文件…",
                    _receiveDirectory);
                completed++;
            }
            catch (Exception exception)
            {
                failures.Add($"{entry.Name}：{exception.Message}");
            }
        }

        var destination = _receiveDirectory;
        if (generation == _fileLoadGeneration)
        {
            _filePage?.ExitSelectionMode();
            FileManagementStatusText.Text = failures.Count == 0
                ? $"已保存 {completed} 个文件到 {destination}"
                : $"已保存 {completed} 个文件，{failures.Count} 个失败";
        }
        if (failures.Count > 0)
        {
            await ShowDialogAsync(
                "部分文件保存失败",
                string.Join("\n", failures.Take(6)),
                false);
        }
    }

    private async Task ShowRemoteVideoPreviewAsync(RemoteFileEntry entry)
    {
        try
        {
            var receivedPath = await ReceiveRemotePreviewFileAsync(entry, "正在读取视频预览…");
            await ShowVideoFilePreviewAsync(entry, receivedPath);
        }
        catch (Exception exception)
        {
            await ShowDialogAsync("视频读取失败", exception.Message, false);
        }
    }

    private async Task ShowVideoFilePreviewAsync(RemoteFileEntry entry, string filePath)
    {
        await LaunchMediaFileAsync(entry, filePath, "视频");
    }

    private async Task ShowRemoteAudioPreviewAsync(RemoteFileEntry entry)
    {
        try
        {
            var receivedPath = await ReceiveRemotePreviewFileAsync(entry, "正在读取音频预览…");
            await ShowAudioFilePreviewAsync(entry, receivedPath);
        }
        catch (Exception exception)
        {
            await ShowDialogAsync("音频播放失败", exception.Message, false);
        }
    }

    private async Task ShowAudioFilePreviewAsync(RemoteFileEntry entry, string filePath)
    {
        await LaunchMediaFileAsync(entry, filePath, "音频");
    }

    private async Task LaunchMediaFileAsync(
        RemoteFileEntry entry,
        string filePath,
        string typeName)
    {
        try
        {
            var localFile = await StorageFile.GetFileFromPathAsync(filePath);
            // Metadata is requested in parallel with opening the cached file.
            // A slow or older Android peer must never block the user's default
            // Windows media app from launching.
            var metadataTask = TryLoadRemoteMediaMetadataAsync(entry);
            // Let Windows choose the registered native media handler. This
            // avoids hosting a second MediaPlayerElement window in Hinge
            // Suite, so closing playback cannot race the main window's
            // dispatcher or leave an audio/video graph running in-process.
            var launched = await Launcher.LaunchFileAsync(localFile);
            if (!launched)
            {
                using var process = System.Diagnostics.Process.Start(
                    new System.Diagnostics.ProcessStartInfo
                    {
                        FileName = filePath,
                        UseShellExecute = true
                    });
                launched = process != null;
            }

            if (launched)
            {
                var metadata = await metadataTask;
                var description = FormatRemoteMediaMetadata(metadata);
                var status = string.IsNullOrWhiteSpace(description)
                    ? $"已交给 Windows 默认应用打开：{entry.Name}"
                    : $"已交给 Windows 默认应用打开：{entry.Name} · {description}";
                if (_filePage != null)
                {
                    _filePage.StatusText.Text = status;
                }
                return;
            }

            await ShowDialogAsync(
                $"无法打开{typeName}",
                $"Windows 没有找到可以打开“{entry.Name}”的默认媒体播放器。",
                false);
        }
        catch (Exception exception)
        {
            await ShowDialogAsync($"无法打开{typeName}", exception.Message, false);
        }
    }

    private async Task<RemoteMediaMetadata?> TryLoadRemoteMediaMetadataAsync(
        RemoteFileEntry entry)
    {
        var connection = GetFileConnection(entry);
        if (connection == null || string.IsNullOrWhiteSpace(entry.Uri)) return null;
        try
        {
            return await _workspaceRemoteClient.LoadMediaMetadataAsync(
                connection,
                entry.Uri,
                entry.Name,
                entry.MimeType);
        }
        catch
        {
            // Metadata is enhancement-only. Opening the user's default app
            // must continue to work with older APKs or restricted providers.
            return null;
        }
    }

    private static string FormatRemoteMediaMetadata(RemoteMediaMetadata? metadata)
    {
        if (metadata == null) return string.Empty;
        var parts = new List<string>();
        if (metadata.Width > 0 && metadata.Height > 0)
        {
            parts.Add($"{metadata.Width}×{metadata.Height}");
        }
        if (metadata.DurationMs > 0)
        {
            var duration = TimeSpan.FromMilliseconds(metadata.DurationMs);
            parts.Add(duration.TotalHours >= 1
                ? duration.ToString(@"h\:mm\:ss")
                : duration.ToString(@"m\:ss"));
        }
        if (metadata.Bitrate > 0)
        {
            parts.Add($"{metadata.Bitrate / 1000} kbps");
        }
        var camera = string.Join(" ", new[] { metadata.CameraMake, metadata.CameraModel }
            .Where(value => !string.IsNullOrWhiteSpace(value)));
        if (!string.IsNullOrWhiteSpace(camera)) parts.Add(camera);
        if (!string.IsNullOrWhiteSpace(metadata.Artist)) parts.Add(metadata.Artist);
        return string.Join(" · ", parts);
    }

    private async Task SaveRemoteImageAsync(RemoteFileEntry entry, SessionConnection connection)
        => await SaveRemoteMediaAsync(entry, connection, "图片");

    private async Task SaveRemoteMediaAsync(RemoteFileEntry entry, SessionConnection connection, string typeName)
    {
        var picker = new FileSavePicker
        {
            SuggestedFileName = Path.GetFileNameWithoutExtension(entry.Name)
        };
        var extension = Path.GetExtension(entry.Name);
        if (string.IsNullOrWhiteSpace(extension)) extension = typeName == "视频" ? ".mp4" : ".jpg";
        picker.FileTypeChoices.Add(typeName, new List<string> { extension });
        InitializeWithWindow.Initialize(
            picker,
            WindowNative.GetWindowHandle((App.Current as App)?.MainWindow ?? this));
        var file = await picker.PickSaveFileAsync();
        if (file == null) return;

        try
        {
            var bytes = await _workspaceRemoteClient.LoadPhotoBytesAsync(connection, entry.Uri);
            if (bytes is not { Length: > 0 }) throw new InvalidOperationException("手机没有返回文件数据。");
            await FileIO.WriteBytesAsync(file, bytes);
            FileManagementStatusText.Text = $"{typeName}已保存：{file.Path}";
        }
        catch (Exception exception)
        {
            await ShowDialogAsync($"保存{typeName}失败", exception.Message, false);
        }
    }

    private Brush FolderBrush() => ThemeBrushes.Accent(PageRoot);

    private static int GetFileThumbnailConcurrency()
    {
        var processorCount = Math.Max(1, Environment.ProcessorCount);
        var memory = GC.GetGCMemoryInfo();
        var memoryPressure = memory.TotalAvailableMemoryBytes > 0 &&
            memory.MemoryLoadBytes > memory.TotalAvailableMemoryBytes * 3 / 4;
        if (memoryPressure) return Math.Min(3, processorCount);
        return processorCount switch
        {
            >= 16 => 10,
            >= 8 => 8,
            >= 4 => 6,
            _ => 4
        };
    }

    private async Task LoadRemoteFileThumbnailAsync(
        Image image,
        RemoteFileEntry entry,
        int generation,
        CancellationToken cancellation)
    {
        var acquired = false;
        try
        {
            await _fileThumbnailGate.WaitAsync(cancellation);
            acquired = true;
            if (generation != _fileLoadGeneration || cancellation.IsCancellationRequested ||
                string.IsNullOrWhiteSpace(entry.Uri))
            {
                return;
            }

            var connection = GetFileConnection(entry);
            if (connection == null) return;
            var bytes = await _workspaceRemoteClient.LoadPhotoThumbnailBytesAsync(
                connection,
                entry.Uri);
            if (bytes is not { Length: > 0 } ||
                generation != _fileLoadGeneration ||
                cancellation.IsCancellationRequested)
            {
                return;
            }
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(bytes.AsBuffer());
            stream.Seek(0);
            var bitmap = new BitmapImage();
            await bitmap.SetSourceAsync(stream);
            if (generation != _fileLoadGeneration || cancellation.IsCancellationRequested)
            {
                return;
            }
            image.Source = bitmap;
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested)
        {
            // The request is stale after a navigation/filter change.
        }
        catch
        {
            // A missing/unsupported thumbnail keeps the file tile usable.
        }
        finally
        {
            if (acquired) _fileThumbnailGate.Release();
        }
    }

    private void FileListView_ItemClick(object sender, ItemClickEventArgs e)
    {
        RemoteFileEntry? entry = e.ClickedItem switch
        {
            ListViewItem { Tag: RemoteFileEntry listEntry } => listEntry,
            GridViewItem { Tag: RemoteFileEntry gridEntry } => gridEntry,
            _ => null
        };
        if (entry == null)
        {
            return;
        }

        if (_filePage?.IsSelectionMode == true)
        {
            // In selection mode a single click only changes the selection;
            // opening folders or files remains a double-click action in the
            // normal browsing mode.
            return;
        }

        if (entry.IsDirectory && _fileCategory == "storage")
        {
            _filePath = entry.RelativePath;
            _ = RefreshRemoteFilesAsync(_fileCategory, _filePath);
            return;
        }

        // Images are opened by an explicit double-click so the first click
        // does not interrupt the preview with a metadata dialog.
        if (IsImageEntry(entry)) return;

        _ = ShowDialogAsync(
            entry.Name,
            $"类型：{entry.MimeType}\n大小：{FormatBytes(entry.SizeBytes)}\n位置：{entry.RelativePath}",
            false);
    }

    private IReadOnlyList<RemoteFileEntry> ApplyFileFilters(
        IReadOnlyList<RemoteFileEntry> entries,
        string category)
    {
        string typeFilter = SelectedTag(_filePage?.TypeFilter);
        string documentFilter = SelectedTag(_filePage?.DocumentFilter);
        string sort = SelectedTag(_filePage?.SortOptions, "timeDesc");

        IEnumerable<RemoteFileEntry> filtered = entries;
        if (category.Equals("recent", StringComparison.OrdinalIgnoreCase))
        {
            // A MediaStore provider can accidentally return a directory as a
            // zero-byte record. Recent files must never surface directories;
            // directory navigation remains available in phone storage.
            filtered = filtered.Where(entry => !entry.IsDirectory &&
                !RecentFileFilterRules.ShouldHide(
                    entry.Name,
                    entry.RelativePath,
                    entry.MimeType,
                    entry.SizeBytes));
        }
        if (category.Equals("documents", StringComparison.OrdinalIgnoreCase))
        {
            filtered = filtered.Where(entry =>
                entry.IsDirectory || MatchesDocumentFilter(entry, documentFilter));
        }
        else if (!string.Equals(typeFilter, "all", StringComparison.OrdinalIgnoreCase))
        {
            filtered = filtered.Where(entry =>
                entry.IsDirectory || MatchesTypeFilter(entry, typeFilter));
        }

        filtered = sort switch
        {
            "name" => filtered.OrderBy(entry => entry.IsDirectory ? 0 : 1)
                .ThenBy(entry => entry.Name, StringComparer.CurrentCultureIgnoreCase),
            "type" => filtered.OrderBy(entry => entry.IsDirectory ? string.Empty : FileKind(entry))
                .ThenBy(entry => entry.Name, StringComparer.CurrentCultureIgnoreCase),
            "sizeAsc" => filtered.OrderBy(entry => entry.IsDirectory ? 0 : 1)
                .ThenBy(entry => entry.SizeBytes),
            "sizeDesc" => filtered.OrderBy(entry => entry.IsDirectory ? 0 : 1)
                .ThenByDescending(entry => entry.SizeBytes),
            "timeAsc" => filtered.OrderBy(entry => entry.IsDirectory ? 0 : 1)
                .ThenBy(entry => entry.ModifiedAt),
            _ => filtered.OrderBy(entry => entry.IsDirectory ? 0 : 1)
                .ThenByDescending(entry => entry.ModifiedAt),
        };
        return filtered.ToList();
    }

    private string GetRecentFileFilterSummary() =>
        _fileCategory.Equals("recent", StringComparison.OrdinalIgnoreCase)
            ? "最近文件已过滤无扩展名、小于 10 KiB 及高置信度缓存项"
            : string.Empty;

    private static string SelectedTag(ComboBox? comboBox, string fallback = "all") =>
        (comboBox?.SelectedItem as ComboBoxItem)?.Tag?.ToString() ?? fallback;

    private static bool MatchesTypeFilter(RemoteFileEntry entry, string filter) =>
        filter switch
        {
            "images" => IsImageEntry(entry),
            "videos" => IsVideoEntry(entry),
            "audio" => IsAudioEntry(entry),
            "documents" => IsDocumentEntry(entry),
            "archives" => IsArchiveEntry(entry),
            "packages" => IsPackageEntry(entry),
            "other" => !IsImageEntry(entry) && !IsVideoEntry(entry) &&
                !IsAudioEntry(entry) && !IsDocumentEntry(entry) &&
                !IsArchiveEntry(entry) && !IsPackageEntry(entry),
            _ => true,
        };

    private static bool MatchesDocumentFilter(RemoteFileEntry entry, string filter)
    {
        string extension = Path.GetExtension(entry.Name).ToLowerInvariant();
        return filter switch
        {
            "pdf" => extension == ".pdf",
            "doc" => extension is ".doc" or ".docx" or ".odt",
            "xls" => extension is ".xls" or ".xlsx" or ".ods",
            "ppt" => extension is ".ppt" or ".pptx" or ".odp",
            "txt" => extension is ".txt" or ".md" or ".csv" or ".rtf",
            "other" => !MatchesDocumentFilter(entry, "pdf") &&
                !MatchesDocumentFilter(entry, "doc") &&
                !MatchesDocumentFilter(entry, "xls") &&
                !MatchesDocumentFilter(entry, "ppt") &&
                !MatchesDocumentFilter(entry, "txt"),
            _ => true,
        };
    }

    private static bool IsAudioEntry(RemoteFileEntry entry) =>
        entry.MimeType.StartsWith("audio/", StringComparison.OrdinalIgnoreCase) ||
        new[] { ".mp3", ".m4a", ".wav", ".flac", ".aac", ".ogg", ".opus" }
            .Contains(Path.GetExtension(entry.Name), StringComparer.OrdinalIgnoreCase);

    private static bool IsDocumentEntry(RemoteFileEntry entry) =>
        new[] { ".pdf", ".doc", ".docx", ".odt", ".xls", ".xlsx", ".ods", ".ppt", ".pptx", ".odp", ".txt", ".md", ".csv", ".rtf" }
            .Contains(Path.GetExtension(entry.Name), StringComparer.OrdinalIgnoreCase) ||
        entry.MimeType.Contains("pdf", StringComparison.OrdinalIgnoreCase) ||
        entry.MimeType.Contains("text/", StringComparison.OrdinalIgnoreCase) ||
        entry.MimeType.Contains("word", StringComparison.OrdinalIgnoreCase) ||
        entry.MimeType.Contains("sheet", StringComparison.OrdinalIgnoreCase) ||
        entry.MimeType.Contains("presentation", StringComparison.OrdinalIgnoreCase);

    private static bool IsArchiveEntry(RemoteFileEntry entry) =>
        new[] { ".zip", ".rar", ".7z", ".tar", ".gz", ".bz2", ".xz" }
            .Contains(Path.GetExtension(entry.Name), StringComparer.OrdinalIgnoreCase);

    private static readonly string[] PackageExtensions =
    {
        // Android / HarmonyOS
        ".apk", ".apks", ".apkm", ".xapk", ".mapk", ".apkb", ".aab", ".hap", ".hsp",
        // Windows
        ".exe", ".msi", ".msix", ".msixbundle", ".appx", ".appxbundle", ".msp", ".msm",
        // iOS / macOS
        ".ipa", ".tipa", ".dmg", ".pkg", ".mpkg",
        // Linux
        ".deb", ".rpm", ".appimage", ".flatpak", ".flatpakref", ".snap",
    };

    private static bool IsPackageEntry(RemoteFileEntry entry) =>
        PackageExtensions.Contains(Path.GetExtension(entry.Name), StringComparer.OrdinalIgnoreCase);

    private static string FileKind(RemoteFileEntry entry) =>
        IsImageEntry(entry) ? "图片" : IsVideoEntry(entry) ? "视频" :
        IsAudioEntry(entry) ? "音频" : IsDocumentEntry(entry) ? "文档" :
        IsArchiveEntry(entry) ? "压缩包" : IsPackageEntry(entry) ? "安装包" : "其他";

    private static string FileCategoryName(string category) => category switch
    {
        "recent" => "最近文件",
        "images" => "图片",
        "videos" => "视频",
        "audio" => "音频",
        "documents" => "文档",
        "wechat" => "微信相册",
        "qq" => "QQ 相册",
        "packages" => "安装包",
        _ => "手机文件"
    };

    private static string FormatBytes(long bytes)
    {
        if (bytes < 1024) return $"{bytes} B";
        if (bytes < 1024 * 1024) return $"{bytes / 1024d:F1} KB";
        if (bytes < 1024L * 1024L * 1024L) return $"{bytes / (1024d * 1024d):F1} MB";
        return $"{bytes / (1024d * 1024d * 1024d):F1} GB";
    }

    private static string FormatUnixMilliseconds(long milliseconds)
    {
        if (milliseconds <= 0) return string.Empty;
        try
        {
            return DateTimeOffset.FromUnixTimeMilliseconds(milliseconds)
                .ToLocalTime()
                .ToString("yyyy/M/d HH:mm");
        }
        catch (ArgumentOutOfRangeException)
        {
            return string.Empty;
        }
    }

    private void BtnPersonalization_Click(object sender, RoutedEventArgs e) => NavigateTo("个性化", 0);

    private void PersonalizationTheme_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_personalizationPage?.ThemeOptionsControl.SelectedIndex is not (0 or 1 or 2)) return;
        string theme = _personalizationPage.ThemeOptionsControl.SelectedIndex switch
        {
            1 => "light",
            2 => "dark",
            _ => "system"
        };
        SaveWindowTheme(theme);
        ApplyWindowTheme(theme);
        StatusText.Text = $"窗口主题已切换：{WindowThemeName(theme)}";
    }

    private void PersonalizationPalette_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_personalizationPage?.PaletteOptionsControl.SelectedValue is not string palette ||
            palette is not ("sage" or "blue" or "purple" or "teal" or "orange" or "neutral")) return;
        SaveWindowPalette(palette);
        ThemeBrushes.ApplyPalette(palette);
        ApplyAppWindowTitleBarTheme(LoadWindowTheme());
        _homePage?.ApplyThemePalette();
        if (_homePage != null) RefreshDeviceList(_registry.GetAllDevices());
    }

    private void PersonalizationMaterial_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_personalizationPage?.MaterialOptionsControl.SelectedValue is not string material) return;
        SaveWindowMaterial(material);
        ApplyWindowMaterial(material);
        StatusText.Text = $"窗口材质已切换：{WindowMaterialName(material)}";
    }

    private void PersonalizationFontFamily_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_personalizationPage is not { IsUpdatingFontOptions: false } page) return;
        string familyName = page.FontOptionsControl.SelectedValue as string ?? string.Empty;
        page.SetAvailableFontWeights(familyName);
        PersonalizationFont_SelectionChanged(sender, e);
    }

    private void PersonalizationFont_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_personalizationPage is not { IsUpdatingFontOptions: false } page) return;
        string fileName = page.SelectedFontFileName;
        page.DeleteFont.IsEnabled = !string.IsNullOrEmpty(fileName);
        SaveWindowFont(fileName);
        ApplyWindowFont(fileName);
        page.SetFontPreview(page.FindFont(fileName)?.FontFamilySource);
        StatusText.Text = string.IsNullOrEmpty(fileName) ? "已恢复内置界面字体" : "界面字体已应用";
    }

    internal async Task ImportCustomFontsAsync(PersonalizationPage page)
    {
        try
        {
            var picker = new FileOpenPicker();
            foreach (var extension in new[] { ".ttf", ".otf", ".zip" }) picker.FileTypeFilter.Add(extension);
            InitializeWithWindow.Initialize(picker, WindowNative.GetWindowHandle(this));
            var files = await picker.PickMultipleFilesAsync();
            if (files.Count == 0)
            {
                page.SetFontImportStatus("未选择字体文件。");
                return;
            }

            var selectedBeforeImport = page.SelectedFontFileName;
            var result = await CustomFontLibrary.ImportAsync(files);
            var fonts = CustomFontLibrary.GetFonts();
            var selectedFont = fonts.FirstOrDefault(font => font.FileName == selectedBeforeImport);
            page.SetFonts(fonts, selectedBeforeImport, selectedFont?.FontFamilySource);
            string message = result.Imported.Count > 0
                ? $"已导入 {result.Imported.Count} 款字体；当前选择保持不变"
                : result.Duplicates > 0
                    ? "字体包中的字体已导入过，未重复添加。"
                    : "所选文件中没有可用的 TTF 或 OTF 字体。";
            if (result.Duplicates > 0 && result.Imported.Count > 0) message += $"，另有 {result.Duplicates} 款重复字体已跳过";
            if (result.Skipped > 0) message += $"，跳过 {result.Skipped} 个无效或超限文件";
            page.SetFontImportStatus(message);
            if (result.Imported.Count > 0) StatusText.Text = message;
        }
        catch (Exception exception)
        {
            page.SetFontImportStatus($"打开或导入失败：{exception.Message}");
            App.LogLifecycle($"custom-font-import-failed type={exception.GetType().Name}");
        }
    }

    internal async Task DeleteCustomFontAsync(PersonalizationPage page)
    {
        string fileName = page.SelectedFontFileName;
        if (string.IsNullOrEmpty(fileName) || CustomFontLibrary.Find(fileName) is not { } font) return;

        var dialog = new ContentDialog
        {
            XamlRoot = page.XamlRoot,
            Title = "删除导入字体？",
            Content = font.DisplayName,
            PrimaryButtonText = "删除字体",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Close,
        };
        if (await ShowM3ContentDialogAsync(dialog) != ContentDialogResult.Primary) return;

        SaveWindowFont(string.Empty);
        ApplyWindowFont(string.Empty);
        page.SetFontPreview(null);
        try
        {
            int deleted = await CustomFontLibrary.DeleteAsync(font);
            if (deleted == 0)
            {
                SaveWindowFont(fileName);
                ApplyWindowFont(fileName);
                page.SetFonts(CustomFontLibrary.GetFonts(), fileName, font.FontFamilySource);
                page.SetFontImportStatus("字体文件未能删除，可能正在被系统使用。");
                return;
            }

            page.SetFonts(CustomFontLibrary.GetFonts(), string.Empty, null);
            page.SetFontImportStatus($"已删除字体：{font.DisplayName}");
            StatusText.Text = "所选字体已删除，已恢复内置字体";
        }
        catch (Exception exception)
        {
            SaveWindowFont(fileName);
            ApplyWindowFont(fileName);
            page.SetFontImportStatus($"删除字体失败：{exception.Message}");
        }
    }

    private static string LoadWindowFont()
    {
        if (ReadUserSetting("WindowFontFileName") is string registryFile && CustomFontLibrary.Find(registryFile) is not null)
            return registryFile;
        try
        {
            if (ApplicationData.Current.LocalSettings.Values["WindowFontFileName"] is string localFile &&
                CustomFontLibrary.Find(localFile) is not null)
            {
                WriteUserSetting("WindowFontFileName", localFile);
                return localFile;
            }
        }
        catch { }
        return string.Empty;
    }

    private static void SaveWindowFont(string fileName)
    {
        try
        {
            if (string.IsNullOrEmpty(fileName)) ApplicationData.Current.LocalSettings.Values.Remove("WindowFontFileName");
            else ApplicationData.Current.LocalSettings.Values["WindowFontFileName"] = fileName;
        }
        catch { }
        WriteUserSetting("WindowFontFileName", string.IsNullOrEmpty(fileName) ? null : fileName);
    }

    private void ApplyWindowFont(string fileName)
    {
        var source = CustomFontLibrary.Find(fileName)?.FontFamilySource ??
            "ms-appx:///Assets/Fonts/HarmonyOS_Sans_SC_Regular.ttf#HarmonyOS Sans SC";
        var fontFamily = new FontFamily(source);
        Application.Current.Resources["ContentControlThemeFontFamily"] = fontFamily;
        ApplyFontFamily(PageRoot, fontFamily);
        DispatcherQueue.TryEnqueue(() => ApplyFontFamily(PageRoot, fontFamily));
    }

    private void ApplyCurrentFontToVisualTree()
    {
        if (Application.Current.Resources["ContentControlThemeFontFamily"] is FontFamily fontFamily)
            ApplyFontFamily(PageRoot, fontFamily);
    }

    private static void ApplyFontFamily(DependencyObject root, FontFamily fontFamily)
    {
        if (root is IconElement) return;

        if (root is TextBlock textBlock && !ContainsPrivateUseGlyph(textBlock.Text))
            textBlock.FontFamily = fontFamily;
        else if (root is RichTextBlock richTextBlock)
            richTextBlock.FontFamily = fontFamily;
        else if (root is TextBox textBox)
            textBox.FontFamily = fontFamily;
        else if (root is PasswordBox passwordBox)
            passwordBox.FontFamily = fontFamily;
        else if (root is RichEditBox richEditBox)
            richEditBox.FontFamily = fontFamily;
        else if (root is Control control)
            control.FontFamily = fontFamily;

        if (root is Control themedControl) ThemeBrushes.ApplyControlResources(themedControl);

        for (int index = 0; index < VisualTreeHelper.GetChildrenCount(root); index++)
            ApplyFontFamily(VisualTreeHelper.GetChild(root, index), fontFamily);
    }

    private static bool ContainsPrivateUseGlyph(string text) => text.EnumerateRunes().Any(rune =>
        rune.Value is >= 0xE000 and <= 0xF8FF or
            >= 0xF0000 and <= 0xFFFFD or
            >= 0x100000 and <= 0x10FFFD);

    private async void ImportBackground_Click(object sender, RoutedEventArgs e)
    {
        var picker = new FileOpenPicker();
        foreach (var extension in new[] { ".jpg", ".jpeg", ".png", ".bmp", ".webp" })
        {
            picker.FileTypeFilter.Add(extension);
        }
        InitializeWithWindow.Initialize(picker, WindowNative.GetWindowHandle(this));
        var file = await picker.PickSingleFileAsync();
        if (file == null) return;

        SaveWindowBackgroundPath(file.Path);
        ApplyBackgroundImage(file.Path);
        _personalizationPage?.SetPreview(file.Path);
        StatusText.Text = "主界面背景图片已应用";
    }

    private void ClearBackground_Click(object sender, RoutedEventArgs e)
    {
        SaveWindowBackgroundPath(null);
        ApplyBackgroundImage(null);
        _personalizationPage?.SetPreview(null);
        StatusText.Text = "主界面背景图片已清除";
    }

    private void RefreshPairingSettings(TransferSettingsPage page)
    {
        var enabled = _localPairingCode.Length > 0;
        page.PairingCode.Password = _localPairingCode;
        page.PairingCodeStatus.Text = enabled ? "已开启 · 手机连接这台电脑时需要输入配对码" : "已关闭 · 手机连接本机无需填码";
        page.ClearPairingCode.Visibility = enabled ? Visibility.Visible : Visibility.Collapsed;
        page.SavePairingCode.Content = enabled ? "更改" : "开启";
        page.SavePairingCode.IsEnabled = false;
    }

    private void SavePairingCode_Click(object sender, RoutedEventArgs e)
    {
        if (_transferSettingsPage == null) return;

        var code = PairingManager.NormalizePairingCode(_transferSettingsPage.PairingCode.Password);
        if (code.Length == 0)
        {
            _transferSettingsPage.PairingCodeStatus.Text = "请输入完整的 6 位数字。";
            TransferSettingsStatusText.Text = "本机配对码未更新。";
            return;
        }

        var changed = _localPairingCode != code;
        _localPairingCode = code;
        SavePairingCode(code);
        _discoveryService.PairingRequired = true;
        ApplyLocalPairingCode(code, changed);
        RefreshPairingSettings(_transferSettingsPage);
        TransferSettingsStatusText.Text = changed ? "配对码已更新，原有局域网连接已断开。请使用新配对码重新连接。" : "配对码未改变。";
    }

    private void ClearPairingCode_Click(object sender, RoutedEventArgs e)
    {
        var changed = _localPairingCode.Length > 0;
        _localPairingCode = string.Empty;
        SavePairingCode(null);
        _discoveryService.PairingRequired = false;
        ApplyLocalPairingCode(string.Empty, changed);
        if (_transferSettingsPage != null)
        {
            RefreshPairingSettings(_transferSettingsPage);
        }
        TransferSettingsStatusText.Text = changed ? "配对码已清除，原有局域网连接已断开。" : "未启用本机配对码。";
    }

    private void ApplyLocalPairingCode(string code, bool changed)
    {
        if (!changed) return;
        _connectionAttempts.CancelAll();
        CancelHistoricalReconnect();
        _remotePairingCodes.Clear();
        _sessionManager.LocalPairingCode = code;
        _desktopMediaServer?.DisconnectViewer();
        _ = _discoveryService.BroadcastOnceAsync();
    }

    private void MinimizeToTray_Toggled(object sender, RoutedEventArgs e)
    {
        _minimizeToTray = sender is ToggleSwitch { IsOn: true };
        SaveMinimizeToTray(_minimizeToTray);
        if (_windowsSettingsPage != null)
        {
            _windowsSettingsPage.ShowTrayBackgroundNotice.IsEnabled = _minimizeToTray;
        }
        SettingsStatusText.Text = _minimizeToTray
            ? "关闭窗口时将隐藏到系统托盘，可从托盘恢复或退出。"
            : "关闭窗口时直接退出应用。";
    }

    private void ShowTrayBackgroundNotice_Toggled(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleSwitch toggle) return;

        _showTrayBackgroundNotice = toggle.IsOn;
        SaveShowTrayBackgroundNotice(_showTrayBackgroundNotice);
        SettingsStatusText.Text = _showTrayBackgroundNotice
            ? "已启用后台运行提示；关闭窗口时会显示托盘通知。"
            : "已关闭后台运行提示；应用仍会保留在系统托盘。";
    }

    private void StartWithWindows_Toggled(object sender, RoutedEventArgs e)
    {
        if (_windowsSettingsPage == null || sender is not ToggleSwitch toggle) return;

        if (!TrySaveStartWithWindows(toggle.IsOn))
        {
            toggle.IsOn = !toggle.IsOn;
            SettingsStatusText.Text = "无法修改 Windows 开机启动设置，请检查当前账户权限。";
            return;
        }

        _windowsSettingsPage.SilentStartup.IsEnabled = toggle.IsOn;
        SettingsStatusText.Text = toggle.IsOn
            ? "已启用开机启动；下次登录 Windows 时会自动运行。"
            : "已关闭开机启动。";
    }

    private void SilentStartup_Toggled(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleSwitch toggle) return;
        SaveSilentStartup(toggle.IsOn);
        SettingsStatusText.Text = toggle.IsOn
            ? "已启用静默启动；开机启动时应用会停留在系统托盘。"
            : "已关闭静默启动；开机启动时会显示主窗口。";
    }

    public void StartSilentlyToTray()
    {
        try
        {
            // A Window that has never been activated does not reliably keep a
            // WinUI desktop process alive. Explorer's shell-send fallback and
            // silent startup both arrive here before the first activation, so
            // establish the window lifetime once and immediately hide it.
            Activate();
            RefreshTaskbarIcon();
            _appWindow?.Hide();
            App.LogLifecycle("primary-window-activated-once-and-hidden");
        }
        catch
        {
            // If AppWindow is not available yet, activation will show the window.
        }
    }

    internal void RefreshTaskbarIcon()
    {
        if (_appWindow == null) return;
        ConfigureAppWindowIcons(_appWindow);
    }

    private async void BtnStorage_Click(object sender, RoutedEventArgs e)
    {
        var picker = new FolderPicker
        {
            SuggestedStartLocation = PickerLocationId.Downloads
        };
        picker.FileTypeFilter.Add("*");
        InitializeWithWindow.Initialize(picker, WindowNative.GetWindowHandle(this));

        StorageFolder? folder;
        try
        {
            folder = await picker.PickSingleFolderAsync();
        }
        catch (Exception exception)
        {
            await ShowDialogAsync("无法选择目录", exception.Message, false);
            return;
        }

        if (folder == null) return;

        if (!TryNormalizeReceiveDirectory(folder.Path, out var directory))
        {
            await ShowDialogAsync("目录无效", "请选择一个有效的 Windows 文件夹。", false);
            return;
        }

        try
        {
            _transferManager.SetDownloadDirectory(directory);
        }
        catch (Exception exception)
        {
            await ShowDialogAsync("无法使用该目录", exception.Message, false);
            return;
        }

        _receiveDirectory = directory;
        SaveReceiveDirectory(_receiveDirectory);
        if (_transferSettingsPage != null)
        {
            _transferSettingsPage.StoragePath.Text = _receiveDirectory;
        }
        TransferSettingsStatusText.Text = $"默认接收目录：{_receiveDirectory}";
        StatusText.Text = "存储设置已保存";
    }

    private async Task ShowQuickTransferAsync()
    {
        var targets = await SelectTargetSessionsAsync("发送文字或链接");
        if (targets.Count == 0) return;

        var input = new TextBox
        {
            PlaceholderText = "输入要发送的文字或链接",
            AcceptsReturn = true,
            TextWrapping = TextWrapping.Wrap,
            MinHeight = 84
        };
        var dialog = new ContentDialog
        {
            Title = "发送文字或链接",
            Content = input,
            PrimaryButtonText = "发送",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
            XamlRoot = ((FrameworkElement)Content).XamlRoot
        };
        if (await ShowContentDialogAsync(dialog) == ContentDialogResult.Primary && !string.IsNullOrWhiteSpace(input.Text))
        {
            try
            {
                var sent = 0;
                foreach (var target in targets)
                {
                    if (!target.IsSessionReady) continue;
                    await _transferManager.SendTextAsync(target, input.Text.Trim());
                    sent++;
                }
                StatusText.Text = $"文字或链接已发送至 {sent} 台手机";
            }
            catch (Exception exception)
            {
                await ShowDialogAsync("发送失败", exception.Message, false);
            }
        }
    }

    private async Task PickAndSendFileAsync()
    {
        var picker = new FileOpenPicker();
        picker.FileTypeFilter.Add("*");
        InitializeWithWindow.Initialize(picker, WindowNative.GetWindowHandle(this));
        var files = await picker.PickMultipleFilesAsync();
        if (files == null || files.Count == 0) return;
        var paths = files.Select(file => file.Path).ToArray();
        var choices = GetPhoneTargets()
            .Where(phone => _trustStore.IsTrusted(phone.DeviceId))
            .Select(phone => phone with { IsConnected = FileConnection(phone.DeviceId) != null })
            .ToArray();
        bool relay = false;
        var targets = await SelectRecipientsAsync($"发送 {paths.Length} 项", choices, sendingFiles: true,
            allowRelay: _cloudRelaySettings.IsConfigured ? selected => relay = selected : null);
        if (targets.Count == 0) return;
        // Persist every selected recipient before waiting for any offline phone.
        await Task.WhenAll(targets.Select(target => QueueFilesAsync(
            target.DeviceId, paths, string.Empty, allowCloud: relay && !target.IsConnected)));
    }

    private async void ComputerFilesDropped(
        object? sender,
        ComputerFilesDroppedEventArgs args)
    {
        var cancellation = new CancellationTokenSource();
        var previousCancellation = Interlocked.Exchange(ref _computerDropCancellation, cancellation);
        previousCancellation?.Cancel();
        previousCancellation?.Dispose();

        try
        {
            await SendComputerFilesAsync(args, cancellation.Token);
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested)
        {
            // The user deliberately dropped the item on the red cancel zone.
            // Keep the cancellation status instead of reporting a successful
            // send after the transfer task has stopped.
            StatusText.Text = "已取消发送";
            if (_filePage != null) _filePage.StatusText.Text = "已取消发送";
        }
        finally
        {
            if (ReferenceEquals(_computerDropCancellation, cancellation))
            {
                _computerDropCancellation = null;
            }
            cancellation.Dispose();
        }
    }

    private async Task SendComputerFilesAsync(
        ComputerFilesDroppedEventArgs args,
        CancellationToken cancellationToken)
    {
        var cloudDeviceId = args.DeviceId;
        if (string.IsNullOrWhiteSpace(cloudDeviceId))
        {
            // A window drop has no recipient. Never infer one from the last
            // trusted device, an unrelated selection or the first live socket.
            var choices = GetPhoneTargets().Where(phone => _trustStore.IsTrusted(phone.DeviceId))
                .Select(phone => phone with { IsConnected = FileConnection(phone.DeviceId) != null }).ToArray();
            bool relay = false;
            var targets = await SelectRecipientsAsync($"发送 {args.FilePaths.Count} 项", choices, sendingFiles: true,
                allowRelay: _cloudRelaySettings.IsConfigured && string.IsNullOrWhiteSpace(args.DestinationPath)
                    ? selected => relay = selected : null);
            await Task.WhenAll(targets.Select(target => QueueFilesAsync(target.DeviceId, args.FilePaths,
                args.DestinationPath, relay && !target.IsConnected, cancellationToken)));
            return;
        }

        bool allowCloud = FileConnection(cloudDeviceId) == null && _cloudRelaySettings.IsConfigured;
        if (allowCloud)
        {
            var prompt = new ContentDialog
            {
                Title = $"{TransferDeviceName(cloudDeviceId)} 已离线",
                Content = string.IsNullOrWhiteSpace(args.DestinationPath)
                    ? "可以等手机上线后直接发送，也可以尝试云中转。文件按手机的接收设置保存，上传后无法撤回。"
                    : $"等手机上线可发送到 /{args.DestinationPath}。云中转会改用手机的默认接收目录，上传后无法撤回。",
                PrimaryButtonText = "等上线发送",
                SecondaryButtonText = "尝试云中转",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Primary,
                XamlRoot = ((FrameworkElement)Content).XamlRoot
            };
            var choice = await ShowContentDialogAsync(prompt);
            if (choice == ContentDialogResult.None) return;
            allowCloud = choice == ContentDialogResult.Secondary;
        }
        var result = await QueueFilesAsync(cloudDeviceId, args.FilePaths, args.DestinationPath,
            allowCloud: allowCloud, cancellationToken: cancellationToken);
        cancellationToken.ThrowIfCancellationRequested();

        if (result != null && result.Completed > 0)
        {
            if (ContentFrame.Content is FileManagementPage files &&
                string.Equals(files.SelectedPhoneDeviceId, cloudDeviceId, StringComparison.OrdinalIgnoreCase))
            {
                _ = RefreshRemoteFilesAsync(_fileCategory, _filePath, forceRefresh: true);
            }
            else if (ContentFrame.Content is PhotosPage photos)
            {
                photos.RefreshCurrentView();
            }
        }
    }

    private Task SendShellFilesAsync(ShellSendRequest request) =>
        QueueFilesAsync(request.DeviceId, request.FilePaths, string.Empty,
            allowCloud: request.AllowRelay && _cloudRelaySettings.IsConfigured);

    private bool FileRouteAllowed(string deviceId) =>
        !_allowClose && !AdbProcessGate.Shared.SessionEnding &&
        !IsHistoricalReconnectSuppressed(deviceId) && _trustStore.IsTrusted(deviceId);

    private SessionConnection? FileConnection(string deviceId)
    {
        var current = _sessionManager.ConnectionForDevice(deviceId);
        return FileRouteAllowed(deviceId) &&
            current is { State: SessionState.Connected, IsPairingAuthenticated: true, EstablishedPeer: { } peer } &&
            string.Equals(peer.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase) &&
            string.Equals(peer.Platform, "android", StringComparison.OrdinalIgnoreCase)
            ? current : null;
    }

    private async Task<TransferBatchResult?> QueueFilesAsync(
        string deviceId, IReadOnlyList<string> paths, string destination, bool allowCloud,
        CancellationToken cancellationToken = default)
    {
        try
        {
            if (!_trustStore.IsTrusted(deviceId))
            {
                _trayManager.ShowNotification("Hinge", "目标设备未受信任，请先连接手机。");
                return null;
            }
            var pending = _pendingFileSendStore.Enqueue(deviceId, paths, destination);
            EnsurePendingTransferHistory(pending);
            return await DispatchPendingAsync(pending, wake: true, allowCloud, cancellationToken);
        }
        catch (Exception exception)
        {
            _trayManager.ShowNotification("Hinge", $"无法发送文件：{exception.Message}");
            return null;
        }
    }

    private void ProcessPendingForConnection(SessionConnection connection)
    {
        if (_allowClose || connection.EstablishedPeer is not { } peer ||
            !ReferenceEquals(FileConnection(peer.DeviceId), connection)) return;
        // Only drain this phone's queue. A different device reconnecting must never
        // authorize uploading pending LAN files to the relay.
        foreach (var pending in _pendingFileSendStore.GetAll().Where(p =>
                     string.Equals(p.DeviceId, peer.DeviceId, StringComparison.OrdinalIgnoreCase)))
            _ = DispatchPendingAsync(pending, wake: false, allowCloud: false);
    }

    private async Task<TransferBatchResult?> DispatchPendingAsync(
        PendingFileSend pending, bool wake, bool allowCloud, CancellationToken cancellationToken = default)
    {
        using var cancellation = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        // Reserve each item before awaiting the gate. A resume callback during the
        // active wait observes this owner instead of starting a second delivery.
        if (!_pendingSendCancellations.TryAdd(pending.Id, cancellation)) return null;
        bool entered = false;
        SessionConnection? attemptedConnection = null;
        var token = cancellation.Token;
        try
        {
            await _shellSendGate.WaitAsync(token);
            entered = true;
            token.ThrowIfCancellationRequested();
            // An earlier relay attempt may have settled part of this batch while we waited.
            var queued = _pendingFileSendStore.GetAll().FirstOrDefault(item => item.Id == pending.Id);
            if (_allowClose || queued == null) return null;
            pending = queued;
            if (!wake) EnsurePendingTransferHistory(pending);
            if (!FileRouteAllowed(pending.DeviceId))
            {
                MarkPendingTransferHistoryWaiting(pending.Id, pending.FilePaths, "等待手动连接目标手机");
                return null;
            }
            var outstanding = pending.OutstandingPaths(_transferHistoryStore.GetAll());
            if (outstanding.Length == 0)
            {
                _pendingFileSendStore.Remove(pending.Id);
                return null;
            }
            var paths = outstanding.Where(File.Exists).ToArray();
            if (paths.Length != outstanding.Length)
            {
                var missing = outstanding.Except(paths, StringComparer.OrdinalIgnoreCase)
                    .ToHashSet(StringComparer.OrdinalIgnoreCase);
                foreach (var record in _transferHistoryStore.GetAll().Where(record =>
                    record.PendingId == pending.Id && missing.Contains(record.FilePath)))
                {
                    _transferHistoryStore.Upsert(record with {
                        State = TransferState.Failed, Error = "本地文件已不存在", UpdatedAtUtc = DateTimeOffset.UtcNow
                    });
                }
                RefreshTransferHistory();
                _pendingFileSendStore.ReplacePaths(pending.Id, paths);
                _trayManager.ShowNotification("Hinge", $"已跳过 {missing.Count} 个不存在的本地文件。");
                if (paths.Length == 0) return null;
            }
            if (wake && FileConnection(pending.DeviceId) == null)
                await TryWakeDeviceAsync(pending.DeviceId, token);
            token.ThrowIfCancellationRequested();
            // While the phone woke up a user could have cancelled just one waiting file.
            var current = _pendingFileSendStore.GetAll().FirstOrDefault(item => item.Id == pending.Id);
            if (current == null) return null;
            paths = paths.Intersect(current.FilePaths, StringComparer.OrdinalIgnoreCase).ToArray();
            if (paths.Length == 0) return null;
            var connection = FileConnection(pending.DeviceId);
            attemptedConnection = connection;
            // Only use relay for the initial authorized action. Reconnect never changes the route.
            var result = connection != null
                ? await SendFilesToConnectionAsync(connection, paths, pending.DestinationPath,
                    token, showFailureDialog: false, pendingId: pending.Id, askConflicts: wake)
                : allowCloud && FileRouteAllowed(pending.DeviceId)
                    ? await SendFilesViaCloudAsync(pending.DeviceId, paths, token, pending.Id)
                    : null;
            token.ThrowIfCancellationRequested();
            if (result == null)
            {
                MarkPendingTransferHistoryWaiting(pending.Id, paths);
                if (wake) _trayManager.ShowNotification("Hinge",
                    $"{paths.Length} 项已排队，等待{TransferDeviceName(pending.DeviceId)}上线。" +
                    (allowCloud ? "云中转暂不可用。" : ""));
                return null;
            }
            if (!_pendingFileSendStore.GetAll().Any(item => item.Id == pending.Id) &&
                result.SettledPaths.Count < paths.Length) return result;
            var stillQueued = _pendingFileSendStore.GetAll().FirstOrDefault(item => item.Id == pending.Id);
            var remaining = paths.Except(result.SettledPaths, StringComparer.OrdinalIgnoreCase)
                .Intersect(stillQueued?.FilePaths ?? Array.Empty<string>(), StringComparer.OrdinalIgnoreCase).ToArray();
            if (!_pendingFileSendStore.SettlePaths(pending.Id, result.SettledPaths))
                _trayManager.ShowNotification("Hinge", "无法更新本地待发送队列，请检查存储状态。");
            if (remaining.Length > 0)
                MarkPendingTransferHistoryWaiting(pending.Id, remaining, result.Failures.FirstOrDefault());
            var name = TransferDeviceName(pending.DeviceId);
            var facts = new List<string>();
            if (result.Confirmed > 0) facts.Add($"已保存 {result.Confirmed} 项");
            if (result.Completed > result.Confirmed)
                facts.Add(connection == null ? $"已上传 {result.Completed - result.Confirmed} 项，等待接收"
                    : $"已发出 {result.Completed - result.Confirmed} 项，对方未提供保存回执");
            if (result.Skipped > 0) facts.Add($"已跳过 {result.Skipped} 项");
            if (result.Rejected > 0) facts.Add($"对方未能接收 {result.Rejected} 项，请查看记录");
            if (result.Unconfirmed > 0) facts.Add($"{result.Unconfirmed} 项待核对，不会自动重发");
            if (remaining.Length > 0) facts.Add($"{remaining.Length} 项等待重试");
            var message = name + " · " + string.Join("，", facts);
            StatusText.Text = message;
            _trayManager.ShowNotification("Hinge", message);
            return result;
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested)
        {
            if (_pendingFileSendStore.Remove(pending.Id) || !_pendingFileSendStore.GetAll().Any(item => item.Id == pending.Id))
                MarkPendingTransferHistoryCancelled(pending.Id);
            else
            {
                MarkPendingTransferHistoryWaiting(pending.Id, pending.FilePaths, "取消失败，请检查本地存储");
                _trayManager.ShowNotification("Hinge", "未能取消排队，请检查本地存储。");
            }
            return null;
        }
        catch (Exception exception)
        {
            MarkPendingTransferHistoryWaiting(pending.Id, pending.FilePaths, exception.Message);
            _trayManager.ShowNotification("Hinge", $"排队文件暂时未发送：{exception.Message}");
            return null;
        }
        finally
        {
            _pendingSendCancellations.TryRemove(pending.Id, out _);
            if (entered) _shellSendGate.Release();
            if (!_allowClose && attemptedConnection != null &&
                FileConnection(pending.DeviceId) is { } currentConnection &&
                !ReferenceEquals(currentConnection, attemptedConnection) &&
                _pendingFileSendStore.GetAll().Any(item => item.Id == pending.Id))
            {
                DispatcherQueue.TryEnqueue(() => ProcessPendingForConnection(currentConnection));
            }
        }
    }

    private async Task AdvertiseFileWakeAsync(string deviceId, CancellationToken token)
    {
        // One normal scan opportunity and one bounded retry after a quiet gap.
        for (var attempt = 1; attempt <= 2; attempt++)
        {
            if (attempt == 2) await Task.Delay(2500, token);
            if (token.IsCancellationRequested || !FileRouteAllowed(deviceId) || FileConnection(deviceId) != null) return;
            App.LogLifecycle($"ble-file-wake-advertisement requested attempt={attempt}");
            var finished = await _wakeAdvertiser.PublishAsync(
                _localIdentity.DeviceId, WakeAdvertisementKind.FileTransfer,
                TimeSpan.FromSeconds(attempt == 1 ? 15 : 5), token,
                () => App.LogLifecycle($"ble-file-wake-advertisement started attempt={attempt}"));
            App.LogLifecycle($"ble-file-wake-advertisement finished attempt={attempt} published={finished}");
        }
    }

    private async Task<SessionConnection?> TryWakeDeviceAsync(
        string deviceId, CancellationToken cancellationToken = default)
    {
        if (!FileRouteAllowed(deviceId)) return null;
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(30));
        _fileWakeActive = true;
        _bleRecovery?.Cancellation.Cancel();
        var advertisement = Task.CompletedTask;
        try
        {
            if (_sessionManager.ConnectionForDevice(deviceId) is { State: SessionState.Suspended } sleeping)
            {
                // Complete the single frame write before racing for a reply. Cancelling
                // an in-flight NetworkStream write would tear down the original socket.
                try
                {
                    if (await sleeping.TrySendSessionWakeAsync(deviceId, timeout.Token))
                    {
                        App.LogLifecycle("file-wake lan-hint-written");
                        for (var i = 0; i < 7 && FileRouteAllowed(deviceId) && FileConnection(deviceId) == null; i++)
                            await Task.Delay(100, timeout.Token);
                    }
                }
                catch (Exception error) when (error is IOException or SocketException or ObjectDisposedException)
                {
                    App.LogLifecycle("file-wake lan-write-failed");
                }
            }
            if (FileConnection(deviceId) is { } ready)
            {
                App.LogLifecycle("file-wake connected-before-ble");
                return ready;
            }
            advertisement = AdvertiseFileWakeAsync(deviceId, timeout.Token);
            while (!timeout.IsCancellationRequested && FileRouteAllowed(deviceId))
            {
                if (FileConnection(deviceId) is { } connection)
                {
                    App.LogLifecycle("file-wake connected-during-ble-window");
                    return connection;
                }
                await Task.Delay(250, timeout.Token);
            }
        }
        catch (OperationCanceledException) when (timeout.IsCancellationRequested) { }
        finally
        {
            timeout.Cancel();
            try { await advertisement; }
            catch (OperationCanceledException) { }
            catch (ObjectDisposedException) { }
            finally { _fileWakeActive = false; }
        }
        cancellationToken.ThrowIfCancellationRequested();
        var recovered = FileConnection(deviceId);
        if (recovered == null) App.LogLifecycle("file-wake no-ready-session");
        return recovered;
    }

    private sealed record TransferBatchResult(
        int Completed,
        IReadOnlyList<string> Failures,
        string DestinationLabel,
        IReadOnlyList<string> SettledPaths,
        int Confirmed,
        int Skipped = 0,
        int Rejected = 0)
    {
        public int Unconfirmed => SettledPaths.Count - Completed - Skipped - Rejected;
    }

    private void RecordSettled(TransferHistoryRecord record)
    {
        // Persist the decision before the next file starts. A user may clear
        // finished siblings or quit while the rest of this batch is in flight.
        if (!string.IsNullOrEmpty(record.PendingId) &&
            !_pendingFileSendStore.SettlePaths(record.PendingId, new[] { record.FilePath }))
            _trayManager.ShowNotification("Hinge", "未能更新发送队列，已保留传输记录。");
        _transferHistoryStore.Upsert(record);
        RefreshTransferHistory();
    }


    private void StartCloudRelayPolling()
    {
        _cloudRelayPollTimer = DispatcherQueue.CreateTimer();
        _cloudRelayPollTimer.IsRepeating = false;
        _cloudRelayPollTimer.Tick += (_, _) => _ = PollCloudRelayAsync();
        _ = PollCloudRelayAsync();
        if (_cloudRelaySettings.IsConfigured)
            _ = StartCloudRelayPresenceAsync(_cloudRelaySettings, _cloudRelayConfiguration.Token);
    }

    private void StopCloudRelayPresence()
    {
        var previous = _cloudRelayPresenceClient;
        _cloudRelayPresenceClient = null;
        _cloudRelayPresenceSupported = false;
        _cloudRelayPeerPresence.Clear();
        previous?.Dispose();
        DispatcherQueue.TryEnqueue(UpdateCloudRelayPresenceUi);
    }

    private async Task StartCloudRelayPresenceAsync(CloudRelaySettings settings, CancellationToken token)
    {
        if (!settings.IsConfigured || _allowClose) return;
        try
        {
            var health = await _cloudRelayClient.GetHealthAsync(settings.Endpoint, token);
            if (token.IsCancellationRequested || settings != _cloudRelaySettings || _allowClose) return;
            if (!health.HasCapability("presence-v1"))
            {
                _cloudRelayPresenceSupported = false;
                DispatcherQueue.TryEnqueue(UpdateCloudRelayPresenceUi);
                return;
            }
            _cloudRelayPresenceSupported = true;
            var client = new CloudRelayPresenceClient(settings, _localIdentity.DeviceId, BuildLocalPresenceJson);
            client.ConnectionChanged += _ => DispatcherQueue.TryEnqueue(UpdateCloudRelayPresenceUi);
            client.PeerUpdated += presence =>
            {
                _cloudRelayPeerPresence[presence.RelayDeviceId] = presence;
                DispatcherQueue.TryEnqueue(UpdateCloudRelayPresenceUi);
            };
            client.SignalReceived += signal =>
            {
                if (signal.DecryptedPayloadJson.Contains("\"inbox_hint\"", StringComparison.Ordinal))
                    DispatcherQueue.TryEnqueue(() => _ = PollCloudRelayAsync());
            };
            var peerRelayIds = _trustStore.GetAllTrustedDevices()
                .Where(d => d.TrustState == TrustState.Trusted)
                .Select(d => CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, d.DeviceId))
                .Distinct(StringComparer.Ordinal)
                .ToArray();
            _cloudRelayPresenceClient = client;
            client.Start(peerRelayIds);
            DispatcherQueue.TryEnqueue(UpdateCloudRelayPresenceUi);
        }
        catch
        {
            // Keep file polling working even if presence handshake is unavailable.
        }
    }

    private string BuildLocalPresenceJson()
    {
        var lanIps = System.Net.NetworkInformation.NetworkInterface.GetAllNetworkInterfaces()
            .Where(ni => ni.OperationalStatus == System.Net.NetworkInformation.OperationalStatus.Up &&
                ni.NetworkInterfaceType != System.Net.NetworkInformation.NetworkInterfaceType.Loopback)
            .SelectMany(ni => ni.GetIPProperties().UnicastAddresses)
            .Select(ua => ua.Address)
            .Where(ip => ip.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork && !System.Net.IPAddress.IsLoopback(ip))
            .Select(ip => ip.ToString())
            .Take(6)
            .ToArray();
        return System.Text.Json.JsonSerializer.Serialize(new
        {
            v = 1,
            kind = "presence",
            online = true,
            platform = "windows",
            appVersion = Constants.AppVersion,
            lanIps,
            desktopSharing = _desktopSharingEnabled,
            desktopRelayReady = _desktopRelayEnabled && ResolveActiveDesktopRelayConfig() != null,
            fileRelayReady = _cloudRelaySettings.IsConfigured,
            ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        });
    }

    private string? _lastRelayInviteBundle;
    private long _lastRelayInviteExpiresAt;

    private async Task ShowRelayInviteDialogAsync(CloudRelaySettingsPage page, string bundle, long expiresAt)
    {
        _lastRelayInviteBundle = bundle;
        _lastRelayInviteExpiresAt = expiresAt;
        var expireTime = DateTimeOffset.FromUnixTimeSeconds(expiresAt).ToLocalTime().ToString("HH:mm:ss");
        var bundleBox = new TextBox
        {
            Text = bundle,
            IsReadOnly = true,
            TextWrapping = TextWrapping.Wrap,
            AcceptsReturn = false,
            MaxHeight = 140
        };
        var panel = new StackPanel { Spacing = 10 };
        panel.Children.Add(new TextBlock
        {
            Text = $"有效期至 {expireTime}（10 分钟内有效、单次使用）。用手机扫描下方二维码、点击「推送到已连接手机」，或在另一台设备的 Hinge → 设置 → Cloud Relay → 点击「粘贴授权包」即可自动接入。",
            TextWrapping = TextWrapping.Wrap,
            Style = (Style)Application.Current.Resources["HingeM3BodyVariantStyle"]
        });
        try
        {
            var qr = Net.Codecrete.QrCodeGenerator.QrCode.EncodeText(
                bundle, Net.Codecrete.QrCodeGenerator.QrCode.Ecc.Low);
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(qr.ToPngBitmap(border: 3, scale: 6).AsBuffer());
            stream.Seek(0);
            var bitmap = new BitmapImage();
            await bitmap.SetSourceAsync(stream);
            var qrImage = new Image
            {
                Source = bitmap,
                Width = 220,
                Height = 220,
                HorizontalAlignment = HorizontalAlignment.Center
            };
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(qrImage, "Cloud Relay 一次性授权二维码");
            panel.Children.Add(new Border
            {
                Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(Microsoft.UI.Colors.White),
                CornerRadius = new CornerRadius(12),
                Padding = new Thickness(8),
                HorizontalAlignment = HorizontalAlignment.Center,
                Child = qrImage
            });
        }
        catch
        {
            // Keep text bundle and copy button available if QR encoding fails.
        }
        panel.Children.Add(bundleBox);
        var actionsRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var copyBtn = new Button
        {
            Content = "再次复制授权包",
            Style = (Style)Application.Current.Resources["HingeM3FilledButtonStyle"]
        };
        copyBtn.Click += (_, _) =>
        {
            var pkg = new DataPackage();
            pkg.SetText(bundle);
            Clipboard.SetContent(pkg);
            page.Status.Text = $"已复制一次性授权包（有效期至 {expireTime}）。";
        };
        var pushBtn = new Button { Content = "推送到已连接手机" };
        pushBtn.Click += async (_, _) =>
        {
            var count = await PushRelayInviteToConnectedPhonesAsync(bundle);
            page.Status.Text = count > 0
                ? $"已向 {count} 台已连接手机推送授权弹窗，请在手机上确认接入。"
                : "当前没有已连接的受信任手机，可改用复制授权包或二维码。";
        };
        actionsRow.Children.Add(copyBtn);
        actionsRow.Children.Add(pushBtn);
        panel.Children.Add(actionsRow);
        var dialog = new ContentDialog
        {
            Title = "一次性授权包已生成",
            Content = new ScrollViewer
            {
                Content = panel,
                VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled
            },
            PrimaryButtonText = "重新生成",
            CloseButtonText = "关闭",
            DefaultButton = ContentDialogButton.Close,
            XamlRoot = page.XamlRoot
        };
        var result = await ShowContentDialogAsync(dialog);
        if (result == ContentDialogResult.Primary)
        {
            _lastRelayInviteBundle = null;
            AuthorizePeerCloudRelay_Click(this, new RoutedEventArgs());
        }
    }

    private async void OpenWebPanelCloudRelay_Click(object sender, RoutedEventArgs e)
    {
        var page = _cloudRelaySettingsPage;
        if (page == null) return;
        if (!_cloudRelaySettings.IsConfigured)
        {
            page.Status.Text = "请先部署并注册当前电脑，再打开管理面板。";
            return;
        }
        page.IsEnabled = false;
        try
        {
            page.Status.Text = "正在签发一次性网页登录票据…";
            var ticket = await _cloudRelayClient.CreateAdminWebTicketAsync(_cloudRelaySettings, _localIdentity.DeviceId);
            var url = $"{_cloudRelaySettings.Endpoint.TrimEnd('/')}/#ticket={Uri.EscapeDataString(ticket)}";
            await Launcher.LaunchUriAsync(new Uri(url));
            page.Status.Text = "已在浏览器免密打开 Relay 管理面板（30 分钟有效，无需输入部署 Token）。";
        }
        catch (CloudRelayException ex) when (ex.StatusCode == System.Net.HttpStatusCode.NotFound)
        {
            page.Status.Text = "当前中转服务尚未升级到 3.3.0，请先点击「原地升级现有 Worker」。";
        }
        catch (Exception ex)
        {
            page.Status.Text = $"打开管理面板失败：{ex.Message}";
        }
        finally
        {
            page.IsEnabled = true;
        }
    }

    private async Task<int> PushRelayInviteToConnectedPhonesAsync(string bundle)
    {
        var trustedIds = _trustStore.GetAllTrustedDevices()
            .Where(d => d.TrustState == TrustState.Trusted)
            .Select(d => d.DeviceId)
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        var targets = _sessionManager.ActiveConnections
            .Where(c => c.IsSessionReady && c.RemoteDeviceId != null && trustedIds.Contains(c.RemoteDeviceId))
            .GroupBy(c => c.RemoteDeviceId!, StringComparer.OrdinalIgnoreCase)
            .Select(g => g.First())
            .ToArray();
        int sent = 0;
        foreach (var target in targets)
        {
            try
            {
                await target.SendJsonAsync(
                    MessageType.ToolCommand,
                    new
                    {
                        commandId = Guid.NewGuid().ToString("N"),
                        command = "pushRelayInvite",
                        payload = new
                        {
                            bundle,
                            senderName = _localIdentity.Name
                        }
                    });
                sent++;
            }
            catch
            {
                // Continue pushing to other connected phones.
            }
        }
        return sent;
    }

    private async void SyncToPhoneCloudRelay_Click(object sender, RoutedEventArgs e)
    {
        var page = _cloudRelaySettingsPage;
        if (page == null) return;
        if (!_cloudRelaySettings.IsConfigured)
        {
            page.Status.Text = "请先部署并注册当前电脑，再同步到手机。";
            return;
        }
        var trustedIds = _trustStore.GetAllTrustedDevices()
            .Where(d => d.TrustState == TrustState.Trusted)
            .Select(d => d.DeviceId)
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        var hasPhone = _sessionManager.ActiveConnections.Any(c =>
            c.IsSessionReady && c.RemoteDeviceId != null && trustedIds.Contains(c.RemoteDeviceId));
        if (!hasPhone)
        {
            page.Status.Text = "当前没有局域网已连接的受信任手机。请先连接手机，或点击「授权新设备」使用二维码/授权包。";
            return;
        }
        page.IsEnabled = false;
        try
        {
            page.Status.Text = "正在生成一次性授权码并推送到已连接手机…";
            var invite = await _cloudRelayClient.CreateInviteAsync(_cloudRelaySettings, _localIdentity.DeviceId);
            var json = System.Text.Json.JsonSerializer.Serialize(new
            {
                endpoint = _cloudRelaySettings.Endpoint,
                key = _cloudRelaySettings.RelayEncryptionKey,
                inviteCode = invite.InviteCode,
                expiresAt = invite.ExpiresAt
            });
            var bundle = "hinge-relay-setup://v2/" + CloudRelayCrypto.ToBase64Url(System.Text.Encoding.UTF8.GetBytes(json));
            _lastRelayInviteBundle = bundle;
            _lastRelayInviteExpiresAt = invite.ExpiresAt;
            var sent = await PushRelayInviteToConnectedPhonesAsync(bundle);
            page.Status.Text = sent > 0
                ? $"已向 {sent} 台已连接手机推送接入确认（10 分钟内有效、单次使用），请在手机上点击「一键接入」。"
                : "推送失败：未找到可用的手机会话。";
        }
        catch (CloudRelayException ex) when (ex.StatusCode == System.Net.HttpStatusCode.NotFound)
        {
            page.Status.Text = "当前中转服务尚未升级到 Hinge Relay 3.3（不支持一次性授权码）。升级 Worker 后即可一键同步到手机。";
        }
        catch (Exception ex)
        {
            page.Status.Text = $"同步到手机失败：{ex.Message}";
        }
        finally
        {
            page.IsEnabled = true;
        }
    }

    private async void AuthorizePeerCloudRelay_Click(object sender, RoutedEventArgs e)
    {
        var page = _cloudRelaySettingsPage;
        if (page == null) return;
        if (!_cloudRelaySettings.IsConfigured)
        {
            page.Status.Text = "请先部署并注册当前电脑，再授权新设备。";
            return;
        }
        // Reuse the active in-memory invite if it still has >30s left so users never lose it.
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        if (!string.IsNullOrEmpty(_lastRelayInviteBundle) && _lastRelayInviteExpiresAt > now + 30)
        {
            var pkg = new DataPackage();
            pkg.SetText(_lastRelayInviteBundle);
            Clipboard.SetContent(pkg);
            await ShowRelayInviteDialogAsync(page, _lastRelayInviteBundle, _lastRelayInviteExpiresAt);
            return;
        }
        page.IsEnabled = false;
        try
        {
            page.Status.Text = "正在生成一次性授权码（10 分钟有效、仅可使用一次）…";
            var invite = await _cloudRelayClient.CreateInviteAsync(_cloudRelaySettings, _localIdentity.DeviceId);
            var json = System.Text.Json.JsonSerializer.Serialize(new
            {
                endpoint = _cloudRelaySettings.Endpoint,
                key = _cloudRelaySettings.RelayEncryptionKey,
                inviteCode = invite.InviteCode,
                expiresAt = invite.ExpiresAt
            });
            var bundle = "hinge-relay-setup://v2/" + CloudRelayCrypto.ToBase64Url(System.Text.Encoding.UTF8.GetBytes(json));
            var pkg = new DataPackage();
            pkg.SetText(bundle);
            Clipboard.SetContent(pkg);
            page.Status.Text = "已生成并复制一次性授权包（10 分钟有效、用完即废）。";
            await ShowRelayInviteDialogAsync(page, bundle, invite.ExpiresAt);
        }
        catch (CloudRelayException ex) when (ex.StatusCode == System.Net.HttpStatusCode.NotFound)
        {
            page.Status.Text = "当前中转服务尚未升级到 Hinge Relay 3.3（不支持一次性授权码）。升级 Worker 后即可免部署 Token 授权手机。";
        }
        catch (Exception ex)
        {
            page.Status.Text = $"生成授权包失败：{ex.Message}";
        }
        finally
        {
            page.IsEnabled = true;
        }
    }

    private async void PasteInviteCloudRelay_Click(object sender, RoutedEventArgs e)
    {
        var page = _cloudRelaySettingsPage;
        if (page == null) return;
        page.IsEnabled = false;
        try
        {
            var content = Clipboard.GetContent();
            if (!content.Contains(StandardDataFormats.Text))
            {
                page.Status.Text = "剪贴板中没有文本内容。请先在已接入的手机上点击「授权新设备」。";
                return;
            }
            var raw = (await content.GetTextAsync()).Trim();
            const string v2Prefix = "hinge-relay-setup://v2/";
            if (!raw.StartsWith(v2Prefix, StringComparison.Ordinal))
            {
                page.Status.Text = "剪贴板中没有有效的 Hinge Relay 授权包（hinge-relay-setup://v2/...）。";
                return;
            }
            var decoded = System.Text.Encoding.UTF8.GetString(CloudRelayCrypto.FromBase64Url(raw[v2Prefix.Length..]));
            using var doc = System.Text.Json.JsonDocument.Parse(decoded);
            var root = doc.RootElement;
            string endpoint = root.GetProperty("endpoint").GetString()!.Trim().TrimEnd('/');
            string key = root.GetProperty("key").GetString()!.Trim();
            string inviteCode = root.GetProperty("inviteCode").GetString()!.Trim();
            CloudRelayCrypto.DecodeKey(key);
            page.Endpoint.Text = endpoint;
            page.Key.Text = key;
            page.Status.Text = "正在使用一次性授权包注册本机…";
            string relayDeviceId = CloudRelayCrypto.ComputeRelayDeviceId(key, _localIdentity.DeviceId);
            var creds = await _cloudRelayClient.RegisterWithInviteAsync(
                endpoint, inviteCode, relayDeviceId, _localIdentity.Name, "windows", Constants.AppVersion);
            page.Enabled.Toggled -= CloudRelayEnabled_Toggled;
            page.Enabled.IsOn = true;
            page.Enabled.Toggled += CloudRelayEnabled_Toggled;
            ApplyCloudRelaySettings(new CloudRelaySettings
            {
                Enabled = true,
                Endpoint = endpoint,
                DeviceToken = creds.DeviceToken,
                RelayEncryptionKey = key
            });
            page.Status.Text = "已通过一次性授权包完成注册并启用！";
        }
        catch (Exception ex)
        {
            page.Status.Text = $"授权接入失败：{ex.Message}";
        }
        finally
        {
            page.IsEnabled = true;
        }
    }

    private void UpdateCloudRelayPresenceUi()
    {
        var page = _cloudRelaySettingsPage;
        if (page == null) return;
        if (!_cloudRelaySettings.IsConfigured)
            page.PresenceStatus.Text = "实时状态通道：未配置";
        else if (!_cloudRelayPresenceSupported)
            page.PresenceStatus.Text = "实时状态通道：当前服务端版本不支持（升级到 Hinge Relay 3.3 即可开启）";
        else if (_cloudRelayPresenceClient?.IsConnected == true)
        {
            int onlinePeers = _cloudRelayPeerPresence.Values.Count(p => p.Online);
            page.PresenceStatus.Text = onlinePeers > 0
                ? $"实时状态通道：已连接 · {onlinePeers} 台受信任设备公网在线"
                : "实时状态通道：已连接 · 等待对端上线";
        }
        else
            page.PresenceStatus.Text = "实时状态通道：正在连接…";
    }

    private void ScheduleCloudRelayPoll(bool active, Exception? failure = null)
    {
        if (_cloudRelayPollTimer == null || !_cloudRelaySettings.IsConfigured || _allowClose) return;
        _cloudRelayPollTimer.Stop();
        _cloudRelayPollTimer.Interval = _cloudRelaySchedule.Next(active, failure);
        _cloudRelayPollTimer.Start();
    }

    private async Task PollCloudRelayAsync()
    {
        var settings = _cloudRelaySettings;
        if (_cloudRelayPollInFlight || !settings.IsConfigured || _allowClose) return;
        _cloudRelayPollInFlight = true;
        var token = _cloudRelayConfiguration.Token;
        bool active = false;
        Exception? failure = null;
        try
        {
            var trustedSenders = _trustStore.GetAllTrustedDevices()
                .Where(device => device.TrustState == TrustState.Trusted)
                .DistinctBy(device => device.DeviceId)
                .ToDictionary(device => CloudRelayCrypto.ComputeRelayDeviceId(
                    settings.RelayEncryptionKey, device.DeviceId), device => device, StringComparer.Ordinal);
            var received = await _cloudRelayTransferService.ReceiveInboxAsync(
                settings, _localIdentity.DeviceId, _receiveDirectory,
                cancellationToken: token,
                allowedSenderRelayDeviceIds: trustedSenders.Keys.ToHashSet(StringComparer.Ordinal),
                onFailure: error => failure = error);
            active = received.Count > 0;
            foreach (var item in received)
            {
                var trusted = trustedSenders[item.SenderRelayDeviceId];
                _transferHistoryStore.Upsert(new TransferHistoryRecord
                {
                    Id = $"cloud-receive-{item.TransferId}",
                    TransferId = item.TransferId,
                    DeviceId = trusted.DeviceId,
                    DeviceName = TransferDeviceName(trusted.DeviceId),
                    FileName = item.FileName,
                    FilePath = item.FilePath,
                    Direction = TransferDirection.Receive,
                    State = TransferState.Completed,
                    BytesTransferred = item.FileSize,
                    TotalBytes = item.FileSize,
                    CreatedAtUtc = DateTimeOffset.UtcNow,
                    UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                _trayManager.ShowNotification("Hinge", $"Cloud Relay 已收到文件：{item.FileName}");
            }

            if (failure is HttpRequestException or OperationCanceledException or CloudRelayException { ShouldPausePolling: true })
                return;
            token.ThrowIfCancellationRequested();
            var waiting = _transferHistoryStore.GetAll().Where(record =>
                record.WaitingForReceipt &&
                record.TransferId.Length > 0).ToList();
            if (waiting.Count == 0) return;
            string sender = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, _localIdentity.DeviceId);
            var receipts = await _cloudRelayClient.GetReceiptsAsync(settings, _localIdentity.DeviceId, token);
            foreach (var receipt in receipts)
            {
                token.ThrowIfCancellationRequested();
                if (receipt.Status != "delivered" || receipt.Version != 1 || receipt.SenderRelayDeviceId != sender ||
                    !Guid.TryParseExact(receipt.TransferId, "D", out _)) continue;
                var record = waiting.FirstOrDefault(item => item.TransferId == receipt.TransferId);
                if (record == null || receipt.ReceiverRelayDeviceId !=
                    CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, record.DeviceId)) continue;
                var current = _transferHistoryStore.GetAll().FirstOrDefault(item => item.Id == record.Id);
                if (current?.WaitingForReceipt != true || current.TransferId != receipt.TransferId) continue;
                _transferHistoryStore.Upsert(current with
                {
                    State = TransferState.Completed,
                    SaveConfirmed = true,
                    BytesTransferred = current.TotalBytes,
                    UpdatedAtUtc = DateTimeOffset.UtcNow,
                    Error = string.Empty
                });
                if (!_transferHistoryStore.GetAll().Any(item => item.Id == current.Id && item.State == TransferState.Completed))
                    continue;
                active = true;
                try
                {
                    await _cloudRelayClient.DeleteReceiptAsync(settings, _localIdentity.DeviceId, receipt.TransferId, token);
                }
                catch (CloudRelayException ex) when (!ex.ShouldPausePolling) { failure = ex; }
            }
            // Expiration alone does not prove non-delivery. Only settle it after
            // a successful receipt check, and never replay the bytes over LAN.
            var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            foreach (var entry in _transferHistoryStore.GetAll().Where(item =>
                         item.WaitingForReceipt && item.RelayExpiresAt > 0 && item.RelayExpiresAt <= now &&
                         waiting.Any(old => old.Id == item.Id && old.TransferId == item.TransferId)))
            {
                _transferHistoryStore.Upsert(entry with
                {
                    State = TransferState.Unconfirmed, RelayExpiresAt = 0, Error = "已过期，未收到回执",
                    UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                active = true;
            }
        }
        catch (Exception exception) { failure = exception; }
        finally
        {
            if (active) DispatcherQueue.TryEnqueue(RefreshTransferHistory);
            _cloudRelayPollInFlight = false;
            if (settings != _cloudRelaySettings) _ = PollCloudRelayAsync();
            else
            {
                ScheduleCloudRelayPoll(active, failure);
                if (failure is CloudRelayException relayError && _cloudRelaySettingsPage != null)
                    _cloudRelaySettingsPage.Status.Text = relayError.Message;
            }
        }
    }

    private async Task<TransferBatchResult?> SendFilesViaCloudAsync(
        string deviceId,
        IEnumerable<string> filePaths,
        CancellationToken cancellationToken,
        string? pendingId = null)
    {
        var settings = _cloudRelaySettings;
        if (!settings.IsConfigured || !_trustStore.IsTrusted(deviceId)) return null;
        using var transfer = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, _cloudRelayConfiguration.Token);
        bool registered;
        try
        {
            registered = await _cloudRelayClient.IsPeerRegisteredAsync(
                settings,
                _localIdentity.DeviceId,
                deviceId,
                transfer.Token);
        }
        catch
        {
            return null;
        }
        if (!registered || !FileRouteAllowed(deviceId)) return null;

        var paths = filePaths
            .Where(path => !string.IsNullOrWhiteSpace(path) && File.Exists(path))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToArray();
        if (paths.Length == 0) return null;

        var failures = new List<string>();
        var settledPaths = new List<string>();
        int confirmed = 0;
        int completed = 0;
        foreach (var path in paths)
        {
            cancellationToken.ThrowIfCancellationRequested();
            if (pendingId != null && !_pendingFileSendStore.ContainsPath(pendingId, path)) continue;
            if (!FileRouteAllowed(deviceId) || transfer.IsCancellationRequested) break;
            var fileInfo = new FileInfo(path);
            var trusted = _trustStore.GetDevice(deviceId);
            var history = FindTransferHistory(pendingId, path) ?? new TransferHistoryRecord
            {
                Id = Guid.NewGuid().ToString("N"),
                DeviceId = deviceId,
                DeviceName = trusted?.Name ?? "Cloud Relay 设备",
                FileName = fileInfo.Name,
                FilePath = path,
                PendingId = pendingId ?? string.Empty,
                Direction = TransferDirection.Send,
                CreatedAtUtc = DateTimeOffset.UtcNow,
                UpdatedAtUtc = DateTimeOffset.UtcNow
            };
            history = history with
            {
                State = TransferState.Transferring,
                RelayExpiresAt = 0,
                TransferId = string.Empty,
                BytesTransferred = 0,
                TotalBytes = fileInfo.Length,
                Error = string.Empty,
                UpdatedAtUtc = DateTimeOffset.UtcNow
            };
            _transferHistoryStore.Upsert(history);
            RefreshTransferHistory();

#if HINGE_TRANSFER_DIAGNOSTICS
            var sendTimer = System.Diagnostics.Stopwatch.StartNew();
            App.LogLifecycle(
                $"file_send_started route=cloud pendingId={pendingId ?? "none"} " +
                $"sizeBytes={fileInfo.Length}");
#endif
            bool finished = false;
            var progressGate = new object();
            var progressReporter = new Progress<TransferProgress>(progress =>
            {
                lock (progressGate)
                {
                    if (finished || progress.State != TransferState.Transferring) return;
                    history = history with
                    {
                        TransferId = progress.TransferId, BytesTransferred = progress.BytesTransferred,
                        TotalBytes = progress.TotalBytes, UpdatedAtUtc = DateTimeOffset.UtcNow
                    };
                    _transferHistoryStore.Upsert(history);
                }
                RefreshTransferHistory();
            });
            void Publishing(string id, long expiresAt)
            {
                lock (progressGate)
                {
                    finished = true;
                    history = history with
                    {
                        TransferId = id, RelayExpiresAt = expiresAt, State = TransferState.Verifying,
                        BytesTransferred = fileInfo.Length, UpdatedAtUtc = DateTimeOffset.UtcNow
                    };
                    _transferHistoryStore.Upsert(history);
                }
                DispatcherQueue.TryEnqueue(RefreshTransferHistory);
            }
            try
            {
                var result = await _cloudRelayTransferService.SendWithStatusAsync(
                    settings,
                    _localIdentity.DeviceId,
                    deviceId,
                    path,
                    progress: progressReporter,
                    cancellationToken: transfer.Token,
                    pendingId: pendingId, publishing: Publishing);
                lock (progressGate) finished = true;
                string transferId = result.TransferId;
#if HINGE_TRANSFER_DIAGNOSTICS
                App.LogLifecycle(
                    $"file_send_timing route=cloud transferId={transferId} " +
                    $"sizeBytes={fileInfo.Length} elapsedMs={sendTimer.ElapsedMilliseconds} " +
                    "result=uploaded");
#endif
                RecordSettled(history with
                {
                    TransferId = transferId,
                    SaveConfirmed = result.Delivered,
                    State = result.Delivered ? TransferState.Completed : TransferState.AwaitingPickup,
                    BytesTransferred = fileInfo.Length,
                    TotalBytes = fileInfo.Length,
                    UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                if (!result.Delivered && _cloudRelayPresenceClient?.IsConnected == true)
                {
                    var peerRelayId = CloudRelayCrypto.ComputeRelayDeviceId(settings.RelayEncryptionKey, deviceId);
                    var hint = System.Text.Json.JsonSerializer.Serialize(new
                    {
                        v = 1, kind = "inbox_hint", transferId, ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
                    });
                    _ = _cloudRelayPresenceClient.SendSignalAsync(peerRelayId, hint);
                }
                if (result.ResumedPendingIds.Count > 0)
                {
                    if (_pendingFileSendStore.SettleRelayRetry(deviceId, path, result.ResumedPendingIds))
                    {
                        // The new row owns the receipt. Merge only stale attempts of this exact upload.
                        _transferHistoryStore.DeleteWhere(item =>
                            item.Direction == TransferDirection.Send && item.DeviceId == deviceId &&
                            result.ResumedPendingIds.Contains(item.PendingId) &&
                            string.Equals(item.FilePath, path, StringComparison.OrdinalIgnoreCase) &&
                            (string.IsNullOrEmpty(item.TransferId) || item.TransferId == transferId) &&
                            item.State is TransferState.WaitingAccept or TransferState.Failed or TransferState.Transferring);
                    }
                    else _trayManager.ShowNotification("Hinge", "续传已完成，但未能更新原待发送队列，请检查本地存储。");
                }
                ScheduleCloudRelayPoll(active: true);
                completed++;
                if (result.Delivered) confirmed++;
                settledPaths.Add(path);
            }
            catch (Exception error) when (history.State == TransferState.Verifying &&
                error is not CloudRelayException { StatusCode: System.Net.HttpStatusCode.Gone })
            {
                RecordSettled(history with
                {
                    State = TransferState.Unconfirmed, UpdatedAtUtc = DateTimeOffset.UtcNow,
                    Error = "上传结果待确认"
                });
                settledPaths.Add(path);
                ScheduleCloudRelayPoll(active: true);
                cancellationToken.ThrowIfCancellationRequested();
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
#if HINGE_TRANSFER_DIAGNOSTICS
                App.LogLifecycle(
                    $"file_send_timing route=cloud pendingId={pendingId ?? "none"} " +
                    $"sizeBytes={fileInfo.Length} elapsedMs={sendTimer.ElapsedMilliseconds} " +
                    "result=cancelled");
#endif
                _transferHistoryStore.Upsert(history with
                {
                    State = TransferState.Cancelled,
                    Error = "用户取消或发送超时",
                    UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                RefreshTransferHistory();
                throw;
            }
            catch (Exception exception)
            {
#if HINGE_TRANSFER_DIAGNOSTICS
                App.LogLifecycle(
                    $"file_send_timing route=cloud pendingId={pendingId ?? "none"} " +
                    $"sizeBytes={fileInfo.Length} elapsedMs={sendTimer.ElapsedMilliseconds} " +
                    $"result=failed errorType={exception.GetType().Name}");
#endif
                _transferHistoryStore.Upsert(history with
                {
                    State = TransferState.Failed,
                    Error = exception.Message,
                    UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                RefreshTransferHistory();
                failures.Add($"{fileInfo.Name}：{exception.Message}");
            }
            finally { lock (progressGate) finished = true; }
        }

        return new TransferBatchResult(completed, failures, "云中转", settledPaths, confirmed);
    }

    private async Task<string?> SendToPhoneFolderAsync(
        SessionConnection target, string path, string destination, CancellationToken token, bool askConflicts,
        IProgress<TransferProgress>? progress = null, Action<string>? committing = null, string? batchId = null)
    {
        bool ask = askConflicts && !string.IsNullOrWhiteSpace(destination) &&
            target.PeerInfo?.Capabilities?.Contains("file-conflict-choice-v1", StringComparer.Ordinal) == true &&
            IsWindowVisible(WindowNative.GetWindowHandle(this));
        try
        {
            return await _transferManager.SendFileAsync(target, path, progress, token,
                destinationPath: destination, committing: committing, askIfExists: ask, batchId: batchId);
        }
        catch (DestinationConflictException conflict) when (ask)
        {
            token.ThrowIfCancellationRequested();
            var dialog = new ContentDialog
            {
                Title = "目标文件夹已有同名文件",
                Content = $"{TransferDeviceName(target.RemoteDeviceId ?? "")} · /{destination.Trim('/')}/{Path.GetFileName(path)}\n" +
                    "保留两份会为新文件添加序号。选择替换后，校验成功才会覆盖原件。跳过只影响当前文件。",
                PrimaryButtonText = "保留两份",
                SecondaryButtonText = "替换",
                CloseButtonText = "跳过",
                DefaultButton = ContentDialogButton.Primary,
                XamlRoot = ((FrameworkElement)Content).XamlRoot
            };
            var choice = await ShowContentDialogAsync(dialog);
            token.ThrowIfCancellationRequested();
            if (choice == ContentDialogResult.None) return null;
            if (!target.IsSessionReady) throw new IOException("目标手机已离线，本次选择已失效。");
            return await _transferManager.SendFileAsync(target, path, progress, token, destinationPath: destination,
                committing: committing, replaceToken: choice == ContentDialogResult.Secondary ? conflict.Token : null, batchId: batchId);
        }
    }

    private async Task<TransferBatchResult?> SendFilesToConnectionAsync(
        SessionConnection connection,
        IEnumerable<string> filePaths,
        string destination,
        CancellationToken cancellationToken,
        bool showFailureDialog,
        string? pendingId = null, bool askConflicts = false)
    {
        var paths = filePaths
            .Where(path => !string.IsNullOrWhiteSpace(path) && File.Exists(path))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToArray();
        if (paths.Length == 0)
        {
            if (showFailureDialog)
            {
                await ShowDialogAsync("无法发送文件", "没有找到可发送的本地文件。", false);
            }
            return null;
        }

        int skipped = 0;
        int rejected = 0;
        var completed = 0;
        var failures = new List<string>();
        var settledPaths = new List<string>();
        int confirmed = 0;
        foreach (var path in paths)
        {
            cancellationToken.ThrowIfCancellationRequested();
            if (pendingId != null && !_pendingFileSendStore.ContainsPath(pendingId, path)) continue;
            if (connection.EstablishedPeer is not { } remote || !FileRouteAllowed(remote.DeviceId))
                break;
            var fileInfo = new FileInfo(path);
            var history = FindTransferHistory(pendingId, path) ?? new TransferHistoryRecord
            {
                Id = Guid.NewGuid().ToString("N"),
                DeviceId = connection.RemoteDeviceId ?? string.Empty,
                DeviceName = GetPhoneTargets().FirstOrDefault(phone =>
                    string.Equals(phone.DeviceId, connection.RemoteDeviceId,
                        StringComparison.OrdinalIgnoreCase))?.Name ??
                    connection.PeerInfo?.Name ?? "Android 设备",
                FileName = fileInfo.Name,
                FilePath = path,
                PendingId = pendingId ?? string.Empty,
                Direction = TransferDirection.Send,
                CreatedAtUtc = DateTimeOffset.UtcNow,
                UpdatedAtUtc = DateTimeOffset.UtcNow
            };
            history = history with
            {
                State = TransferState.Transferring,
                RelayExpiresAt = 0,
                TransferId = string.Empty,
                BytesTransferred = 0,
                TotalBytes = fileInfo.Length,
                Error = string.Empty,
                UpdatedAtUtc = DateTimeOffset.UtcNow
            };
            _transferHistoryStore.Upsert(history);
            RefreshTransferHistory();

            // SendFileAsync reports progress per chunk. Limit disk writes and UI updates
            // while allowing the final byte count through before the save confirmation.
            var progressGate = new object();
            var latestHistory = history;
            var lastProgressUpdate = DateTimeOffset.MinValue;
            var progressStopped = false;
            var progressReporter = new Progress<TransferProgress>(progress =>
            {
                if (progress.State != TransferState.Transferring) return;

                var now = DateTimeOffset.UtcNow;
                lock (progressGate)
                {
                    if (progressStopped) return;
                    if (lastProgressUpdate != DateTimeOffset.MinValue &&
                        now - lastProgressUpdate < TransferProgressUpdateInterval &&
                        progress.BytesTransferred < progress.TotalBytes)
                    {
                        return;
                    }

                    latestHistory = latestHistory with
                    {
                        TransferId = progress.TransferId,
                        State = TransferState.Transferring,
                        BytesTransferred = progress.BytesTransferred,
                        TotalBytes = progress.TotalBytes,
                        UpdatedAtUtc = now
                    };
                    lastProgressUpdate = now;
                    _transferHistoryStore.Upsert(latestHistory);
                }
                RefreshTransferHistory();
            });

            void StopProgress()
            {
                lock (progressGate)
                {
                    progressStopped = true;
                }
            }

#if HINGE_TRANSFER_DIAGNOSTICS
            var sendTimer = System.Diagnostics.Stopwatch.StartNew();
            App.LogLifecycle(
                $"file_send_started route=lan pendingId={pendingId ?? "none"} " +
                $"sizeBytes={fileInfo.Length}");
#endif
            try
            {
                void Committing(string id)
                {
                    lock (progressGate)
                    {
                        progressStopped = true;
                        latestHistory = latestHistory with
                        {
                            State = TransferState.Verifying, TransferId = id,
                            BytesTransferred = fileInfo.Length, UpdatedAtUtc = DateTimeOffset.UtcNow
                        };
                        _transferHistoryStore.Upsert(latestHistory);
                    }
                    DispatcherQueue.TryEnqueue(RefreshTransferHistory);
                }
                Task<string?> SendAsync(SessionConnection target) => SendToPhoneFolderAsync(
                    target, path, destination, cancellationToken, askConflicts, progressReporter, Committing, pendingId);

                string? transferId;
                try
                {
                    transferId = await SendAsync(connection);
                }
                catch (FileTransferStartException) when (!string.IsNullOrEmpty(connection.EstablishedPeer?.DeviceId))
                {
                    string deviceId = connection.EstablishedPeer!.DeviceId;
                    var recovered = await TryWakeDeviceAsync(deviceId, cancellationToken);
                    cancellationToken.ThrowIfCancellationRequested();
                    if (recovered == null || ReferenceEquals(connection, recovered)) throw;
                    connection = recovered;
                    App.LogLifecycle("file_send_retry route=lan reason=interrupted_before_first_chunk");
                    transferId = await SendAsync(connection);
                }
                if (transferId == null)
                {
                    StopProgress();
                    RecordSettled(latestHistory with
                    {
                        State = TransferState.Skipped, UpdatedAtUtc = DateTimeOffset.UtcNow
                    });
                    settledPaths.Add(path);
                    skipped++;
                    continue;
                }
#if HINGE_TRANSFER_DIAGNOSTICS
                App.LogLifecycle(
                    $"file_send_timing route=lan transferId={transferId} " +
                    $"sizeBytes={fileInfo.Length} elapsedMs={sendTimer.ElapsedMilliseconds} " +
                    "result=completed");
#endif

                TransferHistoryRecord completedHistory;
                lock (progressGate)
                {
                    progressStopped = true;
                    completedHistory = latestHistory with
                    {
                        TransferId = transferId,
                        State = TransferState.Completed,
                        SaveConfirmed = connection.PeerInfo?.Capabilities?.Contains("file-save-result-v1", StringComparer.Ordinal) == true,
                        BytesTransferred = fileInfo.Length,
                        TotalBytes = fileInfo.Length,
                        UpdatedAtUtc = DateTimeOffset.UtcNow
                    };
                    latestHistory = completedHistory;
                }
                RecordSettled(completedHistory);
                completed++;
                if (completedHistory.SaveConfirmed) confirmed++;
                settledPaths.Add(path);
            }
            catch (TransferRejectedException exception)
            {
                StopProgress();
                RecordSettled(latestHistory with
                {
                    State = TransferState.Failed, FinalFailure = true,
                    Error = exception.Message, UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                settledPaths.Add(path);
                rejected++;
                failures.Add($"{fileInfo.Name}：{exception.Message}");
            }
            catch (TransferUnconfirmedException exception)
            {
                StopProgress();
                RecordSettled(latestHistory with
                {
                    State = TransferState.Unconfirmed, Error = exception.Message, UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                settledPaths.Add(path);
                cancellationToken.ThrowIfCancellationRequested();
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
#if HINGE_TRANSFER_DIAGNOSTICS
                App.LogLifecycle(
                    $"file_send_timing route=lan pendingId={pendingId ?? "none"} " +
                    $"sizeBytes={fileInfo.Length} elapsedMs={sendTimer.ElapsedMilliseconds} " +
                    "result=cancelled");
#endif
                StopProgress();
                _transferHistoryStore.Upsert(latestHistory with
                {
                    State = TransferState.Cancelled,
                    Error = "用户取消或发送超时",
                    UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                RefreshTransferHistory();
                throw;
            }
            catch (Exception exception)
            {
#if HINGE_TRANSFER_DIAGNOSTICS
                App.LogLifecycle(
                    $"file_send_timing route=lan pendingId={pendingId ?? "none"} " +
                    $"sizeBytes={fileInfo.Length} elapsedMs={sendTimer.ElapsedMilliseconds} " +
                    $"result=failed errorType={exception.GetType().Name}");
#endif
                StopProgress();
                _transferHistoryStore.Upsert(latestHistory with
                {
                    State = TransferState.Failed,
                    Error = exception.Message,
                    UpdatedAtUtc = DateTimeOffset.UtcNow
                });
                RefreshTransferHistory();
                failures.Add($"{Path.GetFileName(path)}：{exception.Message}");
            }
        }

        cancellationToken.ThrowIfCancellationRequested();

        var destinationLabel = string.IsNullOrWhiteSpace(destination)
            ? "手机默认目录"
            : $"手机 /{destination}";

        var result = new TransferBatchResult(completed, failures, destinationLabel, settledPaths, confirmed, skipped, rejected);
        if (failures.Count == 0)
        {
            StatusText.Text = $"已发出 {completed} 项到{destinationLabel}" +
                (result.Unconfirmed > 0 ? $"，另有 {result.Unconfirmed} 项待核对" : "");
            if (_filePage != null) _filePage.StatusText.Text = StatusText.Text;
            return result;
        }

        var summary = $"已发送 {completed} 个文件到 {destinationLabel}。\n失败 {failures.Count} 个：\n" +
            string.Join("\n", failures.Take(5));
        StatusText.Text = $"发送完成：成功 {completed}，失败 {failures.Count}";
        if (_filePage != null) _filePage.StatusText.Text = StatusText.Text;
        if (showFailureDialog)
        {
            await ShowDialogAsync("部分文件发送失败", summary, false);
        }
        return result;
    }

    private TransferHistoryRecord? FindTransferHistory(string? pendingId, string filePath) =>
        string.IsNullOrEmpty(pendingId) ? null : _transferHistoryStore.GetAll().FirstOrDefault(record =>
            record.PendingId == pendingId && !record.SettledForQueue &&
            string.Equals(record.FilePath, filePath, StringComparison.OrdinalIgnoreCase));

    private void EnsurePendingTransferHistory(PendingFileSend pending)
    {
        var deviceName = TransferDeviceName(pending.DeviceId);
        var existing = _transferHistoryStore.GetAll().Where(item => item.PendingId == pending.Id)
            .Select(item => item.FilePath).ToHashSet(StringComparer.OrdinalIgnoreCase);
        var changes = pending.FilePaths.Where(path => !existing.Contains(path))
            .Select(path => new TransferHistoryRecord
            {
                DeviceId = pending.DeviceId, DeviceName = deviceName, FileName = Path.GetFileName(path),
                FilePath = path, PendingId = pending.Id, Direction = TransferDirection.Send,
                State = TransferState.WaitingAccept,
                TotalBytes = File.Exists(path) ? new FileInfo(path).Length : 0,
                CreatedAtUtc = pending.CreatedAtUtc, UpdatedAtUtc = DateTimeOffset.UtcNow
            }).ToArray();
        if (changes.Length == 0) return;
        _transferHistoryStore.UpsertRange(changes);
        RefreshTransferHistory();
    }

    private void MarkPendingTransferHistoryWaiting(string pendingId, IEnumerable<string> paths, string? error = null)
    {
        if (!_pendingFileSendStore.GetAll().Any(item => item.Id == pendingId)) return;
        var pathSet = paths.ToHashSet(StringComparer.OrdinalIgnoreCase);
        _transferHistoryStore.UpsertRange(_transferHistoryStore.GetAll().Where(record =>
            record.PendingId == pendingId && pathSet.Contains(record.FilePath) && !record.SettledForQueue)
            .Select(record => record with
            {
                State = TransferState.WaitingAccept, Error = error ?? string.Empty, UpdatedAtUtc = DateTimeOffset.UtcNow
            }));
        RefreshTransferHistory();
    }

    private void MarkPendingTransferHistoryCancelled(string pendingId)
    {
        _transferHistoryStore.UpsertRange(_transferHistoryStore.GetAll().Where(record =>
            record.PendingId == pendingId && record.CanCancel)
            .Select(record => record with
            {
                State = TransferState.Cancelled, Error = "用户取消", UpdatedAtUtc = DateTimeOffset.UtcNow
            }));
        RefreshTransferHistory();
    }

    private async Task CancelTransferHistoryAsync(TransferHistoryRecord record)
    {
        if (!record.CanCancel || string.IsNullOrWhiteSpace(record.PendingId)) return;
        TransferHistoryRecord[] Batch() => _transferHistoryStore.GetAll()
            .Where(item => item.PendingId == record.PendingId && item.DeviceId == record.DeviceId).ToArray();
        var batch = Batch();
        var remaining = batch.Count(item => item.CanCancel);
        if (remaining == 0) return;
        if (batch.Length > 1 && !await ConfirmFileActionAsync(((FrameworkElement)Content).XamlRoot,
                $"取消发给「{record.DeviceName}」的剩余任务？",
                $"本批共 {batch.Length} 项。已发出、已上传和正在确认的文件无法撤回。",
                $"取消剩余 {remaining} 项", destructive: true, dismissText: "保留任务")) return;

        batch = Batch();
        if (!batch.Any(item => item.CanCancel)) return;
        if (!_pendingFileSendStore.Remove(record.PendingId))
        {
            StatusText.Text = "队列已变化或无法更新，请查看最新记录。";
            RefreshTransferHistory();
            return;
        }
        if (!batch.Any(item => item.State == TransferState.Verifying) &&
            _pendingSendCancellations.TryGetValue(record.PendingId, out var cancellation))
            cancellation.Cancel();
        MarkPendingTransferHistoryCancelled(record.PendingId);
        StatusText.Text = $"已停止发给{record.DeviceName}的剩余任务";
    }

    private void RefreshExplorerSendMenu()
    {
        var lastDeviceId = _trustStore.GetAllTrustedDevices()
            .Where(device => device.TrustState == TrustState.Trusted)
            .OrderByDescending(device => device.LastSeen)
            .ThenByDescending(device => device.PairedAt)
            .Select(device => device.DeviceId).FirstOrDefault();
        var phones = GetPhoneTargets();
        ExplorerSendMenu.Refresh(Environment.ProcessPath, PhoneDeviceTarget.ForSendMenu(phones, lastDeviceId)
            .SelectMany(device => ExplorerSendMenu.ActionsFor(device.DeviceId, device.RecipientName(phones),
                device.IsConnected, _cloudRelaySettings.IsConfigured)),
            App.LogLifecycle);
    }

    private string TransferDeviceName(string id)
    {
        var phones = GetPhoneTargets();
        var phone = phones.FirstOrDefault(item => string.Equals(item.DeviceId, id, StringComparison.OrdinalIgnoreCase));
        return phone?.RecipientName(phones) ?? _trustStore.GetDevice(id)?.Name ?? "Android 手机";
    }

    private SessionConnection? GetConnectedConnection()
    {
        // Device selection is an explicit route, never 'whichever socket was
        // first'. An offline chosen phone must not cause a write to another.
        if (ContentFrame.Content is FileManagementPage { IsPhoneSelected: true } files)
            return files.SelectedPhoneDeviceId is { } id
                ? _sessionManager.ConnectionForDevice(id) : null;
        return SelectedWorkspaceConnection();
    }

    private SessionConnection? GetFileConnection(RemoteFileEntry entry) =>
        string.IsNullOrWhiteSpace(entry.SourceDeviceId) ? GetConnectedConnection() : _sessionManager.ConnectionForDevice(entry.SourceDeviceId);

    internal static async Task<ContentDialogResult> ShowM3ContentDialogAsync(ContentDialog dialog) =>
        await ShowContentDialogAsync(dialog);

    internal static void ApplyM3ContentDialogStyle(ContentDialog dialog)
    {
        if (dialog.XamlRoot?.Content is FrameworkElement owner)
            dialog.RequestedTheme = owner.ActualTheme;
        ThemeBrushes.ApplyControlResources(dialog);
        if (dialog.Content is DependencyObject content) ThemeBrushes.ApplyLogicalControlResources(content);
        var resources = Application.Current.Resources;
        dialog.Background = ThemeBrushes.MutedSurface(dialog);
        dialog.Foreground = ThemeBrushes.Primary(dialog);
        dialog.BorderBrush = ThemeBrushes.Border(dialog);
        dialog.BorderThickness = new Thickness(1);
        dialog.CornerRadius = ThemeBrushes.CornerRadius;
        // WinUI swaps Primary/Secondary/Close to built-in 32px AccentButtonStyle/DefaultButtonStyle
        // whenever DefaultButton is set, overriding custom HingeM3 button heights and radii.
        dialog.DefaultButton = ContentDialogButton.None;
        dialog.PrimaryButtonStyle ??= (Style)resources["HingeM3FilledButtonStyle"];
        dialog.SecondaryButtonStyle ??= (Style)resources["HingeM3TonalButtonStyle"];
        dialog.CloseButtonStyle ??= (Style)resources["HingeM3TextButtonStyle"];
        dialog.Resources["AccentButtonStyle"] = resources["HingeM3FilledButtonStyle"];
        dialog.Resources["DefaultButtonStyle"] = resources["HingeM3TextButtonStyle"];
        dialog.TitleTemplate = (DataTemplate)resources["HingeM3DialogTitleTemplate"];
        if (dialog.Content is string)
            dialog.ContentTemplate = (DataTemplate)resources["HingeM3DialogMessageTemplate"];
    }

    internal static async Task<ContentDialogResult> ShowContentDialogAsync(ContentDialog dialog, Func<bool>? stillNeeded = null)
    {
        await _contentDialogGate.WaitAsync();
        try
        {
            if (stillNeeded?.Invoke() == false) return ContentDialogResult.None;
            ApplyM3ContentDialogStyle(dialog);
            return await dialog.ShowAsync();
        }
        finally
        {
            _contentDialogGate.Release();
        }
    }

    internal static async Task<bool> ConfirmFileActionAsync(
        XamlRoot xamlRoot, string title, string message, string confirmText, bool destructive = false,
        string dismissText = "取消")
    {
        var resources = Application.Current.Resources;
        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = title,
            Content = message,
            // WinUI focuses the first command and keeps custom styles when no default is declared.
            PrimaryButtonText = dismissText,
            PrimaryButtonStyle = (Style)resources["HingeM3TonalButtonStyle"],
            SecondaryButtonText = confirmText,
            SecondaryButtonStyle = (Style)resources[destructive ? "HingeM3DestructiveButtonStyle" : "HingeM3FilledButtonStyle"]
        };
        return await ShowContentDialogAsync(dialog) == ContentDialogResult.Secondary;
    }

    private async Task ShowDialogAsync(string title, string message, bool primary)
    {
        var dialog = new ContentDialog
        {
            Title = title,
            Content = message,
            CloseButtonText = primary ? "关闭" : "知道了",
            XamlRoot = ((FrameworkElement)Content).XamlRoot
        };
        await ShowContentDialogAsync(dialog);
    }

    private Task ShowStatusAsync(string title, string message)
    {
        StatusText.Text = message;
        return ShowStatusDialogSafelyAsync(title, message);
    }

    private async Task ShowStatusDialogSafelyAsync(string title, string message)
    {
        try
        {
            await ShowDialogAsync(title, message, primary: false);
        }
        catch
        {
            // A status dialog is best effort. It must never turn a background
            // connection notification into an unobserved UI task exception.
        }
    }

    private void StopAdbWork()
    {
        if (_wirelessAdbRecoveryCancellation is { } recovery) _ = recovery.CancelAsync();
        foreach (var screen in _screenSessions.Values)
            screen.Cancel();
        if (_wirelessAdbClipboardSyncCancellation is { } clipboard) _ = clipboard.CancelAsync();
        if (_adbConsoleCancellation is { } console) _ = console.CancelAsync();
        if (_wirelessAdbQrCancellation is { } qr) _ = qr.CancelAsync();
        var manager = _wirelessAdbConnectionManager;
        _wirelessAdbConnectionManager = null;
        if (manager != null) _ = manager.DisposeAsync();
    }

    private void OnClosed(object sender, WindowEventArgs args)
    {
        AdbProcessGate.Shared.SessionEnding = true;
        _bleRecovery?.Cancellation.Cancel();
        StopAdbWork();
        StopWirelessAdbInventory();
        AdbProcessGate.TryStopPrivateServer();
        _desktopSharingClosed = true;
        _desktopRelayDeployment?.Cancel();
        _ = StopDesktopSharingAsync();
        ThemeBrushes.PaletteChanged -= IntegratedTitleBar_PaletteChanged;
        AppNavigation.UnregisterPropertyChangedCallback(NavigationView.IsPaneOpenProperty, _paneOpenChangedToken);
        if (_windowXamlRoot != null) _windowXamlRoot.Changed -= IntegratedTitleBar_RootChanged;
        CancelHistoricalReconnect();
        Clipboard.ContentChanged -= DesktopClipboard_ContentChanged;
        _wirelessAdbClipboardBridge?.Dispose();
        _wirelessAdbClipboardBridge = null;
        ExplorerSendMenu.Clear();
        ReleaseWindowIcons();
        UninitializeNativeFileDrop();
        if (_appWindow != null)
        {
            _appWindow.Closing -= AppWindow_Closing;
            _appWindow.Changed -= IntegratedTitleBar_WindowChanged;
        }
        _discoveryService.Dispose();
        _sessionManager.Dispose();
        _transferManager.Dispose();
        _cloudRelayPollTimer?.Stop();
        _cloudRelayConfiguration.Cancel();
        _cloudRelayClient.Dispose();
        _notificationManager.Dispose();
        _remoteInputManager.Dispose();
        _wakeAdvertiser.Dispose();
        _trayManager.Dispose();
        _shellSendPipeServer.Dispose();
    }

    public void RestoreFromTray()
    {
        _appWindow?.Show();
        Activate();
        RefreshTaskbarIcon();
    }

    private static string ShortId(string value) => value.Length <= 8 ? value : value[..8] + "...";
    private static string Preview(string value) => value.Length <= 32 ? value : value[..32] + "...";

    private static IReadOnlyList<IPAddress> OrderAddresses(IEnumerable<string> addresses)
    {
        var localAddresses = new List<(IPAddress Address, IPAddress Mask)>();
        foreach (var networkInterface in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (networkInterface.OperationalStatus != OperationalStatus.Up ||
                networkInterface.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                NetworkInterfaceHelper.IsVirtualOrVpnInterface(networkInterface))
            {
                continue;
            }

            try
            {
                foreach (var unicast in networkInterface.GetIPProperties().UnicastAddresses)
                {
                    if (unicast.Address.AddressFamily == AddressFamily.InterNetwork &&
                        unicast.IPv4Mask != null)
                    {
                        localAddresses.Add((unicast.Address, unicast.IPv4Mask));
                    }
                }
            }
            catch
            {
                // An adapter may disappear while Wi-Fi changes; ignore it.
            }
        }

        return addresses
            .Select(value => IPAddress.TryParse(value, out var address) ? address : null)
            .Where(address => address != null)
            .Select(address => address!)
            .Distinct()
            .OrderByDescending(address => localAddresses.Any(local => IsSameSubnet(address, local.Address, local.Mask)))
            .ThenBy(address => address.Equals(IPAddress.Loopback) || address.GetAddressBytes()[0] == 169)
            .ToList();
    }

    private static bool IsSameSubnet(IPAddress left, IPAddress right, IPAddress mask)
    {
        byte[] leftBytes = left.GetAddressBytes();
        byte[] rightBytes = right.GetAddressBytes();
        byte[] maskBytes = mask.GetAddressBytes();
        return leftBytes.Length == rightBytes.Length &&
               leftBytes.Length == maskBytes.Length &&
               leftBytes.Select((value, index) => (byte)(value & maskBytes[index]))
                   .SequenceEqual(rightBytes.Select((value, index) => (byte)(value & maskBytes[index])));
    }
}
