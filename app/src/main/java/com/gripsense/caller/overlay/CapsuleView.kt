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

    // 新增形态专用视图（程序化创建，避免改动既有 view_capsule_a 绑定）
    private val ribbonView: RibbonStripView
    private val waveBars: WaveBarsView
    private val cardActionRow: LinearLayout
    private val cardAcceptBtn: TextView
    private val cardDeclineBtn: TextView

    private var uiScale: Float = 1f
    private var effectiveForm: CapsuleFormStyle = CapsuleFormStyle.CLASSIC_BUTTONS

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
        clipChildren = false
        clipToPadding = false
        val bodyWidth = ScreenMetricsUtil.dp(context, 74f)
        body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val hPad = ScreenMetricsUtil.dp(context, 4f)
            val vPad = context.resources.getDimensionPixelSize(R.dimen.capsule_top_bottom_pad)
            setPadding(hPad, vPad, hPad, vPad)
            elevation = 0f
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

        // 声波律动条：插在分隔线之后、按键区之前
        waveBars = WaveBarsView(context)
        waveBars.visibility = View.GONE
        waveBars.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val waveLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            ScreenMetricsUtil.dp(context, 26f)
        )
        body.addView(waveBars, body.indexOfChild(dividerView) + 1, waveLp)

        // 双段侧条：独占整个主体
        ribbonView = RibbonStripView(context)
        ribbonView.visibility = View.GONE
        ribbonView.contentDescription = "接听或拒接来电（上半段接听，下半段拒接）"
        val ribbonLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            ScreenMetricsUtil.dp(context, 196f)
        )
        body.addView(ribbonView, ribbonLp)

        // 来电名片底部两枚药丸动作键
        cardActionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        cardAcceptBtn = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            isClickable = true
            isFocusable = true
        }
        cardDeclineBtn = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            isClickable = true
            isFocusable = true
        }
        cardActionRow.addView(cardAcceptBtn, LinearLayout.LayoutParams(0, ScreenMetricsUtil.dp(context, 40f), 1f))
        cardActionRow.addView(cardDeclineBtn, LinearLayout.LayoutParams(0, ScreenMetricsUtil.dp(context, 40f), 1f).apply {
            marginStart = ScreenMetricsUtil.dp(context, 8f)
        })
        body.addView(cardActionRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        cardAcceptBtn.setOnClickListener {
            if (!isInImmunePeriod()) callbacks.onPrimaryButtonClick()
        }
        cardDeclineBtn.setOnClickListener {
            if (!isInImmunePeriod()) callbacks.onSecondaryButtonClick()
        }

        tvTitle.fontFeatureSettings = "tnum"
        tvSubtitle.fontFeatureSettings = "tnum"

        // 主体投影：elevation 阴影依赖 body 自己的圆角 outline（玻璃 Drawable 的 outline.alpha=0，不能直接复用）
        body.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val w = body.width.coerceAtLeast(1)
                val h = body.height.coerceAtLeast(1)
                val r = outlineRadiusPx(h)
                outline.setRoundRect(0, 0, w, h, r)
            }
        }

        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val w = body.width.coerceAtLeast(1)
                val h = body.height.coerceAtLeast(1)
                val r = outlineRadiusPx(h)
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

        // 双段侧条仅来电态展示；接通后回落为经典三键，保证免提 / 静音 / 挂断可用
        val form = if (formStyle == CapsuleFormStyle.RIBBON && newInCall) CapsuleFormStyle.CLASSIC_BUTTONS else formStyle
        effectiveForm = form
        // 渲染用外观：侧条接通回落经典后，玻璃内圆角等派生值同步按经典形态计算
        currentAppearance = if (form == formStyle) appearance else appearance.copy(formStyle = form)
        uiScale = appearance.sizePreset.scale
        val isHorizontal = form == CapsuleFormStyle.HORIZONTAL_BAR
        val isMini = form == CapsuleFormStyle.MINI_FLOATING
        val isPuck = form == CapsuleFormStyle.PUCK
        val isRibbon = form == CapsuleFormStyle.RIBBON
        val isCard = form == CapsuleFormStyle.CARD
        val isWave = form == CapsuleFormStyle.WAVE
        val useSwipeTrack = form == CapsuleFormStyle.SWIPE_VERTICAL && !newInCall

        // 1. 主体尺寸、方向与贴边对齐
        val bodyWidth = desiredBodyWidthPx(form, inCallMode)
        body.orientation = if (isHorizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        body.gravity = when {
            isHorizontal -> Gravity.CENTER_VERTICAL
            isPuck -> Gravity.CENTER
            else -> Gravity.CENTER_HORIZONTAL
        }
        when {
            isHorizontal -> body.setPadding(sdp(10f), sdp(8f), sdp(10f), sdp(8f))
            isRibbon -> body.setPadding(0, 0, 0, 0)
            isCard -> body.setPadding(sdp(13f), sdp(13f), sdp(13f), sdp(14f))
            isPuck -> body.setPadding(sdp(10f), sdp(12f), sdp(10f), sdp(12f))
            isWave -> body.setPadding(sdp(8f), sdp(11f), sdp(8f), sdp(12f))
            isMini -> body.setPadding(sdp(3f), sdp(8f), sdp(3f), sdp(8f))
            else -> body.setPadding(
                sdp(4f),
                sdimen(R.dimen.capsule_top_bottom_pad),
                sdp(4f),
                sdimen(R.dimen.capsule_top_bottom_pad)
            )
        }

        val bodyLp = body.layoutParams as LayoutParams
        bodyLp.width = bodyWidth
        val shadowInset = CapsuleMetrics.shadowInsetPx(context, appearance.shadowStyle)
        bodyLp.topMargin = shadowInset
        bodyLp.bottomMargin = shadowInset
        bodyLp.height = when {
            isPuck -> sdp(132f)
            isRibbon -> sdp(196f)
            else -> LayoutParams.WRAP_CONTENT
        }
        bodyLp.gravity = (if (currentSide.isLeft) Gravity.LEFT else Gravity.RIGHT) or Gravity.TOP
        body.layoutParams = bodyLp

        // 侧条与声波条的高度同样跟随尺寸档位缩放
        (ribbonView.layoutParams as LinearLayout.LayoutParams).let { lp ->
            lp.height = sdp(196f)
            ribbonView.layoutParams = lp
        }
        (waveBars.layoutParams as LinearLayout.LayoutParams).let { lp ->
            lp.height = sdp(26f)
            lp.bottomMargin = sdp(8f)
            waveBars.layoutParams = lp
        }

        // 2. 头部信息区与分隔线适配各形态
        val headerLp = infoHeader.layoutParams as LinearLayout.LayoutParams
        val dividerLp = dividerView.layoutParams as LinearLayout.LayoutParams
        val titleRow = infoHeader.getChildAt(0) as? LinearLayout
        infoHeader.gravity = Gravity.CENTER
        titleRow?.gravity = Gravity.CENTER
        headerLp.bottomMargin = 0
        when {
            isHorizontal -> {
                infoHeader.visibility = View.VISIBLE
                headerLp.width = sdp(if (inCallMode) 68f else 76f)
                headerLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.VISIBLE
                subtitleRow.visibility = View.VISIBLE

                dividerLp.width = sdp(1f).coerceAtLeast(1)
                dividerLp.height = sdp(30f)
                dividerLp.setMargins(sdp(6f), 0, sdp(8f), 0)
                dividerView.layoutParams = dividerLp
                dividerView.visibility = View.VISIBLE
            }

            isMini -> {
                infoHeader.visibility = View.VISIBLE
                headerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                headerLp.height = sdp(22f)
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.GONE
                subtitleRow.visibility = View.GONE

                dividerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                dividerLp.height = sdimen(R.dimen.capsule_divider_height)
                dividerLp.setMargins(sdp(8f), sdp(4f), sdp(8f), sdp(6f))
                dividerView.layoutParams = dividerLp
                dividerView.visibility = View.VISIBLE
            }

            isRibbon -> {
                infoHeader.visibility = View.GONE
                dividerView.visibility = View.GONE
            }

            isPuck -> {
                infoHeader.visibility = View.VISIBLE
                headerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                headerLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                headerLp.bottomMargin = sdp(5f)
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.VISIBLE
                subtitleRow.visibility = View.VISIBLE
                dividerView.visibility = View.GONE
            }

            isCard -> {
                infoHeader.visibility = View.VISIBLE
                infoHeader.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                titleRow?.gravity = Gravity.CENTER_VERTICAL or Gravity.START
                headerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                headerLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                headerLp.bottomMargin = sdp(12f)
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.VISIBLE
                subtitleRow.visibility = View.VISIBLE
                dividerView.visibility = View.GONE
            }

            isWave -> {
                infoHeader.visibility = View.VISIBLE
                headerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                headerLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                headerLp.bottomMargin = sdp(8f)
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.VISIBLE
                subtitleRow.visibility = View.GONE
                dividerView.visibility = View.GONE
            }

            else -> {
                infoHeader.visibility = View.VISIBLE
                headerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                headerLp.height = sdimen(R.dimen.capsule_header_height)
                infoHeader.layoutParams = headerLp
                tvTitle.visibility = View.VISIBLE
                subtitleRow.visibility = View.VISIBLE

                dividerLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                dividerLp.height = sdimen(R.dimen.capsule_divider_height)
                dividerLp.setMargins(
                    sdp(8f),
                    sdimen(R.dimen.capsule_gap_top),
                    sdp(8f),
                    sdimen(R.dimen.capsule_gap_bottom)
                )
                dividerView.layoutParams = dividerLp
                dividerView.visibility = View.VISIBLE
            }
        }

        // 3. 按键区 / 纵向滑轨 / 双段侧条 / 来电名片药丸动作键 / 声波律动条
        ribbonView.visibility = if (isRibbon) View.VISIBLE else View.GONE
        ribbonView.onAcceptTap = if (isRibbon) ({ if (!isInImmunePeriod()) callbacks.onPrimaryButtonClick() }) else null
        ribbonView.onDeclineTap = if (isRibbon) ({ if (!isInImmunePeriod()) callbacks.onSecondaryButtonClick() }) else null
        if (isRibbon) {
            ribbonView.sideLeft = session.side.isLeft
            ribbonView.cornerStyle = appearance.cornerStyle
            ribbonView.edgeStyle = appearance.edgeStyle
        }
        waveBars.visibility = if (isWave) View.VISIBLE else View.GONE
        cardActionRow.visibility = if (isCard && !newInCall) View.VISIBLE else View.GONE
        if (useSwipeTrack) {
            actionsContainer.visibility = View.GONE
            swipeTrackContainer.visibility = View.VISIBLE
            applySwipeTrackAppearance(session.isVideo)
        } else if (isRibbon || (isCard && !newInCall)) {
            swipeTrackContainer.visibility = View.GONE
            actionsContainer.visibility = View.GONE
        } else {
            swipeTrackContainer.visibility = View.GONE
            actionsContainer.visibility = View.VISIBLE
            configureButtonsLayout(
                form = form,
                inCall = inCallMode || form == CapsuleFormStyle.TRIO
            )
        }

        applyCardPillsUi(isCard && !newInCall)
        applyGlassBackground()
        applyBodyModifiers()
        applyTypographyColors()

        val shownTitle = session.displayTitle(redact)
        val shownSubtitle = session.displaySubtitle(redact)

        val avatarDp = when {
            isCard -> 38f
            isWave -> 24f
            isMini -> 18f
            else -> 14f
        }
        val innerWidth = when {
            isHorizontal -> sdp(if (inCallMode) 64f else 72f)
            isCard -> (bodyWidth - sdp(26f) - sdp(48f)).coerceAtLeast(sdp(80f))
            isPuck -> (bodyWidth - sdp(20f)).coerceAtLeast(sdp(60f))
            isWave -> (bodyWidth - sdp(16f)).coerceAtLeast(sdp(40f))
            isRibbon -> sdp(28f)
            else -> (bodyWidth - sdp(8f)).coerceAtLeast(sdp(40f))
        }
        val avatarReserved = when {
            isHorizontal -> sdp(16f)
            isPuck || isCard -> 0
            else -> sdp(avatarDp) + sdp(2f)
        }
        tvTitle.maxWidth = (innerWidth - avatarReserved).coerceAtLeast(sdp(22f))
        tvTitle.textSize = when {
            isCard -> 15f
            isPuck -> 12.5f
            isWave -> 12f
            isHorizontal || isMini -> 11.5f
            session.isSimulated || !redact -> session.titleSp
            else -> 11.5f
        }
        tvSubtitle.textSize = when {
            isCard -> 11.5f
            isPuck -> 10f
            isHorizontal -> 10f
            isMini -> 9f
            else -> 9.5f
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
        if (ivSourceIcon.visibility == View.VISIBLE) subtitleReserved += sdp(12f)
        if (tvCloneBadge.visibility == View.VISIBLE) subtitleReserved += sdp(20f)
        tvSubtitle.maxWidth = (innerWidth - subtitleReserved).coerceAtLeast(sdp(22f))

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

        bindAvatar(session, redact, avatarDp)
        updateActionButtonsUi()
        // 「显示来电信息」关闭：只隐藏文字与分隔线，头像与按键始终保留（名片保留头像并居中，对齐原型 no-head 规则）
        if (!appearance.showHead) {
            tvTitle.visibility = View.GONE
            subtitleRow.visibility = View.GONE
            tvCloneBadge.visibility = View.GONE
            ivSourceIcon.visibility = View.GONE
            dividerView.visibility = View.GONE
            if (isCard) {
                infoHeader.gravity = Gravity.CENTER
                titleRow?.gravity = Gravity.CENTER
            }
        }

        // 极窄气泡形态：每个会话仅自动展示一次横排毛玻璃小气泡，2.5 秒后自动收起
        if (this.layoutModeB && appearance.showHead && !redact) {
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

    private fun configureButtonsLayout(form: CapsuleFormStyle, inCall: Boolean) {
        val isHorizontalForm = form == CapsuleFormStyle.HORIZONTAL_BAR
        val isMini = form == CapsuleFormStyle.MINI_FLOATING
        val isPuck = form == CapsuleFormStyle.PUCK
        val isCard = form == CapsuleFormStyle.CARD
        val isWave = form == CapsuleFormStyle.WAVE
        val waveInCallVertical = isWave && inCall
        val horizontal = (isHorizontalForm || isPuck || isCard || isWave) && !waveInCallVertical
        actionsContainer.orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        actionsContainer.gravity = Gravity.CENTER

        val primaryPx: Int
        val mutePx: Int
        val secondaryPx: Int
        when {
            isPuck && !inCall -> {
                primaryPx = sdp(54f); mutePx = sdp(42f); secondaryPx = sdp(42f)
            }
            isPuck || isWave -> {
                primaryPx = sdp(34f); mutePx = sdp(34f); secondaryPx = sdp(34f)
            }
            isCard -> {
                primaryPx = sdp(42f); mutePx = sdp(42f); secondaryPx = sdp(42f)
            }
            isHorizontalForm && inCall -> {
                primaryPx = sdp(38f); mutePx = sdp(38f); secondaryPx = sdp(38f)
            }
            isHorizontalForm -> {
                primaryPx = sdp(42f); mutePx = sdp(42f); secondaryPx = sdp(42f)
            }
            isMini && inCall -> {
                primaryPx = sdp(38f); mutePx = sdp(38f); secondaryPx = sdp(38f)
            }
            isMini -> {
                primaryPx = sdp(40f); mutePx = sdp(40f); secondaryPx = sdp(40f)
            }
            inCall -> {
                primaryPx = sdp(42f); mutePx = sdp(42f); secondaryPx = sdp(42f)
            }
            else -> {
                primaryPx = sdimen(R.dimen.capsule_button_size)
                mutePx = sdimen(R.dimen.capsule_button_size)
                secondaryPx = sdimen(R.dimen.capsule_button_size)
            }
        }
        fun padFor(px: Int): Int = when {
            px <= sdp(40f) -> sdp(9f)
            px <= sdp(44f) -> sdp(10f)
            else -> sdp(13f)
        }
        val gapPx = when {
            isPuck && !inCall -> sdp(10f)
            isPuck -> sdp(5f) // 134 - 2×10 内边距 - 3×34 按键，留出像素舍入余量
            isCard -> sdp(8f)
            isWave -> sdp(6f)
            horizontal -> sdp(7f)
            inCall -> sdp(7f)
            isMini -> sdp(8f)
            else -> sdimen(R.dimen.capsule_button_spacing)
        }

        fun applyBtnSize(btn: ImageButton, sizePx: Int) {
            val lp = btn.layoutParams as LinearLayout.LayoutParams
            lp.width = sizePx
            lp.height = sizePx
            btn.layoutParams = lp
            val pad = padFor(sizePx)
            btn.setPadding(pad, pad, pad, pad)
        }

        fun applySpaceSize(space: Space) {
            val lp = space.layoutParams as LinearLayout.LayoutParams
            if (horizontal) {
                lp.width = gapPx
                lp.height = 1
            } else {
                lp.width = 1
                lp.height = gapPx
            }
            space.layoutParams = lp
        }

        applyBtnSize(btnPrimary, primaryPx)
        applyBtnSize(btnMute, mutePx)
        applyBtnSize(btnSecondary, secondaryPx)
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
        swipeThumb.setBackgroundResource(acceptBgRes())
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
                        swipeThumb.setBackgroundResource(declineBgRes())
                        swipeThumb.setImageResource(R.drawable.ic_call_end_24)
                    } else if (clampedY < -visualSwapDist && swipeThumbDeclineVisual) {
                        swipeThumbDeclineVisual = false
                        swipeThumb.setBackgroundResource(acceptBgRes())
                        swipeThumb.setImageResource(if (lastIsVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
                    } else if (abs(clampedY) <= visualSwapDist && swipeThumbDeclineVisual) {
                        swipeThumbDeclineVisual = false
                        swipeThumb.setBackgroundResource(acceptBgRes())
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
                swipeThumb.setBackgroundResource(acceptBgRes())
                swipeThumb.setImageResource(if (lastIsVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
                tvSwipeUpHint.alpha = 0.92f
                tvSwipeDownHint.alpha = 0.92f
            }
            .start()
    }

    private fun desiredBodyWidthPx(style: CapsuleFormStyle, inCall: Boolean): Int {
        return CapsuleMetrics.bodyWidthPx(
            context = context,
            form = style,
            size = currentAppearance.sizePreset,
            inCall = inCall
        )
    }

    /** 按当前尺寸档位缩放的 dp。 */
    private fun sdp(v: Float): Int = ScreenMetricsUtil.dp(context, v * uiScale)

    /** 按当前尺寸档位缩放的 dimen。 */
    private fun sdimen(resId: Int): Int = (context.resources.getDimensionPixelSize(resId) * uiScale).toInt().coerceAtLeast(1)

    /** 当前形态下主体外侧圆角半径（px），用于窗口模糊 outline 与投影 outline。 */
    private fun outlineRadiusPx(h: Int): Float {
        val form = effectiveForm
        return when (currentAppearance.cornerStyle) {
            CapsuleCornerStyle.ROUND,
            CapsuleCornerStyle.SQUARE,
            CapsuleCornerStyle.SOFT -> minOf(
                ScreenMetricsUtil.dp(context, currentAppearance.cornerStyle.fixedDp).toFloat(),
                h / 2f
            )
            CapsuleCornerStyle.PILL -> h / 2f
            CapsuleCornerStyle.EDGE -> minOf(
                ScreenMetricsUtil.dp(context, CapsuleMetrics.formInnerRadiusDp(form)).toFloat(),
                h / 2f
            )
        }
    }

    private fun acceptBgRes(): Int = when (currentAppearance.buttonStyle) {
        CapsuleButtonStyle.FILL -> R.drawable.bg_btn_accept
        CapsuleButtonStyle.OUTLINE -> R.drawable.bg_btn_accept_outline
        CapsuleButtonStyle.SOFT -> R.drawable.bg_btn_accept_soft
    }

    private fun declineBgRes(): Int = when (currentAppearance.buttonStyle) {
        CapsuleButtonStyle.FILL -> R.drawable.bg_btn_decline
        CapsuleButtonStyle.OUTLINE -> R.drawable.bg_btn_decline_outline
        CapsuleButtonStyle.SOFT -> R.drawable.bg_btn_decline_soft
    }

    /** 主体投影：随「投影」偏好切换关闭 / 标准 / 强；轮廓与圆角同步失效重算。 */
    private fun applyBodyModifiers() {
        val a = currentAppearance
        val elevationPx = ScreenMetricsUtil.dp(context, a.shadowStyle.elevationDp).toFloat()
        body.elevation = elevationPx
        body.invalidateOutline()
    }

    /** 来电名片底部两枚药丸动作键：图标 + 文案，随按键样式切换填充。 */
    private fun applyCardPillsUi(showCardActions: Boolean) {
        if (!showCardActions) return
        val density = context.resources.displayMetrics.density
        val radius = sdp(20f).toFloat()
        val acceptStyle = currentAppearance.buttonStyle
        val accentIconRes = if (lastIsVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24
        val iconSize = sdp(15f)
        fun icon(resId: Int): android.graphics.drawable.Drawable? {
            val d = context.getDrawable(resId)?.mutate()
            d?.setBounds(0, 0, iconSize, iconSize)
            return d
        }

        cardAcceptBtn.text = if (lastIsVideo) "视频接听" else "接听"
        cardAcceptBtn.setCompoundDrawables(icon(accentIconRes), null, null, null)
        cardAcceptBtn.compoundDrawablePadding = sdp(5f)
        cardDeclineBtn.text = if (inCallMode) "挂断通话" else "挂断"
        cardDeclineBtn.setCompoundDrawables(icon(R.drawable.ic_call_end_24), null, null, null)
        cardDeclineBtn.compoundDrawablePadding = sdp(5f)

        fun pill(accept: Boolean): GradientDrawable {
            val d = GradientDrawable()
            d.shape = GradientDrawable.RECTANGLE
            d.cornerRadius = radius
            when (acceptStyle) {
                CapsuleButtonStyle.FILL -> {
                    d.colors = intArrayOf(
                        Color.parseColor(if (accept) "#FF21853F" else "#FFC93A31"),
                        Color.parseColor(if (accept) "#FF1A7D3B" else "#FFB8322A")
                    )
                    d.orientation = GradientDrawable.Orientation.TOP_BOTTOM
                    d.setStroke(1, Color.parseColor("#28FFFFFF"))
                }
                CapsuleButtonStyle.OUTLINE -> {
                    d.setColor(Color.parseColor("#9E080A10"))
                    d.setStroke(sdp(1.5f).coerceAtLeast(1), Color.parseColor(if (accept) "#FF5EDB84" else "#FFFFB3AC"))
                }
                CapsuleButtonStyle.SOFT -> {
                    d.setColor(Color.parseColor(if (accept) "#C0224F33" else "#C04A2420"))
                    d.setStroke((0.5f * density).toInt().coerceAtLeast(1), Color.parseColor("#70FFFFFF"))
                }
            }
            return d
        }
        cardAcceptBtn.background = pill(true)
        cardDeclineBtn.background = pill(false)
        cardAcceptBtn.setTextColor(
            Color.parseColor(
                when (acceptStyle) {
                    CapsuleButtonStyle.FILL -> "#FFFFFFFF"
                    CapsuleButtonStyle.OUTLINE -> "#FF8CF0A6"
                    CapsuleButtonStyle.SOFT -> "#FFE3FFEA"
                }
            )
        )
        cardDeclineBtn.setTextColor(
            Color.parseColor(
                when (acceptStyle) {
                    CapsuleButtonStyle.FILL -> "#FFFFFFFF"
                    CapsuleButtonStyle.OUTLINE -> "#FFFFB3AC"
                    CapsuleButtonStyle.SOFT -> "#FFFFE6E3"
                }
            )
        )
        cardAcceptBtn.textSize = 14f
        cardDeclineBtn.textSize = 14f
        val lp = cardActionRow.layoutParams as LinearLayout.LayoutParams
        lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
        cardActionRow.layoutParams = lp
        for (btn in listOf(cardAcceptBtn, cardDeclineBtn)) {
            val blp = btn.layoutParams as LinearLayout.LayoutParams
            blp.height = sdp(40f)
            btn.layoutParams = blp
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

    private fun bindAvatar(session: CapsuleSession, redact: Boolean, avatarSizeDp: Float) {
        // 贴边圆盘不展示头像（设计稿：头像无名，只留姓名与按键）
        if (effectiveForm == CapsuleFormStyle.PUCK) {
            ivAvatar.visibility = View.GONE
            return
        }
        if (redact && !session.isSimulated) {
            ivAvatar.visibility = View.GONE
            return
        }
        val lp = ivAvatar.layoutParams as LinearLayout.LayoutParams
        val px = sdp(avatarSizeDp)
        lp.width = px
        lp.height = px
        lp.marginEnd = when {
            effectiveForm == CapsuleFormStyle.CARD -> sdp(10f)
            avatarSizeDp <= 18f -> 0
            else -> sdp(2f)
        }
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
                if (micMutedState) R.drawable.bg_btn_mute_on else R.drawable.bg_btn_speaker_off
            )
        } else {
            btnPrimary.setImageResource(if (lastIsVideo) R.drawable.ic_videocam_24 else R.drawable.ic_call_24)
            btnPrimary.contentDescription = if (lastIsVideo) "视频接听" else "接听"
            btnPrimary.setBackgroundResource(R.drawable.bg_btn_accept)
            // 三键纵排：来电时第三键就是「免提」，接通后自动变为静音键
            if (currentFormStyle == CapsuleFormStyle.TRIO) {
                btnMute.setImageResource(R.drawable.ic_speaker_24)
                btnMute.contentDescription = "免提"
                btnMute.setBackgroundResource(R.drawable.bg_btn_speaker_off)
            }
        }

        btnSecondary.setImageResource(R.drawable.ic_call_end_24)
        btnSecondary.contentDescription = if (inCallMode) "挂断通话" else "拒接"
        btnSecondary.setBackgroundResource(R.drawable.bg_btn_decline)
        applyButtonStyle()
    }

    /** 按键填充方式：描边 / 柔和统一用深色衬底，任意皮肤上图标都 ≥3:1 */
    private fun applyButtonStyle() {
        val acceptRes: Int
        val declineRes: Int
        when (currentAppearance.buttonStyle) {
            CapsuleButtonStyle.FILL -> return
            CapsuleButtonStyle.OUTLINE -> {
                acceptRes = R.drawable.bg_btn_accept_outline
                declineRes = R.drawable.bg_btn_decline_outline
            }
            CapsuleButtonStyle.SOFT -> {
                acceptRes = R.drawable.bg_btn_accept_soft
                declineRes = R.drawable.bg_btn_decline_soft
            }
        }
        if (!inCallMode) btnPrimary.setBackgroundResource(acceptRes)
        btnSecondary.setBackgroundResource(declineRes)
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
        // 双段侧条 / 来电名片（来电态）的主体即整块可点区域，不经过 actionsContainer，按主体中心定位
        if (effectiveForm == CapsuleFormStyle.RIBBON ||
            (effectiveForm == CapsuleFormStyle.CARD && !inCallMode)
        ) {
            val h = if (body.height > 0) body.height else ScreenMetricsUtil.dp(context, 120f)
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
        val ribbonMode = effectiveForm == CapsuleFormStyle.RIBBON
        if (ribbonMode) {
            // 双段侧条本身即色块，不叠玻璃材质、不吃皮肤；只保留投影与圆角/高光设置
            body.background = null
        } else {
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
        }
        body.invalidateOutline()
        body.requestLayout()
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
