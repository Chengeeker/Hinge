using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Hinge.App;

public sealed partial class NotesPage : Page
{
    private readonly WorkspaceItems<RemoteWorkspaceNote> _notes;
    private string[] _books = [];
    private bool _updating;
    private bool _resetBook;
    private string? CurrentBook => Filter.SelectedItem is ComboBoxItem book ? book.Tag as string : null;

    public NotesPage()
    {
        InitializeComponent();
        _notes = new("笔记", NotesList, NewNoteButton, StatusInfoBar,
            (client, connection) => client.LoadNotesAsync(connection),
            (client, connection, note, expected) => client.SaveNoteAsync(connection, note, expected), Display);
        RefreshButton.Click += async (_, _) => await _notes.RefreshAsync();
        Search.TextChanged += (_, _) => Render();
        Filter.SelectionChanged += (_, _) => Render();
        Filter.DropDownClosed += (_, _) => DispatcherQueue.TryEnqueue(() => Display(_notes.Rows, false));
    }

    public void Configure(WorkspaceRemoteClient client, Func<SessionConnection?> connectionProvider) =>
        _notes.Configure(client, connectionProvider);

    public Task LoadAsync(SessionConnection? connection) => _notes.LoadAsync(connection);

    private void Display(IReadOnlyList<RemoteWorkspaceNote>? notes, bool switched)
    {
        _updating = true;
        try
        {
            if (switched)
            {
                Search.Text = "";
                _resetBook = true;
            }
            Filters.Visibility = notes == null ? Visibility.Collapsed : Visibility.Visible;
            if (notes == null)
            {
                Summary.Text = Empty.Text = "";
                NotesList.ItemsSource = null;
                _books = [];
                return;
            }
            // Never replace the selected native ComboBoxItem while the popup owns it.
            if (Filter.IsDropDownOpen) return;
            var books = notes.Select(note => note.Notebook?.Trim() ?? "").Where(name => name.Length > 0)
                .Distinct().Order(StringComparer.Ordinal).ToArray();
            if (_resetBook || Filter.Items.Count == 0 || !_books.SequenceEqual(books))
            {
                var selected = _resetBook ? null : CurrentBook;
                _resetBook = false;
                _books = books;
                Filter.Items.Clear();
                Filter.Items.Add(new ComboBoxItem { Content = "全部笔记本" });
                Filter.Items.Add(new ComboBoxItem { Content = "未分类", Tag = "" });
                foreach (var book in books) Filter.Items.Add(new ComboBoxItem { Content = WorkspaceOrganizer.BookLabel(book), Tag = book });
                var index = Array.IndexOf(books, selected);
                Filter.SelectedIndex = selected == "" ? 1 : index >= 0 ? index + 2 : 0;
            }
        }
        finally { _updating = false; }
        Render();
    }

    private void Render()
    {
        if (_updating || Filter.IsDropDownOpen || _notes.Rows is not { } notes) return;
        var matches = WorkspaceOrganizer.Notes(notes, CurrentBook, Search.Text).ToArray();
        var rows = new List<object>();
        foreach (var group in matches.GroupBy(note => note.Pinned))
        {
            rows.Add(new WorkspaceHeading($"{(group.Key ? "置顶" : "最近编辑")}  {group.Count()}"));
            rows.AddRange(group);
        }
        NotesList.ItemsSource = rows;
        Summary.Text = $"{matches.Length} / {notes.Count} 条笔记  ·  {_books.Length} 个笔记本";
        Empty.Text = notes.Count == 0 ? "新建笔记，记录想法或列一份清单。" :
            matches.Length == 0 ? "没有匹配的笔记，试试其他关键词或笔记本。" : "";
    }

    private void RowChanging(ListViewBase sender, ContainerContentChangingEventArgs args) =>
        WorkspaceControls.Populate(args, item => BuildNoteRow((RemoteWorkspaceNote)item));

