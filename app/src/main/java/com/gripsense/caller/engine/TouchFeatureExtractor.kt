package com.gripsense.caller.engine

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * 单手握姿触控流多模态特征提取引擎（纯 Kotlin 数学内核，零 Android 依赖，可离线仿真测试）。
 *
 * ==================== 设计目标与论文依据 ====================
 * 针对「默认算法不强、不跟手、手按住不动不出结果」等痛点做了根本性重构：
 *
 * 1. 按下即计分、移动即推送（不等抬手）：
 *    传统做法只在手指抬起结算一次轨迹，导致用户「把手指放在屏幕左侧不动」或「慢速拖动」时方向分纹丝不动。
 *    本引擎维护按硬件 slot 隔离的多指轨迹表（FingerTrace），主指在屏期间每 >=80ms 计算一次「滑动时间窗微段特征」
 *    （近 420ms 加权平均 X + 窗内曲率），实时写入短常数 τ=3.0s 的 liveXAcc 累加器并立即标记 dirty 推送。
 *    指尖放在左半屏/右半屏、或往左右微移，100ms 级即可反映到方向分。
 *
 * 2. 特征选择依据（Implicit detection of user handedness, PeerJ CS-487 的 IGR 排序）：
 *    - 点击落点 X（IGR 最高，0.487）→ clickXAcc，单次点击给予高权重；
 *    - 滚动平均 X（IGR 0.432）与实时位置均值 → meanXAcc + liveXAcc；
 *    - 滑动起点 X（IGR 0.323）→ startXAcc；
 *    - 纵向主导滑动的有符号叉积曲率（映射到 y 向上的标准数学系，逆时针 >0 对应右手拇指弧线，顺时针 <0 对应左手）
 *      → arcAcc（中等权重，避免曲率符号个体差异盖过 X 位置主证据）；
 *    - 平均斜率（IGR 低 0.178，且近垂直时 dx 极小易发散）→ 仅在 |dx|>=2.5% 屏宽时计算并给低权重；
 *    - 大鱼际掌肉侧向（掌贴左缘/右缘是极强的单手握持证据）→ palmSideAcc（高权重，且仅在非多指打字态累计）。
 *    所有 X 位置统一经 `posXToDirection(x) = clamp((x - 0.5)/0.34, -1, 1)` 映射：x=0.16 饱和 -1，x=0.5 为 0，x=0.84 饱和 +1。
 *
 * 3. 掌拇解耦（同时解决掌肉污染拇指弧线 & 纯掌贴不触发）：
 *    - 接触面积基线 thumbMajorBase 只从「屏幕内部非边缘触点」（xNorm ∈ [0.08,0.92]）采样——
 *      避免「只有掌肉贴在边缘时，历史中位数全是掌肉自己的大 major，导致掌肉永远判不出来」的经典缺陷；
 *    - 边缘锚点判定：xNorm 位于外侧 4.5% 边缘带，满足「major 明显大于拇指基线」或「在边缘驻留 >=200ms 且位移极小」
 *      任一条件即归为掌肉锚点。掌肉不进拇指轨迹，单独提供掌侧强证据与掌高 y_palm；
 *    - 当 major 全为 0（部分驱动不上报接触面积）时，驻留锚点规则依然能识别掌肉。
 *
 * 4. 多指与软键盘防污染（不脆弱死锁）：
 *    - 非掌指 >=3 根，或 2 根非掌指且横向间距 >48% 屏宽且快速移动（典型双手打字/双手缩放）→ 进入多指抑制态，
 *      抑制期间既不计拇指分也不累计掌侧分，并清理未完成轨迹；
 *    - 一旦回到 <=1 根非掌指即立即解除抑制（旧版 ignoreUntilAllUp 若遇到节点漏发抬起事件会永久卡死，本版带自动恢复）；
 *    - 软键盘可见（keyboardVisible=true）期间：立即停止一切轨迹结算与掌拇累计，加速旧记忆衰减，输出 confidence=0
 *      且 keyboardFiltered=true、lastTouchXNorm=-1，防止键盘区触点把 Y 热区和左右手方向带偏。
 *
 * 5. 贝叶斯收缩方向分与真实证据时间戳：
 *    - 证据量 mass 较小时对方向幅值做收缩 `dir * mass/(mass+0.45)`，避免单次偶发噪声给出 ±0.95 极端方向；
 *    - 超过 1.2s 无真实触控事件后，置信度按 τ=5.5s 额外指数退潮；方向记忆本身也随各累加器 τ 自然衰减；
 *    - 输出 evidenceTimestampMs（最近一次真实触点发生时刻）而非轮询时刻，保证主进程融合能正确判断触控新鲜度。
 */
class TouchFeatureExtractor {

    private data class TimedPoint(
        val xPx: Float,
        val yPx: Float,
        val xNorm: Float,
        val yNorm: Float,
        val major: Int,
        val tMs: Long
    )

    private class FingerTrace(
        val slot: Int,
        var trackingId: Int
    ) {
        val points = ArrayList<TimedPoint>(64)
        var segStartIndex: Int = 0
        var segDirectionY: Int = 0
        var lastMicroMs: Long = 0L
        var lastModelMs: Long = 0L
        var lastModelX: Float = -1f
        var lastModelY: Float = -1f
        var suppressed: Boolean = false
    }

    private class EdgeSample(
        var firstMs: Long,
        var lastMs: Long,
        var minX: Float,
        var maxX: Float,
        var minY: Float,
        var maxY: Float
    )

    /**
     * 指数衰减累加器：维护衰减后的权重和 Σw 与加权和 Σw*v，数值稳定、零漂移。
     */
    private class DecayingAccumulator(private val tauMs: Double) {
        private var wSum: Double = 0.0
        private var wvSum: Double = 0.0
        private var lastMs: Long = 0L

        private fun decayTo(nowMs: Long) {
            if (lastMs == 0L) {
                lastMs = nowMs
                return
            }
            val dt = (nowMs - lastMs).coerceAtLeast(0L)
            if (dt == 0L) return
            val factor = exp(-dt.toDouble() / tauMs)
            wSum *= factor
            wvSum *= factor
            if (wSum < 1e-7) {
                wSum = 0.0
                wvSum = 0.0
            }
            lastMs = nowMs
        }

        fun add(value: Float, weight: Float, nowMs: Long) {
            decayTo(nowMs)
            if (weight <= 0f) return
            val w = weight.toDouble()
            wSum += w
            wvSum += value.toDouble() * w
            // 证据量封顶（v9）：静止手指每 85ms 重复加权曾让平衡权重涨到 30+，
            // 置信度长期饱和、换手后旧方向迟迟退不下去。封顶后新证据能及时翻转均值。
            if (wSum > MAX_WEIGHT) {
                val f = MAX_WEIGHT / wSum
                wSum *= f
                wvSum *= f
            }
        }

        fun weight(nowMs: Long): Double {
            decayTo(nowMs)
            return wSum
        }

        fun value(nowMs: Long): Float {
            decayTo(nowMs)
            if (wSum < 1e-6) return 0f
            return (wvSum / wSum).toFloat().coerceIn(-1f, 1f)
        }

        fun scale(factor: Float, nowMs: Long) {
            decayTo(nowMs)
            wSum *= factor.toDouble()
            wvSum *= factor.toDouble()
        }

        fun clear() {
            wSum = 0.0
            wvSum = 0.0
            lastMs = 0L
        }

        companion object {
            private const val MAX_WEIGHT = 6.0
        }
    }

