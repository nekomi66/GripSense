package com.gripsense.caller.debug

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * 顶部极细透明遥测调试条（独立小窗口，不拦截任何触摸，FLAG_NOT_TOUCHABLE）。
 */
class TelemetryOverlayController(private val context: Context) {

    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var tv: TextView? = null
    private var lp: WindowManager.LayoutParams? = null

    fun isShowing(): Boolean = tv?.parent != null

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun show(initialText: String) {
        runOnMain { showOnMain(initialText) }
    }

    private fun showOnMain(initialText: String) {
        if (!Settings.canDrawOverlays(context)) return
        if (isShowing()) {
            updateOnMain(initialText)
            return
        }
        val wm = windowManager ?: return
        val dp = context.resources.displayMetrics.density
        val statusBarHeight = run {
            val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) context.resources.getDimensionPixelSize(resId) else (28f * dp).toInt()
        }
        val bg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 12f * dp
            setColor(Color.argb(204, 18, 22, 28))
            setStroke((dp * 0.75f).toInt().coerceAtLeast(1), Color.argb(45, 255, 255, 255))
        }
        val textView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setTextColor(Color.rgb(52, 211, 153))
            background = bg
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 3
            setLineSpacing(0f, 1.15f)
            val ph = (10f * dp).toInt()
            val pv = (5f * dp).toInt()
            setPadding(ph, pv, ph, pv)
            text = initialText
        }
        val layoutParams = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            format = PixelFormat.TRANSLUCENT
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = statusBarHeight + (4f * dp).toInt()
        }
        try {
            wm.addView(textView, layoutParams)
            tv = textView
            lp = layoutParams
        } catch (_: Throwable) {
        }
    }

    fun update(text: String) {
        runOnMain { updateOnMain(text) }
    }

    private fun updateOnMain(text: String) {
        val view = tv ?: return
        if (view.parent != null) view.text = text
    }

    fun hide() {
        runOnMain { hideOnMain() }
    }

    private fun hideOnMain() {
        val view = tv ?: return
        var removed = view.parent == null
        if (!removed) {
            try {
                windowManager?.removeView(view)
                removed = true
            } catch (_: Throwable) {
                removed = view.parent == null
            }
        }
        if (removed) {
            tv = null
            lp = null
        }
    }
}
