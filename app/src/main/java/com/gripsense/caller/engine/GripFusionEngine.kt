package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tanh

/**
 * 左右手多模态融合引擎（重构版：根治「左手握着却总判右手」）。
 *
 * 核心原则：
 * 1. 方向真值层级清晰：实时明确触控（经真实数据标定的 X 映射）> 用户专属握姿 kNN 模板（静止稳态）> 新鲜触控记忆 > 动态 IMU / 静态重力微扰。
 * 2. 带先验收缩的证据合成：旧版用「除以 wSum」的加权平均，导致任何微小权重信号（如 wImu=0.14）一旦其他权重为 0 就独占 100% 方向！
 *    本版在加权平均基础上乘以证据充足度 wSum/(wSum+0.22)，弱证据只产生小幅偏移。
 * 3. 数学硬保证（单独通道不可切边）：当 wTouch < 0.05 且 wPosture < 0.12 时，smoothedS 被硬性限制在 ±0.30 内且 allowSwitch=false，
 *    纯静态重力或纯动态 IMU（拿手机惯性、手腕抖动）绝不可能单独把判定拉到右手或左手。
 * 4. GripSense (Goel 2012) 一致性与弃权原则：实时触控与握姿模板冲突时，实时明确触控优先并抑制模板；
 *    键盘、多指打字、按压锁期间完全冻结切换。
 * 5. 永不盲翻转、永不自污染：运动段端点检测只触发「停稳后重新评估当前握姿模板」，绝不 committedSide.opposite()，绝不向模板写入猜测标签。
 */
class GripFusionEngine {

    private val lock = Any()

    var onPolarityLearned: ((imuSign: Float?, gravitySign: Float?) -> Unit)? = null
    var onGravityMidpointLearned: ((midpointRad: Float, sign: Float) -> Unit)? = null
    var onHandoffAnchorsLearned: ((fromSide: HandSide, fromRoll: Float, toSide: HandSide, toRoll: Float) -> Unit)? = null

    @Volatile
    var smoothedS: Float = 0f
        private set

    @Volatile
    private var tuning: ImuTuning = ImuTuning()

    @Volatile
    private var effectiveImuSign: Float = 1f

    @Volatile
    private var effectiveGravitySign: Float = 1f

    private val schmitt = SchmittHandLock()
    private val handoffDetector = HandoffEventDetector()

    private var sessionStartMs: Long = 0L
    private var pendingProposal: HandSide? = null
    private var proposalCreatedMs: Long = 0L
    private var proposalThreshold: Float = 0f
    private var postMotionReevalUntilMs: Long = 0L
    /** 最近一次可信换手运动停稳时刻：此前的触控记忆视为旧手证据，大幅降权（v9）。 */
    private var lastHandoffMs: Long = 0L

    // 重力滚转中点在线学习状态
    private var leftRollEma: Float = 0f
    private var rightRollEma: Float = 0f
    private var leftMidWeight: Double = 0.0
    private var rightMidWeight: Double = 0.0
    private var midLearnLastMs: Long = 0L

    fun updateTuning(newTuning: ImuTuning) {
        synchronized(lock) {
            tuning = newTuning
            effectiveImuSign = if (newTuning.imuPolaritySign < 0f) -1f else 1f
            effectiveGravitySign = if (newTuning.gravityPolaritySign < 0f) -1f else 1f
            handoffDetector.setSensitivity(newTuning.responseSensitivity)
        }
    }

    fun resetMidpointLearningProgress() {
        synchronized(lock) {
            leftMidWeight = 0.0
            rightMidWeight = 0.0
            leftRollEma = 0f
            rightRollEma = 0f
            midLearnLastMs = 0L
        }
    }

    fun beginNewSession(initialSide: HandSide, priorDirectionScore: Float, nowMs: Long) {
        synchronized(lock) {
            schmitt.resetForNewCall(initialSide, nowMs)
            sessionStartMs = nowMs
            smoothedS = (priorDirectionScore * 0.35f).coerceIn(-0.28f, 0.28f)
            pendingProposal = null
            proposalCreatedMs = 0L
            proposalThreshold = 0f
            postMotionReevalUntilMs = 0L
            lastHandoffMs = 0L
            handoffDetector.reset()

            effectiveImuSign = if (tuning.imuPolaritySign < 0f) -1f else 1f
            effectiveGravitySign = if (tuning.gravityPolaritySign < 0f) -1f else 1f
        }
    }

