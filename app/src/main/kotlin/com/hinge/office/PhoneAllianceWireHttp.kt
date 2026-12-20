package com.hinge.office

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONException
import org.json.JSONObject

/** Strict, one-request HTTP subset for the MTA WebSocket and ZIP endpoints. No redirects or proxies. */
internal class AllianceHttp(
    private val socket: Socket, private val client: Boolean, private val session: EasyShareSession? = null,
) {
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
    private val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
    private val authority = "${socket.inetAddress.hostAddress}:${socket.port}"
    private val random = SecureRandom()

    private fun reject(): Nothing = throw IOException("互传联盟响应格式不兼容")

    private fun line(): String {
        val line = StringBuilder()
        while (line.length < 4096) {
            val c = input.read()
            if (c < 0) throw EOFException("互传连接已关闭")
            if (c == 13) {
                if (input.read() != 10) reject()
                return line.toString()
            }
            if (c !in 32..126 && c != 9) reject()
            line.append(c.toChar())
        }
        reject()
    }

    // Both values are URL-safe ASCII. Match only the two canonical query orders, without
    // decoding, merging duplicate parameters or allowing path aliases and extra fields.
    private fun request(id: String? = null, tokenFirst: Boolean = false): String {
        if (id != null && !id.matches(Regex("[a-zA-Z0-9._-]{1,128}"))) reject()
        val token = session?.let { "token=" + it.token }
        val target = when {
            id == null -> if (token == null) "/websocket" else "/websocket?$token"
            token == null -> "/download?taskId=$id"
            tokenFirst -> "/download?$token&taskId=$id"
            else -> "/download?taskId=$id&$token"
        }
        return "GET $target HTTP/1.1"
    }

    private fun headers(expected: String, alternate: String? = null): Map<String, String> {
        val first = line()
        if (client) {
            if (first != expected && !first.startsWith("$expected ")) reject()
        } else {
            val actual = first.toByteArray(Charsets.US_ASCII)
            val matches = MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), actual)
            val reversed = alternate != null && MessageDigest.isEqual(alternate.toByteArray(Charsets.US_ASCII), actual)
            if (!matches && !reversed) reject()
        }
        val result = hashMapOf<String, String>()
        var size = 0
        repeat(64) {
            val line = line()
            if (line.isEmpty()) return result
            size += line.length
            val colon = line.indexOf(':')
            if (colon <= 0 || size > 16384) reject()
            val name = line.substring(0, colon).lowercase()
            if (!name.matches(Regex("[a-z0-9-]+"))) reject()
            val old = result.put(name, line.substring(colon + 1).trim())
            if (old != null && name != "set-cookie") reject()
        }
        reject()
    }

    private fun http(value: String) {
        out.writeBytes("$value\r\n\r\n")
        out.flush()
    }

    private fun acceptKey(key: String): String {
        // RFC 6455 section 4.2.2. This checksum is not used to authenticate the peer.
        val bytes = (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(bytes))
    }

    fun upgrade() {
        val common = "Connection: Upgrade\r\nUpgrade: websocket\r\n"
        val key = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
        if (client) {
            http(request() + "\r\nHost: $authority\r\n" + common +
                "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: $key")
        }
        val h = headers(if (client) "HTTP/1.1 101" else request())
        if (!h["upgrade"].equals("websocket", true) ||
            h["connection"]?.split(',')?.none { it.trim().equals("upgrade", true) } != false ||
            h.containsKey("sec-websocket-extensions") && client) reject()
        if (client) {
            if (h["sec-websocket-accept"] != acceptKey(key)) reject()
        } else {
            if (session != null) checkEmptyRequest(h)
            val supplied = h["sec-websocket-key"] ?: reject()
            if (!supplied.matches(Regex("[a-zA-Z0-9+/]{22}==")) || h["sec-websocket-version"] != "13") reject()
            http("HTTP/1.1 101 Switching Protocols\r\n" + common + "Sec-WebSocket-Accept: ${acceptKey(supplied)}")
        }
    }

    private fun frame(opcode: Int, bytes: ByteArray) {
        if (bytes.size > 32768) reject()
        out.writeByte(0x80 or opcode)
        val flag = if (client) 128 else 0
        if (bytes.size <= 125) out.writeByte(flag or bytes.size) else {
            out.writeByte(flag or 126)
            out.writeShort(bytes.size)
        }
        if (client) {
            val mask = ByteArray(4).also(random::nextBytes)
            out.write(mask)
            xor(bytes, mask)
        }
        out.write(bytes)
        out.flush()
    }

    private fun xor(bytes: ByteArray, mask: ByteArray) {
        for (i in bytes.indices) bytes[i] = (bytes[i].toInt() xor mask[i % 4].toInt()).toByte()
    }

    fun send(kind: String, index: Int, action: String, body: JSONObject? = null) {
        val text = "$kind:$index:$action" + (body?.let { "?$it" } ?: "")
        frame(1, text.toByteArray())
    }

    data class Message(val kind: String, val index: Int, val action: String, val body: JSONObject) {
        fun isAction(name: String) = kind == "action" && action.equals(name, true)
    }

    fun receive(): Message = receiveBefore(null) ?: reject()

    // Text shares can legitimately contain source code or JSON. Bound parser recursion
    // before JSONObject runs, counting only nesting outside double-quoted strings.
    private fun body(json: String): JSONObject {
        if (json.isEmpty()) return JSONObject()
        var quoted = false
        var escaped = false
        var depth = 0
        for (c in json) {
            if (quoted) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> quoted = false
                }
            } else when (c) {
                '"' -> quoted = true
                '[', '{' -> if (++depth > 16) reject()
                ']', '}' -> if (--depth < 0) reject()
                // Android's lenient parser also understands comments and single quotes.
                // Do not let these change what the scanner treats as a string.
                '\'', '/', '#', '\\' -> reject()
            }
        }
        if (quoted || depth != 0) reject()
        return try { JSONObject(json) } catch (_: JSONException) { reject() }
    }

    // The optional deadline applies only while waiting for a new frame. Once its first
    // byte arrives, every remaining byte is mandatory, using the normal socket timeout.
    fun receiveBefore(deadlineNanos: Long?): Message? {
        repeat(16) {
            val first = if (deadlineNanos == null) input.readUnsignedByte() else {
                val timeout = socket.soTimeout
                val left = (deadlineNanos - System.nanoTime()) / 1_000_000L
                socket.soTimeout = left.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                try {
                    input.readUnsignedByte()
                } catch (e: SocketTimeoutException) {
                    if (e.bytesTransferred != 0) throw e
                    return null
                } finally {
                    socket.soTimeout = timeout
                }
            }
            val second = input.readUnsignedByte()
            if (first and 0xf0 != 0x80 || (second and 128 != 0) == client) reject()
            val size = when (val length = second and 127) {
                126 -> input.readUnsignedShort()
                127 -> reject()
                else -> length
            }
            val opcode = first and 15
            if (size > 32768 || opcode >= 8 && size > 125) reject()
            val mask = if (client) null else ByteArray(4).also { input.readFully(it) }
            val bytes = ByteArray(size).also { input.readFully(it) }
            if (mask != null) xor(bytes, mask)
            when (opcode) {
                9 -> frame(10, bytes)
                10 -> Unit
                8 -> throw EOFException("对方已结束分享")
                1, 2 -> {
                    val raw = bytes.decodeToString(throwOnInvalidSequence = true)
                    val parts = raw.substringBefore('?').split(':', limit = 4)
                    if (parts.size != 3 || parts[0] !in listOf("ack", "action") ||
                        !parts[2].matches(Regex("[A-Za-z0-9_]{1,64}"))) reject()
                    val id = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: reject()
                    return Message(parts[0], id, parts[2], body(raw.substringAfter('?', "")))
                }
                else -> reject()
            }
        }
        reject()
    }

    fun download(id: String): InputStream {
        http(request(id) + "\r\nHost: $authority\r\nConnection: close\r\nAccept-Encoding: identity")
        val h = headers("HTTP/1.1 200")
        val encoding = h["transfer-encoding"]
        val length = h["content-length"]
        if (encoding != null && (!encoding.equals("chunked", true) || length != null)) reject()
        if (h["content-encoding"]?.equals("identity", true) == false) reject()
        if (encoding == null && length == null) return input
        return object : InputStream() {
            private var left = if (length == null) 0L else length.toLongOrNull()?.takeIf { it >= 0L } ?: reject()
            private var started = false
            private var end = false

            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (end) return -1
                if (left == 0L) {
                    if (encoding == null) return -1
                    if (started && line().isNotEmpty()) reject()
                    started = true
                    left = line().substringBefore(';').toLongOrNull(16)?.takeIf { it >= 0L } ?: reject()
                    if (left == 0L) {
                        if (line().isNotEmpty()) reject()
                        end = true
                        return -1
                    }
                }
                val count = input.read(b, off, minOf(len.toLong(), left).toInt())
                if (count < 0) throw EOFException("互传下载中断")
                left -= count
                return count
            }
        }
    }

    private fun checkEmptyRequest(h: Map<String, String>) {
        if (h.containsKey("transfer-encoding") || h["content-length"]?.let { it != "0" } == true) reject()
    }

    fun upload(id: String): OutputStream {
        val h = headers(request(id), session?.let { request(id, tokenFirst = true) })
        checkEmptyRequest(h)
        http("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nTransfer-Encoding: chunked\r\n" +
            "Cache-Control: no-store\r\nConnection: close")
        return BufferedOutputStream(object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 0) return
                out.writeBytes(len.toString(16) + "\r\n")
                out.write(b, off, len)
                out.writeBytes("\r\n")
            }
            override fun close() {
                out.writeBytes("0\r\n\r\n")
                out.flush()
            }
        }, 64 * 1024)
    }
}
