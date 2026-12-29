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
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import com.gripsense.caller.R
import com.gripsense.caller.statemachine.CapsuleSession
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.util.ScreenMetricsUtil
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 多形态侧边来电/通话中胶囊 View：
 * - 支持 5 种形态（CapsuleFormStyle）：经典双键 / 上下滑动 / 极窄气泡 / 横向药丸 / 极简微丸；
 * - 支持三档玻璃材质（原生毛玻璃 / 经典磨砂 / 液态玻璃）与多皮肤配色 + 透明度调节；
 * - 来电态按所选形态展示接听/拒接；接通后（isSecondaryInCall == true）自动切换为「免提 + 静音 + 挂断」三键控制；
 * - 300ms 免疫期、按压 0.92 缩放、外滑静音收起、长按/拖拽高度微调、按压即锁。
 */
@Suppress("RtlHardcoded")
class CapsuleView(
    context: Context,
    private val callbacks: Callbacks
) : FrameLayout(context) {

    interface Callbacks {
        fun onPrimaryButtonClick()
        fun onMuteButtonClick()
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

    private val infoHeader: LinearLayout
    private val subtitleRow: LinearLayout
    private val tvTitle: TextView
    private val tvSubtitle: TextView
    private val tvCloneBadge: TextView
    private val ivAvatar: ImageView
    private val ivSourceIcon: ImageView
    private val dividerView: View
    private val actionsContainer: LinearLayout
    private val btnPrimary: ImageButton
    private val spacePrimaryToMute: Space
    private val btnMute: ImageButton
    private val spaceToSecondary: Space
    private val btnSecondary: ImageButton

    private val swipeTrackContainer: FrameLayout
    private val tvSwipeUpHint: TextView
    private val tvSwipeDownHint: TextView
    private val swipeThumb: ImageView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var shimmerAnimator: ValueAnimator? = null
    private var bubbleCollapseRunnable: Runnable? = null

    private var glassDrawable: GlassSurfaceDrawable? = null
    private var currentAppearance: CapsuleAppearance = CapsuleAppearance()
    private var currentMode: CapsuleMaterialMode = CapsuleMaterialMode.SYSTEM_BLUR
    private var currentFormStyle: CapsuleFormStyle = CapsuleFormStyle.CLASSIC_BUTTONS
    private var darkTheme: Boolean = true
    private var blurActive: Boolean = false
    private var layoutModeB: Boolean = false

    var currentSide: HandSide = HandSide.RIGHT
        private set

    var shownAtElapsedMs: Long = SystemClock.elapsedRealtime()
    var immuneDurationMs: Long = 300L
    private var lastBoundSessionId: String? = null
    private var bubbleDismissedForSessionId: String? = null
    private var bubbleShownForSessionId: String? = null

    // 是否处于通话中三键态（免提 + 静音 + 挂断）
    private var inCallMode: Boolean = false
    private var lastIsVideo: Boolean = false
    private var speakerOnState: Boolean = false
    private var micMutedState: Boolean = false

    private var touchMode: TouchMode = TouchMode.NONE
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var lastRawY: Float = 0f
    private var swipeTrackActive: Boolean = false
    private var swipeThumbDeclineVisual: Boolean = false

    private val longPressRunnable = Runnable {
        if (touchMode == TouchMode.NONE && !swipeTrackActive) {
            touchMode = TouchMode.DRAG_Y
            resetButtonVisual(btnPrimary)
            resetButtonVisual(btnMute)
            resetButtonVisual(btnSecondary)
            btnPrimary.isPressed = false
            btnMute.isPressed = false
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

        infoHeader = body.findViewById(R.id.infoHeader)
        subtitleRow = body.findViewById(R.id.subtitleRow)
        tvTitle = body.findViewById(R.id.tvTitle)
        tvSubtitle = body.findViewById(R.id.tvSubtitle)
        tvCloneBadge = body.findViewById(R.id.tvCloneBadge)
        ivAvatar = body.findViewById(R.id.ivAvatar)
        ivSourceIcon = body.findViewById(R.id.ivSourceIcon)
        dividerView = body.findViewById(R.id.dividerView)
        actionsContainer = body.findViewById(R.id.actionsContainer)
        btnPrimary = body.findViewById(R.id.btnPrimary)
        spacePrimaryToMute = body.findViewById(R.id.spacePrimaryToMute)
        btnMute = body.findViewById(R.id.btnMute)
        spaceToSecondary = body.findViewById(R.id.spaceToSecondary)
        btnSecondary = body.findViewById(R.id.btnSecondary)

        swipeTrackContainer = body.findViewById(R.id.swipeTrackContainer)
        tvSwipeUpHint = body.findViewById(R.id.tvSwipeUpHint)
        tvSwipeDownHint = body.findViewById(R.id.tvSwipeDownHint)
        swipeThumb = body.findViewById(R.id.swipeThumb)

        tvTitle.fontFeatureSettings = "tnum"
        tvSubtitle.fontFeatureSettings = "tnum"

        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val w = body.width.coerceAtLeast(1)
                val h = body.height.coerceAtLeast(1)
                val r = when (currentFormStyle) {
                    CapsuleFormStyle.HORIZONTAL_BAR -> minOf(ScreenMetricsUtil.dp(context, 28f).toFloat(), h / 2f)
                    CapsuleFormStyle.MINI_FLOATING -> ScreenMetricsUtil.dp(context, 24f).toFloat()
                    else -> ScreenMetricsUtil.dp(context, 30f).toFloat()
                }
                if (currentSide.isLeft) {
                    outline.setRoundRect(0, 0, w, h, r)
                } else {
                    val left = (view.width - w).coerceAtLeast(0)
                    outline.setRoundRect(left, 0, view.width.coerceAtLeast(1), h, r)
                }
            }
        }

        setupActionButton(btnPrimary) { callbacks.onPrimaryButtonClick() }
        setupActionButton(btnMute) { callbacks.onMuteButtonClick() }
        setupActionButton(btnSecondary) { callbacks.onSecondaryButtonClick() }
        setupVerticalSwipeTrack()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidateOutline()
        body.invalidateOutline()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) {
            invalidateOutline()
            body.invalidateOutline()
        }
    }

    /**
     * 绑定会话展示（兼容旧签名）。
     */
    fun bind(
        session: CapsuleSession,
        redact: Boolean,
        mode: CapsuleMaterialMode,
        blurActive: Boolean,
        layoutModeB: Boolean,
        useMicMuteButton: Boolean,
        animateShimmer: Boolean,
        formStyle: CapsuleFormStyle = if (layoutModeB) CapsuleFormStyle.BUBBLE_SLIM else CapsuleFormStyle.CLASSIC_BUTTONS
    ) {
        bind(
            session = session,
            redact = redact,
            appearance = CapsuleAppearance(
                formStyle = formStyle,
                materialMode = mode,
                blurActive = blurActive
            ),
            useMicMuteButton = useMicMuteButton,
            animateShimmer = animateShimmer
        )
    }

    /**
     * 绑定会话展示。
     * @param redact 是否应用锁屏隐私脱敏
     * @param appearance 完整胶囊外观配置（形态、材质、皮肤、自定义色、透明度、模糊状态）
     * @param useMicMuteButton 兼容保留参数；通话中三键均独立展示
     * @param animateShimmer 是否触发一次液态流光动效
     */
    fun bind(
        session: CapsuleSession,
        redact: Boolean,
        appearance: CapsuleAppearance,
        useMicMuteButton: Boolean = false,
        animateShimmer: Boolean = false
    ) {
        val formStyle = appearance.formStyle
        val isNewSession = session.sessionId != lastBoundSessionId
        val newInCall = session.isSecondaryInCall
        val formStyleChanged = formStyle != currentFormStyle
        val inCallChanged = newInCall != inCallMode

        if (!isNewSession && isAttachedToWindow && (inCallChanged || formStyleChanged)) {
            TransitionManager.beginDelayedTransition(
                body,
                AutoTransition().setDuration(170L)
            )
        }

        currentAppearance = appearance
        currentSide = session.side
        currentMode = appearance.materialMode
        currentFormStyle = formStyle
        this.blurActive = appearance.blurActive
        darkTheme = isNightMode()
        this.layoutModeB = formStyle == CapsuleFormStyle.BUBBLE_SLIM
        lastBoundSessionId = session.sessionId
        if (isNewSession) {
            shownAtElapsedMs = SystemClock.elapsedRealtime()
            bubbleDismissedForSessionId = null
            bubbleShownForSessionId = null
        } else if (formStyleChanged && this.layoutModeB) {
            bubbleDismissedForSessionId = null
            bubbleShownForSessionId = null
        }

        if (isNewSession || inCallChanged) {
            if (!newInCall) {
                speakerOnState = false
                micMutedState = false
            }
        }
        inCallMode = newInCall
        lastIsVideo = session.isVideo

        val isHorizontal = formStyle == CapsuleFormStyle.HORIZONTAL_BAR
        val isMini = formStyle == CapsuleFormStyle.MINI_FLOATING
        val useSwipeTrack = formStyle == CapsuleFormStyle.SWIPE_VERTICAL && !inCallMode

        // 1. 主体尺寸、方向与贴边对齐
        val bodyWidth = desiredBodyWidthPx(formStyle, inCallMode)
        body.orientation = if (isHorizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        body.gravity = if (isHorizontal) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
        if (isHorizontal) {
            val hPad = ScreenMetricsUtil.dp(context, 10f)
            val vPad = ScreenMetricsUtil.dp(context, 8f)
            body.setPadding(hPad, vPad, hPad, vPad)
        } else {
            val hPad = ScreenMetricsUtil.dp(context, if (isMini) 3f else 4f)
            val vPad = if (isMini) {
                ScreenMetricsUtil.dp(context, 8f)
            } else {
                context.resources.getDimensionPixelSize(R.dimen.capsule_top_bottom_pad)
            }
            body.setPadding(hPad, vPad, hPad, vPad)
        }

        val bodyLp = body.layoutParams as LayoutParams
        bodyLp.width = bodyWidth
        bodyLp.height = LayoutParams.WRAP_CONTENT
        bodyLp.gravity = (if (currentSide.isLeft) Gravity.LEFT else Gravity.RIGHT) or Gravity.TOP
        body.layoutParams = bodyLp

        // 2. 头部信息区与分隔线适配各形态
        val headerLp = infoHeader.layoutParams as LinearLayout.LayoutParams
        val dividerLp = dividerView.layoutParams as LinearLayout.LayoutParams
        when {
            isHorizontal -> {
                headerLp.width = ScreenMetricsUtil.dp(context, if (inCallMode) 68f else 76f)
                headerLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.VISIBLE
                subtitleRow.visibility = View.VISIBLE

                dividerLp.width = ScreenMetricsUtil.dp(context, 1f).coerceAtLeast(1)
                dividerLp.height = ScreenMetricsUtil.dp(context, 30f)
                dividerLp.setMargins(
                    ScreenMetricsUtil.dp(context, 6f), 0,
                    ScreenMetricsUtil.dp(context, 8f), 0
                )
                dividerView.layoutParams = dividerLp
                dividerView.visibility = View.VISIBLE
            }

            isMini -> {
                headerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                headerLp.height = ScreenMetricsUtil.dp(context, 22f)
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.GONE
                subtitleRow.visibility = View.GONE

                dividerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                dividerLp.height = context.resources.getDimensionPixelSize(R.dimen.capsule_divider_height)
                dividerLp.setMargins(
                    ScreenMetricsUtil.dp(context, 8f), ScreenMetricsUtil.dp(context, 4f),
                    ScreenMetricsUtil.dp(context, 8f), ScreenMetricsUtil.dp(context, 6f)
                )
                dividerView.layoutParams = dividerLp
                dividerView.visibility = View.VISIBLE
            }

            else -> {
                headerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                headerLp.height = context.resources.getDimensionPixelSize(R.dimen.capsule_header_height)
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.VISIBLE
                subtitleRow.visibility = View.VISIBLE

                dividerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                dividerLp.height = context.resources.getDimensionPixelSize(R.dimen.capsule_divider_height)
                dividerLp.setMargins(
                    ScreenMetricsUtil.dp(context, 8f),
                    context.resources.getDimensionPixelSize(R.dimen.capsule_gap_top),
                    ScreenMetricsUtil.dp(context, 8f),
                    context.resources.getDimensionPixelSize(R.dimen.capsule_gap_bottom)
                )
                dividerView.layoutParams = dividerLp
                dividerView.visibility = View.VISIBLE
            }
        }

        // 3. 按键区 vs 纵向滑轨区切换
        if (useSwipeTrack) {
            actionsContainer.visibility = View.GONE
            swipeTrackContainer.visibility = View.VISIBLE
            applySwipeTrackAppearance(session.isVideo)
        } else {
            swipeTrackContainer.visibility = View.GONE
            actionsContainer.visibility = View.VISIBLE
            configureButtonsLayout(isHorizontal = isHorizontal, isMini = isMini, inCall = inCallMode)
        }

        applyGlassBackground()
        applyTypographyColors()

        val shownTitle = session.displayTitle(redact)
        val shownSubtitle = session.displaySubtitle(redact)

        val innerWidth = if (isHorizontal) {
            ScreenMetricsUtil.dp(context, if (inCallMode) 64f else 72f)
        } else {
            bodyWidth - ScreenMetricsUtil.dp(context, 8f)
        }
        val avatarReserved = ScreenMetricsUtil.dp(context, 16f)
        tvTitle.maxWidth = (innerWidth - avatarReserved).coerceAtLeast(ScreenMetricsUtil.dp(context, 22f))
        tvTitle.textSize = when {
            isHorizontal -> 11.5f
            session.isSimulated || !redact -> session.titleSp
            else -> 11.5f
        }
        tvTitle.text = shownTitle
        tvTitle.isSelected = true

        tvCloneBadge.visibility = if (session.isClone && !isMini) View.VISIBLE else View.GONE

        if (session.sourceAppIcon != null && !session.isSecondaryInCall && !isMini) {
            ivSourceIcon.visibility = View.VISIBLE
            ivSourceIcon.setImageBitmap(session.sourceAppIcon)
        } else {
            ivSourceIcon.visibility = View.GONE
        }
        var subtitleReserved = 0
        if (ivSourceIcon.visibility == View.VISIBLE) subtitleReserved += ScreenMetricsUtil.dp(context, 12f)
        if (tvCloneBadge.visibility == View.VISIBLE) subtitleReserved += ScreenMetricsUtil.dp(context, 20f)
        tvSubtitle.maxWidth = (innerWidth - subtitleReserved).coerceAtLeast(ScreenMetricsUtil.dp(context, 22f))

        if (session.isVideo && !redact && !inCallMode) {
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

        bindAvatar(session, redact, isMini)
        updateActionButtonsUi()

        // 极窄气泡形态：每个会话仅自动展示一次横排毛玻璃小气泡，2.5 秒后自动收起
        if (this.layoutModeB && !redact) {
            if (bubbleDismissedForSessionId != session.sessionId) {
                if (bubbleShownForSessionId != session.sessionId) {
                    bubbleShownForSessionId = session.sessionId
                    showBubbleForModeB(session, redact)
                } else if (bubbleView.visibility == View.VISIBLE) {
                    updateBubbleContentAndStyle(session, redact)
                }
            }
        } else {
            hideBubbleInternal()
        }

        invalidateOutline()
        body.invalidateOutline()
        if (animateShimmer) playLiquidShimmer()
    }

    private fun configureButtonsLayout(isHorizontal: Boolean, isMini: Boolean, inCall: Boolean) {
        actionsContainer.orientation = if (isHorizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL

        val btnSizePx = when {
            isHorizontal && inCall -> ScreenMetricsUtil.dp(context, 38f)
            isHorizontal -> ScreenMetricsUtil.dp(context, 42f)
            isMini && inCall -> ScreenMetricsUtil.dp(context, 38f)
            isMini -> ScreenMetricsUtil.dp(context, 40f)
            inCall -> ScreenMetricsUtil.dp(context, 42f)
            else -> context.resources.getDimensionPixelSize(R.dimen.capsule_button_size)
        }
        val btnPadPx = when {
            btnSizePx <= ScreenMetricsUtil.dp(context, 40f) -> ScreenMetricsUtil.dp(context, 9f)
            btnSizePx <= ScreenMetricsUtil.dp(context, 44f) -> ScreenMetricsUtil.dp(context, 10f)
            else -> ScreenMetricsUtil.dp(context, 13f)
        }
        val gapPx = when {
            isHorizontal -> ScreenMetricsUtil.dp(context, 7f)
            inCall -> ScreenMetricsUtil.dp(context, 7f)
            isMini -> ScreenMetricsUtil.dp(context, 8f)
            else -> context.resources.getDimensionPixelSize(R.dimen.capsule_button_spacing)
        }

        fun applyBtnSize(btn: ImageButton) {
            val lp = btn.layoutParams as LinearLayout.LayoutParams
            lp.width = btnSizePx
            lp.height = btnSizePx
            btn.layoutParams = lp
            btn.setPadding(btnPadPx, btnPadPx, btnPadPx, btnPadPx)
        }

        fun applySpaceSize(space: Space) {
            val lp = space.layoutParams as LinearLayout.LayoutParams
            if (isHorizontal) {
                lp.width = gapPx
                lp.height = 1
            } else {
                lp.width = 1
                lp.height = gapPx
            }
            space.layoutParams = lp
        }

        applyBtnSize(btnPrimary)
        applyBtnSize(btnMute)
        applyBtnSize(btnSecondary)
        applySpaceSize(spacePrimaryToMute)
        applySpaceSize(spaceToSecondary)

        if (inCall) {
            btnMute.visibility = View.VISIBLE
            spacePrimaryToMute.visibility = View.VISIBLE
        } else {
            btnMute.visibility = View.GONE
            spacePrimaryToMute.visibility = View.GONE
        }
    }

    private fun applySwipeTrackAppearance(isVideo: Boolean) {
        val opacityScale = currentAppearance.opacityScale
        val rimScale = maxOf(0.45f, opacityScale)
        val fillAlpha = ((if (darkTheme) 46 else 30) * opacityScale).roundToInt().coerceIn(0, 255)
        val strokeAlpha = ((if (darkTheme) 65 else 45) * rimScale).roundToInt().coerceIn(0, 255)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ScreenMetricsUtil.dp(context, 28f).toFloat()
            setColor(if (darkTheme) Color.argb(fillAlpha, 255, 255, 255) else Color.argb(fillAlpha, 15, 23, 42))
            setStroke(
                ScreenMetricsUtil.dp(context, 1f).coerceAtLeast(1),
                if (darkTheme) Color.argb(strokeAlpha, 255, 255, 255) else Color.argb(strokeAlpha, 15, 23, 42)
            )
        }
        swipeTrackContainer.background = bg
        swipeThumbDeclineVisual = false
        swipeThumb.translationY = 0f
        swipeThumb.scaleX = 1f
        swipeThumb.scaleY = 1f
        swipeThumb.setBackgroundResource(R.drawable.bg_btn_accept)
        swipeThumb.setImageResource(if (isVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
        tvSwipeUpHint.alpha = 0.92f
        tvSwipeDownHint.alpha = 0.92f
    }

    private fun setupVerticalSwipeTrack() {
        var startRawY = 0f
        var crossedThreshold = false

        swipeTrackContainer.setOnTouchListener { _, ev ->
            val maxTravel = ScreenMetricsUtil.dp(context, 46f).toFloat()
            val triggerDist = ScreenMetricsUtil.dp(context, 34f).toFloat()
            val visualSwapDist = ScreenMetricsUtil.dp(context, 14f).toFloat()

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawY = ev.rawY
                    crossedThreshold = false
                    swipeThumbDeclineVisual = false
                    swipeTrackActive = true
                    cancelLongPressTimer()
                    swipeThumb.animate().cancel()
                    swipeThumb.animate().scaleX(1.06f).scaleY(1.06f).setDuration(90L).start()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - startRawY
                    val clampedY = dy.coerceIn(-maxTravel, maxTravel)
                    swipeThumb.translationY = clampedY

                    val downRatio = (clampedY / maxTravel).coerceIn(0f, 1f)
                    val upRatio = (-clampedY / maxTravel).coerceIn(0f, 1f)
                    tvSwipeUpHint.alpha = (0.45f + 0.55f * (1f - downRatio)).coerceIn(0.25f, 1f)
                    tvSwipeDownHint.alpha = (0.45f + 0.55f * (1f - upRatio)).coerceIn(0.25f, 1f)

                    if (clampedY > visualSwapDist && !swipeThumbDeclineVisual) {
                        swipeThumbDeclineVisual = true
                        swipeThumb.setBackgroundResource(R.drawable.bg_btn_decline)
                        swipeThumb.setImageResource(R.drawable.ic_call_end_24)
                    } else if (clampedY < -visualSwapDist && swipeThumbDeclineVisual) {
                        swipeThumbDeclineVisual = false
                        swipeThumb.setBackgroundResource(R.drawable.bg_btn_accept)
                        swipeThumb.setImageResource(if (lastIsVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
                    } else if (abs(clampedY) <= visualSwapDist && swipeThumbDeclineVisual) {
                        swipeThumbDeclineVisual = false
                        swipeThumb.setBackgroundResource(R.drawable.bg_btn_accept)
                        swipeThumb.setImageResource(if (lastIsVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
                    }

                    val nowCrossed = abs(clampedY) >= triggerDist
                    if (nowCrossed && !crossedThreshold) {
                        crossedThreshold = true
                        if (!isInImmunePeriod()) {
                            callbacks.onHapticTick()
                        }
                    } else if (!nowCrossed && crossedThreshold) {
                        crossedThreshold = false
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    swipeTrackActive = false
                    val finalDy = swipeThumb.translationY
                    val isUp = ev.actionMasked == MotionEvent.ACTION_UP
                    resetSwipeThumbSpring()
                    if (isUp && !isInImmunePeriod()) {
                        if (finalDy <= -triggerDist) {
                            callbacks.onPrimaryButtonClick()
                        } else if (finalDy >= triggerDist) {
                            callbacks.onSecondaryButtonClick()
                        }
                    }
                    true
                }

                else -> true
            }
        }
    }

    private fun resetSwipeThumbSpring() {
        swipeThumbDeclineVisual = false
        swipeThumb.animate().cancel()
        swipeThumb.animate()
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(220L)
            .setInterpolator(OvershootInterpolator(1.4f))
            .withEndAction {
                swipeThumb.setBackgroundResource(R.drawable.bg_btn_accept)
                swipeThumb.setImageResource(if (lastIsVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
                tvSwipeUpHint.alpha = 0.92f
                tvSwipeDownHint.alpha = 0.92f
            }
            .start()
    }

    private fun desiredBodyWidthPx(style: CapsuleFormStyle, inCall: Boolean): Int {
        return when (style) {
            CapsuleFormStyle.CLASSIC_BUTTONS,
            CapsuleFormStyle.SWIPE_VERTICAL -> context.resources.getDimensionPixelSize(R.dimen.capsule_width)
            CapsuleFormStyle.BUBBLE_SLIM -> context.resources.getDimensionPixelSize(R.dimen.capsule_b_width)
            CapsuleFormStyle.HORIZONTAL_BAR -> ScreenMetricsUtil.dp(context, if (inCall) 236f else 204f)
            CapsuleFormStyle.MINI_FLOATING -> ScreenMetricsUtil.dp(context, 54f)
        }
    }

    private fun updateBubbleContentAndStyle(session: CapsuleSession, redact: Boolean) {
        bubbleView.text = "${session.displayTitle(redact)}  ·  ${session.displaySubtitle(redact)}"
        bubbleView.setTextColor(if (darkTheme) Color.WHITE else Color.rgb(30, 32, 36))

        val palette = currentAppearance.resolvePalette(darkTheme)
        val opacityScale = currentAppearance.opacityScale
        val rimScale = maxOf(0.45f, opacityScale)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ScreenMetricsUtil.dp(context, 20f).toFloat()
            setColor(scaleColorAlpha(palette.bubbleBgColor, opacityScale))
            setStroke(
                ScreenMetricsUtil.dp(context, 1f).coerceAtLeast(1),
                scaleColorAlpha(palette.bubbleStrokeColor, rimScale)
            )
        }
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
    }

    private fun showBubbleForModeB(session: CapsuleSession, redact: Boolean) {
        bubbleCollapseRunnable?.let { uiHandler.removeCallbacks(it) }
        updateBubbleContentAndStyle(session, redact)

        bubbleView.visibility = View.VISIBLE
        bubbleView.alpha = 0f
        bubbleView.animate().alpha(1f).setDuration(180L).start()

        val sessionId = session.sessionId
        val r = Runnable {
            if (bubbleView.visibility == View.VISIBLE) {
                bubbleDismissedForSessionId = sessionId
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
        bubbleDismissedForSessionId = lastBoundSessionId
        hideBubbleInternal()
    }

    private fun hideBubbleInternal() {
        bubbleCollapseRunnable?.let { uiHandler.removeCallbacks(it) }
        bubbleCollapseRunnable = null
        bubbleView.animate().cancel()
        bubbleView.visibility = View.GONE
        bubbleView.alpha = 1f
    }

    private fun bindAvatar(session: CapsuleSession, redact: Boolean, isMini: Boolean) {
        if (redact && !session.isSimulated) {
            ivAvatar.visibility = View.GONE
            return
        }
        val avatarSizeDp = if (isMini) 18f else 14f
        val lp = ivAvatar.layoutParams as LinearLayout.LayoutParams
        val px = ScreenMetricsUtil.dp(context, avatarSizeDp)
        lp.width = px
        lp.height = px
        lp.marginEnd = if (isMini) 0 else ScreenMetricsUtil.dp(context, 2f)
        ivAvatar.layoutParams = lp

        if (session.avatarBitmap != null) {
            ivAvatar.visibility = View.VISIBLE
            ivAvatar.setImageBitmap(session.avatarBitmap)
        } else if (session.avatarLabel.isNotEmpty()) {
            ivAvatar.visibility = View.VISIBLE
            ivAvatar.setImageBitmap(
                buildInitialAvatar(
                    session.avatarLabel,
                    session.avatarColor,
                    px
                )
            )
        } else {
            ivAvatar.visibility = View.GONE
        }
    }

    private fun updateActionButtonsUi() {
        if (inCallMode) {
            // 通话中三键：免提 + 静音 + 挂断
            btnPrimary.setImageResource(R.drawable.ic_speaker_24)
            btnPrimary.contentDescription = if (speakerOnState) "关闭免提" else "开启免提"
            btnPrimary.setBackgroundResource(
                if (speakerOnState) R.drawable.bg_btn_speaker_on else R.drawable.bg_btn_speaker_off
            )

            btnMute.setImageResource(R.drawable.ic_mic_off_24)
            btnMute.contentDescription = if (micMutedState) "取消静音" else "麦克风静音"
            btnMute.setBackgroundResource(
                if (micMutedState) R.drawable.bg_btn_decline else R.drawable.bg_btn_speaker_off
            )
        } else {
            btnPrimary.setImageResource(if (lastIsVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
            btnPrimary.contentDescription = if (lastIsVideo) "视频接听" else "接听"
            btnPrimary.setBackgroundResource(R.drawable.bg_btn_accept)
        }

        btnSecondary.setImageResource(R.drawable.ic_call_end_24)
        btnSecondary.contentDescription = if (inCallMode) "挂断通话" else "拒接"
        btnSecondary.setBackgroundResource(R.drawable.bg_btn_decline)
    }

    fun setInCallToggleStates(speakerOn: Boolean, micMuted: Boolean) {
        speakerOnState = speakerOn
        micMutedState = micMuted
        updateActionButtonsUi()
    }

    fun setToggleVisualState(on: Boolean) {
        speakerOnState = on
        updateActionButtonsUi()
    }

    fun currentPrimaryMode(): Int = if (inCallMode) 1 else 0

    fun primaryCenterOffsetInView(): Float {
        if (currentFormStyle == CapsuleFormStyle.HORIZONTAL_BAR) {
            val h = if (body.height > 0) body.height else ScreenMetricsUtil.dp(context, 62f)
            return body.top + h / 2f
        }
        if (swipeTrackContainer.visibility == View.VISIBLE) {
            val h = if (swipeTrackContainer.height > 0) swipeTrackContainer.height else ScreenMetricsUtil.dp(context, 146f)
            return body.top + swipeTrackContainer.top + h / 2f
        }
        val h = if (btnPrimary.height > 0) btnPrimary.height else ScreenMetricsUtil.dp(context, 50f)
        return body.top + actionsContainer.top + btnPrimary.top + h / 2f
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
        val existing = glassDrawable
        if (existing != null) {
            existing.updateConfig(currentAppearance, darkTheme, currentSide)
            if (body.background !== existing) {
                body.background = existing
            }
        } else {
            val d = GlassSurfaceDrawable(
                appearance = currentAppearance,
                dark = darkTheme,
                side = currentSide,
                density = context.resources.displayMetrics.density
            )
            d.phase = 0.30f
            glassDrawable = d
            body.background = d
        }
        body.invalidateOutline()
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
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = s * 0.045f
        paint.color = Color.argb(120, 255, 255, 255)
        canvas.drawCircle(s / 2f, s / 2f, s / 2f - paint.strokeWidth / 2f, paint)
        return bmp
    }

    private fun resetButtonVisual(btn: ImageButton) {
        btn.animate().cancel()
        btn.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(110L)
            .start()
    }

    private fun setupActionButton(btn: ImageButton, onClick: () -> Unit) {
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
                        onClick()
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

    private fun isTouchInsideSwipeTrack(rawX: Float, rawY: Float): Boolean {
        if (swipeTrackContainer.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        swipeTrackContainer.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + swipeTrackContainer.width &&
            rawY >= loc[1] && rawY <= loc[1] + swipeTrackContainer.height
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!isTouchInsideInteractiveContent(ev.rawX, ev.rawY)) {
                pressLockHeld = false
                return false
            }
            pressLockHeld = true
            callbacks.onTouchLockChanged(true)
            if (currentMode == CapsuleMaterialMode.LIQUID) playLiquidShimmer()
        } else if (!pressLockHeld) {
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
            swipeTrackActive = false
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
                if (!isTouchInsideSwipeTrack(ev.rawX, ev.rawY)) {
                    uiHandler.postDelayed(longPressRunnable, 350L)
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                val outwardDx = if (currentSide.isLeft) -dx else dx

                val inSwipeTrack = swipeTrackActive || isTouchInsideSwipeTrack(downRawX, downRawY)
                val outwardThresholdPx = ScreenMetricsUtil.dp(context, if (inSwipeTrack) 24f else 10f)
                val outwardSlope = if (inSwipeTrack) 1.4f else 1.15f
                if (outwardDx > outwardThresholdPx && outwardDx > abs(dy) * outwardSlope) {
                    cancelLongPressTimer()
                    if (swipeTrackActive) {
                        swipeTrackActive = false
                        resetSwipeThumbSpring()
                    }
                    touchMode = TouchMode.SWIPE_OUT
                    callbacks.onHapticTick()
                    return true
                }
                // 在纵向滑轨区上滑/下滑用于接听/拒接，绝不劫持为 DRAG_Y
                if (!swipeTrackActive && !isTouchInsideSwipeTrack(downRawX, downRawY) &&
                    abs(dy) > ScreenMetricsUtil.dp(context, 16f) && abs(dy) > abs(dx) * 1.4f
                ) {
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
        btnMute.animate().cancel()
        btnSecondary.animate().cancel()
        swipeThumb.animate().cancel()
        super.onDetachedFromWindow()
    }
}
