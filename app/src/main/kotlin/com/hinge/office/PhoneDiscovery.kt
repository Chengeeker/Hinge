package com.hinge.office

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal data class PhoneTarget(
    val name: String,
    val pin: String,
    val address: InetAddress,
    val port: Int,
    val network: Network? = null,
    val hint: String = "",
    val local: Inet4Address? = null,
) {
    // A tethering interface may have no Android Network. Keep the probe's source IP in either case.
    fun currentLink(links: List<PhoneLink>): PhoneLink? {
        if (links.any { it.local == address }) return null
        return links.singleOrNull { it.local == local && it.network == network && it.accepts(address) }
    }

    fun openSocket(discovery: PhoneDiscovery): Socket =
        checkNotNull(currentLink(discovery.links())) { "网络已切换，请重新选择设备" }.directSocket()
}

/** Only a discovery hint. PhoneWire must independently verify the complete signed receiver key. */
internal fun receiverHint(id: String, token: String): String {
    if (id.isBlank() || token.length < 8) return ""
    val input = "Hinge shortcut 1/" + id + "/" + token.take(8)
    return PhoneRadioFrame.hex(java.security.MessageDigest.getInstance("SHA-256").digest(input.toByteArray()).copyOf(4))
}

internal fun PhoneShortcut.matches(token: String, hint: String) =
    hint.isNotBlank() && receiverHint(id, token) == hint

/** Only direct IPv4 neighbours on a private Wi-Fi, Ethernet or tethering subnet. */
internal class PhoneLink(
    val local: Inet4Address,
    val prefix: Int,
    val network: Network? = null,
    gateways: List<InetAddress> = emptyList(),
) {
    private val mask = -1 shl (32 - prefix)
    private val first = ByteBuffer.wrap(local.address).int and mask
    private val last = first or mask.inv()

    fun accepts(peer: InetAddress): Boolean {
        if (peer !is Inet4Address || peer == local || !eligible(peer, prefix)) return false
        val value = ByteBuffer.wrap(peer.address).int
        return (value and mask) == first && value != first && value != last
    }

    val destinations = buildList {
        add(InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(last).array()))
        if (network != null) add(InetAddress.getByAddress(ByteArray(4) { -1 }))
        addAll(gateways.filter(::accepts))
    }.distinct()

    companion object {
        fun eligible(address: InetAddress, prefix: Int): Boolean =
            address is Inet4Address && (address.isSiteLocalAddress || address.isLinkLocalAddress) &&
                prefix in (when (address.address[0].toInt() and 255) {
                    10 -> 8
                    172 -> 12
                    else -> 16
                })..30
    }
}

/** The query contains no identity. Its padding bounds each unicast reply to the query size. */
internal object PhoneProbe {
    const val PORT = 52839
    const val SIZE = 320
    private val query = Regex("HPD1\\?([0-9a-f-]{36}) +")
    private val fingerprint = Regex("[0-9A-F]{64}")

    fun request(nonce: String) = "HPD1?$nonce".padEnd(SIZE).toByteArray()

    fun token(text: String): String? =
        if (text.length == SIZE) query.matchEntire(text)?.groupValues?.get(1) else null

    private fun label(name: String) = name.filterNot {
        it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029'
    }.trim().take(64).trimEnd().ifBlank { "Android 设备" }

    fun response(nonce: String, name: String, pin: String, port: Int, hint: String = ""): ByteArray {
        require(fingerprint.matches(pin) && port in 1024..65535)
        if (nonce.startsWith("d2-") && hint.matches(Regex("[0-9A-F]{8}")))
            return "HPD2!$nonce\n$pin\n$port\n${label(name)}\n$hint".toByteArray()
        return "HPD1!$nonce\n$pin\n$port\n${label(name)}".toByteArray()
    }

    fun target(text: String, nonce: String, source: InetAddress, link: PhoneLink): PhoneTarget? {
        if (!link.accepts(source) || text.length > SIZE) return null
        val fields = text.split('\n', limit = 5)
        val modern = fields.size == 5 && fields[0] == "HPD2!$nonce" && nonce.startsWith("d2-") &&
            fields[4].matches(Regex("[0-9A-F]{8}"))
        if (!modern && (fields.size != 4 || fields[0] != "HPD1!$nonce")) return null
        if (!fingerprint.matches(fields[1])) return null
        val port = fields[2].toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
        if (fields[3] != label(fields[3])) return null
        // The peer cannot redirect a connection by putting another host in the payload.
        return PhoneTarget(fields[3], fields[1], source, port, link.network, if (modern) fields[4] else "", link.local)
    }
}

internal class PhoneTargets {
    private val seen = linkedMapOf<String, Pair<PhoneTarget, Long>>()

    fun update(now: Long, target: PhoneTarget? = null): List<PhoneTarget> {
        seen.entries.removeAll { now - it.value.second >= 5_000L }
        if (target != null && (target.pin in seen || seen.size < 32)) {
            seen[target.pin] = target to now
        }
        return seen.values.map { it.first }
    }
}

internal class PhoneReplyLimit {
    private val replied = mutableMapOf<InetAddress, Long>()

    fun allow(source: InetAddress, now: Long): Boolean {
        replied.entries.removeAll { now - it.value >= 1_000L }
        if (source in replied || replied.size >= 16) return false
        replied[source] = now
        return true
    }
}

