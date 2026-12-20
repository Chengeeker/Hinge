package com.hinge.office

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.compose.runtime.*
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import java.lang.ref.WeakReference
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal const val NEARBY_SETTINGS = "android.service.quicksettings.action.QS_TILE_PREFERENCES"
internal const val NEARBY_VIEW = "com.hinge.office.NEARBY_VIEW"
internal const val TILE_TITLE = "Hinge 互传"

internal data class PhoneTileStatus(val on: Boolean, val detail: String)

internal fun phoneTileStatus(stage: PhoneStage?, remaining: Long, count: Int, radio: Boolean): PhoneTileStatus {
    val minutes = ((remaining.coerceIn(0, PHONE_VISIBLE_MS) + 59_999L) / 60_000L).toInt()
    return when (stage) {
        PhoneStage.Visible -> PhoneTileStatus(true, when {
            minutes == 0 -> "正在关闭"
            count > 0 -> "附近 $count 台"
            !radio -> "同网 $minutes 分钟"
            else -> "可见 $minutes 分钟"
        })
        PhoneStage.Connecting -> PhoneTileStatus(true, "正在连接")
        PhoneStage.ConfirmLink -> PhoneTileStatus(true, "待确认直连")
        PhoneStage.Confirm -> PhoneTileStatus(true, "待确认接收")
        PhoneStage.Receiving -> PhoneTileStatus(true, "正在接收")
        else -> PhoneTileStatus(false, "已关闭")
    }
}

/** One foreground-service window shared by the tile, notification and receive sheet.
 * No Activity is kept alive by the service. All session changes are on the main thread. */
internal object PhoneTileSession {
    var receiver by mutableStateOf<PhoneShare?>(null)
    var starting by mutableStateOf(false)
    var count by mutableIntStateOf(0)
    var radio by mutableStateOf(false)
    private var owner = WeakReference<HingeModel>(null)
    val busy get() = receiver?.stage in setOf(PhoneStage.ConfirmLink, PhoneStage.Connecting, PhoneStage.Confirm, PhoneStage.Receiving)
    fun attach(model: HingeModel) { owner = WeakReference(model) }
    fun detach(model: HingeModel) { if (owner.get() === model) owner.clear() }
    fun isShowing(share: PhoneShare): Boolean = owner.get()?.let { it.foreground && it.tilePanel === share } == true
    fun showIfRunning(model: HingeModel): Boolean {
        val share = receiver?.takeIf { it.active } ?: return false
        model.tilePanel = share
        return true
    }
    fun makeRoom(model: HingeModel): Boolean {
        if (busy || starting) {
            model.message = "正在接收，请稍后再试"
            return false
        }
        stopWaiting()
        return true
    }
    fun stopWaiting() {
        receiver?.takeIf { it.stage == PhoneStage.Visible }?.close()
        starting = false
    }
    fun local() = owner.get()?.phone?.takeIf { it.active }
    fun state(): PhoneTileStatus {
        val share = receiver ?: local()?.takeIf { it.receiving && it.pin.isNotEmpty() }
        if (starting || share?.stage == PhoneStage.Visible && share.pin.isEmpty())
            return PhoneTileStatus(true, "正在开启")
        return phoneTileStatus(share?.stage, (share?.deadline ?: 0L) - SystemClock.elapsedRealtime(), count,
            if (share?.fromTile == true) radio else share?.preferences?.direct == true)
    }
}

internal fun Context.nearbyReady(): Boolean =
    tileNotificationsEnabled() && (!canDirect() || !PhonePreferences(this).direct || tileRadioGranted())

class PhoneReceiveTile : TileService() {
    private var updates: Job? = null
    override fun onStartListening() {
        super.onStartListening()
        updates?.cancel()
        render(PhoneTileSession.state())
        // Non-active tile: watch only while SystemUI has it on screen. Re-read time on each expansion.
        updates = CoroutineScope(Dispatchers.Main.immediate).launch {
            combine(snapshotFlow { PhoneTileSession.state() }, flow {
                while (currentCoroutineContext().isActive) { emit(Unit); delay(5_000) }
            }) { _, _ -> PhoneTileSession.state() }.distinctUntilChanged().collect { render(it) }
        }
    }
    override fun onStopListening() {
        updates?.cancel()
        super.onStopListening()
    }
    override fun onDestroy() {
        updates?.cancel()
        super.onDestroy()
    }
    override fun onTileRemoved() {
        PhoneTileSession.stopWaiting()
        super.onTileRemoved()
    }
    private fun render(status: PhoneTileStatus) {
        val tile = qsTile ?: return
        tile.label = TILE_TITLE
        tile.state = if (status.on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.contentDescription = "$TILE_TITLE，${status.detail}"
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = status.detail
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = status.detail
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() {
        // The ordinary sheet keeps its stage but clears its pin onStop. Do not spend
        // the user's next click closing a receiver that is already invisible.
        val local = PhoneTileSession.local()?.takeUnless {
            if (it.stage == PhoneStage.Visible && it.pin.isEmpty() ||
                it.stage == PhoneStage.Done || it.stage == PhoneStage.Failed && !it.canReselect) {
                it.close()
                true
            } else false
        }
        when {
            PhoneTileSession.busy -> open(NEARBY_VIEW)
            PhoneTileSession.receiver != null || PhoneTileSession.starting -> PhoneTileSession.stopWaiting()
            local?.stage == PhoneStage.Visible -> local.close()
            local != null -> open(NEARBY_VIEW)
            !nearbyReady() -> open(NEARBY_SETTINGS)
            !PhoneReceiveService.begin(this) -> open(ACTION)
        }
        render(PhoneTileSession.state())
    }

    private fun open(action: String) {
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(action)
        if (action == ACTION) launch.putExtra("ticket", UUID.randomUUID().toString().also { ticket = it })
        TileServiceCompat.startActivityAndCollapse(this,
            PendingIntentActivityWrapper(this, 39, launch, PendingIntent.FLAG_UPDATE_CURRENT, false))
    }

    companion object {
        private const val ACTION = "com.hinge.office.NEARBY_RECEIVE"
        private var ticket: String? = null

        // Foreground fallback for systems that block a direct service start from Quick Settings.
        internal fun consume(intent: Intent): Boolean {
            if (intent.action != ACTION || ticket == null || intent.getStringExtra("ticket") != ticket) return false
            ticket = null
            return true
        }
    }
}
