using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace Hinge.Core;

public static class CalendarSourceKinds
{
    public const string QiliPersonal = "qili_personal";
    public const string QiliGoogle = "qili_google";
    public const string PhoneLocal = "phone_local";
    public const string PhoneGoogle = "phone_google";
    public const string PhoneQiliLocal = "phone_qili_local";
    public const string PhoneQiliDav = "phone_qili_dav";

    public static int Priority(string? kind) => kind switch
    {
        QiliPersonal => 100,
        QiliGoogle => 90,
        PhoneLocal => 70,
        PhoneGoogle => 60,
        PhoneQiliLocal => 40,
        PhoneQiliDav => 30,
        _ => 50,
    };

    public static bool IsQiliCloud(string? kind) =>
        kind is QiliPersonal or QiliGoogle;

    public static bool IsQiliMirror(string? kind) =>
        kind is PhoneQiliLocal or PhoneQiliDav;

    public static string DisplayLabel(string? kind, string? calendarName)
    {
        var name = string.IsNullOrWhiteSpace(calendarName) ? string.Empty : calendarName.Trim();
        return kind switch
        {
            QiliPersonal => name is "" or "个人日历" ? "栖历" : name,
            QiliGoogle => name is "" or "Google 订阅" ? "Google" : name,
            PhoneQiliLocal => "栖历副本",
            PhoneQiliDav => "栖历订阅",
            PhoneGoogle => string.IsNullOrEmpty(name) || name.Equals("Google", StringComparison.OrdinalIgnoreCase) ? "Google" : name,
            _ => string.IsNullOrEmpty(name) ? "本地日历" : name,
        };
    }

    public static string FriendlyCalendarName(string? displayName, string? internalName = null)
    {
        var raw = (displayName ?? string.Empty).Trim();
        var key = (raw.Length > 0 ? raw : (internalName ?? string.Empty).Trim()).ToLowerInvariant();
        return key switch
        {
            "local account" => "本地日历",
            "birthday@localhost" or "oplus_new_birthday_default_calendar" => "生日（系统）",
            "oplus_anniversary_default_calendar" => "纪念日（系统）",
            "oplus_countdown_default_calendar" => "倒数日（系统）",
            "oplus_course_default_calendar" => "课程表（系统）",
            "service@localhost" => "系统服务",
            _ => raw,
        };
    }

    public static string? CalendarTitleSuffix(string? meta)
    {
        if (string.IsNullOrWhiteSpace(meta)) return null;
        var lower = meta.ToLowerInvariant();
        if (lower.Contains("birthday", StringComparison.Ordinal) || meta.Contains("生日", StringComparison.Ordinal))
            return "的生日";
        if (lower.Contains("anniversary", StringComparison.Ordinal) || meta.Contains("纪念日", StringComparison.Ordinal))
            return "纪念日";
        if (lower.Contains("countdown", StringComparison.Ordinal) || meta.Contains("倒数日", StringComparison.Ordinal))
            return "倒数日";
        return null;
    }

    public static string EnrichTitleForMatching(string? rawTitle, string? suffix)
    {
        var title = (rawTitle ?? string.Empty).Trim();
        if (title.Length == 0 || string.IsNullOrEmpty(suffix)) return title;
        var lower = title.ToLowerInvariant();
        var alreadyLabeled = suffix switch
        {
            "的生日" => title.Contains("生日", StringComparison.Ordinal) || lower.Contains("birthday", StringComparison.Ordinal),
            "纪念日" => title.Contains("纪念", StringComparison.Ordinal) || title.Contains("周年", StringComparison.Ordinal) || lower.Contains("anniv", StringComparison.Ordinal),
            "倒数日" => title.Contains("倒数", StringComparison.Ordinal) || lower.Contains("countdown", StringComparison.Ordinal),
            _ => false,
        };
        return alreadyLabeled ? title : title + suffix;
    }
}

public sealed record CalendarSourceDescriptor(
    string SourceId,
    string SourceKind,
    string DisplayName,
    int Priority,
    bool ReadOnly,
    long? Color,
    int EventCount,
    int MergedAwayCount = 0);

