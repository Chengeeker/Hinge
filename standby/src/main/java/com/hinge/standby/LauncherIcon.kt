package com.hinge.standby

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.content.pm.PackageManager
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.chengeeker.lucent.LucentResult
import dev.chengeeker.lucent.LucentToggle

/**
 * Android may finish an entire task rooted at a disabled launcher component.
 * Use a separate, no-display entry and never forward incoming data to the guide.
 */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, GuideActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}

/** PackageManager owns the per-user state. Never disable the guide, host, or application. */
internal class LauncherIcon(context: Context) {
    private val manager = context.packageManager
    private val entry = ComponentName(context, LauncherActivity::class.java)

    fun isVisible(): Boolean? = runCatching {
        when (manager.getComponentEnabledSetting(entry)) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            else -> null
        }
    }.getOrNull()

    fun setVisible(visible: Boolean): Boolean? {
        val state = if (visible) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        runCatching { manager.setComponentEnabledSetting(entry, state, PackageManager.DONT_KILL_APP) }
        return isVisible()
    }
}

@Composable
internal fun LauncherIconToggle() {
    val context = LocalContext.current
    val launcher = remember(context) { LauncherIcon(context.applicationContext) }
    var visible by remember(launcher) { mutableStateOf(launcher.isVisible()) }
    var failed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(launcher) {
        visible = launcher.isVisible()
        onPauseOrDispose { }
    }
    LucentToggle(
        "在桌面显示图标", visible == true, { requested ->
            visible = launcher.setVisible(requested)
            failed = visible != requested
        },
        subtitle = when (visible) {
            true -> "可从 LSPosed 模块设置恢复，也可长按「打开 Hinge」磁贴。"
            false -> "助手图标已隐藏。开启即可恢复，无需重启。"
            null -> "暂时无法读取桌面图标状态，请重新打开助手。"
        },
        enabled = visible != null,
        icon = Icons.Outlined.Home,
    )
    if (failed) {
        LucentResult("图标设置未生效", "系统未确认更改，请重新打开助手后重试。") { failed = false }
    }
}
