using System.IO;
using System.Text;
using System.Text.Json;
using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Storage.Pickers;
using Windows.UI;
using WinRT.Interop;

namespace Hinge.App;

internal static class QiliSettingsDialog
{
    private static readonly QiliCalDavClient Client = new();

    public static async Task<bool> ShowAsync(
        XamlRoot xamlRoot,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources = null,
        Func<Task>? onSyncRequested = null)
    {
        var state = QiliSettingsStore.Load();
        if (state.IsConfigured)
            return await ShowConnectedAsync(xamlRoot, state, currentSources, onSyncRequested);
        return await ShowLoginAsync(xamlRoot, state, currentSources);
    }

    private static async Task<bool> ShowLoginAsync(
        XamlRoot xamlRoot,
        QiliSettingsState state,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources)
    {
        var sourcesPanel = new StackPanel { Spacing = 8 };
        var sourceChecks = BuildSourceSection(sourcesPanel, state, currentSources);

        var accountSection = new StackPanel { Spacing = 10 };
        var serverBox = new TextBox { Header = "栖历服务器地址", PlaceholderText = "https://qili.example.com", Text = state.Server };
        var userBox = new TextBox { Header = "用户名", PlaceholderText = "账号名" };
        var passwordBox = new PasswordBox { Header = "密码", PlaceholderText = "网页密码或设备密码" };
        var status = ThemeBrushes.Text(new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed }, "HingeM3SupportingStyle");
        accountSection.Children.Add(serverBox);
        accountSection.Children.Add(userBox);
        accountSection.Children.Add(passwordBox);
        accountSection.Children.Add(status);

