package com.hinge.office

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.net.RouteInfo
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.time.YearMonth
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** An existing LAN desktop must not silently switch to the VPN's private route. */
@Suppress("DEPRECATION")
internal fun bindLocalDesktop(context: Context, socket: Socket) {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
    val networks = cm.allNetworks
    if (networks.none { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }) return
    val network = (listOfNotNull(cm.boundNetworkForProcess) + networks).firstOrNull {
        val caps = cm.getNetworkCapabilities(it) ?: return@firstOrNull false
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }
    checkNotNull(network) { "请连接局域网，或从公网远控入口连接" }.bindSocket(socket)
}

/** Only created after an explicit, foreground confirmation. Never part of LAN peer history. */
internal class TunnelRoute private constructor(
    val host: String, private val network: Network?, val relayPeer: String? = null,
) {
    val port get() = if (relayPeer == null) PORT else 443
    private val bytes = AtomicLong()
    val sessionBytes get() = bytes.get()
    fun record(count: Long) { bytes.addAndGet(count) }

    fun bind(context: Context, socket: Socket) {
        requireCurrent(context)
        checkNotNull(network).bindSocket(socket)
    }

    fun requireCurrent(context: Context) {
        if (relayPeer != null) {
            check(DesktopRelayStore.configured(context, relayPeer)) { "公网配置已清除，请在局域网重新打开电脑桌面" }
        } else {
            check(network != null && vpn(context, host) == network) { "私网连接已变化，请检查 WARP 并重新确认连接" }
        }
    }

    companion object {
        const val PORT = 52839

        // The real endpoint and key are opened on the transport thread only.
        fun relay(context: Context, peer: String): TunnelRoute {
            check(DesktopRelayStore.configured(context, peer)) { "请在局域网重新打开电脑桌面，同步公网配置" }
            return TunnelRoute("127.0.0.1", null, peer)
        }

        fun select(context: Context, host: String): TunnelRoute {
            require(host == host.trim() && WakeOnLan.isLanAddress(host)) { "请输入电脑的私有 IPv4 地址" }
            return TunnelRoute(host, checkNotNull(vpn(context, host)) {
                "未找到通往此地址的 VPN 路由。请连接 Cloudflare One 并检查分流设置。"
            })
        }

        // A process-wide physical LAN binding can coexist with an app-accessible VPN.
        // Never fall back to the process default when selecting or losing a route.
        @Suppress("DEPRECATION")
        private fun vpn(context: Context, host: String): Network? {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val address = InetAddress.getByName(host)
            return cm.allNetworks.singleOrNull { network ->
                if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true)
                    return@singleOrNull false
                val best = cm.getLinkProperties(network)?.routes?.filter { it.matches(address) }
                    ?.maxByOrNull { it.destination.prefixLength } ?: return@singleOrNull false
                Build.VERSION.SDK_INT < 33 || best.type == RouteInfo.RTN_UNICAST
            }
        }
    }
}

internal const val GB = 1_000_000_000L
internal data class TunnelUsage(val month: YearMonth, val used: Long, val budget: Long) {
    val remaining get() = (budget - used).coerceAtLeast(0)
    val fraction get() = if (budget == 0L) 0f else (used.toFloat() / budget).coerceIn(0f, 1f)
    val overBudget get() = budget > 0 && used >= budget
    fun add(count: Long, now: YearMonth) =
        copy(month = now, used = (if (now == month) used else 0L) + count)
}

internal fun trafficSize(bytes: Long): String = when {
    bytes >= GB -> String.format(Locale.ROOT, "%.2f GB", bytes.toDouble() / GB)
    bytes >= 1_000_000 -> String.format(Locale.ROOT, "%.1f MB", bytes / 1e6)
    bytes > 0 -> "${(bytes + 999) / 1000} KB"
    else -> "0 MB"
}

/** Counts Hinge bytes inside TLS in both directions. Not a VPN, ISP or Cloudflare billing counter. */
internal object TunnelTraffic {
    private fun prefs(context: Context) = context.getSharedPreferences("desktop_tunnel", Context.MODE_PRIVATE)

    fun address(context: Context, peer: String) = prefs(context).getString("address.$peer", null).orEmpty()
    fun saveAddress(context: Context, peer: String, host: String?) {
        prefs(context).edit().putString("address.$peer", host).apply()
    }

    @Synchronized
    fun read(context: Context, month: YearMonth = YearMonth.now()): TunnelUsage {
        val store = prefs(context)
        val used = if (store.getString("month", "") == month.toString()) store.getLong("used", 0) else 0
        return TunnelUsage(month, used, store.getLong("budget", 0))
    }

    fun configure(context: Context, budget: Long) {
        require(budget in 0..99999 * GB)
        prefs(context).edit().putLong("budget", budget).apply()
    }

    @Synchronized
    fun record(context: Context, count: Long): TunnelUsage {
        val month = YearMonth.now()
        val usage = read(context, month).add(count, month)
        if (count > 0) prefs(context).edit().putString("month", month.toString())
            .putLong("used", usage.used).apply()
        return usage
    }
}

internal class DesktopByteCounter {
    private val total = AtomicLong()
    fun drain(): Long = total.getAndSet(0)
    fun input(source: InputStream) = object : FilterInputStream(source) {
        override fun read(): Int = super.read().also { if (it >= 0) total.incrementAndGet() }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) total.addAndGet(it.toLong()) }
    }
    fun output(destination: OutputStream) = object : FilterOutputStream(destination) {
        override fun write(b: Int) { destination.write(b); total.incrementAndGet() }
        override fun write(b: ByteArray, off: Int, len: Int) {
            destination.write(b, off, len)
            total.addAndGet(len.toLong())
        }
    }
}
