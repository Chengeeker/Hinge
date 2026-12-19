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
        bool preview = ReadPreviewChoice();
        bool installed = File.Exists(Path.Combine(AppContext.BaseDirectory, "Uninstall-Hinge.ps1"));
        var channel = new RadioButtons
        {
            ItemsSource = new[] { "正式版", "预发行版" },
            MaxColumns = 2, SelectedIndex = preview ? 1 : 0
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
            Title = "检查更新", Content = body, CloseButtonText = "关闭",
            PrimaryButtonText = "检查更新", XamlRoot = AppNavigation.XamlRoot
        };

        Uri? offer = null;
        CancellationTokenSource? request = null;
        void Reset()
        {
            request?.Cancel();
            request = null;
            offer = null;
            dialog.SecondaryButtonText = "";
            dialog.IsPrimaryButtonEnabled = true;
            feedback.Text = "";
        }

        async Task CheckAsync()
        {
            if (request != null || cancellation.IsCancellationRequested) return;
            Reset();
            using var operation = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
            request = operation;
            dialog.IsPrimaryButtonEnabled = false;
            feedback.Text = "正在检查…";
            try
            {
                var releases = await DesktopReleases.FetchAsync(operation.Token);
                if (operation.IsCancellationRequested) return;
                var latest = DesktopReleases.Latest(releases, preview);
                if (latest == null) feedback.Text = preview ? "暂无预发行版" : "暂无正式版";
                else if (!latest.IsNewerThan(Constants.AppVersion)) feedback.Text = "已是最新版本";
                else
                {
                    feedback.Text = $"发现新版本 {latest.Version}";
                    var download = latest.Download(installed);
                    offer = download ?? latest.ReleasePage;
                    dialog.SecondaryButtonText = download == null ? "查看发行页" : "下载更新";
                }
            }
            catch (Exception error)
            {
                if (operation.IsCancellationRequested) return;
                feedback.Text = error is HttpRequestException { StatusCode: HttpStatusCode.Forbidden or HttpStatusCode.TooManyRequests }
                    ? "请求过于频繁，请稍后重试" : "检查失败，请稍后重试";
            }
            finally
            {
                if (request == operation)
                {
                    request = null;
                    if (!cancellation.IsCancellationRequested) dialog.IsPrimaryButtonEnabled = true;
                }
            }
        }

        channel.SelectionChanged += (_, _) =>
        {
            if (channel.SelectedIndex < 0 || (channel.SelectedIndex == 1) == preview) return;
            preview = channel.SelectedIndex == 1;
            Reset();
            try
            {
                Directory.CreateDirectory(Path.GetDirectoryName(ReleaseChannelPath)!);
                File.WriteAllText(ReleaseChannelPath, preview ? "preview" : "stable");
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                feedback.Text = "未能保存更新通道";
            }
        };
        dialog.Opened += async (_, _) => await CheckAsync();
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            await CheckAsync();
        };
        dialog.SecondaryButtonClick += async (_, args) =>
        {
            args.Cancel = true;
            var link = offer;
            if (link == null) return;
            bool opened;
            try { opened = await global::Windows.System.Launcher.LaunchUriAsync(link); }
            catch { opened = false; }
            if (!opened && !cancellation.IsCancellationRequested && offer == link)
                feedback.Text = "无法打开浏览器";
        };
        try { await ShowContentDialogAsync(dialog); }
        finally { lifetime.Cancel(); }
    }
}
