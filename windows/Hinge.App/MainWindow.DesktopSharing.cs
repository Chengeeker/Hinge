using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using Hinge.Core;
using Hinge.Platform;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Storage;

namespace Hinge.App;

public sealed partial class MainWindow
{
    private DesktopMediaServer? _desktopMediaServer;
    private X509Certificate2? _desktopCertificate;
    private readonly SemaphoreSlim _desktopLifecycle = new(1, 1);
    private bool _desktopToggleChanging;
    private bool _desktopSettingsBusy;
    private volatile bool _desktopSharingClosed;
    private volatile bool _desktopSharingEnabled = LoadDesktopFlag(DesktopSharingEnabledSettingName);
    private volatile bool _desktopTunnelEnabled = LoadDesktopFlag(DesktopTunnelEnabledSettingName);
    private string? _desktopTunnelError;
    private string? _desktopSharingError;
    private string? _desktopEncoderStatus;
    private DesktopVideoSettings _desktopVideoSettings = LoadDesktopVideoSettings();

    private const string DesktopSharingEnabledSettingName = "DesktopSharingEnabled";
    private const string DesktopTunnelEnabledSettingName = "DesktopTunnelEnabled";
    private const string DesktopVideoSettingsSettingName = "DesktopVideoSettingsV1";

    private static bool LoadDesktopFlag(string name)
    {
        if (ReadUserSetting(name) is int registryValue)
            return registryValue == 1;
        try
        {
            if (ApplicationData.Current.LocalSettings.Values[name] is bool value)
            {
                WriteUserSetting(name, value ? 1 : 0);
                return value;
            }
        }
        catch { }
        return false;
    }

    private static void SaveDesktopFlag(string name, bool value)
    {
        WriteUserSetting(name, value ? 1 : 0);
        try { ApplicationData.Current.LocalSettings.Values[name] = value; }
        catch { }
    }

    private static DesktopVideoSettings LoadDesktopVideoSettings()
    {
        try
        {
            var json = ReadUserSetting(DesktopVideoSettingsSettingName) as string;
            if (json == null && ApplicationData.Current.LocalSettings.Values[DesktopVideoSettingsSettingName] is string localJson)
            {
                json = localJson;
                WriteUserSetting(DesktopVideoSettingsSettingName, json);
            }
            if (json is not null &&
                JsonSerializer.Deserialize<DesktopVideoSettings>(json) is { } settings)
            {
                settings.Validate();
                return settings;
            }
        }
        catch (Exception error) { System.Diagnostics.Debug.WriteLine("Desktop video settings: " + error.Message); }
        return new DesktopVideoSettings();
    }

    private bool IsDesktopPeerAllowed(string id) => _trustStore.IsTrusted(id) &&
        _sessionManager.ActiveConnections.Any(connection => connection.State == SessionState.Connected &&
            connection.RemoteDeviceId == id && string.Equals(connection.PeerInfo?.Platform, "android", StringComparison.OrdinalIgnoreCase));

    // The dedicated listener also requires the certificate pinned during a LAN desktop session.
    private bool IsDesktopTunnelPeerAllowed(string id) =>
        !_desktopSharingClosed && _desktopSharingEnabled && _desktopTunnelEnabled && _trustStore.IsTrusted(id);

    private void SetDesktopSettingsBusy(RemoteInputSettingsPage page, bool busy)
    {
        _desktopSettingsBusy = busy;
        page.ApplyDesktopVideo.IsEnabled = page.ShareDesktop.IsEnabled = page.ResetDesktopPeers.IsEnabled = !busy;
        page.RefreshDesktopMonitors.IsEnabled = !busy;
        page.StopDesktop.IsEnabled = page.AllowDesktopTunnel.IsEnabled = !busy && _desktopMediaServer != null;
        UpdateDesktopRelayUi(page);
    }

