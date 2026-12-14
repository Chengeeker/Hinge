package com.hinge.standby

import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import dev.chengeeker.lucent.*
import dev.chengeeker.lucent.review.ReviewAlertDialog
import dev.chengeeker.lucent.review.hapticClick
import dev.chengeeker.lucent.review.reviewClickable
import dev.chengeeker.lucent.review.reviewToggleable
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CustomGlassPage(model: GlassStore, onBack: () -> Unit) {
    // Keep intermediate slider frames local. Each completed gesture writes one complete snapshot.
    var glass by remember { mutableStateOf(model.glassSettings()) }
    var text by rememberSaveable { mutableStateOf(true) }
    val top = TopAppBarDefaults.windowInsets.asPaddingValues().calculateTopPadding() + LucentTokens.headerHeight
    BackdropHost(overlay = {
        val style = LocalLucentStyle.current
        CompositionLocalProvider(LocalLucentStyle provides style.copy(customGlass = glass)) {
            LucentHeader("自定义液态玻璃效果", onBack)
        }
    }) {
        BoxWithConstraints(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
                WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
            )).padding(top = top).padding(horizontal = LucentTokens.pageInset, vertical = 12.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            val controls: @Composable (Modifier) -> Unit = { modifier ->
                GlassControls(glass, text, { text = it }, { glass = it },
                    { model.saveCustomGlass(glass) }, modifier) {
                    PresetControls(model, glass, { glass = it }, onBack)
                }
            }
            if (maxWidth >= 580.dp || maxWidth >= 460.dp && maxHeight < 360.dp) {
                Row(Modifier.widthIn(max = 980.dp).fillMaxSize(), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        LensPreview(glass, text, Modifier.aspectRatio(1f))
                    }
                    controls(Modifier.weight(1.1f))
                }
            } else {
                val previewHeight = minOf(maxWidth, (maxHeight - 364.dp).coerceAtLeast(maxHeight * .35f))
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LensPreview(glass, text, Modifier.fillMaxWidth().height(previewHeight))
                    controls(Modifier.weight(1f, fill = false))
                }
            }
        }
    }
}

@Composable
private fun GlassControls(
    glass: LucentGlass, text: Boolean, showText: (Boolean) -> Unit, update: (LucentGlass) -> Unit,
    commit: () -> Unit, modifier: Modifier, presets: @Composable () -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
    Column(modifier.verticalScroll(rememberScrollState())) {
        presets()
        LucentCard {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                OpticSlider("折射", glass.refraction.toFloat(), 145, if (dark) Color(0xFFFF875A) else Color(0xFFBE451A), commit) {
                    update(glass.copy(refraction = it.roundToInt()))
                }
                OpticSlider("色散", glass.dispersion.toFloat(), 250, if (dark) Color(0xFF41DAB2) else Color(0xFF007761), commit) {
                    update(glass.copy(dispersion = it.roundToInt()))
                }
                OpticSlider("模糊", glass.blur, 24, if (dark) Color(0xFFFFDE65) else Color(0xFF866400), commit, pixels = true) {
                    update(glass.copy(blur = (it * 2f).roundToInt() / 2f))
                }
                OpticSlider("高光", glass.highlight.toFloat(), 200, MaterialTheme.colorScheme.onSurface, commit) {
                    update(glass.copy(highlight = it.roundToInt()))
                }
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Row(
                        Modifier.heightIn(min = LucentTokens.controlTarget).reviewToggleable(value = text, change = showText),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Switch(text, onCheckedChange = null)
                        Text("文字", style = MaterialTheme.typography.bodyMedium)
                    }
                    TextButton(onClick = hapticClick { update(LucentGlass()); commit() }) {
                        Icon(Icons.Rounded.RestartAlt, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("重置")
                    }
                }
            }
        }
    }
}

