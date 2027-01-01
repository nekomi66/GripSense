package com.gripsense.caller.overlay

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.OvershootInterpolator
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/**
 * 基于官方 dynamicanimation SpringAnimation 的物理动效控制器：
 * - 屏外滑入（轻阻尼微过冲）
 * - 屏外滑出隐藏
 * - 左右换手“屏外绕行”：先向当前侧屏外滑出，再切换重力到对侧屏外滑入，绝不横穿屏幕
 * - 外滑手势松手回弹
 *
 * 入场/收起动效支持用户切换：滑入（默认弹簧）/ 淡入 / 缩放 / 无。
 */
class CapsuleAnimator {

    var animStyle: CapsuleAnimStyle = CapsuleAnimStyle.SLIDE

    private val handler = Handler(Looper.getMainLooper())
    private var currentAnim: SpringAnimation? = null
    private var timeoutRunnable: Runnable? = null
    private var generation: Int = 0

    fun cancelAll() {
        generation++
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        timeoutRunnable = null
        currentAnim?.cancel()
        currentAnim = null
    }

    private fun buildSpring(
        view: View,
        targetX: Float,
        stiffness: Float,
        dampingRatio: Float
    ): SpringAnimation {
        val force = SpringForce(targetX)
        force.stiffness = stiffness
        force.dampingRatio = dampingRatio
        return SpringAnimation(view, DynamicAnimation.TRANSLATION_X).apply {
            spring = force
        }
    }

