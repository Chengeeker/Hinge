using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace Hinge.Core;

public sealed class QiliParsedEvent
{
    public string Uid { get; init; } = string.Empty;
    public string Title { get; init; } = string.Empty;
    public long StartMs { get; init; }
    public long EndMs { get; init; }
    public bool AllDay { get; init; }
    public string TimeZoneId { get; init; } = "Asia/Shanghai";
    public string Location { get; init; } = string.Empty;
    public string Description { get; init; } = string.Empty;
    public string RRule { get; init; } = string.Empty;
    public HashSet<long> ExDatesMs { get; init; } = [];
    public List<long> RDatesMs { get; init; } = [];
    public long? RecurrenceIdMs { get; init; }
    public bool Cancelled { get; init; }
    public List<int> ReminderMinutes { get; init; } = [];
    public List<QiliParsedEvent> Overrides { get; init; } = [];
}

/// <summary>
/// Lightweight RFC 5545 reader/writer and bounded recurrence expander matching Qili's server semantics.
/// Floating times resolve in Asia/Shanghai; all-day boundaries resolve at UTC midnight (exclusive end).
/// </summary>
public static class QiliIcal
{
    private const long DayMs = 86_400_000L;
    private const int MaxExpandedPerSeries = 400;
    private static readonly TimeZoneInfo DefaultFloatingZone = ResolveTimeZone("Asia/Shanghai");

    private sealed class Prop
    {
        public string Name { get; }
        public string Params { get; }
        public string Value { get; }
        public string Raw { get; }

        public Prop(string raw)
        {
            Raw = raw;
            var colon = FindParamSeparator(raw);
            Params = colon < 0 ? string.Empty : raw[..colon];
            var semi = Params.IndexOf(';');
            Name = (semi < 0 ? Params : Params[..semi]).Trim().ToUpperInvariant();
            Value = colon < 0 ? string.Empty : raw[(colon + 1)..];
        }

        public string? GetParam(string key)
        {
            var prefix = key + "=";
            foreach (var part in Params.Split(';').Skip(1))
            {
                if (part.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
                    return part[prefix.Length..].Trim().Trim('"');
            }
            return null;
        }
    }

    private sealed class RawEvent
    {
        public List<Prop> Props { get; } = [];
        public List<int> AlarmTriggersMin { get; } = [];
        public Prop? First(string name) => Props.FirstOrDefault(p => p.Name == name);
        public string Text(string name) => Unescape(First(name)?.Value ?? string.Empty);
    }

    public static QiliParsedEvent Parse(string ics)
    {
        var rawEvents = ParseRawEvents(ics);
        if (rawEvents.Count == 0)
            throw new FormatException("iCalendar 内容不含 VEVENT。");

        var parsed = rawEvents.Select(ConvertRawEvent).ToList();
        var master = parsed.SingleOrDefault(e => e.RecurrenceIdMs is null)
            ?? throw new FormatException("iCalendar 资源缺少主日程。");
        if (string.IsNullOrWhiteSpace(master.Uid))
            throw new FormatException("iCalendar 日程缺少 UID。");

        return new QiliParsedEvent
        {
            Uid = master.Uid,
            Title = master.Title,
            StartMs = master.StartMs,
            EndMs = master.EndMs,
            AllDay = master.AllDay,
            TimeZoneId = master.TimeZoneId,
            Location = master.Location,
            Description = master.Description,
            RRule = master.RRule,
            ExDatesMs = master.ExDatesMs,
            RDatesMs = master.RDatesMs,
            RecurrenceIdMs = master.RecurrenceIdMs,
            Cancelled = master.Cancelled,
            ReminderMinutes = master.ReminderMinutes,
            Overrides = parsed.Where(e => e.RecurrenceIdMs is not null)
                .OrderBy(e => e.RecurrenceIdMs)
                .ToList(),
        };
    }