    private void ConfigureDesktopSharing(RemoteInputSettingsPage page)
    {
        page.DesktopFps.Value = _desktopVideoSettings.FramesPerSecond;
        page.DesktopEdge.Value = _desktopVideoSettings.LongestEdge;
        page.DesktopBitrate.Value = _desktopVideoSettings.Bitrate / 1_000_000.0;
        page.ShareDesktopAudio.IsChecked = _desktopVideoSettings.ShareAudio;
        void UpdateQualityLabels()
        {
            page.DesktopFpsCaption.Text = $"帧率上限：{page.DesktopFps.Value:0} FPS";
            page.DesktopEdgeCaption.Text = $"画面最长边：{page.DesktopEdge.Value:0} 像素";
            page.DesktopBitrateCaption.Text = $"目标码率：{page.DesktopBitrate.Value:0} Mbps";
        }
        UpdateQualityLabels();
        page.DesktopFps.ValueChanged += (_, _) => UpdateQualityLabels();
        page.DesktopEdge.ValueChanged += (_, _) => UpdateQualityLabels();
        page.DesktopBitrate.ValueChanged += (_, _) => UpdateQualityLabels();
        page.RefreshDesktopMonitors.Click += async (_, _) => await RefreshDesktopMonitorsAsync(page);
        _ = RefreshDesktopMonitorsAsync(page);
        page.ApplyDesktopVideo.Click += async (_, _) =>
        {
            SetDesktopSettingsBusy(page, true);
            try
            {
                if (page.DesktopMonitor.SelectedItem is not ComboBoxItem { Tag: DesktopMonitor monitor })
                    throw new InvalidOperationException("请选择当前已连接的显示器。");
                var settings = _desktopVideoSettings with {
                    Monitor = monitor.Index, MonitorDeviceName = monitor.DeviceName,
                    FramesPerSecond = (int)Math.Round(page.DesktopFps.Value),
                    LongestEdge = (int)Math.Round(page.DesktopEdge.Value),
                    Bitrate = (int)Math.Round(page.DesktopBitrate.Value) * 1_000_000,
                    ShareAudio = page.ShareDesktopAudio.IsChecked == true };
                settings.Validate();
                var json = JsonSerializer.Serialize(settings);
                WriteUserSetting(DesktopVideoSettingsSettingName, json);
                try { ApplicationData.Current.LocalSettings.Values[DesktopVideoSettingsSettingName] = json; }
                catch { }
                if (settings == _desktopVideoSettings) return;
                _desktopVideoSettings = settings;
                bool restart = _desktopMediaServer != null;
                if (restart) { await StopDesktopSharingAsync(); await StartDesktopSharingAsync(); }
                UpdateDesktopSharingUi();
            }
            catch (Exception error) { page.DesktopStatus.Text = "画质设置未能应用：" + error.Message; }
            finally { SetDesktopSettingsBusy(page, false); }
        };
        page.ShareDesktop.IsOn = _desktopSharingEnabled;
        page.ManualDesktopTunnel.IsExpanded = _desktopTunnelEnabled;
        page.AllowDesktopRelay.Toggled += async (_, _) =>
        {
            if (_desktopToggleChanging || _desktopSettingsBusy) return;
            await ChangeDesktopRelayAsync(page, page.AllowDesktopRelay.IsOn);
        };
        page.ReplaceDesktopRelay.Click += async (_, _) => await ChangeDesktopRelayAsync(page, true, replace: true);
        page.AllowDesktopTunnel.Toggled += async (_, _) =>
        {
            if (_desktopToggleChanging || _desktopSettingsBusy) return;
            await ChangeDesktopTunnelAsync(page, page.AllowDesktopTunnel.IsOn);
        };
        page.Loaded += (_, _) =>
        {
            if (_desktopTunnelEnabled) _ = RefreshDesktopTunnelRoutesAsync(page);
        };
        page.StopDesktop.Click += async (_, _) =>
        {
            SetDesktopSettingsBusy(page, true);
            try
            {
                SetDesktopSharingEnabled(false);
                await StopDesktopSharingAsync();
            }
            finally { SetDesktopSettingsBusy(page, false); }
        };
        page.ResetDesktopPeers.Click += async (_, _) =>
        {
            var dialog = new ContentDialog { Title = "清除手机桌面身份？",
                Content = "桌面共享和公网远控会关闭。下次请在局域网内重新核对身份码。",
                PrimaryButtonText = "清除", CloseButtonText = "取消", DefaultButton = ContentDialogButton.Close,
                XamlRoot = ((FrameworkElement)Content).XamlRoot };
            if (await ShowContentDialogAsync(dialog) != ContentDialogResult.Primary) return;
            SetDesktopSettingsBusy(page, true);
            try
            {
                SetDesktopSharingEnabled(false);
                await StopDesktopSharingAsync();
                File.Delete(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Hinge", "desktop-peer-pins.json"));
                page.DesktopStatus.Text = "已清除手机身份，重新开启共享后核对身份码。";
            }
            catch (Exception error) { page.DesktopStatus.Text = "无法清除桌面身份：" + error.Message; }
            finally { SetDesktopSettingsBusy(page, false); }
        };
        page.ShareDesktop.Toggled += async (_, _) =>
        {
            if (_desktopToggleChanging) return;
            SetDesktopSettingsBusy(page, true);
            try
            {
                if (page.ShareDesktop.IsOn) await StartDesktopSharingAsync();
                else
                {
                    SetDesktopSharingEnabled(false);
                    await StopDesktopSharingAsync();
                }
            }
            catch (Exception exception)
            {
                SetDesktopSharingEnabled(false);
                _desktopToggleChanging = true; page.ShareDesktop.IsOn = false; _desktopToggleChanging = false;
                page.DesktopStatus.Text = "桌面共享无法启动：" + exception.Message;
            }
            finally { SetDesktopSettingsBusy(page, false); }
        };
        UpdateDesktopSharingUi();
    }

    private async Task RefreshDesktopMonitorsAsync(RemoteInputSettingsPage page)
    {
        page.RefreshDesktopMonitors.IsEnabled = page.ApplyDesktopVideo.IsEnabled = false;
        string? selectedName = ((page.DesktopMonitor.SelectedItem as ComboBoxItem)?.Tag as DesktopMonitor)?.DeviceName ?? _desktopVideoSettings.MonitorDeviceName;
        try
        {
            var monitors = await new NativeDesktopVideoSource().ListMonitorsAsync();
            if (_desktopSharingClosed) return;
            page.DesktopMonitor.Items.Clear();
            foreach (var monitor in monitors) {
                var item = new ComboBoxItem { Tag = monitor, Content = new TextBlock {
                    Text = monitor.ToString(), Style = (Style)Application.Current.Resources["HingeM3BodyStyle"] } };
                page.DesktopMonitor.Items.Add(item);
                if (selectedName == null ? monitor.Index == _desktopVideoSettings.Monitor : monitor.DeviceName == selectedName)
                    page.DesktopMonitor.SelectedItem = item;
            }
            if (page.DesktopMonitor.SelectedItem == null) {
                page.DesktopMonitor.PlaceholderText = "请选择已连接的显示器";
                page.DesktopStatus.Text = "原显示器不可用，请重新选择后保存；不会自动共享其他屏幕。";
            }
        }
        catch (Exception error) { page.DesktopStatus.Text = "无法刷新显示器：" + error.Message; }
        finally { page.RefreshDesktopMonitors.IsEnabled = page.ApplyDesktopVideo.IsEnabled = !_desktopSettingsBusy; }
    }

    private async Task ChangeDesktopTunnelAsync(RemoteInputSettingsPage page, bool enabled)
    {
        SetDesktopSettingsBusy(page, true);
        try
        {
            if (enabled)
            {
                UpdateDesktopSharingUi();
                var dialog = new ContentDialog
                {
                    Title = "允许通过私网隧道远控？",
                    Content = $"仅允许已在局域网核对过桌面身份的受信手机。请自行配置 Cloudflare Tunnel 和 WARP，电脑将监听 TCP {DesktopMediaServer.TunnelPort}。\n\n" +
                        "远控会消耗电脑上行和手机流量。按 2 Mbps 视频估算，每小时约 0.9 GB，音频和网络开销另计，运营商可能收费。\n\n" +
                        "启用会中断当前观看。退出后重新启动 Hinge 会恢复此设置，关闭桌面共享会同时关闭公网远控。",
                    PrimaryButtonText = "允许", CloseButtonText = "取消", DefaultButton = ContentDialogButton.Close,
                    XamlRoot = ((FrameworkElement)Content).XamlRoot,
                };
                if (await ShowContentDialogAsync(dialog) != ContentDialogResult.Primary) return;
            }
            if (_desktopSharingClosed || !_desktopSharingEnabled || _desktopMediaServer == null) return;
            _desktopTunnelError = null;
            _desktopTunnelEnabled = enabled;
            if (!enabled) SaveDesktopFlag(DesktopTunnelEnabledSettingName, false);
            await StopDesktopSharingAsync();
            await StartDesktopSharingAsync();
        }
        catch (Exception error)
        {
            if (_desktopMediaServer == null) SetDesktopSharingEnabled(false);
            _desktopTunnelError = "无法更改公网远控设置，请重新开启桌面共享。" + error.Message;
        }
        finally
        {
            SetDesktopSettingsBusy(page, false);
            UpdateDesktopSharingUi();
        }
    }

    private static async Task RefreshDesktopTunnelRoutesAsync(RemoteInputSettingsPage page)
    {
        try
        {
            var routes = await Task.Run(() => NetworkInterfaceHelper.GetPhysicalLanEndpoints()
                .Select(endpoint => endpoint.Address).Where(NetworkInterfaceHelper.IsPrivateIPv4)
                .Distinct().Select(address => $"{address}/32").ToArray());
            page.DesktopTunnelRoutes.Text = routes.Length == 0
                ? "未找到私网 IPv4 地址，请检查电脑网络。"
                : "本机可选路由　" + string.Join("、", routes);
        }
        catch { page.DesktopTunnelRoutes.Text = "无法读取网卡，请在 Windows 网络设置中确认私网 IPv4 地址。"; }
    }

    private async Task StartDesktopSharingAsync()
    {
        await _desktopLifecycle.WaitAsync();
        try
        {
            if (_desktopSharingClosed || _desktopMediaServer != null) return;
            if (!_desktopSharingEnabled) _desktopTunnelEnabled = _desktopRelayEnabled = false;
            _desktopSharingError = null;
            _desktopTunnelError = null;
            _desktopEncoderStatus = null;
            _desktopCertificate = await DesktopCertificateStore.LoadOrCreateAsync();
            await LoadDesktopRelayAsync();
            var source = new NativeDesktopVideoSource();
            if (_desktopSharingClosed) return;
            var settings = _desktopVideoSettings;
            var server = new DesktopMediaServer(_desktopCertificate, IsDesktopPeerAllowed, ApproveDesktopPeerAsync,
                async (id, request, token) =>
                {
                    // Windows can renumber displays after sleep; capture and input must share the same current target.
                    var videoSettings = await source.BindMonitorAsync(settings.ForProfile(request.Profile), token);
                    var control = _remoteInputManager.BeginAuthenticatedControl(id, Win32InputInjector.ForDesktop(videoSettings.MonitorDeviceName!));
                    return new DesktopStreamViewer(source.CaptureAsync(videoSettings, captureAudio: request.Audio), control, videoSettings);
                },
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Hinge", "desktop-peer-pins.json"),
                action =>
                {
                    try { DesktopSystemActions.Execute(action); }
                    catch (Exception error) { throw new IOException("系统操作未能执行：" + error.Message, error); }
                }, isTrustedTunnelPeer: _desktopTunnelEnabled ? IsDesktopTunnelPeerAllowed : null,
                relay: _desktopRelayEnabled
                    ? (_desktopRelayConfig ?? (_cloudRelayPresenceSupported ? DesktopRelayConfig.FromUnified(_cloudRelaySettings, _localIdentity.DeviceId) : null))
                    : null,
                isTrustedRelayPeer: IsDesktopRelayPeerAllowed);
            source.EncoderSelected += (_, message) => DispatcherQueue.TryEnqueue(() =>
            {
                if (_desktopMediaServer != server) return;
                _desktopEncoderStatus = message;
                UpdateDesktopSharingUi();
            });
            server.StatusChanged += (_, _) => DispatcherQueue.TryEnqueue(() =>
            {
                if (_desktopMediaServer != server) return;
                if (server.ActiveDeviceId == null) _desktopEncoderStatus = null;
                if (server.ActiveDeviceId != null) _desktopSharingError = null;
                UpdateDesktopSharingUi();
            });
            server.Error += (_, message) => DispatcherQueue.TryEnqueue(() =>
            {
                if (_desktopMediaServer != server) return;
                _desktopSharingError = message;
                App.LogLifecycle("desktop-connection-error " + message.Replace('\r', ' ').Replace('\n', ' '));
                UpdateDesktopSharingUi();
            });
            try { server.Start(); _desktopMediaServer = server; }
            catch { await server.DisposeAsync(); throw; }
            if (_desktopTunnelEnabled && !server.TunnelListening)
            {
                _desktopTunnelEnabled = false;
                _desktopTunnelError = $"无法监听 TCP {DesktopMediaServer.TunnelPort}，请检查端口占用后重新开启公网远控。局域网共享仍可用。";
            }
            SaveDesktopFlag(DesktopTunnelEnabledSettingName, _desktopTunnelEnabled);
            SetDesktopSharingEnabled(true);
            UpdateDesktopSharingUi();
        }
        catch { _desktopCertificate?.Dispose(); _desktopCertificate = null; throw; }
        finally { _desktopLifecycle.Release(); }
    }

    private async Task StopDesktopSharingAsync()
    {
        await _desktopLifecycle.WaitAsync();
        try
        {
            var server = _desktopMediaServer; _desktopMediaServer = null;
            _desktopSharingError = null;
            try { if (server != null) await server.DisposeAsync(); }
            finally { _desktopCertificate?.Dispose(); _desktopCertificate = null; }
            DispatcherQueue.TryEnqueue(UpdateDesktopSharingUi);
        }
        finally { _desktopLifecycle.Release(); }
    }

    private void UpdateDesktopSharingUi()
    {
        if (_remoteInputSettingsPage is not { } page) return;
        _desktopToggleChanging = true;
        page.ShareDesktop.IsOn = _desktopSharingEnabled;
        page.AllowDesktopTunnel.IsOn = _desktopSharingEnabled && _desktopTunnelEnabled;
        page.AllowDesktopRelay.IsOn = _desktopSharingEnabled && _desktopRelayEnabled;
        _desktopToggleChanging = false;
        UpdateDesktopRelayUi(page);
        page.StopDesktop.IsEnabled = page.AllowDesktopTunnel.IsEnabled = !_desktopSettingsBusy && _desktopMediaServer != null;
        bool listening = _desktopTunnelEnabled && _desktopMediaServer?.TunnelListening == true;
        if (listening && page.DesktopTunnelSetup.Visibility != Visibility.Visible)
            _ = RefreshDesktopTunnelRoutesAsync(page);
        page.DesktopTunnelSetup.Visibility = listening ? Visibility.Visible : Visibility.Collapsed;
        page.DesktopTunnelStatus.Text = _desktopTunnelError ?? (!_desktopSharingEnabled
            ? "请先开启桌面共享，并在局域网内与手机核对桌面身份。"
            : !_desktopTunnelEnabled
            ? "通过自建 Cloudflare Tunnel 和 WARP 远控，仅限已核验桌面身份的手机。连接会消耗流量。"
            : !listening ? "正在等待桌面共享服务启动。"
            : _desktopMediaServer?.ActiveTunnel == true ? "正在通过私网隧道共享桌面，持续消耗网络流量。"
            : $"本机正在监听 TCP {DesktopMediaServer.TunnelPort}，请用手机验证隧道连通性。");
        page.DesktopEncoderStatus.Text = _desktopMediaServer == null ? "未启动桌面编码" :
            _desktopEncoderStatus == null ? "手机连接后显示实际编码器；优先硬件编码，不可用时自动回退。" :
            "实际编码器：" + _desktopEncoderStatus.Replace("encoder=", "").Replace(" hardware=1", " · 硬件编码").Replace(" hardware=0", " · 软件编码").Replace(" dimensions=", " · ").Replace(" fps=", " · 目标 FPS ");
        page.DesktopStatus.Text = _desktopMediaServer == null ? !_desktopSharingEnabled ? "桌面共享已关闭" :
            _desktopSharingError != null ? "已保留开启状态，但本次启动失败；关闭后重新开启可重试：" + _desktopSharingError : "正在恢复桌面共享…" :
            _desktopMediaServer.ActiveDeviceId is { } id ? $"正在向 {_trustStore.GetDevice(id)?.Name ?? "手机"} 共享桌面" :
            _desktopSharingError != null ? "等待重连，上次连接原因：" + _desktopSharingError :
            $"桌面共享已开启，等待手机连接（显示器 {_desktopVideoSettings.Monitor + 1} · H.264 · {_desktopVideoSettings.FramesPerSecond} FPS · {_desktopVideoSettings.LongestEdge} 像素 · {_desktopVideoSettings.Bitrate / 1_000_000} Mbps）";
    }

    private void SetDesktopSharingEnabled(bool enabled)
    {
        _desktopSharingEnabled = enabled;
        if (!enabled)
        {
            _desktopRelayEnabled = false;
            SaveDesktopFlag(DesktopRelayEnabledSettingName, false);
            _desktopTunnelEnabled = false;
            _desktopTunnelError = null;
            SaveDesktopFlag(DesktopTunnelEnabledSettingName, false);
        }
        SaveDesktopFlag(DesktopSharingEnabledSettingName, enabled);
        UpdateDesktopSharingUi();
    }

    private async Task RestoreDesktopSharingPreferenceAsync()
    {
        try { await StartDesktopSharingAsync(); }
        catch (Exception error)
        {
            _desktopSharingError = error.Message;
            App.LogLifecycle("desktop-sharing-restore-error " + error.Message.Replace('\r', ' ').Replace('\n', ' '));
            UpdateDesktopSharingUi();
        }
    }

    private Task<bool> ApproveDesktopPeerAsync(DesktopPairingRequest request, CancellationToken cancellationToken)
    {
        var completion = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        if (!DispatcherQueue.TryEnqueue(async () =>
        {
            bool gate = false;
            try
            {
                await _contentDialogGate.WaitAsync(cancellationToken); gate = true;
                cancellationToken.ThrowIfCancellationRequested();
                var dialog = new ContentDialog
                {
                    Title = "确认手机桌面身份",
                    Content = $"{request.Name} 请求查看电脑桌面。\n请确认手机上显示完全相同的身份码：\n\n{request.VerificationCode}\n\n仅在两端一致时允许，后续连接会复用本次身份。",
                    PrimaryButtonText = "身份码一致，允许", CloseButtonText = "拒绝",
                    DefaultButton = ContentDialogButton.Close, XamlRoot = ((FrameworkElement)Content).XamlRoot,
                };
                ApplyM3ContentDialogStyle(dialog);
                dialog.DefaultButton = ContentDialogButton.None;
                using var registration = cancellationToken.Register(() => DispatcherQueue.TryEnqueue(dialog.Hide));
                cancellationToken.ThrowIfCancellationRequested();
                var result = await dialog.ShowAsync();
                completion.TrySetResult(result == ContentDialogResult.Primary && !cancellationToken.IsCancellationRequested);
            }
            catch { completion.TrySetResult(false); }
            finally { if (gate) _contentDialogGate.Release(); }
        })) completion.TrySetResult(false);
        return completion.Task.WaitAsync(cancellationToken);
    }

    private async Task HandleDesktopDescriptionAsync(SessionConnection connection, ProtocolFrame frame)
    {
        if (frame.Payload.Length > 8192 || connection.RemoteDeviceId is not { } id || !IsDesktopPeerAllowed(id)) return;
        using var request = JsonDocument.Parse(frame.Payload);
        if (request.RootElement.GetProperty("action").GetString() != "describe") return;
        string requestId = request.RootElement.GetProperty("requestId").GetString() ?? "";
        if (requestId.Length is < 1 or > 64) return;
        var server = _desktopMediaServer;
        var reply = new { action = "description", version = 1, requestId, enabled = server != null,
            port = server?.Port ?? 0, name = _localIdentity.Name };
        await connection.SendFrameAsync(MessageType.DesktopControl, JsonSerializer.SerializeToUtf8Bytes(reply));
    }
}
