package com.hinge.standby

import android.app.Activity
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal data class StandbyStatus(
    val active: Boolean,
    val bound: Boolean,
    val scan: Boolean,
    val persistent: Boolean,
    val overlay: Boolean,
    val idle: Boolean,
    val lastWake: Long,
    val lastReady: Long,
    val lastFile: Long,
    val loaded: Boolean,
)

internal fun standbyRequest(): Intent =
    Intent("com.hinge.office.STANDBY_STATUS_V2")
        .setPackage(HostIdentity.PACKAGE)
        .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)

internal fun standbyResult(code: Int, extras: Bundle?, hostVersion: Long): StandbyStatus? {
    if (!StandbyPolicy.usesHostBridge(hostVersion) || code != Activity.RESULT_OK || extras == null) return null
    val hasSwitch = StandbyPolicy.hasModuleSwitch(hostVersion)
    val flags = mutableListOf("active", "bound", "scan", "persistent", "overlay", "idle")
    if (hasSwitch) flags.add("loaded")
    // Missing or mistyped flags must never look like confirmed "off" states.
    if (flags.any { extras.getBoolean(it, false) != extras.getBoolean(it, true) }) return null
    // Build 235 has no user switch. Its active bit reports successful module activation.
    val active = extras.getBoolean("active")
    val loaded = if (hasSwitch) extras.getBoolean("loaded") else active
    if (active && !loaded) return null
    return StandbyStatus(
        active, extras.getBoolean("bound"), extras.getBoolean("scan"),
        extras.getBoolean("persistent"), extras.getBoolean("overlay"), extras.getBoolean("idle"),
        extras.getLong("lastWake"), extras.getLong("lastReady"), extras.getLong("lastFile"), loaded,
    )
}

/** Only the signed host's live receiver can answer. A frozen process may never reply. */
internal suspend fun Context.queryStandbyStatus(hostVersion: Long): StandbyStatus? = withTimeoutOrNull(3_000L) {
    if (!StandbyPolicy.usesHostBridge(hostVersion) ||
        !HostIdentity.isTrusted(this@queryStandbyStatus)) return@withTimeoutOrNull null
    suspendCancellableCoroutine<StandbyStatus?> { result ->
        val reply = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (result.isActive) {
                    result.resume(runCatching {
                        standbyResult(resultCode, getResultExtras(false), hostVersion)
                    }.getOrNull())
                }
            }
        }
        try {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            applicationContext.sendOrderedBroadcast(
                standbyRequest(), null, options, reply, null, Activity.RESULT_CANCELED, null, null,
            )
        } catch (_: RuntimeException) {
            if (result.isActive) result.resume(null)
        }
    }
}
