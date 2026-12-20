package com.hinge.office

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PhoneEasyShareHttpTest {
    private val token = "Test-Only_".repeat(4)
    private val session = EasyShareSession(token, "a1".repeat(32))
    private val handshake = "Upgrade: websocket\r\nConnection: keep-alive, Upgrade\r\n" +
        "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"

    private class Wire(data: ByteArray) : Socket() {
        constructor(response: String) : this(response.toByteArray())
        private val incoming = data.inputStream()
        val sent = ByteArrayOutputStream()
        override fun getInputStream() = incoming
        override fun getOutputStream() = sent
        override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
        fun output() = sent.toString("ISO-8859-1")
    }

    @Test fun clientUsesTheNegotiatedTokenForBothGetsWithoutRetryingAsLegacy() {
        for (selected in listOf(null, session)) {
            val query = if (selected == null) "" else "?token=$token"
            val control = Wire("HTTP/1.1 403 Forbidden\r\n\r\n")
            val error = assertThrows(IOException::class.java) {
                AllianceHttp(control, true, selected).upgrade()
            }
            assertFalse(error.message.orEmpty().contains(token))
            val sent = control.output().lines().filter { it.startsWith("GET ") }
            assertEquals(listOf("GET /websocket$query HTTP/1.1"), sent)
            val file = Wire("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n")
            val body = AllianceHttp(file, true, selected).download("-123").readBytes()
            assertArrayEquals("abc".toByteArray(), body)
            val suffix = if (selected == null) "" else "&token=$token"
            assertEquals("GET /download?taskId=-123$suffix HTTP/1.1", file.output().substringBefore("\r\n"))
        }
    }

    @Test fun serverValidatesTheUpgradeBeforeReturningTheWebsocketAcceptKey() {
        val wire = Wire("GET /websocket?token=$token HTTP/1.1\r\n$handshake\r\n")
        AllianceHttp(wire, false, session).upgrade()
        val response = wire.output()
        assertTrue(response.startsWith("HTTP/1.1 101 "))
        assertTrue(response.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"))
        assertFalse(response.contains(token))
    }

    @Test fun serverAllowsOnlyAnExactTaskAndTokenPairInEitherOrder() {
        for (query in listOf("taskId=42&token=$token", "token=$token&taskId=42")) {
            val file = Wire("GET /download?$query HTTP/1.1\r\nContent-Length: 0\r\n\r\n")
            AllianceHttp(file, false, session).upload("42").use { it.write("zip".toByteArray()) }
            assertTrue(file.output().startsWith("HTTP/1.1 200 "))
            assertTrue(file.output().endsWith("3\r\nzip\r\n0\r\n\r\n"))
            assertFalse(file.output().contains(token))
        }
    }

    private fun reject(target: String, selected: EasyShareSession? = session, extra: String = "") {
        val upgrade = target.startsWith("/websocket")
        val headers = if (upgrade) handshake else ""
        val wire = Wire("GET $target HTTP/1.1\r\n$headers$extra\r\n")
        val http = AllianceHttp(wire, false, selected)
        val error = assertThrows(IOException::class.java) {
            if (upgrade) http.upgrade() else http.upload("42").close()
        }
        assertFalse(error.message.orEmpty().contains(token))
        assertEquals(0, wire.sent.size())
    }

    @Test fun absentDuplicateConflictingOrExtraneousFieldsNeverOpenEitherEndpoint() {
        reject("/websocket")
        reject("/download?taskId=42")
        reject("/download?token=$token")
        reject("/download?taskId=41&token=$token")
        reject("/download?taskId=42&token=$token&taskId=42")
        reject("/download?taskId=41&taskId=42&token=$token")
        for (query in listOf("token=", "token=$token!", "token=other", "token=$token&token=$token",
            "token=$token&token=other", "token=other&token=$token", "token=$token&extra=1",
            "token=$token%00", "TOKEN=$token", "token=$token#")) {
            reject("/websocket?$query")
            reject("/download?taskId=42&$query")
        }
        reject("/websocket?token=$token", null)
        reject("/download?taskId=42&token=$token", null)
        reject("/websocket?token=$token", extra = "Content-Length: 1\r\n")
        reject("/download?taskId=42&token=$token", extra = "Transfer-Encoding: chunked\r\n")
    }

    @Test fun taskIdCannotInjectAnotherQueryOrRequest() {
        for (id in listOf("", "a&token=b", "42#frag", "42\r\nX-Test: bad", "1".repeat(129))) {
            val file = Wire("")
            assertThrows(IOException::class.java) { AllianceHttp(file, true, session).download(id) }
            assertEquals(0, file.sent.size())
        }
    }

    @Test fun bracesQuotesAndEscapesInTextDoNotConsumeTheNestingBudget() {
        val text = "示例 [ { \"quoted\" ] } # ' /? \\\n".repeat(60) + "\\"
        val wire = Wire("")
        AllianceHttp(wire, true, session).send("action", 1, "sendRequest", JSONObject().put("catShareText", text))
        val message = AllianceHttp(Wire(wire.sent.toByteArray()), false, session).receive()
        assertTrue(message.isAction("sendRequest"))
        assertEquals(text, message.body.getString("catShareText"))
    }

    @Test fun deeplyNestedOrMalformedJsonIsRejectedBeforeParsing() {
        fun receive(body: String): AllianceHttp.Message {
            val data = "action:1:sendRequest?$body".toByteArray()
            check(data.size <= 125)
            return AllianceHttp(Wire(byteArrayOf(0x81.toByte(), data.size.toByte()) + data), true, session).receive()
        }
        fun nested(n: Int) = "{\"a\":" + "[".repeat(n) + "1" + "]".repeat(n) + "}"
        assertTrue(receive(nested(15)).isAction("sendRequest"))
        for (body in listOf(nested(16), "{\"a\":\"unterminated}", "{\"a\":}", "{\"a\":/*\"*/123}")) {
            assertThrows(IOException::class.java) { receive(body) }
        }
    }
}
