package com.hinge.office

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal const val WAKE_TILE_TITLE = "远程开机"
internal const val WAKE_TILE_OPEN = "com.hinge.office.WAKE_TILE_OPEN"

internal data class WakeTargetEntry(
    val deviceId: String,
    val name: String,
    val target: WakeTarget,
    val lastSeen: Long,
)

internal fun parseWakeTargets(rows: List<Map<String, Any?>>): List<WakeTargetEntry> =
    rows.mapNotNull { row ->
        val id = row.text("deviceId")
        if (id.isBlank() || WakeOnLan.trustedComputer(rows, id) == null) return@mapNotNull null
        val info = row["wakeOnLan"].asMap()
        val mac = WakeOnLan.normalizeMac(info.text("mac")) ?: return@mapNotNull null
        val address = info.text("address").trim()
        if (!WakeOnLan.isLanAddress(address)) return@mapNotNull null
        val name = row.text("name").ifBlank { "电脑" }
        WakeTargetEntry(id, name, WakeTarget(mac, address), row.number("lastSeen"))
    }.sortedByDescending { it.lastSeen }

internal fun readWakeTargets(context: Context): List<WakeTargetEntry> = runCatching {
    val file = File(context.filesDir, "trust_store.json")
    if (!file.exists()) return emptyList()
    val array = JSONArray(file.readText())
    val rows = (0 until array.length()).mapNotNull { array.optJSONObject(it)?.toMap() }
    parseWakeTargets(rows)
}.getOrDefault(emptyList())

internal fun MainActivity.requestWakeTile(result: (TileAddition) -> Unit) {
    if (Build.VERSION.SDK_INT < 33) return result(TileAddition.Manual)
    runCatching {
        val statusBar = getSystemService(StatusBarManager::class.java) ?: return result(TileAddition.Manual)
        statusBar.requestAddTileService(
            ComponentName(this, WakeComputerTile::class.java),
            WAKE_TILE_TITLE,
            Icon.createWithResource(this, R.drawable.ic_wake_computer),
            mainExecutor,
        ) { result(tileAdditionResult(it)) }
    }.onFailure { result(TileAddition.Manual) }
}

class WakeComputerTile : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var busy = false
    private var refreshJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        if (busy) return
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val targets = withContext(Dispatchers.IO) { readWakeTargets(applicationContext) }
            if (!busy) renderIdle(targets)
        }
    }

    override fun onStopListening() {
        refreshJob?.cancel()
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (busy) return
        if (isLocked) unlockAndRun { triggerWake() } else triggerWake()
    }

    private fun triggerWake() {
        if (busy) return
        busy = true
        render(active = true, subtitle = "正在发送…")
        scope.launch {
            val targets = withContext(Dispatchers.IO) { readWakeTargets(applicationContext) }
            val entry = targets.firstOrNull()
            if (entry == null) {
                busy = false
                render(active = false, subtitle = "未配置电脑")
                openWakeSettings()
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching { WakeOnLan.send(applicationContext, entry.target) }
            }
            if (result.isSuccess) {
                render(active = true, subtitle = "已发送")
                Toast.makeText(applicationContext, "开机请求已发送：${entry.name}", Toast.LENGTH_SHORT).show()
            } else {
                render(active = false, subtitle = "发送失败")
                val reason = result.exceptionOrNull()?.message.orEmpty().ifBlank { "无法发送开机请求" }
                Toast.makeText(applicationContext, reason, Toast.LENGTH_SHORT).show()
            }
            delay(2_500)
            busy = false
            renderIdle(targets)
        }
    }

    private fun renderIdle(targets: List<WakeTargetEntry>) {
        val subtitle = when (targets.size) {
            0 -> "未配置电脑"
            1 -> targets.first().name
            else -> "${targets.size} 台电脑"
        }
        render(active = false, subtitle = subtitle)
    }

    private fun render(active: Boolean, subtitle: String) {
        val tile = qsTile ?: return
        tile.label = WAKE_TILE_TITLE
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.contentDescription = "$WAKE_TILE_TITLE，$subtitle"
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = subtitle
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = subtitle
        tile.updateTile()
    }

    private fun openWakeSettings() {
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(WAKE_TILE_OPEN)
        runCatching {
            TileServiceCompat.startActivityAndCollapse(
                this,
                PendingIntentActivityWrapper(this, 40, launch, PendingIntent.FLAG_UPDATE_CURRENT, false),
            )
        }
    }
}
