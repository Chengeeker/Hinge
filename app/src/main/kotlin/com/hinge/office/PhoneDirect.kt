package com.hinge.office

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class DirectGroup(val name: String, val password: String) {
    init {
        require(name.length <= 32 && name.matches(Regex("DIRECT-[a-zA-Z0-9]{2}.*")) &&
            name.none { it.isISOControl() } && name.toByteArray().size <= 32 &&
            name.toByteArray().decodeToString() == name) { "无效的 Wi-Fi 直连名称" }
        require(password.length in 8..63 && password.all { it in ' '..'~' }) { "无效的 Wi-Fi 直连密码" }
    }

    override fun toString() = "DirectGroup(redacted)"

    companion object {
        fun fresh(vivo: Boolean = false): DirectGroup {
            val random = SecureRandom()
            fun hex(size: Int) = buildString(size) {
                repeat(size) { append("0123456789abcdef"[random.nextInt(16)]) }
            }
            return DirectGroup("DIRECT-" + hex(if (vivo) 9 else 16), hex(32))
        }
    }
}

// A group can be replaced while our Activity is in the background. Never unconditionally
// remove the device's current group or cancel another application's negotiation.
internal data class DirectIdentity(val name: String?, val hosting: Boolean, val iface: String?) {
    // A partially redacted snapshot is neither permission to remove nor proof of release.
    fun gone(current: DirectIdentity?) = current == null || hosting != current.hosting ||
        !current.name.isNullOrBlank() && name != current.name ||
        !iface.isNullOrBlank() && !current.iface.isNullOrBlank() && iface != current.iface
}

internal class DirectAttempt(val group: DirectGroup, val hosting: Boolean, val vendor: Boolean = false) {
    fun canUseCompatibleGroup(supported: () -> Boolean) = hosting && vendor && supported()

    var accepted = false
    var established: DirectIdentity? = null
    val expected get() = established ?: DirectIdentity(group.name, hosting, null)
    private var submitted: CompletableDeferred<Boolean>? = null

    // Cancelling the caller of createGroup does not withdraw its request from Android.
    // Cleanup must see its result even if the connecting coroutine has already exited.
    fun track(reply: (Int?) -> Unit): (Int?) -> Unit {
        val result = CompletableDeferred<Boolean>()
        submitted = result
        return { reason ->
            if (submitted === result && !result.isCompleted) {
                accepted = reason == null
                result.complete(accepted)
                reply(reason)
            }
        }
    }

    fun matches(current: DirectIdentity?): Boolean =
        accepted && current != null && current.name == group.name && current.hosting == hosting &&
            (established == null || established == current)

    fun canCancel(current: DirectIdentity?) =
        accepted && !hosting && established == null && current == null

    // Called on the channel's looper with a single deadline for the entire cleanup.
    suspend fun release(current: suspend () -> DirectIdentity?, remove: suspend () -> Unit,
                        cancel: suspend () -> Boolean): Boolean {
        if (!(submitted?.await() ?: accepted)) return true
        var live = current()
        // onSuccess only acknowledges initiation. The host may not be visible yet.
        while (hosting && established == null && live == null) {
            delay(100)
            live = current()
        }
        if (canCancel(live)) {
            val cancelled = cancel()
            live = current()
            if (live == null) return cancelled
        }
        if (!matches(live) || live?.iface.isNullOrBlank()) return expected.gone(live)
        established = live
        remove()
        // Likewise, removeGroup's callback does not prove the interface disappeared.
        // Never send a second removal, particularly if another group replaced ours.
        while (!expected.gone(current())) delay(100)
        return true
    }
}

internal fun directHostMac(owner: String?, groupBssid: String?) =
    directOwnerMac(owner) ?: directOwnerMac(groupBssid)

