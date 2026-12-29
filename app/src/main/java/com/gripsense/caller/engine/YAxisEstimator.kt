package com.gripsense.caller.engine

/**
 * 手部垂直握持高度 targetY 三级定位 + 指尖位置即时优先（纯 Kotlin，参数显式传入便于离线测试）。
 *
 * 优先级：
 * 0. 调用方显式指定的指尖位置比例（本应用内触点演示，或近 3.5s 内真实手指触点 Y）→ 保证「手放在哪弹在哪」；
 * 1. 近 3s 内边缘掌肉抓拍 y_palm，扣除拇指相对大鱼际的向上跨度偏移 palmOffsetPx（40–60dp）；
 * 2. 拇指动态重心 EMA（thumbEmaYNorm，过滤软键盘与顶部下拉栏后维护）；
 * 3. 左右手独立个人历史热区 + 躺姿偏移（5%–8%）。
 *
 * 所有结果统一钳位在屏幕高度的 [30%, 80%] 内（避开顶部原生来电横幅与底部导航条）。
 * 返回 Pair<targetRatio, sourceTag>，窗口层再按「接听键圆心实测偏移」反算 LayoutParams.y。
 */
object YAxisEstimator {

    private const val MIN_RATIO = 0.30f
    private const val MAX_RATIO = 0.80f

    fun estimate(
        side: com.gripsense.caller.statemachine.HandSide,
        snapshot: TouchFeatureData?,
        nowElapsedMs: Long,
        leftHotRatio: Float,
        rightHotRatio: Float,
        screenHeightPx: Int,
        palmOffsetPx: Int,
        explicitTouchRatio: Float? = null,
        allowRecentTouchPriority: Boolean = true,
        lyingOffsetRatio: Float = 0f,
        pitchDeg: Float = 45f
    ): Pair<Float, String> {
        val h = screenHeightPx.toFloat().coerceAtLeast(1f)
        val sideName = if (side.isLeft) "左手" else "右手"

        if (explicitTouchRatio != null && explicitTouchRatio.isFinite()) {
            return Pair(explicitTouchRatio.coerceIn(MIN_RATIO, MAX_RATIO), "指尖位置")
        }

        if (snapshot != null && !snapshot.keyboardFiltered) {
            val touchAge = if (snapshot.lastTouchElapsedMs > 0L) {
                (nowElapsedMs - snapshot.lastTouchElapsedMs).coerceAtLeast(0L)
            } else Long.MAX_VALUE

            // 优先级 1：同侧边缘握持/掌肉锚点（直接定位右手/左手握到的高度！）
            val sideGripY = if (side.isLeft) snapshot.leftGripYNorm else snapshot.rightGripYNorm
            val sideGripMs = if (side.isLeft) snapshot.leftGripLastMs else snapshot.rightGripLastMs
            val sideGripFresh = sideGripY in 0.08f..0.96f && sideGripMs > 0L && (nowElapsedMs - sideGripMs) <= 5000L
            if (sideGripFresh) {
                val targetYPx = sideGripY * h - palmOffsetPx.toFloat()
                val ratio = (targetYPx / h).coerceIn(MIN_RATIO, MAX_RATIO)
                return Pair(ratio, "${sideName}握位")
            }

            // 兼容旧快照：全局掌肉抓拍（同侧匹配，或未分离左右握位且允许近期触点优先时）
            val legacyPalmFallback = snapshot.leftGripYNorm < 0f && snapshot.rightGripYNorm < 0f && allowRecentTouchPriority
            val palmFresh = snapshot.hasPalmContact &&
                snapshot.palmYNorm in 0.08f..0.96f &&
                (snapshot.palmLastMs <= 0L || (nowElapsedMs - snapshot.palmLastMs) <= 3500L)
            if (palmFresh && (snapshot.palmIsLeft == side.isLeft || legacyPalmFallback)) {
                val targetYPx = snapshot.palmYNorm * h - palmOffsetPx.toFloat()
                val ratio = (targetYPx / h).coerceIn(MIN_RATIO, MAX_RATIO)
                return Pair(ratio, "掌触抓拍")
            }

            // 优先级 2：同侧近期指尖/拇指触点（即便切边也采信“目标手那一侧”的真实触点，不串用旧手位置）
            val touchMatchesTargetSide = snapshot.lastTouchXNorm in 0f..1f &&
                if (side.isLeft) snapshot.lastTouchXNorm <= 0.48f else snapshot.lastTouchXNorm >= 0.52f
            if ((allowRecentTouchPriority || touchMatchesTargetSide) &&
                touchAge <= 4000L &&
                snapshot.lastTouchYNorm in 0.08f..0.96f
            ) {
                val y = snapshot.lastTouchYNorm
                val sideEma = if (side.isLeft) snapshot.leftThumbEmaYNorm else snapshot.rightThumbEmaYNorm
                val emaRef = if (sideEma in 0.1f..0.94f) sideEma else snapshot.thumbEmaYNorm
                val smoothY = if (emaRef in 0.1f..0.94f) y * 0.85f + emaRef * 0.15f else y
                return Pair(smoothY.coerceIn(MIN_RATIO, MAX_RATIO), if (touchMatchesTargetSide) "${sideName}触位" else "指尖触点")
            }

            // 优先级 3：同侧独立拇指 EMA（避免左右手共用同一个 EMA 导致换手高度串位）
            val perHandEma = if (side.isLeft) snapshot.leftThumbEmaYNorm else snapshot.rightThumbEmaYNorm
            if (perHandEma in 0.08f..0.95f) {
                return Pair(perHandEma.coerceIn(MIN_RATIO, MAX_RATIO), "${sideName}拇指EMA")
            }
            if (snapshot.thumbEmaYNorm in 0.08f..0.95f) {
                return Pair(snapshot.thumbEmaYNorm.coerceIn(MIN_RATIO, MAX_RATIO), "拇指EMA")
            }
        }

        // 优先级 4：左右手独立历史热区 + 俯仰角/躺姿补偿（纯握持无触屏时也能贴合自然握高）
        val base = if (side.isLeft) leftHotRatio else rightHotRatio
        val pitchShift = when {
            lyingOffsetRatio > 0.001f -> lyingOffsetRatio
            pitchDeg < 28f -> 0.025f // 更竖直握持时手掌略下移
            else -> 0f
        }
        val ratio = (base + pitchShift).coerceIn(MIN_RATIO, MAX_RATIO)
        val tag = when {
            lyingOffsetRatio > 0.001f -> "热区+躺姿"
            pitchShift > 0.001f -> "${sideName}热区+倾角"
            else -> "历史热区"
        }
        return Pair(ratio, tag)
    }

    /**
     * 将归一化握持高度映射为直观区域标签（高位/中位/低位），用于 UI 实时反馈握持位置。
     */
    fun gripZoneLabel(yRatio: Float): String = when {
        yRatio < 0f -> "未检测到"
        yRatio < 0.45f -> "高位握持"
        yRatio <= 0.65f -> "中位握持"
        else -> "低位握持"
    }
}
