using System.Runtime.InteropServices.WindowsRuntime;
using Windows.ApplicationModel.DataTransfer;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Microsoft.UI.Xaml.Media.Imaging;
using Hinge.Core;
using Windows.Foundation;
using Windows.Storage;
using Windows.Storage.Streams;

namespace Hinge.App;

public sealed partial class PhotosPage : Page
{
    private const int InitialThumbnailBudget = 48;
    private const int UiBatchSize = 40;
    private const int InitialPhotoBatchSize = 200;
    private const int AdditionalPhotoBatchSize = 200;
    private WorkspaceRemoteClient? _client;
    private Func<SessionConnection?>? _connectionProvider;
    private Func<RemotePhotoItem, Task>? _openPhoto;
    private SessionConnection? _connection;
    internal string? AlbumDeviceId => _connection?.EstablishedPeer?.DeviceId ?? _connection?.RemoteDeviceId;
    private RemotePhotoAlbum? _currentAlbum;
    private bool _timelineMode;
    private readonly SemaphoreSlim _thumbnailGate = new(4, 4);
    private readonly HashSet<ScrollViewer> _photoScrollViewers = new();
    private readonly List<RemotePhotoAlbum> _albums = new();
    private readonly List<RemotePhotoItem> _loadedPhotos = new();
    private readonly List<RemotePhotoItem> _allPhotosCache = new();
    private bool _allPhotosLoading;
    private bool _allPhotosLoadedComplete;
    private string _searchQuery = string.Empty;
    private bool _clearingSearch;
    private int _loadVersion;
    private int _photoLoadGeneration;
    private int _photoOffset;
    private int _photoTotal;
    private int _loadedPhotoCount;
    private bool _photoBatchLoading;
    private bool _photoOpening;
    private CancellationTokenSource? _photoLoadingCancellation;
    private GridViewItem? _dropTargetAlbumItem;
    private bool _dropFeedbackVisible;

    public event EventHandler<ComputerFilesDroppedEventArgs>? FilesDropped;
    public event EventHandler? InternalRemoteDragStarted;
    public event EventHandler? PhotoSelectionStateChanged;

    public Button SelectPhotos => SelectPhotosButton;
    public Button SaveSelectedPhotos => SaveSelectedPhotosButton;
    public Button CancelPhotoSelection => CancelPhotoSelectionButton;
    public bool IsPhotoSelectionMode => PhotosGrid.SelectionMode != ListViewSelectionMode.None;

    public PhotosPage()
    {
        InitializeComponent();
        NavigationCacheMode = Microsoft.UI.Xaml.Navigation.NavigationCacheMode.Required;
        PhotosGrid.Loaded += (_, _) => AttachPhotoScrollViewer();
        PhotosGrid.SelectionChanged += (_, _) => UpdatePhotoSelectionSummary();
        Loaded += (_, _) => AttachPhotoScrollViewer();
        ActualThemeChanged += (_, _) =>
        {
            if (_currentAlbum == null && !_timelineMode)
            {
                RenderAlbumTiles(_loadVersion);
            }
            else
            {
                _ = RenderPhotoTilesAsync(_loadVersion);
            }
        };
    }

    public IReadOnlyList<RemotePhotoItem> GetSelectedPhotos()
    {
        return PhotosGrid.SelectedItems
            .OfType<FrameworkElement>()
            .Select(item => item.Tag)
            .OfType<RemotePhotoItem>()
            .Where(photo => !string.IsNullOrWhiteSpace(photo.Uri))
            .GroupBy(photo => string.IsNullOrWhiteSpace(photo.Id) ? photo.Uri : photo.Id,
                StringComparer.OrdinalIgnoreCase)
            .Select(group => group.First())
            .ToList();
    }

    public void EnterPhotoSelectionMode()
    {
        if (PhotosGrid.Visibility != Visibility.Visible) return;
        PhotosGrid.SelectionMode = ListViewSelectionMode.Multiple;
        PhotoSelectionActionBar.Visibility = Visibility.Visible;
        SelectPhotosButton.Visibility = Visibility.Collapsed;
        UpdatePhotoSelectionSummary();
    }

    public void ExitPhotoSelectionMode()
    {
        if (PhotosGrid.SelectionMode != ListViewSelectionMode.None)
        {
            PhotosGrid.SelectedItems.Clear();
        }

        PhotosGrid.SelectionMode = ListViewSelectionMode.None;
        PhotoSelectionActionBar.Visibility = Visibility.Collapsed;
        SelectPhotosButton.Visibility = PhotosGrid.Visibility == Visibility.Visible
            ? Visibility.Visible
            : Visibility.Collapsed;
        UpdatePhotoSelectionSummary();
    }

    public void UpdatePhotoSelectionSummary()
    {
        var count = GetSelectedPhotos().Count;
        SelectedPhotoCountText.Text = $"已选 {count} 张";
        SaveSelectedPhotosButton.IsEnabled = count > 0;
        PhotoSelectionStateChanged?.Invoke(this, EventArgs.Empty);
    }

    public void HandleExternalDragOver(DragEventArgs e) =>
        RootGrid_DragOver(this, e);

    public void HandleExternalDragLeave(DragEventArgs e) =>
        RootGrid_DragLeave(this, e);

    public void HandleExternalDrop(DragEventArgs e) =>
        RootGrid_Drop(this, e);

    public void Configure(
        WorkspaceRemoteClient client,
        Func<SessionConnection?> connectionProvider,
        Func<RemotePhotoItem, Task>? openPhoto = null)
    {
        _client = client;
        _connectionProvider = connectionProvider;
        _openPhoto = openPhoto;
        PhotoViewModeOptions.SelectionChanged += PhotoViewMode_SelectionChanged;
    }

    private void AttachPhotoScrollViewer()
    {
        var scrollViewer = FindScrollViewer(PhotosGrid);
        if (scrollViewer == null || !_photoScrollViewers.Add(scrollViewer)) return;
        scrollViewer.ViewChanged += PhotoScrollViewer_ViewChanged;
    }

    private void PhotoScrollViewer_ViewChanged(
        object? sender,
        ScrollViewerViewChangedEventArgs e)
    {
        if (sender is not ScrollViewer scrollViewer ||
            PhotosGrid.Visibility != Visibility.Visible)
        {
            return;
        }

        var threshold = Math.Max(480, scrollViewer.ViewportHeight * 1.5);
        var nearEnd = scrollViewer.ScrollableHeight <= 0 ||
            scrollViewer.VerticalOffset >= scrollViewer.ScrollableHeight - threshold;
        if (!nearEnd) return;
        _ = LoadNextPhotoBatchAsync();
    }

