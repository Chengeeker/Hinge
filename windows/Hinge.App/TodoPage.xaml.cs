using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Hinge.App;

public sealed partial class TodoPage : Page
{
    private readonly WorkspaceItems<RemoteWorkspaceTask> _tasks;
    private readonly DispatcherTimer _dayCheck = new() { Interval = TimeSpan.FromMinutes(1) };
    private DateTime _today;
    private WorkspaceTaskFilter CurrentFilter => (WorkspaceTaskFilter)Math.Max(Filter.SelectedIndex, 0);

    public TodoPage()
    {
        InitializeComponent();
        _tasks = new("待办", TasksList, NewTaskButton, StatusInfoBar,
            (client, connection) => client.LoadTasksAsync(connection),
            (client, connection, task, expected) => client.SaveTaskAsync(connection, task, expected), Display);
        RefreshButton.Click += async (_, _) => await _tasks.RefreshAsync();
        Search.TextChanged += (_, _) => Render();
        Filter.SelectionChanged += (_, _) => Render();
        Filter.DropDownClosed += (_, _) => DispatcherQueue.TryEnqueue(Render);
        _dayCheck.Tick += (_, _) => { if (_today != DateTime.Today) Render(); };
        Loaded += (_, _) => _dayCheck.Start();
        Unloaded += (_, _) => _dayCheck.Stop();
    }

    public void Configure(WorkspaceRemoteClient client, Func<SessionConnection?> connectionProvider) =>
        _tasks.Configure(client, connectionProvider);

    public Task LoadAsync(SessionConnection? connection) => _tasks.LoadAsync(connection);

    private void Display(IReadOnlyList<RemoteWorkspaceTask>? tasks, bool switched)
    {
        if (switched)
        {
            Search.Text = "";
            Filter.SelectedIndex = 0;
        }
        Filters.Visibility = tasks == null ? Visibility.Collapsed : Visibility.Visible;
        if (tasks == null)
        {
            TasksList.ItemsSource = null;
            Summary.Text = Empty.Text = "";
            return;
        }
        Render();
    }

    private void Render()
    {
        if (Filter.IsDropDownOpen || _tasks.Rows is not { } tasks) return;
        _today = DateTime.Today;
        var rows = new List<object>();
        var count = 0;
        foreach (var group in WorkspaceOrganizer.Tasks(tasks, CurrentFilter, Search.Text, _today))
        {
            var label = group.Key switch
            {
                WorkspaceTaskGroup.Overdue => "已逾期",
                WorkspaceTaskGroup.Today => "今天",
                WorkspaceTaskGroup.Later => "以后",
                WorkspaceTaskGroup.Completed => "已完成",
                _ => "无日期"
            };
            count += group.Count();
            rows.Add(new WorkspaceHeading($"{label}  {group.Count()}", group.Key == WorkspaceTaskGroup.Overdue));
            rows.AddRange(group);
        }
        TasksList.ItemsSource = rows;
        var due = tasks.Count(task => WorkspaceOrganizer.Group(task, _today) == WorkspaceTaskGroup.Overdue);
        Summary.Text = Search.Text.Trim().Length > 0 ? $"找到 {count} 项待办" :
            $"{tasks.Count(task => !task.Completed)} 项未完成  ·  {due} 项已逾期  ·  {tasks.Count(task => task.Completed)} 项已完成";
        Empty.Text = tasks.Count == 0 ? "新建待办，安排日期或拆分步骤。" :
            count != 0 ? "" : Search.Text.Trim().Length > 0 ? "没有符合条件的待办，试试其他关键词。" :
            CurrentFilter switch
            {
                WorkspaceTaskFilter.Today => "今天没有到期的待办。",
                WorkspaceTaskFilter.Important => "没有标记为重要的待办。",
                WorkspaceTaskFilter.Completed => "勾选完成的待办会显示在这里。",
                _ => "待办都已完成。"
            };
    }

    private void RowChanging(ListViewBase sender, ContainerContentChangingEventArgs args) =>
        WorkspaceControls.Populate(args, item => BuildTaskRow((RemoteWorkspaceTask)item));