    public static IReadOnlyList<UnifiedCalendarEvent> ExpandToRange(
        QiliParsedEvent master,
        string sourceId,
        string sourceKind,
        string calendarName,
        bool readOnly,
        long? color,
        string etag,
        string davPath,
        long rangeStartMs,
        long rangeEndMs)
    {
        var results = new List<UnifiedCalendarEvent>();
        var overridesByOrigin = new Dictionary<long, QiliParsedEvent>();
        foreach (var ov in master.Overrides)
        {
            if (ov.RecurrenceIdMs is { } origin)
                overridesByOrigin[origin] = ov;
        }

        var durationMs = Math.Max(0, master.EndMs - master.StartMs);
        var defaultDuration = master.AllDay && durationMs == 0 ? DayMs : durationMs;

        UnifiedCalendarEvent Materialize(QiliParsedEvent source, long startMs, long endMs, string idSuffix) => new()
        {
            Id = string.IsNullOrEmpty(idSuffix) ? master.Uid : $"{master.Uid}#{idSuffix}",
            Uid = master.Uid,
            SourceId = sourceId,
            SourceKind = sourceKind,
            CalendarName = calendarName,
            Title = string.IsNullOrWhiteSpace(source.Title) ? "未命名日程" : source.Title.Trim(),
            Start = startMs,
            End = endMs > startMs ? endMs : startMs,
            AllDay = source.AllDay,
            Location = source.Location,
            Description = source.Description,
            EventType = InferEventType(source.Title, source.Description, calendarName),
            EventColor = color,
            TimeZone = source.TimeZoneId,
            ReadOnly = readOnly,
            Etag = etag,
            DavPath = davPath,
            RecurrenceRule = master.RRule,
            ReminderMinutes = [.. source.ReminderMinutes],
        };

        var hasRecurrence = !string.IsNullOrWhiteSpace(master.RRule) || master.RDatesMs.Count > 0;
        if (!hasRecurrence)
        {
            if (!master.Cancelled && Overlaps(master.StartMs, master.StartMs + defaultDuration, rangeStartMs, rangeEndMs))
                results.Add(Materialize(master, master.StartMs, master.StartMs + defaultDuration, string.Empty));
            return results;
        }

        var emittedOrigins = new HashSet<long>();
        var starts = new List<long>();
        if (!string.IsNullOrWhiteSpace(master.RRule))
        {
            starts.AddRange(ExpandRRule(master, rangeStartMs - defaultDuration, rangeEndMs));
        }
        else
        {
            starts.Add(master.StartMs);
        }
        starts.AddRange(master.RDatesMs);

        foreach (var occStart in starts.Distinct().Order())
        {
            if (results.Count >= MaxExpandedPerSeries) break;
            if (master.ExDatesMs.Contains(occStart)) continue;
            if (overridesByOrigin.TryGetValue(occStart, out var ov))
            {
                emittedOrigins.Add(occStart);
                if (!ov.Cancelled && Overlaps(ov.StartMs, ov.EndMs, rangeStartMs, rangeEndMs))
                    results.Add(Materialize(ov, ov.StartMs, ov.EndMs, occStart.ToString(CultureInfo.InvariantCulture)));
                continue;
            }
            if (master.Cancelled) continue;
            var occEnd = occStart + defaultDuration;
            if (Overlaps(occStart, occEnd, rangeStartMs, rangeEndMs))
                results.Add(Materialize(master, occStart, occEnd, occStart.ToString(CultureInfo.InvariantCulture)));
        }

        foreach (var (origin, ov) in overridesByOrigin)
        {
            if (emittedOrigins.Contains(origin) || ov.Cancelled) continue;
            if (Overlaps(ov.StartMs, ov.EndMs, rangeStartMs, rangeEndMs))
                results.Add(Materialize(ov, ov.StartMs, ov.EndMs, origin.ToString(CultureInfo.InvariantCulture)));
        }

        return results;
    }

