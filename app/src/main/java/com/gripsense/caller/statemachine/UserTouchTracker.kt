package com.gripsense.caller.statemachine

import android.content.Context
import android.os.SystemClock
import com.gripsense.caller.util.ScreenMetricsUtil

/**
 * 主进程内手指触点追踪器（用于演示/校准界面内“手放在哪里，胶囊弹在哪里”）。
 * 仅在本应用自身界面接收触摸事件时记录触点归一化位置与时间戳，不读取其他应用画面。
 */
object UserTouchTracker {

    @Volatile
    private var lastXNorm: Float = -1f

    @Volatile
    private var lastYNorm: Float = -1f

    @Volatile
    private var lastTimeMs: Long = 0L

    fun recordTouch(context: Context, rawX: Float, rawY: Float) {
        val size = ScreenMetricsUtil.screenSize(context)
        if (size.x <= 0 || size.y <= 0) return
        lastXNorm = (rawX / size.x.toFloat()).coerceIn(0f, 1f)
        lastYNorm = (rawY / size.y.toFloat()).coerceIn(0f, 1f)
        lastTimeMs = SystemClock.elapsedRealtime()
    }

    /** 返回近 maxAgeMs 毫秒内的触点 (xNorm, yNorm)，超时返回 null */
    fun recent(maxAgeMs: Long = 5000L): Pair<Float, Float>? {
        val now = SystemClock.elapsedRealtime()
        if (lastXNorm < 0f || now - lastTimeMs > maxAgeMs) return null
        return Pair(lastXNorm, lastYNorm)
    }
}
