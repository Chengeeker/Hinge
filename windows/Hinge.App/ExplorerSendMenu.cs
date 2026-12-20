using System.Security.Cryptography;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32;

namespace Hinge.App;

internal readonly record struct ExplorerSendDevice(string DeviceId, string Name, bool AllowRelay = false);

internal sealed record ShellSendRequest(
    string DeviceId,
    IReadOnlyList<string> FilePaths,
    bool AllowRelay = false)
{
    private const string ShellSendArgument = "--shell-send";
    private const string DeviceIdArgument = "--device-id";

    public static bool IsMarked(string? arguments)
    {
        return ParseArguments(arguments).Any(argument =>
            string.Equals(argument, ShellSendArgument, StringComparison.OrdinalIgnoreCase));
    }

    public static bool TryParse(string? arguments, out ShellSendRequest? request)
    {
        request = null;
        var parsed = ParseArguments(arguments);
        var markerIndex = parsed.FindIndex(argument =>
            string.Equals(argument, ShellSendArgument, StringComparison.OrdinalIgnoreCase));
        if (markerIndex < 0) return false;

        string? deviceId = null;
        bool allowRelay = false;
        var pathStart = markerIndex + 1;
        for (var index = pathStart; index < parsed.Count; index++)
        {
            var argument = parsed[index];
            if (string.Equals(argument, DeviceIdArgument, StringComparison.OrdinalIgnoreCase))
            {
                if (++index >= parsed.Count || string.IsNullOrWhiteSpace(parsed[index])) return false;
                deviceId = parsed[index];
                pathStart = index + 1;
                continue;
            }

            if (argument.StartsWith(DeviceIdArgument + "=", StringComparison.OrdinalIgnoreCase))
            {
                deviceId = argument[(DeviceIdArgument.Length + 1)..];
                pathStart = index + 1;
                continue;
            }

            if (string.Equals(argument, "--allow-relay", StringComparison.OrdinalIgnoreCase))
            {
                allowRelay = true;
                pathStart = index + 1;
                continue;
            }

            if (string.Equals(argument, "--silent", StringComparison.OrdinalIgnoreCase))
            {
                pathStart = index + 1;
                continue;
            }

            // The shell command places all selected paths after the device
            // identifier. Stop parsing switches here so a local path that
            // happens to start with a dash is not silently discarded.
            break;
        }

        if (string.IsNullOrWhiteSpace(deviceId) || pathStart >= parsed.Count) return false;

        var paths = parsed
            .Skip(pathStart)
            .Where(path => !string.IsNullOrWhiteSpace(path))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToArray();
        if (paths.Length == 0) return false;

        request = new ShellSendRequest(deviceId, paths, allowRelay);
        return true;
    }

    private static List<string> ParseArguments(string? commandLine)
    {
        var result = new List<string>();
        if (string.IsNullOrWhiteSpace(commandLine)) return result;

        var current = new StringBuilder();
        var inQuotes = false;
        var hasToken = false;
        var index = 0;

        void FinishToken()
        {
            if (!hasToken) return;
            result.Add(current.ToString());
            current.Clear();
            hasToken = false;
        }

        while (index < commandLine.Length)
        {
            var character = commandLine[index];
            if (char.IsWhiteSpace(character) && !inQuotes)
            {
                FinishToken();
                index++;
                continue;
            }

            if (character == '\\')
            {
                var slashStart = index;
                while (index < commandLine.Length && commandLine[index] == '\\') index++;
                var slashCount = index - slashStart;

                if (index < commandLine.Length && commandLine[index] == '"')
                {
                    current.Append('\\', slashCount / 2);
                    hasToken = true;
                    if ((slashCount & 1) != 0)
                    {
                        current.Append('"');
                        index++;
                    }
                    else if (inQuotes && index + 1 < commandLine.Length && commandLine[index + 1] == '"')
                    {
                        current.Append('"');
                        index += 2;
                    }
                    else
                    {
                        inQuotes = !inQuotes;
                        index++;
                    }
                    continue;
                }

                current.Append('\\', slashCount);
                hasToken = true;
                continue;
            }

            if (character == '"')
            {
                hasToken = true;
                if (inQuotes && index + 1 < commandLine.Length && commandLine[index + 1] == '"')
                {
                    current.Append('"');
                    index += 2;
                }
                else
                {
                    inQuotes = !inQuotes;
                    index++;
                }
                continue;
            }

            current.Append(character);
            hasToken = true;
            index++;
        }

        FinishToken();
        return result;
    }
}