    public static string BuildSimpleEvent(
        string uid,
        string title,
        long startMs,
        long endMs,
        bool allDay,
        string location,
        string description,
        string? timeZoneId = null,
        string? previousIcs = null,
        string? rrule = null,
        IReadOnlyList<int>? reminderMinutes = null)
    {
        if (string.IsNullOrWhiteSpace(uid)) throw new ArgumentException("UID 不能为空。", nameof(uid));
        if (string.IsNullOrWhiteSpace(title)) throw new ArgumentException("日程标题不能为空。", nameof(title));
        if (endMs <= startMs)
            endMs = allDay ? startMs + DayMs : startMs + 3_600_000L;

        var now = DateTimeOffset.UtcNow.ToString("yyyyMMdd'T'HHmmss'Z'", CultureInfo.InvariantCulture);
        var cleanRule = (rrule ?? string.Empty).Trim();
        if (cleanRule.StartsWith("RRULE:", StringComparison.OrdinalIgnoreCase))
            cleanRule = cleanRule[6..].Trim();
        var lines = new List<string> { "BEGIN:VCALENDAR" };

        List<string> extraCalendarProps = ["VERSION:2.0", "PRODID:-//Hinge//Qili Calendar//ZH"];
        RawEvent? prev = null;
        var nextSequence = 0;
        if (!string.IsNullOrWhiteSpace(previousIcs))
        {
            var unfolded = Unfold(previousIcs).Split('\n', StringSplitOptions.RemoveEmptyEntries);
            extraCalendarProps = [];
            var inEvent = false;
            var rawEvents = ParseRawEvents(previousIcs);
            prev = rawEvents.FirstOrDefault();
            if (prev != null)
            {
                var seqRaw = prev.First("SEQUENCE")?.Value.Trim();
                nextSequence = int.TryParse(seqRaw, out var s) ? s + 1 : 1;
            }
            foreach (var line in unfolded)
            {
                if (line.Equals("BEGIN:VCALENDAR", StringComparison.OrdinalIgnoreCase) ||
                    line.Equals("END:VCALENDAR", StringComparison.OrdinalIgnoreCase)) continue;
                if (line.Equals("BEGIN:VEVENT", StringComparison.OrdinalIgnoreCase)) { inEvent = true; continue; }
                if (line.Equals("END:VEVENT", StringComparison.OrdinalIgnoreCase)) { inEvent = false; continue; }
                if (!inEvent && !line.StartsWith("METHOD:", StringComparison.OrdinalIgnoreCase))
                    extraCalendarProps.Add(line);
            }
            if (!extraCalendarProps.Any(l => l.StartsWith("VERSION:", StringComparison.OrdinalIgnoreCase)))
                extraCalendarProps.Insert(0, "VERSION:2.0");
            if (!extraCalendarProps.Any(l => l.StartsWith("PRODID:", StringComparison.OrdinalIgnoreCase)))
                extraCalendarProps.Add("PRODID:-//Hinge//Qili Calendar//ZH");
        }

        lines.AddRange(extraCalendarProps);
        lines.Add("BEGIN:VEVENT");
        lines.Add($"UID:{Escape(uid.Trim())}");
        lines.Add($"DTSTAMP:{now}");
        lines.Add($"LAST-MODIFIED:{now}");
        lines.Add($"SEQUENCE:{nextSequence}");

        var managed = new HashSet<string>(StringComparer.OrdinalIgnoreCase)
        {
            "UID", "DTSTAMP", "LAST-MODIFIED", "DTSTART", "DTEND", "DURATION",
            "SUMMARY", "LOCATION", "DESCRIPTION", "RRULE", "SEQUENCE"
        };
        if (prev != null)
        {
            foreach (var prop in prev.Props)
            {
                if (!managed.Contains(prop.Name))
                    lines.Add(prop.Raw);
            }
        }

        if (allDay)
        {
            var startDate = DateTimeOffset.FromUnixTimeMilliseconds(startMs).UtcDateTime.Date;
            var endDate = DateTimeOffset.FromUnixTimeMilliseconds(endMs).UtcDateTime.Date;
            if (endDate <= startDate) endDate = startDate.AddDays(1);
            lines.Add($"DTSTART;VALUE=DATE:{startDate:yyyyMMdd}");
            lines.Add($"DTEND;VALUE=DATE:{endDate:yyyyMMdd}");
        }
        else
        {
            var s = DateTimeOffset.FromUnixTimeMilliseconds(startMs).ToUniversalTime();
            var e = DateTimeOffset.FromUnixTimeMilliseconds(endMs).ToUniversalTime();
            lines.Add($"DTSTART:{s:yyyyMMdd'T'HHmmss'Z'}");
            lines.Add($"DTEND:{e:yyyyMMdd'T'HHmmss'Z'}");
        }

        lines.Add($"SUMMARY:{Escape(title.Trim())}");
        if (!string.IsNullOrWhiteSpace(location))
            lines.Add($"LOCATION:{Escape(location.Trim())}");
        if (!string.IsNullOrWhiteSpace(description))
            lines.Add($"DESCRIPTION:{Escape(description.Trim())}");
        if (!string.IsNullOrWhiteSpace(cleanRule))
            lines.Add($"RRULE:{cleanRule}");
        if (reminderMinutes is { Count: > 0 })
        {
            foreach (var min in reminderMinutes.Where(m => m >= 0).Distinct().Order())
            {
                lines.Add("BEGIN:VALARM");
                lines.Add("ACTION:DISPLAY");
                lines.Add($"DESCRIPTION:{Escape(title.Trim())}");
                lines.Add($"TRIGGER:{FormatAlarmTrigger(min)}");
                lines.Add("END:VALARM");
            }
        }
        lines.Add("END:VEVENT");
        lines.Add("END:VCALENDAR");

        var sb = new StringBuilder();
        foreach (var line in lines)
            sb.Append(FoldLine(line)).Append("\r\n");
        return sb.ToString();
    }

    public static string FormatAlarmTrigger(int minutesBefore)
    {
        var m = Math.Max(0, minutesBefore);
        if (m == 0) return "PT0S";
        if (m % 1440 == 0) return $"-P{m / 1440}D";
        if (m % 60 == 0) return $"-PT{m / 60}H";
        return $"-PT{m}M";
    }

    public static string DescribeRRule(string? rrule)
    {
        if (string.IsNullOrWhiteSpace(rrule)) return "不重复";
        var rule = rrule.Trim();
        if (rule.StartsWith("RRULE:", StringComparison.OrdinalIgnoreCase)) rule = rule[6..];
        var parts = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var seg in rule.Split(';', StringSplitOptions.RemoveEmptyEntries))
        {
            var kv = seg.Split('=', 2);
            if (kv.Length == 2) parts[kv[0].Trim()] = kv[1].Trim();
        }
        var interval = parts.TryGetValue("INTERVAL", out var ivRaw) && int.TryParse(ivRaw, out var iv) && iv > 0 ? iv : 1;
        var freq = parts.GetValueOrDefault("FREQ", string.Empty).ToUpperInvariant() switch
        {
            "DAILY" => interval == 1 ? "每天" : $"每 {interval} 天",
            "WEEKLY" => interval == 1 ? "每周" : $"每 {interval} 周",
            "MONTHLY" => interval == 1 ? "每月" : $"每 {interval} 月",
            "YEARLY" => interval == 1 ? "每年" : $"每 {interval} 年",
            _ => string.Empty,
        };
        if (freq.Length == 0) return "自定义重复";
        var suffix = parts.TryGetValue("COUNT", out var cnt) ? $" · 共 {cnt} 次"
            : parts.TryGetValue("UNTIL", out var until) ? $" · 截止 {until[..Math.Min(8, until.Length)]}"
            : string.Empty;
        return $"{freq}重复{suffix}";
    }