        var pivot = new Pivot
        {
            MinWidth = 380,
            MaxWidth = 460,
            Items =
            {
                new PivotItem { Header = "来源", Content = new ScrollViewer { Content = sourcesPanel, MaxHeight = 360, Padding = new Thickness(0, 8, 0, 0) } },
                new PivotItem { Header = "栖历账号", Content = new ScrollViewer { Content = accountSection, MaxHeight = 360, Padding = new Thickness(0, 8, 0, 0) } },
            },
        };
        pivot.SelectedIndex = sourceChecks.Count > 0 ? 0 : 1;

        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "日历管理",
            Content = pivot,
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
                var account = await Client.LoginAsync(serverBox.Text.Trim(), userBox.Text.Trim(), passwordBox.Password, "Hinge Windows");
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
        IReadOnlyList<CalendarSourceDescriptor>? currentSources,
        Func<Task>? onSyncRequested)
    {
        var changed = false;
        var statusText = ThemeBrushes.Text(new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed }, "HingeM3SupportingStyle");
        void ShowStatus(string message)
        {
            statusText.Text = message;
            statusText.Visibility = string.IsNullOrEmpty(message) ? Visibility.Collapsed : Visibility.Visible;
        }

        // Tab 1: 来源
        var sourcesPanel = new StackPanel { Spacing = 8 };
        var sourceChecks = BuildSourceSection(sourcesPanel, state, currentSources);

        // Tab 2: 同步与备份
        var syncPanel = new StackPanel { Spacing = 12 };
        var host = state.Server.Replace("https://", string.Empty, StringComparison.OrdinalIgnoreCase).TrimEnd('/');
        var subLine = state.LastSyncUtcMs > 0
            ? $"{host} · 同步于 {DateTimeOffset.FromUnixTimeMilliseconds(state.LastSyncUtcMs).ToLocalTime():HH:mm}"
            : host;
        if (state.PendingQueue.Count > 0) subLine += $" · 待同步 {state.PendingQueue.Count}";

        var syncCardGrid = new Grid { ColumnSpacing = 12 };
        syncCardGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        syncCardGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var infoStack = new StackPanel { Spacing = 2 };
        infoStack.Children.Add(ThemeBrushes.Text(new TextBlock { Text = state.Username, TextTrimming = TextTrimming.CharacterEllipsis }, "HingeM3TitleMediumStyle"));
        infoStack.Children.Add(ThemeBrushes.Text(new TextBlock { Text = subLine, TextWrapping = TextWrapping.Wrap }, "HingeM3SupportingStyle"));
        syncCardGrid.Children.Add(infoStack);
        var syncNowBtn = new HandCursorButton { Content = "立即同步", VerticalAlignment = VerticalAlignment.Center };
        syncNowBtn.Click += async (_, _) =>
        {
            syncNowBtn.IsEnabled = false;
            ShowStatus("正在同步…");
            try
            {
                if (onSyncRequested != null) await onSyncRequested();
                changed = true;
                ShowStatus("同步完成");
            }
            catch (Exception ex) { ShowStatus(ex.Message); }
            finally { syncNowBtn.IsEnabled = true; }
        };
        Grid.SetColumn(syncNowBtn, 1);
        syncCardGrid.Children.Add(syncNowBtn);
        syncPanel.Children.Add(syncCardGrid);

        var personalSwitch = BuildOptionRow("个人日历", state.IncludePersonal);
        var googleSwitch = BuildOptionRow("Google 订阅", state.IncludeGoogle);
        syncPanel.Children.Add(personalSwitch.Container);
        syncPanel.Children.Add(googleSwitch.Container);

        syncPanel.Children.Add(new Border { Height = 1, Margin = new Thickness(0, 4, 0, 4), Background = (Brush)Application.Current.Resources["HingeM3OutlineVariantBrush"] });
        syncPanel.Children.Add(SectionHeader("导入与备份"));
        var backupRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var importBtn = new HandCursorButton { Content = "导入 .ics" };
        var exportPersonalBtn = new HandCursorButton { Content = "导出个人" };
        var exportGoogleBtn = new HandCursorButton { Content = "导出订阅" };
        backupRow.Children.Add(importBtn);
        backupRow.Children.Add(exportPersonalBtn);
        backupRow.Children.Add(exportGoogleBtn);
        syncPanel.Children.Add(backupRow);

        importBtn.Click += async (_, _) =>
        {
            try
            {
                var picker = new FileOpenPicker { FileTypeFilter = { ".ics", ".ical" } };
                var hwnd = (Application.Current as App)?.MainWindow is { } win ? WindowNative.GetWindowHandle(win) : IntPtr.Zero;
                InitializeWithWindow.Initialize(picker, hwnd);
                var file = await picker.PickSingleFileAsync();
                if (file == null) return;
                ShowStatus("正在导入…");
                var text = await File.ReadAllTextAsync(file.Path, Encoding.UTF8);
                var account = await QiliSettingsStore.TryLoadAccountAsync() ?? throw new InvalidOperationException("栖历账号未就绪");
                var summary = await Client.ImportIcsEventsAsync(account, text);
                changed = true;
                ShowStatus($"导入完成：新增 {summary.Added} · 跳过 {summary.Skipped} · 失败 {summary.Failed}");
            }
            catch (Exception ex) { ShowStatus(ex.Message); }
        };

        async Task ExportCollectionAsync(string collectionId, string defaultName)
        {
            try
            {
                var picker = new FileSavePicker { SuggestedFileName = defaultName, FileTypeChoices = { { "iCalendar", new[] { ".ics" } } } };
                var hwnd = (Application.Current as App)?.MainWindow is { } win ? WindowNative.GetWindowHandle(win) : IntPtr.Zero;
                InitializeWithWindow.Initialize(picker, hwnd);
                var file = await picker.PickSaveFileAsync();
                if (file == null) return;
                ShowStatus("正在导出…");
                var account = await QiliSettingsStore.TryLoadAccountAsync() ?? throw new InvalidOperationException("栖历账号未就绪");
                var ics = await Client.ExportCalendarIcsAsync(account, collectionId);
                await File.WriteAllTextAsync(file.Path, ics, Encoding.UTF8);
                ShowStatus("已导出 .ics 备份");
            }
            catch (Exception ex) { ShowStatus(ex.Message); }
        }
        exportPersonalBtn.Click += async (_, _) => await ExportCollectionAsync("personal", "qili-personal.ics");
        exportGoogleBtn.Click += async (_, _) => await ExportCollectionAsync("google", "qili-google.ics");

        // Tab 3: 订阅与设备（一次性网页密码验证，不持久化）
        var adminPanel = new StackPanel { Spacing = 10 };
        adminPanel.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = "管理 Google 订阅与已授权设备需临时验证栖历网页密码，不会保存密码。",
            TextWrapping = TextWrapping.Wrap,
        }, "HingeM3SupportingStyle"));
        var webPwdBox = new PasswordBox { Header = "栖历网页密码" };
        var loadAdminBtn = new HandCursorButton { Content = "验证并读取", HorizontalAlignment = HorizontalAlignment.Stretch };
        var adminContent = new StackPanel { Spacing = 10, Visibility = Visibility.Collapsed };
        var googleInfoText = ThemeBrushes.Text(new TextBlock { TextWrapping = TextWrapping.Wrap }, "HingeM3BodyStyle");
        var googleUrlBox = new TextBox { Header = "Google iCal 网址（/basic.ics）" };
        var googleBtns = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var saveGoogleBtn = new HandCursorButton { Content = "保存订阅" };
        var refreshGoogleBtn = new HandCursorButton { Content = "刷新" };
        var disconnectGoogleBtn = new HandCursorButton { Content = "取消订阅" };
        googleBtns.Children.Add(saveGoogleBtn);
        googleBtns.Children.Add(refreshGoogleBtn);
        googleBtns.Children.Add(disconnectGoogleBtn);
        var devicesList = new StackPanel { Spacing = 6 };
        adminContent.Children.Add(SectionHeader("Google 日历订阅"));
        adminContent.Children.Add(googleInfoText);
        adminContent.Children.Add(googleUrlBox);
        adminContent.Children.Add(googleBtns);
        adminContent.Children.Add(SectionHeader("已授权设备"));
        adminContent.Children.Add(devicesList);
        adminPanel.Children.Add(webPwdBox);
        adminPanel.Children.Add(loadAdminBtn);
        adminPanel.Children.Add(adminContent);

        void RenderAdmin(QiliGoogleInfo google, List<QiliDeviceInfo> devices)
        {
            if (google.Connected)
            {
                var syncLine = google.LastSyncMs > 0
                    ? $"已订阅 · 上次同步 {DateTimeOffset.FromUnixTimeMilliseconds(google.LastSyncMs).ToLocalTime():M/d HH:mm}"
                    : "已订阅";
                var detail = syncLine + "\n订阅网址已加密保存于栖历服务端，不会回传原网址。";
                if (!string.IsNullOrWhiteSpace(google.Error) && !string.Equals(google.Error.Trim(), "null", StringComparison.OrdinalIgnoreCase))
                    detail += $"\n{google.Error}";
                googleInfoText.Text = detail;
                googleUrlBox.Header = "更换订阅网址（/basic.ics）";
                googleUrlBox.PlaceholderText = "粘贴新的 Google iCal 网址以覆盖";
            }
            else
            {
                googleInfoText.Text = "未设置订阅";
                googleUrlBox.Header = "Google iCal 网址（/basic.ics）";
                googleUrlBox.PlaceholderText = string.Empty;
            }
            refreshGoogleBtn.Visibility = disconnectGoogleBtn.Visibility = google.Connected ? Visibility.Visible : Visibility.Collapsed;
            devicesList.Children.Clear();
            if (devices.Count == 0)
            {
                devicesList.Children.Add(ThemeBrushes.Text(new TextBlock { Text = "暂无设备密码记录" }, "HingeM3SupportingStyle"));
                return;
            }
            foreach (var d in devices)
            {
                var row = new Grid { ColumnSpacing = 8 };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                var dInfo = new StackPanel();
                dInfo.Children.Add(new TextBlock { Text = d.Name, TextTrimming = TextTrimming.CharacterEllipsis });
                if (d.CreatedMs > 0)
                    dInfo.Children.Add(ThemeBrushes.Text(new TextBlock { Text = DateTimeOffset.FromUnixTimeMilliseconds(d.CreatedMs).ToLocalTime().ToString("yyyy-MM-dd HH:mm") }, "HingeM3CaptionStyle"));
                row.Children.Add(dInfo);
                var revokeBtn = new HandCursorButton { Content = "撤销" };
                revokeBtn.Click += async (_, _) =>
                {
                    try
                    {
                        await Client.WithWebSessionAsync(state.Server, state.Username, webPwdBox.Password, async (origin, cookie) =>
                        {
                            await Client.WebActionAsync(origin, cookie, "revoke", JsonSerializer.Serialize(new { id = d.Id }));
                            return true;
                        });
                        devices.RemoveAll(x => x.Id == d.Id);
                        RenderAdmin(google, devices);
                        ShowStatus("已撤销设备");
                    }
                    catch (Exception ex) { ShowStatus(ex.Message); }
                };
                Grid.SetColumn(revokeBtn, 1);
                row.Children.Add(revokeBtn);
                devicesList.Children.Add(row);
            }
        }

        loadAdminBtn.Click += async (_, _) =>
        {
            loadAdminBtn.IsEnabled = false;
            ShowStatus("正在验证…");
            try
            {
                var (google, devices) = await Client.WithWebSessionAsync(state.Server, state.Username, webPwdBox.Password,
                    (origin, cookie) => Client.FetchWebStateAsync(origin, cookie));
                adminContent.Visibility = Visibility.Visible;
                RenderAdmin(google, devices);
                ShowStatus(string.Empty);
            }
            catch (Exception ex) { ShowStatus(ex.Message); }
            finally { loadAdminBtn.IsEnabled = true; }
        };

        async Task RunGoogleActionAsync(string action, string json, string doneMsg)
        {
            try
            {
                ShowStatus("正在处理…");
                await Client.WithWebSessionAsync(state.Server, state.Username, webPwdBox.Password, async (origin, cookie) =>
                {
                    await Client.WebActionAsync(origin, cookie, action, json);
                    return true;
                });
                var (google, devices) = await Client.WithWebSessionAsync(state.Server, state.Username, webPwdBox.Password,
                    (origin, cookie) => Client.FetchWebStateAsync(origin, cookie));
                RenderAdmin(google, devices);
                changed = true;
                ShowStatus(doneMsg);
            }
            catch (Exception ex) { ShowStatus(ex.Message); }
        }
        saveGoogleBtn.Click += async (_, _) => await RunGoogleActionAsync("google", JsonSerializer.Serialize(new { url = googleUrlBox.Text.Trim() }), "已保存并同步 Google 订阅");
        refreshGoogleBtn.Click += async (_, _) => await RunGoogleActionAsync("refresh", "{}", "已刷新 Google 订阅");
        disconnectGoogleBtn.Click += async (_, _) => await RunGoogleActionAsync("disconnect", "{}", "已取消订阅");

        var rootStack = new StackPanel { Spacing = 8, MinWidth = 400, MaxWidth = 480 };
        rootStack.Children.Add(new Pivot
        {
            Items =
            {
                new PivotItem { Header = "来源", Content = new ScrollViewer { Content = sourcesPanel, MaxHeight = 360, Padding = new Thickness(0, 8, 0, 0) } },
                new PivotItem { Header = "同步", Content = new ScrollViewer { Content = syncPanel, MaxHeight = 360, Padding = new Thickness(0, 8, 0, 0) } },
                new PivotItem { Header = "管理", Content = new ScrollViewer { Content = adminPanel, MaxHeight = 360, Padding = new Thickness(0, 8, 0, 0) } },
            },
        });
        rootStack.Children.Add(statusText);

        var dialog = new ContentDialog
        {
            XamlRoot = xamlRoot,
            Title = "日历管理",
            Content = rootStack,
            PrimaryButtonText = "保存",
            SecondaryButtonText = "退出登录",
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
        return changed;
    }

    private static List<(string SourceId, ToggleSwitch Toggle)> BuildSourceSection(
        StackPanel panel,
        QiliSettingsState state,
        IReadOnlyList<CalendarSourceDescriptor>? currentSources)
    {
        var list = new List<(string SourceId, ToggleSwitch Toggle)>();
        if (currentSources is not { Count: > 0 })
        {
            panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = "当前没有可筛选的日历来源。" }, "HingeM3SupportingStyle"));
            return list;
        }

        var hiddenSet = new HashSet<string>(state.HiddenSourceIds, StringComparer.Ordinal);
        var nameTotals = currentSources.GroupBy(s => s.DisplayName, StringComparer.Ordinal)
            .ToDictionary(g => g.Key, g => g.Count(), StringComparer.Ordinal);
        var seen = new Dictionary<string, int>(StringComparer.Ordinal);

        foreach (var src in currentSources)
        {
            seen[src.DisplayName] = seen.GetValueOrDefault(src.DisplayName) + 1;
            var label = nameTotals[src.DisplayName] > 1 ? $"{src.DisplayName} {seen[src.DisplayName]}" : src.DisplayName;
            var row = new Grid { ColumnSpacing = 12, MinHeight = 40 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var colorVal = src.Color is { } c && c != 0 ? unchecked((uint)c) : 0xFF185846u;
            var dot = new Border
            {
                Width = 10, Height = 10, CornerRadius = new CornerRadius(5),
                VerticalAlignment = VerticalAlignment.Center,
                Background = new SolidColorBrush(Color.FromArgb(255, (byte)(colorVal >> 16), (byte)(colorVal >> 8), (byte)colorVal)),
            };
            row.Children.Add(dot);

            var title = ThemeBrushes.Text(new TextBlock { Text = label, VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis }, "HingeM3BodyStyle");
            Grid.SetColumn(title, 1);
            row.Children.Add(title);

            var count = ThemeBrushes.Text(new TextBlock { Text = src.EventCount.ToString(), VerticalAlignment = VerticalAlignment.Center }, "HingeM3SupportingStyle");
            Grid.SetColumn(count, 2);
            row.Children.Add(count);

            var toggle = new ToggleSwitch { IsOn = !hiddenSet.Contains(src.SourceId), OnContent = string.Empty, OffContent = string.Empty, MinWidth = 0, VerticalAlignment = VerticalAlignment.Center };
            Grid.SetColumn(toggle, 3);
            row.Children.Add(toggle);

            list.Add((src.SourceId, toggle));
            panel.Children.Add(row);
        }
        return list;
    }

    private static (Grid Container, ToggleSwitch Toggle) BuildOptionRow(string label, bool isOn)
    {
        var grid = new Grid { ColumnSpacing = 12, MinHeight = 36 };
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        grid.Children.Add(ThemeBrushes.Text(new TextBlock { Text = label, VerticalAlignment = VerticalAlignment.Center }, "HingeM3BodyStyle"));
        var toggle = new ToggleSwitch { IsOn = isOn, OnContent = string.Empty, OffContent = string.Empty, MinWidth = 0, VerticalAlignment = VerticalAlignment.Center };
        Grid.SetColumn(toggle, 1);
        grid.Children.Add(toggle);
        return (grid, toggle);
    }

    private static TextBlock SectionHeader(string text) =>
        ThemeBrushes.Text(new TextBlock { Text = text }, "HingeM3LabelLargeStyle");

    private static List<string> ComputeHidden(QiliSettingsState state, List<(string SourceId, ToggleSwitch Toggle)> toggles)
    {
        var set = new HashSet<string>(state.HiddenSourceIds, StringComparer.Ordinal);
        foreach (var (sourceId, toggle) in toggles)
        {
            if (toggle.IsOn) set.Remove(sourceId);
            else set.Add(sourceId);
        }
        return [.. set];
    }

    private static void SaveHidden(QiliSettingsState state, List<(string SourceId, ToggleSwitch Toggle)> toggles)
    {
        if (toggles.Count == 0) return;
        QiliSettingsStore.Save(state with { HiddenSourceIds = ComputeHidden(state, toggles) }, notify: false);
    }
}
