package com.hinge.office

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Delivers native-service connection state and protocol frames to Flutter. */
object HingeNativeConnectionEvents {
    private const val MAX_PENDING_EVENTS = 128
    private const val MAX_QUEUED_FRAME_BYTES = 64 * 1024
    private val lock = Any()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val pending = ArrayDeque<Map<String, Any?>>()
    private var sink: NativeEventSink? = null

    fun attach(nextSink: NativeEventSink?) {
        val queued: List<Map<String, Any?>>
        synchronized(lock) {
            sink = nextSink
            queued = pending.toList()
            pending.clear()
        }
        queued.forEach { post(nextSink, it) }
    }

    fun detach(expectedSink: NativeEventSink?) {
        synchronized(lock) {
            if (sink === expectedSink) sink = null
        }
    }

    fun isAttached(): Boolean = synchronized(lock) { sink != null }

    fun emit(event: Map<String, Any?>) {
        val current: NativeEventSink?
        synchronized(lock) {
            current = sink
            if (current == null) {
                val payload = event["payload"] as? ByteArray
                if (event["event"] == "frame" &&
                    payload != null &&
                    payload.size > MAX_QUEUED_FRAME_BYTES
                ) {
                    return
                }
                if (pending.size >= MAX_PENDING_EVENTS) pending.removeFirst()
                pending.addLast(event)
                return
            }
        }
        post(current, event)
    }

    fun emitActiveConnections(readIds: () -> List<String>) {
        mainHandler.post {
            // Read at delivery, so a delayed refresh cannot remove a newer connection.
            val current = synchronized(lock) { sink }
            current?.success(mapOf("event" to "active_connections", "connectionIds" to readIds()))
        }
    }

    private fun post(target: NativeEventSink?, event: Map<String, Any?>) {
        if (target == null) return
        mainHandler.post {
            try {
                target.success(event)
            } catch (_: Exception) {
                // Flutter may detach while an Activity is being recreated.
            }
        }
    }
}

private object HingeProtocol {
    const val headerSize = 52
    const val legacyMaxPayloadSize = 16 * 1024 * 1024
    const val maxPayloadSize = 32 * 1024 * 1024 + 28
    const val sessionInit = 0x0010
    const val sessionAck = 0x0011
    const val heartbeatPing = 0x0012
    const val heartbeatPong = 0x0013
    const val fileOffer = 0x0030
    const val fileAccept = 0x0031
    const val fileReject = 0x0032
    const val fileChunk = 0x0033
    const val fileComplete = 0x0034
    const val fileSaveResult = 0x0038
    const val toolCommand = 0x0080
    const val compressedControl = 0x0082
    const val compressionCapability = "control-compression-zlib-v1"
    const val streamingFileHashCapability = "streaming-file-hash-v1"
    const val fileSaveResultCapability = "file-save-result-v1"
    val magic = byteArrayOf(0x4f, 0x53, 0x50, 0x31)
}

private const val BULK_SOCKET_BUFFER_SIZE = 4 * 1024 * 1024

private val IMAGE_EXTENSIONS = setOf(
    ".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic", ".heif", ".bmp", ".tif", ".tiff",
)
private val VIDEO_EXTENSIONS = setOf(
    ".mp4", ".mov", ".mkv", ".avi", ".webm", ".3gp", ".m4v",
)

private const val FOREGROUND_HEARTBEAT_INTERVAL_MS = 5_000L
private const val BACKGROUND_HEARTBEAT_INTERVAL_MS = 20_000L
private const val FOREGROUND_CONNECTION_TIMEOUT_MS = 45_000L
private const val BACKGROUND_CONNECTION_SUSPEND_AFTER_MS = 180_000L
private const val FOREGROUND_RECOVERY_GRACE_MS = 15_000L
private const val FOREGROUND_RESUME_PROBE_MS = 5_000L
private const val INCOMING_TRANSFER_IDLE_MS = 30_000L
private const val FOREGROUND_RECOVERY_HEARTBEAT_INTERVAL_MS = 1_000L
private val LISTENER_RETRY_MS = longArrayOf(250L, 1_000L, 3_000L, 10_000L, 30_000L)
private val RECONNECT_BACKOFF_MS = longArrayOf(
    2_000L,
    5_000L,
    10_000L,
    30_000L,
    60_000L,
)

private data class NativeProtocolFrame(
    val version: Int,
    val type: Int,
    val messageId: ByteArray,
    val timestamp: Long,
    val sessionId: ByteArray,
    val payload: ByteArray,
)

private data class NativeIdentity(
    val deviceId: String,
    val name: String,
    val manufacturer: String,
    val model: String,
)

private data class NativePeer(
    val deviceId: String,
    val name: String,
    val manufacturer: String,
    val model: String,
    val platform: String,
    val capabilities: List<String>,
    val pairingRequired: Boolean,
    val maxPayloadSize: Int,
)

private data class NativePeerConfig(
    val deviceId: String,
    val address: String,
    val port: Int,
    val pairingRequired: Boolean,
)

private data class PendingTransferTask(
    val id: String,
    val path: String,
    val name: String,
    val mimeType: String,
    val targetDeviceId: String,
    val deleteAfter: Boolean,
    val taskFile: File,
    val deviceName: String,
    val batchId: String,
    val createdAt: Long,
) {
    val committingFile get() = File(taskFile.parentFile, "$id.confirming")
    fun event(kind: String, bytes: Long = 0L, total: Long = File(path).length()) = mapOf(
        "event" to kind, "taskId" to id, "transferId" to id, "batchId" to batchId,
        "name" to name, "targetDeviceId" to targetDeviceId, "deviceName" to deviceName,
        "localFilePath" to if (deleteAfter) "" else path,
        "bytesTransferred" to bytes, "totalBytes" to total,
    )
}

private data class TransferResponse(
    val accepted: Boolean,
    val offset: Long,
    val reason: String,
)

private data class NativeIncomingTransfer(
    val connectionId: String,
    val transferId: String,
    val fileName: String,
    val fileSize: Long,
    val expectedHash: String,
    val requireSaveResult: Boolean,
    val tempFile: File,
    val finalFile: File,
    val replace: FolderConflict?,
    val batchId: String,
    val output: java.io.FileOutputStream,
    var hash: MessageDigest?,
    var hashIsContiguous: Boolean,
    val startedAtMs: Long,
    val startOffset: Long,
    var bytesReceived: Long,
    var lastProgressAtMs: Long = 0L,
    var readElapsedNs: Long = 0L,
    var writeElapsedNs: Long = 0L,
    var hashElapsedNs: Long = 0L,
    var nextDiagnosticByte: Long = 16L * 1024 * 1024,
)

private data class NativeOutgoingChunk(
    val buffer: ByteArray,
    val count: Int,
    val offset: Long,
    val index: Int,
    val end: Boolean = false,
)

/**
 * Owns Android's long-lived TCP listener, sessions, heartbeats, reconnect
 * policy and durable outbound file tasks. Flutter talks to it through the
 * small bridge in session_manager.dart and remains a UI/feature consumer.
 */
