package dev.chengeeker.appinfo

import android.app.Activity
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal class AppInfoActions(
    val check: () -> Unit,
    val licenses: () -> Unit,
    val privacy: () -> Unit,
    val about: () -> Unit
)

@Composable
internal fun rememberAppInfo(activity: Activity, pulse: () -> Unit): AppInfoActions {
    var checking by remember { mutableStateOf(false) }
    var document by rememberSaveable { mutableStateOf<String?>(null) }
    if (checking) UpdateDialog(releaseFeed, appVersion, buildNumber, pulse, activity) { checking = false }
    document?.let { page ->
        if (page == "about") {
            AlertDialog(
                onDismissRequest = { document = null },
                title = { Text("关于应用") },
                text = { Text("$appName\n版本 $appVersion（$buildNumber）") },
                confirmButton = { TextButton(onClick = { pulse(); document = null }) { Text("关闭") } }
            )
        } else {
            AppDocument(page == "privacy", pulse) { document = null }
        }
    }
    return remember {
        AppInfoActions({ checking = true }, { document = "licenses" }, { document = "privacy" }, { document = "about" })
    }
}

private data class Notice(val name: String, val license: String, val path: String)

private fun Context.assetText(path: String) = assets.open(path).bufferedReader().use { it.readText().replace("\r\n", "\n").trim() }

private fun Context.notices(): List<Notice> {
    val index = JSONArray(assetText("app_info/notices.json"))
    return List(index.length()) { i ->
        val item = index.getJSONObject(i)
        Notice(item.getString("name"), item.getString("license"), item.getString("path"))
    }
}

@Composable
internal fun AppDocument(privacy: Boolean, pulse: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    var selected by rememberSaveable(privacy) { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    var notices by remember { mutableStateOf<List<Notice>?>(null) }
    var content by remember(selected) { mutableStateOf<String?>(null) }
    var failed by remember(selected) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val back: () -> Unit = { if (selected != null) selected = null else close() }
    val title = selected ?: if (privacy) "隐私政策" else "开放源代码许可"
    LaunchedEffect(privacy, selected, retry) {
        failed = false
        val name = selected
        try {
            if (!privacy && notices == null) notices = withContext(Dispatchers.IO) { context.notices() }
            if (privacy || name != null) {
                val path = notices?.firstOrNull { it.name == name }?.path
                content = withContext(Dispatchers.IO) {
                    if (privacy) context.privacyText() else context.assetText(requireNotNull(path))
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    Dialog(
        onDismissRequest = back,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val surface = MaterialTheme.colorScheme.surface.copy(alpha = 1f)
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        LaunchedEffect(window, surface) {
            if (window == null) return@LaunchedEffect
            window.setLayout(MATCH_PARENT, MATCH_PARENT)
            window.setBackgroundDrawable(ColorDrawable(surface.toArgb()))
            if (Build.VERSION.SDK_INT >= 29) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
            if (Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                @Suppress("DEPRECATION")
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
            }
            val darkIcons = surface.luminance() > 0.5f
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = darkIcons
                isAppearanceLightNavigationBars = darkIcons
            }
        }
        Surface(Modifier.fillMaxSize(), color = surface) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp).heightIn(min = 56.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { pulse(); back() }) { Text("返回") }
                        Text(title, Modifier.weight(1f).padding(start = 8.dp).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge, maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    when {
                        failed -> TextButton(onClick = { pulse(); retry++ }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                            Text("读取失败，点此重试")
                        }
                        !privacy && selected == null && notices != null -> {
                            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
                                items(notices.orEmpty(), key = { it.name }) { item ->
                                    ListItem(
                                        headlineContent = { Text(item.name) },
                                        supportingContent = { Text(item.license) },
                                        modifier = Modifier.clickable(role = Role.Button) { pulse(); selected = item.name }
                                    )
                                }
                            }
                        }
                        content != null -> key(title) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                                .padding(horizontal = 24.dp, vertical = 12.dp)) {
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                        if (privacy) {
                                            Text("$appName 隐私政策", Modifier.semantics { heading() },
                                                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                                            content.orEmpty().split("\n\n").forEach { paragraph ->
                                                val section = paragraph.firstOrNull()?.isDigit() == true && ". " in paragraph.take(4)
                                                Text(paragraph,
                                                    if (section) Modifier.padding(top = 10.dp).semantics { heading() } else Modifier,
                                                    style = if (section) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
                                                    fontWeight = if (section) FontWeight.SemiBold else null)
                                            }
                                        } else {
                                            Text(content.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                }
                                Spacer(Modifier.height(24.dp))
                            }
                        }
                        else -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                    }
                }
            }
        }
    }
}
