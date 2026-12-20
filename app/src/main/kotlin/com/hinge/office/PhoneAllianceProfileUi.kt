package com.hinge.office

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun PhoneAllianceProfileSettings(profile: PhoneAllianceProfile, defaultName: String) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val auto = allianceBrandName(profile.detectedBrand)?.let { "自动识别（$it）" } ?: "自动识别"
    val title = "互传显示名和品牌"
    AppearanceRow(title, Modifier.clickable(role = Role.Button, onClick = appearanceAction { editing = true }),
        "${profile.displayName(defaultName)} · ${allianceBrandName(profile.selectedBrand) ?: auto}",
        leading = { AppearanceGlyph("phone_android", MaterialTheme.colorScheme.primary) },
        trailing = { AppearanceGlyph("chevron_right", MaterialTheme.colorScheme.onSurfaceVariant, 20) })
    if (!editing) return

    var name by rememberSaveable { mutableStateOf(profile.alias) }
    var brand by rememberSaveable { mutableStateOf(profile.selectedBrand) }
    val fallback = defaultPhoneName(defaultName)
    val error = phoneAliasError(name)
    HingeAlertDialog(onDismissRequest = { editing = false }, title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("显示名（可选）") }, placeholder = { Text(fallback) },
                    isError = error != null, supportingText = {
                        val preview = allianceAdvertisementName(name.ifBlank { fallback }).decodeToString()
                        Text(error ?: "厂商互传简称为「$preview」")
                    })
                BrandMenu(brand, auto) { brand = it }
                Text("仅用于手机互传，不影响电脑连接和已信任的设备。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (name.isNotEmpty() || brand != null) TextButton(onClick = { name = ""; brand = null }) {
                    Text("恢复默认")
                }
            }
        },
        confirmButton = { TextButton(onClick = { profile.save(name, brand); editing = false }, enabled = error == null) {
            Text("保存")
        } },
        dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })
}

@Composable
private fun BrandMenu(brand: Int?, auto: String, select: (Int?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    Box {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) {
            focus.clearFocus()
            expanded = true
        }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("厂商互传品牌", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(allianceBrandName(brand) ?: auto, style = MaterialTheme.typography.bodyLarge)
            }
            HIcon("Icons.arrow_drop_down")
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.hingeWindowTapFeedback()) {
            (listOf<AllianceBrand?>(null) + allianceBrands).forEach { item ->
                val checked = brand == item?.id
                DropdownMenuItem(text = { Text(item?.name ?: auto) },
                    modifier = Modifier.semantics { selected = checked },
                    leadingIcon = { RadioButton(checked, onClick = null) },
                    onClick = { select(item?.id); expanded = false })
            }
        }
    }
}