    public static string DescribeReminder(int? minutes) => minutes switch
    {
        null or < 0 => "不提醒",
        0 => "日程开始时",
        < 60 => $"提前 {minutes} 分钟",
        var m when m % 1440 == 0 => $"提前 {m / 1440} 天",
        var m when m % 60 == 0 => $"提前 {m / 60} 小时",
        var m => $"提前 {m} 分钟",
    };

    public static IReadOnlyList<(string Uid, string Ics)> SplitCalendarIcs(string ics)
    {
        var lines = Unfold(ics).Split('\n', StringSplitOptions.RemoveEmptyEntries);
        var timezones = new Dictionary<string, List<string>>(StringComparer.Ordinal);
        var byUid = new Dictionary<string, List<List<string>>>(StringComparer.Ordinal);
        var inTz = false;
        var inEvent = false;
        var buffer = new List<string>();
        var tzId = string.Empty;
        var uid = string.Empty;

        foreach (var raw in lines)
        {
            var upper = raw.ToUpperInvariant();
            if (upper == "BEGIN:VTIMEZONE") { inTz = true; tzId = string.Empty; buffer.Clear(); buffer.Add(raw); }
            else if (upper == "END:VTIMEZONE") { buffer.Add(raw); if (tzId.Length > 0) timezones[tzId] = [.. buffer]; inTz = false; }
            else if (upper == "BEGIN:VEVENT") { inEvent = true; uid = string.Empty; buffer.Clear(); buffer.Add(raw); }
            else if (upper == "END:VEVENT")
            {
                buffer.Add(raw);
                if (uid.Length > 0)
                {
                    if (!byUid.TryGetValue(uid, out var list)) byUid[uid] = list = [];
                    list.Add([.. buffer]);
                }
                inEvent = false;
            }
            else if (inTz || inEvent)
            {
                var p = new Prop(raw);
                if (inTz && p.Name == "TZID") tzId = p.Value.Trim();
                if (inEvent && p.Name == "UID" && uid.Length == 0) uid = Unescape(p.Value.Trim());
                buffer.Add(raw);
            }
        }

        var result = new List<(string Uid, string Ics)>();
        foreach (var (id, blocks) in byUid)
        {
            var usedTz = new HashSet<string>(StringComparer.Ordinal);
            foreach (var b in blocks)
                foreach (var l in b)
                    if (new Prop(l).GetParam("TZID") is { } tz && timezones.ContainsKey(tz))
                        usedTz.Add(tz);

            var outLines = new List<string> { "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Hinge//Qili Calendar//ZH" };
            foreach (var tz in usedTz) outLines.AddRange(timezones[tz]);
            foreach (var b in blocks) outLines.AddRange(b);
            outLines.Add("END:VCALENDAR");
            var sb = new StringBuilder();
            foreach (var l in outLines) sb.Append(FoldLine(l)).Append("\r\n");
            result.Add((id, sb.ToString()));
        }
        return result;
    }

    public static string MergeCalendarIcs(IEnumerable<string> icsList)
    {
        var timezones = new Dictionary<string, List<string>>(StringComparer.Ordinal);
        var events = new List<List<string>>();
        foreach (var ics in icsList)
        {
            var lines = Unfold(ics).Split('\n', StringSplitOptions.RemoveEmptyEntries);
            var inTz = false;
            var inEvent = false;
            var buffer = new List<string>();
            var tzId = string.Empty;
            foreach (var raw in lines)
            {
                var upper = raw.ToUpperInvariant();
                if (upper == "BEGIN:VTIMEZONE") { inTz = true; tzId = string.Empty; buffer.Clear(); buffer.Add(raw); }
                else if (upper == "END:VTIMEZONE") { buffer.Add(raw); if (tzId.Length > 0) timezones[tzId] = [.. buffer]; inTz = false; }
                else if (upper == "BEGIN:VEVENT") { inEvent = true; buffer.Clear(); buffer.Add(raw); }
                else if (upper == "END:VEVENT") { buffer.Add(raw); events.Add([.. buffer]); inEvent = false; }
                else if (inTz || inEvent)
                {
                    if (inTz && new Prop(raw).Name == "TZID") tzId = new Prop(raw).Value.Trim();
                    buffer.Add(raw);
                }
            }
        }
        var outLines = new List<string> { "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Hinge//Qili Calendar//ZH" };
        foreach (var tz in timezones.Values) outLines.AddRange(tz);
        foreach (var ev in events) outLines.AddRange(ev);
        outLines.Add("END:VCALENDAR");
        var sb = new StringBuilder();
        foreach (var l in outLines) sb.Append(FoldLine(l)).Append("\r\n");
        return sb.ToString();
    }

