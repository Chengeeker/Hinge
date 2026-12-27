using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace Hinge.App;

public sealed partial class SettingsPage : Page
{
    public Button Personalization => PersonalizationButton;
    public Button WindowsSettings => WindowsSettingsButton;
    public Button TransferSettings => TransferSettingsButton;
    public Button ScreenControl => ScreenControlSettingsButton;
    public Button CloudRelaySettings => CloudRelaySettingsButton;
    public Button WebDavSettings => WebDavSettingsButton;
    public Button QiliCalendarSettings => QiliCalendarSettingsButton;
    public Button CheckUpdates => CheckUpdatesButton;
    public Button Licenses => LicensesButton;
    public Button Privacy => PrivacyButton;
    public Button About => AboutButton;

    public SettingsPage()
    {
        InitializeComponent();
        NavigationCacheMode = Microsoft.UI.Xaml.Navigation.NavigationCacheMode.Required;
        SettingsPageLayout.MatchViewportWidth(SettingsScrollViewer, SettingsPageContentRoot);
    }
}
