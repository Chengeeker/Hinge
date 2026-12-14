package com.hinge.office

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import org.json.JSONObject
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/** One process socket. The service never retains an Activity or starts an active search. */
internal object DesktopDiscovery {
    val packets = UiDiscovery(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    private var owner: HingeNativeConnectionBroker? = null

    fun attachBroker(broker: HingeNativeConnectionBroker) {
        owner = broker
        packets.setReverseReceiver(broker::requestReverseConnection)
    }

    fun detachBroker(broker: HingeNativeConnectionBroker) {
        if (owner !== broker) return
        owner = null
        packets.setReverseReceiver(null)
    }
}

private fun discoverySocket(): DatagramSocket {
    fun bind(port: Int) = DatagramSocket(null).apply {
        try {
            reuseAddress = true
            broadcast = true
            bind(InetSocketAddress(port))
        } catch (e: Exception) {
            close()
            throw e
        }
    }
    return try { bind(52830) } catch (_: BindException) { bind(0) }
}

/** Mutate owners only on the main thread. receive() sleeps until a packet or close(), no timer. */
internal class UiDiscovery(
    private val scope: CoroutineScope,
    private val bind: () -> DatagramSocket = ::discoverySocket,
) {
    interface Observer {
        fun ready()
        fun stopped()
        fun failed(error: Exception)
        fun packet(peer: Map<String, Any?>, source: InetAddress)
    }

    private val binding = Mutex()
    private var listener: Job? = null
    @Volatile private var observer: Observer? = null
    @Volatile private var reverse: ((String, String, String) -> Unit)? = null
    @Volatile var socket: DatagramSocket? = null
        private set

    val hasUi get() = observer != null

    fun setReverseReceiver(receiver: ((String, String, String) -> Unit)?) {
        reverse = receiver
        updateListener()
    }

    fun attach(ui: Observer) {
        if (observer !== ui) {
            observer?.stopped()
            observer = ui
            if (socket != null) ui.ready()
        }
        updateListener()
    }

    fun detach(ui: Observer) {
        if (observer !== ui) return
        observer = null
        ui.stopped()
        updateListener()
    }

    private fun updateListener() {
        if (observer == null && reverse == null) {
            listener?.cancel()
            listener = null
            socket?.close()
            socket = null
            return
        }
        if (listener?.isActive == true) return
        listener = scope.launch {
            val main = coroutineContext.minusKey(Job)
            try {
                withContext(Dispatchers.IO) {
                    // A stop may arrive while bind is in progress. Always close the old socket
                    // before binding its replacement, even if it was never published to main.
                    binding.withLock {
                        bind().use { udp ->
                            withContext(main) {
                                socket = udp
                                observer?.ready()
                            }
                            val buffer = ByteArray(65_507)
                            while (isActive) {
                                val packet = DatagramPacket(buffer, buffer.size)
                                udp.receive(packet)
                                ensureActive()
                                val text = String(buffer, 0, packet.length, Charsets.UTF_8)
                                if (observer == null && !text.contains("\"targetDeviceId\"")) continue
                                val json = try {
                                    JSONObject(text)
                                } catch (_: JSONException) { continue }
                                val ui = observer
                                if (ui != null) {
                                    val peer = json.toMap()
                                    val delivered = withContext(main) {
                                        if (observer !== ui) false else {
                                            ui.packet(peer, packet.address)
                                            true
                                        }
                                    }
                                    if (delivered) continue
                                }
                                // The UI may have stopped between receive() and main-thread delivery.
                                if (json.opt("connectionRequested") == true &&
                                    json.optString("platform").equals("windows", true) &&
                                    json.opt("pairingRequired") != true) {
                                    val target = json.optString("targetDeviceId")
                                    val peer = json.optString("deviceId")
                                    if (target.length in 1..256 && peer.length in 1..256) {
                                        try {
                                            reverse?.invoke(target, peer, packet.address.hostAddress.orEmpty())
                                        } catch (_: java.util.concurrent.RejectedExecutionException) {
                                            // A concurrently stopped service has already shut down its scheduler.
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive) return@launch
                socket = null
                observer?.failed(e)
            }
        }
    }
}

/** Only the timer is cancelled. Already-dispatched transfers keep their independent lifetime. */
internal class PollingLoop(
    private val scope: CoroutineScope,
    private val intervalMs: Long,
    private val immediate: Boolean,
    private val poll: () -> Unit,
) {
    private var timer: Job? = null

    fun enable(enabled: Boolean) {
        if (!enabled) {
            timer?.cancel()
            timer = null
        } else if (timer?.isActive != true) {
            timer = scope.launch {
                if (immediate) poll()
                while (isActive) {
                    delay(intervalMs)
                    poll()
                }
            }
        }
    }
}

internal fun relayPollingEnabled(config: Map<String, Any?>) =
    config["enabled"] == true && config.text("deviceToken").isNotBlank()
