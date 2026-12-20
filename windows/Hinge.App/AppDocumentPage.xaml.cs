using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace Hinge.App;

public sealed partial class AppDocumentPage : Page
{
    private static readonly (string Name, string Location)[] Notices =
    [
        ("Hinge · MIT", "Hinge.Project"),
        (".NET 8 · MIT", "Hinge.DotNet"),
        ("Windows App SDK · 软件许可条款", "Hinge.WindowsAppSDK"),
        ("Windows App SDK · 第三方声明", "Hinge.WindowsNotices"),
        ("WebDav.Client · MIT", "Hinge.WebDav"),
        ("Net.Codecrete.QrCodeGenerator · MIT", "Assets/Licenses/Net.Codecrete.QrCodeGenerator.txt"),
        ("vscode-explorer-command · MIT", "Hinge.Explorer"),
        ("HarmonyOS Sans · 字体许可", "Assets/Fonts/LICENSE-HarmonyOS-Sans.txt"),
        ("scrcpy · Apache-2.0", "tools/scrcpy/LICENSE.txt"),
        ("投屏组件 · 版本与对应源码", "tools/scrcpy/licenses/README.txt"),
        ("FFmpeg · libusb · LGPL-2.1-or-later", "tools/scrcpy/licenses/LGPL-2.1.txt"),
        ("SDL · zlib", "tools/scrcpy/licenses/SDL.txt"),
        ("dav1d · BSD-2-Clause", "tools/scrcpy/licenses/dav1d.txt"),
        ("zlib", "tools/scrcpy/licenses/zlib.txt"),
        ("Android Platform-Tools · NOTICE", "tools/scrcpy/licenses/ADB-NOTICE.txt"),
        ("依赖与资源来源", "tools/scrcpy/licenses/THIRD_PARTY_LICENSES.md")
    ];

    private int _request;

    private void BackToSettings_Click(object sender, RoutedEventArgs e)
    {
        if (Frame.CanGoBack) Frame.GoBack();
        else Frame.Navigate(typeof(SettingsPage));
    }

    public AppDocumentPage() => InitializeComponent();

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        bool privacy = e.Parameter as string == "privacy";
        Heading.Text = privacy ? "Hinge 隐私政策" : "开放源代码许可";
        if (privacy)
        {
            LoadText("Hinge.Privacy");
            return;
        }
        Component.Visibility = Visibility.Visible;
        Component.ItemsSource = Notices.Select(item => item.Name).ToArray();
        Component.SelectedIndex = 0;
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        _request++;
        base.OnNavigatedFrom(e);
    }

    private void Component_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        int index = Component.SelectedIndex;
        if (index >= 0) LoadText(Notices[index].Location);
    }

    private async void LoadText(string location)
    {
        int request = ++_request;
        Paragraphs.ItemsSource = null;
        try
        {
            string[] paragraphs = await Task.Run(() =>
            {
                using var stream = location.StartsWith("Hinge.", StringComparison.Ordinal)
                    ? typeof(AppDocumentPage).Assembly.GetManifestResourceStream(location)
                    : File.OpenRead(Path.Combine(AppContext.BaseDirectory, location));
                using var reader = new StreamReader(stream ?? throw new FileNotFoundException());
                return reader.ReadToEnd().ReplaceLineEndings("\n").Split("\n\n",
                    StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
            });
            if (request != _request) return;
            Paragraphs.ItemsSource = paragraphs;
            if (paragraphs.Length > 0) Paragraphs.ScrollIntoView(paragraphs[0], ScrollIntoViewAlignment.Leading);
        }
        catch (Exception)
        {
            if (request == _request) Paragraphs.ItemsSource = new[] { "读取失败，请重新打开。" };
        }
    }
}
