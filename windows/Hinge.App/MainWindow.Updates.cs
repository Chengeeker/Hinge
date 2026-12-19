using System.Net;
using System.Net.Http;
using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Hinge.App;

public sealed partial class MainWindow
{
    private bool _checkingForUpdates;
    private static string ReleaseChannelPath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Hinge", "release-channel.txt");

    private static bool ReadPreviewChoice()
    {
        try { return File.Exists(ReleaseChannelPath) && File.ReadAllText(ReleaseChannelPath).Trim() == "preview"; }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { return false; }
    }

    private async void AppNavigation_ItemInvoked(NavigationView sender, NavigationViewItemInvokedEventArgs args)
    {
        if (args.InvokedItemContainer is not NavigationViewItem { Tag: "checkUpdates" } || _checkingForUpdates) return;
        _checkingForUpdates = true;
        try { await ShowUpdateCheckAsync(); }
        catch (Exception) { StatusText.Text = "检查失败，请稍后重试"; }
        finally { _checkingForUpdates = false; }
    }

    private async Task ShowUpdateCheckAsync()
    {
        using var lifetime = new CancellationTokenSource();
        var cancellation = lifetime.Token;
        var channel = new RadioButtons
        {
            ItemsSource = new[] { "正式版", "预发行版" },
            MaxColumns = 2, SelectedIndex = ReadPreviewChoice() ? 1 : 0
        };
        AutomationProperties.SetName(channel, "更新通道");
        var feedback = new TextBlock { TextWrapping = TextWrapping.Wrap, Text = "正在检查…" };
        AutomationProperties.SetLiveSetting(feedback, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        var body = new StackPanel { Spacing = 12, MinWidth = 250 };
        body.Children.Add(new TextBlock { Text = $"当前版本 {Constants.AppVersion}" });
        body.Children.Add(channel);
        body.Children.Add(feedback);
        var dialog = new ContentDialog
        {
            Title = "检查更新", Content = body, CloseButtonText = "关闭", XamlRoot = AppNavigation.XamlRoot
        };

        IReadOnlyList<DesktopRelease>? all = null;
        DesktopRelease? offer = null;
        bool busy = false;
        void Render()
        {
            if (all is null) return;
            bool preview = channel.SelectedIndex == 1;
            var latest = DesktopReleases.Latest(all, preview);
            offer = latest?.IsNewerThan(Constants.AppVersion) == true ? latest : null;
            feedback.Text = latest is null ? (preview ? "暂无预发行版" : "暂无正式版")
                : offer is null ? "已是最新版本" : $"发现新版本 {offer.Version}";
            dialog.PrimaryButtonText = offer is null ? "" : "查看更新";
        }

        async Task CheckAsync()
        {
            if (busy) return;
            busy = true;
            feedback.Text = "正在检查…";
            dialog.PrimaryButtonText = "";
            try
            {
                all = await DesktopReleases.FetchAsync(cancellation);
                if (!cancellation.IsCancellationRequested) Render();
            }
            catch (Exception error)
            {
                if (cancellation.IsCancellationRequested) return;
                feedback.Text = error is HttpRequestException { StatusCode: HttpStatusCode.Forbidden or HttpStatusCode.TooManyRequests }
                    ? "请求过于频繁，请稍后重试" : "检查失败，请稍后重试";
                dialog.PrimaryButtonText = "重试";
            }
            finally { busy = false; }
        }

        channel.SelectionChanged += (_, _) =>
        {
            if (channel.SelectedIndex < 0) return;
            Render();
            try
            {
                Directory.CreateDirectory(Path.GetDirectoryName(ReleaseChannelPath)!);
                File.WriteAllText(ReleaseChannelPath, channel.SelectedIndex == 1 ? "preview" : "stable");
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                StatusText.Text = "未能保存更新通道";
            }
        };
        dialog.Opened += async (_, _) => await CheckAsync();
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            if (busy) return;
            if (all is null) { await CheckAsync(); return; }
            if (offer is null) return;
            bool opened;
            try { opened = await global::Windows.System.Launcher.LaunchUriAsync(offer.ReleasePage); }
            catch { opened = false; }
            if (cancellation.IsCancellationRequested) return;
            if (opened) dialog.Hide();
            else feedback.Text = "无法打开发行页";
        };
        try { await ShowContentDialogAsync(dialog); }
        finally { lifetime.Cancel(); }
    }
}
