package com.hinge.office

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import android.os.Build
import androidx.annotation.RequiresApi
import javax.net.ssl.SSLException
import kotlin.coroutines.coroutineContext

internal enum class PhoneStage { Idle, Preparing, Choose, Visible, ConfirmLink, Connecting, Confirm, Waiting, Sending, Receiving, Desktop, Done, Failed }

internal fun desktopShareTargets(ready: List<ShareRow>, recent: List<ShareRow>) =
    (ready + recent).filter { it.text("deviceId").isNotBlank() && !it.text("platform").equals("android", true) }
        .distinctBy { it.text("deviceId").lowercase() }

internal const val PHONE_VISIBLE_MS = 600_000L

internal class PhoneShare(
    private val context: android.content.Context,
    private val scope: CoroutineScope,
    private val model: HingeModel? = null,
    private val tileName: String = "",
) {
    constructor(model: HingeModel) : this(model.activity.applicationContext, model.scope, model)
    val fromTile get() = model == null
    private val inForeground get() = model?.foreground ?: PhoneTileSession.isShowing(this)
    private val canListen get() = if (fromTile) PhoneTileSession.receiver === this else inForeground

    private val sources = PhoneSources(context)
    val trust = PhoneTrust(context)
    val shortcuts = PhoneShortcuts(context)
    var shortcut by mutableStateOf<PhoneShortcut?>(null)
        private set
    private var receivingHint = ""
    val preferences = PhonePreferences(context)
    private val invitation = AtomicReference<PhoneInvitation?>()
    var connection by mutableStateOf("")
        private set
    var allianceCount by mutableIntStateOf(0)
        private set
    var allianceItem by mutableStateOf<PhoneItem?>(null)
        private set
    private var trustAfterAccept = false
    private var trustSaveFailed = false
    private var automatic = false
    private val discovery by lazy { PhoneDiscovery(context) }
    val profile = PhoneAllianceProfile(context)
    val defaultName get() = (model?.identity?.text("name") ?: tileName).ifBlank { Build.MODEL }.take(64)
    val localName get() = profile.displayName(defaultName)
    var enhancedReceive by mutableStateOf(false)
        private set
    var senderBrand by mutableStateOf<String?>(null)
        private set
    private var addressFallback: RadioPeer? = null
    private var lastHost: PhoneDirect? = null
    var systemShareNotice by mutableStateOf("")
        private set
    var stage by mutableStateOf(PhoneStage.Idle)
        private set
    var files by mutableStateOf<List<ShareRow>>(emptyList())
        private set
    var targets by mutableStateOf<List<PhoneTarget>>(emptyList())
        private set
    var offer by mutableStateOf<PhoneOffer?>(null)
        private set
    var peer by mutableStateOf("")
        private set
    var pin by mutableStateOf("")
        private set
    var code by mutableStateOf("")
        private set
    var notice by mutableStateOf("")
        private set
    var index by mutableIntStateOf(0)
        private set
    var bytes by mutableLongStateOf(0L)
        private set
    var received by mutableStateOf<List<File>>(emptyList())
        private set
    var viaShare by mutableStateOf(false)
        private set
    val active get() = stage != PhoneStage.Idle
    val receiving get() = stage in setOf(PhoneStage.Visible, PhoneStage.ConfirmLink, PhoneStage.Confirm, PhoneStage.Receiving)
    private var operation: Job? = null
    private var visibilityTimer: Job? = null
    private var decision: CompletableDeferred<Boolean>? = null
    private var epoch = 0
    private var batch = ""
    private val pending = mutableMapOf<String, ShareRow>()
    private var savedCount = 0
    private var committingIndex: Int? = null
    private var receiverId: String? = null
    private var allianceSend = false
    val waitingForAlliance get() = stage == PhoneStage.Waiting && allianceSend
    private class AddressRequest(job: Job, val manager: String?, val read: suspend () -> String?) {
        val answer = CompletableDeferred<String>(job)
    }
    private var addressRequest by mutableStateOf<AddressRequest?>(null)
    val addressManager get() = addressRequest?.manager
    val needsAddress get() = stage == PhoneStage.Connecting && addressRequest != null
    private var desktopSend = false
    var stopAfterCurrent by mutableStateOf(false)
        private set
    var desktopProgress by mutableStateOf(DesktopProgress())
        private set
    fun stopDesktop() {
        if (stage != PhoneStage.Desktop || stopAfterCurrent) return
        stopAfterCurrent = true
        if (!desktopProgress.committed) operation?.cancel()
    }
    var desktopResults by mutableStateOf<List<DesktopDispatch>>(emptyList())
        private set
    var partial by mutableStateOf(false)
        private set
    var resultTitle by mutableStateOf("")
        private set
    var confirmDeadline = 0L
        private set
    var receivePaths by mutableStateOf(emptyList<String>())
        private set
    var deadline = 0L
        private set
    @Volatile private var lastActivity = 0L

    @RequiresApi(29)
    suspend fun advertiseRadio(expectedPin: String, error: (String) -> Unit) {
        val name = localName
        val alliance = preferences.alliance
        withContext(Dispatchers.IO) {
            val job = coroutineContext.job
            PhoneRadio(context).listen(name, expectedPin, receivingHint, alliance, error,
                profile.brandId, preferences.enhancedOnly) { request ->
                job.isActive && stage == PhoneStage.Visible && canListen && pin == expectedPin &&
                    acceptsOffer(request) && invitation.compareAndSet(null, request)
            }
        }
    }

    private fun acceptsOffer(request: PhoneInvitation) = !request.alliance ||
        preferences.alliance && (!preferences.enhancedOnly || request.easy != null)

    private fun start(action: suspend () -> Unit) {
        val token = ++epoch
        operation?.cancel()
        operation = scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token != epoch) return@launch
                notice = when (e) {
                    is SSLException -> "连接校验失败，请重新选择接收手机"
                    is SocketTimeoutException -> "等待超时，请检查两部手机的网络"
                    is SecurityException -> "无法访问文件或网络，请检查权限后重试"
                    else -> e.message?.takeIf { it.firstOrNull()?.code?.let { c -> c > 127 } == true }
                        ?: "连接中断或文件不可读，请检查网络和保存空间"
                }
                if (e is PhoneSaveRejected) committingIndex = null
                describeInterruption()
                failCurrent(notice)
                stage = PhoneStage.Failed
            }
        }
    }

    // A later share must never join a batch already selected or accepted by the other phone.
    fun prepare(uris: List<Uri>, text: String? = null, external: Boolean = true, target: PhoneShortcut? = null) {
        val model = model ?: return
        if (active || PhoneTileSession.busy) {
            model.message = "请先结束当前分享，再重新选择文件"
            return
        }
        viaShare = external
        shortcut = target
        stage = PhoneStage.Preparing
        start {
            files = withContext(Dispatchers.IO) { sources.prepare(uris.distinct(), text) }
            stage = PhoneStage.Choose
        }
    }

    fun remove(index: Int) {
        if (stage != PhoneStage.Choose || files.size <= 1 || index !in files.indices) return
        val removed = files[index]
        files = files.filterIndexed { i, _ -> i != index }
        scope.launch(Dispatchers.IO) { sources.release(listOf(removed)) }
    }

    fun add(uris: List<Uri>) {
        if (stage != PhoneStage.Choose) return
        val selected = uris.distinct().filterNot { uri -> files.any { PhoneSources.originalUri(it) == uri } }
        if (selected.isEmpty()) return
        if (files.size + selected.size > 256) {
            notice = "一次最多分享 256 个文件"
            return
        }
        stage = PhoneStage.Preparing
        start {
            val added = withContext(Dispatchers.IO) { sources.prepare(selected, null) }
            files = files + added
            stage = PhoneStage.Choose
        }
    }

    private var offeredToVendor = false
    val canSystemShare get() = !fromTile && shortcut == null && files.isNotEmpty() && !partial &&
        (stage == PhoneStage.Choose || (canReselect && allianceSend && !offeredToVendor))
    val canRetryAddress get() = canSystemShare && stage == PhoneStage.Failed && addressFallback != null

    private suspend fun awaitPreviousHost() {
        val old = lastHost ?: return
        if (!old.awaitRelease()) throw IOException("上一次直连还未释放，请稍后重试")
        if (lastHost === old) lastHost = null
    }

    // Android reports the chooser opening, not delivery. Keep the selection if the user backs out.
    fun systemShare() {
        val model = model ?: return
        if (!canSystemShare || !model.foreground || !unlocked()) return
        if (stage == PhoneStage.Failed) reselect()
        val rows = files
        stage = PhoneStage.Preparing
        systemShareNotice = ""
        start {
            try {
                awaitPreviousHost()
                val chooser = withContext(Dispatchers.IO) { buildPhoneSystemChooser(model.activity, rows) }
                coroutineContext.ensureActive()
                if (stage != PhoneStage.Preparing || files !== rows || !model.foreground || !unlocked()) return@start
                model.activity.startActivity(chooser)
                systemShareNotice = "请在系统分享中选择接收设备并查看发送结果。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                systemShareNotice = (e as? IOException)?.message ?: "未能打开系统分享，可以继续使用 Hinge 发送。"
            } finally {
                if (files === rows && stage == PhoneStage.Preparing) stage = PhoneStage.Choose
            }
        }
    }

    @RequiresApi(29)
    fun retryWithAddress() {
        val target = addressFallback ?: return
        if (!canRetryAddress) return
        reselect()
        sendRadio(target, askForAddress = true)
    }

    fun chooseAnother() {
        if (stage != PhoneStage.Choose) return
        shortcut = null
        targets = emptyList()
        notice = ""
    }

    suspend fun scan() {
        if (stage != PhoneStage.Choose) return
        val token = epoch
        notice = ""
        try {
            withContext(Dispatchers.IO) {
                val job = coroutineContext.job
                discovery.scan { rows ->
                    scope.launch {
                        if (job.isActive && epoch == token && stage == PhoneStage.Choose) {
                            val positions = targets.mapIndexed { i, target -> target.pin to i }.toMap()
                            targets = rows.sortedBy { positions[it.pin] ?: Int.MAX_VALUE }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (epoch == token) notice = "无法搜索手机，请检查 Wi-Fi 或热点后重试"
        } finally {
            if (epoch == token) targets = emptyList()
        }
    }

    fun desktop(id: String, allowRelay: Boolean = false) {
        val model = model ?: return
        if (shortcut != null || stage != PhoneStage.Choose || !model.initialized || id.isBlank()) return
        val row = desktopShareTargets(model.ready, model.recentDevices)
            .firstOrNull { sameDeviceId(it.text("deviceId"), id) } ?: return
        val targetId = row.text("deviceId")
        peer = model.computerName(targetId)
        batch = UUID.randomUUID().toString()
        desktopSend = true
        stopAfterCurrent = false
        desktopProgress = DesktopProgress()
        stage = PhoneStage.Desktop
        val token = epoch + 1
        start {
            while (files.isNotEmpty()) {
                val original = files.first()
                desktopProgress = DesktopProgress()
                var materialized: ShareRow? = null
                val result = try {
                    val file = withContext(Dispatchers.IO) {
                        sources.materialize(original).also { materialized = it }
                    }
                    // Retain the copy if the upload stops before publication, including for one-shot URIs.
                    files = listOf(file) + files.drop(1)
                    model.sendFile(file, targetId, batch, peer, allowRelay) { progress ->
                        if (epoch == token) desktopProgress = progress
                    }
                } catch (e: CancellationException) {
                    val copy = materialized
                    if (epoch == token && stopAfterCurrent) {
                        if (copy != null) files = listOf(copy) + files.drop(1)
                        notice = "已停止发送，当前文件未交给电脑"
                        describeInterruption()
                        stage = PhoneStage.Failed
                    } else if (copy != null && copy !== original && files.firstOrNull() !== copy) {
                        withContext(NonCancellable + Dispatchers.IO) { sources.release(listOf(copy)) }
                    }
                    throw e
                }
                if (epoch != token) return@start
                files = files.drop(1)
                desktopResults = desktopResults + result
                if (stopAfterCurrent && files.isNotEmpty()) {
                    notice = "已停止添加文件"
                    describeInterruption()
                    stage = PhoneStage.Failed
                    return@start
                }
            }
            val rows = desktopRows(model.history)
            resultTitle = desktopTitle(rows)
            notice = "发给 $peer · " + batchStatus(rows) +
                desktopResults.firstOrNull { it.reason.isNotBlank() }?.let { "\n${it.reason}" }.orEmpty()
            stage = PhoneStage.Done
        }
    }

    fun desktopRows(history: List<ShareRow>): List<ShareRow> {
        val byId = history.associateBy { it.text("id") }
        return desktopResults.map { result ->
            byId[result.id] ?: mapOf("status" to result.status, "direction" to "send",
                "saveConfirmed" to (result.status == "completed"))
        }
    }

    fun desktopTitle(rows: List<ShareRow>) = when {
        rows.any { it.text("status") == "unconfirmed" } -> "有文件待核对"
        rows.any { it.text("status") == "failed" } -> "有文件未能发送"
        rows.any { it.text("status") == "transferring" } -> "正在发送"
        rows.any { it.text("status") == "queued" } -> "已排队"
        rows.any { it.text("status") == "awaitingPickup" } -> "已上传，等待接收"
        rows.any { it.text("status") == "cancelled" } -> "已停止排队"
        rows.isNotEmpty() && rows.all { it.isConfirmedSave() } -> "对方已保存"
        else -> "已发出"
    }

    fun send(target: PhoneTarget) {
        val model = model ?: return
        if (stage != PhoneStage.Choose || !model.initialized || target !in targets) return
        if (shortcut?.matches(target.pin, target.hint) == false) return
        if (!PhoneTileSession.makeRoom(model)) return
        val rows = files
        peer = target.name
        pin = target.pin
        batch = UUID.randomUUID().toString()
        stage = PhoneStage.Waiting
        notice = ""
        start {
            val job = coroutineContext.job
            withContext(Dispatchers.IO) {
                val socket = target.openSocket(discovery)
                connected(socket) {
                    socket.connect(InetSocketAddress(target.address, target.port), 6_000)
                    sendHinge(socket, target.pin, job, rows)
                }
            }
            resultTitle = "对方已保存"
            notice = "$peer 已保存 $savedCount 个文件"
            stage = PhoneStage.Done
        }
    }

    private fun sendHinge(socket: Socket, expected: String, job: Job, rows: List<ShareRow>) {
        PhoneTls.connect(socket, expected).use { tls ->
            val session = PhoneTls.negotiate(tls, expected)
            onUi(job) {
                pin = expected
                code = session.code
                stage = PhoneStage.Waiting
            }
            val verified = PhoneWire.send(tls, localName, rows, sources::open, session,
                expectedReceiverId = shortcut?.id,
                committing = { i, id -> onUi(job) { committingIndex = i; receiverId = id } }) { i, count, saved ->
                progress(job, i, count, saved, false)
            }
            if (verified != null && job.isActive) runCatching { shortcuts.remember(verified, peer) }
        }
    }

    private fun receiveHinge(socket: Socket, identity: PhoneTls, job: Job, offered: () -> Unit = {}) {
        identity.accept(socket).use { tls ->
            val session = PhoneTls.negotiate(tls, identity.pin)
            PhoneWire.receive(tls, { request ->
                offered()
                ask(job, request, session.code)
            }, ::directory, session) { i, count, saved -> progress(job, i, count, saved, true) }
            val sender = offer
            if (job.isActive && received.isNotEmpty() && sender?.verifiedId != null)
                runCatching { shortcuts.remember(sender.verifiedId, sender.sender) }
        }
    }

    @RequiresApi(29)
    fun sendRadio(target: RadioPeer, askForAddress: Boolean = false) {
        val model = model ?: return
        shortcut?.let { if (target.kind != RadioKind.Hinge || !it.matches(target.token, target.hint)) return }
        if (stage != PhoneStage.Choose || !model.initialized || !model.foreground ||
            !context.radioGranted(false) || !preferences.direct ||
            (target.kind != RadioKind.Hinge && !preferences.alliance)) return
        if (!PhoneTileSession.makeRoom(model)) return
        val rows = files
        prepareRadioTransfer(target.kind, target.label)
        start {
            if (target.kind != RadioKind.Wlan) awaitPreviousHost()
            val job = coroutineContext.job
            withContext(Dispatchers.IO) {
                val id = PhoneRadioFrame.senderId(target.vivo)
                ServerSocket(0, 6).use { server ->
                    if (target.kind == RadioKind.Wlan) {
                        PhoneTls.create().use { identity ->
                            val endpoint = CompletableDeferred<java.net.InetAddress>()
                            val accepted = async {
                                PhoneAllianceLan.negotiate(context, target.device, server.localPort,
                                    localName, rows.size, rows.first().text("mimeType").ifBlank { "application/octet-stream" }) {
                                    endpoint.complete(it)
                                }.also { endpoint.complete(it) }
                            }
                            val ip = endpoint.await()
                            PhoneAllianceWire.send(server, identity, localName, id, rows, sources::open,
                                { it == ip && discovery.isLocalPeer(it) }, wlan = true,
                                beforeOffer = {
                                    check(accepted.await() == ip) { "接收设备已变化" }
                                    onUi(job) { offeredToVendor = true; stage = PhoneStage.Waiting }
                                }) { i, count, saved -> progress(job, i, count, saved, false) }
                        }
                    } else PhoneDirect(context).use { link ->
                        onUi(job) { lastHost = link }
                        sendDirect(job, target, rows, server, link, id, askForAddress)
                    }
                }
            }
            resultTitle = if (allianceSend) "已发出" else "对方已保存"
            notice = if (target.kind == RadioKind.Hinge) "$peer 已保存 $savedCount 个文件"
                     else "互传联盟已完成 $savedCount 个文件的传输"
            stage = PhoneStage.Done
        }
    }

    @RequiresApi(29)
    private suspend fun sendDirect(job: Job, target: RadioPeer, rows: List<ShareRow>, server: ServerSocket,
                                   link: PhoneDirect, id: String, askForAddress: Boolean) {
        val vendor = target.kind == RadioKind.Alliance
        val group = link.host(target.vivo, vendor = vendor)
        // A manual retry can wait for input. Finish it before opening the Bluetooth connection.
        val supplied = if (vendor && askForAddress) {
            link.ownerMac() ?: directOwnerMac(preferences.mac) ?: requestDirectAddress(job,
                if (link.supportsAddressLookup()) DirectAddressAccess.manager(context) else null,
                link::authorizedOwnerMac)
        } else null
        onUi(job) {
            connection = if (vendor)
                "正在邀请 $peer。如系统询问是否允许 Hinge 访问互传联盟服务，请核对设备后选择。"
            else "正在通过蓝牙邀请 $peer"
        }
        (if (vendor) PhoneTls.create() else null).use { identity ->
            val invitation = PhoneRadio(context).invite(target, group, server.localPort, id,
                localName, rows.size, resolveAddress = {
                    check(vendor)
                    supplied ?: link.ownerMac() ?: directOwnerMac(preferences.mac) ?:
                        if (preferences.autoAddress && link.supportsAddressLookup())
                            autoAddress(job, link::authorizedOwnerMac) else null
                }, currentFrequency = link::requireCurrentHost, serverPin = identity?.pin
            ) { title -> onUi(job) { peer = title } }
            onUi(job) {
                if (invitation.byNetworkName && invitation.easy == null) addressFallback = target
                connection = when {
                    invitation.easy != null -> "正在与 $peer 建立增强连接"
                    invitation.byNetworkName -> "正在等待 $peer 按网络名加入直连"
                    else -> "正在等待 $peer 加入直连"
                }
            }
            if (identity != null) {
                PhoneAllianceWire.send(server, identity, localName, id, rows, sources::open,
                    { link.acceptsClient(it) }, beforeOffer = {
                        onUi(job) {
                            offeredToVendor = true
                            addressFallback = null
                            stage = PhoneStage.Waiting
                        }
                    },
                    allowedRoute = { remote, local -> link.acceptsClient(remote, local) },
                    nativeVivo = invitation.nativeVivo, easy = invitation.easy,
                    byNetworkName = invitation.byNetworkName, brandId = profile.brandId,
                    phase = { step ->
                        if (step == "send_secure") onUi(job) { addressFallback = null }
                        HingeDiagnostics.from(context).log("phone_alliance", mapOf("step" to step))
                    }
                ) { i, count, saved -> progress(job, i, count, saved, false) }
            } else {
                val end = SystemClock.elapsedRealtime() + 45_000
                server.soTimeout = 400
                while (true) {
                    coroutineContext.ensureActive()
                    if (SystemClock.elapsedRealtime() >= end) throw IOException("未能加入直连，请检查两部手机的 Wi-Fi")
                    val incoming = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                    if (!link.acceptsClient(incoming.inetAddress, incoming.localAddress)) {
                        incoming.close()
                        continue
                    }
                    connected(incoming) { sendHinge(incoming, invitation.pin, job, rows) }
                    break
                }
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun prepareRadioTransfer(kind: RadioKind, label: String) {
        check(stage == PhoneStage.Choose && files.isNotEmpty())
        allianceSend = kind != RadioKind.Hinge
        offeredToVendor = false
        addressFallback = null
        systemShareNotice = ""
        peer = label
        notice = ""
        code = ""
        batch = UUID.randomUUID().toString()
        stage = PhoneStage.Connecting
        connection = if (kind == RadioKind.Wlan) "正在协商同网络互传" else "正在建立 Wi-Fi 直连"
    }

    private suspend fun autoAddress(job: Job, read: suspend () -> String?): String? {
        fun allowed() = preferences.autoAddress && preferences.alliance && stage == PhoneStage.Connecting &&
            allianceSend && inForeground && unlocked()
        job.ensureActive()
        if (!allowed()) return null
        val current = directOwnerMac(read())
        job.ensureActive()
        if (current == null || !allowed()) return null
        HingeDiagnostics.from(context).log("phone_alliance", mapOf("step" to "send_auto_address"))
        return current
    }

    // Called only for the selected vendor peer when Android masked the address.
    // Never store the resolved address on the phone or reuse it for another group.
    internal suspend fun requestDirectAddress(
        job: Job, manager: String? = null, read: suspend () -> String? = { null },
    ): String {
        job.ensureActive()
        fun active() = stage == PhoneStage.Connecting && allianceSend && preferences.alliance
        if (manager != null) autoAddress(job, read)?.let { return it }
        val pending = AddressRequest(job, manager, read)
        val until = SystemClock.elapsedRealtime() + 60_000L
        try {
            onUi(job) {
                check(active() && addressRequest == null) { "本次直连已结束" }
                confirmDeadline = until
                addressRequest = pending
            }
            HingeDiagnostics.from(context).log("phone_alliance", mapOf("step" to "send_needs_address"))
            return withTimeoutOrNull(until - SystemClock.elapsedRealtime()) { pending.answer.await() }
                ?: throw IOException("临时直连已过期，请重新选择设备")
        } finally {
            pending.answer.cancel()
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (addressRequest === pending) addressRequest = null
            }
        }
    }

    suspend fun useAddressManager(
        authorize: suspend (String) -> String? = DirectAddressAccess::authorize,
    ): String? {
        val pending = addressRequest ?: return null
        val manager = pending.manager ?: return null
        fun current() = addressRequest === pending && pending.answer.isActive &&
            needsAddress && preferences.alliance && canConfirm()
        if (!current()) return null
        authorize(manager)?.let { return it }
        // The permission callback can arrive just before the activity resumes.
        withTimeoutOrNull(2500L) { snapshotFlow { inForeground }.first { it } }
        if (!current()) return "请回到 Hinge 后重试。"
        preferences.enableAutoAddress(true)
        val resolved = try { directOwnerMac(pending.read()) }
            catch (_: IOException) { null }
            catch (_: SecurityException) { null }
        if (resolved == null) return "无法取得当前直连地址，请检查 $manager 或重新选择设备。"
        if (!current()) return null
        pending.answer.complete(resolved)
        return null
    }

    fun continueWithAddress(input: String) {
        if (!needsAddress || !preferences.alliance || !canConfirm()) return
        val current = directOwnerMac(directAddressInput(input)) ?: return
        addressRequest?.answer?.complete(current)
    }

    // This decision authorizes one temporary connection only. The actual file
    // manifest still goes through ask() with a separate decision, never trust.
    @androidx.annotation.VisibleForTesting
    internal suspend fun requestLinkConsent(job: Job): Boolean {
        val answer = CompletableDeferred<Boolean>(job)
        val until = minOf(deadline, SystemClock.elapsedRealtime() + 30_000L)
        onUi(job) {
            if (stage != PhoneStage.Visible || !canListen || !preferences.alliance) answer.complete(false)
            else {
                decision = answer
                confirmDeadline = until
                stage = PhoneStage.ConfirmLink
            }
        }
        val accepted = withTimeoutOrNull(until - SystemClock.elapsedRealtime()) { answer.await() }
        answer.complete(false)
        onUi(job) { if (decision === answer) decision = null }
        if (accepted == null) throw IOException("连接邀请已过期，请让对方重新发送")
        return accepted
    }

    private fun unlocked() = context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == false

    private fun canConfirm() = inForeground && SystemClock.elapsedRealtime() < confirmDeadline && unlocked()

    private fun canAcceptLink() = stage == PhoneStage.ConfirmLink && canConfirm()

    fun decideLink(allow: Boolean) {
        if (stage != PhoneStage.ConfirmLink) return
        if (allow && !canAcceptLink()) return
        decision?.complete(allow)
    }

    @RequiresApi(29)
    private suspend fun receiveDirect(job: Job, identity: PhoneTls, incoming: PhoneInvitation) {
        if (incoming.needsLinkConsent) {
            val allow = requestLinkConsent(job)
            HingeDiagnostics.from(context).log("phone_alliance", mapOf("step" to
                if (allow) "link_allowed" else "link_refused"))
            if (!allow) return
        }
        onUi(job) {
            check(canListen && preferences.direct && acceptsOffer(incoming)) { "接收已关闭" }
            if (incoming.needsLinkConsent) check(canAcceptLink()) { "连接邀请已失效" }
            enhancedReceive = incoming.easy != null
            connection = if (incoming.alliance) "正在连接互传联盟设备" else "正在加入 Wi-Fi 直连"
            stage = PhoneStage.Connecting
        }
        PhoneDirect(context).use { link ->
            val (host, source) = link.join(incoming.group)
            if (incoming.alliance) {
                val vpnActive = runCatching {
                    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
                    manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                }.getOrDefault(false)
                HingeDiagnostics.from(context).log("phone_alliance", mapOf(
                    "step" to if (source.network != null) "group_network" else "group_interface", "vpn" to vpnActive))
                PhoneAllianceWire.receive(host, incoming.port, source, { sender, first, count, total ->
                    ask(job, PhoneOffer(sender, listOf(first.copy(size = total))), "", count)
                }, ::directory, phase = { phase ->
                    HingeDiagnostics.from(context).log("phone_alliance", mapOf("step" to "receive_${phase.name.lowercase()}"))
                }, vpnActive = vpnActive, easy = incoming.easy,
                    onBrand = { brand -> onUi(job) { senderBrand = brand } }) { i, item, count, saved -> progress(job, i, count, saved, true, item) }
            } else {
                val socket = source.directSocket()
                connected(socket) {
                    socket.connect(InetSocketAddress(host, incoming.port), 8_000)
                    receiveHinge(socket, identity, job)
                }
            }
        }
    }

    fun receive() {
        if (active) return
        if (model != null && PhoneTileSession.showIfRunning(model)) return
        if (fromTile) viaShare = true
        stage = PhoneStage.Visible
        deadline = SystemClock.elapsedRealtime() + PHONE_VISIBLE_MS
        visibilityTimer = scope.launch {
            delay(PHONE_VISIBLE_MS)
            if (stage == PhoneStage.Visible) {
                visibility(false)
                notice = "10 分钟可见时间已结束"
                stage = PhoneStage.Failed
            }
        }
    }

    /** Called on the main thread. Stop advertising when the receive screen goes away.
     * A transfer already accepted can continue while this Activity is in the background. */
    fun visibility(visible: Boolean) {
        if (stage != PhoneStage.Visible) return
        if (!visible) {
            ++epoch
            operation?.cancel()
            pin = ""
            invitation.set(null)
            return
        }
        if (operation?.isActive == true) return
        start {
            val job = coroutineContext.job
            val name = localName
            withContext(Dispatchers.IO) {
                PhoneTls.create().use { identity ->
                    ServerSocket().use { listener ->
                        listener.receiveBufferSize = 4 * 1024 * 1024
                        listener.bind(InetSocketAddress(0), 4)
                        listener.soTimeout = 350
                        val hint = receiverHint(PhoneProof.keyId(), identity.pin)
                        onUi(job) { receivingHint = hint; pin = identity.pin }
                        val beacon = launch { discovery.advertise(name, identity.pin, listener.localPort, hint) }
                        try {
                            while (isActive) {
                                check(SystemClock.elapsedRealtime() < deadline) { "10 分钟可见时间已结束" }
                                val incoming = invitation.getAndSet(null)
                                if (incoming != null && Build.VERSION.SDK_INT >= 29) {
                                    // Finish the last GATT write response before closing the radio service.
                                    delay(250)
                                    beacon.cancel()
                                    listener.close()
                                    receiveDirect(job, identity, incoming)
                                    return@withContext
                                }
                                val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                                socket.use {
                                    if (!discovery.isLocalPeer(socket.inetAddress)) return@use
                                    var offered = false
                                    try {
                                        connected(socket) {
                                            receiveHinge(socket, identity, job) {
                                                offered = true
                                                beacon.cancel()
                                                listener.close()
                                            }
                                        }
                                    } catch (e: IOException) {
                                        if (offered) throw e
                                        // A stray connect without a valid offer cannot dismiss the receiver.
                                    }
                                    if (offered) return@withContext
                                }
                            }
                        } finally { beacon.cancel() }
                    }
                }
            }
            if (received.isEmpty()) close() else {
                resultTitle = "已保存到本机"
                notice = "已收到 $savedCount 个文件" + when {
                    trustSaveFailed -> "。未能保存免确认设置"
                    automatic -> " · 可信设备自动接收"
                    else -> ""
                }
                if (!inForeground) {
                    val last = received.last()
                    withContext(Dispatchers.IO) {
                        runCatching { HingeFileTransferNotifier.show(context, last.path) }
                    }
                }
                // The tile service releases the coroutine scope as soon as it sees Done.
                stage = PhoneStage.Done
            }
        }
    }

    private fun directory(item: PhoneItem): File {
        if (fromTile) return HingeNativeConnectionBroker.receiveDirectory(context, item.mime, item.name)
        val broker = HingeForegroundService.current?.connectionBroker()
        if (broker != null) return broker.receiveDirectory(item.mime, item.name)
        val key = when (receivedFileKind(item.name)) {
            ReceivedFileKind.IMAGE -> "imageStoragePath"
            ReceivedFileKind.VIDEO -> "videoStoragePath"
            else -> "fileStoragePath"
        }
        return File(requireNotNull(model).settings.text(key).ifBlank { throw IOException("请先设置文件接收目录") })
    }

    private fun ask(job: Job, request: PhoneOffer, verification: String, externalCount: Int = 0): Boolean {
        val trusted = externalCount == 0 && verification.isNotEmpty() && trust.isTrusted(request)
        val answer = CompletableDeferred<Boolean>(job)
        val destinations = request.items.map { directory(it).absolutePath }.distinct()
        onUi(job) {
            if (!canListen || (stage != PhoneStage.Visible && stage != PhoneStage.Connecting)) answer.complete(false)
            else {
                offer = request
                receivePaths = destinations
                allianceCount = externalCount
                batch = UUID.randomUUID().toString()
                peer = request.sender
                code = verification
                if (trusted && unlocked()) {
                    automatic = true
                    stage = PhoneStage.Receiving
                    answer.complete(true)
                } else {
                    decision = answer
                    confirmDeadline = SystemClock.elapsedRealtime() + 60_000L
                    stage = PhoneStage.Confirm
                }
            }
        }
        val accepted = runBlocking { withTimeoutOrNull(60_000) { answer.await() } } == true
        answer.complete(false)
        onUi(job) {
            decision = null
            if (accepted) stage = PhoneStage.Receiving
        }
        if (accepted && !trusted && externalCount == 0 && trustAfterAccept && request.verifiedId != null) {
            trustSaveFailed = !trust.remember(request)
        }
        return accepted
    }

    fun decide(accept: Boolean, remember: Boolean = false) {
        if (stage == PhoneStage.Confirm && (!accept || canConfirm()) && decision?.isActive == true) {
            trustAfterAccept = accept && remember && allianceCount == 0 && code.isNotEmpty()
            decision?.complete(accept)
        }
    }

    val canReselect get() = stage == PhoneStage.Failed && files.isNotEmpty()
    val canReceiveAgain get() = !fromTile && deadline > 0L &&
        (stage == PhoneStage.Failed || stage == PhoneStage.Done)

    private fun describeInterruption() {
        if (desktopSend) {
            if (desktopResults.isNotEmpty()) notice += "\n已交给 $peer ${desktopResults.size} 项，剩余 ${files.size} 项未发送。"
            partial = desktopResults.isNotEmpty()
            return
        }
        if (files.isEmpty()) {
            if (received.isNotEmpty()) notice += "\n已保留 ${received.size} 个文件"
            return
        }
        if (allianceSend && pending.isNotEmpty()) {
            val attempted = (pending.size + savedCount).coerceAtMost(files.size)
            notice += "\n$attempted 项已开始传输，请向对方核对。剩余 ${files.size - attempted} 项未发送。"
            releasePrefix(attempted)
            partial = true
            return
        }
        val remaining = phoneRemainder(files.size, savedCount, committingIndex)
        if (remaining.skip == 0) return
        val uncertain = files.getOrNull(remaining.saved)?.text("name")
        notice += "\n已确认 ${remaining.saved} 项，${remaining.uncertain} 项待核对，${remaining.notSent} 项未发送。"
        if (remaining.uncertain > 0) notice += "\n请先核对「$uncertain」，补发时会跳过它。"
        releasePrefix(remaining.skip)
        partial = true
    }

    private fun releasePrefix(count: Int) {
        val finished = files.take(count)
        files = files.drop(count)
        scope.launch(Dispatchers.IO) { sources.release(finished) }
    }

    fun reselect() {
        if (needsAddress) stopTransfer()
        if (!canReselect) return
        // A verified recipient stays pinned on a partial retry. Explicit
        // reselection is still available if the other phone has changed.
        shortcut = if (partial) receiverId?.let { PhoneShortcut(it, peer) } else null
        ++epoch
        notice = ""
        targets = emptyList()
        code = ""
        index = 0
        bytes = 0L
        savedCount = 0
        committingIndex = null
        receiverId = null
        partial = false
        allianceSend = false
        offeredToVendor = false
        addressFallback = null
        systemShareNotice = ""
        addressRequest = null
        desktopSend = false
        desktopResults = emptyList()
        resultTitle = ""
        stage = PhoneStage.Choose
    }

    fun stopTransfer() {
        if (stage !in setOf(PhoneStage.Sending, PhoneStage.Receiving, PhoneStage.Waiting, PhoneStage.Connecting)) return
        ++epoch
        operation?.cancel()
        addressRequest?.answer?.cancel()
        addressRequest = null
        notice = "已停止传输"
        describeInterruption()
        failCurrent(notice)
        stage = PhoneStage.Failed
    }

    // SO_TIMEOUT only bounds reads. Also close a blocked write, or an active stream on cancellation.
    private suspend fun connected(socket: Socket, action: () -> Unit) = coroutineScope {
        socket.use {
            socket.tcpNoDelay = true
            lastActivity = SystemClock.elapsedRealtime()
            val watchdog = launch(Dispatchers.IO) {
                try {
                    while (SystemClock.elapsedRealtime() - lastActivity < 90_000) delay(1000)
                } finally { socket.close() }
            }
            try {
                ensureActive()
                action()
            } finally { watchdog.cancel() }
        }
    }

    private fun onUi(job: Job, action: () -> Unit) = runBlocking(Dispatchers.Main.immediate) {
        job.ensureActive()
        action()
    }

    private fun progress(job: Job, i: Int, count: Long, saved: File?, incoming: Boolean, external: PhoneItem? = null) {
        lastActivity = SystemClock.elapsedRealtime()
        if (incoming && saved != null) context.indexReceivedFile(saved)
        var completed: ShareRow? = null
        onUi(job) {
            if (external != null) allianceItem = external
            val item = external ?: offer?.items?.get(i)
            val name = item?.name ?: files[i].text("name")
            val size = item?.size ?: files[i].number("sizeBytes")
            val id = "phone-$batch-$i"
            val prefix = if (incoming) "file_transfer_" else "phone_transfer_"
            index = i
            bytes = count
            stage = if (incoming) PhoneStage.Receiving else PhoneStage.Sending
            val row = mapOf("taskId" to id, "transferId" to id, "deviceName" to peer,
                "batchId" to batch, "saveConfirmed" to (saved != null && !allianceSend),
                "name" to if (incoming && saved != null) saved.name else name,
                "bytesTransferred" to count, "totalBytes" to size,
                "localFilePath" to if (incoming && saved != null) saved.path else "",
                "event" to prefix + if (saved == null) "progress" else "completed")
            if (saved == null) pending[id] = row else pending.remove(id)
            if (saved != null) {
                savedCount++
                committingIndex = null
                if (incoming) received = received + saved
            }
            if (fromTile) {
                if (saved != null) completed = row
                else if (HingeNativeConnectionEvents.isAttached()) HingeNativeConnectionEvents.emit(row)
            } else model?.recordTransfer(row, live = false)
        }
        completed?.let { HingeNativeConnectionBroker.saveReceipt(context, it) }
    }

    private fun failCurrent(error: String) {
        pending.values.forEach {
            val prefix = if (it.text("event").startsWith("file_")) "file_transfer_" else "phone_transfer_"
            val state = when {
                prefix == "phone_transfer_" && (committingIndex != null || allianceSend) -> "unconfirmed"
                error.startsWith("已停止") || error.startsWith("已取消") -> "cancelled"
                else -> "failed"
            }
            val row = it + mapOf("event" to prefix + state, "error" to error)
            if (fromTile) HingeNativeConnectionEvents.emit(row) else model?.recordTransfer(row, live = false)
        }
        pending.clear()
    }

    fun close() {
        ++epoch
        visibilityTimer?.cancel()
        visibilityTimer = null
        deadline = 0L
        confirmDeadline = 0L
        decision?.complete(false)
        decision = null
        addressRequest?.answer?.cancel()
        operation?.cancel()
        operation = null
        failCurrent("已取消")
        val unused = files
        if (unused.isNotEmpty()) scope.launch(Dispatchers.IO) { sources.release(unused) }
        files = emptyList()
        targets = emptyList()
        shortcut = null
        offer = null
        peer = ""
        pin = ""
        invitation.set(null)
        trustAfterAccept = false
        trustSaveFailed = false
        automatic = false
        allianceCount = 0
        enhancedReceive = false
        senderBrand = null
        allianceItem = null
        connection = ""
        code = ""
        received = emptyList()
        desktopResults = emptyList()
        desktopSend = false
        committingIndex = null
        receiverId = null
        allianceSend = false
        offeredToVendor = false
        addressFallback = null
        systemShareNotice = ""
        addressRequest = null
        partial = false
        resultTitle = ""
        receivePaths = emptyList()
        viaShare = false
        notice = ""
        index = 0
        savedCount = 0
        bytes = 0L
        stage = PhoneStage.Idle
    }
}
