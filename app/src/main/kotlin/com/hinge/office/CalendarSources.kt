package com.hinge.office

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/**
 * Canonical calendar source classification shared with Windows Hinge (CalendarSourceModels.cs).
 */
internal object CalendarSourceKinds {
    const val QILI_PERSONAL = "qili_personal"
    const val QILI_GOOGLE = "qili_google"
    const val PHONE_LOCAL = "phone_local"
    const val PHONE_GOOGLE = "phone_google"
    const val PHONE_QILI_LOCAL = "phone_qili_local"
    const val PHONE_QILI_DAV = "phone_qili_dav"

    private const val QILI_LOCAL_PREFIX = "com.qili.caldav."

    fun priority(kind: String?): Int = when (kind) {
        QILI_PERSONAL -> 100
        QILI_GOOGLE -> 90
        PHONE_LOCAL -> 70
        PHONE_GOOGLE -> 60
        PHONE_QILI_LOCAL -> 40
        PHONE_QILI_DAV -> 30
        else -> 50
    }

    fun isQiliCloud(kind: String?): Boolean =
        kind == QILI_PERSONAL || kind == QILI_GOOGLE

    fun isQiliMirror(kind: String?): Boolean =
        kind == PHONE_QILI_LOCAL || kind == PHONE_QILI_DAV

    fun displayLabel(kind: String?, calendarName: String?): String {
        val name = calendarName?.trim().orEmpty()
        return when (kind) {
            QILI_PERSONAL -> if (name.isEmpty() || name == "个人日历") "栖历" else name
            QILI_GOOGLE -> if (name.isEmpty() || name == "Google 订阅") "Google" else name
            PHONE_QILI_LOCAL -> "栖历副本"
            PHONE_QILI_DAV -> "栖历订阅"
            PHONE_GOOGLE -> if (name.isEmpty() || name.equals("Google", ignoreCase = true)) "Google" else name
            else -> name.ifEmpty { "本地日历" }
        }
    }

    fun friendlyCalendarName(displayName: String?, internalName: String? = null): String {
        val raw = displayName?.trim().orEmpty()
        val key = raw.ifEmpty { internalName?.trim().orEmpty() }.lowercase(Locale.ROOT)
        return when (key) {
            "local account" -> "本地日历"
            "birthday@localhost", "oplus_new_birthday_default_calendar" -> "生日（系统）"
            "oplus_anniversary_default_calendar" -> "纪念日（系统）"
            "oplus_countdown_default_calendar" -> "倒数日（系统）"
            "oplus_course_default_calendar" -> "课程表（系统）"
            "service@localhost" -> "系统服务"
            else -> raw
        }
    }

    fun calendarTitleSuffix(meta: String?): String? {
        if (meta.isNullOrBlank()) return null
        val lower = meta.lowercase(Locale.ROOT)
        return when {
            "birthday" in lower || "生日" in meta -> "的生日"
            "anniversary" in lower || "纪念日" in meta -> "纪念日"
            "countdown" in lower || "倒数日" in meta -> "倒数日"
            else -> null
        }
    }

    fun enrichTitleForMatching(rawTitle: String?, suffix: String?): String {
        val title = rawTitle?.trim().orEmpty()
        if (title.isEmpty() || suffix.isNullOrEmpty()) return title
        val lower = title.lowercase(Locale.ROOT)
        val alreadyLabeled = when (suffix) {
            "的生日" -> "生日" in title || "birthday" in lower
            "纪念日" -> "纪念" in title || "周年" in title || "anniv" in lower
            "倒数日" -> "倒数" in title || "countdown" in lower
            else -> false
        }
        return if (alreadyLabeled) title else title + suffix
    }

    fun isQiliDavMirror(value: String?, configuredOrigin: String?): Boolean {
        if (value.isNullOrBlank()) return false
        val lower = value.trim().trimEnd('/').lowercase(Locale.ROOT)
        val origin = configuredOrigin?.trim()?.trimEnd('/')?.lowercase(Locale.ROOT).orEmpty()
        if (origin.isNotEmpty() && lower.startsWith("$origin/dav/calendars/")) return true
        return "/dav/calendars/" in lower && "qili" in lower
    }

