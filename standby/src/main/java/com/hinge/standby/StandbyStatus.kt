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
)

internal fun standbyRequest(): Intent =
    Intent("com.hinge.office.STANDBY_STATUS_V2")
        .setPackage(HostIdentity.PACKAGE)
        .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)

internal fun standbyResult(code: Int, extras: Bundle?): StandbyStatus? {
    if (code != Activity.RESULT_OK || extras == null) return null
    val flags = listOf("active", "bound", "scan", "persistent", "overlay", "idle")
    // Missing or mistyped flags must never look like confirmed "off" states.
    if (flags.any { extras.getBoolean(it, false) != extras.getBoolean(it, true) }) return null
    return StandbyStatus(
        extras.getBoolean("active"), extras.getBoolean("bound"), extras.getBoolean("scan"),
        extras.getBoolean("persistent"), extras.getBoolean("overlay"), extras.getBoolean("idle"),
        extras.getLong("lastWake"), extras.getLong("lastReady"), extras.getLong("lastFile"),
    )
}

/** Only the signed host's live receiver can answer. A frozen process may never reply. */
internal suspend fun Context.queryStandbyStatus(): StandbyStatus? = withTimeoutOrNull(3_000L) {
    if (!HostIdentity.isTrusted(this@queryStandbyStatus)) return@withTimeoutOrNull null
    suspendCancellableCoroutine<StandbyStatus?> { result ->
        val reply = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (result.isActive) {
                    result.resume(runCatching { standbyResult(resultCode, getResultExtras(false)) }.getOrNull())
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
