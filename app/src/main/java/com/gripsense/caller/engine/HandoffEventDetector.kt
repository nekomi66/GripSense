package com.gripsense.caller.engine

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 换手运动段端点检测器（纯 Kotlin，不猜测左右极性，可单测）。
 *
 * 设计依据：Guo et al. (Sensors 2016) 第 3.3 节「端点检测分割（End-Points Detection Segmentation）」：
 * 换手与普通晃动/同手拿起手机的区别在于：
 * 1. 必须先有一段平稳基线，随后出现持续一段时间的明显腕部运动包络（gyro / linAcc 幅值抬升）；
 * 2. 运动结束后手停稳在新位置（settling），且停稳后的机身滚转角与运动前基线相比发生了持续偏移（>=0.05 rad ≈ 2.9°）；
 *    同一只手在原地拿起抖动后落回原握角（|Δroll| < 0.05 rad）不会发出信号；
 * 3. 本检测器只回答「刚才发生了一段类似交接/换握的运动，现在已经停稳」，绝不通过 committedSide.opposite() 猜测翻到哪只手。
 *    具体是哪只手，由外层用「停稳后的握姿模板 + 当前触控」判定，避免把同手微倾误判成换手。
 */
class HandoffEventDetector {

    data class HandoffSignal(
        val oldRoll: Float,
        val newRoll: Float,
        val deltaRoll: Float,
        val peakMotion: Float
    )

    private enum class State { STEADY, IN_MOTION, COOLDOWN }

    @Volatile
    private var sensitivity: Int = 50

    private var state: State = State.STEADY
    private var initialized: Boolean = false
    private var smoothRoll: Float = 0f
    private var steadyRollEma: Float = 0f

    private var lastFrameMs: Long = 0L
    private var lastAllowedMs: Long = 0L
    private var disallowedSinceMs: Long = 0L
    private var motionStartMs: Long = 0L
    private var lastMotionMs: Long = 0L
    private var peakMotion: Float = 0f
    private var cooldownUntilMs: Long = 0L

    fun setSensitivity(sensitivity: Int) {
        this.sensitivity = sensitivity.coerceIn(0, 100)
    }

    fun reset() {
        state = State.STEADY
        initialized = false
        smoothRoll = 0f
        steadyRollEma = 0f
        motionStartMs = 0L
        lastMotionMs = 0L
        peakMotion = 0f
        cooldownUntilMs = 0L
        lastFrameMs = 0L
        lastAllowedMs = 0L
        disallowedSinceMs = 0L
    }

    fun onFrame(
        nowMs: Long,
        rollFast: Float,
        gyroMag: Float,
        linMag: Float,
        allowHandoff: Boolean
    ): HandoffSignal? {
        if (!rollFast.isFinite() || !gyroMag.isFinite() || !linMag.isFinite()) return null
        if (!initialized) {
            smoothRoll = rollFast
            steadyRollEma = rollFast
            initialized = true
            state = State.STEADY
            return null
        }

        // 平滑按真实时间而非帧数（v9）：融合帧率变化时旧版时间常数跟着漂移
        val dtMs = if (lastFrameMs > 0L) (nowMs - lastFrameMs).coerceIn(1L, 250L) else 20L
        lastFrameMs = nowMs
        val smoothAlpha = (1.0 - exp(-dtMs.toDouble() / 55.0)).toFloat()
        smoothRoll += (rollFast - smoothRoll) * smoothAlpha
        val motionLevel = max(gyroMag, linMag * 0.45f)
        // 内置阈值来自全体 IMU 活动分位数而非带换手标签数据，偏高；轻柔换手常达不到（v9 封顶放宽）
        val u = (sensitivity.coerceIn(0, 100) - 50) / 50f
        val motionScale = (1f - 0.25f * u).coerceIn(0.75f, 1.30f)
        val settleScale = (1f - 0.30f * u).coerceIn(0.70f, 1.35f)
        val th = BundledHandModelRegistry.imuThresholds
        val stillMax = min(th.motionStillMax, 0.70f)
        val burstMin = min(th.motionBurstMin, 1.00f) * motionScale
        val peakMin = min(th.motionPeakMin, 1.10f) * motionScale

        if (!allowHandoff) {
            if (disallowedSinceMs == 0L) disallowedSinceMs = nowMs
            if (state == State.IN_MOTION && nowMs - disallowedSinceMs < 400L) {
                // 运动过程中容忍 <400ms 短暂门控抖动，避免单帧中断换手检测
                return null
            }
            // 门控禁用期间冻结基线（v9）：旧版让基线追随新姿势，门控恢复时 roll 差已被吃掉，换手永远检不出
            state = State.STEADY
            return null
        }
        disallowedSinceMs = 0L
        if (lastAllowedMs > 0L && nowMs - lastAllowedMs > 2500L) {
            // 长时间禁用后基线已过期，重新以当前姿势为基线，避免误报
            steadyRollEma = smoothRoll
            state = State.STEADY
        }
        lastAllowedMs = nowMs

        when (state) {
            State.STEADY -> {
                if (motionLevel < stillMax) {
                    val baseAlpha = (1.0 - exp(-dtMs.toDouble() / 500.0)).toFloat()
                    steadyRollEma += (smoothRoll - steadyRollEma) * baseAlpha
                }
                if (motionLevel > burstMin && nowMs >= cooldownUntilMs) {
                    state = State.IN_MOTION
                    motionStartMs = nowMs
                    lastMotionMs = nowMs
                    peakMotion = motionLevel
                }
            }

            State.IN_MOTION -> {
                if (motionLevel > peakMotion) peakMotion = motionLevel
                if (motionLevel > stillMax) lastMotionMs = nowMs

                val dur = nowMs - motionStartMs
                val settledMs = nowMs - lastMotionMs
                if (dur >= 3000L) {
                    // 持续剧烈晃动超时：直接放弃并重置基线，不误发换手信号
                    state = State.STEADY
                    steadyRollEma = smoothRoll
                    return null
                }
                val requiredSettledMs = (140L * settleScale).toLong()
                val timeoutSettledMs = (80L * settleScale).toLong()
                val endedBySettle = dur >= 120L && settledMs >= requiredSettledMs
                val endedByTimeout = dur >= 2200L && settledMs >= timeoutSettledMs
                if (endedBySettle || endedByTimeout) {
                    val oldBase = steadyRollEma
                    val newRoll = smoothRoll
                    val rawDelta = newRoll - oldBase
                    val delta = atan2(sin(rawDelta.toDouble()), cos(rawDelta.toDouble())).toFloat()
                    val minDeltaRoll = 0.035f * settleScale
                    state = State.COOLDOWN
                    cooldownUntilMs = nowMs + 700L
                    steadyRollEma = newRoll
                    if (peakMotion >= peakMin && abs(delta) >= minDeltaRoll) {
                        return HandoffSignal(
                            oldRoll = oldBase,
                            newRoll = newRoll,
                            deltaRoll = delta,
                            peakMotion = peakMotion
                        )
                    }
                }
            }

            State.COOLDOWN -> {
                if (motionLevel < (stillMax + 0.2f)) {
                    val coolAlpha = (1.0 - exp(-dtMs.toDouble() / 160.0)).toFloat()
                    steadyRollEma += (smoothRoll - steadyRollEma) * coolAlpha
                }
                if (nowMs >= cooldownUntilMs) {
                    state = State.STEADY
                    steadyRollEma = smoothRoll
                }
            }
        }
        return null
    }
}
