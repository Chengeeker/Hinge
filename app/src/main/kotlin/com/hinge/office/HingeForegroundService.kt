package com.hinge.office

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the native LAN listener, active TCP sessions and background
 * wake/resume lifecycle while the app is not in the foreground. When the
 * device is idle, it can enter low-power standby and retain only the
 * foreground-service status and wake entry. The notification is intentional:
 * Android requires a user-visible foreground service for this background
 * connection and wake lifecycle.
 */
class HingeForegroundService : Service() {
    private lateinit var nativeConnectionBroker: HingeNativeConnectionBroker
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiHighPerformanceLock: WifiManager.WifiLock? = null
    private var wifiLowLatencyLock: WifiManager.WifiLock? = null
    private var smsContentObserver: SmsContentObserver? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var boundNetwork: Network? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var cpuWakeLockTimed = false
    private val discoveryHandler = Handler(Looper.getMainLooper())
    private val discoveryExecutor = Executors.newSingleThreadExecutor()
    private val discoveryBeaconInFlight = AtomicBoolean(false)
    private var discoveryBeaconRunnable: Runnable? = null
    private val standbyHandler = Handler(Looper.getMainLooper())
    private var standbyCheckRunnable: Runnable? = null
    @Volatile
    private var activityForeground = false
    @Volatile
    private var lowPowerStandby = false
    @Volatile
    private var activeWindowUntilElapsed = 0L
    private var keepAliveOverlay: View? = null
    private var keepAliveOverlayManager: WindowManager? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        publishForegroundNotification()
        HingeDiagnostics.from(this).log("service_on_create")
        nativeConnectionBroker = HingeNativeConnectionBroker(this) {
            standbyHandler.post {
                if (current === this) {
                    activateConnectionWindow("session_active")
                }
            }
        }
        if (ENABLE_NATIVE_CONNECTION_BROKER) {
            nativeConnectionBroker.start()
            DesktopDiscovery.attachBroker(nativeConnectionBroker)
        } else {
            HingeDiagnostics.from(this).log("native_broker_disabled_using_dart_transport")
        }
        registerPhysicalNetworkCallback()
        smsContentObserver = SmsContentObserver(this)
        startStandbyMonitor()
        // The UI can only read receipts after the broker has restored its queues.
        current = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if ((intent == null || action == ACTION_WAKE || action == ACTION_START) && !HingeStandby.armed) {
            HingeBleWakeReceiver.start(this)
        }
        if (action == ACTION_STOP) {
            HingeDiagnostics.from(this).log("service_stop_requested")
            nativeConnectionBroker.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (ENABLE_NATIVE_CONNECTION_BROKER && action == ACTION_CONFIGURE) {
            nativeConnectionBroker.configure(
                mapOf(
                    "deviceId" to intent.getStringExtra("deviceId"),
                    "name" to intent.getStringExtra("name"),
                    "manufacturer" to intent.getStringExtra("manufacturer"),
                    "model" to intent.getStringExtra("model"),
                    "localPairingCode" to intent.getStringExtra("localPairingCode"),
                    "listenPort" to intent.getIntExtra("listenPort", SESSION_PORT),
                ),
            )
            activateConnectionWindow("configure")
        }

        if (action == ACTION_START || intent == null) {
            activateConnectionWindow("service_start")
        }

        if (ENABLE_NATIVE_CONNECTION_BROKER && action == ACTION_WAKE) {
            val reason = intent.getStringExtra(EXTRA_WAKE_REASON).orEmpty().ifEmpty { "companion" }
            val timeoutMs = if (reason == HingeCompanionManager.BLE_WAKE_REASON ||
                reason == HingeCompanionManager.BT_WAKE_REASON
            ) BLE_CPU_WAKE_MS else 0L
            activateConnectionWindow(reason, timeoutMs)
            nativeConnectionBroker.requestWake(reason)
        }

        refreshSmsContentObserver()

        publishForegroundNotification()
        // Keep desktop discovery available even when the activity is gone.
        broadcastDiscoveryBeacon()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Some OEM launchers treat a removed task as an app-stop gesture. The
        // foreground service is the connection owner, so explicitly schedule
        // it again instead of allowing the LAN session to disappear with the
        // last activity task.
        try {
            val restart = Intent(this, HingeForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(restart)
            } else {
                startService(restart)
            }
        } catch (_: Exception) {
            // The system may already be shutting the process down.
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        HingeDiagnostics.from(this).log("service_on_destroy")
        if (current === this) current = null
        if (::nativeConnectionBroker.isInitialized) {
            DesktopDiscovery.detachBroker(nativeConnectionBroker)
            nativeConnectionBroker.stop()
        }
        removeKeepAliveOverlay()
        discoveryBeaconRunnable?.let(discoveryHandler::removeCallbacks)
        discoveryBeaconRunnable = null
        standbyCheckRunnable?.let(standbyHandler::removeCallbacks)
        standbyCheckRunnable = null
        standbyHandler.removeCallbacksAndMessages(null)
        discoveryExecutor.shutdownNow()
        releaseCpuWakeLock()
        smsContentObserver?.close()
        smsContentObserver = null
        unregisterPhysicalNetworkCallback()
        releaseMulticastLock()
        releaseWifiLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun connectionBroker(): HingeNativeConnectionBroker = nativeConnectionBroker

    internal fun inStandby() = lowPowerStandby

    internal fun receiveCompanionWake(reason: String): Boolean {
        if (current !== this || !::nativeConnectionBroker.isInitialized ||
            (reason != HingeCompanionManager.BLE_WAKE_REASON && reason != HingeCompanionManager.BT_WAKE_REASON)
        ) return false
        return runCatching {
            activateConnectionWindow(reason, BLE_CPU_WAKE_MS)
            nativeConnectionBroker.requestWake(reason)
            HingeDiagnostics.from(this).log("companion_wake_in_process")
            true
        }.getOrDefault(false)
    }

    fun requestAdbWake(localId: String, peerId: String): String {
        if (!nativeConnectionBroker.acceptsAdbWake(localId, peerId)) return "rejected"
        standbyHandler.post {
            if (current !== this || !nativeConnectionBroker.acceptsAdbWake(localId, peerId)) return@post
            activateConnectionWindow("wireless_adb")
            nativeConnectionBroker.recoverAdbPeer(peerId)
        }
        return "accepted"
    }

    fun setActivityForeground(foreground: Boolean) {
        val returningToForeground = foreground && !activityForeground
        activityForeground = foreground
        if (foreground) {
            activateConnectionWindow("activity_foreground")
            if (returningToForeground) nativeConnectionBroker.revalidateForegroundSessions()
        } else {
            val deadline = SystemClock.elapsedRealtime() + HingeStandby.windowMs
            activeWindowUntilElapsed = if (HingeStandby.armed) deadline
                else maxOf(activeWindowUntilElapsed, deadline)
        }
        updateKeepAliveOverlay()
    }

    fun refreshOverlayPresence() {
        standbyHandler.post { updateKeepAliveOverlay() }
    }

    /** Refresh the existing service without a new start command, wake lock or reconnect. */
    internal fun standbyPolicyChanged() {
        if (current !== this || !::nativeConnectionBroker.isInitialized) return
        if (!HingeStandby.armed) nativeConnectionBroker.restoreNormalRetries()
        if (!lowPowerStandby) {
            activeWindowUntilElapsed = SystemClock.elapsedRealtime() + HingeStandby.windowMs
        }
        // Idle is event driven with or without the optional module.
        if (lowPowerStandby) {
            standbyCheckRunnable?.let(standbyHandler::removeCallbacks)
            standbyCheckRunnable = null
        } else startStandbyMonitor()
        updateKeepAliveOverlay()
        runCatching { publishForegroundNotification() }.onFailure {
            HingeDiagnostics.from(this).log("standby_notification_refresh_failed",
                mapOf("reason" to it.javaClass.simpleName))
        }
    }

    private fun publishForegroundNotification() {
        val notificationBuilder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        val notification = notificationBuilder
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(
                if (lowPowerStandby) "Hinge 已进入低功耗待命" else "Hinge 正在后台运行",
            )
            .setContentText(
                if (lowPowerStandby) "已绑定的电脑可尝试唤醒；点击通知可立即恢复连接"
                else "活动任务期间保持连接；空闲时降低后台活动",
            )
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(persistentNotificationEnabled())
            .setAutoCancel(!persistentNotificationEnabled())
            .setContentIntent(mainActivityIntent())
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun activateConnectionWindow(reason: String, cpuWakeTimeoutMs: Long = 0L) {
        activeWindowUntilElapsed = SystemClock.elapsedRealtime() + HingeStandby.windowMs
        startStandbyMonitor()
        acquireCpuWakeLock(cpuWakeTimeoutMs)
        acquireMulticastLock()
        acquireWifiLock()
        if (lowPowerStandby) {
            lowPowerStandby = false
            updateKeepAliveOverlay()
            nativeConnectionBroker.exitLowPowerStandby(reason)
            HingeDiagnostics.from(this).log(
                "low_power_standby_exited",
                mapOf("reason" to reason),
            )
            publishForegroundNotification()
        }
        startDiscoveryBeaconLoop()
        broadcastDiscoveryBeacon()
    }

    private fun startStandbyMonitor() {
        if (standbyCheckRunnable != null) return
        val runnable = object : Runnable {
            override fun run() {
                evaluateLowPowerStandby()
                if (lowPowerStandby) {
                    // All exit paths rearm this monitor in activateConnectionWindow().
                    standbyCheckRunnable = null
                    return
                }
                standbyHandler.postDelayed(this, STANDBY_CHECK_INTERVAL_MS)
            }
        }
        standbyCheckRunnable = runnable
        standbyHandler.postDelayed(runnable, STANDBY_CHECK_INTERVAL_MS)
    }

    private fun evaluateLowPowerStandby() {
        if (nativeConnectionBroker.hasActiveWork()) {
            // Leave a reconnect window after the last responsive session disappears.
            activeWindowUntilElapsed = SystemClock.elapsedRealtime() + HingeStandby.windowMs
            return
        }
        if (lowPowerStandby || activityForeground) return
        if (SystemClock.elapsedRealtime() < activeWindowUntilElapsed) return

        lowPowerStandby = true
        activeWindowUntilElapsed = 0L
        nativeConnectionBroker.enterLowPowerStandby()
        stopDiscoveryBeaconLoop()
        releaseCpuWakeLock()
        releaseMulticastLock()
        releaseWifiLock()
        publishForegroundNotification()
        updateKeepAliveOverlay()
        HingeDiagnostics.from(this).log("low_power_standby_entered")
    }

    private fun updateKeepAliveOverlay() {
        val enabled = HingeStandby.overlayKeepAliveEnabled(this)
        if (!shouldShowKeepAliveOverlay(
                enabled = enabled,
                permissionGranted = Settings.canDrawOverlays(this),
                activityForeground = activityForeground,
                lowPowerStandby = lowPowerStandby,
            )
        ) {
            removeKeepAliveOverlay()
            return
        }
        if (keepAliveOverlay != null) return

        val manager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            1,
            1,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 0f
        }
        // The overlay only raises process importance and must never intercept input.
        val view = View(this).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        runCatching { manager.addView(view, params) }
            .onSuccess {
                keepAliveOverlayManager = manager
                keepAliveOverlay = view
                HingeDiagnostics.from(this).log("keep_alive_overlay_shown")
            }
            .onFailure { error ->
                HingeDiagnostics.from(this).log(
                    "keep_alive_overlay_failed",
                    mapOf("reason" to error.javaClass.simpleName),
                )
            }
    }

    private fun removeKeepAliveOverlay() {
        val view = keepAliveOverlay ?: return
        runCatching { keepAliveOverlayManager?.removeViewImmediate(view) }
        keepAliveOverlay = null
        keepAliveOverlayManager = null
        HingeDiagnostics.from(this).log("keep_alive_overlay_removed")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "设备连接",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "提供 Hinge 的后台设备发现、连接恢复和唤醒入口"
                setShowBadge(false)
            },
        )
    }