    private static ScrollViewer? FindScrollViewer(DependencyObject root)
    {
        for (var index = 0; index < VisualTreeHelper.GetChildrenCount(root); index++)
        {
            var child = VisualTreeHelper.GetChild(root, index);
            if (child is ScrollViewer scrollViewer) return scrollViewer;
            var nested = FindScrollViewer(child);
            if (nested != null) return nested;
        }
        return null;
    }

    private void CancelPhotoLoading()
    {
        Interlocked.Increment(ref _photoLoadGeneration);
        _photoLoadingCancellation?.Cancel();
        _photoLoadingCancellation?.Dispose();
        _photoLoadingCancellation = null;
        _photoBatchLoading = false;
    }

    public Task LoadAsync(SessionConnection? connection)
    {
        _connection = connection;
        _currentAlbum = null;
        _timelineMode = false;
        return LoadAlbumsAsync();
    }

    private async Task LoadAlbumsAsync()
    {
        int version = ++_loadVersion;
        CancelPhotoLoading();
        ExitPhotoSelectionMode();
        _currentAlbum = null;
        _timelineMode = false;
        _allPhotosCache.Clear();
        _allPhotosLoading = false;
        _allPhotosLoadedComplete = false;
        ResetSearch("搜索全部图片");
        if (PhotoViewModeOptions.SelectedIndex != 0) PhotoViewModeOptions.SelectedIndex = 0;
        AlbumsGrid.Items.Clear();
        PhotosGrid.Items.Clear();
        _albums.Clear();
        _loadedPhotos.Clear();
        AlbumsGrid.Visibility = Visibility.Visible;
        PhotosGrid.Visibility = Visibility.Collapsed;
        SelectPhotosButton.Visibility = Visibility.Collapsed;
        BackButton.Visibility = Visibility.Collapsed;
        PageHeading.Text = "相册集";
        PageDescription.Text = "先显示相册集，封面使用该相册最新一张图片；进入相册后再读取图片缩略图。";

        var connection = (_connectionProvider is null ? _connection : _connectionProvider());
        _connection = connection;
        if (_client == null || connection?.IsSessionReady != true)
        {
            SetStatus("等待连接设备", "请先在首页连接 Android 设备。", InfoBarSeverity.Informational);
            return;
        }

        SetStatus("正在读取相册集", "只读取相册列表和最新照片的缩略图…", InfoBarSeverity.Informational);
        try
        {
            var albums = await _client.LoadPhotoAlbumsAsync(connection);
            if (version != _loadVersion) return;
            _albums.AddRange(albums);
            RenderAlbumTiles(version);

            if (_albums.Count == 0)
            {
                AlbumsGrid.Items.Add(new HandCursorGridViewItem
                {
                    IsHitTestVisible = false,
                    Content = ThemeBrushes.Text(new TextBlock
                    {
                        Text = "手机相册中没有可读取的相册集。",
                        Padding = new Thickness(16, 24, 16, 24),
                        Foreground = ThemeBrushes.Secondary(this)
                    })
                });
            }
            SetStatus("相册集已更新", $"共 {_albums.Count} 个相册集。", InfoBarSeverity.Success);
        }
        catch (Exception exception)
        {
            SetStatus("读取相册集失败", exception.Message, InfoBarSeverity.Error);
        }
    }

    private async void AlbumsGrid_ItemClick(object sender, ItemClickEventArgs e)
    {
        var album = e.ClickedItem switch
        {
            GridViewItem { Tag: RemotePhotoAlbum item } => item,
            RemotePhotoAlbum item => item,
            _ => null
        };
        if (album != null)
        {
            await LoadAlbumAsync(album);
        }
    }

    private async void AlbumItem_DoubleTapped(object sender, DoubleTappedRoutedEventArgs e)
    {
        if (sender is GridViewItem { Tag: RemotePhotoAlbum album })
        {
            e.Handled = true;
            await LoadAlbumAsync(album);
        }
    }

