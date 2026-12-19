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

private fun ReleaseFeed.request(path: String, accept: String): String {
    val connection = URL("https://api.github.com/repos/Chengeeker/$repository/$path")
        .openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 8_000
        connection.readTimeout = 12_000
        connection.useCaches = false
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", accept)
        connection.setRequestProperty("User-Agent", "Android-Release-Check")
        when (connection.responseCode) {
            200 -> connection.inputStream.bufferedReader().use { it.readText() }
            403, 429 -> throw RateLimited()
            else -> throw IOException()
        }
    } finally {
        connection.disconnect()
    }
}

internal fun releaseRows(rows: JSONArray, preview: Boolean): List<Release> = buildList {
    for (i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        if (row.getBoolean("draft") || row.getBoolean("prerelease") != preview) continue
        val files = row.getJSONArray("assets")
        val apks = buildList {
            for (j in 0 until files.length()) {
                val file = files.getJSONObject(j)
                val name = file.getString("name")
                if (file.optString("state") == "uploaded" && file.optLong("size") > 0 &&
                    name.endsWith(".apk", ignoreCase = true)
                ) add(name)
            }
        }
        add(Release(row.getString("tag_name"), preview, apks = apks,
            notes = row.optString("name") + "\n" + row.optString("body")))
    }
}

private suspend fun ReleaseFeed.check(preview: Boolean, installed: String, code: Long): Candidate? =
    withContext(Dispatchers.IO) {
        val releases = mutableListOf<Release>()
        var page = 1
        do {
            ensureActive()
            val rows = JSONArray(request("releases?per_page=100&page=$page", "application/vnd.github+json"))
            releases += releaseRows(rows, preview)
            page++
        } while (rows.length() == 100)
        val candidate = select(releases, preview, installed, code) ?: return@withContext null
        if (candidate.code != null || (!candidate.newer && candidate.version != installed)) {
            return@withContext candidate
        }
        ensureActive()
        val module = when (repository) {
            "Qili" -> "android/app/"
            "LucentUI" -> "demo/"
            "Hinge-Xposed" -> ""
            else -> "app/"
        }
        val source = "contents/${module}build.gradle.kts?ref=${Uri.encode(candidate.tag)}"
        try {
            val script = request(source, "application/vnd.github.raw+json")
            candidate.withBuild(taggedBuild(script, candidate.version), installed, code)
        } catch (_: IOException) {
            candidate
        }
    }

internal fun ReleaseFeed.link(candidate: Candidate): Uri {
    val uri = Uri.parse("https://github.com/Chengeeker/$repository/releases").buildUpon()
    val file = candidate.apk
    return if (file != null) uri.appendPath("download").appendPath(candidate.tag).appendPath(file).build()
    else uri.appendPath("tag").appendPath(candidate.tag).build()
}

internal fun browserIntent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW, uri).apply {
    addCategory(Intent.CATEGORY_BROWSABLE)
    selector = Intent(Intent.ACTION_VIEW, Uri.parse("https:")).addCategory(Intent.CATEGORY_BROWSABLE)
}

private class CheckRequest(val preview: Boolean)
private data class CheckResult(val candidate: Candidate? = null, val error: String? = null)

@Composable
internal fun UpdateDialog(
    feed: ReleaseFeed,
    installed: String,
    code: Long,
    load: suspend (Boolean) -> Candidate? = { feed.check(it, installed, code) },
    open: ((Uri) -> Unit)? = null,
    close: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("app_release_channel", Context.MODE_PRIVATE) }
    var preview by remember(prefs) { mutableStateOf(prefs.getBoolean("preview", false)) }
    var request by remember { mutableStateOf<CheckRequest?>(CheckRequest(preview)) }
    var result by remember(request) { mutableStateOf<CheckResult?>(null) }
    var openFailed by remember(request) { mutableStateOf(false) }
    val active = request
    LaunchedEffect(active) {
        if (active == null) return@LaunchedEffect
        result = try {
            CheckResult(load(active.preview))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RateLimited) {
            CheckResult(error = "请求过于频繁，请稍后重试")
        } catch (_: Exception) {
            CheckResult(error = "检查失败，请稍后重试")
        }
    }
    val busy = active != null && result == null
    val candidate = result?.candidate
    val failure = result?.error
    val message = when {
        openFailed -> "无法打开浏览器"
        failure != null -> failure
        busy -> "正在检查…"
        active == null -> null
        candidate == null -> if (preview) "暂无预发行版" else "暂无正式版"
        candidate.newer -> "发现新版本 ${candidate.label}"
        else -> "已是最新版本"
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("检查更新") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text("当前版本 $installed（$code）", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth().selectableGroup()) {
                    listOf("正式版", "预发行版").forEachIndexed { index, label ->
                        val selected = preview == (index == 1)
                        Row(
                            Modifier.weight(1f).heightIn(min = 48.dp).selectable(
                                selected, role = Role.RadioButton, onClick = {
                                    if (!selected) {
                                        request = null
                                        preview = index == 1
                                        prefs.edit().putBoolean("preview", preview).apply()
                                    }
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
                Row(Modifier.heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                    }
                    if (message != null) {
                        Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = if (failure != null || openFailed) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("关闭") } },
        confirmButton = {
            TextButton(onClick = { request = CheckRequest(preview) }, enabled = !busy) { Text("检查更新") }
            if (candidate?.newer == true) {
                TextButton(onClick = {
                    val link = feed.link(candidate)
                    openFailed = runCatching {
                        if (open != null) open(link) else context.startActivity(browserIntent(link))
                    }.isFailure
                }) { Text(if (candidate.apk == null) "查看发行页" else "下载更新") }
            }
        }
    )
}