    private static List<RawEvent> ParseRawEvents(string ics)
    {
        var list = new List<RawEvent>();
        RawEvent? current = null;
        var inAlarm = false;
        var lines = Unfold(ics).Split('\n', StringSplitOptions.RemoveEmptyEntries);
        foreach (var line in lines)
        {
            var upper = line.ToUpperInvariant();
            if (upper == "BEGIN:VEVENT")
            {
                current = new RawEvent();
                inAlarm = false;
            }
            else if (upper == "END:VEVENT")
            {
                if (current != null) list.Add(current);
                current = null;
                inAlarm = false;
            }
            else if (upper == "BEGIN:VALARM")
            {
                inAlarm = true;
            }
            else if (upper == "END:VALARM")
            {
                inAlarm = false;
            }
            else if (current != null)
            {
                var prop = new Prop(line);
                if (inAlarm)
                {
                    if (prop.Name == "TRIGGER" && ParseAlarmMinutesBefore(prop.Value.Trim()) is { } mins)
                        current.AlarmTriggersMin.Add(mins);
                }
                else
                {
                    current.Props.Add(prop);
                }
            }
        }
        return list;
    }

    private static int? ParseAlarmMinutesBefore(string raw)
    {
        if (raw is "PT0S" or "P0D" or "-PT0S" or "0") return 0;
        if (!raw.StartsWith("-P", StringComparison.Ordinal)) return null;
        var ms = ParseDurationMs(raw[1..]);
        return ms > 0 ? (int)(ms / 60_000L) : null;
    }

    private static QiliParsedEvent ConvertRawEvent(RawEvent raw)
    {
        var startProp = raw.First("DTSTART") ?? raw.First("RECURRENCE-ID")
            ?? throw new FormatException("VEVENT 缺少 DTSTART。");
        var (startMs, allDay, zone) = ParseDateTime(startProp, DefaultFloatingZone);
        long endMs;
        var endProp = raw.First("DTEND");
        var durationProp = raw.First("DURATION");
        if (endProp != null)
        {
            endMs = ParseDateTime(endProp, zone).Ms;
        }
        else if (durationProp != null)
        {
            endMs = startMs + ParseDurationMs(durationProp.Value);
        }
        else
        {
            endMs = allDay ? startMs + DayMs : startMs;
        }
        if (endMs < startMs) endMs = allDay ? startMs + DayMs : startMs;

        var recProp = raw.First("RECURRENCE-ID");
        long? recMs = recProp != null ? ParseDateTime(recProp, zone).Ms : null;

        var exDates = new HashSet<long>();
        foreach (var prop in raw.Props.Where(p => p.Name == "EXDATE"))
        {
            foreach (var token in prop.Value.Split(',', StringSplitOptions.RemoveEmptyEntries))
                exDates.Add(ParseDateTimeValue(token.Trim(), prop.GetParam("TZID"), zone).Ms);
        }
        var rDates = new List<long>();
        foreach (var prop in raw.Props.Where(p => p.Name == "RDATE"))
        {
            if (string.Equals(prop.GetParam("VALUE"), "PERIOD", StringComparison.OrdinalIgnoreCase)) continue;
            foreach (var token in prop.Value.Split(',', StringSplitOptions.RemoveEmptyEntries))
                rDates.Add(ParseDateTimeValue(token.Trim(), prop.GetParam("TZID"), zone).Ms);
        }

        return new QiliParsedEvent
        {
            Uid = raw.Text("UID"),
            Title = raw.Text("SUMMARY"),
            StartMs = startMs,
            EndMs = endMs,
            AllDay = allDay,
            TimeZoneId = allDay ? "UTC" : zone.Id,
            Location = raw.Text("LOCATION"),
            Description = raw.Text("DESCRIPTION"),
            RRule = raw.First("RRULE")?.Value.Trim() ?? string.Empty,
            ExDatesMs = exDates,
            RDatesMs = rDates,
            RecurrenceIdMs = recMs,
            Cancelled = string.Equals(raw.Text("STATUS"), "CANCELLED", StringComparison.OrdinalIgnoreCase),
            ReminderMinutes = raw.AlarmTriggersMin.Distinct().Order().ToList(),
        };
    }

    private static (long Ms, bool AllDay, TimeZoneInfo Zone) ParseDateTime(Prop prop, TimeZoneInfo fallbackZone) =>
        ParseDateTimeValue(prop.Value.Trim(), prop.GetParam("TZID"), fallbackZone);