public sealed class UnifiedCalendarEvent
{
    public string Id { get; set; } = string.Empty;
    public string Uid { get; set; } = string.Empty;
    public string SourceId { get; set; } = string.Empty;
    public string SourceKind { get; set; } = CalendarSourceKinds.PhoneLocal;
    public string CalendarName { get; set; } = string.Empty;
    public string Title { get; set; } = "未命名日程";
    public string MatchTitle { get; set; } = string.Empty;
    public long Start { get; set; }
    public long? End { get; set; }
    public bool AllDay { get; set; }
    public string Location { get; set; } = string.Empty;
    public string Description { get; set; } = string.Empty;
    public string EventType { get; set; } = string.Empty;
    public long? EventColor { get; set; }
    public string TimeZone { get; set; } = string.Empty;
    public bool ReadOnly { get; set; } = true;
    public string Etag { get; set; } = string.Empty;
    public string DavPath { get; set; } = string.Empty;
    public string RecurrenceRule { get; set; } = string.Empty;
    public List<int> ReminderMinutes { get; set; } = [];
    public List<string> MergedSources { get; set; } = [];
    public int DuplicateCount { get; set; }
    public bool PossibleDuplicate { get; set; }
    public string ConflictNote { get; set; } = string.Empty;
    public bool PendingSync { get; set; }

    public UnifiedCalendarEvent Clone() => new()
    {
        Id = Id,
        Uid = Uid,
        SourceId = SourceId,
        SourceKind = SourceKind,
        CalendarName = CalendarName,
        Title = Title,
        MatchTitle = MatchTitle,
        Start = Start,
        End = End,
        AllDay = AllDay,
        Location = Location,
        Description = Description,
        EventType = EventType,
        EventColor = EventColor,
        TimeZone = TimeZone,
        ReadOnly = ReadOnly,
        Etag = Etag,
        DavPath = DavPath,
        RecurrenceRule = RecurrenceRule,
        ReminderMinutes = [.. ReminderMinutes],
        MergedSources = [.. MergedSources],
        DuplicateCount = DuplicateCount,
        PossibleDuplicate = PossibleDuplicate,
        ConflictNote = ConflictNote,
        PendingSync = PendingSync,
    };
}

public sealed record CalendarDeduplicationResult(
    IReadOnlyList<UnifiedCalendarEvent> Events,
    IReadOnlyList<CalendarSourceDescriptor> Sources,
    int ExactMergedCount,
    int NearMatchCount);

/// <summary>
/// Unified 3-tier deduplication shared in semantics with Hinge Android CalendarSources.kt:
/// 1. Same-source instance dedup (preserves real recurring occurrences).
/// 2. Cross-source exact dedup (UID+occurrence, content fingerprint, and Qili birthday/anniversary suffix alias).
///    Prefers higher-priority source and enriches missing fields from merged copies.
/// 3. Cross-source near-match detection (same title, same allDay, |startA-startB| <= 15 min) —
///    NEVER silently merged, annotated with PossibleDuplicate for transparent user review.
/// </summary>
public static class CalendarEventDeduplicator
{
    public const long NearMatchWindowMs = 15L * 60L * 1000L;
    private static readonly Regex MultiSpace = new(@"\s+", RegexOptions.Compiled);

