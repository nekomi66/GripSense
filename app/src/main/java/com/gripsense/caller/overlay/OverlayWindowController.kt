package com.gripsense.caller.overlay

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.gripsense.caller.App
import com.gripsense.caller.R
import com.gripsense.caller.data.PrefsRepository
import com.gripsense.caller.statemachine.CapsuleSession
import com.gripsense.caller.statemachine.HandSide
import com.gripsense.caller.util.BlurMonitor
import com.gripsense.caller.util.BlurSupport
import com.gripsense.caller.util.ScreenMetricsUtil
import kotlin.math.roundToInt

/**
 * 主进程悬浮窗控制器（由 CallRuntime 单例持有，脱离特定 Service 实例复用，避免双 WindowManager 状态分裂）。
 */
@Suppress("RtlHardcoded")
class OverlayWindowController(private val context: Context) {

    interface HostCallbacks {
        fun onPrimaryAction(session: CapsuleSession)
        fun onMuteAction(session: CapsuleSession)
        fun onSecondaryAction(session: CapsuleSession)
        fun onOutsideSwipeSilence(session: CapsuleSession)
        fun onEdgeHandleRestoreClicked()
        fun onDragYLearned(side: HandSide, ratio: Float)
        fun onPressLockChanged(locked: Boolean)
        fun isBluetoothMicMutePreferred(): Boolean
    }

