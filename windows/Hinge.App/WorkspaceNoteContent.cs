using System.IO;
using System.Text;
using System.Text.RegularExpressions;
using Hinge.Core;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Media;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage.Pickers;
using WinRT.Interop;

namespace Hinge.App;

internal sealed class WorkspaceNoteContent
{
    private readonly TextBox _input = new()
    {
        AcceptsReturn = true,
        PlaceholderText = "写下此刻的想法… 支持 Markdown 与 #标签",
        TextWrapping = TextWrapping.Wrap,
        MinHeight = 240, MaxHeight = 380,
        VerticalContentAlignment = VerticalAlignment.Top
    };
    private readonly HandCursorButton _previewBtn = new();
    private readonly HandCursorButton _formatBtn = new() { Content = "Aa 格式" };
    private readonly HandCursorButton _checkBtn = new() { Content = "清单" };
    private readonly HandCursorButton _bulletBtn = new() { Content = "列表" };
    private readonly HandCursorButton _orderedBtn = new() { Content = "有序" };
    private readonly HandCursorButton _indentBtn = new() { Content = "缩进" };
    private readonly HandCursorButton _outdentBtn = new() { Content = "反缩进" };
    private readonly TextBlock _stats = ThemeBrushes.Text(new TextBlock { VerticalAlignment = VerticalAlignment.Center }, "HingeM3CaptionStyle");
    private readonly ScrollViewer _previewScroll = new() { MaxHeight = 380, Visibility = Visibility.Collapsed };
    private readonly StackPanel _previewPanel = new() { Spacing = 8, Padding = new Thickness(4) };
    private string _source;
    private readonly Func<string>? _titleProvider;
    private readonly Action<string>? _titleSetter;
    internal StackPanel Panel { get; } = new() { Spacing = 8 };

    internal string Text => _input.Text.ReplaceLineEndings("\n") == _source.ReplaceLineEndings("\n")
        ? _source : _input.Text.ReplaceLineEndings("\n");