    private static (long Ms, bool AllDay, TimeZoneInfo Zone) ParseDateTimeValue(
        string value,
        string? tzid,
        TimeZoneInfo fallbackZone)
    {
        if (value.Length == 8 && DateTime.TryParseExact(
                value, "yyyyMMdd", CultureInfo.InvariantCulture, DateTimeStyles.None, out var dateOnly))
        {
            var utcMidnight = new DateTimeOffset(DateTime.SpecifyKind(dateOnly.Date, DateTimeKind.Utc));
            return (utcMidnight.ToUnixTimeMilliseconds(), true, TimeZoneInfo.Utc);
        }

        var isUtc = value.EndsWith('Z') || value.EndsWith('z');
        var core = isUtc ? value[..^1] : value;
        if (!DateTime.TryParseExact(core, "yyyyMMdd'T'HHmmss", CultureInfo.InvariantCulture, DateTimeStyles.None, out var local))
            throw new FormatException($"无法解析 iCalendar 时间：{value}");

        if (isUtc)
            return (new DateTimeOffset(DateTime.SpecifyKind(local, DateTimeKind.Utc)).ToUnixTimeMilliseconds(), false, TimeZoneInfo.Utc);

        var zone = string.IsNullOrWhiteSpace(tzid) ? fallbackZone : ResolveTimeZone(tzid);
        var unspecified = DateTime.SpecifyKind(local, DateTimeKind.Unspecified);
        var offset = zone.GetUtcOffset(unspecified);
        return (new DateTimeOffset(unspecified, offset).ToUnixTimeMilliseconds(), false, zone);
    }

    private static long ParseDurationMs(string raw)
    {
        var text = raw.Trim();
        if (Regex.IsMatch(text, @"^P\d+S$"))
            text = "PT" + text[1..];
        var match = Regex.Match(text, @"^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$");
        if (!match.Success) return 0;
        var sign = match.Groups[1].Value == "-" ? -1L : 1L;
        long Val(int g) => match.Groups[g].Success ? long.Parse(match.Groups[g].Value, CultureInfo.InvariantCulture) : 0L;
        var totalSeconds = Val(2) * 7 * 86400 + Val(3) * 86400 + Val(4) * 3600 + Val(5) * 60 + Val(6);
        return sign * totalSeconds * 1000L;
    }

