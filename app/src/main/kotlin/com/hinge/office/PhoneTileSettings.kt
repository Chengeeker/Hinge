package com.hinge.office

import android.Manifest
import android.app.NotificationManager
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal const val PHONE_TILE_CHANNEL = "phone_nearby"

internal fun tileRadioPermissions(api: Int) =
    (radioPermissions(api, true) + radioPermissions(api, false)).distinct().toTypedArray()

internal fun Context.tileRadioGranted() = radioGranted(true) && radioGranted(false)

private fun Context.canPostTileNotifications() = Build.VERSION.SDK_INT < 33 ||
    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

internal fun Context.tileNotificationsEnabled(): Boolean {
    if (!canPostTileNotifications()) return false
    val notifications = getSystemService(NotificationManager::class.java) ?: return false
    return notifications.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 26 ||
        notifications.getNotificationChannel(PHONE_TILE_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE)
}

private fun MainActivity.openTilePermissions(notification: Boolean): Boolean {
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
    if (notification && Build.VERSION.SDK_INT >= 26) {
        val manager = getSystemService(NotificationManager::class.java)
        val channelBlocked = manager?.areNotificationsEnabled() == true &&
            manager.getNotificationChannel(PHONE_TILE_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        val settings = if (channelBlocked) Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_CHANNEL_ID, PHONE_TILE_CHANNEL) else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        if (runCatching { startActivity(settings.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }.isSuccess) return true
    }
    return runCatching { startActivity(details) }.isSuccess
}

private const val MANUAL = "下拉控制中心，点「编辑」，把「Hinge 互传」拖到常用区域。"

internal enum class TileAddition(val feedback: String) {
    Ready(""), Pending("等待系统确认。若没有弹窗，可在控制中心手动编辑。"),
    Added("已添加「Hinge 互传」。"), Exists("「Hinge 互传」已在控制中心。"),
    Declined("未添加。$MANUAL"), Manual(MANUAL)
}

@RequiresApi(33)
internal fun tileAdditionResult(result: Int) = when (result) {
    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> TileAddition.Added
    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> TileAddition.Exists
    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> TileAddition.Declined
    else -> TileAddition.Manual
}

private fun MainActivity.requestHingeTile(result: (TileAddition) -> Unit) {
    if (Build.VERSION.SDK_INT < 33) return result(TileAddition.Manual)
    runCatching {
        val statusBar = getSystemService(StatusBarManager::class.java) ?: return result(TileAddition.Manual)
        statusBar.requestAddTileService(ComponentName(this, PhoneReceiveTile::class.java), TILE_TITLE,
            Icon.createWithResource(this, R.drawable.ic_phone_receive), mainExecutor) { result(tileAdditionResult(it)) }
    }.onFailure { result(TileAddition.Manual) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun PhoneTileSettings(model: HingeModel) {
    val context = model.activity
    val direct = model.phone.preferences.direct
    var revision by remember { mutableIntStateOf(0) }
    var askedNotifications by remember { mutableStateOf(false) }
    var askedRadio by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { revision++ }
    val needNotifications = remember(model.foreground, revision) { !context.tileNotificationsEnabled() }
    val needRadio = remember(model.foreground, revision, direct) {
        direct && context.canDirect() && !context.tileRadioGranted()
    }
    var addition by remember { mutableStateOf(if (Build.VERSION.SDK_INT >= 33) TileAddition.Ready else TileAddition.Manual) }
    AppearanceSection("控制中心") {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("点「Hinge 互传」开启附近发现，最多 10 分钟，再点关闭。切到其他应用后，点通知确认收件，可信手机可自动接收。",
                style = MaterialTheme.typography.bodyMedium)
            if (needNotifications || needRadio) Text(
                if (needNotifications) "请开启通知，以便在后台收到分享请求。"
                else "允许查找附近的手机，让对方也能发现你。只在同一 Wi-Fi 下互传时，可关闭蓝牙发现与 Wi-Fi 直连。",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (addition.feedback.isNotEmpty()) Text(addition.feedback,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (needNotifications || needRadio) {
                    val radioLabel = when {
                        Build.VERSION.SDK_INT >= 33 -> "附近设备"
                        Build.VERSION.SDK_INT >= 31 -> "附近设备和定位"
                        else -> "定位"
                    }
                    val launchPermission = if (needNotifications) !askedNotifications && !context.canPostTileNotifications()
                        else !askedRadio
                    val label = if (needNotifications) "通知" else radioLabel
                    TextButton(onClick = {
                        val requested = launchPermission && runCatching {
                            if (needNotifications && Build.VERSION.SDK_INT >= 33) {
                                askedNotifications = true
                                request.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                            } else {
                                askedRadio = true
                                request.launch(tileRadioPermissions(Build.VERSION.SDK_INT))
                            }
                        }.isSuccess
                        if (!requested && !context.openTilePermissions(needNotifications)) {
                            model.message = "请在系统设置中为 Hinge 开启$label"
                        }
                    }) { Text(if (launchPermission) "允许$label" else "设置$label") }
                }
                if (Build.VERSION.SDK_INT >= 33 && (addition == TileAddition.Ready || addition == TileAddition.Declined)) {
                    TextButton(onClick = {
                        addition = TileAddition.Pending
                        context.requestHingeTile { addition = it }
                    }) { Text("添加互传磁贴") }
                }
            }
        }
    }
}
