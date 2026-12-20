using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Hinge.Core;

namespace Hinge.App;

public sealed partial class AboutPage : Page
{
    private void BackToSettings_Click(object sender, RoutedEventArgs e)
    {
        if (Frame.CanGoBack) Frame.GoBack();
        else Frame.Navigate(typeof(SettingsPage));
    }

    public AboutPage()
    {
        InitializeComponent();
        VersionText.Text = $"版本 v{Constants.AppVersion}";
    }
}
