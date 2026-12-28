package com.gripsense.caller.engine

/**
 * 一帧内单个触点的归一化表示（纯 Kotlin 数据结构，无 Android 依赖）。
 * xNorm, yNorm ∈ [0,1]，相对屏幕物理像素左上角；major 为接触面积原始值（设备未上报时为 0）。
 */
data class RawTouchPoint(
    val slot: Int,
    val trackingId: Int,
    val xNorm: Float,
    val yNorm: Float,
    val major: Int = 0,
    val orientation: Int = 0
)