    private static IEnumerable<long> ExpandRRule(QiliParsedEvent master, long windowStartMs, long windowEndMs)
    {
        var parts = master.RRule.Split(';', StringSplitOptions.RemoveEmptyEntries)
            .Select(p => p.Split('=', 2))
            .Where(kv => kv.Length == 2)
            .ToDictionary(kv => kv[0].Trim().ToUpperInvariant(), kv => kv[1].Trim(), StringComparer.OrdinalIgnoreCase);

        if (!parts.TryGetValue("FREQ", out var freq)) yield break;
        freq = freq.ToUpperInvariant();
        var interval = parts.TryGetValue("INTERVAL", out var intStr) && int.TryParse(intStr, out var iv) && iv > 0 ? iv : 1;
        int? count = parts.TryGetValue("COUNT", out var cStr) && int.TryParse(cStr, out var cv) && cv > 0 ? cv : null;
        var zone = master.AllDay ? TimeZoneInfo.Utc : ResolveTimeZone(master.TimeZoneId);
        long untilMs = long.MaxValue;
        if (parts.TryGetValue("UNTIL", out var uStr))
        {
            try
            {
                untilMs = ParseDateTimeValue(uStr, null, zone).Ms;
                if (master.AllDay && uStr.Length == 8) untilMs += DayMs - 1;
            }
            catch { }
        }

        var byDay = parts.TryGetValue("BYDAY", out var bd)
            ? bd.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(ParseByDayToken).Where(x => x != null).Select(x => x!.Value).ToList()
            : null;
        var byMonthDay = parts.TryGetValue("BYMONTHDAY", out var bmd)
            ? bmd.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(s => int.TryParse(s, out var v) ? v : 0).Where(v => v != 0).ToHashSet()
            : null;
        var byMonth = parts.TryGetValue("BYMONTH", out var bm)
            ? bm.Split(',', StringSplitOptions.RemoveEmptyEntries).Select(s => int.TryParse(s, out var v) ? v : 0).Where(v => v is >= 1 and <= 12).ToHashSet()
            : null;

        var seedOffset = DateTimeOffset.FromUnixTimeMilliseconds(master.StartMs);
        var seedLocal = master.AllDay
            ? DateTime.SpecifyKind(seedOffset.UtcDateTime, DateTimeKind.Unspecified)
            : DateTime.SpecifyKind(TimeZoneInfo.ConvertTime(seedOffset, zone).DateTime, DateTimeKind.Unspecified);
        var tod = seedLocal.TimeOfDay;

        long ToMs(DateTime localDateTime) => master.AllDay
            ? new DateTimeOffset(DateTime.SpecifyKind(localDateTime.Date, DateTimeKind.Utc)).ToUnixTimeMilliseconds()
            : new DateTimeOffset(localDateTime, zone.GetUtcOffset(localDateTime)).ToUnixTimeMilliseconds();

        var produced = 0;
        var iterations = 0;
        const int maxIterations = 2500;

        bool Emit(long ms, out bool shouldStop)
        {
            shouldStop = false;
            if (ms < master.StartMs) return false;
            if (ms > untilMs || ms > windowEndMs) { shouldStop = true; return false; }
            produced++;
            if (count is { } c && produced > c) { shouldStop = true; return false; }
            return ms >= windowStartMs;
        }

        if (freq == "DAILY")
        {
            var day = seedLocal.Date;
            if (count is null && byDay is null && byMonth is null && byMonthDay is null && master.StartMs < windowStartMs)
            {
                var skipDays = Math.Max(0, (int)((windowStartMs - master.StartMs) / DayMs) - interval);
                var steps = skipDays / interval;
                day = day.AddDays(steps * interval);
            }
            while (iterations++ < maxIterations)
            {
                var ms = ToMs(day + tod);
                if (ms > untilMs || ms > windowEndMs) yield break;
                var ok = (byMonth is null || byMonth.Contains(day.Month))
                    && (byMonthDay is null || byMonthDay.Contains(day.Day))
                    && (byDay is null || byDay.Any(d => d.Ordinal == 0 && d.Day == day.DayOfWeek));
                if (ok)
                {
                    if (Emit(ms, out var stop)) yield return ms;
                    if (stop) yield break;
                }
                day = day.AddDays(interval);
            }
        }
        else if (freq == "WEEKLY")
        {
            var weekStart = seedLocal.Date.AddDays(-(((int)seedLocal.DayOfWeek + 6) % 7));
            var targetDays = byDay is { Count: > 0 }
                ? byDay.Where(d => d.Ordinal == 0).Select(d => d.Day).Distinct().ToList()
                : [seedLocal.DayOfWeek];
            targetDays.Sort((a, b) => (((int)a + 6) % 7).CompareTo(((int)b + 6) % 7));

            if (count is null && master.StartMs < windowStartMs)
            {
                var skipWeeks = Math.Max(0, (int)((windowStartMs - master.StartMs) / (7 * DayMs)) - interval);
                var steps = skipWeeks / interval;
                weekStart = weekStart.AddDays(steps * 7 * interval);
            }
            while (iterations++ < maxIterations)
            {
                if (ToMs(weekStart + tod) > untilMs || ToMs(weekStart + tod) > windowEndMs) yield break;
                foreach (var dow in targetDays)
                {
                    var offset = ((int)dow + 6) % 7;
                    var date = weekStart.AddDays(offset);
                    if (byMonth is not null && !byMonth.Contains(date.Month)) continue;
                    var ms = ToMs(date + tod);
                    if (Emit(ms, out var stop)) yield return ms;
                    if (stop) yield break;
                }
                weekStart = weekStart.AddDays(7 * interval);
            }
        }
        else if (freq == "MONTHLY")
        {
            var monthStart = new DateTime(seedLocal.Year, seedLocal.Month, 1);
            while (iterations++ < maxIterations)
            {
                if (ToMs(monthStart + tod) > untilMs || ToMs(monthStart + tod) > windowEndMs) yield break;
                var candidates = MonthlyCandidates(monthStart.Year, monthStart.Month, seedLocal.Day, byDay, byMonthDay);
                foreach (var date in candidates)
                {
                    if (byMonth is not null && !byMonth.Contains(date.Month)) continue;
                    var ms = ToMs(date + tod);
                    if (Emit(ms, out var stop)) yield return ms;
                    if (stop) yield break;
                }
                monthStart = monthStart.AddMonths(interval);
            }
        }
        else if (freq == "YEARLY")
        {
            var year = seedLocal.Year;
            while (iterations++ < maxIterations)
            {
                var yearProbe = new DateTime(year, 1, 1);
                if (ToMs(yearProbe + tod) > untilMs || ToMs(yearProbe + tod) > windowEndMs) yield break;
                List<int> months = byMonth is { Count: > 0 } ? byMonth.Order().ToList() : [seedLocal.Month];
                foreach (var month in months)
                {
                    var candidates = MonthlyCandidates(year, month, seedLocal.Day, byDay, byMonthDay);
                    foreach (var date in candidates)
                    {
                        var ms = ToMs(date + tod);
                        if (Emit(ms, out var stop)) yield return ms;
                        if (stop) yield break;
                    }
                }
                year += interval;
            }
        }
    }

    private static List<DateTime> MonthlyCandidates(
        int year,
        int month,
        int defaultDay,
        List<(int Ordinal, DayOfWeek Day)>? byDay,
        HashSet<int>? byMonthDay)
    {
        var daysInMonth = DateTime.DaysInMonth(year, month);
        var results = new List<DateTime>();
        if (byMonthDay is { Count: > 0 })
        {
            foreach (var raw in byMonthDay)
            {
                var day = raw > 0 ? raw : daysInMonth + 1 + raw;
                if (day >= 1 && day <= daysInMonth)
                    results.Add(new DateTime(year, month, day));
            }
        }
        else if (byDay is { Count: > 0 })
        {
            foreach (var (ord, dow) in byDay)
            {
                var matches = Enumerable.Range(1, daysInMonth)
                    .Select(d => new DateTime(year, month, d))
                    .Where(dt => dt.DayOfWeek == dow)
                    .ToList();
                if (ord == 0) results.AddRange(matches);
                else if (ord > 0 && ord <= matches.Count) results.Add(matches[ord - 1]);
                else if (ord < 0 && -ord <= matches.Count) results.Add(matches[^(-ord)]);
            }
        }
        else if (defaultDay >= 1 && defaultDay <= daysInMonth)
        {
            results.Add(new DateTime(year, month, defaultDay));
        }
        return results.Distinct().Order().ToList();
    }

