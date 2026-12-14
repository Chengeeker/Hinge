package com.hinge.standby

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.chengeeker.lucent.LucentGlass
import dev.chengeeker.lucent.LucentIcon
import dev.chengeeker.lucent.review.ReviewAlertDialog
import dev.chengeeker.lucent.review.hapticClick

@Composable
internal fun PresetControls(
    model: GlassStore, value: LucentGlass, preview: (LucentGlass) -> Unit, onBack: () -> Unit,
) {
    val presets = model.glassPresets()
    val editing = model.editingGlassPreset()
    val modified = editing != null && editing.glass != value
    var save by rememberSaveable { mutableStateOf(false) }
    var choose by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (presets.isEmpty()) {
            Text("玻璃参数", Modifier.weight(1f).padding(start = 14.dp),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = hapticClick { choose = true }) {
                    Column(Modifier.weight(1f, fill = false)) {
                        Text(editing?.name ?: "我的方案", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (modified) Text("已调整", style = MaterialTheme.typography.labelSmall)
                    }
                    Icon(Icons.Rounded.KeyboardArrowDown, "选择或管理方案", Modifier.size(20.dp))
                }
            }
        }
        FilledTonalButton(onClick = hapticClick { save = true }) {
            Text(if (editing == null) "存为方案" else if (modified) "保存" else "另存为")
        }
    }
    if (save) {
        var name by rememberSaveable { mutableStateOf(editing?.name?.takeIf { modified }.orEmpty()) }
        val trimmed = name.trim()
        val existing = presets.firstOrNull { it.name == trimmed }
        val valid = GlassPreset.isValidName(trimmed)
        val full = existing == null && presets.size >= GlassPreset.MAX_COUNT
        val duplicate = existing != null && existing != editing
        val unchanged = existing?.glass == value
        ReviewAlertDialog(
            onDismissRequest = { save = false },
            title = { Text("保存方案") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, singleLine = true,
                        label = { Text("方案名称") },
                        isError = name.isNotEmpty() && !valid || full || duplicate,
                        supportingText = {
                            Text(when {
                                duplicate -> "名称已被其他方案使用"
                                full -> "最多保存 ${GlassPreset.MAX_COUNT} 个方案"
                                existing != null && modified -> "更新会覆盖原参数，换个名称可另存为新方案"
                                unchanged -> "换个名称可另存为新方案"
                                else -> "输入 1 至 ${GlassPreset.MAX_NAME_LENGTH} 个字符"
                            })
                        },
                    )
                }
            },
            dismissButton = { TextButton(onClick = hapticClick { save = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = valid && !duplicate && !full && !unchanged,
                    onClick = hapticClick { model.storeGlassPreset(trimmed, value) { save = false } },
                ) { Text(if (existing != null && !duplicate) "更新方案" else "保存并启用") }
            },
        )
    }
    if (choose && deleting == null) {
        ReviewAlertDialog(
            onDismissRequest = { choose = false },
            title = { Text("我的方案") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    for (item in presets) {
                        val selected = item == editing && !modified
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).heightIn(min = 64.dp)
                                .selectable(selected = selected, role = Role.RadioButton, onClick = hapticClick {
                                    model.applyGlassPreset(item.name) {
                                        preview(item.glass)
                                        choose = false
                                    }
                                }), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected, null)
                                Column(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp)) {
                                    Text(item.name, style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface)
                                    Text(item.summary, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            LucentIcon(Icons.Outlined.Delete, "删除${item.name}") { deleting = item.name }
                        }
                    }
                }
            },
            dismissButton = {
                if (editing != null && !modified) {
                    TextButton(onClick = hapticClick { model.disableGlassPreset { choose = false; onBack() } }) {
                        Text("停用方案")
                    }
                }
            },
            confirmButton = { TextButton(onClick = hapticClick { choose = false }) { Text("关闭") } },
        )
    }
    deleting?.let { name ->
        ReviewAlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除方案？") },
            text = { Text("删除「$name」后，当前玻璃效果会保留。", Modifier.verticalScroll(rememberScrollState())) },
            dismissButton = { TextButton(onClick = hapticClick { deleting = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = hapticClick {
                    model.removeGlassPreset(name) {
                        deleting = null
                        if (presets.size == 1) choose = false
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}
