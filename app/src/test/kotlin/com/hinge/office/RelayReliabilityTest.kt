package com.hinge.office

import java.io.File
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RelayReliabilityTest {
    @get:Rule val folder = TemporaryFolder()
    private val secret = RelayCrypto.encode(ByteArray(32) { it.toByte() })
    private val settings = mapOf(
        "endpoint" to "https://relay.example.test/", "deviceToken" to "device", "relayEncryptionKey" to secret,
    )
    private val device = mapOf("deviceId" to "phone")
    private val health = """{"service":"hinge-relay","apiVersion":1,"relayVersion":"2.0.0","serverTime":10000,"maxTtlHours":2}"""

    @Test fun credentialsCannotFollowAnEditedHostOrKey() {
        assertEquals("device", relayDeviceToken(settings, "https://relay.example.test", secret))
        assertEquals("", relayDeviceToken(settings, "https://other.example.test", secret))
        assertEquals("", relayDeviceToken(settings, settings.getValue("endpoint"), "new-key"))
    }

    @Test fun validatesServiceAndUsesServerClockWithLegacyFallback() {
        for (invalid in listOf("<html>Success</html>", health.replace("hinge-relay", "other"), health.replace(":1,", ":2,"))) {
            assertThrows(IllegalArgumentException::class.java) { parseRelayHealth(invalid.toByteArray()) }
        }
        assertEquals(RelayHealth("2.0.0", 10000, 17200), parseRelayHealth(health.toByteArray(), 900000))
        val legacy = """{"service":"hinge-relay","apiVersion":1,"relayVersion":"1.0.1"}"""
        assertEquals(10000L + 168 * 3600 - 300, parseRelayHealth(legacy.toByteArray(), 10000).expiresAt)
    }

    @Test fun retryIsBoundedHonorsServerDelayAndDoesNotRotateCredentials() = runBlocking {
        val waits = mutableListOf<Long>()
        var tries = 0
        val result = relayRetry(pause = { waits.add(it) }) {
            when (++tries) {
                1 -> throw SocketTimeoutException()
                2 -> throw RelayHttpError(429, 5)
                else -> "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(listOf(800L, 5000L), waits)
        tries = 0
        val error = runCatching { relayRetry<Unit>(pause = {}) { tries++; throw RelayHttpError(500) } }.exceptionOrNull()
        assertTrue(error is RelayHttpError)
        assertEquals(3, tries)
        tries = 0
        val client = Relay(settings, device) { request ->
            if (request.url.path == "/v1/health") {
                assertNull(request.relayId)
                assertEquals("", request.token)
                health.toByteArray()
            } else {
                tries++
                throw SocketTimeoutException()
            }
        }
        assertTrue(runCatching { client.register("admin-for-test") }.isFailure)
        assertEquals(1, tries)
    }

    @Test fun emptyPollsSlowDownAndActivityResetsTheDelay() {
        val schedule = RelayPollSchedule()
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 300_000L, 300_000L), List(5) { schedule.nextDelayMs(false) })
        assertEquals(30_000L, schedule.nextDelayMs(true))
        assertEquals(420_000L, schedule.nextDelayMs(false, RelayHttpError(429, 420)))
        schedule.activate()
        assertEquals(30_000L, schedule.nextDelayMs(false))
    }

    @Test fun resumedUploadSkipsCommittedPartsAndReplaysOnlyLostCompletion() = runBlocking {
        val file = folder.newFile("source")
        RandomAccessFile(file, "rw").use { it.setLength(RelayCrypto.PART + 3L) }
        val state = folder.newFolder()
        val sessions = mutableListOf<String>()
        val put = mutableListOf<Int>()
        var firstCompletion: JSONObject? = null
        val encrypted = mutableMapOf<Int, ByteArray>()
        fun sender() = Relay(settings, device) { request ->
            val path = request.url.path
            when {
                path == "/v1/health" -> health
                path.startsWith("/v1/devices/") -> """{"registered":true}"""
                path == "/v1/transfers" -> {
                    val body = JSONObject(String(request.body!!))
                    assertEquals(17200L, body.getLong("expiresAt"))
                    sessions += body.getString("transferId")
                    body.put("uploadId", "a+b")
                    if (sessions.size == 2) body.put("uploadedParts", JSONArray("""[{"partNumber":1,"etag":"p1"}]"""))
                    body.toString()
                }
                request.method == "PUT" -> {
                    val part = path.substringAfterLast('/').toInt()
                    put += part
                    if (part == 2 && sessions.size == 1) throw RelayHttpError(503, 30)
                    encrypted[part] = request.body!!
                    """{"etag":"p$part"}"""
                }
                path.endsWith("/complete") -> {
                    val body = JSONObject(String(request.body!!))
                    if (firstCompletion == null) {
                        firstCompletion = body
                        throw RelayHttpError(503, 30)
                    }
                    assertEquals(firstCompletion.toString(), body.toString())
                    """{"transferId":"${sessions.first()}","status":"delivered"}"""
                }
                else -> error(path)
            }.toByteArray()
        }
        suspend fun send() = sender().send(file, "photo.jpg", "image/jpeg", "desktop", state) { _, _, _, _ -> }
        repeat(2) {
            assertTrue(runCatching { send() }.exceptionOrNull() is RelayHttpError)
            file.setLastModified(file.lastModified() + 6000L)
        }
        val result = send()
        assertTrue(result.delivered)
        assertEquals(listOf(result.id, result.id), sessions)
        assertEquals(listOf(1, 2, 2), put)
        assertTrue(state.listFiles().orEmpty().isEmpty())

        val downloads = mutableListOf<Int>()
        val finished = mutableMapOf<String, String>()
        val inbox = folder.newFolder()
        var acks = 0
        val manifest = firstCompletion!!.getJSONObject("manifest")
        fun receiver() = Relay(settings, mapOf("deviceId" to "desktop")) { request ->
            val path = request.url.path
            when {
                path == "/v1/inbox" && request.url.query == null ->
                    """{"items":[],"cursor":"next+"}""".toByteArray()
                path == "/v1/inbox" -> {
                    assertEquals("cursor=next%2B", request.url.query)
                    val bad = JSONObject(manifest.toString()).put("transferId", "invalid/path")
                    JSONObject().put("items", JSONArray().put(bad).put(manifest)).toString().toByteArray()
                }
                path.endsWith("/ack") -> {
                    acks++
                    if (acks == 1) throw RelayHttpError(503, 30)
                    "{}".toByteArray()
                }
                else -> {
                    val part = path.substringAfterLast('/').toInt()
                    downloads += part
                    if (downloads.size == 2) throw RelayHttpError(503, 30)
                    encrypted.getValue(part)
                }
            }
        }
        repeat(3) {
            // A malformed sibling is reported but cannot block the valid item.
            val attempt = runCatching {
                receiver().receive(inbox, setOf("phone"), finished, RelayPollSchedule(), { id, saved ->
                    assertNull(finished.put(id, saved.path))
                }) { _, _, _, _, _ -> }
            }
            assertTrue(attempt.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(listOf(1, 2, 2), downloads)
        assertEquals(2, acks)
        assertEquals(RelayCrypto.hash(file), RelayCrypto.hash(inbox.listFiles()!!.single()))
    }

    @Test fun lostLegacyCompletionDoesNotLoopOrAutomaticallyResend() = runBlocking {
        val file = folder.newFile("legacy").apply { writeText("one") }
        val state = folder.newFolder()
        val ids = mutableListOf<String>()
        var completions = 0
        val relay = Relay(settings, device) { request ->
            when (request.url.path) {
                "/v1/health" -> """{"service":"hinge-relay","apiVersion":1,"relayVersion":"1.0.1"}"""
                "/v1/transfers" -> {
                    val body = JSONObject(String(request.body!!))
                    ids += body.getString("transferId")
                    body.put("uploadId", "legacy-upload").toString()
                }
                else -> when {
                    request.method == "PUT" -> """{"etag":"etag"}"""
                    request.url.path.endsWith("/complete") -> when (++completions) {
                        1 -> throw RelayHttpError(503, 30)
                        2 -> throw RelayHttpError(404)
                        else -> """{"transferId":"${ids.last()}","status":"stored"}"""
                    }
                    else -> """{"registered":true}"""
                }
            }.toByteArray()
        }
        suspend fun send() = relay.send(file, "legacy", "text/plain", "desktop", state) { _, _, _, _ -> }
        assertTrue(runCatching { send() }.exceptionOrNull() is RelayHttpError)
        assertTrue(runCatching { send() }.exceptionOrNull()?.message.orEmpty().contains("可能已经送达"))
        assertEquals(1, ids.size)
        assertTrue(state.listFiles().orEmpty().isEmpty())
        assertFalse(send().delivered)
        assertEquals(2, ids.toSet().size)
    }

    @Test fun changesAfterHashingAreRejectedBeforeEncryptionAndNextAttemptUsesANewId() = runBlocking {
        val file = folder.newFile("source").apply { writeText("old") }
        val state = folder.newFolder()
        val ids = mutableListOf<String>()
        var uploads = 0
        val relay = Relay(settings, device) { request ->
            when (request.url.path) {
                "/v1/health" -> health
                "/v1/transfers" -> {
                    val body = JSONObject(String(request.body!!))
                    ids += body.getString("transferId")
                    if (ids.size == 1) file.writeText("new")
                    body.put("uploadId", "upload").toString()
                }
                else -> when {
                    request.method == "PUT" -> { uploads++; """{"etag":"p1"}""" }
                    request.url.path.endsWith("/complete") -> """{"transferId":"${ids.last()}","status":"stored"}"""
                    else -> """{"registered":true}"""
                }
            }.toByteArray()
        }
        suspend fun send() = relay.send(file, "note", "text/plain", "desktop", state) { _, _, _, _ -> }
        assertTrue(runCatching { send() }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, uploads)
        assertFalse(send().delivered)
        assertEquals(1, uploads)
        assertEquals(2, ids.toSet().size)
    }
}