    public static CalendarDeduplicationResult Merge(
        IEnumerable<UnifiedCalendarEvent> input,
        ISet<string>? hiddenSourceIds = null)
    {
        var all = input
            .Where(e => e.Start > 0)
            .Select(e =>
            {
                var copy = e.Clone();
                copy.SourceKind = string.IsNullOrWhiteSpace(copy.SourceKind)
                    ? CalendarSourceKinds.PhoneLocal
                    : copy.SourceKind.Trim();
                copy.CalendarName = CalendarSourceKinds.FriendlyCalendarName(copy.CalendarName);
                copy.SourceId = string.IsNullOrWhiteSpace(copy.SourceId)
                    ? $"{copy.SourceKind}:{copy.CalendarName}"
                    : copy.SourceId.Trim();
                copy.MergedSources = [CalendarSourceKinds.DisplayLabel(copy.SourceKind, copy.CalendarName)];
                return copy;
            })
            .ToList();

        // Build source catalog across all loaded inputs (even if temporarily filtered out by UI).
        var rawCounts = new Dictionary<string, (string Kind, string Name, bool ReadOnly, long? Color, int Count)>(StringComparer.Ordinal);
        foreach (var e in all)
        {
            if (rawCounts.TryGetValue(e.SourceId, out var existing))
            {
                rawCounts[e.SourceId] = (
                    existing.Kind,
                    existing.Name,
                    existing.ReadOnly && e.ReadOnly,
                    existing.Color ?? e.EventColor,
                    existing.Count + 1);
            }
            else
            {
                rawCounts[e.SourceId] = (e.SourceKind, e.CalendarName, e.ReadOnly, e.EventColor, 1);
            }
        }

        // Apply optional user-selected hidden source filter BEFORE cross-source dedup so
        // hiding a primary source still lets fallback sources show their events cleanly.
        var active = hiddenSourceIds is { Count: > 0 }
            ? all.Where(e => !hiddenSourceIds.Contains(e.SourceId)).ToList()
            : all;

        // Tier 1: Same-source instance dedup.
        var tier1 = new List<UnifiedCalendarEvent>(active.Count);
        var seenInstance = new HashSet<string>(StringComparer.Ordinal);
        foreach (var e in active)
        {
            var identity = !string.IsNullOrWhiteSpace(e.Uid) ? NormalizeToken(e.Uid) : e.Id.Trim();
            var key = $"{e.SourceId}|{identity}|{e.Start}|{(e.AllDay ? 1 : 0)}";
            if (!seenInstance.Add(key)) continue;
            var contentSameSource = $"{e.SourceId}|c|{NormalizeText(e.Title)}|{e.Start}|{e.End ?? 0L}|{NormalizeText(e.Location)}|{(e.AllDay ? 1 : 0)}";
            if (!seenInstance.Add(contentSameSource)) continue;
            tier1.Add(e);
        }

        // Sort highest priority first, then richest metadata first, so the winner enters each bucket first.
        tier1.Sort(CompareWinnerPriority);

        // Tier 2: Cross-source exact dedup.
        var winners = new List<UnifiedCalendarEvent>(tier1.Count);
        var byUidKey = new Dictionary<string, UnifiedCalendarEvent>(StringComparer.Ordinal);
        var byContentKey = new Dictionary<string, UnifiedCalendarEvent>(StringComparer.Ordinal);
        var byAliasKey = new Dictionary<string, UnifiedCalendarEvent>(StringComparer.Ordinal);
        var mergedAwayBySource = new Dictionary<string, int>(StringComparer.Ordinal);
        var exactMergedCount = 0;

        foreach (var candidate in tier1)
        {
            var uidKey = BuildUidOccurrenceKey(candidate);
            var contentKey = BuildExactContentKey(candidate);
            var aliasKey = BuildAliasContentKey(candidate);

            UnifiedCalendarEvent? match = null;
            var uidConflict = false;

            if (uidKey != null && byUidKey.TryGetValue(uidKey, out var uidWinner) &&
                !string.Equals(uidWinner.SourceId, candidate.SourceId, StringComparison.Ordinal))
            {
                if (SameLogicalContent(uidWinner, candidate))
                {
                    match = uidWinner;
                }
                else
                {
                    // Same UID at the same start but content differs across sources — keep winner
                    // and surface the difference transparently instead of silently hiding it.
                    uidWinner.ConflictNote = "不同来源内容有差异";
                    candidate.ConflictNote = "不同来源内容有差异";
                    uidConflict = true;
                }
            }

            if (match == null && !uidConflict && byContentKey.TryGetValue(contentKey, out var contentWinner) &&
                !string.Equals(contentWinner.SourceId, candidate.SourceId, StringComparison.Ordinal))
            {
                match = contentWinner;
            }

            if (match == null && !uidConflict && aliasKey != null && byAliasKey.TryGetValue(aliasKey, out var aliasWinner) &&
                !string.Equals(aliasWinner.SourceId, candidate.SourceId, StringComparison.Ordinal))
            {
                match = aliasWinner;
            }

            if (match != null)
            {
                MergeIntoWinner(match, candidate);
                exactMergedCount++;
                mergedAwayBySource[candidate.SourceId] = mergedAwayBySource.GetValueOrDefault(candidate.SourceId) + 1;
                continue;
            }

            winners.Add(candidate);
            if (uidKey != null) byUidKey.TryAdd(uidKey, candidate);
            byContentKey.TryAdd(contentKey, candidate);
            if (aliasKey != null) byAliasKey.TryAdd(aliasKey, candidate);
            // Also index primary bare title if candidate already carries a suffix so a phone bare title merges into it.
            var canonicalContentKey = BuildExactContentKeyWithTitle(candidate, candidate.Title);
            byAliasKey.TryAdd(canonicalContentKey, candidate);
        }

        // Tier 3: Cross-source near-match detection (mark only, never merge).
        var buckets = new Dictionary<(string Title, bool AllDay, long Bucket), List<UnifiedCalendarEvent>>();
        foreach (var item in winners)
        {
            var title = NormalizeText(GetMatchTitle(item));
            if (title.Length == 0) continue;
            var bucket = item.Start / NearMatchWindowMs;
            var key = (title, item.AllDay, bucket);
            if (!buckets.TryGetValue(key, out var list))
            {
                list = [];
                buckets[key] = list;
            }
            list.Add(item);
        }

        var nearMatchCount = 0;
        foreach (var item in winners)
        {
            if (item.PossibleDuplicate) continue;
            var title = NormalizeText(GetMatchTitle(item));
            if (title.Length == 0) continue;
            var bucket = item.Start / NearMatchWindowMs;
            for (var delta = -1; delta <= 1; delta++)
            {
                if (!buckets.TryGetValue((title, item.AllDay, bucket + delta), out var peers)) continue;
                foreach (var peer in peers)
                {
                    if (ReferenceEquals(peer, item)) continue;
                    if (string.Equals(peer.SourceId, item.SourceId, StringComparison.Ordinal)) continue;
                    if (Math.Abs(peer.Start - item.Start) <= NearMatchWindowMs)
                    {
                        item.PossibleDuplicate = true;
                        peer.PossibleDuplicate = true;
                    }
                }
            }
        }
        nearMatchCount = winners.Count(e => e.PossibleDuplicate);

        winners.Sort(static (left, right) =>
        {
            var start = left.Start.CompareTo(right.Start);
            if (start != 0) return start;
            var priority = CalendarSourceKinds.Priority(right.SourceKind)
                .CompareTo(CalendarSourceKinds.Priority(left.SourceKind));
            if (priority != 0) return priority;
            return string.Compare(left.Title, right.Title, StringComparison.OrdinalIgnoreCase);
        });

        var sources = rawCounts
            .Select(kvp => new CalendarSourceDescriptor(
                kvp.Key,
                kvp.Value.Kind,
                CalendarSourceKinds.DisplayLabel(kvp.Value.Kind, kvp.Value.Name),
                CalendarSourceKinds.Priority(kvp.Value.Kind),
                kvp.Value.ReadOnly,
                kvp.Value.Color,
                kvp.Value.Count,
                mergedAwayBySource.GetValueOrDefault(kvp.Key)))
            .OrderByDescending(s => s.Priority)
            .ThenBy(s => s.DisplayName, StringComparer.OrdinalIgnoreCase)
            .ToList();

        return new CalendarDeduplicationResult(winners, sources, exactMergedCount, nearMatchCount);
    }

