package com.hinge.office

import java.io.IOException
import java.net.URI
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.delay
import org.json.JSONObject

internal fun relayEndpoint(value: String): String {
    val url = URI(value.trim().trimEnd('/'))
    require(url.scheme in listOf("https", "http") && !url.host.isNullOrBlank() &&
        url.userInfo == null && url.query == null && url.fragment == null) { "请输入有效的 Relay HTTP(S) 地址" }
    return url.toString()
}

internal fun relayDeviceToken(saved: Map<String, Any?>, endpoint: String, key: String): String =
    if (saved.text("endpoint").trim().trimEnd('/') == endpoint.trim().trimEnd('/') &&
        saved.text("relayEncryptionKey").trim() == key.trim()) saved.text("deviceToken").trim() else ""

internal data class RelayHealth(
    val version: String,
    val serverTime: Long,
    val expiresAt: Long,
    val capabilities: Set<String> = emptySet(),
)

internal fun parseRelayHealth(bytes: ByteArray, now: Long = System.currentTimeMillis() / 1000): RelayHealth {
    val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
    require(json != null && json.opt("service") == "hinge-relay" && json.opt("apiVersion") == 1 &&
        json.opt("relayVersion") is String && json.getString("relayVersion").isNotBlank()) {
        "地址未返回兼容的 Hinge Relay v1，检查服务地址和部署版本"
    }
    val time = json.optLong("serverTime", now)
    val ttl = json.optLong("maxTtlHours", 168)
    require(time in 1..253402300799L && ttl in 1..720L) { "Relay 时间或保留期限无效" }
    val caps = buildSet {
        val arr = json.optJSONArray("capabilities")
        if (arr != null) for (i in 0 until arr.length()) {
            arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
        }
    }
    // Old v1 Workers did not advertise their clock. Allow a little clock skew.
    val margin = if (json.has("serverTime")) 0L else 300L
    return RelayHealth(json.getString("relayVersion"), time, time + minOf(ttl, 168) * 3600 - margin, caps)
}

internal class RelayHttpError(val status: Int, val retrySeconds: Long? = null) : IOException(
    when (status) {
        401, 403 -> "Relay 身份验证失败，请检查令牌或重新注册（HTTP $status）"
        429 -> "Relay 请求过于频繁，请稍后重试（HTTP 429）"
        410 -> "Relay 任务已过期（HTTP 410）"
        else -> "Relay HTTP $status"
    }
)

// Reuse the identical request bytes, including ciphertext. Registration rotates
// the credential and must never be retried automatically.
internal suspend fun <T> relayRetry(
    pause: suspend (Long) -> Unit = { delay(it) },
    request: () -> T,
): T {
    var attempt = 0
    while (true) {
        try {
            return request()
        } catch (e: IOException) {
            val transient = when (e) {
                is RelayHttpError -> e.status in setOf(408, 425, 429, 500, 502, 503, 504, 520, 522, 524)
                is SSLHandshakeException, is SSLPeerUnverifiedException -> false
                else -> true
            }
            val wait = (e as? RelayHttpError)?.retrySeconds
            if (!transient || attempt >= 2 || (wait != null && wait > 15)) throw e
            pause(maxOf((wait ?: 0L) * 1000, if (attempt++ == 0) 800L else 2400L))
        }
    }
}

internal class RelayPollSchedule {
    var inboxCursor: String? = null
    var receiptsCursor: String? = null
    private var idle = 0

    fun activate() { idle = 0 }

    fun nextDelayMs(active: Boolean, error: Exception? = null): Long {
        if (error is RelayHttpError && error.status in setOf(401, 403, 429)) {
            idle = 4
            return (error.retrySeconds ?: 300L).coerceIn(300L, 86_400L) * 1000
        }
        if (active && error == null) activate()
        val interval = when (idle) {
            0 -> 30_000L
            1 -> 60_000L
            2 -> 120_000L
            else -> 300_000L
        }
        idle = (idle + 1).coerceAtMost(4)
        return interval
    }
}
