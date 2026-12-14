@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
package com.hinge.office

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** MTA WLAN metadata only. This unauthenticated vendor format must never grant Hinge trust. */
@RequiresApi(29)
internal class AllianceLanHandshake(status: JSONObject) {
    private val pair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private val key: SecretKeySpec
    init {
        check(status.opt("state") == 0) { "对方设备正忙或不支持局域网互传" }
        val encoded = status.opt("key") as? String ?: throw IOException("对方未提供互传密钥")
        val bytes = Base64.getDecoder().decode(encoded)
        require(PhoneP256.canonical(bytes)) { "不支持对方的互传密钥格式" }
        val remote = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(remote, true)
            generateSecret()
        }
        require(secret.size == 32)
        key = SecretKeySpec(Base64.getEncoder().encode(secret), 0, 16, "AES")
        secret.fill(0)
    }

    private fun transform(data: ByteArray, mode: Int): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(mode, key, IvParameterSpec("0102030405060708".toByteArray()))
        return cipher.doFinal(data)
    }

    private fun field(text: String) = Base64.getEncoder()
        .encodeToString(transform(text.toByteArray(), Cipher.ENCRYPT_MODE))

    fun offer(name: String, count: Int, mime: String): ByteArray {
        require(count in 1..256)
        var title = PhoneRadioFrame.clean(name).ifBlank { "Hinge" }
        while (title.toByteArray().size > 31 || title.lastOrNull()?.isHighSurrogate() == true)
            title = title.dropLast(1)
        val kind = mime.takeIf { it.length in 3..80 && '/' in it && it.all { c -> c.code in 33..126 } } ?: "file/*"
        return JSONObject().apply {
            put("pv", 4)
            put("isFast", 0)
            put("key", Base64.getEncoder().encodeToString(pair.public.encoded))
            put("version", field("10014"))
            put("device_name", field(title))
            put("number", field(count.toString()))
            put("type", field(kind))
            put("random_code", field(""))
        }.toString().toByteArray().also { require(it.size <= 512) { "蓝牙互传信息过长" } }
    }

    fun endpoint(address: Inet4Address, port: Int): ByteArray {
        require(port in 1024..65534 && address.isSiteLocalAddress)
        return JSONObject().put("wlan", "wlan").put("ip", field(checkNotNull(address.hostAddress)))
            .put("port", field(port.toString())).toString().toByteArray()
    }

    fun peer(data: ByteArray, expected: Inet4Address? = null): Inet4Address {
        require(data.size in 1..512)
        val text = data.decodeToString(throwOnInvalidSequence = true)
        if (text == "3" || text == "cancel") throw IOException("对方未接收本次分享")
        val response = JSONObject(text)
        if (expected == null) {
            check(response.has("wlan") && !response.has("wlan_accept")) { "对方不支持局域网互传" }
        } else {
            check(response.opt("wlan_accept") == true) { "对方无法连接此 Wi-Fi，请确认两部手机在同一网络" }
        }
        val field = response.opt("ip") as? String ?: throw IOException("对方未提供局域网地址")
        val ip = transform(Base64.getDecoder().decode(field), Cipher.DECRYPT_MODE)
            .decodeToString(throwOnInvalidSequence = true)
        // No DNS lookups or abbreviated forms from an untrusted GATT message.
        val octets = ip.split('.')
        require(octets.size == 4)
        val address = InetAddress.getByAddress(ByteArray(4) { index ->
            val value = octets[index].toIntOrNull()
            require(value != null && value in 0..255 && value.toString() == octets[index])
            value.toByte()
        }) as Inet4Address
        require(address.isSiteLocalAddress && (expected == null || expected == address)) {
            "对方的局域网地址无效或已变化"
        }
        return address
    }
}

@RequiresApi(29)
@SuppressLint("MissingPermission") // radioGranted is checked before connecting to the selected peer.
internal object PhoneAllianceLan {
    private val readId = PhoneRadioFrame.shortUuid("9897")
    private val writeId = PhoneRadioFrame.shortUuid("9896")
    private val notifyId = PhoneRadioFrame.shortUuid("9898")
    private val clientConfig = PhoneRadioFrame.shortUuid("2902")

    internal fun select(links: List<PhoneLink>, gateways: Set<InetAddress>, address: Inet4Address): PhoneLink {
        if (address.isSiteLocalAddress && address !in gateways && links.none { it.local == address }) {
            links.filter { it.accepts(address) }.maxByOrNull { it.prefix }?.let { return it }
        }
        throw IOException("系统互传需要两部手机连接同一可互访的 Wi-Fi")
    }

    private fun route(context: Context, peer: Inet4Address? = null): PhoneLink {
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val links = mutableListOf<PhoneLink>()
        val gateways = mutableSetOf<InetAddress>()
        for (network in manager.allNetworks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val props = manager.getLinkProperties(network) ?: continue
            props.routes.mapNotNullTo(gateways) { it.gateway }
            for (address in props.linkAddresses) {
                val ip = address.address as? Inet4Address ?: continue
                if (ip.isSiteLocalAddress && PhoneLink.eligible(ip, address.prefixLength))
                    links.add(PhoneLink(ip, address.prefixLength, network))
            }
        }
        if (peer == null) return links.firstOrNull() ?: throw IOException("请先连接与对方相同的 Wi-Fi")
        check(NetworkInterface.getByInetAddress(peer) == null) { "对方返回了本机地址" }
        return select(links, gateways, peer)
    }

