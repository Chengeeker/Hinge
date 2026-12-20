package dev.chengeeker.appinfo

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
    pulse: () -> Unit,
    activity: Activity,
    load: suspend (Boolean) -> Candidate? = { feed.check(it, installed, code) },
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
            CheckResult(error = "检查失败")
        }
    }
    val busy = active != null && result == null
    val candidate = result?.candidate
    val failure = result?.error
    val update = candidate?.takeIf { it.newer }
    val message = when {
        failure != null -> failure
        busy -> "正在检查…"
        active == null -> "尚未检查"
        candidate == null -> if (preview) "暂无预发行版" else "暂无正式版"
        update != null -> update.label
        else -> "已是最新版本"
    }
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 320.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = AlertDialogDefaults.containerColor
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 17.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "检查更新", Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                    fontSize = 20.sp, lineHeight = 29.sp, fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(14.dp))
                VersionRow("当前版本", "$installed（$code）")
                Spacer(Modifier.height(8.dp))
                VersionRow(if (update == null) "检查结果" else "最新版本", message,
                    busy = busy, error = failure != null, announce = true)
                Spacer(Modifier.height(14.dp))
                UpdateChannels(preview) { selected ->
                    pulse()
                    if (selected != preview) {
                        request = null
                        preview = selected
                        prefs.edit().putBoolean("preview", selected).apply()
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (update != null) {
                    Button(
                        onClick = {
                            pulse()
                            val link = feed.link(update)
                            openFailed = runCatching {
                                // Hinge uses a localized configuration context for resources.
                                // Only the host activity can open a browser in this task.
                                activity.startActivity(browserIntent(link))
                            }.isFailure
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        ReleaseActionIcon(download = update.apk != null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (update.apk == null) "查看发行页" else "下载更新", textAlign = TextAlign.Center)
                    }
                    if (openFailed) {
                        Text(
                            "无法打开浏览器",
                            Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                            color = colors.error, style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(
                        onClick = { pulse(); close() },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = if (update == null) colors.onSurface.copy(alpha = .07f) else Color.Transparent,
                            contentColor = colors.onSurfaceVariant
                        )
                    ) { Text("关闭", textAlign = TextAlign.Center) }
                    TextButton(
                        onClick = { pulse(); request = CheckRequest(preview) }, enabled = !busy,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = if (update == null) colors.secondaryContainer else Color.Transparent,
                            contentColor = if (update == null) colors.onSecondaryContainer else colors.primary,
                            disabledContainerColor = colors.onSurface.copy(alpha = .08f)
                        )
                    ) { Text("检查更新", textAlign = TextAlign.Center) }
                }
            }
        }
    }
}

@Composable
private fun VersionRow(
    label: String,
    value: String,
    busy: Boolean = false,
    error: Boolean = false,
    announce: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography.bodyMedium
    Row(
        Modifier.fillMaxWidth().heightIn(min = 22.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = colors.onSurfaceVariant, style = type)
        Spacer(Modifier.width(10.dp))
        if (busy) {
            Spacer(Modifier.weight(1f))
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(6.dp))
        }
        Text(
            value,
            (if (busy) Modifier else Modifier.weight(1f)).semantics {
                if (announce) liveRegion = LiveRegionMode.Polite
            },
            color = if (error) colors.error else colors.onSurface,
            textAlign = TextAlign.End, style = type
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UpdateChannels(preview: Boolean, select: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        listOf("正式版", "预发行版").forEachIndexed { index, label ->
            val selected = preview == (index == 1)
            SegmentedButton(
                selected = selected,
                onClick = { select(index == 1) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                modifier = Modifier.heightIn(min = 42.dp),
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = colors.primary.copy(alpha = .11f).compositeOver(AlertDialogDefaults.containerColor),
                    activeContentColor = colors.primary,
                    inactiveContainerColor = Color.Transparent,
                    inactiveContentColor = colors.onSurfaceVariant
                ),
                border = BorderStroke(1.dp, if (selected) colors.primary else colors.outline)
            ) {
                Text(label, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun ReleaseActionIcon(download: Boolean) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(18.dp)) {
        val unit = size.minDimension / 24f
        fun line(x1: Int, y1: Int, x2: Int, y2: Int) {
            drawLine(ink, Offset(x1 * unit, y1 * unit), Offset(x2 * unit, y2 * unit),
                strokeWidth = 2 * unit, cap = StrokeCap.Round)
        }
        if (download) {
            line(12, 3, 12, 15)
            line(7, 10, 12, 15)
            line(12, 15, 17, 10)
            line(4, 16, 4, 21)
            line(4, 21, 20, 21)
            line(20, 21, 20, 16)
        } else {
            line(10, 4, 4, 4)
            line(4, 4, 4, 20)
            line(4, 20, 20, 20)
            line(20, 20, 20, 14)
            line(10, 14, 20, 4)
            line(14, 4, 20, 4)
            line(20, 4, 20, 10)
        }
    }
}
