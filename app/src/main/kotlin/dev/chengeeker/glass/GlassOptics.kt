package dev.chengeeker.glass

import android.graphics.RenderEffect
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.effect

internal fun Size.hasLensBounds() =
    isSpecified && width.isFinite() && height.isFinite() && width > 0f && height > 0f

@RequiresApi(33)
fun BackdropEffectScope.customOptics(
    glass: LucentGlass, header: Boolean = false, water: Float? = null,
) {
    // Backdrop may ask for effects before the first draw (e.g. a restored floating bar).
    // Percentage corner sizes cannot be resolved until it supplies a measured size.
    if (!size.hasLensBounds()) return
    // The pressed droplet already sees the filtered bar. Keep its labels sharp.
    if (water == null && glass.blur > 0f) blur(glass.blur.dp.toPx())
    if (glass.refraction == 0 && glass.highlight == 0) return
    val shader = obtainRuntimeShader("LucentCustomLens", CUSTOM_LENS_SHADER)
    val bounds = (shape.createOutline(size, layoutDirection, this) as? Outline.Rounded)?.roundRect
    val top = bounds?.topLeftCornerRadius?.x ?: 0f
    val bottom = bounds?.bottomLeftCornerRadius?.x ?: 0f
    val strength = water?.coerceIn(0f, 1f) ?: 1f
    shader.setFloatUniform("surface", size.width, size.height, padding, density)
    shader.setFloatUniform("corners", top, bottom, if (header) 1f else 0f, if (water == null) 24f else 12f)
    shader.setFloatUniform("optics", glass.refraction * .01f * strength, glass.dispersion * .00032f,
        glass.highlight * .01f * strength)
    effect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
}

// Inward displacement peaks at the rim. A flat header has no side walls or bright hairline.
// Top and bottom radii differ on a sheet. RGB separation follows the same displacement.
internal const val CUSTOM_LENS_SHADER = """
    uniform shader content;
    uniform float4 surface;
    uniform float4 corners;
    uniform float3 optics;

    half4 main(float2 coord) {
        float2 halfSize = surface.xy * 0.5;
        float2 p = coord - surface.z - halfSize;
        float dp = surface.w;
        float radius = p.y < 0.0 ? corners.x : corners.y;
        float band = min(corners.w * dp, min(halfSize.x, halfSize.y) * 0.82);
        float depth = halfSize.y - abs(p.y);
        float2 normal = float2(0.0, sign(p.y));
        bool header = corners.z > 0.5;
        if (!header) {
            float2 q = abs(p) - halfSize + radius;
            float2 arc = max(q, float2(0.0));
            float arcLength = length(arc);
            depth = radius - arcLength - min(max(q.x, q.y), 0.0);
            if (arcLength > 0.001) {
                normal = sign(p) * arc / arcLength;
            } else if (q.x > q.y) {
                normal = float2(sign(p.x), 0.0);
            }
            band = min(band, max(radius, dp * 5.0));
        }
        if (depth >= band) return content.eval(coord);
        float t = clamp(1.0 - depth / max(band, 0.001), 0.0, 1.0);
        float bend = 1.0 - sqrt(max(1.0 - t * t, 0.0));
        float2 shift = normal * (bend * band * optics.x);
        float2 center = coord - shift;
        half4 pixel = content.eval(center);
        if (optics.y > 0.0 && optics.x > 0.0) {
            float2 separation = shift * optics.y;
            pixel.r = content.eval(center - separation).r;
            pixel.b = content.eval(center + separation).b;
        }
        float light = 0.09 * t * t;
        if (!header) {
            float side = dot(normal, float2(0.60, 0.80));
            float rim = 1.0 - smoothstep(0.0, dp * 1.35, depth);
            light = (0.13 + 0.65 * side * side) * (rim + 0.16 * bend);
        }
        pixel.rgb = mix(pixel.rgb, half3(pixel.a), half(clamp(light * optics.z, 0.0, 1.0)));
        return pixel;
    }
"""
