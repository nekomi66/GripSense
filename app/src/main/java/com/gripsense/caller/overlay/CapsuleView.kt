package com.gripsense.caller.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.gripsense.caller.R
import com.gripsense.caller.statemachine.CapsuleSession
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.util.BitmapCircleUtil
import com.gripsense.caller.util.ScreenMetricsUtil
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 升级版半胶囊 View（方案 A 默认 + 方案 B 外侧细长横排气泡可开关）：
 * - 三档玻璃材质自绘切换（原生毛玻璃 / 经典磨砂 / 液态玻璃）；
 * - 精修圆角（贴边侧 6dp 平齐小圆角、内侧 30dp 饱满大圆角）、双层折射边；
 * - 信息头：16dp 真圆头像（真实通知 LargeIcon 或首字渐变色块）+ 12sp 加粗跑马灯姓名；
 *   副行：12dp 来源 App 小图标 + 分身角标 + 9.5sp 等宽数字副标题（视频关键词高亮）；
 * - 主键模式：普通接听/视频接听；二次面板下切换为免提键或蓝牙麦克风静音键；挂断键保持红色。
 * - 300ms 免疫期、按压 0.92 缩放、外滑静音手势、长按/垂直拖拽、按压即锁；
 * - 液态玻璃流光仅在入场与按下瞬间短时驱动，静止零重绘功耗。
 */
