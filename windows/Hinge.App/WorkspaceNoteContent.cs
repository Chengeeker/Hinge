using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Hinge.App;

internal sealed class WorkspaceNoteContent
{
    private readonly TextBox _input = new()
    {
        AcceptsReturn = true,
        PlaceholderText = "写下你的想法…",
        TextWrapping = TextWrapping.Wrap,
        MinHeight = 210, MaxHeight = 320,
        VerticalContentAlignment = VerticalAlignment.Top
    };
    private readonly HandCursorButton _preview = new();
    private readonly HandCursorButton _insert = new() { Content = "添加清单项" };
    private readonly StackPanel _checks = new() { Spacing = 4, Visibility = Visibility.Collapsed };
    private string _source;
    internal StackPanel Panel { get; } = new() { Spacing = 6 };

    // The WinUI text buffer may normalize newlines when its Text is assigned.
    internal string Text => _input.Text.ReplaceLineEndings("\n") == _source.ReplaceLineEndings("\n")
        ? _source : _input.Text.ReplaceLineEndings("\n");

    internal WorkspaceNoteContent(string text)
    {
        _source = text;
        _input.Text = text;
        AutomationProperties.SetAutomationId(_input, "Notes.Editor.Content");
        AutomationProperties.SetName(_input, "笔记正文");
        Panel.Children.Add(new HingeWrapPanel
        {
            JustifyLastLine = false,
            Children =
            {
                new TextBlock { Text = "正文", VerticalAlignment = VerticalAlignment.Center },
                _insert, _preview
            }
        });
        Panel.Children.Add(_input);
        Panel.Children.Add(_checks);
        _preview.Click += (_, _) => TogglePreview();
        _insert.Click += (_, _) =>
        {
            var value = _input.Text;
            _input.Text = value + (value.Length == 0 || value.EndsWith('\n') || value.EndsWith('\r') ? "" : "\r") + "- [ ] ";
            _input.Focus(FocusState.Programmatic);
            _input.Select(_input.Text.Length, 0);
        };
        _input.TextChanged += (_, _) => UpdateButton();
        UpdateButton();
    }

    private void UpdateButton()
    {
        if (_checks.Visibility == Visibility.Visible)
        {
            _preview.Content = "编辑正文";
            return;
        }
        var progress = WorkspaceControls.Progress(_input.Text, false);
        _preview.Visibility = progress.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        _preview.Content = "勾选" + progress;
    }

    private void TogglePreview()
    {
        var opening = _checks.Visibility != Visibility.Visible;
        _checks.Children.Clear();
        _checks.Visibility = opening ? Visibility.Visible : Visibility.Collapsed;
        _insert.Visibility = _input.Visibility = opening ? Visibility.Collapsed : Visibility.Visible;
        if (opening)
        {
            _source = Text;
            foreach (var check in WorkspaceChecklist.Read(_source, false))
            {
                var box = new HandCursorCheckBox
                {
                    Content = new TextBlock { Text = check.Label, TextWrapping = TextWrapping.Wrap },
                    IsChecked = check.Done,
                    HorizontalAlignment = HorizontalAlignment.Stretch
                };
                ThemeBrushes.ApplyControlResources(box);
                AutomationProperties.SetName(box, check.Label);
                box.Click += (_, _) =>
                {
                    _source = WorkspaceChecklist.SetNoteCheck(_source, check, box.IsChecked == true);
                    _input.Text = _source;
                };
                _checks.Children.Add(box);
            }
        }
        UpdateButton();
    }
}
