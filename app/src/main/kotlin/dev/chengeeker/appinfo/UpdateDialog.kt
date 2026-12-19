package dev.chengeeker.appinfo

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

private class RateLimited : IOException()

private suspend fun ReleaseFeed.fetch(): List<Release> = withContext(Dispatchers.IO) {
    val result = mutableListOf<Release>()
    var page = 1
    do {
        ensureActive()
        val endpoint = "https://api.github.com/repos/Chengeeker/$repository/releases?per_page=100&page=$page"
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        val rows = try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 12_000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "Android-Release-Check")
            when (connection.responseCode) {
                200 -> connection.inputStream.bufferedReader().use { JSONArray(it.readText()) }
                403, 429 -> throw RateLimited()
                else -> throw IOException()
            }
        } finally {
            connection.disconnect()
        }
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.getBoolean("draft")) continue
            val apks = if (androidAssets) buildList {
                val files = row.getJSONArray("assets")
                for (j in 0 until files.length()) {
                    val name = files.getJSONObject(j).getString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) add(name)
                }
            } else emptyList()
            result += Release(row.getString("tag_name"), row.getBoolean("prerelease"), apks = apks)
        }
        page++
    } while (rows.length() == 100)
    result
}

@Composable
internal fun UpdateDialog(
    feed: ReleaseFeed,
    installed: String,
    code: Long,
    load: suspend () -> List<Release> = { feed.fetch() },
    close: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("app_release_channel", Context.MODE_PRIVATE) }
    var preview by remember { mutableStateOf(prefs.getBoolean("preview", false)) }
    var attempt by remember { mutableIntStateOf(0) }
    var releases by remember { mutableStateOf<List<Release>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var openFailed by remember(preview) { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        failure = null
        try {
            releases = load()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RateLimited) {
            failure = "请求过于频繁，请稍后重试"
        } catch (_: Exception) {
            failure = "检查失败，请稍后重试"
        }
    }
    val candidate = remember(releases, preview, installed, code) {
        releases?.let { feed.select(it, preview, installed, code) }
    }
    val message = when {
        openFailed -> "无法打开发行页"
        failure != null -> failure.orEmpty()
        releases == null -> "正在检查…"
        candidate == null -> if (preview) "暂无预发行版" else "暂无正式版"
        candidate.newer -> "发现新版本 " + candidate.version
        else -> "已是最新版本"
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("检查更新") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text("当前版本 $installed", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth().selectableGroup()) {
                    listOf("正式版", "预发行版").forEachIndexed { index, label ->
                        val selected = preview == (index == 1)
                        Row(
                            Modifier.weight(1f).heightIn(min = 48.dp).selectable(
                                selected, role = Role.RadioButton, onClick = {
                                    preview = index == 1
                                    prefs.edit().putBoolean("preview", preview).apply()
                                }
                            ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Text(label, Modifier.padding(start = 8.dp))
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (releases == null && failure == null) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (failure != null || openFailed) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface)
                }
            }
        },
        confirmButton = {
            when {
                failure != null -> TextButton(onClick = { failure = null; attempt++ }) { Text("重试") }
                candidate?.newer == true -> TextButton(onClick = {
                    val page = Uri.parse("https://github.com/Chengeeker/" + feed.repository + "/releases/tag")
                        .buildUpon().appendPath(candidate.tag).build()
                    openFailed = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, page)) }.isFailure
                }) { Text("查看更新") }
                else -> TextButton(onClick = close) { Text("关闭") }
            }
        },
        dismissButton = if (failure != null || candidate?.newer == true) {
            { TextButton(onClick = close) { Text("关闭") } }
        } else null
    )
}
