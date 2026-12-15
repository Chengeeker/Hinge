package com.hinge.office

import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import java.security.MessageDigest

/** Evidence is process-local. Neither a saved association nor a scan registration proves delivery. */
internal class WakeEvidence {
    private var registration: ByteArray? = null
    private var wake: Long? = null
    private var proven: Long? = null

    @Synchronized fun registered(payload: ByteArray?) {
        if (payload == null || !HingeWakeProtocol.isWakePayload(payload) ||
            registration?.let { !HingeWakeProtocol.matchesHost(it, payload) } != false
        ) {
            wake = null
            proven = null
        }
        registration = payload?.takeIf { HingeWakeProtocol.isWakePayload(it) }?.clone()
    }

    @Synchronized fun armed() = registration != null

    @Synchronized fun matches(payload: ByteArray) =
        registration?.let { HingeWakeProtocol.matchesHost(it, payload) } == true

    @Synchronized fun fileHint(payload: ByteArray, now: Long) {
        if (!matches(payload) || payload[4].toInt() != HingeWakeProtocol.KIND_FILE_TRANSFER) return
        wake = now
        proven = null
    }

    private fun sameComputer(device: String): Boolean {
        val payload = registration ?: return false
        if (device.isBlank()) return false
        val digest = MessageDigest.getInstance("SHA-256").digest(device.trim().toByteArray())
        return (0 until 8).all { digest[it] == payload[5 + it] }
    }

    @Synchronized fun saved(device: String, now: Long) {
        val start = wake ?: return
        if (now - start in 0L..120_000L && sameComputer(device)) {
            proven = now
            wake = null
        }
    }

    @Synchronized fun canEase(device: String, now: Long): Boolean =
        proven?.let { now - it in 0L..(6 * 60 * 60_000L) } == true && sameComputer(device)
}

internal fun standbyDelay(normal: Long, attempt: Int, standby: Boolean, active: Boolean,
                          queued: Boolean, proven: Boolean): Long {
    if (!standby || active || queued || !proven || attempt < 5) return normal
    return if (attempt < 8) 90_000L else 120_000L
}

/** BLE standby belongs to Hinge. Only the optional system dispatch requires the live module. */
object HingeStandby {
    private const val ASSISTANT = "com.hinge.standby"
    private const val STATUS = "com.hinge.office.STANDBY_STATUS_V2"
    private const val HISTORY = "standby_timestamps"
    @Volatile var lastSystemWake = 0L
        private set
    private val evidence = WakeEvidence()
    @Volatile var loaded = false
        private set
    @Volatile private var enabledByUser = false
    val active get() = loaded && enabledByUser
    val armed get() = evidence.armed()
    val windowMs get() = if (armed) 30_000L else 90_000L

    // Only the effective values change. Never overwrite the user's ordinary keep-alive settings.
    fun persistentNotificationEnabled(context: Context) = !active &&
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getBoolean("persistent_notification_enabled", false)

    fun overlayKeepAliveEnabled(context: Context) = !active &&
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getBoolean("overlay_keep_alive_enabled", false)

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        if (!loaded || Looper.myLooper() != Looper.getMainLooper()) return false
        if (!HingeSystemWakeReceiver.setConsent(context, enabled)) return false
        enabledByUser = enabled
        if (!enabled) lastSystemWake = 0L
        HingeForegroundService.current?.standbyPolicyChanged()
        return true
    }

    @RequiresApi(34)
    internal fun listen(app: Application) {
        // Adapter recovery is needed even if the optional module was never installed.
        runCatching {
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                        BluetoothAdapter.STATE_OFF -> registered(null)
                        BluetoothAdapter.STATE_ON -> HingeBleWakeReceiver.start(app)
                    }
                }
            }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        }
        // The module activates after Application.onCreate returns. Retire stale consent if gone.
        android.os.Handler(Looper.getMainLooper()).post {
            if (!loaded && HingeSystemWakeReceiver.hasConsent(app)) {
                HingeSystemWakeReceiver.setConsent(app, false)
            }
        }
        // Registered-only: opening the helper never starts a stopped host or a foreground service.
        runCatching {
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (!isOrderedBroadcast || intent.action != STATUS) return
                    runCatching {
                        if (sentFromUid < 0 || sentFromPackage != ASSISTANT ||
                            app.packageManager.checkSignatures(Process.myUid(), sentFromUid) !=
                                PackageManager.SIGNATURE_MATCH) return
                        setResult(Activity.RESULT_OK, null, snapshot(app))
                    }
                }
            }, IntentFilter(STATUS), Context.RECEIVER_EXPORTED)
        }
    }

    @RequiresApi(34)
    @JvmStatic fun activate(app: Application) {
        if (loaded || app.packageName != "com.hinge.office" ||
            Application.getProcessName() != app.packageName) return
        // Legacy preferences only controlled app-local behavior and cannot grant system consent.
        if (android.os.Build.VERSION.SDK_INT !in 36..37) return
        enabledByUser = HingeSystemWakeReceiver.hasConsent(app)
        loaded = true
    }

    internal fun receivedSystemWake() {
        lastSystemWake = System.currentTimeMillis()
    }

    private fun snapshot(context: Context): Bundle {
        val history = context.getSharedPreferences(HISTORY, Context.MODE_PRIVATE)
        val bound = HingeCompanionManager.associationAddress(context) != null
        val scanning = bound && scanReady(context)
        return Bundle().apply {
            putBoolean("loaded", loaded)
            putLong("lastSystemWake", lastSystemWake)
            putBoolean("active", active)
            putBoolean("bound", bound)
            putBoolean("scan", scanning)
            putBoolean("persistent", persistentNotificationEnabled(context))
            putBoolean("overlay", overlayKeepAliveEnabled(context))
            putBoolean("idle", HingeForegroundService.current?.inStandby() == true)
            for (key in listOf("lastWake", "lastReady", "lastFile")) putLong(key, history.getLong(key, 0))
        }
    }

    internal fun registered(payload: ByteArray?) {
        val previous = armed
        evidence.registered(payload)
        if (previous && !armed) HingeForegroundService.current?.connectionBroker()?.restoreNormalRetries()
    }

    private fun scanReady(context: Context): Boolean = armed && runCatching {
        HingeBleWakeReceiver.hasScanPermission(context) &&
            HingeCompanionManager.boundPayload(context)?.let(evidence::matches) == true
    }.getOrDefault(false)

    internal fun canEase(context: Context, device: String): Boolean =
        armed && evidence.canEase(device, SystemClock.elapsedRealtime()) && scanReady(context)

    internal fun fileHint(payload: ByteArray) {
        evidence.fileHint(payload, SystemClock.elapsedRealtime())
    }

    internal fun saved(context: Context, device: String) {
        evidence.saved(device, SystemClock.elapsedRealtime())
        record(context, "lastFile")
    }

    internal fun record(context: Context, key: String) {
        runCatching {
            context.getSharedPreferences(HISTORY, Context.MODE_PRIVATE)
                .edit().putLong(key, System.currentTimeMillis()).apply()
        }
    }
}
