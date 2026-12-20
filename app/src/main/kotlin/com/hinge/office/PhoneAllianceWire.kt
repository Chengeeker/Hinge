package com.hinge.office

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Experimental MTA transport. The sender hosts both sockets. Unlike Hinge's own protocol, no
 * authenticated device key is supplied by the peer. Never promote MTA devices to trusted peers.
 * Each batch has a new listener, a random download token and its own first-use certificate pin.
 */
internal object PhoneAllianceWire {
    // Only these fixed stage names may enter device diagnostics.
    enum class Phase { Control, Secure, Upgrade, Manifest, Download, Archive }

    private fun incompatible(): Nothing = throw IOException("对方的互传协议版本或文件格式暂不兼容")

    private class Session(private val owner: Job) {
        private val resources = CopyOnWriteArrayList<Closeable>()
        @Volatile var active = System.nanoTime()
        @Volatile private var closed = false

        fun pulse() {
            owner.ensureActive()
            if (closed) throw SocketTimeoutException()
            active = System.nanoTime()
        }

        fun <T : Closeable> watch(resource: T): T {
            resources += resource
            if (closed) {
                resource.close()
                throw SocketTimeoutException()
            }
            return resource
        }

        fun stop() {
            closed = true
            resources.forEach { runCatching { it.close() } }
        }
    }

