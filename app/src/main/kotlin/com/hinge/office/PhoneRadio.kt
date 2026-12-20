@file:Suppress("DEPRECATION")
package com.hinge.office

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal enum class RadioKind { Hinge, Alliance, Wlan }
internal data class RadioPeer(val device: BluetoothDevice, val kind: RadioKind, val label: String, val token: String,
                              val hint: String = "", val vivo: Boolean = false, val brandId: Int? = null)

internal class RadioInviteResult(val pin: String, val nativeVivo: Boolean, val easy: EasyShareSession?,
                                 val byNetworkName: Boolean)

internal fun radioPermissions(api: Int, receiving: Boolean): Array<String> = buildList {
    if (api >= 31) {
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(if (receiving) Manifest.permission.BLUETOOTH_ADVERTISE else Manifest.permission.BLUETOOTH_SCAN)
    }
    if (api >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    else if (api >= 29) {
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}.toTypedArray()

internal fun Context.canDirect() = Build.VERSION.SDK_INT >= 29 &&
    packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
    packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
internal fun Context.radioGranted(receiving: Boolean) = canDirect() &&
    radioPermissions(Build.VERSION.SDK_INT, receiving).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

internal class PhoneGattFragments {
    private val bytes = ByteArray(512)
    private var size = 0
    fun append(offset: Int, value: ByteArray): Boolean {
        if (offset != size || value.isEmpty() || value.size > bytes.size - size) return false
        value.copyInto(bytes, size)
        size += value.size
        return true
    }
    fun result() = bytes.copyOf(size)
}

@RequiresApi(29)
@SuppressLint("MissingPermission") // Checked at both entry points. Revocation only stops the radio path.
internal class PhoneRadio(private val context: Context) {
    private val manager get() = context.getSystemService(BluetoothManager::class.java)
    private val adapter get() = manager?.adapter?.takeIf { it.isEnabled }
        ?: throw IOException("请打开蓝牙，或使用同一 Wi-Fi")
    private val frame = PhoneRadioFrame

    // Log only protocol steps and sizes. Limit disk writes to distinct stages in this
    // window. Never put peers, advertisements, payloads or credentials in diagnostics.
    private val phases = ConcurrentHashMap.newKeySet<String>()
    private fun CoroutineScope.phase(step: String, size: Int? = null, status: Int? = null) {
        if (phases.size >= 24 || !phases.add(step)) return
        launch(Dispatchers.IO) {
            HingeDiagnostics.from(context).log("phone_alliance", mapOf(
                "step" to step, "bytes" to size, "status" to status))
        }
    }

    private fun CoroutineScope.peer(result: ScanResult, allowAlliance: Boolean): RadioPeer? {
        val record = result.scanRecord ?: return null
        fun field(uuid: UUID) = record.getServiceData(ParcelUuid(uuid))
        val data = field(frame.hinge)
        if (data != null && data.size in 4..13) {
            val label = frame.clean(String(data, 4, data.size - 4, Charsets.UTF_8)).ifBlank { "Hinge" }
            val hint = record.serviceUuids?.map { it.uuid }?.firstOrNull {
                it.mostSignificantBits == frame.hinge.mostSignificantBits &&
                    it.leastSignificantBits.ushr(32) == frame.hinge.leastSignificantBits.ushr(32)
            }?.toString()?.takeLast(8)?.uppercase().orEmpty()
            return RadioPeer(result.device, RadioKind.Hinge, label, frame.hex(data.copyOf(4)), hint)
        }
        if (!allowAlliance) return null
        val services = record.serviceUuids.orEmpty().map { it.uuid }
        val dataFields = record.serviceData.orEmpty()
        if (dataFields.isEmpty() && frame.alliance !in services) return null
        if (frame.alliance !in services && PhoneAllianceBeacon.shortService !in services &&
            field(PhoneAllianceBeacon.identity) == null && field(frame.name) == null) return null
        val fields = dataFields.mapKeys { it.key.uuid }
        if (frame.alliance in services || PhoneAllianceBeacon.shortService in services) {
            val name = fields[frame.name]
            phase(when {
                name != null -> "legacy_name"
                fields.values.any { it.size == 27 } -> "legacy_vendor_name"
                else -> "legacy_partial"
            }, name?.size)
        }
        fields[PhoneAllianceBeacon.identity]?.let { phase("wlan_beacon", it.size) }
        val found = PhoneAllianceBeacon.parse(services, fields, record.deviceName) ?: return null
        phase(when {
            found.kind == RadioKind.Wlan -> "found_wlan"
            found.vivo -> "found_vivo"
            else -> "found_direct"
        })
        return RadioPeer(result.device, found.kind, found.label, found.token, vivo = found.vivo, brandId = found.brandId)
    }

    suspend fun scan(alliance: Boolean, balanced: Boolean = false, show: (List<RadioPeer>) -> Unit) = coroutineScope {
        require(context.radioGranted(false))
        val scanner = adapter.bluetoothLeScanner ?: throw IOException("蓝牙搜索暂不可用")
        val found = ConcurrentHashMap<Pair<BluetoothDevice, RadioKind>, Pair<RadioPeer, Long>>()
        val failure = CompletableDeferred<Unit>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val row = runCatching { peer(result, alliance) }.getOrNull() ?: return
                val id = row.device to row.kind
                if (found.size < 32 || found.containsKey(id)) found[id] = row to SystemClock.elapsedRealtime()
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }
            override fun onScanFailed(errorCode: Int) {
                if (alliance) phase("scan_failed", status = errorCode)
                failure.complete(Unit)
            }
        }
        val filters = buildList {
            add(ScanFilter.Builder().setServiceUuid(ParcelUuid(frame.hinge), ParcelUuid(UUID(-1L, -1L shl 32))).build())
            if (alliance) {
                add(ScanFilter.Builder().setServiceUuid(ParcelUuid(frame.alliance)).build())
                add(ScanFilter.Builder().setServiceUuid(ParcelUuid(PhoneAllianceBeacon.shortService)).build())
                add(ScanFilter.Builder().setServiceData(ParcelUuid(PhoneAllianceBeacon.identity), byteArrayOf()).build())
                add(ScanFilter.Builder().setServiceData(ParcelUuid(frame.name), byteArrayOf()).build())
            }
        }
        try {
            val mode = if (balanced) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_LATENCY
            val extended = alliance && adapter.isLeExtendedAdvertisingSupported
            val settings = ScanSettings.Builder().setScanMode(mode).setLegacy(!extended).build()
            // Some controllers filter on the primary advertisement before its scan
            // response is available. Match in software only while the chooser is open.
            val activeFilters = if (alliance && !balanced) emptyList() else filters
            scanner.startScan(activeFilters, settings, callback)
            if (alliance) phase(if (extended) "scan_extended" else "scan_legacy")
            var shown = emptyList<RadioPeer>()
            while (isActive) {
                if (failure.isCompleted) throw IOException("蓝牙搜索未启动，请稍后再试")
                val now = SystemClock.elapsedRealtime()
                found.forEach { (key, value) -> if (now - value.second > 8500) found.remove(key, value) }
                val rows = found.values.map { it.first }.sortedBy { it.label }
                if (rows != shown) { shown = rows; show(rows) }
                delay(400)
            }
        } finally { runCatching { scanner.stopScan(callback) } }
    }

    /** Only the selected peer gets the credentials of this temporary group. */
    suspend fun invite(peer: RadioPeer, group: DirectGroup, port: Int, senderId: String,
                       senderName: String, fileCount: Int, publicAddress: String?,
                       currentFrequency: suspend () -> Int, serverPin: String?,
                       onName: (String) -> Unit = {}): RadioInviteResult {
        require(context.radioGranted(false))
        val alliance = peer.kind == RadioKind.Alliance
        val vivo = alliance && peer.vivo
        val events = Channel<Pair<String, ByteArray>>(12)
        val callback = object : BluetoothGattCallback() {
            fun finish(step: String, status: Int, value: ByteArray = byteArrayOf()) {
                if (status == BluetoothGatt.GATT_SUCCESS) events.trySend(step to value)
                else events.close(IOException("蓝牙协商失败，请重试"))
            }
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) finish("open", status)
                else if (newState == BluetoothProfile.STATE_DISCONNECTED) events.close(IOException("蓝牙连接已断开"))
            }
            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) { finish("mtu", status) }
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) { finish("services", status) }
            @Deprecated("Older Android")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                finish("read", status, characteristic.value?.clone() ?: byteArrayOf())
            }
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                finish("read", status, value)
            }
            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                finish("write", status)
            }
        }
        suspend fun await(name: String): ByteArray {
            while (true) {
                val event = events.receive()
                if (event.first == name) return event.second
            }
        }
        val gatt = peer.device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("无法连接蓝牙设备")
        try {
            val (write, status) = withTimeoutOrNull(if (alliance) 45_000L else 20_000L) {
                if (alliance) phase("send_connect")
                await("open")
                if (alliance) phase("send_connected")
                if (vivo) delay(350)
                // A shared GATT link can already have an MTU. Don't spend the whole
                // invitation timeout waiting for a duplicate callback.
                if (gatt.requestMtu(512)) {
                    if (alliance) {
                        val answer = withTimeoutOrNull(3_000L) { await("mtu") }
                        phase(if (answer != null) "send_mtu" else "send_mtu_timeout")
                    } else await("mtu")
                }
                check(gatt.discoverServices()) { "无法读取对方的蓝牙服务" }
                await("services")
                if (alliance) phase("send_services")
                val service = gatt.getService(if (alliance) frame.legacy else frame.hinge)
                    ?: throw IOException("对方未开启对应的接收服务")
                val read = service.getCharacteristic(if (alliance) frame.state else frame.status)
                val write = service.getCharacteristic(if (alliance) frame.offer else frame.invite)
                check(read != null && write != null && gatt.readCharacteristic(read)) { "对方不支持当前互传协议" }
                val status = JSONObject(String(await("read"), Charsets.UTF_8))
                if (alliance) phase("send_status")
                write to status
            } ?: throw IOException(if (alliance) "蓝牙邀请超时。请确认对方已开启互传，并留意本机的系统访问提示。"
                else "蓝牙连接超时，请重新选择手机")
            if (!alliance) frame.clean(status.optString("name")).takeIf { it.isNotBlank() }?.let(onName)
            val pin = if (alliance) "" else status.getString("pin").also {
                check(it.startsWith(peer.token)) { "设备码已变化，请重新选择" }
            }
            // Never send the group details to a busy or keyless receiver.
            val keyed = (status.opt("key") as? String)?.isNotBlank() == true
            if (alliance && status.optInt("state", -1) != 0)
                throw IOException("对方尚未准备好接收，请稍后重试")
            if (!keyed) {
                if (alliance) coroutineScope { phase(if (status.has("key")) "send_invalid_key" else "send_original") }
                throw IOException("对方不支持加密交换直连信息，请让对方使用 Hinge 接收")
            }
            val easy = if (alliance && EasyShareFrame.enhanced(status))
                EasyShareSession.fresh(requireNotNull(serverPin)) else null
            // Easy Share joins by SSID. Only legacy peers may use an address
            // supplied by Android for this group, never one from a previous session.
            val mac = if (alliance && easy == null) directOwnerMac(publicAddress) else null
            val byName = alliance && mac == null
            val nativeVivo = frame.nativeVivo(vivo, status)
            if (nativeVivo) delay(600)
            val frequency = if (alliance) currentFrequency() else 0
            val details = if (nativeVivo) VivoOffer(senderName, fileCount, frequency) else null
            val keys = PhoneRadioKey()
            val data = if (easy != null) keys.writeEnhanced(status, group, port, senderId, easy)
                else keys.write(status, pin, group, port, mac, senderId, details, byNetworkName = byName)
            val packets = if (easy == null) listOf(data) else EasyShareFrame.split(data)
            return withTimeoutOrNull(10_000L) {
                if (nativeVivo) phase("send_native_vivo", data.size)
                write.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                if (byName) phase(if (easy == null) "send_by_name" else "send_easy_v2")
                for (packet in packets) {
                    write.value = packet
                    check(gatt.writeCharacteristic(write)) { "无法发送直连邀请，请确认对方仍在接收" }
                    await("write")
                }
                if (alliance) phase("send_invited")
                // The native receiver processes group setup asynchronously after
                // acknowledging the BLE write. Closing immediately loses the invite.
                if (nativeVivo) delay(750)
                RadioInviteResult(pin, nativeVivo, easy, byName)
            } ?: throw IOException("发送邀请超时，请重新选择手机")
        } finally {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    /** Close both advertisements and GATT before switching to a file-transfer session. */
    suspend fun listen(name: String, pin: String, hint: String, alliance: Boolean, onError: (String) -> Unit,
                       brandId: Int = 255, enhancedOnly: Boolean = false,
                       offer: (PhoneInvitation) -> Boolean): Unit = coroutineScope {
        require(context.radioGranted(true))
        val advertiser = adapter.bluetoothLeAdvertiser ?: throw IOException("本机无法发送蓝牙广播")
        val keys = PhoneRadioKey()
        val legacyKeys = if (alliance) PhoneRadioKey() else null
        val info = keys.status(pin, false, name)
        val legacyInfo = legacyKeys?.status("", true)
        val registered = Channel<Pair<UUID, Int>>(2)
        val fragments = mutableMapOf<BluetoothDevice, Pair<UUID, PhoneGattFragments>>()
        val messages = mutableMapOf<BluetoothDevice, Pair<Long, EasyShareFragments>>()
        val completed = AtomicBoolean()
        lateinit var server: BluetoothGattServer
        fun deliver(id: UUID, data: ByteArray): Boolean = runCatching {
            if (completed.get()) return false
            val other = id == frame.offer
            val key = if (other) legacyKeys ?: return false else keys
            val parsed = try {
                if (other) key.readVendorOffer(data) { stage -> phase(stage, data.size) }
                else key.read(data, pin, false)
            } catch (e: Exception) {
                if (other) {
                    phase("invite_invalid", data.size)
                    onError("互传联盟邀请格式不兼容，可让对方使用 Hinge 发送")
                }
                return false
            }
            if (other && enhancedOnly && parsed.easy == null) {
                onError("已开启「仅接收增强互传」，已拒绝普通系统互传邀请")
                return false
            }
            if (other) phase(when {
                parsed.easy != null -> "invite_easy_v2"
                parsed.needsLinkConsent -> "invite_needs_confirmation"
                else -> "invite_parsed"
            }, data.size)
            if (!completed.compareAndSet(false, true)) return false
            var accepted = false
            try { offer(parsed).also { accepted = it } }
            finally { if (!accepted) completed.set(false) }
        }.getOrDefault(false)
        // Android prepared writes assemble one characteristic value. Easy Share
        // can additionally split a single large v2 invitation over several values.
        fun packet(device: BluetoothDevice, id: UUID, value: ByteArray): Boolean {
            if (id != frame.offer) return deliver(id, value)
            val data = synchronized(fragments) {
                val now = SystemClock.elapsedRealtime()
                messages.entries.removeAll { now - it.value.first > 10_000L }
                if (messages.size >= 8 && device !in messages) return false
                val pending = messages.getOrPut(device) { now to EasyShareFragments() }
                try {
                    pending.second.append(value)?.also { messages.remove(device) } ?: return true
                } catch (_: IllegalArgumentException) {
                    messages.remove(device)
                    return false
                }
            }
            return deliver(id, data)
        }
        val callback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                registered.trySend(service.uuid to status)
            }
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) synchronized(fragments) {
                    fragments.remove(device)
                    messages.remove(device)
                }
            }
            override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
                                                       characteristic: BluetoothGattCharacteristic) {
                val data = when (characteristic.uuid) {
                    frame.status -> info
                    frame.state -> legacyInfo
                    else -> null
                }
                val bytes = data?.takeIf { offset in 0..it.size }?.let { it.copyOfRange(offset, it.size) }
                if (characteristic.uuid == frame.state) phase("status_read", bytes?.size)
                runCatching { server.sendResponse(device, requestId, if (bytes != null) 0 else 7, offset, bytes) }
            }
            override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int,
                    characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean, responseNeeded: Boolean,
                    offset: Int, value: ByteArray) {
                val id = characteristic.uuid
                val valid = id == frame.invite || (id == frame.offer && alliance)
                if (id == frame.offer) phase(if (preparedWrite) "invite_fragment" else "invite_write", value.size)
                val ok = valid && if (preparedWrite) synchronized(fragments) {
                    if (fragments.size >= 8 && !fragments.containsKey(device)) false else {
                        val item = fragments.getOrPut(device) { id to PhoneGattFragments() }
                        (item.first == id && item.second.append(offset, value)).also { if (!it) fragments.remove(device) }
                    }
                } else offset == 0 && packet(device, id, value)
                if (!ok) synchronized(fragments) { messages.remove(device) }
                if (responseNeeded) runCatching {
                    server.sendResponse(device, requestId, if (ok) 0 else 13, offset, if (preparedWrite && ok) value else null)
                }
            }
            override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
                val item = synchronized(fragments) { fragments.remove(device) }
                val ok = !execute || (item != null && packet(device, item.first, item.second.result()))
                if (!execute || !ok) synchronized(fragments) { messages.remove(device) }
                runCatching { server.sendResponse(device, requestId, if (ok) 0 else 13, 0, null) }
            }
        }
        server = manager?.openGattServer(context, callback) ?: throw IOException("蓝牙接收服务暂不可用")
        val ads = mutableListOf<AdvertiseCallback>()
        suspend fun register(legacy: Boolean) {
            val uuid = if (legacy) frame.legacy else frame.hinge
            val svc = BluetoothGattService(uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            svc.addCharacteristic(BluetoothGattCharacteristic(if (legacy) frame.state else frame.status,
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            svc.addCharacteristic(BluetoothGattCharacteristic(if (legacy) frame.offer else frame.invite,
                BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
            check(server.addService(svc) && withTimeoutOrNull(4000) { registered.receive() } == (uuid to 0)) {
                "无法注册接收服务"
            }
            val service = if (legacy) frame.alliance else UUID.fromString(frame.hinge.toString().dropLast(8) + hint)
            val ad = AdvertiseData.Builder().addServiceUuid(ParcelUuid(service))
            val reply = AdvertiseData.Builder()
            if (legacy) {
                val id = frame.allianceId(pin)
                val marker = frame.shortUuid((0x100 or brandId.coerceIn(0, 255)).toString(16).padStart(4, '0'))
                ad.addServiceData(ParcelUuid(marker), id.copyOf(6))
                reply.addServiceData(ParcelUuid(frame.name), frame.allianceName(id, name))
            } else reply.addServiceData(ParcelUuid(frame.hinge), frame.beacon(pin, name))
            val adCallback = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                    if (legacy) phase("advertising")
                }
                override fun onStartFailure(errorCode: Int) {
                    if (legacy) phase("advertising_failed", status = errorCode)
                    onError(if (legacy) "互传联盟广播不可用" else "蓝牙广播不可用，可使用同一 Wi-Fi")
                }
            }
            ads.add(adCallback)
            advertiser.startAdvertising(AdvertiseSettings.Builder().setConnectable(true)
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).build(), ad.build(), reply.build(), adCallback)
        }
        try {
            register(false)
            if (alliance) try { register(true) } catch (e: Exception) {
                ensureActive()
                onError("无法同时开启互传联盟广播")
            }
            awaitCancellation()
        } finally {
            ads.forEach { runCatching { advertiser.stopAdvertising(it) } }
            runCatching { server.close() }
        }
    }
}
