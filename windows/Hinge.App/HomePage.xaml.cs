using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Hinge.Core;

namespace Hinge.App;

public sealed partial class HomePage : Page
{
    public TextBlock HeroDeviceNameText => HeroDeviceName;
    public TextBlock HeroDeviceDetailText => HeroDeviceDetail;
    public ContentControl HeroDeviceLogoControl => HeroDeviceLogo;
    public TextBlock LocalDeviceInfoText => LocalDeviceInfo;
    public TextBlock DeviceCountTextBlock => DeviceCountText;
    public ListView DeviceList => DeviceListView;
    public InfoBar DiscoveryStatus => ActivityInfoBar;
    public TextBlock Status => StatusText;
    public Button Refresh => RefreshButton;
    public Button SendFile => SendFileButton;
    public Button ClearTransferHistory => ClearTransferHistoryButton;
    public StackPanel DeviceCardsPanel => ConnectedDeviceCards;
    public Border DeviceCardsContainer => ConnectedDeviceCardsContainer;
    public TextBlock ConnectedDeviceCountLabel => ConnectedDevicesCount;
    public TextBlock EmptyConnectedDeviceHint => EmptyConnectedDevicesMessage;

    public event EventHandler<TransferHistoryRecord>? TransferCancelRequested;
    public event EventHandler<TransferHistoryRecord>? TransferHistoryDeleteRequested;
    public event EventHandler? TransferHistoryClearRequested;

    public HomePage()
    {
        InitializeComponent();
        ClearTransferHistoryButton.Click += ClearTransferHistoryButton_Click;
        Loaded += (_, _) =>
        {
            UpdateContentWidth();
            QueueTransferHistoryHeightUpdate();
            ApplyThemePalette();
        };
        ActualThemeChanged += (_, _) => ApplyThemePalette();
    }

    private void UpdateContentWidth()
    {
        var viewportWidth = HomeScrollViewer.ViewportWidth;
        if (viewportWidth > 0)
            HomePageContentRoot.Width = viewportWidth;
    }

