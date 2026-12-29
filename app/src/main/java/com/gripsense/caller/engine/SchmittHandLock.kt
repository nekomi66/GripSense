package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide

/**
 * 提议-确认（Propose-Commit）自适应施密特触发器（纯 Kotlin）。
 *
 * 相比传统施密特的工程改进：
 * 1. 可变迟滞阈值与确认时长：由融合引擎按当前证据等级传入（触控强证据 0.25/200ms，IMU 静态 0.48/680ms）。
 * 2. 提议与提交分离：update() 满足阈值与持续时长后返回「建议切换侧」，但不立即篡改 committedSide；
 *    只有外层真正发起了窗口屏外绕行后才调用 commitSwitch() 更新 committedSide——
 *    彻底消除旧版「施密特内部侧已改、悬浮窗因按压锁/冷却未切，导致两边状态永久不一致并每 800ms 反复重试」的 Bug。
 * 3. 切换后冷却期（600ms）：一次切边提议后进入冷却，避免一次手势连发多次请求或动画刚完成又被同一惯性信号切回。
 * 4. 冷启动免费归位：新会话初始窗口内完成首次定位不计入自动换边配额；稳态配额上限提高到 8 次（更灵动），
 *    靠死区 + 持续确认时长 + 冷却期共同防横跳，而不是靠早早锁死来牺牲灵动性。
 */
class SchmittHandLock {

    var committedSide: HandSide = HandSide.RIGHT
        private set

    var autoSwitchCount: Int = 0
        private set

    var hasConfirmedInitialSide: Boolean = false
        private set

    private var candidateSide: HandSide? = null
    private var candidateAccumMs: Long = 0L
    private var cooldownUntilMs: Long = 0L
    private var blockedAccumMs: Long = 0L
    private var initialConfirmAccumMs: Long = 0L
    private var switchCountStartedAtMs: Long = 0L

    fun resetForNewCall(initialSide: HandSide, nowMs: Long = 0L) {
        committedSide = initialSide
        autoSwitchCount = 0
        hasConfirmedInitialSide = false
        candidateSide = null
        candidateAccumMs = 0L
        blockedAccumMs = 0L
        initialConfirmAccumMs = 0L
        cooldownUntilMs = nowMs
        switchCountStartedAtMs = nowMs
    }

    /**
     * 手动切边或外部已确认切边：同步 committedSide，不计入自动换边配额。
     */
    fun forceSide(side: HandSide, nowMs: Long = 0L) {
        committedSide = side
        hasConfirmedInitialSide = true
        candidateSide = null
        candidateAccumMs = 0L
        blockedAccumMs = 0L
        initialConfirmAccumMs = 0L
        cooldownUntilMs = nowMs + 150L
    }

    /**
     * 外层确认已发起切换：提交 committedSide 并计入自动换边配额（冷启动首次免费归位不占配额）。
     */
    fun commitSwitch(side: HandSide, nowMs: Long, cooldownMs: Long = 220L) {
        val changed = side != committedSide
        if (changed) {
            if (hasConfirmedInitialSide) {
                autoSwitchCount++
            } else {
                hasConfirmedInitialSide = true
            }
            committedSide = side
        } else {
            hasConfirmedInitialSide = true
        }
        candidateSide = null
        candidateAccumMs = 0L
        blockedAccumMs = 0L
        initialConfirmAccumMs = 0L
        cooldownUntilMs = nowMs + cooldownMs
    }

    fun update(
        s: Float,
        nowMs: Long,
        dtMs: Long,
        allowSwitch: Boolean,
        pressLocked: Boolean,
        baseThreshold: Float,
        baseConfirmMs: Long,
        inInitialWindow: Boolean
    ): HandSide? {
        if (pressLocked || !allowSwitch) {
            // 短暂按压/门控只暂停确认、不清零候选（v9）：旧版一帧中断就要重新确认满时长，
            // 换手时手指碰一下胶囊/短暂多指就把即将完成的切换打回原点。暂停超过 1.5s 才失效。
            blockedAccumMs += dtMs.coerceIn(0L, 500L)
            if (blockedAccumMs > 1500L) {
                candidateSide = null
                candidateAccumMs = 0L
            }
            return null
        }
        blockedAccumMs = 0L

        val coldStart = inInitialWindow && !hasConfirmedInitialSide
        val threshold = if (coldStart) baseThreshold * 0.85f else baseThreshold
        val confirmMs = if (coldStart) (baseConfirmMs * 0.65f).toLong().coerceAtLeast(65L) else baseConfirmMs

        // 冷却期内允许继续累计候选但时长上限不超过 confirmMs（防止冷却结束瞬间无延迟连切）
        val suggested: HandSide? = when {
            s > threshold -> HandSide.RIGHT
            s < -threshold -> HandSide.LEFT
            else -> null
        }

        if (suggested == null || suggested == committedSide) {
            if (suggested == committedSide && absScore(s) >= threshold) {
                if (!hasConfirmedInitialSide) {
                    initialConfirmAccumMs += dtMs.coerceIn(0L, 500L)
                    if (initialConfirmAccumMs >= maxOf(confirmMs, 250L)) {
                        hasConfirmedInitialSide = true
                    }
                }
            } else {
                initialConfirmAccumMs = 0L
            }
            candidateSide = null
            candidateAccumMs = 0L
            return null
        }
        initialConfirmAccumMs = 0L

        if (candidateSide != suggested) {
            candidateSide = suggested
            candidateAccumMs = dtMs.coerceIn(0L, 500L)
        } else {
            candidateAccumMs += dtMs.coerceIn(0L, 500L)
        }

        if (candidateAccumMs >= confirmMs) {
            if (nowMs < cooldownUntilMs) {
                // 冷却期内候选保持饱和不清零：一旦冷却结束且方向仍然成立，可立即响应下一次换手
                candidateAccumMs = minOf(candidateAccumMs, confirmMs + 100L)
                return null
            }
            candidateSide = null
            candidateAccumMs = 0L
            if (!coldStart) {
                if (nowMs - switchCountStartedAtMs > 12_000L) {
                    // 滑动时间窗重置：避免长时间通话中因早期换手次数耗尽而永久锁死
                    switchCountStartedAtMs = nowMs
                    autoSwitchCount = 0
                }
                if (autoSwitchCount >= MAX_AUTO_SWITCHES) {
                    return null
                }
            }
            return suggested
        }
        return null
    }

    fun clearCandidate() {
        candidateSide = null
        candidateAccumMs = 0L
        blockedAccumMs = 0L
        initialConfirmAccumMs = 0L
    }

    private fun absScore(s: Float): Float = if (s < 0f) -s else s

    companion object {
        const val MAX_AUTO_SWITCHES = 12
    }
}
