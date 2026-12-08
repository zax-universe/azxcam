package com.hinnka.mycamera.ui.components

import androidx.compose.ui.graphics.Color

/**
 * 曲线通道枚举（共享定义：曲线编辑 / 直方图 / LUT synthesis / Phantom 均使用）
 */
enum class CurveChannel(val label: String, val color: Color) {
    MASTER("RGB", Color.White),
    RED("R", Color(0xFFFF5555)),
    GREEN("G", Color(0xFF55DD55)),
    BLUE("B", Color(0xFF5599FF))
}
