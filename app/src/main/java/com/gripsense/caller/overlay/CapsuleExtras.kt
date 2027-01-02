package com.gripsense.caller.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import com.gripsense.caller.R
import com.gripsense.caller.util.ScreenMetricsUtil
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * 胶囊尺寸档位（对应设计稿 CAP_SCALE 0.88 / 1.00 / 1.14）。
 */
enum class CapsuleSizePreset(val prefValue: String, val label: String, val scale: Float) {
    XSMALL("XS", "特小", 0.78f),
    SMALL("S", "小", 0.88f),
    MEDIUM("M", "标准", 1.00f),
    LARGE("L", "大", 1.14f),
    XLARGE("XL", "特大", 1.28f);

    companion object {
        fun fromPref(value: String?): CapsuleSizePreset =
            entries.firstOrNull { it.prefValue == value } ?: MEDIUM
    }
}

/**
 * 圆角：贴边（由各形态自带）/ 圆润 24dp / 全圆。
 */
enum class CapsuleCornerStyle(val prefValue: String, val label: String, val fixedDp: Float = 0f) {
    EDGE("EDGE", "贴边"),
    SQUARE("SQUARE", "微圆", 10f),
    ROUND("ROUND", "圆润", 24f),
    SOFT("SOFT", "柔和", 36f),
    PILL("PILL", "全圆");

    companion object {
        fun fromPref(value: String?): CapsuleCornerStyle =
            entries.firstOrNull { it.prefValue == value } ?: EDGE
    }
}

/**
 * 玻璃外沿高光边框：关闭 / 标准 / 强。
 */
enum class CapsuleEdgeStyle(val prefValue: String, val label: String, val strokeScale: Float) {
    OFF("OFF", "关闭", 0f),
    STD("STD", "标准", 1f),
    STRONG("STRONG", "强", 1.75f);

    companion object {
        fun fromPref(value: String?): CapsuleEdgeStyle =
            entries.firstOrNull { it.prefValue == value } ?: STD
    }
}

/**
 * 投影强度：关闭 / 标准 / 强。
 */
enum class CapsuleShadowStyle(val prefValue: String, val label: String, val elevationDp: Float) {
    OFF("OFF", "关闭", 0f),
    STD("STD", "标准", 6f),
    STRONG("STRONG", "强", 14f);

    companion object {
        fun fromPref(value: String?): CapsuleShadowStyle =
            entries.firstOrNull { it.prefValue == value } ?: STD
    }
}

/**
 * 弹入 / 收起动效：滑入（原弹簧）/ 淡入 / 缩放 / 无。
 */
enum class CapsuleAnimStyle(val prefValue: String, val label: String) {
    SLIDE("SLIDE", "滑入"),
    FADE("FADE", "淡入"),
    ZOOM("ZOOM", "缩放"),
    NONE("NONE", "无");

    companion object {
        fun fromPref(value: String?): CapsuleAnimStyle =
            entries.firstOrNull { it.prefValue == value } ?: SLIDE
    }
}

/**
 * 纵向位置偏好：居中（跟随握持高度）/ 偏高 / 偏低（在握持高度上叠加固定偏移）。
 */
enum class CapsulePositionPreset(val prefValue: String, val label: String, val offsetDp: Float) {
    MID("MID", "居中", 0f),
    HIGH("HIGH", "偏高", -12f),
    LOW("LOW", "偏低", 14f);

    companion object {
        fun fromPref(value: String?): CapsulePositionPreset =
            entries.firstOrNull { it.prefValue == value } ?: MID
    }
}

/**
 * 胶囊形态/尺寸/投影的统一尺寸计算，CapsuleView 与 OverlayWindowController 共用，避免两侧宽度不一致。
 */
object CapsuleMetrics {

    /** 各形态默认贴边圆角（dp）。 */
    fun formInnerRadiusDp(form: CapsuleFormStyle): Float = when (form) {
        CapsuleFormStyle.HORIZONTAL_BAR -> 28f
        CapsuleFormStyle.MINI_FLOATING -> 24f
        CapsuleFormStyle.PUCK -> 66f
        CapsuleFormStyle.RIBBON -> 15f
        CapsuleFormStyle.CARD -> 24f
        CapsuleFormStyle.WAVE -> 30f
        else -> 30f
    }

    /** 胶囊主体未缩放宽度（px）。 */
    fun bodyBaseWidthPx(
        context: Context,
        form: CapsuleFormStyle,
        inCall: Boolean
    ): Int = when (form) {
        CapsuleFormStyle.CLASSIC_BUTTONS,
        CapsuleFormStyle.TRIO,
        CapsuleFormStyle.SWIPE_VERTICAL -> context.resources.getDimensionPixelSize(R.dimen.capsule_width)
        CapsuleFormStyle.BUBBLE_SLIM -> context.resources.getDimensionPixelSize(R.dimen.capsule_b_width)
        CapsuleFormStyle.HORIZONTAL_BAR -> ScreenMetricsUtil.dp(context, if (inCall) 236f else 204f)
        CapsuleFormStyle.MINI_FLOATING -> ScreenMetricsUtil.dp(context, 54f)
        CapsuleFormStyle.PUCK -> ScreenMetricsUtil.dp(context, 134f)
        CapsuleFormStyle.RIBBON -> ScreenMetricsUtil.dp(context, 30f)
        CapsuleFormStyle.CARD -> ScreenMetricsUtil.dp(context, 236f)
        CapsuleFormStyle.WAVE -> ScreenMetricsUtil.dp(context, 92f)
    }

