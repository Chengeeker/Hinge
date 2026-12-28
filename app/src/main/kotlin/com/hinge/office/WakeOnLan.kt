package com.hinge.office

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import org.json.JSONObject

internal data class WakeTarget(val mac: String, val address: String)

internal object WakeOnLan {
    private val macPattern = Regex("[0-9a-fA-F]{12}|[0-9a-fA-F]{2}([:-])[0-9a-fA-F]{2}(?:\\1[0-9a-fA-F]{2}){4}")
    private val octet = Regex("0|[1-9][0-9]{0,2}")

    fun normalizeMac(value: String): String? {
        val text = value.trim()
        if (!macPattern.matches(text)) return null
        val hex = text.replace(":", "").replace("-", "").uppercase()
        if (hex == "000000000000" || (hex.take(2).toInt(16) and 1) != 0) return null
        return hex.chunked(2).joinToString(":")
    }

    fun magicPacket(mac: String): ByteArray {
        val bytes = requireNotNull(normalizeMac(mac)) { "请输入电脑有线网卡的 MAC 地址" }
            .split(':').map { it.toInt(16).toByte() }
        return ByteArray(102) { if (it < 6) 0xff.toByte() else bytes[it % 6] }
    }

    // Only accept literal RFC 1918 addresses. Never resolve a name supplied by a peer.
    private fun parseAddress(value: String): Inet4Address? {
        val fields = value.split('.', limit = 5)
        if (fields.size != 4 || fields.any { !octet.matches(it) || it.toInt() > 255 }) return null
        val ip = InetAddress.getByAddress(ByteArray(4) { fields[it].toInt().toByte() }) as Inet4Address
        return ip.takeIf { it.isSiteLocalAddress }
    }

    fun isLanAddress(value: String) = parseAddress(value.trim()) != null

    /** Called only after the desktop certificate has been verified and pinned. */
    fun fromDesktop(reply: JSONObject, local: InetAddress?, remote: InetAddress?, tunnel: Boolean): WakeTarget? {
        if (tunnel || reply.optString("state") != "ready" ||
            reply.opt("canControl") != true || reply.opt("systemActions") != true) return null
        val info = reply.optJSONObject("wakeOnLan") ?: return null
        val mac = normalizeMac(info.optString("mac")) ?: return null
        val address = info.optString("address")
        val prefix = info.opt("prefixLength") as? Int ?: return null
        if (local !is Inet4Address || remote !is Inet4Address || parseAddress(address) != remote ||
            !PhoneLink.eligible(local, prefix) || !PhoneLink(local, prefix).accepts(remote)) return null
        return WakeTarget(mac, address)
    }

    fun trustedComputer(rows: List<Map<String, Any?>>, deviceId: String): Map<String, Any?>? =
        rows.singleOrNull { sameDeviceId(it.text("deviceId"), deviceId) }?.takeIf {
            val platform = it.text("platform")
            it.text("trustState") == "trusted" && (platform.isBlank() || platform.equals("windows", true))
        }

    fun withTarget(rows: List<Map<String, Any?>>, deviceId: String, target: WakeTarget?): List<Map<String, Any?>> {
        if (target != null) checkNotNull(trustedComputer(rows, deviceId)) { "请先在局域网连接并信任这台电脑" }
        return rows.map { row ->
            when {
                !sameDeviceId(row.text("deviceId"), deviceId) -> row
                target == null -> row - "wakeOnLan"
                else -> row + ("wakeOnLan" to mapOf("mac" to target.mac, "address" to target.address))
            }
        }
    }

    fun selectLink(links: List<PhoneLink>, address: String, preferredNetwork: android.net.Network? = null): PhoneLink {
        val ip = requireNotNull(parseAddress(address)) { "请输入电脑的局域网 IPv4 地址" }
        val matches = links.filter { it.accepts(ip) }
        require(matches.isNotEmpty() && links.none { it.local == ip }) {
            "请连接电脑所在的 Wi-Fi 或有线网络，并检查电脑的局域网地址"
        }
        matches.singleOrNull()?.let { return it }
        if (preferredNetwork != null) {
            val preferred = matches.filter { it.network == preferredNetwork }
            preferred.singleOrNull()?.let { return it }
            if (preferred.isNotEmpty() && preferred.map { it.destinations.first() }.distinct().size == 1) {
                return preferred.first()
            }
        }
        // Dual-Wi-Fi / Dual-STA (e.g. ColorOS 2.4G + 5G) or duplicate link entries can expose
        // multiple interfaces on the exact same broadcast subnet without any ambiguity.
        if (matches.map { it.destinations.first() }.distinct().size == 1) {
            return matches.first()
        }
        throw IllegalArgumentException("多个局域网与电脑地址匹配，请先断开多余的网络")
    }

    @Suppress("DEPRECATION")
    private fun links(context: Context): Pair<List<PhoneLink>, android.net.Network?> {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = manager.activeNetwork?.takeIf { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@takeIf false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        }
        val list = buildList {
            for (network in manager.allNetworks) {
                val caps = manager.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P) ||
                    !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue
                val properties = manager.getLinkProperties(network) ?: continue
                for (link in properties.linkAddresses) {
                    val ip = link.address as? Inet4Address ?: continue
                    if (ip.isSiteLocalAddress && PhoneLink.eligible(ip, link.prefixLength)) {
                        add(PhoneLink(ip, link.prefixLength, network))
                    }
                }
            }
        }.distinctBy { Triple(it.network, it.local, it.prefix) }
        return list to active
    }

    /** The computer IP only selects a local subnet. It is never a UDP destination. */
    fun send(context: Context, target: WakeTarget) {
        val data = magicPacket(target.mac)
        try {
            val (candidates, preferred) = links(context)
            val link = selectLink(candidates, target.address, preferred)
            DatagramSocket(InetSocketAddress(link.local, 0)).use { socket ->
                checkNotNull(link.network).bindSocket(socket)
                socket.broadcast = true
                val packet = DatagramPacket(data, data.size, link.destinations.first(), 9)
                socket.send(packet)
                // A repeated wake packet can be lost independently on Wi-Fi.
                repeat(2) { try { socket.send(packet) } catch (_: IOException) { return } }
            }
        } catch (error: IOException) {
            throw IOException("无法发送开机请求，请检查 Wi-Fi 和局域网访问权限", error)
        } catch (error: SecurityException) {
            throw IOException("请允许 Hinge 访问局域网后再试", error)
        }
    }
}
