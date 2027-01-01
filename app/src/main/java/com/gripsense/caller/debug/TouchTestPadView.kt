package com.gripsense.caller.debug

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.gripsense.caller.util.ScreenMetricsUtil

/**
 * 左右手跟手测试板：
 * - 修复旧版 onTouchEvent 吞掉长按事件、导致长按重置标定完全失效及 ScrollView 抢占拖动的问题；
 * - 左半区（蓝色）/ 右半区（绿色）柔和分区，点按立即在该侧指尖高度弹出胶囊；
 * - 按住左右滑动实时驱动触控融合切边，长按 500ms 触发重置坐标与重力自学习。
 */
class TouchTestPadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onPadTap: (() -> Unit)? = null
    var onPadLongPress: (() -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()

    private var dotX: Float = -1f
    private var dotY: Float = -1f
    private var longPressHandled: Boolean = false

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!longPressHandled) {
                performClick()
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            longPressHandled = true
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            onPadLongPress?.invoke()
        }
    })

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val dp = resources.displayMetrics.density
        val r = 18f * dp
        val dark = isDarkTheme()

        rect.set(0f, 0f, w, h)
        path.reset()
        path.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)

        // 柔和的左右分侧底色（原风格沿用历史 RGB，新风格走主题 Token）
        val fresh = com.gripsense.caller.ui.UiStyle.isFresh(context)
        paint.style = Paint.Style.FILL
        paint.color = when {
            fresh -> if (dark) Color.rgb(20, 40, 63) else Color.rgb(232, 243, 255)
            else -> if (dark) Color.rgb(24, 34, 48) else Color.rgb(233, 243, 255)
        }
        canvas.drawRect(0f, 0f, w / 2f, h, paint)
        paint.color = when {
            fresh -> if (dark) Color.rgb(19, 59, 52) else Color.rgb(221, 246, 240)
            else -> if (dark) Color.rgb(22, 42, 30) else Color.rgb(232, 249, 237)
        }
        canvas.drawRect(w / 2f, 0f, w, h, paint)

        // 中轴虚线分隔
        paint.color = if (dark) Color.argb(70, 255, 255, 255) else Color.argb(55, 0, 0, 0)
        paint.strokeWidth = 1.4f * dp
        var y = 10f * dp
        while (y < h - 10f * dp) {
            canvas.drawLine(w / 2f, y, w / 2f, (y + 5f * dp).coerceAtMost(h - 10f * dp), paint)
            y += 9f * dp
        }

        // 文案
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 14f * dp
        paint.isFakeBoldText = true
        paint.color = if (dark) Color.rgb(100, 175, 255) else Color.rgb(0, 102, 214)
        canvas.drawText("左手 / 左半区", w * 0.25f, h * 0.40f, paint)
        paint.color = if (dark) Color.rgb(88, 224, 124) else Color.rgb(32, 148, 64)
        canvas.drawText("右手 / 右半区", w * 0.75f, h * 0.40f, paint)

        paint.isFakeBoldText = false
        paint.textSize = 11.5f * dp
        paint.color = if (dark) Color.argb(180, 200, 200, 210) else Color.argb(180, 90, 90, 98)
        canvas.drawText("点按弹左侧 · 随高度定位", w * 0.25f, h * 0.62f, paint)
        canvas.drawText("点按弹右侧 · 随高度定位", w * 0.75f, h * 0.62f, paint)
        paint.textSize = 10.5f * dp
        paint.color = if (dark) Color.argb(140, 180, 180, 190) else Color.argb(145, 110, 110, 120)
        canvas.drawText("点按弹出 · 左右滑实时切边 · 长按重置标定", w / 2f, h - 10f * dp, paint)

        // 实时触点光环 + 高度准星
        if (dotX >= 0f) {
            val c = if (fresh) {
                if (dotX < w / 2f) com.gripsense.caller.ui.UiStyle.color(context, com.gripsense.caller.R.attr.gsAccent) else com.gripsense.caller.ui.UiStyle.color(context, com.gripsense.caller.R.attr.gsGreen)
            } else {
                if (dotX < w / 2f) Color.rgb(0, 122, 255) else Color.rgb(52, 199, 89)
            }
            paint.color = Color.argb(55, Color.red(c), Color.green(c), Color.blue(c))
            canvas.drawLine(0f, dotY, w, dotY, paint)
            canvas.drawCircle(dotX, dotY, 18f * dp, paint)
            paint.color = c
            canvas.drawCircle(dotX, dotY, 11f * dp, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(dotX, dotY, 4.8f * dp, paint)
        }

        canvas.restore()

        // 外边框
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = maxOf(1f, dp * 0.9f)
        paint.color = if (dark) Color.argb(46, 255, 255, 255) else Color.argb(28, 0, 0, 0)
        canvas.drawRoundRect(rect, r, r, paint)
        paint.style = Paint.Style.FILL
    }

    private fun isDarkTheme(): Boolean {
        val mask = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mask == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                longPressHandled = false
                dotX = event.x
                dotY = event.y.coerceIn(0f, height.toFloat())
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                dotX = event.x
                dotY = event.y.coerceIn(0f, height.toFloat())
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        gestureDetector.onTouchEvent(event)
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onPadTap?.invoke()
        return true
    }
}