/** Caller owns the foreground window. No service, process-wide network binding or persistent IDs. */
internal class PhoneDiscovery(context: Context) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    fun isLocalPeer(address: InetAddress): Boolean = links().forPeer(address) != null

    suspend fun scan(onTargets: (List<PhoneTarget>) -> Unit) {
        val targets = PhoneTargets()
        var shown = emptyList<PhoneTarget>()
        var retrying = false
        val packet = DatagramPacket(ByteArray(PhoneProbe.SIZE + 1), PhoneProbe.SIZE + 1)
        while (true) {
            coroutineContext.ensureActive()
            val nonce = "d2-" + UUID.randomUUID().toString().drop(3)
            val request = PhoneProbe.request(nonce)
            val sockets = mutableMapOf<PhoneLink, DatagramSocket>()
            val routes = links()
            try {
                var error: IOException? = null
                for (link in routes) {
                    coroutineContext.ensureActive()
                    try {
                        val socket = link.socket()
                        sockets[link] = socket
                        var sent = false
                        for (destination in link.destinations) {
                            try {
                                socket.send(DatagramPacket(request, request.size, destination, PhoneProbe.PORT))
                                sent = true
                            } catch (failure: IOException) {
                                // One broadcast route can fail while the hotspot gateway still works.
                                error = failure
                            }
                        }
                        if (!sent) sockets.remove(link)?.close()
                    } catch (failure: IOException) {
                        error = failure
                    }
                }
                // A switch to a local hotspot can invalidate the previous route mid-probe.
                if (sockets.isEmpty() && error != null) {
                    if (retrying) throw error
                    retrying = true
                    delay(350)
                    continue
                }
                retrying = false
                val until = now() + 1_400L
                do {
                    coroutineContext.ensureActive()
                    if (sockets.isEmpty()) delay(150)
                    var current = targets.update(now())
                    for ((link, socket) in sockets) {
                        coroutineContext.ensureActive()
                        val text = socket.read(packet) ?: continue
                        if (routes.any { it.local == packet.address }) continue
                        val target = PhoneProbe.target(text, nonce, packet.address, link) ?: continue
                        current = targets.update(now(), target)
                    }
                    if (current != shown) {
                        coroutineContext.ensureActive()
                        shown = current
                        onTargets(current)
                    }
                } while (now() < until)
            } finally {
                sockets.values.forEach { it.close() }
            }
        }
    }

    suspend fun advertise(name: String, pin: String, port: Int, hint: String = "") {
        coroutineContext.ensureActive()
        val limit = PhoneReplyLimit()
        val packet = DatagramPacket(ByteArray(PhoneProbe.SIZE + 1), PhoneProbe.SIZE + 1)
        var routes = links()
        var refresh = now() + 1_400L
        var retrying = false
        // A wildcard socket is required to receive subnet broadcasts. Reply on the matching LAN.
        DatagramSocket(PhoneProbe.PORT).use { listener ->
            listener.soTimeout = 150
            while (true) {
                coroutineContext.ensureActive()
                val text = listener.read(packet) ?: continue
                val token = PhoneProbe.token(text) ?: continue
                val source = packet.address
                if (packet.port < 1024) continue
                if (now() >= refresh) {
                    routes = links()
                    refresh = now() + 1_400L
                }
                val link = routes.forPeer(source) ?: continue
                if (!limit.allow(source, now())) continue
                val response = PhoneProbe.response(token, name, pin, port, hint)
                coroutineContext.ensureActive()
                try {
                    link.socket().use {
                        it.send(DatagramPacket(response, response.size, source, packet.port))
                    }
                    retrying = false
                } catch (failure: IOException) {
                    if (retrying) throw failure
                    retrying = true
                    refresh = now()
                }
            }
        }
    }

    private fun now() = System.nanoTime() / 1_000_000L

    private fun DatagramSocket.read(packet: DatagramPacket): String? {
        packet.length = packet.data.size
        try {
            receive(packet)
        } catch (_: SocketTimeoutException) {
            return null
        }
        if (packet.length > PhoneProbe.SIZE) return null
        return String(packet.data, 0, packet.length, Charsets.UTF_8)
    }

    private fun PhoneLink.socket(): DatagramSocket {
        val socket = DatagramSocket(InetSocketAddress(local, 0))
        try {
            network?.bindSocket(socket)
            socket.broadcast = true
            socket.soTimeout = 100
            return socket
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }

    private fun List<PhoneLink>.forPeer(source: InetAddress): PhoneLink? =
        if (any { it.local == source }) null else firstOrNull { it.accepts(source) }

    @Suppress("DEPRECATION")
    fun links(): List<PhoneLink> {
        val links = mutableListOf<PhoneLink>()
        manager?.let { cm ->
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue
                val properties = cm.getLinkProperties(network) ?: continue
                val gateways = properties.routes.mapNotNull { it.gateway }
                for (link in properties.linkAddresses) {
                    val ip = link.address as? Inet4Address ?: continue
                    if (PhoneLink.eligible(ip, link.prefixLength)) {
                        links += PhoneLink(ip, link.prefixLength, network, gateways)
                    }
                }
            }
        }
        // A phone's own tethering interface is usually absent from ConnectivityManager.
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: NullPointerException) {
            null // Android before API 31 can encounter a virtual interface without a parent.
        }
        val prefixes = listOf("wlan", "swlan", "ap", "softap", "wifi", "eth", "br", "rndis", "usb")
        for (iface in interfaces?.asSequence().orEmpty()) {
            if (prefixes.none { iface.name.startsWith(it, ignoreCase = true) } ||
                !iface.isUp || iface.isPointToPoint || iface.isLoopback) continue
            for (link in iface.interfaceAddresses) {
                val ip = link.address as? Inet4Address ?: continue
                val prefix = link.networkPrefixLength.toInt()
                if (PhoneLink.eligible(ip, prefix)) links += PhoneLink(ip, prefix)
            }
        }
        return links.distinctBy { it.local }.sortedByDescending { it.prefix }.take(8)
    }
}