internal static class ExplorerSendMenu
{
    private const string ShellParentPath = @"Software\Classes\*\shell";
    private const string SnapshotPath = @"Software\Hinge\ExplorerSend";
    private const string SnapshotDevicesKey = "Devices";
    private const string SnapshotFileName = "explorer-send.txt";
    private const string MenuKeyName = "HingeSend";
    private const string CascadePath = @"*\shell\" + MenuKeyName + @"\ExtendedSubCommandsKey";
    private const string ChildPath = @"ExtendedSubCommandsKey\Shell";
    private const string MenuTitle = "通过 Hinge 发送到";
    private static readonly object Sync = new();
    private static string? _lastSignature;

    [DllImport("shell32.dll")]
    private static extern void SHChangeNotify(
        uint eventId,
        uint flags,
        IntPtr item1,
        IntPtr item2);

    // Keep the shell silent. The ordinary action never permits upload, even
    // if a previously online phone disconnects between opening and clicking.
    internal static IEnumerable<ExplorerSendDevice> ActionsFor(string id, string name, bool online, bool relay)
    {
        yield return new(id, online ? name : $"{name}（离线，等上线发送）");
        if (!online && relay) yield return new(id, $"{name}（离线，尝试云中转）", AllowRelay: true);
    }

    public static void Refresh(
        string? executablePath,
        IEnumerable<ExplorerSendDevice> devices,
        Action<string> log)
    {
        var executable = NormalizeExecutablePath(executablePath);
        var deviceList = devices
            .Where(device => !string.IsNullOrWhiteSpace(device.DeviceId))
            .DistinctBy(device => (device.DeviceId.ToUpperInvariant(), device.AllowRelay))
            .OrderBy(device => device.AllowRelay)
            .ThenBy(device => device.Name, StringComparer.OrdinalIgnoreCase)
            .ThenBy(device => device.DeviceId, StringComparer.OrdinalIgnoreCase)
            .ToArray();
        var signature = BuildSignature(executable, deviceList);

        lock (Sync)
        {
            try
            {
                bool shellWasRegistered;
                using (var current = Registry.CurrentUser.OpenSubKey(ShellParentPath + "\\" + MenuKeyName))
                {
                    shellWasRegistered = executable == null
                        ? current != null
                        : IsLegacyMenuRegistered(current, executable);
                    if (string.Equals(_lastSignature, signature, StringComparison.Ordinal) &&
                        (executable == null
                            ? current == null
                            : shellWasRegistered && current != null && HasCurrentCommands(current, executable, deviceList)))
                    {
                        return;
                    }
                }

                // The packaged shell extension reads the device snapshot when
                // Explorer expands the submenu. Keep the broad association
                // notification only for registering the menu root itself;
                // changing connected devices must not invalidate Explorer's
                // global file-association and desktop-icon caches.
                WriteSnapshot(executable, deviceList, log);
                using var parent = Registry.CurrentUser.CreateSubKey(ShellParentPath, writable: true);
                if (parent == null) return;

                if (executable == null)
                {
                    parent.DeleteSubKeyTree(MenuKeyName, throwOnMissingSubKey: false);
                    _lastSignature = signature;
                    if (shellWasRegistered) NotifyShell();
                    return;
                }

                // Keep the live parent in place while replacing its children.
                // Explorer can enumerate this key while a device connects or
                // disconnects; deleting it first creates a window in which
                // the command disappears from the context menu.
                using var menu = parent.CreateSubKey(MenuKeyName);
                if (menu == null) return;
                WriteLegacyMenu(menu, executable, deviceList);
                _lastSignature = signature;
                if (!shellWasRegistered)
                {
                    NotifyShell();
                }
            }
            catch (Exception exception)
            {
                // The context menu is an optional integration. A locked-down
                // profile or a registry policy must not affect connectivity or
                // the main Hinge process.
                log($"explorer-menu-refresh-failed error={exception.GetType().Name}");
            }
        }
    }

