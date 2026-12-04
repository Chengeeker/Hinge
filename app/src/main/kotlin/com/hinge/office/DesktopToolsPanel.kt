@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.hinge.office

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

@Composable
internal fun DesktopToolsPanel(
    visible: Boolean,
    active: Boolean,
    reducedMotion: Boolean,
    dismiss: () -> Unit,
    content: @Composable (compact: Boolean) -> Unit,
) {
    BackHandler(enabled = active && visible, onBack = dismiss)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth > maxHeight
        val sidePanel = compact || maxWidth >= 600.dp
        val width = when {
            compact -> (maxWidth * .4f).coerceIn(300.dp, 400.dp)
            sidePanel -> (maxWidth * .45f).coerceIn(360.dp, 440.dp)
            else -> maxWidth
        }
        val ime = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
        val height = ((if (sidePanel) maxHeight else maxHeight * .92f) - ime)
            .coerceAtLeast(120.dp).coerceAtMost(maxHeight)

        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.matchParentSize(),
            enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(120)),
            exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(120)),
        ) {
            Box(Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = .38f))
                .clickable(onClick = dismiss)
                .semantics { contentDescription = "关闭桌面工具" })
        }
        Box(
            Modifier.matchParentSize().windowInsetsPadding(WindowInsets.safeDrawing).clipToBounds(),
            contentAlignment = if (sidePanel) AbsoluteAlignment.CenterRight else Alignment.BottomCenter,
        ) {
            val enter = tween<IntOffset>(140, easing = LinearOutSlowInEasing)
            val exit = tween<IntOffset>(120, easing = FastOutLinearInEasing)
            AnimatedVisibility(
                visible = visible,
                enter = when {
                    reducedMotion -> EnterTransition.None
                    sidePanel -> slideInHorizontally(enter) { it }
                    else -> slideInVertically(enter) { it }
                },
                exit = when {
                    reducedMotion -> ExitTransition.None
                    sidePanel -> slideOutHorizontally(exit) { it }
                    else -> slideOutVertically(exit) { it }
                },
            ) {
                Surface(
                    Modifier.width(width).height(height),
                    shape = RoundedCornerShape(if (compact) 16.dp else 24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) { content(compact) }
            }
        }
    }
}

@Composable
internal fun DesktopSessionActions(
    compact: Boolean,
    fullscreen: Boolean,
    viewOnly: Boolean,
    canToggleViewOnly: Boolean,
    exit: () -> Unit,
    toggleFull: () -> Unit,
    toggleViewOnly: () -> Unit,
) {
    DesktopActionGrid(compact) {
        DesktopAction(compact, "退出远控", "logout", onClick = exit)
        DesktopAction(compact, if (fullscreen) "退出全屏" else "全屏显示",
            if (fullscreen) "fullscreen_exit" else "fullscreen", onClick = toggleFull)
        DesktopAction(compact, "仅观看", "visibility_outlined", viewOnly, canToggleViewOnly, toggleViewOnly)
    }
}

@Composable
internal fun DesktopSystemShortcuts(compact: Boolean, enabled: Boolean, shortcut: (List<Int>) -> Unit) {
    DesktopActionGrid(compact) {
        DesktopAction(compact, "显示桌面", "desktop_windows_outlined", enabled = enabled) { shortcut(listOf(91, 68)) }
        DesktopAction(compact, "所有窗口", "grid_view", enabled = enabled) { shortcut(listOf(91, 9)) }
        DesktopAction(compact, "切换窗口", "swap_horiz", enabled = enabled) { shortcut(listOf(18, 9)) }
        DesktopAction(compact, "资源管理器", "folder_outlined", enabled = enabled) { shortcut(listOf(91, 69)) }
        DesktopAction(compact, "任务管理器", "query_stats", enabled = enabled) { shortcut(listOf(17, 16, 27)) }
        DesktopAction(compact, "开始菜单", "window", enabled = enabled) { shortcut(listOf(91)) }
    }
}

@Composable
private fun DesktopActionGrid(compact: Boolean, content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        maxItemsInEachRow = 3,
        content = content,
    )
}

@Composable
private fun FlowRowScope.DesktopAction(
    compact: Boolean,
    label: String,
    icon: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    HingeTonalButton(
        onClick = onClick,
        modifier = Modifier.weight(1f).fillMaxRowHeight().heightIn(min = if (compact) 64.dp else 72.dp),
        enabled = enabled,
        shape = RoundedCornerShape(if (compact) 14.dp else 16.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
            contentColor = if (selected) colors.onPrimaryContainer else colors.onSurface,
        ),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            HIcon("Icons.$icon", size = if (compact) 20.dp else 24.dp)
            Text(label, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun DesktopInputModeButtons(
    direct: Boolean,
    gameCamera: Boolean,
    enabled: Boolean,
    absoluteSupported: Boolean,
    inset: Dp,
    select: (Boolean) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(inset), space = 0.dp) {
        listOf("屏幕触控", "鼠标指针").forEachIndexed { index, label ->
            val touch = index == 0
            SegmentedButton(
                selected = !gameCamera && touch == (direct && absoluteSupported),
                onClick = { select(touch) },
                enabled = enabled && (!touch || absoluteSupported),
                shape = SegmentedButtonDefaults.itemShape(index, 2),
                border = BorderStroke(0.dp, Color.Transparent),
                icon = {},
            ) {
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
