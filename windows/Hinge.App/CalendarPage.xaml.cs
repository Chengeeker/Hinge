using Microsoft.UI.Xaml.Automation;
using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Hinge.Core;
using Windows.UI;
using System.Diagnostics;

namespace Hinge.App;

public sealed partial class CalendarPage : Page
{
    private static readonly string[] WeekdayNames = { "一", "二", "三", "四", "五", "六", "日" };
    private const double MinimumWeekHeight = 112;
    private const double DateHeaderHeight = 44;
    private const double SpanLaneHeight = 18;
    private const double SpanLaneTop = 54;

    private sealed record WeekSpanSegment(
        UnifiedCalendarEvent Event,
        bool StartsHere,
        bool EndsHere,
        int StartColumn,
        int EndColumn,
        int Lane);

    private readonly QiliCalDavClient _qiliClient = new();
    private WorkspaceRemoteClient? _client;
    private Func<SessionConnection?>? _connectionProvider;
    private SessionConnection? _connection;
    private List<UnifiedCalendarEvent> _qiliEvents = new();
    private List<UnifiedCalendarEvent> _phoneEvents = new();
    private IReadOnlyList<UnifiedCalendarEvent> _events = Array.Empty<UnifiedCalendarEvent>();
    private IReadOnlyList<CalendarSourceDescriptor> _sources = Array.Empty<CalendarSourceDescriptor>();
    private Dictionary<DateTime, List<UnifiedCalendarEvent>> _eventsByDate = new();
    private int _nearMatchCount;
    private DateTime _displayMonth = new(DateTime.Now.Year, DateTime.Now.Month, 1);
    private DateTime _selectedDate = DateTime.Now.Date;
    private int _loadVersion;
    private int _cellWidthClass = -1;
    private int _cellHeightClass = -1;
    private bool _buildingGrid;

    static CalendarPage()
    {
#if DEBUG
        Debug.Assert(WeeksInMonth(new DateTime(2021, 2, 1)) == 4);
        Debug.Assert(WeeksInMonth(new DateTime(2026, 10, 1)) == 5);
        Debug.Assert(WeeksInMonth(new DateTime(2026, 8, 1)) == 6);
        var middleTone = Color.FromArgb(255, 118, 118, 118);
        Debug.Assert(ContrastRatio(ContrastTextColor(middleTone), middleTone) >= 4.5);
#endif
    }

    public CalendarPage()
    {
        InitializeComponent();
        MonthCellsGrid.SizeChanged += MonthCellsGrid_SizeChanged;
        ActualThemeChanged += (_, _) =>
        {
            BuildCalendarGrid();
            RenderSelectedDay();
        };
        Loaded += (_, _) =>
        {
            ThemeBrushes.PaletteChanged -= CalendarPaletteChanged;
            ThemeBrushes.PaletteChanged += CalendarPaletteChanged;
        };
        Unloaded += (_, _) => ThemeBrushes.PaletteChanged -= CalendarPaletteChanged;
        QiliSettingsStore.Changed += (_, _) =>
        {
            if (DispatcherQueue.HasThreadAccess)
                _ = LoadAsync(_connectionProvider is null ? _connection : _connectionProvider());
            else
                DispatcherQueue.TryEnqueue(() => _ = LoadAsync(_connectionProvider is null ? _connection : _connectionProvider()));
        };
        NavigationCacheMode = Microsoft.UI.Xaml.Navigation.NavigationCacheMode.Required;
        HydrateFromCache(QiliSettingsStore.Load(), null);
        ApplyDeduplicationAndRender(QiliSettingsStore.Load());
    }

    public void Configure(WorkspaceRemoteClient client, Func<SessionConnection?> connectionProvider)
    {
        _client = client;
        _connectionProvider = connectionProvider;
    }

    private void HydrateFromCache(QiliSettingsState settings, SessionConnection? connection)
    {
        var cache = CalendarCacheStore.Load();
        var owner = CalendarCacheStore.OwnerKey(settings);
        if (settings.IsConfigured && string.Equals(cache.QiliOwnerKey, owner, StringComparison.Ordinal))
            _qiliEvents = cache.QiliEvents.Select(e => e.Clone()).ToList();
        else if (!settings.IsConfigured)
            _qiliEvents = new List<UnifiedCalendarEvent>();

        var deviceId = connection?.RemoteDeviceId ?? string.Empty;
        if (cache.PhoneEvents.Count > 0 &&
            (string.IsNullOrEmpty(deviceId) || string.Equals(cache.PhoneDeviceId, deviceId, StringComparison.OrdinalIgnoreCase)))
        {
            _phoneEvents = cache.PhoneEvents.Select(e => e.Clone()).ToList();
        }
    }

    public async Task LoadAsync(SessionConnection? connection)
    {
        _connection = connection;
        var version = ++_loadVersion;
        var qiliSettings = QiliSettingsStore.Load();
        var phoneReady = _client != null && connection?.IsSessionReady == true;
        var qiliConfigured = qiliSettings.IsConfigured;

        // Render cached snapshot immediately — never blank the screen while refreshing.
        HydrateFromCache(qiliSettings, connection);
        var hasCached = _qiliEvents.Count > 0 || _phoneEvents.Count > 0;
        if (hasCached)
            ApplyDeduplicationAndRender(qiliSettings);

        if (!phoneReady && !qiliConfigured)
        {
            LoadingBar.Visibility = Visibility.Collapsed;
            if (!hasCached)
            {
                CalendarSummaryText.Text = "连接手机，或点击「来源」登录栖历。";
                BuildCalendarGrid();
                RenderSelectedDay();
            }
            return;
        }

        LoadingBar.Visibility = Visibility.Visible;
        if (!hasCached)
            CalendarSummaryText.Text = "正在加载日程…";

        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var rangeStart = nowMs - 365L * 24L * 60L * 60L * 1000L;
        var rangeEnd = nowMs + 730L * 24L * 60L * 60L * 1000L;
        var errors = new List<string>();
        var owner = CalendarCacheStore.OwnerKey(qiliSettings);
        var deviceId = connection?.RemoteDeviceId ?? string.Empty;

        var qiliTask = qiliConfigured
            ? RefreshQiliAsync(version, qiliSettings, owner, rangeStart, rangeEnd, errors)
            : Task.CompletedTask;
        var phoneTask = phoneReady
            ? RefreshPhoneAsync(version, connection!, deviceId, errors)
            : Task.CompletedTask;

        await Task.WhenAll(qiliTask, phoneTask);
        if (version != _loadVersion) return;

        LoadingBar.Visibility = Visibility.Collapsed;
        ApplyDeduplicationAndRender(QiliSettingsStore.Load(), errors);
    }

