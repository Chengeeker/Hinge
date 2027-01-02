using System.Text.Json;
using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Security.Cryptography;
using Windows.Security.Cryptography.DataProtection;

namespace Hinge.App;

public sealed partial class MainWindow
{
    private const string DesktopRelayConfigSettingName = "DesktopRelayProtectedV1";
    private const string DesktopRelayEnabledSettingName = "DesktopRelayEnabled";
    private volatile bool _desktopRelayEnabled = LoadDesktopFlag(DesktopRelayEnabledSettingName);
    private DesktopRelayConfig? _desktopRelayConfig;
    private CancellationTokenSource? _desktopRelayDeployment;
    private string? _desktopRelayProgress, _desktopRelayError;

    private bool IsDesktopRelayPeerAllowed(string id) =>
        !_desktopSharingClosed && _desktopSharingEnabled && _desktopRelayEnabled && _trustStore.IsTrusted(id);

    private DesktopRelayConfig? ResolveActiveDesktopRelayConfig()
    {
        if (_cloudRelaySettings.IsConfigured)
        {
            var unified = DesktopRelayConfig.FromUnified(_cloudRelaySettings, _localIdentity.DeviceId);
            if (unified != null) return unified;
        }
        return _desktopRelayConfig;
    }

    private async Task LoadDesktopRelayAsync()
    {
        if (_desktopRelayConfig != null) return;
        try
        {
            if (ReadUserSetting(DesktopRelayConfigSettingName) is string text)
            {
                var data = await new DataProtectionProvider().UnprotectAsync(CryptographicBuffer.DecodeFromBase64String(text));
                var json = CryptographicBuffer.ConvertBinaryToString(BinaryStringEncoding.Utf8, data);
                var config = JsonSerializer.Deserialize<DesktopRelayConfig>(json);
                if (config?.IsValid != true) throw new InvalidDataException();
                _desktopRelayConfig = config;
                _desktopRelayError = null;
                return;
            }
        }
        catch { _desktopRelayError = "无法读取已保存的服务。请检查 Windows 用户账户，或更换自建服务。"; }
        // Unified Cloud Relay is the primary path for desktop remote control.
        if (_cloudRelaySettings.IsConfigured)
        {
            _desktopRelayError = null;
            return;
        }
        _desktopRelayEnabled = false;
        SaveDesktopFlag(DesktopRelayEnabledSettingName, false);
    }

    private static async Task SaveDesktopRelayAsync(DesktopRelayConfig config)
    {
        var plain = CryptographicBuffer.ConvertStringToBinary(JsonSerializer.Serialize(config), BinaryStringEncoding.Utf8);
        var data = await new DataProtectionProvider("LOCAL=user").ProtectAsync(plain);
        string text = CryptographicBuffer.EncodeToBase64String(data);
        WriteUserSetting(DesktopRelayConfigSettingName, text);
        if ((ReadUserSetting(DesktopRelayConfigSettingName) as string) != text) throw new IOException();
    }

