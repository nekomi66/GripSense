package com.gripsense.caller.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import com.gripsense.caller.R
import com.gripsense.caller.data.PrefsRepository

/**
 * 界面风格 Token 解析与主题应用工具。
 * 默认使用「原风格」（与历史版本一致的界面外观），用户可在设置中一键切换「新风格」。
 */
object UiStyle {
    const val ORIGINAL: String = "original"
    const val FRESH: String = "fresh"

    /** 必须在 Activity.super.onCreate() 之前调用。 */
    fun applyTheme(activity: Activity) {
        val mode = try {
            PrefsRepository(activity).uiStyleName
        } catch (_: Throwable) {
            ORIGINAL
        }
        if (mode == FRESH) {
            activity.setTheme(R.style.Theme_GripSenseCaller_Style1)
        } else {
            activity.setTheme(R.style.Theme_GripSenseCaller_Style2)
        }
    }

    fun color(context: Context, attr: Int): Int {
        val a = context.obtainStyledAttributes(intArrayOf(attr))
        try {
            return a.getColor(0, Color.GRAY)
        } finally {
            a.recycle()
        }
    }

    fun dimenPx(context: Context, attr: Int): Float {
        val a = context.obtainStyledAttributes(intArrayOf(attr))
        try {
            return a.getDimension(0, 0f)
        } finally {
            a.recycle()
        }
    }

    /** 当前是否为可选的新风格（非默认原风格）。 */
    fun isFresh(context: Context): Boolean {
        val a = context.obtainStyledAttributes(intArrayOf(R.attr.gsIsHarmony))
        try {
            return a.getBoolean(0, false)
        } finally {
            a.recycle()
        }
    }

    /** 分段选择器的文字、背景与辅助功能选中状态保持同步。 */
    fun styleSegmentButton(tv: android.widget.TextView, selected: Boolean) {
        val ctx = tv.context
        val dp = ctx.resources.displayMetrics.density
        tv.isSelected = selected
        tv.isFocusable = true
        if (selected) {
            val bg = GradientDrawable()
            bg.shape = GradientDrawable.RECTANGLE
            bg.cornerRadius = dimenPx(ctx, R.attr.gsSegmentThumbRadius)
            bg.setColor(color(ctx, R.attr.gsSegmentSelectedBg))
            tv.background = bg
            tv.setTextColor(color(ctx, R.attr.gsSegmentSelectedText))
            tv.setTypeface(null, android.graphics.Typeface.BOLD)
            tv.elevation = if (isFresh(ctx)) 1f * dp else 2f * dp
        } else {
            tv.background = null
            tv.setTextColor(color(ctx, R.attr.gsTextSecondary))
            tv.setTypeface(null, android.graphics.Typeface.NORMAL)
            tv.elevation = 0f
        }
    }
}