    fun classifyPhoneSource(
        accountType: String,
        accountName: String,
        internalName: String,
        displayName: String,
        configuredQiliOrigin: String? = null,
    ): String {
        val isLocalType = accountType == "LOCAL" ||
            accountType.equals("com.android.local", ignoreCase = true)
        if (isLocalType && (internalName.startsWith(QILI_LOCAL_PREFIX) || accountName.startsWith(QILI_LOCAL_PREFIX))) {
            return PHONE_QILI_LOCAL
        }
        if (isQiliDavMirror(internalName, configuredQiliOrigin) ||
            isQiliDavMirror(accountName, configuredQiliOrigin) ||
            (displayName.contains("栖历") && isLocalType)
        ) {
            return if (isLocalType && displayName.contains("栖历")) PHONE_QILI_LOCAL else PHONE_QILI_DAV
        }
        if (accountType.contains("com.google", ignoreCase = true) ||
            accountName.endsWith("@gmail.com", ignoreCase = true)
        ) {
            return PHONE_GOOGLE
        }
        return PHONE_LOCAL
    }
}

internal data class CalendarSourceDescriptor(
    val sourceId: String,
    val sourceKind: String,
    val displayName: String,
    val priority: Int,
    val readOnly: Boolean,
    val color: Long?,
    val eventCount: Int,
    val mergedAwayCount: Int = 0,
)

