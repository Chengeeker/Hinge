package com.hinge.office

import android.os.Build
import android.util.AtomicFile
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

class HingeModel(val activity: MainActivity, val api: NativeApi) : Closeable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var settings by mutableStateOf<Map<String, Any?>>(emptyMap())
    var identity by mutableStateOf<Map<String, Any?>>(emptyMap())
    var devices by mutableStateOf<List<Map<String, Any?>>>(emptyList())
    var connections by mutableStateOf<Map<String, Map<String, Any?>>>(emptyMap())
    var history by mutableStateOf<List<Map<String, Any?>>>(emptyList())
    internal val phone = PhoneShare(this)
    internal var tilePanel by mutableStateOf<PhoneShare?>(null)
    internal var tileSettings by mutableStateOf(false)
    internal var wakeTileOpen by mutableStateOf(false)
    var message by mutableStateOf("")
    var desktop by mutableStateOf<Map<String, Any?>>(emptyMap())
    var initialized by mutableStateOf(false)
    var foreground by mutableStateOf(false)
    internal var receivedFiles by mutableStateOf<List<ReceivedFile>>(emptyList())
        private set
    internal var receivedLocation by mutableStateOf<String?>(null)
    private val dismissedBatches = linkedSetOf<String>()

    internal fun dismissReceivedFiles(shown: List<ReceivedFile>) {
        // A long-running batch must not reopen the same prompt after the user closes it.
        // Late arrivals still have their individual notifications and history rows.
        val groups = shown.mapNotNullTo(mutableSetOf()) { it.group.takeIf(String::isNotEmpty) }
        dismissedBatches.addAll(groups)
        while (dismissedBatches.size > 64) dismissedBatches.remove(dismissedBatches.first())
        val ids = shown.mapTo(mutableSetOf()) { it.id }
        receivedFiles = receivedFiles.filterNot { it.id in ids || it.group in groups }
    }

    private fun offerReceivedFile(file: ReceivedFile?) {
        if (file == null || file.group in dismissedBatches || receivedFiles.any { it.id == file.id }) return
        // Replacing a path makes the old preview unsafe to open. Keep only the current copy.
        receivedFiles = (receivedFiles.filterNot { it.path == file.path } + file).takeLast(256)
    }
    internal var listenerRevision by mutableIntStateOf(0)
        private set
    var discoveryListening by mutableStateOf(false)
    var discoveryError by mutableStateOf("")
    var connectingDevice by mutableStateOf("")
    private val expectedPeers = mutableMapOf<String, String>()
    private val endedAttempts = mutableMapOf<String, String>()
    private val automaticAttempts=mutableMapOf<String,Long>()
    private val subscriptions = mutableListOf<Closeable>()
    private val commands = Semaphore(4)
    private val settingsWrite = Mutex()
    private val incoming = Channel<Map<String, Any?>>(16)
    private var pendingFrameBytes = 0
    private var pendingCommands = 0
    private var historyWrite: Job? = null
    private var historyWritable = false
    var presetRevision by mutableIntStateOf(0)
    internal var workspaceRevision by mutableIntStateOf(0)
    internal var calendarRevision by mutableIntStateOf(0)
    internal var calendarSources by mutableStateOf<List<CalendarSourceDescriptor>>(emptyList())
    var pairingRequest by mutableStateOf<Map<String,Any?>?>(null)
    private val storage = Dispatchers.IO.limitedParallelism(1)
    private val discoverySocket get() = DesktopDiscovery.packets.socket
    private var discoveryVisible = false
    private var discoverySweep: Job? = null
    private val discoveryTimer = PollingLoop(scope, 3_000L, immediate = true) { refreshDiscovery() }
    private var relayTimer: Job? = null
    private var relaySchedule = RelayPollSchedule()
    private var relayPollAfter = 0L
    internal var relayStatus by mutableStateOf("")
        private set
    internal var relayPresenceConnected by mutableStateOf(false)
        private set
    internal var relayPresenceSupported by mutableStateOf(false)
        private set
    internal var peerPresence by mutableStateOf<Map<String, PeerPresenceState>>(emptyMap())
        private set
    internal var pendingRelayInvite by mutableStateOf<Pair<String, RelaySetupBundle.Invite>?>(null)
    private var relayPresenceClient: RelayPresenceClient? = null
    private var relayPresenceJob: Job? = null
    private val suppressedHistory = linkedSetOf<String>()
    private val smsQueue = ArrayDeque<Map<String, Any?>>()
    private val known = mutableMapOf<String, Map<String, Any?>>()
    private val seen = mutableMapOf<String, Long>()
    private val frames = mutableListOf<(String, Int, ByteArray) -> Unit>()
    private var relayBusy = false
    private var lastSweep=0L
    private val replies=mutableMapOf<String,Long>()
    private val requests=mutableMapOf<String,Long>()
    private fun isManuallyDisconnected(id: String) =
        HingeForegroundService.current?.connectionBroker()?.isManuallyDisconnected(id) == true
    var recentDevices by mutableStateOf<List<Map<String,Any?>>>(emptyList())
    var remote: RemoteController? = null
    var remoteRevision by mutableIntStateOf(0)
    var selectedPeer by mutableStateOf<Map<String, Any?>>(emptyMap())
    val ready: List<Map<String, Any?>> get() = connectedDeviceRows(connections.values)
    fun isConnectionReady(connectionId: String): Boolean =
        connections[connectionId]?.text("state") == "connected" &&
            HingeForegroundService.current?.connectionBroker()?.connectionState(connectionId) == "connected"
    fun isCheckingConnection(deviceId: String): Boolean = connections.values.any {
        sameDeviceId(it.text("deviceId"), deviceId) && it.text("state") == "suspended"
    }

    fun refreshNativeConnectionStates() {
        val broker = HingeForegroundService.current?.connectionBroker()
        connections = connections.mapNotNull { (id, row) ->
            val state = broker?.connectionState(id) ?: return@mapNotNull null
            id to (row + ("state" to state))
        }.toMap()
    }
    fun observeFrames(listener: (String, Int, ByteArray) -> Unit): Closeable { frames.add(listener); return Closeable { frames.remove(listener) } }
    fun run(action: suspend () -> Unit) = scope.launch {
        try { action() } catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = e.message ?: "操作失败" }
    }
    fun start() {
        scope.launch {
            for (event in incoming) {
                val payload = event["payload"] as? ByteArray ?: byteArrayOf()
                var accounted=payload.size
                var ownedByCommand=false
                try {
                    val (type, bytes) = withContext(Dispatchers.Default) { Wire.unwrap(event.number("type").toInt(), payload) }
                    val expansion=(bytes.size-payload.size).coerceAtLeast(0)
                    require(pendingFrameBytes+expansion<=64*1024*1024){"设备消息超过处理容量，请稍后重试"}
                    accounted+=expansion;pendingFrameBytes+=expansion
                    val id = event.text("connectionId")
                    if (type == 0x80) {
                        if (pendingCommands >= 8) {
                            val request = withContext(Dispatchers.Default){runCatching { JSONObject(String(bytes)).optString("commandId") }.getOrDefault("")}
                            sendJson(id, 0x81, mapOf("commandId" to request,"success" to false,"error" to "手机正在处理其他请求，请稍后重试"))
                        } else {
                            pendingCommands++;ownedByCommand=true
                            run { try { commands.withPermit { withContext(Dispatchers.Default){handleCommand(id, bytes)} } } finally { pendingCommands--;pendingFrameBytes-=accounted } }
                        }
                    }
                    if (type == 0x20) message = String(bytes, Charsets.UTF_8).take(4096)
                    if (type == 0x83) syncGameProfile(id, bytes)
                    frames.toList().forEach { it(id, type, bytes) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = e.message ?: "无法解析设备消息" }
                finally { if(!ownedByCommand)pendingFrameBytes -= accounted }
            }
        }
        subscriptions += api.listen("hinge/native_connection/events") { onNative(it.asMap()) }
        subscriptions += api.listen("hinge/desktop_video/events") { value ->
            val event = value.asMap()
            if (event["relaySyncFailed"] == true) message = "公网配置未能保存，请检查电脑端设置后重新打开局域网桌面"
            val target = event["wakeOnLan"] as? WakeTarget
            if (target == null) {
                desktop = desktop + event
            } else {
                desktop = desktop + (event - "wakeOnLan" - "wakePeerId")
                val id = event.text("wakePeerId")
                if (remote?.let { it.desktopMode && !it.isClosed && sameDeviceId(it.peer.text("deviceId"), id) } == true)
                    run { updateWakeTarget(id, target) }
            }
        }
        subscriptions += api.listen("hinge/sms/events") { onSms(it.asMap()) }
        run {
            settings = mapOf("floatingCapsuleNavigation" to true, "useLiquidGlass" to false, "dynamicColorEnabled" to true) + api.call("loadSettings").asMap()
            settings = settings + ("hapticFeedbackEnabled" to (api.call("hapticFeedbackEnabled") != false))
            if(listOf("imageStoragePath","videoStoragePath","fileStoragePath").any{settings.text(it).isEmpty()}){
                val paths=api.call("storagePaths").asMap()
                saveStoragePaths(settings.text("imageStoragePath").ifEmpty{paths.text("imagePath")},settings.text("videoStoragePath").ifEmpty{paths.text("videoPath")},settings.text("fileStoragePath").ifEmpty{paths.text("filePath")})
            }
            val hardware=api.call("deviceInfo").asMap()
            scope.launch(Dispatchers.IO) { runCatching { phone.shortcuts.refresh() } }
            identity = withContext(storage) {
                // A copied/restored identity.json must never make two physical
                // phones announce the same DeviceId or evict one another.
                HingeDeviceIdentity.loadOrCreate(activity, hardware)
            }
            try {
                val saved = withContext(storage) { loadTransferHistory(File(activity.filesDir, "transfer_history.json")) }
                history = saved.first
                suppressedHistory.addAll(saved.second)
                historyWritable = true
            } catch (_: IOException) {
                message = "无法读取传输记录，已保留原文件"
            }
            recentDevices=withContext(storage){readList("trust_store.json").filter{it.text("trustState")=="trusted"}.sortedByDescending{it.number("lastSeen")}}
            api.call("startNativeSession", identity + mapOf("localPairingCode" to settings.text("localPairingCode"), "listenPort" to 52831))
            api.call("pendingNativeTransferReceipts").asRows().forEach { recordTransfer(it, live = false) }
            val waiting = api.call("waitingNativeTransferRows").asRows()
            val previous = history.associateBy { it.text("id") }
            waiting.forEach { row ->
                val saved = previous["native-${row.text("taskId")}"]
                if (saved == null || saved.text("status") != "queued") recordTransfer(row, live = false)
            }
            val active = (api.call("activeTransferHistoryIds") as? List<*>)?.map { it.toString() }?.toSet() ?: emptySet()
            val reconciled = reconcileTransferHistory(history, active)
            if (reconciled != history) {
                history = reconciled
                run { persistHistory() }
            }
            initialized = true
            setDiscoveryVisible(discoveryVisible)
            updateRelayPolling()
        }
    }
    suspend fun saveSetting(key: String, value: Any?) = settingsWrite.withLock {
        if (key == "hapticFeedbackEnabled") api.call("setHapticFeedbackEnabled", mapOf("enabled" to value))
        val pairingChanged = key == "localPairingCode" && settings[key] != value
        val next = settings + (key to value)
        api.call("saveSettings", next)
        settings = next
        if (key == "cloudRelay") updateRelayPolling()
        if (pairingChanged) {
            api.call("updateNativePairingCode", mapOf(key to value))
            remote?.close()
            message = if (value == "") "配对码已清除，原有局域网连接已断开。"
                else "配对码已更新，请使用新配对码重新连接。"
        }
    }
    suspend fun saveStoragePaths(images:String,videos:String,files:String)=settingsWrite.withLock {
        val next=settings+mapOf("imageStoragePath" to images.trim(),"videoStoragePath" to videos.trim(),"fileStoragePath" to files.trim())
        api.call("saveSettings",next);settings=next
    }
    fun connect(address: String, port: Int = 52831, code: String = "") = run {
        require(code.isEmpty()||code.matches(Regex("[0-9]{6}"))){"配对码必须为 6 位数字"}
        require(address.isNotBlank() && address.length <= 256 && port in 1..65535) { "请输入有效的地址和端口" }
        api.call("nativeConnect", mapOf("connectionId" to UUID.randomUUID().toString(), "address" to address.trim(), "port" to port, "remotePairingCode" to code.trim(), "manualConnect" to true))
    }
    fun disconnect(connection:Map<String,Any?>)=run{
        val id = connection.text("deviceId")
        remote?.takeIf { it.peer.text("deviceId") == id }?.close()
        api.call("nativeDisconnectDevice", mapOf("deviceId" to id))
    }
    fun connectPeer(
        peer: Map<String, Any?>, code: String = "", automatic: Boolean = false, reverseReply: Boolean = false,
        onFailure: (String) -> Unit = { message = it },
    ) = run {
        val id = peer.text("deviceId")
        fun connected() = ready.any { sameDeviceId(it.text("deviceId"), id) }
        if (id.isBlank() || connectingDevice.isNotEmpty() || connected()) return@run
        val needsCode = peer["pairingRequired"] == true
        val localProtected = settings.text("localPairingCode").isNotEmpty()
        if (reverseReply && (localProtected || needsCode)) return@run
        if (automatic && (isManuallyDisconnected(id) || isCheckingConnection(id) ||
                HingeForegroundService.current?.connectionBroker()?.canAutoConnect(id, needsCode) != true)
        ) return@run
        if (!automatic && needsCode && code.isEmpty()) {
            pairingRequest = peer
            return@run
        }
        require(code.isEmpty() || code.matches(Regex("[0-9]{6}"))) { "配对码必须为 6 位数字" }
        connectingDevice = id
        try {
            val addresses = (listOf(peer.text("address")) +
                (peer["networkAddresses"] as? List<*>).orEmpty().filterIsInstance<String>())
                .filter { it.isNotBlank() && it.length <= 256 }.distinct().take(4)
            val reverse = !reverseReply && !needsCode && !localProtected
            if (reverse) for (address in addresses) {
                val target = withContext(Dispatchers.IO) { InetAddress.getByName(address) }
                probePeer(target, peer.number("discoveryPort", 52830).toInt().takeIf { it in 1..65535 } ?: 52830,
                    reverse = true, automatic = automatic, targetDeviceId = id)
            }
            var error = ""
            outer@ for (address in addresses) for (port in listOf(peer.number("port", 52831).toInt(), 52831).distinct()) {
                if (connected() || (automatic && isManuallyDisconnected(id))) break@outer
                if (port !in 1..65535) continue
                val connection = UUID.randomUUID().toString()
                expectedPeers[connection] = id
                try {
                    api.call("nativeConnect", mapOf(
                        "connectionId" to connection, "address" to address, "port" to port,
                        "remotePairingCode" to code, "remotePairingRequired" to needsCode,
                        "manualConnect" to !automatic, "reverseReply" to reverseReply, "expectedDeviceId" to id,
                    ))
                    withTimeoutOrNull(2500) {
                        while (!connected() && (!automatic || !isManuallyDisconnected(id)) &&
                            (reverse || connection !in endedAttempts)) delay(50)
                    }
                    if (!connected()) {
                        error = endedAttempts[connection].orEmpty()
                        api.call("nativeDisconnect", mapOf("connectionId" to connection, "manual" to false))
                        if (error.isNotEmpty()) break@outer
                    }
                } finally {
                    expectedPeers.remove(connection)
                    endedAttempts.remove(connection)
                }
            }
            if (!automatic && !reverseReply && !connected()) onFailure(error.ifEmpty {
                "无法连接，请确认电脑已打开 Hinge，且两端在同一网络。"
            })
        } finally { connectingDevice = "" }
    }
    fun probeManualIp(host:String)=run{
        require(host.trim().matches(Regex("[0-9a-fA-F:.%]+"))){"请输入有效的设备 IP 地址"}
        val address=withContext(Dispatchers.IO){InetAddress.getByName(host.trim())}
        probePeer(address,52830).join();message="正在查找 ${host.trim()} 上的电脑"
    }
    suspend fun sendFrame(connection: String, type: Int, bytes: ByteArray) {
        api.call("nativeSendFrame", mapOf("connectionId" to connection, "type" to type, "payload" to bytes))
    }
    suspend fun sendJson(connection: String, type: Int, data: Map<String, Any?>) = sendFrame(connection, type, JSONObject(data).toString().toByteArray())
    internal fun computerName(deviceId: String): String {
        val targets = desktopShareTargets(ready, recentDevices)
        val row = targets.firstOrNull { sameDeviceId(it.text("deviceId"), deviceId) } ?: return "电脑"
        return connectedDeviceLabel(row, targets).ifBlank { "电脑" }
    }

    internal fun deviceReachability(deviceId: String): DeviceReachability {
        if (ready.any { sameDeviceId(it.text("deviceId"), deviceId) }) return DeviceReachability.LAN_CONNECTED
        val config = settings["cloudRelay"].asMap()
        if (!relayPollingEnabled(config) || config.text("relayEncryptionKey").isBlank()) return DeviceReachability.OFFLINE
        val relayId = runCatching { RelayCrypto.id(config.text("relayEncryptionKey"), deviceId) }.getOrNull()
            ?: return DeviceReachability.OFFLINE
        return if (peerPresence[relayId]?.online == true) DeviceReachability.RELAY_ONLINE else DeviceReachability.OFFLINE
    }

    internal val relayReady get() = settings["cloudRelay"].asMap().let {
        relayPollingEnabled(it) && it.text("relayEncryptionKey").isNotBlank() &&
            runCatching { relayEndpoint(it.text("endpoint")) }.isSuccess
    }

    internal suspend fun sendFile(
        file: ShareRow, deviceId: String, batchId: String = "", label: String = computerName(deviceId),
        allowRelay: Boolean = false, onProgress: (DesktopProgress) -> Unit = {},
    ): DesktopDispatch {
        require(deviceId.isNotBlank()) { "请先选择接收电脑" }
        val source = File(file.text("path"))
        val cached = withContext(storage) {
            runCatching { source.canonicalPath.startsWith(activity.cacheDir.canonicalPath + File.separator) }.getOrDefault(false)
        }
        var reason = ""
        if (allowRelay && ready.none { sameDeviceId(it.text("deviceId"), deviceId) } && relayReady) {
            val trusted = withContext(storage) {
                readList("trust_store.json").any { sameDeviceId(it.text("deviceId"), deviceId) && it.text("trustState") == "trusted" }
            }
            check(trusted) { "电脑已取消信任，请重新连接" }
            onProgress(DesktopProgress("checking"))
            var uploading = ""
            var uploaded = 0L
            var publishing = ""
            var expiresAt = 0L
            val name = file.text("name")
            val size = source.length()
            suspend fun record(id: String, bytes: Long, total: Long, stage: String) =
                relayProgress(id, name, bytes, total, stage, "send", if (cached) "" else source.path,
                    deviceId, label, batchId, expiresAt)
            try {
                val result = Relay(settings["cloudRelay"].asMap(), identity).send(
                    source, name, file.text("mimeType"), deviceId, File(activity.noBackupFilesDir, "relay-uploads"),
                    onPublishing = { id, expiry ->
                        // Serialize this boundary with the Stop button on the UI thread.
                        withContext(Dispatchers.Main.immediate) {
                            ensureActive()
                            publishing = id
                            expiresAt = expiry
                            onProgress(DesktopProgress("publishing", size, size))
                        }
                    }
                ) { id, bytes, total, stage ->
                    if (publishing != id || stage != "failed") withContext(Dispatchers.Main.immediate) {
                        uploading = id
                        uploaded = bytes
                        onProgress(DesktopProgress(stage, bytes, total))
                        record(id, bytes, total, stage)
                    }
                }
                val status = if (result.delivered) "completed" else "awaitingPickup"
                record(result.id, size, size, status)
                if (cached) source.delete()
                if (!result.delivered) {
                    val cfg = settings["cloudRelay"].asMap()
                    val peerRelayId = runCatching { RelayCrypto.id(cfg.text("relayEncryptionKey"), deviceId) }.getOrNull()
                    if (peerRelayId != null) {
                        val hint = JSONObject()
                            .put("v", 1)
                            .put("kind", "inbox_hint")
                            .put("transferId", result.id)
                            .put("ts", System.currentTimeMillis())
                            .toString()
                        relayPresenceClient?.sendSignal(peerRelayId, hint)
                    }
                }
                activateRelayPolling()
                return DesktopDispatch("cloud-upload-${result.id}", status)
            } catch (_: RelayPeerUnavailable) {
                reason = "电脑未开通中转，等待上线"
            } catch (e: Exception) {
                if (publishing.isBlank()) {
                    if (e is CancellationException && uploading.isNotEmpty()) withContext(NonCancellable) {
                        record(uploading, uploaded, size, "cancelled")
                    }
                    throw e
                }
                withContext(NonCancellable) {
                    record(publishing, size, size, "unconfirmed")
                    if (cached) source.delete()
                    activateRelayPolling()
                }
                return DesktopDispatch("cloud-upload-$publishing", "unconfirmed")
            }
        }
        val args = file + mapOf("targetDeviceId" to deviceId, "deleteAfter" to cached,
            "deviceName" to label, "batchId" to batchId)
        currentCoroutineContext().ensureActive()
        onProgress(DesktopProgress("queue"))
        val result = api.call("nativeEnqueueFile", args).asMap()
        check(result["accepted"] == true) { "文件不存在或无法加入发送队列" }
        return DesktopDispatch("native-${result.text("taskId")}", "queued", reason)
    }

    private suspend fun enqueueUri(uri: String, name: String, mime: String, deviceId: String) {
        val path = api.call("copyUriToCache", mapOf("uri" to uri, "fileName" to name)) as? String ?: error("无法读取文件")
        sendFile(mapOf("path" to path, "name" to name, "mimeType" to mime), deviceId)
    }

    fun clearHistory(ids: Set<String> = history.map { it.text("id") }.toSet()) = run {
        val finished = history.filter { it.text("id") in ids && it.canClearTransfer() }
        forgetTransfers(finished.map { it.text("id") }.toSet())
    }

    fun deleteHistory(id: String) = run {
        val row = history.firstOrNull { it.text("id") == id } ?: return@run
        if (!row.transferActive()) forgetTransfers(setOf(id))
    }

    private suspend fun forgetTransfers(ids: Set<String>) {
        suppressedHistory.addAll(ids)
        while (suppressedHistory.size > 1000) suppressedHistory.remove(suppressedHistory.first())
        history = history.filterNot { it.text("id") in ids }
        persistHistory()
    }

    fun cancelQueued(ids: Set<String>) = run {
        val queued = history.filter { it.text("id") in ids && it.canCancelQueued() }
            .map { it.text("id").removePrefix("native-") }
        val count = if (queued.isEmpty()) 0 else
            (api.call("cancelQueuedTransfers", mapOf("taskIds" to queued)) as? Number)?.toInt() ?: 0
        if (count != ids.size) message = "已取消 $count 项排队，其他任务已开始或队列有变化，请查看最新进度"
    }
    private fun onNative(event: Map<String, Any?>) {
        val id = event.text("connectionId")
        when (event.text("event")) {
            "listener_changed" -> listenerRevision++
            "network_policy_changed" -> {
                if (event.text("reason") == "physical_network_available") {
                    automaticAttempts.clear()
                    requests.clear()
                    refreshNativeConnectionStates()
                    if (foreground) refreshDiscovery()
                }
            }
            "active_connections" -> {
                val activeIds = (event["connectionIds"] as? List<*>).orEmpty().toSet()
                val broker = HingeForegroundService.current?.connectionBroker()
                connections = connections.filterKeys { it in activeIds }.mapNotNull { (connId, row) ->
                    val currentState = broker?.connectionState(connId)
                    if (broker != null && currentState == null) null
                    else connId to (if (currentState != null) row + ("state" to currentState) else row)
                }.toMap()
                remote?.takeIf { !it.viaTunnel && it.peer.text("connectionId") !in activeIds }?.connectionLost()
            }
            "connection_created", "peer", "state" -> {
                if (id.isEmpty()) return
                // Queued snapshots and callbacks can outlive their native socket.
                val state = HingeForegroundService.current?.connectionBroker()?.connectionState(id)
                if (state == null && event.text("state") != "disconnected") return
                val merged = connections[id].orEmpty() + event + ("state" to (state ?: "disconnected"))
                val expectedDeviceId = expectedPeers[id]
                if (expectedDeviceId != null && event.text("state") == "disconnected") {
                    endedAttempts[id] = event.text("pairingError").takeUnless { it == "identity_timeout" }.orEmpty()
                }
                val actualDeviceId = merged.text("deviceId")
                if (merged.text("state") == "connected" &&
                    shouldRejectConnectedUiPeer(expectedDeviceId, actualDeviceId)
                ) {
                    HingeDiagnostics.from(activity).log(
                        "ui_identity_mismatch_guard",
                        mapOf(
                            "connectionId" to id,
                            "expectedDeviceId" to expectedDeviceId,
                            "actualDeviceId" to actualDeviceId,
                            "remoteAddress" to merged.text("remoteAddress"),
                        ),
                    )
                    run {
                        // A safety cleanup is not a user disconnect and must not suppress discovery recovery.
                        api.call("nativeDisconnect", mapOf("connectionId" to id, "manual" to false))
                        message = "目标设备身份不匹配"
                    }
                    return
                }
                connections=connections+(id to merged)
                if (state == null) {
                    connections = connections - id
                    remote?.takeIf { it.peer.text("connectionId")==id }?.connectionLost()
                }
                if (state == "connected" && merged.text("deviceId").isNotBlank() &&
                    (event.text("state") == "connected" || event.text("event") == "peer")) {
                    val peerDeviceId = merged.text("deviceId")
                    if (selectedPeer["tunnel"] == null &&
                        sameDeviceId(selectedPeer.text("deviceId"), peerDeviceId) &&
                        selectedPeer.text("connectionId") != id) {
                        selectedPeer = merged
                    }
                    if (foreground && remote?.let {
                        !it.viaTunnel && sameDeviceId(it.peer.text("deviceId"), peerDeviceId) &&
                            (it.isClosed || !it.ready || it.peer.text("connectionId") != id)
                    } == true) {
                        remoteRevision++
                    }
                    run { connections[id]?.let { saveTrusted(it) }; flushSms() }
                }
            }
            "frame" -> {
                val bytes = event["payload"] as? ByteArray ?: return
                if (pendingFrameBytes + bytes.size > 64 * 1024 * 1024 || !incoming.trySend(event).isSuccess) {
                    remote?.takeUnless { it.viaTunnel }?.close()
                    run { api.call("nativeDisconnect",mapOf("connectionId" to id,"manual" to false)); message="设备消息拥塞，连接已重置" }
                } else pendingFrameBytes += bytes.size
            }
            else -> if (event.text("event") == "file_received" || event.text("event").startsWith("file_transfer_") || event.text("event").startsWith("transfer_")) recordTransfer(event)
        }
    }
    // Only a new task goes to the top. Alternating send/receive events must not swap rows.
    private fun updateHistory(index: Int, record: ShareRow) {
        val rows = history.toMutableList()
        if (index >= 0) rows[index] = record else rows.add(0, record)
        history = if (rows.size <= 100 || (index >= 0 && record.text("status") == "transferring"))
            rows else trimTransfers(rows)
    }

    internal fun recordTransfer(event: Map<String, Any?>, live: Boolean = true) {
        val incoming = event.text("event").startsWith("file_")
        val id = if (incoming) "lan-${event.text("transferId")}" else "native-${event.text("taskId")}"
        if (id in suppressedHistory) return
        val index = history.indexOfFirst { it.text("id") == id }
        val previous = history.getOrNull(index).orEmpty()
        val kind = event.text("event")
        val status = transferStatus(kind)
        if (previous.text("status") in setOf("completed", "sent", "cancelled", "unconfirmed") &&
            status != previous.text("status")) return
        val deviceId = event.text("deviceId", event.text("targetDeviceId", previous.text("deviceId")))
        val label = event.text("deviceName").ifBlank { previous.text("deviceName") }
            .ifBlank { if (deviceId.isBlank()) "" else computerName(deviceId) }
        val now = Instant.now().toString()
        val record = previous + mapOf("id" to id, "transferId" to event.text("transferId", previous.text("transferId")),
            "deviceId" to deviceId, "deviceName" to label, "batchId" to event.text("batchId", previous.text("batchId")),
            "saveConfirmed" to (event["saveConfirmed"] == true || incoming && status == "completed"),
            "fileName" to event.text("name", event.text("fileName", previous.text("fileName"))),
            "localFilePath" to event.text("localFilePath", event.text("path", previous.text("localFilePath"))),
            "direction" to if (incoming) "receive" else "send", "status" to status,
            "bytesTransferred" to event.number("bytesTransferred", event.number("bytes", previous.number("bytesTransferred"))),
            "totalBytes" to event.number("totalBytes", previous.number("totalBytes")),
            "createdAt" to previous.text("createdAt", now), "updatedAt" to now, "error" to event.text("error", event.text("reason")))
        updateHistory(index, record)
        if (kind == "file_received" && previous.text("status") != "completed") {
            offerReceivedFile(receivedFilePrompt(record, live && foreground))
        }
        if(status=="transferring"&&event.text("receiptId").isEmpty()) {
            if(historyWrite?.isActive!=true)historyWrite=run{delay(500);persistHistory()}
            return
        }
        historyWrite?.cancel()
        run {
            if (persistHistory()) {
                event.text("receiptId").takeIf { it.isNotEmpty() }?.let { api.call("ackNativeTransferReceipts", mapOf("receiptIds" to listOf(it))) }
            }
        }
    }
    private suspend fun persistHistory(): Boolean {
        if (!historyWritable) return false
        val snapshot = history
        val suppressed = suppressedHistory.toList()
        withContext(storage) { atomicWrite(File(activity.filesDir, "transfer_history.json"), JSONObject(mapOf("records" to snapshot, "suppressedTransferIds" to suppressed)).toString()) }
        return true
    }
    private suspend fun relayProgress(
        id: String, name: String, bytes: Long, total: Long, stage: String, direction: String,
        path: String = "", deviceId: String = "", deviceName: String = "", batchId: String = "", expiresAt: Long = 0L,
    ) {
        val nativeDirection = if (direction == "send") "upload" else "download"
        val key = "cloud-$nativeDirection-$id"
        val index = history.indexOfFirst { it.text("id") == key }
        val previous = history.getOrNull(index).orEmpty()
        val now = Instant.now().toString()
        val terminal = stage in setOf("completed", "awaitingPickup", "failed", "unconfirmed", "cancelled")
        val row = previous + mapOf("id" to key, "transferId" to id, "fileName" to name, "localFilePath" to path,
            "deviceId" to deviceId, "deviceName" to deviceName, "batchId" to batchId, "expiresAt" to expiresAt,
            "direction" to direction, "status" to if (terminal || stage == "publishing") stage else "transferring",
            "saveConfirmed" to (stage == "completed"), "bytesTransferred" to bytes, "totalBytes" to total,
            "createdAt" to previous.text("createdAt", now), "updatedAt" to now)
        if (key !in suppressedHistory) updateHistory(index, row)
        persistHistory()
        val args = mapOf("transferId" to id, "direction" to nativeDirection, "fileName" to name, "stage" to stage)
        // Notifications cannot change whether an upload was committed or a file saved.
        runCatching {
            if (terminal) api.call("finishCloudRelayTransferNotification", args + ("succeeded" to (stage != "failed" && stage != "cancelled")))
            else api.call("showCloudRelayTransferProgress", args + mapOf("bytesTransferred" to bytes, "totalBytes" to total,
                "percentage" to if (total > 0) (bytes.toDouble() / total * 100).toInt().coerceIn(0, 100) else 0))
        }
    }
    private fun updateRelayPolling() {
        relaySchedule = RelayPollSchedule()
        relayPollAfter = 0L
        relayStatus = ""
        stopRelayPresence()
        activateRelayPolling()
        startRelayPresence()
    }

    private fun stopRelayPresence() {
        relayPresenceJob?.cancel()
        relayPresenceJob = null
        relayPresenceClient?.close()
        relayPresenceClient = null
        relayPresenceConnected = false
        relayPresenceSupported = false
        peerPresence = emptyMap()
    }

    private fun startRelayPresence() {
        val config = settings["cloudRelay"].asMap()
        if (!initialized || !relayPollingEnabled(config) || config.text("relayEncryptionKey").isBlank()) return
        relayPresenceJob?.cancel()
        relayPresenceJob = scope.launch {
            val health = runCatching { Relay(config, identity).health() }.getOrNull() ?: return@launch
            if (!health.capabilities.contains("presence-v1")) {
                relayPresenceSupported = false
                return@launch
            }
            relayPresenceSupported = true
            val secret = config.text("relayEncryptionKey")
            val endpoint = config.text("endpoint")
            val token = config.text("deviceToken")
            val localRelayId = runCatching { RelayCrypto.id(secret, identity.text("deviceId")) }.getOrNull() ?: return@launch
            DesktopRelayStore.saveLocalRelayDeviceId(activity, localRelayId)
            val trusted = withContext(storage) {
                readList("trust_store.json")
                    .filter { it.text("trustState") == "trusted" }
                    .mapNotNull { runCatching { RelayCrypto.id(secret, it.text("deviceId")) }.getOrNull() }
                    .distinct()
            }
            val client = RelayPresenceClient(
                endpoint = endpoint,
                encryptionKey = secret,
                deviceToken = token,
                localRelayDeviceId = localRelayId,
                presenceJsonFactory = {
                    JSONObject()
                        .put("v", 1)
                        .put("kind", "presence")
                        .put("online", true)
                        .put("platform", "android")
                        .put("appVersion", BuildConfig.VERSION_NAME)
                        .put("fileRelayReady", true)
                        .put("ts", System.currentTimeMillis())
                        .toString()
                },
                onConnectionChanged = { ok -> scope.launch(Dispatchers.Main) { relayPresenceConnected = ok } },
                onPeerUpdate = { state ->
                    scope.launch(Dispatchers.Main) { peerPresence = peerPresence + (state.relayDeviceId to state) }
                },
                onSignal = { _, decrypted ->
                    if (decrypted.contains("\"inbox_hint\"")) {
                        scope.launch(Dispatchers.Main) { activateRelayPolling() }
                    }
                },
            )
            relayPresenceClient = client
            client.start(trusted)
        }
    }

    internal fun activateRelayPolling() {
        relaySchedule.activate()
        scheduleRelayPoll(1_000L)
    }

    private fun scheduleRelayPoll(wait: Long) {
        relayTimer?.cancel()
        if (!initialized || !relayPollingEnabled(settings["cloudRelay"].asMap())) return
        relayTimer = scope.launch {
            delay(maxOf(wait, relayPollAfter - android.os.SystemClock.elapsedRealtime()))
            pollRelay()
        }
    }

    private fun pollRelay() = run {
        val config = settings["cloudRelay"].asMap()
        if (relayBusy || !relayPollingEnabled(config)) return@run
        val schedule = relaySchedule
        relayBusy = true
        var active = false
        var failure: Exception? = null
        try {
            val trusted = withContext(storage) { readList("trust_store.json").filter { it.text("trustState") == "trusted" }.map { it.text("deviceId") }.toSet() }
            val path = settings.text("fileStoragePath").ifEmpty { "/storage/emulated/0/Download/Hinge" }
            val relay=Relay(config,identity)
            val journal=withContext(storage){val file=File(activity.filesDir,"compose-relay-received.json");if(atomicExists(file))JSONObject(atomicRead(file)).toMap().mapValues{it.value.toString()}.toMutableMap() else mutableMapOf<String,String>()}
            if (history.any { it.waitingForReceipt() }) {
                for (receipt in relay.receipts(schedule)) {
                    val id = receipt.text("transferId")
                    val key = "cloud-upload-$id"
                    val row = history.firstOrNull { it.text("id") == key } ?: continue
                    if (!row.waitingForReceipt()) continue
                    val destination = row.text("deviceId")
                    if (destination.isNotEmpty() && receipt.text("receiverRelayDeviceId") != RelayCrypto.id(relay.secret, destination)) continue
                    history = history.map { if (it.text("id") == key) it + mapOf("status" to "completed",
                        "saveConfirmed" to true, "updatedAt" to Instant.now().toString()) else it }
                    if (!persistHistory()) continue
                    active = true
                    relay.deleteReceipt(id)
                }
                if (schedule.receiptsCursor == null) {
                    val now = Instant.now().epochSecond
                    val remaining = history.map { row ->
                        if (row.waitingForReceipt() && row.number("expiresAt") in 1L..now)
                            row + mapOf("status" to "unconfirmed", "expiresAt" to 0L, "error" to "已过期，未收到回执")
                        else row
                    }
                    if (remaining != history) { history = remaining; persistHistory() }
                }
            }
            val senders = mutableMapOf<String, String>()
            relay.receive(File(path), trusted, journal, schedule, fileReady = { id, file ->
                activity.indexReceivedFile(file)
                journal[id] = file.path
                withContext(storage) { atomicWrite(File(activity.filesDir, "compose-relay-received.json"), JSONObject(journal).toString()) }
                withContext(Dispatchers.Main) {
                    active = true
                    val sender = senders[id].orEmpty()
                    relayProgress(id, file.name, file.length(), file.length(), "completed", "receive", file.path, sender, computerName(sender))
                    offerReceivedFile(receivedFilePrompt(history.firstOrNull { it.text("id") == "cloud-download-$id" }.orEmpty(), foreground))
                    api.call("showFileReceivedNotification", mapOf("path" to file.path))
                }
            }, destinationFor = { mime, name -> HingeNativeConnectionBroker.receiveDirectory(activity, mime, name) },
                onSender = { id, device -> senders[id] = device }) { id, name, bytes, total, stage ->
                withContext(Dispatchers.Main) {
                    val sender = senders[id].orEmpty()
                    relayProgress(id, name, bytes, total, stage, "receive", deviceId = sender, deviceName = computerName(sender))
                }
            }
            relayStatus = ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
            if (schedule === relaySchedule) relayStatus = "上次中转检查未完成，稍后重试。${e.message.orEmpty().take(120)}"
        } finally {
            relayBusy = false
            if (schedule === relaySchedule) {
                val wait = schedule.nextDelayMs(active, failure)
                relayPollAfter = if (failure == null) 0L else android.os.SystemClock.elapsedRealtime() + wait
                scheduleRelayPoll(wait)
            } else activateRelayPolling()
        }
    }
    suspend fun describeDesktop(connection: String): Map<String, Any?> {
        val id = UUID.randomUUID().toString()
        val pending = CompletableDeferred<Map<String, Any?>>()
        val observer = observeFrames { source, type, bytes ->
            if (source == connection && type == 0x84 && bytes.size <= 8192) runCatching { JSONObject(String(bytes)).toMap() }.getOrNull()?.let {
                if (it.text("action") == "description" && it.text("requestId") == id) pending.complete(it)
            }
        }
        try { sendJson(connection, 0x84, mapOf("action" to "describe", "requestId" to id)); return withTimeout(8000) { pending.await() } }
        finally { observer.close() }
    }

    internal suspend fun requestDesktopControl(
        connection: String,
        action: String,
        payload: Map<String, Any?> = emptyMap(),
        timeoutMs: Long = 10_000L,
        maxBytes: Int = 2 * 1024 * 1024,
    ): Map<String, Any?> {
        val id = UUID.randomUUID().toString()
        val pending = CompletableDeferred<Map<String, Any?>>()
        val observer = observeFrames { source, type, bytes ->
            if (source == connection && type == 0x84 && bytes.size <= maxBytes) {
                runCatching { JSONObject(String(bytes, Charsets.UTF_8)).toMap() }.getOrNull()?.let {
                    if (it.text("action") == action && it.text("requestId") == id) pending.complete(it)
                }
            }
        }
        try {
            sendJson(connection, 0x84, payload + mapOf("action" to action, "requestId" to id))
            return withTimeout(timeoutMs) { pending.await() }
        } finally {
            observer.close()
        }
    }

    internal fun sendUrisToComputer(uris: List<android.net.Uri>, deviceId: String) = run {
        var sent = 0
        for (uri in uris) {
            val resolver = activity.contentResolver
            val name = runCatching {
                resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
            }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment?.substringAfterLast('/') ?: "手机文件" }
            val mime = resolver.getType(uri).orEmpty().ifBlank { HingeMimeDetector.fromName(name) }
            enqueueUri(uri.toString(), name, mime, deviceId)
            sent++
        }
        if (sent > 0) message = "已加入发送队列（$sent 项）"
    }

    internal fun loadPinnedPcApps(deviceId: String): List<Map<String, Any?>> {
        if (deviceId.isBlank()) return emptyList()
        val prefs = activity.getSharedPreferences("pc_quick_launch", android.content.Context.MODE_PRIVATE)
        val raw = prefs.getString("apps_${deviceId.lowercase()}", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.toMap() }
        }.getOrDefault(emptyList())
    }

    internal fun savePinnedPcApps(deviceId: String, apps: List<Map<String, Any?>>) {
        if (deviceId.isBlank()) return
        val prefs = activity.getSharedPreferences("pc_quick_launch", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("apps_${deviceId.lowercase()}", JSONArray(apps).toString()).apply()
    }

    internal var pcWallpaperRevision by mutableIntStateOf(0)

    private fun pcCacheKey(raw: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.lowercase().toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }

    private fun wallpaperFile(deviceId: String) = File(activity.cacheDir, "pc_wallpaper_${pcCacheKey(deviceId)}.jpg")
    private fun appIconFile(path: String) = File(activity.cacheDir, "pc_icons/${pcCacheKey(path)}.png")

    internal fun loadCachedPcWallpaper(deviceId: String): android.graphics.Bitmap? {
        if (deviceId.isBlank()) return null
        val file = wallpaperFile(deviceId)
        if (!file.isFile) return null
        return runCatching { android.graphics.BitmapFactory.decodeFile(file.path) }.getOrNull()
    }

    internal suspend fun syncPcWallpaper(deviceId: String, connectionId: String) {
        if (deviceId.isBlank() || connectionId.isBlank()) return
        val prefs = activity.getSharedPreferences("pc_wallpaper_meta", android.content.Context.MODE_PRIVATE)
        val versionKey = "ver_${deviceId.lowercase()}"
        val file = wallpaperFile(deviceId)
        val knownVersion = if (file.isFile) prefs.getString(versionKey, "").orEmpty() else ""
        val reply = runCatching {
            requestDesktopControl(connectionId, "pcWallpaper", mapOf("knownVersion" to knownVersion), timeoutMs = 12_000L)
        }.getOrNull() ?: return
        if (reply["ok"] != true || reply["unchanged"] == true) return
        val encoded = reply.text("imageBase64")
        if (encoded.isBlank()) return
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
                true
            }.getOrDefault(false)
        }
        if (saved) {
            prefs.edit().putString(versionKey, reply.text("version")).apply()
            pcWallpaperRevision++
        }
    }

    internal fun loadCachedPcAppIcon(path: String): android.graphics.Bitmap? {
        if (path.isBlank()) return null
        val file = appIconFile(path)
        if (!file.isFile) return null
        return runCatching { android.graphics.BitmapFactory.decodeFile(file.path) }.getOrNull()
    }

    internal suspend fun savePcAppIcon(path: String, base64Png: String): android.graphics.Bitmap? {
        if (path.isBlank() || base64Png.isBlank()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val bytes = android.util.Base64.decode(base64Png, android.util.Base64.DEFAULT)
                val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
                val file = appIconFile(path)
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
                bitmap
            }.getOrNull()
        }
    }
    private fun wakeData(deviceId: String) =
        WakeOnLan.trustedComputer(recentDevices, deviceId)?.get("wakeOnLan").asMap()

    internal fun wakeMac(deviceId: String): String = wakeData(deviceId).text("mac")
    internal fun wakeAddress(deviceId: String): String = wakeData(deviceId).text("address")

    internal fun wakeComputer(deviceId: String, mac: String, address: String) = run {
        val normalized = requireNotNull(WakeOnLan.normalizeMac(mac)) { "请输入电脑有线网卡的 MAC 地址" }
        require(WakeOnLan.isLanAddress(address)) { "请输入电脑的局域网 IPv4 地址" }
        val target = WakeTarget(normalized, address.trim())
        updateWakeTarget(deviceId, target, send = true)
        message = "开机请求已发送，请稍后查看电脑是否上线"
    }

    internal suspend fun forgetDesktopIdentity(deviceId: String) {
        remote?.takeIf { it.desktopMode && sameDeviceId(it.peer.text("deviceId"), deviceId) }?.close()
        api.call("forgetPeer", mapOf("peerId" to deviceId), "hinge/desktop_video")
        updateWakeTarget(deviceId, null)
    }

    internal suspend fun forgetComputer(deviceId: String) {
        if (deviceId.isBlank()) return
        remote?.takeIf { sameDeviceId(it.peer.text("deviceId"), deviceId) }?.close()
        runCatching { api.call("nativeForgetDevice", mapOf("deviceId" to deviceId)) }
        runCatching { api.call("forgetPeer", mapOf("peerId" to deviceId), "hinge/desktop_video") }
        runCatching { api.call("deleteRemoteControlKey", mapOf("peerId" to deviceId), "hinge/game_controls") }
        val trusted = withContext(storage) {
            val rows = readList("trust_store.json")
            val updated = rows.filterNot { sameDeviceId(it.text("deviceId"), deviceId) }
            if (updated != rows) {
                atomicWrite(File(activity.filesDir, "trust_store.json"), JSONArray(updated).toString())
            }
            updated.filter { it.text("trustState") == "trusted" }.sortedByDescending { it.number("lastSeen") }
        }
        withContext(Dispatchers.Main) {
            recentDevices = trusted
            if (sameDeviceId(selectedPeer.text("deviceId"), deviceId)) {
                selectedPeer = emptyMap()
            }
            message = "已移除该电脑的历史记录"
        }
    }

    // Serialize with trust changes, including forget. No suspension between checking
    // the persisted device, sending on its LAN and committing a successful edit.
    private suspend fun updateWakeTarget(deviceId: String, target: WakeTarget?, send: Boolean = false) = withContext(storage) {
        val rows = readList("trust_store.json")
        val updated = WakeOnLan.withTarget(rows, deviceId, target)
        if (send) WakeOnLan.send(activity, checkNotNull(target))
        if (updated == rows) return@withContext
        try {
            atomicWrite(File(activity.filesDir, "trust_store.json"), JSONArray(updated).toString())
        } catch (error: IOException) {
            if (send) throw IOException("开机请求已发送，但无法保存网卡信息", error)
            throw error
        }
        val trusted = updated.filter { it.text("trustState") == "trusted" }.sortedByDescending { it.number("lastSeen") }
        withContext(Dispatchers.Main) { recentDevices = trusted }
    }

    private suspend fun saveTrusted(peer: Map<String, Any?>) = withContext(storage) {
        val id = peer.text("deviceId")
        if (id.isBlank()) return@withContext
        val all = readList("trust_store.json")
        val old = all.firstOrNull { it.text("deviceId") == id }.orEmpty()
        val now = System.currentTimeMillis()
        val previous = if (old.text("trustState") == "trusted") old else old - "wakeOnLan"
        val updated = previous + mapOf("deviceId" to id, "name" to peer.text("name"), "publicKey" to old.text("publicKey"), "pairedAt" to old.number("pairedAt", now), "lastSeen" to now, "trustState" to "trusted",
            "platform" to peer.text("platform").ifBlank { old.text("platform") })
        atomicWrite(File(activity.filesDir, "trust_store.json"), JSONArray(all.filterNot { it.text("deviceId") == id } + updated).toString())
        withContext(Dispatchers.Main){recentDevices=listOf(updated)+recentDevices.filterNot{it.text("deviceId")==id}}
    }
    private suspend fun handleCommand(connection: String, bytes: ByteArray) {
        var id = ""
        try {
            val command = JSONObject(String(bytes, Charsets.UTF_8)); id = command.optString("commandId")
            val name = command.optString("command")
            val data = command.optJSONObject("payload")?.toMap().orEmpty()
            val result: Any? = when (name) {
                "getDeviceSummary" -> api.call("storageInfo")
                "browseFiles" -> api.call("storageDirectory", data)
                "browseFilesPage" -> api.call("storageDirectoryPage", data)
                "pairDevice" -> { saveTrusted(connections[connection].orEmpty()); mapOf("paired" to true) }
                "pushRelayInvite" -> {
                    val peer = withContext(Dispatchers.Main) { connections[connection].orEmpty() }
                    val peerId = peer.text("deviceId")
                    val trusted = peerId.isNotBlank() && withContext(storage) {
                        readList("trust_store.json").any {
                            sameDeviceId(it.text("deviceId"), peerId) && it.text("trustState") == "trusted"
                        }
                    }
                    require(trusted) { "仅接受已信任设备的 Relay 授权推送" }
                    val invite = parseRelaySetupBundle(data.text("bundle")) as? RelaySetupBundle.Invite
                        ?: error("无效的 Relay 一次性授权包")
                    val sender = data.text("senderName").ifBlank { peer.text("deviceName", "已连接电脑") }
                    withContext(Dispatchers.Main) {
                        pendingRelayInvite = sender to invite
                    }
                    mapOf("received" to true)
                }
                "photoBytes", "photoThumbnailBytes", "photoPreviewBytes" -> (api.call(name, data) as? ByteArray)?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
                "sendMediaToComputer" -> {
                    require(data.text("uri").isNotBlank())
                    val deviceId = withContext(Dispatchers.Main) {
                        connections[connection].orEmpty().text("deviceId")
                    }
                    require(deviceId.isNotBlank()) { "设备会话已断开" }
                    withContext(Dispatchers.Main) {
                        enqueueUri(data.text("uri"), data.text("fileName", "手机文件"), data.text("mimeType"), deviceId)
                    }
                    mapOf("started" to true, "fileName" to data.text("fileName"))
                }
                "deleteFiles" -> mapOf("deleted" to api.call(name, data))
                "copyFile" -> {
                    require(data.text("uri").isNotBlank() && data.text("fileName").isNotBlank()) {
                        "请选择要复制的手机文件"
                    }
                    api.call("copyPhoneFile", data)
                }
                "notificationHistoryAction" -> when (data.text("action", "open")) {
                    "delete" -> mapOf("deleted" to api.call("deleteNotificationHistoryItem", data))
                    "clear" -> mapOf("cleared" to true, "deletedCount" to api.call("clearNotificationHistory"))
                    else -> mapOf("opened" to api.call("openNotificationHistoryItem", data))
                }
                "saveNote", "saveTask" -> { api.call(name, data); mapOf("saved" to true) }
                "deleteNote", "deleteTask" -> { api.call(name, data); mapOf("deleted" to true) }
                "deviceInfo", "calendarEvents", "calendarCreate", "photoAlbums", "photos", "photosPage", "mediaMetadata", "files", "notificationHistory", "loadNotes", "loadTasks" -> api.call(name, data)
                else -> error("不支持的工作区命令：$name")
            }
            sendJson(connection, 0x81, mapOf("commandId" to id, "success" to true, "payload" to result))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val reply = mutableMapOf<String, Any>(
                "commandId" to id, "success" to false, "error" to (e.message ?: "操作失败"),
            )
            if (e is NativeFailure && e.code == "conflict") reply["errorCode"] = e.code
            sendJson(connection, 0x81, reply)
        }
    }
    internal suspend fun acceptRelayInvite(invite: RelaySetupBundle.Invite) {
        val config = mapOf(
            "endpoint" to invite.endpoint,
            "deviceToken" to "",
            "relayEncryptionKey" to invite.key,
            "enabled" to true,
        )
        val issued = Relay(config, identity).registerWithInvite(invite.inviteCode)
        saveSetting("cloudRelay", config + mapOf("deviceToken" to issued, "enabled" to true))
        withContext(Dispatchers.Main) {
            pendingRelayInvite = null
            relayStatus = ""
        }
    }

    private suspend fun syncGameProfile(connection:String,bytes:ByteArray){
        val peer=connections[connection]?:return
        if(peer.text("state")!="connected"||!peer.text("platform").contains("windows",true)||bytes.isEmpty()||bytes.size>1024*1024)return
        if(!withContext(storage){readList("trust_store.json").any{it.text("deviceId")==peer.text("deviceId")&&it.text("trustState")=="trusted"}})return
        try{
            val data=JSONObject(String(bytes)).toMap()
            if(data.number("version")!=1L)return
            when(data.text("action")){
                "get"->{val doc=loadGameDocument(this,false);saveGameDocument(this,doc,false);sendJson(connection,0x83,mapOf("version" to 1,"action" to "data","document" to JSONObject(doc.encode()).toMap()))}
                "set"->{val doc=PresetDocument.decode(JSONObject(data["document"].asMap()).toString());saveGameDocument(this,doc,false);presetRevision++;sendJson(connection,0x83,mapOf("version" to 1,"action" to "ack"))}
            }
        }catch(e:CancellationException){throw e}catch(_:Exception){sendJson(connection,0x83,mapOf("version" to 1,"action" to "error"))}
    }
    private fun onSms(event: Map<String, Any?>) {
        if (smsQueue.size >= 8) smsQueue.removeFirst()
        val source = event.text("source", "sms")
        smsQueue.addLast(mapOf("notificationId" to event.text("messageId", UUID.randomUUID().toString()), "packageName" to if (source == "mms") "android.provider.Telephony.MMS" else "android.provider.Telephony.SMS",
            "appName" to if (source == "mms") "彩信" else "短信", "title" to event.text("sender"), "content" to event.text("body"), "source" to source,
            "isVerificationCode" to event["isVerificationCode"], "verificationCode" to event["verificationCode"], "timestamp" to event.number("timestamp"), "canReply" to false, "actions" to if(event["isVerificationCode"]==true&&event.text("verificationCode").isNotBlank())listOf("copy_code")else emptyList<String>()))
        run { flushSms() }
    }
    private suspend fun flushSms() {
        fun recipients()=ready.filter{it.text("platform").contains("windows",true)&&recentDevices.any{saved->saved.text("deviceId")==it.text("deviceId")}}
        if(recipients().isEmpty())return
        while(smsQueue.isNotEmpty()&&recipients().isNotEmpty()){
            val value = smsQueue.first()
            recipients().forEach { sendJson(it.text("connectionId"), 0x70, value) }
            smsQueue.removeFirst()
        }
    }
    internal fun setDiscoveryVisible(visible: Boolean) {
        discoveryVisible = visible
        if (!visible) {
            DesktopDiscovery.packets.detach(discoveryUi)
        } else if (initialized) {
            run { api.call("acquireDiscoveryMulticastLock") }
            DesktopDiscovery.packets.attach(discoveryUi)
        }
    }

    // A computer that goes offline may be the last one on this network.
    // Expire its discovery entry even when no more packets arrive.
    private fun expireDiscoveries(now: Long) {
        val expired = seen.filterValues { now - it >= 180_000 }.keys
        if (expired.isEmpty()) return
        for (key in expired) {
            known.remove(key)
            seen.remove(key)
            replies.remove(key)
            requests.remove(key)
            automaticAttempts.remove(key)
        }
        devices = known.values.toList()
    }

    private val discoveryUi = object : UiDiscovery.Observer {
        override fun ready() {
            discoveryListening = true
            discoveryError = ""
            discoveryTimer.enable(true)
        }

        override fun stopped() {
            discoveryListening = false
            discoveryTimer.enable(false)
            discoverySweep?.cancel()
            discoverySweep = null
        }

        override fun failed(error: Exception) {
            stopped()
            discoveryError = error.message.orEmpty()
            message = "设备发现不可用：${error.message}，可使用手动连接"
        }

        override fun packet(peer: Map<String, Any?>, source: InetAddress) {
            val id = peer.text("deviceId")
            val local = identity.text("deviceId")
            val target = peer.text("targetDeviceId")
            if (peer.text("platform").equals("android", true) ||
                (target.isNotEmpty() && !sameDeviceId(target, local)) ||
                id.isBlank() || id.length > 256 || sameDeviceId(id, local) || peer.text("name").length > 256
            ) return
            val now = System.currentTimeMillis()
            if (known.size >= 256) expireDiscoveries(now)
            val key = id.lowercase()
            if (known.size >= 256 && key !in known) return
            val row = peer + ("address" to source.hostAddress)
            known[key] = row
            seen[key] = now
            devices = known.values.toList()
            val knownComputer = recentDevices.any { sameDeviceId(it.text("deviceId"), id) }
            val automatic = peer["automaticReconnect"] == true
            // Discovery can refresh a row or recover a known route. Only a local
            // button can ask for a code, including after a sheet is dismissed.
            if (peer["connectionRequested"] == true && now - (requests[key] ?: 0) > 2_000 &&
                canReplyToReverseRequest(automatic, knownComputer, peer["pairingRequired"] == true,
                    settings.text("localPairingCode").isNotEmpty(), isManuallyDisconnected(id)) &&
                this@HingeModel.ready.none { sameDeviceId(it.text("deviceId"), id) }
            ) {
                requests[key] = now
                connectPeer(row, automatic = automatic, reverseReply = true)
            } else if (foreground &&
                this@HingeModel.ready.none { sameDeviceId(it.text("deviceId"), id) } &&
                connectingDevice.isEmpty() &&
                pairingRequest == null && !isManuallyDisconnected(id) && knownComputer &&
                now - (automaticAttempts[key] ?: 0) >= 5_000
            ) {
                automaticAttempts[key] = now
                connectPeer(row, automatic = true)
            }
            if (now - (replies[key] ?: 0) > 5_000) {
                replies[key] = now
                probePeer(source, peer.number("discoveryPort", 52830).toInt().takeIf { it in 1..65535 } ?: 52830)
            }
        }
    }

    fun refreshDiscovery() {
        if (!initialized || !foreground || !discoveryVisible || discoverySweep?.isActive == true) return
        expireDiscoveries(System.currentTimeMillis())
        if (!discoveryListening) {
            DesktopDiscovery.packets.attach(discoveryUi)
            return
        }
        val sweep = System.currentTimeMillis() - lastSweep >= 10_000
        if (sweep) lastSweep = System.currentTimeMillis()
        discoverySweep = run {
            val data = discoveryMessage()
            withContext(Dispatchers.IO) {
                val manager = activity.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                    as android.net.ConnectivityManager
                val networks = runCatching { manager.desktopNetworks() }.getOrElse { return@withContext }
                for (network in networks) {
                    ensureActive()
                    try {
                        DatagramSocket().use { socket ->
                            network.bindSocket(socket)
                            socket.broadcast = true
                            fun send(target: InetAddress) {
                                socket.send(DatagramPacket(data, data.size, target, 52830))
                            }
                            send(InetAddress.getByName("255.255.255.255"))
                            for (link in manager.getLinkProperties(network)?.linkAddresses.orEmpty()) {
                                ensureActive()
                                if (link.address !is java.net.Inet4Address) continue
                                val address = link.address.address
                                val prefix = link.prefixLength
                                link.desktopBroadcast()?.let { send(it) }
                                val probePrefix = maxOf(prefix, 24)
                                if (!sweep || probePrefix > 30) continue
                                val base = address.fold(0L) { value, byte ->
                                    (value shl 8) or (byte.toLong() and 255)
                                } and (0xffffffffL shl (32 - probePrefix))
                                for (host in 1 until (1 shl (32 - probePrefix)) - 1) {
                                    ensureActive()
                                    val target = base + host
                                    val ip = ByteArray(4) { ((target ushr (24 - it * 8)) and 255).toByte() }
                                    if (!ip.contentEquals(address)) runCatching { send(InetAddress.getByAddress(ip)) }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Continue on any remaining physical LAN interfaces.
                    }
                }
            }
        }
    }
    private fun discoveryMessage(reverse:Boolean=false,automatic:Boolean=false,targetDeviceId:String="")=JSONObject(identity+mapOf("connectionRequested" to reverse,"targetDeviceId" to targetDeviceId,"automaticReconnect" to automatic,"version" to BuildConfig.VERSION_NAME,"platform" to "android","port" to 52831,"discoveryPort" to (discoverySocket?.localPort?:52830),"protocolVersion" to "1.0","timestamp" to System.currentTimeMillis()/1000,"capabilities" to listOf("file_transfer","remote_control","backup"),"pairingRequired" to settings.text("localPairingCode").isNotEmpty())).toString().toByteArray()
    private fun probePeer(
        address: InetAddress, port: Int, reverse: Boolean = false,
        automatic: Boolean = false, targetDeviceId: String = "",
    ) = scope.launch(Dispatchers.IO) {
        val data = discoveryMessage(reverse, automatic, targetDeviceId)
        val manager = activity.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as android.net.ConnectivityManager
        val tether = activity.desktopTethers(address).desktopTetherFor(address)
        if (tether != null) {
            runCatching {
                DatagramSocket(java.net.InetSocketAddress(tether.local, 0)).use { socket ->
                    socket.send(DatagramPacket(data, data.size, address, port))
                }
            }
            return@launch
        }
        val networks = runCatching { manager.desktopNetworks(address) }.getOrElse { return@launch }
        for (network in networks) {
            ensureActive()
            try {
                DatagramSocket().use { socket ->
                    network.bindSocket(socket)
                    socket.send(DatagramPacket(data, data.size, address, port))
                }
            } catch (_: Exception) {
                // A disappearing LAN must not prevent a probe on another matching interface.
            }
        }
    }
    private fun readList(name: String): List<Map<String, Any?>> {
        val file = File(activity.filesDir, name)
        if (!atomicExists(file)) return emptyList()
        return jsonValue(JSONArray(atomicRead(file))).asRows()
    }
    override fun close() {
        setDiscoveryVisible(false)
        stopRelayPresence()
        phone.close()
        remote?.close()
        subscriptions.forEach { it.close() }
        scope.cancel()
    }
}

fun atomicWrite(file: File, text: String) {
    file.parentFile?.mkdirs()
    val atomic = AtomicFile(file)
    val stream = atomic.startWrite()
    try { stream.write(text.toByteArray(Charsets.UTF_8)); atomic.finishWrite(stream) }
    catch (e: Exception) { atomic.failWrite(stream); throw e }
}

fun atomicRead(file:File):String=AtomicFile(file).openRead().bufferedReader(Charsets.UTF_8).use{it.readText()}
internal fun loadTransferHistory(file: File): Pair<List<Map<String, Any?>>, List<String>> {
    if (!atomicExists(file)) return emptyList<Map<String, Any?>>() to emptyList()
    val raw = atomicRead(file)
    return try {
        readTransferHistory(raw)
    } catch (error: Exception) {
        if (error !is JSONException && error !is IllegalArgumentException) throw error
        val backup = File(file.parentFile, "${file.name}.unreadable-${UUID.randomUUID()}")
        if (!file.renameTo(backup)) throw IOException("无法备份传输记录", error)
        emptyList<Map<String, Any?>>() to emptyList()
    }
}

internal fun reconcileTransferHistory(rows: List<Map<String, Any?>>, active: Set<String>): List<Map<String, Any?>> =
    rows.map { row ->
        val id = row.text("id")
        val status = row.text("status")
        if (status == "publishing") {
            row + mapOf("status" to "unconfirmed", "error" to "上传结果待核对")
        } else if ((status == "transferring" || (status == "queued" && id.startsWith("native-"))) && id !in active) {
            row + mapOf("status" to "failed", "error" to "应用重启后传输已中断，可重新发送")
        } else row
    }

fun readTransferHistory(raw:String):Pair<List<Map<String,Any?>>,List<String>>{
    val value=jsonValue(org.json.JSONTokener(raw).nextValue())
    if(value is List<*>)return value.asRows() to emptyList()
    require(value is Map<*,*>){"传输历史格式无效"}
    val document=value.asMap()
    require(document["records"] is List<*>){"传输历史缺少记录列表"}
    return document["records"].asRows() to (document["suppressedTransferIds"] as? List<*>).orEmpty().map{it.toString()}
}

fun atomicExists(file:File)=file.exists()||File(file.path+".bak").exists()


internal fun canReplyToReverseRequest(
    automatic: Boolean, knownComputer: Boolean, peerProtected: Boolean, localProtected: Boolean, disconnected: Boolean,
): Boolean = !peerProtected && !localProtected && (!automatic || (knownComputer && !disconnected))

internal fun connectedDeviceRows(sessions: Collection<Map<String, Any?>>): List<Map<String, Any?>> =
    sessions.filter { it.text("state") == "connected" && it.text("deviceId").isNotBlank() }
        .distinctBy { it.text("deviceId") }

internal fun readyRemotePeer(
    selected: Map<String, Any?>,
    sessions: Collection<Map<String, Any?>>,
): Map<String, Any?>? {
    val deviceId = selected.text("deviceId")
    val connectionId = selected.text("connectionId")
    val current = sessions.filter {
        it.text("state") == "connected" && it.text("connectionId").isNotBlank() &&
            sameDeviceId(it.text("deviceId"), deviceId)
    }
    return current.firstOrNull { it.text("connectionId") == connectionId } ?: current.firstOrNull()
}

internal fun connectedDeviceLabel(peer: Map<String, Any?>, devices: List<Map<String, Any?>>): String {
    val name = peer.text("name")
    val id = peer.text("deviceId")
    return if (devices.any { it.text("deviceId") != id && it.text("name").equals(name, ignoreCase = true) })
        "$name · ${id.take(8)}"
    else name
}
