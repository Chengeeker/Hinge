package com.hinge.office

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

internal data class QiliParsedEvent(
    val uid: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val timeZoneId: String,
    val location: String,
    val description: String,
    val rrule: String,
    val exDatesMs: Set<Long>,
    val rDatesMs: List<Long>,
    val recurrenceIdMs: Long? = null,
    val cancelled: Boolean = false,
    val reminderMinutes: List<Int> = emptyList(),
    val overrides: List<QiliParsedEvent> = emptyList(),
)

/**
 * Lightweight RFC 5545 reader/writer and bounded recurrence expander matching Qili's server semantics
 * and Windows Hinge QiliIcal.cs.
 */
internal object QiliIcal {
    private const val DAY_MS = 86_400_000L
    private const val MAX_EXPANDED = 400
    private val dayFormat = DateTimeFormatter.BASIC_ISO_DATE
    private val clockFormat = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)
    private val utc = ZoneId.of("UTC")
    private val floating = ZoneId.of("Asia/Shanghai")

    private class Prop(val raw: String) {
        private val colon = run {
            var quoted = false
            raw.indexOfFirst { if (it == '"') quoted = !quoted; it == ':' && !quoted }
        }
        val params = if (colon < 0) "" else raw.take(colon)
        val name = params.substringBefore(';').trim().uppercase(Locale.ROOT)
        val value = if (colon < 0) "" else raw.substring(colon + 1)

        fun param(key: String): String? {
            val prefix = "$key="
            return params.split(';').drop(1)
                .firstOrNull { it.startsWith(prefix, ignoreCase = true) }
                ?.substringAfter('=')?.trim()?.trim('"')
        }
    }

    private class RawEvent(val props: MutableList<Prop> = mutableListOf()) {
        fun first(name: String) = props.firstOrNull { it.name == name }
        fun text(name: String) = unescape(first(name)?.value.orEmpty())
    }

    fun parse(ics: String): QiliParsedEvent {
        val rawEvents = parseRawEvents(ics)
        require(rawEvents.isNotEmpty()) { "iCalendar 内容不含 VEVENT" }
        val parsed = rawEvents.map(::convert)
        val master = parsed.single { it.recurrenceIdMs == null }
        require(master.uid.isNotBlank()) { "iCalendar 日程缺少 UID" }
        return master.copy(
            overrides = parsed.filter { it.recurrenceIdMs != null }.sortedBy { it.recurrenceIdMs },
        )
    }

    fun expandToRange(
        master: QiliParsedEvent,
        sourceId: String,
        sourceKind: String,
        calendarName: String,
        readOnly: Boolean,
        color: Long?,
        etag: String,
        davPath: String,
        rangeStartMs: Long,
        rangeEndMs: Long,
    ): List<UnifiedCalendarEvent> {
        val results = mutableListOf<UnifiedCalendarEvent>()
        val overrides = master.overrides.mapNotNull { ov -> ov.recurrenceIdMs?.let { it to ov } }.toMap()
        val duration = (master.endMs - master.startMs).coerceAtLeast(0L).let {
            if (master.allDay && it == 0L) DAY_MS else it
        }

        fun materialize(src: QiliParsedEvent, s: Long, e: Long, suffix: String) = UnifiedCalendarEvent(
            id = if (suffix.isEmpty()) master.uid else "${master.uid}#$suffix",
            uid = master.uid,
            sourceId = sourceId,
            sourceKind = sourceKind,
            calendarName = calendarName,
            title = src.title.ifBlank { "未命名日程" },
            start = s,
            end = if (e > s) e else s,
            allDay = src.allDay,
            location = src.location,
            description = src.description,
            eventType = inferEventType(src.title, src.description, calendarName),
            eventColor = color,
            timeZone = src.timeZoneId,
            readOnly = readOnly,
            etag = etag,
            davPath = davPath,
            recurrenceRule = master.rrule,
            reminderMinutes = src.reminderMinutes,
        )

        val recurring = master.rrule.isNotBlank() || master.rDatesMs.isNotEmpty()
        if (!recurring) {
            if (!master.cancelled && overlaps(master.startMs, master.startMs + duration, rangeStartMs, rangeEndMs)) {
                results.add(materialize(master, master.startMs, master.startMs + duration, ""))
            }
            return results
        }

        val emitted = hashSetOf<Long>()
        val starts = buildList {
            if (master.rrule.isNotBlank()) addAll(expandRRule(master, rangeStartMs - duration, rangeEndMs))
            else add(master.startMs)
            addAll(master.rDatesMs)
        }.distinct().sorted()

        for (occ in starts) {
            if (results.size >= MAX_EXPANDED) break
            if (occ in master.exDatesMs) continue
            val ov = overrides[occ]
            if (ov != null) {
                emitted.add(occ)
                if (!ov.cancelled && overlaps(ov.startMs, ov.endMs, rangeStartMs, rangeEndMs)) {
                    results.add(materialize(ov, ov.startMs, ov.endMs, occ.toString()))
                }
                continue
            }
            if (master.cancelled) continue
            val end = occ + duration
            if (overlaps(occ, end, rangeStartMs, rangeEndMs)) {
                results.add(materialize(master, occ, end, occ.toString()))
            }
        }
        for ((origin, ov) in overrides) {
            if (origin in emitted || ov.cancelled) continue
            if (overlaps(ov.startMs, ov.endMs, rangeStartMs, rangeEndMs)) {
                results.add(materialize(ov, ov.startMs, ov.endMs, origin.toString()))
            }
        }
        return results
    }

    fun buildSimpleEvent(
        uid: String,
        title: String,
        startMs: Long,
        endMs: Long,
        allDay: Boolean,
        location: String,
        description: String,
    ): String = buildEventIcs(
        uid = uid,
        title = title,
        startMs = startMs,
        endMs = endMs,
        allDay = allDay,
        location = location,
        description = description,
    )

    /**
     * Build or round-trip update an RFC 5545 VEVENT while preserving unknown fields,
     * VTIMEZONE blocks, EXDATE/RDATE/ATTENDEE properties, and bumping SEQUENCE on edits.
     */
    fun buildEventIcs(
        uid: String,
        title: String,
        startMs: Long,
        endMs: Long,
        allDay: Boolean,
        location: String,
        description: String,
        rrule: String = "",
        reminderMinutes: List<Int> = emptyList(),
        oldIcs: String? = null,
    ): String {
        require(uid.isNotBlank() && title.isNotBlank())
        val safeEnd = if (endMs > startMs) endMs else if (allDay) startMs + DAY_MS else startMs + 3_600_000L
        val now = clockFormat.format(Instant.now().atZone(utc)) + "Z"
        val cleanRule = rrule.trim().removePrefix("RRULE:").trim()
        val replaced = setOf(
            "UID", "DTSTAMP", "LAST-MODIFIED", "DTSTART", "DTEND", "DURATION",
            "SUMMARY", "LOCATION", "DESCRIPTION", "RRULE", "SEQUENCE",
        )
        val preservedTimezones = mutableListOf<String>()
        val preservedProps = mutableListOf<String>()
        var sequence = 0
        var hasCreated = false
        if (!oldIcs.isNullOrBlank()) {
            val unfolded = oldIcs.removePrefix("\uFEFF").replace(Regex("\\r?\\n[ \\t]"), "").lines()
            var inTz = false
            var inMaster = false
            var inAlarm = false
            var masterSeen = false
            val candidateEvent = mutableListOf<String>()
            var candidateHasRecId = false
            for (raw in unfolded) {
                val line = raw.trimEnd('\r')
                if (line.isBlank()) continue
                when (line.uppercase(Locale.ROOT)) {
                    "BEGIN:VTIMEZONE" -> { inTz = true; preservedTimezones.add(line) }
                    "END:VTIMEZONE" -> { preservedTimezones.add(line); inTz = false }
                    "BEGIN:VEVENT" -> { inMaster = true; inAlarm = false; candidateEvent.clear(); candidateHasRecId = false }
                    "END:VEVENT" -> {
                        if (inMaster && !candidateHasRecId && !masterSeen) {
                            masterSeen = true
                            for (pLine in candidateEvent) {
                                val prop = Prop(pLine)
                                when (prop.name) {
                                    "SEQUENCE" -> sequence = prop.value.trim().toIntOrNull()?.plus(1) ?: 1
                                    "CREATED" -> { hasCreated = true; preservedProps.add(pLine) }
                                    !in replaced -> preservedProps.add(pLine)
                                }
                            }
                        }
                        inMaster = false
                        inAlarm = false
                    }
                    "BEGIN:VALARM" -> if (inMaster) inAlarm = true
                    "END:VALARM" -> if (inMaster) inAlarm = false
                    else -> when {
                        inTz -> preservedTimezones.add(line)
                        inMaster && !inAlarm -> {
                            if (Prop(line).name == "RECURRENCE-ID") candidateHasRecId = true
                            candidateEvent.add(line)
                        }
                    }
                }
            }
            if (sequence == 0) sequence = 1
        }
        val lines = mutableListOf(
            "BEGIN:VCALENDAR",
            "VERSION:2.0",
            "PRODID:-//Hinge//Qili Calendar//ZH",
        )
        lines.addAll(preservedTimezones)
        lines.add("BEGIN:VEVENT")
        lines.add("UID:${escape(uid.trim())}")
        lines.add("DTSTAMP:$now")
        if (!hasCreated) lines.add("CREATED:$now")
        lines.add("LAST-MODIFIED:$now")
        lines.add("SEQUENCE:$sequence")
        if (allDay) {
            val s = Instant.ofEpochMilli(startMs).atZone(utc).toLocalDate()
            val e = Instant.ofEpochMilli(safeEnd).atZone(utc).toLocalDate().let { if (it <= s) s.plusDays(1) else it }
            lines.add("DTSTART;VALUE=DATE:${dayFormat.format(s)}")
            lines.add("DTEND;VALUE=DATE:${dayFormat.format(e)}")
        } else {
            val s = clockFormat.format(Instant.ofEpochMilli(startMs).atZone(utc)) + "Z"
            val e = clockFormat.format(Instant.ofEpochMilli(safeEnd).atZone(utc)) + "Z"
            lines.add("DTSTART:$s")
            lines.add("DTEND:$e")
        }
        lines.add("SUMMARY:${escape(title.trim())}")
        if (location.isNotBlank()) lines.add("LOCATION:${escape(location.trim())}")
        if (description.isNotBlank()) lines.add("DESCRIPTION:${escape(description.trim())}")
        if (cleanRule.isNotBlank()) lines.add("RRULE:$cleanRule")
        lines.addAll(preservedProps)
        for (min in reminderMinutes.distinct().sorted().filter { it >= 0 }) {
            lines.add("BEGIN:VALARM")
            lines.add("ACTION:DISPLAY")
            lines.add("DESCRIPTION:${escape(title.trim())}")
            lines.add("TRIGGER:${formatAlarmTrigger(min)}")
            lines.add("END:VALARM")
        }
        lines.add("END:VEVENT")
        lines.add("END:VCALENDAR")
        return lines.joinToString("\r\n", postfix = "\r\n", transform = ::fold)
    }

    fun formatAlarmTrigger(minutesBefore: Int): String {
        val m = minutesBefore.coerceAtLeast(0)
        return when {
            m == 0 -> "PT0S"
            m % 1440 == 0 -> "-P${m / 1440}D"
            m % 60 == 0 -> "-PT${m / 60}H"
            else -> "-PT${m}M"
        }
    }

    fun describeRRule(rrule: String): String {
        if (rrule.isBlank()) return "不重复"
        val parts = rrule.removePrefix("RRULE:").split(';').mapNotNull {
            val kv = it.split('=', limit = 2)
            if (kv.size == 2) kv[0].trim().uppercase(Locale.ROOT) to kv[1].trim() else null
        }.toMap()
        val interval = parts["INTERVAL"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        val freq = when (parts["FREQ"]?.uppercase(Locale.ROOT)) {
            "DAILY" -> if (interval == 1) "每天" else "每 $interval 天"
            "WEEKLY" -> if (interval == 1) "每周" else "每 $interval 周"
            "MONTHLY" -> if (interval == 1) "每月" else "每 $interval 月"
            "YEARLY" -> if (interval == 1) "每年" else "每 $interval 年"
            else -> return "自定义重复"
        }
        val suffix = when {
            parts["COUNT"] != null -> " · 共 ${parts["COUNT"]} 次"
            parts["UNTIL"] != null -> " · 截止 ${parts["UNTIL"]?.take(8)}"
            else -> ""
        }
        return "${freq}重复$suffix"
    }

    fun describeReminder(minutes: Int?): String = when {
        minutes == null || minutes < 0 -> "不提醒"
        minutes == 0 -> "日程开始时"
        minutes < 60 -> "提前 $minutes 分钟"
        minutes % 1440 == 0 -> "提前 ${minutes / 1440} 天"
        minutes % 60 == 0 -> "提前 ${minutes / 60} 小时"
        else -> "提前 $minutes 分钟"
    }

    /** Split a multi-event .ics file into per-UID standalone VCALENDAR strings for CalDAV PUT import. */
    fun splitCalendarIcs(ics: String): List<Pair<String, String>> {
        val unfolded = ics.removePrefix("\uFEFF").replace(Regex("\\r?\\n[ \\t]"), "").lines()
        val timezones = linkedMapOf<String, List<String>>()
        val eventsByUid = linkedMapOf<String, MutableList<List<String>>>()
        var inTz = false
        var inEvent = false
        val buffer = mutableListOf<String>()
        var tzId = ""
        var uid = ""
        for (raw in unfolded) {
            val line = raw.trimEnd('\r')
            if (line.isBlank()) continue
            when (line.uppercase(Locale.ROOT)) {
                "BEGIN:VTIMEZONE" -> { inTz = true; tzId = ""; buffer.clear(); buffer.add(line) }
                "END:VTIMEZONE" -> {
                    buffer.add(line)
                    if (tzId.isNotBlank()) timezones[tzId] = buffer.toList()
                    inTz = false
                }
                "BEGIN:VEVENT" -> { inEvent = true; uid = ""; buffer.clear(); buffer.add(line) }
                "END:VEVENT" -> {
                    buffer.add(line)
                    if (uid.isNotBlank()) eventsByUid.getOrPut(uid) { mutableListOf() }.add(buffer.toList())
                    inEvent = false
                }
                else -> if (inTz || inEvent) {
                    val p = Prop(line)
                    if (inTz && p.name == "TZID") tzId = p.value.trim()
                    if (inEvent && p.name == "UID" && uid.isBlank()) uid = unescape(p.value.trim())
                    buffer.add(line)
                }
            }
        }
        return eventsByUid.map { (id, blocks) ->
            val usedTz = hashSetOf<String>()
            for (block in blocks) {
                for (l in block) {
                    Prop(l).param("TZID")?.takeIf { it in timezones }?.let(usedTz::add)
                }
            }
            val out = mutableListOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Hinge//Qili Calendar//ZH")
            usedTz.forEach { out.addAll(timezones[it].orEmpty()) }
            blocks.forEach { out.addAll(it) }
            out.add("END:VCALENDAR")
            id to out.joinToString("\r\n", postfix = "\r\n", transform = ::fold)
        }
    }

    /** Merge multiple single-event VCALENDAR resources into a single backup .ics file. */
    fun mergeCalendarIcs(icsList: List<String>): String {
        val timezones = linkedMapOf<String, List<String>>()
        val events = mutableListOf<List<String>>()
        for (ics in icsList) {
            val unfolded = ics.removePrefix("\uFEFF").replace(Regex("\\r?\\n[ \\t]"), "").lines()
            var inTz = false
            var inEvent = false
            val buffer = mutableListOf<String>()
            var tzId = ""
            for (raw in unfolded) {
                val line = raw.trimEnd('\r')
                if (line.isBlank()) continue
                when (line.uppercase(Locale.ROOT)) {
                    "BEGIN:VTIMEZONE" -> { inTz = true; tzId = ""; buffer.clear(); buffer.add(line) }
                    "END:VTIMEZONE" -> {
                        buffer.add(line)
                        if (tzId.isNotBlank()) timezones[tzId] = buffer.toList()
                        inTz = false
                    }
                    "BEGIN:VEVENT" -> { inEvent = true; buffer.clear(); buffer.add(line) }
                    "END:VEVENT" -> { buffer.add(line); events.add(buffer.toList()); inEvent = false }
                    else -> if (inTz || inEvent) {
                        if (inTz && Prop(line).name == "TZID") tzId = Prop(line).value.trim()
                        buffer.add(line)
                    }
                }
            }
        }
        val out = mutableListOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Hinge//Qili Calendar//ZH")
        timezones.values.forEach { out.addAll(it) }
        events.forEach { out.addAll(it) }
        out.add("END:VCALENDAR")
        return out.joinToString("\r\n", postfix = "\r\n", transform = ::fold)
    }

    private class RawEvent(val props: MutableList<Prop> = mutableListOf(), val alarmTriggersMin: MutableList<Int> = mutableListOf()) {
        fun first(name: String) = props.firstOrNull { it.name == name }
        fun text(name: String) = unescape(first(name)?.value.orEmpty())
    }

    private fun parseRawEvents(ics: String): List<RawEvent> {
        val list = mutableListOf<RawEvent>()
        var current: RawEvent? = null
        var inAlarm = false
        val lines = ics.removePrefix("\uFEFF").replace(Regex("\\r?\\n[ \\t]"), "")
            .lineSequence().filter { it.isNotBlank() }
        for (line in lines) {
            when (line.uppercase(Locale.ROOT)) {
                "BEGIN:VEVENT" -> { current = RawEvent(); inAlarm = false }
                "END:VEVENT" -> { current?.let(list::add); current = null; inAlarm = false }
                "BEGIN:VALARM" -> inAlarm = true
                "END:VALARM" -> inAlarm = false
                else -> if (current != null) {
                    val prop = Prop(line)
                    if (inAlarm) {
                        if (prop.name == "TRIGGER") {
                            parseAlarmMinutesBefore(prop.value.trim())?.let { current.alarmTriggersMin.add(it) }
                        }
                    } else {
                        current.props.add(prop)
                    }
                }
            }
        }
        return list
    }

    private fun parseAlarmMinutesBefore(raw: String): Int? {
        if (raw == "PT0S" || raw == "P0D" || raw == "-PT0S" || raw == "0") return 0
        if (!raw.startsWith("-P")) return null
        val ms = parseDurationMs(raw.removePrefix("-"))
        if (ms <= 0L) return null
        return (ms / 60_000L).toInt()
    }

    private fun convert(raw: RawEvent): QiliParsedEvent {
        val startProp = raw.first("DTSTART") ?: raw.first("RECURRENCE-ID") ?: error("缺少 DTSTART")
        val (startMs, allDay, zone) = parseTime(startProp.value.trim(), startProp.param("TZID"), floating)
        val endProp = raw.first("DTEND")
        val durProp = raw.first("DURATION")
        val endMs = when {
            endProp != null -> parseTime(endProp.value.trim(), endProp.param("TZID"), zone).first
            durProp != null -> startMs + parseDurationMs(durProp.value.trim())
            allDay -> startMs + DAY_MS
            else -> startMs
        }.coerceAtLeast(startMs)
        val recProp = raw.first("RECURRENCE-ID")
        val recMs = recProp?.let { parseTime(it.value.trim(), it.param("TZID"), zone).first }
        val exDates = raw.props.filter { it.name == "EXDATE" }.flatMap { prop ->
            prop.value.split(',').filter { it.isNotBlank() }
                .map { parseTime(it.trim(), prop.param("TZID"), zone).first }
        }.toSet()
        val rDates = raw.props.filter { it.name == "RDATE" && !it.param("VALUE").equals("PERIOD", true) }
            .flatMap { prop ->
                prop.value.split(',').filter { it.isNotBlank() }
                    .map { parseTime(it.trim(), prop.param("TZID"), zone).first }
            }
        return QiliParsedEvent(
            uid = raw.text("UID"),
            title = raw.text("SUMMARY"),
            startMs = startMs,
            endMs = endMs,
            allDay = allDay,
            timeZoneId = if (allDay) "UTC" else zone.id,
            location = raw.text("LOCATION"),
            description = raw.text("DESCRIPTION"),
            rrule = raw.first("RRULE")?.value?.trim().orEmpty(),
            exDatesMs = exDates,
            rDatesMs = rDates,
            recurrenceIdMs = recMs,
            cancelled = raw.text("STATUS").equals("CANCELLED", true),
            reminderMinutes = raw.alarmTriggersMin.distinct().sorted(),
        )
    }

    private fun parseTime(value: String, tzid: String?, fallback: ZoneId): Triple<Long, Boolean, ZoneId> {
        if (value.length == 8) {
            val d = LocalDate.parse(value, dayFormat)
            return Triple(d.atStartOfDay(utc).toInstant().toEpochMilli(), true, utc)
        }
        val isUtc = value.endsWith('Z', true)
        val core = if (isUtc) value.dropLast(1) else value
        val ldt = LocalDateTime.parse(core, clockFormat)
        val zone = if (isUtc) utc else tzid?.takeIf { it.isNotBlank() }?.let(::safeZone) ?: fallback
        return Triple(ldt.atZone(zone).toInstant().toEpochMilli(), false, zone)
    }

    private fun parseDurationMs(raw: String): Long {
        val iso = if (Regex("P[0-9]+S").matches(raw)) "PT" + raw.drop(1) else raw
        return runCatching {
            if (iso.endsWith("W")) Duration.ofDays(iso.drop(1).dropLast(1).toLong() * 7).toMillis()
            else Duration.parse(iso).toMillis()
        }.getOrDefault(0L)
    }

    private fun expandRRule(master: QiliParsedEvent, windowStart: Long, windowEnd: Long): List<Long> {
        val parts = master.rrule.split(';').mapNotNull {
            val kv = it.split('=', limit = 2)
            if (kv.size == 2) kv[0].trim().uppercase(Locale.ROOT) to kv[1].trim() else null
        }.toMap()
        val freq = parts["FREQ"]?.uppercase(Locale.ROOT) ?: return emptyList()
        val interval = parts["INTERVAL"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        val count = parts["COUNT"]?.toIntOrNull()?.takeIf { it > 0 }
        val zone = if (master.allDay) utc else safeZone(master.timeZoneId)
        val untilMs = parts["UNTIL"]?.let { raw ->
            runCatching {
                val base = parseTime(raw, null, zone).first
                if (master.allDay && raw.length == 8) base + DAY_MS - 1 else base
            }.getOrNull()
        } ?: Long.MAX_VALUE
        val byDay = parts["BYDAY"]?.split(',')?.mapNotNull(::parseByDay)
        val byMonthDay = parts["BYMONTHDAY"]?.split(',')?.mapNotNull { it.toIntOrNull() }?.filter { it != 0 }?.toSet()
        val byMonth = parts["BYMONTH"]?.split(',')?.mapNotNull { it.toIntOrNull() }?.filter { it in 1..12 }?.toSet()

        val seedZdt = Instant.ofEpochMilli(master.startMs).atZone(zone)
        val tod: LocalTime = seedZdt.toLocalTime()
        fun toMs(date: LocalDate) = if (master.allDay) date.atStartOfDay(utc).toInstant().toEpochMilli()
        else date.atTime(tod).atZone(zone).toInstant().toEpochMilli()

        val out = mutableListOf<Long>()
        var produced = 0
        var iterations = 0
        val maxIterations = 2500

        fun emit(ms: Long): Boolean {
            if (ms < master.startMs) return true
            if (ms > untilMs || ms > windowEnd) return false
            produced++
            if (count != null && produced > count) return false
            if (ms >= windowStart) out.add(ms)
            return true
        }

        when (freq) {
            "DAILY" -> {
                var day = seedZdt.toLocalDate()
                if (count == null && byDay == null && byMonth == null && byMonthDay == null && master.startMs < windowStart) {
                    val skip = ((windowStart - master.startMs) / DAY_MS - interval).coerceAtLeast(0L) / interval
                    day = day.plusDays(skip * interval)
                }
                while (iterations++ < maxIterations) {
                    val ms = toMs(day)
                    if (ms > untilMs || ms > windowEnd) break
                    val ok = (byMonth == null || day.monthValue in byMonth) &&
                        (byMonthDay == null || day.dayOfMonth in byMonthDay) &&
                        (byDay == null || byDay.any { it.first == 0 && it.second == day.dayOfWeek })
                    if (ok && !emit(ms)) break
                    day = day.plusDays(interval.toLong())
                }
            }
            "WEEKLY" -> {
                var weekStart = seedZdt.toLocalDate().minusDays((seedZdt.dayOfWeek.value - 1).toLong())
                val days = if (!byDay.isNullOrEmpty()) byDay.filter { it.first == 0 }.map { it.second }.distinct().sortedBy { it.value }
                else listOf(seedZdt.dayOfWeek)
                if (count == null && master.startMs < windowStart) {
                    val skip = ((windowStart - master.startMs) / (7 * DAY_MS) - interval).coerceAtLeast(0L) / interval
                    weekStart = weekStart.plusWeeks(skip * interval)
                }
                outer@ while (iterations++ < maxIterations) {
                    if (toMs(weekStart) > untilMs || toMs(weekStart) > windowEnd) break
                    for (dow in days) {
                        val date = weekStart.plusDays((dow.value - 1).toLong())
                        if (byMonth != null && date.monthValue !in byMonth) continue
                        if (!emit(toMs(date))) break@outer
                    }
                    weekStart = weekStart.plusWeeks(interval.toLong())
                }
            }
            "MONTHLY" -> {
                var ym = YearMonth.from(seedZdt.toLocalDate())
                outer@ while (iterations++ < maxIterations) {
                    if (toMs(ym.atDay(1)) > untilMs || toMs(ym.atDay(1)) > windowEnd) break
                    for (date in monthlyCandidates(ym, seedZdt.dayOfMonth, byDay, byMonthDay)) {
                        if (byMonth != null && date.monthValue !in byMonth) continue
                        if (!emit(toMs(date))) break@outer
                    }
                    ym = ym.plusMonths(interval.toLong())
                }
            }
            "YEARLY" -> {
                var year = seedZdt.year
                outer@ while (iterations++ < maxIterations) {
                    if (toMs(LocalDate.of(year, 1, 1)) > untilMs || toMs(LocalDate.of(year, 1, 1)) > windowEnd) break
                    val months = byMonth?.sorted() ?: listOf(seedZdt.monthValue)
                    for (month in months) {
                        for (date in monthlyCandidates(YearMonth.of(year, month), seedZdt.dayOfMonth, byDay, byMonthDay)) {
                            if (!emit(toMs(date))) break@outer
                        }
                    }
                    year += interval
                }
            }
        }
        return out
    }

    private fun monthlyCandidates(
        ym: YearMonth,
        defaultDay: Int,
        byDay: List<Pair<Int, DayOfWeek>>?,
        byMonthDay: Set<Int>?,
    ): List<LocalDate> {
        val daysInMonth = ym.lengthOfMonth()
        val list = mutableListOf<LocalDate>()
        when {
            !byMonthDay.isNullOrEmpty() -> for (raw in byMonthDay) {
                val d = if (raw > 0) raw else daysInMonth + 1 + raw
                if (d in 1..daysInMonth) list.add(ym.atDay(d))
            }
            !byDay.isNullOrEmpty() -> for ((ord, dow) in byDay) {
                val matches = (1..daysInMonth).map { ym.atDay(it) }.filter { it.dayOfWeek == dow }
                when {
                    ord == 0 -> list.addAll(matches)
                    ord > 0 && ord <= matches.size -> list.add(matches[ord - 1])
                    ord < 0 && -ord <= matches.size -> list.add(matches[matches.size + ord])
                }
            }
            defaultDay in 1..daysInMonth -> list.add(ym.atDay(defaultDay))
        }
        return list.distinct().sorted()
    }

    private fun parseByDay(raw: String): Pair<Int, DayOfWeek>? {
        val m = Regex("^([+-]?\\d+)?(MO|TU|WE|TH|FR|SA|SU)$").matchEntire(raw.trim().uppercase(Locale.ROOT)) ?: return null
        val ord = m.groupValues[1].toIntOrNull() ?: 0
        val dow = when (m.groupValues[2]) {
            "MO" -> DayOfWeek.MONDAY; "TU" -> DayOfWeek.TUESDAY; "WE" -> DayOfWeek.WEDNESDAY
            "TH" -> DayOfWeek.THURSDAY; "FR" -> DayOfWeek.FRIDAY; "SA" -> DayOfWeek.SATURDAY
            else -> DayOfWeek.SUNDAY
        }
        return ord to dow
    }

    private fun safeZone(id: String): ZoneId =
        runCatching { ZoneId.of(id.trim().removePrefix("/")) }.getOrDefault(floating)

    private fun overlaps(s: Long, e: Long, rs: Long, re: Long) =
        s < re && (if (e == s) s >= rs else e > rs)

    private fun unescape(text: String) = buildString {
        var esc = false
        for (c in text) {
            if (esc) { append(if (c == 'n' || c == 'N') '\n' else c); esc = false }
            else if (c == '\\') esc = true else append(c)
        }
        if (esc) append('\\')
    }

    private fun escape(text: String) = text.replace("\\", "\\\\").replace(",", "\\,")
        .replace(";", "\\;").replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\\n")

    private fun fold(line: String): String = buildString {
        var bytes = 0
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            val len = when { cp <= 127 -> 1; cp <= 2047 -> 2; cp <= 65535 -> 3; else -> 4 }
            if (bytes + len > 75) { append("\r\n "); bytes = 1 }
            appendCodePoint(cp)
            bytes += len
            i += Character.charCount(cp)
        }
    }

    private fun inferEventType(title: String, description: String, calendarName: String): String {
        val text = "$title\n$description\n$calendarName".lowercase(Locale.ROOT)
        return when {
            "生日" in text || "birthday" in text -> "生日"
            "纪念日" in text || "anniversary" in text -> "纪念日"
            "倒数日" in text || "countdown" in text -> "倒数日"
            Regex("\\b(?:G|D|C|Z|T|K)\\d{1,4}\\b", RegexOption.IGNORE_CASE).containsMatchIn(title) ||
                "高铁" in text || "航班" in text -> "出行"
            else -> ""
        }
    }
}
