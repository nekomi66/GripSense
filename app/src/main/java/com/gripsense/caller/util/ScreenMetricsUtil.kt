package com.gripsense.caller.util

import android.content.Context
import android.graphics.Point
import android.os.Build
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.WindowManager
import kotlin.math.roundToInt

object ScreenMetricsUtil {

    fun dp(context: Context, valueDp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            valueDp,
            context.resources.displayMetrics
        ).roundToInt()
    }

    /**
     * 获取屏幕完整物理尺寸（配合 FLAG_LAYOUT_IN_SCREEN 使用，坐标系原点在屏幕左上角）。
     */
    @Suppress("DEPRECATION")
    fun screenSize(context: Context): Point {
        val wm = context.getSystemService(WindowManager::class.java)
            ?: return Point(1080, 2340)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            val metrics = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)
            Point(metrics.widthPixels, metrics.heightPixels)
        }
    }

    /**
     * 规格书 4.2：targetY 强制钳位在屏幕高度的 [30%, 80%] 区间。
     */
    fun clampTargetRatio(ratio: Float): Float = ratio.coerceIn(0.30f, 0.80f)
}
