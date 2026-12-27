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
        var panel = new StackPanel { Spacing = 16, MinWidth = 340, MaxWidth = 420 };
        var sourceChecks = BuildSourceSection(panel, state, currentSources);

        var accountSection = new StackPanel { Spacing = 10 };
        accountSection.Children.Add(SectionHeader("栖历账号"));

        var serverBox = new TextBox
        {
            Header = "服务器地址",
            PlaceholderText = "https://qili.example.com",
            Text = state.Server,
        };
        var userBox = new TextBox
        {
            Header = "用户名",
            PlaceholderText = "账号名",
        };
        var passwordBox = new PasswordBox
        {
            Header = "密码",
            PlaceholderText = "网页密码或设备密码",
        };
        var status = ThemeBrushes.Text(new TextBlock
        {
            Text = string.Empty,
            TextWrapping = TextWrapping.Wrap,
            Visibility = Visibility.Collapsed,
        }, "HingeM3SupportingStyle");

        accountSection.Children.Add(serverBox);
        accountSection.Children.Add(userBox);
        accountSection.Children.Add(passwordBox);
        accountSection.Children.Add(status);
        panel.Children.Add(accountSection);

        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "日历来源",
            Content = new ScrollViewer { Content = panel, MaxHeight = 500 },
            PrimaryButtonText = "登录",
            SecondaryButtonText = sourceChecks.Count > 0 ? "保存筛选" : null,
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
                status.Text = "正在登录…";
                var account = await Client.LoginAsync(
                    serverBox.Text.Trim(),
                    userBox.Text.Trim(),
                    passwordBox.Password,
                    "Hinge Windows");
                SaveHidden(state, sourceChecks);
                await QiliSettingsStore.SaveAccountAsync(account, includePersonal: true, includeGoogle: true);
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
            SaveHidden(state, sourceChecks);
            return true;
        }
        return saved;
    }

    private static async Task<bool> ShowConnectedAsync(
        XamlRoot xamlRoot,
        QiliSettingsState state,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources)
    {
        var panel = new StackPanel { Spacing = 18, MinWidth = 360, MaxWidth = 420 };
        var sourceChecks = BuildSourceSection(panel, state, currentSources);

        var accountSection = new StackPanel { Spacing = 10 };
        accountSection.Children.Add(SectionHeader("栖历"));

        var host = state.Server.Replace("https://", string.Empty, StringComparison.OrdinalIgnoreCase).TrimEnd('/');
        var accountHeader = new StackPanel { Spacing = 2 };
        accountHeader.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = state.Username,
            TextWrapping = TextWrapping.NoWrap,
            TextTrimming = TextTrimming.CharacterEllipsis,
        }, "HingeM3TitleMediumStyle"));
        var subLine = state.LastSyncUtcMs > 0
            ? $"{host} · 同步于 {DateTimeOffset.FromUnixTimeMilliseconds(state.LastSyncUtcMs).ToLocalTime():HH:mm}"
            : host;
        accountHeader.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = subLine,
            TextWrapping = TextWrapping.NoWrap,
            TextTrimming = TextTrimming.CharacterEllipsis,
        }, "HingeM3SupportingStyle"));
        accountSection.Children.Add(accountHeader);

        var personalSwitch = BuildOptionRow("个人日历", state.IncludePersonal);
        var googleSwitch = BuildOptionRow("Google 订阅", state.IncludeGoogle);
        accountSection.Children.Add(personalSwitch.Container);
        accountSection.Children.Add(googleSwitch.Container);
        panel.Children.Add(accountSection);

        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "日历来源",
            Content = new ScrollViewer { Content = panel, MaxHeight = 500 },
            PrimaryButtonText = "保存",
            SecondaryButtonText = "退出登录",
            CloseButtonText = "取消",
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
            var nextPersonal = personalSwitch.Toggle.IsOn;
            var nextGoogle = googleSwitch.Toggle.IsOn;
            var qiliChanged = state.IncludePersonal != nextPersonal || state.IncludeGoogle != nextGoogle;
            QiliSettingsStore.Save(
                state with
                {
                    IncludePersonal = nextPersonal,
                    IncludeGoogle = nextGoogle,
                    HiddenSourceIds = ComputeHidden(state, sourceChecks),
                },
                notify: qiliChanged);
            return true;
        }
        return false;
    }

    private static TextBlock SectionHeader(string text) =>
        ThemeBrushes.Text(new TextBlock { Text = text }, "HingeM3LabelStyle");

    private static (Grid Container, ToggleSwitch Toggle) BuildOptionRow(string label, bool isOn)
    {
        var grid = new Grid { MinHeight = 36 };
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var title = ThemeBrushes.Text(new TextBlock
        {
            Text = label,
            VerticalAlignment = VerticalAlignment.Center,
        }, "HingeM3BodyStyle");
        var toggle = new ToggleSwitch
        {
            IsOn = isOn,
            OnContent = string.Empty,
            OffContent = string.Empty,
            MinWidth = 0,
            VerticalAlignment = VerticalAlignment.Center,
        };
        Grid.SetColumn(toggle, 1);
        grid.Children.Add(title);
        grid.Children.Add(toggle);
        return (grid, toggle);
    }

    private static List<(string SourceId, ToggleSwitch Toggle)> BuildSourceSection(
        StackPanel panel,
        QiliSettingsState state,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources)
    {
        var toggles = new List<(string SourceId, ToggleSwitch Toggle)>();
        if (currentSources is not { Count: > 0 }) return toggles;

        var hidden = new HashSet<string>(state.HiddenSourceIds, StringComparer.Ordinal);
        var section = new StackPanel { Spacing = 8 };
        section.Children.Add(SectionHeader("显示的日历"));

        foreach (var src in currentSources)
        {
            var grid = new Grid { MinHeight = 40, ColumnSpacing = 12 };
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var dotColor = src.Color is { } packed && packed != 0
                ? Color.FromArgb(255, (byte)(unchecked((uint)packed) >> 16), (byte)(unchecked((uint)packed) >> 8), (byte)unchecked((uint)packed))
                : Color.FromArgb(255, 24, 88, 70);
            var dot = new Border
            {
                Width = 10,
                Height = 10,
                CornerRadius = new CornerRadius(5),
                Background = new SolidColorBrush(dotColor),
                VerticalAlignment = VerticalAlignment.Center,
            };
            var name = ThemeBrushes.Text(new TextBlock
            {
                Text = src.DisplayName,
                VerticalAlignment = VerticalAlignment.Center,
                TextTrimming = TextTrimming.CharacterEllipsis,
            }, "HingeM3BodyStyle");
            var count = ThemeBrushes.Text(new TextBlock
            {
                Text = src.EventCount.ToString(),
                VerticalAlignment = VerticalAlignment.Center,
                Opacity = 0.65,
            }, "HingeM3SupportingStyle");
            var toggle = new ToggleSwitch
            {
                IsOn = !hidden.Contains(src.SourceId),
                OnContent = string.Empty,
                OffContent = string.Empty,
                MinWidth = 0,
                VerticalAlignment = VerticalAlignment.Center,
            };
            Grid.SetColumn(name, 1);
            Grid.SetColumn(count, 2);
            Grid.SetColumn(toggle, 3);
            grid.Children.Add(dot);
            grid.Children.Add(name);
            grid.Children.Add(count);
            grid.Children.Add(toggle);

            toggles.Add((src.SourceId, toggle));
            section.Children.Add(grid);
        }

        panel.Children.Add(section);
        panel.Children.Add(new Border
        {
            Height = 0.5,
            Background = new SolidColorBrush(Color.FromArgb(36, 128, 128, 128)),
        });

        return toggles;
    }

    private static List<string> ComputeHidden(QiliSettingsState state, List<(string SourceId, ToggleSwitch Toggle)> toggles)
    {
        if (toggles.Count == 0) return state.HiddenSourceIds;
        var set = new HashSet<string>(state.HiddenSourceIds, StringComparer.Ordinal);
        foreach (var (id, toggle) in toggles)
        {
            if (toggle.IsOn) set.Remove(id);
            else set.Add(id);
        }
        return [.. set];
    }

    private static void SaveHidden(QiliSettingsState state, List<(string SourceId, ToggleSwitch Toggle)> toggles)
    {
        if (toggles.Count == 0) return;
        QiliSettingsStore.Save(state with { HiddenSourceIds = ComputeHidden(state, toggles) }, notify: false);
    }
}
