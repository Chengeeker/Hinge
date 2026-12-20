package com.hinge.office

import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
internal fun WirelessAdbPage(model: HingeModel) {
    var guidance by rememberSaveable { mutableStateOf("") }
    WirelessAdbContent(
        supported = Build.VERSION.SDK_INT >= 30,
        guidance = guidance,
        pair = { scan ->
            val destination = openDebuggingSettings(model.activity, scan)
            guidance = debuggingGuidance(destination, scan)
            // The destination covers Hinge; show the next step there as well as on return.
            if (destination != DebuggingDestination.Scanner) {
                Toast.makeText(model.activity, guidance, Toast.LENGTH_LONG).show()
            }
        },
    )
}

@Composable
private fun PairingActions(supported: Boolean, pair: (Boolean) -> Unit) {
    val gap = 8.dp
    val inset = 8.dp
    val iconSize = 20.dp
    val codeLabel = "配对码配对"
    val padding = PaddingValues(horizontal = inset, vertical = 8.dp)
    val label = rememberTextMeasurer(cacheSize = 1).measure(codeLabel,
        style = MaterialTheme.typography.labelLarge, softWrap = false)
    val withIcon = with(LocalDensity.current) { label.size.width.toDp() } + iconSize + gap + inset * 2
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep both choices on one row. Give larger text the icon space before wrapping.
        val showIcons = maxWidth >= withIcon * 2 + gap
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
            val button = Modifier.weight(1f).fillMaxHeight()
            HingeFilledButton(onClick = { pair(true) }, modifier = button, enabled = supported, contentPadding = padding) {
                if (showIcons) {
                    HIcon("Symbols.qr_code_scanner_rounded", size = iconSize)
                    Spacer(Modifier.width(gap))
                }
                Text("扫码配对", textAlign = TextAlign.Center)
            }
            HingeTonalButton(onClick = { pair(false) }, modifier = button, enabled = supported, contentPadding = padding) {
                if (showIcons) {
                    HIcon("Symbols.pin_rounded", size = iconSize)
                    Spacer(Modifier.width(gap))
                }
                Text(codeLabel, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
internal fun WirelessAdbContent(supported: Boolean, guidance: String, pair: (Boolean) -> Unit) {
    val view = LocalView.current
    val feedback = LocalHingeSettingsClickFeedback.current
    OriginalPage(topPadding = 12.dp) {
        AppearanceTitle("配对连接")
        AppearanceCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (supported) "无线 ADB 配对" else "需要 Android 11 或更高版本",
                    style = MaterialTheme.typography.titleMedium)
                Text("连接同一网络，在手机开发者选项中开启无线调试。已配对的电脑无需重复操作。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("电脑入口：Hinge 设置 → 传输与连接 → Android 无线 ADB。扫码时先在电脑显示二维码，配对码则由手机生成。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                PairingActions(supported) { scan -> feedback(view); pair(scan) }
                if (guidance.isNotEmpty()) Text(guidance, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}
