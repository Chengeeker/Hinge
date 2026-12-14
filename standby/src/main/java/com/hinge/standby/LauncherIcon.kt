package com.hinge.standby

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.chengeeker.lucent.LucentResult
import dev.chengeeker.lucent.LucentToggle

internal fun launcherAlias(context: Context) =
    ComponentName(context, BuildConfig.APPLICATION_ID + ".LauncherAlias")

/** PackageManager owns the per-user state. Never disable the guide, host, or application. */
internal class LauncherIcon(context: Context) {
    private val manager = context.packageManager
    private val alias = launcherAlias(context)

    fun isVisible(): Boolean? = runCatching {
        when (manager.getComponentEnabledSetting(alias)) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            else -> null
        }
    }.getOrNull()

    fun setVisible(visible: Boolean): Boolean? {
        val state = if (visible) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        runCatching { manager.setComponentEnabledSetting(alias, state, PackageManager.DONT_KILL_APP) }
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
            true -> "关闭后仅隐藏助手图标。可在 LSPosed 打开模块设置，或长按「打开 Hinge」磁贴返回。"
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