    private async Task RefreshQiliAsync(
        int version,
        QiliSettingsState settings,
        string owner,
        long rangeStart,
        long rangeEnd,
        List<string> errors)
    {
        try
        {
            var account = await QiliSettingsStore.TryLoadAccountAsync();
            if (account == null) return;
            // Flush offline pending bidirectional queue before pulling remote snapshot.
            if (settings.PendingQueue.Count > 0)
            {
                var remaining = new List<QiliPendingMutation>();
                foreach (var m in settings.PendingQueue)
                {
                    try
                    {
                        switch (m.Type)
                        {
                            case "create":
                                await _qiliClient.PutEventAsync(account, null, null, m.Uid, m.Ics);
                                break;
                            case "update":
                                await _qiliClient.PutEventAsync(account, string.IsNullOrEmpty(m.DavPath) ? null : m.DavPath, string.IsNullOrEmpty(m.Etag) ? null : m.Etag, m.Uid, m.Ics);
                                break;
                            case "delete":
                                if (!string.IsNullOrEmpty(m.DavPath))
                                    await _qiliClient.DeleteEventAsync(account, m.DavPath, m.Etag);
                                break;
                        }
                    }
                    catch (QiliSyncException ex) when (ex.Conflict && m.Type == "create")
                    {
                        // Already created on retry.
                    }
                    catch (Exception ex)
                    {
                        remaining.Add(m with { Error = ex.Message });
                    }
                }
                QiliSettingsStore.SavePendingQueue(remaining);
            }
            var list = await _qiliClient.LoadAllEventsAsync(
                account,
                settings.IncludePersonal,
                settings.IncludeGoogle,
                rangeStart,
                rangeEnd);
            if (version != _loadVersion) return;
            var mergedList = list.ToList();
            var stillPending = QiliSettingsStore.Load().PendingQueue;
            if (stillPending.Count > 0)
            {
                var deletedUids = stillPending.Where(m => m.Type == "delete").Select(m => m.Uid).ToHashSet(StringComparer.Ordinal);
                mergedList.RemoveAll(e => deletedUids.Contains(e.Uid));
                foreach (var m in stillPending.Where(m => m.Type is "create" or "update"))
                {
                    mergedList.RemoveAll(e => e.Uid == m.Uid);
                    mergedList.Add(new UnifiedCalendarEvent
                    {
                        Id = m.Uid,
                        Uid = m.Uid,
                        SourceId = "qili:personal",
                        SourceKind = CalendarSourceKinds.QiliPersonal,
                        CalendarName = "个人日历",
                        Title = m.Title,
                        Start = m.StartMs,
                        End = m.EndMs,
                        AllDay = m.AllDay,
                        Location = m.Location,
                        Description = m.Description,
                        EventColor = 0xFF185846L,
                        ReadOnly = false,
                        Etag = m.Etag,
                        DavPath = m.DavPath,
                        RecurrenceRule = m.RRule,
                        ReminderMinutes = m.ReminderMinutes is null ? [] : [.. m.ReminderMinutes],
                        PendingSync = true,
                    });
                }
            }
            _qiliEvents = mergedList;
            CalendarCacheStore.SaveQili(owner, _qiliEvents);
            QiliSettingsStore.UpdateSyncTime(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            // Paint immediately once Qili completes even if phone is still responding.
            ApplyDeduplicationAndRender(QiliSettingsStore.Load());
        }
        catch (Exception ex)
        {
            lock (errors) errors.Add($"栖历更新失败：{ex.Message}");
        }
    }

    private async Task RefreshPhoneAsync(
        int version,
        SessionConnection connection,
        string deviceId,
        List<string> errors)
    {
        try
        {
            var list = await _client!.LoadCalendarAsync(connection);
            if (version != _loadVersion) return;
            _phoneEvents = list.Select(e => e.ToUnified()).ToList();
            CalendarCacheStore.SavePhone(deviceId, _phoneEvents);
            // Paint immediately once phone completes even if Qili is still fetching.
            ApplyDeduplicationAndRender(QiliSettingsStore.Load());
        }
        catch (Exception ex)
        {
            lock (errors) errors.Add($"手机更新失败：{ex.Message}");
        }
    }

    private void ApplyDeduplicationAndRender(
        QiliSettingsState settings,
        IReadOnlyList<string>? errors = null)
    {
        var hidden = new HashSet<string>(settings.HiddenSourceIds, StringComparer.Ordinal);
        var combined = new List<UnifiedCalendarEvent>(_qiliEvents.Count + _phoneEvents.Count);
        combined.AddRange(_qiliEvents);
        combined.AddRange(_phoneEvents);

        var merged = CalendarEventDeduplicator.Merge(combined, hidden);
        _events = merged.Events;
        _sources = merged.Sources;
        _nearMatchCount = merged.NearMatchCount;
        _eventsByDate = BuildEventsByDate(_events);

        var parts = new List<string>();
        if (_events.Count == 0 && combined.Count == 0)
            parts.Add("暂无日程");
        else if (_events.Count == 0)
            parts.Add("当前筛选无日程");
        else
            parts.Add($"{_events.Count} 条日程");

        if (hidden.Count > 0) parts.Add("已筛选");
        if (_nearMatchCount > 0) parts.Add($"{_nearMatchCount} 条疑似重复");
        if (errors is { Count: > 0 }) parts.Add(string.Join("；", errors));

        CalendarSummaryText.Text = string.Join(" · ", parts);
        BuildCalendarGrid();
        RenderSelectedDay();
    }

    private Dictionary<DateTime, List<UnifiedCalendarEvent>> BuildEventsByDate(
        IReadOnlyList<UnifiedCalendarEvent> events)
    {
        var result = new Dictionary<DateTime, List<UnifiedCalendarEvent>>();
        foreach (var item in events)
        {
            if (item.Start <= 0) continue;

            var (startDate, endDate) = GetEventDateRange(item);

            for (var date = startDate; date <= endDate; date = date.AddDays(1))
            {
                if (!result.TryGetValue(date, out var dayEvents))
                {
                    dayEvents = new List<UnifiedCalendarEvent>();
                    result[date] = dayEvents;
                }
                dayEvents.Add(item);
            }
        }

        foreach (var dayEvents in result.Values)
        {
            dayEvents.Sort(static (left, right) =>
            {
                var allDay = right.AllDay.CompareTo(left.AllDay);
                if (allDay != 0) return allDay;
                var start = left.Start.CompareTo(right.Start);
                return start != 0
                    ? start
                    : string.Compare(left.Title, right.Title, StringComparison.OrdinalIgnoreCase);
            });
        }
        return result;
    }

    private static (DateTime StartDate, DateTime EndDate) GetEventDateRange(UnifiedCalendarEvent item)
    {
        var range = CalendarEventDateRange.GetInclusiveDates(item.Start, item.End, item.AllDay);
        return (range.StartDate, (range.EndDate - range.StartDate).TotalDays > 366
            ? range.StartDate.AddDays(366)
            : range.EndDate);
    }

    private static int WeeksInMonth(DateTime month)
    {
        var first = new DateTime(month.Year, month.Month, 1);
        var mondayOffset = ((int)first.DayOfWeek + 6) % 7;
        return (mondayOffset + DateTime.DaysInMonth(first.Year, first.Month) + 6) / 7;
    }

    private static int CellWidthClass(double width) => width < 116 ? 0 : width < 154 ? 1 : 2;

    private static int CellHeightClass(double height) => (int)(height / 12);

    private void MonthCellsGrid_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        if (_buildingGrid) return;
        var weekCount = WeeksInMonth(_displayMonth);
        var widthClass = CellWidthClass(e.NewSize.Width / 7);
        var heightClass = CellHeightClass(e.NewSize.Height / weekCount);
        if (widthClass == _cellWidthClass && heightClass == _cellHeightClass) return;

        _cellWidthClass = widthClass;
        _cellHeightClass = heightClass;
        BuildCalendarGrid();
    }

    private void CalendarPaletteChanged()
    {
        BuildCalendarGrid();
        RenderSelectedDay();
    }

