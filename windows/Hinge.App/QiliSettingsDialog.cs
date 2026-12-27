using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.UI;

namespace Hinge.App;

internal static class QiliSettingsDialog
{
    private static readonly QiliCalDavClient Client = new();

    public static async Task<bool> ShowAsync(
        XamlRoot xamlRoot,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources = null)
    {
        var state = QiliSettingsStore.Load();
        if (state.IsConfigured)
            return await ShowConnectedAsync(xamlRoot, state, currentSources);
        return await ShowLoginAsync(xamlRoot, state, currentSources);
    }

    private static async Task<bool> ShowLoginAsync(
        XamlRoot xamlRoot,
        QiliSettingsState state,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources)
    {
        var panel = new StackPanel { Spacing = 12, MinWidth = 360, MaxWidth = 460 };
        var sourceChecks = BuildSourceFilterSection(panel, state, currentSources);

        var serverBox = new TextBox
        {
            Header = "栖历服务器地址",
            PlaceholderText = "https://qili.example.com",
            Text = state.Server,
        };
        var userBox = new TextBox
        {
            Header = "用户名",
            PlaceholderText = "输入栖历账号",
        };
        var passwordBox = new PasswordBox
        {
            Header = "网页密码或设备密码",
            PlaceholderText = "网页密码会自动申请独立设备凭据",
        };
        var includePersonal = new HandCursorCheckBox
        {
            Content = "个人日历（可读写）",
            IsChecked = true,
        };
        var includeGoogle = new HandCursorCheckBox
        {
            Content = "Google 订阅（只读镜像）",
            IsChecked = true,
        };
        var status = ThemeBrushes.Text(new TextBlock
        {
            Text = string.Empty,
            TextWrapping = TextWrapping.Wrap,
            Visibility = Visibility.Collapsed,
        }, "HingeM3SupportingStyle");

        panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = "连接栖历（CalDAV）" }, "HingeM3LabelStyle"));
        panel.Children.Add(serverBox);
        panel.Children.Add(userBox);
        panel.Children.Add(passwordBox);
        panel.Children.Add(includePersonal);
        panel.Children.Add(includeGoogle);
        panel.Children.Add(status);

        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "日程来源与栖历",
            Content = new ScrollViewer { Content = panel, MaxHeight = 520 },
            PrimaryButtonText = "登录并保存",
            SecondaryButtonText = sourceChecks.Count > 0 ? "仅保存筛选" : null,
            CloseButtonText = "关闭",
            DefaultButton = ContentDialogButton.Primary,
        };

        var saved = false;
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            var deferral = args.GetDeferral();
            try
            {
                status.Visibility = Visibility.Visible;
                status.Text = "正在验证并申请设备凭据…";
                var account = await Client.LoginAsync(
                    serverBox.Text.Trim(),
                    userBox.Text.Trim(),
                    passwordBox.Password,
                    "Hinge Windows");
                SaveHiddenChecks(state, sourceChecks);
                await QiliSettingsStore.SaveAccountAsync(
                    account,
                    includePersonal.IsChecked == true,
                    includeGoogle.IsChecked == true);
                saved = true;
            }
            catch (Exception ex)
            {
                args.Cancel = true;
                status.Visibility = Visibility.Visible;
                status.Text = ex.Message;
            }
            finally
            {
                deferral.Complete();
            }
        };

        var result = await MainWindow.ShowM3ContentDialogAsync(dialog);
        if (result == ContentDialogResult.Secondary)
        {
            SaveHiddenChecks(state, sourceChecks);
            return true;
        }
        return saved;
    }

    private static async Task<bool> ShowConnectedAsync(
        XamlRoot xamlRoot,
        QiliSettingsState state,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources)
    {
        var panel = new StackPanel { Spacing = 12, MinWidth = 380, MaxWidth = 480 };
        var sourceChecks = BuildSourceFilterSection(panel, state, currentSources);

        var info = ThemeBrushes.Text(new TextBlock
        {
            Text = $"{state.Username} · {state.Server.Replace("https://", string.Empty, StringComparison.OrdinalIgnoreCase).TrimEnd('/')}",
            TextWrapping = TextWrapping.Wrap,
        }, "HingeM3RowTitleStyle");

        var syncInfo = ThemeBrushes.Text(new TextBlock
        {
            Text = state.LastSyncUtcMs > 0
                ? $"上次同步：{DateTimeOffset.FromUnixTimeMilliseconds(state.LastSyncUtcMs).ToLocalTime():yyyy/MM/dd HH:mm}"
                : "尚未完成同步",
        }, "HingeM3SupportingStyle");

        var includePersonal = new HandCursorCheckBox
        {
            Content = "同步个人日历（可读写）",
            IsChecked = state.IncludePersonal,
        };
        var includeGoogle = new HandCursorCheckBox
        {
            Content = "同步 Google 订阅（只读镜像）",
            IsChecked = state.IncludeGoogle,
        };

        panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = "栖历账号" }, "HingeM3LabelStyle"));
        panel.Children.Add(info);
        panel.Children.Add(syncInfo);
        panel.Children.Add(includePersonal);
        panel.Children.Add(includeGoogle);

        var rulesText = ThemeBrushes.Text(new TextBlock
        {
            Text = "相同日程自动按优先级合并去重（栖历 > Google > 本地 > 副本），15 分钟内同名但内容不同的仅标记“疑似重复”。",
            TextWrapping = TextWrapping.Wrap,
        }, "HingeM3CaptionStyle");
        panel.Children.Add(rulesText);

        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "日程来源与栖历",
            Content = new ScrollViewer { Content = panel, MaxHeight = 520 },
            PrimaryButtonText = "保存",
            SecondaryButtonText = "退出栖历",
            CloseButtonText = "关闭",
            DefaultButton = ContentDialogButton.Primary,
        };

        var result = await MainWindow.ShowM3ContentDialogAsync(dialog);
        if (result == ContentDialogResult.Secondary)
        {
            QiliSettingsStore.Disconnect();
            return true;
        }
        if (result == ContentDialogResult.Primary)
        {
            var nextHidden = ComputeHidden(state, sourceChecks);
            var qiliChanged = state.IncludePersonal != (includePersonal.IsChecked == true)
                || state.IncludeGoogle != (includeGoogle.IsChecked == true);
            QiliSettingsStore.Save(
                state with
                {
                    IncludePersonal = includePersonal.IsChecked == true,
                    IncludeGoogle = includeGoogle.IsChecked == true,
                    HiddenSourceIds = nextHidden,
                },
                notify: qiliChanged);
            return true;
        }
        return false;
    }

    private static List<(string SourceId, CheckBox Box)> BuildSourceFilterSection(
        StackPanel panel,
        QiliSettingsState state,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources)
    {
        var checks = new List<(string SourceId, CheckBox Box)>();
        if (currentSources is not { Count: > 0 }) return checks;

        var hidden = new HashSet<string>(state.HiddenSourceIds, StringComparer.Ordinal);
        panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = "显示的日程来源" }, "HingeM3LabelStyle"));

        foreach (var src in currentSources)
        {
            var detail = src.MergedAwayCount > 0
                ? $"{src.EventCount} 条 · 已合并 {src.MergedAwayCount}"
                : $"{src.EventCount} 条";
            var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
            var dotColor = src.Color is { } packed && packed != 0
                ? Color.FromArgb(255, (byte)(unchecked((uint)packed) >> 16), (byte)(unchecked((uint)packed) >> 8), (byte)unchecked((uint)packed))
                : Color.FromArgb(255, 24, 88, 70);
            row.Children.Add(new Border
            {
                Width = 8,
                Height = 8,
                CornerRadius = new CornerRadius(4),
                Background = new SolidColorBrush(dotColor),
                VerticalAlignment = VerticalAlignment.Center,
            });
            row.Children.Add(new TextBlock
            {
                Text = $"{src.DisplayName}（{detail}）",
                VerticalAlignment = VerticalAlignment.Center,
            });
            var box = new HandCursorCheckBox
            {
                Content = row,
                IsChecked = !hidden.Contains(src.SourceId),
            };
            checks.Add((src.SourceId, box));
            panel.Children.Add(box);
        }

        if (hidden.Count > 0)
        {
            var showAll = new HandCursorButton
            {
                Content = "全部显示",
                Style = (Style)Application.Current.Resources["HingeM3TextButtonStyle"],
                HorizontalAlignment = HorizontalAlignment.Left,
                Padding = new Thickness(0, 2, 0, 2),
            };
            showAll.Click += (_, _) =>
            {
                foreach (var (_, box) in checks) box.IsChecked = true;
            };
            panel.Children.Add(showAll);
        }

        panel.Children.Add(new Border
        {
            Height = 0.5,
            Margin = new Thickness(0, 4, 0, 4),
            Background = new SolidColorBrush(Color.FromArgb(40, 128, 128, 128)),
        });

        return checks;
    }

    private static List<string> ComputeHidden(QiliSettingsState state, List<(string SourceId, CheckBox Box)> checks)
    {
        if (checks.Count == 0) return state.HiddenSourceIds;
        var set = new HashSet<string>(state.HiddenSourceIds, StringComparer.Ordinal);
        foreach (var (id, box) in checks)
        {
            if (box.IsChecked == true) set.Remove(id);
            else set.Add(id);
        }
        return [.. set];
    }

    private static void SaveHiddenChecks(QiliSettingsState state, List<(string SourceId, CheckBox Box)> checks)
    {
        if (checks.Count == 0) return;
        QiliSettingsStore.Save(state with { HiddenSourceIds = ComputeHidden(state, checks) }, notify: false);
    }
}
