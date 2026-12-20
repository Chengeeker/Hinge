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
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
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
    val side = 4.dp
    val vertical = 8.dp
    val iconSize = 20.dp
    val qrLabel = "扫码配对"
    val codeLabel = "配对码配对"
    val padding = PaddingValues(horizontal = side, vertical = vertical)
    val style = MaterialTheme.typography.labelLarge.copy(lineBreak = LineBreak.Heading)
    val measurer = rememberTextMeasurer(cacheSize = 2)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = ((maxWidth - gap) / 2 - side * 2).coerceAtLeast(1.dp)
        val limit = Constraints(maxWidth = with(LocalDensity.current) { available.roundToPx() })
        val qr = measurer.measure(qrLabel, style, constraints = limit)
        val code = measurer.measure(codeLabel, style, constraints = limit)
        // Reserve enough height for the longer label. No intrinsic height cap on scaled text.
        val labelHeight = with(LocalDensity.current) { maxOf(qr.size.height, code.size.height).toDp() }
        val qrWidth = with(LocalDensity.current) { qr.size.width.toDp() } + 2.dp
        val codeWidth = with(LocalDensity.current) { code.size.width.toDp() } + 2.dp
        val showIcons = maxOf(qrWidth, codeWidth) + iconSize + gap + 8.dp <= available
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            val button = Modifier.weight(1f).heightIn(min = labelHeight + vertical * 2)
            HingeFilledButton(onClick = { pair(true) }, modifier = button, enabled = supported, contentPadding = padding) {
                if (showIcons) {
                    HIcon("Symbols.qr_code_scanner_rounded", size = iconSize)
                    Spacer(Modifier.width(gap))
                }
                Text(qrLabel, if (showIcons) Modifier.width(qrWidth) else Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center, style = style)
            }
            HingeTonalButton(onClick = { pair(false) }, modifier = button, enabled = supported, contentPadding = padding) {
                if (showIcons) {
                    HIcon("Symbols.pin_rounded", size = iconSize)
                    Spacer(Modifier.width(gap))
                }
                Text(codeLabel, if (showIcons) Modifier.width(codeWidth) else Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center, style = style)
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
