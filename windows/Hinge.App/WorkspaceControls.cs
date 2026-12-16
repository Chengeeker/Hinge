using Hinge.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Hinge.App;

internal sealed record WorkspaceHeading(string Text, bool Overdue = false);

internal static class WorkspaceControls
{
    internal static void Populate(ContainerContentChangingEventArgs args, Func<object, UIElement> row)
    {
        if (args.ItemContainer.ContentTemplateRoot is not ContentControl host) return;
        var heading = args.Item as WorkspaceHeading;
        args.ItemContainer.IsHitTestVisible = args.ItemContainer.IsTabStop = heading == null;
        host.Content = args.InRecycleQueue ? null : heading == null ? row(args.Item) :
            ThemeBrushes.Text(new TextBlock
            {
                Text = heading.Text,
                Margin = new Thickness(4, 12, 0, 4),
                Foreground = heading.Overdue ? ThemeBrushes.Error(host) : ThemeBrushes.AccentText(host)
            }, "HingeM3LabelStyle");
        args.Handled = true;
    }

    internal static HandCursorButton Icon(Symbol symbol, string label, string id, RoutedEventHandler action)
    {
        var button = new HandCursorButton
        {
            Content = new SymbolIcon(symbol),
            Style = (Style)Application.Current.Resources["HingeIconButtonStyle"],
            VerticalAlignment = VerticalAlignment.Center
        };
        button.Click += action;
        AutomationProperties.SetAutomationId(button, id);
        AutomationProperties.SetName(button, label);
        ToolTipService.SetToolTip(button, label);
        return button;
    }

    internal static Grid Row(string title, string? preview, string caption, Button mark, Button delete, CheckBox? check = null)
    {
        var row = new Grid { MinHeight = 64, ColumnSpacing = 6, Padding = new Thickness(4, 8, 0, 8) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        if (check != null) row.Children.Add(check);

        var body = new StackPanel { Spacing = 4, VerticalAlignment = VerticalAlignment.Center };
        body.Children.Add(new TextBlock
        {
            Text = title,
            MaxLines = 2,
            TextTrimming = TextTrimming.CharacterEllipsis,
            Style = (Style)Application.Current.Resources["HingeM3RowTitleStyle"]
        });
        if (!string.IsNullOrWhiteSpace(preview))
            body.Children.Add(new TextBlock
            {
                Text = preview,
                Style = (Style)Application.Current.Resources["HingeM3SupportingStyle"],
                MaxLines = 2,
                TextTrimming = TextTrimming.CharacterEllipsis
            });
        if (caption.Length > 0)
            body.Children.Add(new TextBlock
            {
                Text = caption,
                Style = (Style)Application.Current.Resources["HingeM3CaptionStyle"]
            });
        Grid.SetColumn(body, 1);
        Grid.SetColumn(mark, 2);
        Grid.SetColumn(delete, 3);
        row.Children.Add(body);
        row.Children.Add(mark);
        row.Children.Add(delete);
        return row;
    }

    internal static string Progress(string? source, bool steps)
    {
        var items = WorkspaceChecklist.Read(source, steps).ToArray();
        return items.Length == 0 ? string.Empty : $"{(steps ? "步骤" : "清单")} {items.Count(item => item.Done)}/{items.Length}";
    }

    internal static async Task<bool> EditAsync(XamlRoot root, string title, StackPanel fields, Func<Task> save)
    {
        var error = ThemeBrushes.Text(new TextBlock
        {
            Visibility = Visibility.Collapsed,
            Foreground = ThemeBrushes.Error(fields)
        });
        var scroll = new ScrollViewer
        {
            Content = fields,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            MaxHeight = Math.Max(156, root.Size.Height - 236)
        };
        var dialog = new ContentDialog
        {
            XamlRoot = root,
            Title = title,
            PrimaryButtonText = "保存",
            CloseButtonText = "取消",
            Content = new StackPanel
            {
                Spacing = 12, Width = Math.Clamp(root.Size.Width - 112, 256, 628),
                Children = { scroll, error }
            }
        };
        dialog.Resources["ContentDialogMaxWidth"] = 684d;
        ThemeBrushes.ApplyLogicalControlResources(fields);
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            var deferral = args.GetDeferral();
            try
            {
                dialog.IsPrimaryButtonEnabled = scroll.IsEnabled = false;
                dialog.PrimaryButtonText = "保存中…";
                error.Visibility = Visibility.Collapsed;
                await save();
            }
            catch (Exception failure)
            {
                args.Cancel = true;
                error.Text = failure.Message;
                error.Visibility = Visibility.Visible;
            }
            finally
            {
                dialog.IsPrimaryButtonEnabled = scroll.IsEnabled = true;
                dialog.PrimaryButtonText = "保存";
                deferral.Complete();
            }
        };
        return await MainWindow.ShowContentDialogAsync(dialog) == ContentDialogResult.Primary;
    }
}