    fun commitSwitch(side: HandSide, nowMs: Long) {
        synchronized(lock) {
            val u = (tuning.responseSensitivity.coerceIn(0, 100) - 50) / 50f
            val cooldownScale = if (u >= 0f) 1f - 0.36f * u else 1f - 0.72f * u
            val cooldownMs = (220L * cooldownScale).toLong().coerceIn(120L, 420L)
            schmitt.commitSwitch(side, nowMs, cooldownMs)
            pendingProposal = null
            proposalThreshold = 0f
        }
    }

    fun syncLockedSide(side: HandSide, nowMs: Long) {
        synchronized(lock) {
            schmitt.forceSide(side, nowMs)
            pendingProposal = null
            proposalThreshold = 0f
            val targetBias = if (side == HandSide.RIGHT) 0.30f else -0.30f
            if (smoothedS * targetBias < 0f) {
                smoothedS = targetBias * 0.6f
            }
        }
    }

    fun onWristFlipReset() {
        synchronized(lock) {
            smoothedS *= 0.35f
            pendingProposal = null
            proposalThreshold = 0f
            schmitt.clearCandidate()
        }
    }

    fun committedSide(): HandSide = synchronized(lock) { schmitt.committedSide }

    fun autoSwitchCount(): Int = synchronized(lock) { schmitt.autoSwitchCount }