    private async Task<DesktopRelayConfig?> DeployDesktopRelayAsync(RemoteInputSettingsPage page, bool replace)
    {
        var account = new TextBox { Header = "Cloudflare 控制台地址或账户 ID", MaxLength = 2048,
            PlaceholderText = "粘贴浏览器中的完整地址或 32 位账户 ID" };
        var credential = new PasswordBox { Header = "Cloudflare API 令牌", MaxLength = 512,
            PlaceholderText = "仅本次部署使用，不保存" };
        var panel = new StackPanel { Spacing = 10 };
        void Explain(string text) => panel.Children.Add(new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap,
            Style = (Style)Application.Current.Resources["HingeM3BodyVariantStyle"] });
        void Link(string label, string url) => panel.Children.Add(new HyperlinkButton
            { Content = label, NavigateUri = new Uri(url), Padding = new Thickness(0, 4, 0, 4) });
        if (replace)
        {
            string oldWorker = _desktopRelayConfig == null ? "旧 Worker" : _desktopRelayConfig.Host.Split('.')[0];
            Explain($"将新建一个 Worker 并替换本机配置。原服务 {oldWorker} 需自行在控制台清理，手机需回到局域网重新打开一次电脑桌面。");
        }
        Explain("1. 登录自己的免费账户，确保已开通 workers.dev 子域名。复制该账户的控制台地址。");
        Link("打开 Workers 控制台", "https://dash.cloudflare.com/?to=/:account/workers-and-pages");
        panel.Children.Add(account);
        Explain("2. 创建仅限该账户的令牌，授予 Workers Scripts 编辑权限。部署后可在控制台撤销令牌。");
        Link("创建 API 令牌", "https://dash.cloudflare.com/profile/api-tokens");
        panel.Children.Add(credential);
        Explain("将在你的账户创建专用 Worker 和 Durable Object。免费版每日有请求和运行时长限制，额度与同账户其他应用共享。使用付费计划可能产生费用。");
        Explain("部署会中断当前观看。启动 Hinge 后会自动待命，关闭桌面共享可停用。公网远控消耗手机流量和电脑上行，省流档视频约 0.9 GB/小时。");
        var dialog = new ContentDialog
        {
            Title = replace ? "更换公网远控服务" : "自建公网远控",
            Content = new ScrollViewer { Content = panel, VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled, HorizontalContentAlignment = HorizontalAlignment.Stretch },
            PrimaryButtonText = replace ? "部署并更换" : "一键部署并开启", CloseButtonText = "取消",
            IsPrimaryButtonEnabled = false, DefaultButton = ContentDialogButton.Close, XamlRoot = page.XamlRoot
        };
        void Refresh() => dialog.IsPrimaryButtonEnabled = !string.IsNullOrWhiteSpace(account.Text) &&
            !string.IsNullOrWhiteSpace(credential.Password);
        account.TextChanged += (_, _) => Refresh();
        credential.PasswordChanged += (_, _) => Refresh();
        try
        {
            if (await ShowContentDialogAsync(dialog) != ContentDialogResult.Primary || _desktopSharingClosed) return null;
            using var deployment = new DesktopRelayDeployment();
            using var cancellation = new CancellationTokenSource(TimeSpan.FromMinutes(2));
            _desktopRelayDeployment = cancellation;
            _desktopRelayProgress = "正在准备自建服务…";
            UpdateDesktopRelayUi(page);
            var progress = new Progress<string>(message =>
            {
                if (_desktopSharingClosed || _desktopRelayDeployment != cancellation) return;
                _desktopRelayProgress = message;
                UpdateDesktopRelayUi(page);
            });
            DesktopRelayConfig config;
            try
            {
                var task = deployment.DeployAsync(account.Text.Trim(), credential.Password.Trim(), progress, cancellation.Token);
                credential.Password = "";
                config = await task;
            }
            catch (InvalidOperationException error) { _desktopRelayError = error.Message; return null; }
            catch (OperationCanceledException) { _desktopRelayError = "部署已中断。请先在控制台核对是否已创建 Worker。"; return null; }
            catch { _desktopRelayError = "无法完成部署。请检查网络和控制台中的 Worker 状态后重试。"; return null; }
            try { await SaveDesktopRelayAsync(config); }
            catch
            {
                _desktopRelayError = "服务已创建，但无法加密保存。请检查本机权限并在控制台清理未使用的 Worker。";
                return null;
            }
            return config;
        }
        finally
        {
            credential.Password = "";
            _desktopRelayDeployment = null;
            _desktopRelayProgress = null;
        }
    }

    private async Task ChangeDesktopRelayAsync(RemoteInputSettingsPage page, bool enabled, bool replace = false)
    {
        if (_desktopSettingsBusy || _desktopSharingClosed) return;
        SetDesktopSettingsBusy(page, true);
        UpdateDesktopSharingUi();
        try
        {
            _desktopRelayError = null;
            if (enabled)
            {
                if (_cloudRelaySettings.IsConfigured)
                {
                    var host = Uri.TryCreate(_cloudRelaySettings.Endpoint, UriKind.Absolute, out var uri) ? uri.Authority : _cloudRelaySettings.Endpoint;
                    var dialog = new ContentDialog
                    {
                        Title = "开启公网远控？",
                        Content = $"将直接复用当前已配置的 Cloud Relay（{host}）转发加密桌面，无需再部署其他服务。开启会中断当前观看。按省流档 2 Mbps 估算约 0.9 GB/小时，音频和网络开销另计。",
                        PrimaryButtonText = "开启", CloseButtonText = "取消",
                        DefaultButton = ContentDialogButton.Close, XamlRoot = page.XamlRoot
                    };
                    if (await ShowContentDialogAsync(dialog) != ContentDialogResult.Primary) return;
                    if (_desktopRelayConfig != null)
                    {
                        _desktopRelayConfig = null;
                        WriteUserSetting(DesktopRelayConfigSettingName, null);
                    }
                }
                else if (replace || _desktopRelayConfig == null)
                {
                    var guide = new ContentDialog
                    {
                        Title = "公网远控已合并到 Cloud Relay",
                        Content = "只需在「设置 → Cloud Relay」完成一次部署和设备注册，即可同时使用文件中转、在线状态和公网远控，无需再部署第二个服务。",
                        PrimaryButtonText = "前往配置 Cloud Relay", CloseButtonText = "取消",
                        DefaultButton = ContentDialogButton.Primary, XamlRoot = page.XamlRoot
                    };
                    if (await ShowContentDialogAsync(guide) == ContentDialogResult.Primary)
                        ContentFrame.Navigate(typeof(CloudRelaySettingsPage));
                    return;
                }
                else
                {
                    var dialog = new ContentDialog
                    {
                        Title = "恢复公网远控？",
                        Content = "将重新连接已部署的服务，无需再次部署。开启会中断当前观看。已核验身份的手机可在外网连接这台电脑。省流档视频约 0.9 GB/小时，音频和网络开销另计。",
                        PrimaryButtonText = "开启", CloseButtonText = "取消",
                        DefaultButton = ContentDialogButton.Close, XamlRoot = page.XamlRoot
                    };
                    if (await ShowContentDialogAsync(dialog) != ContentDialogResult.Primary) return;
                }
            }
            if (_desktopSharingClosed || !_desktopSharingEnabled || _desktopMediaServer == null) return;
            _desktopRelayEnabled = enabled;
            if (!enabled) SaveDesktopFlag(DesktopRelayEnabledSettingName, false);
            await StopDesktopSharingAsync();
            await StartDesktopSharingAsync();
            if (!_desktopSharingClosed) SaveDesktopFlag(DesktopRelayEnabledSettingName, _desktopRelayEnabled);
        }
        catch
        {
            if (_desktopMediaServer == null) SetDesktopSharingEnabled(false);
            _desktopRelayError = "无法更改公网远控设置，请检查桌面共享状态后重试。";
        }
        finally
        {
            if (!_desktopSharingClosed)
            {
                SetDesktopSettingsBusy(page, false);
                UpdateDesktopSharingUi();
            }
        }
    }

    private void UpdateDesktopRelayUi(RemoteInputSettingsPage page)
    {
        bool deploying = _desktopRelayProgress != null;
        bool unifiedConfigured = _cloudRelaySettings.IsConfigured;
        page.AllowDesktopRelay.IsEnabled = page.ReplaceDesktopRelay.IsEnabled = !_desktopSettingsBusy && _desktopMediaServer != null;
        page.ReplaceDesktopRelay.Visibility = !unifiedConfigured && _desktopRelayConfig != null ? Visibility.Visible : Visibility.Collapsed;
        page.DesktopRelayProgress.Visibility = deploying ? Visibility.Visible : Visibility.Collapsed;
        page.DesktopRelayProgress.IsIndeterminate = deploying;
        page.DesktopRelayStatus.Text = _desktopRelayProgress ?? _desktopRelayError ?? (!_desktopSharingEnabled
            ? "先开启上方的桌面共享。"
            : !_desktopRelayEnabled
                ? unifiedConfigured
                    ? "已检测到 Cloud Relay，开启即可直接复用该服务进行公网远控。"
                    : _desktopRelayConfig == null
                        ? "请先在「设置 → Cloud Relay」完成配置，无需再部署单独的远控服务。"
                        : "旧版独立远控服务已暂停，开启即可恢复，或改用 Cloud Relay。"
                : _desktopMediaServer?.RelayState switch
                {
                    DesktopRelayState.Waiting => "电脑已在线待命。首次使用或更换服务后，请用手机在局域网打开一次电脑桌面，自动同步配置。",
                    DesktopRelayState.Matched when _desktopMediaServer.ActiveDeviceId != null => "正在通过 Cloud Relay 共享桌面，持续消耗网络流量。",
                    DesktopRelayState.Matched => "正在核对手机桌面身份…",
                    DesktopRelayState.Unauthorized => "服务拒绝了本机凭据，请检查 Cloud Relay 配置。",
                    DesktopRelayState.Unsupported => "当前 Cloud Relay 服务端版本较旧，不支持公网远控，请更新部署新版 Hinge Relay。",
                    DesktopRelayState.Offline => "暂时无法连接服务，正在自动重试。请检查网络和账户额度。",
                    DesktopRelayState.Busy => "服务仍有待命连接，正在自动重试。",
                    _ => "正在连接 Cloud Relay…"
                });
    }
}