    /** 尺寸缩放后的主体宽度（px）；Ribbon 仅来电态使用侧条宽度，通话中回落经典三键。 */
    fun bodyWidthPx(
        context: Context,
        form: CapsuleFormStyle,
        size: CapsuleSizePreset,
        inCall: Boolean
    ): Int {
        val effectiveForm = if (form == CapsuleFormStyle.RIBBON && inCall) CapsuleFormStyle.CLASSIC_BUTTONS else form
        return (bodyBaseWidthPx(context, effectiveForm, inCall) * size.scale).toInt().coerceAtLeast(1)
    }

    /** 投影预留空间：悬浮窗内侧多留出的像素，避免 elevation 阴影被窗口边界裁切。 */
    fun shadowInsetPx(context: Context, shadow: CapsuleShadowStyle): Int = when (shadow) {
        CapsuleShadowStyle.OFF -> 0
        CapsuleShadowStyle.STD -> ScreenMetricsUtil.dp(context, 16f)
        CapsuleShadowStyle.STRONG -> ScreenMetricsUtil.dp(context, 30f)
    }
}

/**
 * 双段侧条（RIBON 形态）：上半系统绿接听 / 下半系统红拒接，白字竖排。
 * 侧条本身即色块，不参与皮肤、材质与按键样式；只响应尺寸、圆角、高光与投影。
 */
class RibbonStripView(context: Context) : View(context) {

    var sideLeft: Boolean = true
        set(value) {
            field = value
            invalidate()
        }
    var cornerStyle: CapsuleCornerStyle = CapsuleCornerStyle.EDGE
        set(value) {
            field = value
            invalidate()
        }
    var edgeStyle: CapsuleEdgeStyle = CapsuleEdgeStyle.STD
        set(value) {
            field = value
            invalidate()
        }

    var onAcceptTap: (() -> Unit)? = null
    var onDeclineTap: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val path = Path()
    private val rect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 10.5f * resources.displayMetrics.scaledDensity
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private var downY = 0f
    private var tracking = false