    private val lock = Any()

    private var screenWidthPx: Float = 1080f
    private var screenHeightPx: Float = 2340f

    private var keyboardVisible: Boolean = false
    private var transform: TouchTransform = TouchTransform()

    // 各特征独立衰减记忆（时间常数覆盖慢衰减 10s 级与快响应 3s 级双层）
    // v9 缩短记忆时间常数：旧版 8~10s 的累加器让换手前的触控方向压制新手数秒
    private val clickXAcc = DecayingAccumulator(tauMs = 6_000.0)
    private val meanXAcc = DecayingAccumulator(tauMs = 6_000.0)
    private val startXAcc = DecayingAccumulator(tauMs = 5_000.0)
    private val arcAcc = DecayingAccumulator(tauMs = 5_500.0)
    private val slopeAcc = DecayingAccumulator(tauMs = 5_000.0)
    private val liveXAcc = DecayingAccumulator(tauMs = 2_200.0)
    private val palmSideAcc = DecayingAccumulator(tauMs = 3_500.0)
    private val edgeSideAcc = DecayingAccumulator(tauMs = 3_000.0)
    // 内置数据集模型（kNN + LR + 概率表）对每次结算子轨迹的判定分累加器
    private val segModelAcc = DecayingAccumulator(tauMs = 6_000.0)

    /** 测试可显式指定模型实例以隔离全局状态；生产环境为 null 时自动读取注册表后台加载好的模型。 */
    var explicitBundledModel: BundledHandModel? = null

    /** 测试可显式指定灵序模型实例；生产环境为 null 时自动读取 LingSeqModelRegistry。 */
    var explicitLingSeqModel: LingSeqModel? = null

    private val activeBundledModel: BundledHandModel?
        get() = explicitBundledModel ?: BundledHandModelRegistry.model

    private val activeLingSeqModel: LingSeqModel?
        get() = explicitLingSeqModel ?: LingSeqModelRegistry.model

    /** 灵序模型在手指滑动途中对近窗实时微段的方向累加器（让模型在抬手前就参与判断）。 */
    private val liveModelAcc = DecayingAccumulator(tauMs = 2_200.0)

    /** 上次看到的模型档位；切换档位时清空旧模型子轨迹/微窗累加器，防止旧模型分数混入新模型。 */
    private var lastSeenModelMode: HandModelMode = HandModelModeRegistry.mode

    private fun clearModelAccumulatorsIfModeChanged() {
        val cur = HandModelModeRegistry.mode
        if (cur != lastSeenModelMode) {
            lastSeenModelMode = cur
            segModelAcc.clear()
            liveModelAcc.clear()
        }
    }

    /**
     * 个人训练数据采集钩子（实例级，纯 Kotlin 接口，无 Android 依赖）。
     * 参数为经过坐标校正后的完整活动触点列（不按掌肉/外缘过滤，防切碎轨迹）、时间戳与屏幕像素宽高；回调内只做轻量内存操作。
     */
    var trainingCaptureListener: ((points: List<RawTouchPoint>, nowMs: Long, screenWidthPx: Float, screenHeightPx: Float) -> Unit)? = null

    // 拇指 Y 指数滑动平均（全局 + 左右手独立维护，避免换手高度串位）
    private var thumbEmaYNorm: Float = -1f
    private var lastThumbEmaMs: Long = 0L
    private var leftThumbEmaYNorm: Float = -1f
    private var lastLeftThumbEmaMs: Long = 0L
    private var rightThumbEmaYNorm: Float = -1f
    private var lastRightThumbEmaMs: Long = 0L

    // 掌触与左右缘握持位置锚点（右手握持/左手握持分别记录握到的高度）
    private var lastPalmMs: Long = 0L
    private var palmYNorm: Float = 0f
    private var palmIsLeft: Boolean = false
    private var lastPalmAccMs: Long = 0L
    private var leftGripYNorm: Float = -1f
    private var leftGripLastMs: Long = 0L
    private var rightGripYNorm: Float = -1f
    private var rightGripLastMs: Long = 0L

    // 最近触点与最近真实证据时间
    private var lastTouchXNorm: Float = -1f
    private var lastTouchYNorm: Float = -1f
    private var lastRawInputXNorm: Float = -1f
    private var lastRawInputYNorm: Float = -1f
    private var lastRawInputTimeMs: Long = 0L
    private var lastTouchMs: Long = 0L
    private var lastEvidenceMs: Long = 0L

    // 接触面积样本：内部拇指基线与全局样本分开维护
    private val interiorMajorHistory = ArrayDeque<Int>(40)
    private val overallMajorHistory = ArrayDeque<Int>(48)

    // 边缘驻留跟踪（按 slot）
    private val edgeSamples = HashMap<Int, EdgeSample>()

    // 当前非掌指轨迹表（按硬件 slot 隔离）
    private val traces = LinkedHashMap<Int, FingerTrace>()

    // 多指打字/双手缩放抑制
    private var multiFingerHold: Boolean = false
    private var multiFingerClearSinceMs: Long = 0L

    // 当前主指（用于输出即时方向与实时 Y）
    private var primarySlot: Int = -1

    // 推送节流与诊断计数
    private var dirtyForPush: Boolean = false
    private var forcePushNow: Boolean = false
    private var lastPushMs: Long = 0L
    private var totalTouchFrames: Int = 0

    /**
     * 设置原始触控坐标校正变换（由配对自动标定器输出）。变换变更时清空在途轨迹，防止旧变换轨迹与新变换拼接。
     */
    fun setTransform(newTransform: TouchTransform) {
        synchronized(lock) {
            if (transform.keyString() != newTransform.keyString()) {
                transform = newTransform
                traces.clear()
                primarySlot = -1
                edgeSamples.clear()
                // 旧变换下的历史方向得分与新变换方向体系不同，必须一并清空防止新旧混叠
                clickXAcc.clear()
                segModelAcc.clear()
                liveModelAcc.clear()
                meanXAcc.clear()
                startXAcc.clear()
                arcAcc.clear()
                slopeAcc.clear()
                liveXAcc.clear()
                palmSideAcc.clear()
                edgeSideAcc.clear()
                // 坐标系已变，旧坐标下的触点/掌侧/握位一并失效（v9）
                lastTouchXNorm = -1f
                lastTouchYNorm = -1f
                lastTouchMs = 0L
                lastEvidenceMs = 0L
                lastPalmMs = 0L
                leftGripYNorm = -1f
                rightGripYNorm = -1f
                leftGripLastMs = 0L
                rightGripLastMs = 0L
                thumbEmaYNorm = -1f
                lastThumbEmaMs = 0L
                leftThumbEmaYNorm = -1f
                lastLeftThumbEmaMs = 0L
                rightThumbEmaYNorm = -1f
                lastRightThumbEmaMs = 0L
                multiFingerHold = false
                dirtyForPush = true
                forcePushNow = true
            }
        }
    }

    fun currentTransform(): TouchTransform = synchronized(lock) { transform }

    fun setScreenMetrics(widthPx: Int, heightPx: Int) {
        synchronized(lock) {
            if (widthPx > 0) screenWidthPx = widthPx.toFloat()
            if (heightPx > 0) screenHeightPx = heightPx.toFloat()
        }
    }