    private suspend fun <T> transfer(block: suspend Session.() -> T) = withContext(Dispatchers.IO) {
        val session = Session(coroutineContext.job)
        // A socket write has no SO_TIMEOUT. Close raw sockets on cancellation or stalled I/O.
        val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (System.nanoTime() - session.active < 90_000_000_000L) delay(1000)
            } finally {
                session.stop()
            }
        }
        try {
            session.block()
        } finally {
            watchdog.cancel()
            session.stop()
        }
    }

    private fun Session.accept(listener: ServerSocket, allowed: (Socket) -> Boolean,
                               waiting: () -> Unit = {}): Socket {
        listener.soTimeout = 300
        while (true) {
            waiting()
            val next = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
            try {
                if (allowed(next)) return watch(next)
            } catch (failure: Exception) {
                next.close()
                throw failure
            }
            next.close()
        }
    }

    suspend fun send(
        listener: ServerSocket, identity: PhoneTls, sender: String, senderId: String,
        files: List<ShareRow>, openStream: (ShareRow) -> InputStream, allowed: (InetAddress) -> Boolean,
        wlan: Boolean = false, beforeOffer: suspend () -> Unit = {},
        allowedRoute: (InetAddress, InetAddress) -> Boolean = { _, _ -> true },
        nativeVivo: Boolean = false, phase: (String) -> Unit = {},
        easy: EasyShareSession? = null, byNetworkName: Boolean = false, brandId: Int? = null,
        progress: (index: Int, bytes: Long, saved: File?) -> Unit,
    ) = transfer {
        watch(listener)
        if (easy != null && (wlan || nativeVivo || !easy.pin.equals(identity.pin, true))) incompatible()
        val text = EasyShareContent.outgoing(files, easy)
        val items = files.map {
            PhoneItem(it["name"] as? String ?: incompatible(), (it["sizeBytes"] as? Number)?.toLong() ?: incompatible(),
                (it["mimeType"] as? String).orEmpty().ifBlank { "application/octet-stream" })
        }
        if (items.size !in 1..256 || senderId.isBlank() || senderId.length > 128) incompatible()
        PhoneWire.validate(PhoneOffer(sender, items))
        val offer = AllianceOffer(sender, items.first(), items.size, items.sumOf { it.size })
        val id = UUID.randomUUID().toString().replace("-", "")
        fun selected(peer: Socket) = allowed(peer.inetAddress) && allowedRoute(peer.inetAddress, peer.localAddress)
        val optionalVersionAck = nativeVivo && !wlan
        phase("send_control")
        val invitedAt = System.nanoTime()
        val raw = accept(listener, ::selected) {
            val elapsed = System.nanoTime() - invitedAt
            if (byNetworkName && easy == null && elapsed >= 18_000_000_000L)
                throw IOException("对方未能按网络名加入直连。可以用系统分享，或改用直连地址重试。")
            if (!wlan && elapsed >= 30_000_000_000L)
                throw IOException("已发出邀请，但对方未能连上本机。请检查直连地址或改用 Hinge 接收。")
        }
        val address = raw.inetAddress
        phase("send_secure")
        identity.accept(raw).use { tls ->
            tls.soTimeout = 20_000
            val control = AllianceHttp(tls, false, easy)
            control.upgrade()
            if (wlan) {
                control.send("action", 0, "wlanBandwidth", JSONObject())
                // The benchmark is advisory. Only send it to the selected, connected local peer.
                if (listener.localPort < 65535 && selected(raw)) runCatching {
                    DatagramSocket(InetSocketAddress(tls.localAddress, 0)).use { probe ->
                        val bytes = ByteArray(4096)
                        val packet = DatagramPacket(bytes, bytes.size, address, listener.localPort + 1)
                        repeat(64) { probe.send(packet) }
                    }
                }
                control.awaitAck("wlanBandwidth")
            }
            phase("send_version")
            control.send("action", if (wlan) 1 else 0, "versionNegotiation",
                JSONObject().put("version", 1).put("versions", JSONArray().put(1)))
            // Native vivo can wait for sendRequest without replying to v1. Only silence
            // is optional. A refusal, partial frame or explicit disagreement still fails.
            if (optionalVersionAck) {
                val reply = control.receiveBefore(System.nanoTime() + 1_500_000_000L)
                reply?.checkVivoVersion()
                phase(if (reply == null) "send_version_silent" else "send_version_ack")
            } else control.awaitAck("versionNegotiation")
            beforeOffer()
            if (!selected(raw)) throw IOException("对方网络地址已变化")
            pulse()
            val mime = if (items.all { it.mime == offer.first.mime }) offer.first.mime else "*/*"
            val request = JSONObject().put("id", id).put("taskId", id)
                .put("senderId", if (wlan) id.take(12) else senderId).put("senderName", sender)
                .put("fileName", offer.first.name)
                .put("mimeType", mime).put("fileCount", offer.count).put("totalSize", offer.total)
            if (wlan) request.put("wlan", true).put("number", offer.count.toString())
            if (easy != null && brandId != null) allianceBrandName(brandId)?.let { brand ->
                request.put("senderBrandId", brandId).put("senderBrand", brand)
            }
            if (text != null) {
                // The body itself goes over the pinned control connection. Do not
                // retry automatically if the status is lost after this point.
                request.put("catShareText", text).put("fileName", "").put("mimeType", "").put("totalSize", 0)
                progress(0, 0L, null)
            }
            tls.soTimeout = 0
            val manifestIndex = if (wlan) 2 else 1
            phase("send_manifest")
            control.send("action", manifestIndex, "sendRequest", request)
            phase("send_manifest_sent")
            if (text != null) {
                control.awaitStatus(id, false, manifestIndex, phase)
                pulse()
                progress(0, offer.total, File(offer.first.name))
                return@transfer
            }
            coroutineScope {
                val result = async(Dispatchers.IO) { control.awaitStatus(id, optionalVersionAck, manifestIndex, phase) }
                // A refused/cancelled batch must also interrupt an accept or a blocked ZIP write.
                result.invokeOnCompletion { cause -> if (cause != null) stop() }
                try {
                    val data = accept(listener, {
                        it.inetAddress == address && it.localAddress == raw.localAddress && selected(it)
                    }) {
                        // Refusal can arrive without the receiver ever opening the ZIP socket.
                        if (result.isCompleted) throw IOException("对方未接收本次分享")
                    }
                    phase("send_download")
                    identity.accept(data).use { download ->
                        val body = AllianceHttp(download, false, easy).upload(id)
                        pulse()
                        phase("send_archive")
                        AllianceArchive.write(body, items, { openStream(files[it]) }) { i, n ->
                            pulse()
                            progress(i, n, null)
                        }
                    }
                    pulse()
                    result.await()
                    items.forEachIndexed { i, item -> progress(i, item.size, File(item.name)) }
                } finally {
                    if (result.isActive) raw.close()
                }
            }
        }
    }

    private fun AllianceHttp.awaitAck(action: String) {
        repeat(8) {
            val message = receive()
            if (message.kind == "ack" && message.action.equals(action, true)) {
                if (action == "versionNegotiation" && message.body.optInt("version", 1) != 1) incompatible()
                return
            }
            if (message.isAction("status")) throw IOException("对方未接收本次分享")
        }
        incompatible()
    }

    private fun AllianceHttp.Message.checkVivoVersion() {
        if (isAction("status")) throw IOException("对方未接收本次分享")
        if (kind != "ack" || index != 0 || !action.equals("versionNegotiation", true)) incompatible()
        if (body.has("version") && body.optString("version") != "1") incompatible()
        if (body.has("versions")) {
            val versions = body.optJSONArray("versions") ?: incompatible()
            if ((0 until versions.length()).none { versions.optString(it) == "1" }) incompatible()
        }
    }

    private fun AllianceHttp.awaitStatus(id: String, nativeVivo: Boolean, manifestIndex: Int, phase: (String) -> Unit) {
        repeat(16) {
            val message = receive()
            if (nativeVivo && message.action.equals("versionNegotiation", true)) {
                message.checkVivoVersion()
                phase("send_version_ack")
            }
            if (message.kind == "ack" && message.index == manifestIndex && message.action.equals("sendRequest", true))
                phase("send_manifest_ack")
            if (message.kind == "action") {
                send("ack", message.index, message.action)
                if (message.isAction("status")) {
                    val body = message.body
                    if (body.optString("taskId", body.optString("id")) != id) incompatible()
                    if (body.optInt("type") == 1 && body.optString("reason").trim().equals("partial", true)) {
                        phase("send_partial")
                        throw IOException("对方只收到部分内容，请核对后补发")
                    }
                    // This records the peer's report only. Publication still requires a completed download.
                    body.optString("type").toIntOrNull()?.let {
                        phase(if (it == 1) "send_status_1" else "send_status_other")
                    }
                    if (body.optInt("type") == 1) return
                    throw IOException("对方未接收本次分享")
                }
            }
        }
        incompatible()
    }

    suspend fun receive(
        host: InetAddress, port: Int, source: PhoneLink,
        decide: (sender: String, first: PhoneItem, count: Int, total: Long) -> Boolean,
        directory: (PhoneItem) -> File,
        phase: (Phase) -> Unit = {},
        vpnActive: Boolean = false,
        easy: EasyShareSession? = null,
        onBrand: (String?) -> Unit = {},
        progress: (index: Int, item: PhoneItem, bytes: Long, saved: File?) -> Unit,
    ): Boolean {
        if (host !is Inet4Address || !host.isSiteLocalAddress || port !in 1024..65535 ||
            !source.accepts(host) || NetworkInterface.getByInetAddress(host) != null)
            throw IOException("无效的互传网络地址")
        return receiveOnRoute(host, port, source::directSocket, decide, directory, phase,
            vpnActive = vpnActive, easy = easy, onBrand = onBrand, progress = progress)
    }

    // Only the caller's selected route is used. Tests supply connected loopback addresses.
    internal suspend fun receiveOnRoute(
        host: InetAddress, port: Int, newSocket: () -> Socket,
        decide: (String, PhoneItem, Int, Long) -> Boolean, directory: (PhoneItem) -> File,
        phase: (Phase) -> Unit = {},
        vpnActive: Boolean = false,
        easy: EasyShareSession? = null,
        onBrand: (String?) -> Unit = {},
        progress: (Int, PhoneItem, Long, File?) -> Unit,
    ): Boolean = transfer {
        fun connect() = watch(newSocket()).apply { connect(InetSocketAddress(host, port), 8_000) }
        phase(Phase.Control)
        val raw = try {
            connect()
        } catch (e: SocketTimeoutException) {
            val hint = if (vpnActive) "请检查 VPN 是否允许局域网连接，再让对方重发。"
                else "请将两部手机靠近，再让对方重发。"
            throw IOException("已加入直连，但未能连上发送手机。$hint", e)
        }
        val probe = if (easy == null && port < 65535) runCatching {
            watch(DatagramSocket(InetSocketAddress(raw.localAddress, port + 1)))
        }.getOrNull() else null
        phase(Phase.Secure)
        val secure = if (easy == null) firstContact(raw) else PhoneTls.connect(raw, easy.pin.uppercase())
        secure.use { tls ->
            val pin = DesktopClientIdentity.fingerprint(tls.session.peerCertificates.first().encoded)
            val control = AllianceHttp(tls, true, easy)
            phase(Phase.Upgrade)
            control.upgrade()
            phase(Phase.Manifest)
            val message = control.offer(probe, host)
            probe?.close()
            val data = message.body
            val id = data.optString("taskId").ifBlank { data.optString("id") }
            if (!id.matches(Regex("[a-zA-Z0-9._-]{1,128}"))) incompatible()
            val total = data.optString("totalSize").toLongOrNull() ?: incompatible()
            val count = data.optString("fileCount").toIntOrNull() ?: incompatible()
            val text = EasyShareContent.incoming(data, easy, count, total)
            val first = if (text == null) PhoneItem(data.getString("fileName"), total, "application/octet-stream")
                else PhoneItem("分享文本.txt", text.size.toLong(), "text/plain")
            val offer = AllianceOffer(data.getString("senderName"), first, count, first.size, allowRootPrefix = easy == null)
            onBrand(allianceBrandName(data.optString("senderBrandId").toIntOrNull()))
            pulse()
            control.send("ack", message.index, message.action)
            if (!decide(offer.sender, offer.first, offer.count, offer.total)) {
                control.status(id, 3, "user refuse")
                return@transfer false
            }
            pulse()
            try {
                phase(Phase.Download)
                if (text != null) {
                    progress(0, first, 0, null)
                    val saved = EasyShareContent.save(text, first, directory(first), ::pulse)
                    progress(0, first, first.size, saved)
                } else PhoneTls.connect(connect(), pin).use { download ->
                    download.soTimeout = 45_000
                    val input = AllianceHttp(download, true, easy).download(id)
                    phase(Phase.Archive)
                    AllianceArchive.receive(input, offer, directory, ::pulse, progress)
                }
            } catch (e: Exception) {
                runCatching { control.status(id, 3, "user interrupt") }
                throw e
            }
            // Local publication already succeeded. A missing final acknowledgement cannot undo it.
            runCatching {
                tls.soTimeout = 2000
                control.status(id, 1, "ok")
                control.awaitAck("status")
            }
            true
        }
    }

    private fun AllianceHttp.status(id: String, type: Int, reason: String) {
        send("action", 99, "status", JSONObject().put("id", id).put("taskId", id)
            .put("type", type).put("reason", reason))
    }

    private fun AllianceHttp.offer(probe: DatagramSocket?, host: InetAddress): AllianceHttp.Message {
        repeat(8) {
            val message = receive()
            if (message.isAction("sendRequest")) return message
            if (message.isAction("status")) throw IOException("对方已取消分享")
            val reply = when {
                message.isAction("wlanBandwidth") -> JSONObject().put("speed", bandwidth(probe, host).toString())
                message.isAction("versionNegotiation") -> JSONObject().put("version", 1).put("threadLimit", 1)
                else -> null
            }
            if (message.kind == "action") send("ack", message.index, message.action, reply)
        }
        incompatible()
    }

    private fun bandwidth(probe: DatagramSocket?, host: InetAddress): Double {
        if (probe == null) return 0.0
        val packet = DatagramPacket(ByteArray(65536), 65536)
        var bytes = 0
        val start = System.nanoTime()
        probe.soTimeout = 60
        while (bytes < 262144 && System.nanoTime() - start < 300_000_000) {
            packet.length = packet.data.size
            try { probe.receive(packet) } catch (_: SocketTimeoutException) { continue }
            if (packet.address == host) bytes += packet.length
        }
        return bytes / 1048576.0 / maxOf((System.nanoTime() - start) / 1e9, .001)
    }

    // The alliance handshake supplies no certificate hash. Establish a candidate TLS session,
    // pin it for the second connection and never reuse this trust outside this one manual offer.
    private fun firstContact(socket: Socket): SSLSocket {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                throw CertificateException("Unexpected client certificate")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("Missing sender certificate")
                leaf.checkValidity()
            }
        }
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
        val tls = context.socketFactory.createSocket(socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket
        tls.useClientMode = true
        tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        tls.soTimeout = 15_000
        tls.startHandshake()
        return tls
    }
}