    fun slideIn(view: View, startOffsetX: Float) {
        cancelAll()
        // 统一复位残留状态：淡出/缩放动画被打断时（如淡出中途再次弹出）alpha 或 scale 可能停在中间值
        view.animate().cancel()
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        when (animStyle) {
            CapsuleAnimStyle.SLIDE -> {
                view.translationX = startOffsetX
                val anim = buildSpring(view, 0f, 720f, 0.86f)
                currentAnim = anim
                anim.start()
            }

            CapsuleAnimStyle.FADE -> {
                view.translationX = 0f
                view.alpha = 0f
                view.animate().alpha(1f).setDuration(200L).start()
            }

            CapsuleAnimStyle.ZOOM -> {
                view.translationX = 0f
                view.alpha = 0f
                view.scaleX = 0.86f
                view.scaleY = 0.86f
                view.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240L)
                    .setInterpolator(OvershootInterpolator(1.1f))
                    .start()
            }

            CapsuleAnimStyle.NONE -> {
                view.translationX = 0f
            }
        }
    }

    fun slideToVisible(view: View) {
        slideIn(view, 0f)
    }

    fun slideOut(view: View, targetOffsetX: Float, onFinished: () -> Unit) {
        cancelAll()
        view.animate().cancel()
        val gen = generation
        var finished = false
        val finishOnce: () -> Unit = {
            if (!finished && gen == generation) {
                finished = true
                timeoutRunnable?.let { handler.removeCallbacks(it) }
                timeoutRunnable = null
                currentAnim = null
                onFinished()
            }
        }

        fun scheduleTimeout(delayMs: Long) {
            val timeout = Runnable {
                if (!finished && gen == generation) {
                    currentAnim?.cancel()
                    finishOnce()
                }
            }
            timeoutRunnable = timeout
            handler.postDelayed(timeout, delayMs)
        }

        when (animStyle) {
            CapsuleAnimStyle.SLIDE -> {
                val anim = buildSpring(view, targetOffsetX, 760f, 0.92f)
                anim.addEndListener(object : DynamicAnimation.OnAnimationEndListener {
                    override fun onAnimationEnd(
                        animation: DynamicAnimation<*>,
                        canceled: Boolean,
                        value: Float,
                        velocity: Float
                    ) {
                        if (!canceled) finishOnce()
                    }
                })
                currentAnim = anim
                anim.start()
                scheduleTimeout(300L)
            }

            CapsuleAnimStyle.FADE -> {
                view.animate()
                    .alpha(0f)
                    .setDuration(150L)
                    .withEndAction { finishOnce() }
                    .start()
                scheduleTimeout(260L)
            }

            CapsuleAnimStyle.ZOOM -> {
                view.animate()
                    .alpha(0f)
                    .scaleX(0.9f)
                    .scaleY(0.9f)
                    .setDuration(160L)
                    .withEndAction { finishOnce() }
                    .start()
                scheduleTimeout(280L)
            }

            CapsuleAnimStyle.NONE -> finishOnce()
        }
    }

    /**
     * 屏外绕行切边：先滑出旧侧屏外 -> 回调内切换窗口 gravity 到新侧并给出新侧屏外起点 -> 弹簧滑入到 0。
     * 两段合计典型耗时约 160–210ms，换手跟手干脆利落。
     * 非滑入动效（淡入/缩放/无）下直接换边并按对应方式呈现。
     */
    fun switchAroundSide(
        view: View,
        oldSideOutOffsetX: Float,
        onSwapGravityAndPrepare: () -> Float,
        onDone: () -> Unit
    ) {
        cancelAll()
        view.animate().cancel()
        val gen = generation

        if (animStyle != CapsuleAnimStyle.SLIDE) {
            onSwapGravityAndPrepare()
            if (gen != generation) return
            if (animStyle == CapsuleAnimStyle.NONE) {
                view.translationX = 0f
                view.alpha = 1f
                view.scaleX = 1f
                view.scaleY = 1f
                onDone()
                return
            }
            view.translationX = 0f
            val propertyAnim = view.animate().setDuration(200L)
            if (animStyle == CapsuleAnimStyle.FADE) {
                view.alpha = 0f
                view.scaleX = 1f
                view.scaleY = 1f
                propertyAnim.alpha(1f)
            } else {
                view.alpha = 0f
                view.scaleX = 0.86f
                view.scaleY = 0.86f
                propertyAnim.alpha(1f).scaleX(1f).scaleY(1f)
            }
            propertyAnim.withEndAction {
                if (gen == generation) onDone()
            }.start()
            return
        }

        fun startSecondHalf() {
            if (gen != generation) return
            val startX = onSwapGravityAndPrepare()
            if (gen != generation) return
            view.translationX = startX

            var finishedSecond = false
            val finishSecond: () -> Unit = {
                if (!finishedSecond && gen == generation) {
                    finishedSecond = true
                    timeoutRunnable?.let { handler.removeCallbacks(it) }
                    timeoutRunnable = null
                    view.translationX = 0f
                    currentAnim = null
                    onDone()
                }
            }

            val anim2 = buildSpring(view, 0f, 1120f, 0.82f)
            anim2.addEndListener(object : DynamicAnimation.OnAnimationEndListener {
                override fun onAnimationEnd(
                    animation: DynamicAnimation<*>,
                    canceled: Boolean,
                    value: Float,
                    velocity: Float
                ) {
                    if (!canceled) finishSecond()
                }
            })
            currentAnim = anim2
            anim2.start()

            val timeout2 = Runnable {
                if (!finishedSecond && gen == generation) {
                    currentAnim?.cancel()
                    finishSecond()
                }
            }
            timeoutRunnable = timeout2
            handler.postDelayed(timeout2, 280L)
        }

        val anim1 = buildSpring(view, oldSideOutOffsetX, 1380f, 0.90f)
        var finishedFirst = false
        val finishFirst: () -> Unit = {
            if (!finishedFirst && gen == generation) {
                finishedFirst = true
                timeoutRunnable?.let { handler.removeCallbacks(it) }
                timeoutRunnable = null
                startSecondHalf()
            }
        }
        anim1.addEndListener(object : DynamicAnimation.OnAnimationEndListener {
            override fun onAnimationEnd(
                animation: DynamicAnimation<*>,
                canceled: Boolean,
                value: Float,
                velocity: Float
            ) {
                if (!canceled) finishFirst()
            }
        })
        currentAnim = anim1
        anim1.start()

        val timeout1 = Runnable {
            if (!finishedFirst && gen == generation) {
                currentAnim?.cancel()
                finishFirst()
            }
        }
        timeoutRunnable = timeout1
        handler.postDelayed(timeout1, 180L)
    }

    fun flingBack(view: View) {
        cancelAll()
        val anim = buildSpring(view, 0f, 300f, 0.58f)
        currentAnim = anim
        anim.start()
    }
}