    private fun mainActivityIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_WAKE
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE
            } else {
                0
            }
        return PendingIntent.getActivity(this, 0, intent, flags)
    }

    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        try {
            val wifiManager = applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifiManager.createMulticastLock("HingeBackgroundDiscovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            multicastLock = null
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {
            // The Wi-Fi adapter may disappear while the service is stopping.
        } finally {
            multicastLock = null
        }
    }

    private fun acquireWifiLock() {
        val wifiManager = try {
            applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        } catch (_: Exception) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            wifiLowLatencyLock?.isHeld != true
        ) {
            runCatching {
                wifiManager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "HingeConnectionLowLatency",
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.onSuccess { wifiLowLatencyLock = it }
                .onFailure { wifiLowLatencyLock = null }
        }
        // LOW_LATENCY is only effective while the screen is on and the
        // app is foreground. On Android 10-13 keep HIGH_PERF as the
        // screen-off/background companion lock. Android 14 deprecated
        // HIGH_PERF and maps it back to LOW_LATENCY, so do not request it
        // there.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            wifiHighPerformanceLock?.isHeld != true
        ) {
            runCatching {
                wifiManager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "HingeConnectionHighPerformance",
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.onSuccess { wifiHighPerformanceLock = it }
                .onFailure { wifiHighPerformanceLock = null }
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLowLatencyLock?.isHeld == true) wifiLowLatencyLock?.release()
            if (wifiHighPerformanceLock?.isHeld == true) wifiHighPerformanceLock?.release()
        } catch (_: Exception) {
            // Wi-Fi may be disabled while the service is being torn down.
        } finally {
            wifiLowLatencyLock = null
            wifiHighPerformanceLock = null
        }
    }

    /**
     * A foreground service keeps the process important, but it does not keep
     * the CPU executing while the screen is off. The native TCP broker and its
     * heartbeat timer otherwise stop making progress even though this service
     * notification remains visible. This lock is held only during an active
     * connection/wake window; low-power standby releases it while keeping the
     * foreground service and notification alive.
     */
    private fun acquireCpuWakeLock(timeoutMs: Long) {
        if (cpuWakeLock?.isHeld == true) {
            if (!cpuWakeLockTimed || timeoutMs > 0L) return
            releaseCpuWakeLock()
        }
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            cpuWakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "Hinge::Connection",
            ).apply {
                setReferenceCounted(false)
                if (timeoutMs > 0L) acquire(timeoutMs) else acquire()
            }
            cpuWakeLockTimed = timeoutMs > 0L
        } catch (_: Exception) {
            cpuWakeLock = null
        }
    }

    private fun releaseCpuWakeLock() {
        try {
            if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release()
        } catch (_: Exception) {
            // The power service may already be unavailable during teardown.
        } finally {
            cpuWakeLock = null
            cpuWakeLockTimed = false
        }
    }

    // Only desktop sockets select a LAN. A process default would also capture phone Direct sockets.
    private fun registerPhysicalNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        fun refresh(reason: String, lost: Network? = null) {
            // Route selection and delayed retries share the service's main-thread state.
            discoveryHandler.post {
                if (connectivityManager === manager && (lost == null || lost == boundNetwork)) {
                    refreshPhysicalNetwork(manager, reason, lost)
                }
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refresh("physical_network_available")
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                if (isPhysicalLan(capabilities)) {
                    refresh("physical_network_capabilities_changed")
                }
            }

            override fun onLost(network: Network) {
                refresh("physical_network_lost", network)
            }
        }
        try {
            manager.registerNetworkCallback(request, callback)
            connectivityManager = manager
            networkCallback = callback
            findPhysicalNetwork(manager)?.let { bindToPhysicalNetwork(manager, it) }
                ?: schedulePhysicalNetworkRefresh(manager, "service_network_unavailable")
        } catch (error: Exception) {
            if (networkCallback === callback) runCatching { manager.unregisterNetworkCallback(callback) }
            connectivityManager = null
            networkCallback = null
            HingeDiagnostics.from(this).log(
                "network_callback_register_failed",
                mapOf("reason" to error.javaClass.simpleName),
            )
        }
    }

    private fun unregisterPhysicalNetworkCallback() {
        val manager = connectivityManager
        val callback = networkCallback
        try {
            if (manager != null && callback != null) {
                manager.unregisterNetworkCallback(callback)
            }
            nativeConnectionBroker.onPhysicalNetworkLost(boundNetwork)
        } catch (_: Exception) {
            // The network service may already be unavailable during teardown.
        } finally {
            connectivityManager = null
            networkCallback = null
            boundNetwork = null
        }
    }

    private fun bindToPhysicalNetwork(
        manager: ConnectivityManager,
        network: Network,
    ) {
        if (boundNetwork == network) return
        if (manager.getNetworkCapabilities(network)?.let(::isPhysicalLan) != true) return
        boundNetwork = network
        nativeConnectionBroker.onPhysicalNetworkAvailable(network)
    }

    private fun refreshPhysicalNetwork(
        manager: ConnectivityManager,
        reason: String,
        lost: Network? = null,
    ) {
        val network = findPhysicalNetwork(manager, lost)
        if (network == null) {
            val previous = boundNetwork
            boundNetwork = null
            if (previous != null) {
                nativeConnectionBroker.onPhysicalNetworkLost(previous)
            }
            schedulePhysicalNetworkRefresh(manager, reason)
            return
        }
        if (network != boundNetwork) {
            bindToPhysicalNetwork(manager, network)
            broadcastDiscoveryBeacon()
        }
    }

    private fun schedulePhysicalNetworkRefresh(
        manager: ConnectivityManager,
        reason: String,
    ) {
        HingeDiagnostics.from(this).log(
            "physical_network_refresh_scheduled",
            mapOf("reason" to reason),
        )
        listOf(250L, 1_000L, 3_000L).forEach { delayMs ->
            discoveryHandler.postDelayed({
                if (current === this) {
                    findPhysicalNetwork(manager)?.takeIf { it != boundNetwork }?.let {
                        bindToPhysicalNetwork(manager, it)
                        broadcastDiscoveryBeacon()
                    }
                }
            }, delayMs)
        }
    }

    private fun findPhysicalNetwork(manager: ConnectivityManager, lost: Network? = null): Network? =
        sequenceOf(boundNetwork, manager.activeNetwork).filterNotNull().plus(manager.allNetworks.asSequence())
            .distinct().firstOrNull { candidate ->
                if (candidate == lost) return@firstOrNull false
                val capabilities = runCatching { manager.getNetworkCapabilities(candidate) }.getOrNull()
                capabilities != null && isPhysicalLan(capabilities)
            }

    private fun startDiscoveryBeaconLoop() {
        if (lowPowerStandby) return
        if (discoveryBeaconRunnable != null) return
        val runnable = object : Runnable {
            override fun run() {
                broadcastDiscoveryBeacon()
                discoveryHandler.postDelayed(this, DISCOVERY_BEACON_INTERVAL_MS)
            }
        }
        discoveryBeaconRunnable = runnable
        discoveryHandler.post(runnable)
    }

    private fun stopDiscoveryBeaconLoop() {
        discoveryBeaconRunnable?.let(discoveryHandler::removeCallbacks)
        discoveryBeaconRunnable = null
    }

    /** Announce only on the physical LAN that owns each source address. */
    private fun broadcastDiscoveryBeacon() {
        if (lowPowerStandby) return
        if (!discoveryBeaconInFlight.compareAndSet(false, true)) return
        discoveryExecutor.execute {
            try {
                val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val networks = manager.desktopNetworks()
                val tethers = desktopTethers()
                if (networks.isEmpty() && tethers.isEmpty()) return@execute
                val endpoints = networks.associateWith { network ->
                    manager.getLinkProperties(network)?.linkAddresses.orEmpty().filter { link ->
                        link.address is Inet4Address && !link.address.isLoopbackAddress &&
                            !link.address.isLinkLocalAddress
                    }
                }
                val locals = endpoints.values.flatten().map { it.address } + tethers.map { it.local }
                val payload = discoveryPayload(locals) ?: return@execute
                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                val all = InetAddress.getByName("255.255.255.255")
                for (link in tethers) {
                    runCatching {
                        DatagramSocket(InetSocketAddress(link.local, 0)).use { socket ->
                            socket.broadcast = true
                            for (target in link.destinations) sendDiscoveryPacket(socket, bytes, target)
                        }
                    }
                }
                for ((network, links) in endpoints) {
                    // Keep the limited broadcast even if the interface address is not available yet.
                    val sources = if (links.isEmpty()) listOf(null) else links
                    for (link in sources) {
                        try {
                            DatagramSocket(null).use { socket ->
                                socket.reuseAddress = true
                                socket.broadcast = true
                                socket.bind(if (link == null) InetSocketAddress(0) else InetSocketAddress(link.address, 0))
                                network.bindSocket(socket)
                                sendDiscoveryPacket(socket, bytes, all)
                                val broadcast = link?.desktopBroadcast()
                                if (broadcast != null && broadcast != all) sendDiscoveryPacket(socket, bytes, broadcast)
                            }
                        } catch (_: Exception) {
                            // Never retry on the default network if this LAN has gone away.
                        }
                    }
                }
            } catch (error: Exception) {
                HingeDiagnostics.from(this).log("discovery_network_failed", mapOf("reason" to error.javaClass.simpleName))
            } finally {
                discoveryBeaconInFlight.set(false)
            }
        }
    }

    private fun sendDiscoveryPacket(
        socket: DatagramSocket,
        bytes: ByteArray,
        target: InetAddress,
    ) {
        socket.send(DatagramPacket(bytes, bytes.size, target, DISCOVERY_PORT))
    }

    private fun discoveryPayload(locals: List<InetAddress>): JSONObject? {
        val identityFile = File(filesDir, "identity.json")
        val identity = try {
            if (!identityFile.isFile) return null
            JSONObject(identityFile.readText())
        } catch (_: Exception) {
            return null
        }

        val deviceId = identity.optString("deviceId").trim()
        if (deviceId.isEmpty()) return null

        val capabilities = JSONArray().apply {
            put("file_transfer")
            put("remote_control")
            put("backup")
        }
        val addresses = JSONArray().apply {
            locals.distinct().forEach { put(it.hostAddress) }
        }
        val appVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName
                ?.takeIf { it.isNotBlank() }
                ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
        return JSONObject().apply {
            put("version", appVersion)
            put("deviceId", deviceId)
            put("name", identity.optString("name", "Android 设备"))
            put("manufacturer", identity.optString("manufacturer"))
            put("model", identity.optString("model"))
            put("platform", "android")
            put("port", SESSION_PORT)
            put("discoveryPort", DISCOVERY_PORT)
            put("capabilities", capabilities)
            put("protocolVersion", PROTOCOL_VERSION)
            put("timestamp", System.currentTimeMillis() / 1000L)
            put("connectionRequested", false)
            put("automaticReconnect", false)
            put("addresses", addresses)
        }
    }

    private fun persistentNotificationEnabled(): Boolean = HingeStandby.persistentNotificationEnabled(this)

    private fun refreshSmsContentObserver() {
        val observer = smsContentObserver ?: return
        val canRead = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(android.Manifest.permission.READ_SMS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (SmsRelaySettings.isEnabled(this) && canRead) observer.start() else observer.stop()
    }

    companion object {
        // The service owns the receive core. A UI can attach after a headless wake.
        const val ENABLE_NATIVE_CONNECTION_BROKER = true
        private val ready = MutableStateFlow<HingeForegroundService?>(null)
        var current: HingeForegroundService?
            get() = ready.value
            set(value) { ready.value = value }

        internal suspend fun awaitCore(): HingeForegroundService? =
            withTimeoutOrNull(6_000L) { ready.first { it != null } }

        const val ACTION_START = "com.hinge.office.START_CONNECTION_SERVICE"
        const val ACTION_STOP = "com.hinge.office.STOP_CONNECTION_SERVICE"
        const val ACTION_CONFIGURE = "com.hinge.office.CONFIGURE_CONNECTION_SERVICE"
        const val ACTION_WAKE = "com.hinge.office.WAKE_CONNECTION_SERVICE"
        const val EXTRA_WAKE_REASON = "wakeReason"
        private const val CHANNEL_ID = "hinge_connection"
        private const val NOTIFICATION_ID = 52831
        private const val DISCOVERY_PORT = 52830
        private const val SESSION_PORT = 52831
        private const val PROTOCOL_VERSION = "0.1"
        private const val DISCOVERY_BEACON_INTERVAL_MS = 5_000L

        private const val BLE_CPU_WAKE_MS = 30_000L
        private const val STANDBY_CHECK_INTERVAL_MS = 15_000L
    }
}