    private void PhotoViewMode_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (PhotoViewModeOptions.SelectedIndex == 1)
        {
            _ = LoadTimelineAsync();
        }
        else if (_currentAlbum == null)
        {
            _ = LoadAlbumsAsync();
        }
    }

    private async void PhotoSortOptions_SelectionChanged(
        object sender,
        SelectionChangedEventArgs e)
    {
        if (_currentAlbum != null || _timelineMode)
        {
            if (_loadedPhotos.Count > 0)
            {
                await RenderPhotoTilesAsync(_loadVersion);
            }
        }
        else if (!string.IsNullOrWhiteSpace(_searchQuery))
        {
            await RenderAllPhotosSearchAsync(_loadVersion);
        }
        else if (_albums.Count > 0)
        {
            RenderAlbumTiles(_loadVersion);
        }
    }

    private void ResetSearch(string placeholder)
    {
        _searchQuery = string.Empty;
        _clearingSearch = true;
        try
        {
            SearchBox.Text = string.Empty;
            SearchBox.PlaceholderText = placeholder;
        }
        finally
        {
            _clearingSearch = false;
        }
    }

    private async void SearchBox_TextChanged(AutoSuggestBox sender, AutoSuggestBoxTextChangedEventArgs args)
    {
        if (_clearingSearch) return;
        _searchQuery = (sender.Text ?? string.Empty).Trim();
        await ApplySearchFilterAsync();
    }

    private async void SearchBox_QuerySubmitted(AutoSuggestBox sender, AutoSuggestBoxQuerySubmittedEventArgs args)
    {
        if (_clearingSearch) return;
        _searchQuery = (args.QueryText ?? sender.Text ?? string.Empty).Trim();
        await ApplySearchFilterAsync();
    }

    private async Task ApplySearchFilterAsync()
    {
        if (_currentAlbum != null || _timelineMode)
        {
            await RenderPhotoTilesAsync(_loadVersion);
            return;
        }

        if (string.IsNullOrWhiteSpace(_searchQuery))
        {
            AlbumsGrid.Visibility = Visibility.Visible;
            PhotosGrid.Visibility = Visibility.Collapsed;
            SelectPhotosButton.Visibility = Visibility.Collapsed;
            RenderAlbumTiles(_loadVersion);
            SetStatus("相册集已更新", $"共 {_albums.Count} 个相册集。", InfoBarSeverity.Success);
            return;
        }

        AlbumsGrid.Visibility = Visibility.Collapsed;
        PhotosGrid.Visibility = Visibility.Visible;
        await RenderAllPhotosSearchAsync(_loadVersion);
        if (!_allPhotosLoadedComplete && !_allPhotosLoading)
        {
            _ = LoadAllPhotosForSearchAsync(_loadVersion);
        }
    }

    private async Task LoadAllPhotosForSearchAsync(int version)
    {
        if (_allPhotosLoading || _allPhotosLoadedComplete || _client == null) return;
        var connection = _connectionProvider is null ? _connection : _connectionProvider();
        if (connection?.IsSessionReady != true) return;

        _allPhotosLoading = true;
        try
        {
            var offset = _allPhotosCache.Count;
            const int batchSize = 500;
            while (version == _loadVersion && !string.IsNullOrWhiteSpace(_searchQuery) && _currentAlbum == null && !_timelineMode)
            {
                var page = await _client.LoadPhotoPageAsync(connection, null, offset, batchSize);
                if (version != _loadVersion) return;
                if (page.Items.Count == 0)
                {
                    _allPhotosLoadedComplete = true;
                    break;
                }
                _allPhotosCache.AddRange(page.Items);
                offset += page.Items.Count;
                if (offset >= page.Total || page.Items.Count < batchSize)
                    _allPhotosLoadedComplete = true;

                if (_currentAlbum == null && !_timelineMode && !string.IsNullOrWhiteSpace(_searchQuery))
                {
                    await RenderAllPhotosSearchAsync(version);
                }
                if (_allPhotosLoadedComplete) break;
            }
        }
        catch (Exception ex)
        {
            if (version == _loadVersion)
                SetStatus("搜索全部图片失败", ex.Message, InfoBarSeverity.Error);
        }
        finally
        {
            _allPhotosLoading = false;
        }
    }

    private async Task RenderAllPhotosSearchAsync(int version)
    {
        var query = _searchQuery;
        var filtered = _allPhotosCache
            .Where(p => p.Name.Contains(query, StringComparison.OrdinalIgnoreCase))
            .ToList();
        PhotosGrid.Items.Clear();
        if (filtered.Count == 0)
        {
            PhotosGrid.Items.Add(new HandCursorGridViewItem
            {
                IsHitTestVisible = false,
                Content = ThemeBrushes.Text(new TextBlock
                {
                    Text = _allPhotosLoadedComplete ? "未找到匹配的图片。" : "正在搜索全部图片…",
                    Padding = new Thickness(16, 24, 16, 24),
                    Foreground = ThemeBrushes.Secondary(this)
                })
            });
        }
        else
        {
            await AddPhotoTilesAsync(SortPhotos(filtered).ToList(), version);
        }
        SetStatus(
            _allPhotosLoadedComplete ? "搜索完成" : "正在搜索全部图片",
            _allPhotosLoadedComplete
                ? $"找到 {filtered.Count} 张匹配图片（共搜索 {_allPhotosCache.Count} 张）。"
                : $"已找到 {filtered.Count} 张（已扫描 {_allPhotosCache.Count} 张）…",
            InfoBarSeverity.Informational);
    }

    private void RenderAlbumTiles(int version)
    {
        AlbumsGrid.Items.Clear();
        foreach (var album in SortAlbums(_albums))
        {
            var (tile, image) = BuildAlbumTile(album);
            var item = new HandCursorGridViewItem { Tag = album, Content = tile };
            // Keep double-click as an explicit desktop affordance. The
            // single-click handler remains for touch and pen input.
            item.DoubleTapped += AlbumItem_DoubleTapped;
            ConfigureAlbumDrop(item, album);
            AlbumsGrid.Items.Add(item);
            _ = LoadIntoImageAsync(image, album.CoverUri, thumbnail: true, version);
        }
    }

    private string SelectedPhotoSort() =>
        (PhotoSortOptions.SelectedItem as ComboBoxItem)?.Tag?.ToString() ?? "timeDesc";

    private IEnumerable<RemotePhotoAlbum> SortAlbums(IEnumerable<RemotePhotoAlbum> albums)
    {
        return SelectedPhotoSort() switch
        {
            "name" => albums.OrderBy(album => album.Name, StringComparer.CurrentCultureIgnoreCase),
            "type" => albums.OrderBy(_ => "图片", StringComparer.CurrentCultureIgnoreCase)
                .ThenBy(album => album.Name, StringComparer.CurrentCultureIgnoreCase),
            "sizeAsc" => albums.OrderBy(album => album.TotalSizeBytes)
                .ThenBy(album => album.Name, StringComparer.CurrentCultureIgnoreCase),
            "sizeDesc" => albums.OrderByDescending(album => album.TotalSizeBytes)
                .ThenBy(album => album.Name, StringComparer.CurrentCultureIgnoreCase),
            "timeAsc" => albums.OrderBy(album => album.LatestTakenAt)
                .ThenBy(album => album.Name, StringComparer.CurrentCultureIgnoreCase),
            _ => albums.OrderByDescending(album => album.LatestTakenAt)
                .ThenBy(album => album.Name, StringComparer.CurrentCultureIgnoreCase),
        };
    }

    private IEnumerable<RemotePhotoItem> SortPhotos(IEnumerable<RemotePhotoItem> photos)
    {
        return SelectedPhotoSort() switch
        {
            "name" => photos.OrderBy(photo => photo.Name, StringComparer.CurrentCultureIgnoreCase),
            "type" => photos.OrderBy(_ => "图片", StringComparer.CurrentCultureIgnoreCase)
                .ThenBy(photo => photo.Name, StringComparer.CurrentCultureIgnoreCase),
            "sizeAsc" => photos.OrderBy(photo => photo.SizeBytes)
                .ThenBy(photo => photo.Name, StringComparer.CurrentCultureIgnoreCase),
            "sizeDesc" => photos.OrderByDescending(photo => photo.SizeBytes)
                .ThenBy(photo => photo.Name, StringComparer.CurrentCultureIgnoreCase),
            "timeAsc" => photos.OrderBy(photo => photo.TakenAt)
                .ThenBy(photo => photo.Name, StringComparer.CurrentCultureIgnoreCase),
            _ => photos.OrderByDescending(photo => photo.TakenAt)
                .ThenBy(photo => photo.Name, StringComparer.CurrentCultureIgnoreCase),
        };
    }

    private async Task LoadTimelineAsync()
    {
        var connection = (_connectionProvider is null ? _connection : _connectionProvider());
        _connection = connection;
        _timelineMode = true;
        ResetSearch("搜索全部图片");
        _currentAlbum = null;
        int version = ++_loadVersion;
        ExitPhotoSelectionMode();
        AlbumsGrid.Items.Clear();
        PhotosGrid.Items.Clear();
        _albums.Clear();
        _loadedPhotos.Clear();
        AlbumsGrid.Visibility = Visibility.Collapsed;
        PhotosGrid.Visibility = Visibility.Visible;
        SelectPhotosButton.Visibility = Visibility.Visible;
        BackButton.Visibility = Visibility.Collapsed;
        PageHeading.Text = "时光轴";
        PageDescription.Text = "按拍摄时间倒序查看手机中的全部图片。";

        if (_client == null || connection?.IsSessionReady != true)
        {
            SetStatus("等待连接设备", "请先在首页连接 Android 设备。", InfoBarSeverity.Informational);
            return;
        }

        SetStatus("正在读取时光轴", "先加载前 200 张，继续滚动会自动读取后续图片…", InfoBarSeverity.Informational);
        await StartPhotoListingAsync(
            null,
            version,
            "时光轴",
            "手机相册中没有可读取的图片。",
            "时光轴已更新");
    }

    private async Task LoadAlbumAsync(RemotePhotoAlbum album)
    {
        var connection = (_connectionProvider is null ? _connection : _connectionProvider());
        _connection = connection;
        if (_client == null || connection?.IsSessionReady != true)
        {
            SetStatus("无法打开相册", "设备会话已断开。", InfoBarSeverity.Error);
            return;
        }

        int version = ++_loadVersion;
        ExitPhotoSelectionMode();
        _currentAlbum = album;
        ResetSearch("搜索当前相册");
        AlbumsGrid.Visibility = Visibility.Collapsed;
        PhotosGrid.Visibility = Visibility.Visible;
        SelectPhotosButton.Visibility = Visibility.Visible;
        BackButton.Visibility = Visibility.Visible;
        PageHeading.Text = album.Name;
        PageDescription.Text = $"{album.Count} 张图片 · 只在进入相册后加载缩略图";
        PhotosGrid.Items.Clear();
        SetStatus("正在读取图片", "先加载前 200 张，继续滚动会自动读取后续图片…", InfoBarSeverity.Informational);
        await StartPhotoListingAsync(
            album.Id,
            version,
            "相册",
            "这个相册暂时没有可读取的图片。",
            "相册已更新");
    }

    private async Task StartPhotoListingAsync(
        string? albumId,
        int version,
        string title,
        string emptyMessage,
        string completedTitle)
    {
        var connection = (_connectionProvider is null ? _connection : _connectionProvider());
        _connection = connection;
        if (_client == null || connection?.IsSessionReady != true)
        {
            SetStatus("无法读取图片", "设备会话已断开。", InfoBarSeverity.Error);
            return;
        }

        CancelPhotoLoading();
        var generation = _photoLoadGeneration;
        var cancellation = new CancellationTokenSource();
        _photoLoadingCancellation = cancellation;
        _photoOffset = 0;
        _photoTotal = 0;
        _loadedPhotoCount = 0;
        _photoBatchLoading = false;
        _loadedPhotos.Clear();

        try
        {
            var page = await _client.LoadPhotoPageAsync(
                connection,
                albumId,
                offset: 0,
                limit: InitialPhotoBatchSize);
            cancellation.Token.ThrowIfCancellationRequested();
            if (generation != _photoLoadGeneration || version != _loadVersion) return;

            _photoTotal = page.Total;
            _photoOffset = page.Items.Count;
            _loadedPhotos.AddRange(page.Items);
            await RenderPhotoTilesAsync(version);
            _loadedPhotoCount = page.Items.Count;
            if (page.Total == 0)
            {
                PhotosGrid.Items.Add(new HandCursorGridViewItem
                {
                    IsHitTestVisible = false,
                    Content = ThemeBrushes.Text(new TextBlock
                    {
                        Text = emptyMessage,
                        Padding = new Thickness(16, 24, 16, 24),
                        Foreground = ThemeBrushes.Secondary(this)
                    })
                });
            }

            UpdatePhotoStatus(title, completedTitle);
            AttachPhotoScrollViewer();
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested)
        {
            // A newer album/timeline request owns the page now.
        }
        catch (Exception exception)
        {
            if (generation != _photoLoadGeneration || version != _loadVersion) return;
            SetStatus("读取相册失败", exception.Message, InfoBarSeverity.Error);
        }
    }

    private async Task LoadNextPhotoBatchAsync()
    {
        if (_photoBatchLoading ||
            (_currentAlbum == null && !_timelineMode) ||
            _photoOffset >= _photoTotal ||
            _client == null)
        {
            return;
        }

        var connection = (_connectionProvider is null ? _connection : _connectionProvider());
        if (connection?.IsSessionReady != true) return;

        var cancellation = _photoLoadingCancellation;
        if (cancellation == null || cancellation.IsCancellationRequested) return;
        var generation = _photoLoadGeneration;
        var version = _loadVersion;
        _photoBatchLoading = true;
        try
        {
            var page = await _client.LoadPhotoPageAsync(
                connection,
                _currentAlbum?.Id,
                _photoOffset,
                AdditionalPhotoBatchSize);
            cancellation.Token.ThrowIfCancellationRequested();
            if (generation != _photoLoadGeneration || version != _loadVersion) return;

            if (page.Items.Count == 0)
            {
                _photoOffset = _photoTotal;
                return;
            }

            _photoTotal = Math.Max(_photoTotal, page.Total);
            _photoOffset += page.Items.Count;
            _loadedPhotos.AddRange(page.Items);
            await RenderPhotoTilesAsync(version);
            _loadedPhotoCount += page.Items.Count;
            UpdatePhotoStatus(
                _currentAlbum == null ? "时光轴" : "相册",
                _currentAlbum == null ? "时光轴已更新" : "相册已更新");
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested)
        {
            // The current listing was replaced.
        }
        catch (Exception exception)
        {
            if (generation == _photoLoadGeneration && version == _loadVersion)
            {
                SetStatus("继续读取相册失败", exception.Message, InfoBarSeverity.Error);
            }
        }
        finally
        {
            _photoBatchLoading = false;
        }
    }

    private void UpdatePhotoStatus(string title, string completedTitle)
    {
        var suffix = _photoOffset < _photoTotal
            ? $"共 {_photoTotal} 张图片 · 已加载 {_loadedPhotoCount} 张，继续滚动加载"
            : $"共 {_photoTotal} 张图片 · 已全部加载";
        SetStatus(
            completedTitle,
            suffix,
            _photoOffset < _photoTotal
                ? InfoBarSeverity.Informational
                : InfoBarSeverity.Success);
        PageDescription.Text = $"{suffix}。";
    }

    private async void PhotoItem_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (IsPhotoSelectionMode || sender is not GridViewItem { Tag: RemotePhotoItem photo }) return;
        e.Handled = true;
        await ShowPhotoPreviewAsync(photo);
    }

    private async void PhotoItem_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key != Windows.System.VirtualKey.Enter || IsPhotoSelectionMode ||
            sender is not GridViewItem { Tag: RemotePhotoItem photo }) return;
        e.Handled = true;
        await ShowPhotoPreviewAsync(photo);
    }

    private void PhotoItem_RightTapped(object sender, RightTappedRoutedEventArgs e)
    {
        if (IsPhotoSelectionMode || sender is not GridViewItem { Tag: RemotePhotoItem photo } item) return;
        e.Handled = true;
        var open = new MenuFlyoutItem { Text = "打开" };
        open.Click += async (_, _) => await ShowPhotoPreviewAsync(photo);
        var menu = new MenuFlyout();
        menu.Items.Add(open);
        menu.ShowAt(item, e.GetPosition(item));
    }

    private async Task ShowPhotoPreviewAsync(RemotePhotoItem photo)
    {
        if (IsPhotoSelectionMode || _photoOpening) return;
        var connection = (_connectionProvider is null ? _connection : _connectionProvider());
        if (_client == null || connection?.IsSessionReady != true)
        {
            SetStatus("无法预览图片", "设备会话已断开。", InfoBarSeverity.Error);
            return;
        }

        if (_openPhoto != null)
        {
            _photoOpening = true;
            var version = _loadVersion;
            const string openingTitle = "正在打开图片";
            SetStatus(openingTitle, photo.Name, InfoBarSeverity.Informational);
            try
            {
                await _openPhoto(photo);
                if (version == _loadVersion && StatusInfoBar.Title == openingTitle)
                    StatusInfoBar.IsOpen = false;
            }
            catch (Exception exception)
            {
                if (version == _loadVersion)
                    SetStatus("图片打开失败", exception.Message, InfoBarSeverity.Error);
            }
            finally
            {
                _photoOpening = false;
            }
            return;
        }

        SetStatus("正在打开图片", "正在读取预览图…", InfoBarSeverity.Informational);
        byte[]? bytes;
        try
        {
            bytes = await _client.LoadPhotoPreviewBytesAsync(connection, photo.Uri);
        }
        catch (Exception exception)
        {
            SetStatus("预览失败", exception.Message, InfoBarSeverity.Error);
            return;
        }
        if (bytes == null || bytes.Length == 0)
        {
            SetStatus("预览失败", "手机没有返回可显示的图片数据。", InfoBarSeverity.Error);
            return;
        }

        var image = new Image
        {
            MaxWidth = 760,
            MaxHeight = 520,
            Stretch = Microsoft.UI.Xaml.Media.Stretch.Uniform,
            HorizontalAlignment = HorizontalAlignment.Center
        };
        await SetImageSourceAsync(image, bytes);
        var details = $"{(photo.Width > 0 ? $"{photo.Width} × {photo.Height} · " : string.Empty)}{(photo.SizeBytes > 0 ? $"{FormatBytes(photo.SizeBytes)} · " : string.Empty)}{FormatTime(photo.TakenAt)}\n{photo.Uri}";
        var panel = new StackPanel { Spacing = 12 };
        panel.Children.Add(image);
        panel.Children.Add(ThemeBrushes.Text(new TextBlock
        {
            Text = details,
            Foreground = ThemeBrushes.Secondary(this),
            TextWrapping = TextWrapping.Wrap
        }, "HingeM3CaptionStyle"));
        // This fallback is kept for a page opened without MainWindow's
        // default-app callback (for example, in a design preview).
        var dialog = new ContentDialog
        {
            Title = photo.Name,
            Content = panel,
            CloseButtonText = "关闭",
            XamlRoot = RootGrid.XamlRoot
        };
        await MainWindow.ShowM3ContentDialogAsync(dialog);
    }

    private void ConfigureAlbumDrop(GridViewItem item, RemotePhotoAlbum album)
    {
        item.AllowDrop = true;
        item.DragOver += (_, args) =>
        {
            if (!args.DataView.Contains(StandardDataFormats.StorageItems))
            {
                args.AcceptedOperation = DataPackageOperation.None;
                return;
            }

            if (HingeDragMetadata.IsInternalRemoteFileDrag(args.DataView))
            {
                args.AcceptedOperation = DataPackageOperation.Copy;
                args.DragUIOverride.Caption = "松开以取消发送";
                args.DragUIOverride.IsGlyphVisible = true;
                args.Handled = true;
                return;
            }

            SetAlbumDropTarget(item, album);
            args.AcceptedOperation = DataPackageOperation.Copy;
            args.DragUIOverride.Caption = $"发送到相册：{album.Name}";
            args.DragUIOverride.IsGlyphVisible = true;
            args.Handled = true;
        };
        item.DragLeave += (_, _) => ClearAlbumDropTarget(item);
        item.Drop += async (_, args) =>
        {
            ClearAlbumDropTarget(item);
            if (!args.DataView.Contains(StandardDataFormats.StorageItems)) return;

            if (HingeDragMetadata.IsInternalRemoteFileDrag(args.DataView))
            {
                args.AcceptedOperation = DataPackageOperation.Copy;
                args.Handled = true;
                return;
            }

            var deviceId = AlbumDeviceId;
            var paths = await GetDroppedFilePathsAsync(args.DataView);
            if (paths.Count == 0) return;
            FilesDropped?.Invoke(
                this,
                new ComputerFilesDroppedEventArgs(paths, AlbumDestinationPath(album), deviceId));
            args.AcceptedOperation = DataPackageOperation.Copy;
            args.Handled = true;
        };
    }

    public string ResolveExternalDropDestination(Windows.Foundation.Point pagePoint)
    {
        if (_currentAlbum != null)
        {
            return AlbumDestinationPath(_currentAlbum);
        }

        if (AlbumsGrid.Visibility == Visibility.Visible)
        {
            // WM_DROPFILES gives us a client-pixel point, while WinUI hit
            // testing uses DIPs and the album GridView has its own visual
            // coordinate space. Check both the page and RootGrid spaces and
            // compare against the actual realized GridViewItem bounds. This
            // keeps Explorer drops working when EnableLUA remains disabled.
            var rootPoints = new List<Windows.Foundation.Point> { pagePoint };
            try
            {
                rootPoints.Add(TransformToRootPoint(pagePoint));
            }
            catch
            {
                // The page can be between navigation states; the first point
                // is still useful for the normal loaded path.
            }

            foreach (var rootPoint in rootPoints)
            {
                var destination = FindAlbumDestinationAtRootPoint(rootPoint);
                if (destination != null) return destination;
            }
        }

        return "Pictures";
    }

    public void ShowExternalDropFeedback(string destination)
    {
        var label = string.IsNullOrWhiteSpace(destination)
            ? "相册"
            : destination.Replace("Pictures/", "相册：", StringComparison.OrdinalIgnoreCase);
        ShowDropFeedback("已识别投放位置，正在发送", label);
        _ = HideDropFeedbackLaterAsync();
    }

    public bool UpdateExternalDragPreview(Point pagePoint)
    {
        if (_currentAlbum != null)
        {
            ShowDropFeedback("释放以发送到当前相册", _currentAlbum.Name);
            return true;
        }

        if (AlbumsGrid.Visibility != Visibility.Visible) return false;

        try
        {
            var target = FindAlbumAtRootPoint(TransformToRootPoint(pagePoint));
            if (target == null) return false;

            SetAlbumDropTarget(target.Value.Item, target.Value.Album);
            return true;
        }
        catch
        {
            return false;
        }
    }

    public void ClearExternalDragPreview()
    {
        ClearAlbumDropTarget();
        HideDropFeedback();
    }

    private Windows.Foundation.Point TransformToRootPoint(Windows.Foundation.Point pagePoint) =>
        TransformToVisual(RootGrid).TransformPoint(pagePoint);

    private string? FindAlbumDestinationAtRootPoint(Windows.Foundation.Point rootPoint)
    {
        for (var index = 0; index < AlbumsGrid.Items.Count; index++)
        {
            if (AlbumsGrid.ContainerFromIndex(index) is not GridViewItem item ||
                item.Tag is not RemotePhotoAlbum album ||
                item.ActualWidth <= 0 || item.ActualHeight <= 0)
            {
                continue;
            }

            try
            {
                var topLeft = item.TransformToVisual(RootGrid).TransformPoint(
                    new Windows.Foundation.Point(0, 0));
                var bounds = new Windows.Foundation.Rect(
                    topLeft,
                    new Windows.Foundation.Size(item.ActualWidth, item.ActualHeight));
                if (bounds.Contains(rootPoint))
                {
                    return AlbumDestinationPath(album);
                }
            }
            catch
            {
                // Ignore a container that is being recycled during layout.
            }
        }

        foreach (var element in VisualTreeHelper.FindElementsInHostCoordinates(rootPoint, RootGrid))
        {
            if (element is GridViewItem { Tag: RemotePhotoAlbum album })
            {
                return AlbumDestinationPath(album);
            }
        }

        return null;
    }

    private void RootGrid_DragOver(object sender, DragEventArgs e)
    {
        if (!e.DataView.Contains(StandardDataFormats.StorageItems))
        {
            e.AcceptedOperation = DataPackageOperation.None;
            ClearAlbumDropTarget();
            return;
        }

        if (HingeDragMetadata.IsInternalRemoteFileDrag(e.DataView))
        {
            e.AcceptedOperation = DataPackageOperation.Copy;
            e.DragUIOverride.Caption = "松开以取消发送";
            e.DragUIOverride.IsGlyphVisible = true;
            e.Handled = true;
            return;
        }

        if (_currentAlbum == null && AlbumsGrid.Visibility == Visibility.Visible)
        {
            if (UpdateExternalDragPreview(e.GetPosition(this)))
            {
                e.AcceptedOperation = DataPackageOperation.Copy;
                e.DragUIOverride.Caption = "发送到当前相册";
                e.DragUIOverride.IsGlyphVisible = true;
                e.Handled = true;
                return;
            }

            ClearAlbumDropTarget();
            HideDropFeedback();
            e.AcceptedOperation = DataPackageOperation.None;
            return;
        }

        if (_currentAlbum == null)
        {
            e.AcceptedOperation = DataPackageOperation.None;
            return;
        }

        e.AcceptedOperation = DataPackageOperation.Copy;
        e.DragUIOverride.Caption = $"发送到相册：{_currentAlbum.Name}";
        e.DragUIOverride.IsGlyphVisible = true;
        ShowDropFeedback("释放以发送到当前相册", _currentAlbum.Name);
        e.Handled = true;
    }

    private void RootGrid_DragLeave(object sender, DragEventArgs e)
    {
        ClearAlbumDropTarget();
        HideDropFeedback();
    }

    private async void RootGrid_Drop(object sender, DragEventArgs e)
    {
        var album = _currentAlbum;
        ClearAlbumDropTarget();
        HideDropFeedback();
        if (album == null || !e.DataView.Contains(StandardDataFormats.StorageItems)) return;

        if (HingeDragMetadata.IsInternalRemoteFileDrag(e.DataView))
        {
            e.AcceptedOperation = DataPackageOperation.Copy;
            e.Handled = true;
            return;
        }

        var deviceId = AlbumDeviceId;
        var paths = await GetDroppedFilePathsAsync(e.DataView);
        if (paths.Count == 0) return;
        FilesDropped?.Invoke(
            this,
            new ComputerFilesDroppedEventArgs(paths, AlbumDestinationPath(album), deviceId));
        e.AcceptedOperation = DataPackageOperation.Copy;
        e.Handled = true;
    }

    private void SetAlbumDropTarget(GridViewItem item, RemotePhotoAlbum album)
    {
        if (_dropTargetAlbumItem != item)
        {
            if (_dropTargetAlbumItem != null) _dropTargetAlbumItem.Opacity = 1;
            _dropTargetAlbumItem = item;
        }

        item.Opacity = 0.72;
        ShowDropFeedback("释放以发送到相册", $"{album.Name} · {AlbumDestinationPath(album)}");
    }

    private (GridViewItem Item, RemotePhotoAlbum Album)? FindAlbumAtRootPoint(
        Windows.Foundation.Point rootPoint)
    {
        for (var index = 0; index < AlbumsGrid.Items.Count; index++)
        {
            if (AlbumsGrid.ContainerFromIndex(index) is not GridViewItem item ||
                item.Tag is not RemotePhotoAlbum album ||
                item.ActualWidth <= 0 || item.ActualHeight <= 0)
            {
                continue;
            }

            try
            {
                var topLeft = item.TransformToVisual(RootGrid).TransformPoint(
                    new Windows.Foundation.Point(0, 0));
                var bounds = new Windows.Foundation.Rect(
                    topLeft,
                    new Windows.Foundation.Size(item.ActualWidth, item.ActualHeight));
                if (bounds.Contains(rootPoint)) return (item, album);
            }
            catch
            {
                // Ignore a container that is being recycled during layout.
            }
        }

        foreach (var element in VisualTreeHelper.FindElementsInHostCoordinates(rootPoint, RootGrid))
        {
            if (element is GridViewItem { Tag: RemotePhotoAlbum album } item)
            {
                return (item, album);
            }
        }

        return null;
    }

    private void ClearAlbumDropTarget(GridViewItem? item = null)
    {
        if (item != null && _dropTargetAlbumItem != item) return;
        if (_dropTargetAlbumItem != null) _dropTargetAlbumItem.Opacity = 1;
        _dropTargetAlbumItem = null;
    }

    private static async Task<IReadOnlyList<string>> GetDroppedFilePathsAsync(DataPackageView dataView)
    {
        var items = await dataView.GetStorageItemsAsync();
        return items
            .OfType<StorageFile>()
            .Select(file => file.Path)
            .Where(path => !string.IsNullOrWhiteSpace(path) && File.Exists(path))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToArray();
    }

    private static string AlbumDestinationPath(RemotePhotoAlbum album)
    {
        var name = album.Name.Trim();
        if (name.Equals("微信", StringComparison.OrdinalIgnoreCase) ||
            name.Equals("WeiXin", StringComparison.OrdinalIgnoreCase) ||
            name.Equals("WeChat", StringComparison.OrdinalIgnoreCase))
        {
            return "Pictures/WeiXin";
        }

        if (name.Equals("QQ", StringComparison.OrdinalIgnoreCase))
        {
            return "Pictures/QQ";
        }

        var relativePath = album.RelativePath
            .Replace('\\', '/')
            .Trim('/');
        if (relativePath.Length > 0 &&
            !relativePath.Split('/').Any(segment => segment is "." or ".." || segment.Contains(':')))
        {
            return relativePath;
        }

        var safeName = string.Concat(name.Select(character =>
            Path.GetInvalidFileNameChars().Contains(character) ? '_' : character)).Trim();
        return string.IsNullOrWhiteSpace(safeName)
            ? "Pictures"
            : $"Pictures/{safeName}";
    }

    private void ShowDropFeedback(string title, string subtitle)
    {
        DropHintTitle.Text = title;
        DropHintSubtitle.Text = subtitle;
        DropHintOverlay.Visibility = Visibility.Visible;
        if (_dropFeedbackVisible) return;
        _dropFeedbackVisible = true;
        DropHintOverlay.Opacity = 0;
        var storyboard = new Storyboard();
        var fade = new DoubleAnimation
        {
            To = 0.96,
            Duration = new Duration(TimeSpan.FromMilliseconds(150))
        };
        Storyboard.SetTarget(fade, DropHintOverlay);
        Storyboard.SetTargetProperty(fade, "Opacity");
        storyboard.Children.Add(fade);
        storyboard.Begin();
    }

    private void HideDropFeedback()
    {
        if (!_dropFeedbackVisible && DropHintOverlay.Visibility == Visibility.Collapsed) return;
        _dropFeedbackVisible = false;
        DropHintOverlay.Opacity = 0;
        DropHintOverlay.Visibility = Visibility.Collapsed;
    }

    private async Task HideDropFeedbackLaterAsync()
    {
        await Task.Delay(1400);
        DispatcherQueue.TryEnqueue(HideDropFeedback);
    }

    private void ConfigurePhotoDrag(GridViewItem item, RemotePhotoItem photo)
    {
        item.CanDrag = true;
        item.DragStarting += (_, args) =>
        {
            var connection = (_connectionProvider is null ? _connection : _connectionProvider());
            if (_client == null || connection?.IsSessionReady != true ||
                string.IsNullOrWhiteSpace(photo.Uri))
            {
                args.Cancel = true;
                return;
            }

            try
            {
                InternalRemoteDragStarted?.Invoke(this, EventArgs.Empty);
                args.Data.Properties[HingeDragMetadata.InternalRemoteFile] = true;
                args.Data.RequestedOperation = DataPackageOperation.Copy;
                args.Data.Properties.Title = photo.Name;
                args.Data.SetDataProvider(
                    StandardDataFormats.StorageItems,
                    request => ProvidePhotoStorageItemsAsync(
                        request,
                        connection,
                        photo.Uri,
                        photo.Name));
            }
            catch
            {
                args.Cancel = true;
            }
        };
    }

    private async void ProvidePhotoStorageItemsAsync(
        DataProviderRequest request,
        SessionConnection connection,
        string uri,
        string displayName)
    {
        var deferral = request.GetDeferral();
        try
        {
            var bytes = await _client!.LoadPhotoBytesAsync(connection, uri);
            if (bytes is not { Length: > 0 })
            {
                request.SetData(Array.Empty<StorageFile>());
                return;
            }

            var cacheDirectory = Path.Combine(Path.GetTempPath(), "Hinge", "DragCache");
            Directory.CreateDirectory(cacheDirectory);
            var safeName = string.Join("_", displayName.Split(Path.GetInvalidFileNameChars()));
            if (string.IsNullOrWhiteSpace(safeName)) safeName = "手机图片.jpg";
            var tempPath = Path.Combine(cacheDirectory, $"{Guid.NewGuid():N}_{safeName}");
            await File.WriteAllBytesAsync(tempPath, bytes);
            var file = await StorageFile.GetFileFromPathAsync(tempPath);
            request.SetData(new[] { file });
        }
        catch
        {
            request.SetData(Array.Empty<StorageFile>());
        }
        finally
        {
            deferral.Complete();
        }
    }

    private void BackButton_Click(object sender, RoutedEventArgs e) => _ = LoadAlbumsAsync();

    public void RefreshCurrentView()
    {
        if (_currentAlbum is { } album) _ = LoadAlbumAsync(album);
        else if (_timelineMode) _ = LoadTimelineAsync();
        else _ = LoadAlbumsAsync();
    }

    private void RefreshButton_Click(object sender, RoutedEventArgs e) => RefreshCurrentView();

    private (Grid Tile, Image Image) BuildAlbumTile(RemotePhotoAlbum album)
    {
        var image = new Image { Height = 170, Stretch = Microsoft.UI.Xaml.Media.Stretch.UniformToFill };
        var tile = new Grid { Width = 230, MinHeight = 230 };
        tile.RowDefinitions.Add(new RowDefinition { Height = new GridLength(170) });
        tile.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        tile.Children.Add(new Border { Background = ThemeBrushes.MutedSurface(this), Child = image });
        var details = new StackPanel { Spacing = 3, Padding = new Thickness(8, 8, 8, 8) };
        details.Children.Add(new TextBlock { Text = album.Name, Style = (Style)Application.Current.Resources["HingeM3RowTitleStyle"], TextTrimming = TextTrimming.CharacterEllipsis });
        var albumSummary = $"{album.Count} 张图片";
        if (album.TotalSizeBytes > 0) albumSummary += $" · {FormatBytes(album.TotalSizeBytes)}";
        details.Children.Add(ThemeBrushes.Text(new TextBlock { Text = albumSummary, Foreground = ThemeBrushes.Secondary(this) }, "HingeM3SupportingStyle"));
        Grid.SetRow(details, 1);
        tile.Children.Add(details);
        return (tile, image);
    }

    private (Grid Tile, Image Image) BuildPhotoTile(RemotePhotoItem photo)
    {
        var image = new Image { Width = 190, Height = 150, Stretch = Microsoft.UI.Xaml.Media.Stretch.UniformToFill };
        var tile = new StackPanel { Width = 190, Spacing = 6 };
        tile.Children.Add(new Border { Background = ThemeBrushes.MutedSurface(this), Child = image });
        tile.Children.Add(new TextBlock { Text = photo.Name, Style = (Style)Application.Current.Resources["HingeM3BodyStyle"], TextTrimming = TextTrimming.CharacterEllipsis });
        return (new Grid { Children = { tile } }, image);
    }

    private async Task RenderPhotoTilesAsync(int version)
    {
        var selectedKeys = IsPhotoSelectionMode
            ? GetSelectedPhotos()
                .Select(photo => string.IsNullOrWhiteSpace(photo.Id) ? photo.Uri : photo.Id)
                .ToHashSet(StringComparer.OrdinalIgnoreCase)
            : new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        PhotosGrid.Items.Clear();
        var filtered = string.IsNullOrWhiteSpace(_searchQuery)
            ? _loadedPhotos
            : _loadedPhotos.Where(p => p.Name.Contains(_searchQuery, StringComparison.OrdinalIgnoreCase)).ToList();
        if (_loadedPhotos.Count > 0 && filtered.Count == 0)
        {
            PhotosGrid.Items.Add(new HandCursorGridViewItem
            {
                IsHitTestVisible = false,
                Content = ThemeBrushes.Text(new TextBlock
                {
                    Text = "未找到匹配的图片。",
                    Padding = new Thickness(16, 24, 16, 24),
                    Foreground = ThemeBrushes.Secondary(this)
                })
            });
            return;
        }
        await AddPhotoTilesAsync(SortPhotos(filtered).ToList(), version);

        if (IsPhotoSelectionMode && selectedKeys.Count > 0)
        {
            foreach (var item in PhotosGrid.Items.OfType<GridViewItem>())
            {
                if (item.Tag is not RemotePhotoItem photo) continue;
                var key = string.IsNullOrWhiteSpace(photo.Id) ? photo.Uri : photo.Id;
                if (selectedKeys.Contains(key))
                {
                    PhotosGrid.SelectedItems.Add(item);
                }
            }
            UpdatePhotoSelectionSummary();
        }
    }

    private async Task AddPhotoTilesAsync(
        IReadOnlyList<RemotePhotoItem> photos,
        int version)
    {
        int thumbnailCount = 0;
        int itemCount = 0;
        foreach (var photo in photos)
        {
            if (version != _loadVersion) return;

            var (tile, image) = BuildPhotoTile(photo);
            var item = new HandCursorGridViewItem { Tag = photo, Content = tile };
            item.AddHandler(UIElement.TappedEvent, new TappedEventHandler(PhotoItem_Tapped), handledEventsToo: true);
            item.RightTapped += PhotoItem_RightTapped;
            item.KeyDown += PhotoItem_KeyDown;
            ConfigurePhotoDrag(item, photo);
            PhotosGrid.Items.Add(item);
            if (thumbnailCount++ < InitialThumbnailBudget)
            {
                _ = LoadIntoImageAsync(image, photo.Uri, thumbnail: true, version);
            }

            // Yield between small UI batches. This lets WinUI measure/render the
            // virtualized GridView while a large album is still being appended,
            // instead of blocking the dispatcher for the entire album.
            if (++itemCount % UiBatchSize == 0)
            {
                await Task.Yield();
            }
        }
    }

    private async Task LoadIntoImageAsync(Image image, string uri, bool thumbnail, int version)
    {
        if (_client == null || version != _loadVersion) return;
        var connection = (_connectionProvider is null ? _connection : _connectionProvider());
        if (connection?.IsSessionReady != true || string.IsNullOrWhiteSpace(uri)) return;
        await _thumbnailGate.WaitAsync();
        try
        {
            if (version != _loadVersion) return;
            var bytes = await _client.LoadPhotoThumbnailBytesAsync(connection, uri);
            if (version != _loadVersion || bytes == null) return;
            await SetImageSourceAsync(image, bytes);
        }
        catch
        {
            // A missing thumbnail leaves the tile usable; the full preview reports its own error.
        }
        finally
        {
            _thumbnailGate.Release();
        }
    }

    private static async Task SetImageSourceAsync(Image image, byte[] bytes)
    {
        using var stream = new InMemoryRandomAccessStream();
        await stream.WriteAsync(bytes.AsBuffer());
        stream.Seek(0);
        var bitmap = new BitmapImage();
        await bitmap.SetSourceAsync(stream);
        image.Source = bitmap;
    }

    private void SetStatus(string title, string message, InfoBarSeverity severity)
    {
        StatusInfoBar.IsOpen = true;
        StatusInfoBar.Title = title;
        StatusInfoBar.Message = message;
        StatusInfoBar.Severity = severity;
        StatusInfoBar.IconSource = severity == InfoBarSeverity.Informational
            ? new FontIconSource { Glyph = "\uE946", FontFamily = new FontFamily("Segoe MDL2 Assets"), FontSize = 20, Foreground = ThemeBrushes.AccentText(this) }
            : null;
    }

    private static string FormatTime(long milliseconds)
    {
        if (milliseconds <= 0) return "时间未知";
        return DateTimeOffset.FromUnixTimeMilliseconds(milliseconds).ToLocalTime().ToString("yyyy/M/d HH:mm");
    }

    private static string FormatBytes(long bytes)
    {
        if (bytes < 1024) return $"{bytes} B";
        if (bytes < 1024 * 1024) return $"{bytes / 1024d:0.0} KB";
        if (bytes < 1024L * 1024L * 1024L) return $"{bytes / 1024d / 1024d:0.0} MB";
        return $"{bytes / 1024d / 1024d / 1024d:0.0} GB";
    }
}
