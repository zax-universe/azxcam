package com.hinnka.mycamera.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hinnka.mycamera.ui.theme.GlassTheme

@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = GlassTheme.shape,
    backdrop: LiquidGlassBackdrop? = null,
    cornerRadius: Dp = GlassTheme.cornerRadius,
    openBottomEdge: Boolean = false,
    backgroundAlpha: () -> Float = { 1f },
    content: @Composable BoxScope.() -> Unit,
) {
    if (backdrop != null) {
        LiquidGlassSurface(
            backdrop = backdrop,
            modifier = modifier,
            cornerRadius = cornerRadius,
            openBottomEdge = openBottomEdge,
            style = LiquidGlassStyle(
                blurRadius = GlassTheme.blurRadius,
                refractionAmount = 0.dp,
                saturation = 1.08f,
                tint = GlassTheme.surfaceTint,
                highlightAlpha = 0.28f,
                fallbackColor = GlassTheme.fallbackSurface,
            ),
            backgroundAlpha = backgroundAlpha,
            content = content,
        )
    } else {
        Box(
            modifier = modifier.glassSurface(shape),
            content = content,
        )
    }
}

fun Modifier.glassSurface(
    shape: Shape = GlassTheme.shape,
    borderWidth: Dp = 1.dp,
): Modifier = clip(shape)
    .background(
        brush = Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.13f),
                GlassTheme.surfaceTint,
                GlassTheme.surfaceScrim,
            ),
        ),
        shape = shape,
    )
    .border(
        width = borderWidth,
        brush = Brush.verticalGradient(
            colors = listOf(GlassTheme.highlight, GlassTheme.border),
        ),
        shape = shape,
    )
