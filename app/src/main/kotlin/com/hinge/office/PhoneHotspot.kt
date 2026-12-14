package com.hinge.office

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val MANUAL_HOTSPOT = "也可以在一部手机上开启个人热点，让另一部连接后回到 Hinge。"

internal class HotspotNetwork(val name: String, val password: String, private val sae: Boolean) {
    init {
        require(name.isNotBlank() && password.isNotBlank())
    }

    fun wifiCode(): String {
        fun escape(value: String) = buildString {
            for (c in value) {
                if (c in "\\;,:\"") append('\\')
                append(c)
            }
        }
        val type = if (sae) "SAE" else "WPA"
        return "WIFI:T:$type;S:${escape(name)};P:${escape(password)};;"
    }
}

@RequiresApi(26)
@Suppress("DEPRECATION")
private fun WifiManager.LocalOnlyHotspotReservation.network(): HotspotNetwork {
    if (Build.VERSION.SDK_INT >= 30) {
        val config = softApConfiguration
        val sae = when (config.securityType) {
            SoftApConfiguration.SECURITY_TYPE_WPA2_PSK,
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION -> false
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> true
            else -> error("Unsupported hotspot")
        }
        val name = config.ssid.orEmpty()
        check(name != WifiManager.UNKNOWN_SSID)
        return HotspotNetwork(name, config.passphrase.orEmpty(), sae)
    }
    val config = checkNotNull(wifiConfiguration)
    return HotspotNetwork(config.SSID.orEmpty().removeSurrounding("\""),
        config.preSharedKey.orEmpty().removeSurrounding("\""), false)
}

// One request per receiver, owned on the main thread. Android can grant a reservation
// after the sheet was dismissed. Such a reservation must be released immediately.
internal class HotspotRequest : AutoCloseable {
    private var reservation: AutoCloseable? = null
    var closed = false
        private set

    fun attach(value: AutoCloseable): Boolean {
        if (closed || reservation != null) {
            runCatching { value.close() }
            return false
        }
        reservation = value
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { reservation?.close() }
        reservation = null
    }
}

@RequiresApi(26)
@SuppressLint("MissingPermission") // Checked on the user action and after the permission prompt.
private fun HotspotRequest.start(context: Context, ready: (HotspotNetwork) -> Unit, failed: (String) -> Unit) {
    try {
        val wifi = checkNotNull(context.applicationContext.getSystemService(WifiManager::class.java))
        wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                if (!attach(reservation)) return
                runCatching { reservation.network() }
                    .onSuccess(ready)
                    .onFailure { failed("无法读取临时热点的连接信息。") }
            }
            override fun onStopped() = failed("系统已关闭临时热点。")
            override fun onFailed(reason: Int) = failed(when (reason) {
                ERROR_INCOMPATIBLE_MODE -> "当前无线网络模式无法同时开启临时热点。"
                ERROR_TETHERING_DISALLOWED -> "系统限制了热点共享。"
                ERROR_NO_CHANNEL -> "没有可用的无线信道，请稍后再试。"
                else -> "临时热点开启失败。"
            })
        }, Handler(Looper.getMainLooper()))
    } catch (_: SecurityException) {
        failed(if (Build.VERSION.SDK_INT >= 33) "请允许访问附近设备。" else "请确认系统定位已开启，并允许精确位置权限。")
    } catch (_: RuntimeException) {
        failed("当前无法开启临时热点。")
    }
}

internal fun hotspotPermissions(api: Int): Array<String> = when {
    api >= 33 -> arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    api >= 26 -> arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    else -> emptyArray()
}

@Composable
internal fun PhoneHotspot(showControls: Boolean) {
    var expanded by remember { mutableStateOf(false) }
    if (!expanded) {
        if (showControls) TextButton(onClick = { expanded = true }) { Text("没有共同 Wi-Fi？") }
        return
    }
    if (Build.VERSION.SDK_INT < 26) {
        if (showControls) Text("请在一部手机上开启个人热点，让另一部连接后回到 Hinge。")
        return
    }
    HotspotControls(showControls)
}

@RequiresApi(26)
@Composable
private fun HotspotControls(showControls: Boolean) {
    val context = LocalContext.current
    val permissions = remember { hotspotPermissions(Build.VERSION.SDK_INT) }
    var request by remember { mutableStateOf<HotspotRequest?>(null) }
    var network by remember { mutableStateOf<HotspotNetwork?>(null) }
    var error by remember { mutableStateOf("") }
    fun stop(message: String) {
        request?.close()
        request = null
        network = null
        error = message
    }
    fun start() {
        if (!showControls || request != null) return
        if (permissions.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            error = if (Build.VERSION.SDK_INT >= 33) "未获附近设备权限。" else "未获精确位置权限。"
            return
        }
        error = ""
        val owner = HotspotRequest()
        request = owner
        owner.start(context, { network = it }, { if (!owner.closed) stop(it) })
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { start() }
    DisposableEffect(Unit) { onDispose { request?.close() } }
    LaunchedEffect(request) {
        val starting = request ?: return@LaunchedEffect
        delay(20_000)
        if (starting === request && network == null) stop("临时热点开启超时。")
    }
    // Accepting a file hides this part of the sheet, but the transport still needs Wi-Fi.
    if (!showControls) return
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val active = network
        if (active != null) {
            Text("用发送手机的系统相机扫码连接，再回到 Hinge。若提示无法上网，请保持连接。")
            WifiCode(active)
            TextButton(onClick = { stop("") }) { Text("关闭临时热点") }
        } else if (request != null) {
            Text("正在开启临时热点…")
        } else {
            if (error.isNotEmpty()) Text(error, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error)
            Text("临时热点仅供本地互传，部分机型会暂时断开当前 Wi-Fi。")
            HingeTonalButton(onClick = {
                if (permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) start()
                else launcher.launch(permissions)
            }) { Text("开启临时热点") }
            Text(MANUAL_HOTSPOT, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun WifiCode(network: HotspotNetwork) {
    var details by remember(network) { mutableStateOf(false) }
    val qr by produceState<ImageBitmap?>(null, network) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                val matrix = QRCodeWriter().encode(network.wifiCode(), BarcodeFormat.QR_CODE, 512, 512,
                    mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"))
                // A fixed white quiet zone keeps the code scannable in dark mode.
                val pixels = IntArray(matrix.width * matrix.height) { i ->
                    if (matrix[i % matrix.width, i / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                }
                Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565).asImageBitmap()
            }.getOrNull()
        }
        if (value == null) details = true
    }
    qr?.let { Image(it, "临时热点连接二维码", Modifier.size(192.dp), filterQuality = FilterQuality.None) }
    TextButton(onClick = { details = !details }) { Text(if (details) "隐藏名称和密码" else "查看名称和密码") }
    if (details) {
        Text("名称　${network.name}")
        Text("密码　${network.password}")
    }
}