class HingeNativeConnectionBroker(
    private val context: Context,
    private val onSessionActive: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val diagnostics = HingeDiagnostics.from(appContext)
    private val preferences = appContext.getSharedPreferences(
        "native_connection_service",
        Context.MODE_PRIVATE,
    )
    private val executor = Executors.newCachedThreadPool()
    // MethodChannel handlers run on Android's main thread. All frames coming
    // from Flutter must cross this ordered I/O executor before touching a
    // socket, otherwise OutputStream.write throws NetworkOnMainThreadException
    // and turns every successful handshake into an immediate disconnect.
    private val bridgeWriteExecutor = Executors.newSingleThreadExecutor()
    private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2)
    private val listenerLock = Any()
    // Serializes duplicate-session elections across TCP listener and connector threads.
    private val duplicateSessionLock = Any()
    private val started = AtomicBoolean(false)
    private val connections = ConcurrentHashMap<String, NativeConnection>()
    private val peerConfigs = ConcurrentHashMap<String, NativePeerConfig>()
    // Never put another device's code in preferences, a task, a discovery packet or a UI event.
    private val confirmedCodes = ConcurrentHashMap<String, String>()
    private val manualDisconnects = ConcurrentHashMap<String, Long>()
    private val reverseRequests = mutableMapOf<String, Long>()
    private val queuedTasks = ConcurrentHashMap<String, PendingTransferTask>()
    private val activeTasks = ConcurrentHashMap.newKeySet<String>()
    private val sendLock = Any()
    private val activeDestinations = mutableSetOf<String>()
    private val transferWaiters = ConcurrentHashMap<String, CompletableFuture<TransferResponse>>()
    private val taskRetryFutures = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val reconnectFutures = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val reconnectAttempts = ConcurrentHashMap<String, Int>()
    private val incomingTransfers = ConcurrentHashMap<String, NativeIncomingTransfer>()
    // Hash verification and atomic rename can outlive the last network chunk.
    private val finalizingReceipts = ConcurrentHashMap.newKeySet<String>()
    private val taskDirectory = File(appContext.filesDir, "hinge_transfer_queue")

    @Volatile
    private var listener: ServerSocket? = null
    private var listenerError: String? = null
    private var listenerEpoch = 0L
    private var listenerRetry: ScheduledFuture<*>? = null
    @Volatile
    private var identity: NativeIdentity? = null
    @Volatile
    private var localPairingCode = ""
    private var pairingGeneration = 0L
    @Volatile
    private var listenPort = 52831
    @Volatile
    private var physicalNetwork: Network? = null
    @Volatile
    private var physicalNetworkStateKnown = false
    @Volatile
    private var physicalNetworkAvailable = true
    @Volatile private var lowPowerStandby = false

    fun start() {
        if (!started.compareAndSet(false, true)) return
        identity = identity ?: readIdentity()
        localPairingCode = normalizeCode(
            preferences.getString("local_pairing_code", "") ?: "",
        )
        loadPeerConfigs()
        loadPendingTasks()
        ensureListener()
        diagnostics.log("connection_service_start", mapOf("port" to listenPort))
        scheduleHistoricalReconnects()
        dispatchPendingTasks()
    }

    fun configure(arguments: Map<*, *>?): Boolean {
        val current = identity ?: readIdentity()
        val configuredId = arguments?.get("deviceId")?.toString()?.trim().orEmpty()
        identity = NativeIdentity(
            deviceId = configuredId.ifEmpty { current?.deviceId.orEmpty() },
            name = arguments?.get("name")?.toString()?.trim()
                ?.ifEmpty { current?.name.orEmpty() }
                .orEmpty()
                .ifEmpty { "Android 设备" },
            manufacturer = arguments?.get("manufacturer")?.toString()
                ?.trim()
                .orEmpty()
                .ifEmpty { current?.manufacturer.orEmpty() },
            model = arguments?.get("model")?.toString()
                ?.trim()
                .orEmpty()
                .ifEmpty { current?.model.orEmpty() },
        )
        arguments?.get("localPairingCode")?.toString()?.let {
            updateLocalPairingCode(it)
        }
        (arguments?.get("listenPort") as? Number)?.toInt()?.takeIf { it > 0 }?.let {
            listenPort = it
        }
        // Activity recreation reattaches the UI to the same service. Only a
        // verified manual connection can lift a disconnect during its lifetime.
        start()
        // The service can be started before an identity or network is available.
        if (listener == null) ensureListener()
        emitSnapshot()
        diagnostics.log(
            "connection_service_configured",
            mapOf("identity" to identity?.deviceId, "port" to listenPort),
        )
        return listener != null
    }

    fun updateLocalPairingCode(value: String): Boolean {
        val code = normalizeCode(value)
        val previous = synchronized(manualDisconnects) {
            if (localPairingCode == code) return false
            localPairingCode = code
            confirmedCodes.clear()
            pairingGeneration++
            preferences.edit().putString("local_pairing_code", code).apply()
            connections.values.toList()
        }
        previous.forEach { it.close(manual = false, reason = "pairing_code_changed", reconnect = false) }
        diagnostics.log(
            "pairing_configuration_changed",
            mapOf("configured" to code.isNotEmpty()),
        )
        return true
    }

    fun hasActiveWork(): Boolean = activeTasks.isNotEmpty() ||
        incomingTransfers.values.any { connections[it.connectionId]?.isReady == true } ||
        finalizingReceipts.isNotEmpty() ||
        connections.values.any { !it.isClosed && it.state == "authenticating" }

    /** Idle background sessions keep their socket opportunistically, without heartbeats or power locks. */
    fun enterLowPowerStandby(reason: String = "idle_background") {
        if (lowPowerStandby) return
        lowPowerStandby = true
        diagnostics.log("low_power_standby_entered", mapOf("reason" to reason))
        connections.values.forEach { it.pauseForLowPowerStandby() }
        HingeNativeConnectionEvents.emit(
            mapOf("event" to "low_power_standby", "standby" to true, "reason" to reason),
        )
    }

    fun exitLowPowerStandby(reason: String = "wake") {
        if (!lowPowerStandby) return
        lowPowerStandby = false
        diagnostics.log("low_power_standby_exited", mapOf("reason" to reason))
        connections.values.forEach { it.resumeFromLowPowerStandby() }
        scheduleHistoricalReconnects(0L)
        dispatchPendingTasks()
        HingeNativeConnectionEvents.emit(
            mapOf("event" to "low_power_standby", "standby" to false, "reason" to reason),
        )
    }

    /**
     * Called by the CompanionDeviceService after a short Windows BLE wake
     * advertisement. This is deliberately a reconnect hint, not a new
     * transport: saved, authenticated LAN peers remain the source of truth.
     */
    fun requestWake(reason: String = "companion") {
        start()
        exitLowPowerStandby(reason)
        ensureListener()
        diagnostics.log("connection_wake_requested", mapOf("reason" to reason))
        if (reason == HingeCompanionManager.BLE_WAKE_REASON ||
            reason == HingeCompanionManager.BT_WAKE_REASON) {
            connections.values.forEach { connection ->
                val peerId = connection.peer?.deviceId
                if (peerId != null && !isManuallyDisconnected(peerId)) {
                    connection.probeOnForeground(renew = false)
                }
            }
        }
        scheduleHistoricalReconnects(0L)
        dispatchPendingTasks()
        emitSnapshot()
    }

    /**
     * The service reports the active physical LAN instead of binding the
     * entire Android process. New outbound sockets are explicitly bound to
     * this Network and existing sessions are rebuilt when the Network object
     * changes, which handles Wi-Fi roam and DHCP renewal without reviving a
     * stale socket.
     */
    fun onPhysicalNetworkAvailable(network: Network, forceRebuild: Boolean = false) {
        val previous = physicalNetwork
        physicalNetworkStateKnown = true
        physicalNetworkAvailable = true
        physicalNetwork = network
        if (previous == null || previous != network || forceRebuild) {
            diagnostics.log("lan_network_changed", mapOf("previous" to previous, "network" to network, "force" to forceRebuild))
            // Recreate the listener when the selected LAN changes.
            restartListener()
            // Cancel backoff timers so queued transfers resume immediately on the new link.
            taskRetryFutures.values.forEach { it.cancel(false) }
            taskRetryFutures.clear()
            connections.values.toList().forEach {
                it.close(false, "network_changed", reconnect = true)
            }
        }
        HingeNativeConnectionEvents.emit(
            mapOf("event" to "network_policy_changed", "reason" to "physical_network_available"),
        )
        scheduleHistoricalReconnects(150L)
        dispatchPendingTasks()
    }

    fun onPhysicalNetworkLost(network: Network?) {
        if (network != null && physicalNetwork != null && physicalNetwork != network) return
        physicalNetwork = null
        physicalNetworkStateKnown = true
        physicalNetworkAvailable = false
        diagnostics.log("lan_network_lost")
        restartListener()
        HingeNativeConnectionEvents.emit(
            mapOf("event" to "network_policy_changed", "reason" to "physical_network_lost"),
        )
        reconnectFutures.values.forEach { it.cancel(false) }
        reconnectFutures.clear()
        connections.values.toList().forEach {
            it.close(false, "network_lost", reconnect = true)
        }
    }

    private fun automaticCode(id: String, required: Boolean): String? =
        if (required) confirmedCodes[id.lowercase()] else "".takeIf { localPairingCode.isEmpty() }

    internal fun canAutoConnect(id: String, required: Boolean) =
        id.isNotBlank() && automaticCode(id, required) != null

    fun connect(
        connectionId: String,
        address: String,
        port: Int,
        remotePairingCode: String,
        remotePairingRequired: Boolean = false,
        reverseReply: Boolean = false,
        manualConnect: Boolean = false,
        expectedDeviceId: String = "",
    ): String {
        start()
        val cleanAddress = address.trim()
        if (cleanAddress.isEmpty()) throw IllegalArgumentException("连接地址为空")
        val code = if (manualConnect) normalizeCode(remotePairingCode)
            else automaticCode(expectedDeviceId, remotePairingRequired) ?: return connectionId
        val config = NativePeerConfig(
            deviceId = expectedDeviceId,
            address = cleanAddress,
            port = port.takeIf { it > 0 } ?: 52831,
            pairingRequired = remotePairingRequired || code.isNotEmpty(),
        )
        cancelReconnect(config)
        val connection = NativeConnection(
            connectionId = connectionId,
            address = config.address,
            port = config.port,
            isOutbound = true,
            remotePairingCode = code,
            manualConnect = manualConnect,
            reverseReply = reverseReply,
            expectedDeviceId = expectedDeviceId,
        )
        registerConnection(connection)
        executor.execute { connection.runOutbound() }
        diagnostics.log(
            "socket_connect_requested",
            mapOf("address" to cleanAddress, "port" to config.port),
        )
        return connectionId
    }

    fun isManuallyDisconnected(deviceId: String) = manualDisconnects.containsKey(deviceId.lowercase())

    fun disconnectDevice(deviceId: String) {
        if (deviceId.isBlank()) return
        synchronized(manualDisconnects) {
            manualDisconnects[deviceId.lowercase()] = SystemClock.elapsedRealtimeNanos()
        }
        peerConfigs.values.filter { sameDeviceId(it.deviceId, deviceId) }.forEach(::cancelReconnect)
        connections.values.filter { sameDeviceId(it.peer?.deviceId, deviceId) }.forEach {
            it.close(manual = true, reason = "manual_disconnect", reconnect = false)
        }
    }

    fun forgetDevice(deviceId: String) {
        if (deviceId.isBlank()) return
        val normalized = deviceId.lowercase()
        connections.values.filter {
            sameDeviceId(it.peer?.deviceId, deviceId) || sameDeviceId(it.expectedDeviceId, deviceId)
        }.forEach {
            it.close(manual = true, reason = "device_forgotten", reconnect = false)
        }
        val removedConfigs = peerConfigs.values.filter { sameDeviceId(it.deviceId, deviceId) }
        removedConfigs.forEach { config ->
            cancelReconnect(config)
            peerConfigs.remove(config.deviceId, config)
            reconnectAttempts.remove(config.deviceId)
        }
        if (removedConfigs.isNotEmpty()) savePeerConfigs()
        confirmedCodes.keys.filter { sameDeviceId(it, deviceId) }.forEach { confirmedCodes.remove(it) }
        synchronized(manualDisconnects) {
            manualDisconnects.remove(normalized)
            manualDisconnects.keys.filter { sameDeviceId(it, deviceId) }.forEach { manualDisconnects.remove(it) }
        }
        synchronized(reverseRequests) {
            reverseRequests.keys.filter { sameDeviceId(it, deviceId) }.forEach { reverseRequests.remove(it) }
        }
        diagnostics.log("device_forgotten", mapOf("device" to deviceId))
        emitSnapshot()
    }

    fun disconnect(connectionId: String, manual: Boolean) {
        val connection = connections[connectionId] ?: return
        val deviceId = connection.peer?.deviceId.orEmpty()
        if (manual && deviceId.isNotEmpty()) {
            synchronized(manualDisconnects) {
                manualDisconnects[deviceId.lowercase()] = SystemClock.elapsedRealtimeNanos()
            }
            peerConfigs[deviceId]?.let(::cancelReconnect)
        }
        diagnostics.log(
            "socket_disconnect_requested",
            mapOf("manual" to manual, "device" to deviceId.ifEmpty { "unknown" }),
        )
        // This is an explicit local disposal of one session (including an
        // automatic duplicate/lifecycle cleanup), not a transport failure.
        // Do not immediately create another reconnect attempt for the socket
        // that was intentionally discarded.
        connection.close(
            manual = manual,
            reason = if (manual) "manual_disconnect" else "local_cleanup",
            reconnect = false,
        )
    }

    fun sendFrame(connectionId: String, type: Int, payload: ByteArray) {
        val framePayload = payload.copyOf()
        try {
            bridgeWriteExecutor.execute {
                val connection = connections[connectionId]
                if (connection == null) {
                    diagnostics.log("socket_send_dropped", mapOf("reason" to "unknown_connection"))
                    return@execute
                }
                connection.sendFrame(type, framePayload)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            diagnostics.log("socket_send_dropped", mapOf("reason" to "service_stopping"))
        }
    }

    /** Queues a bulk chunk on the service I/O executor without a payload frame clone. */
    fun sendFileChunk(
        connectionId: String,
        transferId: ByteArray,
        chunkIndex: Int,
        offset: Long,
        data: ByteArray,
        count: Int,
    ) {
        try {
            bridgeWriteExecutor.execute {
                val connection = connections[connectionId]
                if (connection == null) {
                    diagnostics.log("socket_send_dropped", mapOf("reason" to "unknown_connection"))
                    return@execute
                }
                connection.sendFileChunk(transferId, chunkIndex, offset, data, count)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            diagnostics.log("socket_send_dropped", mapOf("reason" to "service_stopping"))
        }
    }

    fun enqueueFile(
        path: String,
        name: String,
        mimeType: String,
        targetDeviceId: String,
        deleteAfter: Boolean,
        deviceName: String = "",
        batchId: String = "",
    ): Map<String, Any> {
        if (targetDeviceId.isBlank()) return mapOf("accepted" to false, "connectionReady" to false)
        val source = File(path)
        if (!source.isFile || !source.canRead()) {
            diagnostics.log("transfer_enqueue_failed", mapOf("reason" to "source_unavailable"))
            return mapOf("accepted" to false, "connectionReady" to false)
        }
        val id = UUID.randomUUID().toString()
        val safeName = name.trim().ifEmpty { source.name.ifEmpty { "分享文件" } }
            .replace('/', '_')
            .replace('\\', '_')
        val taskFile = File(taskDirectory, "$id.json")
        val task = PendingTransferTask(
            id = id,
            path = source.absolutePath,
            name = safeName,
            mimeType = mimeType.trim().ifEmpty { "application/octet-stream" },
            targetDeviceId = targetDeviceId.trim(),
            deleteAfter = deleteAfter,
            taskFile = taskFile,
            deviceName = deviceName,
            batchId = batchId,
            createdAt = System.currentTimeMillis(),
        )
        try {
            taskDirectory.mkdirs()
            taskFile.writeText(
                JSONObject().apply {
                    put("id", task.id)
                    put("path", task.path)
                    put("name", task.name)
                    put("mimeType", task.mimeType)
                    put("targetDeviceId", task.targetDeviceId)
                    put("deleteAfter", task.deleteAfter)
                    put("createdAt", task.createdAt)
                    put("deviceName", deviceName)
                    put("batchId", batchId)
                }.toString(),
            )
            diagnostics.log(
                "transfer_queued",
                mapOf("task" to task.id, "bytes" to source.length()),
            )
            emitTransferReceipt(task.event("transfer_queued"))
            synchronized(sendLock) { queuedTasks[task.id] = task }
            val connectionReady = !lowPowerStandby && connections.values.any {
                it.isReady && sameDeviceId(it.peer?.deviceId.orEmpty(), task.targetDeviceId)
            }
            dispatchPendingTasks()
            return mapOf(
                "accepted" to true,
                "connectionReady" to connectionReady,
                "taskId" to task.id,
            )
        } catch (error: Exception) {
            diagnostics.log("transfer_enqueue_failed", mapOf("reason" to error.javaClass.simpleName))
            synchronized(sendLock) { queuedTasks.remove(task.id) }
            runCatching { taskFile.delete() }
            return mapOf("accepted" to false, "connectionReady" to false)
        }
    }

    fun readDiagnostics(): String {
        diagnostics.log(
            "feature_bridge_snapshot",
            mapOf(
                "sessionAttached" to HingeNativeConnectionEvents.isAttached(),
                "uiDiscovery" to DesktopDiscovery.packets.hasUi,
                "coreUdp" to (DesktopDiscovery.packets.socket?.isClosed == false),
                "coreTcp" to (listenerStatus()["listening"] == true),
                "committing" to finalizingReceipts.size,
                "smsAttached" to SmsRelayBridge.isAttached(),
                "readySessions" to connections.values.count { it.isReady },
            ),
        )
        val original = diagnostics.read()
        return "hinge_core armed=" + HingeStandby.armed + " idle=" + lowPowerStandby +
            " systemOptIn=" + HingeStandby.active + " lastSystemWake=" + HingeStandby.lastSystemWake +
            "\n" + original
    }

    fun listenerStatus(): Map<String, Any?> = synchronized(listenerLock) {
        mapOf("listening" to (listener != null), "error" to listenerError, "retrying" to (listenerRetry != null))
    }

    fun clearDiagnostics() = diagnostics.clear()

    fun emitCurrentSnapshotForFlutter() = emitSnapshot()

    fun revalidateForegroundSessions() {
        ensureListener()
        connections.values.forEach { it.probeOnForeground() }
        scheduleHistoricalReconnects(0L)
    }

    /** Called only by the passive UDP reader on IO. A datagram is never a trust decision.
     * Only advance a saved retry. Do not change the endpoint, wake other peers or probe a live session.
     */
    internal fun requestReverseConnection(localId: String, peerId: String, source: String) {
        val config = peerConfigs[peerId] ?: return
        fun eligible() = started.get() && sameDeviceId(identity?.deviceId, localId) &&
            config.deviceId == peerId && peerId.isNotBlank() && peerConfigs[peerId] === config &&
            source.isNotBlank() && source == config.address && !isManuallyDisconnected(peerId) &&
            (!physicalNetworkStateKnown || physicalNetworkAvailable) && !hasMatchingConnection(config)
        if (!eligible()) return
        // Windows sends the same request in several bursts. Bound both retries and disk lookups.
        val now = SystemClock.elapsedRealtime()
        synchronized(reverseRequests) {
            reverseRequests.entries.removeIf { now - it.value >= 8_000L }
            if (peerId in reverseRequests || reverseRequests.size >= 16) return
            reverseRequests[peerId] = now
        }
        // A saved route is not a trust decision. Recheck the committed trust store.
        val trusted = runCatching {
            val rows = JSONArray(File(appContext.filesDir, "trust_store.json").readText())
            (0 until rows.length()).any { i ->
                val row = rows.optJSONObject(i) ?: return@any false
                row.optString("trustState") == "trusted" && row.optString("deviceId") == peerId
            }
        }.getOrDefault(false)
        if (trusted && eligible()) scheduleReconnect(config, 0L, resetBackoff = true)
    }

    fun acceptsAdbWake(localId: String, peerId: String): Boolean =
        started.get() && identity?.deviceId == localId && peerConfigs.containsKey(peerId) &&
            !isManuallyDisconnected(peerId)

    fun recoverAdbPeer(peerId: String) {
        val config = peerConfigs[peerId] ?: return
        val session = connections.values.firstOrNull {
            !it.isClosed && it.isReady && it.peer?.deviceId == peerId
        }
        if (session == null) scheduleReconnect(config, 0L)
        else session.probeOnForeground(renew = false)
    }

    fun cancelQueuedTransfer(id: String): Boolean = cancelQueuedTransfers(setOf(id)) == 1

    fun cancelQueuedTransfers(ids: Set<String>): Int {
        // Once dispatch has claimed a file it is not cancellable as a waiting item.
        val removed = synchronized(sendLock) {
            ids.mapNotNull { id ->
                val task = queuedTasks[id] ?: return@mapNotNull null
                if (activeTasks.contains(id) || !task.taskFile.delete()) return@mapNotNull null
                queuedTasks.remove(id)
                taskRetryFutures.remove(id)?.cancel(false)
                task
            }
        }
        if (removed.isNotEmpty()) saveReceipts(appContext, removed.map { it.event("transfer_cancelled") })
        removed.filter { it.deleteAfter }.forEach { runCatching { File(it.path).delete() } }
        return removed.size
    }

    // Rebuild queue controls when the service survives an Activity, or when an interrupted upload
    // has returned to the waiting queue on process restart and its old receipt was already consumed.
    fun waitingTransferRows(): List<Map<String, Any?>> = synchronized(sendLock) {
        queuedTasks.values.filter { it.id !in activeTasks }.sortedBy { it.createdAt }
    }.map { it.event("transfer_queued") }

    fun pendingTransferReceipts(): List<Map<String, Any?>> = synchronized(transferReceiptLock) {
        val raw = preferences.getString(TRANSFER_RECEIPTS_KEY, "[]") ?: "[]"
        val receipts = runCatching { JSONArray(raw) }.getOrNull() ?: return@synchronized emptyList()
        (0 until receipts.length()).mapNotNull { index ->
            val item = receipts.optJSONObject(index) ?: return@mapNotNull null
            val receipt = LinkedHashMap<String, Any?>()
            val keys = item.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = item.opt(key)
                receipt[key] = if (value == JSONObject.NULL) null else value
            }
            receipt
        }
    }

    fun acknowledgeTransferReceipts(receiptIds: Set<String>) {
        if (receiptIds.isEmpty()) return
        synchronized(transferReceiptLock) {
            val raw = preferences.getString(TRANSFER_RECEIPTS_KEY, "[]") ?: "[]"
            val receipts = runCatching { JSONArray(raw) }.getOrNull() ?: JSONArray()
            val remaining = JSONArray()
            for (index in 0 until receipts.length()) {
                val item = receipts.optJSONObject(index) ?: continue
                if (item.optString("receiptId") !in receiptIds) remaining.put(item)
            }
            preferences.edit().putString(TRANSFER_RECEIPTS_KEY, remaining.toString()).commit()
        }
    }

    private fun emitTransferReceipt(event: Map<String, Any?>) = saveReceipt(appContext, event)

    /**
     * Returns transfer IDs still owned by this foreground service. The history
     * screen uses this to distinguish a live socket/queued send from a stale
     * persisted progress row after Flutter or the Activity is recreated.
     */
    fun activeTransferHistoryIds(): List<String> {
        val ids = mutableSetOf<String>()
        incomingTransfers.values.forEach { transfer ->
            if (connections[transfer.connectionId]?.isReady == true) {
                ids.add("lan-${transfer.transferId}")
            }
        }
        finalizingReceipts.forEach { ids.add("lan-$it") }
        queuedTasks.keys.forEach { ids.add("native-$it") }
        return ids.toList()
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        diagnostics.log("connection_service_stop")
        synchronized(listenerLock) {
            clearListenerRetryLocked()
            listener?.let { runCatching { it.close() } }
            listener = null
            listenerError = null
        }
        connections.values.toList().forEach { it.close(false) }
        connections.clear()
        transferWaiters.values.forEach { it.completeExceptionally(IllegalStateException("service_stopped")) }
        transferWaiters.clear()
        incomingTransfers.values.forEach { runCatching { it.output.close() } }
        incomingTransfers.clear()
        taskRetryFutures.values.forEach { it.cancel(false) }
        taskRetryFutures.clear()
        reconnectFutures.values.forEach { it.cancel(false) }
        reconnectFutures.clear()
        reconnectAttempts.clear()
        bridgeWriteExecutor.shutdownNow()
        executor.shutdownNow()
        scheduler.shutdownNow()
    }

    private fun clearListenerRetryLocked() {
        listenerEpoch++
        listenerRetry?.cancel(false)
        listenerRetry = null
    }

    private fun publishListenerStatus() {
        // A screen may be showing connection help while a rebind is in flight.
        if (HingeNativeConnectionEvents.isAttached()) {
            HingeNativeConnectionEvents.emit(mapOf("event" to "listener_changed"))
        }
    }

    // Called under listenerLock. Android may keep a port busy briefly after closing
    // a server with an outstanding accept(). Use the existing service scheduler.
    private fun listenerFailedLocked(error: Exception, attempt: Int) {
        listener = null
        listenerError = error.message ?: error.javaClass.simpleName
        diagnostics.log("tcp_listener_failed", mapOf(
            "port" to listenPort, "reason" to error.javaClass.simpleName, "attempt" to attempt,
        ))
        val delay = LISTENER_RETRY_MS.getOrNull(attempt)
        if (started.get() && delay != null && error is java.io.IOException) {
            val epoch = listenerEpoch
            listenerRetry = scheduler.schedule({
                synchronized(listenerLock) {
                    if (epoch == listenerEpoch && started.get()) {
                        listenerRetry = null
                        ensureListener(attempt + 1)
                    }
                }
            }, delay, TimeUnit.MILLISECONDS)
        }
        publishListenerStatus()
    }

    private fun ensureListener() = ensureListener(0)

    private fun ensureListener(attempt: Int) {
        synchronized(listenerLock) {
            if (listener != null || !started.get()) return
            clearListenerRetryLocked()
            var candidate: ServerSocket? = null
            try {
                val server = ServerSocket()
                candidate = server
                server.reuseAddress = true
                // TCP negotiates the receive window before accept() returns.
                runCatching { server.receiveBufferSize = BULK_SOCKET_BUFFER_SIZE }
                server.bind(InetSocketAddress("0.0.0.0", listenPort))
                listener = server
                listenerError = null
                executor.execute { acceptConnections(server) }
                diagnostics.log("tcp_listener_started", mapOf("port" to listenPort))
                publishListenerStatus()
            } catch (error: Exception) {
                runCatching { candidate?.close() }
                listenerFailedLocked(error, attempt)
            }
        }
    }

    private fun acceptConnections(server: ServerSocket) {
        while (started.get() && listener === server) {
            val socket = try {
                server.accept()
            } catch (error: Exception) {
                synchronized(listenerLock) {
                    // Closing a retired socket must never invalidate its replacement.
                    if (started.get() && listener === server) {
                        runCatching { server.close() }
                        diagnostics.log("tcp_accept_error", mapOf("reason" to error.javaClass.simpleName))
                        listenerFailedLocked(error, 0)
                    }
                }
                return
            }
            synchronized(listenerLock) {
                if (!started.get() || listener !== server) {
                    runCatching { socket.close() }
                    return
                }
                tuneSocket(socket)
                registerConnection(NativeConnection(
                    connectionId = "native-${UUID.randomUUID()}",
                    acceptedSocket = socket,
                    address = socket.inetAddress.hostAddress.orEmpty(),
                    // socket.port is the peer's ephemeral source port.
                    port = listenPort,
                    isOutbound = false,
                    remotePairingCode = "",
                ))
            }
        }
    }

    private fun restartListener() {
        synchronized(listenerLock) {
            clearListenerRetryLocked()
            val previous = listener
            listener = null
            runCatching { previous?.close() }
            ensureListener()
        }
    }

    private fun tuneSocket(socket: Socket) {
        runCatching { socket.tcpNoDelay = true }
        runCatching { socket.keepAlive = true }
        runCatching { socket.sendBufferSize = BULK_SOCKET_BUFFER_SIZE }
        runCatching { socket.receiveBufferSize = BULK_SOCKET_BUFFER_SIZE }
    }

    private fun registerConnection(connection: NativeConnection) {
        synchronized(manualDisconnects) {
            connection.requiredPairingCode = localPairingCode
            connection.registeredPairingGeneration = pairingGeneration
            connections[connection.connectionId] = connection
        }
        HingeNativeConnectionEvents.emit(
            mapOf(
                "event" to "connection_created",
                "connectionId" to connection.connectionId,
                "isOutbound" to connection.isOutbound,
                "remoteAddress" to connection.address,
            ),
        )
        connection.emitState("connecting")
        executor.execute {
            if (!connection.isOutbound) connection.runAccepted() else Unit
        }
    }

    private fun rememberReadyPeer(connection: NativeConnection) {
        val peer = connection.peer ?: return
        val key = peer.deviceId.lowercase()
        if (connection.targetConfirmed) confirmedCodes[key] = connection.remotePairingCode
        else if (!peer.pairingRequired) confirmedCodes.remove(key)
        val route = NativePeerConfig(peer.deviceId, connection.address, connection.port, peer.pairingRequired)
        if (peerConfigs.put(peer.deviceId, route) != route) savePeerConfigs()
        cancelReconnect(route)
    }

    private fun onConnectionReady(connection: NativeConnection) {
        val deviceId = connection.peer?.deviceId.orEmpty()
        if (deviceId.isNotEmpty()) {
            // Do not resolve duplicates while this connection is still only
            // authenticating. Doing so could close the newly clicked session
            // merely because an older socket happened to be ready first.
            removeDuplicateConnections(connection, deviceId)
            if (connection.isReady && !connection.isClosed) rememberReadyPeer(connection)
        }
        if (connection.isClosed) return
        HingeStandby.record(appContext, "lastReady")
        connection.resumeFromLowPowerStandby()
        onSessionActive()
        diagnostics.log(
            "socket_connected",
            mapOf<String, Any?>("device" to (deviceId.ifEmpty { "unknown" })),
        )
        if (deviceId.isNotEmpty()) {
            synchronized(sendLock) {
                queuedTasks.values
                    .filter { sameDeviceId(it.targetDeviceId, deviceId) }
                    .forEach { task -> taskRetryFutures.remove(task.id)?.cancel(false) }
            }
        }
        dispatchPendingTasks()
    }

    private fun onDisconnected(connection: NativeConnection) {
        connections.remove(connection.connectionId)
        val deviceId = connection.peer?.deviceId.orEmpty().ifBlank { connection.expectedDeviceId }
        transferWaiters.entries
            .filter { it.key.startsWith("${connection.connectionId}:") }
            .forEach { (_, waiter) ->
                waiter.completeExceptionally(IllegalStateException("connection_lost"))
            }
        diagnostics.log(
            "socket_disconnected",
            mapOf("device" to deviceId.ifEmpty { "unknown" }),
        )
        val manuallySuppressed = isManuallyDisconnected(deviceId)
        if (!started.get() || manuallySuppressed || connection.reconnectSuppressed) {
            return
        }
        // The closed socket may only be the loser in a duplicate handshake.
        // Do not schedule a new reconnect while another ready session to the
        // same Windows device is healthy: that creates an endless socket storm.
        if (deviceId.isNotBlank() && connections.values.any {
            it.isReady && sameDeviceId(it.peer?.deviceId, deviceId)
        }) return
        val config = peerConfigs[deviceId]
        // A fresh UI request can probe several historical addresses. Do not
        // turn a failed anonymous probe into its own endless reconnect loop;
        // only an endpoint already associated with a real device is eligible
        // for service-owned historical recovery.
        if (config != null && config.deviceId.isNotEmpty()) {
            val fastRecover = !lowPowerStandby && connection.lastCloseReason in setOf(
                "foreground_probe_timeout",
                "heartbeat_timeout",
            )
            if (fastRecover) scheduleReconnect(config, 0L, resetBackoff = true)
            else scheduleReconnect(config)
        }
    }

    private fun removeDuplicateConnections(
        identified: NativeConnection,
        remoteDeviceId: String,
    ) {
        if (!identified.isReady) return
        val losers = synchronized(duplicateSessionLock) {
            val ready = connections.values.filter {
                it.isReady && sameDeviceId(it.peer?.deviceId, remoteDeviceId)
            }
            if (ready.size <= 1) return@synchronized emptyList<NativeConnection>()
            val local = identity?.deviceId.orEmpty()
            val preferOutbound = local.compareTo(remoteDeviceId) < 0
            // Every racing callback must choose the SAME winner. Previously
            // each used "identified" as first/fallback and could close the
            // other's session, leaving no connection at all.
            // A foreground probe deliberately suspends an old socket. A new
            // authenticated, connected socket is healthier than that stale
            // session even if the old one had the preferred direction. The
            // previous ordering discarded the fresh connection, then timed out
            // the old one and interrupted queued file transfers.
            val responsive = ready.filter { it.state == "connected" }
            val candidates = responsive.ifEmpty { ready }
            val newestCreatedAt = candidates.maxOf { it.createdAt }
            val fresh = candidates.filter { newestCreatedAt - it.createdAt <= 3_000_000_000L }.ifEmpty { candidates }
            val canonical = fresh.filter { it.isOutbound == preferOutbound }
            // Keep an established preferred-direction session within the fresh
            // cohort; when a newer socket (>3s later, e.g. after 2.4G -> 5G Wi-Fi
            // switch) arrives, discard the stale older zombie immediately.
            val keep = if (canonical.isNotEmpty()) {
                canonical.minWithOrNull(compareBy<NativeConnection>(
                    { it.createdAt }, { it.connectionId },
                ))
            } else {
                fresh.maxWithOrNull(compareBy<NativeConnection>(
                    { it.createdAt }, { it.connectionId },
                ))
            } ?: return@synchronized emptyList<NativeConnection>()
            ready.filter { it !== keep }.also { discarded ->
                discarded.forEach { connections.remove(it.connectionId, it) }
            }
        }
        losers.forEach {
            diagnostics.log("duplicate_socket_closed", mapOf("device" to remoteDeviceId))
            it.close(false, "duplicate_socket", reconnect = false)
        }
    }

    internal fun restoreNormalRetries() {
        // Only replace unusually long waits. Do not start new work or disturb fast retries.
        for ((key, timer) in reconnectFutures.entries) {
            val peer = peerConfigs[key] ?: continue
            if (timer.getDelay(TimeUnit.MILLISECONDS) > RECONNECT_BACKOFF_MS.last() &&
                timer.cancel(false) && reconnectFutures.remove(key, timer)) {
                scheduleReconnect(peer, RECONNECT_BACKOFF_MS.last())
            }
        }
    }

    private fun scheduleHistoricalReconnects(delayMs: Long = 1500L) {
        peerConfigs.values
            .filter { it.deviceId.isNotEmpty() }
            .distinctBy { reconnectKey(it) }
            .forEach { scheduleReconnect(it, delayMs, resetBackoff = true) }
    }

    private fun scheduleReconnect(
        config: NativePeerConfig,
        delayMs: Long? = null,
        resetBackoff: Boolean = false,
    ) {
        val key = reconnectKey(config)
        if (resetBackoff) {
            reconnectAttempts.remove(key)
            reconnectFutures.remove(key)?.cancel(false)
        }
        if (!started.get() || !canAutoConnect(config.deviceId, config.pairingRequired) ||
            isManuallyDisconnected(config.deviceId) ||
            (physicalNetworkStateKnown && !physicalNetworkAvailable)
        ) {
            return
        }
        if (hasMatchingConnection(config)) {
            return
        }
        val pending = reconnectFutures[key]
        if (pending != null && !pending.isDone && !pending.isCancelled) return
        val attempt = reconnectAttempts.merge(key, 1) { current, _ -> current + 1 } ?: 1
        val normal = RECONNECT_BACKOFF_MS[(attempt - 1).coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)]
        val effectiveDelayMs = delayMs ?: if (lowPowerStandby && attempt >= 5 && HingeStandby.armed) {
            standbyDelay(normal, attempt, lowPowerStandby, hasActiveWork(), queuedTasks.isNotEmpty(),
                HingeStandby.canEase(appContext, config.deviceId))
        } else normal
        diagnostics.log(
            "reconnect_scheduled",
            mapOf(
                "device" to config.deviceId.ifEmpty { "unknown" },
                "delayMs" to effectiveDelayMs,
                "attempt" to attempt,
            ),
        )
        val future = scheduler.schedule({
            reconnectFutures.remove(key)
            if (!started.get() ||
                isManuallyDisconnected(config.deviceId) ||
                hasMatchingConnection(config) ||
                (physicalNetworkStateKnown && !physicalNetworkAvailable)
            ) return@schedule
            if (peerConfigs[config.deviceId] !== config) return@schedule
            val code = automaticCode(config.deviceId, config.pairingRequired) ?: return@schedule
            val id = "native-${UUID.randomUUID()}"
            val connection = NativeConnection(
                connectionId = id,
                address = config.address,
                port = config.port,
                isOutbound = true,
                remotePairingCode = code,
                expectedDeviceId = config.deviceId,
            )
            registerConnection(connection)
            executor.execute { connection.runOutbound() }
            diagnostics.log(
                "reconnect_attempt",
                mapOf(
                    "device" to config.deviceId.ifEmpty { "unknown" },
                    "attempt" to attempt,
                ),
            )
        }, effectiveDelayMs, TimeUnit.MILLISECONDS)
        reconnectFutures[key] = future
        // A switch-off or lost binding can race this worker after it reads the policy but
        // before its timer is visible to restoreNormalRetries(). Recheck only extended waits.
        if (delayMs == null && effectiveDelayMs > normal &&
            (!lowPowerStandby || !HingeStandby.canEase(appContext, config.deviceId))
        ) restoreNormalRetries()
    }

    private fun reconnectKey(config: NativePeerConfig): String =
        config.deviceId.ifEmpty { "${config.address}:${config.port}" }

    private fun hasMatchingConnection(config: NativePeerConfig): Boolean =
        connections.values.any { connection ->
            !connection.isClosed &&
                connection.state != "disconnected" &&
                (
                    (config.deviceId.isNotEmpty() &&
                        connection.peer?.deviceId == config.deviceId) ||
                        connection.address == config.address
                )
        }

    private fun cancelReconnect(config: NativePeerConfig) {
        val key = reconnectKey(config)
        reconnectFutures.remove(key)?.cancel(false)
        reconnectAttempts.remove(key)
    }

    private fun onFrame(connection: NativeConnection, frame: NativeProtocolFrame) {
        if (frame.type == HingeProtocol.toolCommand && frame.payload.size <= 4096) {
            val command = runCatching {
                JSONObject(String(frame.payload, Charsets.UTF_8)).optString("command")
            }.getOrNull()
            when (command) {
                "browseFilesPage", "photoAlbums", "photosPage", "deviceInfo" -> diagnostics.log(
                    "workspace_query_received",
                    mapOf("command" to command, "bridgeAttached" to HingeNativeConnectionEvents.isAttached()),
                )
            }
        }
        if (frame.type == HingeProtocol.fileSaveResult) {
            val result = runCatching { JSONObject(String(frame.payload, Charsets.UTF_8)) }.getOrNull() ?: return
            val id = result.optString("transferId")
            // Never let an accept, a different socket or a malformed result satisfy a save waiter.
            val saved = result.opt("success") as? Boolean ?: return
            val waiter = transferWaiters["${connection.connectionId}:save:$id"]
                ?: if (!saved) transferWaiters["${connection.connectionId}:write:$id"] else null
            waiter?.complete(TransferResponse(saved, 0L, result.optString("error")))
            return
        }
        if (frame.type == HingeProtocol.fileAccept || frame.type == HingeProtocol.fileReject) {
            val transferId = jsonTransferId(frame.payload)
            if (transferId != null) {
                val waiter = transferWaiters["${connection.connectionId}:$transferId"]
                if (waiter != null) {
                    val json = runCatching { JSONObject(String(frame.payload, Charsets.UTF_8)) }.getOrNull()
                    waiter.complete(
                        TransferResponse(
                            accepted = frame.type == HingeProtocol.fileAccept &&
                                (json?.optBoolean("accepted", true) ?: true),
                            offset = json?.optLong("offset", 0L) ?: 0L,
                            reason = json?.optString("reason", "") ?: "",
                        ),
                    )
                    return
                }
            }
        }
        // Keep bulk file bytes in the native service even while Flutter is
        // attached. Flutter receives compact lifecycle/progress events only.
        when (frame.type) {
            HingeProtocol.fileOffer -> if (handleIncomingOffer(connection, frame.payload)) return
            HingeProtocol.fileChunk -> if (handleIncomingChunk(connection, frame.payload)) return
            HingeProtocol.fileComplete -> if (handleIncomingComplete(connection, frame.payload)) return
        }
        HingeNativeConnectionEvents.emit(
            mapOf(
                "event" to "frame",
                "connectionId" to connection.connectionId,
                "version" to frame.version,
                "type" to frame.type,
                "messageId" to frame.messageId,
                "timestamp" to frame.timestamp,
                "sessionId" to frame.sessionId,
                "payload" to frame.payload,
            ),
        )
    }

    /** The service receives files directly and keeps bulk bytes off EventChannel. */
    private fun handleIncomingOffer(
        connection: NativeConnection,
        payload: ByteArray,
    ): Boolean {
        val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return false
        val transferId = json.optString("transferId").trim()
        val fileName = PhoneSources.safeName(json.optString("fileName", "接收文件"), 0)
            .replace('/', '_')
            .replace('\\', '_')
            .ifEmpty { "接收文件" }
        if (runCatching { UUID.fromString(transferId).toString().equals(transferId, true) }.getOrDefault(false).not()) return false
        val size = json.optLong("fileSize", -1L)
        if (size < 0L || incomingTransfers.containsKey(transferId) || finalizingReceipts.contains(transferId)) {
            connection.sendJson(HingeProtocol.fileReject, JSONObject().put("transferId", transferId)
                .put("reason", if (size < 0L) "文件大小无效" else "此文件正在接收"))
            return true
        }
        val mimeType = json.optString("mimeType")
        val directory = resolveIncomingDirectory(
            destinationPath = json.optString("destinationPath"),
            mimeType = mimeType,
            fileName = fileName,
        ) ?: run {
            connection.sendJson(
                HingeProtocol.fileReject,
                JSONObject().apply {
                    put("transferId", transferId)
                    put("reason", "目标保存目录无效")
                },
            )
            return true
        }
        return try {
            directory.mkdirs()
            val finalFile = File(directory, fileName)
            val explicit = json.optString("destinationPath").isNotBlank() && json.optBoolean("requireSaveResult")
            val previous = connection.folderConflict
            connection.folderConflict = null
            if (explicit && json.optBoolean("askIfExists") && finalFile.isFile && finalFile.canonicalFile == finalFile.absoluteFile) {
                val conflict = FolderConflict(finalFile)
                connection.folderConflict = conflict
                connection.sendJson(HingeProtocol.fileReject, JSONObject().apply {
                    put("transferId", transferId)
                    put("reason", "目标文件夹已有同名文件")
                    put("conflictToken", conflict.token)
                })
                return true
            }
            val replace = previous?.takeIf { explicit && it.matches(finalFile, json.optString("replaceToken")) }
            val batchId = json.optString("batchId").takeIf { it.length == 36 && runCatching { UUID.fromString(it) }.isSuccess }.orEmpty()
            val tempFile = File(directory, ".hinge-$transferId.part")
            var existing = if (tempFile.isFile) tempFile.length() else 0L
            if (existing > size) {
                tempFile.delete()
                existing = 0L
            }
            val transfer = NativeIncomingTransfer(
                connectionId = connection.connectionId,
                transferId = transferId,
                fileName = fileName,
                fileSize = size,
                expectedHash = json.optString("sha256"),
                requireSaveResult = json.optBoolean("requireSaveResult"),
                tempFile = tempFile,
                finalFile = finalFile,
                replace = replace,
                batchId = batchId,
                output = java.io.FileOutputStream(tempFile, true),
                hash = if (existing == 0L) {
                    MessageDigest.getInstance("SHA-256")
                } else {
                    null
                },
                hashIsContiguous = true,
                startedAtMs = SystemClock.elapsedRealtime(),
                startOffset = existing,
                bytesReceived = existing,
            )
            if (incomingTransfers.putIfAbsent(transferId, transfer) != null) {
                runCatching { transfer.output.close() }
                connection.sendJson(HingeProtocol.fileReject,
                    JSONObject().put("transferId", transferId).put("reason", "此文件正在接收"))
                return true
            }
            connection.noteIncomingTransferProgress()
            connection.sendJson(
                HingeProtocol.fileAccept,
                JSONObject().apply {
                    put("transferId", transferId)
                    put("accepted", true)
                    put("offset", existing)
                },
            )
            diagnostics.log(
                "incoming_transfer_accepted",
                mapOf("task" to transferId, "bytes" to size, "offset" to existing),
            )
            HingeNativeConnectionEvents.emit(
                mapOf(
                    "event" to "file_transfer_started",
                    "deviceId" to connection.peer?.deviceId.orEmpty(),
                    "deviceName" to connection.peer?.name.orEmpty(),
                    "batchId" to batchId,
                    "connectionId" to connection.connectionId,
                    "transferId" to transferId,
                    "name" to fileName,
                    "bytesTransferred" to existing,
                    "totalBytes" to size,
                ),
            )
            runCatching {
                HingeFileTransferNotifier.showProgress(
                    appContext,
                    finalFile.absolutePath.hashCode(),
                    fileName,
                    existing,
                    size,
                )
            }
            true
        } catch (error: Exception) {
            connection.sendJson(
                HingeProtocol.fileReject,
                JSONObject().apply {
                    put("transferId", transferId)
                    put("reason", "保存目录不可用")
                },
            )
            diagnostics.log("incoming_transfer_rejected", mapOf("reason" to error.javaClass.simpleName))
            true
        }
    }

    private fun handleIncomingChunk(
        connection: NativeConnection,
        payload: ByteArray,
    ): Boolean {
        if (payload.size < 28) return false
        val transferId = uuidString(payload.copyOfRange(0, 16))
        val transfer = incomingTransfers[transferId] ?: return false
        if (transfer.connectionId != connection.connectionId) return false
        return try {
            val chunkOffset = ByteBuffer.wrap(payload, 20, 8)
                .order(ByteOrder.BIG_ENDIAN)
                .long
            // OutputStream is opened for append. Never append duplicate or out-of-order bytes.
            check(chunkOffset == transfer.bytesReceived && chunkOffset <= transfer.fileSize - (payload.size - 28L))
            val writeStarted = SystemClock.elapsedRealtimeNanos()
            transfer.output.write(payload, 28, payload.size - 28)
            transfer.writeElapsedNs += SystemClock.elapsedRealtimeNanos() - writeStarted
            val hashStarted = SystemClock.elapsedRealtimeNanos()
            if (transfer.hash != null && transfer.hashIsContiguous) {
                transfer.hash?.update(payload, 28, payload.size - 28)
            }
            transfer.hashElapsedNs += SystemClock.elapsedRealtimeNanos() - hashStarted
            transfer.bytesReceived += payload.size - 28L
            if (transfer.bytesReceived >= transfer.nextDiagnosticByte) {
                logIncomingTransferTiming(transfer, "in_progress")
                transfer.nextDiagnosticByte = transfer.bytesReceived + 16L * 1024 * 1024
            }
            reportIncomingProgress(transfer, transfer.bytesReceived)
            true
        } catch (error: Exception) {
            diagnostics.log("incoming_transfer_write_failed", mapOf("reason" to error.javaClass.simpleName))
            runCatching { transfer.output.close() }
            if (incomingTransfers.remove(transferId, transfer)) {
                runCatching { transfer.tempFile.delete() }
                emitIncomingTransferFailed(connection, transfer, "文件写入失败")
            }
            true
        }
    }

    private fun reportIncomingProgress(transfer: NativeIncomingTransfer, bytes: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - transfer.lastProgressAtMs < 100L && bytes < transfer.fileSize) return
        transfer.lastProgressAtMs = now
        runCatching {
            HingeFileTransferNotifier.showProgress(appContext, transfer.finalFile.absolutePath.hashCode(),
                transfer.fileName, bytes, transfer.fileSize)
        }
        HingeNativeConnectionEvents.emit(
            mapOf(
                "event" to "file_transfer_progress",
                "connectionId" to transfer.connectionId,
                "transferId" to transfer.transferId,
                "name" to transfer.fileName,
                "bytesTransferred" to bytes,
                "totalBytes" to transfer.fileSize,
            ),
        )
    }

    private fun handleIncomingComplete(
        connection: NativeConnection,
        payload: ByteArray,
    ): Boolean {
        val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return false
        val transferId = json.optString("transferId").trim()
        val transfer = incomingTransfers[transferId] ?: return false
        if (transfer.connectionId != connection.connectionId || !finalizingReceipts.add(transferId)) return false
        return try {
            if (!incomingTransfers.remove(transferId, transfer)) return false
            transfer.output.flush()
            transfer.output.close()
            if (!json.optBoolean("success", true) || transfer.bytesReceived != transfer.fileSize || transfer.tempFile.length() != transfer.fileSize) {
                transfer.tempFile.delete()
                logIncomingTransferTiming(transfer, "incomplete")
                emitIncomingTransferFailed(connection, transfer, "收到的文件大小不完整")
                return true
            }
            val expected = json.optString("sha256").ifEmpty { transfer.expectedHash }
            val actual = if (transfer.hash != null && transfer.hashIsContiguous) {
                transfer.hash!!.digest().joinToString("") { "%02x".format(it) }
            } else {
                sha256(transfer.tempFile)
            }
            if (expected.isNotEmpty() && !expected.equals(actual, ignoreCase = true)) {
                transfer.tempFile.delete()
                diagnostics.log("incoming_transfer_hash_failed", mapOf("task" to transferId))
                logIncomingTransferTiming(transfer, "hash_failed")
                emitIncomingTransferFailed(connection, transfer, "文件校验失败")
                return true
            }
            val saved = if (expected.isNotEmpty() &&
                transfer.replace?.replaceIfUnchanged(transfer.tempFile, transfer.finalFile) == true
            ) transfer.finalFile
            else PhoneWire.publish(transfer.tempFile, checkNotNull(transfer.finalFile.parentFile), transfer.fileName)
            runCatching { HingeStandby.saved(appContext, connection.peer?.deviceId.orEmpty()) }
            runCatching { sendIncomingSaveResult(connection, transfer) }
            appContext.indexReceivedFile(saved)
            runCatching { HingeFileTransferNotifier.cancelProgress(appContext, transfer.finalFile.absolutePath.hashCode()) }
            logIncomingTransferTiming(transfer, "completed")
            diagnostics.log(
                "incoming_transfer_completed",
                mapOf(
                    "task" to transferId,
                    "bytes" to transfer.bytesReceived,
                    "elapsedMs" to (SystemClock.elapsedRealtime() - transfer.startedAtMs),
                    "bytesPerSecond" to bytesPerSecond(
                        transfer.bytesReceived,
                        SystemClock.elapsedRealtime() - transfer.startedAtMs,
                    ),
                ),
            )
            val receivedEvent = mapOf(
                    "event" to "file_received",
                    "batchId" to transfer.batchId,
                    "connectionId" to connection.connectionId,
                    "deviceId" to connection.peer?.deviceId.orEmpty(),
                    "deviceName" to connection.peer?.name.orEmpty(),
                    "path" to saved.absolutePath,
                    "name" to saved.name,
                    "transferId" to transfer.transferId,
                    "bytesTransferred" to transfer.fileSize,
                    "totalBytes" to transfer.fileSize,
                )
            runCatching { emitTransferReceipt(receivedEvent) }
            runCatching {
                HingeFileTransferNotifier.show(
                    appContext,
                    saved.absolutePath,
                )
            }
            true
        } catch (error: Exception) {
            runCatching { transfer.output.close() }
            runCatching { transfer.tempFile.delete() }
            diagnostics.log("incoming_transfer_complete_failed", mapOf("reason" to error.javaClass.simpleName))
            emitIncomingTransferFailed(connection, transfer, "文件保存失败")
            true
        } finally {
            finalizingReceipts.remove(transferId)
        }
    }

    private fun emitIncomingTransferFailed(
        connection: NativeConnection,
        transfer: NativeIncomingTransfer,
        reason: String,
    ) {
        sendIncomingSaveResult(connection, transfer, reason)
        runCatching {
            HingeFileTransferNotifier.cancelProgress(appContext, transfer.finalFile.absolutePath.hashCode())
        }
        emitTransferReceipt(
            mapOf(
                "event" to "file_transfer_failed",
                "batchId" to transfer.batchId,
                "connectionId" to connection.connectionId,
                "deviceId" to connection.peer?.deviceId.orEmpty(),
                "deviceName" to connection.peer?.name.orEmpty(),
                "transferId" to transfer.transferId,
                "name" to transfer.fileName,
                "bytesTransferred" to transfer.bytesReceived,
                "totalBytes" to transfer.fileSize,
                "error" to reason,
            ),
        )
    }

    private fun sendIncomingSaveResult(
        connection: NativeConnection,
        transfer: NativeIncomingTransfer,
        error: String? = null,
    ) {
        if (!transfer.requireSaveResult) return
        connection.sendJson(HingeProtocol.fileSaveResult, JSONObject().apply {
            put("transferId", transfer.transferId)
            put("success", error == null)
            if (error != null) put("error", error)
        })
    }

    private fun logIncomingTransferTiming(
        transfer: NativeIncomingTransfer,
        state: String,
    ) {
        val elapsedMs = (SystemClock.elapsedRealtime() - transfer.startedAtMs)
            .coerceAtLeast(1L)
        diagnostics.log(
            "incoming_transfer_timing",
            mapOf(
                "task" to transfer.transferId,
                "state" to state,
                "bytes" to transfer.bytesReceived,
                "offset" to transfer.startOffset,
                "totalBytes" to transfer.fileSize,
                "elapsedMs" to elapsedMs,
                "readMs" to transfer.readElapsedNs / 1_000_000L,
                "writeMs" to transfer.writeElapsedNs / 1_000_000L,
                "hashMs" to transfer.hashElapsedNs / 1_000_000L,
                "bytesPerSecond" to bytesPerSecond(
                    transfer.bytesReceived - transfer.startOffset,
                    elapsedMs,
                ),
            ),
        )
    }

    private fun resolveIncomingDirectory(
        destinationPath: String,
        mimeType: String,
        fileName: String,
    ): File? {
        val raw = destinationPath.trim()
        if (raw.isEmpty()) return receiveDirectory(mimeType, fileName)

        var normalized = raw.replace('\\', '/').trim().trimStart('/')
        val sharedRootPrefix = "storage/emulated/0/"
        if (normalized.startsWith(sharedRootPrefix, ignoreCase = true)) {
            normalized = normalized.substring(sharedRootPrefix.length)
        }
        val segments = normalized.split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (
            segments.isEmpty() ||
            segments.any { it == "." || it == ".." || ':' in it || '\u0000' in it }
        ) {
            return null
        }

        return File(Environment.getExternalStorageDirectory(), segments.joinToString("/"))
    }

    internal fun receiveDirectory(mimeType: String, fileName: String): File =
        receiveDirectory(appContext, mimeType, fileName)

    private fun uuidString(bytes: ByteArray): String {
        if (bytes.size != 16) return ""
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    // Reserve at most one sender per computer. Each reserves several MiB for
    // read-ahead. Cancellation and dispatch must claim the same queue entry.
    private fun dispatchPendingTasks(): Unit = synchronized(sendLock) {
        if (!started.get() || lowPowerStandby || queuedTasks.isEmpty()) return@synchronized
        queuedTasks.values.sortedBy { it.createdAt }.forEach { task ->
            val destination = task.targetDeviceId.lowercase()
            if (destination in activeDestinations || taskRetryFutures.containsKey(task.id)) return@forEach
            val connection = connections.values.firstOrNull {
                it.isReady && sameDeviceId(it.peer?.deviceId.orEmpty(), task.targetDeviceId)
            } ?: return@forEach
            if (!activeTasks.add(task.id)) return@forEach
            activeDestinations.add(destination)
            executor.execute { transferTask(task, connection) }
        }
    }

    private fun transferTask(task: PendingTransferTask, connection: NativeConnection) {
        val file = File(task.path)
        var producer: Future<*>? = null
        val receiptKey = "${connection.connectionId}:save:${task.id}"
        val requireResult = connection.peer?.capabilities?.contains(HingeProtocol.fileSaveResultCapability) == true
        val writeKey = "${connection.connectionId}:write:${task.id}"
        val saved = if (requireResult) CompletableFuture<TransferResponse>() else null
        var committing = false
        fun rejected(response: TransferResponse) {
            finishPendingTask(task, task.event("transfer_rejected") +
                ("error" to response.reason.ifBlank { "电脑已拒绝接收" }))
        }
        try {
            if (!file.isFile) throw IllegalStateException("source_unavailable")
            val fileLength = file.length()
            HingeNativeConnectionEvents.emit(task.event("transfer_progress", total = fileLength))
            val startedAtMs = SystemClock.elapsedRealtime()
            val canStreamHash = connection.peer?.capabilities?.contains(
                HingeProtocol.streamingFileHashCapability,
            ) == true
            var hash = if (canStreamHash) "" else sha256(file)
            val waiter = CompletableFuture<TransferResponse>()
            transferWaiters["${connection.connectionId}:${task.id}"] = waiter
            if (saved != null) transferWaiters[writeKey] = saved
            connection.sendJson(
                HingeProtocol.fileOffer,
                JSONObject().apply {
                    put("transferId", task.id)
                    put("fileName", task.name)
                    if (task.batchId.isNotBlank()) put("batchId", task.batchId)
                    put("fileSize", fileLength)
                    put("mimeType", task.mimeType)
                    put("modifiedTime", file.lastModified() / 1000L)
                    if (requireResult) put("requireSaveResult", true)
                    put("sha256", hash)
                },
            )
            val response = waiter.get(30, TimeUnit.SECONDS)
            if (!response.accepted) return rejected(response)
            val offset = response.offset.coerceIn(0L, fileLength)
            if (hash.isEmpty() && offset > 0L) {
                // A resumed transfer still needs a digest for the complete
                // file, while a fresh transfer hashes in the read pipeline.
                hash = sha256(file)
            }

            val digest = if (hash.isEmpty()) MessageDigest.getInstance("SHA-256") else null
            val chunkQueue = ArrayBlockingQueue<NativeOutgoingChunk>(3)
            val freeBuffers = ArrayBlockingQueue<ByteArray>(3)
            repeat(3) { freeBuffers.put(ByteArray(2 * 1024 * 1024)) }
            val endChunk = NativeOutgoingChunk(ByteArray(0), -1, 0L, 0, end = true)

            // Read ahead a small, bounded number of chunks so storage latency
            // can overlap with the serialized socket write. The queue is
            // deliberately bounded to keep background memory predictable.
            producer = executor.submit {
                var readOffset = offset
                var chunkIndex = 0
                try {
                    FileInputStream(file).use { input ->
                        skipFully(input, offset)
                        while (readOffset < fileLength) {
                            val buffer = freeBuffers.take()
                            var handedOff = false
                            try {
                                val count = input.read(buffer)
                                if (count <= 0) break
                                digest?.update(buffer, 0, count)
                                chunkQueue.put(
                                    NativeOutgoingChunk(
                                        buffer = buffer,
                                        count = count,
                                        offset = readOffset,
                                        index = chunkIndex++,
                                    ),
                                )
                                handedOff = true
                                readOffset += count
                            } finally {
                                if (!handedOff) freeBuffers.offer(buffer)
                            }
                        }
                    }
                } finally {
                    runCatching { chunkQueue.put(endChunk) }
                }
            }

            var bytesSent = offset
            var nextProgressAtMs = 0L
            val transferUuid = uuidBytes(task.id)
            while (true) {
                val chunk = chunkQueue.take()
                if (chunk.end) break
                try {
                    if (!connection.isReady) throw IllegalStateException("connection_lost")
                    connection.sendFileChunk(
                        transferId = transferUuid,
                        chunkIndex = chunk.index,
                        offset = chunk.offset,
                        data = chunk.buffer,
                        count = chunk.count,
                    )
                    if (!connection.isReady) throw IllegalStateException("connection_lost")
                    bytesSent += chunk.count
                    val now = SystemClock.elapsedRealtime()
                    if (now < nextProgressAtMs && bytesSent < fileLength) continue
                    nextProgressAtMs = now + 100L
                    HingeNativeConnectionEvents.emit(task.event("transfer_progress", bytesSent, fileLength))
                } finally {
                    freeBuffers.put(chunk.buffer)
                }
            }
            producer.get()
            if (digest != null) {
                hash = digest.digest().joinToString("") { "%02x".format(it) }
            }
            check(connection.isReady && bytesSent == fileLength) { "connection_lost" }
            saved?.getNow(null)?.let { return rejected(it) }
            // After this boundary it is unsafe to resend automatically, even
            // after process death. Preserve the task metadata until its result is durable.
            check(task.taskFile.renameTo(task.committingFile)) { "queue_unavailable" }
            committing = true
            if (saved != null) transferWaiters[receiptKey] = saved
            connection.sendJson(
                HingeProtocol.fileComplete,
                JSONObject().apply {
                    put("transferId", task.id)
                    put("sha256", hash)
                    put("success", true)
                },
            )
            val result = saved?.get(45, TimeUnit.SECONDS)
            if (result == null) check(connection.isReady) { "connection_lost" }
            val event = when (result?.accepted) {
                true -> "transfer_completed"
                false -> "transfer_rejected"
                null -> "transfer_sent"
            }
            finishPendingTask(task, task.event(event, fileLength, fileLength) +
                mapOf("error" to (result?.reason ?: ""), "saveConfirmed" to (result?.accepted == true)))
            committing = false
            val elapsedMs = SystemClock.elapsedRealtime() - startedAtMs
            diagnostics.log(
                "transfer_completed",
                mapOf(
                    "task" to task.id,
                    "bytes" to fileLength,
                    "elapsedMs" to elapsedMs,
                    "bytesPerSecond" to bytesPerSecond(fileLength, elapsedMs),
                ),
            )
        } catch (error: Exception) {
            diagnostics.log("transfer_failed", mapOf("task" to task.id, "reason" to error.javaClass.simpleName))
            if (committing) {
                finishPendingTask(task, task.event("transfer_unconfirmed", file.length()) +
                    ("error" to "未收到保存回执，请核对电脑上的文件"))
                return
            }
            if (!queuedTasks.containsKey(task.id)) return
            if (!file.isFile || !file.canRead()) {
                finishPendingTask(task, task.event("transfer_rejected") + ("error" to "源文件不可用，请重新选择"))
                return
            }
            val hasReplacement = connections.values.any {
                it !== connection && it.isReady && sameDeviceId(it.peer?.deviceId, task.targetDeviceId)
            }
            val retryDelayMs = if (hasReplacement) 200L else 5000L
            emitTransferReceipt(task.event("transfer_failed") + ("error" to "连接中断，将自动重试"))
            taskRetryFutures.remove(task.id)?.cancel(false)
            taskRetryFutures[task.id] = scheduler.schedule({
                taskRetryFutures.remove(task.id)
                dispatchPendingTasks()
            }, retryDelayMs, TimeUnit.MILLISECONDS)
        } finally {
            producer?.cancel(true)
            transferWaiters.remove("${connection.connectionId}:${task.id}")
            transferWaiters.remove(receiptKey)
            transferWaiters.remove(writeKey)
            synchronized(sendLock) {
                activeTasks.remove(task.id)
                activeDestinations.remove(task.targetDeviceId.lowercase())
            }
            dispatchPendingTasks()
        }
    }

    private fun finishPendingTask(task: PendingTransferTask, event: Map<String, Any?>) {
        queuedTasks.remove(task.id)
        emitTransferReceipt(event)
        runCatching { task.taskFile.delete() }
        runCatching { task.committingFile.delete() }
        if (task.deleteAfter) runCatching { File(task.path).delete() }
    }

    private fun loadPeerConfigs() {
        if (peerConfigs.isNotEmpty()) return
        val raw = preferences.getString("peer_configs", null) ?: return
        runCatching {
            val array = JSONArray(raw)
            var legacy = false
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                legacy = legacy || item.has("remotePairingCode")
                val address = item.optString("address").trim()
                if (address.isEmpty()) continue
                val config = NativePeerConfig(
                    deviceId = item.optString("deviceId"),
                    address = address,
                    port = item.optInt("port", 52831),
                    pairingRequired = item.optBoolean("pairingRequired") ||
                        item.optString("remotePairingCode").isNotBlank(),
                )
                if (config.deviceId.isNotBlank()) peerConfigs[config.deviceId] = config
            }
            if (legacy) savePeerConfigs()
        }
    }

    @Synchronized
    private fun savePeerConfigs() {
        val unique = peerConfigs.values
        val array = JSONArray()
        unique.forEach { config ->
            array.put(
                JSONObject().apply {
                    put("deviceId", config.deviceId)
                    put("address", config.address)
                    put("port", config.port)
                    put("pairingRequired", config.pairingRequired)
                },
            )
        }
        preferences.edit().putString("peer_configs", array.toString()).apply()
    }

    private fun loadPendingTasks() {
        taskDirectory.mkdirs()
        taskDirectory.listFiles { file -> file.extension == "json" || file.extension == "confirming" }?.forEach { file ->
            runCatching {
                val json = JSONObject(file.readText())
                val task = PendingTransferTask(
                    id = json.optString("id").ifEmpty { file.nameWithoutExtension },
                    path = json.optString("path"),
                    name = json.optString("name", "分享文件"),
                    mimeType = json.optString("mimeType", "application/octet-stream"),
                    targetDeviceId = json.optString("targetDeviceId"),
                    deleteAfter = json.optBoolean("deleteAfter", false),
                    taskFile = file,
                    deviceName = json.optString("deviceName"),
                    batchId = json.optString("batchId"),
                    createdAt = json.optLong("createdAt", file.lastModified()),
                )
                when {
                    file.extension == "confirming" -> finishPendingTask(task,
                        task.event("transfer_unconfirmed") + ("error" to "保存结果待核对，不会自动重发"))
                    !File(task.path).isFile || task.targetDeviceId.isBlank() -> finishPendingTask(task,
                        task.event("transfer_rejected") + ("error" to "文件或收件设备已失效，请重新选择"))
                    else -> queuedTasks[task.id] = task
                }
            }
        }
    }

    fun connectionState(id: String): String? = connections[id]?.takeUnless { it.isClosed }?.state

    private fun emitSnapshot() {
        connections.values.forEach { connection ->
            HingeNativeConnectionEvents.emit(
                mapOf(
                    "event" to "connection_created",
                    "connectionId" to connection.connectionId,
                    "isOutbound" to connection.isOutbound,
                    "remoteAddress" to connection.address,
                ),
            )
            connection.emitPeer()
            connection.emitState(connection.state)
        }
        HingeNativeConnectionEvents.emitActiveConnections {
            connections.values.filterNot { it.isClosed }.map { it.connectionId }
        }
    }

    private fun readIdentity(): NativeIdentity? {
        // The foreground service may start before the UI/model. Both must
        // use the same hardware-bound identity, including after data restore.
        return runCatching {
            val data = HingeDeviceIdentity.loadOrCreate(appContext)
            NativeIdentity(
                deviceId = data.text("deviceId"),
                name = data.text("name", "Android 设备"),
                manufacturer = data.text("manufacturer"),
                model = data.text("model"),
            )
        }.getOrNull()?.takeIf { it.deviceId.isNotEmpty() }
    }

    private fun jsonTransferId(payload: ByteArray): String? = runCatching {
        JSONObject(String(payload, Charsets.UTF_8)).optString("transferId").trim()
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count <= 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun bytesPerSecond(bytes: Long, elapsedMs: Long): Long {
        if (bytes <= 0L || elapsedMs <= 0L) return 0L
        return (bytes * 1000L / elapsedMs).coerceAtLeast(0L)
    }

    private fun skipFully(input: InputStream, target: Long) {
        var remaining = target
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) remaining -= skipped else if (input.read() < 0) break else remaining--
        }
    }

    private fun uuidBytes(value: String): ByteArray {
        val clean = value.replace("-", "")
        if (clean.length != 32) return ByteArray(16)
        return ByteArray(16) { index -> clean.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    private fun normalizeCode(value: String?): String =
        value?.trim()?.takeIf { it.matches(Regex("\\d{6}")) } ?: ""

    companion object {
        private const val PAIRING_CONFIRMATION = "pairing-confirm-v1"
        private const val TRANSFER_RECEIPTS_KEY = "pending_transfer_receipts"
        private const val MAX_TRANSFER_RECEIPTS = 512
        private val transferReceiptLock = Any()

        internal fun saveReceipt(context: Context, event: Map<String, Any?>) = saveReceipts(context, listOf(event))

        private fun saveReceipts(context: Context, events: List<Map<String, Any?>>) {
            val preferences = context.getSharedPreferences("native_connection_service", Context.MODE_PRIVATE)
            val durableEvents = events.map { it + mapOf(
                "occurredAtMs" to System.currentTimeMillis(),
                "receiptId" to UUID.randomUUID().toString(),
            ) }
            synchronized(transferReceiptLock) {
                val raw = preferences.getString(TRANSFER_RECEIPTS_KEY, "[]") ?: "[]"
                val receipts = runCatching { JSONArray(raw) }.getOrNull() ?: JSONArray()
                durableEvents.forEach { receipts.put(JSONObject(it)) }
                while (receipts.length() > MAX_TRANSFER_RECEIPTS) receipts.remove(0)
                // Lifecycle events are rare (enqueue/completion/failure), so a
                // synchronous commit makes them survive process death without
                // adding disk work to the per-chunk progress path.
                preferences.edit().putString(TRANSFER_RECEIPTS_KEY, receipts.toString()).commit()
            }
            durableEvents.forEach { HingeNativeConnectionEvents.emit(it) }
        }

        internal fun receiveDirectory(appContext: Context, mimeType: String, fileName: String): File {
            val settings = appContext.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            val defaultRoot = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Hinge",
            )
            val lower = "${mimeType.lowercase()} ${fileName.lowercase()}"
            val key = when {
                lower.contains("image/") || hasExtension(fileName, IMAGE_EXTENSIONS) -> "image_storage_path"
                lower.contains("video/") || hasExtension(fileName, VIDEO_EXTENSIONS) -> "video_storage_path"
                else -> "file_storage_path"
            }
            val configured = settings.getString(key, "").orEmpty().trim()
            return if (configured.isNotEmpty()) {
                File(configured)
            } else {
                File(defaultRoot, when (key) {
                    "image_storage_path" -> "图片"
                    "video_storage_path" -> "视频"
                    else -> "文件"
                })
            }
        }

        private fun hasExtension(name: String, extensions: Set<String>): Boolean {
            val lower = name.lowercase()
            return extensions.any { lower.endsWith(it) }
        }
    }

    private inner class NativeConnection(
        val connectionId: String,
        val acceptedSocket: Socket? = null,
        val address: String,
        val port: Int,
        val isOutbound: Boolean,
        val remotePairingCode: String,
        val manualConnect: Boolean = false,
        val reverseReply: Boolean = false,
        val expectedDeviceId: String = "",
    ) {
        val createdAt = SystemClock.elapsedRealtimeNanos()
        var folderConflict: FolderConflict? = null
        private var peerManualConnect = false
        var requiredPairingCode = ""
        var registeredPairingGeneration = 0L
        @Volatile
        var state: String = "connecting"
            private set
        @Volatile
        var peer: NativePeer? = null
            private set
        @Volatile
        var isReady: Boolean = false
            private set
        @Volatile
        private var closed = false
        val isClosed: Boolean
            get() = closed
        @Volatile
        private var manualClosed = false
        @Volatile
        var reconnectSuppressed = false
            private set
        @Volatile
        private var lastInboundAt = SystemClock.elapsedRealtime()
        @Volatile private var incomingTransferProgressAt = -1L
        private var lastHeartbeatAt = SystemClock.elapsedRealtime()
        private var lastHeartbeatWasBackground = false
        private val writeLock = Any()
        private val queuedFrames = ArrayDeque<ByteArray>()
        private val socketLock = Any()
        private var socket: Socket? = acceptedSocket
        private var output: OutputStream? = null
        private var heartbeatFuture: ScheduledFuture<*>? = null
        private var authFuture: ScheduledFuture<*>? = null
        @Volatile
        private var interactiveRecoveryStartedAt = 0L
        @Volatile
        private var foregroundProbe: Any? = null
        @Volatile
        var lastCloseReason: String = ""
            private set
        private val sessionId = uuidBytes(UUID.randomUUID().toString())
        private val localChallenge = randomHex(16)
        private var peerChallenge = ""
        // Only a local choice of a known target or a verified target code can
        // initiate an outbound session from a protected device.
        private val requireLocalCode get() = requiredPairingCode.isNotEmpty() &&
            !(isOutbound && !reverseReply && expectedDeviceId.isNotBlank() && (manualConnect || remotePairingCode.isNotEmpty()))
        private var peerPairingRequired = false
        private var requiresConfirmation = false
        var targetConfirmed = false
            private set
        private var pairingProofSent = false
        private var pairingAuthenticated = false
        private var pairingError = ""

        fun runOutbound() {
            try {
                if (closed) return
                val target = InetSocketAddress(address, port)
                val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val tether = appContext.desktopTethers(target.address).desktopTetherFor(target.address)
                val networks = if (tether != null || (physicalNetworkStateKnown && !physicalNetworkAvailable)) emptyList()
                    else manager.desktopNetworks(target.address)
                val network = physicalNetwork?.takeIf { it in networks } ?: networks.firstOrNull()
                val client = if (network == null) {
                    if (tether == null) {
                        close(false, "network_unavailable")
                        return
                    }
                    tether.directSocket()
                } else try {
                    network.socketFactory.createSocket()
                } catch (error: Exception) {
                    diagnostics.log("tcp_socket_factory_create_failed", mapOf("reason" to error.javaClass.simpleName))
                    Socket().also { fallback ->
                        try {
                            network.bindSocket(fallback)
                        } catch (bindError: Exception) {
                            fallback.close()
                            throw bindError
                        }
                    }
                }
                connectAndRun(client, target)
            } catch (error: Exception) {
                diagnostics.log(
                    "socket_connect_failed",
                    mapOf("address" to address, "reason" to error.javaClass.simpleName),
                )
                close(false, "connect_failed")
            } finally {
                finishInterruptedIncomingTransfers()
            }
        }

        private fun connectAndRun(client: Socket, target: InetSocketAddress) {
            client.use {
                // A network change may have closed this session during route selection.
                synchronized(socketLock) {
                    if (closed) return
                    socket = client
                }
                tuneSocket(client)
                client.connect(target, 5000)
                runSession(client)
            }
        }

        fun runAccepted() {
            val client = acceptedSocket
            if (client == null) {
                close(false, "missing_accepted_socket")
                return
            }
            try {
                client.keepAlive = true
                runSession(client)
            } catch (error: Exception) {
                diagnostics.log("socket_read_failed", mapOf("reason" to error.javaClass.simpleName))
                close(false, "accepted_session_error")
            } finally {
                finishInterruptedIncomingTransfers()
            }
        }

        private fun finishInterruptedIncomingTransfers() {
            incomingTransfers.values.forEach { transfer ->
                if (transfer.connectionId == connectionId && incomingTransfers.remove(transfer.transferId, transfer)) {
                    logIncomingTransferTiming(transfer, "connection_closed")
                    runCatching { transfer.output.close() }
                    if (transfer.bytesReceived == 0L) runCatching { transfer.tempFile.delete() }
                    emitIncomingTransferFailed(this, transfer, "连接中断，文件接收未完成")
                }
            }
        }

        private fun runSession(client: Socket) {
            if (closed) return
            client.tcpNoDelay = true
            output = client.getOutputStream()
            updateState("authenticating")
            lastInboundAt = SystemClock.elapsedRealtime()
            sendJson(HingeProtocol.sessionInit, identityPayload())
            heartbeatFuture = scheduler.schedule(
                { heartbeat() },
                FOREGROUND_HEARTBEAT_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
            authFuture = scheduler.schedule({
                if (!isReady && !closed) {
                    pairingError = pairingError.ifEmpty { "identity_timeout" }
                    close(false, "identity_timeout")
                }
            }, 8L, TimeUnit.SECONDS)
            val input = client.getInputStream()
            while (!closed) {
                val header = ByteArray(HingeProtocol.headerSize)
                if (!readFully(input, header)) break
                if (!header.copyOfRange(0, 4).contentEquals(HingeProtocol.magic)) {
                    diagnostics.log("socket_protocol_error", mapOf("reason" to "bad_magic"))
                    break
                }
                val headerBuffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                headerBuffer.position(4)
                val version = headerBuffer.short.toInt() and 0xffff
                val type = headerBuffer.short.toInt() and 0xffff
                val messageId = header.copyOfRange(8, 24)
                headerBuffer.position(24)
                val timestamp = headerBuffer.long
                val incomingSessionId = header.copyOfRange(32, 48)
                headerBuffer.position(48)
                val payloadLength = headerBuffer.int
                if (payloadLength < 0 || payloadLength > HingeProtocol.maxPayloadSize) {
                    diagnostics.log("socket_protocol_error", mapOf("reason" to "payload_too_large"))
                    break
                }
                val payload = ByteArray(payloadLength)
                val readStarted = SystemClock.elapsedRealtimeNanos()
                val complete = if (type == HingeProtocol.fileChunk && isReady && payloadLength >= 28) {
                    readIncomingChunkPayload(input, payload)
                } else {
                    readFully(input, payload)
                }
                if (!complete) break
                if (type == HingeProtocol.fileChunk && payload.size >= 28) {
                    val transferId = uuidString(payload.copyOfRange(0, 16))
                    incomingTransfers[transferId]?.takeIf { it.connectionId == connectionId }?.let { transfer ->
                        transfer.readElapsedNs +=
                            SystemClock.elapsedRealtimeNanos() - readStarted
                    }
                }
                // Any valid protocol frame proves that the transport is
                // alive. Do not require a PONG specifically: file traffic,
                // session acknowledgements and control frames are equally
                // useful liveness signals.
                lastInboundAt = SystemClock.elapsedRealtime()
                handleFrame(
                    NativeProtocolFrame(
                        version = version,
                        type = type,
                        messageId = messageId,
                        timestamp = timestamp,
                        sessionId = incomingSessionId,
                        payload = payload,
                    ),
                )
            }
            close(false, "peer_closed")
        }

        fun sendFrame(type: Int, payload: ByteArray) {
            if (closed) return
            val frame = serializeFrame(type, payload)
            sendSerializedFrame(type, frame)
        }

        /**
         * Composes a FILE_CHUNK directly into its final frame buffer. This
         * avoids allocating a 28-byte transfer header payload and copying it
         * again when the protocol frame is serialized.
         */
        fun sendFileChunk(
            transferId: ByteArray,
            chunkIndex: Int,
            offset: Long,
            data: ByteArray,
            count: Int,
        ) {
            if (closed) return
            require(transferId.size == 16)
            require(count in 0..data.size)
            val payloadLength = 28 + count
            require(payloadLength <= HingeProtocol.maxPayloadSize)
            val frame = ByteBuffer.allocate(HingeProtocol.headerSize + payloadLength)
                .order(ByteOrder.BIG_ENDIAN)
            frame.put(HingeProtocol.magic)
            frame.putShort(1)
            frame.putShort(HingeProtocol.fileChunk.toShort())
            frame.put(randomBytes(16))
            frame.putLong(System.currentTimeMillis() / 1000L)
            frame.put(sessionId)
            frame.putInt(payloadLength)
            frame.put(transferId)
            frame.putInt(chunkIndex)
            frame.putLong(offset)
            frame.put(data, 0, count)
            sendSerializedFrame(HingeProtocol.fileChunk, frame.array())
        }

        private fun sendSerializedFrame(type: Int, frame: ByteArray) {
            synchronized(writeLock) {
                val stream = output
                if (stream == null) {
                    if (queuedFrames.size >= 32) queuedFrames.removeFirst()
                    queuedFrames.addLast(frame)
                    return
                }
                try {
                    if (type == HingeProtocol.fileChunk) {
                        val sliceSize = 256 * 1024
                        var offset = 0
                        while (offset < frame.size) {
                            if (closed) throw java.io.IOException("connection_closed")
                            val count = minOf(sliceSize, frame.size - offset)
                            stream.write(frame, offset, count)
                            offset += count
                        }
                    } else {
                        stream.write(frame)
                        // SocketOutputStream is not file-buffered. Avoid a
                        // flush for each multi-megabyte file frame, but keep it
                        // for control traffic where prompt delivery matters.
                        stream.flush()
                    }
                } catch (error: Exception) {
                    diagnostics.log("socket_write_failed", mapOf("reason" to error.javaClass.simpleName))
                    close(false, "socket_write_failed")
                }
            }
        }

        fun sendJson(type: Int, json: JSONObject) {
            sendFrame(type, json.toString().toByteArray(Charsets.UTF_8))
        }

        fun close(
            manual: Boolean,
            reason: String = "requested",
            reconnect: Boolean = true,
        ) {
            if (manual) manualClosed = true
            val client = synchronized(socketLock) {
                if (closed) return
                closed = true
                reconnectSuppressed = !reconnect
                socket.also { socket = null }
            }
            heartbeatFuture?.cancel(false)
            authFuture?.cancel(false)
            heartbeatFuture = null
            authFuture = null
            foregroundProbe = null
            interactiveRecoveryStartedAt = 0L
            lastCloseReason = reason
            runCatching { client?.close() }
            output = null
            isReady = false
            diagnostics.log(
                "socket_close",
                mapOf(
                    "manual" to manual,
                    "reason" to reason,
                    "device" to (peer?.deviceId ?: "unknown"),
                ),
            )
            updateState("disconnected")
        }

        fun emitPeer() {
            val current = peer ?: return
            HingeNativeConnectionEvents.emit(peerEvent(current))
        }

        fun emitState(value: String) {
            HingeNativeConnectionEvents.emit(
                mapOf(
                    "event" to "state",
                    "connectionId" to connectionId,
                    "state" to value,
                    // State events may arrive before the peer callback is delivered.
                    // Preserve the authenticated identity on every state snapshot.
                    "deviceId" to peer?.deviceId,
                    "remoteAddress" to address,
                    "pairingError" to pairingError.ifEmpty { null },
                ),
            )
        }

        private fun handleFrame(frame: NativeProtocolFrame) {
            synchronized(this) {
                val heartbeat = frame.type == HingeProtocol.heartbeatPing ||
                    frame.type == HingeProtocol.heartbeatPong
                if (!closed && isReady && (!lowPowerStandby || !heartbeat)) {
                    foregroundProbe = null
                    interactiveRecoveryStartedAt = 0L
                    if (state == "suspended") {
                        updateState("connected")
                        HingeStandby.record(appContext, "lastReady")
                        diagnostics.log("heartbeat_resumed")
                        if (lowPowerStandby) onSessionActive()
                    }
                }
            }
            when (frame.type) {
                HingeProtocol.sessionInit, HingeProtocol.sessionAck -> {
                    acceptPeerIdentity(frame.payload, frame.type == HingeProtocol.sessionAck)
                }
                HingeProtocol.heartbeatPing -> if (!lowPowerStandby) {
                    sendFrame(HingeProtocol.heartbeatPong, ByteArray(0))
                }
                HingeProtocol.heartbeatPong -> Unit
                else -> if (isReady && !closed) onFrame(this, frame)
            }
        }

        private fun acceptPeerIdentity(payload: ByteArray, ack: Boolean) {
            val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return
            // Phones share files through their own short-lived listener, never a workspace session.
            if (json.optString("platform").trim().equals("android", true)) {
                close(false, "use_phone_share", reconnect = false)
                return
            }
            val deviceId = json.optString("deviceId").trim()
            val targetId = json.optString("targetDeviceId").takeUnless { it == "null" }.orEmpty()
            val mismatchField = identityMismatchField(
                expectedDeviceId,
                deviceId,
                targetId,
                identity?.deviceId,
            )
            if (mismatchField != null || (peer != null && !sameDeviceId(deviceId, peer?.deviceId))) {
                diagnostics.log("identity_mismatch_rejected", mapOf("field" to mismatchField))
                close(false, "identity_mismatch", reconnect = false)
                return
            }

            if (isReady || deviceId.isEmpty() || sameDeviceId(deviceId, identity?.deviceId)) return
            peerManualConnect = json.opt("manualConnect") == true
            val capabilities = mutableListOf<String>()
            json.optJSONArray("capabilities")?.let { array ->
                for (index in 0 until array.length()) capabilities += array.optString(index)
            }
            val required = json.optBoolean("pairingRequired")
            val confirms = PAIRING_CONFIRMATION in capabilities
            val challenge = json.optString("pairingChallenge").trim().lowercase()
            if ((peer != null && (required != peerPairingRequired || confirms != requiresConfirmation ||
                    challenge != peerChallenge)) ||
                (isOutbound && remotePairingCode.isNotEmpty() && !required) ||
                (isOutbound && requiredPairingCode.isNotEmpty() && !requireLocalCode && !manualConnect && !confirms)
            ) {
                rejectPairing("配对设置已变化，请刷新后重新连接。")
                return
            }
            peerPairingRequired = required
            requiresConfirmation = confirms
            peerChallenge = challenge
            val proof = json.optString("pairingProof")
            pairingAuthenticated = !requireLocalCode || verifyProof(requiredPairingCode, localChallenge, proof)
            pairingError = when {
                !pairingAuthenticated -> "本机已设置配对码，但对方未提供正确配对码。"
                required && remotePairingCode.isEmpty() -> "请连接并输入对方的配对码。"
                else -> ""
            }
            peer = NativePeer(
                deviceId = deviceId,
                name = json.optString("name", "未命名设备"),
                manufacturer = json.optString("manufacturer"),
                model = json.optString("model"),
                platform = json.optString("platform", "unknown"),
                capabilities = capabilities.distinct(),
                pairingRequired = required || json.optBoolean("pairingEnabled"),
                maxPayloadSize = json.optInt(
                    "maxPayloadSize",
                    HingeProtocol.legacyMaxPayloadSize,
                ).let { advertised ->
                    if (advertised > 28 && advertised <= HingeProtocol.maxPayloadSize) {
                        advertised
                    } else {
                        HingeProtocol.legacyMaxPayloadSize
                    }
                },
            )
            if (!isOutbound && requireLocalCode && confirms) {
                // A listener must verify the client's proof before returning its own.
                if (!ack) return
                sendJson(HingeProtocol.sessionAck, identityPayload(ack = true, accepted = pairingAuthenticated))
                if (!pairingAuthenticated) {
                    rejectPairing(pairingError)
                    return
                }
            } else if (!ack) {
                sendJson(HingeProtocol.sessionAck, identityPayload(ack = true))
            } else if (isOutbound && required && confirms) {
                targetConfirmed = json.opt("pairingAccepted") == true &&
                    verifyProof(remotePairingCode, localChallenge, proof)
                if (!targetConfirmed) {
                    rejectPairing(pairingError.ifEmpty { "配对码不正确，请重新输入。" })
                    return
                }
            }
            tryCompleteAuthentication()
        }

        private fun rejectPairing(message: String) {
            pairingError = message
            if (isOutbound && expectedDeviceId.isNotBlank()) {
                if (remotePairingCode.isNotEmpty()) confirmedCodes.remove(expectedDeviceId.lowercase(), remotePairingCode)
                val route = peerConfigs[expectedDeviceId]
                if (peerPairingRequired && route != null && !route.pairingRequired &&
                    peerConfigs.replace(expectedDeviceId, route, route.copy(pairingRequired = true))
                ) savePeerConfigs()
            }
            close(false, "pairing_rejected", reconnect = false)
        }

        private fun tryCompleteAuthentication() {
            val deviceId = peer?.deviceId ?: return
            if (closed || isReady || !pairingAuthenticated) return
            if (peerPairingRequired && (!pairingProofSent || (requiresConfirmation && !targetConfirmed))) return
            synchronized(manualDisconnects) {
                if (registeredPairingGeneration != pairingGeneration) return
                val disconnectedAt = manualDisconnects[deviceId.lowercase()]
                if (disconnectedAt != null) {
                    if (!canResumeManuallyDisconnectedDevice(isOutbound, manualConnect, peerManualConnect, createdAt, disconnectedAt)) {
                        close(manual = false, reason = "manual_disconnect_suppressed", reconnect = false)
                        return
                    }
                    manualDisconnects.remove(deviceId.lowercase())
                }
                if (closed) return
                pairingError = ""
                isReady = true
                emitPeer()
                authFuture?.cancel(false)
                updateState(if (lowPowerStandby) "suspended" else "connected")
            }
            synchronized(writeLock) {
                val stream = output ?: return@synchronized
                while (queuedFrames.isNotEmpty()) {
                    runCatching {
                        stream.write(queuedFrames.removeFirst())
                    }.onFailure { close(false, "queued_write_failed") }
                }
                runCatching { stream.flush() }
                    .onFailure { close(false, "queued_flush_failed") }
            }
            onConnectionReady(this)
        }

        @Synchronized
        fun probeOnForeground(renew: Boolean = true) {
            if (closed || !isReady) return
            // Do not reset an in-flight probe timer; ensure it finishes within 5s.
            if (foregroundProbe != null) {
                executor.execute {
                    if (!closed) sendFrame(HingeProtocol.heartbeatPing, ByteArray(0))
                }
                return
            }
            val probe = Any()
            foregroundProbe = probe
            val now = SystemClock.elapsedRealtime()
            interactiveRecoveryStartedAt = now
            val recentlyActive = state == "connected" && now - lastInboundAt < FOREGROUND_HEARTBEAT_INTERVAL_MS
            if (!recentlyActive) {
                updateState("suspended")
            }
            diagnostics.log("foreground_probe_started")
            scheduler.schedule({ expireForegroundProbe(probe) }, FOREGROUND_RESUME_PROBE_MS, TimeUnit.MILLISECONDS)
            executor.execute {
                if (foregroundProbe === probe && !closed) sendFrame(HingeProtocol.heartbeatPing, ByteArray(0))
            }
        }

        @Synchronized
        private fun expireForegroundProbe(probe: Any) {
            if (closed || foregroundProbe !== probe) return
            val remaining = incomingTransferGrace(SystemClock.elapsedRealtime())
            if (remaining > 0L) {
                scheduler.schedule({ expireForegroundProbe(probe) }, remaining, TimeUnit.MILLISECONDS)
                return
            }
            foregroundProbe = null
            diagnostics.log("foreground_probe_timeout")
            close(false, "foreground_probe_timeout")
        }

        fun noteIncomingTransferProgress() {
            incomingTransferProgressAt = SystemClock.elapsedRealtime()
        }

        private fun incomingTransferGrace(now: Long): Long {
            val progressAt = incomingTransferProgressAt
            val remaining = INCOMING_TRANSFER_IDLE_MS - (now - progressAt)
            return if (progressAt >= 0L && remaining > 0L &&
                incomingTransfers.values.any { it.connectionId == connectionId }) remaining else 0L
        }

        private fun heartbeat() {
            if (closed || !isReady) {
                heartbeatFuture = null
                return
            }
            if (lowPowerStandby) {
                if (state != "suspended") updateState("suspended")
                heartbeatFuture = null
                return
            }
            val now = SystemClock.elapsedRealtime()
            val background = !isScreenInteractive()
            val elapsed = now - lastInboundAt
            // Deep sleep may skip every background tick, including the suspended transition.
            val resumed = lastHeartbeatWasBackground ||
                now - lastHeartbeatAt > FOREGROUND_CONNECTION_TIMEOUT_MS
            lastHeartbeatAt = now
            lastHeartbeatWasBackground = background
            if (incomingTransferGrace(now) > 0L) {
                // A PONG can be queued behind a partially read FILE_CHUNK.
            } else if (background && elapsed > BACKGROUND_CONNECTION_SUSPEND_AFTER_MS) {
                if (state != "suspended") {
                    interactiveRecoveryStartedAt = 0L
                    updateState("suspended")
                    diagnostics.log(
                        "heartbeat_suspended",
                        mapOf("elapsedMs" to elapsed),
                    )
                }
            } else if (!background && (state == "suspended" ||
                    (resumed && elapsed > FOREGROUND_CONNECTION_TIMEOUT_MS))) {
                if (interactiveRecoveryStartedAt == 0L) {
                    interactiveRecoveryStartedAt = now
                    updateState("suspended")
                    diagnostics.log("heartbeat_resume_probe_started")
                } else if (now - interactiveRecoveryStartedAt > FOREGROUND_RECOVERY_GRACE_MS) {
                    diagnostics.log(
                        "heartbeat_resume_probe_timeout",
                        mapOf("elapsedMs" to elapsed),
                    )
                    updateState("reconnecting")
                    close(false, "heartbeat_timeout")
                    return
                }
            } else if (!background && elapsed > FOREGROUND_CONNECTION_TIMEOUT_MS) {
                diagnostics.log(
                    "heartbeat_timeout",
                    mapOf("elapsedMs" to elapsed, "background" to false),
                )
                updateState("reconnecting")
                close(false, "heartbeat_timeout")
                return
            }
            executor.execute {
                if (!closed) sendFrame(HingeProtocol.heartbeatPing, ByteArray(0))
            }
            if (!closed) {
                heartbeatFuture = scheduler.schedule(
                    { heartbeat() },
                    when {
                        background -> BACKGROUND_HEARTBEAT_INTERVAL_MS
                        state == "suspended" -> FOREGROUND_RECOVERY_HEARTBEAT_INTERVAL_MS
                        else -> FOREGROUND_HEARTBEAT_INTERVAL_MS
                    },
                    TimeUnit.MILLISECONDS,
                )
            }
        }

        fun pauseForLowPowerStandby() {
            if (closed) return
            heartbeatFuture?.cancel(false)
            heartbeatFuture = null
            if (isReady && state != "suspended") updateState("suspended")
        }

        fun resumeFromLowPowerStandby() {
            if (closed || !isReady || lowPowerStandby || heartbeatFuture?.isDone == false) return
            heartbeatFuture = scheduler.schedule({ heartbeat() }, 0L, TimeUnit.MILLISECONDS)
        }

        private fun isScreenInteractive(): Boolean {
            val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            return powerManager?.isInteractive ?: true
        }

        private fun identityPayload(ack: Boolean = false, accepted: Boolean? = null): JSONObject {
            val current = identity ?: NativeIdentity("", "Android 设备", "", "")
            val capabilities = JSONArray()
                .put(HingeProtocol.compressionCapability)
                .put(HingeProtocol.streamingFileHashCapability)
                .put(HingeProtocol.fileSaveResultCapability)
                .put("file-conflict-choice-v1")
                .put(PAIRING_CONFIRMATION)
            val proof = when {
                accepted == true -> createProof(requiredPairingCode, peerChallenge)
                ack && accepted == null && peerPairingRequired -> createProof(remotePairingCode, peerChallenge)
                else -> ""
            }
            if (accepted == null && proof.isNotEmpty()) pairingProofSent = true
            return JSONObject().apply {
                put("deviceId", current.deviceId)
                put("name", current.name)
                put("manufacturer", current.manufacturer)
                put("model", current.model)
                put("platform", "android")
                put("capabilities", capabilities)
                put("maxPayloadSize", HingeProtocol.maxPayloadSize)
                put("manualConnect", isOutbound && manualConnect)
                put("targetDeviceId", expectedDeviceId)
                put("pairingEnabled", requiredPairingCode.isNotEmpty())
                put("pairingRequired", requireLocalCode)
                if (accepted != null) put("pairingAccepted", accepted)
                put("pairingChallenge", localChallenge)
                put("pairingProof", proof)
            }
        }

        private fun updateState(next: String) {
            if (state == next) return
            state = next
            emitState(next)
            if (next == "disconnected") onDisconnected(this)
        }

        private fun serializeFrame(type: Int, payload: ByteArray): ByteArray {
            require(payload.size <= HingeProtocol.maxPayloadSize)
            val buffer = ByteBuffer.allocate(HingeProtocol.headerSize + payload.size)
                .order(ByteOrder.BIG_ENDIAN)
            buffer.put(HingeProtocol.magic)
            buffer.putShort(1)
            buffer.putShort(type.toShort())
            buffer.put(randomBytes(16))
            buffer.putLong(System.currentTimeMillis() / 1000L)
            buffer.put(sessionId)
            buffer.putInt(payload.size)
            buffer.put(payload)
            return buffer.array()
        }

        private fun peerEvent(value: NativePeer): Map<String, Any?> = mapOf(
            "event" to "peer",
            "connectionId" to connectionId,
            "deviceId" to value.deviceId,
            "name" to value.name,
            "manufacturer" to value.manufacturer,
            "model" to value.model,
            "platform" to value.platform,
            "capabilities" to value.capabilities,
            "pairingRequired" to value.pairingRequired,
            "maxPayloadSize" to value.maxPayloadSize,
            "pairingAuthenticated" to isReady,
            "pairingError" to pairingError.ifEmpty { null },
            "remoteAddress" to address,
        )

        private fun readIncomingChunkPayload(input: InputStream, payload: ByteArray): Boolean {
            var resolved = false
            var transfer: NativeIncomingTransfer? = null
            return readFully(input, payload) { received ->
                noteIncomingTransferProgress()
                if (!resolved && received >= 28 && received < payload.size) {
                    resolved = true
                    val offset = ByteBuffer.wrap(payload, 20, 8).long
                    transfer = incomingTransfers[uuidString(payload.copyOfRange(0, 16))]?.takeIf {
                        it.connectionId == connectionId && offset == it.bytesReceived &&
                            payload.size - 28L <= it.fileSize - it.bytesReceived
                    }
                }
                if (received in 29 until payload.size) {
                    transfer?.let { reportIncomingProgress(it, it.bytesReceived + received - 28L) }
                }
            }
        }

        private fun readFully(input: InputStream, target: ByteArray, onRead: ((Int) -> Unit)? = null): Boolean {
            var offset = 0
            while (offset < target.size) {
                val count = input.read(target, offset, target.size - offset)
                if (count < 0) return false
                if (count == 0) continue
                offset += count
                onRead?.invoke(offset)
            }
            return true
        }
    }

    private fun randomBytes(size: Int): ByteArray {
        val value = ByteArray(size)
        java.security.SecureRandom().nextBytes(value)
        return value
    }

    private fun randomHex(size: Int): String = randomBytes(size)
        .joinToString("") { "%02x".format(it) }

    private fun verifyProof(code: String, challenge: String, actual: String): Boolean {
        val expected = createProof(code, challenge)
        if (expected.isEmpty() || actual.isBlank()) return false
        return MessageDigest.isEqual(
            runCatching { hexBytes(expected) }.getOrNull() ?: return false,
            runCatching { hexBytes(actual.trim()) }.getOrNull() ?: return false,
        )
    }

    private fun createProof(code: String, challenge: String): String {
        val normalized = normalizeCode(code)
        if (normalized.isEmpty() || challenge.isBlank()) return ""
        val key = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val context = "Hinge-Pairing-v1|${challenge.trim().lowercase()}"
        return mac.doFinal(context.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun hexBytes(value: String): ByteArray {
        if (value.length % 2 != 0) throw IllegalArgumentException("invalid_hex")
        return ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}

internal fun canResumeManuallyDisconnectedDevice(
    outbound: Boolean, localManual: Boolean, peerManual: Boolean, startedAt: Long, disconnectedAt: Long,
): Boolean = startedAt > disconnectedAt && (if (outbound) localManual else peerManual)
