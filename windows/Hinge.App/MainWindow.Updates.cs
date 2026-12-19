using System.Net;
using System.Net.Http;
using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;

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
        catch (Exception) { StatusText.Text = "检查失败"; }
        finally { _checkingForUpdates = false; }
    }

    private async Task ShowUpdateCheckAsync()
    {
        using var lifetime = new CancellationTokenSource();
        var cancellation = lifetime.Token;
        bool preview = ReadPreviewChoice();
        bool installed = File.Exists(Path.Combine(AppContext.BaseDirectory, "Uninstall-Hinge.ps1"));
        static Grid Pair(FrameworkElement left, FrameworkElement right, double gap, bool label = false)
        {
            var row = new Grid { ColumnSpacing = gap };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = label ? GridLength.Auto : new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            Grid.SetColumn(right, 1);
            row.Children.Add(left);
            row.Children.Add(right);
            return row;
        }

        TextBlock Label(string text) => new()
        {
            Text = text, Foreground = ThemeBrushes.Secondary(AppNavigation),
            VerticalAlignment = VerticalAlignment.Center
        };
        static TextBlock Value(string text) => new()
        {
            Text = text, TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Right,
            VerticalAlignment = VerticalAlignment.Center
        };
        static ToggleButton Segment(string caption, bool first)
        {
            var button = new ToggleButton
            {
                Content = caption, HorizontalAlignment = HorizontalAlignment.Stretch,
                HorizontalContentAlignment = HorizontalAlignment.Center, MinHeight = 40,
                CornerRadius = first ? new CornerRadius(20, 0, 0, 20) : new CornerRadius(0, 20, 20, 0)
            };
            AutomationProperties.SetName(button, caption);
            return button;
        }
        static Style ActionStyle(string role) => (Style)Application.Current.Resources[$"HingeM3{role}ButtonStyle"];
        static Button ActionButton(string text, string role) => new()
        {
            Content = text, Style = ActionStyle(role), HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Center, MinHeight = 40
        };

        var stable = Segment("正式版", true);
        var beta = Segment("预发行版", false);
        var channels = Pair(stable, beta, 0);
        channels.Margin = new Thickness(0, 6, 0, 2);
        AutomationProperties.SetName(channels, "更新通道");
        var resultKey = Label("检查结果");
        var feedback = Value("正在检查…");
        AutomationProperties.SetLiveSetting(feedback, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        var close = ActionButton("关闭", "Outlined");
        var check = ActionButton("检查更新", "Tonal");
        var visit = ActionButton("下载更新", "Filled");
        visit.Visibility = Visibility.Collapsed;
        var errorMessage = Value("无法打开浏览器");
        errorMessage.Visibility = Visibility.Collapsed;
        var body = new StackPanel { Spacing = 10, MinWidth = 260 };
        body.Children.Add(new TextBlock
        {
            Text = "检查更新", FontSize = 20, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            TextAlignment = TextAlignment.Center, Margin = new Thickness(0, 0, 0, 6)
        });
        body.Children.Add(Pair(Label("当前版本"), Value(Constants.AppVersion), 12, true));
        body.Children.Add(Pair(resultKey, feedback, 12, true));
        body.Children.Add(channels);
        body.Children.Add(visit);
        body.Children.Add(errorMessage);
        body.Children.Add(Pair(close, check, 12));
        var dialog = new ContentDialog
        {
            Content = body, XamlRoot = AppNavigation.XamlRoot,
            HorizontalContentAlignment = HorizontalAlignment.Stretch
        };
        AutomationProperties.SetName(dialog, "检查更新");
        close.Click += (_, _) => dialog.Hide();

        void ShowChannel()
        {
            stable.IsChecked = !preview;
            beta.IsChecked = preview;
            stable.Content = preview ? "正式版" : "✓  正式版";
            beta.Content = preview ? "✓  预发行版" : "预发行版";
        }
        ShowChannel();

        void ShowOffer(bool available)
        {
            resultKey.Text = available ? "最新版本" : "检查结果";
            visit.Visibility = available ? Visibility.Visible : Visibility.Collapsed;
            close.Style = ActionStyle(available ? "Text" : "Outlined");
            check.Style = ActionStyle(available ? "Text" : "Tonal");
            errorMessage.Visibility = Visibility.Collapsed;
        }

        Uri? offer = null;
        CancellationTokenSource? request = null;
        void Reset()
        {
            request?.Cancel();
            request = null;
            offer = null;
            ShowOffer(false);
            check.IsEnabled = true;
            feedback.Text = "尚未检查";
        }

        async Task CheckAsync()
        {
            if (request != null || cancellation.IsCancellationRequested) return;
            Reset();
            using var operation = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
            request = operation;
            check.IsEnabled = false;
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
                    feedback.Text = latest.Version;
                    var download = latest.Download(installed);
                    offer = download ?? latest.ReleasePage;
                    ShowOffer(true);
                    visit.Content = download == null ? "查看发行页" : "下载更新";
                }
            }
            catch (Exception error)
            {
                if (operation.IsCancellationRequested) return;
                feedback.Text = error is HttpRequestException { StatusCode: HttpStatusCode.Forbidden or HttpStatusCode.TooManyRequests }
                    ? "请求过于频繁，请稍后重试" : "检查失败";
            }
            finally
            {
                if (request == operation)
                {
                    request = null;
                    if (!cancellation.IsCancellationRequested) check.IsEnabled = true;
                }
            }
        }

        void SelectChannel(bool next)
        {
            bool changed = next != preview;
            preview = next;
            ShowChannel();
            if (!changed) return;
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
        }
        stable.Click += (_, _) => SelectChannel(false);
        beta.Click += (_, _) => SelectChannel(true);
        dialog.Opened += async (_, _) => await CheckAsync();
        check.Click += async (_, _) => await CheckAsync();
        visit.Click += async (_, _) =>
        {
            var link = offer;
            if (link == null) return;
            bool opened;
            try { opened = await global::Windows.System.Launcher.LaunchUriAsync(link); }
            catch { opened = false; }
            if (!cancellation.IsCancellationRequested && offer == link)
                errorMessage.Visibility = opened ? Visibility.Collapsed : Visibility.Visible;
        };
        try { await ShowContentDialogAsync(dialog); }
        finally { lifetime.Cancel(); }
    }
}
