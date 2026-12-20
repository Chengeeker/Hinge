using System.Security;
using Microsoft.Win32;

namespace Hinge.Platform;

public static class DesktopInstallation
{
    // Setup embeds the entire portable ZIP, including the uninstall script.
    // Only a registration for this copy identifies an installed application.
    public static bool IsInstalled() => IsInstalled(AppContext.BaseDirectory, Registrations());

    internal static bool IsInstalled(string directory, IEnumerable<(string? Path, bool IsExecutable)> records)
    {
        var current = Path.GetFullPath(Path.Combine(directory, "Hinge.exe"));
        foreach (var (value, isExecutable) in records)
        {
            var path = value?.Trim().Trim('"');
            if (string.IsNullOrWhiteSpace(path) || !Path.IsPathFullyQualified(path)) continue;
            try
            {
                var executable = Path.GetFullPath(isExecutable ? path : Path.Combine(path, "Hinge.exe"));
                if (string.Equals(current, executable, StringComparison.OrdinalIgnoreCase)) return true;
            }
            catch (Exception ex) when (ex is ArgumentException or NotSupportedException or IOException)
            {
                // A malformed entry must not hide a valid one in another registry view.
            }
        }
        return false;
    }

    private static IEnumerable<(string? Path, bool IsExecutable)> Registrations()
    {
        foreach (var hive in new[] { RegistryHive.CurrentUser, RegistryHive.LocalMachine })
        foreach (var view in new[] { RegistryView.Registry64, RegistryView.Registry32 })
        {
            string? exe = null, location = null, path = null, uninstallLocation = null;
            try
            {
                using var root = RegistryKey.OpenBaseKey(hive, view);
                using var key = root.OpenSubKey(@"Software\Hinge");
                exe = key?.GetValue("ExecutablePath") as string;
                location = key?.GetValue("InstallLocation") as string;
                path = key?.GetValue("InstallPath") as string;
                using var uninstall = root.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Uninstall\Hinge");
                uninstallLocation = uninstall?.GetValue("InstallLocation") as string;
            }
            catch (Exception ex) when (ex is SecurityException or UnauthorizedAccessException or IOException)
            {
                // The installer records locations on a best-effort basis.
            }
            yield return (exe, true);
            yield return (location, false);
            yield return (path, false);
            yield return (uninstallLocation, false);
        }

        var common = Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData);
        if (string.IsNullOrEmpty(common)) yield break;
        string? recorded = null;
        try
        {
            var file = new FileInfo(Path.Combine(common, "Hinge", "install-location.txt"));
            if (file.Exists && file.Length <= 128 * 1024) recorded = File.ReadAllText(file.FullName);
        }
        catch (Exception ex) when (ex is SecurityException or UnauthorizedAccessException or IOException) { }
        yield return (recorded, false);
    }
}
