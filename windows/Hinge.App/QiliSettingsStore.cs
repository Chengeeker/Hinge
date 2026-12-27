using System.IO;
using System.Text.Json;
using Hinge.Core;
using Windows.Security.Cryptography;
using Windows.Security.Cryptography.DataProtection;

namespace Hinge.App;

public sealed record QiliPendingMutation(
    string Id,
    string Type,
    string Uid,
    string DavPath = "",
    string Etag = "",
    string Ics = "",
    string Title = "",
    long StartMs = 0,
    long EndMs = 0,
    bool AllDay = false,
    string Location = "",
    string Description = "",
    string RRule = "",
    List<int>? ReminderMinutes = null,
    long CreatedAtMs = 0,
    string Error = "");

public sealed record QiliSettingsState
{
    public bool Enabled { get; init; }
    public string Server { get; init; } = string.Empty;
    public string Username { get; init; } = string.Empty;
    public string ProtectedDeviceSecret { get; init; } = string.Empty;
    public bool IncludePersonal { get; init; } = true;
    public bool IncludeGoogle { get; init; } = true;
    public List<string> HiddenSourceIds { get; init; } = [];
    public long LastSyncUtcMs { get; init; }
    public List<QiliPendingMutation> PendingQueue { get; init; } = [];

    public bool IsConfigured =>
        Enabled &&
        !string.IsNullOrWhiteSpace(Server) &&
        !string.IsNullOrWhiteSpace(Username) &&
        !string.IsNullOrWhiteSpace(ProtectedDeviceSecret);
}

internal static class QiliSettingsStore
{
    private static readonly string StorePath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Hinge", "qili-settings.json");
    private static readonly object Gate = new();
    public static event EventHandler? Changed;

    public static QiliSettingsState Load()
    {
        lock (Gate)
        {
            if (!File.Exists(StorePath)) return new();
            try
            {
                return JsonSerializer.Deserialize<QiliSettingsState>(File.ReadAllText(StorePath)) ?? new();
            }
            catch
            {
                return new();
            }
        }
    }

    public static void Save(QiliSettingsState state, bool notify = true)
    {
        lock (Gate)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(StorePath)!);
            var temporary = StorePath + "." + Guid.NewGuid().ToString("N") + ".tmp";
            try
            {
                File.WriteAllText(temporary, JsonSerializer.Serialize(state, new JsonSerializerOptions { WriteIndented = true }));
                File.Move(temporary, StorePath, true);
            }
            finally
            {
                if (File.Exists(temporary)) File.Delete(temporary);
            }
        }
        if (notify) Changed?.Invoke(null, EventArgs.Empty);
    }

    public static async Task SaveAccountAsync(QiliAccount account, bool includePersonal = true, bool includeGoogle = true)
    {
        var protectedSecret = await ProtectAsync(account.DeviceSecret);
        var current = Load();
        Save(current with
        {
            Enabled = true,
            Server = account.Server,
            Username = account.Username,
            ProtectedDeviceSecret = protectedSecret,
            IncludePersonal = includePersonal,
            IncludeGoogle = includeGoogle,
        });
    }

    public static void Disconnect()
    {
        var current = Load();
        CalendarCacheStore.ClearQili();
        Save(new QiliSettingsState
        {
            Enabled = false,
            Server = current.Server,
            Username = string.Empty,
            ProtectedDeviceSecret = string.Empty,
            IncludePersonal = true,
            IncludeGoogle = true,
            HiddenSourceIds = [],
            LastSyncUtcMs = 0,
        });
    }

    public static void UpdateSyncTime(long utcMs)
    {
        var current = Load();
        if (!current.IsConfigured) return;
        Save(current with { LastSyncUtcMs = utcMs }, notify: false);
    }

    public static void SetSourceHidden(string sourceId, bool hidden)
    {
        var current = Load();
        var set = new HashSet<string>(current.HiddenSourceIds, StringComparer.Ordinal);
        if (hidden) set.Add(sourceId);
        else set.Remove(sourceId);
        Save(current with { HiddenSourceIds = [.. set] }, notify: false);
    }

    public static void ResetHiddenSources()
    {
        var current = Load();
        Save(current with { HiddenSourceIds = [] }, notify: false);
    }

    public static void EnqueuePending(QiliPendingMutation item)
    {
        var current = Load();
        var next = current.PendingQueue.Where(m => !(m.Uid == item.Uid && m.Type == item.Type)).ToList();
        next.Add(item);
        Save(current with { PendingQueue = next }, notify: false);
    }

    public static void SavePendingQueue(List<QiliPendingMutation> queue)
    {
        var current = Load();
        Save(current with { PendingQueue = queue }, notify: false);
    }

    public static async Task<QiliAccount?> TryLoadAccountAsync()
    {
        var state = Load();
        if (!state.IsConfigured) return null;
        var secret = await UnprotectAsync(state.ProtectedDeviceSecret);
        if (string.IsNullOrEmpty(secret)) return null;
        return new QiliAccount(state.Server, state.Username, secret);
    }

    private static async Task<string> ProtectAsync(string secret)
    {
        if (secret.Length == 0) return string.Empty;
        var input = CryptographicBuffer.ConvertStringToBinary(secret, BinaryStringEncoding.Utf8);
        var output = await new DataProtectionProvider("LOCAL=user").ProtectAsync(input);
        return CryptographicBuffer.EncodeToBase64String(output);
    }

    private static async Task<string> UnprotectAsync(string protectedSecret)
    {
        if (protectedSecret.Length == 0) return string.Empty;
        try
        {
            var output = await new DataProtectionProvider().UnprotectAsync(
                CryptographicBuffer.DecodeFromBase64String(protectedSecret));
            return CryptographicBuffer.ConvertBinaryToString(BinaryStringEncoding.Utf8, output);
        }
        catch
        {
            throw new InvalidOperationException("无法解密栖历设备凭据，请在当前 Windows 账户下重新登录。");
        }
    }
}
