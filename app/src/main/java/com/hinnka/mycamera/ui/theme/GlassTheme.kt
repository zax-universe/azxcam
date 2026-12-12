package com.hinnka.mycamera.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object GlassTheme {
    val surfaceTint = Color.White.copy(alpha = 0.12f)
    val surfaceScrim = Color.Black.copy(alpha = 0.54f)
    val border = Color.White.copy(alpha = 0.24f)
    val highlight = Color.White.copy(alpha = 0.22f)
    val cornerRadius = 20.dp
    val shape = RoundedCornerShape(20.dp)
    val sheetShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    val fallbackSurface = Color(0xE6101114)
    val blurRadius = 18.dp
}