internal data class UnifiedCalendarEvent(
    val id: String = "",
    val uid: String = "",
    val sourceId: String = "",
    val sourceKind: String = CalendarSourceKinds.PHONE_LOCAL,
    val calendarName: String = "",
    val title: String = "未命名日程",
    val matchTitle: String = "",
    val start: Long = 0L,
    val end: Long? = null,
    val allDay: Boolean = false,
    val location: String = "",
    val description: String = "",
    val eventType: String = "",
    val eventColor: Long? = null,
    val timeZone: String = "",
    val readOnly: Boolean = true,
    val etag: String = "",
    val davPath: String = "",
    val recurrenceRule: String = "",
    val reminderMinutes: List<Int> = emptyList(),
    val mergedSources: List<String> = emptyList(),
    val duplicateCount: Int = 0,
    val possibleDuplicate: Boolean = false,
    val conflictNote: String = "",
    val pendingSync: Boolean = false,
) {
    fun inclusiveDates(zone: ZoneId = ZoneId.systemDefault()): Pair<LocalDate, LocalDate> {
        val safeEnd = if (end != null && end > start) end - 1 else start
        val targetZone = if (allDay) ZoneId.of("UTC") else zone
        val startDate = Instant.ofEpochMilli(start).atZone(targetZone).toLocalDate()
        val endDate = Instant.ofEpochMilli(safeEnd).atZone(targetZone).toLocalDate()
        val cappedEnd = if (endDate.isAfter(startDate.plusDays(366))) startDate.plusDays(366) else endDate
        return startDate to cappedEnd
    }

    companion object {
        fun fromMap(row: Map<String, Any?>): UnifiedCalendarEvent = UnifiedCalendarEvent(
            id = row["id"]?.toString().orEmpty(),
            uid = row["uid"]?.toString().orEmpty(),
            sourceId = row["sourceId"]?.toString().orEmpty(),
            sourceKind = row["sourceKind"]?.toString().orEmpty().ifBlank { CalendarSourceKinds.PHONE_LOCAL },
            calendarName = row["calendarName"]?.toString().orEmpty(),
            title = row["title"]?.toString().orEmpty().ifBlank { "未命名日程" },
            matchTitle = row["matchTitle"]?.toString().orEmpty(),
            start = (row["start"] as? Number)?.toLong() ?: 0L,
            end = (row["end"] as? Number)?.toLong(),
            allDay = row["allDay"] == true,
            location = row["location"]?.toString().orEmpty(),
            description = row["description"]?.toString().orEmpty(),
            eventType = row["eventType"]?.toString().orEmpty(),
            eventColor = (row["eventColor"] as? Number)?.toLong(),
            timeZone = row["timeZone"]?.toString().orEmpty(),
            readOnly = row["readOnly"] != false,
            etag = row["etag"]?.toString().orEmpty(),
            davPath = row["davPath"]?.toString().orEmpty(),
            recurrenceRule = row["recurrenceRule"]?.toString().orEmpty(),
            reminderMinutes = (row["reminderMinutes"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }.orEmpty(),
            pendingSync = row["pendingSync"] == true,
        )
    }
}

internal data class CalendarDeduplicationResult(
    val events: List<UnifiedCalendarEvent>,
    val sources: List<CalendarSourceDescriptor>,
    val exactMergedCount: Int,
    val nearMatchCount: Int,
)

/**
 * Unified 3-tier deduplication matching Windows Hinge CalendarEventDeduplicator.
 */
internal object CalendarEventDeduplicator {
    const val NEAR_MATCH_WINDOW_MS = 15L * 60L * 1000L
    private val multiSpace = Regex("\\s+")

    private class MutableEvent(var value: UnifiedCalendarEvent)

    fun merge(
        input: List<UnifiedCalendarEvent>,
        hiddenSourceIds: Set<String> = emptySet(),
    ): CalendarDeduplicationResult {
        val all = input.filter { it.start > 0L }.map { raw ->
            val kind = raw.sourceKind.trim().ifEmpty { CalendarSourceKinds.PHONE_LOCAL }
            val name = CalendarSourceKinds.friendlyCalendarName(raw.calendarName)
            val sourceId = raw.sourceId.trim().ifEmpty { "$kind:$name" }
            raw.copy(
                sourceKind = kind,
                calendarName = name,
                sourceId = sourceId,
                mergedSources = listOf(CalendarSourceKinds.displayLabel(kind, name)),
            )
        }

        data class RawInfo(val kind: String, val name: String, val readOnly: Boolean, val color: Long?, val count: Int)
        val rawCounts = linkedMapOf<String, RawInfo>()
        for (e in all) {
            val prev = rawCounts[e.sourceId]
            rawCounts[e.sourceId] = if (prev == null) {
                RawInfo(e.sourceKind, e.calendarName, e.readOnly, e.eventColor, 1)
            } else {
                prev.copy(
                    readOnly = prev.readOnly && e.readOnly,
                    color = prev.color ?: e.eventColor,
                    count = prev.count + 1,
                )
            }
        }

        val active = if (hiddenSourceIds.isEmpty()) all else all.filter { it.sourceId !in hiddenSourceIds }

        // Tier 1: Same-source instance dedup.
        val tier1 = ArrayList<UnifiedCalendarEvent>(active.size)
        val seenInstance = HashSet<String>()
        for (e in active) {
            val identity = e.uid.takeIf { it.isNotBlank() }?.let(::normalizeToken) ?: e.id.trim()
            val instanceKey = "${e.sourceId}|$identity|${e.start}|${if (e.allDay) 1 else 0}"
            if (!seenInstance.add(instanceKey)) continue
            val contentKey = "${e.sourceId}|c|${normalizeText(e.title)}|${e.start}|${e.end ?: 0L}|${normalizeText(e.location)}|${if (e.allDay) 1 else 0}"
            if (!seenInstance.add(contentKey)) continue
            tier1.add(e)
        }

        tier1.sortWith(compareByDescending<UnifiedCalendarEvent> { CalendarSourceKinds.priority(it.sourceKind) }
            .thenByDescending { richnessScore(it) }
            .thenBy { it.start })

        // Tier 2: Cross-source exact dedup.
        val winners = ArrayList<MutableEvent>(tier1.size)
        val byUidKey = HashMap<String, MutableEvent>()
        val byContentKey = HashMap<String, MutableEvent>()
        val byAliasKey = HashMap<String, MutableEvent>()
        val mergedAwayBySource = HashMap<String, Int>()
        var exactMergedCount = 0

        for (candidate in tier1) {
            val uidKey = buildUidOccurrenceKey(candidate)
            val contentKey = buildExactContentKey(candidate, candidate.title)
            val aliasKey = buildAliasContentKey(candidate)

            var match: MutableEvent? = null
            var uidConflict = false

            if (uidKey != null) {
                val uidWinner = byUidKey[uidKey]
                if (uidWinner != null && uidWinner.value.sourceId != candidate.sourceId) {
                    if (sameLogicalContent(uidWinner.value, candidate)) {
                        match = uidWinner
                    } else {
                        uidWinner.value = uidWinner.value.copy(conflictNote = "不同来源内容有差异")
                        uidConflict = true
                    }
                }
            }

            if (match == null && !uidConflict) {
                val contentWinner = byContentKey[contentKey]
                if (contentWinner != null && contentWinner.value.sourceId != candidate.sourceId) {
                    match = contentWinner
                }
            }

            if (match == null && !uidConflict && aliasKey != null) {
                val aliasWinner = byAliasKey[aliasKey]
                if (aliasWinner != null && aliasWinner.value.sourceId != candidate.sourceId) {
                    match = aliasWinner
                }
            }

            if (match != null) {
                match.value = mergeIntoWinner(match.value, candidate)
                exactMergedCount++
                mergedAwayBySource[candidate.sourceId] = (mergedAwayBySource[candidate.sourceId] ?: 0) + 1
                continue
            }

            val holder = MutableEvent(
                if (uidConflict) candidate.copy(conflictNote = "不同来源内容有差异") else candidate,
            )
            winners.add(holder)
            if (uidKey != null) byUidKey.putIfAbsent(uidKey, holder)
            byContentKey.putIfAbsent(contentKey, holder)
            if (aliasKey != null) byAliasKey.putIfAbsent(aliasKey, holder)
            byAliasKey.putIfAbsent(buildExactContentKey(candidate, candidate.title), holder)
        }

        // Tier 3: Near-match detection (mark only, never silently merge).
        data class BucketKey(val title: String, val allDay: Boolean, val bucket: Long)
        val buckets = HashMap<BucketKey, MutableList<MutableEvent>>()
        for (holder in winners) {
            val title = normalizeText(getMatchTitle(holder.value))
            if (title.isEmpty()) continue
            val key = BucketKey(title, holder.value.allDay, holder.value.start / NEAR_MATCH_WINDOW_MS)
            buckets.getOrPut(key) { mutableListOf() }.add(holder)
        }

        for (holder in winners) {
            val item = holder.value
            val title = normalizeText(getMatchTitle(item))
            if (title.isEmpty()) continue
            val bucket = item.start / NEAR_MATCH_WINDOW_MS
            for (delta in -1..1) {
                val peers = buckets[BucketKey(title, item.allDay, bucket + delta)] ?: continue
                for (peerHolder in peers) {
                    if (peerHolder === holder) continue
                    val peer = peerHolder.value
                    if (peer.sourceId == item.sourceId) continue
                    if (abs(peer.start - item.start) <= NEAR_MATCH_WINDOW_MS) {
                        holder.value = holder.value.copy(possibleDuplicate = true)
                        peerHolder.value = peerHolder.value.copy(possibleDuplicate = true)
                    }
                }
            }
        }

        val finalEvents = winners.map { it.value }.sortedWith(
            compareBy<UnifiedCalendarEvent> { it.start }
                .thenByDescending { CalendarSourceKinds.priority(it.sourceKind) }
                .thenBy { it.title.lowercase(Locale.ROOT) },
        )
        val nearMatchCount = finalEvents.count { it.possibleDuplicate }

        val sources = rawCounts.map { (id, info) ->
            CalendarSourceDescriptor(
                sourceId = id,
                sourceKind = info.kind,
                displayName = CalendarSourceKinds.displayLabel(info.kind, info.name),
                priority = CalendarSourceKinds.priority(info.kind),
                readOnly = info.readOnly,
                color = info.color,
                eventCount = info.count,
                mergedAwayCount = mergedAwayBySource[id] ?: 0,
            )
        }.sortedWith(compareByDescending<CalendarSourceDescriptor> { it.priority }.thenBy { it.displayName })

        return CalendarDeduplicationResult(finalEvents, sources, exactMergedCount, nearMatchCount)
    }

    private fun richnessScore(e: UnifiedCalendarEvent): Int {
        var score = 0
        if (e.description.isNotBlank()) score += 4
        if (e.location.isNotBlank()) score += 2
        if (e.eventType.isNotBlank()) score += 2
        if (e.eventColor != null && e.eventColor != 0L) score += 1
        if (e.uid.isNotBlank()) score += 1
        return score
    }

    private fun mergeIntoWinner(winner: UnifiedCalendarEvent, duplicate: UnifiedCalendarEvent): UnifiedCalendarEvent {
        val label = CalendarSourceKinds.displayLabel(duplicate.sourceKind, duplicate.calendarName)
        val merged = if (label in winner.mergedSources) winner.mergedSources else winner.mergedSources + label
        return winner.copy(
            location = winner.location.ifBlank { duplicate.location },
            description = winner.description.ifBlank { duplicate.description },
            eventType = winner.eventType.ifBlank { duplicate.eventType },
            eventColor = winner.eventColor?.takeIf { it != 0L } ?: duplicate.eventColor,
            timeZone = winner.timeZone.ifBlank { duplicate.timeZone },
            uid = winner.uid.ifBlank { duplicate.uid },
            mergedSources = merged,
            duplicateCount = winner.duplicateCount + 1,
        )
    }

    private fun sameLogicalContent(a: UnifiedCalendarEvent, b: UnifiedCalendarEvent): Boolean {
        if (a.allDay != b.allDay) return false
        val aTitle = normalizeText(a.title)
        val bTitle = normalizeText(b.title)
        val aMatch = normalizeText(getMatchTitle(a))
        val bMatch = normalizeText(getMatchTitle(b))
        if (aTitle != bTitle && aMatch != bMatch && aTitle != bMatch && aMatch != bTitle) return false
        if (a.allDay) {
            if (a.inclusiveDates() != b.inclusiveDates()) return false
        } else {
            if (a.start / 1000 != b.start / 1000) return false
            if ((a.end ?: a.start) / 1000 != (b.end ?: b.start) / 1000) return false
        }
        return normalizeText(a.location) == normalizeText(b.location)
    }

    private fun buildUidOccurrenceKey(item: UnifiedCalendarEvent): String? {
        val uid = normalizeToken(item.uid)
        if (uid.isEmpty()) return null
        return if (item.allDay) {
            val (startDate, _) = item.inclusiveDates()
            "u|$uid|D|$startDate"
        } else {
            "u|$uid|T|${item.start / 1000}"
        }
    }

    private fun buildAliasContentKey(item: UnifiedCalendarEvent): String? {
        val matchTitle = getMatchTitle(item)
        if (normalizeText(matchTitle) == normalizeText(item.title)) return null
        return buildExactContentKey(item, matchTitle)
    }

    private fun buildExactContentKey(item: UnifiedCalendarEvent, title: String): String {
        val normTitle = normalizeText(title)
        val normLocation = normalizeText(item.location)
        return if (item.allDay) {
            val (startDate, endDate) = item.inclusiveDates()
            "c|D|$normTitle|$startDate|$endDate|$normLocation"
        } else {
            val startSec = item.start / 1000
            val endSec = (item.end?.takeIf { it >= item.start } ?: item.start) / 1000
            "c|T|$normTitle|$startSec|$endSec|$normLocation"
        }
    }

    private fun getMatchTitle(item: UnifiedCalendarEvent): String {
        if (item.matchTitle.isNotBlank()) return item.matchTitle
        val suffix = CalendarSourceKinds.calendarTitleSuffix(item.calendarName)
        return CalendarSourceKinds.enrichTitleForMatching(item.title, suffix)
    }

    fun normalizeText(value: String?): String {
        if (value.isNullOrBlank()) return ""
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFC).replace("\r\n", "\n").trim()
        return multiSpace.replace(normalized, " ").lowercase(Locale.ROOT)
    }

    private fun normalizeToken(value: String?): String =
        if (value.isNullOrBlank()) "" else Normalizer.normalize(value, Normalizer.Form.NFC).trim()
}