    internal static void WriteLegacyMenu(
        RegistryKey menu, string executable, IReadOnlyList<ExplorerSendDevice> devices)
    {
        // Build the children before publishing the pointer. A subkey alone is
        // returned as a leaf by IContextMenu, even when the packaged Windows
        // 11 command can enumerate the same devices. Arke also resolves this
        // HKCR-relative string directly when loading a pinned command.
        using var shell = menu.CreateSubKey(ChildPath);
        var stale = shell.GetSubKeyNames().ToHashSet(StringComparer.OrdinalIgnoreCase);
        foreach (var (key, title, commandLine) in Commands(executable, devices))
        {
            stale.Remove(key);
            using var child = shell.CreateSubKey(key);
            child.SetValue("MUIVerb", title);
            child.SetValue("Icon", $"{executable},0");
            child.SetValue("MultiSelectModel", "Player");
            using var command = child.CreateSubKey("command");
            command.SetValue(string.Empty, commandLine);
        }

        foreach (var name in stale)
            shell.DeleteSubKeyTree(name, throwOnMissingSubKey: false);

        menu.DeleteValue(string.Empty, throwOnMissingValue: false);
        menu.SetValue("MUIVerb", MenuTitle);
        menu.SetValue("Icon", $"{executable},0");
        menu.SetValue("MultiSelectModel", "Player");
        menu.SetValue("ExtendedSubCommandsKey", CascadePath);
    }

    private static IEnumerable<(string Key, string Title, string Command)> Commands(
        string executable, IReadOnlyList<ExplorerSendDevice> devices)
    {
        if (devices.Count == 0)
        {
            // Keep the cascade usable without forwarding a file to an unknown target.
            yield return ("connect", "请先连接设备", Quote(executable));
            yield break;
        }

        for (var index = 0; index < devices.Count; index++)
        {
            var device = devices[index];
            // Classic Shell invokes the verb per file. %* is the extra
            // parameter list and can be empty even for a nonempty selection.
            yield return ($"device_{index}_{ShortHash(device.DeviceId)}",
                DisplayName(device, devices),
                $"{Quote(executable)} --silent --shell-send --device-id {Quote(device.DeviceId)}" +
                    (device.AllowRelay ? " --allow-relay" : "") + " \"%1\"");
        }
    }

    internal static bool IsLegacyMenuRegistered(RegistryKey? menu, string executable) =>
        menu != null &&
        menu.GetValue(string.Empty) == null &&
        menu.GetValue("MUIVerb") as string == MenuTitle &&
        menu.GetValue("MultiSelectModel") as string == "Player" &&
        string.Equals(menu.GetValue("Icon") as string, $"{executable},0", StringComparison.OrdinalIgnoreCase) &&
        string.Equals(menu.GetValue("ExtendedSubCommandsKey") as string, CascadePath, StringComparison.OrdinalIgnoreCase);

    internal static bool HasCurrentCommands(
        RegistryKey menu, string executable, IReadOnlyList<ExplorerSendDevice> devices)
    {
        using var shell = menu.OpenSubKey(ChildPath);
        if (shell == null || shell.SubKeyCount != Math.Max(1, devices.Count)) return false;
        foreach (var (key, title, commandLine) in Commands(executable, devices))
        {
            using var child = shell.OpenSubKey(key);
            using var command = child?.OpenSubKey("command");
            if (child == null || child.GetValue("MUIVerb") as string != title ||
                child.GetValue("MultiSelectModel") as string != "Player" ||
                command?.GetValue(string.Empty) as string != commandLine)
            {
                return false;
            }
        }
        return true;
    }

    public static void Clear()
    {
        lock (Sync)
        {
            try
            {
                using (var snapshot = Registry.CurrentUser.OpenSubKey(SnapshotPath, writable: true))
                {
                    snapshot?.DeleteSubKeyTree(SnapshotDevicesKey, throwOnMissingSubKey: false);
                    snapshot?.DeleteValue("ExecutablePath", throwOnMissingValue: false);
                }
                DeleteSnapshotFile();
                using var parent = Registry.CurrentUser.OpenSubKey(ShellParentPath, writable: true);
                parent?.DeleteSubKeyTree(MenuKeyName, throwOnMissingSubKey: false);
                _lastSignature = null;
                if (parent != null) NotifyShell();
            }
            catch
            {
                // Best effort cleanup; the next startup will overwrite stale
                // entries before publishing the current connected devices.
            }
        }
    }