    fun setKeyboardVisible(visible: Boolean, nowMs: Long = lastTouchMs) {
        synchronized(lock) {
            if (keyboardVisible == visible) return
            keyboardVisible = visible
            if (visible) {
                traces.clear()
                primarySlot = -1
                multiFingerHold = false
                edgeSamples.clear()
                // 键盘期间加速旧触控记忆衰减，防止切回后残留打字前的旧方向
                val refNow = max(nowMs, lastEvidenceMs)
                decayAllForKeyboard(refNow)
                dirtyForPush = true
            } else {
                dirtyForPush = true
            }
        }
    }

    private fun decayAllForKeyboard(nowMs: Long) {
        // 立即把旧记忆折半，并在键盘期间每次快照再按时间衰减
        clickXAcc.scale(0.5f, nowMs)
        segModelAcc.scale(0.5f, nowMs)
        liveModelAcc.scale(0.5f, nowMs)
        meanXAcc.scale(0.5f, nowMs)
        startXAcc.scale(0.5f, nowMs)
        arcAcc.scale(0.5f, nowMs)
        slopeAcc.scale(0.5f, nowMs)
        liveXAcc.scale(0.2f, nowMs)
        edgeSideAcc.scale(0.4f, nowMs)
    }

    fun resetMemory(factor: Float, nowMs: Long = lastEvidenceMs) {
        synchronized(lock) {
            val f = factor.coerceIn(0f, 1f)
            val t = max(nowMs, lastEvidenceMs)
            clickXAcc.scale(f, t)
            segModelAcc.scale(f, t)
            liveModelAcc.scale(f, t)
            meanXAcc.scale(f, t)
            startXAcc.scale(f, t)
            arcAcc.scale(f, t)
            slopeAcc.scale(f, t)
            liveXAcc.scale(f, t)
            palmSideAcc.scale(f, t)
            edgeSideAcc.scale(f, t)
            if (f < 0.4f) {
                traces.clear()
                primarySlot = -1
                // 强重置时旧触点位置/证据时间/握位 EMA 同步失效，防止下游继续拿旧 X/Y 当新鲜证据
                lastTouchXNorm = -1f
                lastTouchYNorm = -1f
                lastTouchMs = 0L
                lastEvidenceMs = 0L
                lastPalmMs = 0L
                leftGripYNorm = -1f
                rightGripYNorm = -1f
                leftGripLastMs = 0L
                rightGripLastMs = 0L
                thumbEmaYNorm = -1f
                lastThumbEmaMs = 0L
                leftThumbEmaYNorm = -1f
                lastLeftThumbEmaMs = 0L
                rightThumbEmaYNorm = -1f
                lastRightThumbEmaMs = 0L
                multiFingerHold = false
                edgeSamples.clear()
            }
            dirtyForPush = true
        }
    }

    /**
     * 推送节流判定：手指在屏活动期间 55ms 即可推送一次（极速跟手），无新事件不空推。
     */
    fun consumePushDirty(nowMs: Long): Boolean {
        synchronized(lock) {
            val interval = if (primarySlot != -1) 55L else 110L
            if (dirtyForPush && (forcePushNow || nowMs - lastPushMs >= interval)) {
                dirtyForPush = false
                forcePushNow = false
                lastPushMs = nowMs
                return true
            }
            return false
        }
    }