@Suppress("RtlHardcoded")
class CapsuleView(
    context: Context,
    private val callbacks: Callbacks
) : FrameLayout(context) {

    interface Callbacks {
        fun onPrimaryButtonClick()
        fun onSecondaryButtonClick()
        fun onOutsideSwipeTriggered()
        fun onOutsideSwipeCancelled()
        fun onDragVerticalBy(deltaYPx: Float)
        fun onDragFinished()
        fun onTouchLockChanged(locked: Boolean)
        fun onHapticTick()
        fun onBubbleAutoCollapsed()
    }

    private enum class TouchMode { NONE, SWIPE_OUT, DRAG_Y }

    private val body: LinearLayout
    private val bubbleView: TextView

    private val tvTitle: TextView
    private val tvSubtitle: TextView
    private val tvCloneBadge: TextView
    private val ivAvatar: ImageView
    private val ivSourceIcon: ImageView
    private val dividerView: View
    private val btnPrimary: ImageButton
    private val btnSecondary: ImageButton

    private val uiHandler = Handler(Looper.getMainLooper())
    private var shimmerAnimator: ValueAnimator? = null
    private var bubbleCollapseRunnable: Runnable? = null

    private var glassDrawable: GlassSurfaceDrawable? = null
    private var currentMode: CapsuleMaterialMode = CapsuleMaterialMode.SYSTEM_BLUR
    private var darkTheme: Boolean = true
    private var blurActive: Boolean = false
    private var layoutModeB: Boolean = false

    var currentSide: HandSide = HandSide.RIGHT
        private set

    var shownAtElapsedMs: Long = SystemClock.elapsedRealtime()
    var immuneDurationMs: Long = 300L
    private var lastBoundSessionId: String? = null

    // 主键模式：0=接听/视频，1=免提切换，2=蓝牙麦克风静音
    private var primaryMode: Int = 0
    private var toggleOnState: Boolean = false

    private var touchMode: TouchMode = TouchMode.NONE
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var lastRawY: Float = 0f

    private val longPressRunnable = Runnable {
        if (touchMode == TouchMode.NONE) {
            touchMode = TouchMode.DRAG_Y
            resetButtonVisual(btnPrimary)
            resetButtonVisual(btnSecondary)
            btnPrimary.isPressed = false
            btnSecondary.isPressed = false
            callbacks.onHapticTick()
        }
    }

    init {
        val bodyWidth = ScreenMetricsUtil.dp(context, 74f)
        body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val hPad = ScreenMetricsUtil.dp(context, 4f)
            val vPad = context.resources.getDimensionPixelSize(R.dimen.capsule_top_bottom_pad)
            setPadding(hPad, vPad, hPad, vPad)
            elevation = ScreenMetricsUtil.dp(context, 10f).toFloat()
        }

        val bodyLp = LayoutParams(bodyWidth, LayoutParams.WRAP_CONTENT)
        bodyLp.gravity = Gravity.LEFT or Gravity.TOP
        addView(body, bodyLp)

        bubbleView = TextView(context).apply {
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            val padH = ScreenMetricsUtil.dp(context, 12f)
            val padV = ScreenMetricsUtil.dp(context, 8f)
            setPadding(padH, padV, padH, padV)
            visibility = View.GONE
        }
        addView(bubbleView)

        LayoutInflater.from(context).inflate(R.layout.view_capsule_a, body, true)

        tvTitle = body.findViewById(R.id.tvTitle)
        tvSubtitle = body.findViewById(R.id.tvSubtitle)
        tvCloneBadge = body.findViewById(R.id.tvCloneBadge)
        ivAvatar = body.findViewById(R.id.ivAvatar)
        ivSourceIcon = body.findViewById(R.id.ivSourceIcon)
        dividerView = body.findViewById(R.id.dividerView)
        btnPrimary = body.findViewById(R.id.btnPrimary)
        btnSecondary = body.findViewById(R.id.btnSecondary)

        tvTitle.fontFeatureSettings = "tnum"
        tvSubtitle.fontFeatureSettings = "tnum"

        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val w = body.width.coerceAtLeast(1)
                val h = body.height.coerceAtLeast(1)
                val r = ScreenMetricsUtil.dp(context, 30f).toFloat()
                if (currentSide.isLeft) {
                    outline.setRoundRect(0, 0, w, h, r)
                } else {
                    val left = view.width - w
                    outline.setRoundRect(left, 0, view.width, h, r)
                }
            }
        }

        setupActionButton(btnPrimary, isPrimary = true)
        setupActionButton(btnSecondary, isPrimary = false)
    }

    /**
     * 绑定会话展示。
     * @param redact 是否应用锁屏隐私脱敏
     * @param useMicMuteButton 二次面板是否采用蓝牙麦克风静音键
     * @param animateShimmer 是否触发一次液态流光动效
     */
    fun bind(
        session: CapsuleSession,
        redact: Boolean,
        mode: CapsuleMaterialMode,
        blurActive: Boolean,
        layoutModeB: Boolean,
        useMicMuteButton: Boolean,
        animateShimmer: Boolean
    ) {
        currentSide = session.side
        currentMode = mode
        this.blurActive = blurActive
        darkTheme = isNightMode()
        this.layoutModeB = layoutModeB
        val isNewSession = session.sessionId != lastBoundSessionId
        lastBoundSessionId = session.sessionId
        if (isNewSession) {
            shownAtElapsedMs = SystemClock.elapsedRealtime()
        }

        val newPrimaryMode = when {
            !session.isSecondaryInCall -> 0
            useMicMuteButton -> 2
            else -> 1
        }
        if (isNewSession || newPrimaryMode != primaryMode) {
            toggleOnState = false
        }
        primaryMode = newPrimaryMode

        // 方案 A / B 宽度与气泡排布
        val bodyWidth = ScreenMetricsUtil.dp(context, if (layoutModeB) 64f else 74f)
        val bodyLp = body.layoutParams as LayoutParams
        bodyLp.width = bodyWidth
        if (currentSide.isLeft) {
            bodyLp.gravity = Gravity.LEFT or Gravity.TOP
        } else {
            bodyLp.gravity = Gravity.RIGHT or Gravity.TOP
        }
        body.layoutParams = bodyLp

        applyGlassBackground()
        applyTypographyColors()

        val shownTitle = session.displayTitle(redact)
        val shownSubtitle = session.displaySubtitle(redact)

        // 胶囊只有 64–74dp 宽，文字必须按真实可用宽度收缩，否则头像 + 标题 + 来源图标会横向溢出胶囊。
        val innerWidth = bodyWidth - ScreenMetricsUtil.dp(context, 8f)
        val avatarReserved = ScreenMetricsUtil.dp(context, 16f)
        tvTitle.maxWidth = (innerWidth - avatarReserved).coerceAtLeast(ScreenMetricsUtil.dp(context, 22f))
        tvTitle.textSize = if (session.isSimulated || !redact) session.titleSp else 11.5f
        tvTitle.text = shownTitle
        tvTitle.isSelected = true

        tvCloneBadge.visibility = if (session.isClone) View.VISIBLE else View.GONE

        if (session.sourceAppIcon != null && !session.isSecondaryInCall) {
            ivSourceIcon.visibility = View.VISIBLE
            ivSourceIcon.setImageBitmap(session.sourceAppIcon)
        } else {
            ivSourceIcon.visibility = View.GONE
        }
        var subtitleReserved = 0
        if (ivSourceIcon.visibility == View.VISIBLE) subtitleReserved += ScreenMetricsUtil.dp(context, 12f)
        if (tvCloneBadge.visibility == View.VISIBLE) subtitleReserved += ScreenMetricsUtil.dp(context, 20f)
        tvSubtitle.maxWidth = (innerWidth - subtitleReserved).coerceAtLeast(ScreenMetricsUtil.dp(context, 22f))

        if (session.isVideo && !redact) {
            val span = SpannableString(shownSubtitle)
            val idx = shownSubtitle.indexOf("视频")
            if (idx >= 0) {
                span.setSpan(
                    ForegroundColorSpan(if (darkTheme) Color.rgb(74, 222, 128) else Color.rgb(5, 150, 105)),
                    idx, idx + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                span.setSpan(StyleSpan(Typeface.BOLD), idx, idx + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            tvSubtitle.text = span
        } else {
            tvSubtitle.text = shownSubtitle
        }

        bindAvatar(session, redact)
        updatePrimaryButtonUi(session.isVideo)
        btnSecondary.setImageResource(R.drawable.ic_call_end_24)
        btnSecondary.setBackgroundResource(R.drawable.bg_btn_decline)

        // 方案 B：向内侧伸出细长横排毛玻璃小气泡（姓名 · 号码/副标题），2.5 秒后自动收起
        if (layoutModeB && !redact) {
            showBubbleForModeB(session)
        } else {
            hideBubbleInternal()
        }

        invalidateOutline()
        if (animateShimmer) playLiquidShimmer()
    }

    private fun showBubbleForModeB(session: CapsuleSession) {
        bubbleCollapseRunnable?.let { uiHandler.removeCallbacks(it) }
        bubbleView.text = "${session.title}  ·  ${session.subtitle}"
        bubbleView.setTextColor(if (darkTheme) Color.WHITE else Color.rgb(30, 32, 36))

        // 气泡四边统一圆角胶囊形：单独建圆角背景
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = ScreenMetricsUtil.dp(context, 20f).toFloat()
        bg.setColor(
            if (darkTheme) Color.parseColor("#D9232733") else Color.parseColor("#E8F7FAFD")
        )
        bg.setStroke(1, if (darkTheme) Color.argb(55, 255, 255, 255) else Color.WHITE)
        bubbleView.background = bg

        val widthPx = ScreenMetricsUtil.dp(context, 152f)
        val heightPx = ScreenMetricsUtil.dp(context, 36f)
        val blp = LayoutParams(widthPx, heightPx)
        if (currentSide.isLeft) {
            blp.gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL
            blp.leftMargin = ScreenMetricsUtil.dp(context, 68f)
        } else {
            blp.gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL
            blp.rightMargin = ScreenMetricsUtil.dp(context, 68f)
        }
        bubbleView.layoutParams = blp
        bubbleView.visibility = View.VISIBLE
        bubbleView.alpha = 0f
        bubbleView.animate().alpha(1f).setDuration(180L).start()

        val r = Runnable {
            if (bubbleView.visibility == View.VISIBLE) {
                bubbleView.animate().alpha(0f).setDuration(200L).withEndAction {
                    hideBubbleInternal()
                    callbacks.onBubbleAutoCollapsed()
                }.start()
            }
        }
        bubbleCollapseRunnable = r
        uiHandler.postDelayed(r, 2500L)
    }

    fun hideBubbleImmediately() {
        bubbleCollapseRunnable?.let { uiHandler.removeCallbacks(it) }
        bubbleCollapseRunnable = null
        hideBubbleInternal()
    }

    private fun hideBubbleInternal() {
        bubbleView.animate().cancel()
        bubbleView.visibility = View.GONE
        bubbleView.alpha = 1f
    }

    private fun bindAvatar(session: CapsuleSession, redact: Boolean) {
        if (redact && !session.isSimulated) {
            ivAvatar.visibility = View.GONE
            return
        }
        if (session.avatarBitmap != null) {
            ivAvatar.visibility = View.VISIBLE
            ivAvatar.setImageBitmap(session.avatarBitmap)
        } else if (session.avatarLabel.isNotEmpty()) {
            ivAvatar.visibility = View.VISIBLE
            ivAvatar.setImageBitmap(
                buildInitialAvatar(
                    session.avatarLabel,
                    session.avatarColor,
                    ScreenMetricsUtil.dp(context, 14f)
                )
            )
        } else {
            ivAvatar.visibility = View.GONE
        }
    }

    private fun updatePrimaryButtonUi(isVideo: Boolean) {
        when (primaryMode) {
            2 -> {
                btnPrimary.setImageResource(R.drawable.ic_mic_off_24)
                btnPrimary.setBackgroundResource(
                    if (toggleOnState) R.drawable.bg_btn_decline else R.drawable.bg_btn_speaker_off
                )
            }

            1 -> {
                btnPrimary.setImageResource(R.drawable.ic_speaker_24)
                btnPrimary.setBackgroundResource(
                    if (toggleOnState) R.drawable.bg_btn_speaker_on else R.drawable.bg_btn_speaker_off
                )
            }

            else -> {
                btnPrimary.setImageResource(if (isVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
                btnPrimary.setBackgroundResource(R.drawable.bg_btn_accept)
            }
        }
    }

    fun setToggleVisualState(on: Boolean) {
        toggleOnState = on
        updatePrimaryButtonUi(isVideo = false)
    }

    fun currentPrimaryMode(): Int = primaryMode

    fun primaryCenterOffsetInView(): Float {
        val h = if (btnPrimary.height > 0) btnPrimary.height else ScreenMetricsUtil.dp(context, 50f)
        return body.top + btnPrimary.top + h / 2f
    }

    fun capsuleBodyWidthPx(): Int = body.layoutParams.width

    fun isShowingBubbleNow(): Boolean = bubbleView.visibility == View.VISIBLE

    fun playLiquidShimmer() {
        if (currentMode != CapsuleMaterialMode.LIQUID) return
        shimmerAnimator?.cancel()
        val anim = ValueAnimator.ofFloat(0f, 1f).setDuration(680L)
        anim.addUpdateListener { va ->
            glassDrawable?.phase = va.animatedValue as Float
        }
        shimmerAnimator = anim
        anim.start()
    }

    private fun applyGlassBackground() {
        val d = GlassSurfaceDrawable(
            currentMode,
            darkTheme,
            currentSide,
            blurActive,
            context.resources.displayMetrics.density
        )
        d.phase = 0.30f
        glassDrawable = d
        body.background = d
    }

    private fun applyTypographyColors() {
        if (darkTheme) {
            tvTitle.setTextColor(Color.WHITE)
            tvSubtitle.setTextColor(Color.parseColor("#D6FFFFFF"))
            tvTitle.setShadowLayer(2f, 0f, 1f, Color.parseColor("#66000000"))
            tvSubtitle.setShadowLayer(2f, 0f, 1f, Color.parseColor("#66000000"))
            tvCloneBadge.setTextColor(Color.parseColor("#FFC15C"))
            dividerView.setBackgroundColor(Color.parseColor("#28FFFFFF"))
        } else {
            tvTitle.setTextColor(Color.parseColor("#F21A1C22"))
            tvSubtitle.setTextColor(Color.parseColor("#B3181B22"))
            tvTitle.setShadowLayer(2f, 0f, 0f, Color.parseColor("#C0FFFFFF"))
            tvSubtitle.setShadowLayer(2f, 0f, 0f, Color.parseColor("#C0FFFFFF"))
            tvCloneBadge.setTextColor(Color.parseColor("#D97706"))
            dividerView.setBackgroundColor(Color.parseColor("#1A000000"))
        }
    }

    private fun isNightMode(): Boolean {
        val mask = context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mask == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    private fun buildInitialAvatar(label: String, bgColor: Int, sizePx: Int): Bitmap {
        val s = max(sizePx, 16)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = bgColor
        canvas.drawCircle(s / 2f, s / 2f, s / 2f, paint)
        paint.color = Color.WHITE
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = s * 0.54f
        paint.textAlign = Paint.Align.CENTER
        val yOffset = s / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(label.take(1), s / 2f, yOffset, paint)
        // 细白外环增强精致感
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = s * 0.045f
        paint.color = Color.argb(120, 255, 255, 255)
        canvas.drawCircle(s / 2f, s / 2f, s / 2f - paint.strokeWidth / 2f, paint)
        return bmp
    }

    private fun resetButtonVisual(btn: ImageButton) {
        btn.animate().cancel()
        btn.scaleX = 1f
        btn.scaleY = 1f
    }

    private fun setupActionButton(btn: ImageButton, isPrimary: Boolean) {
        var pressedInside = false
        btn.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pressedInside = false
                    if (!isInImmunePeriod()) {
                        pressedInside = true
                        (v as ImageButton).animate().scaleX(0.92f).scaleY(0.92f).setDuration(90L).start()
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val slop = ScreenMetricsUtil.dp(context, 8f)
                    if (pressedInside) {
                        val inside = event.x >= -slop && event.x <= v.width + slop &&
                            event.y >= -slop && event.y <= v.height + slop
                        if (!inside) {
                            pressedInside = false
                            resetButtonVisual(v as ImageButton)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val shouldFire = pressedInside && !isInImmunePeriod()
                    pressedInside = false
                    resetButtonVisual(v as ImageButton)
                    if (shouldFire) {
                        v.performClick()
                        if (isPrimary) callbacks.onPrimaryButtonClick() else callbacks.onSecondaryButtonClick()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    pressedInside = false
                    resetButtonVisual(v as ImageButton)
                    true
                }

                else -> true
            }
        }
    }

    private fun isInImmunePeriod(): Boolean {
        return SystemClock.elapsedRealtime() - shownAtElapsedMs < immuneDurationMs
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!isTouchInsideInteractiveContent(ev.rawX, ev.rawY)) {
                // Mode B 窗口比胶囊主体宽（容纳外伸气泡），透明空白区不消费手势也不锁位置，交还底层 App
                pressLockHeld = false
                return false
            }
            pressLockHeld = true
            callbacks.onTouchLockChanged(true)
            if (currentMode == CapsuleMaterialMode.LIQUID) playLiquidShimmer()
        } else if (!pressLockHeld) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                return false
            }
            return false
        }

        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            pressLockHeld = false
            callbacks.onTouchLockChanged(false)
        }
        val handled = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            cancelLongPressTimer()
            touchMode = TouchMode.NONE
        }
        return handled
    }

    private var pressLockHeld: Boolean = false

    private fun isTouchInsideInteractiveContent(rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        body.getLocationOnScreen(loc)
        val inBody = rawX >= loc[0] && rawX <= loc[0] + body.width && rawY >= loc[1] && rawY <= loc[1] + body.height
        if (inBody) return true
        if (bubbleView.visibility == View.VISIBLE) {
            val bLoc = IntArray(2)
            bubbleView.getLocationOnScreen(bLoc)
            return rawX >= bLoc[0] && rawX <= bLoc[0] + bubbleView.width && rawY >= bLoc[1] && rawY <= bLoc[1] + bubbleView.height
        }
        return false
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked != MotionEvent.ACTION_DOWN && touchMode != TouchMode.NONE) {
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawY = ev.rawY
                touchMode = TouchMode.NONE
                cancelLongPressTimer()
                uiHandler.postDelayed(longPressRunnable, 350L)
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                val outwardDx = if (currentSide.isLeft) -dx else dx

                if (outwardDx > ScreenMetricsUtil.dp(context, 10f) && outwardDx > abs(dy) * 1.15f) {
                    cancelLongPressTimer()
                    touchMode = TouchMode.SWIPE_OUT
                    callbacks.onHapticTick()
                    return true
                }
                if (abs(dy) > ScreenMetricsUtil.dp(context, 16f) && abs(dy) > abs(dx) * 1.4f) {
                    cancelLongPressTimer()
                    touchMode = TouchMode.DRAG_Y
                    callbacks.onHapticTick()
                    return true
                }
                if (abs(dx) > ScreenMetricsUtil.dp(context, 14f) || abs(dy) > ScreenMetricsUtil.dp(context, 14f)) {
                    cancelLongPressTimer()
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (touchMode == TouchMode.NONE) {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastRawY = event.rawY
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (touchMode) {
                    TouchMode.SWIPE_OUT -> {
                        val dx = event.rawX - downRawX
                        val outward = max(0f, if (currentSide.isLeft) -dx else dx)
                        translationX = (if (currentSide.isLeft) -outward else outward) * 0.85f
                    }

                    TouchMode.DRAG_Y -> {
                        val dy = event.rawY - lastRawY
                        lastRawY = event.rawY
                        if (abs(dy) > 0.5f) callbacks.onDragVerticalBy(dy)
                    }

                    TouchMode.NONE -> Unit
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPressTimer()
                val modeAtRelease = touchMode
                touchMode = TouchMode.NONE
                when (modeAtRelease) {
                    TouchMode.SWIPE_OUT -> {
                        val dx = event.rawX - downRawX
                        val outward = if (currentSide.isLeft) -dx else dx
                        val isUp = event.actionMasked == MotionEvent.ACTION_UP
                        if (isUp && outward > ScreenMetricsUtil.dp(context, 34f)) {
                            callbacks.onOutsideSwipeTriggered()
                        } else {
                            callbacks.onOutsideSwipeCancelled()
                        }
                    }

                    TouchMode.DRAG_Y -> {
                        if (event.actionMasked == MotionEvent.ACTION_UP) callbacks.onDragFinished()
                    }

                    TouchMode.NONE -> Unit
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun cancelLongPressTimer() {
        uiHandler.removeCallbacks(longPressRunnable)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        if (pressLockHeld) {
            pressLockHeld = false
            callbacks.onTouchLockChanged(false)
        }
        cancelLongPressTimer()
        shimmerAnimator?.cancel()
        bubbleCollapseRunnable?.let { uiHandler.removeCallbacks(it) }
        bubbleCollapseRunnable = null
        bubbleView.animate().cancel()
        btnPrimary.animate().cancel()
        btnSecondary.animate().cancel()
        super.onDetachedFromWindow()
    }
}