    private Grid BuildNoteRow(RemoteWorkspaceNote note)
    {
        var (title, preview) = WorkspaceOrganizer.NoteSummary(note);
        var cleanPreview = string.Join(" ", (preview ?? "").Split('\n').Select(WorkspaceNoteMarkdown.StripForPreview).Where(s => s.Length > 0));
        var tags = WorkspaceNoteMarkdown.ExtractTags(note.Content).Take(3).Select(t => $"#{t}");
        var caption = new[]
        {
            WorkspaceOrganizer.BookLabel(note.Notebook),
            WorkspaceControls.Progress(note.Content, false),
            string.Join(" ", tags),
            WorkspaceOrganizer.LocalTime(note.UpdatedAt)?.ToString("yyyy/M/d HH:mm")
        };
        var target = _notes.Connection!;
        var pin = WorkspaceControls.Icon(note.Pinned ? Symbol.UnPin : Symbol.Pin,
            note.Pinned ? "取消置顶" : "置顶笔记", $"Notes.Pin.{note.Id}", async (_, _) =>
                await _notes.ChangeAsync(target, (client, connection) => client.SaveNoteAsync(connection,
                    note with { Pinned = !note.Pinned, UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() }, note.UpdatedAt)));
        var delete = WorkspaceControls.Icon(Symbol.Delete, "删除笔记", $"Notes.Delete.{note.Id}", async (_, _) =>
        {
            if (await MainWindow.ConfirmFileActionAsync(RootGrid.XamlRoot, "删除笔记？",
                $"将从手机删除“{title}”。此操作无法撤销。", "删除", destructive: true))
                await _notes.ChangeAsync(target, (client, connection) => client.DeleteNoteAsync(connection, note.Id, note.UpdatedAt));
        });
        return WorkspaceControls.Row(title, cleanPreview,
            string.Join("  ·  ", caption.Where(value => !string.IsNullOrEmpty(value))), pin, delete);
    }

    private async void NewNoteButton_Click(object sender, RoutedEventArgs e) => await EditNoteAsync(null);

    private async void NotesList_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is RemoteWorkspaceNote note) await EditNoteAsync(note);
    }

    private async Task EditNoteAsync(RemoteWorkspaceNote? existing)
    {
        var note = existing ?? new RemoteWorkspaceNote { Notebook = CurrentBook ?? "" };
        var title = new TextBox { Header = "标题", Text = note.Title == "未命名笔记" ? "" : note.Title ?? "", PlaceholderText = "可留空，列表显示正文首行" };
        var book = new ComboBox
        {
            Header = "笔记本", IsEditable = true, HorizontalAlignment = HorizontalAlignment.Stretch,
            ItemsSource = _books, Text = note.Notebook ?? "", PlaceholderText = "选择或输入新名称，留空为未分类"
        };
        var pinned = new HandCursorCheckBox { Content = "置顶", IsChecked = note.Pinned };
        AutomationProperties.SetAutomationId(title, "Notes.Editor.Title");
        AutomationProperties.SetAutomationId(book, "Notes.Editor.Notebook");
        AutomationProperties.SetAutomationId(pinned, "Notes.Editor.Pinned");
        var content = new WorkspaceNoteContent(note.Content ?? "", () => title.Text, t => title.Text = t);
        var panel = new StackPanel { Spacing = 12, Children = { title, content.Panel, book, pinned } };
        var saved = await _notes.EditAsync(RootGrid.XamlRoot, panel, existing, draft =>
        {
            var body = content.Text;
            if (string.IsNullOrWhiteSpace(title.Text) && !WorkspaceOrganizer.NoteLines(body).Any())
                throw new InvalidOperationException("请输入标题或正文。");
            var updated = note with
            {
                Id = draft.Id,
                Title = string.IsNullOrWhiteSpace(title.Text) ? "未命名笔记" : title.Text.Trim(),
                Content = body, Notebook = book.Text?.Trim() ?? "", Pinned = pinned.IsChecked == true,
                UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
            };
            return draft.IsCopy ? updated with { Title = WorkspaceOrganizer.NoteSummary(updated).Title + "（副本）" } : updated;
        });
        if (saved == null) return;
        if (CurrentBook != null && CurrentBook != (saved.Notebook?.Trim() ?? "")) Filter.SelectedIndex = 0;
        if (!WorkspaceOrganizer.Notes([saved], null, Search.Text).Any()) Search.Text = "";
        WorkspaceControls.Reveal(NotesList, saved);
    }
}
