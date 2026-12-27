using System.Collections.ObjectModel;
using Microsoft.UI.Xaml.Automation;
using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Hinge.Core;
using Windows.Storage.Streams;

namespace Hinge.App;

public sealed partial class NotificationHistoryPage : Page
{
    private const int PageSize = 100;
    private WorkspaceRemoteClient? _client;
    private Func<SessionConnection?>? _connectionProvider;
    private Func<RemoteNotificationHistoryItem, Task<bool>>? _openItem;
    private Func<RemoteNotificationHistoryItem, Task<bool>>? _deleteItem;
    private Func<RemoteNotificationHistoryItem, Task<bool>>? _copyVerificationCode;
    private Func<Task<bool>>? _clearItems;
    private SessionConnection? _connection;
    private readonly ObservableCollection<RemoteNotificationHistoryItem> _items = new();
    private readonly HashSet<string> _itemIds = new(StringComparer.Ordinal);
    private ScrollViewer? _historyScroll;
    private int _nextOffset;
    private readonly NotificationHistoryRefresh _refresh;
    private int _total;
    private bool _ascending;
    private bool _suppressFilterEvents;
    private string? _packageName;

    public NotificationHistoryPage()
    {
        _refresh = new NotificationHistoryRefresh(
            () => DeviceFilter.IsDropDownOpen || ApplicationFilter.IsDropDownOpen || SortOptions.IsDropDownOpen,
            callback => DispatcherQueue.TryEnqueue(() => callback()),
            LoadPageCoreAsync);
        InitializeComponent();
        DeviceFilter.DropDownClosed += Filter_DropDownClosed;
        ApplicationFilter.DropDownClosed += Filter_DropDownClosed;
        SortOptions.DropDownClosed += Filter_DropDownClosed;
        NavigationCacheMode = Microsoft.UI.Xaml.Navigation.NavigationCacheMode.Required;
        HistoryList.ItemsSource = _items;
    }