    private void BuildCalendarGrid()
    {
        if (_buildingGrid) return;
        _buildingGrid = true;
        try
        {
            YearTitleText.Text = $"{_displayMonth.Year}年";
            MonthTitleText.Text = $"{_displayMonth.Month}月";
            BuildWeekdayHeaders();

            MonthCellsGrid.Children.Clear();
            MonthCellsGrid.RowDefinitions.Clear();
            MonthCellsGrid.ColumnDefinitions.Clear();

            var weekCount = WeeksInMonth(_displayMonth);
            MonthCellsGrid.MinHeight = weekCount * MinimumWeekHeight;
            MonthCellsGrid.ColumnDefinitions.Add(
                new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            for (var week = 0; week < weekCount; week++)
            {
                MonthCellsGrid.RowDefinitions.Add(
                    new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
            }

            var firstOfMonth = new DateTime(_displayMonth.Year, _displayMonth.Month, 1);
            var mondayOffset = ((int)firstOfMonth.DayOfWeek + 6) % 7;
            var firstCell = firstOfMonth.AddDays(-mondayOffset);
            var cellWidth = MonthCellsGrid.ActualWidth > 0
                ? MonthCellsGrid.ActualWidth / 7
                : 112;
            var weekHeight = MonthCellsGrid.ActualHeight > 0
                ? Math.Max(MinimumWeekHeight, MonthCellsGrid.ActualHeight / weekCount)
                : MinimumWeekHeight;

            for (var week = 0; week < weekCount; week++)
            {
                var weekStart = firstCell.AddDays(week * 7);
                var segments = BuildWeekSpanSegments(weekStart, weekHeight);
                var laneCount = segments.Count == 0 ? 0 : segments.Max(segment => segment.Lane) + 1;
                var weekGrid = new Grid();
                for (var column = 0; column < WeekdayNames.Length; column++)
                {
                    weekGrid.ColumnDefinitions.Add(
                        new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    var date = weekStart.AddDays(column);
                    var cell = CreateDayCell(
                        date,
                        date.Month == _displayMonth.Month,
                        column,
                        cellWidth,
                        weekHeight,
                        laneCount,
                        segments);
                    Grid.SetColumn(cell, column);
                    weekGrid.Children.Add(cell);
                }

                foreach (var segment in segments)
                {
                    var bar = CreateSpanEventBar(segment);
                    Grid.SetColumn(bar, segment.StartColumn);
                    Grid.SetColumnSpan(bar, segment.EndColumn - segment.StartColumn + 1);
                    weekGrid.Children.Add(bar);
                }

                Grid.SetRow(weekGrid, week);
                MonthCellsGrid.Children.Add(weekGrid);
            }

            _cellWidthClass = CellWidthClass(cellWidth);
            _cellHeightClass = CellHeightClass(weekHeight);
        }
        finally
        {
            _buildingGrid = false;
        }
    }

    private List<WeekSpanSegment> BuildWeekSpanSegments(DateTime weekStart, double weekHeight)
    {
        var weekEnd = weekStart.AddDays(6);
        var laneLimit = weekHeight >= 148 ? 3 : weekHeight >= 128 ? 2 : 1;
        var seen = new HashSet<UnifiedCalendarEvent>(ReferenceEqualityComparer.Instance);
        var candidates = new List<(UnifiedCalendarEvent Event, DateTime Start, DateTime End)>();

        for (var day = 0; day < 7; day++)
        {
            if (!_eventsByDate.TryGetValue(weekStart.AddDays(day), out var events)) continue;
            foreach (var item in events)
            {
                if (!seen.Add(item) || item.Start <= 0) continue;
                var range = GetEventDateRange(item);
                if (range.StartDate == range.EndDate || range.EndDate < weekStart || range.StartDate > weekEnd) continue;
                candidates.Add((item, range.StartDate, range.EndDate));
            }
        }

        candidates.Sort(static (left, right) =>
        {
            var start = left.Start.CompareTo(right.Start);
            if (start != 0) return start;
            var end = right.End.CompareTo(left.End);
            return end != 0 ? end : string.Compare(left.Event.Title, right.Event.Title, StringComparison.OrdinalIgnoreCase);
        });

        var laneEnds = new List<int>();
        var result = new List<WeekSpanSegment>();
        foreach (var candidate in candidates)
        {
            var visibleStart = candidate.Start < weekStart ? weekStart : candidate.Start;
            var visibleEnd = candidate.End > weekEnd ? weekEnd : candidate.End;
            var startColumn = (int)(visibleStart - weekStart).TotalDays;
            var endColumn = (int)(visibleEnd - weekStart).TotalDays;
            var lane = laneEnds.FindIndex(lastColumn => startColumn > lastColumn);
            if (lane < 0)
            {
                if (laneEnds.Count >= laneLimit) continue;
                lane = laneEnds.Count;
                laneEnds.Add(-1);
            }

            laneEnds[lane] = endColumn;
            result.Add(new WeekSpanSegment(
                candidate.Event,
                candidate.Start >= weekStart,
                candidate.End <= weekEnd,
                startColumn,
                endColumn,
                lane));
        }

        return result;
    }

    private void BuildWeekdayHeaders()
    {
        WeekdayHeaderGrid.Children.Clear();
        WeekdayHeaderGrid.ColumnDefinitions.Clear();
        for (var column = 0; column < WeekdayNames.Length; column++)
        {
            WeekdayHeaderGrid.ColumnDefinitions.Add(
                new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            var header = new Border
            {
                BorderBrush = CalendarGridBorderBrush(),
                BorderThickness = new Thickness(0, 0, 0, 0.5),
                Padding = new Thickness(8, 8, 8, 8),
                Child = ThemeBrushes.Text(new TextBlock
                {
                    Text = WeekdayNames[column],
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Foreground = SecondaryTextBrush(),
                    FontWeight = Microsoft.UI.Text.FontWeights.Normal,
                }, "HingeM3LabelStyle"),
            };
            Grid.SetColumn(header, column);
            WeekdayHeaderGrid.Children.Add(header);
        }
    }

    private Border CreateDayCell(
        DateTime date,
        bool inCurrentMonth,
        int column,
        double cellWidth,
        double cellHeight,
        int reservedSpanLanes,
        IReadOnlyList<WeekSpanSegment> spanSegments)
    {
        var selected = date.Date == _selectedDate.Date;
        var today = date.Date == DateTime.Now.Date;
        _eventsByDate.TryGetValue(date.Date, out var dayEvents);
        dayEvents ??= new List<UnifiedCalendarEvent>();

        var selectedDayBackground = new SolidColorBrush(
            ThemeBrushes.Color(RootGrid, "HingeM3SecondaryContainerBrush"));
        var selectedDayForeground = new SolidColorBrush(
            ThemeBrushes.Color(RootGrid, "HingeM3OnSecondaryContainerBrush"));
        var dayText = ThemeBrushes.Text(new TextBlock
        {
            Text = date.Day.ToString(),
            Style = (Style)Resources["CalendarDateTextStyle"],
            FontWeight = today ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal,
            Foreground = today ? AccentOnBrush() : selected ? selectedDayForeground : inCurrentMonth ? PrimaryTextBrush() : MutedTextBrush(),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
            TextAlignment = TextAlignment.Center,
        }, "HingeM3LabelStyle");
        var dayIndicator = new Border
        {
            Width = 38,
            Height = 38,
            CornerRadius = ThemeBrushes.CornerRadius,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
            Background = today ? AccentBrush() : selected ? selectedDayBackground : TransparentBrush(),
            BorderBrush = TransparentBrush(),
            BorderThickness = new Thickness(0),
            Child = dayText,
        };
        var dateContainer = new Grid
        {
            Width = 44,
            Height = DateHeaderHeight,
            HorizontalAlignment = HorizontalAlignment.Left,
            Margin = new Thickness(8, 0, 0, 0),
        };
        dateContainer.Children.Add(dayIndicator);
        var dayHeader = new Border
        {
            Height = DateHeaderHeight,
            Child = dateContainer,
        };

        var content = new Grid();
        content.RowDefinitions.Add(new RowDefinition { Height = new GridLength(DateHeaderHeight) });
        content.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        content.Children.Add(dayHeader);

        var visibleSpans = spanSegments.Where(segment =>
            segment.StartColumn <= column && segment.EndColumn >= column).ToArray();
        var localEvents = dayEvents.Where(item => item.Start > 0 && !IsMultiDayEvent(item)).ToList();
        var rowHeight = cellWidth < 116 ? 18 : 20;
        var eventContentTop = reservedSpanLanes == 0
            ? DateHeaderHeight
            : SpanLaneTop + reservedSpanLanes * SpanLaneHeight;
        var availableRows = Math.Max(0, (int)((cellHeight - eventContentTop - 8) / rowHeight));
        var visibleLocalCount = Math.Min(localEvents.Count, availableRows);
        var overflow = dayEvents.Count - visibleSpans.Length - visibleLocalCount;
        if (overflow > 0 && availableRows > 0)
        {
            availableRows--;
            visibleLocalCount = Math.Min(localEvents.Count, availableRows);
        }

        overflow = Math.Max(0, dayEvents.Count - visibleSpans.Length - visibleLocalCount);
        var eventStack = new StackPanel
        {
            Spacing = 1,
            Margin = new Thickness(0, eventContentTop - DateHeaderHeight + 2, 0, 0),
        };
        foreach (var item in localEvents.Take(visibleLocalCount))
            eventStack.Children.Add(CreateDayEventVisual(item, cellWidth < 116));
        Grid.SetRow(eventStack, 1);
        content.Children.Add(eventStack);

        var button = new HandCursorButton
        {
            Tag = date,
            Style = (Style)Application.Current.Resources["HingeM3TextButtonStyle"],
            Padding = new Thickness(2),
            CornerRadius = ThemeBrushes.CornerRadius,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            VerticalAlignment = VerticalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch,
            VerticalContentAlignment = VerticalAlignment.Stretch,
            Background = TransparentBrush(),
            BorderThickness = new Thickness(0),
            Content = content,
        };
        AutomationProperties.SetName(button, $"{date:yyyy年M月d日 dddd}，{dayEvents.Count} 项日程{(today ? "，今天" : "")}{(selected ? "，已选中" : "")}");
        AutomationProperties.SetAutomationId(button, $"Calendar.Day.{date:yyyy-MM-dd}");
        ConfigureDayButtonVisuals(button, dayIndicator, today || selected);
        button.Click += DayButton_Click;

        var cellContent = new Grid();
        cellContent.Children.Add(button);
        if (overflow > 0)
        {
            var moreButton = new HandCursorButton
            {
                Tag = date,
                Content = $"+{overflow} 项",
                Style = (Style)Application.Current.Resources["HingeM3TextButtonStyle"],
                Padding = new Thickness(4, 0, 4, 0),
                MinWidth = 0,
                MinHeight = 24,
                HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Bottom,
                Margin = new Thickness(8, 0, 0, 1),
                Background = TransparentBrush(),
            };
            AutomationProperties.SetName(moreButton, $"展开 {date:yyyy年M月d日} 的全部 {dayEvents.Count} 项日程");
            AutomationProperties.SetAutomationId(moreButton, $"Calendar.Overflow.{date:yyyy-MM-dd}");
            moreButton.Click += MoreEventsButton_Click;
            cellContent.Children.Add(moreButton);
        }

        return new Border
        {
            BorderBrush = CalendarGridBorderBrush(),
            BorderThickness = new Thickness(0, 0, 0, 0.5),
            CornerRadius = new CornerRadius(0),
            Background = inCurrentMonth ? TransparentBrush() : MutedCellBrush(),
            Child = cellContent,
        };
    }

    private FrameworkElement CreateDayEventVisual(UnifiedCalendarEvent item, bool compact)
    {
        var eventColor = ResolveEventColor(item);
        var tooltip = EventTooltip(item);
        if (item.AllDay)
        {
            var fill = EventContainerColor(eventColor);
            var label = ThemeBrushes.Text(new TextBlock
            {
                Text = $"全天 · {EventTitle(item)}",
                Foreground = new SolidColorBrush(ContrastTextColor(fill)),
                TextTrimming = TextTrimming.CharacterEllipsis,
                TextWrapping = TextWrapping.NoWrap,
                VerticalAlignment = VerticalAlignment.Center,
            }, "HingeM3CaptionStyle");
            var chip = new Border
            {
                Background = new SolidColorBrush(fill),
                CornerRadius = new CornerRadius(5),
                Padding = new Thickness(5, 0, 4, 0),
                MinHeight = 18,
                Child = label,
            };
            ToolTipService.SetToolTip(chip, tooltip);
            return chip;
        }

        var row = new Grid { ColumnSpacing = 5, MinHeight = 18 };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(8) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.Children.Add(new Border
        {
            Width = 6,
            Height = 6,
            CornerRadius = new CornerRadius(3),
            Background = new SolidColorBrush(eventColor),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        });
        var eventText = ThemeBrushes.Text(new TextBlock
        {
            Text = CellEventText(item, compact),
            TextTrimming = TextTrimming.CharacterEllipsis,
            TextWrapping = TextWrapping.NoWrap,
            Foreground = PrimaryTextBrush(),
            VerticalAlignment = VerticalAlignment.Center,
        }, "HingeM3CaptionStyle");
        Grid.SetColumn(eventText, 1);
        row.Children.Add(eventText);
        ToolTipService.SetToolTip(row, tooltip);
        return row;
    }

    private Border CreateSpanEventBar(WeekSpanSegment segment)
    {
        var eventColor = ResolveEventColor(segment.Event);
        var fill = EventContainerColor(eventColor);
        var label = segment.StartsHere
            ? segment.Event.AllDay ? $"全天 · {EventTitle(segment.Event)}" : EventTitle(segment.Event)
            : string.Empty;

        var bar = new Border
        {
            Height = SpanLaneHeight - 1,
            Margin = new Thickness(segment.StartsHere ? 4 : 0, SpanLaneTop + segment.Lane * SpanLaneHeight,
                segment.EndsHere ? 4 : 0, 0),
            Padding = new Thickness(6, 0, 6, 0),
            Background = new SolidColorBrush(fill),
            CornerRadius = new CornerRadius(
                segment.StartsHere ? 6 : 0,
                segment.EndsHere ? 6 : 0,
                segment.EndsHere ? 6 : 0,
                segment.StartsHere ? 6 : 0),
            VerticalAlignment = VerticalAlignment.Top,
            IsHitTestVisible = false,
            Child = ThemeBrushes.Text(new TextBlock
            {
                Text = label,
                Foreground = new SolidColorBrush(ContrastTextColor(fill)),
                TextTrimming = TextTrimming.CharacterEllipsis,
                TextWrapping = TextWrapping.NoWrap,
                VerticalAlignment = VerticalAlignment.Center,
            }, "HingeM3CaptionStyle"),
        };
        ToolTipService.SetToolTip(bar, EventTooltip(segment.Event));
        return bar;
    }

    private void MoreEventsButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button button || button.Tag is not DateTime date ||
            !_eventsByDate.TryGetValue(date.Date, out var events)) return;

        var list = new StackPanel { Spacing = 0 };
        foreach (var item in events)
            list.Children.Add(CreateEventDetailsRow(item));

        var content = new StackPanel
        {
            Spacing = 8,
            MinWidth = 280,
            MaxWidth = 420,
            Children =
            {
                ThemeBrushes.Text(new TextBlock
                {
                    Text = $"{date:yyyy年M月d日} · {events.Count} 项日程",
                    Style = (Style)Application.Current.Resources["HingeM3TitleMediumStyle"],
                    Foreground = PrimaryTextBrush(),
                }),
                new ScrollViewer
                {
                    Content = list,
                    MaxHeight = 420,
                    HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
                    VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                },
            },
        };
        new Flyout { Content = content }.ShowAt(button);
    }

    /// <summary>
    /// Keep the primary agenda row focused on what the user actually reads:
    /// title, time, location, and optional short note. Source details live in tooltip & click dialog.
    /// </summary>
    private FrameworkElement CreateEventDetailsRow(UnifiedCalendarEvent item)
    {
        var eventColor = ResolveEventColor(item);
        var heading = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        if (item.AllDay)
        {
            var fill = EventContainerColor(eventColor);
            heading.Children.Add(new Border
            {
                Background = new SolidColorBrush(fill),
                CornerRadius = new CornerRadius(4),
                Padding = new Thickness(6, 1, 6, 1),
                Child = ThemeBrushes.Text(new TextBlock
                {
                    Text = "全天",
                    Foreground = new SolidColorBrush(ContrastTextColor(fill)),
                }, "HingeM3CaptionStyle"),
            });
        }
        heading.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = EventTitle(item),
            Foreground = PrimaryTextBrush(),
            TextWrapping = TextWrapping.Wrap,
        }, "HingeM3RowTitleStyle"));