    private void HomeScrollViewer_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        UpdateContentWidth();
        QueueTransferHistoryHeightUpdate();
    }

    private void QueueTransferHistoryHeightUpdate() =>
        DispatcherQueue.TryEnqueue(() =>
        {
            var viewportHeight = HomeScrollViewer.ViewportHeight;
            if (viewportHeight <= 0) return;

            var listTop = TransferHistoryListView
                .TransformToVisual(HomePageContentRoot)
                .TransformPoint(new Windows.Foundation.Point(0, 0)).Y;
            var reservedBottom = TransferHistoryCard.Padding.Bottom + HomeContentStack.Margin.Bottom;
            var availableHeight = Math.Max(120, viewportHeight - listTop - reservedBottom);
            if (Math.Abs(TransferHistoryListView.MaxHeight - availableHeight) > 1)
                TransferHistoryListView.MaxHeight = availableHeight;
        });

    public void ApplyThemePalette()
    {
        ActivityInfoBar.Background = ThemeBrushes.StatusSurface(this, ActivityInfoBar.Severity);
        ActivityInfoBar.Foreground = ThemeBrushes.StatusText(this, ActivityInfoBar.Severity);
    }

    private void HomeSummaryGrid_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        // Two aligned M3 surfaces on desktop; vertically stacked on narrow panes.
        // Legacy hero/service fields remain collapsed for existing lifecycle code.
        var compact = e.NewSize.Width < 850;
        // Row 1 is intentionally empty in two-column mode; do not reserve
        // phantom row spacing below the cards before transfer history.
        HomeSummaryGrid.RowSpacing = compact ? 16 : 0;
        Grid.SetColumn(ConnectedDeviceCardsContainer, 0);
        Grid.SetRow(ConnectedDeviceCardsContainer, 0);
        Grid.SetColumnSpan(ConnectedDeviceCardsContainer, compact ? 2 : 1);
        Grid.SetRowSpan(ConnectedDeviceCardsContainer, 1);
        Grid.SetColumn(NearbyDevicesCard, compact ? 0 : 1);
        Grid.SetRow(NearbyDevicesCard, compact ? 1 : 0);
        Grid.SetColumnSpan(NearbyDevicesCard, compact ? 2 : 1);
        Grid.SetRowSpan(NearbyDevicesCard, 1);
        QueueTransferHistoryHeightUpdate();
    }

    public void SetTransferHistory(IReadOnlyList<TransferHistoryRecord> records)
    {
        ClearTransferHistoryButton.IsEnabled = records.Any(record => record.CanDelete);
        var items = TransferHistoryListView.Items;
        if (records.Count == 0)
        {
            if (items.Count == 1 && ((ListViewItem)items[0]).Tag is null) return;
            items.Clear();
            items.Add(new ListViewItem
            {
                IsHitTestVisible = false,
                Content = ThemeBrushes.Text(new TextBlock
                {
                    Text = "暂无传输记录。",
                    Padding = new Thickness(12, 16, 12, 16),
                    Foreground = ThemeBrushes.Secondary(this)
                })
            });
            QueueTransferHistoryHeightUpdate();
            return;
        }

        var ids = records.Select(record => record.Id).ToHashSet(StringComparer.OrdinalIgnoreCase);
        var listChanged = false;
        for (var index = items.Count - 1; index >= 0; index--)
        {
            if (items[index] is ListViewItem { Tag: TransferHistoryRow { Record: { } previous } } &&
                ids.Contains(previous.Id)) continue;
            items.RemoveAt(index);
            listChanged = true;
        }

        for (var index = 0; index < records.Count; index++)
        {
            var record = records[index];
            // Keep existing containers in place when only progress changes.
            var oldIndex = index;
            while (oldIndex < items.Count && !MatchesTransferHistoryRow(items[oldIndex], record))
                oldIndex++;

            var existing = oldIndex < items.Count;
            var item = existing ? (ListViewItem)items[oldIndex] : CreateTransferHistoryItem();
            UpdateTransferHistoryRow((TransferHistoryRow)item.Tag, record);
            if (existing && oldIndex == index) continue;

            if (existing) items.RemoveAt(oldIndex);
            items.Insert(index, item);
            listChanged = true;
        }

        while (items.Count > records.Count)
        {
            items.RemoveAt(items.Count - 1);
            listChanged = true;
        }
        System.Diagnostics.Debug.Assert(records.Select((record, index) =>
            MatchesTransferHistoryRow(items[index], record)).All(matches => matches));
        if (listChanged) QueueTransferHistoryHeightUpdate();
    }

    private static bool MatchesTransferHistoryRow(object item, TransferHistoryRecord record) =>
        item is ListViewItem { Tag: TransferHistoryRow row } &&
        string.Equals(row.Record?.Id, record.Id, StringComparison.OrdinalIgnoreCase);

    private sealed class TransferHistoryRow(
        Grid logoSlot, TextBlock title, StackPanel details, ProgressBar progress,
        Button cancel, Button delete)
    {
        public Grid LogoSlot { get; } = logoSlot;
        public TextBlock Title { get; } = title;
        public StackPanel Details { get; } = details;
        public ProgressBar Progress { get; } = progress;
        public Button Cancel { get; } = cancel;
        public Button Delete { get; } = delete;
        public TransferHistoryRecord? Record { get; set; }
    }

    private ListViewItem CreateTransferHistoryItem()
    {
        var row = new Grid
        {
            MinHeight = 64,
            HorizontalAlignment = HorizontalAlignment.Stretch
        };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(56) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var logoSlot = new Grid
        {
            Width = 56,
            Height = 56,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        };
        Grid.SetColumn(logoSlot, 0);
        row.Children.Add(logoSlot);

        var title = new TextBlock
        {
            Style = (Style)Application.Current.Resources["HingeM3RowTitleStyle"],
            TextTrimming = TextTrimming.CharacterEllipsis
        };
        var progress = new ProgressBar
        {
            Minimum = 0,
            Maximum = 100,
            Height = 6,
            MinWidth = 180,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Margin = new Thickness(0, 3, 0, 0),
            IsHitTestVisible = false
        };
        var details = new StackPanel
        {
            Spacing = 3,
            Margin = new Thickness(12, 0, 8, 0),
            VerticalAlignment = VerticalAlignment.Center,
            Children = { title, new TextBlock(), progress }
        };
        Grid.SetColumn(details, 1);
        row.Children.Add(details);

        var cancel = CreateTransferHistoryAction("取消发送", "HingeM3TonalButtonStyle", TransferHistoryCancel_Click);
        var delete = CreateTransferHistoryAction("删除", "HingeM3TextButtonStyle", TransferHistoryDelete_Click);
        row.Children.Add(cancel);
        row.Children.Add(delete);

        return new ListViewItem
        {
            Content = row,
            Tag = new TransferHistoryRow(logoSlot, title, details, progress, cancel, delete),
            HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Padding = new Thickness(0),
            Margin = new Thickness(0)
        };
    }

    private static Button CreateTransferHistoryAction(string label, string style, RoutedEventHandler handler)
    {
        var button = new HandCursorButton
        {
            Content = label,
            Margin = new Thickness(12, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
            MinHeight = 36,
            Style = (Style)Application.Current.Resources[style]
        };
        button.Click += handler;
        Grid.SetColumn(button, 2);
        return button;
    }

    private void UpdateTransferHistoryRow(TransferHistoryRow row, TransferHistoryRecord record)
    {
        var previous = row.Record;
        if (previous == record) return;

        if (previous is null || previous.DeviceName != record.DeviceName)
        {
            var logo = MainWindow.BuildOfficialBrandLogo(string.Empty, record.DeviceName, 34, 24);
            if (logo is SymbolIcon fallbackIcon)
                fallbackIcon.Foreground = ThemeBrushes.AccentText(this);
            logo.HorizontalAlignment = HorizontalAlignment.Center;
            logo.VerticalAlignment = VerticalAlignment.Center;
            row.LogoSlot.Children.Clear();
            row.LogoSlot.Children.Add(logo);
        }

        if (previous is null || previous.Direction != record.Direction || previous.FileName != record.FileName)
            row.Title.Text = $"{record.DirectionText} · {record.FileName}";

        var status = string.IsNullOrWhiteSpace(record.DeviceName)
            ? $"{record.StatusText} · {record.TimeText}"
            : $"{record.DeviceName} · {record.StatusText} · {record.TimeText}";
        if (previous?.CanCancel != record.CanCancel)
        {
            row.Details.Children[1] = ThemeBrushes.Text(new TextBlock
            {
                Foreground = record.CanCancel ? ThemeBrushes.AccentText(this) : ThemeBrushes.Secondary(this),
                TextWrapping = TextWrapping.Wrap
            }, "HingeM3SupportingStyle");
        }
        var statusText = (TextBlock)row.Details.Children[1];
        if (statusText.Text != status) statusText.Text = status;

        var progressVisibility = record.State == TransferState.Transferring && record.TotalBytes > 0
            ? Visibility.Visible
            : Visibility.Collapsed;
        if (row.Progress.Visibility != progressVisibility) row.Progress.Visibility = progressVisibility;
        if (progressVisibility == Visibility.Visible)
        {
            var percentage = Math.Clamp(record.BytesTransferred / (double)record.TotalBytes * 100, 0, 100);
            if (row.Progress.Value != percentage) row.Progress.Value = percentage;
        }

        if (previous?.CanCancel != record.CanCancel || previous?.CanDelete != record.CanDelete)
        {
            row.Cancel.Visibility = record.CanCancel ? Visibility.Visible : Visibility.Collapsed;
            row.Delete.Visibility = !record.CanCancel && record.CanDelete ? Visibility.Visible : Visibility.Collapsed;
        }
        row.Cancel.Tag = record;
        row.Delete.Tag = record;
        row.Record = record;
    }

    private void TransferHistoryCancel_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: TransferHistoryRecord { CanCancel: true } record })
            TransferCancelRequested?.Invoke(this, record);
    }

    private void TransferHistoryDelete_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: TransferHistoryRecord { CanCancel: false, CanDelete: true } record })
            TransferHistoryDeleteRequested?.Invoke(this, record);
    }

    private void ClearTransferHistoryButton_Click(object sender, RoutedEventArgs e)
    {
        TransferHistoryClearRequested?.Invoke(this, EventArgs.Empty);
    }
}