    var hostCallbacks: HostCallbacks? = null
    var redactForDisplay: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                refreshVisualOptions()
            }
        }

    private val appContext: Context = context.applicationContext ?: context
    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val prefs = PrefsRepository(context)
    private val animator = CapsuleAnimator()

    private var capsuleView: CapsuleView? = null
    private var windowGen = 0
    private var switchGen = 0
    private var dismissing = false

    fun displayedSessionId(): String? =
        if (!dismissing && capsuleView?.parent != null) currentSession?.sessionId else null

    fun isDismissing(): Boolean = dismissing
    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentSession: CapsuleSession? = null
    private var activeSide: HandSide = prefs.defaultSide
    private var pendingSide: HandSide? = null
    private var currentTargetRatio: Float = 0.62f
    private var currentYSourceTag: String = "历史热区"
    private var pressLocked: Boolean = false
    private var pressLockedSinceMs: Long = 0L

    private var handleView: View? = null
    private var handleLp: WindowManager.LayoutParams? = null

    private val blurMonitor = BlurMonitor(context) {
        refreshVisualOptions()
    }

    private var componentCallbacksRegistered = false
    private val componentCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            refreshConfiguration()
        }

        override fun onLowMemory() = Unit
    }

    init {
        blurMonitor.start()
        try {
            appContext.registerComponentCallbacks(componentCallbacks)
            componentCallbacksRegistered = true
        } catch (_: Throwable) {
            componentCallbacksRegistered = false
        }
    }

    private val viewCallbacks = object : CapsuleView.Callbacks {
        override fun onPrimaryButtonClick() {
            val s = currentSession ?: return
            hostCallbacks?.onPrimaryAction(s)
        }

        override fun onMuteButtonClick() {
            val s = currentSession ?: return
            hostCallbacks?.onMuteAction(s)
        }

        override fun onSecondaryButtonClick() {
            val s = currentSession ?: return
            hostCallbacks?.onSecondaryAction(s)
        }

        override fun onOutsideSwipeTriggered() {
            val s = currentSession
            if (s != null) {
                hostCallbacks?.onOutsideSwipeSilence(s)
            } else {
                dismissAnimated(null, null)
            }
        }

        override fun onOutsideSwipeCancelled() {
            if (dismissing) return
            if (pendingSide != null) {
                switchGen++
                pendingSide = null
                currentSession = currentSession?.copy(side = activeSide)
            }
            capsuleView?.let { animator.flingBack(it) }
        }

        override fun onDragVerticalBy(deltaYPx: Float) {
            val lp = layoutParams ?: return
            val view = capsuleView ?: return
            val centerY = lp.y + view.primaryCenterOffsetInView()
            val screenH = ScreenMetricsUtil.screenSize(context).y.toFloat()
            val newRatio = ((centerY + deltaYPx - positionOffsetPx()) / screenH).coerceIn(0.30f, 0.80f)
            applyTargetRatio(newRatio)
        }

        override fun onDragFinished() {
            hostCallbacks?.onDragYLearned(activeSide, currentTargetRatio)
        }

        override fun onTouchLockChanged(locked: Boolean) {
            pressLocked = locked
            pressLockedSinceMs = if (locked) SystemClock.elapsedRealtime() else 0L
            hostCallbacks?.onPressLockChanged(locked)
        }

        override fun onHapticTick() {
            com.gripsense.caller.util.HapticUtil.touchTick(context)
        }

        override fun onBubbleAutoCollapsed() {
            shrinkWindowToCapsuleWidth()
        }
    }

    fun isShowing(): Boolean {
        val v = capsuleView
        return v != null && v.parent != null && !dismissing
    }

    fun isPressLocked(): Boolean {
        // 超时兜底：若因系统通知栏拦截手势等原因漏收 UP/CANCEL 导致锁定超过 3.5s，自动释放，绝不永久冻结换边
        if (pressLocked && pressLockedSinceMs > 0L && SystemClock.elapsedRealtime() - pressLockedSinceMs > 3500L) {
            pressLocked = false
            pressLockedSinceMs = 0L
            // 必须同步通知宿主（v9）：旧版只清自己的锁，CallRuntime 的锁永久为 true，自动换边被永久冻结
            hostCallbacks?.onPressLockChanged(false)
        }
        return pressLocked
    }

    fun currentDisplayedSession(): CapsuleSession? = currentSession

    fun currentSide(): HandSide = activeSide

    fun currentTargetYRatio(): Float = currentTargetRatio

    fun currentYSourceTag(): String = currentYSourceTag

    fun isCrossWindowBlurEnabledNow(): Boolean = blurMonitor.isCrossWindowBlurEnabled

    private fun isBlurActive(): Boolean {
        return BlurSupport.isApiSupported() && blurMonitor.isCrossWindowBlurEnabled && prefs.capsuleBlurRadiusDp > 0
    }

    private fun edgeInsetPx(): Int = ScreenMetricsUtil.dp(context, prefs.edgeSafeInsetDp.toFloat())

    private fun gravityForSide(side: HandSide): Int {
        return Gravity.TOP or (if (side.isLeft) Gravity.LEFT else Gravity.RIGHT)
    }

    private fun currentAppearance(): CapsuleAppearance = prefs.readCapsuleAppearance(isBlurActive())

    /** 主体宽度（含尺寸档位缩放），与 CapsuleView 共用 CapsuleMetrics，两侧绝不分叉。 */
    private fun bodyWidthPx(inCall: Boolean = currentSession?.isSecondaryInCall == true): Int {
        val a = currentAppearance()
        return CapsuleMetrics.bodyWidthPx(context, a.formStyle, a.sizePreset, inCall)
    }

    /** 主体 + 投影预留：窗口比主体多出的内侧空间，避免 elevation 阴影被窗口边界裁切。 */
    private fun bodyWindowWidthPx(inCall: Boolean = currentSession?.isSecondaryInCall == true): Int {
        val a = currentAppearance()
        return bodyWidthPx(inCall) + CapsuleMetrics.shadowInsetPx(context, a.shadowStyle)
    }

    private fun windowTotalWidthPx(inCall: Boolean = currentSession?.isSecondaryInCall == true): Int {
        val a = currentAppearance()
        val shadowInset = CapsuleMetrics.shadowInsetPx(context, a.shadowStyle)
        return if (a.formStyle == CapsuleFormStyle.BUBBLE_SLIM) {
            ScreenMetricsUtil.dp(context, 74f) + ScreenMetricsUtil.dp(context, 152f) +
                ScreenMetricsUtil.dp(context, 8f) + shadowInset
        } else {
            bodyWindowWidthPx(inCall)
        }
    }

    private fun desiredWindowWidthPx(view: CapsuleView?, inCall: Boolean = currentSession?.isSecondaryInCall == true): Int {
        val a = currentAppearance()
        val useBubbleWidth = a.formStyle == CapsuleFormStyle.BUBBLE_SLIM &&
            !redactForDisplay && (view?.isShowingBubbleNow() != false)
        return if (useBubbleWidth) windowTotalWidthPx(inCall) else bodyWindowWidthPx(inCall)
    }

    private fun offScreenOffsetX(side: HandSide): Float {
        val winW = layoutParams?.width?.takeIf { it > 0 } ?: desiredWindowWidthPx(capsuleView)
        val widthPx = winW + edgeInsetPx() + ScreenMetricsUtil.dp(context, 24f)
        return if (side.isLeft) -widthPx.toFloat() else widthPx.toFloat()
    }

    private fun applyWindowBlurFlags(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val mode = CapsuleMaterialMode.fromName(prefs.materialModeName)
            val radiusDp = prefs.capsuleBlurRadiusDp
            val wantBlur = BlurSupport.isApiSupported() && blurMonitor.isCrossWindowBlurEnabled &&
                mode == CapsuleMaterialMode.SYSTEM_BLUR && radiusDp > 0
            if (wantBlur) {
                lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                lp.blurBehindRadius = ScreenMetricsUtil.dp(context, radiusDp.toFloat())
            } else {
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
                lp.blurBehindRadius = 0
            }
        }
    }

    /** 纵向位置偏好带来的固定偏移（dp → px）；MID 为 0。 */
    private fun positionOffsetPx(): Int =
        ScreenMetricsUtil.dp(context, currentAppearance().positionPreset.offsetDp)

    private fun updateGestureExclusion() {
        val view = capsuleView ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (view.width > 0 && view.height > 0) {
                // 手势排除区只覆盖胶囊主体所在位置（避开方案 B 外伸气泡透明区时也无妨，整体宽度 ~234px 仍在屏幕 24% 内且 160dp 高远低于 200dp 高限额）
                view.setSystemGestureExclusionRects(listOf(Rect(0, 0, view.width, view.height)))
            }
        }
    }

    private fun applyTargetRatio(ratio: Float) {
        val lp = layoutParams ?: return
        val view = capsuleView ?: return
        val screenH = ScreenMetricsUtil.screenSize(context).y.toFloat()
        val clampedRatio = ScreenMetricsUtil.clampTargetRatio(ratio)
        val offsetPx = positionOffsetPx()
        val targetY = clampedRatio * screenH + offsetPx
        val centerOffset = view.primaryCenterOffsetInView()
        val maxLpY = if (view.height > 0) (screenH - view.height).roundToInt().coerceAtLeast(0) else (screenH * 0.88f).roundToInt().coerceAtLeast(0)
        lp.y = (targetY - centerOffset).roundToInt().coerceIn(0, maxLpY)
        // currentTargetRatio 始终保存“握持高度比例”（不含位置偏移），避免偏移被学习进热区或拖拽时累加
        currentTargetRatio = ((lp.y + centerOffset - offsetPx) / screenH).coerceIn(0.30f, 0.80f)
        if (view.parent != null) {
            try {
                windowManager?.updateViewLayout(view, lp)
            } catch (e: RuntimeException) {
                Log.e(App.TAG, "updateViewLayout failed", e)
            }
        }
        updateGestureExclusion()
    }

    private fun cancelPendingSideSwitch(view: CapsuleView?) {
        switchGen++
        pendingSide = null
        animator.cancelAll()
        view?.translationX = 0f
        currentSession = currentSession?.copy(side = activeSide)
    }

    fun showSession(session: CapsuleSession, targetRatio: Float, ySourceTag: String) {
        val wasDismissing = dismissing
        windowGen++
        dismissing = false
        if (wasDismissing) capsuleView?.takeIf { it.parent != null }?.let { animator.slideToVisible(it) }
        hideEdgeHandle()
        val existing = capsuleView
        if (existing != null && existing.parent != null) {
            val sameSession = currentSession?.sessionId == session.sessionId
            if (session.side != activeSide) {
                if (pendingSide == session.side && sameSession) {
                    updateSessionContent(session)
                    return
                }
                if (switchToSide(session.side, targetRatio, ySourceTag, session)) {
                    return
                }
                // 换边被拒绝（如按压锁定中），回落刷新当前侧会话内容而非丢弃更新
                updateSessionContent(session.copy(side = activeSide))
                return
            }
            if (pendingSide != null) {
                cancelPendingSideSwitch(existing)
            }
            if (sameSession) {
                // 同一会话仅内容刷新（如联系人补全/解锁），严禁改变 Y 位置（弹出即锁定 Y 轴）
                updateSessionContent(session)
                return
            }
            // 同侧新来电会话：替换内容与定位目标 Y，但保持平滑不闪烁重排
            currentSession = session
            bindCapsule(existing, session, animateShimmer = true)
            val lp = layoutParams
            if (lp != null) {
                lp.gravity = gravityForSide(activeSide)
                lp.x = edgeInsetPx()
                lp.width = desiredWindowWidthPx(existing, session.isSecondaryInCall)
                applyWindowBlurFlags(lp)
            }
            applyTargetRatio(targetRatio)
            currentYSourceTag = ySourceTag
            return
        }

        createFreshWindow(session, targetRatio, ySourceTag)
    }

    private fun createFreshWindow(session: CapsuleSession, targetRatio: Float, ySourceTag: String) {
        val wm = windowManager ?: return
        removeWindowImmediate()

        switchGen++
        pendingSide = null
        activeSide = session.side
        currentSession = session
        currentYSourceTag = ySourceTag
        currentTargetRatio = targetRatio

        val view = CapsuleView(context, viewCallbacks)
        bindCapsule(view, session, animateShimmer = false)

        val screenH = ScreenMetricsUtil.screenSize(context).y.toFloat()
        val clampedRatio = ScreenMetricsUtil.clampTargetRatio(targetRatio)
        val estimatedCenterOffset = view.primaryCenterOffsetInView()
        val estimatedY = (clampedRatio * screenH + positionOffsetPx() - estimatedCenterOffset)
            .roundToInt()
            .coerceIn(0, (screenH * 0.88f).roundToInt().coerceAtLeast(0))

        val lp = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            format = PixelFormat.TRANSLUCENT
            width = desiredWindowWidthPx(view, session.isSecondaryInCall)
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = gravityForSide(session.side)
            x = edgeInsetPx()
            y = estimatedY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        applyWindowBlurFlags(lp)

        var firstAnchorAligned = false
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            updateGestureExclusion()
            // 首次真实 layout 完成后用实测 btnPrimary.top/height 精校接听键圆心 Y（只在首帧校正一次，之后锁定 Y 不漂移）
            if (!firstAnchorAligned && v.height > 0) {
                firstAnchorAligned = true
                applyTargetRatio(targetRatio)
            }
        }

        try {
            wm.addView(view, lp)
        } catch (t: Throwable) {
            Log.e(App.TAG, "addView failed", t)
            capsuleView = null
            layoutParams = null
            isWindowVisible = false
            return
        }

        capsuleView = view
        layoutParams = lp
        isWindowVisible = true

        animator.slideIn(view, offScreenOffsetX(session.side))
    }

    fun updateFollowYRatio(ratio: Float) {
        applyTargetRatio(ratio)
    }

    fun setSecondaryToggleState(on: Boolean) {
        capsuleView?.setToggleVisualState(on)
    }

    fun setInCallToggleStates(speakerOn: Boolean, micMuted: Boolean) {
        capsuleView?.setInCallToggleStates(speakerOn, micMuted)
    }

    fun updateSessionContent(session: CapsuleSession) {
        val view = capsuleView ?: return
        currentSession = session
        val displaySession = if (pendingSide != null) session.copy(side = activeSide) else session
        // 不触碰 lp.y 与 targetRatio，严格保持弹出即锁定（仅防 2→3 键增高时底边越界）
        bindCapsule(view, displaySession, animateShimmer = false)
        val lp = layoutParams
        if (lp != null && view.parent != null) {
            val targetW = desiredWindowWidthPx(view, displaySession.isSecondaryInCall)
            if (lp.width != targetW) {
                lp.width = targetW
                try {
                    windowManager?.updateViewLayout(view, lp)
                } catch (_: RuntimeException) {
                }
                updateGestureExclusion()
            }
        }
        view.post {
            val currentLp = layoutParams ?: return@post
            if (capsuleView !== view || view.parent == null || view.height <= 0) return@post
            val screenH = ScreenMetricsUtil.screenSize(context).y
            if (currentLp.y + view.height > screenH) {
                val maxY = (screenH - view.height).coerceAtLeast(0)
                if (currentLp.y != maxY) {
                    currentLp.y = maxY
                    val centerOffset = view.primaryCenterOffsetInView()
                    currentTargetRatio = ((currentLp.y + centerOffset) / screenH.toFloat()).coerceIn(0.30f, 0.80f)
                    try {
                        windowManager?.updateViewLayout(view, currentLp)
                    } catch (_: RuntimeException) {
                    }
                    updateGestureExclusion()
                }
            }
        }
    }

    /** 返回是否接受本次换边；宿主只应在接受后提交融合状态，避免状态分叉（v9）。 */
    fun switchToSide(targetSide: HandSide, newRatio: Float, ySourceTag: String, newSession: CapsuleSession? = null): Boolean {
        if (dismissing) return false
        if (isPressLocked()) {
            com.gripsense.caller.statemachine.OverlayEventBus.post("手指按压锁定中，本次换边已被阻止")
            return false
        }
        val view = capsuleView
        val lp = layoutParams
        if (view == null || lp == null || view.parent == null) {
            pendingSide = null
            activeSide = targetSide
            return true
        }
        if (targetSide == activeSide) {
            if (pendingSide != null) {
                cancelPendingSideSwitch(view)
            }
            val reconciled = (newSession ?: currentSession)?.copy(side = activeSide)
            if (reconciled != null) {
                currentSession = reconciled
                currentYSourceTag = ySourceTag
                bindCapsule(view, reconciled, animateShimmer = false)
                applyTargetRatio(newRatio)
            }
            return true
        }
        val sessionToBind = (newSession ?: currentSession)?.copy(side = targetSide) ?: return false
        currentSession = sessionToBind
        currentYSourceTag = ySourceTag
        pendingSide = targetSide
        val sGen = ++switchGen

        animator.switchAroundSide(
            view = view,
            oldSideOutOffsetX = offScreenOffsetX(activeSide),
            onSwapGravityAndPrepare = {
                if (sGen != switchGen || capsuleView !== view || dismissing) {
                    return@switchAroundSide 0f
                }
                activeSide = targetSide
                pendingSide = null
                val latestSession = (currentSession ?: sessionToBind).copy(side = targetSide)
                currentSession = latestSession
                bindCapsule(view, latestSession, animateShimmer = false)
                lp.gravity = gravityForSide(targetSide)
                lp.x = edgeInsetPx()
                lp.width = desiredWindowWidthPx(view, latestSession.isSecondaryInCall)
                applyWindowBlurFlags(lp)
                try {
                    windowManager?.updateViewLayout(view, lp)
                } catch (_: RuntimeException) {
                }
                applyTargetRatio(newRatio)
                updateGestureExclusion()
                offScreenOffsetX(targetSide)
            },
            onDone = {
                if (sGen != switchGen || capsuleView !== view || dismissing) return@switchAroundSide
                updateGestureExclusion()
                view.playLiquidShimmer()
            }
        )
        return true
    }

    private fun bindCapsule(
        view: CapsuleView,
        session: CapsuleSession,
        animateShimmer: Boolean
    ) {
        val appearance = prefs.readCapsuleAppearance(isBlurActive())
        animator.animStyle = appearance.animStyle
        view.bind(
            session = session,
            redact = redactForDisplay,
            appearance = appearance,
            useMicMuteButton = shouldUseMicMute(session),
            animateShimmer = animateShimmer
        )
    }

    private fun shouldUseMicMute(session: CapsuleSession): Boolean {
        if (!session.isSecondaryInCall) return false
        return hostCallbacks?.isBluetoothMicMutePreferred() ?: prefs.bluetoothMicMuteMode
    }

    fun refreshVisualOptions() {
        val view = capsuleView ?: return
        val s = currentSession ?: return
        val displaySession = if (pendingSide != null) s.copy(side = activeSide) else s
        bindCapsule(view, displaySession, animateShimmer = false)
        val lp = layoutParams
        if (lp != null) {
            lp.x = edgeInsetPx()
            lp.width = desiredWindowWidthPx(view, displaySession.isSecondaryInCall)
            applyWindowBlurFlags(lp)
            try {
                windowManager?.updateViewLayout(view, lp)
            } catch (_: RuntimeException) {
            }
            updateGestureExclusion()
            if (!isPressLocked()) {
                // 尺寸 / 纵向位置偏好变化后，按握持高度重新对齐胶囊中心（等新布局完成再算实测偏移）
                view.post {
                    if (capsuleView === view && view.parent != null) {
                        applyTargetRatio(currentTargetRatio)
                    }
                }
            }
        }
    }

    /**
     * 当握持手（如右手/左手）在当前侧边移动握持高度时，平滑跟随调整胶囊 Y 高度（防抖动，按压锁定时不移动）。
     */
    fun smoothUpdateGripY(targetRatio: Float, ySourceTag: String) {
        if (isPressLocked()) return
        val view = capsuleView ?: return
        if (view.parent == null) return
        val clamped = ScreenMetricsUtil.clampTargetRatio(targetRatio)
        if (kotlin.math.abs(clamped - currentTargetRatio) < 0.035f) return
        val blended = (currentTargetRatio * 0.45f + clamped * 0.55f)
        currentYSourceTag = ySourceTag
        applyTargetRatio(blended)
    }

    private fun shrinkWindowToCapsuleWidth() {
        val lp = layoutParams ?: return
        val view = capsuleView ?: return
        val target = bodyWindowWidthPx()
        if (!view.isShowingBubbleNow() && lp.width != target) {
            lp.width = target
            if (view.parent != null) {
                try {
                    windowManager?.updateViewLayout(view, lp)
                } catch (_: RuntimeException) {
                }
            }
            updateGestureExclusion()
        }
    }

    fun dismissAnimated(reason: String? = null, onRemoved: (() -> Unit)? = null) {
        val view = capsuleView
        val gen = ++windowGen
        switchGen++
        pendingSide = null
        currentSession = currentSession?.copy(side = activeSide)
        if (view == null || view.parent == null) {
            dismissing = false
            removeWindowImmediate()
            if (reason != null) com.gripsense.caller.statemachine.OverlayEventBus.post(reason)
            onRemoved?.invoke()
            return
        }
        dismissing = true
        view.hideBubbleImmediately()
        resetLpWidthToBodyWidth()
        animator.slideOut(view, offScreenOffsetX(activeSide)) {
            if (gen != windowGen || capsuleView !== view) return@slideOut
            dismissing = false
            removeWindowImmediate()
            onRemoved?.invoke()
        }
        if (reason != null) com.gripsense.caller.statemachine.OverlayEventBus.post(reason)
    }

    private fun resetLpWidthToBodyWidth() {
        val lp = layoutParams ?: return
        val view = capsuleView ?: return
        val target = bodyWindowWidthPx()
        if (lp.width != target) {
            lp.width = target
            if (view.parent != null) {
                try {
                    windowManager?.updateViewLayout(view, lp)
                } catch (_: RuntimeException) {
                }
            }
        }
    }

    /**
     * 外滑静音收起后，在顺手高度展示贴边小把手（视觉 6dp×56dp，触控热区扩大到 22dp 避免难点击）。
     */
    fun showEdgeHandle(side: HandSide) {
        hideEdgeHandle()
        val wm = windowManager ?: return
        val h = ScreenMetricsUtil.dp(context, 56f)
        val visualW = ScreenMetricsUtil.dp(context, 6f)
        val touchW = ScreenMetricsUtil.dp(context, 22f)

        val container = android.widget.FrameLayout(context)
        val bar = View(context)
        val bg = GradientDrawable()
        bg.cornerRadii = if (side.isLeft) {
            floatArrayOf(0f, 0f, h.toFloat(), h.toFloat(), h.toFloat(), h.toFloat(), 0f, 0f)
        } else {
            floatArrayOf(h.toFloat(), h.toFloat(), 0f, 0f, 0f, 0f, h.toFloat(), h.toFloat())
        }
        bg.setColor(Color.argb(215, 52, 199, 89))
        bar.background = bg
        val barLp = android.widget.FrameLayout.LayoutParams(
            visualW, h,
            if (side.isLeft) Gravity.LEFT or Gravity.CENTER_VERTICAL else Gravity.RIGHT or Gravity.CENTER_VERTICAL
        )
        container.addView(bar, barLp)
        container.setOnClickListener { hostCallbacks?.onEdgeHandleRestoreClicked() }

        val screenH = ScreenMetricsUtil.screenSize(context).y
        val topY = (currentTargetRatio * screenH - h / 2f).toInt().coerceIn(0, (screenH - h).coerceAtLeast(0))
        val lp = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            format = PixelFormat.TRANSLUCENT
            width = touchW
            height = h
            gravity = gravityForSide(side)
            x = edgeInsetPx()
            y = topY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            wm.addView(container, lp)
            handleView = container
            handleLp = lp
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                container.post {
                    container.setSystemGestureExclusionRects(listOf(Rect(0, 0, container.width, container.height)))
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun hideEdgeHandle() {
        val tv = handleView
        if (tv != null) {
            try {
                if (tv.parent != null) windowManager?.removeViewImmediate(tv)
            } catch (_: Throwable) {
            }
        }
        handleView = null
        handleLp = null
    }

    fun refreshConfiguration() {
        val view = capsuleView ?: return
        if (view.parent == null) return
        val wasShowingBubble = view.isShowingBubbleNow()
        refreshVisualOptions()
        if (!wasShowingBubble) {
            view.hideBubbleImmediately()
            resetLpWidthToBodyWidth()
        }
        applyTargetRatio(currentTargetRatio)
    }

    fun removeWindowImmediate() {
        switchGen++
        pendingSide = null
        animator.cancelAll()
        val view = capsuleView
        if (view != null) {
            try {
                if (view.parent != null) windowManager?.removeViewImmediate(view)
            } catch (_: Throwable) {
            }
        }
        capsuleView = null
        layoutParams = null
        currentSession = null
        if (pressLocked) {
            pressLocked = false
            pressLockedSinceMs = 0L
            hostCallbacks?.onPressLockChanged(false)
        }
        isWindowVisible = false
    }

    fun destroy() {
        removeWindowImmediate()
        hideEdgeHandle()
        blurMonitor.stop()
        if (componentCallbacksRegistered) {
            try {
                appContext.unregisterComponentCallbacks(componentCallbacks)
            } catch (_: Throwable) {
            } finally {
                componentCallbacksRegistered = false
            }
        }
    }

    companion object {
        @Volatile
        var isWindowVisible: Boolean = false
    }
}