    suspend fun negotiate(context: Context, device: BluetoothDevice, port: Int, name: String,
                          count: Int, mime: String, onCandidate: (InetAddress) -> Unit = {}): InetAddress {
        require(context.radioGranted(false)) { "请允许附近设备权限" }
        require(port in 1024..65534)
        route(context)
        val client = Client()
        val gatt = device.connectGatt(context.applicationContext, false, client, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("无法连接对方的互传服务")
        try {
            val (channel, write) = withTimeoutOrNull(22_000) { client.prepare(gatt) }
                ?: throw IOException("蓝牙互传协商超时，请重新选择手机")
            client.send(gatt, write, channel.offer(name, count, mime))
            val peer = channel.peer(client.notification(60_000))
            val local = route(context, peer)
            // Some receivers establish TLS before their final GATT response. Caller must
            // wait for this function to return before sending file metadata or content.
            onCandidate(peer)
            client.send(gatt, write, channel.endpoint(local.local, port))
            channel.peer(client.notification(20_000), peer)
            val current = route(context, peer)
            check(local.local == current.local && local.network == current.network) { "Wi-Fi 已变化，请重新发送" }
            return peer
        } finally {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    private enum class Step { Connected, Mtu, Services, Read, Subscribed, Written }

    private class Client : BluetoothGattCallback() {
        // A notification can arrive before the characteristic write callback.
        private val notifications = Channel<ByteArray>(8)
        private val results = Channel<Pair<Step, ByteArray>>(8)

        private fun disconnect() {
            val failure = IOException("对方的蓝牙互传连接已中断")
            results.close(failure)
            notifications.close(failure)
        }

        private fun complete(step: Step, status: Int, data: ByteArray = byteArrayOf()) {
            if (status != BluetoothGatt.GATT_SUCCESS || data.size > 512 ||
                results.trySend(step to data.copyOf()).isFailure) disconnect()
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) complete(Step.Connected, status)
            else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) disconnect()
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = complete(Step.Mtu, status)
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = complete(Step.Services, status)

        private fun read(characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (characteristic.uuid == readId) complete(Step.Read, status, value)
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                          value: ByteArray, status: Int) = read(characteristic, value, status)

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                          status: Int) = read(characteristic, characteristic.value ?: byteArrayOf(), status)

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == clientConfig) complete(Step.Subscribed, status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (characteristic.uuid == writeId) complete(Step.Written, status)
        }

        private fun changed(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid != notifyId) return
            if (value.size !in 1..512 || notifications.trySend(value.copyOf()).isFailure) disconnect()
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                             value: ByteArray) = changed(characteristic, value)

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) =
            changed(characteristic, characteristic.value ?: byteArrayOf())

        private suspend fun await(step: Step, started: Boolean = true): ByteArray {
            if (!started) throw IOException("无法启动蓝牙互传操作")
            while (true) {
                val (event, data) = results.receive()
                if (event == step) return data
                if (event != Step.Mtu) throw IOException("蓝牙互传响应顺序异常")
            }
        }

        suspend fun prepare(gatt: BluetoothGatt): Pair<AllianceLanHandshake, BluetoothGattCharacteristic> {
            await(Step.Connected)
            if (gatt.requestMtu(517)) await(Step.Mtu)
            await(Step.Services, gatt.discoverServices())
            val service = gatt.services.singleOrNull { svc ->
                listOf(readId, writeId, notifyId).all { svc.getCharacteristic(it) != null }
            } ?: throw IOException("对方未开启支持的局域网互传服务")
            val read = checkNotNull(service.getCharacteristic(readId))
            val notify = checkNotNull(service.getCharacteristic(notifyId))
            val write = checkNotNull(service.getCharacteristic(writeId))
            val data = await(Step.Read, gatt.readCharacteristic(read))
            val channel = AllianceLanHandshake(JSONObject(data.decodeToString(throwOnInvalidSequence = true)))
            check(gatt.setCharacteristicNotification(notify, true)) { "无法订阅互传响应" }
            // Some vendor stacks deliver updates without exposing a CCC descriptor.
            notify.getDescriptor(clientConfig)?.let { ccc ->
                val value = if (notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                val started = if (Build.VERSION.SDK_INT >= 33) gatt.writeDescriptor(ccc, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS else {
                    ccc.value = value
                    gatt.writeDescriptor(ccc)
                }
                await(Step.Subscribed, started)
            }
            return channel to write
        }

        suspend fun send(gatt: BluetoothGatt, write: BluetoothGattCharacteristic, payload: ByteArray) {
            val mode = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            val started = if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(write, payload, mode) == android.bluetooth.BluetoothStatusCodes.SUCCESS else {
                write.writeType = mode
                write.value = payload
                gatt.writeCharacteristic(write)
            }
            withTimeoutOrNull(8_000) { await(Step.Written, started) } ?: throw IOException("发送蓝牙互传请求超时")
        }

        suspend fun notification(timeoutMs: Long): ByteArray =
            withTimeoutOrNull(timeoutMs) {
                var message = notifications.receive()
                while (message.size == 1 && message[0].toInt() in 48..50) message = notifications.receive()
                message
            } ?: throw IOException("等待对方确认互传超时")
    }
}