    internal WorkspaceNoteContent(string text, Func<string>? titleProvider = null, Action<string>? titleSetter = null)
    {
        _source = text;
        _titleProvider = titleProvider;
        _titleSetter = titleSetter;
        _input.Text = text;
        _previewScroll.Content = _previewPanel;
        AutomationProperties.SetAutomationId(_input, "Notes.Editor.Content");
        AutomationProperties.SetName(_input, "笔记正文");

        BuildFormatFlyout();

        var toolbar = new Grid { ColumnSpacing = 6 };
        toolbar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        toolbar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var tools = new HingeWrapPanel
        {
            Spacing = 6,
            LineSpacing = 6,
            JustifyLastLine = false,
            Children = { _formatBtn, _checkBtn, _bulletBtn, _orderedBtn, _outdentBtn, _indentBtn, _stats },
        };
        toolbar.Children.Add(tools);
        Grid.SetColumn(_previewBtn, 1);
        toolbar.Children.Add(_previewBtn);

        Panel.Children.Add(toolbar);
        Panel.Children.Add(_input);
        Panel.Children.Add(_previewScroll);

        _checkBtn.Click += (_, _) => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.ToggleLinePrefix(t, s, l, "- [ ] ", new Regex(@"^[-*+][ \t]+(?:\[[ xX]][ \t]+)?")));
        _bulletBtn.Click += (_, _) => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.ToggleLinePrefix(t, s, l, "- ", new Regex(@"^[-*+][ \t]+(?:\[[ xX]][ \t]+)?")));
        _orderedBtn.Click += (_, _) => ApplyTransform(WorkspaceNoteMarkdown.ToggleOrderedList);
        _indentBtn.Click += (_, _) => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.IndentLines(t, s, l, outdent: false));
        _outdentBtn.Click += (_, _) => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.IndentLines(t, s, l, outdent: true));
        _previewBtn.Click += (_, _) => TogglePreview();
        _input.TextChanged += (_, _) => UpdateBar();
        UpdateBar();
    }

    private void BuildFormatFlyout()
    {
        var menu = new MenuFlyout();
        void AddItem(string label, Action onClick)
        {
            var item = new MenuFlyoutItem { Text = label };
            item.Click += (_, _) => onClick();
            menu.Items.Add(item);
        }
        var headingRx = new Regex(@"^#{1,3}[ \t]+");
        AddItem("H1 大标题", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.ToggleLinePrefix(t, s, l, "# ", headingRx)));
        AddItem("H2 副标题", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.ToggleLinePrefix(t, s, l, "## ", headingRx)));
        AddItem("H3 小标题", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.ToggleLinePrefix(t, s, l, "### ", headingRx)));
        menu.Items.Add(new MenuFlyoutSeparator());
        AddItem("粗体 (**…**)", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.WrapSelection(t, s, l, "**", "**", "加粗文字")));
        AddItem("斜体 (*…*)", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.WrapSelection(t, s, l, "*", "*", "斜体文字")));
        AddItem("删除线 (~~…~~)", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.WrapSelection(t, s, l, "~~", "~~", "删除文字")));
        AddItem("高亮 (==…==)", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.WrapSelection(t, s, l, "==", "==", "重点")));
        AddItem("行内代码 (`…`)", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.WrapSelection(t, s, l, "`", "`", "code")));
        menu.Items.Add(new MenuFlyoutSeparator());
        AddItem("引用块 (> )", () => ApplyTransform((t, s, l) => WorkspaceNoteMarkdown.ToggleLinePrefix(t, s, l, "> ")));
        AddItem("代码块 (```)", () => ApplyInsert("```\n\n```", 4));
        AddItem("分割线 (---)", () => ApplyInsert("\n---\n"));
        AddItem("链接 ([文字](url))", () => ApplyInsert("[显示文字](https://)", 1));
        AddItem("插入时间戳", () => ApplyInsert(DateTime.Now.ToString("yyyy-MM-dd HH:mm")));
        menu.Items.Add(new MenuFlyoutSeparator());
        var tplSub = new MenuFlyoutSubItem { Text = "插入模板" };
        foreach (var tpl in WorkspaceNoteMarkdown.Templates)
        {
            var mi = new MenuFlyoutItem { Text = $"{tpl.Title}（{tpl.Label}）" };
            mi.Click += (_, _) =>
            {
                if (_titleProvider != null && _titleSetter != null && string.IsNullOrWhiteSpace(_titleProvider()))
                    _titleSetter(tpl.Title);
                var current = _input.Text.ReplaceLineEndings("\n");
                _input.Text = string.IsNullOrWhiteSpace(current) ? tpl.Body : current + "\n\n" + tpl.Body;
                _input.Focus(FocusState.Programmatic);
                _input.Select(_input.Text.Length, 0);
            };
            tplSub.Items.Add(mi);
        }
        menu.Items.Add(tplSub);
        AddItem("复制全文", () =>
        {
            var dp = new DataPackage();
            var title = _titleProvider?.Invoke()?.Trim() ?? "";
            dp.SetText(title.Length > 0 ? $"{title}\n\n{Text}" : Text);
            Clipboard.SetContent(dp);
        });
        AddItem("导出 .md", async () =>
        {
            try
            {
                var name = (_titleProvider?.Invoke()?.Trim() ?? "note");
                if (name.Length == 0) name = "note";
                foreach (var c in Path.GetInvalidFileNameChars()) name = name.Replace(c, '_');
                var picker = new FileSavePicker { SuggestedFileName = name, FileTypeChoices = { { "Markdown", new[] { ".md" } } } };
                var hwnd = (Application.Current as App)?.MainWindow is { } win ? WindowNative.GetWindowHandle(win) : IntPtr.Zero;
                InitializeWithWindow.Initialize(picker, hwnd);
                var file = await picker.PickSaveFileAsync();
                if (file == null) return;
                var title = _titleProvider?.Invoke()?.Trim() ?? "";
                var md = title.Length > 0 ? $"# {title}\n\n{Text}" : Text;
                await File.WriteAllTextAsync(file.Path, md, Encoding.UTF8);
            }
            catch { }
        });
        _formatBtn.Flyout = menu;
    }

    private void ApplyTransform(Func<string, int, int, (string Text, int SelStart, int SelLength)> fn)
    {
        var raw = _input.Text.ReplaceLineEndings("\n");
        var (next, start, len) = fn(raw, _input.SelectionStart, _input.SelectionLength);
        _input.Text = next;
        _input.Focus(FocusState.Programmatic);
        _input.Select(Math.Clamp(start, 0, _input.Text.Length), Math.Clamp(len, 0, Math.Max(0, _input.Text.Length - Math.Clamp(start, 0, _input.Text.Length))));
    }

    private void ApplyInsert(string snippet, int? caretOffset = null)
    {
        var raw = _input.Text.ReplaceLineEndings("\n");
        var start = Math.Clamp(_input.SelectionStart, 0, raw.Length);
        var len = Math.Clamp(_input.SelectionLength, 0, raw.Length - start);
        _input.Text = raw.Remove(start, len).Insert(start, snippet);
        _input.Focus(FocusState.Programmatic);
        var pos = caretOffset.HasValue ? start + caretOffset.Value : start + snippet.Length;
        _input.Select(Math.Clamp(pos, 0, _input.Text.Length), 0);
    }

    private void UpdateBar()
    {
        var previewOpen = _previewScroll.Visibility == Visibility.Visible;
        _previewBtn.Content = previewOpen ? "编辑" : "预览";
        _formatBtn.Visibility = _checkBtn.Visibility = _bulletBtn.Visibility = _orderedBtn.Visibility =
            _indentBtn.Visibility = _outdentBtn.Visibility = previewOpen ? Visibility.Collapsed : Visibility.Visible;
        var len = _input.Text.Replace("\r", "").Length;
        var progress = WorkspaceControls.Progress(_input.Text, false);
        _stats.Text = progress.Length > 0 ? $"{len} 字 · {progress}" : $"{len} 字";
    }

    private void TogglePreview()
    {
        var opening = _previewScroll.Visibility != Visibility.Visible;
        _previewScroll.Visibility = opening ? Visibility.Visible : Visibility.Collapsed;
        _input.Visibility = opening ? Visibility.Collapsed : Visibility.Visible;
        if (opening)
        {
            _source = Text;
            RenderPreview();
        }
        UpdateBar();
    }

    private void RenderPreview()
    {
        _previewPanel.Children.Clear();
        var blocks = WorkspaceNoteMarkdown.ParseBlocks(_source);
        if (blocks.Count == 0)
        {
            _previewPanel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = "暂无正文" }, "HingeM3SupportingStyle"));
            return;
        }
        var checks = blocks.Where(b => b.Kind == NoteBlockKind.CheckItem).ToList();
        if (checks.Count > 0)
        {
            var done = checks.Count(c => c.Done);
            _previewPanel.Children.Add(ThemeBrushes.Text(new TextBlock { Text = $"已完成 {done} / {checks.Count}" }, "HingeM3LabelLargeStyle"));
            _previewPanel.Children.Add(new ProgressBar { Minimum = 0, Maximum = checks.Count, Value = done, Height = 5 });
        }

        foreach (var block in blocks)
        {
            switch (block.Kind)
            {
                case NoteBlockKind.Heading:
                    _previewPanel.Children.Add(new TextBlock
                    {
                        Text = WorkspaceNoteMarkdown.StripInline(block.Text),
                        FontSize = block.Level switch { 1 => 22, 2 => 18, _ => 16 },
                        FontWeight = FontWeights.SemiBold,
                        TextWrapping = TextWrapping.Wrap,
                        Margin = new Thickness(0, block.Level == 1 ? 8 : 4, 0, 2),
                    });
                    break;
                case NoteBlockKind.Paragraph:
                    _previewPanel.Children.Add(BuildRichText(block.Text, 14));
                    break;
                case NoteBlockKind.CheckItem:
                    var cb = new HandCursorCheckBox
                    {
                        IsChecked = block.Done,
                        Margin = new Thickness(block.Indent * 20, 0, 0, 0),
                        Content = new TextBlock
                        {
                            Text = WorkspaceNoteMarkdown.StripInline(block.Text),
                            TextWrapping = TextWrapping.Wrap,
                            TextDecorations = block.Done ? Windows.UI.Text.TextDecorations.Strikethrough : Windows.UI.Text.TextDecorations.None,
                        },
                    };
                    var idx = block.LineIndex;
                    cb.Click += (_, _) =>
                    {
                        _source = WorkspaceNoteMarkdown.ToggleCheckLine(_source, idx);
                        _input.Text = _source;
                        RenderPreview();
                        UpdateBar();
                    };
                    _previewPanel.Children.Add(cb);
                    break;
                case NoteBlockKind.BulletItem:
                    _previewPanel.Children.Add(BuildListRow(block.Indent > 0 ? "◦" : "•", block.Text, block.Indent));
                    break;
                case NoteBlockKind.OrderedItem:
                    _previewPanel.Children.Add(BuildListRow($"{block.Number}.", block.Text, block.Indent));
                    break;
                case NoteBlockKind.Quote:
                    var qBorder = new Border
                    {
                        BorderThickness = new Thickness(3, 0, 0, 0),
                        BorderBrush = (Brush)Application.Current.Resources["HingeM3PrimaryBrush"],
                        Background = (Brush)Application.Current.Resources["HingeM3SurfaceContainerLowBrush"],
                        Padding = new Thickness(12, 8, 12, 8),
                        Child = BuildRichText(block.Text, 13.5),
                    };
                    _previewPanel.Children.Add(qBorder);
                    break;
                case NoteBlockKind.CodeBlock:
                    var codeStack = new StackPanel { Spacing = 4 };
                    var header = new Grid();
                    header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                    header.Children.Add(ThemeBrushes.Text(new TextBlock { Text = string.IsNullOrEmpty(block.Language) ? "code" : block.Language, VerticalAlignment = VerticalAlignment.Center }, "HingeM3CaptionStyle"));
                    var copyBtn = new HandCursorButton { Content = "复制", Padding = new Thickness(8, 2, 8, 2) };
                    copyBtn.Click += (_, _) =>
                    {
                        var dp = new DataPackage();
                        dp.SetText(block.Text);
                        Clipboard.SetContent(dp);
                    };
                    Grid.SetColumn(copyBtn, 1);
                    header.Children.Add(copyBtn);
                    codeStack.Children.Add(header);
                    codeStack.Children.Add(new TextBlock
                    {
                        Text = block.Text,
                        FontFamily = new FontFamily("Cascadia Mono, Consolas, Courier New"),
                        FontSize = 13,
                        TextWrapping = TextWrapping.Wrap,
                        IsTextSelectionEnabled = true,
                    });
                    _previewPanel.Children.Add(new Border
                    {
                        CornerRadius = new CornerRadius(10),
                        Background = (Brush)Application.Current.Resources["HingeM3SurfaceContainerHighBrush"],
                        Padding = new Thickness(12, 8, 12, 10),
                        Child = codeStack,
                    });
                    break;
                case NoteBlockKind.Divider:
                    _previewPanel.Children.Add(new Border
                    {
                        Height = 1,
                        Margin = new Thickness(0, 6, 0, 6),
                        Background = (Brush)Application.Current.Resources["HingeM3OutlineVariantBrush"],
                    });
                    break;
                case NoteBlockKind.Table:
                    if (block.Headers is { Count: > 0 })
                    {
                        var grid = new Grid { RowSpacing = 4, ColumnSpacing = 12 };
                        for (var c = 0; c < block.Headers.Count; c++) grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                        grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                        for (var c = 0; c < block.Headers.Count; c++)
                        {
                            var th = new TextBlock { Text = WorkspaceNoteMarkdown.StripInline(block.Headers[c]), FontWeight = FontWeights.SemiBold };
                            Grid.SetColumn(th, c);
                            grid.Children.Add(th);
                        }
                        if (block.Rows != null)
                        {
                            for (var r = 0; r < block.Rows.Count; r++)
                            {
                                grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                                for (var c = 0; c < block.Headers.Count; c++)
                                {
                                    var cell = c < block.Rows[r].Count ? block.Rows[r][c] : "";
                                    var td = new TextBlock { Text = WorkspaceNoteMarkdown.StripInline(cell) };
                                    Grid.SetRow(td, r + 1);
                                    Grid.SetColumn(td, c);
                                    grid.Children.Add(td);
                                }
                            }
                        }
                        _previewPanel.Children.Add(new ScrollViewer { HorizontalScrollBarVisibility = ScrollBarVisibility.Auto, Content = grid });
                    }
                    break;
            }
        }
    }

    private static Grid BuildListRow(string marker, string text, int indent)
    {
        var row = new Grid { Margin = new Thickness(indent * 20, 0, 0, 0), ColumnSpacing = 6 };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.Children.Add(new TextBlock { Text = marker, MinWidth = 16 });
        var body = BuildRichText(text, 14);
        Grid.SetColumn(body, 1);
        row.Children.Add(body);
        return row;
    }

    private static RichTextBlock BuildRichText(string text, double fontSize)
    {
        var rtb = new RichTextBlock { TextWrapping = TextWrapping.Wrap, FontSize = fontSize, IsTextSelectionEnabled = true };
        var p = new Paragraph();
        var rx = new Regex(@"\*\*([^*]+)\*\*|~~([^~]+)~~|==([^=]+)==|`([^`]+)`|(?<!\*)\*([^*]+)\*(?!\*)|\[([^\]]+)]\((https?://[^)\s]+)\)");
        var cursor = 0;
        foreach (Match m in rx.Matches(text))
        {
            if (m.Index > cursor) p.Inlines.Add(new Run { Text = text[cursor..m.Index] });
            if (m.Groups[1].Success) p.Inlines.Add(new Run { Text = m.Groups[1].Value, FontWeight = FontWeights.Bold });
            else if (m.Groups[2].Success) p.Inlines.Add(new Run { Text = m.Groups[2].Value, TextDecorations = Windows.UI.Text.TextDecorations.Strikethrough });
            else if (m.Groups[3].Success) p.Inlines.Add(new Run { Text = m.Groups[3].Value, FontWeight = FontWeights.SemiBold });
            else if (m.Groups[4].Success) p.Inlines.Add(new Run { Text = m.Groups[4].Value, FontFamily = new FontFamily("Cascadia Mono, Consolas, Courier New") });
            else if (m.Groups[5].Success) p.Inlines.Add(new Run { Text = m.Groups[5].Value, FontStyle = Windows.UI.Text.FontStyle.Italic });
            else if (m.Groups[6].Success && m.Groups[7].Success && Uri.TryCreate(m.Groups[7].Value, UriKind.Absolute, out var uri))
            {
                var link = new Hyperlink { NavigateUri = uri };
                link.Inlines.Add(new Run { Text = m.Groups[6].Value });
                p.Inlines.Add(link);
            }
            cursor = m.Index + m.Length;
        }
        if (cursor < text.Length) p.Inlines.Add(new Run { Text = text[cursor..] });
        rtb.Blocks.Add(p);
        return rtb;
    }
}
