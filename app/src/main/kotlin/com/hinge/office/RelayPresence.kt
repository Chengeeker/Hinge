package com.hinge.office

import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

internal enum class DeviceReachability {
    LAN_CONNECTED,
    RELAY_ONLINE,
    OFFLINE,
}

internal data class PeerPresenceState(
    val relayDeviceId: String,
    val online: Boolean,
    val lastSeenMs: Long?,
    val payloadJson: String?,
) {
    val desktopSharing: Boolean
        get() = runCatching { payloadJson?.let { JSONObject(it).optBoolean("desktopSharing", false) } == true }.getOrDefault(false)
    val desktopRelayReady: Boolean
        get() = runCatching { payloadJson?.let { JSONObject(it).optBoolean("desktopRelayReady", false) } == true }.getOrDefault(false)
    val fileRelayReady: Boolean
        get() = runCatching { payloadJson?.let { JSONObject(it).optBoolean("fileRelayReady", false) } == true }.getOrDefault(false)
}

internal object RelayPresenceCrypto {
    private const val PREFIX = "v1."
    private const val NONCE_SIZE = 12
    private const val TAG_SIZE = 16
    private val random = SecureRandom()

    fun derivePresenceKey(relayEncryptionKey: String): ByteArray =
        RelayCrypto.hmac(RelayCrypto.key(relayEncryptionKey), "Hinge-Relay-Presence-v1".toByteArray(Charsets.UTF_8))

    private fun aad(senderRelayDeviceId: String, kind: String): ByteArray =
        "Hinge-Relay-Presence-v1|$senderRelayDeviceId|$kind".toByteArray(Charsets.UTF_8)

    fun seal(relayEncryptionKey: String, senderRelayDeviceId: String, kind: String, plaintextJson: String): String {
        val key = derivePresenceKey(relayEncryptionKey)
        val nonce = ByteArray(NONCE_SIZE).also { random.nextBytes(it) }
        val sealed = RelayCrypto.crypt(true, key, nonce, aad(senderRelayDeviceId, kind), plaintextJson.toByteArray(Charsets.UTF_8))
        return PREFIX + RelayCrypto.encode(nonce + sealed)
    }

    fun tryOpen(relayEncryptionKey: String, senderRelayDeviceId: String, kind: String, envelope: String): String? {
        if (!envelope.startsWith(PREFIX)) return null
        return runCatching {
            val combined = RelayCrypto.decode(envelope.removePrefix(PREFIX))
            if (combined.size < NONCE_SIZE + TAG_SIZE) return null
            val nonce = combined.copyOfRange(0, NONCE_SIZE)
            val body = combined.copyOfRange(NONCE_SIZE, combined.size)
            val key = derivePresenceKey(relayEncryptionKey)
            val plain = RelayCrypto.crypt(false, key, nonce, aad(senderRelayDeviceId, kind), body)
            String(plain, Charsets.UTF_8)
        }.getOrNull()
    }
}