    private static int CompareWinnerPriority(UnifiedCalendarEvent left, UnifiedCalendarEvent right)
    {
        var p = CalendarSourceKinds.Priority(right.SourceKind)
            .CompareTo(CalendarSourceKinds.Priority(left.SourceKind));
        if (p != 0) return p;
        var richness = RichnessScore(right).CompareTo(RichnessScore(left));
        if (richness != 0) return richness;
        return left.Start.CompareTo(right.Start);
    }

    private static int RichnessScore(UnifiedCalendarEvent e)
    {
        var score = 0;
        if (!string.IsNullOrWhiteSpace(e.Description)) score += 4;
        if (!string.IsNullOrWhiteSpace(e.Location)) score += 2;
        if (!string.IsNullOrWhiteSpace(e.EventType)) score += 2;
        if (e.EventColor is { } c && c != 0) score += 1;
        if (!string.IsNullOrWhiteSpace(e.Uid)) score += 1;
        return score;
    }

    private static void MergeIntoWinner(UnifiedCalendarEvent winner, UnifiedCalendarEvent duplicate)
    {
        if (string.IsNullOrWhiteSpace(winner.Location) && !string.IsNullOrWhiteSpace(duplicate.Location))
            winner.Location = duplicate.Location;
        if (string.IsNullOrWhiteSpace(winner.Description) && !string.IsNullOrWhiteSpace(duplicate.Description))
            winner.Description = duplicate.Description;
        if (string.IsNullOrWhiteSpace(winner.EventType) && !string.IsNullOrWhiteSpace(duplicate.EventType))
            winner.EventType = duplicate.EventType;
        if ((winner.EventColor is null or 0) && duplicate.EventColor is { } c && c != 0)
            winner.EventColor = c;
        if (string.IsNullOrWhiteSpace(winner.TimeZone) && !string.IsNullOrWhiteSpace(duplicate.TimeZone))
            winner.TimeZone = duplicate.TimeZone;
        if (string.IsNullOrWhiteSpace(winner.Uid) && !string.IsNullOrWhiteSpace(duplicate.Uid))
            winner.Uid = duplicate.Uid;

        var label = CalendarSourceKinds.DisplayLabel(duplicate.SourceKind, duplicate.CalendarName);
        if (!winner.MergedSources.Contains(label, StringComparer.Ordinal))
            winner.MergedSources.Add(label);
        winner.DuplicateCount++;
    }

