package com.hinge.office

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock

/** A secondary signal only. Normal BLE and Companion callbacks remain independent. */
class HingeSystemWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT < 36 || Build.VERSION.SDK_INT > 37 || intent.action != ACTION ||
            !HingeStandby.active || !hasConsent(context)) return
        runCatching {
            if (sentFromUid != Process.SYSTEM_UID || sentFromPackage != "android") return
            val id = intent.getIntExtra("associationId", -1)
            val issued = intent.getLongExtra("elapsed", -1)
            if (!accepts(id, HingeCompanionManager.selectedAssociationId(context),
                    issued, SystemClock.elapsedRealtime())) return
            HingeStandby.receivedSystemWake()
            HingeDiagnostics.from(context).log("system_companion_wake_received")
            HingeCompanionManager.requestBleWake(context)
        }
    }

    internal companion object {
        private const val ACTION = "com.hinge.office.SYSTEM_COMPANION_WAKE_V1"

        fun accepts(id: Int, selected: Int?, issued: Long, now: Long) =
            id > 0 && id == selected && issued >= 0 && issued <= now && now - issued < 20_000L

        fun hasConsent(context: Context) = runCatching {
            context.packageManager.getComponentEnabledSetting(
                ComponentName(context, HingeSystemWakeReceiver::class.java)
            ) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }.getOrDefault(false)

        fun setConsent(context: Context, enabled: Boolean) = runCatching {
            val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            val receiver = ComponentName(context, HingeSystemWakeReceiver::class.java)
            context.packageManager.setComponentEnabledSetting(receiver, state, PackageManager.DONT_KILL_APP)
            context.packageManager.getComponentEnabledSetting(receiver) == state
        }.getOrDefault(false)
    }
}
