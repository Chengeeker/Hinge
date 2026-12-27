package com.hinge.office

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class CalendarCacheSnapshot(
    val qiliOwnerKey: String = "",
    val qiliRows: List<Map<String, Any?>> = emptyList(),
    val phoneRows: List<Map<String, Any?>> = emptyList(),
    val updatedAtMs: Long = 0L,
)

/**
 * Memory + private-file cache so OriginalCalendar renders immediately with last-known events
 * while refreshing Qili and phone calendars silently in parallel.
 */
internal object CalendarCache {
    private const val FILE_NAME = "calendar_cache.json"
    private val lock = Any()
    @Volatile
    private var memory: CalendarCacheSnapshot? = null

    fun ownerKey(state: QiliSettingsState): String =
        if (state.isConfigured) "${state.server.trim().trimEnd('/').lowercase()}|${state.username.trim()}" else ""

    fun load(context: Context): CalendarCacheSnapshot = synchronized(lock) {
        memory?.let { return it }
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) {
            return CalendarCacheSnapshot().also { memory = it }
        }
        return runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            CalendarCacheSnapshot(
                qiliOwnerKey = json.optString("qiliOwnerKey"),
                qiliRows = decodeRows(json.optJSONArray("qiliRows")),
                phoneRows = decodeRows(json.optJSONArray("phoneRows")),
                updatedAtMs = json.optLong("updatedAtMs"),
            )
        }.getOrDefault(CalendarCacheSnapshot()).also { memory = it }
    }

    fun saveQili(context: Context, ownerKey: String, rows: List<Map<String, Any?>>) = synchronized(lock) {
        val next = load(context).copy(
            qiliOwnerKey = ownerKey,
            qiliRows = rows,
            updatedAtMs = System.currentTimeMillis(),
        )
        memory = next
        persist(context, next)
    }

    fun clearQili(context: Context) = synchronized(lock) {
        val next = load(context).copy(
            qiliOwnerKey = "",
            qiliRows = emptyList(),
            updatedAtMs = System.currentTimeMillis(),
        )
        memory = next
        persist(context, next)
    }

    fun savePhone(context: Context, rows: List<Map<String, Any?>>) = synchronized(lock) {
        val next = load(context).copy(
            phoneRows = rows,
            updatedAtMs = System.currentTimeMillis(),
        )
        memory = next
        persist(context, next)
    }

    private fun persist(context: Context, snapshot: CalendarCacheSnapshot) {
        runCatching {
            val json = JSONObject()
                .put("qiliOwnerKey", snapshot.qiliOwnerKey)
                .put("qiliRows", encodeRows(snapshot.qiliRows))
                .put("phoneRows", encodeRows(snapshot.phoneRows))
                .put("updatedAtMs", snapshot.updatedAtMs)
            val target = File(context.filesDir, FILE_NAME)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun encodeRows(rows: List<Map<String, Any?>>): JSONArray {
        val arr = JSONArray()
        for (row in rows) {
            val obj = JSONObject()
            for ((k, v) in row) {
                if (v != null) obj.put(k, v)
            }
            arr.put(obj)
        }
        return arr
    }

    private fun decodeRows(array: JSONArray?): List<Map<String, Any?>> {
        if (array == null) return emptyList()
        val list = ArrayList<Map<String, Any?>>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val map = LinkedHashMap<String, Any?>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.opt(k)
                if (v != null && v != JSONObject.NULL) map[k] = v
            }
            list.add(map)
        }
        return list
    }
}