@Composable
private fun OpticSlider(
    label: String, value: Float, maximum: Int, accent: Color, commit: () -> Unit,
    pixels: Boolean = false, change: (Float) -> Unit,
) {
    val number = if (value % 1f == 0f) value.toInt().toString() else value.toString()
    val formatted = if (pixels) "$number px" else "$number%"
    val scale = LocalDensity.current.fontScale
    val title: @Composable () -> Unit = { Text(label, style = MaterialTheme.typography.titleSmall) }
    var editing by rememberSaveable { mutableStateOf(false) }
    val amount: @Composable () -> Unit = {
        Text(
            formatted,
            Modifier.width(62.dp * scale).heightIn(min = LucentTokens.controlTarget)
                .testTag("glass-value-$label")
                .reviewClickable(onClickLabel = "输入$label", role = Role.Button) { editing = true }
                .wrapContentHeight(),
            textAlign = TextAlign.End, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    if (editing) {
        OpticValueDialog(label, number, maximum, pixels, dismiss = { editing = false }) {
            editing = false
            if (it != value) {
                change(it)
                commit()
            }
        }
    }
    val slider: @Composable (Modifier) -> Unit = { modifier ->
        Slider(
            value = value, onValueChange = change, onValueChangeFinished = commit,
            valueRange = 0f..maximum.toFloat(),
            steps = maximum * (if (pixels) 2 else 1) - 1,
            colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent,
                inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .13f),
                activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
            modifier = modifier.testTag("glass-$label").semantics {
                contentDescription = label
                stateDescription = if (pixels) "$number 像素" else formatted
            },
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 54.dp), contentAlignment = Alignment.Center) {
        if (maxWidth < 122.dp + 110.dp * scale) {
            Column(Modifier.padding(top = 8.dp)) {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) { title(); amount() }
                slider(Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                title()
                slider(Modifier.weight(1f).padding(start = 14.dp))
                amount()
            }
        }
    }
}

@Composable
private fun OpticValueDialog(
    label: String, number: String, maximum: Int, pixels: Boolean,
    dismiss: () -> Unit, applyValue: (Float) -> Unit,
) {
    var input by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(number, TextRange(0, number.length)))
    }
    val focus = remember { FocusRequester() }
    val value = parseOpticValue(input.text, maximum, pixels)
    val confirm = hapticClick { if (value != null) applyValue(value) }
    ReviewAlertDialog(
        onDismissRequest = dismiss,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = input, onValueChange = { input = it },
                    modifier = Modifier.fillMaxWidth().testTag("glass-input").focusRequester(focus),
                    singleLine = true, label = { Text(label) },
                    suffix = { Text(if (pixels) "px" else "%") },
                    isError = input.text.isNotEmpty() && value == null,
                    supportingText = {
                        Text(if (pixels) "范围 0–$maximum px，步长 0.5 px" else "请输入 0–$maximum 之间的整数")
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (pixels) KeyboardType.Decimal else KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { if (value != null) confirm() }),
                )
            }
            LaunchedEffect(focus) { focus.requestFocus() }
        },
        dismissButton = { TextButton(onClick = hapticClick(dismiss)) { Text("取消") } },
        confirmButton = { TextButton(onClick = confirm, enabled = value != null) { Text("确定") } },
    )
}

// Check the text before converting to Float so an invalid fraction never rounds onto a slider step.
private val pixelInput = Regex("""[0-9]+|[0-9]*[.,][05]0*""")

private fun parseOpticValue(text: String, maximum: Int, pixels: Boolean): Float? {
    val raw = text.trim()
    val value = if (pixels) {
        if (!pixelInput.matches(raw)) return null
        raw.replace(',', '.').toFloatOrNull()
    } else {
        if (!raw.all { it in '0'..'9' }) return null
        raw.toIntOrNull()?.toFloat()
    }
    return value?.takeIf { it in 0f..maximum.toFloat() }
}

@Composable
private fun LensPreview(glass: LucentGlass, text: Boolean, modifier: Modifier) {
    var x by rememberSaveable { mutableFloatStateOf(.5f) }
    var y by rememberSaveable { mutableFloatStateOf(.5f) }
    BoxWithConstraints(modifier.clip(RoundedCornerShape(LucentTokens.cardRadius))) {
        val lensHeight = minOf(maxWidth * .62f, maxHeight * .67f)
        val lensWidth = lensHeight * .74f
        val dx = with(LocalDensity.current) { (maxWidth - lensWidth).toPx() }
        val dy = with(LocalDensity.current) { (maxHeight - lensHeight).toPx() }
        val shape = RoundedCornerShape(lensWidth * .115f)
        BackdropHost(overlay = {
            Box(Modifier.absoluteOffset { IntOffset((dx * x).roundToInt(), (dy * y).roundToInt()) }
                .size(lensWidth, lensHeight)
                .testTag("glass-lens")
                .pointerInput(dx, dy) {
                    detectDragGestures { change, delta ->
                        change.consume()
                        x = (x + delta.x / dx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        y = (y + delta.y / dy.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    }
                }
                .clearAndSetSemantics {
                    contentDescription = "玻璃预览"
                    customActions = listOf(
                        CustomAccessibilityAction("移到左上") { x = .1f; y = .1f; true },
                        CustomAccessibilityAction("移到右下") { x = .9f; y = .9f; true },
                        CustomAccessibilityAction("居中") { x = .5f; y = .5f; true },
                    )
                }
                .lucentGlassLens(glass, shape)
                .padding(lensWidth * .09f)) {
                if (text) {
                    val shadow = Shadow(Color.Black.copy(alpha = .55f), Offset(0f, 1f), 5f)
                    // Photo lettering scales with the lens. System typography applies to the controls.
                    val size = with(LocalDensity.current) { (lensHeight * .18f).toSp() }
                    Text("Lucent", color = Color.White, style = TextStyle(fontSize = size, shadow = shadow,
                        fontWeight = FontWeight.Medium, letterSpacing = (-.045).em),
                        maxLines = 1, modifier = Modifier.layout { measurable, _ ->
                            val p = measurable.measure(Constraints())
                            layout(p.height, p.width) {
                                p.placeWithLayer((p.height - p.width) / 2, (p.width - p.height) / 2) { rotationZ = 90f }
                            }
                        })
                    if (lensHeight >= 130.dp) {
                        Text("拖动玻璃", Modifier.align(Alignment.BottomStart), color = Color.White,
                            style = TextStyle(fontSize = with(LocalDensity.current) { 12.dp.toSp() }, shadow = shadow))
                    }
                }
            }
        }) {
            Image(painterResource(R.drawable.lucent_glass_poppy), null,
                Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}
