@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.hinge.office

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.text.DateFormat
import java.util.Date
import kotlin.math.ceil
import kotlin.math.roundToInt

@Composable fun PermissionCard(model:HingeModel, icon:String,title:String,message:String,request:String,refresh:()->Unit) = OriginalCard(color=MaterialTheme.colorScheme.surfaceContainerHigh) {
    Row(Modifier.padding(18.dp),verticalAlignment=Alignment.CenterVertically) {
        HIcon(icon,color=MaterialTheme.colorScheme.primary); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)){Text(title);Text(message)}
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            HingeOutlinedButton(onClick={model.run{model.api.call("openAppSettings")}}){Text("系统设置")}
            HingeFilledButton(onClick={model.run{model.api.call(request);refresh()}}){Text("授予权限")}
        }
    }
}

@Composable fun OriginalCalendar(model:HingeModel, onOpenManage: () -> Unit = {}) {
    var phoneRows by remember { mutableStateOf<List<Map<String,Any?>>>(emptyList()) }
    var qiliRows by remember { mutableStateOf<List<Map<String,Any?>>>(emptyList()) }
    var qiliStatus by remember { mutableStateOf<Map<String,Any?>>(emptyMap()) }
    var allowed by remember { mutableStateOf<Boolean?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf(LocalDate.now()) }
    var month by remember { mutableStateOf(YearMonth.now()) }
    var loading by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    var showYearPicker by remember { mutableStateOf(false) }
    var showMonthPicker by remember { mutableStateOf(false) }
    var showEditor by remember { mutableStateOf(false) }
    var editingEvent by remember { mutableStateOf<UnifiedCalendarEvent?>(null) }
    var inspectedEvent by remember { mutableStateOf<UnifiedCalendarEvent?>(null) }
    var listView by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    // Hydrate last-known cached events instantly before network/provider refresh runs.
    LaunchedEffect(Unit) {
        val status = runCatching { model.api.call("qiliStatus").asMap() }.getOrDefault(emptyMap())
        qiliStatus = status
        val cached = runCatching { model.api.call("qiliCachedEvents").asMap() }.getOrDefault(emptyMap())
        val cachedQili = cached["qiliRows"].asRows()
        val cachedPhone = cached["phoneRows"].asRows()
        if (cachedQili.isNotEmpty() && qiliRows.isEmpty()) qiliRows = cachedQili
        if (cachedPhone.isNotEmpty() && phoneRows.isEmpty()) phoneRows = cachedPhone
    }

    LaunchedEffect(revision, model.calendarRevision, model.foreground) {
        loading = true
        failure = ""
        val errs = mutableListOf<String>()
        try {
            val status = runCatching { model.api.call("qiliStatus").asMap() }.getOrDefault(emptyMap())
            qiliStatus = status
            val qiliEnabled = status["enabled"] == true
            val hasPerm = model.api.call("hasCalendarPermission") == true
            allowed = hasPerm

            coroutineScope {
                val qiliDeferred = if (qiliEnabled) async {
                    try {
                        qiliRows = model.api.call("qiliEvents").asRows()
                        qiliStatus = runCatching { model.api.call("qiliStatus").asMap() }.getOrDefault(qiliStatus)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errs.add("栖历：${e.message.orEmpty()}")
                    }
                } else {
                    qiliRows = emptyList()
                    null
                }
                val phoneDeferred = if (hasPerm) async {
                    try {
                        phoneRows = model.api.call("calendarEvents").asRows()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errs.add("手机：${e.message.orEmpty()}")
                    }
                } else {
                    phoneRows = emptyList()
                    null
                }
                qiliDeferred?.await()
                phoneDeferred?.await()
            }
            failure = errs.joinToString("\n")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message.orEmpty()
        } finally {
            loading = false
        }
    }

    val qiliEnabled = qiliStatus["enabled"] == true
    val pendingCount = qiliStatus.number("pendingCount").toInt()
    val hiddenSourceIds = remember(qiliStatus) {
        (qiliStatus["hiddenSourceIds"] as? List<*>)?.mapNotNull { it?.toString() }?.toSet().orEmpty()
    }
    val mergedResult = remember(qiliRows, phoneRows, hiddenSourceIds) {
        val combined = (qiliRows + phoneRows).map(UnifiedCalendarEvent::fromMap)
        CalendarEventDeduplicator.merge(combined, hiddenSourceIds)
    }
    LaunchedEffect(mergedResult.sources) {
        model.calendarSources = mergedResult.sources
    }
    val filteredEvents = remember(mergedResult, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) mergedResult.events
        else mergedResult.events.filter {
            it.title.contains(q, true) || it.location.contains(q, true) || it.description.contains(q, true)
        }
    }
    val eventsByDate = remember(filteredEvents) {
        val map = HashMap<LocalDate, MutableList<UnifiedCalendarEvent>>()
        val zone = ZoneId.systemDefault()
        for (event in filteredEvents) {
            val (startDate, endDate) = event.inclusiveDates(zone)
            var d = startDate
            while (!d.isAfter(endDate)) {
                map.getOrPut(d) { mutableListOf() }.add(event)
                d = d.plusDays(1)
            }
        }
        map.values.forEach { day ->
            day.sortWith(compareByDescending<UnifiedCalendarEvent> { it.allDay }.thenBy { it.start }.thenBy { it.title })
        }
        map
    }

    @Composable fun EventRow(event: UnifiedCalendarEvent, onClick: () -> Unit) {
        val accent = event.eventColor?.takeIf { it != 0L }?.let { Color(it.toInt() or 0xFF000000.toInt()) } ?: MaterialTheme.colorScheme.primary
        OriginalCard(Modifier.padding(bottom = 10.dp).clickable(onClick = onClick)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(4.dp).height(36.dp).clip(RoundedCornerShape(2.dp)).background(accent))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(event.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (event.pendingSync) {
                            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(6.dp)) {
                                Text("待同步", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                        } else if (event.possibleDuplicate || event.conflictNote.isNotEmpty()) {
                            Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(6.dp)) {
                                Text(
                                    if (event.conflictNote.isNotEmpty()) "有差异" else "疑似重复",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    val time = if (event.allDay) "全天" else {
                        val s = java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(Date(event.start))
                        val e = if (event.end != null && event.end > event.start) "–${java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(Date(event.end))}" else ""
                        s + e
                    }
                    val subtitle = buildList {
                        add(time)
                        if (event.location.isNotBlank()) add(event.location.trim())
                        if (event.recurrenceRule.isNotBlank()) add(QiliIcal.describeRRule(event.recurrenceRule))
                        if (event.reminderMinutes.isNotEmpty()) add("提醒")
                    }.joinToString(" · ")
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (event.description.isNotBlank()) {
                        Text(event.description.trim(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    OriginalPage(model.settings["floatingCapsuleNavigation"] == true) {
        if (searchOpen) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                leadingIcon = {
                    IconButton(onClick = { searchOpen = false; searchQuery = "" }) {
                        HIcon("Symbols.arrow_back_rounded", "关闭搜索", size = 20.dp)
                    }
                },
                trailingIcon = if (searchQuery.isEmpty()) null else ({
                    IconButton(onClick = { searchQuery = "" }) { HIcon("Symbols.close_rounded", "清空", size = 20.dp) }
                }),
                placeholder = { Text("搜索日程标题、地点或备注") },
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
        } else {
            // Balanced compact header: summary on left, 4 clean icon actions on right.
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                val summary = buildList {
                    if (mergedResult.events.isNotEmpty()) add("${mergedResult.events.size} 条日程")
                    else if (!loading) add("暂无日程")
                    if (hiddenSourceIds.isNotEmpty()) add("已筛选")
                    if (pendingCount > 0) add("待同步 $pendingCount")
                }.joinToString(" · ")
                Text(
                    if (summary.isEmpty()) "正在读取日程" else summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(onClick = { searchOpen = true }) { HIcon("Symbols.search_rounded", "搜索日程") }
                IconButton(onClick = { listView = !listView }) {
                    HIcon(
                        if (listView) "Symbols.calendar_view_month_rounded" else "Symbols.view_agenda_rounded",
                        if (listView) "月视图" else "列表视图",
                    )
                }
                if (qiliEnabled || allowed == true) {
                    IconButton(onClick = { editingEvent = null; showEditor = true }) { HIcon("Symbols.add_rounded", "新建日程") }
                }
                IconButton(onClick = onOpenManage) { HIcon("Symbols.tune_rounded", "日历管理") }
            }
        }
        Spacer(Modifier.height(6.dp))

        if (allowed == false && !qiliEnabled && mergedResult.events.isEmpty()) {
            PermissionCard(model, "Symbols.calendar_month_rounded", "需要日历读取权限", "也可点击右上角管理按钮直接登录栖历。", "requestCalendarPermission") { revision++ }
            Spacer(Modifier.height(8.dp))
        }
        if (failure.isNotEmpty()) {
            OriginalError("更新未完成", failure)
            Spacer(Modifier.height(8.dp))
        }
        if (allowed != false || qiliEnabled || mergedResult.events.isNotEmpty()) {
            if (listView || searchQuery.isNotBlank()) {
                val sortedDays = eventsByDate.keys.sorted()
                val todayDate = LocalDate.now()
                val displayDays = if (searchQuery.isNotBlank()) sortedDays else sortedDays.filter { !it.isBefore(todayDate.minusDays(7)) }.ifEmpty { sortedDays }
                if (loading) HingeLinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp))
                if (displayDays.isEmpty()) {
                    OriginalEmpty(
                        "Symbols.calendar_month_rounded",
                        if (searchQuery.isNotBlank()) "未找到匹配的日程" else "暂无日程",
                        "",
                    )
                } else {
                    displayDays.forEach { day ->
                        val header = when (day) {
                            todayDate -> "今天 · ${day.monthValue}月${day.dayOfMonth}日"
                            todayDate.plusDays(1) -> "明天 · ${day.monthValue}月${day.dayOfMonth}日"
                            else -> "${day.year}年${day.monthValue}月${day.dayOfMonth}日"
                        }
                        Text(
                            header,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (day == todayDate) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp, top = 10.dp, bottom = 6.dp),
                        )
                        eventsByDate[day].orEmpty().forEach { ev ->
                            EventRow(ev) { inspectedEvent = ev }
                        }
                    }
                }
            } else {
                OriginalCard {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { showYearPicker = true }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    "${month.year}年",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.W600,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                HIcon("Symbols.arrow_drop_down_rounded", "选择年份", size = 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Spacer(Modifier.width(2.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { showMonthPicker = true }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    "${month.monthValue}月",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.W600,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                HIcon("Symbols.arrow_drop_down_rounded", "选择月份", size = 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Spacer(Modifier.weight(1f))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                IconButton(
                                    onClick = { month = month.minusMonths(1) },
                                    modifier = Modifier.size(36.dp),
                                ) { HIcon("Symbols.chevron_left_rounded", "上个月", size = 20.dp) }
                                IconButton(
                                    onClick = { selected = LocalDate.now(); month = YearMonth.from(selected) },
                                    modifier = Modifier.size(36.dp),
                                ) { HIcon("Symbols.today_rounded", "回到今天", size = 18.dp) }
                                IconButton(
                                    onClick = { month = month.plusMonths(1) },
                                    modifier = Modifier.size(36.dp),
                                ) { HIcon("Symbols.chevron_right_rounded", "下个月", size = 20.dp) }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row { listOf("一", "二", "三", "四", "五", "六", "日").forEach { Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { Text(it, style = MaterialTheme.typography.labelMedium) } } }
                        Spacer(Modifier.height(6.dp))
                        val first = month.atDay(1).minusDays((month.atDay(1).dayOfWeek.value - 1).toLong())
                        repeat(6) { week ->
                            Row {
                                repeat(7) { day ->
                                    val date = first.plusDays((week * 7 + day).toLong())
                                    val chosen = date == selected
                                    val today = date == LocalDate.now()
                                    val scheme = MaterialTheme.colorScheme
                                    val background by androidx.compose.animation.animateColorAsState(
                                        if (chosen) scheme.primary else Color.Transparent,
                                        androidx.compose.animation.core.tween(160, easing = androidx.compose.animation.core.LinearEasing),
                                        label = "calendar-day",
                                    )
                                    Box(
                                        Modifier.weight(1f).height(48.dp).padding(3.dp).clip(RoundedCornerShape(16.dp)).background(background)
                                            .then(if (today && !chosen) Modifier.border(1.5.dp, scheme.primary, RoundedCornerShape(16.dp)) else Modifier)
                                            .clickable { selected = date; month = YearMonth.from(date) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text("${date.dayOfMonth}", color = if (chosen) scheme.onPrimary else if (date.month == month.month) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = .45f), fontWeight = if (chosen || today) FontWeight.W700 else null)
                                            Spacer(Modifier.height(3.dp))
                                            Box(Modifier.size(5.dp).background(if (eventsByDate.containsKey(date)) if (chosen) scheme.onPrimary else scheme.primary else Color.Transparent, CircleShape))
                                        }
                                    }
                                }
                            }
                        }
                        if (loading) HingeLinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
                    }
                }
                Spacer(Modifier.height(16.dp))
                OriginalCard {
                    Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                        Text("${selected.monthValue}月${selected.dayOfMonth}日", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.W600)
                        Spacer(Modifier.height(8.dp))
                        val list = eventsByDate[selected].orEmpty()
                        if (list.isEmpty()) Text("这一天没有日程", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        list.forEach { event -> EventRow(event) { inspectedEvent = event } }
                    }
                }
            }
        }
    }

    inspectedEvent?.let { event ->
        CalendarEventDetailSheet(
            model = model,
            event = event,
            onEdit = {
                inspectedEvent = null
                editingEvent = event
                showEditor = true
            },
            onDeleted = { msg ->
                inspectedEvent = null
                if (msg.isNotEmpty()) model.message = msg
                revision++
            },
            close = { inspectedEvent = null },
        )
    }
    if (showYearPicker) {
        val years = remember { (1970..2100).toList() }
        val targetIndex = (month.year - 1970 - 6).coerceIn(0, years.lastIndex)
        val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = targetIndex)
        HingeAlertDialog(
            onDismissRequest = { showYearPicker = false },
            title = { Text("选择年份") },
            text = {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    state = gridState,
                    modifier = Modifier.fillMaxWidth().height(260.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(years) { y ->
                        val active = y == month.year
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth().height(42.dp).clip(RoundedCornerShape(12.dp)).clickable {
                                month = YearMonth.of(y, month.monthValue)
                                showYearPicker = false
                            },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    "${y}年",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (active) FontWeight.W600 else FontWeight.W400,
                                    color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showYearPicker = false }) { Text("关闭") } },
        )
    }
    if (showMonthPicker) {
        HingeAlertDialog(
            onDismissRequest = { showMonthPicker = false },
            title = { Text("${month.year}年 · 选择月份") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    repeat(4) { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            repeat(3) { col ->
                                val m = row * 3 + col + 1
                                val active = m == month.monthValue
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(12.dp)).clickable {
                                        month = YearMonth.of(month.year, m)
                                        showMonthPicker = false
                                    },
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            "${m}月",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (active) FontWeight.W600 else FontWeight.W400,
                                            color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showMonthPicker = false }) { Text("关闭") } },
        )
    }
    if (showEditor) {
        CalendarEventEditorSheet(
            model = model,
            initialDate = selected,
            editing = editingEvent,
            qiliEnabled = qiliEnabled,
            phoneAllowed = allowed == true,
            onSaved = { msg ->
                if (msg.isNotEmpty()) model.message = msg
                revision++
            },
            close = { showEditor = false; editingEvent = null },
        )
    }
}

@Composable fun PhotoImage(model:HingeModel,uri:String,modifier:Modifier=Modifier,preview:Boolean=false,albumCover:Boolean=false) {
    var requested by remember(uri,preview){mutableStateOf(preview)}
    var finished by remember(uri,preview){mutableStateOf(false)}
    val bitmap by key(uri,preview) {
        produceState<android.graphics.Bitmap?>(null,requested){
            if(!requested)return@produceState
            try{val bytes=model.api.call(if(preview)"photoPreviewBytes" else "photoThumbnailBytes",mapOf("uri" to uri)) as? ByteArray
                value=withContext(Dispatchers.Default){bytes?.let{BitmapFactory.decodeByteArray(it,0,it.size)}}
            }catch(e:CancellationException){throw e}catch(_:Exception){}finally{finished=true}
        }
    }
    val visibility = if (requested) Modifier else Modifier.onGloballyPositioned {
        val bounds = it.boundsInWindow()
        if (bounds.width > 0f && bounds.height > 0f) requested = true
    }
    Box(modifier.then(visibility).background(if(preview)Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHighest),contentAlignment=Alignment.Center){
        if(bitmap==null){if(preview){if(!finished)HingeCircularProgressIndicator() else Text("图片预览读取失败",color=MaterialTheme.colorScheme.error)}else HIcon(if(albumCover)"Symbols.photo_library_rounded" else "Symbols.photo_rounded",size=40.dp,color=MaterialTheme.colorScheme.onSurfaceVariant)}
        else Image(bitmap!!.asImageBitmap(),null,Modifier.fillMaxSize(),contentScale=if(preview)ContentScale.Fit else ContentScale.Crop)
    }
}

class PhotoGalleryRequest(
    val media: List<dev.chengeeker.lucent.review.GalleryMedia>,
    val start: Int,
    val sources: Map<Int, dev.chengeeker.lucent.review.GalleryOrigin>,
    val onClose: () -> Unit,
    val photoMenu: ((dev.chengeeker.lucent.review.GalleryMedia) -> List<dev.chengeeker.lucent.review.GalleryPhotoMenuItem>)?,
    val photoDetails: (@Composable (dev.chengeeker.lucent.review.GalleryMedia, androidx.compose.foundation.lazy.LazyListState) -> Unit)?,
    val photoActions: ((dev.chengeeker.lucent.review.GalleryMedia) -> dev.chengeeker.lucent.review.GalleryPhotoActions?)?,
)

@Composable fun OriginalPhotos(
    model: HingeModel,
    album: Map<String, Any?>? = null,
    searchQuery: String = "",
    onAlbumChange: (Map<String, Any?>?) -> Unit = {},
    onCloseSearch: () -> Unit = {},
    onGalleryChange: (PhotoGalleryRequest?) -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var albums by remember { mutableStateOf<List<Map<String, Any?>>>(emptyList()) }
    var photos by remember { mutableStateOf<List<Map<String, Any?>>>(emptyList()) }
    var allowed by remember { mutableStateOf<Boolean?>(null) }
    var total by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var galleryIndex by remember { mutableStateOf<Int?>(null) }
    var galleryOriginIndex by remember { mutableIntStateOf(-1) }
    var pendingDelete by remember { mutableStateOf<Map<String, Any?>?>(null) }
    val scroll = rememberScrollState()
    var generation by remember { mutableIntStateOf(0) }
    val origins = remember { mutableStateMapOf<Int, dev.chengeeker.lucent.review.GalleryOrigin>() }

    val deleteLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            galleryIndex = null
            revision++
        }
    }

    suspend fun load(reset: Boolean, clearExisting: Boolean = reset) {
        if (loading && !reset) return
        val request = ++generation
        val target = album
        val q = searchQuery.trim()
        val searchingAll = target == null && q.isNotEmpty()
        val showPhotos = target != null || searchingAll
        loading = true
        error = ""
        if (clearExisting) {
            photos = emptyList()
            total = 0
            origins.clear()
        }
        try {
            val permission = model.api.call("hasPhotosPermission") == true
            if (request != generation) return
            allowed = permission
            if (permission) {
                if (!showPhotos) {
                    val result = model.api.call("photoAlbums").asRows()
                    if (request == generation) albums = result
                } else {
                    val args = mutableMapOf<String, Any?>(
                        "offset" to if (reset) 0 else photos.size,
                        "limit" to 100,
                    )
                    if (target != null) args["albumId"] = target.text("id")
                    if (q.isNotEmpty()) args["query"] = q
                    val page = model.api.call("photosPage", args).asMap()
                    if (request == generation) {
                        photos = ((if (reset) emptyList() else photos) + page["items"].asRows()).distinctBy { it.text("uri") }
                        total = page.number("total").toInt()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (request == generation) error = e.message.orEmpty()
        } finally {
            if (request == generation) loading = false
        }
    }

    val searchingAll = album == null && searchQuery.trim().isNotEmpty()
    val showPhotos = album != null || searchingAll

    var lastQueryKey by remember { mutableStateOf<Triple<String, String, Int>?>(null) }
    LaunchedEffect(album, searchQuery, revision, model.foreground) {
        if (!model.foreground) return@LaunchedEffect
        val key = Triple(album?.text("id").orEmpty(), searchQuery, revision)
        val queryChanged = lastQueryKey != key
        if (!queryChanged && galleryIndex != null) return@LaunchedEffect
        lastQueryKey = key
        if (queryChanged && (album == null || searchQuery.isNotEmpty())) scroll.scrollTo(0)
        // Refreshing on foreground resume (e.g., returning from share sheet or delete dialog)
        // must not clear photos/origins, or the active fullscreen viewer tears down and replays its open animation.
        load(reset = true, clearExisting = queryChanged)
    }
    LaunchedEffect(album, searchQuery) {
        snapshotFlow { (album != null || searchQuery.isNotBlank()) && photos.size < total && !loading && scroll.maxValue - scroll.value < 900 }
            .distinctUntilChanged().collect { if (it) load(false) }
    }
    BackHandler(enabled = galleryIndex == null && (searchQuery.isNotEmpty() || album != null)) {
        if (searchQuery.isNotEmpty()) onCloseSearch() else onAlbumChange(null)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val available = minOf(maxWidth.value - 32, 1180f).coerceAtLeast(160f)
        val density = androidx.compose.ui.platform.LocalDensity.current
        val safeBottom = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll).padding(
                start = ((maxWidth.value - available) / 2).dp,
                end = ((maxWidth.value - available) / 2).dp,
                top = 8.dp,
                bottom = if (model.settings["floatingCapsuleNavigation"] == true && !showPhotos) 136.dp + safeBottom else 24.dp + safeBottom,
            ),
        ) {
            if (allowed == false) PermissionCard(model, "Symbols.photo_library_rounded", "需要照片读取权限", "只读取图片，不会上传。", "requestPhotosPermission") { revision++ }
            if (error.isNotEmpty()) OriginalError("读取相册失败", error)
            if (allowed != false) {
                val data = if (!showPhotos) albums else photos
                if (data.isEmpty() && !loading) {
                    OriginalEmpty(
                        if (!showPhotos) "Symbols.photo_library_rounded" else "Symbols.photo_rounded",
                        if (!showPhotos) "暂无相册" else if (searchQuery.isNotBlank()) "未找到匹配图片" else "相册为空",
                        "",
                    )
                } else if (!showPhotos) {
                    val columns = ceil(available / (280 + 12)).toInt().coerceAtLeast(1)
                    albums.chunked(columns).forEach { group ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            group.forEach { entry ->
                                Surface(
                                    Modifier.weight(1f).height(236.dp).clickable { onAlbumChange(entry) },
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                ) {
                                    Column {
                                        coil.compose.AsyncImage(
                                            model = entry.text("coverUri"),
                                            contentDescription = entry.text("name"),
                                            modifier = Modifier.fillMaxWidth().weight(1f).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                            contentScale = ContentScale.Crop,
                                        )
                                        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(entry.text("name"), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                                            Spacer(Modifier.width(8.dp))
                                            Text("${entry.number("count")}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                            repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                } else {
                    // Clean masonry photo grid matching Lucent Player: pure rounded images, NO filenames!
                    val spacing = 6f
                    val count = if (available < 520) 2 else (available / 190).roundToInt().coerceIn(2, 5)
                    val width = (available - spacing * (count - 1)) / count
                    val heights = FloatArray(count)
                    val columns = List(count) { mutableListOf<Pair<Int, Map<String, Any?>>>() }
                    fun ratio(row: Map<String, Any?>) = if (row.number("width") > 0 && row.number("height") > 0) {
                        (row.number("width").toFloat() / row.number("height")).coerceIn(.62f, 1.65f)
                    } else 1f
                    photos.forEachIndexed { index, row ->
                        val target = heights.indices.minBy { heights[it] }
                        columns[target].add(index to row)
                        heights[target] += width / ratio(row) + spacing
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(spacing.dp)) {
                        columns.forEach { column ->
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(spacing.dp)) {
                                column.forEach { (index, row) ->
                                    val uri = row.text("uri")
                                    val origin = remember(uri) { dev.chengeeker.lucent.review.GalleryOrigin(radius = 10.dp) }
                                    DisposableEffect(index, origin) {
                                        origins[index] = origin
                                        onDispose { if (origins[index] === origin) origins.remove(index) }
                                    }
                                    val request = remember(context, uri) {
                                        coil.request.ImageRequest.Builder(context)
                                            .data(uri)
                                            .allowHardware(false)
                                            .crossfade(true)
                                            .build()
                                    }
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .height((width / ratio(row)).dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                            .graphicsLayer { alpha = if (origin.covered) 0f else 1f }
                                            .onGloballyPositioned { coords -> origin.coordinates = coords }
                                            .clickable {
                                                galleryOriginIndex = index
                                                galleryIndex = index
                                            },
                                    ) {
                                        coil.compose.AsyncImage(
                                            model = request,
                                            contentDescription = row.text("name"),
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop,
                                            onSuccess = { state ->
                                                (state.result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { bmp ->
                                                    origin.bitmap = bmp
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (loading) HingeLinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                }
            }
        }
    }

    // Hoist 1:1 Lucent Player photo viewer to the root overlay in HingeUi.kt so TopAppBar and bottom bar are covered.
    val latestPhotos by rememberUpdatedState(photos)
    val latestAlbum by rememberUpdatedState(album)
    val latestOnGalleryChange by rememberUpdatedState(onGalleryChange)
    val mediaList = remember(photos) {
        photos.map { row ->
            val uri = row.text("uri")
            val name = row.text("name")
            val w = row.number("width").toInt()
            val h = row.number("height").toInt()
            dev.chengeeker.lucent.review.GalleryMedia(
                url = uri,
                preview = uri,
                width = w,
                height = h,
                long = w > 0 && h.toFloat() / w > 2f,
                gif = name.endsWith(".gif", ignoreCase = true),
                description = name,
                sourceVersion = row.number("dateModified").toString(),
            )
        }
    }
    DisposableEffect(Unit) {
        onDispose { latestOnGalleryChange(null) }
    }
    LaunchedEffect(galleryIndex, mediaList) {
        val currentGalleryIndex = galleryIndex
        if (currentGalleryIndex != null && mediaList.isNotEmpty()) {
            latestOnGalleryChange(
                PhotoGalleryRequest(
                    media = mediaList,
                    start = currentGalleryIndex.coerceIn(mediaList.indices),
                    sources = origins,
                    onClose = { galleryIndex = null },
                    photoMenu = { photo ->
                        val uri = photo.url
                        listOf(
                            dev.chengeeker.lucent.review.GalleryPhotoMenuItem("通过 Hinge 发送") {
                                model.phone.prepare(listOf(android.net.Uri.parse(uri)), external = false)
                                galleryIndex = null
                            },
                        )
                    },
                    photoDetails = { photo, listState ->
                        val rows = latestPhotos
                        val row = remember(photo.url, rows) { rows.firstOrNull { it.text("uri") == photo.url } }
                        if (row != null) {
                            HingePhotoProperties(row, latestAlbum?.text("name").orEmpty(), Modifier.fillMaxSize(), listState = listState)
                        }
                    },
                    photoActions = { photo ->
                        val row = latestPhotos.firstOrNull { it.text("uri") == photo.url }
                        if (row != null) {
                            val uri = row.text("uri")
                            dev.chengeeker.lucent.review.GalleryPhotoActions(
                                share = {
                                    runCatching {
                                        val parsed = android.net.Uri.parse(uri)
                                        val mime = row.text("mimeType").ifBlank { "image/*" }
                                        val name = row.text("name")
                                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                            type = mime
                                            putExtra(android.content.Intent.EXTRA_STREAM, parsed)
                                            clipData = android.content.ClipData.newRawUri(name, parsed)
                                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        val chooser = android.content.Intent.createChooser(send, "分享图片").apply {
                                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            putExtra(
                                                android.content.Intent.EXTRA_EXCLUDE_COMPONENTS,
                                                arrayOf(android.content.ComponentName(context, MainActivity::class.java)),
                                            )
                                        }
                                        model.activity.startActivity(chooser)
                                    }.onFailure { error ->
                                        android.util.Log.w("HingeGallery", "share image failed: $uri", error)
                                        model.message = "无法分享此图片：${error.message ?: error.javaClass.simpleName}"
                                    }
                                },
                                sendWithHinge = {
                                    model.phone.prepare(listOf(android.net.Uri.parse(uri)), external = false)
                                    galleryIndex = null
                                },
                                delete = {
                                    pendingDelete = row
                                },
                            )
                        } else null
                    },
                ),
            )
        } else {
            latestOnGalleryChange(null)
        }
    }

    pendingDelete?.let { target ->
        val uri = android.net.Uri.parse(target.text("uri"))
        HingeAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除照片？") },
            text = { Text("${target.text("name")}\n将从手机相册中删除此照片。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        runCatching {
                            val sender = android.provider.MediaStore.createDeleteRequest(context.contentResolver, listOf(uri)).intentSender
                            deleteLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build())
                        }
                    } else {
                        runCatching { context.contentResolver.delete(uri, null, null) }
                        galleryIndex = null
                        revision++
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
        )
    }
}

@Composable fun PhotoPreview(model:HingeModel,photo:Map<String,Any?>,dismiss:()->Unit){
    var metadata by remember{mutableStateOf<Map<String,Any?>>(emptyMap())}
    var scale by remember{mutableFloatStateOf(1f)};var x by remember{mutableFloatStateOf(0f)};var y by remember{mutableFloatStateOf(0f)}
    LaunchedEffect(photo){try{metadata=model.api.call("mediaMetadata",mapOf("uri" to photo.text("uri"))).asMap()}catch(_:Exception){}}
    Dialog(onDismissRequest=dismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){
        Surface(Modifier.padding(horizontal=40.dp,vertical=24.dp).widthIn(max=820.dp).hingeWindowTapFeedback(),shape=RoundedCornerShape(28.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh){Column(Modifier.padding(20.dp)){
            Row(verticalAlignment=Alignment.CenterVertically){Text(photo.text("name"),Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleLarge);IconButton(onClick=dismiss){HIcon("Symbols.close_rounded","关闭预览")}}
            Spacer(Modifier.height(12.dp));Box(Modifier.weight(1f,false).fillMaxWidth().clip(RoundedCornerShape(0.dp)).pointerInput(Unit){detectTransformGestures{_,pan,zoom,_->scale=(scale*zoom).coerceIn(1f,5f);x=(x+pan.x).coerceIn(-size.width*(scale-1)/2,size.width*(scale-1)/2);y=(y+pan.y).coerceIn(-size.height*(scale-1)/2,size.height*(scale-1)/2)}}){PhotoImage(model,photo.text("uri"),Modifier.fillMaxSize().graphicsLayer{scaleX=scale;scaleY=scale;translationX=x;translationY=y},true)}
            Spacer(Modifier.height(14.dp));val width=metadata.number("width",photo.number("width"));val height=metadata.number("height",photo.number("height"));val camera=listOf(metadata.text("cameraMake"),metadata.text("cameraModel")).filter{it.isNotBlank()}.joinToString(" ")
            Text(listOf("尺寸：${if(width>0)"$width × $height" else "未知"}","拍摄时间：${if(photo.number("takenAt")<=0)"日期未知" else java.text.SimpleDateFormat("yyyy/M/d",java.util.Locale.CHINA).format(Date(photo.number("takenAt")))}",if(camera.isNotEmpty())"设备：$camera" else "",metadata.text("dateTimeOriginal").let{if(it.isNotEmpty())"原始时间：$it" else ""},"媒体地址：${photo.text("uri")}").filter{it.isNotEmpty()}.joinToString("\n"),style=MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp));Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End){HingeOutlinedButton(onClick={model.phone.prepare(listOf(android.net.Uri.parse(photo.text("uri"))), external = false); dismiss()}){HIcon("Symbols.send_rounded");Spacer(Modifier.width(8.dp));Text("发送")};Spacer(Modifier.width(10.dp));HingeFilledButton(onClick=dismiss){Text("完成")}}
        }}
    }
}
