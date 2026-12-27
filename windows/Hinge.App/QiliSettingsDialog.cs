using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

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
        return await ShowLoginAsync(xamlRoot, state.Server);
    }

    private static async Task<bool> ShowLoginAsync(XamlRoot xamlRoot, string initialServer)
    {
        var serverBox = new TextBox
        {
            Header = "栖历服务器地址",
            PlaceholderText = "https://qili.example.com",
            Text = initialServer,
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
            Content = "同步「个人日历」（可读写）",
            IsChecked = true,
        };
        var includeGoogle = new HandCursorCheckBox
        {
            Content = "同步「Google 订阅」（只读镜像，如服务端已配置）",
            IsChecked = true,
        };
        var hint = ThemeBrushes.Text(new TextBlock
        {
            Text = "Hinge 会直连栖历 CalDAV，仅使用 Windows DPAPI 加密保存独立设备凭据。与手机日历同时启用时会自动按优先级去重，不修改手机原有日历。",
            TextWrapping = TextWrapping.Wrap,
        }, "HingeM3SupportingStyle");
        var status = ThemeBrushes.Text(new TextBlock
        {
            Text = string.Empty,
            TextWrapping = TextWrapping.Wrap,
            Visibility = Visibility.Collapsed,
        }, "HingeM3SupportingStyle");

        var content = new StackPanel
        {
            Spacing = 12,
            MinWidth = 360,
            MaxWidth = 460,
            Children = { serverBox, userBox, passwordBox, includePersonal, includeGoogle, hint, status },
        };
        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "连接栖历日历（CalDAV）",
            Content = content,
            PrimaryButtonText = "登录并启用",
            CloseButtonText = "取消",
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
                var server = serverBox.Text.Trim();
                var user = userBox.Text.Trim();
                var password = passwordBox.Password;
                var account = await Client.LoginAsync(server, user, password, "Hinge Windows");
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

        await MainWindow.ShowM3ContentDialogAsync(dialog);
        return saved;
    }

    private static async Task<bool> ShowConnectedAsync(
        XamlRoot xamlRoot,
        QiliSettingsState state,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources)
    {
        var info = ThemeBrushes.Text(new TextBlock
        {
            Text = $"已连接：{state.Username} · {state.Server.Replace("https://", string.Empty, StringComparison.OrdinalIgnoreCase).TrimEnd('/')}",
            TextWrapping = TextWrapping.Wrap,
        }, "HingeM3RowTitleStyle");

        var syncInfo = ThemeBrushes.Text(new TextBlock
        {
            Text = state.LastSyncUtcMs > 0
                ? $"上次拉取：{DateTimeOffset.FromUnixTimeMilliseconds(state.LastSyncUtcMs).ToLocalTime():yyyy/MM/dd HH:mm}"
                : "尚未完成首次拉取",
        }, "HingeM3SupportingStyle");

        var includePersonal = new HandCursorCheckBox
        {
            Content = "显示栖历「个人日历」（优先，可读写）",
            IsChecked = state.IncludePersonal,
        };
        var includeGoogle = new HandCursorCheckBox
        {
            Content = "显示栖历「Google 订阅」（只读镜像）",
            IsChecked = state.IncludeGoogle,
        };

        var rulesText = ThemeBrushes.Text(new TextBlock
        {
            Text = "来源优先级与去重规则：\n1. 栖历云端个人 > 栖历 Google > 手机本地/厂商 > 手机 Google > 手机栖历副本/自订阅\n2. 同 UID 或同内容（含生日/纪念日/倒数日后缀）自动合并并保留较全字段\n3. 同名且开始时间相差 ≤15 分钟但内容不同的日程不会静默合并，仅标记“疑似重复”\n4. 栖历离线时自动回退显示手机副本",
            TextWrapping = TextWrapping.Wrap,
        }, "HingeM3SupportingStyle");

        var panel = new StackPanel
        {
            Spacing = 12,
            MinWidth = 380,
            MaxWidth = 480,
            Children = { info, syncInfo, includePersonal, includeGoogle, rulesText },
        };

        if (currentSources is { Count: > 0 })
        {
            var sourceList = new StackPanel { Spacing = 4 };
            sourceList.Children.Add(ThemeBrushes.Text(new TextBlock
            {
                Text = "当前已识别的日程来源",
            }, "HingeM3LabelStyle"));
            foreach (var src in currentSources)
            {
                var detail = src.MergedAwayCount > 0
                    ? $"{src.EventCount} 条（已合并到更高优先级 {src.MergedAwayCount} 条）"
                    : $"{src.EventCount} 条";
                var ro = src.ReadOnly ? " · 只读" : " · 可读写";
                sourceList.Children.Add(ThemeBrushes.Text(new TextBlock
                {
                    Text = $"• {src.DisplayName}（P{src.Priority}{ro}）— {detail}",
                    TextWrapping = TextWrapping.Wrap,
                }, "HingeM3CaptionStyle"));
            }
            panel.Children.Add(sourceList);
        }

        var resetFilters = new HandCursorCheckBox
        {
            Content = "重置已隐藏的来源筛选",
            IsChecked = false,
            Visibility = state.HiddenSourceIds.Count > 0 ? Visibility.Visible : Visibility.Collapsed,
        };
        panel.Children.Add(resetFilters);

        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "栖历与日程来源",
            Content = new ScrollViewer { Content = panel, MaxHeight = 460 },
            PrimaryButtonText = "保存设置",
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
            var updated = state with
            {
                IncludePersonal = includePersonal.IsChecked == true,
                IncludeGoogle = includeGoogle.IsChecked == true,
                HiddenSourceIds = resetFilters.IsChecked == true ? [] : state.HiddenSourceIds,
            };
            QiliSettingsStore.Save(updated);
            return true;
        }
        return false;
    }
}
