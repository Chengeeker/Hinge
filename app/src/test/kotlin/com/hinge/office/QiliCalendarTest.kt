package com.hinge.office

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class QiliCalendarTest {

    @Test
    fun classifyPhoneSource_distinguishesQiliMirrorGoogleAndLocal() {
        assertEquals(
            CalendarSourceKinds.PHONE_QILI_LOCAL,
            CalendarSourceKinds.classifyPhoneSource(
                accountType = "LOCAL",
                accountName = "com.qili.caldav.1234",
                internalName = "com.qili.caldav.1234",
                displayName = "栖历 · 个人日历",
            ),
        )
        assertEquals(
            CalendarSourceKinds.PHONE_QILI_DAV,
            CalendarSourceKinds.classifyPhoneSource(
                accountType = "org.dmfs.caldav",
                accountName = "alice",
                internalName = "https://qili.infinitycm.top/dav/calendars/alice/personal/",
                displayName = "个人日历",
                configuredQiliOrigin = "https://qili.infinitycm.top",
            ),
        )
        assertEquals(
            CalendarSourceKinds.PHONE_GOOGLE,
            CalendarSourceKinds.classifyPhoneSource(
                accountType = "com.google",
                accountName = "alice@gmail.com",
                internalName = "alice@gmail.com",
                displayName = "Google",
            ),
        )
        assertEquals(
            CalendarSourceKinds.PHONE_LOCAL,
            CalendarSourceKinds.classifyPhoneSource(
                accountType = "LOCAL",
                accountName = "local account",
                internalName = "local",
                displayName = "本地日历",
            ),
        )
    }

    @Test
    fun deduplicator_mergesQiliAndPhoneCopyAndEnrichesFields() {
        val start = Instant.parse("2026-12-28T01:00:00Z").toEpochMilli()
        val end = start + 3_600_000L
        val result = CalendarEventDeduplicator.merge(
            listOf(
                UnifiedCalendarEvent(
                    uid = "evt-1@qili",
                    sourceId = "phone:2",
                    sourceKind = CalendarSourceKinds.PHONE_QILI_LOCAL,
                    calendarName = "栖历 · 个人日历",
                    title = "项目评审",
                    start = start,
                    end = end,
                    location = "3号会议室",
                    description = "带好演示稿",
                    eventType = "工作",
                    readOnly = true,
                ),
                UnifiedCalendarEvent(
                    uid = "evt-1@qili",
                    sourceId = "qili:personal",
                    sourceKind = CalendarSourceKinds.QILI_PERSONAL,
                    calendarName = "个人日历",
                    title = "项目评审",
                    start = start,
                    end = end,
                    location = "3号会议室",
                    eventColor = 0xFF185846L,
                    readOnly = false,
                ),
            ),
        )

        assertEquals(1, result.events.size)
        val winner = result.events.single()
        assertEquals(CalendarSourceKinds.QILI_PERSONAL, winner.sourceKind)
        assertFalse(winner.readOnly)
        assertEquals("带好演示稿", winner.description)
        assertEquals("工作", winner.eventType)
        assertEquals(1, result.exactMergedCount)
        assertEquals(2, winner.mergedSources.size)
    }

    @Test
    fun deduplicator_mergesBirthdaySuffixAlias() {
        val start = Instant.parse("2026-05-10T00:00:00Z").toEpochMilli()
        val end = start + 86_400_000L
        val result = CalendarEventDeduplicator.merge(
            listOf(
                UnifiedCalendarEvent(
                    id = "local-9",
                    sourceId = "phone:7",
                    sourceKind = CalendarSourceKinds.PHONE_LOCAL,
                    calendarName = "oplus_new_birthday_default_calendar",
                    title = "张三",
                    start = start,
                    end = end,
                    allDay = true,
                ),
                UnifiedCalendarEvent(
                    uid = "bday-1@qili",
                    sourceId = "qili:personal",
                    sourceKind = CalendarSourceKinds.QILI_PERSONAL,
                    calendarName = "个人日历",
                    title = "张三的生日",
                    start = start,
                    end = end,
                    allDay = true,
                    readOnly = false,
                ),
            ),
        )
        assertEquals(1, result.events.size)
        assertEquals("张三的生日", result.events.single().title)
        assertEquals(1, result.exactMergedCount)
    }

    @Test
    fun deduplicator_flagsNearMatchWithoutMerging() {
        val start = Instant.parse("2026-12-29T02:00:00Z").toEpochMilli()
        val result = CalendarEventDeduplicator.merge(
            listOf(
                UnifiedCalendarEvent(
                    uid = "a", sourceId = "qili:personal", sourceKind = CalendarSourceKinds.QILI_PERSONAL,
                    calendarName = "个人日历", title = "牙医预约", start = start, end = start + 3_600_000L,
                ),
                UnifiedCalendarEvent(
                    uid = "b", sourceId = "phone:1", sourceKind = CalendarSourceKinds.PHONE_LOCAL,
                    calendarName = "本地日历", title = "牙医预约", start = start + 10 * 60_000L, end = start + 70 * 60_000L,
                ),
            ),
        )
        assertEquals(2, result.events.size)
        assertEquals(0, result.exactMergedCount)
        assertEquals(2, result.nearMatchCount)
        assertTrue(result.events.all { it.possibleDuplicate })
    }

    @Test
    fun qiliIcal_expandsWeeklyWithExdateAndOverride() {
        val ics = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:series-1@qili
            SUMMARY:晨会
            DTSTART;TZID=Asia/Shanghai:20261201T090000
            DTEND;TZID=Asia/Shanghai:20261201T093000
            RRULE:FREQ=WEEKLY;COUNT=3
            EXDATE;TZID=Asia/Shanghai:20261208T090000
            END:VEVENT
            BEGIN:VEVENT
            UID:series-1@qili
            RECURRENCE-ID;TZID=Asia/Shanghai:20261215T090000
            SUMMARY:晨会（顺延）
            DTSTART;TZID=Asia/Shanghai:20261215T100000
            DTEND;TZID=Asia/Shanghai:20261215T103000
            END:VEVENT
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = QiliIcal.parse(ics)
        val expanded = QiliIcal.expandToRange(
            parsed, "qili:personal", CalendarSourceKinds.QILI_PERSONAL, "个人日历",
            false, 0xFF185846L, "\"e1\"", "/dav/calendars/u/personal/s.ics",
            Instant.parse("2026-12-01T00:00:00Z").toEpochMilli(),
            Instant.parse("2026-12-31T00:00:00Z").toEpochMilli(),
        )
        assertEquals(2, expanded.size)
        assertEquals("晨会", expanded[0].title)
        assertEquals("晨会（顺延）", expanded[1].title)
    }

    @Test
    fun qiliIcal_buildSimpleEventRoundTrips() {
        val start = Instant.parse("2026-12-27T06:00:00Z").toEpochMilli()
        val end = start + 3_600_000L
        val ics = QiliIcal.buildSimpleEvent("hinge-1@hinge", "喝茶,聊天;复盘", start, end, false, "A区", "第一行\n第二行")
        val parsed = QiliIcal.parse(ics)
        assertEquals("hinge-1@hinge", parsed.uid)
        assertEquals("喝茶,聊天;复盘", parsed.title)
        assertEquals("A区", parsed.location)
        assertEquals("第一行\n第二行", parsed.description)
    }

    @Test
    fun qiliClient_parsesAppleRgbaColor() {
        assertEquals(0xFF185846L, QiliClient.parseHexColor("#185846FF"))
        assertEquals(0xFF4285F4L, QiliClient.parseHexColor("#4285F4"))
    }

    @Test
    fun qiliIcal_roundTripsRRuleValarmAndPreservesUnknownFields() {
        val start = Instant.parse("2026-12-27T06:00:00Z").toEpochMilli()
        val end = start + 3_600_000L
        val original = QiliIcal.buildEventIcs(
            uid = "rt-1@hinge",
            title = "周会",
            startMs = start,
            endMs = end,
            allDay = false,
            location = "会议室",
            description = "议程",
            rrule = "FREQ=WEEKLY",
            reminderMinutes = listOf(15),
        ) + ""
        val withCustom = original.replace("END:VEVENT", "X-CUSTOM:keep-me\r\nEXDATE:20270103T060000Z\r\nEND:VEVENT")
        val updated = QiliIcal.buildEventIcs(
            uid = "rt-1@hinge",
            title = "周会（更新）",
            startMs = start,
            endMs = end,
            allDay = false,
            location = "B室",
            description = "新议程",
            rrule = "FREQ=WEEKLY",
            reminderMinutes = listOf(30),
            oldIcs = withCustom,
        )
        assertTrue(updated.contains("X-CUSTOM:keep-me"))
        assertTrue(updated.contains("SEQUENCE:1"))
        val parsed = QiliIcal.parse(updated)
        assertEquals("周会（更新）", parsed.title)
        assertEquals("B室", parsed.location)
        assertEquals(listOf(30), parsed.reminderMinutes)
        assertEquals("每周重复", QiliIcal.describeRRule(parsed.rrule))
        assertEquals("提前 30 分钟", QiliIcal.describeReminder(30))
        assertEquals(1, parsed.exDatesMs.size)
    }

    @Test
    fun qiliIcal_splitAndMergePreserveMultipleEvents() {
        val start = Instant.parse("2026-12-27T06:00:00Z").toEpochMilli()
        val a = QiliIcal.buildSimpleEvent("u1@test", "事件A", start, start + 3_600_000L, false, "", "")
        val b = QiliIcal.buildSimpleEvent("u2@test", "事件B", start + 7_200_000L, start + 10_800_000L, false, "", "")
        val merged = QiliIcal.mergeCalendarIcs(listOf(a, b))
        val split = QiliIcal.splitCalendarIcs(merged)
        assertEquals(2, split.size)
        assertEquals(setOf("u1@test", "u2@test"), split.map { it.first }.toSet())
    }

    @Test
    fun qiliClient_fetchWebStateHandlesJsonNullErrorAndLastSync() {
        val bodyJson = """
            {
              "google": { "lastSync": null, "error": null },
              "devices": [
                { "id": "dev-1", "name": "Hinge Android", "created": 1766830000000 },
                { "id": null, "name": "invalid", "created": null }
              ]
            }
        """.trimIndent()
        val client = QiliClient(
            http = OkHttpClient.Builder().addInterceptor { chain ->
                assertTrue(chain.request().url.toString().contains("/api/state?"))
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }.build(),
        )
        val (google, devices) = client.fetchWebState("https://qili.example.com", "__Host-qili=abc")
        assertTrue(google.connected)
        assertEquals(0L, google.lastSyncMs)
        assertEquals("", google.error)
        assertEquals(1, devices.size)
        assertEquals("dev-1", devices.single().id)
        assertEquals("Hinge Android", devices.single().name)
    }
}