    private void HistoryList_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        if (HistoryList.Header is FrameworkElement header)
            header.MaxWidth = e.NewSize.Width;
    }

    public void Configure(
        WorkspaceRemoteClient client,
        Func<SessionConnection?> connectionProvider,
        Func<RemoteNotificationHistoryItem, Task<bool>> openItem,
        Func<RemoteNotificationHistoryItem, Task<bool>> deleteItem,
        Func<RemoteNotificationHistoryItem, Task<bool>> copyVerificationCode,
        Func<Task<bool>> clearItems,
        Func<IReadOnlyList<SessionConnection>>? allSessions = null,
        Func<string, string>? deviceName = null)
    {
        _allSessionsProvider = allSessions;
        _deviceNameProvider = deviceName;
        _client = client;
        _connectionProvider = connectionProvider;
        _openItem = openItem;
        _deleteItem = deleteItem;
        _copyVerificationCode = copyVerificationCode;
        _clearItems = clearItems;
    }

    public Task LoadAsync(SessionConnection? connection)
    {
        _connection = connection;
        return LoadPageAsync(reset: true);
    }

    private void Filter_DropDownClosed(object? sender, object args) => _refresh.Schedule();

    private Task LoadPageAsync(bool reset) => _refresh.LoadAsync(reset);

    private async Task LoadPageCoreAsync(bool reset)
    {
        if (_allSessionsProvider != null)
        {
            await LoadMultiDevicePageAsync(reset);
            return;
        }
        if (!reset && _nextOffset >= _total) return;
        var connection = (_connectionProvider is null ? _connection : _connectionProvider());
        _connection = connection;
        if (_client == null || connection?.IsSessionReady != true)
        {
            if (reset)
            {
                _items.Clear();
                _total = 0;
                _itemIds.Clear();
                _nextOffset = 0;
                LoadMoreButton.Visibility = Visibility.Collapsed;
                SummaryText.Text = string.Empty;
                ClearButton.IsEnabled = false;
            }
            SetStatus("等待连接设备", "请先在首页连接 Android 设备。", InfoBarSeverity.Informational);
            return;
        }

        LoadingIndicator.IsActive = true;
        LoadingIndicator.Visibility = Visibility.Visible;
        ClearButton.IsEnabled = false;
        LoadMoreButton.IsEnabled = false;
        if (reset)
        {
            _items.Clear();
            _itemIds.Clear();
            _nextOffset = 0;
            _total = 0;
            SummaryText.Text = string.Empty;
            LoadMoreButton.Visibility = Visibility.Collapsed;
            _historyScroll?.ChangeView(null, 0, null, true);
            SetStatus("正在读取通知历史", "从手机通知历史数据库读取内容…", InfoBarSeverity.Informational);
        }
        try
        {
            var page = await _client.LoadNotificationHistoryAsync(
                connection,
                _nextOffset,
                PageSize,
                _ascending,
                _packageName);
            if (!await _refresh.CanApplyResponseAsync()) return;

            _total = page.Total;
            _nextOffset = page.Items.Count == 0 ? _total : _nextOffset + page.Items.Count;
            foreach (var item in page.Items)
                if (_itemIds.Add(item.Id)) _items.Add(item);
            RenderApplicationFilter(page.Applications);
            RenderItems();

            if (!page.AccessEnabled)
            {
                SetStatus("需要 Android 通知访问权限", "请在 Android 的“工作区 > 通知历史”中打开系统通知访问权限。", InfoBarSeverity.Warning);
            }
            else if (!page.Enabled)
            {
                SetStatus("通知历史未开启", "请在 Android 的“工作区 > 通知历史”中开启通知历史采集。", InfoBarSeverity.Warning);
            }
            else
            {
                SetStatus("通知历史已更新", $"共 {_total} 条记录。", InfoBarSeverity.Success);
            }
        }
        catch (Exception exception)
        {
            if (!_refresh.ResetPending) SetStatus("读取通知历史失败", exception.Message, InfoBarSeverity.Error);
        }
        finally
        {
            LoadingIndicator.IsActive = false;
            LoadingIndicator.Visibility = Visibility.Collapsed;
            ClearButton.IsEnabled = !_refresh.ResetPending && _total > 0 && _clearItems != null;
            LoadMoreButton.IsEnabled = true;
        }
    }

    private void RenderApplicationFilter(IReadOnlyList<RemoteNotificationHistoryApplication> applications)
    {
        var options = new List<(string Id, string Label)> { (string.Empty, "全部应用") };
        foreach (var app in applications)
        {
            var name = string.IsNullOrWhiteSpace(app.AppName) ? app.PackageName : app.AppName;
            options.Add((app.PackageName, $"{name}（{app.Count}）"));
        }
        UpdateFilter(ApplicationFilter, options, _packageName, StringComparison.Ordinal);
    }

    private void UpdateFilter(ComboBox filter, IReadOnlyList<(string Id, string Label)> options,
        string? selected, StringComparison comparison)
    {
        _suppressFilterEvents = true;
        try
        {
            // Keep the actual ComboBoxItems across refreshes, including the
            // selected one. Connection changes may only change a label.
            var selectedIndex = 0;
            for (var i = 0; i < options.Count; i++)
            {
                var (id, label) = options[i];
                if (string.Equals(id, selected, comparison)) selectedIndex = i;
                if (i == filter.Items.Count)
                {
                    filter.Items.Add(new ComboBoxItem { Tag = id, Content = label });
                    continue;
                }
                var item = (ComboBoxItem)filter.Items[i];
                if (item.Tag as string != id) item.Tag = id;
                if (item.Content as string != label) item.Content = label;
            }
            if (filter.SelectedIndex != selectedIndex) filter.SelectedIndex = selectedIndex;
            while (filter.Items.Count > options.Count) filter.Items.RemoveAt(filter.Items.Count - 1);
        }
        finally { _suppressFilterEvents = false; }
    }

    private void RenderItems()
    {
        SummaryText.Text = _total == 0
            ? "暂无符合条件的通知。"
            : $"共 {_total} 条 · 已加载 {_items.Count} 条";
        LoadMoreButton.Visibility = _nextOffset < _total ? Visibility.Visible : Visibility.Collapsed;
    }

    private void HistoryList_ContainerContentChanging(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        if (args.ItemContainer.ContentTemplateRoot is not ContentControl content) return;
        content.Content = args.InRecycleQueue || args.Item is not RemoteNotificationHistoryItem item
            ? null : BuildItemRow(item);
        args.Handled = true;
    }

    private void HistoryList_Loaded(object sender, RoutedEventArgs e)
    {
        var scroll = FindScrollViewer(HistoryList);
        if (ReferenceEquals(scroll, _historyScroll)) return;
        if (_historyScroll != null) _historyScroll.ViewChanged -= HistoryScroll_ViewChanged;
        _historyScroll = scroll;
        if (scroll != null) scroll.ViewChanged += HistoryScroll_ViewChanged;
    }

    private static ScrollViewer? FindScrollViewer(DependencyObject root)
    {
        for (var index = 0; index < VisualTreeHelper.GetChildrenCount(root); index++)
        {
            var child = VisualTreeHelper.GetChild(root, index);
            if (child is ScrollViewer scroll) return scroll;
            var nested = FindScrollViewer(child);
            if (nested != null) return nested;
        }
        return null;
    }

    private async void LoadMoreButton_Click(object sender, RoutedEventArgs e) => await LoadPageAsync(reset: false);

    private Grid BuildItemRow(RemoteNotificationHistoryItem item)
    {
        var row = new Grid
        {
            MinHeight = 76,
            ColumnSpacing = 14,
            Padding = new Thickness(8, 8, 4, 8),
        };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var icon = new Image
        {
            Width = 42,
            Height = 42,
            Stretch = Stretch.Uniform,
            VerticalAlignment = VerticalAlignment.Center,
            Source = new BitmapImage(new Uri("ms-appx:///Assets/app_icon.png")),
        };
        if (!string.IsNullOrWhiteSpace(item.IconBase64))
        {
            _ = SetImageSourceAsync(icon, item.IconBase64);
        }
        Grid.SetColumn(icon, 0);
        row.Children.Add(icon);

        var details = new StackPanel { Spacing = 4, VerticalAlignment = VerticalAlignment.Center };
        details.Children.Add(new TextBlock
        {
            Text = string.IsNullOrWhiteSpace(item.Title)
                ? item.AppName
                : $"{item.AppName} · {item.Title}",
            Style = (Style)Application.Current.Resources["HingeM3RowTitleStyle"],
            TextTrimming = TextTrimming.CharacterEllipsis,
        });
        details.Children.Add(new TextBlock
        {
            Text = string.IsNullOrWhiteSpace(item.Content) ? "（无正文）" : item.Content,
            Style = (Style)Application.Current.Resources["HingeM3BodyStyle"],
            MaxLines = 3,
            TextWrapping = TextWrapping.Wrap,
            TextTrimming = TextTrimming.CharacterEllipsis,
        });
        details.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = (string.IsNullOrWhiteSpace(item.SourceDeviceName) ? string.Empty :
                item.SourceDeviceName + " · ") + FormatTime(item.Timestamp) +
                (item.Ongoing ? " · 持续通知" : string.Empty),
            Foreground = ThemeBrushes.Secondary(this),
        }, "HingeM3CaptionStyle"));
        Grid.SetColumn(details, 1);
        row.Children.Add(details);

        var actions = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 8,
            VerticalAlignment = VerticalAlignment.Center,
        };
        if (item.IsVerificationCode && !string.IsNullOrWhiteSpace(item.VerificationCode))
        {
            var copy = new HandCursorButton
            {
                Content = "复制验证码",
                Tag = item,
                VerticalAlignment = VerticalAlignment.Center,
            };
            AutomationProperties.SetAutomationId(copy, $"Notification.Copy.{item.Id}");
            copy.Click += CopyVerificationCodeButton_Click;
            actions.Children.Add(copy);
        }
        if (IsChatApp(item.PackageName))
        {
            var open = new HandCursorButton
            {
                Content = "打开",
                Tag = item,
                VerticalAlignment = VerticalAlignment.Center,
            };
            AutomationProperties.SetAutomationId(open, $"Notification.Open.{item.Id}");
            open.Click += OpenButton_Click;
            actions.Children.Add(open);
        }
        var delete = new HandCursorButton
        {
            Content = "删除",
            Tag = item,
            VerticalAlignment = VerticalAlignment.Center,
        };
        AutomationProperties.SetAutomationId(delete, $"Notification.Delete.{item.Id}");
        delete.Click += DeleteButton_Click;
        actions.Children.Add(delete);
        Grid.SetColumn(actions, 2);
        row.Children.Add(actions);
        return row;
    }

    private async void HistoryList_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is RemoteNotificationHistoryItem item)
        {
            await OpenItemAsync(item);
        }
    }

    private async void OpenButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: RemoteNotificationHistoryItem item })
        {
            await OpenItemAsync(item);
        }
    }

    private async void DeleteButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: RemoteNotificationHistoryItem item })
        {
            await DeleteItemAsync(item);
        }
    }

    private async void CopyVerificationCodeButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: RemoteNotificationHistoryItem item } ||
            _copyVerificationCode == null)
        {
            return;
        }

        try
        {
            if (await _copyVerificationCode(item))
            {
                SetStatus("验证码已复制", "验证码已经复制到 Windows 剪贴板。", InfoBarSeverity.Success);
            }
            else
            {
                SetStatus("复制失败", "这条通知没有可用的验证码。", InfoBarSeverity.Warning);
            }
        }
        catch (Exception exception)
        {
            SetStatus("复制验证码失败", exception.Message, InfoBarSeverity.Error);
        }
    }

    private async Task DeleteItemAsync(RemoteNotificationHistoryItem item)
    {
        if (_deleteItem == null) return;
        try
        {
            if (!await _deleteItem(item))
            {
                SetStatus("删除失败", "通知记录已经不存在，列表将重新读取。", InfoBarSeverity.Warning);
            }
            else
            {
                SetStatus("通知已删除", $"已删除“{item.AppName}”的一条通知。", InfoBarSeverity.Success);
            }
            await LoadPageAsync(reset: true);
        }
        catch (Exception exception)
        {
            SetStatus("删除通知失败", exception.Message, InfoBarSeverity.Error);
        }
    }

    private async void ClearButton_Click(object sender, RoutedEventArgs e)
    {
        if (_refresh.ResetPending || _clearItems == null || _total == 0 || XamlRoot == null) return;
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot,
            Title = "清空通知历史？",
            Content = SelectedPhoneFilterId == null
                ? "这将清空所有当前已连接手机的通知历史，涉及多台手机且不可恢复。请确认后继续。"
                : "这将只清空当前筛选手机的通知历史，且无法恢复。",
            PrimaryButtonText = "清空",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Close,
        };
        if (await MainWindow.ShowM3ContentDialogAsync(dialog) != ContentDialogResult.Primary) return;

        try
        {
            if (await _clearItems())
            {
                SetStatus("通知历史已清空", "所有通知记录已从手机的历史数据库中删除。", InfoBarSeverity.Success);
            }
            else
            {
                SetStatus("清空失败", "设备会话已断开，请重新连接手机。", InfoBarSeverity.Warning);
            }
            await LoadPageAsync(reset: true);
        }
        catch (Exception exception)
        {
            SetStatus("清空通知历史失败", exception.Message, InfoBarSeverity.Error);
        }
    }

    private async Task OpenItemAsync(RemoteNotificationHistoryItem item)
    {
        if (_openItem == null) return;
        try
        {
            if (!await _openItem(item))
            {
                SetStatus("无法打开通知", "Windows 和 Android 都没有找到可打开此通知的应用。", InfoBarSeverity.Warning);
            }
        }
        catch (Exception exception)
        {
            SetStatus("打开通知失败", exception.Message, InfoBarSeverity.Error);
        }
    }

    private void HistoryScroll_ViewChanged(object? sender, ScrollViewerViewChangedEventArgs e)
    {
        if (_nextOffset >= _total) return;
        if (sender is not ScrollViewer scroll || scroll.ScrollableHeight <= 0) return;
        var threshold = Math.Max(480, scroll.ViewportHeight * 1.5);
        if (scroll.VerticalOffset >= scroll.ScrollableHeight - threshold)
        {
            _ = LoadPageAsync(reset: false);
        }
    }

    private void ApplicationFilter_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressFilterEvents || ApplicationFilter.SelectedItem is not ComboBoxItem item) return;
        if (item.Tag is not string tag) return;
        var next = string.IsNullOrWhiteSpace(tag) ? null : tag;
        if (string.Equals(next, _packageName, StringComparison.Ordinal)) return;
        _packageName = next;
        _refresh.RequestReset();
    }

    private void SortOptions_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (SortOptions.SelectedItem is not ComboBoxItem item) return;
        var next = string.Equals(item.Tag?.ToString(), "asc", StringComparison.Ordinal);
        if (next == _ascending) return;
        _ascending = next;
        _refresh.RequestReset();
    }

    private async void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        await LoadPageAsync(reset: true);
    }

    private void SetStatus(string title, string message, InfoBarSeverity severity)
    {
        StatusInfoBar.IsOpen = true;
        StatusInfoBar.Title = title;
        StatusInfoBar.Message = message;
        StatusInfoBar.Severity = severity;
        StatusInfoBar.IconSource = severity == InfoBarSeverity.Informational
            ? new FontIconSource { Glyph = "\uE946", FontFamily = new FontFamily("Segoe MDL2 Assets"), FontSize = 20, Foreground = ThemeBrushes.AccentText(this) }
            : null;
    }

    private static bool IsChatApp(string packageName) =>
        packageName.Equals("com.tencent.mm", StringComparison.OrdinalIgnoreCase) ||
        packageName.Equals("com.tencent.mobileqq", StringComparison.OrdinalIgnoreCase);

    private static string FormatTime(long milliseconds)
    {
        if (milliseconds <= 0) return "时间未知";
        return DateTimeOffset.FromUnixTimeMilliseconds(milliseconds)
            .ToLocalTime()
            .ToString("yyyy/M/d HH:mm:ss");
    }

    private static async Task SetImageSourceAsync(Image image, string encoded)
    {
        try
        {
            var bytes = Convert.FromBase64String(encoded);
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(bytes.AsBuffer());
            stream.Seek(0);
            var bitmap = new BitmapImage();
            await bitmap.SetSourceAsync(stream);
            image.Source = bitmap;
        }
        catch (Exception)
        {
            // Keep the bundled Hinge icon when an OEM icon is malformed.
        }
    }
}