    private val acceptTop = Color.parseColor("#FF21853F").toInt()
    private val acceptBottom = Color.parseColor("#FF1A7D3B").toInt()
    private val declineTop = Color.parseColor("#FFC93A31").toInt()
    private val declineBottom = Color.parseColor("#FFB8322A").toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize((30f * density).toInt(), widthMeasureSpec)
        val h = resolveSize((196f * density).toInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    private fun radiusFor(w: Float, h: Float): Float = when (cornerStyle) {
        CapsuleCornerStyle.EDGE -> min(15f * density, min(w, h) / 2f)
        CapsuleCornerStyle.ROUND,
        CapsuleCornerStyle.SQUARE,
        CapsuleCornerStyle.SOFT -> min(cornerStyle.fixedDp * density, min(w, h) / 2f)
        CapsuleCornerStyle.PILL -> min(w, h) / 2f
    }

    private fun buildPath(w: Float, h: Float) {
        val r = radiusFor(w, h)
        val outer = min(r, w)
        // 贴边侧（屏幕外缘）为直角，朝屏幕内的一侧为圆角；全圆模式下四角一致
        val radii = if (cornerStyle == CapsuleCornerStyle.PILL) {
            floatArrayOf(r, r, r, r, r, r, r, r)
        } else if (sideLeft) {
            floatArrayOf(0f, 0f, outer, outer, outer, outer, 0f, 0f)
        } else {
            floatArrayOf(outer, outer, 0f, 0f, 0f, 0f, outer, outer)
        }
        path.reset()
        rect.set(0f, 0f, w, h)
        path.addRoundRect(rect, radii, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        buildPath(w, h)
        val half = h / 2f

        canvas.save()
        canvas.clipPath(path)

        paint.shader = LinearGradient(0f, 0f, 0f, half, acceptTop, acceptBottom, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, half, paint)
        paint.shader = LinearGradient(0f, half, 0f, h, declineTop, declineBottom, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, half, w, h, paint)
        paint.shader = null

        // 中间分隔细线
        paint.color = Color.argb(52, 0, 0, 0)
        canvas.drawRect(0f, half - 0.5f * density, w, half + 0.5f * density, paint)

        // 顶部微高光（弱化，避免看起来像一条白线）
        paint.color = Color.argb(if (edgeStyle == CapsuleEdgeStyle.OFF) 0 else 18, 255, 255, 255)
        canvas.drawRect(0f, 0f, w, 0.8f * density, paint)

        drawHalfContent(canvas, w, 0f, half, accept = true)
        drawHalfContent(canvas, w, half, h, accept = false)

        if (edgeStyle != CapsuleEdgeStyle.OFF) {
            val inset = (if (edgeStyle == CapsuleEdgeStyle.STRONG) 1.5f else 0.75f) * density
            val alpha = if (edgeStyle == CapsuleEdgeStyle.STRONG) 204 else 107
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = inset * 2f
            paint.color = Color.argb(alpha, 255, 255, 255)
            rect.set(inset, inset, w - inset, h - inset)
            val r = (radiusFor(w, h) - inset).coerceAtLeast(0f)
            val radii = if (cornerStyle == CapsuleCornerStyle.PILL) {
                floatArrayOf(r, r, r, r, r, r, r, r)
            } else if (sideLeft) {
                floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            } else {
                floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            }
            path.reset()
            path.addRoundRect(rect, radii, Path.Direction.CW)
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
        }
        canvas.restore()
    }

    private fun drawHalfContent(canvas: Canvas, w: Float, top: Float, bottom: Float, accept: Boolean) {
        val cx = w / 2f
        val cy = (top + bottom) / 2f
        val arrowH = 4.5f * density
        val arrowW = 5.5f * density
        val arrowCy = if (accept) cy - 25f * density else cy + 25f * density
        val pathTri = Path()
        if (accept) {
            pathTri.moveTo(cx, arrowCy - arrowH / 2f)
            pathTri.lineTo(cx + arrowW / 2f, arrowCy + arrowH / 2f)
            pathTri.lineTo(cx - arrowW / 2f, arrowCy + arrowH / 2f)
        } else {
            pathTri.moveTo(cx, arrowCy + arrowH / 2f)
            pathTri.lineTo(cx + arrowW / 2f, arrowCy - arrowH / 2f)
            pathTri.lineTo(cx - arrowW / 2f, arrowCy - arrowH / 2f)
        }
        pathTri.close()
        canvas.drawPath(pathTri, arrowPaint)

        val chars = if (accept) arrayOf("接", "听") else arrayOf("拒", "接")
        val step = textPaint.textSize * 1.12f
        val textTop = cy - step * 0.9f
        textPaint.letterSpacing = 0f
        for (i in chars.indices) {
            canvas.drawText(chars[i], cx, textTop + i * step, textPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.y
                tracking = true
                isPressed = true
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                isPressed = tracking && abs(event.y - downY) < 24f * density
                return true
            }

            MotionEvent.ACTION_UP -> {
                isPressed = false
                if (tracking) {
                    tracking = false
                    if (event.y < height / 2f) onAcceptTap?.invoke() else onDeclineTap?.invoke()
                    performClick()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                tracking = false
                isPressed = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/**
 * 声波律动条（WAVE 形态）：7 根 3dp 宽圆角竖条，错相律动。
 * 只在视图可见且附着窗口时运行动画，隐藏/移除立即停止，避免空转耗电。
 */
class WaveBarsView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val barHeightsDp = floatArrayOf(10f, 17f, 24f, 14f, 21f, 11f, 16f)
    private val barOffsets = floatArrayOf(0f, 0.12f, 0.24f, 0.36f, 0.48f, 0.60f, 0.72f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 255, 255)
    }
    private var phase: Float = 0f
    private var animator: ValueAnimator? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (barHeightsDp.size * 3f + (barHeightsDp.size - 1) * 3f) * density
        val desiredH = 26f * density
        setMeasuredDimension(
            resolveSize(desiredW.toInt(), widthMeasureSpec),
            resolveSize(desiredH.toInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val barW = 3f * density
        val gap = 3f * density
        val total = barHeightsDp.size * barW + (barHeightsDp.size - 1) * gap
        var x = (w - total) / 2f
        val cy = h / 2f
        for (i in barHeightsDp.indices) {
            val baseH = barHeightsDp[i] * density
            val wave = 0.62f + 0.38f * abs(sin(phase + barOffsets[i] * Math.PI.toFloat()))
            val bh = (baseH * wave).coerceIn(4f * density, h)
            val r = barW / 2f
            canvas.drawRoundRect(x, cy - bh / 2f, x + barW, cy + bh / 2f, r, r, paint)
            x += barW + gap
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimator()
    }

    override fun onDetachedFromWindow() {
        stopAnimator()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (isAttachedToWindow) updateAnimator()
    }

    private fun updateAnimator() {
        if (isAttachedToWindow && visibility == View.VISIBLE && windowVisibility == View.VISIBLE) {
            startAnimator()
        } else {
            stopAnimator()
        }
    }

    private fun startAnimator() {
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = 1050L
            repeatCount = ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { va ->
                phase = va.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimator() {
        animator?.cancel()
        animator = null
    }
}
