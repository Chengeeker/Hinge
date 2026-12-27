using System.Collections.Concurrent;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Text;
using System.Text.Json;
using Hinge.Core;
using Microsoft.Win32;
using Windows.Graphics.Imaging;
using Windows.Storage.Streams;

namespace Hinge.App;

public sealed partial class MainWindow
{
    private static readonly string[] IgnoredShortcutTokens =
    {
        "uninstall", "卸载", "readme", "help", "帮助", "manual", "文档",
        "license", "website", "主页", "visit ", "release notes", "更新日志",
    };

    private static readonly ConcurrentDictionary<string, string> AppIconCache = new(StringComparer.OrdinalIgnoreCase);
    private static string _cachedWallpaperKey = "";
    private static string _cachedWallpaperBase64 = "";

    private async Task<bool> TryHandleRemotePcControlAsync(SessionConnection connection, ProtocolFrame frame)
    {
        if (frame.Payload.Length > 16384 || connection.RemoteDeviceId is not { } peerId)
            return false;

        using var document = JsonDocument.Parse(frame.Payload);
        var root = document.RootElement;
        var action = root.TryGetProperty("action", out var actionProp) ? actionProp.GetString() : null;
        if (action is not ("pcApps" or "pcAppIcons" or "pcLaunchApp" or "pcBrowse" or "pcDownload" or "pcReceiveInfo" or "pcWallpaper"))
            return false;

        var requestId = root.TryGetProperty("requestId", out var idProp) ? idProp.GetString() ?? "" : "";
        if (requestId.Length is < 1 or > 64)
            return true;

        if (!_trustStore.IsTrusted(peerId))
        {
            await SendPcControlReplyAsync(connection, new
            {
                action,
                requestId,
                ok = false,
                error = "请先在局域网配对并信任此手机",
            });
            return true;
        }

        switch (action)
        {
            case "pcReceiveInfo":
                await SendPcControlReplyAsync(connection, new
                {
                    action,
                    requestId,
                    ok = true,
                    receiveDir = LoadReceiveDirectory(),
                });
                return true;

            case "pcWallpaper":
                var knownVersion = root.TryGetProperty("knownVersion", out var verProp) ? verProp.GetString() ?? "" : "";
                var wallpaperReply = await ReadDesktopWallpaperReplyAsync(action, requestId, knownVersion);
                await SendPcControlReplyAsync(connection, wallpaperReply);
                return true;

            case "pcApps":
                var apps = await Task.Run(EnumerateWindowsStartApps);
                await SendPcControlReplyAsync(connection, new
                {
                    action,
                    requestId,
                    ok = true,
                    apps,
                });
                return true;

            case "pcAppIcons":
                var requestedPaths = new List<string>();
                if (root.TryGetProperty("paths", out var pathsProp) && pathsProp.ValueKind == JsonValueKind.Array)
                {
                    foreach (var item in pathsProp.EnumerateArray())
                    {
                        if (requestedPaths.Count >= 40) break;
                        var p = item.GetString();
                        if (!string.IsNullOrWhiteSpace(p)) requestedPaths.Add(p);
                    }
                }
                var icons = await ExtractShortcutIconsAsync(requestedPaths);
                await SendPcControlReplyAsync(connection, new
                {
                    action,
                    requestId,
                    ok = true,
                    icons,
                });
                return true;

            case "pcLaunchApp":
                var appPath = root.TryGetProperty("path", out var appPathProp) ? appPathProp.GetString() ?? "" : "";
                var launchError = TryLaunchStartMenuShortcut(appPath);
                await SendPcControlReplyAsync(connection, new
                {
                    action,
                    requestId,
                    ok = launchError == null,
                    error = launchError ?? "",
                });
                return true;

            case "pcBrowse":
                var browsePath = root.TryGetProperty("path", out var browsePathProp) ? browsePathProp.GetString() ?? "" : "";
                var browseReply = await Task.Run(() => BrowsePcPath(action, requestId, browsePath));
                await SendPcControlReplyAsync(connection, browseReply);
                return true;

            case "pcDownload":
                var filePath = root.TryGetProperty("path", out var filePathProp) ? filePathProp.GetString() ?? "" : "";
                await HandlePcDownloadAsync(connection, action, requestId, filePath);
                return true;

            default:
                return false;
        }
    }