internal fun directOwnerMac(raw: String?): String? {
    val mac = raw?.lowercase() ?: return null
    if (!mac.matches(Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")) ||
        mac == "02:00:00:00:00:00" || mac == "00:00:00:00:00:00" ||
        (mac.take(2).toInt(16) and 1) != 0) return null
    return mac
}

internal class DirectPath(private val links: List<PhoneLink>, val mac: String?) {
    fun accepts(address: InetAddress, local: InetAddress? = null) =
        links.none { it.local == address } &&
            links.any { (local == null || it.local == local) && it.accepts(address) }

    fun sourceFor(owner: Inet4Address): PhoneLink? {
        if (links.any { it.local == owner }) return null
        return links.filter { it.accepts(owner) }.maxByOrNull { it.prefix }
    }

    companion object {
        fun read(iface: String, mac: String?): DirectPath? {
            val device = NetworkInterface.getByName(iface) ?: return null
            if (!device.isUp || device.isLoopback || device.isPointToPoint) return null
            val links = device.interfaceAddresses.mapNotNull {
                val ip = it.address as? Inet4Address ?: return@mapNotNull null
                val prefix = it.networkPrefixLength.toInt()
                if (PhoneLink.eligible(ip, prefix)) PhoneLink(ip, prefix) else null
            }
            return if (links.isEmpty()) null else DirectPath(links, directOwnerMac(mac))
        }
    }
}

// Some Android builds expose a P2P Network, others only expose the group's
// interface. Select the source of this socket only. A lost route must fail closed.
internal fun PhoneLink.directSocket(): Socket {
    val socket = network?.socketFactory?.createSocket() ?: Socket()
    try {
        socket.bind(InetSocketAddress(local, 0))
        return socket
    } catch (failure: Exception) {
        runCatching { socket.close() }
        throw failure
    }
}

/** One temporary group per transfer. Only the framework channel and its callbacks use Main.
 * Wi-Fi Direct stays local to the sockets involved, with no process-wide network binding.
 */
internal class PhoneDirect(context: Context) : Closeable {
    private val app = context.applicationContext
    private val used = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val disconnected = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Boolean>()
    private var unresolved: DirectIdentity? = null
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var attempt: DirectAttempt? = null
    @Volatile private var hostPath: DirectPath? = null

    suspend fun host(vivo: Boolean = false, vendor: Boolean = false): DirectGroup {
        val group = DirectGroup.fresh(vivo)
        hostPath = establish(DirectAttempt(group, true, vendor)).first
        return group
    }

    suspend fun join(group: DirectGroup): Pair<Inet4Address, PhoneLink> {
        val request = DirectAttempt(group, false)
        val (path, host) = establish(request)
        val owner = host ?: throw IOException("未取得 Wi-Fi 直连地址")
        val source = path.sourceFor(owner) ?: throw IOException("未取得本次 Wi-Fi 直连的网络接口")
        val network = withContext(Dispatchers.IO) { groupNetwork(request.established?.iface, source.local) }
        return owner to PhoneLink(source.local, source.prefix, network)
    }

    @Suppress("DEPRECATION")
    private fun groupNetwork(iface: String?, local: Inet4Address): Network? {
        if (iface.isNullOrEmpty()) return null
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return null
        return manager.allNetworks.firstOrNull { network ->
            val properties = manager.getLinkProperties(network) ?: return@firstOrNull false
            if (properties.interfaceName != iface || properties.linkAddresses.none { it.address == local })
                return@firstOrNull false
            val caps = manager.getNetworkCapabilities(network) ?: return@firstOrNull false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }

    fun ownerMac(): String? = if (closed.get()) null else hostPath?.mac

    fun supportsAddressLookup() = !closed.get() && hostPath != null &&
        attempt?.let { it.hosting && it.vendor && directDeviceAvailable(it.established?.iface) } == true

    @RequiresApi(29)
    suspend fun authorizedOwnerMac(): String? {
        if (!supportsAddressLookup()) return null
        requireCurrentHost()
        return DirectAddressAccess.read()
    }

    // The system can retire an idle group while a system prompt is visible.
    @RequiresApi(29)
    @SuppressLint("MissingPermission")
    suspend fun requireCurrentHost(): Int = withContext(Dispatchers.Main.immediate) {
        val service = manager ?: throw IOException("本次直连已结束，请重新选择设备")
        val ch = channel ?: throw IOException("本次直连已结束，请重新选择设备")
        val current = withTimeoutOrNull(2500L) {
            query<WifiP2pGroup?> { reply -> service.requestGroupInfo(ch) { reply(it) } }
        }
        if (current == null || !current.isGroupOwner || attempt?.matches(current.identity()) != true || closed.get())
            throw IOException("本次直连已结束，请重新选择设备")
        current.frequency
    }

    fun acceptsClient(address: InetAddress, localAddress: InetAddress? = null): Boolean =
        !closed.get() && hostPath?.accepts(address, localAddress) == true

    private suspend fun establish(request: DirectAttempt): Pair<DirectPath, Inet4Address?> {
        if (Build.VERSION.SDK_INT < 29 || !app.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            throw IOException("此设备不支持自动直连，请连接同一 Wi-Fi")
        }
        if (!used.compareAndSet(false, true) || closed.get()) throw IOException("本次直连已结束，请重新选择设备")
        try {
            return withContext(Dispatchers.Main.immediate) {
                if (closed.get()) throw IOException("已停止直连")
                val result = withTimeoutOrNull(if (request.hosting) 18_000L else 35_000L) {
                    connect(request)
                } ?: throw IOException("Wi-Fi 直连超时，请让两部手机靠近后重试")
                if (closed.get()) throw IOException("已停止直连")
                result
            }
        } catch (_: SecurityException) {
            close()
            throw IOException(if (Build.VERSION.SDK_INT >= 33) "请允许访问附近设备" else "请允许精确位置权限并打开定位")
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    // Only poll during group formation. Starting in Android 10 the corresponding broadcasts
    // are non-sticky. Querying both snapshots also handles a connection completed before onSuccess.
    @RequiresApi(29)
    @SuppressLint("MissingPermission") // Checked per OS version below, revocation handled by establish().
    private suspend fun connect(request: DirectAttempt): Pair<DirectPath, Inet4Address?> {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        if (app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) throw SecurityException()
        val service = app.getSystemService(WifiP2pManager::class.java)
            ?: throw IOException("设备无法使用 Wi-Fi 直连")
        val ch = service.initialize(app, Looper.getMainLooper()) { disconnected.complete(Unit) }
            ?: throw IOException("系统未能启动 Wi-Fi 直连")
        manager = service
        channel = ch
        val state = query<Int> { reply -> service.requestP2pState(ch) { reply(it) } }
        if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) throw IOException("请先开启 Wi-Fi，再重试直连")

        suspend fun info() = query<WifiP2pInfo?> { reply -> service.requestConnectionInfo(ch) { reply(it) } }
        suspend fun current() = query<WifiP2pGroup?> { reply -> service.requestGroupInfo(ch) { reply(it) } }
        if (info()?.groupFormed != false || current() != null) {
            throw IOException("已有 Wi-Fi 直连连接使用中，请稍后重试")
        }

        // A legacy-only group may have no public owner address. Use Android's
        // mixed R1/R2 group for vendor senders while still admitting R1 clients.
        val compatible = request.canUseCompatibleGroup {
            Build.VERSION.SDK_INT >= 36 && runCatching {
                service.isWiFiDirectR2Supported && service.isPccModeSupported
            }.getOrDefault(false)
        }
        fun config(mixed: Boolean) = WifiP2pConfig.Builder()
            .setNetworkName(request.group.name)
            .setPassphrase(request.group.password)
            .enablePersistentMode(false)
            .apply {
                if (mixed && Build.VERSION.SDK_INT >= 36)
                    setPccModeConnectionType(WifiP2pConfig.PCC_MODE_CONNECTION_TYPE_LEGACY_OR_R2)
            }.build()
        attempt = request
        suspend fun submit(config: WifiP2pConfig) = query<Int?> { reply ->
            val done = request.track(reply)
            val callback = object : WifiP2pManager.ActionListener {
                override fun onSuccess() = done(null)
                override fun onFailure(reason: Int) = done(reason)
            }
            if (request.hosting) service.createGroup(ch, config, callback) else service.connect(ch, config, callback)
        }
        val first = submit(config(compatible))
        val reason = if (compatible && first != null && first != WifiP2pManager.BUSY &&
            info()?.groupFormed == false && current() == null) submit(config(false)) else first
        if (request.vendor) HingeDiagnostics.from(app).log("phone_alliance", mapOf("step" to when {
            !compatible -> "send_group_legacy"
            first == null -> "send_group_compatible"
            else -> "send_group_compat_failed"
        }))
        if (reason != null) throw IOException(when (reason) {
            WifiP2pManager.P2P_UNSUPPORTED -> "此设备不支持 Wi-Fi 直连"
            WifiP2pManager.BUSY -> "系统的 Wi-Fi 直连正忙，请稍后重试"
            else -> "系统无法建立 Wi-Fi 直连，请检查 Wi-Fi 和附近设备权限"
        })

        while (true) {
            val status = info()
            if (status?.groupFormed == true) {
                val group = current()
                if (group != null) {
                    val identity = group.identity()
                    if (!request.matches(identity) || status.isGroupOwner != request.hosting) {
                        throw IOException("Wi-Fi 直连已变更，请重新选择设备")
                    }
                    val owner = status.groupOwnerAddress as? Inet4Address
                    val path = identity.iface?.takeIf { it.isNotBlank() }?.let { iface ->
                        request.established = identity
                        // Wi-Fi Direct R2 can expose a session-scoped group address even
                        // when the system redacts this phone's device address.
                        val bssid = if (request.hosting && Build.VERSION.SDK_INT >= 36)
                            runCatching { group.groupOwnerBssid?.toString() }.getOrNull() else null
                        val mac = directHostMac(group.owner?.deviceAddress, bssid)
                        withContext(Dispatchers.IO) { DirectPath.read(iface, mac) }
                    }
                    // On the host the framework may redact the owner IP and MAC.
                    if (path != null && (request.hosting || (owner != null && path.accepts(owner)))) {
                        return path to owner
                    }
                }
            }
            delay(350)
        }
    }

    private suspend fun <T> query(send: ((T) -> Unit) -> Unit): T {
        if (closed.get() || disconnected.isCompleted) throw IOException("Wi-Fi 直连已中断")
        val answer = CompletableDeferred<T>()
        send { answer.complete(it) }
        return select {
            disconnected.onAwait { throw IOException("Wi-Fi 直连已中断") }
            answer.onAwait { it }
        }
    }

    private fun WifiP2pGroup.identity() = DirectIdentity(networkName, isGroupOwner, getInterface())

    @SuppressLint("MissingPermission")
    private suspend fun snapshot(service: WifiP2pManager, ch: WifiP2pManager.Channel): DirectIdentity? {
        while (true) {
            val group = CompletableDeferred<WifiP2pGroup?>()
            service.requestGroupInfo(ch) { group.complete(it) }
            group.await()?.let { return it.identity() }
            val info = CompletableDeferred<WifiP2pInfo?>()
            service.requestConnectionInfo(ch) { info.complete(it) }
            if (info.await()?.groupFormed == false) return null
            delay(100)
        }
    }

    private suspend fun action(start: (WifiP2pManager.ActionListener) -> Unit): Boolean {
        val done = CompletableDeferred<Boolean>()
        start(object : WifiP2pManager.ActionListener {
            override fun onSuccess() { done.complete(true) }
            override fun onFailure(reason: Int) { done.complete(false) }
        })
        return done.await()
    }

    /** Wait outside the transfer job before handing the radio to a system sharing activity. */
    suspend fun awaitRelease(): Boolean {
        if (!released.isCompleted) return withTimeoutOrNull(4_000L) { released.await() } == true
        if (released.await() || Build.VERSION.SDK_INT < 29) return true
        // A prior cleanup timed out or lost the channel. Retry by observing only.
        return withTimeoutOrNull(2_000L) {
            withContext(Dispatchers.Main.immediate) {
                val old = unresolved ?: return@withContext true
                try {
                    val service = app.getSystemService(WifiP2pManager::class.java) ?: return@withContext false
                    val ch = service.initialize(app, Looper.getMainLooper(), null) ?: return@withContext false
                    try {
                        if (old.gone(snapshot(service, ch))) unresolved = null
                        unresolved == null
                    } finally {
                        runCatching { ch.close() }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: RuntimeException) {
                    false
                }
            }
        } == true
    }

    @SuppressLint("MissingPermission") // Recheck membership. Revocation falls back to closing our channel.
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        hostPath = null
        disconnected.complete(Unit)
        if (Build.VERSION.SDK_INT < 29 || !used.get()) {
            released.complete(true)
            return
        }
        CoroutineScope(Dispatchers.Main.immediate).launch {
            val service = manager
            val ch = channel
            val request = attempt
            var clear = request == null
            try {
                if (request != null && service != null && ch != null) {
                    clear = withTimeoutOrNull(2_500L) {
                        request.release(
                            current = { snapshot(service, ch) },
                            remove = { action { service.removeGroup(ch, it) } },
                            cancel = { action { service.cancelConnect(ch, it) } },
                        )
                    } == true
                }
            } catch (_: RuntimeException) {
                // Channel closed or permission revoked during cleanup.
            } finally {
                if (!clear) unresolved = request?.expected
                runCatching { ch?.close() }
                channel = null
                manager = null
                attempt = null
                released.complete(clear)
            }
        }
    }
}