internal class RelayPresenceClient(
    private val endpoint: String,
    private val encryptionKey: String,
    private val deviceToken: String,
    private val localRelayDeviceId: String,
    private val presenceJsonFactory: () -> String,
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onPeerUpdate: (PeerPresenceState) -> Unit,
    private val onSignal: (String, String) -> Unit,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "HingeRelayPresence").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val seq = AtomicLong(System.currentTimeMillis())
    @Volatile private var socket: WebSocket? = null
    @Volatile private var connected = false
    @Volatile private var subscribedPeers: List<String> = emptyList()
    private var retrySeconds = 2L

    fun start(peers: List<String>) {
        subscribedPeers = peers.distinct().take(32)
        connect()
        scheduler.scheduleAtFixedRate({
            if (!closed.get() && connected) runCatching { socket?.send("ping") }
        }, 30, 30, TimeUnit.SECONDS)
    }

    fun updateSubscriptions(peers: List<String>) {
        subscribedPeers = peers.distinct().take(32)
        sendSubscribe()
    }

    fun publishPresence() {
        val ws = socket ?: return
        if (!connected) return
        runCatching {
            val sealed = RelayPresenceCrypto.seal(encryptionKey, localRelayDeviceId, "presence", presenceJsonFactory())
            val frame = JSONObject()
                .put("type", "presence")
                .put("seq", seq.incrementAndGet())
                .put("payload", sealed)
            ws.send(frame.toString())
        }
    }

    fun sendSignal(targetRelayDeviceId: String, payloadJson: String): Boolean {
        val ws = socket ?: return false
        if (!connected) return false
        return runCatching {
            val sealed = RelayPresenceCrypto.seal(encryptionKey, localRelayDeviceId, "signal", payloadJson)
            val frame = JSONObject()
                .put("type", "signal")
                .put("to", targetRelayDeviceId)
                .put("signalId", UUID.randomUUID().toString().replace("-", "").take(16))
                .put("payload", sealed)
            ws.send(frame.toString())
        }.getOrDefault(false)
    }

    private fun wsUrl(): String {
        val clean = relayEndpoint(endpoint).trimEnd('/')
        val scheme = if (clean.startsWith("https://", ignoreCase = true)) "wss://" else "ws://"
        val rest = clean.substringAfter("://")
        return "$scheme$rest/v1/presence"
    }

    private fun sendSubscribe() {
        val ws = socket ?: return
        if (!connected) return
        val arr = JSONArray()
        subscribedPeers.forEach { arr.put(it) }
        ws.send(JSONObject().put("type", "subscribe").put("peers", arr).toString())
    }

    private fun connect() {
        if (closed.get()) return
        val url = runCatching { wsUrl() }.getOrNull() ?: return
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $deviceToken")
            .header("X-Hinge-Relay-Device", localRelayDeviceId)
            .build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "Closed")
                    return
                }
                retrySeconds = 2L
                connected = true
                onConnectionChanged(true)
                sendSubscribe()
                publishPresence()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text == "pong") return
                handleFrame(text)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = handleDrop()
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = handleDrop()
        })
    }

    private fun handleDrop() {
        socket = null
        if (connected) {
            connected = false
            onConnectionChanged(false)
        }
        if (closed.get()) return
        val wait = retrySeconds
        retrySeconds = minOf(60L, retrySeconds * 2L)
        scheduler.schedule({ connect() }, wait, TimeUnit.SECONDS)
    }

    private fun handleFrame(text: String) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (json.optString("type")) {
            "snapshot" -> {
                val peers = json.optJSONObject("peers") ?: return
                val keys = peers.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    peers.optJSONObject(id)?.let { emitPeer(id, it) }
                }
            }
            "peer_update" -> {
                val id = json.optString("relayDeviceId")
                if (id.isNotBlank()) emitPeer(id, json)
            }
            "signal" -> {
                val from = json.optString("from")
                val payload = json.optString("payload")
                if (from.isNotBlank() && payload.isNotBlank()) {
                    RelayPresenceCrypto.tryOpen(encryptionKey, from, "signal", payload)?.let {
                        onSignal(from, it)
                    }
                }
            }
        }
    }

    private fun emitPeer(relayDeviceId: String, obj: JSONObject) {
        val online = obj.optBoolean("online", false)
        val lastSeen = if (obj.has("lastSeen") && !obj.isNull("lastSeen")) obj.optLong("lastSeen") else null
        val sealed = obj.optString("payload").takeIf { it.isNotBlank() && !obj.isNull("payload") }
        val decrypted = sealed?.let { RelayPresenceCrypto.tryOpen(encryptionKey, relayDeviceId, "presence", it) }
        onPeerUpdate(PeerPresenceState(relayDeviceId, online, lastSeen, decrypted))
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected = false
        runCatching { socket?.close(1000, "Closing") }
        socket = null
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
    }
}
