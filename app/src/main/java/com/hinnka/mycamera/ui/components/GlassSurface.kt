package com.hinnka.mycamera.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hinnka.mycamera.utils.DeviceTier
import com.hinnka.mycamera.utils.DeviceTier.UiEffects

/**
 * Project-wide glass defaults so every surface (camera panels, toolbars, overlays, cards) shares
 * the same material: blurred backdrop, hairline highlight stroke, consistent corner radius.
 */
object GlassDefaults {
    /** Corner radius of a floating glass surface (bars that span the screen use 0dp). */
    val CornerRadius = 20.dp

    /** Fallback alpha of the tint scrim when no backdrop can be sampled. */
    const val FallbackTintAlpha = 0.72f
}

/**
 * Tier-aware glass material for surfaces over ordinary Compose backgrounds (gallery bars,
 * toolbox cards, dialogs). Mirrors [CameraPanelGlassStyle]: FLAGSHIP gets the full blur,
 * MID a halved blur, and LIGHT/Low-tier devices a solid semi-transparent scrim without any
 * RenderEffect blur.
 *
 * Note: DeviceTier is audited once in MyCameraApplication.onCreate, before any UI runs.
 */
val AppGlassStyle: LiquidGlassStyle = LiquidGlassStyle(
    blurRadius = when (DeviceTier.recommendedUiEffects()) {
        UiEffects.FULL -> 40.dp
        UiEffects.BALANCED -> 20.dp
        UiEffects.LIGHT -> 0.dp
    },
    refractionAmount = 0.dp,
    saturation = 1f,
    tint = AppPanelMaterial.Tint.copy(
        alpha = if (DeviceTier.recommendedUiEffects() == UiEffects.LIGHT) {
            GlassDefaults.FallbackTintAlpha
        } else {
            0.55f
        }
    ),
    highlightAlpha = 0.12f,
    fallbackColor = AppPanelMaterial.Tint.copy(alpha = GlassDefaults.FallbackTintAlpha),
)

/**
 * Glass material for a surface whose backdrop is a translucent scrim instead of sampled
 * content (screens where nothing scrolls behind the surface).
 */
val AppGlassScrimStyle: LiquidGlassStyle = AppGlassStyle.copy(
    tint = AppPanelMaterial.Tint.copy(alpha = GlassDefaults.FallbackTintAlpha),
)

/**
 * Records this composable's content into [backdrop] while drawing it unchanged, so downstream
 * [GlassSurface]s can blur it. Public entry point of [Modifier.liquidGlassBackdropSource].
 */
fun Modifier.glassBackdropSource(backdrop: LiquidGlassBackdrop): Modifier =
    this.liquidGlassBackdropSource(backdrop)

/** Public entry point of [rememberLiquidGlassBackdrop]. */
@Composable
fun rememberGlassBackdrop(): LiquidGlassBackdrop = rememberLiquidGlassBackdrop()

/**
 * Reusable glass surface for every UI layer: top bars, bottom bars, overlays, panels, cards.
 *
 * With a [backdrop] the surface blurs the recorded content behind it through the LiquidGlass
 * effect chain (tier-aware, see [AppGlassStyle]). Without one — or on devices whose tier is
 * LIGHT — it renders the same material as a scrim: the shared tint plus a hairline highlight
 * stroke and the same corner radius, so the material stays consistent everywhere.
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    backdrop: LiquidGlassBackdrop? = null,
    cornerRadius: Dp = GlassDefaults.CornerRadius,
    openTopEdge: Boolean = false,
    openBottomEdge: Boolean = false,
    style: LiquidGlassStyle = AppGlassStyle,
    content: @Composable BoxScope.() -> Unit,
) {
    if (backdrop != null) {
        Box(
            modifier = modifier.liquidGlassBackground(
                backdrop = backdrop,
                cornerRadius = cornerRadius,
                openBottomEdge = openBottomEdge,
                openTopEdge = openTopEdge,
                style = style,
            ),
            content = content,
        )
    } else {
        GlassScrimSurface(
            modifier = modifier,
            cornerRadius = cornerRadius,
            openTopEdge = openTopEdge,
            openBottomEdge = openBottomEdge,
            style = style,
            content = content,
        )
    }
}

/** Scrim fallback of [GlassSurface]: same tint, hairline stroke and corner radius, no blur. */
@Composable
fun GlassScrimSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = GlassDefaults.CornerRadius,
    openTopEdge: Boolean = false,
    openBottomEdge: Boolean = false,
    style: LiquidGlassStyle = AppGlassStyle,
    content: @Composable BoxScope.() -> Unit,
) {
    val topRadius = if (openTopEdge) 0.dp else cornerRadius
    val bottomRadius = if (openBottomEdge) 0.dp else cornerRadius
    val shape: Shape = RoundedCornerShape(
        topStart = topRadius,
        topEnd = topRadius,
        bottomStart = bottomRadius,
        bottomEnd = bottomRadius,
    )
    Box(
        modifier = modifier
            // Like [liquidGlassBackground]: touches never fall through to content underneath.
            .pointerInput(Unit) {}
            .background(style.fallbackColor, shape)
            // Hairline highlight only where the surface actually has a rounded edge; a
            // full-width bar (radius 0) stays a flat tint so no stroke crosses the screen.
            .then(
                if (cornerRadius > 0.dp) {
                    Modifier.border(0.5.dp, AppPanelMaterial.EdgeHighlight, shape)
                } else {
                    Modifier
                }
            ),
        content = content,
    )
}
