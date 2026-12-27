using System.IO;
using System.Text.Json;
using Hinge.Core;

namespace Hinge.App;

public sealed record CalendarCacheSnapshot
{
    public string QiliOwnerKey { get; init; } = string.Empty;
    public long QiliUpdatedUtcMs { get; init; }
    public List<UnifiedCalendarEvent> QiliEvents { get; init; } = [];
    public string PhoneDeviceId { get; init; } = string.Empty;
    public long PhoneUpdatedUtcMs { get; init; }
    public List<UnifiedCalendarEvent> PhoneEvents { get; init; } = [];
}

/// <summary>
/// Persists last-known calendar events locally so CalendarPage renders instantly on open
/// while refreshing Qili and Phone sources silently in the background.
/// Scoped by Qili owner key and phone device ID so switching/logging out never leaks stale data.
/// </summary>
internal static class CalendarCacheStore
{
    private static readonly string CachePath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Hinge", "calendar-cache.json");
    private static readonly object Gate = new();
    private static CalendarCacheSnapshot? _memory;

    public static CalendarCacheSnapshot Load()
    {
        lock (Gate)
        {
            if (_memory != null) return _memory;
            if (!File.Exists(CachePath))
            {
                _memory = new();
                return _memory;
            }
            try
            {
                _memory = JsonSerializer.Deserialize<CalendarCacheSnapshot>(File.ReadAllText(CachePath)) ?? new();
            }
            catch
            {
                _memory = new();
            }
            return _memory;
        }
    }

    public static void SaveQili(string ownerKey, IEnumerable<UnifiedCalendarEvent> events)
    {
        lock (Gate)
        {
            var current = Load();
            _memory = current with
            {
                QiliOwnerKey = ownerKey,
                QiliUpdatedUtcMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                QiliEvents = events.Select(e => e.Clone()).ToList(),
            };
            WriteLocked(_memory);
        }
    }

    public static void ClearQili()
    {
        lock (Gate)
        {
            var current = Load();
            _memory = current with
            {
                QiliOwnerKey = string.Empty,
                QiliUpdatedUtcMs = 0,
                QiliEvents = [],
            };
            WriteLocked(_memory);
        }
    }

    public static void SavePhone(string deviceId, IEnumerable<UnifiedCalendarEvent> events)
    {
        lock (Gate)
        {
            var current = Load();
            _memory = current with
            {
                PhoneDeviceId = deviceId,
                PhoneUpdatedUtcMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                PhoneEvents = events.Select(e => e.Clone()).ToList(),
            };
            WriteLocked(_memory);
        }
    }

    public static string OwnerKey(QiliSettingsState settings) =>
        settings.IsConfigured ? $"{settings.Server.Trim().TrimEnd('/').ToLowerInvariant()}|{settings.Username.Trim()}" : string.Empty;

    private static void WriteLocked(CalendarCacheSnapshot snapshot)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(CachePath)!);
            var temporary = CachePath + "." + Guid.NewGuid().ToString("N") + ".tmp";
            try
            {
                File.WriteAllText(temporary, JsonSerializer.Serialize(snapshot));
                File.Move(temporary, CachePath, true);
            }
            finally
            {
                if (File.Exists(temporary)) File.Delete(temporary);
            }
        }
        catch
        {
            // Caching is best-effort and must never block calendar rendering.
        }
    }
}