    private static bool SameLogicalContent(UnifiedCalendarEvent a, UnifiedCalendarEvent b)
    {
        if (a.AllDay != b.AllDay) return false;
        var aTitle = NormalizeText(a.Title);
        var bTitle = NormalizeText(b.Title);
        var aMatch = NormalizeText(GetMatchTitle(a));
        var bMatch = NormalizeText(GetMatchTitle(b));
        var titleSame = aTitle == bTitle || aMatch == bMatch || aTitle == bMatch || aMatch == bTitle;
        if (!titleSame) return false;
        if (a.AllDay)
        {
            var ra = CalendarEventDateRange.GetInclusiveDates(a.Start, a.End, true);
            var rb = CalendarEventDateRange.GetInclusiveDates(b.Start, b.End, true);
            if (ra != rb) return false;
        }
        else
        {
            if (a.Start / 1000 != b.Start / 1000) return false;
            var ea = (a.End ?? a.Start) / 1000;
            var eb = (b.End ?? b.Start) / 1000;
            if (ea != eb) return false;
        }
        return NormalizeText(a.Location) == NormalizeText(b.Location);
    }

    private static string? BuildUidOccurrenceKey(UnifiedCalendarEvent item)
    {
        if (string.IsNullOrWhiteSpace(item.Uid)) return null;
        var uid = NormalizeToken(item.Uid);
        if (uid.Length == 0) return null;
        if (item.AllDay)
        {
            var range = CalendarEventDateRange.GetInclusiveDates(item.Start, item.End, true);
            return $"u|{uid}|D|{range.StartDate:yyyyMMdd}";
        }
        return $"u|{uid}|T|{item.Start / 1000}";
    }

    private static string BuildExactContentKey(UnifiedCalendarEvent item) =>
        BuildExactContentKeyWithTitle(item, item.Title);

    private static string? BuildAliasContentKey(UnifiedCalendarEvent item)
    {
        var matchTitle = GetMatchTitle(item);
        if (string.Equals(NormalizeText(matchTitle), NormalizeText(item.Title), StringComparison.Ordinal))
            return null;
        return BuildExactContentKeyWithTitle(item, matchTitle);
    }

    private static string BuildExactContentKeyWithTitle(UnifiedCalendarEvent item, string title)
    {
        var normTitle = NormalizeText(title);
        var normLocation = NormalizeText(item.Location);
        if (item.AllDay)
        {
            var range = CalendarEventDateRange.GetInclusiveDates(item.Start, item.End, true);
            return $"c|D|{normTitle}|{range.StartDate:yyyyMMdd}|{range.EndDate:yyyyMMdd}|{normLocation}";
        }
        var startSec = item.Start / 1000;
        var endSec = (item.End is { } e && e >= item.Start ? e : item.Start) / 1000;
        return $"c|T|{normTitle}|{startSec}|{endSec}|{normLocation}";
    }

    private static string GetMatchTitle(UnifiedCalendarEvent item)
    {
        if (!string.IsNullOrWhiteSpace(item.MatchTitle)) return item.MatchTitle;
        var suffix = CalendarSourceKinds.CalendarTitleSuffix(item.CalendarName);
        return CalendarSourceKinds.EnrichTitleForMatching(item.Title, suffix);
    }

    public static string NormalizeText(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return string.Empty;
        var normalized = value.Normalize(NormalizationForm.FormC).Replace("\r\n", "\n").Trim();
        return MultiSpace.Replace(normalized, " ").ToLowerInvariant();
    }

    private static string NormalizeToken(string? value) =>
        string.IsNullOrWhiteSpace(value)
            ? string.Empty
            : value.Normalize(NormalizationForm.FormC).Trim();
}
