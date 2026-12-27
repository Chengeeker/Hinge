@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.hinge.office

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

private val repeatPresets = listOf(
    "" to "不重复",
    "FREQ=DAILY" to "每天",
    "FREQ=WEEKLY" to "每周",
    "FREQ=MONTHLY" to "每月",
    "FREQ=YEARLY" to "每年",
)

private val reminderPresets = listOf(
    -1 to "不提醒",
    0 to "准点",
    5 to "5 分钟前",
    15 to "15 分钟前",
    30 to "30 分钟前",
    60 to "1 小时前",
    1440 to "1 天前",
)

@Composable
internal fun CalendarEventDetailSheet(
    model: HingeModel,
    event: UnifiedCalendarEvent,
    onEdit: () -> Unit,
    onDeleted: (String) -> Unit,
    close: () -> Unit,
) {
    val context = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val canEditQili = event.sourceKind == CalendarSourceKinds.QILI_PERSONAL && !event.readOnly && event.uid.isNotBlank()
    val (startDate, endDate) = event.inclusiveDates()
    val timeText = if (event.allDay) {
        if (startDate == endDate) "$startDate · 全天" else "$startDate – $endDate · 全天"
    } else {
        val fmt = java.text.SimpleDateFormat("yyyy年M月d日 HH:mm", java.util.Locale.CHINA)
        val s = fmt.format(Date(event.start))
        val e = if (event.end != null && event.end > event.start) {
            val sameDay = startDate == endDate
            " – " + java.text.SimpleDateFormat(if (sameDay) "HH:mm" else "M月d日 HH:mm", java.util.Locale.CHINA).format(Date(event.end))
        } else ""
        s + e
    }
    val sourcesText = if (event.mergedSources.isNotEmpty()) event.mergedSources.joinToString("、")
    else CalendarSourceKinds.displayLabel(event.sourceKind, event.calendarName)
    val accent = event.eventColor?.takeIf { it != 0L }?.let { Color(it.toInt() or 0xFF000000.toInt()) }
        ?: MaterialTheme.colorScheme.primary

    if (confirmDelete) {
        HingeAlertDialog(
            onDismissRequest = { if (!busy) confirmDelete = false },
            title = { Text("删除这条日程？") },
            text = {
                Text(
                    if (event.recurrenceRule.isNotBlank()) "「${event.title}」是重复日程，删除将移除整个重复系列。"
                    else "确认从栖历删除「${event.title}」？",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = ""
                        model.run {
                            try {
                                val res = model.api.call(
                                    "qiliDeleteEvent",
                                    mapOf("uid" to event.uid, "davPath" to event.davPath, "etag" to event.etag),
                                ).asMap()
                                confirmDelete = false
                                onDeleted(if (res["queued"] == true) "已暂存删除，联网后自动同步" else "已删除日程")
                            } catch (e: Exception) {
                                confirmDelete = false
                                error = e.message.orEmpty()
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmDelete = false }) { Text("取消") } },
        )
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) close() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().hingeWindowTapFeedback().navigationBarsPadding().padding(bottom = 20.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(enabled = !busy, onClick = close) { HIcon("Symbols.arrow_back_rounded", "关闭") }
                Box(Modifier.size(10.dp).background(accent, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(
                    event.title,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = {
                    val ics = QiliIcal.buildEventIcs(
                        uid = event.uid.ifBlank { event.id.ifBlank { "event@hinge" } },
                        title = event.title,
                        startMs = event.start,
                        endMs = event.end ?: if (event.allDay) event.start + 86_400_000L else event.start + 3_600_000L,
                        allDay = event.allDay,
                        location = event.location,
                        description = event.description,
                        rrule = event.recurrenceRule,
                        reminderMinutes = event.reminderMinutes,
                    )
                    runCatching {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/calendar"
                            putExtra(Intent.EXTRA_SUBJECT, event.title)
                            putExtra(Intent.EXTRA_TEXT, ics)
                        }
                        context.startActivity(Intent.createChooser(send, "分享日程"))
                    }
                }) { HIcon("Symbols.share_rounded", "分享日程", size = 20.dp) }
            }

            Column(
                Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DetailInfoRow("Symbols.schedule_rounded", timeText)
                if (event.recurrenceRule.isNotBlank()) {
                    DetailInfoRow("Symbols.sync_rounded", QiliIcal.describeRRule(event.recurrenceRule))
                }
                if (event.reminderMinutes.isNotEmpty()) {
                    DetailInfoRow(
                        "Symbols.notifications_rounded",
                        event.reminderMinutes.joinToString("、") { QiliIcal.describeReminder(it) },
                    )
                }
                if (event.location.isNotBlank()) {
                    DetailInfoRow("Symbols.location_on_rounded", event.location.trim())
                }
                if (event.description.isNotBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            event.description.trim(),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "来源：$sourcesText${if (event.readOnly) " · 只读" else ""}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (event.pendingSync) {
                        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(6.dp)) {
                            Text(
                                "待同步",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (event.possibleDuplicate) {
                    Text("存在同名且时间相近的另一条日程，未自动合并。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                }
                if (event.conflictNote.isNotEmpty()) {
                    Text(event.conflictNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                }
                if (error.isNotEmpty()) {
                    Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (busy) HingeLinearProgressIndicator(Modifier.fillMaxWidth())
            }

            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (canEditQili) {
                    HingeOutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                        onClick = { confirmDelete = true },
                    ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                    HingeFilledButton(
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                        onClick = onEdit,
                    ) { Text("编辑") }
                } else {
                    HingeOutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = close) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
private fun DetailInfoRow(icon: String, text: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        HIcon(icon, size = 20.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

@Composable
internal fun CalendarEventEditorSheet(
    model: HingeModel,
    initialDate: LocalDate,
    editing: UnifiedCalendarEvent?,
    qiliEnabled: Boolean,
    phoneAllowed: Boolean,
    onSaved: (String) -> Unit,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    val utc = ZoneId.of("UTC")
    val isEdit = editing != null

    val initialStartZdt = remember(editing, initialDate) {
        if (editing != null) {
            Instant.ofEpochMilli(editing.start).atZone(if (editing.allDay) utc else zone)
        } else {
            initialDate.atTime(9, 0).atZone(zone)
        }
    }
    val initialEndZdt = remember(editing, initialDate) {
        if (editing != null && editing.end != null && editing.end > editing.start) {
            if (editing.allDay) {
                Instant.ofEpochMilli(editing.end - 86_400_000L).atZone(utc)
            } else {
                Instant.ofEpochMilli(editing.end).atZone(zone)
            }
        } else {
            initialStartZdt.plusHours(1)
        }
    }

    var title by remember { mutableStateOf(editing?.title.orEmpty()) }
    var location by remember { mutableStateOf(editing?.location.orEmpty()) }
    var description by remember { mutableStateOf(editing?.description.orEmpty()) }
    var allDay by remember { mutableStateOf(editing?.allDay == true) }
    var startDate by remember { mutableStateOf(initialStartZdt.toLocalDate()) }
    var startTime by remember { mutableStateOf(if (editing?.allDay == true) LocalTime.of(9, 0) else initialStartZdt.toLocalTime().withSecond(0).withNano(0)) }
    var endDate by remember { mutableStateOf(initialEndZdt.toLocalDate().let { if (it < startDate) startDate else it }) }
    var endTime by remember { mutableStateOf(if (editing?.allDay == true) LocalTime.of(10, 0) else initialEndZdt.toLocalTime().withSecond(0).withNano(0)) }
    var rrule by remember {
        val raw = editing?.recurrenceRule.orEmpty()
        val match = repeatPresets.firstOrNull { it.first.isNotEmpty() && raw.contains(it.first, ignoreCase = true) }?.first.orEmpty()
        mutableStateOf(if (raw.isNotBlank() && match.isEmpty()) raw else match)
    }
    var reminder by remember {
        mutableStateOf(editing?.reminderMinutes?.firstOrNull() ?: -1)
    }
    var saveToQili by remember { mutableStateOf(qiliEnabled || isEdit) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    val timeFmt = DateTimeFormatter.ofPattern("HH:mm")

    fun pickDate(current: LocalDate, onPicked: (LocalDate) -> Unit) {
        DatePickerDialog(
            context,
            { _, y, m, d -> onPicked(LocalDate.of(y, m + 1, d)) },
            current.year,
            current.monthValue - 1,
            current.dayOfMonth,
        ).show()
    }

    fun pickTime(current: LocalTime, onPicked: (LocalTime) -> Unit) {
        TimePickerDialog(
            context,
            { _, h, m -> onPicked(LocalTime.of(h, m)) },
            current.hour,
            current.minute,
            true,
        ).show()
    }

    Dialog(
        onDismissRequest = { if (!busy) close() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize().hingeWindowTapFeedback(),
            containerColor = MaterialTheme.colorScheme.surface,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                TopAppBar(
                    expandedHeight = 56.dp,
                    windowInsets = WindowInsets.statusBars,
                    navigationIcon = {
                        IconButton(enabled = !busy, onClick = close) { HIcon("Symbols.arrow_back_rounded", "取消") }
                    },
                    title = { Text(if (isEdit) "编辑日程" else "新建日程", style = MaterialTheme.typography.titleLarge) },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                )
            },
            bottomBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        if (error.isNotEmpty()) {
                            Text(
                                error,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                            )
                        }
                        if (busy) HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            HingeOutlinedButton(modifier = Modifier.weight(1f), enabled = !busy, onClick = close) { Text("取消") }
                            HingeFilledButton(
                                modifier = Modifier.weight(1f),
                                enabled = !busy && title.isNotBlank(),
                                onClick = {
                                    busy = true
                                    error = ""
                                    val startMs = if (allDay) startDate.atStartOfDay(utc).toInstant().toEpochMilli()
                                    else startDate.atTime(startTime).atZone(zone).toInstant().toEpochMilli()
                                    val rawEndMs = if (allDay) endDate.plusDays(1).atStartOfDay(utc).toInstant().toEpochMilli()
                                    else endDate.atTime(endTime).atZone(zone).toInstant().toEpochMilli()
                                    val endMs = if (rawEndMs > startMs) rawEndMs else if (allDay) startMs + 86_400_000L else startMs + 3_600_000L
                                    val reminders = if (reminder >= 0) listOf(reminder) else emptyList()
                                    model.run {
                                        try {
                                            if (isEdit && editing != null) {
                                                val res = model.api.call(
                                                    "qiliUpdateEvent",
                                                    mapOf(
                                                        "uid" to editing.uid,
                                                        "davPath" to editing.davPath,
                                                        "etag" to editing.etag,
                                                        "title" to title.trim(),
                                                        "start" to startMs,
                                                        "end" to endMs,
                                                        "allDay" to allDay,
                                                        "location" to location.trim(),
                                                        "description" to description.trim(),
                                                        "rrule" to rrule,
                                                        "reminderMinutes" to reminders,
                                                    ),
                                                ).asMap()
                                                onSaved(if (res["queued"] == true) "已暂存修改，联网后自动同步" else "已更新日程")
                                            } else if (saveToQili && qiliEnabled) {
                                                val res = model.api.call(
                                                    "qiliCreateEvent",
                                                    mapOf(
                                                        "title" to title.trim(),
                                                        "start" to startMs,
                                                        "end" to endMs,
                                                        "allDay" to allDay,
                                                        "location" to location.trim(),
                                                        "description" to description.trim(),
                                                        "rrule" to rrule,
                                                        "reminderMinutes" to reminders,
                                                    ),
                                                ).asMap()
                                                onSaved(if (res["queued"] == true) "已暂存日程，联网后自动同步" else "已保存到栖历")
                                            } else {
                                                model.api.call(
                                                    "calendarCreate",
                                                    mapOf(
                                                        "title" to title.trim(),
                                                        "start" to startMs,
                                                        "end" to endMs,
                                                        "allDay" to allDay,
                                                        "location" to location.trim(),
                                                    ),
                                                )
                                                onSaved("")
                                            }
                                            close()
                                        } catch (e: Exception) {
                                            error = e.message?.trim().takeUnless { it.isNullOrEmpty() || it.equals("null", ignoreCase = true) } ?: "保存失败，请稍后重试"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                            ) { Text("保存") }
                        }
                    }
                }
            },
        ) { innerPadding ->
            Column(
                Modifier.fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (isEdit && !editing?.recurrenceRule.isNullOrBlank()) {
                    Text(
                        "这是重复日程，保存将更新整个重复系列。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }

                HingeTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("标题") }, maxLines = 1, enabled = !busy)

                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(enabled = !busy) { allDay = !allDay },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("全天", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            Switch(checked = allDay, onCheckedChange = null, enabled = !busy)
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("开始", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(48.dp))
                            TextButton(enabled = !busy, onClick = {
                                pickDate(startDate) { picked ->
                                    startDate = picked
                                    if (endDate < picked) endDate = picked
                                }
                            }) { Text(startDate.format(dateFmt)) }
                            if (!allDay) {
                                TextButton(enabled = !busy, onClick = { pickTime(startTime) { startTime = it } }) {
                                    Text(startTime.format(timeFmt))
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("结束", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(48.dp))
                            TextButton(enabled = !busy, onClick = {
                                pickDate(endDate) { picked -> endDate = if (picked < startDate) startDate else picked }
                            }) { Text(endDate.format(dateFmt)) }
                            if (!allDay) {
                                TextButton(enabled = !busy, onClick = { pickTime(endTime) { endTime = it } }) {
                                    Text(endTime.format(timeFmt))
                                }
                            }
                        }
                    }
                }

                if (saveToQili && qiliEnabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("重复", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            repeatPresets.forEach { (rule, label) ->
                                FilterChip(
                                    selected = rrule == rule,
                                    onClick = { rrule = rule },
                                    label = { Text(label) },
                                    enabled = !busy,
                                )
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("提醒", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            reminderPresets.forEach { (min, label) ->
                                FilterChip(
                                    selected = reminder == min,
                                    onClick = { reminder = min },
                                    label = { Text(label) },
                                    enabled = !busy,
                                )
                            }
                        }
                    }
                }

                HingeTextField(location, { location = it }, Modifier.fillMaxWidth(), label = { Text("地点（可选）") }, maxLines = 1, enabled = !busy)
                if (saveToQili && qiliEnabled) {
                    HingeTextField(description, { description = it }, Modifier.fillMaxWidth(), label = { Text("备注（可选）") }, maxLines = 3, enabled = !busy)
                }
                if (!isEdit && qiliEnabled && phoneAllowed) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(enabled = !busy) { saveToQili = !saveToQili },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("保存到栖历 · 个人日历", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        Switch(checked = saveToQili, onCheckedChange = null, enabled = !busy)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
internal fun CalendarManagePage(
    model: HingeModel,
    back: () -> Unit,
) {
    val context = LocalContext.current
    val sources = model.calendarSources
    var status by remember { mutableStateOf<Map<String, Any?>>(emptyMap()) }
    var server by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var includePersonal by remember { mutableStateOf(true) }
    var includeGoogle by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var section by remember { mutableIntStateOf(0) } // 0=来源, 1=同步/账号, 2=管理

    // One-shot web-admin state (web password is never persisted).
    var webPassword by remember { mutableStateOf("") }
    var googleFeedUrl by remember { mutableStateOf("") }
    var webLoaded by remember { mutableStateOf(false) }
    var googleConnected by remember { mutableStateOf(false) }
    var googleLastSync by remember { mutableLongStateOf(0L) }
    var googleError by remember { mutableStateOf("") }
    var devices by remember { mutableStateOf<List<Map<String, Any?>>>(emptyList()) }
    var pendingExportCollection by remember { mutableStateOf("personal") }

    fun cleanError(e: Exception, fallback: String): String =
        e.message?.trim().takeUnless { it.isNullOrEmpty() || it.equals("null", ignoreCase = true) } ?: fallback

    fun applyWebState(data: Map<String, Any?>) {
        val g = data["google"].asMap()
        googleConnected = g["connected"] == true
        googleLastSync = g.number("lastSyncMs")
        googleError = g.text("error").trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
        devices = data["devices"].asRows()
        webLoaded = true
    }

    LaunchedEffect(Unit) {
        val loaded = runCatching { model.api.call("qiliStatus").asMap() }.getOrDefault(emptyMap())
        status = loaded
        server = loaded.text("server")
        username = loaded.text("username")
        includePersonal = loaded["includePersonal"] != false
        includeGoogle = loaded["includeGoogle"] != false
        if (sources.isEmpty()) section = 1
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true; error = ""; notice = ""
        model.run {
            try {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val res = model.api.call("qiliImportIcs", mapOf("ics" to text)).asMap()
                notice = "导入完成：新增 ${res.number("added")} · 跳过 ${res.number("skipped")} · 失败 ${res.number("failed")}"
                model.calendarRevision++
            } catch (e: Exception) {
                error = cleanError(e, "导入失败")
            } finally {
                busy = false
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/calendar")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true; error = ""; notice = ""
        model.run {
            try {
                val ics = model.api.call("qiliExportIcs", mapOf("collectionId" to pendingExportCollection))?.toString().orEmpty()
                context.contentResolver.openOutputStream(uri)?.use { it.write(ics.toByteArray(Charsets.UTF_8)) }
                notice = "已导出 .ics 备份"
            } catch (e: Exception) {
                error = cleanError(e, "导出失败")
            } finally {
                busy = false
            }
        }
    }

    val connected = status["enabled"] == true
    val pendingCount = status.number("pendingCount").toInt()
    val hiddenIds = (status["hiddenSourceIds"] as? List<*>)?.mapNotNull { it?.toString() }?.toSet().orEmpty()
    val dupNames = remember(sources) { sources.groupingBy { it.displayName }.eachCount() }
    val seenNameIndex = mutableMapOf<String, Int>()
    val tabLabels = if (connected) listOf("来源", "同步", "管理") else listOf("来源", "账号")
    if (section >= tabLabels.size) section = tabLabels.lastIndex

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                expandedHeight = 56.dp,
                title = { Text("日历管理", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(enabled = !busy, onClick = back) { HIcon("Symbols.arrow_back_rounded", "返回上一页") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    if (notice.isNotEmpty()) {
                        Text(
                            notice,
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                        )
                    }
                    if (error.isNotEmpty()) {
                        Text(
                            error,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                        )
                    }
                    if (busy) HingeLinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (connected) {
                            HingeOutlinedButton(
                                modifier = Modifier.weight(1f),
                                enabled = !busy,
                                onClick = {
                                    model.run {
                                        model.api.call("qiliLogout")
                                        model.calendarRevision++
                                        back()
                                    }
                                },
                            ) { Text("退出登录", color = MaterialTheme.colorScheme.error) }
                        } else {
                            HingeOutlinedButton(modifier = Modifier.weight(1f), enabled = !busy, onClick = back) { Text("取消") }
                        }
                        HingeFilledButton(
                            modifier = Modifier.weight(1f),
                            enabled = !busy && (connected || (server.isNotBlank() && username.isNotBlank() && password.isNotEmpty())),
                            onClick = {
                                busy = true; error = ""; notice = ""
                                model.run {
                                    try {
                                        if (!connected) {
                                            model.api.call(
                                                "qiliLogin",
                                                mapOf(
                                                    "server" to server.trim(),
                                                    "username" to username.trim(),
                                                    "password" to password,
                                                    "includePersonal" to true,
                                                    "includeGoogle" to true,
                                                ),
                                            )
                                        } else {
                                            model.api.call(
                                                "qiliUpdateOptions",
                                                mapOf("includePersonal" to includePersonal, "includeGoogle" to includeGoogle),
                                            )
                                        }
                                        model.calendarRevision++
                                        back()
                                    } catch (e: Exception) {
                                        error = cleanError(e, if (connected) "保存失败" else "登录失败")
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { Text(if (connected) "保存" else "登录") }
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            Modifier.fillMaxSize()
                .padding(innerPadding),
        ) {
            SingleChoiceSegmentedButtonRow(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                tabLabels.forEachIndexed { idx, label ->
                    SegmentedButton(
                        selected = section == idx,
                        onClick = { section = idx; error = ""; notice = "" },
                        shape = SegmentedButtonDefaults.itemShape(idx, tabLabels.size),
                    ) { Text(label, maxLines = 1) }
                }
            }

            Column(
                Modifier.fillMaxWidth().weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (section) {
                    0 -> {
                        if (sources.isEmpty()) {
                            Text("当前没有可筛选的日历来源。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                                    sources.forEachIndexed { rowIdx, src ->
                                        val visible = src.sourceId !in hiddenIds
                                        val dotColor = src.color?.takeIf { it != 0L }?.let { Color(it.toInt() or 0xFF000000.toInt()) }
                                            ?: MaterialTheme.colorScheme.primary
                                        val idx = (seenNameIndex[src.displayName] ?: 0) + 1
                                        seenNameIndex[src.displayName] = idx
                                        val label = if ((dupNames[src.displayName] ?: 1) > 1) "${src.displayName} $idx" else src.displayName
                                        Row(
                                            Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = !busy) {
                                                model.run {
                                                    val next = model.api.call(
                                                        "qiliSetSourceHidden",
                                                        mapOf("sourceId" to src.sourceId, "hidden" to visible),
                                                    ).asMap()
                                                    status = next
                                                    model.calendarRevision++
                                                }
                                            },
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(Modifier.size(10.dp).background(dotColor, CircleShape))
                                            Spacer(Modifier.width(12.dp))
                                            Text(label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                            Text("${src.eventCount}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Spacer(Modifier.width(12.dp))
                                            Switch(checked = visible, onCheckedChange = null, enabled = !busy)
                                        }
                                        if (rowIdx < sources.lastIndex) {
                                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    1 -> {
                        if (!connected) {
                            HingeTextField(server, { server = it }, Modifier.fillMaxWidth(), label = { Text("栖历服务器地址") }, placeholder = { Text("https://qili.example.com") }, maxLines = 1, enabled = !busy)
                            HingeTextField(username, { username = it }, Modifier.fillMaxWidth(), label = { Text("用户名") }, maxLines = 1, enabled = !busy)
                            HingeTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("密码") }, placeholder = { Text("网页密码或设备密码") }, maxLines = 1, enabled = !busy, visualTransformation = PasswordVisualTransformation())
                        } else {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(status.text("username"), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        val host = status.text("server").removePrefix("https://").trimEnd('/')
                                        val last = status.number("lastSyncMs")
                                        val sub = buildList {
                                            add(host)
                                            if (last > 0L) add("同步于 ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(Date(last))}")
                                            if (pendingCount > 0) add("待同步 $pendingCount")
                                        }.joinToString(" · ")
                                        Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    IconButton(enabled = !busy, onClick = {
                                        model.calendarRevision++
                                        notice = "已触发同步"
                                    }) { HIcon("Symbols.sync_rounded", "立即同步", size = 22.dp) }
                                }
                            }
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                                    Row(
                                        Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = !busy) { includePersonal = !includePersonal },
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text("个人日历", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                        Switch(checked = includePersonal, onCheckedChange = null, enabled = !busy)
                                    }
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                    Row(
                                        Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = !busy) { includeGoogle = !includeGoogle },
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text("Google 订阅", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                        Switch(checked = includeGoogle, onCheckedChange = null, enabled = !busy)
                                    }
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text("导入与备份", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                HingeOutlinedButton(
                                    modifier = Modifier.weight(1f),
                                    enabled = !busy,
                                    onClick = { importLauncher.launch(arrayOf("text/calendar", "application/octet-stream", "*/*")) },
                                ) { Text("导入 .ics", maxLines = 1) }
                                HingeOutlinedButton(
                                    modifier = Modifier.weight(1f),
                                    enabled = !busy,
                                    onClick = {
                                        pendingExportCollection = "personal"
                                        exportLauncher.launch("qili-personal.ics")
                                    },
                                ) { Text("导出个人", maxLines = 1) }
                                HingeOutlinedButton(
                                    modifier = Modifier.weight(1f),
                                    enabled = !busy,
                                    onClick = {
                                        pendingExportCollection = "google"
                                        exportLauncher.launch("qili-google.ics")
                                    },
                                ) { Text("导出订阅", maxLines = 1) }
                            }
                        }
                    }
                    2 -> {
                        if (!webLoaded) {
                            Text(
                                "管理 Google 订阅与已授权设备需临时验证栖历网页密码，不会保存密码。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            HingeTextField(
                                webPassword, { webPassword = it },
                                Modifier.fillMaxWidth(),
                                label = { Text("栖历网页密码") },
                                maxLines = 1, enabled = !busy,
                                visualTransformation = PasswordVisualTransformation(),
                            )
                            HingeFilledButton(
                                enabled = !busy && webPassword.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    busy = true; error = ""; notice = ""
                                    model.run {
                                        try {
                                            val data = model.api.call("qiliWebState", mapOf("password" to webPassword)).asMap()
                                            applyWebState(data)
                                        } catch (e: Exception) {
                                            error = cleanError(e, "读取管理状态失败，请检查网页密码")
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                            ) { Text("验证并读取") }
                        } else {
                            Text("Google 日历订阅", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (googleConnected) {
                                        val syncLabel = if (googleLastSync > 0L) {
                                            "已订阅 · 上次同步 ${java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.CHINA).format(Date(googleLastSync))}"
                                        } else "已订阅"
                                        Text(syncLabel, style = MaterialTheme.typography.bodyLarge)
                                        Text(
                                            "订阅网址已加密保存于栖历服务端，不会回传原网址。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        if (googleError.isNotBlank()) {
                                            Text(googleError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                        }
                                    } else {
                                        Text("未设置订阅", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            HingeTextField(
                                googleFeedUrl, { googleFeedUrl = it },
                                Modifier.fillMaxWidth(),
                                label = { Text(if (googleConnected) "更换订阅网址（/basic.ics）" else "Google iCal 网址（/basic.ics）") },
                                placeholder = if (googleConnected) ({ Text("粘贴新的 Google iCal 网址以覆盖") }) else null,
                                maxLines = 1, enabled = !busy,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                HingeFilledButton(
                                    modifier = Modifier.weight(1f),
                                    enabled = !busy && googleFeedUrl.isNotBlank(),
                                    onClick = {
                                        busy = true; error = ""; notice = ""
                                        model.run {
                                            try {
                                                model.api.call("qiliGoogleAction", mapOf("password" to webPassword, "action" to "google", "url" to googleFeedUrl.trim()))
                                                googleFeedUrl = ""
                                                val refreshed = model.api.call("qiliWebState", mapOf("password" to webPassword)).asMap()
                                                applyWebState(refreshed)
                                                notice = "已保存并同步 Google 订阅"
                                                model.calendarRevision++
                                            } catch (e: Exception) {
                                                error = cleanError(e, "保存订阅失败")
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                ) { Text("保存订阅", maxLines = 1) }
                                if (googleConnected) {
                                    HingeOutlinedButton(
                                        modifier = Modifier.weight(1f),
                                        enabled = !busy,
                                        onClick = {
                                            busy = true; error = ""; notice = ""
                                            model.run {
                                                try {
                                                    model.api.call("qiliGoogleAction", mapOf("password" to webPassword, "action" to "refresh"))
                                                    val refreshed = model.api.call("qiliWebState", mapOf("password" to webPassword)).asMap()
                                                    applyWebState(refreshed)
                                                    notice = "已刷新 Google 订阅"
                                                    model.calendarRevision++
                                                } catch (e: Exception) {
                                                    error = cleanError(e, "刷新订阅失败")
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                    ) { Text("刷新", maxLines = 1) }
                                    HingeOutlinedButton(
                                        modifier = Modifier.weight(1f),
                                        enabled = !busy,
                                        onClick = {
                                            busy = true; error = ""; notice = ""
                                            model.run {
                                                try {
                                                    model.api.call("qiliGoogleAction", mapOf("password" to webPassword, "action" to "disconnect"))
                                                    val refreshed = model.api.call("qiliWebState", mapOf("password" to webPassword)).asMap()
                                                    applyWebState(refreshed)
                                                    notice = "已取消订阅"
                                                    model.calendarRevision++
                                                } catch (e: Exception) {
                                                    error = cleanError(e, "取消订阅失败")
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                    ) { Text("取消", color = MaterialTheme.colorScheme.error, maxLines = 1) }
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text("已授权设备", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (devices.isEmpty()) {
                                Text("暂无设备密码记录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                                        devices.forEachIndexed { idx, d ->
                                            val id = d.text("id")
                                            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(d.text("name"), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    val ts = d.number("createdMs")
                                                    if (ts > 0L) Text(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA).format(Date(ts)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                TextButton(enabled = !busy, onClick = {
                                                    busy = true; error = ""; notice = ""
                                                    model.run {
                                                        try {
                                                            model.api.call("qiliRevokeDevice", mapOf("password" to webPassword, "deviceId" to id))
                                                            devices = devices.filterNot { it.text("id") == id }
                                                            notice = "已撤销设备"
                                                        } catch (e: Exception) {
                                                            error = cleanError(e, "撤销设备失败")
                                                        } finally {
                                                            busy = false
                                                        }
                                                    }
                                                }) { Text("撤销", color = MaterialTheme.colorScheme.error) }
                                            }
                                            if (idx < devices.lastIndex) {
                                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}