    fun onTouchFrame(points: List<RawTouchPoint>, nowMs: Long) {
        synchronized(lock) {
            clearModelAccumulatorsIfModeChanged()
            if (keyboardVisible) {
                if (traces.isNotEmpty() || primarySlot != -1) {
                    traces.clear()
                    primarySlot = -1
                }
                dirtyForPush = true
                return
            }

            val hadActiveTrace = traces.isNotEmpty() || primarySlot != -1 || multiFingerHold

            // 应用已标定的坐标校正变换（保留原始 pre-transform 坐标供配对标定与诊断）
            val effectivePoints: List<RawTouchPoint> = if (transform.isIdentity || points.isEmpty()) {
                points
            } else {
                points.map { p ->
                    val (tx, ty) = transform.apply(p.xNorm, p.yNorm)
                    RawTouchPoint(p.slot, p.trackingId, tx, ty, p.major, p.orientation)
                }
            }

            // 原始坐标在选定主指后同步更新（保证 rawX 与校正后触点属于同一根手指、同一帧时刻）

            // 1. 维护接触面积历史与边缘驻留样本
            for (p in effectivePoints) {
                if (p.major > 0) {
                    if (overallMajorHistory.size >= 48) overallMajorHistory.removeFirst()
                    overallMajorHistory.addLast(p.major)
                    if (p.xNorm in 0.08f..0.92f) {
                        if (interiorMajorHistory.size >= 40) interiorMajorHistory.removeFirst()
                        interiorMajorHistory.addLast(p.major)
                    }
                }
                if (isOuterEdgeX(p.xNorm)) {
                    val es = edgeSamples[p.slot]
                    if (es == null) {
                        edgeSamples[p.slot] = EdgeSample(nowMs, nowMs, p.xNorm, p.xNorm, p.yNorm, p.yNorm)
                    } else {
                        es.lastMs = nowMs
                        if (p.xNorm < es.minX) es.minX = p.xNorm
                        if (p.xNorm > es.maxX) es.maxX = p.xNorm
                        if (p.yNorm < es.minY) es.minY = p.yNorm
                        if (p.yNorm > es.maxY) es.maxY = p.yNorm
                    }
                }
            }
            val activeSlots = effectivePoints.mapTo(HashSet()) { it.slot }
            val esIt = edgeSamples.entries.iterator()
            while (esIt.hasNext()) {
                val entry = esIt.next()
                if (entry.key !in activeSlots || nowMs - entry.value.lastMs > 120L) {
                    esIt.remove()
                }
            }

            // 2. 三类触点分离：确认掌肉（大面积，投方向票）/ 静止边缘锚点（可能是环握的四指，只测 Y 不投方向票）/ 活动手指（拇指等）
            // 注意从第 0 帧按位移跨度区分静止边缘点，避免刚按下前 110ms 内环握手指与拇指凑成「宽距双指」触发打字抑制
            val palmPoints = ArrayList<RawTouchPoint>(1)
            val passiveEdgePoints = ArrayList<RawTouchPoint>(1)
            val fingerPoints = ArrayList<RawTouchPoint>(2)
            for (p in effectivePoints) {
                when {
                    isConfirmedPalmPoint(p) -> palmPoints.add(p)
                    isQuietOuterEdge(p) -> passiveEdgePoints.add(p)
                    else -> fingerPoints.add(p)
                }
            }
            val thumbFingerPoints = if (fingerPoints.size > 1) {
                // 多指并存时按离已有主指最近原则挑主指，减少乱跳
                val primaryLast = traces[primarySlot]?.points?.lastOrNull()
                fingerPoints.sortedBy { fp ->
                    if (primaryLast != null) abs(fp.xNorm - primaryLast.xNorm) + abs(fp.yNorm - primaryLast.yNorm) else 0f
                }
            } else fingerPoints

            // 个人训练数据采集钩子（非键盘态才走到这里；传坐标校正后的完整触点列，避免掌肉/边缘过滤把连续轨迹切碎）
            val captureHook = trainingCaptureListener
            if (captureHook != null) {
                try {
                    captureHook(effectivePoints, nowMs, screenWidthPx, screenHeightPx)
                } catch (_: Throwable) {
                    // 采集异常绝不能影响正常识别链路
                }
            }

            // 3. 多指打字/双手缩放抑制判定
            val wideTwoFinger = fingerPoints.size == 2 && run {
                val x1 = fingerPoints[0].xNorm
                val x2 = fingerPoints[1].xNorm
                abs(x1 - x2) > 0.48f
            }
            if (fingerPoints.size >= 3 || wideTwoFinger) {
                multiFingerHold = true
                multiFingerClearSinceMs = 0L
            } else {
                if (multiFingerHold) {
                    if (fingerPoints.size <= 1) {
                        if (multiFingerClearSinceMs == 0L) multiFingerClearSinceMs = nowMs
                        if (nowMs - multiFingerClearSinceMs >= 120L || fingerPoints.isEmpty()) {
                            multiFingerHold = false
                            multiFingerClearSinceMs = 0L
                        }
                    } else {
                        multiFingerClearSinceMs = 0L
                    }
                }
            }

            // 4. 握持高度锚点记录：确认掌肉更新 lastPalmMs（影响 hasPalmContact 与掌侧投票）；
            //    静止边缘点只更新 left/rightGripY 高度时间戳，绝不刷新 lastPalmMs（防止环握四指被下游当成掌肉判右）
            if (palmPoints.isNotEmpty()) {
                val pp = palmPoints.maxByOrNull { it.major } ?: palmPoints.first()
                if (nowMs - lastPalmMs > 300L) forcePushNow = true
                lastPalmMs = nowMs
                palmYNorm = pp.yNorm.coerceIn(0f, 1f)
                palmIsLeft = pp.xNorm < 0.5f
                recordGripHeight(pp, nowMs)
                // 掌肉也是真实方向证据，必须刷新证据时间（v9）：旧版只更新 lastPalmMs，
                // 换手后只有掌根贴屏时证据年龄一直增长，最终被融合层当过期触控丢弃。
                lastEvidenceMs = nowMs
                if (fingerPoints.isEmpty()) {
                    // X/Y/时间原子更新，避免下游拿旧 X 配新时间做在线学习标签
                    lastTouchXNorm = pp.xNorm.coerceIn(0f, 1f)
                    lastTouchYNorm = pp.yNorm.coerceIn(0f, 1f)
                    lastTouchMs = nowMs
                }
                if (!multiFingerHold && fingerPoints.size <= 1 && nowMs - lastPalmAccMs >= 80L) {
                    lastPalmAccMs = nowMs
                    palmSideAcc.add(if (palmIsLeft) -0.85f else 0.85f, 0.45f, nowMs)
                }
                dirtyForPush = true
            } else {
                if (passiveEdgePoints.isNotEmpty()) {
                    for (ep in passiveEdgePoints) recordGripHeight(ep, nowMs)
                    dirtyForPush = true
                }
                if (nowMs - lastPalmMs > 450L) lastPalmAccMs = 0L
            }

            // 5. 多指抑制分支：清理轨迹不计分
            if (multiFingerHold) {
                for ((_, tr) in traces) tr.suppressed = true
                traces.clear()
                primarySlot = -1
                dirtyForPush = true
                return
            }

            // 6. 清理已经离开的 slot 轨迹（支持“拇指抬起但掌肉还在屏上”场景下正确结算拇指轨迹！）
            val currentFingerSlots = HashSet<Int>()
            for (fp in fingerPoints) currentFingerSlots.add(fp.slot)
            val traceIt = traces.entries.iterator()
            while (traceIt.hasNext()) {
                val entry = traceIt.next()
                if (entry.key !in currentFingerSlots) {
                    val tr = entry.value
                    if (!tr.suppressed) finalizeTrace(tr, nowMs)
                    traceIt.remove()
                }
            }

            // 7. 全部非掌指抬起：清空主指并立即推送（修复旧版慢抬手不推送 liveTouchActive 变化的问题）
            if (thumbFingerPoints.isEmpty()) {
                if (hadActiveTrace || primarySlot != -1) {
                    dirtyForPush = true
                    forcePushNow = true
                }
                primarySlot = -1
                return
            }

            // 8. 逐指更新轨迹（主指微段特征实时计分）
            val prevPrimarySlot = primarySlot
            var primaryFound: RawTouchPoint? = null
            for (p in thumbFingerPoints) {
                val trace = traces[p.slot]
                val tp = TimedPoint(
                    xPx = p.xNorm * screenWidthPx,
                    yPx = p.yNorm * screenHeightPx,
                    xNorm = p.xNorm.coerceIn(0f, 1f),
                    yNorm = p.yNorm.coerceIn(0f, 1f),
                    major = p.major,
                    tMs = nowMs
                )

                if (trace == null) {
                    val nt = FingerTrace(p.slot, p.trackingId)
                    nt.points.add(tp)
                    traces[p.slot] = nt
                    forcePushNow = true
                    if (primarySlot == -1) primarySlot = p.slot
                } else {
                    val last = trace.points.lastOrNull()
                    // 同 slot 瞬间大跳（>22% 屏宽）或 trackingId 变更且无抬起事件：视为上一指未正常结束的换指，结算旧轨迹另起新轨迹
                    if (last != null && (abs(p.xNorm - last.xNorm) > 0.22f || (trace.trackingId != p.trackingId && p.trackingId >= 0))) {
                        finalizeTrace(trace, nowMs)
                        trace.points.clear()
                        trace.segStartIndex = 0
                        trace.segDirectionY = 0
                        trace.lastModelX = -1f
                        trace.lastModelY = -1f
                        trace.trackingId = p.trackingId
                        trace.points.add(tp)
                    } else if (last == null || manhattanPx(tp, last) >= screenWidthPx * 0.0008f || nowMs - last.tMs >= 65L) {
                        if (trace.points.size >= 160) {
                            trace.points.removeAt(0)
                            if (trace.segStartIndex > 0) trace.segStartIndex--
                        }
                        trace.points.add(tp)
                        if (trace.points.size - trace.segStartIndex >= 3) {
                            detectSubTraceSplit(trace, nowMs)
                        }
                    }
                    if (primarySlot !in traces.keys) primarySlot = p.slot
                }

                if (primaryFound == null || p.slot == primarySlot) {
                    primaryFound = p
                }
            }
            if (primarySlot !in traces.keys || primaryFound == null) {
                primarySlot = thumbFingerPoints.first().slot
                primaryFound = thumbFingerPoints.first()
            }
            // 主指切换（例如换手或拇指换指）时清掉上一根手指的实时模型分，避免跨指串向
            if (prevPrimarySlot != -1 && primarySlot != -1 && prevPrimarySlot != primarySlot) {
                liveModelAcc.clear()
            }

            // 9. 更新最近触点与配对标定原始坐标（仅主指、过滤状态栏与底部导航热区）
            val pf = primaryFound
            val rawIdx = effectivePoints.indexOfFirst { it.slot == pf.slot && it.trackingId == pf.trackingId }
            val rawMatch = if (rawIdx in points.indices) points[rawIdx] else null
            if (rawMatch != null) {
                lastRawInputXNorm = rawMatch.xNorm.coerceIn(0f, 1f)
                lastRawInputYNorm = rawMatch.yNorm.coerceIn(0f, 1f)
                lastRawInputTimeMs = nowMs
            }
            if (pf.yNorm in 0.06f..0.965f) {
                lastTouchXNorm = pf.xNorm.coerceIn(0f, 1f)
                lastTouchYNorm = pf.yNorm.coerceIn(0f, 1f)
                lastTouchMs = nowMs
                lastEvidenceMs = nowMs
            }
            val pTrace = traces[primarySlot]
            if (pTrace != null && nowMs - pTrace.lastMicroMs >= 85L) {
                pTrace.lastMicroMs = nowMs
                computeLiveMicroScore(pTrace, pf, nowMs)
            }
            totalTouchFrames++
            dirtyForPush = true
        }
    }

