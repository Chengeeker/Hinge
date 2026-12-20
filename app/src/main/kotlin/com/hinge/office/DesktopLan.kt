package com.hinge.office

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress

// VPNs can inherit the Wi-Fi transport. A Direct group belongs to its own transfer.
internal fun isPhysicalLan(capabilities: NetworkCapabilities): Boolean =
    !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P) &&
        (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))

/** Prefer the peer's directly attached LAN when both Wi-Fi and Ethernet are active. */
@Suppress("DEPRECATION")
internal fun ConnectivityManager.desktopNetworks(peer: InetAddress? = null): List<Network> {
    val networks = allNetworks.filter { getNetworkCapabilities(it)?.let(::isPhysicalLan) == true }
    if (peer == null || networks.size < 2) return networks
    return networks.filter { network ->
        getLinkProperties(network)?.routes.orEmpty().any { route ->
            !route.isDefaultRoute && route.gateway?.isAnyLocalAddress != false && route.matches(peer)
        }
    }.ifEmpty { networks }
}

internal fun LinkAddress.desktopBroadcast(): InetAddress? {
    val ipv4 = address as? Inet4Address ?: return null
    if (prefixLength !in 1..30) return null
    val broadcast = ipv4.address
    for (bit in prefixLength until 32) {
        broadcast[bit / 8] = (broadcast[bit / 8].toInt() or (1 shl (7 - bit % 8))).toByte()
    }
    return InetAddress.getByAddress(broadcast)
}

// Some OEMs expose their own hotspot as a local interface without an Android Network.
@Suppress("DEPRECATION")
internal fun Context.desktopTethers(peer: InetAddress? = null): List<PhoneLink> {
    val links = runCatching { PhoneDiscovery(this).links() }.getOrElse { return emptyList() }
    if (peer != null && links.any { it.local == peer || (it.network != null && it.accepts(peer)) }) return emptyList()
    val candidates = links.filter { it.network == null }
    if (candidates.isEmpty()) return emptyList()
    val manager = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
    val managed = runCatching {
        manager.allNetworks.flatMap { manager.getLinkProperties(it)?.linkAddresses.orEmpty() }.map { it.address }
    }.getOrElse { return emptyList() }
    return candidates.filterNot { it.local in managed }
}

internal fun List<PhoneLink>.desktopTetherFor(peer: InetAddress?): PhoneLink? {
    if (peer == null || any { it.local == peer }) return null
    return singleOrNull { it.network == null && it.accepts(peer) }
}
