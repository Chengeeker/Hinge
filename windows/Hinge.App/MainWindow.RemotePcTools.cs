using System.Diagnostics;
using System.Text.Json;
using Hinge.Core;

namespace Hinge.App;

public sealed partial class MainWindow
{
    private static readonly string[] IgnoredShortcutTokens =
    {
        "uninstall", "卸载", "readme", "help", "帮助", "manual", "文档",
        "license", "website", "主页", "visit ", "release notes", "更新日志",
    };

    private async Task<bool> TryHandleRemotePcControlAsync(SessionConnection connection, ProtocolFrame frame)
    {
        if (frame.Payload.Length > 8192 || connection.RemoteDeviceId is not { } peerId)
            return false;

        using var document = JsonDocument.Parse(frame.Payload);
        var root = document.RootElement;
        var action = root.TryGetProperty("action", out var actionProp) ? actionProp.GetString() : null;
        if (action is not ("pcApps" or "pcLaunchApp" or "pcBrowse" or "pcDownload" or "pcReceiveInfo"))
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