    private static Task SendPcControlReplyAsync(SessionConnection connection, object payload) =>
        connection.SendFrameAsync(MessageType.DesktopControl, JsonSerializer.SerializeToUtf8Bytes(payload));

    private static string ResolveWindowsWallpaperPath()
    {
        try
        {
            var buffer = new StringBuilder(1024);
            if (SystemParametersInfo(SpiGetDeskWallpaper, (uint)buffer.Capacity, buffer, 0))
            {
                var path = buffer.ToString().Trim();
                if (!string.IsNullOrWhiteSpace(path) && File.Exists(path))
                    return path;
            }
        }
        catch { }

        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(@"Control Panel\Desktop");
            var path = (key?.GetValue("WallPaper") as string)?.Trim() ?? "";
            if (!string.IsNullOrWhiteSpace(path) && File.Exists(path))
                return path;
        }
        catch { }

        // Windows 11/10 fallback: TranscodedWallpaper in AppData\Roaming\Microsoft\Windows\Themes
        try
        {
            var transcoded = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "Microsoft", "Windows", "Themes", "TranscodedWallpaper");
            if (File.Exists(transcoded)) return transcoded;
        }
        catch { }

        return "";
    }

    private static async Task<object> ReadDesktopWallpaperReplyAsync(string action, string requestId, string knownVersion)
    {
        var wallpaperPath = ResolveWindowsWallpaperPath();
        if (string.IsNullOrWhiteSpace(wallpaperPath))
            return new { action, requestId, ok = false, error = "未找到桌面壁纸" };

        FileInfo info;
        try { info = new FileInfo(wallpaperPath); }
        catch { return new { action, requestId, ok = false, error = "无法读取桌面壁纸" }; }

        var version = $"{info.LastWriteTimeUtc.Ticks}-{info.Length}";
        if (!string.IsNullOrEmpty(knownVersion) && string.Equals(knownVersion, version, StringComparison.Ordinal))
            return new { action, requestId, ok = true, version, unchanged = true };

        var cacheKey = $"{wallpaperPath}|{version}";
        if (string.Equals(_cachedWallpaperKey, cacheKey, StringComparison.Ordinal) && !string.IsNullOrEmpty(_cachedWallpaperBase64))
            return new { action, requestId, ok = true, version, imageBase64 = _cachedWallpaperBase64 };

        try
        {
            using var fileStream = File.OpenRead(wallpaperPath);
            using var input = fileStream.AsRandomAccessStream();
            var decoder = await BitmapDecoder.CreateAsync(input);

            const double maxW = 720.0;
            const double maxH = 405.0;
            var srcW = (double)decoder.PixelWidth;
            var srcH = (double)decoder.PixelHeight;
            if (srcW <= 0 || srcH <= 0)
                return new { action, requestId, ok = false, error = "壁纸尺寸无效" };

            var scale = Math.Min(1.0, Math.Min(maxW / srcW, maxH / srcH));
            var dstW = Math.Max(1u, (uint)Math.Round(srcW * scale));
            var dstH = Math.Max(1u, (uint)Math.Round(srcH * scale));

            var transform = new BitmapTransform
            {
                ScaledWidth = dstW,
                ScaledHeight = dstH,
                InterpolationMode = BitmapInterpolationMode.Linear,
            };
            var pixelData = await decoder.GetPixelDataAsync(
                BitmapPixelFormat.Bgra8,
                BitmapAlphaMode.Ignore,
                transform,
                ExifOrientationMode.RespectExifOrientation,
                ColorManagementMode.DoNotColorManage);

            using var output = new InMemoryRandomAccessStream();
            var props = new BitmapPropertySet
            {
                ["ImageQuality"] = new BitmapTypedValue(0.76f, Windows.Foundation.PropertyType.Single),
            };
            var encoder = await BitmapEncoder.CreateAsync(BitmapEncoder.JpegEncoderId, output, props);
            encoder.SetPixelData(
                BitmapPixelFormat.Bgra8,
                BitmapAlphaMode.Ignore,
                dstW,
                dstH,
                96,
                96,
                pixelData.DetachPixelData());
            await encoder.FlushAsync();

            var bytes = new byte[output.Size];
            using var reader = output.GetInputStreamAt(0);
            await reader.ReadAsync(bytes.AsBuffer(), (uint)bytes.Length, InputStreamOptions.None);
            var base64 = Convert.ToBase64String(bytes);
            _cachedWallpaperKey = cacheKey;
            _cachedWallpaperBase64 = base64;
            return new { action, requestId, ok = true, version, imageBase64 = base64 };
        }
        catch (Exception error)
        {
            return new { action, requestId, ok = false, error = $"读取壁纸失败：{error.Message}" };
        }
    }

    private static Task<Dictionary<string, string>> ExtractShortcutIconsAsync(IReadOnlyList<string> paths)
    {
        var tcs = new TaskCompletionSource<Dictionary<string, string>>(TaskCreationOptions.RunContinuationsAsynchronously);
        var thread = new Thread(() =>
        {
            try
            {
                var roots = StartMenuRoots();
                var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                foreach (var raw in paths)
                {
                    if (string.IsNullOrWhiteSpace(raw)) continue;
                    string fullPath;
                    try { fullPath = Path.GetFullPath(raw.Trim()); }
                    catch { continue; }
                    if (!fullPath.EndsWith(".lnk", StringComparison.OrdinalIgnoreCase) ||
                        !IsInsideStartMenu(fullPath, roots) || !File.Exists(fullPath))
                        continue;

                    var info = new FileInfo(fullPath);
                    var key = $"{fullPath}|{info.LastWriteTimeUtc.Ticks}";
                    if (AppIconCache.TryGetValue(key, out var cached))
                    {
                        if (!string.IsNullOrEmpty(cached)) result[fullPath] = cached;
                        continue;
                    }

                    var pngBase64 = ExtractShellIconPngBase64(fullPath, 48);
                    AppIconCache[key] = pngBase64 ?? "";
                    if (!string.IsNullOrEmpty(pngBase64)) result[fullPath] = pngBase64;
                }
                tcs.TrySetResult(result);
            }
            catch (Exception error)
            {
                tcs.TrySetException(error);
            }
        })
        {
            IsBackground = true,
        };
        thread.SetApartmentState(ApartmentState.STA);
        thread.Start();
        return tcs.Task;
    }

    private static string? ExtractShellIconPngBase64(string path, int size)
    {
        IntPtr hBitmap = IntPtr.Zero;
        IShellItemImageFactory? factory = null;
        try
        {
            var iid = typeof(IShellItemImageFactory).GUID;
            if (SHCreateItemFromParsingName(path, IntPtr.Zero, ref iid, out var obj) != 0 || obj == null)
                return null;
            factory = obj as IShellItemImageFactory;
            if (factory == null) return null;
            if (factory.GetImage(new NativeSize { Width = size, Height = size }, SiigbfIconOnly, out hBitmap) != 0 ||
                hBitmap == IntPtr.Zero)
                return null;

            return EncodeHBitmapToPngBase64(hBitmap);
        }
        catch
        {
            return null;
        }
        finally
        {
            if (hBitmap != IntPtr.Zero) DeleteObject(hBitmap);
            if (factory != null) Marshal.ReleaseComObject(factory);
        }
    }

    private static string? EncodeHBitmapToPngBase64(IntPtr hBitmap)
    {
        if (GetObject(hBitmap, Marshal.SizeOf<NativeBitmap>(), out var bmp) == 0)
            return null;
        var width = bmp.bmWidth;
        var height = Math.Abs(bmp.bmHeight);
        if (width <= 0 || height <= 0 || width > 256 || height > 256)
            return null;

        var bi = new BitmapInfo
        {
            bmiHeader = new BitmapInfoHeader
            {
                biSize = (uint)Marshal.SizeOf<BitmapInfoHeader>(),
                biWidth = width,
                biHeight = -height, // top-down
                biPlanes = 1,
                biBitCount = 32,
                biCompression = 0, // BI_RGB
            },
        };

        var pixels = new byte[width * height * 4];
        var hdc = GetDC(IntPtr.Zero);
        try
        {
            var lines = GetDIBits(hdc, hBitmap, 0, (uint)height, pixels, ref bi, 0 /* DIB_RGB_COLORS */);
            if (lines == 0) return null;
        }
        finally
        {
            ReleaseDC(IntPtr.Zero, hdc);
        }

        // If all alpha bytes are zero (legacy opaque icons), force opaque alpha.
        var hasAlpha = false;
        for (int i = 3; i < pixels.Length; i += 4)
        {
            if (pixels[i] != 0) { hasAlpha = true; break; }
        }
        if (!hasAlpha)
        {
            for (int i = 3; i < pixels.Length; i += 4) pixels[i] = 255;
        }

        using var output = new InMemoryRandomAccessStream();
        var encoder = BitmapEncoder.CreateAsync(BitmapEncoder.PngEncoderId, output).AsTask().GetAwaiter().GetResult();
        encoder.SetPixelData(
            BitmapPixelFormat.Bgra8,
            BitmapAlphaMode.Premultiplied,
            (uint)width,
            (uint)height,
            96,
            96,
            pixels);
        encoder.FlushAsync().AsTask().GetAwaiter().GetResult();

        var bytes = new byte[output.Size];
        using var reader = output.GetInputStreamAt(0);
        reader.ReadAsync(bytes.AsBuffer(), (uint)bytes.Length, InputStreamOptions.None).AsTask().GetAwaiter().GetResult();
        return Convert.ToBase64String(bytes);
    }

    private const uint SpiGetDeskWallpaper = 0x0073;
    private const int SiigbfIconOnly = 0x00000004;

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool SystemParametersInfo(uint uiAction, uint uiParam, StringBuilder pvParam, uint fWinIni);

    [DllImport("shell32.dll", CharSet = CharSet.Unicode, PreserveSig = true)]
    private static extern int SHCreateItemFromParsingName(
        [MarshalAs(UnmanagedType.LPWStr)] string pszPath,
        IntPtr pbc,
        ref Guid riid,
        [MarshalAs(UnmanagedType.Interface)] out object ppv);

    [ComImport]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    [Guid("bcc18b79-ba16-442f-80c4-8a59c30c463b")]
    private interface IShellItemImageFactory
    {
        [PreserveSig]
        int GetImage(NativeSize size, int flags, out IntPtr phbm);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NativeSize { public int Width; public int Height; }

    [StructLayout(LayoutKind.Sequential)]
    private struct NativeBitmap
    {
        public int bmType;
        public int bmWidth;
        public int bmHeight;
        public int bmWidthBytes;
        public ushort bmPlanes;
        public ushort bmBitsPixel;
        public IntPtr bmBits;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct BitmapInfoHeader
    {
        public uint biSize;
        public int biWidth;
        public int biHeight;
        public ushort biPlanes;
        public ushort biBitCount;
        public uint biCompression;
        public uint biSizeImage;
        public int biXPelsPerMeter;
        public int biYPelsPerMeter;
        public uint biClrUsed;
        public uint biClrImportant;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct BitmapInfo
    {
        public BitmapInfoHeader bmiHeader;
        public uint bmiColors;
    }

    [DllImport("gdi32.dll")]
    private static extern bool DeleteObject(IntPtr hObject);

    [DllImport("gdi32.dll", EntryPoint = "GetObjectW")]
    private static extern int GetObject(IntPtr hObject, int nCount, out NativeBitmap lpObject);

    [DllImport("gdi32.dll")]
    private static extern int GetDIBits(IntPtr hdc, IntPtr hbmp, uint uStartScan, uint cScanLines,
        byte[] lpvBits, ref BitmapInfo lpbi, uint uUsage);

    [DllImport("user32.dll")]
    private static extern IntPtr GetDC(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern int ReleaseDC(IntPtr hWnd, IntPtr hDC);

    private static IReadOnlyList<string> StartMenuRoots()
    {
        var roots = new List<string>();
        foreach (var folder in new[] { Environment.SpecialFolder.CommonPrograms, Environment.SpecialFolder.Programs })
        {
            var path = Environment.GetFolderPath(folder);
            if (!string.IsNullOrWhiteSpace(path) && Directory.Exists(path))
                roots.Add(Path.GetFullPath(path));
        }
        return roots.Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
    }

    private static bool IsInsideStartMenu(string fullPath, IReadOnlyList<string> roots) =>
        roots.Any(root =>
            fullPath.StartsWith(root.TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar,
                StringComparison.OrdinalIgnoreCase));

    private static object[] EnumerateWindowsStartApps()
    {
        var roots = StartMenuRoots();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var results = new List<(string Name, string Path, string Folder)>();

        foreach (var root in roots)
        {
            IEnumerable<string> files;
            try
            {
                files = Directory.EnumerateFiles(root, "*.lnk", SearchOption.AllDirectories);
            }
            catch
            {
                continue;
            }

            foreach (var file in files)
            {
                if (results.Count >= 220) break;
                var name = Path.GetFileNameWithoutExtension(file).Trim();
                if (string.IsNullOrWhiteSpace(name)) continue;
                if (IgnoredShortcutTokens.Any(token => name.Contains(token, StringComparison.OrdinalIgnoreCase)))
                    continue;
                if (!seen.Add(name)) continue;

                var fullPath = Path.GetFullPath(file);
                var dir = Path.GetDirectoryName(fullPath) ?? "";
                var folderName = dir.Equals(root, StringComparison.OrdinalIgnoreCase)
                    ? ""
                    : Path.GetFileName(dir);
                results.Add((name, fullPath, folderName));
            }
        }

        return results
            .OrderBy(item => item.Name, StringComparer.CurrentCultureIgnoreCase)
            .Select(item => (object)new
            {
                id = item.Path,
                name = item.Name,
                path = item.Path,
                folder = item.Folder,
            })
            .ToArray();
    }

    private static string? TryLaunchStartMenuShortcut(string requestedPath)
    {
        if (string.IsNullOrWhiteSpace(requestedPath)) return "未指定应用";
        string fullPath;
        try
        {
            fullPath = Path.GetFullPath(requestedPath.Trim());
        }
        catch
        {
            return "应用路径无效";
        }
        if (!fullPath.EndsWith(".lnk", StringComparison.OrdinalIgnoreCase))
            return "仅支持启动开始菜单中的 Windows 应用";
        if (!IsInsideStartMenu(fullPath, StartMenuRoots()))
            return "仅允许启动开始菜单中的应用";
        if (!File.Exists(fullPath))
            return "应用快捷方式已不存在，请重新刷新列表";

        try
        {
            Process.Start(new ProcessStartInfo(fullPath) { UseShellExecute = true });
            return null;
        }
        catch (Exception error)
        {
            return $"启动失败：{error.Message}";
        }
    }

    private static object BrowsePcPath(string action, string requestId, string requestedPath)
    {
        var receiveDir = LoadReceiveDirectory();
        if (string.IsNullOrWhiteSpace(requestedPath))
        {
            var items = new List<object>();
            void AddShortcut(string label, string dir)
            {
                if (!string.IsNullOrWhiteSpace(dir) && Directory.Exists(dir))
                {
                    items.Add(new
                    {
                        name = label,
                        path = Path.GetFullPath(dir),
                        isDirectory = true,
                        isShortcut = true,
                        sizeBytes = 0L,
                        modifiedAt = 0L,
                    });
                }
            }

            AddShortcut("桌面", Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory));
            AddShortcut("下载", Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads"));
            AddShortcut("文档", Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments));
            AddShortcut("Hinge 接收目录", receiveDir);

            foreach (var drive in DriveInfo.GetDrives())
            {
                try
                {
                    if (!drive.IsReady) continue;
                    var label = string.IsNullOrWhiteSpace(drive.VolumeLabel)
                        ? $"本地磁盘 ({drive.Name.TrimEnd('\\')})"
                        : $"{drive.VolumeLabel} ({drive.Name.TrimEnd('\\')})";
                    items.Add(new
                    {
                        name = label,
                        path = drive.RootDirectory.FullName,
                        isDirectory = true,
                        isDrive = true,
                        sizeBytes = drive.TotalSize,
                        modifiedAt = 0L,
                    });
                }
                catch
                {
                    // Skip inaccessible drives.
                }
            }

            return new
            {
                action,
                requestId,
                ok = true,
                path = "",
                parent = "",
                receiveDir,
                items,
            };
        }

        string fullPath;
        try
        {
            fullPath = Path.GetFullPath(requestedPath.Trim());
        }
        catch
        {
            return new { action, requestId, ok = false, error = "路径无效", receiveDir };
        }

        if (!Path.IsPathRooted(fullPath) || !Directory.Exists(fullPath))
            return new { action, requestId, ok = false, error = "目录不存在或无法访问", receiveDir };

        var parent = Directory.GetParent(fullPath)?.FullName ?? "";
        var dirEntries = new List<object>();
        var fileEntries = new List<object>();

        try
        {
            foreach (var entry in new DirectoryInfo(fullPath).EnumerateFileSystemInfos())
            {
                if (dirEntries.Count + fileEntries.Count >= 500) break;
                if ((entry.Attributes & FileAttributes.System) != 0 &&
                    (entry.Attributes & FileAttributes.Hidden) != 0)
                    continue;
                try
                {
                    if (entry is DirectoryInfo)
                    {
                        dirEntries.Add(new
                        {
                            name = entry.Name,
                            path = entry.FullName,
                            isDirectory = true,
                            sizeBytes = 0L,
                            modifiedAt = new DateTimeOffset(entry.LastWriteTimeUtc).ToUnixTimeMilliseconds(),
                        });
                    }
                    else if (entry is FileInfo file)
                    {
                        fileEntries.Add(new
                        {
                            name = file.Name,
                            path = file.FullName,
                            isDirectory = false,
                            sizeBytes = file.Length,
                            modifiedAt = new DateTimeOffset(file.LastWriteTimeUtc).ToUnixTimeMilliseconds(),
                        });
                    }
                }
                catch
                {
                    // Skip entries whose metadata cannot be read.
                }
            }
        }
        catch (Exception error)
        {
            return new { action, requestId, ok = false, error = $"无法读取目录：{error.Message}", receiveDir };
        }

        var combined = dirEntries.Concat(fileEntries).ToArray();
        return new
        {
            action,
            requestId,
            ok = true,
            path = fullPath,
            parent,
            receiveDir,
            items = combined,
        };
    }

    private async Task HandlePcDownloadAsync(SessionConnection connection, string action, string requestId, string requestedPath)
    {
        if (string.IsNullOrWhiteSpace(requestedPath))
        {
            await SendPcControlReplyAsync(connection, new { action, requestId, ok = false, error = "未指定文件" });
            return;
        }

        string fullPath;
        try
        {
            fullPath = Path.GetFullPath(requestedPath.Trim());
        }
        catch
        {
            await SendPcControlReplyAsync(connection, new { action, requestId, ok = false, error = "文件路径无效" });
            return;
        }

        if (!Path.IsPathRooted(fullPath) || !File.Exists(fullPath))
        {
            await SendPcControlReplyAsync(connection, new { action, requestId, ok = false, error = "文件不存在" });
            return;
        }

        var info = new FileInfo(fullPath);
        await SendPcControlReplyAsync(connection, new
        {
            action,
            requestId,
            ok = true,
            fileName = info.Name,
            sizeBytes = info.Length,
        });

        DispatcherQueue.TryEnqueue(async () =>
        {
            try
            {
                await SendFilesToConnectionAsync(connection, new[] { fullPath }, string.Empty,
                    CancellationToken.None, showFailureDialog: false);
            }
            catch (Exception error)
            {
                StatusText.Text = $"发送到手机失败：{error.Message}";
            }
        });
    }
}
