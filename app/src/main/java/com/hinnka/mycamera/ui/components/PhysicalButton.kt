package com.hinnka.mycamera.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

object PhysicalButtonDefaults {
    /** Shared glass-tint button material (see [GlassSurface] for the blur-capable variant). */
    val BackgroundColor = AppPanelMaterial.Tint.copy(alpha = 0.55f)
}

/**
 * 普通半透明黑色按钮表面。
 */
@Composable
fun PhysicalButton(
    modifier: Modifier = Modifier.size(48.dp),
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    shape: Shape = CircleShape,
    backgroundColor: Color = PhysicalButtonDefaults.BackgroundColor,
    contentAlignment: Alignment = Alignment.Center,
    contentShape: Shape = shape,
    content: @Composable BoxScope.() -> Unit
) {
    val clickModifier = if (onClick != null || onLongClick != null) {
        @OptIn(ExperimentalFoundationApi::class)
        Modifier.combinedClickable(
            enabled = enabled,
            role = Role.Button,
            onLongClick = onLongClick,
            onClick = { onClick?.invoke() }
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(backgroundColor)
            // Hairline highlight stroke shared by every glass surface (GlassDefaults).
            .border(0.5.dp, AppPanelMaterial.EdgeHighlight, shape)
            .then(clickModifier),
        contentAlignment = contentAlignment
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(contentShape),
            contentAlignment = contentAlignment,
            content = content
        )
    }
}
