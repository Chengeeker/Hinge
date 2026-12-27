using System.Net;
using System.Text;
using Hinge.Core;

namespace Hinge.Tests;

public class CalendarTests
{
    [Fact]
    public void AllDayEvent_UsesUtcDateAndExclusiveEnd()
    {
        var start = new DateTimeOffset(2026, 9, 14, 0, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var end = new DateTimeOffset(2026, 9, 15, 0, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();

        var range = CalendarEventDateRange.GetInclusiveDates(start, end, allDay: true);

        Assert.Equal(new DateTime(2026, 9, 14), range.StartDate);
        Assert.Equal(new DateTime(2026, 9, 14), range.EndDate);
    }

    [Fact]
    public void MultiDayAllDayEvent_KeepsEveryRealDayOnly()
    {
        var start = new DateTimeOffset(2026, 9, 14, 0, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var end = new DateTimeOffset(2026, 9, 16, 0, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();

        var range = CalendarEventDateRange.GetInclusiveDates(start, end, allDay: true);

        Assert.Equal(new DateTime(2026, 9, 14), range.StartDate);
        Assert.Equal(new DateTime(2026, 9, 15), range.EndDate);
    }

    [Fact]
    public void Deduplicator_PrefersQiliPersonalAndEnrichesMetadata()
    {
        var start = new DateTimeOffset(2026, 12, 28, 1, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var end = start + 3_600_000L;

        var result = CalendarEventDeduplicator.Merge([
            new UnifiedCalendarEvent
            {
                Uid = "evt-1@qili",
                SourceId = "phone:2",
                SourceKind = CalendarSourceKinds.PhoneQiliLocal,
                CalendarName = "栖历 · 个人日历",
                Title = "项目评审",
                Start = start,
                End = end,
                Location = "3号会议室",
                Description = "带好演示稿",
                EventType = "工作",
                ReadOnly = true,
            },
            new UnifiedCalendarEvent
            {
                Uid = "evt-1@qili",
                SourceId = "qili:personal",
                SourceKind = CalendarSourceKinds.QiliPersonal,
                CalendarName = "个人日历",
                Title = "项目评审",
                Start = start,
                End = end,
                Location = "3号会议室",
                Description = "",
                EventColor = 0xFF185846L,
                ReadOnly = false,
            },
        ]);

        var single = Assert.Single(result.Events);
        Assert.Equal(CalendarSourceKinds.QiliPersonal, single.SourceKind);
        Assert.False(single.ReadOnly);
        Assert.Equal("带好演示稿", single.Description);
        Assert.Equal("工作", single.EventType);
        Assert.Equal(0xFF185846L, single.EventColor);
        Assert.Equal(1, result.ExactMergedCount);
        Assert.Equal(2, single.MergedSources.Count);
        Assert.Equal(1, single.DuplicateCount);
    }

    [Fact]
    public void Deduplicator_MergesBirthdaySuffixAliasAcrossSources()
    {
        var start = new DateTimeOffset(2026, 5, 10, 0, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var end = start + 86_400_000L;

        var result = CalendarEventDeduplicator.Merge([
            new UnifiedCalendarEvent
            {
                Id = "local-99",
                SourceId = "phone:7",
                SourceKind = CalendarSourceKinds.PhoneLocal,
                CalendarName = "oplus_new_birthday_default_calendar",
                Title = "张三",
                Start = start,
                End = end,
                AllDay = true,
            },
            new UnifiedCalendarEvent
            {
                Uid = "bday-1@qili",
                SourceId = "qili:personal",
                SourceKind = CalendarSourceKinds.QiliPersonal,
                CalendarName = "个人日历",
                Title = "张三的生日",
                Start = start,
                End = end,
                AllDay = true,
                ReadOnly = false,
            },
        ]);

        var single = Assert.Single(result.Events);
        Assert.Equal("张三的生日", single.Title);
        Assert.Equal(CalendarSourceKinds.QiliPersonal, single.SourceKind);
        Assert.Equal(1, result.ExactMergedCount);
    }

    [Fact]
    public void Deduplicator_FlagsNearMatchWithoutMerging()
    {
        var start = new DateTimeOffset(2026, 12, 29, 2, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();

        var result = CalendarEventDeduplicator.Merge([
            new UnifiedCalendarEvent
            {
                Uid = "a@qili",
                SourceId = "qili:personal",
                SourceKind = CalendarSourceKinds.QiliPersonal,
                CalendarName = "个人日历",
                Title = "牙医预约",
                Start = start,
                End = start + 3_600_000L,
            },
            new UnifiedCalendarEvent
            {
                Uid = "b@phone",
                SourceId = "phone:1",
                SourceKind = CalendarSourceKinds.PhoneLocal,
                CalendarName = "本地日历",
                Title = "牙医预约",
                Start = start + 10 * 60_000L,
                End = start + 70 * 60_000L,
            },
        ]);

        Assert.Equal(2, result.Events.Count);
        Assert.Equal(0, result.ExactMergedCount);
        Assert.Equal(2, result.NearMatchCount);
        Assert.All(result.Events, e => Assert.True(e.PossibleDuplicate));
    }

    [Fact]
    public void Deduplicator_HidingPrimarySourceRevealsFallbackMirror()
    {
        var start = new DateTimeOffset(2026, 12, 30, 1, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var events = new[]
        {
            new UnifiedCalendarEvent
            {
                Uid = "x@qili",
                SourceId = "qili:personal",
                SourceKind = CalendarSourceKinds.QiliPersonal,
                CalendarName = "个人日历",
                Title = "周会",
                Start = start,
                End = start + 1_800_000L,
                ReadOnly = false,
            },
            new UnifiedCalendarEvent
            {
                Uid = "x@qili",
                SourceId = "phone:5",
                SourceKind = CalendarSourceKinds.PhoneQiliLocal,
                CalendarName = "栖历 · 个人日历",
                Title = "周会",
                Start = start,
                End = start + 1_800_000L,
                ReadOnly = true,
            },
        };

        var result = CalendarEventDeduplicator.Merge(events, new HashSet<string> { "qili:personal" });
        var single = Assert.Single(result.Events);
        Assert.Equal(CalendarSourceKinds.PhoneQiliLocal, single.SourceKind);
    }

    [Fact]
    public void Deduplicator_SurfacesUidConflictInsteadOfSilentMerge()
    {
        var start = new DateTimeOffset(2026, 12, 31, 1, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var result = CalendarEventDeduplicator.Merge([
            new UnifiedCalendarEvent
            {
                Uid = "same-uid",
                SourceId = "qili:personal",
                SourceKind = CalendarSourceKinds.QiliPersonal,
                CalendarName = "个人日历",
                Title = "版本A",
                Start = start,
                End = start + 3_600_000L,
            },
            new UnifiedCalendarEvent
            {
                Uid = "same-uid",
                SourceId = "phone:1",
                SourceKind = CalendarSourceKinds.PhoneLocal,
                CalendarName = "本地日历",
                Title = "版本B",
                Start = start,
                End = start + 3_600_000L,
            },
        ]);

        Assert.Equal(2, result.Events.Count);
        Assert.All(result.Events, e => Assert.NotEmpty(e.ConflictNote));
    }

    [Fact]
    public void QiliIcal_ExpandsWeeklyWithExdateAndOverride()
    {
        const string ics =
            "BEGIN:VCALENDAR\r\n" +
            "VERSION:2.0\r\n" +
            "BEGIN:VEVENT\r\n" +
            "UID:series-1@qili\r\n" +
            "SUMMARY:晨会\r\n" +
            "DTSTART;TZID=Asia/Shanghai:20261201T090000\r\n" +
            "DTEND;TZID=Asia/Shanghai:20261201T093000\r\n" +
            "RRULE:FREQ=WEEKLY;COUNT=3\r\n" +
            "EXDATE;TZID=Asia/Shanghai:20261208T090000\r\n" +
            "END:VEVENT\r\n" +
            "BEGIN:VEVENT\r\n" +
            "UID:series-1@qili\r\n" +
            "RECURRENCE-ID;TZID=Asia/Shanghai:20261215T090000\r\n" +
            "SUMMARY:晨会（顺延）\r\n" +
            "DTSTART;TZID=Asia/Shanghai:20261215T100000\r\n" +
            "DTEND;TZID=Asia/Shanghai:20261215T103000\r\n" +
            "END:VEVENT\r\n" +
            "END:VCALENDAR\r\n";

        var parsed = QiliIcal.Parse(ics);
        var rangeStart = new DateTimeOffset(2026, 12, 1, 0, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var rangeEnd = new DateTimeOffset(2026, 12, 31, 0, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var expanded = QiliIcal.ExpandToRange(
            parsed, "qili:personal", CalendarSourceKinds.QiliPersonal, "个人日历",
            false, 0xFF185846L, "\"e1\"", "/dav/calendars/u/personal/s.ics", rangeStart, rangeEnd);

        Assert.Equal(2, expanded.Count);
        Assert.Equal("晨会", expanded[0].Title);
        Assert.Equal("晨会（顺延）", expanded[1].Title);
    }

    [Fact]
    public void QiliIcal_BuildSimpleEventRoundTrips()
    {
        var start = new DateTimeOffset(2026, 12, 27, 6, 0, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        var end = start + 3_600_000L;
        var ics = QiliIcal.BuildSimpleEvent("hinge-test@hinge", "喝茶,聊天;复盘", start, end, false, "A区", "第一行\n第二行");
        var parsed = QiliIcal.Parse(ics);

        Assert.Equal("hinge-test@hinge", parsed.Uid);
        Assert.Equal("喝茶,聊天;复盘", parsed.Title);
        Assert.Equal("A区", parsed.Location);
        Assert.Equal("第一行\n第二行", parsed.Description);
        Assert.Equal(start, parsed.StartMs);
        Assert.Equal(end, parsed.EndMs);
    }

    [Fact]
    public async Task QiliCalDavClient_WebPassword32HexStillIssuesDeviceKey()
    {
        var calls = new List<string>();
        var handler = new StubHttpMessageHandler(req =>
        {
            var path = req.RequestUri!.AbsolutePath;
            calls.Add($"{req.Method.Method} {path}");
            return (req.Method.Method, path) switch
            {
                ("PROPFIND", "/dav/calendars/alice/personal/") => new HttpResponseMessage((HttpStatusCode)207)
                {
                    Headers = { { "X-Qili-Auth", "web" } },
                    Content = new StringContent("""<?xml version="1.0"?><D:multistatus xmlns:D="DAV:"/>""", Encoding.UTF8, "application/xml"),
                },
                ("GET", "/api/salt") => new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new StringContent("""{"salt":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"}""", Encoding.UTF8, "application/json"),
                },
                ("POST", "/api/login") => new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Headers = { { "Set-Cookie", "__Host-qili=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa; Path=/; HttpOnly" } },
                    Content = new StringContent("{}", Encoding.UTF8, "application/json"),
                },
                ("POST", "/api/devices") => new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new StringContent("""{"password":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}""", Encoding.UTF8, "application/json"),
                },
                ("POST", "/api/logout") => new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new StringContent("{}", Encoding.UTF8, "application/json"),
                },
                _ => new HttpResponseMessage(HttpStatusCode.NotFound),
            };
        });

        using var http = new HttpClient(handler);
        var client = new QiliCalDavClient(http, allowLocalHttp: true);
        var account = await client.LoginAsync("https://qili.example.com", "alice", "0123456789abcdef0123456789abcdef");

        Assert.Equal("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", account.DeviceSecret);
        Assert.Contains("POST /api/devices", calls);
        Assert.Contains("POST /api/logout", calls);
    }

    private sealed class StubHttpMessageHandler(Func<HttpRequestMessage, HttpResponseMessage> responder) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(responder(request));
    }
}
