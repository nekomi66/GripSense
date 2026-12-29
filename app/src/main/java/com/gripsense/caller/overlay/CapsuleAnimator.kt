package com.gripsense.caller.overlay

import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/**
 * 基于官方 dynamicanimation SpringAnimation 的物理动效控制器：
 * - 屏外滑入（轻阻尼微过冲）
 * - 屏外滑出隐藏
 * - 左右换手“屏外绕行”：先向当前侧屏外滑出，再切换重力到对侧屏外滑入，绝不横穿屏幕
 * - 外滑手势松手回弹
 */
class CapsuleAnimator {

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
        view.translationX = startOffsetX
        val anim = buildSpring(view, 0f, 720f, 0.86f)
        currentAnim = anim
        anim.start()
    }

    fun slideToVisible(view: View) {
        cancelAll()
        val anim = buildSpring(view, 0f, 720f, 0.86f)
        currentAnim = anim
        anim.start()
    }

    fun slideOut(view: View, targetOffsetX: Float, onFinished: () -> Unit) {
        cancelAll()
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

        val timeout = Runnable {
            if (!finished && gen == generation) {
                currentAnim?.cancel()
                finishOnce()
            }
        }
        timeoutRunnable = timeout
        handler.postDelayed(timeout, 300L)
    }

    /**
     * 屏外绕行切边：先滑出旧侧屏外 -> 回调内切换窗口 gravity 到新侧并给出新侧屏外起点 -> 弹簧滑入到 0。
     * 两段合计典型耗时约 160–210ms，换手跟手干脆利落。
     */
    fun switchAroundSide(
        view: View,
        oldSideOutOffsetX: Float,
        onSwapGravityAndPrepare: () -> Float,
        onDone: () -> Unit
    ) {
        cancelAll()
        val gen = generation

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