    private fun computeLiveMicroScore(trace: FingerTrace, current: RawTouchPoint, nowMs: Long) {
        val pts = trace.points
        if (pts.isEmpty()) return

        // 近 420ms 时间窗用于运动特征；位置均值即便手指停住也取最近若干点保持持续稳定输出
        val recentByTime = pts.filter { nowMs - it.tMs <= 420L }.takeLast(28)
        val posPts = if (recentByTime.size >= 2) recentByTime else pts.takeLast(10)

        var wSum = 0.0
        var wxSum = 0.0
        for (p in posPts) {
            val ageMs = (nowMs - p.tMs).coerceAtLeast(0L).toDouble()
            val w = 1.0 / (1.0 + ageMs / 180.0)
            wSum += w
            wxSum += p.xNorm.toDouble() * w
        }
        if (wSum <= 0.0) return
        val meanXNorm = (wxSum / wSum).toFloat()
        val meanYNorm = posPts.map { it.yNorm }.average().toFloat()
        // 实时位置方向：参数标定曲线 + 内置数据集二维概率表查表各占一半（数据集直接参与实时判定）
        val ds = activeBundledModel
        val microDir = if (ds != null) {
            (0.50f * TouchCalibrationModel.positionDirection(meanXNorm) + 0.50f * ds.liveTableDir(meanXNorm, meanYNorm)).coerceIn(-1f, 1f)
        } else {
            TouchCalibrationModel.positionDirection(meanXNorm)
        }

        // 运动幅度越大，单次样本权重略高；静止按压也给足基础权重，保证「手放在哪边哪边就强」
        val spanX = if (posPts.size >= 2) (posPts.maxOf { it.xPx } - posPts.minOf { it.xPx }) else 0f
        val motionBonus = (spanX / (screenWidthPx * 0.10f)).coerceIn(0f, 1f) * 0.45f
        liveXAcc.add(microDir, 0.90f + motionBonus, nowMs)

        // 拇指贴近屏幕边缘外侧 15% 时的握持侧向弱证据
        if (meanXNorm < 0.15f || meanXNorm > 0.85f) {
            edgeSideAcc.add(microDir, 0.32f, nowMs)
        }

        // 灵序模型实时微窗打分：滑动途中每 ~110ms 结算近 0.75s 轨迹，让模型在抬手前就主导方向。
        // 注意：只有自上次打分以来触点又前进了 >=1.2% 屏宽才再次计票，避免手指停住/微抖时把同一窗反复刷满权重。
        if (HandModelModeRegistry.mode != HandModelMode.CLASSIC && nowMs - trace.lastModelMs >= 110L) {
            trace.lastModelMs = nowMs
            val m = activeLingSeqModel
            if (m != null) {
                val win = pts.filter { nowMs - it.tMs <= 750L }.takeLast(26)
                if (win.size >= 6) {
                    val ws = win.first()
                    val we = win.last()
                    val span = kotlin.math.hypot((we.xPx - ws.xPx).toDouble(), (we.yPx - ws.yPx).toDouble()).toFloat()
                    val sinceLast = if (trace.lastModelX >= 0f) {
                        kotlin.math.hypot((we.xPx - trace.lastModelX).toDouble(), (we.yPx - trace.lastModelY).toDouble()).toFloat()
                    } else Float.MAX_VALUE
                    if (span >= screenWidthPx * 0.03f && sinceLast >= screenWidthPx * 0.012f) {
                        val wxs = FloatArray(win.size) { win[it].xNorm }
                        val wys = FloatArray(win.size) { win[it].yNorm }
                        try {
                            val wScore = m.scoreScreenNormalized(wxs, wys, screenWidthPx, screenHeightPx).directionScore
                            liveModelAcc.add(wScore, 0.85f, nowMs)
                            trace.lastModelX = we.xPx
                            trace.lastModelY = we.yPx
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }

        // 平滑更新拇指 Y EMA（非键盘/状态栏区，按左右侧独立维护）
        if (current.yNorm in 0.14f..0.94f) {
            updateThumbEma(current.yNorm, nowMs, blend = 0.20f, xNorm = current.xNorm)
        }
        lastEvidenceMs = nowMs
    }

    private fun finalizeTrace(trace: FingerTrace, nowMs: Long) {
        val pts = trace.points
        if (pts.size < 2 || trace.suppressed) return
        val first = pts.first()
        val last = pts.last()
        val durMs = (nowMs - first.tMs).coerceAtLeast(0L)
        val dx = last.xPx - first.xPx
        val dy = last.yPx - first.yPx
        val chord = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        // 点击或拇指驻留（放宽到 4.5% 屏宽、1.6s 内）：单手握持时常按住微漂 0.6s 再抬手，旧版漏算点击导致左手信号流失
        val isTapOrHold = chord < screenWidthPx * 0.045f && durMs <= 1600L
        if (isTapOrHold) {
            val refY = first.yNorm
            if (refY in 0.06f..0.96f) {
                val meanX = pts.map { it.xNorm }.average().toFloat()
                val ds = activeBundledModel
                val cDir = if (ds != null) {
                    (0.80f * ds.clickScore(meanX) + 0.20f * TouchCalibrationModel.clickDirection(meanX)).coerceIn(-1f, 1f)
                } else {
                    TouchCalibrationModel.clickDirection(meanX)
                }
                clickXAcc.add(cDir, 1.60f, nowMs)
                updateThumbEma(refY, nowMs, blend = 0.32f, xNorm = meanX)
                lastEvidenceMs = nowMs
                dirtyForPush = true
                forcePushNow = true
            }
            return
        }

        if (trace.segStartIndex < pts.size - 1) {
            submitSegment(pts.subList(trace.segStartIndex, pts.size), nowMs)
        } else if (trace.segStartIndex == pts.size - 1 && pts.size >= 3) {
            // 尾段已在反转点结算过的情况无需重复提交
        }
    }

    private fun detectSubTraceSplit(trace: FingerTrace, nowMs: Long) {
        if (trace.segStartIndex >= trace.points.size - 1) return
        val anchor = trace.points[trace.segStartIndex]
        val cur = trace.points.last()
        val dy = cur.yPx - anchor.yPx
        val thresholdPx = screenHeightPx * 0.012f

        val dir = when {
            dy < -thresholdPx -> -1
            dy > thresholdPx -> 1
            else -> 0
        }
        if (dir != 0) {
            if (trace.segDirectionY != 0 && dir != trace.segDirectionY) {
                val seg = trace.points.subList(trace.segStartIndex, trace.points.size - 1).toList()
                submitSegment(seg, nowMs)
                trace.segStartIndex = (trace.points.size - 2).coerceAtLeast(0)
                trace.segDirectionY = dir
            } else if (trace.segDirectionY == 0) {
                trace.segDirectionY = dir
            }
        }
    }

    private fun submitSegment(seg: List<TimedPoint>, nowMs: Long) {
        if (seg.size < 3) return
        val start = seg.first()
        val end = seg.last()
        if (start.yNorm < 0.06f || start.yNorm > 0.96f) return
        if (end.yNorm > 0.975f) return

        val dx = end.xPx - start.xPx
        val dy = end.yPx - start.yPx
        val length = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val minChord = max(screenWidthPx * 0.028f, screenHeightPx * 0.018f)
        if (length < minChord) return

        val startDir = TouchCalibrationModel.scrollDirection(start.xNorm)
        val meanXNorm = seg.map { it.xNorm }.average().toFloat()
        val meanDir = TouchCalibrationModel.scrollDirection(meanXNorm)
        startXAcc.add(startDir, 0.85f, nowMs)
        meanXAcc.add(meanDir, 1.25f, nowMs)

        // 子轨迹投票：按设置页的模型选择（HandModelModeRegistry）决定用哪个模型。
        // LING_SEQ（默认）= 灵序时序几何模型，直接输入原始有序 (xNorm, yNorm) 点列，内部自动换算物理屏宽尺度；
        // BLEND = 灵序 0.70 + 经典内置模型 0.30；CLASSIC = 经典模型；旧枚举 NEW_LR 仅保留兼容，也导向灵序。
        // 灵序尚未在后台加载完成时自动回退经典模型/位置先验，保证冷启动前几秒触控通道不丢证据。
        val feats16 = extractSegmentFeatures16(seg)
        val lrScore = HandLrModel.directionScore(feats16)
        val ds = activeBundledModel
        val classicScore: Float? = ds?.segmentScore(feats16)
        val lingSeqScore: Float? = activeLingSeqModel?.let { m ->
            val xs = FloatArray(seg.size) { seg[it].xNorm }
            val ys = FloatArray(seg.size) { seg[it].yNorm }
            try {
                m.scoreScreenNormalized(xs, ys, screenWidthPx, screenHeightPx).directionScore
            } catch (_: Throwable) {
                null
            }
        }
        val segScore = when (HandModelModeRegistry.mode) {
            HandModelMode.LING_SEQ -> lingSeqScore ?: classicScore ?: lrScore
            HandModelMode.BLEND -> when {
                lingSeqScore != null && classicScore != null ->
                    (0.70f * lingSeqScore + 0.30f * classicScore).coerceIn(-1f, 1f)
                lingSeqScore != null -> lingSeqScore
                else -> classicScore ?: lrScore
            }
            HandModelMode.CLASSIC -> classicScore ?: (lingSeqScore ?: lrScore)
            HandModelMode.NEW_LR -> lingSeqScore ?: classicScore ?: lrScore
        }
        segModelAcc.add(segScore, 1.5f, nowMs)

        if (start.yNorm in 0.14f..0.94f) {
            val meanY = seg.map { it.yNorm }.average().toFloat()
            updateThumbEma(start.yNorm * 0.35f + meanY * 0.65f, nowMs, blend = 0.26f, xNorm = meanXNorm)
        }

        // 斜率 m=dy/dx 在竖直滑附近发散（实测数据重尾噪声且方向不单调），不再计入方向分
        if (abs(dx) >= screenWidthPx * 0.05f) {
            val m = dy / dx
            slopeAcc.add((-m * 0.2f).coerceIn(-1f, 1f), 0.10f, nowMs)
        }

        // 真实数据中纵滑弧线在左右手间均值几乎一致（均约 -0.056），仅保留极小权重避免噪声盖过位置主证据
        if (abs(dy) > abs(dx) * 1.05f && abs(dy) >= screenHeightPx * 0.018f) {
            val arcScore = computeSignedArcScore(seg, length)
            arcAcc.add(arcScore, 0.40f, nowMs)
        }

        lastEvidenceMs = max(lastEvidenceMs, nowMs)
        dirtyForPush = true
        forcePushNow = true
    }

    /**
     * 有符号叉积曲率：将屏幕像素坐标 (x, y向下) 映射为标准数学坐标 (x, -y 向上)，
     * 计算相邻重采样切向量的有符号叉积和 C = Σ (v_i × v_{i+1})，C > 0 为逆时针（按规格书对应右手 +），C < 0 为顺时针（左手 -）。
     */
    private fun computeSignedArcScore(seg: List<TimedPoint>, chordLength: Float): Float {
        val samples = resampleUniform(seg, 9)
        if (samples.size < 3) return 0f
        var crossSum = 0.0
        var prevVx = (samples[1].xPx - samples[0].xPx).toDouble()
        var prevVy = -(samples[1].yPx - samples[0].yPx).toDouble()
        for (i in 1 until samples.size - 1) {
            val vx = (samples[i + 1].xPx - samples[i].xPx).toDouble()
            val vy = -(samples[i + 1].yPx - samples[i].yPx).toDouble()
            crossSum += prevVx * vy - prevVy * vx
            prevVx = vx
            prevVy = vy
        }
        val turnMetric = crossSum / (chordLength.toDouble() * chordLength.toDouble())
        return tanh(turnMetric * 6.5).toFloat().coerceIn(-1f, 1f)
    }

    fun getFeatureData(nowMs: Long): TouchFeatureData {
        synchronized(lock) {
            clearModelAccumulatorsIfModeChanged()
            if (keyboardVisible) {
                // 键盘期间持续让旧记忆按秒衰减
                val ref = max(nowMs, lastEvidenceMs)
                clickXAcc.scale(0.97f, ref)
                segModelAcc.scale(0.97f, ref)
                meanXAcc.scale(0.97f, ref)
                startXAcc.scale(0.97f, ref)
                arcAcc.scale(0.97f, ref)
                slopeAcc.scale(0.97f, ref)
                liveXAcc.scale(0.90f, ref)
                liveModelAcc.scale(0.90f, ref)
                palmSideAcc.scale(0.94f, ref)
                edgeSideAcc.scale(0.94f, ref)
                return TouchFeatureData(
                    keyboardFiltered = true,
                    timestampMs = nowMs,
                    totalTouchFrames = totalTouchFrames
                )
            }

            val arc = arcAcc.value(nowMs)
            val arcW = arcAcc.weight(nowMs)
            val clickX = clickXAcc.value(nowMs)
            val clickW = clickXAcc.weight(nowMs)
            val meanX = meanXAcc.value(nowMs)
            val meanW = meanXAcc.weight(nowMs)
            val startX = startXAcc.value(nowMs)
            val startW = startXAcc.weight(nowMs)
            val liveX = liveXAcc.value(nowMs)
            val liveW = liveXAcc.weight(nowMs)
            val slope = slopeAcc.value(nowMs)
            val slopeW = slopeAcc.weight(nowMs)
            val palmSide = palmSideAcc.value(nowMs)
            val palmW = palmSideAcc.weight(nowMs)
            val edgeSide = edgeSideAcc.value(nowMs)
            val edgeW = edgeSideAcc.weight(nowMs)

            // X 偏置合成：实时位置与点击/驻留权重最高（均已通过真实数据标定）
            val xNum = liveX * liveW * 1.50 + clickX * clickW * 1.40 + meanX * meanW * 1.20 + startX * startW * 0.70
            val xDen = liveW * 1.50 + clickW * 1.40 + meanW * 1.20 + startW * 0.70
            val xBiasScore = if (xDen > 1e-5) (xNum / xDen).toFloat().coerceIn(-1f, 1f) else 0f

            val segM = segModelAcc.value(nowMs).toFloat()
            val segMW = segModelAcc.weight(nowMs).toFloat()
            val liveM = liveModelAcc.value(nowMs).toFloat()
            val liveMW = liveModelAcc.weight(nowMs).toFloat()
            val xEffW = liveW * 1.50 + clickW * 1.40 + meanW * 1.20 + startW * 0.70

            val rawDir: Float
            val evidenceMass: Float
            when (HandModelModeRegistry.mode) {
                HandModelMode.LING_SEQ -> {
                    // 灵序模式自适应权重：
                    // - 纯点击/无位移时模型无输出，位置与点击先验保持原强度，确保点按 100ms 级响应；
                    // - 一旦产生灵序轨迹模型分，位置先验权重平滑退居次要，由时序几何模型主导方向判定。
                    val modelEvidence = segMW * 1.4 + liveMW * 1.6
                    val posScale = 1.35f / (1.0f + modelEvidence * 2.0f)
                    val xW = xEffW * posScale
                    val segW = segMW * (2.0f + modelEvidence * 0.35f)
                    val liveMWgt = liveMW * (1.8f + modelEvidence * 0.25f)
                    val palmWgt = palmW * 0.50
                    val edgeWgt = edgeW * 0.20
                    val dirNum = xBiasScore * xW + segM * segW + liveM * liveMWgt +
                        palmSide * palmWgt + edgeSide * edgeWgt + arc * arcW * 0.05
                    val dirDen = xW + segW + liveMWgt + palmWgt + edgeWgt + arcW * 0.05
                    rawDir = if (dirDen > 1e-5) (dirNum / dirDen).toFloat() else 0f
                    evidenceMass = (
                        liveW * (0.55f + 0.9f * (posScale / 1.35f)) +
                            clickW * 1.15f + meanW * 0.85f + startW * 0.45f +
                            segMW * 2.2f + liveMW * 2.0f + palmW * 0.80f + arcW * 0.12f + edgeW * 0.30f
                        ).toFloat()
                }
                HandModelMode.BLEND -> {
                    val xW = xEffW * 0.95
                    val segW = segMW * 3.0
                    val liveMWgt = liveMW * 1.8
                    val dirNum = xBiasScore * xW + segM * segW + liveM * liveMWgt +
                        palmSide * palmW * 0.50 + edgeSide * edgeW * 0.20 + arc * arcW * 0.04
                    val dirDen = xW + segW + liveMWgt + palmW * 0.50 + edgeW * 0.20 + arcW * 0.04
                    rawDir = if (dirDen > 1e-5) (dirNum / dirDen).toFloat() else 0f
                    evidenceMass = (
                        liveW * 1.10 + clickW * 0.95 + meanW * 0.85 + startW * 0.45 +
                            segMW * 1.9 + liveMW * 1.4 + palmW * 0.80 + arcW * 0.12 + edgeW * 0.30
                        ).toFloat()
                }
                else -> {
                    // CLASSIC / 旧兼容：保持原公式不变
                    val xW = xEffW * 1.35
                    val segW = segMW * 1.9f
                    val dirNum = xBiasScore * xW + segM * segW +
                        palmSide * palmW * 0.60 + edgeSide * edgeW * 0.22 + arc * arcW * 0.05
                    val dirDen = xW + segW + palmW * 0.60 + edgeW * 0.22 + arcW * 0.05
                    rawDir = if (dirDen > 1e-5) (dirNum / dirDen).toFloat() else 0f
                    evidenceMass = (
                        liveW * 1.45 + clickW * 1.20 + meanW * 1.05 + startW * 0.55 +
                            segMW * 1.35 + palmW * 0.90 + arcW * 0.15 + edgeW * 0.35
                        ).toFloat()
                }
            }

            val shrink = evidenceMass / (evidenceMass + 0.35f)
            var directionScore = (rawDir * shrink).coerceIn(-1f, 1f)
            var confidence = (1.0 - exp((-evidenceMass / 2.0).toDouble())).toFloat()

            val ageSinceEvidence = if (lastEvidenceMs > 0L) (nowMs - lastEvidenceMs).coerceAtLeast(0L) else Long.MAX_VALUE
            if (ageSinceEvidence > 1200L && ageSinceEvidence != Long.MAX_VALUE) {
                val extraDecay = exp(-(ageSinceEvidence - 1200L).toDouble() / 5500.0).toFloat()
                confidence *= extraDecay
            }
            if (ageSinceEvidence > 2000L && ageSinceEvidence != Long.MAX_VALUE) {
                directionScore *= exp(-(ageSinceEvidence - 2000L).toDouble() / 9000.0).toFloat()
            }

            // 即时方向与实时高度（仅手指当前在屏时非零/有效）
            val primaryTrace = traces[primarySlot]
            val candidatePoint = primaryTrace?.points?.lastOrNull()
            val livePoint: TimedPoint? = if (candidatePoint != null && nowMs - candidatePoint.tMs <= 200L) candidatePoint else null
            val liveActive = livePoint != null
            var instantDir = 0f
            if (livePoint != null) {
                val baseInstant = TouchCalibrationModel.positionDirection(livePoint.xNorm)
                instantDir = if (palmPointsFresh(nowMs) && palmSideAcc.weight(nowMs) > 0.2) {
                    val palmDirNow = if (palmIsLeft) -1f else 1f
                    (baseInstant * 0.90f + palmDirNow * 0.10f).coerceIn(-1f, 1f)
                } else baseInstant
            }

            val palmFresh = palmPointsFresh(nowMs)
            val emaFresh = thumbEmaYNorm >= 0f && (nowMs - lastThumbEmaMs <= 15000L)
            val leftEmaFresh = leftThumbEmaYNorm >= 0f && (nowMs - lastLeftThumbEmaMs <= 20000L)
            val rightEmaFresh = rightThumbEmaYNorm >= 0f && (nowMs - lastRightThumbEmaMs <= 20000L)
            val leftGripFresh = leftGripYNorm >= 0f && leftGripLastMs > 0L && (nowMs - leftGripLastMs <= 6000L)
            val rightGripFresh = rightGripYNorm >= 0f && rightGripLastMs > 0L && (nowMs - rightGripLastMs <= 6000L)

            return TouchFeatureData(
                directionScore = if (confidence > 0.015f) directionScore else 0f,
                confidence = confidence.coerceIn(0f, 1f),
                instantDirectionScore = instantDir,
                palmDirectionScore = palmSide.coerceIn(-1f, 1f),
                arcScore = arc,
                xBiasScore = xBiasScore,
                slopeScore = slope,
                thumbEmaYNorm = if (emaFresh) thumbEmaYNorm else -1f,
                thumbLiveYNorm = livePoint?.yNorm ?: -1f,
                hasPalmContact = palmFresh,
                palmYNorm = palmYNorm,
                palmIsLeft = palmIsLeft,
                palmLastMs = lastPalmMs,
                liveTouchActive = liveActive,
                multiFingerSuppressed = multiFingerHold,
                validSampleCount = (evidenceMass * 2.5f).toInt(),
                evidenceTimestampMs = lastEvidenceMs,
                timestampMs = nowMs,
                keyboardFiltered = false,
                lastTouchXNorm = if (nowMs - lastTouchMs <= 6000L) lastTouchXNorm else -1f,
                lastTouchYNorm = if (nowMs - lastTouchMs <= 6000L) lastTouchYNorm else -1f,
                lastTouchElapsedMs = lastTouchMs,
                totalTouchFrames = totalTouchFrames,
                rawXNorm = lastRawInputXNorm,
                rawYNorm = lastRawInputYNorm,
                rawInputTimeMs = lastRawInputTimeMs,
                leftGripYNorm = if (leftGripFresh) leftGripYNorm else -1f,
                rightGripYNorm = if (rightGripFresh) rightGripYNorm else -1f,
                leftGripLastMs = if (leftGripFresh) leftGripLastMs else 0L,
                rightGripLastMs = if (rightGripFresh) rightGripLastMs else 0L,
                leftThumbEmaYNorm = if (leftEmaFresh) leftThumbEmaYNorm else -1f,
                rightThumbEmaYNorm = if (rightEmaFresh) rightThumbEmaYNorm else -1f
            )
        }
    }

    private fun recordGripHeight(p: RawTouchPoint, nowMs: Long) {
        if (p.yNorm !in 0.06f..0.965f) return
        val y = p.yNorm.coerceIn(0f, 1f)
        if (p.xNorm < 0.5f) {
            leftGripYNorm = if (leftGripYNorm < 0f || nowMs - leftGripLastMs > 4000L) y else leftGripYNorm * 0.45f + y * 0.55f
            leftGripLastMs = nowMs
        } else {
            rightGripYNorm = if (rightGripYNorm < 0f || nowMs - rightGripLastMs > 4000L) y else rightGripYNorm * 0.45f + y * 0.55f
            rightGripLastMs = nowMs
        }
    }

    private fun palmPointsFresh(nowMs: Long): Boolean =
        lastPalmMs > 0L && nowMs - lastPalmMs <= 3500L

    // 外侧 8% 边缘带用于识别边缘握持/环握接触（与 isQuietOuterEdge 保持完全一致的量程带）
    private fun isOuterEdgeX(xNorm: Float): Boolean = xNorm <= 0.08f || xNorm >= 0.92f

    /**
     * 确认掌肉：必须位于外侧边缘带且接触面积显著大于拇指基线。
     * 不再用「边缘静止 110ms」判定掌肉——左手握持时另外四指环握在右边缘，静止触点既不是右手掌肉也不该打断左手拇指。
     */
    private fun isConfirmedPalmPoint(p: RawTouchPoint): Boolean {
        if (!isOuterEdgeX(p.xNorm)) return false
        if (p.yNorm < 0.06f || p.yNorm > 0.96f) return false
        if (p.major <= 0) return false

        val interiorBase = interiorMedianMajor()
        if (interiorBase >= 3.0) {
            val threshold = max(interiorBase * 1.35, interiorBase + 4.0)
            if (p.major >= threshold) return true
        } else if (p.major >= 26) {
            // 尚未采到屏幕内部拇指基线时的绝对大面积兜底（正常拇指 major 通常 5–15，掌肉垫可达 25–60）
            return true
        }
        return false
    }

    /**
     * 静止边缘锚点：位于外侧 8% 边缘带且 110ms 内几乎不动。可能是掌根也可能是环握的四指指腹，
     * 因此只用来记录握持高度 Y 与排除出多指打字抑制，不投左右手方向票，也不计入 lastTouchXNorm。
     */
    private fun isQuietOuterEdge(p: RawTouchPoint): Boolean {
        if (!isOuterEdgeX(p.xNorm)) return false
        if (p.yNorm < 0.06f || p.yNorm > 0.96f) return false
        val es = edgeSamples[p.slot] ?: return false
        val xSpan = es.maxX - es.minX
        val ySpan = es.maxY - es.minY
        return xSpan <= 0.025f && ySpan <= 0.035f
    }

    private fun interiorMedianMajor(): Double = medianOf(interiorMajorHistory)

    private fun overallMedianMajor(): Double = medianOf(overallMajorHistory)

    private fun medianOf(deque: ArrayDeque<Int>): Double {
        if (deque.isEmpty()) return 0.0
        val s = deque.sorted()
        return s[s.size / 2].toDouble()
    }

    private fun updateThumbEma(yNorm: Float, nowMs: Long, blend: Float, xNorm: Float = 0.5f) {
        val y = yNorm.coerceIn(0.05f, 0.96f)
        if (thumbEmaYNorm < 0f || nowMs - lastThumbEmaMs > 15000L) {
            thumbEmaYNorm = y
        } else {
            thumbEmaYNorm = thumbEmaYNorm * (1f - blend) + y * blend
        }
        lastThumbEmaMs = nowMs

        if (xNorm <= 0.46f) {
            leftThumbEmaYNorm = if (leftThumbEmaYNorm < 0f || nowMs - lastLeftThumbEmaMs > 20000L) y else leftThumbEmaYNorm * (1f - blend) + y * blend
            lastLeftThumbEmaMs = nowMs
        } else if (xNorm >= 0.54f) {
            rightThumbEmaYNorm = if (rightThumbEmaYNorm < 0f || nowMs - lastRightThumbEmaMs > 20000L) y else rightThumbEmaYNorm * (1f - blend) + y * blend
            lastRightThumbEmaMs = nowMs
        }
    }

    /**
     * 16 维子轨迹特征：与训练脚本 tools/build_hand_model.py 中的 seg_features 公式严格一致。
     */
    private fun extractSegmentFeatures16(seg: List<TimedPoint>): FloatArray {
        val n = seg.size
        val xs = FloatArray(n) { seg[it].xNorm }
        val ys = FloatArray(n) { seg[it].yNorm }
        val x0 = xs[0]
        val xEnd = xs[n - 1]
        var sumX = 0f
        for (v in xs) sumX += v
        val mx = sumX / n
        val xMin = xs.minOrNull() ?: x0
        val xMax = xs.maxOrNull() ?: x0
        val dx = xEnd - x0
        val dy = ys[n - 1] - ys[0]
        val h = max(1, n / 2)
        var sumSX = 0f
        var sumEX = 0f
        for (i in 0 until h) sumSX += xs[i]
        for (i in n - h until n) sumEX += xs[i]
        val sx = sumSX / h
        val ex = sumEX / h

        var length = 0.0
        for (i in 1 until n) {
            val vx = (xs[i] - xs[i - 1]).toDouble()
            val vy = (ys[i] - ys[i - 1]).toDouble()
            length += kotlin.math.sqrt(vx * vx + vy * vy)
        }
        val chord = kotlin.math.sqrt((dx * dx + dy * dy).toDouble())
        val straight = if (length > 1e-5) (chord / length).toFloat() else 1f
        val xm = xs[n / 2]
        val ym = ys[n / 2]
        val cco = ((if (dy > 0f) 1.0 else -1.0) * (((x0 - xm) * (ys[n - 1] - ym) - (ys[0] - ym) * (xEnd - xm)).toDouble())) * 100.0

        var m2 = 0.0
        var m3 = 0.0
        for (x in xs) {
            val d = (x - mx).toDouble()
            m2 += d * d
            m3 += d * d * d
        }
        val varx = m2 / n
        val skewx = (m3 / n) / (Math.pow(varx, 1.5) + 1e-9)

        return floatArrayOf(
            x0, mx, xEnd, xMin, xMax,
            dx, dy, sx, ex, ex - sx,
            (length * 4.0).coerceAtMost(2.0).toFloat(), straight,
            cco.toFloat(), skewx.toFloat().coerceIn(-2f, 2f),
            ys[0], ys[n - 1]
        )
    }

    private fun manhattanPx(a: TimedPoint, b: TimedPoint): Float = abs(a.xPx - b.xPx) + abs(a.yPx - b.yPx)

    private fun resampleUniform(src: List<TimedPoint>, targetCount: Int): List<TimedPoint> {
        if (src.size <= targetCount) return src
        val out = ArrayList<TimedPoint>(targetCount)
        for (i in 0 until targetCount) {
            val idx = (i.toFloat() / (targetCount - 1) * (src.lastIndex)).toInt().coerceIn(0, src.lastIndex)
            out.add(src[idx])
        }
        return out
    }
}