    fun fuse(
        snapshot: TouchFeatureData?,
        imu: ImuEstimate,
        gate: GateSnapshot,
        touchStreamAvailable: Boolean,
        nowElapsedMs: Long,
        dtMs: Long,
        pressLocked: Boolean
    ): FusionResult {
        var learnedMidpoint: Pair<Float, Float>? = null
        val result = synchronized(lock) {
            val safeDt = dtMs.coerceIn(1L, 400L)

            val evTime = snapshot?.evidenceTimestampMs ?: 0L
            val ageMs = if (snapshot != null && evTime > 0L) {
                (nowElapsedMs - evTime).coerceAtLeast(0L)
            } else Long.MAX_VALUE

            // 陈旧快照的抑制标志必须过期（v9）：触控流在多指/键盘状态下中断时，
            // 旧标志曾永久冻结姿态切换，来电中途换手永远不切。
            val multiSuppressed = snapshot?.multiFingerSuppressed == true && ageMs <= 2_000L
            val keyboardStaleFiltered = snapshot?.keyboardFiltered == true && ageMs <= 2_000L
            val touchUsable = touchStreamAvailable &&
                gate.allowTouch &&
                snapshot != null &&
                !keyboardStaleFiltered &&
                !multiSuppressed &&
                ageMs <= 8_000L &&
                snapshot.confidence > 0.04f

            val liveActive = touchUsable && snapshot!!.liveTouchActive
            val touchDir: Float = if (touchUsable) {
                if (liveActive) {
                    (snapshot.directionScore * 0.60f + snapshot.instantDirectionScore * 0.40f).coerceIn(-1f, 1f)
                } else {
                    (snapshot.directionScore * 0.92f + snapshot.instantDirectionScore * 0.08f).coerceIn(-1f, 1f)
                }
            } else 0f

            val freshFactor = if (ageMs == Long.MAX_VALUE) 0f else {
                exp(-max(0L, ageMs - 600L).toDouble() / 2800.0).toFloat()
            }
            val touchConf = if (touchUsable) {
                (snapshot!!.confidence * freshFactor * (if (liveActive) 1.15f else 1f)).coerceIn(0f, 1f)
            } else 0f

            var wTouch = if (touchUsable) {
                (touchConf * 0.84f + if (liveActive && abs(touchDir) >= 0.15f) 0.12f else 0f).coerceIn(0f, 0.90f)
            } else 0f
            if (wTouch < 0.03f) wTouch = 0f
            if (!gate.allowTouch || multiSuppressed) wTouch = 0f

            // 用户专属握姿 kNN 模板信号（静止纯握持不摸屏也持续有效；仅在 NORMAL/LYING 门控下启用）
            val postureDir = imu.postureDir.coerceIn(-1f, 1f)
            // LYING（屏幕朝下/躺卧）时 roll 仍有信息，降权使用而不是清零（v9）；
            // FLAT/HORIZ 下 roll 失去左右含义，仍禁用纯姿态切换。
            // sensorAgeMs 在 501..999_998 表示真实 IMU 停滞超时；999_999 哨兵在生产中已由 CallRuntime 关掉 allowImuSwitch。
            val postureGateFactor = when {
                imu.sensorAgeMs in 501L until 999_999L -> 0f
                !gate.allowImuSwitch || pressLocked -> 0f
                gate.status == GateStatus.NORMAL -> 1f
                gate.status == GateStatus.LYING -> 0.55f
                else -> 0f
            }
            var wPosture = (imu.postureConf.coerceIn(0f, 1f) * 0.80f * postureGateFactor).coerceIn(0f, 0.80f)

            // GripSense 一致性规则：实时明确触控与握姿模板冲突时，当前屏幕上的真实手指优先，抑制模板
            if (liveActive && wTouch >= 0.24f && abs(touchDir) >= 0.25f && wPosture > 0f) {
                if (touchDir * postureDir < 0f) {
                    wPosture *= 0.20f
                }
            }
            // 换手后残留的旧触控记忆在稳定新握姿面前降权（非实时在屏才降权，v9 放宽触发条件）
            if (!liveActive && wPosture >= 0.16f && abs(postureDir) >= 0.35f && wTouch > 0f && postureDir * touchDir < 0f) {
                wTouch *= 0.25f
            }
            // 可信换手运动之前产生的触控证据属于旧手：非实时触控直接大幅失效（v9 核心修复），
            // 不再等它靠 8~12 秒自然衰减去压制新手的姿态证据。
            if (!liveActive && lastHandoffMs > 0L && evTime in 1..lastHandoffMs && wTouch > 0f) {
                wTouch *= 0.12f
            }

            learnedMidpoint = learnGravityMidpointIfNeeded(imu, gate, wTouch, touchDir, nowElapsedMs, safeDt)

            val imuDir = (imu.imuRawDir * effectiveImuSign).coerceIn(-1f, 1f)

            val gravityDir: Float
            val gravityWeightCap: Float
            if (tuning.hasGravityMidpoint) {
                val rawDelta = imu.rollRad - tuning.gravityMidpointRad
                val delta = if (rawDelta.isFinite()) {
                    atan2(sin(rawDelta.toDouble()), cos(rawDelta.toDouble())).toFloat()
                } else 0f
                gravityDir = (tanh((delta * 3.2).toDouble()).toFloat() * tuning.gravityMidpointSign).coerceIn(-1f, 1f)
                gravityWeightCap = 0.06f
            } else {
                gravityDir = (imu.gravityRawDir * effectiveGravitySign).coerceIn(-0.25f, 0.25f)
                gravityWeightCap = 0.05f
            }

            var wImu = (imu.imuConf * 0.26f).coerceIn(0f, 0.26f)
            if (wTouch > 0.25f) wImu *= 0.35f
            if (wPosture >= 0.14f) wImu *= 0.30f
            if (!gate.allowImuSwitch) wImu = 0f

            var wGrav = if (gate.allowStaticGravity && !pressLocked) gravityWeightCap else 0f
            if (wPosture >= 0.10f) {
                wGrav = 0f
            } else if (wGrav > 0f && wTouch > 0.15f) {
                wGrav = if (gravityDir * touchDir < 0f) 0f else wGrav * 0.30f
            }

            val wSum = wTouch + wImu + wGrav + wPosture
            val sessionElapsed = if (sessionStartMs > 0L) (nowElapsedMs - sessionStartMs).coerceAtLeast(0L) else 99_999L
            val inInitialWindow = sessionElapsed < 3000L && !schmitt.hasConfirmedInitialSide

            val tier: EvidenceTier = when {
                gate.status == GateStatus.KEYBOARD || pressLocked || multiSuppressed -> EvidenceTier.FROZEN
                wTouch >= 0.22f && (liveActive || (snapshot?.hasPalmContact == true && ageMs <= 1500L)) && abs(touchDir) >= 0.20f -> EvidenceTier.TOUCH_STRONG
                wPosture >= 0.14f && (wTouch < 0.20f || postureDir * touchDir >= 0f) -> EvidenceTier.POSTURE
                wTouch >= 0.16f -> EvidenceTier.TOUCH_FRESH
                wImu >= 0.14f && abs(imuDir) >= 0.35f -> EvidenceTier.IMU_DYNAMIC
                else -> EvidenceTier.IMU_STATIC
            }

            // 换手运动段停稳信号：只做「重新评估当前稳态握姿」的触发器，绝不盲目 opposite()，绝不写假模板标签！
            var handoffFired = false
            val allowHandoffNow = gate.allowImuSwitch && gate.status != GateStatus.KEYBOARD && !pressLocked
            val handoffSig = handoffDetector.onFrame(nowElapsedMs, imu.rollFastRad, imu.gyroMag, imu.linMag, allowHandoffNow)
            if (handoffSig != null) {
                handoffFired = true
                postMotionReevalUntilMs = nowElapsedMs + 1800L
                lastHandoffMs = nowElapsedMs
                // 旧方向分数同步衰减：否则停稳后还要先“爬出”旧手的高分，切换被拖慢数秒
                smoothedS *= 0.35f
                pendingProposal = null
                proposalThreshold = 0f
                schmitt.clearCandidate()
            }

            val u = (tuning.responseSensitivity.coerceIn(0, 100) - 50) / 50f
            val thresholdScale = if (u >= 0f) 1f - 0.30f * u else 1f - 0.40f * u
            val confirmScale = if (u >= 0f) 1f - 0.50f * u else 1f - 0.80f * u
            val tauScale = if (u >= 0f) 1.0 - 0.45 * u else 1.0 - 0.85 * u

            val inPostMotionWindow = nowElapsedMs < postMotionReevalUntilMs
            if (wSum >= 0.03f && tier != EvidenceTier.FROZEN) {
                val weightedAvg = ((touchDir * wTouch + imuDir * wImu + gravityDir * wGrav + postureDir * wPosture) / wSum).coerceIn(-1f, 1f)
                val evidenceGain = (wSum / (wSum + 0.22f)).coerceIn(0f, 1f)
                // 修复握姿档被 wSum/(wSum+0.22) 二次压缩导致 pDir 明明偏左却跨不过阈值的问题：
                // 当握姿模板为主导且无实时触控冲突时，直接以 postureDir 和匹配置信构造目标 S（施密特阈值/确认时长仍照常把关）
                val targetS = if (tier == EvidenceTier.POSTURE && wTouch < 0.20f) {
                    (postureDir * (0.62f + 0.38f * imu.postureConf.coerceIn(0f, 1f))).coerceIn(-1f, 1f)
                } else {
                    (weightedAvg * evidenceGain).coerceIn(-1f, 1f)
                }
                val baseTau = if (inInitialWindow) min(tier.smoothTauMs, 80.0) else tier.smoothTauMs
                val postMotionTau = if (inPostMotionWindow && wPosture >= 0.18f) min(baseTau, 50.0) else baseTau
                val tau = (postMotionTau * tauScale).coerceAtLeast(12.0)
                val alpha = (1.0 - exp(-safeDt.toDouble() / tau)).toFloat()
                smoothedS = (smoothedS + (targetS - smoothedS) * alpha).coerceIn(-1f, 1f)
            } else if (wSum < 0.03f) {
                smoothedS = (smoothedS * exp(-safeDt.toDouble() / 6000.0).toFloat()).coerceIn(-1f, 1f)
            }

            // 数学硬保证：无方向明确的触控且无可靠握姿模板时，纯 IMU/重力输出永远被限制在 ±0.30 内，不可能触发切边阈值
            val touchCorroborated = wTouch >= 0.05f && abs(touchDir) >= 0.15f
            if (!touchCorroborated && wPosture < 0.12f) {
                smoothedS = smoothedS.coerceIn(-0.30f, 0.30f)
            }

            val touchShare = if (wSum > 1e-4f) (wTouch / wSum).coerceIn(0f, 1f) else 0f
            val hasCorroboratedChannel = (wTouch >= 0.10f && abs(touchDir) >= 0.15f) || wPosture >= 0.14f
            val allowSwitch = when {
                pressLocked || gate.status == GateStatus.KEYBOARD || multiSuppressed -> false
                !hasCorroboratedChannel -> false
                gate.allowImuSwitch && gate.allowTouchSwitch -> true
                gate.allowTouchSwitch -> wTouch >= 0.14f && abs(touchDir) >= 0.15f && touchShare >= 0.50f
                gate.allowImuSwitch -> wPosture >= 0.14f && wTouch <= 0.05f
                else -> false
            }

            val postMotionPosture = inPostMotionWindow && tier == EvidenceTier.POSTURE
            val baseThreshold = if (postMotionPosture) tier.threshold * 0.8f else tier.threshold
            val effectiveThreshold = if (tier == EvidenceTier.FROZEN) {
                baseThreshold
            } else {
                baseThreshold * thresholdScale
            }
            val baseConfirmMs = if (postMotionPosture) (tier.confirmMs * 0.7f).toLong() else tier.confirmMs
            val effectiveConfirmMs = if (tier == EvidenceTier.FROZEN) {
                baseConfirmMs
            } else {
                (baseConfirmMs * confirmScale).toLong().coerceAtLeast(40L)
            }
            val schmittSuggestion = schmitt.update(
                s = smoothedS,
                nowMs = nowElapsedMs,
                dtMs = safeDt,
                allowSwitch = allowSwitch,
                pressLocked = pressLocked,
                baseThreshold = effectiveThreshold,
                baseConfirmMs = effectiveConfirmMs,
                inInitialWindow = inInitialWindow
            )

            if (schmittSuggestion != null && schmittSuggestion != schmitt.committedSide) {
                pendingProposal = schmittSuggestion
                proposalCreatedMs = nowElapsedMs
                proposalThreshold = effectiveThreshold
            }

            val proposal = pendingProposal
            if (proposal != null) {
                val proposalStale = nowElapsedMs - proposalCreatedMs > 1500L
                val keepThreshold = proposalThreshold * 0.45f
                val directionLost = if (proposal == HandSide.RIGHT) smoothedS < keepThreshold else smoothedS > -keepThreshold
                if (proposal == schmitt.committedSide || proposalStale || directionLost || !allowSwitch || pressLocked || tier == EvidenceTier.FROZEN) {
                    pendingProposal = null
                    proposalThreshold = 0f
                }
            }

            val touchState = when {
                !touchStreamAvailable -> "OFF(纯IMU)"
                gate.status == GateStatus.KEYBOARD || (snapshot?.keyboardFiltered == true) -> "KB过滤"
                multiSuppressed -> "多指抑制"
                snapshot == null -> "等待首帧"
                liveActive -> "在屏(c=${"%.2f".format(touchConf)})"
                wTouch > 0f -> "记忆(c=${"%.2f".format(touchConf)})"
                else -> "已衰减(帧${snapshot.totalTouchFrames})"
            }

            FusionResult(
                s = smoothedS,
                touchDir = touchDir,
                touchWeight = wTouch,
                touchConf = touchConf,
                touchAgeMs = ageMs,
                imuDir = imuDir,
                imuWeight = wImu,
                gravityDir = gravityDir,
                gravityWeight = wGrav,
                postureDir = postureDir,
                postureWeight = wPosture,
                tier = tier,
                gate = gate,
                touchStreamState = touchState,
                committedSide = schmitt.committedSide,
                suggestedSwitch = pendingProposal,
                autoSwitchCount = schmitt.autoSwitchCount,
                pressLocked = pressLocked,
                imuSignEffective = effectiveImuSign,
                gravitySignEffective = if (tuning.hasGravityMidpoint) tuning.gravityMidpointSign else effectiveGravitySign,
                multiFingerSuppressed = multiSuppressed,
                handoffEvent = handoffFired
            )
        }
        learnedMidpoint?.let { (midpoint, sign) ->
            onGravityMidpointLearned?.invoke(midpoint, sign)
        }
        return result
    }

