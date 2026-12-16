using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Hinge.App;

internal sealed class WorkspaceSteps
{
    private readonly StackPanel _rows = new() { Spacing = 6 };
    private readonly TextBlock _progress = new() { VerticalAlignment = VerticalAlignment.Center };
    private readonly List<(CheckBox Check, TextBox Label)> _fields = [];
    internal StackPanel Panel { get; } = new() { Spacing = 6 };

    internal string Text => string.Join("\n", _fields.Where(item => !string.IsNullOrWhiteSpace(item.Label.Text))
        .Select(item => (item.Check.IsChecked == true ? "- [x] " : "- [ ] ") + item.Label.Text.Trim()));

    internal WorkspaceSteps(string? source)
    {
        var add = new HandCursorButton { Content = "添加步骤" };
        AutomationProperties.SetAutomationId(add, "Todo.Editor.AddStep");
        add.Click += (_, _) => Append("", false, true);
        Panel.Children.Add(new HingeWrapPanel { Children = { _progress, add } });
        Panel.Children.Add(_rows);
        foreach (var item in WorkspaceChecklist.Read(source, true))
            Append(item.Label, item.Done, false);
        UpdateProgress();
    }

    private void Append(string label, bool done, bool focus)
    {
        var check = new HandCursorCheckBox { IsChecked = done, MinWidth = 36 };
        var input = new TextBox { Text = label, PlaceholderText = "输入步骤，按回车继续添加" };
        _fields.Add((check, input));
        AutomationProperties.SetName(check, "步骤已完成");
        AutomationProperties.SetName(input, "步骤内容");
        var row = new Grid { ColumnSpacing = 6 };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var remove = WorkspaceControls.Icon(Symbol.Cancel, "移除步骤", "Todo.Editor.RemoveStep", (_, _) =>
        {
            _fields.Remove((check, input));
            _rows.Children.Remove(row);
            UpdateProgress();
        });
        Grid.SetColumn(input, 1);
        Grid.SetColumn(remove, 2);
        row.Children.Add(check);
        row.Children.Add(input);
        row.Children.Add(remove);
        check.Click += (_, _) => UpdateProgress();
        input.TextChanged += (_, _) => UpdateProgress();
        input.KeyDown += (_, e) =>
        {
            if (e.Key != Windows.System.VirtualKey.Enter || string.IsNullOrWhiteSpace(input.Text)) return;
            e.Handled = true;
            Append("", false, true);
        };
        if (focus)
        {
            ThemeBrushes.ApplyLogicalControlResources(row);
            input.Loaded += (_, _) => input.Focus(FocusState.Programmatic);
        }
        _rows.Children.Add(row);
    }

    private void UpdateProgress()
    {
        var valid = _fields.Where(item => !string.IsNullOrWhiteSpace(item.Label.Text)).ToArray();
        _progress.Text = valid.Length == 0 ? "步骤" : $"步骤  {valid.Count(item => item.Check.IsChecked == true)}/{valid.Length}";
    }
}