    private static (int Ordinal, DayOfWeek Day)? ParseByDayToken(string raw)
    {
        var match = Regex.Match(raw.Trim().ToUpperInvariant(), @"^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$");
        if (!match.Success) return null;
        var ord = match.Groups[1].Success ? int.Parse(match.Groups[1].Value, CultureInfo.InvariantCulture) : 0;
        var day = match.Groups[2].Value switch
        {
            "MO" => DayOfWeek.Monday,
            "TU" => DayOfWeek.Tuesday,
            "WE" => DayOfWeek.Wednesday,
            "TH" => DayOfWeek.Thursday,
            "FR" => DayOfWeek.Friday,
            "SA" => DayOfWeek.Saturday,
            _ => DayOfWeek.Sunday,
        };
        return (ord, day);
    }

    private static bool Overlaps(long start, long end, long rangeStart, long rangeEnd) =>
        start < rangeEnd && (end == start ? start >= rangeStart : end > rangeStart);

    public static TimeZoneInfo ResolveTimeZone(string? id)
    {
        if (string.IsNullOrWhiteSpace(id)) return DefaultFloatingZone;
        var clean = id.Trim().TrimStart('/');
        if (TimeZoneInfo.TryFindSystemTimeZoneById(clean, out var zone)) return zone;
        if (clean.Equals("Asia/Shanghai", StringComparison.OrdinalIgnoreCase) &&
            TimeZoneInfo.TryFindSystemTimeZoneById("China Standard Time", out var cst))
            return cst;
        if (TimeZoneInfo.TryConvertIanaIdToWindowsId(clean, out var winId) &&
            TimeZoneInfo.TryFindSystemTimeZoneById(winId, out var winZone))
            return winZone;
        return TimeZoneInfo.Local;
    }

    private static string Unfold(string ics)
    {
        var text = ics.TrimStart('\uFEFF').Replace("\r\n", "\n").Replace('\r', '\n');
        return Regex.Replace(text, @"\n[ \t]", string.Empty);
    }

    private static int FindParamSeparator(string line)
    {
        var quoted = false;
        for (var i = 0; i < line.Length; i++)
        {
            if (line[i] == '"') quoted = !quoted;
            else if (line[i] == ':' && !quoted) return i;
        }
        return -1;
    }

    private static string Unescape(string value)
    {
        var sb = new StringBuilder(value.Length);
        var escaped = false;
        foreach (var c in value)
        {
            if (escaped)
            {
                sb.Append(c is 'n' or 'N' ? '\n' : c);
                escaped = false;
            }
            else if (c == '\\')
            {
                escaped = true;
            }
            else
            {
                sb.Append(c);
            }
        }
        if (escaped) sb.Append('\\');
        return sb.ToString();
    }

    private static string Escape(string value) => value
        .Replace("\\", "\\\\", StringComparison.Ordinal)
        .Replace(",", "\\,", StringComparison.Ordinal)
        .Replace(";", "\\;", StringComparison.Ordinal)
        .Replace("\r\n", "\n", StringComparison.Ordinal)
        .Replace('\r', '\n')
        .Replace("\n", "\\n", StringComparison.Ordinal);

    private static string FoldLine(string line)
    {
        var sb = new StringBuilder(line.Length + 8);
        var bytes = 0;
        foreach (var rune in line.EnumerateRunes())
        {
            var len = rune.Utf8SequenceLength;
            if (bytes + len > 75)
            {
                sb.Append("\r\n ");
                bytes = 1;
            }
            sb.Append(rune.ToString());
            bytes += len;
        }
        return sb.ToString();
    }

    private static string InferEventType(string title, string description, string calendarName)
    {
        var text = $"{title}\n{description}\n{calendarName}".ToLowerInvariant();
        if (text.Contains("生日", StringComparison.Ordinal) || text.Contains("birthday", StringComparison.Ordinal))
            return "生日";
        if (text.Contains("纪念日", StringComparison.Ordinal) || text.Contains("anniversary", StringComparison.Ordinal))
            return "纪念日";
        if (text.Contains("倒数日", StringComparison.Ordinal) || text.Contains("countdown", StringComparison.Ordinal))
            return "倒数日";
        if (Regex.IsMatch(title, @"\b(?:G|D|C|Z|T|K)\d{1,4}\b", RegexOptions.IgnoreCase) ||
            text.Contains("高铁", StringComparison.Ordinal) || text.Contains("航班", StringComparison.Ordinal))
            return "出行";
        return string.Empty;
    }
}