        if (item.PossibleDuplicate || !string.IsNullOrWhiteSpace(item.ConflictNote))
        {
            heading.Children.Add(new Border
            {
                Background = new SolidColorBrush(ThemeBrushes.Color(RootGrid, "HingeM3TertiaryContainerBrush")),
                CornerRadius = new CornerRadius(4),
                Padding = new Thickness(6, 1, 6, 1),
                Child = ThemeBrushes.Text(new TextBlock
                {
                    Text = !string.IsNullOrWhiteSpace(item.ConflictNote) ? "有差异" : "疑似重复",
                    Foreground = new SolidColorBrush(ThemeBrushes.Color(RootGrid, "HingeM3OnTertiaryContainerBrush")),
                }, "HingeM3CaptionStyle"),
            });
        }

        var metadata = new List<string>();
        if (!item.AllDay) metadata.Add(FormatTime(item.Start, item.End));
        if (!string.IsNullOrWhiteSpace(item.Location)) metadata.Add(item.Location.Trim());
        if (!string.IsNullOrWhiteSpace(item.EventType) && item.EventType.Trim() != "个人")
            metadata.Add(item.EventType.Trim());

        var body = new StackPanel { Spacing = 3 };
        body.Children.Add(heading);
        if (metadata.Count > 0)
        {
            body.Children.Add(ThemeBrushes.Text(new TextBlock
            {
                Text = string.Join(" · ", metadata),
                Foreground = SecondaryTextBrush(),
                TextWrapping = TextWrapping.Wrap,
            }, "HingeM3SupportingStyle"));
        }
        if (!string.IsNullOrWhiteSpace(item.Description))
        {
            body.Children.Add(ThemeBrushes.Text(new TextBlock
            {
                Text = item.Description.Trim(),
                Foreground = SecondaryTextBrush(),
                MaxLines = 2,
                TextTrimming = TextTrimming.CharacterEllipsis,
                TextWrapping = TextWrapping.Wrap,
            }, "HingeM3CaptionStyle"));
        }