    private static void WriteSnapshot(
        string? executablePath,
        IReadOnlyList<ExplorerSendDevice> devices,
        Action<string> log)
    {
        // The text snapshot is a compatibility/debugging aid. It must not
        // prevent the registry-backed shell menu from being refreshed when
        // the file is locked or unavailable (for example, during an update).
        try
        {
            WriteSnapshotFile(executablePath, devices);
        }
        catch (Exception exception)
        {
            log($"explorer-menu-file-snapshot-failed error={exception.GetType().Name}");
        }

        using var snapshot = Registry.CurrentUser.CreateSubKey(SnapshotPath, writable: true);
        if (snapshot == null) return;

        if (executablePath == null)
        {
            snapshot.DeleteValue("ExecutablePath", throwOnMissingValue: false);
        }
        else
        {
            snapshot.SetValue("ExecutablePath", executablePath, RegistryValueKind.String);
        }

        snapshot.DeleteSubKeyTree(SnapshotDevicesKey, throwOnMissingSubKey: false);
        using var deviceRoot = snapshot.CreateSubKey(SnapshotDevicesKey, writable: true);
        if (deviceRoot == null) return;

        foreach (var device in devices)
        {
            var key = ShortHash(device.DeviceId) + (device.AllowRelay ? "_relay" : "");
            using var child = deviceRoot.CreateSubKey(key, writable: true);
            child?.SetValue("DeviceId", device.DeviceId, RegistryValueKind.String);
            child?.SetValue("Name", device.Name, RegistryValueKind.String);
            child?.SetValue("AllowRelay", device.AllowRelay ? "1" : "0", RegistryValueKind.String);
        }
    }

    private static void WriteSnapshotFile(
        string? executablePath,
        IReadOnlyList<ExplorerSendDevice> devices)
    {
        var directory = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Hinge");
        Directory.CreateDirectory(directory);
        var path = Path.Combine(directory, SnapshotFileName);
        var temporaryPath = path + ".tmp";
        var lines = new List<string>
        {
            "version\t1",
            $"executable\t{SanitizeSnapshotValue(executablePath)}",
        };
        foreach (var device in devices)
        {
            var id = SanitizeSnapshotValue(device.DeviceId);
            lines.Add($"device\t{id}\t{SanitizeSnapshotValue(device.Name)}");
            // Older extensions skip unknown lines and therefore default to a LAN-only request.
            if (device.AllowRelay) lines.Add($"relay\t{id}");
        }
        File.WriteAllLines(
            temporaryPath,
            lines,
            new UTF8Encoding(encoderShouldEmitUTF8Identifier: false));
        File.Move(temporaryPath, path, overwrite: true);
    }

    private static void DeleteSnapshotFile()
    {
        var path = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Hinge",
            SnapshotFileName);
        File.Delete(path);
        File.Delete(path + ".tmp");
    }

    private static string SanitizeSnapshotValue(string? value) =>
        (value ?? string.Empty).Replace('\t', ' ').Replace('\r', ' ').Replace('\n', ' ');

    private static string? NormalizeExecutablePath(string? executablePath)
    {
        if (string.IsNullOrWhiteSpace(executablePath)) return null;
        try
        {
            var fullPath = Path.GetFullPath(executablePath);
            return File.Exists(fullPath) ? fullPath : null;
        }
        catch
        {
            return null;
        }
    }

    private static string BuildSignature(
        string? executablePath,
        IReadOnlyList<ExplorerSendDevice> devices)
    {
        var raw = new StringBuilder(executablePath ?? string.Empty);
        foreach (var device in devices)
        {
            raw.Append('\n').Append(device.DeviceId).Append('\n').Append(device.Name).Append('\n').Append(device.AllowRelay);
        }

        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(raw.ToString())));
    }

    private static string DisplayName(
        ExplorerSendDevice device,
        IReadOnlyList<ExplorerSendDevice> devices)
    {
        var name = string.IsNullOrWhiteSpace(device.Name) ? "已连接设备" : device.Name.Trim();
        if (devices.Count(candidate =>
                string.Equals(candidate.Name, name, StringComparison.OrdinalIgnoreCase)) <= 1)
        {
            return name;
        }

        return $"{name} · {Hinge.Core.PhoneDeviceTarget.Label(device.DeviceId)}";
    }

    private static string ShortHash(string value)
    {
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(value)))[..12];
    }

    private static string Quote(string value)
    {
        var builder = new StringBuilder(value.Length + 2);
        builder.Append('"');
        var slashCount = 0;
        foreach (var character in value)
        {
            if (character == '\\')
            {
                slashCount++;
                continue;
            }

            if (character == '"')
            {
                builder.Append('\\', slashCount * 2 + 1);
                builder.Append('"');
                slashCount = 0;
                continue;
            }

            builder.Append('\\', slashCount);
            slashCount = 0;
            builder.Append(character);
        }

        builder.Append('\\', slashCount * 2);
        builder.Append('"');
        return builder.ToString();
    }

    private static void NotifyShell()
    {
        const uint ShcneAssocChanged = 0x08000000;
        const uint ShcnfIdList = 0x0000;
        SHChangeNotify(ShcneAssocChanged, ShcnfIdList, IntPtr.Zero, IntPtr.Zero);
    }
}
