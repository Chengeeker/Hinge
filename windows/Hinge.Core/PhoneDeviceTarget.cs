namespace Hinge.Core;

public sealed record PhoneDeviceTarget(string DeviceId, string Name, bool IsConnected)
{
    public string DisplayName => IsConnected ? Name : Name + "（离线）";

    // Only disambiguate equal names in transfer UI. The same local label is
    // shown on the phone. Do not expose part of a network ID in an Explorer menu.
    public string RecipientName(IEnumerable<PhoneDeviceTarget> targets) =>
        targets.Any(other => !string.Equals(DeviceId, other.DeviceId, StringComparison.OrdinalIgnoreCase) &&
            string.Equals(Name, other.Name, StringComparison.OrdinalIgnoreCase))
            ? $"{Name} · {Label(DeviceId)}" : Name;

    public static string Label(string id) => Convert.ToHexString(
        System.Security.Cryptography.SHA256.HashData(System.Text.Encoding.UTF8.GetBytes(id.ToLowerInvariant())))[..6];

    public static IReadOnlyList<PhoneDeviceTarget> ForSendMenu(IEnumerable<PhoneDeviceTarget> targets, string? lastDeviceId) =>
        Merge(targets.Where(device => device.IsConnected ||
            string.Equals(device.DeviceId, lastDeviceId, StringComparison.OrdinalIgnoreCase)));

    public static IReadOnlyList<PhoneDeviceTarget> Merge(IEnumerable<PhoneDeviceTarget> targets, bool connectedOnly = false)
    {
        var devices = targets.Where(d => !string.IsNullOrWhiteSpace(d.DeviceId) && (!connectedOnly || d.IsConnected))
            .GroupBy(d => d.DeviceId, StringComparer.OrdinalIgnoreCase)
            .Select(g => g.OrderByDescending(d => d.IsConnected).First())
            .Select(d => d with { Name = string.IsNullOrWhiteSpace(d.Name) ? "Android 手机" : d.Name.Trim() })
            .ToArray();
        // Display names are presentation only. Two phones may share the same
        // model; DeviceId remains the sole internal key. Never put any part
        // of the network identifier in visible tabs or menus.
        return devices.OrderByDescending(d => d.IsConnected)
            .ThenBy(d => d.Name, StringComparer.OrdinalIgnoreCase)
            .ThenBy(d => d.DeviceId, StringComparer.OrdinalIgnoreCase).ToArray();
    }
}
