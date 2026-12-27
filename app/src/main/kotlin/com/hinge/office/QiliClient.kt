package com.hinge.office

import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.Normalizer
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.net.ssl.SSLException
import javax.xml.parsers.SAXParserFactory

internal class QiliAccount(val server: String, val username: String, val secret: String) {
    val key get() = QiliClient.sha256("$server\n$username")
    override fun toString() = "QiliAccount(…)"
}

internal data class QiliCollection(val id: String, val path: String, val name: String, val color: Long?, val readOnly: Boolean)
internal data class QiliRemoteEvent(val path: String, val etag: String, val ics: String)
internal data class QiliImportSummary(val added: Int, val skipped: Int, val failed: Int)
internal data class QiliDeviceInfo(val id: String, val name: String, val createdMs: Long)
internal data class QiliGoogleInfo(val connected: Boolean, val lastSyncMs: Long, val error: String)
internal class QiliSyncFailure(message: String, val retryable: Boolean = false, val conflict: Boolean = false) : Exception(message)

/**
 * Direct HTTPS CalDAV client for Qili (栖历), matching Qili's DavClient.kt security contract:
 * no redirects, strict HTTPS origin, PBKDF2-HMAC-SHA256 600k web login issuing a revocable device key,
 * X-Qili-Auth header verification for 32-hex inputs, and markup-declaration rejection before SAX parsing.
 */