        var row = new Grid { ColumnSpacing = 12 };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(4) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.Children.Add(new Border
        {
            Width = 4,
            CornerRadius = new CornerRadius(2),
            Background = new SolidColorBrush(eventColor),
            VerticalAlignment = VerticalAlignment.Stretch,
        });
        Grid.SetColumn(body, 1);
        row.Children.Add(body);

        var wrapper = new Border
        {
            BorderBrush = CalendarGridBorderBrush(),
            BorderThickness = new Thickness(0, 0, 0, 0.5),
            Padding = new Thickness(8, 10, 8, 10),
            Child = row,
        };
        ToolTipService.SetToolTip(wrapper, EventTooltip(item));
        return wrapper;
    }

    private void RenderSelectedDay()
    {
        SelectedDateText.Text = $"{_selectedDate:yyyy年M月d日} · 日程";
        EventsList.Items.Clear();
        if (!_eventsByDate.TryGetValue(_selectedDate.Date, out var events) || events.Count == 0)
        {
            EventsList.Items.Add(new ListViewItem
            {
                IsHitTestVisible = false,
                Content = ThemeBrushes.Text(new TextBlock
                {
                    Text = "当天没有日程。",
                    Padding = new Thickness(4, 16, 4, 16),
                    Foreground = SecondaryTextBrush(),
                }),
            });
            return;
        }

        foreach (var item in events)
        {
            var row = new ListViewItem
            {
                Tag = item,
                Content = CreateEventDetailsRow(item),
                Padding = new Thickness(0),
                Background = TransparentBrush(),
            };
            AutomationProperties.SetName(row, EventTooltip(item));
            EventsList.Items.Add(row);
        }
    }

    private async void EventsList_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is not UnifiedCalendarEvent direct)
        {
            var item = EventsList.Items
                .OfType<ListViewItem>()
                .FirstOrDefault(lvi => ReferenceEquals(lvi.Content, e.ClickedItem))?.Tag as UnifiedCalendarEvent;
            if (item == null) return;
            await ShowEventDetailsDialogAsync(item);
            return;
        }
        await ShowEventDetailsDialogAsync(direct);
    }

    private async Task ShowEventDetailsDialogAsync(UnifiedCalendarEvent item)
    {
        var panel = new StackPanel { Spacing = 8, MinWidth = 340, MaxWidth = 440 };
        var (startDate, endDate) = GetEventDateRange(item);
        var timeLine = item.AllDay
            ? startDate == endDate ? $"{startDate:yyyy年M月d日} · 全天" : $"{startDate:yyyy年M月d日} – {endDate:yyyy年M月d日} · 全天"
            : $"{startDate:yyyy年M月d日} · {FormatTime(item.Start, item.End)}";

        panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = timeLine, TextWrapping = TextWrapping.Wrap }, "HingeM3RowTitleStyle"));
        if (!string.IsNullOrWhiteSpace(item.RecurrenceRule))
            panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = $"重复：{QiliIcal.DescribeRRule(item.RecurrenceRule)}", TextWrapping = TextWrapping.Wrap }, "HingeM3SupportingStyle"));
        if (item.ReminderMinutes.Count > 0)
            panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = $"提醒：{string.Join("、", item.ReminderMinutes.Select(m => QiliIcal.DescribeReminder(m)))}", TextWrapping = TextWrapping.Wrap }, "HingeM3SupportingStyle"));
        if (!string.IsNullOrWhiteSpace(item.Location))
            panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = $"地点：{item.Location.Trim()}", TextWrapping = TextWrapping.Wrap }, "HingeM3SupportingStyle"));
        if (!string.IsNullOrWhiteSpace(item.Description))
            panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = item.Description.Trim(), TextWrapping = TextWrapping.Wrap }, "HingeM3SupportingStyle"));

        var sourceLabels = item.MergedSources.Count > 0
            ? string.Join("、", item.MergedSources)
            : CalendarSourceKinds.DisplayLabel(item.SourceKind, item.CalendarName);
        var footer = $"来源：{sourceLabels}" + (item.ReadOnly ? "（只读）" : string.Empty);
        if (item.PendingSync) footer += " · 待同步";
        if (!string.IsNullOrWhiteSpace(item.EventType)) footer += $" · {item.EventType.Trim()}";
        panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = footer, TextWrapping = TextWrapping.Wrap, Foreground = MutedTextBrush() }, "HingeM3CaptionStyle"));

        if (item.PossibleDuplicate)
            panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = "提示：存在同名且时间相近（≤15 分钟）的另一条日程，未自动合并。", TextWrapping = TextWrapping.Wrap }, "HingeM3CaptionStyle"));
        if (!string.IsNullOrWhiteSpace(item.ConflictNote))
            panel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = $"提示：{item.ConflictNote}", TextWrapping = TextWrapping.Wrap }, "HingeM3CaptionStyle"));

        var canEditQili = item.SourceKind == CalendarSourceKinds.QiliPersonal && !item.ReadOnly && !string.IsNullOrWhiteSpace(item.Uid);
        var dialog = new ContentDialog
        {
            XamlRoot = RootGrid.XamlRoot,
            Title = EventTitle(item),
            Content = new ScrollViewer { Content = panel, MaxHeight = 420 },
            PrimaryButtonText = canEditQili ? "编辑" : null,
            SecondaryButtonText = canEditQili ? "删除" : null,
            CloseButtonText = "关闭",
            DefaultButton = canEditQili ? ContentDialogButton.Primary : ContentDialogButton.Close,
        };
        var choice = await MainWindow.ShowM3ContentDialogAsync(dialog);
        if (choice == ContentDialogResult.Primary && canEditQili)
        {
            await ShowEventEditorDialogAsync(item);
        }
        else if (choice == ContentDialogResult.Secondary && canEditQili)
        {
            var note = !string.IsNullOrWhiteSpace(item.RecurrenceRule)
                ? $"「{EventTitle(item)}」是重复日程，删除将移除整个重复系列。"
                : $"确认从栖历删除「{EventTitle(item)}」？";
            if (!await MainWindow.ConfirmFileActionAsync(RootGrid.XamlRoot, "删除日程？", note, "删除", destructive: true))
                return;
            try
            {
                var account = await QiliSettingsStore.TryLoadAccountAsync() ?? throw new InvalidOperationException("栖历账号未就绪");
                await _qiliClient.DeleteEventAsync(account, item.DavPath, item.Etag);
                await LoadAsync(_connectionProvider is null ? _connection : _connectionProvider());
            }
            catch (QiliSyncException ex) when (ex.Retryable)
            {
                QiliSettingsStore.EnqueuePending(new QiliPendingMutation(Guid.NewGuid().ToString("N"), "delete", item.Uid, item.DavPath, item.Etag, Error: ex.Message, CreatedAtMs: DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()));
                _qiliEvents.RemoveAll(e => e.Uid == item.Uid);
                ApplyDeduplicationAndRender(QiliSettingsStore.Load(), ["已暂存删除，联网后自动同步。"]);
            }
            catch (Exception ex)
            {
                CalendarSummaryText.Text = $"删除失败：{ex.Message}";
            }
        }
    }

    private static string EventTitle(UnifiedCalendarEvent item) =>
        string.IsNullOrWhiteSpace(item.Title) ? "未命名日程" : item.Title.Trim();

    private static bool IsMultiDayEvent(UnifiedCalendarEvent item)
    {
        var range = GetEventDateRange(item);
        return range.StartDate != range.EndDate;
    }

    private static string CellEventText(UnifiedCalendarEvent item, bool compact)
    {
        var title = EventTitle(item);
        if (item.AllDay) return title;
        return compact ? title : $"{FormatTime(item.Start, item.End)} · {title}";
    }

    private string EventTooltip(UnifiedCalendarEvent item)
    {
        var details = new List<string>
        {
            EventTitle(item),
            item.AllDay ? "全天" : FormatTime(item.Start, item.End),
        };
        if (!string.IsNullOrWhiteSpace(item.Location)) details.Add(item.Location.Trim());
        var sourceLabel = item.MergedSources.Count > 1
            ? string.Join("、", item.MergedSources)
            : item.MergedSources.FirstOrDefault() ?? CalendarSourceKinds.DisplayLabel(item.SourceKind, item.CalendarName);
        details.Add($"来源：{sourceLabel}");
        if (item.PossibleDuplicate) details.Add("疑似重复");
        if (!string.IsNullOrWhiteSpace(item.ConflictNote)) details.Add(item.ConflictNote);
        return string.Join("\n", details);
    }

    private Color ResolveEventColor(UnifiedCalendarEvent item)
    {
        if (item.EventColor is not { } value || value == 0)
            return ThemeBrushes.Color(RootGrid, "HingeM3PrimaryBrush");

        var packed = unchecked((uint)value);
        return Color.FromArgb(
            255,
            (byte)(packed >> 16),
            (byte)(packed >> 8),
            (byte)packed);
    }

    private Color EventContainerColor(Color eventColor) => BlendColor(
        eventColor,
        ThemeBrushes.Color(RootGrid, "HingeM3SurfaceContainerLowBrush"),
        0.16);

    private static Color ContrastTextColor(Color background)
    {
        var luminance = RelativeLuminance(background);
        var blackContrast = (luminance + 0.05) / 0.05;
        var whiteContrast = 1.05 / (luminance + 0.05);
        return blackContrast >= whiteContrast
            ? Color.FromArgb(255, 0, 0, 0)
            : Color.FromArgb(255, 255, 255, 255);
    }

    private static double ContrastRatio(Color left, Color right)
    {
        var first = RelativeLuminance(left);
        var second = RelativeLuminance(right);
        return (Math.Max(first, second) + 0.05) / (Math.Min(first, second) + 0.05);
    }

    private static double RelativeLuminance(Color color)
    {
        static double Linear(byte channel)
        {
            var value = channel / 255d;
            return value <= 0.04045 ? value / 12.92 : Math.Pow((value + 0.055) / 1.055, 2.4);
        }

        return 0.2126 * Linear(color.R) + 0.7152 * Linear(color.G) + 0.0722 * Linear(color.B);
    }

    private static Color BlendColor(Color foreground, Color background, double amount)
    {
        static byte Blend(byte foregroundChannel, byte backgroundChannel, double amount) =>
            (byte)Math.Clamp((int)Math.Round(foregroundChannel * amount + backgroundChannel * (1 - amount)), 0, 255);

        return Color.FromArgb(
            255,
            Blend(foreground.R, background.R, amount),
            Blend(foreground.G, background.G, amount),
            Blend(foreground.B, background.B, amount));
    }

    private void DayButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: DateTime date }) return;
        _selectedDate = date.Date;
        _displayMonth = new DateTime(date.Year, date.Month, 1);
        BuildCalendarGrid();
        RenderSelectedDay();
    }

    private void PreviousMonthButton_Click(object sender, RoutedEventArgs e)
    {
        _displayMonth = _displayMonth.AddMonths(-1);
        BuildCalendarGrid();
    }

    private void NextMonthButton_Click(object sender, RoutedEventArgs e)
    {
        _displayMonth = _displayMonth.AddMonths(1);
        BuildCalendarGrid();
    }

    private void YearPickerButton_Click(object sender, RoutedEventArgs e)
    {
        var flyout = new Flyout { Placement = Microsoft.UI.Xaml.Controls.Primitives.FlyoutPlacementMode.Bottom };
        var grid = new Grid { ColumnSpacing = 6, RowSpacing = 6, Width = 240 };
        for (var c = 0; c < 3; c++)
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        const int startYear = 1970;
        const int endYear = 2100;
        var rowCount = (endYear - startYear + 1 + 2) / 3;
        for (var r = 0; r < rowCount; r++)
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

        for (var y = startYear; y <= endYear; y++)
        {
            var year = y;
            var idx = y - startYear;
            var active = year == _displayMonth.Year;
            var btn = new HandCursorButton
            {
                Content = $"{year}年",
                HorizontalAlignment = HorizontalAlignment.Stretch,
                HorizontalContentAlignment = HorizontalAlignment.Center,
                Padding = new Thickness(4, 8, 4, 8),
                CornerRadius = new CornerRadius(10),
                Style = (Style)Application.Current.Resources[active ? "HingeM3FilledButtonStyle" : "HingeM3TonalButtonStyle"],
            };
            btn.Click += (_, _) =>
            {
                _displayMonth = new DateTime(year, _displayMonth.Month, 1);
                flyout.Hide();
                BuildCalendarGrid();
            };
            Grid.SetRow(btn, idx / 3);
            Grid.SetColumn(btn, idx % 3);
            grid.Children.Add(btn);
        }

        var scroller = new ScrollViewer
        {
            Content = grid,
            MaxHeight = 260,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
        };
        scroller.Loaded += (_, _) =>
        {
            var row = Math.Max(0, (_displayMonth.Year - startYear) / 3 - 2);
            scroller.ChangeView(null, row * 44, null, disableAnimation: true);
        };
        flyout.Content = scroller;
        flyout.ShowAt(YearPickerButton);
    }

    private void MonthPickerButton_Click(object sender, RoutedEventArgs e)
    {
        var flyout = new Flyout { Placement = Microsoft.UI.Xaml.Controls.Primitives.FlyoutPlacementMode.Bottom };
        var grid = new Grid { ColumnSpacing = 6, RowSpacing = 6, Width = 228 };
        for (var c = 0; c < 3; c++)
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        for (var r = 0; r < 4; r++)
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

        for (var m = 1; m <= 12; m++)
        {
            var month = m;
            var active = month == _displayMonth.Month;
            var btn = new HandCursorButton
            {
                Content = $"{month}月",
                HorizontalAlignment = HorizontalAlignment.Stretch,
                HorizontalContentAlignment = HorizontalAlignment.Center,
                Padding = new Thickness(4, 10, 4, 10),
                CornerRadius = new CornerRadius(10),
                Style = (Style)Application.Current.Resources[active ? "HingeM3FilledButtonStyle" : "HingeM3TonalButtonStyle"],
            };
            btn.Click += (_, _) =>
            {
                _displayMonth = new DateTime(_displayMonth.Year, month, 1);
                flyout.Hide();
                BuildCalendarGrid();
            };
            Grid.SetRow(btn, (m - 1) / 3);
            Grid.SetColumn(btn, (m - 1) % 3);
            grid.Children.Add(btn);
        }

        flyout.Content = grid;
        flyout.ShowAt(MonthPickerButton);
    }

    private async void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        await LoadAsync(_connectionProvider is null ? _connection : _connectionProvider());
    }

    private async void SourcesButton_Click(object sender, RoutedEventArgs e)
    {
        var conn = _connectionProvider is null ? _connection : _connectionProvider();
        var changed = await QiliSettingsDialog.ShowAsync(RootGrid.XamlRoot, _sources, () => LoadAsync(conn));
        if (changed)
            await LoadAsync(conn);
    }

    private void TodayButton_Click(object sender, RoutedEventArgs e)
    {
        _selectedDate = DateTime.Now.Date;
        _displayMonth = new DateTime(_selectedDate.Year, _selectedDate.Month, 1);
        BuildCalendarGrid();
        RenderSelectedDay();
    }

    private async void JumpDateButton_Click(object sender, RoutedEventArgs e)
    {
        var picker = new HandCursorCalendarDatePicker
        {
            Header = "日期",
            Date = new DateTimeOffset(_selectedDate),
            PlaceholderText = "选择日期",
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Background = (Brush)Application.Current.Resources["HingeM3SurfaceContainerHighestBrush"],
            BorderBrush = (Brush)Application.Current.Resources["HingeM3OutlineVariantBrush"],
            Foreground = (Brush)Application.Current.Resources["HingeM3OnSurfaceBrush"],
        };
        var dialog = new ContentDialog
        {
            XamlRoot = RootGrid.XamlRoot,
            Title = "跳转到日期",
            Content = picker,
            PrimaryButtonText = "跳转",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
        };
        if (await MainWindow.ShowM3ContentDialogAsync(dialog) != ContentDialogResult.Primary || picker.Date is not { } date) return;

        _selectedDate = date.Date.Date;
        _displayMonth = new DateTime(_selectedDate.Year, _selectedDate.Month, 1);
        BuildCalendarGrid();
        RenderSelectedDay();
    }

    private async void CreateButton_Click(object sender, RoutedEventArgs e) => await ShowEventEditorDialogAsync(null);

    private async Task ShowEventEditorDialogAsync(UnifiedCalendarEvent? editing)
    {
        try
        {
            var isEdit = editing != null;
            var qiliConfigured = QiliSettingsStore.Load().IsConfigured;
            var connection = _connectionProvider is null ? _connection : _connectionProvider();
            var phoneReady = _client != null && connection?.IsSessionReady == true;

            if (!isEdit && !qiliConfigured && !phoneReady)
            {
                await ShowMessageAsync("无法创建日程", "请先连接 Android 手机，或在「来源」中登录栖历。", false);
                return;
            }

            var initialDate = editing != null ? GetEventDateRange(editing).StartDate : _selectedDate;
            var initialEndDate = editing != null ? GetEventDateRange(editing).EndDate : _selectedDate;
            var initialStartTime = editing is { AllDay: false }
                ? DateTimeOffset.FromUnixTimeMilliseconds(editing.Start).ToLocalTime().TimeOfDay
                : new TimeSpan(9, 0, 0);
            var initialEndTime = editing is { AllDay: false, End: > 0 }
                ? DateTimeOffset.FromUnixTimeMilliseconds(editing.End.Value).ToLocalTime().TimeOfDay
                : new TimeSpan(10, 0, 0);

            var titleBox = new TextBox { Header = "标题", PlaceholderText = "例如：项目评审", Text = editing?.Title ?? string.Empty };
            var startDatePicker = new HandCursorCalendarDatePicker
            {
                Header = "开始日期",
                Date = new DateTimeOffset(initialDate),
                HorizontalAlignment = HorizontalAlignment.Stretch,
                Background = (Brush)Application.Current.Resources["HingeM3SurfaceContainerHighestBrush"],
                BorderBrush = (Brush)Application.Current.Resources["HingeM3OutlineVariantBrush"],
                Foreground = (Brush)Application.Current.Resources["HingeM3OnSurfaceBrush"],
            };
            var endDatePicker = new HandCursorCalendarDatePicker
            {
                Header = "结束日期",
                Date = new DateTimeOffset(initialEndDate),
                HorizontalAlignment = HorizontalAlignment.Stretch,
                Background = (Brush)Application.Current.Resources["HingeM3SurfaceContainerHighestBrush"],
                BorderBrush = (Brush)Application.Current.Resources["HingeM3OutlineVariantBrush"],
                Foreground = (Brush)Application.Current.Resources["HingeM3OnSurfaceBrush"],
            };
            var allDayBox = new HandCursorCheckBox { Content = "全天", IsChecked = editing?.AllDay == true };
            var startPicker = new HandCursorTimePicker { Style = (Style)Application.Current.Resources["HingeM3TimePickerStyle"], Header = "开始时间", Time = initialStartTime };
            var endPicker = new HandCursorTimePicker { Style = (Style)Application.Current.Resources["HingeM3TimePickerStyle"], Header = "结束时间", Time = initialEndTime };
            var timePanel = new StackPanel
            {
                Orientation = Orientation.Horizontal, Spacing = 12,
                Children = { startPicker, endPicker },
                Visibility = editing?.AllDay == true ? Visibility.Collapsed : Visibility.Visible,
            };
            allDayBox.Checked += (_, _) => timePanel.Visibility = Visibility.Collapsed;
            allDayBox.Unchecked += (_, _) => timePanel.Visibility = Visibility.Visible;

            var repeatOptions = new (string Rule, string Label)[] { ("", "不重复"), ("FREQ=DAILY", "每天"), ("FREQ=WEEKLY", "每周"), ("FREQ=MONTHLY", "每月"), ("FREQ=YEARLY", "每年") };
            var repeatBox = new ComboBox { Header = "重复", HorizontalAlignment = HorizontalAlignment.Stretch, ItemsSource = repeatOptions.Select(r => r.Label).ToList(), Visibility = qiliConfigured || isEdit ? Visibility.Visible : Visibility.Collapsed };
            var matchRepeat = Array.FindIndex(repeatOptions, r => !string.IsNullOrEmpty(r.Rule) && (editing?.RecurrenceRule ?? "").Contains(r.Rule, StringComparison.OrdinalIgnoreCase));
            repeatBox.SelectedIndex = matchRepeat >= 0 ? matchRepeat : 0;

            var reminderOptions = new (int Min, string Label)[] { (-1, "不提醒"), (0, "准点"), (5, "5 分钟前"), (15, "15 分钟前"), (30, "30 分钟前"), (60, "1 小时前"), (1440, "1 天前") };
            var reminderBox = new ComboBox { Header = "提醒", HorizontalAlignment = HorizontalAlignment.Stretch, ItemsSource = reminderOptions.Select(r => r.Label).ToList(), Visibility = qiliConfigured || isEdit ? Visibility.Visible : Visibility.Collapsed };
            var initRem = editing?.ReminderMinutes.FirstOrDefault(-1) ?? -1;
            var matchRem = Array.FindIndex(reminderOptions, r => r.Min == initRem);
            reminderBox.SelectedIndex = matchRem >= 0 ? matchRem : 0;

            var locationBox = new TextBox { Header = "地点（可选）", PlaceholderText = "输入地点", Text = editing?.Location ?? string.Empty };
            var descriptionBox = new TextBox { Header = "备注（可选）", PlaceholderText = "输入备注", AcceptsReturn = true, MinHeight = 64, Text = editing?.Description ?? string.Empty, Visibility = qiliConfigured || isEdit ? Visibility.Visible : Visibility.Collapsed };

            var saveToQiliCheck = new HandCursorCheckBox
            {
                Content = "保存到栖历 · 个人日历",
                IsChecked = isEdit || qiliConfigured,
                IsEnabled = !isEdit && qiliConfigured && phoneReady,
                Visibility = !isEdit && qiliConfigured ? Visibility.Visible : Visibility.Collapsed,
            };
            saveToQiliCheck.Checked += (_, _) => descriptionBox.Visibility = repeatBox.Visibility = reminderBox.Visibility = Visibility.Visible;
            saveToQiliCheck.Unchecked += (_, _) => descriptionBox.Visibility = repeatBox.Visibility = reminderBox.Visibility = Visibility.Collapsed;

            var content = new StackPanel { Spacing = 12, MinWidth = 360, Children = { titleBox, startDatePicker, endDatePicker, allDayBox, timePanel, repeatBox, reminderBox, locationBox, descriptionBox, saveToQiliCheck } };
            var dialog = new ContentDialog
            {
                XamlRoot = RootGrid.XamlRoot,
                Title = isEdit ? "编辑日程" : "新建日程",
                Content = new ScrollViewer { Content = content, MaxHeight = 520 },
                PrimaryButtonText = isEdit || qiliConfigured ? "保存" : "在手机日历中创建",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Primary,
            };
            if (await MainWindow.ShowM3ContentDialogAsync(dialog) != ContentDialogResult.Primary) return;

            var title = titleBox.Text.Trim();
            if (title.Length == 0) { await ShowMessageAsync("无法保存日程", "日程标题不能为空。", false); return; }

            var sDate = startDatePicker.Date?.Date.Date ?? _selectedDate;
            var eDate = endDatePicker.Date?.Date.Date ?? sDate;
            if (eDate < sDate) eDate = sDate;
            var allDay = allDayBox.IsChecked == true;
            var saveToQili = isEdit || (qiliConfigured && saveToQiliCheck.IsChecked == true);
            var selectedRule = repeatBox.SelectedIndex >= 0 ? repeatOptions[repeatBox.SelectedIndex].Rule : "";
            var selectedRem = reminderBox.SelectedIndex >= 0 && reminderOptions[reminderBox.SelectedIndex].Min >= 0
                ? new List<int> { reminderOptions[reminderBox.SelectedIndex].Min }
                : [];

            if (saveToQili)
            {
                var startMs = allDay
                    ? new DateTimeOffset(DateTime.SpecifyKind(sDate, DateTimeKind.Utc)).ToUnixTimeMilliseconds()
                    : LocalDateTime(sDate, startPicker.Time).ToUnixTimeMilliseconds();
                var endMs = allDay
                    ? new DateTimeOffset(DateTime.SpecifyKind(eDate.AddDays(1), DateTimeKind.Utc)).ToUnixTimeMilliseconds()
                    : LocalDateTime(eDate, endPicker.Time).ToUnixTimeMilliseconds();
                if (endMs <= startMs) endMs = allDay ? startMs + 86_400_000L : startMs + 3_600_000L;

                var uid = editing?.Uid ?? $"{Guid.NewGuid()}@hinge";
                var loc = locationBox.Text.Trim();
                var desc = descriptionBox.Text.Trim();
                try
                {
                    var account = await QiliSettingsStore.TryLoadAccountAsync() ?? throw new InvalidOperationException("栖历账号未就绪，请重新登录。");
                    string? prevIcs = null;
                    var path = editing?.DavPath;
                    var etag = editing?.Etag;
                    if (isEdit && !string.IsNullOrEmpty(path))
                    {
                        try
                        {
                            var latest = await _qiliClient.GetEventAsync(account, path);
                            prevIcs = latest.Ics;
                            if (!string.IsNullOrEmpty(latest.Etag)) etag = latest.Etag;
                        }
                        catch { }
                    }
                    var ics = QiliIcal.BuildSimpleEvent(uid, title, startMs, endMs, allDay, loc, desc, previousIcs: prevIcs, rrule: selectedRule, reminderMinutes: selectedRem);
                    await _qiliClient.PutEventAsync(account, isEdit ? path : null, isEdit ? etag : null, uid, ics);
                    await LoadAsync(connection);
                }
                catch (QiliSyncException ex) when (ex.Retryable)
                {
                    var ics = QiliIcal.BuildSimpleEvent(uid, title, startMs, endMs, allDay, loc, desc, rrule: selectedRule, reminderMinutes: selectedRem);
                    QiliSettingsStore.EnqueuePending(new QiliPendingMutation(Guid.NewGuid().ToString("N"), isEdit ? "update" : "create", uid, editing?.DavPath ?? "", editing?.Etag ?? "", ics, title, startMs, endMs, allDay, loc, desc, selectedRule, selectedRem, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), ex.Message));
                    CalendarSummaryText.Text = "已暂存，联网后自动同步。";
                    await LoadAsync(connection);
                }
                catch (Exception exception)
                {
                    CalendarSummaryText.Text = $"保存失败：{exception.Message}";
                }
                return;
            }

            if (!phoneReady) { await ShowMessageAsync("无法创建日程", "请先在首页连接 Android 手机。", false); return; }
            var start = allDay ? LocalDateTime(sDate, TimeSpan.Zero) : LocalDateTime(sDate, startPicker.Time);
            var end = allDay ? LocalDateTime(eDate.AddDays(1), TimeSpan.Zero) : LocalDateTime(eDate, endPicker.Time);
            if (end <= start) end = start.AddHours(1);
            try
            {
                var opened = await _client!.OpenCalendarCreateAsync(connection!, title, start.ToUnixTimeMilliseconds(), end.ToUnixTimeMilliseconds(), allDay, locationBox.Text.Trim());
                CalendarSummaryText.Text = opened ? "已在手机日历中打开新建页面。" : "手机没有可用的日历应用。";
            }
            catch (Exception exception)
            {
                CalendarSummaryText.Text = $"打开新建日程失败：{exception.Message}";
            }
        }
        catch (Exception exception)
        {
            CalendarSummaryText.Text = $"无法打开新建日程：{exception.Message}";
        }
    }

    private async Task ShowMessageAsync(string title, string message, bool primary)
    {
        var dialog = new ContentDialog
        {
            XamlRoot = RootGrid.XamlRoot,
            Title = title,
            Content = message,
            CloseButtonText = "知道了",
            DefaultButton = primary ? ContentDialogButton.Primary : ContentDialogButton.Close,
        };
        await MainWindow.ShowM3ContentDialogAsync(dialog);
    }

    private static DateTimeOffset LocalDateTime(DateTime date, TimeSpan time)
    {
        var local = DateTime.SpecifyKind(date.Date.Add(time), DateTimeKind.Local);
        return new DateTimeOffset(local);
    }

    private static string FormatTime(long start, long? end)
    {
        var startTime = DateTimeOffset.FromUnixTimeMilliseconds(start).ToLocalTime();
        if (end is not { } endValue || endValue <= start) return startTime.ToString("HH:mm");
        var endTime = DateTimeOffset.FromUnixTimeMilliseconds(endValue).ToLocalTime();
        return $"{startTime:HH:mm}–{endTime:HH:mm}";
    }

    private Brush PrimaryTextBrush() => ThemeBrushes.Primary(RootGrid);
    private Brush SecondaryTextBrush() => ThemeBrushes.Secondary(RootGrid);
    private Brush MutedTextBrush() => ThemeBrushes.Muted(RootGrid);
    private Brush AccentBrush() => ThemeBrushes.Accent(RootGrid);
    private Brush AccentOnBrush() => ThemeBrushes.OnAccent(RootGrid);
    private Brush CalendarGridBorderBrush() => new SolidColorBrush(
        ThemeBrushes.Color(RootGrid, "HingeM3OutlineVariantBrush")) { Opacity = 0.22 };
    private Brush MutedCellBrush() => ThemeBrushes.MutedSurface(RootGrid);
    private static Brush TransparentBrush() => new SolidColorBrush(Colors.Transparent);

    private void ConfigureDayButtonVisuals(Button button, Border dayIndicator, bool emphasized)
    {
        var normalBackground = TransparentBrush();
        var pointerOverBackground = new SolidColorBrush(ThemeBrushes.Color(RootGrid, "HingeM3OnSurfaceBrush")) { Opacity = 0.06 };
        var pressedBackground = new SolidColorBrush(ThemeBrushes.Color(RootGrid, "HingeM3PrimaryBrush")) { Opacity = 0.12 };
        var foreground = PrimaryTextBrush();
        var focusBorder = AccentBrush();
        button.UseSystemFocusVisuals = true;
        button.FocusVisualPrimaryBrush = focusBorder;
        button.FocusVisualSecondaryBrush = new SolidColorBrush(ThemeBrushes.Color(RootGrid, "HingeM3SurfaceBrush"));

        if (!emphasized)
        {
            button.PointerEntered += (_, _) => dayIndicator.Background = pointerOverBackground;
            button.PointerExited += (_, _) => dayIndicator.Background = normalBackground;
            button.PointerPressed += (_, _) => dayIndicator.Background = pressedBackground;
            button.PointerReleased += (_, _) => dayIndicator.Background =
                button.IsPointerOver ? pointerOverBackground : normalBackground;
            button.PointerCanceled += (_, _) => dayIndicator.Background = normalBackground;
        }
        button.Resources["ButtonBackground"] = normalBackground;
        button.Resources["ButtonBackgroundPointerOver"] = normalBackground;
        button.Resources["ButtonBackgroundPressed"] = normalBackground;
        button.Resources["ButtonBackgroundFocused"] = normalBackground;
        button.Resources["ButtonBorderBrush"] = TransparentBrush();
        button.Resources["ButtonBorderBrushPointerOver"] = TransparentBrush();
        button.Resources["ButtonBorderBrushPressed"] = TransparentBrush();
        button.Resources["ButtonBorderBrushFocused"] = focusBorder;
        button.Resources["ButtonBorderThicknessFocused"] = new Thickness(1.5);
        button.Foreground = foreground;
        button.Resources["ButtonForeground"] = foreground;
        button.Resources["ButtonForegroundPointerOver"] = foreground;
        button.Resources["ButtonForegroundPressed"] = foreground;
        button.Resources["ButtonForegroundFocused"] = foreground;
    }
}
