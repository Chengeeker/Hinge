package com.hinge.office

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

internal class DesktopVideoBridge(
    private val context: Context, private val api: NativeApi, private val textures: DesktopSurfaceHost,
) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private var sink: NativeEventSink? = api.sink("hinge/desktop_video/events")
    private var active: Session? = null
    private var nextId = 0L
    private var releasing = CompletableFuture.completedFuture<Void>(null)

    init {
        api.register("hinge/desktop_video") { call, result ->
            var stage = "处理桌面请求"
            try {
                when (call.method) {
                    "start" -> {
                        val host = call.argument<String>("host") ?: error("Missing desktop host")
                        val port = call.argument<Int>("port") ?: error("Missing desktop port")
                        val peer = call.argument<String>("peerId") ?: error("Missing desktop identity")
                        val localId = call.argument<String>("deviceId") ?: error("Missing local identity")
                        val name = call.argument<String>("name") ?: "Android 手机"
                        val profile = call.argument<String>("profile") ?: "host"
                        val audio = call.argument<Boolean>("audio") == true
                        val tunnel = call.argument<TunnelRoute>("tunnel")
                        require(tunnel == null || (host == tunnel.host && port == tunnel.port &&
                            (tunnel.relayPeer == null || tunnel.relayPeer == peer)))
                        require(host.length in 1..256 && port in 1..65535 && peer.length in 1..256 && localId.length in 1..256 && name.length in 1..128) { "桌面连接参数无效" }
                        stop()
                        stage = "创建桌面显示Surface"
                        check(releasing.isDone) { "上次桌面会话仍在释放显示资源，正在等待重连" }
                        val texture = textures.createSurfaceProducer()
                        var session: Session? = null
                        try {
                            session = Session(++nextId, texture, host, port, peer, localId, name, profile, audio, tunnel)
                            active = session
                            val running = session
                            Thread({ running.run() }, "HingeDesktopVideo").start()
                            result.success(mapOf("sessionId" to session.id, "textureId" to texture.id()))
                        } catch (error: Exception) {
                            session?.stop()
                            if (active === session) active = null
                            runCatching { texture.setCallback(null); texture.release() }
                            throw error
                        }
                    }
                    "confirm" -> {
                        val session = active
                        require(session != null && call.argument<Number>("sessionId")?.toLong() == session.id)
                        session.confirmation.complete(call.argument<Boolean>("allow") == true)
                        result.success(null)
                    }
                    "sendInput" -> {
                        val session = active
                        val bytes = call.argument<ByteArray>("data") ?: error("Missing desktop input")
                        result.success(session != null && call.argument<Number>("sessionId")?.toLong() == session.id && session.sendInput(bytes))
                    }
                    "stop" -> {
                        val expected = call.argument<Number>("sessionId")?.toLong()
                        val session = active
                        if (session != null && (expected == null || session.id == expected)) {
                            stop()
                            // A retry must not allocate a new decoder before the old Surface is released.
                            session.released.whenComplete { _, _ -> main.post { result.success(null) } }
                        } else result.success(null)
                    }
                    "loadInputMode", "saveInputMode" -> {
                        val peer = call.argument<String>("peerId") ?: error("Missing peer")
                        require(peer.length <= 256)
                        val prefs = context.getSharedPreferences("desktop_input_modes", android.content.Context.MODE_PRIVATE)
                        if (call.method == "saveInputMode") {
                            prefs.edit().putBoolean(peer, call.argument<Boolean>("direct") == true).apply()
                            result.success(null)
                        } else result.success(prefs.getBoolean(peer, false))
                    }
                    "forgetPeer" -> {
                        val peer = call.argument<String>("peerId") ?: error("Missing desktop identity")
                        DesktopClientIdentity(context).forgetServer(peer)
                        TunnelTraffic.saveAddress(context, peer, null)
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            } catch (error: Exception) {
                val kind = error.javaClass.simpleName
                android.util.Log.e("HingeDesktopVideo", "$stage ($kind)", error)
                result.error("desktop_video", "$stage：${error.message?.takeIf { it.isNotBlank() } ?: kind}",
                    mapOf("stage" to stage, "type" to kind, "retryable" to (stage == "创建桌面显示Surface")))
            }
        }

    }

    fun stop() {
        val session = active
        active = null
        if (session != null) {
            releasing = session.released
            session.stop()
        }
    }
    override fun close() { stop(); api.unregister("hinge/desktop_video"); sink = null }

    private inner class Session(
        val id: Long, private val texture: DesktopSurfaceHost.Producer,
        private val host: String, private val port: Int, private val peer: String,
        private val localId: String, private val name: String,
        private val profile: String, private val requestAudio: Boolean,
        val tunnel: TunnelRoute?,
    ) {
        private val stopped = AtomicBoolean(false)
        private val failed = AtomicBoolean(false)
        private val socket = Socket()
        private val relay = tunnel?.relayPeer?.let { DesktopRelaySocket() }
        val confirmation = CompletableFuture<Boolean>()
        val released = CompletableFuture<Void>()
        private val received = AtomicLong(0)
        private val videoBytes = AtomicLong(0)
        private val meter = tunnel?.let { DesktopByteCounter() }
        private var pendingBytes = 0L
        private var lastSave = 0L

        @Synchronized private fun usage(flush: Boolean): Map<String, Any> {
            if (tunnel == null || meter == null) return emptyMap()
            val delta = meter.drain()
            tunnel.record(delta)
            pendingBytes += delta
            val now = SystemClock.elapsedRealtime()
            val saved = if (flush || now - lastSave >= 10_000) {
                lastSave = now
                TunnelTraffic.record(context, pendingBytes).also { pendingBytes = 0 }
            } else TunnelTraffic.read(context)
            val current = saved.add(pendingBytes, saved.month)
            return mapOf("tunnelBytes" to tunnel.sessionBytes, "budgetReached" to current.overBudget)
        }

        private fun recordVideoPacket(packet: DesktopVideoPacket) {
            videoBytes.addAndGet(packet.data.size.toLong())
            if (packet.isVideoFrame) received.incrementAndGet()
        }
        private val scheduler = Executors.newSingleThreadScheduledExecutor()
        private val inputWriter = Executors.newSingleThreadExecutor()
        private val pairingReader = Executors.newSingleThreadExecutor()
        private val inputs = ArrayBlockingQueue<ByteArray>(128)
        @Volatile private var canControl = false
        @Volatile private var established = false
        @Volatile private var videoDecoder: DesktopVideoDecoder? = null
        @Volatile private var relativeMouse = false
        @Volatile private var absoluteMouse = false
        @Volatile private var systemActions = false
        @Volatile private var audioStatus = "off"
        private var streamOptions: Map<String, Any> = emptyMap()
        private val readySent = AtomicBoolean(false)
        private val firstFrameDeadline = Runnable {
            if (!readySent.get()) fail("未能在8秒内显示电脑首帧，请检查电脑采集和手机解码状态")
        }
        private var knownServer = false
        private val textureStatistics = DesktopTextureStatistics()

        init {
            // SurfaceProducer has no public frame-consumed callback; never report
            // decoder output as Flutter texture sampling.
            textureStatistics.available = false
            texture.setCallback(object : DesktopSurfaceHost.Callback {
                override fun onSurfaceCleanup() {
                    if (!stopped.get()) fail("桌面视频显示Surface已失效，请重新连接", true)
                }
            })
        }

        private fun framePresented() {
            if (!stopped.get() && established && readySent.compareAndSet(false, true)) {
                main.removeCallbacks(firstFrameDeadline)
                emit("ready", streamOptions + mapOf("canControl" to canControl, "relativeMouse" to relativeMouse,
                    "absoluteMouse" to absoluteMouse, "systemActions" to systemActions, "audioStatus" to audioStatus))
            }
        }

        private fun fail(message: String, retryable: Boolean = false) {
            if (!stopped.get() && failed.compareAndSet(false, true)) {
                emit("error", mapOf("message" to message, "retryable" to ((established || knownServer) && retryable)))
                stop()
            }
        }

        fun sendInput(bytes: ByteArray): Boolean {
            if (stopped.get() || !canControl || bytes.size !in 16..4096) return false
            if (inputs.offer(bytes)) return true
            fail("控制指令拥塞，已释放操作并断开连接")
            return false
        }

        private fun emit(state: String, values: Map<String, Any> = emptyMap()) {
            main.post { if (active === this && (state == "error" || !stopped.get()))
                sink?.success(mapOf("sessionId" to id, "state" to state) + values) }
        }
        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            confirmation.complete(false)
            main.removeCallbacks(firstFrameDeadline)
            // Abort the transport off-main, even if TLS is blocked reading or writing.
            Thread({
                try { socket.close() } catch (_: IOException) { }
                relay?.close()
            }, "HingeDesktopStop").start()
            scheduler.shutdownNow()
            inputWriter.shutdownNow(); inputs.clear()
            pairingReader.shutdownNow()
        }
        private fun readJson(input: DataInputStream): JSONObject {
            val size = input.readInt()
            if (size !in 2..8192) throw IOException("Desktop handshake exceeds limit")
            val bytes = ByteArray(size); input.readFully(bytes)
            var depth = 0; var quoted = false; var escaped = false
            for (byte in bytes) {
                val c = byte.toInt().toChar()
                if (quoted) {
                    if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
                } else if (c == '"') quoted = true
                else if (c == '{' || c == '[') { depth++; if (depth > 8) throw IOException("Desktop handshake nesting exceeds limit") }
                else if (c == '}' || c == ']') depth--
            }
            return JSONObject(String(bytes, Charsets.UTF_8))
        }
        private fun writeJson(output: DataOutputStream, value: JSONObject) {
            val bytes = value.toString().toByteArray(Charsets.UTF_8)
            synchronized(output) { output.writeInt(bytes.size); output.write(bytes); output.flush() }
        }
        @Suppress("DEPRECATION")
        private fun displayRefreshRate(): Float = try {
            val value = if (Build.VERSION.SDK_INT >= 30) context.display?.refreshRate ?: 0f
                else (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.refreshRate
            if (value.isFinite() && value in 1f..1000f) value else 0f
        } catch (_: Exception) { 0f }
        fun run() {
            var decoder: DesktopVideoDecoder? = null
            var audioPlayer: DesktopAudioPlayer? = null
            var tlsSocket: SSLSocket? = null
            var stage = "初始化手机桌面身份"
            try {
                val identity = DesktopClientIdentity(context)
                knownServer = identity.knowsServer(peer)
                check(tunnel == null || knownServer) { "请先在局域网打开电脑桌面并核对身份码" }
                stage = "连接电脑桌面服务"
                if (stopped.get()) return
                if (relay != null) {
                    stage = "连接公网中继"
                    relay.connect(context, peer, socket)
                } else {
                    if (tunnel != null) {
                        stage = "连接私网桌面，请检查 WARP 和电脑端公网远控开关"
                        tunnel.bind(context, socket)
                    } else {
                        bindLocalDesktop(context, socket)
                    }
                    socket.connect(InetSocketAddress(host, port), 5000)
                }
                if (stopped.get()) return
                val tls = identity.sslContext(peer, requireKnown = tunnel != null).socketFactory.createSocket(socket, host, port, true) as SSLSocket
                tlsSocket = tls
                tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                tls.tcpNoDelay = true; tls.soTimeout = 10000
                if (stopped.get()) return
                stage = "TLS安全握手"
                tls.startHandshake()
                stage = "核对桌面身份"
                val server = tls.session.peerCertificates.first() as X509Certificate
                val code = DesktopClientIdentity.verificationCode(server.encoded, identity.certificate().encoded)
                val input = DataInputStream(meter?.input(tls.inputStream) ?: tls.inputStream)
                val output = DataOutputStream(meter?.output(tls.outputStream) ?: tls.outputStream)
                val known = knownServer
                tls.soTimeout = if (tunnel == null) 65000 else 15000
                writeJson(output, JSONObject().put("version", 1).put("deviceId", localId).put("name", name)
                    .put("verifyIdentity", !known).put("mediaHeartbeat", true).put("timingProbe", true)
                    .put("wakeOnLan", tunnel == null).put("tunnel", tunnel != null)
                    .put("desktopRelay", tunnel == null || relay != null)
                    .put("profile", profile).put("audio", requestAudio))
                var reply = readJson(input)
                if (reply.optString("state") == "verify") {
                    check(tunnel == null) { "公网不允许重新配对，请回到局域网核对身份码" }
                    knownServer = false
                    if (reply.getString("code") != code) throw IOException("两端桌面身份码不一致，连接已拒绝")
                    emit("verify", mapOf("code" to code))
                    val serverReply = CompletableFuture<JSONObject>()
                    pairingReader.execute {
                        try { serverReply.complete(readJson(input)) }
                        catch (error: Exception) { serverReply.completeExceptionally(error) }
                    }
                    CompletableFuture.anyOf(confirmation, serverReply).get(60, TimeUnit.SECONDS)
                    if (serverReply.isDone && !confirmation.isDone) {
                        try { serverReply.get() } catch (error: Exception) { throw IOException("电脑未允许或已结束桌面配对", error) }
                        throw IOException("电脑提前结束身份确认，连接已拒绝")
                    }
                    if (!confirmation.getNow(false) || stopped.get()) throw IOException("桌面配对已取消")
                    writeJson(output, JSONObject().put("action", "confirm"))
                    reply = serverReply.get(60, TimeUnit.SECONDS)
                } else if (!known) throw IOException("首次桌面连接缺少身份确认")
                if (reply.optString("state") != "ready" || stopped.get()) throw IOException("电脑未允许桌面共享")
                check(reply.optBoolean("tunnel", false) == (tunnel != null)) { "桌面连接方式不一致" }
                check(tunnel == null || (reply.opt("desktopRelay") == true) == (relay != null)) { "公网远控通道不一致" }
                stage = "接收电脑桌面"
                var relaySyncFailed = false
                if (tunnel == null) {
                    val pin = DesktopClientIdentity.fingerprint(server.encoded)
                    synchronized(DesktopRelayStore) {
                        if (stopped.get()) return
                        identity.confirmServer(peer, pin)
                        relaySyncFailed = !DesktopRelayStore.sync(context, peer, pin, reply)
                    }
                } else if (relay == null) TunnelTraffic.saveAddress(context, peer, host)
                tls.soTimeout = if (reply.optBoolean("mediaHeartbeat", false)) 6500 else 0
                val audioEnabled = requestAudio && reply.optBoolean("audio", false)
                val timingProbe = reply.optBoolean("timingProbe", false)
                val sentProbe = AtomicLong(0)
                val roundTripMs = AtomicLong(-1)
                val lastEcho = AtomicLong(0)
                audioStatus = if (audioEnabled) "waiting" else "off"
                streamOptions = mapOf("qualityProfiles" to reply.optBoolean("qualityProfiles", false),
                    "profile" to reply.optString("profile", "host"), "framesPerSecond" to reply.optInt("framesPerSecond"),
                    "longestEdge" to reply.optInt("longestEdge"), "bitrate" to reply.optInt("bitrate"),
                    "audioAvailable" to reply.optBoolean("audioAvailable", false))
                if (relaySyncFailed) streamOptions = streamOptions + ("relaySyncFailed" to true)
                WakeOnLan.fromDesktop(reply, socket.localAddress, socket.inetAddress, tunnel != null)?.let {
                    streamOptions = streamOptions + mapOf("wakeOnLan" to it, "wakePeerId" to peer)
                }
                main.postDelayed(firstFrameDeadline, 8000)
                var firstPacket = DesktopVideoProtocol.read(input) ?: throw EOFException("电脑已停止桌面共享")
                while (firstPacket.flags == DesktopVideoProtocol.HEARTBEAT) {
                    firstPacket = DesktopVideoProtocol.read(input) ?: throw EOFException("电脑已停止桌面共享")
                }
                if (firstPacket.codec == DesktopVideoProtocol.PCM_STEREO || DesktopVideoProtocol.isControl(firstPacket.flags))
                    throw IOException("电脑未先发送桌面画面")
                var videoPtsUs = firstPacket.presentationTimeUs
                stage = "创建视频解码Surface"
                texture.setSize(firstPacket.width, firstPacket.height)
                val surface = texture.surface
                val video = DesktopVideoDecoder(surface, { width, height ->
                    emit("format", mapOf("width" to width, "height" to height))
                }, { error -> fail(error.message ?: "视频解码失败") }, ::framePresented)
                decoder = video
                videoDecoder = video
                canControl = reply.optBoolean("canControl", false)
                relativeMouse = reply.optBoolean("relativeMouse", false)
                absoluteMouse = reply.optBoolean("absoluteMouse", false)
                systemActions = canControl && reply.optBoolean("systemActions", false)
                established = true
                recordVideoPacket(firstPacket)
                stage = "初始化视频解码"
                video.submit(firstPacket) { !stopped.get() }
                if (canControl) inputWriter.execute {
                    try {
                        while (!stopped.get()) {
                            val bytes = inputs.take()
                            writeJson(output, JSONObject().put("action", "input").put("data",
                                android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
                        }
                    } catch (_: InterruptedException) { }
                    catch (_: IOException) { fail("控制连接已断开", true) }
                    catch (_: Exception) { fail("控制发送失败") }
                }
                emit("connecting")
                scheduler.scheduleAtFixedRate({
                    if (!stopped.get()) {
                        try {
                            val now = SystemClock.elapsedRealtime()
                            tunnel?.requireCurrent(context)
                            val keepAlive = JSONObject().put("action", "keepAlive")
                            if (timingProbe) {
                                sentProbe.set(now)
                                keepAlive.put("probeTimeMs", now)
                            }
                            writeJson(output, keepAlive)
                            val (decodeSamples, decodeTimeNs) = video.decodeTiming()
                            emit("stats", mapOf("received" to received.get(), "videoBytes" to videoBytes.get(),
                                "decodeSamples" to decodeSamples, "decodeTimeNs" to decodeTimeNs,
                                "audioStatus" to audioStatus,
                                "roundTripMs" to if (now - lastEcho.get() <= 3000) roundTripMs.get() else -1L,
                                "submitted" to video.submittedFrames,
                                "decoded" to video.decodedFrames, "presented" to video.presentedFrames.get(),
                                "pending" to video.pendingFrames, "decoderName" to video.decoderName, "decoderMode" to video.decoderMode,
                                "maxVideoGapMs" to video.maxPresentedGapNs.getAndSet(0) / 1_000_000.0,
                                "displayHz" to displayRefreshRate(),
                                "consumed" to textureStatistics.consumedFrames.get(),
                                "maxTextureGapMs" to textureStatistics.maxGapNs.getAndSet(0) / 1_000_000.0,
                                "textureSampling" to textureStatistics.available,
                                "timeMs" to now) + usage(flush = false))
                        } catch (error: IllegalStateException) {
                            fail(error.message ?: "私网连接中断")
                        } catch (_: IOException) { fail("桌面连接保活失败", true) }
                        catch (_: Exception) { fail("桌面连接保活失败") }
                    }
                }, 0, 1, TimeUnit.SECONDS)
                stage = "接收电脑桌面"
                while (!stopped.get()) {
                    val packet = DesktopVideoProtocol.read(input) ?: throw EOFException("电脑已停止桌面共享")
                    if (packet.flags == DesktopVideoProtocol.HEARTBEAT) continue
                    if (packet.flags == DesktopVideoProtocol.PROBE_ECHO && packet.codec != DesktopVideoProtocol.PCM_STEREO) {
                        if (!timingProbe) throw IOException("电脑发送了未经协商的会话探测")
                        val now = SystemClock.elapsedRealtime()
                        val token = packet.presentationTimeUs
                        if (token > lastEcho.get() && token <= sentProbe.get() && now - token in 0L..3000L) {
                            roundTripMs.set(now - token)
                            lastEcho.set(token)
                        }
                        continue
                    }
                    if (packet.codec == DesktopVideoProtocol.PCM_STEREO) {
                        if (!audioEnabled) throw IOException("电脑发送了未经协商的桌面音频")
                        if (audioStatus == "unavailable") continue
                        try {
                            if (packet.flags == DesktopVideoProtocol.CONFIGURATION) throw IOException("电脑无法捕获系统声音")
                            val player = audioPlayer ?: DesktopAudioPlayer().also { audioPlayer = it }
                            player.offer(packet, videoPtsUs)
                            audioStatus = "on"
                        } catch (error: Exception) {
                            runCatching { audioPlayer?.close() }
                            audioPlayer = null
                            audioStatus = "unavailable"
                            android.util.Log.w("HingeDesktopVideo", "桌面声音不可用", error)
                        }
                        continue
                    }
                    if (packet.width != firstPacket.width || packet.height != firstPacket.height) {
                        throw IOException("电脑视频尺寸已改变，请重新连接")
                    }
                    recordVideoPacket(packet)
                    if (packet.isVideoFrame) videoPtsUs = maxOf(videoPtsUs, packet.presentationTimeUs)
                    video.submit(packet) { !stopped.get() }
                }
            } catch (error: Exception) {
                fail("$stage：${error.message ?: "连接失败"}",
                    error is EOFException || error is SocketException || error is SocketTimeoutException)
            } finally {
                stop()
                runCatching { audioPlayer?.close() }
                runCatching { tlsSocket?.close() }
                runCatching { usage(flush = true) }
                videoDecoder = null
                try { decoder?.close() } catch (_: Exception) { }
                main.post {
                    try {
                        texture.setCallback(null)
                        texture.release()
                    } catch (error: Exception) {
                        android.util.Log.e("HingeDesktopVideo", "释放桌面显示Surface失败", error)
                    } finally {
                        if (active === this) active = null
                        released.complete(null)
                        sink?.success(mapOf("sessionId" to id, "state" to "stopped"))
                    }
                }
            }
        }
    }
}