internal class QiliClient(
    private val http: OkHttpClient = defaultTransport,
    private val allowLocalHttp: Boolean = false,
) {
    private val davNs = "DAV:"
    private val calNs = "urn:ietf:params:xml:ns:caldav"
    private val appleNs = "http://apple.com/ns/ical/"
    private val xmlMedia = "application/xml; charset=utf-8".toMediaType()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val strongTag = Regex("\"[a-zA-Z0-9._-]{1,128}\"")
    private val deviceKey = Regex("[a-f0-9]{32}")
    private val hex64 = Regex("[0-9a-f]{64}")

    fun normalizeOrigin(input: String): String {
        val raw = input.trim().let { if ("://" in it) it else "https://$it" }
        val url = raw.toHttpUrlOrNull() ?: throw QiliSyncFailure("请填写栖历的 HTTPS 根地址，例如 https://qili.example.com")
        val isHttpsRoot = url.isHttps && Regex("""(?i)https://[^/?#@\\\s]+/?""").matches(raw)
        val isLocalTest = allowLocalHttp && !url.isHttps && Regex("""(?i)http://(?:127\.0\.0\.1|localhost)(?::\d{1,5})?/?""").matches(raw)
        if (!isHttpsRoot && !isLocalTest) {
            throw QiliSyncFailure("请填写栖历的 HTTPS 根地址，例如 https://qili.example.com")
        }
        return url.toString().removeSuffix("/")
    }

    fun login(server: String, username: String, password: String): QiliAccount = safeCall {
        val origin = normalizeOrigin(server)
        val user = Normalizer.normalize(username.trim(), Normalizer.Form.NFC)
        if (user in setOf("", ".", "..") || user.codePointCount(0, user.length) > 40 ||
            user.any { it.isISOControl() || it in ":/\\" }
        ) throw QiliSyncFailure("请检查栖历用户名")
        if (password.isEmpty()) throw QiliSyncFailure("请输入网页密码或设备密码")

        if (deviceKey.matches(password)) {
            val candidate = QiliAccount(origin, user, password)
            if (isDeviceKey(candidate)) return@safeCall candidate
        }

        fun api(path: String, json: JSONObject? = null, cookie: String? = null): Request {
            val builder = Request.Builder().url("$origin/api/$path")
            if (json != null) {
                builder.header("Origin", origin)
                builder.post(json.toString().toRequestBody(jsonMedia))
            }
            if (cookie != null) builder.header("Cookie", cookie)
            return builder.build()
        }

        val salt = execute(api("salt"), 200) { it.smallJson().getString("salt") }
        if (!hex64.matches(salt)) throw QiliSyncFailure("服务器未返回有效的登录参数")
        val spec = PBEKeySpec(
            password.toCharArray(),
            "qili:v1:$salt:${user.lowercase(Locale.ROOT)}".toByteArray(),
            600_000,
            256,
        )
        val proof = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.hex()
        } finally {
            spec.clearPassword()
        }
        val cookie = execute(api("login", JSONObject().put("username", user).put("password", proof)), 200) { response ->
            response.headers("Set-Cookie").map { it.substringBefore(';') }
                .singleOrNull { Regex("__Host-qili=[a-f0-9]{64}").matches(it) }
                ?: throw QiliSyncFailure("登录失败，请确认服务器地址指向栖历")
        }
        try {
            val label = "Hinge Android · ${LocalDate.now()} · ${UUID.randomUUID().toString().take(6)}"
            val secret = execute(api("devices", JSONObject().put("name", label), cookie), 200) {
                it.smallJson().getString("password")
            }
            if (!deviceKey.matches(secret)) throw QiliSyncFailure("服务器未返回有效的设备密码")
            QiliAccount(origin, user, secret)
        } finally {
            runCatching { execute(api("logout", JSONObject(), cookie), 200) {} }
        }
    }

    fun listCollections(account: QiliAccount): List<QiliCollection> = safeCall {
        val origin = normalizeOrigin(account.server)
        val home = "/dav/calendars/${encodeComponent(account.username)}/"
        val query = """<D:propfind xmlns:D="DAV:" xmlns:C="$calNs" xmlns:A="$appleNs"><D:prop><D:displayname/><D:resourcetype/><D:current-user-privilege-set/><A:calendar-color/></D:prop></D:propfind>"""
        val req = Request.Builder().url(origin + home)
            .header("Authorization", Credentials.basic(account.username, account.secret, Charsets.UTF_8))
            .header("Depth", "1")
            .method("PROPFIND", query.toRequestBody(xmlMedia))
            .build()
        execute(req, 207) { response ->
            val handler = CollectionsReader(home, davNs, calNs, appleNs)
            val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
            parser.parse(InputSource(SafeXmlReader(response)), handler)
            handler.results.sortedWith(compareBy<QiliCollection> { it.readOnly }.thenBy { it.id })
        }
    }

    fun listEvents(account: QiliAccount, collection: QiliCollection): List<QiliRemoteEvent> = safeCall {
        val origin = normalizeOrigin(account.server)
        val query = """<D:sync-collection xmlns:D="DAV:" xmlns:C="$calNs"><D:sync-token/><D:sync-level>1</D:sync-level><D:prop><D:getetag/><C:calendar-data/></D:prop></D:sync-collection>"""
        val req = Request.Builder().url(origin + collection.path)
            .header("Authorization", Credentials.basic(account.username, account.secret, Charsets.UTF_8))
            .header("Depth", "1")
            .method("REPORT", query.toRequestBody(xmlMedia))
            .build()
        execute(req, 207) { response ->
            val handler = EventsReader(collection.path, davNs, calNs)
            val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
            parser.parse(InputSource(SafeXmlReader(response)), handler)
            handler.results
        }
    }

    fun loadAllEvents(
        account: QiliAccount,
        includePersonal: Boolean,
        includeGoogle: Boolean,
        rangeStartMs: Long,
        rangeEndMs: Long,
    ): List<UnifiedCalendarEvent> {
        val collections = listCollections(account)
        val out = mutableListOf<UnifiedCalendarEvent>()
        for (col in collections) {
            val isPersonal = col.id.equals("personal", ignoreCase = true)
            val isGoogle = col.id.equals("google", ignoreCase = true)
            if (isPersonal && !includePersonal) continue
            if (isGoogle && !includeGoogle) continue
            val kind = if (isGoogle || col.readOnly) CalendarSourceKinds.QILI_GOOGLE else CalendarSourceKinds.QILI_PERSONAL
            val name = when {
                isPersonal -> "个人日历"
                isGoogle -> "Google 订阅"
                else -> col.name
            }
            val color = col.color ?: if (isGoogle) 0xFF4285F4L else 0xFF185846L
            for (remote in listEvents(account, col)) {
                runCatching {
                    val parsed = QiliIcal.parse(remote.ics)
                    out.addAll(
                        QiliIcal.expandToRange(
                            parsed, "qili:${col.id}", kind, name, col.readOnly,
                            color, remote.etag, remote.path, rangeStartMs, rangeEndMs,
                        ),
                    )
                }
            }
        }
        return out
    }

    fun putEvent(account: QiliAccount, uid: String, ics: String): QiliRemoteEvent = safeCall {
        val origin = normalizeOrigin(account.server)
        if (ics.toByteArray().size > MAX_ICS) throw QiliSyncFailure("单条日程超过 512 KiB，未上传")
        val path = "/dav/calendars/${encodeComponent(account.username)}/personal/${sha256(uid)}.ics"
        val req = Request.Builder().url(origin + path)
            .header("Authorization", Credentials.basic(account.username, account.secret, Charsets.UTF_8))
            .header("If-None-Match", "*")
            .put(ics.toRequestBody("text/calendar; charset=utf-8".toMediaType()))
            .build()
        execute(req, 201) { response ->
            val etag = response.header("ETag")?.takeIf(strongTag::matches).orEmpty()
            QiliRemoteEvent(path, etag, ics)
        }
    }

    fun getEvent(account: QiliAccount, davPath: String): QiliRemoteEvent = safeCall {
        val origin = normalizeOrigin(account.server)
        val req = Request.Builder().url(origin + davPath)
            .header("Authorization", Credentials.basic(account.username, account.secret, Charsets.UTF_8))
            .get()
            .build()
        execute(req, 200) { response ->
            val etag = response.header("ETag")?.takeIf(strongTag::matches).orEmpty()
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) throw QiliSyncFailure("服务器未返回日程内容")
            QiliRemoteEvent(davPath, etag, body)
        }
    }

    fun updateEvent(account: QiliAccount, davPath: String, etag: String, ics: String): QiliRemoteEvent = safeCall {
        val origin = normalizeOrigin(account.server)
        if (ics.toByteArray().size > MAX_ICS) throw QiliSyncFailure("单条日程超过 512 KiB，未上传")
        val builder = Request.Builder().url(origin + davPath)
            .header("Authorization", Credentials.basic(account.username, account.secret, Charsets.UTF_8))
            .put(ics.toRequestBody("text/calendar; charset=utf-8".toMediaType()))
        if (etag.isNotBlank()) builder.header("If-Match", etag)
        execute(builder.build(), 200, 201, 204) { response ->
            val nextTag = response.header("ETag")?.takeIf(strongTag::matches).orEmpty()
            QiliRemoteEvent(davPath, nextTag, ics)
        }
    }

    fun deleteEvent(account: QiliAccount, davPath: String, etag: String) = safeCall {
        val origin = normalizeOrigin(account.server)
        val builder = Request.Builder().url(origin + davPath)
            .header("Authorization", Credentials.basic(account.username, account.secret, Charsets.UTF_8))
            .delete()
        if (etag.isNotBlank()) builder.header("If-Match", etag)
        execute(builder.build(), 200, 204, 404) {}
    }

    fun exportCalendarIcs(account: QiliAccount, collectionId: String): String = safeCall {
        val collections = listCollections(account)
        val col = collections.firstOrNull { it.id.equals(collectionId, ignoreCase = true) }
            ?: throw QiliSyncFailure("未找到目标日历集合：$collectionId")
        val events = listEvents(account, col)
        QiliIcal.mergeCalendarIcs(events.map { it.ics })
    }

    fun importIcsEvents(account: QiliAccount, icsText: String): QiliImportSummary {
        val items = QiliIcal.splitCalendarIcs(icsText)
        var added = 0
        var skipped = 0
        var failed = 0
        for ((uid, eventIcs) in items) {
            try {
                putEvent(account, uid, eventIcs)
                added++
            } catch (e: QiliSyncFailure) {
                if (e.conflict) skipped++ else failed++
            } catch (_: Exception) {
                failed++
            }
        }
        return QiliImportSummary(added, skipped, failed)
    }

    /**
     * Execute a one-shot Qili web API operation using a temporary session cookie.
     * Never stores the web password or session cookie.
     */
    fun <T> withWebSession(server: String, username: String, webPassword: String, block: (origin: String, cookie: String) -> T): T = safeCall {
        val origin = normalizeOrigin(server)
        val user = Normalizer.normalize(username.trim(), Normalizer.Form.NFC)
        if (webPassword.isEmpty()) throw QiliSyncFailure("请输入栖历网页密码")
        fun api(path: String, json: JSONObject? = null, cookie: String? = null): Request {
            val b = Request.Builder().url("$origin/api/$path")
            if (json != null) {
                b.header("Origin", origin)
                b.post(json.toString().toRequestBody(jsonMedia))
            }
            if (cookie != null) b.header("Cookie", cookie)
            return b.build()
        }
        val salt = execute(api("salt"), 200) { it.smallJson().getString("salt") }
        if (!hex64.matches(salt)) throw QiliSyncFailure("服务器未返回有效的登录参数")
        val spec = PBEKeySpec(webPassword.toCharArray(), "qili:v1:$salt:${user.lowercase(Locale.ROOT)}".toByteArray(), 600_000, 256)
        val proof = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.hex()
        } finally {
            spec.clearPassword()
        }
        val cookie = execute(api("login", JSONObject().put("username", user).put("password", proof)), 200) { response ->
            response.headers("Set-Cookie").map { it.substringBefore(';') }
                .singleOrNull { Regex("__Host-qili=[a-f0-9]{64}").matches(it) }
                ?: throw QiliSyncFailure("网页登录失败，请确认填写的是网页密码")
        }
        try {
            block(origin, cookie)
        } finally {
            runCatching { execute(api("logout", JSONObject(), cookie), 200) {} }
        }
    }

    fun fetchWebState(origin: String, cookie: String): Pair<QiliGoogleInfo, List<QiliDeviceInfo>> = safeCall {
        val now = System.currentTimeMillis()
        val req = Request.Builder().url("$origin/api/state?start=$now&end=${now + 1L}")
            .header("Cookie", cookie).get().build()
        execute(req, 200) { resp ->
            val obj = resp.smallJson(maxBytes = 2 * 1024 * 1024L)
            val gObj = obj.optJSONObject("google")
            val google = if (gObj == null) QiliGoogleInfo(false, 0L, "")
            else QiliGoogleInfo(true, gObj.optCleanLong("lastSync"), gObj.optCleanString("error"))
            val devicesArr = obj.optJSONArray("devices")
            val devices = buildList {
                if (devicesArr != null) {
                    for (i in 0 until devicesArr.length()) {
                        val d = devicesArr.optJSONObject(i) ?: continue
                        val id = d.optCleanString("id")
                        if (id.isEmpty()) continue
                        add(QiliDeviceInfo(id, d.optCleanString("name"), d.optCleanLong("created")))
                    }
                }
            }
            google to devices
        }
    }

    fun webAction(origin: String, cookie: String, action: String, payload: JSONObject = JSONObject()) = safeCall {
        val req = Request.Builder().url("$origin/api/$action")
            .header("Origin", origin)
            .header("Cookie", cookie)
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        execute(req, 200) {}
    }

    private fun isDeviceKey(account: QiliAccount): Boolean {
        val collection = "/dav/calendars/${encodeComponent(account.username)}/personal/"
        val req = Request.Builder().url(account.server + collection)
            .header("Authorization", Credentials.basic(account.username, account.secret, Charsets.UTF_8))
            .header("Depth", "0")
            .method("PROPFIND", """<D:propfind xmlns:D="DAV:"><D:prop><D:sync-token/></D:prop></D:propfind>""".toRequestBody(xmlMedia))
            .build()
        return execute(req, 207, 401) { response ->
            if (response.code == 401) return@execute false
            when (response.headers("X-Qili-Auth")) {
                emptyList<String>(), listOf("device") -> true
                listOf("web") -> false
                else -> false
            }
        }
    }

    private inline fun <T> execute(request: Request, vararg expected: Int, block: (Response) -> T): T {
        http.newCall(request).execute().use { response ->
            if (response.code !in expected) throw when (response.code) {
                400 -> QiliSyncFailure("服务器拒绝了该请求（400）")
                401 -> QiliSyncFailure(if (request.method == "POST") "栖历用户名或密码不正确" else "栖历设备授权无效，请重新登录")
                403 -> QiliSyncFailure("栖历拒绝访问或写入，请检查授权和站点防护")
                409, 412 -> QiliSyncFailure("其他设备已修改该日程，请刷新后重试", retryable = false, conflict = true)
                429 -> QiliSyncFailure("请求过于频繁，请稍后再试", true)
                in 300..399 -> QiliSyncFailure("服务器发生重定向，请填写最终的 HTTPS 地址")
                in 500..599 -> QiliSyncFailure("栖历服务暂时不可用，请稍后重试", true)
                else -> QiliSyncFailure("栖历返回异常状态（${response.code}）")
            }
            return block(response)
        }
    }

    private inline fun <T> safeCall(block: () -> T): T = try {
        block()
    } catch (e: QiliSyncFailure) {
        throw e
    } catch (_: SSLException) {
        throw QiliSyncFailure("无法验证 HTTPS 连接，请检查证书和系统时间")
    } catch (_: IOException) {
        throw QiliSyncFailure("连接栖历中断，请检查网络和服务器地址", true)
    } catch (_: Exception) {
        throw QiliSyncFailure("栖历响应无效或不完整，请核对地址后重试")
    }

    private fun Response.smallJson(maxBytes: Long = 64 * 1024L): JSONObject {
        val source = body?.source() ?: throw QiliSyncFailure("服务器未返回数据")
        if (source.request(maxBytes + 1)) throw QiliSyncFailure("服务器响应过大")
        return JSONObject(source.readUtf8())
    }

    private fun JSONObject.optCleanString(key: String): String {
        if (isNull(key)) return ""
        return optString(key, "").trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
    }

    private fun JSONObject.optCleanLong(key: String): Long =
        if (isNull(key)) 0L else optLong(key, 0L)

    private fun encodeComponent(value: String): String = URLEncoder.encode(value, "UTF-8")
        .replace("+", "%20").replace("%7E", "~").replace("%21", "!")
        .replace("%27", "'").replace("%28", "(").replace("%29", ")")

    private class SafeXmlReader(response: Response) : Reader() {
        private val input = InputStreamReader(response.body?.byteStream() ?: throw QiliSyncFailure("响应为空"), Charsets.UTF_8.newDecoder())
        private var afterLt = false
        private var count = 0
        override fun read(dst: CharArray, off: Int, len: Int): Int {
            val n = input.read(dst, off, len)
            if (n <= 0) return n
            count += n
            if (count > 32 * 1024 * 1024) throw QiliSyncFailure("日历清单超过本机处理上限")
            for (i in off until off + n) {
                if (afterLt && dst[i] == '!') throw QiliSyncFailure("响应包含不支持的 XML 声明")
                afterLt = dst[i] == '<'
            }
            return n
        }
        override fun close() = input.close()
    }

    private class CollectionsReader(
        private val home: String,
        private val davNs: String,
        private val calNs: String,
        private val appleNs: String,
    ) : DefaultHandler() {
        val results = mutableListOf<QiliCollection>()
        private val stack = mutableListOf<Pair<String, String>>()
        private val text = StringBuilder()
        private var href = ""
        private var displayName = ""
        private var color = ""
        private var isCalendar = false
        private var canWrite = false
        private var okProp = false
        private var status = ""

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            stack.add(uri to localName)
            text.setLength(0)
            if (uri == davNs && localName == "response") {
                href = ""; displayName = ""; color = ""; isCalendar = false; canWrite = false; okProp = false; status = ""
            } else if (uri == davNs && localName == "propstat") {
                status = ""
            } else if (uri == calNs && localName == "calendar" && stack.any { it.second == "resourcetype" }) {
                isCalendar = true
            } else if (uri == davNs && localName == "write" && stack.any { it.second == "current-user-privilege-set" }) {
                canWrite = true
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) { text.append(ch, start, length) }

        override fun endElement(uri: String, localName: String, qName: String) {
            val value = text.toString().trim()
            when {
                uri == davNs && localName == "href" && stack.count { it.second == "response" } == 1 && stack.none { it.second == "prop" } -> href = value
                uri == davNs && localName == "displayname" -> displayName = value
                uri == appleNs && localName == "calendar-color" -> color = value
                uri == davNs && localName == "status" -> if ("200" in value) okProp = true
                uri == davNs && localName == "response" -> {
                    if (okProp && isCalendar && href.startsWith(home) && href != home) {
                        val id = URLDecoder.decode(href.removePrefix(home).trimEnd('/'), "UTF-8")
                        val normPath = if (href.endsWith("/")) href else "$href/"
                        results.add(QiliCollection(id, normPath, displayName.ifBlank { id }, parseHexColor(color), !canWrite))
                    }
                }
            }
            stack.removeAt(stack.lastIndex)
            text.setLength(0)
        }
    }

    private class EventsReader(
        private val base: String,
        private val davNs: String,
        private val calNs: String,
    ) : DefaultHandler() {
        val results = mutableListOf<QiliRemoteEvent>()
        private val text = StringBuilder()
        private var href = ""
        private var etag = ""
        private var data = ""
        private var ok = false

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            text.setLength(0)
            if (uri == davNs && localName == "response") { href = ""; etag = ""; data = ""; ok = false }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (text.length + length <= MAX_ICS) text.append(ch, start, length)
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            val value = text.toString()
            when {
                uri == davNs && localName == "href" -> href = value.trim()
                uri == davNs && localName == "getetag" -> etag = value.trim()
                uri == calNs && localName == "calendar-data" -> data = value
                uri == davNs && localName == "status" -> if ("200" in value) ok = true
                uri == davNs && localName == "response" -> {
                    if (ok && href.startsWith(base) && data.isNotBlank()) {
                        results.add(QiliRemoteEvent(href, etag, data))
                    }
                }
            }
            text.setLength(0)
        }
    }

    companion object {
        private const val MAX_ICS = 512 * 1024
        private val defaultTransport = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()

        internal fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).hex()

        internal fun parseHexColor(value: String): Long? {
            val hex = value.trim().removePrefix("#")
            return when (hex.length) {
                6 -> hex.toLongOrNull(16)?.let { 0xFF000000L or it }
                8 -> hex.toLongOrNull(16)?.let { rgba ->
                    val r = (rgba shr 24) and 0xFF
                    val g = (rgba shr 16) and 0xFF
                    val b = (rgba shr 8) and 0xFF
                    val a = rgba and 0xFF
                    (a shl 24) or (r shl 16) or (g shl 8) or b
                }
                else -> null
            }
        }
    }
}

private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