    private Grid BuildTaskRow(RemoteWorkspaceTask task)
    {
        var target = _tasks.Connection!;
        var title = string.IsNullOrWhiteSpace(task.Title) ? "未命名待办" : task.Title;
        Task Change(RemoteWorkspaceTask updated) => _tasks.ChangeAsync(target, (client, connection) =>
            client.SaveTaskAsync(connection, updated with { UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() }, task.UpdatedAt));

        var check = new HandCursorCheckBox { IsChecked = task.Completed, VerticalAlignment = VerticalAlignment.Center, MinWidth = 36 };
        AutomationProperties.SetName(check, title);
        AutomationProperties.SetAutomationId(check, $"Todo.Complete.{task.Id}");
        check.Click += async (_, _) => await Change(task with { Completed = check.IsChecked == true });

        var star = WorkspaceControls.Icon(task.Important ? Symbol.Favorite : Symbol.UnFavorite,
            task.Important ? "取消重要标记" : "标记为重要", $"Todo.Important.{task.Id}",
            async (_, _) => await Change(task with { Important = !task.Important }));
        var delete = WorkspaceControls.Icon(Symbol.Delete, "删除待办", $"Todo.Delete.{task.Id}", async (_, _) =>
        {
            if (await MainWindow.ConfirmFileActionAsync(RootGrid.XamlRoot, "删除待办？",
                $"将从手机删除“{title}”。此操作无法撤销。", "删除", destructive: true))
                await _tasks.ChangeAsync(target, (client, connection) => client.DeleteTaskAsync(connection, task.Id, task.UpdatedAt));
        });
        var caption = new[]
        {
            WorkspaceOrganizer.LocalTime(task.DueAt) is { } due ? $"{due:yyyy/M/d} 截止" : "",
            task.Important ? "重要" : "",
            WorkspaceControls.Progress(task.Steps, true)
        };
        var row = WorkspaceControls.Row(title, task.Details, string.Join("  ·  ", caption.Where(value => value.Length > 0)), star, delete, check);
        AutomationProperties.SetAutomationId(row, $"Todo.Edit.{task.Id}");
        return row;
    }

    private async void NewTaskButton_Click(object sender, RoutedEventArgs e) => await EditTaskAsync(null);

    private async void TasksList_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is RemoteWorkspaceTask task) await EditTaskAsync(task);
    }

    private async Task EditTaskAsync(RemoteWorkspaceTask? existing)
    {
        var task = existing ?? new RemoteWorkspaceTask
        {
            Important = CurrentFilter == WorkspaceTaskFilter.Important,
            DueAt = CurrentFilter == WorkspaceTaskFilter.Today ? new DateTimeOffset(DateTime.Today).ToUnixTimeMilliseconds() : null
        };
        var title = new TextBox { Header = "待办内容", Text = task.Title ?? "", PlaceholderText = "例如，整理会议资料" };
        var details = new TextBox
        {
            Header = "备注", Text = task.Details ?? "", PlaceholderText = "补充背景、链接或其他信息",
            AcceptsReturn = true, MinHeight = 76, MaxHeight = 180, TextWrapping = TextWrapping.Wrap,
            VerticalContentAlignment = VerticalAlignment.Top
        };
        var important = new HandCursorCheckBox { Content = "重要", IsChecked = task.Important };
        var completed = new HandCursorCheckBox { Content = "已完成", IsChecked = task.Completed };
        var steps = new WorkspaceSteps(task.Steps);
        var originalDate = WorkspaceOrganizer.LocalTime(task.DueAt);
        var due = new HandCursorCalendarDatePicker
        {
            Date = originalDate,
            PlaceholderText = "无截止日期",
            MinWidth = 152
        };
        AutomationProperties.SetAutomationId(title, "Todo.Editor.Title");
        AutomationProperties.SetAutomationId(details, "Todo.Editor.Details");
        AutomationProperties.SetAutomationId(important, "Todo.Editor.Important");
        AutomationProperties.SetName(due, "截止日期");
        AutomationProperties.SetAutomationId(due, "Todo.Editor.DueDate");

        var dates = new HingeWrapPanel { JustifyLastLine = false, Children = { due } };
        foreach (var (label, offset) in new (string, int?)[] { ("今天", 0), ("明天", 1), ("清除日期", null) })
        {
            var button = new HandCursorButton { Content = label };
            button.Click += (_, _) => due.Date = offset.HasValue ? new DateTimeOffset(DateTime.Today.AddDays(offset.Value)) : null;
            dates.Children.Add(button);
        }
        var panel = new StackPanel
        {
            Spacing = 12,
            Children =
            {
                title,
                new HingeWrapPanel { JustifyLastLine = false, Children = { important, completed } },
                new TextBlock { Text = "截止日期" }, dates, steps.Panel, details
            }
        };
        var saved = await _tasks.EditAsync(RootGrid.XamlRoot, panel, existing, draft =>
        {
            if (string.IsNullOrWhiteSpace(title.Text)) throw new InvalidOperationException("请输入待办内容。");
            return task with
            {
                Id = draft.Id,
                Title = title.Text.Trim() + (draft.IsCopy ? "（副本）" : ""),
                Completed = completed.IsChecked == true,
                Important = important.IsChecked == true,
                Details = details.Text.ReplaceLineEndings("\n"),
                Steps = steps.Text,
                DueAt = due.Date?.Date == originalDate?.Date ? task.DueAt :
                    due.Date is { } value ? new DateTimeOffset(value.Date).ToUnixTimeMilliseconds() : null,
                UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
            };
        });
        if (saved == null) return;
        var today = DateTime.Today;
        var filter = WorkspaceOrganizer.FilterForSavedTask(saved, CurrentFilter, today);
        Filter.SelectedIndex = (int)filter;
        if (!WorkspaceOrganizer.Tasks([saved], filter, Search.Text, today).Any()) Search.Text = "";
        WorkspaceControls.Reveal(TasksList, saved);
    }
}
