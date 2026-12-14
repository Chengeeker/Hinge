package dev.chengeeker.glass

import android.os.Build
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.hinge.office.R

private val LocalFeedback = staticCompositionLocalOf { false }

@Composable
internal fun hapticClick(action: () -> Unit): () -> Unit {
    val enabled = LocalFeedback.current
    val view = LocalView.current
    return {
        if (enabled) view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        action()
    }
}

@Composable
internal fun Modifier.reviewClickable(onClickLabel: String, role: Role, onClick: () -> Unit) =
    clickable(onClickLabel = onClickLabel, role = role, onClick = hapticClick(onClick))

@Composable
internal fun Modifier.reviewToggleable(value: Boolean, change: (Boolean) -> Unit) =
    toggleable(value, role = Role.Switch, onValueChange = { change(it) })

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GlassEditorWindow(model: GlassStore, haptics: Boolean, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        CompositionLocalProvider(LocalFeedback provides haptics, LocalRippleConfiguration provides null) {
            Surface(Modifier.fillMaxSize()) {
                Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                    CustomGlassPage(model, close)
                }
            }
        }
    }
}

@Composable
internal fun GlassEditorHeader(onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = hapticClick(onBack), modifier = Modifier.padding(horizontal = 4.dp)) {
            Icon(painterResource(R.drawable.lucent_glass_back), "返回")
        }
        Text("自定义液态玻璃效果", Modifier.weight(1f).padding(end = 12.dp),
            style = MaterialTheme.typography.titleLarge, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
internal fun LensPhoto(
    glass: LucentGlass, shape: RoundedCornerShape, width: Float, height: Float, x: Float, y: Float,
    lens: @Composable (Modifier) -> Unit,
) {
    val density = LocalDensity.current
    val source = rememberLayerBackdrop()
    val photo = painterResource(R.drawable.lucent_glass_poppy)
    Image(photo, null, Modifier.fillMaxSize().layerBackdrop(source),
        contentScale = androidx.compose.ui.layout.ContentScale.Crop)
    val frame = if (Build.VERSION.SDK_INT >= 31) {
        Modifier.drawBackdrop(
            backdrop = source, shape = { shape }, highlight = null, shadow = null,
            effects = {
                if (Build.VERSION.SDK_INT >= 33) customOptics(glass)
                else if (glass.blur > 0f) blur(glass.blur.dp.toPx())
            },
        )
    } else {
        // The photo is local. A reduced copy provides a soft sample before RenderEffect.
        val resources = LocalContext.current.resources
        val image = remember(resources) {
            android.graphics.BitmapFactory.decodeResource(resources, R.drawable.lucent_glass_poppy)
        }
        val softened = remember(image, glass.blur, density) {
            val size = (image.width / (1f + glass.blur * density.density)).toInt().coerceAtLeast(2)
            android.graphics.Bitmap.createScaledBitmap(image, size, size, true).asImageBitmap()
        }
        Modifier.clip(shape).drawBehind {
            val side = maxOf(width, height).roundToInt().coerceAtLeast(1)
            drawImage(softened,
                dstOffset = IntOffset(((width - side) / 2f - x).roundToInt(),
                    ((height - side) / 2f - y).roundToInt()),
                dstSize = IntSize(side, side), filterQuality = FilterQuality.Low)
        }
    }
    val edge = if (Build.VERSION.SDK_INT < 33) Modifier.border(
        1.dp, Color.White.copy(alpha = glass.highlight * .0025f), shape,
    ) else Modifier
    lens(frame.then(edge))
}
