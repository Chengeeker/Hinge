package com.hinge.office

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

internal fun List<RadioPeer>.withoutDuplicates(lan: List<PhoneTarget>) = filterNot { peer ->
    when (peer.kind) {
        RadioKind.Hinge -> lan.any { it.pin.startsWith(peer.token) }
        RadioKind.Alliance -> any {
            it.kind == RadioKind.Hinge && PhoneRadioFrame.sameAdvertisement(peer.token, peer.label, it.token, it.label)
        }
        RadioKind.Wlan -> false
    }
}

/** A user-started, non-sticky window. No boot receiver, scheduled restart or second transfer protocol. */
class PhoneReceiveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val window = UUID.randomUUID().toString()
    private var session: PhoneShare? = null
    private var opening = false
    private var discovery: Job? = null
    private var ended = false
    private var lan by mutableStateOf<List<PhoneTarget>>(emptyList())
    private var ble by mutableStateOf<List<RadioPeer>>(emptyList())
    private var issue by mutableStateOf("")
    private val notifications get() = checkNotNull(getSystemService(NotificationManager::class.java))
    private var observer: androidx.compose.runtime.snapshots.ObserverHandle? = null

    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (window == intent.getStringExtra("window") && session?.stage == PhoneStage.Visible) finishWindow()
            else if (session == null && !PhoneTileSession.starting) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (session != null || opening) return START_NOT_STICKY
        opening = true
        try {
            if (Build.VERSION.SDK_INT >= 26) notifications.createNotificationChannel(
                NotificationChannel(PHONE_TILE_CHANNEL, TILE_TITLE, NotificationManager.IMPORTANCE_DEFAULT))
            val first = notification("正在开启附近发现", "最多可见 10 分钟")
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(ID, first)
        } catch (_: RuntimeException) {
            Toast.makeText(this, "系统限制了后台发现，请在 Hinge 打开接收文件", Toast.LENGTH_LONG).show()
            finishWindow()
            return START_NOT_STICKY
        }
        if (!PhoneTileSession.starting || !nearbyReady() || PhoneTileSession.local()?.active == true) {
            finishWindow()
            return START_NOT_STICKY
        }
        scope.launch {
            val name = withContext(Dispatchers.IO) {
                runCatching { HingeDeviceIdentity.loadOrCreate(applicationContext).text("name") }.getOrDefault(Build.MODEL)
            }
            if (!PhoneTileSession.starting || PhoneTileSession.local()?.active == true) {
                finishWindow()
                return@launch
            }
            val share = PhoneShare(applicationContext, scope, tileName = name)
            session = share
            PhoneTileSession.receiver = share
            PhoneTileSession.starting = false
            share.receive()
            share.visibility(true)
            observe(share)
        }
        return START_NOT_STICKY
    }

    private fun observe(share: PhoneShare) {
        // A tile can cold-start the process before a Compose window installs its snapshot pump.
        val handler = android.os.Handler(mainLooper)
        observer = Snapshot.registerGlobalWriteObserver {
            handler.post { Snapshot.sendApplyNotifications() }
        }
        Snapshot.sendApplyNotifications()
        scope.launch {
            snapshotFlow { share.stage to share.pin }.collect { (stage, pin) ->
                if (stage == PhoneStage.Visible && pin.isNotEmpty() && discovery == null) {
                    discovery = discover(share, pin)
                } else if (stage != PhoneStage.Visible) {
                    discovery?.cancel()
                    discovery = null
                    PhoneTileSession.count = 0
                    when (stage) {
                        PhoneStage.Idle, PhoneStage.Done, PhoneStage.Failed -> {
                            if (stage == PhoneStage.Failed && !PhoneTileSession.isShowing(share))
                                Toast.makeText(applicationContext, share.notice, Toast.LENGTH_SHORT).show()
                            finishWindow()
                        }
                        else -> Unit
                    }
                }
            }
        }
        scope.launch {
            snapshotFlow {
                val count = lan.size + ble.withoutDuplicates(lan).size
                val detail = when (share.stage) {
                    PhoneStage.ConfirmLink -> "点按查看旧版互传邀请，确认后才会连接"
                    PhoneStage.Confirm -> "点按查看文件并确认接收"
                    PhoneStage.Connecting -> "正在建立 Wi-Fi 直连"
                    PhoneStage.Receiving -> "正在接收第 ${share.index + 1} 个文件"
                    else -> when {
                        issue.isNotEmpty() -> issue
                        count > 0 -> "发现 $count 台附近设备"
                        PhoneTileSession.radio && share.preferences.alliance -> "正在搜索 · 厂商互传（实验）"
                        PhoneTileSession.radio -> "正在搜索附近的手机"
                        else -> "正在搜索同一网络的手机"
                    }
                }
                Triple(share.stage, count, detail)
            }.collect { (stage, count, detail) ->
                if (ended) return@collect
                PhoneTileSession.count = if (stage == PhoneStage.Visible) count else 0
                val title = when (stage) {
                    PhoneStage.ConfirmLink -> "有设备请求临时直连"
                    PhoneStage.Confirm -> "收到来自 ${share.peer.take(48)} 的分享请求"
                    PhoneStage.Visible -> "Hinge 互传 · 附近可见"
                    else -> TILE_TITLE
                }
                if (tileNotificationsEnabled()) runCatching { notifications.notify(ID, notification(title, detail, stage)) }
            }
        }
        scope.launch {
            while (isActive) {
                delay(2_000)
                if (share.stage == PhoneStage.Visible && (!tileNotificationsEnabled() ||
                    SystemClock.elapsedRealtime() >= share.deadline)) finishWindow()
            }
        }
    }

    private fun discover(share: PhoneShare, pin: String) = scope.launch {
        launch {
            try {
                withContext(Dispatchers.IO) {
                    PhoneDiscovery(applicationContext).scan { lan = it }
                }
            } catch (e: Exception) { ensureActive(); lan = emptyList() }
        }
        if (Build.VERSION.SDK_INT < 29 || !share.preferences.direct || !canDirect()) return@launch
        // A radio can be toggled from the adjacent system tiles while this window stays open.
        flow {
            while (currentCoroutineContext().isActive) {
                val enabled = tileRadioGranted() && runCatching {
                    getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled == true &&
                        applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled == true
                }.getOrDefault(false)
                emit(enabled)
                delay(2_000)
            }
        }.distinctUntilChanged().collectLatest { enabled ->
            if (!enabled) {
                ble = emptyList()
                PhoneTileSession.radio = false
                issue = "直连需要蓝牙和 Wi-Fi，可通过同一网络接收"
                return@collectLatest
            }
            issue = ""
            PhoneTileSession.radio = true
            coroutineScope {
                val owner = this
                fun report(reason: String) {
                    owner.launch {
                        if (!reason.contains("联盟")) PhoneTileSession.radio = false
                        issue = reason
                    }
                }
                launch {
                    try {
                        share.advertiseRadio(pin, ::report)
                    } catch (e: Exception) { ensureActive(); report("蓝牙广播不可用，可通过同一 Wi-Fi 接收") }
                }
                launch {
                    try {
                        PhoneRadio(applicationContext).scan(share.preferences.alliance, balanced = true) { rows ->
                            ble = rows.filterNot { it.kind == RadioKind.Hinge && pin.startsWith(it.token) }
                        }
                    } catch (e: Exception) { ensureActive(); ble = emptyList() }
                }
            }
        }
    }

    private fun notification(title: String, text: String, stage: PhoneStage? = null): Notification {
        val open = Intent(this, MainActivity::class.java).setAction(NEARBY_VIEW)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val builder = NotificationCompat.Builder(this, PHONE_TILE_CHANNEL)
            .setSmallIcon(R.drawable.ic_phone_receive)
            .setOngoing(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentTitle(title).setContentText(text)
            .setSilent(stage != PhoneStage.Confirm && stage != PhoneStage.ConfirmLink)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(PendingIntent.getActivity(this, ID, open, flags))
        if (stage == PhoneStage.Visible) {
            val stop = Intent(this, PhoneReceiveService::class.java).setAction(STOP).putExtra("window", window)
            builder.addAction(0, "停止发现", PendingIntent.getService(this, window.hashCode(), stop, flags))
            if (Build.VERSION.SDK_INT >= 24) {
                builder.setWhen(System.currentTimeMillis() + (session!!.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    .setUsesChronometer(true).setChronometerCountDown(true)
            }
        }
        return builder.build()
    }

    private fun finishWindow() {
        if (ended) return
        ended = true
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    private fun release() {
        observer?.dispose()
        observer = null
        val share = session
        if (PhoneTileSession.receiver === share) {
            PhoneTileSession.receiver = null
            PhoneTileSession.starting = false
            PhoneTileSession.count = 0
            PhoneTileSession.radio = false
        }
        scope.cancel()
        if (share != null && share.stage !in setOf(PhoneStage.Done, PhoneStage.Failed, PhoneStage.Idle)) share.close()
    }
    override fun onDestroy() {
        if (!ended) release()
        super.onDestroy()
    }

    companion object {
        private const val ID = 52971
        private const val STOP = "com.hinge.office.STOP_NEARBY"
        internal fun begin(context: Context): Boolean {
            if (PhoneTileSession.starting || PhoneTileSession.receiver != null) return true
            PhoneTileSession.starting = true
            return try {
                ContextCompat.startForegroundService(context, Intent(context, PhoneReceiveService::class.java))
                true
            } catch (_: RuntimeException) {
                PhoneTileSession.starting = false
                false
            }
        }
    }
}