    private fun learnGravityMidpointIfNeeded(
        imu: ImuEstimate,
        gate: GateSnapshot,
        wTouch: Float,
        touchDir: Float,
        nowMs: Long,
        dtMs: Long
    ): Pair<Float, Float>? {
        if (tuning.hasGravityMidpoint) return null

        val dtSec = (dtMs / 1000.0).coerceIn(0.001, 0.4)
        if (midLearnLastMs > 0L) {
            val elapsedSec = ((nowMs - midLearnLastMs).coerceAtLeast(0L)) / 1000.0
            val decay = exp(-elapsedSec / 30.0)
            leftMidWeight *= decay
            rightMidWeight *= decay
        }
        midLearnLastMs = nowMs

        // 严格平稳（陀螺仪 <0.35 rad/s，贴合真实静止噪声底）且触控方向明确时才记录重力滚转样本
        if (gate.status == GateStatus.NORMAL && gate.allowStaticGravity && imu.gyroMag < 0.35f && wTouch >= 0.45f && abs(touchDir) >= 0.70f) {
            val alpha = (1.0 - exp(-dtSec / 1.2)).toFloat()
            if (touchDir < 0f) {
                if (leftMidWeight < 0.02) leftRollEma = imu.rollRad else leftRollEma += (imu.rollRad - leftRollEma) * alpha
                leftMidWeight = (leftMidWeight + dtSec).coerceAtMost(6.0)
            } else {
                if (rightMidWeight < 0.02) rightRollEma = imu.rollRad else rightRollEma += (imu.rollRad - rightRollEma) * alpha
                rightMidWeight = (rightMidWeight + dtSec).coerceAtMost(6.0)
            }
        }

        // 在线中点学习必须积累足够双侧证据（v9）：旧版每侧 0.28s 就能定版，
        // 一次跨屏点击即可把中点/符号学反并长期偏向一侧。
        if (leftMidWeight >= 1.2 && rightMidWeight >= 1.2) {
            val spread = rightRollEma - leftRollEma
            if (abs(spread) >= 0.07f) {
                val midpoint = (leftRollEma + rightRollEma) / 2f
                val sign = if (spread > 0f) 1f else -1f
                return Pair(midpoint, sign)
            }
        }
        return null
    }
}
