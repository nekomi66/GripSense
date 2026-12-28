package com.gripsense.caller.engine

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 触控原始归一化坐标到屏幕归一化坐标的校正变换（纯 Kotlin）。
 *
 * 处理三类常见内核触控坐标问题：
 * 1. swapAxes：部分内核面板/虚拟包装节点以横屏物理方向输出原始 X/Y，与竖屏显示轴对调；
 * 2. invertX / invertY：坐标轴方向与屏幕坐标方向相反；
 * 3. scaleX/offsetX、scaleY/offsetY：getevent 标称量程与真实触点量程不一致带来的缩放与偏移（如非对称线性漂移）。
 *
 * 变换顺序：先 swapAxes（交换输入 x/y），再按输出轴施加线性 scale/offset，再按反相开关做 (1-v)，最后钳位 [0,1]。
 */
data class TouchTransform(
    val swapAxes: Boolean = false,
    val invertX: Boolean = false,
    val invertY: Boolean = false,
    val scaleX: Float = 1f,
    val offsetX: Float = 0f,
    val scaleY: Float = 1f,
    val offsetY: Float = 0f
) {
    val isIdentity: Boolean
        get() = !swapAxes && !invertX && !invertY &&
            abs(scaleX - 1f) < 1e-4f && abs(offsetX) < 1e-4f &&
            abs(scaleY - 1f) < 1e-4f && abs(offsetY) < 1e-4f

    fun apply(xNorm: Float, yNorm: Float): Pair<Float, Float> {
        val inX = if (swapAxes) yNorm else xNorm
        val inY = if (swapAxes) xNorm else yNorm
        val outX = (inX * scaleX + offsetX).let { if (invertX) 1f - it else it }
        val outY = (inY * scaleY + offsetY).let { if (invertY) 1f - it else it }
        return Pair(outX.coerceIn(0f, 1f), outY.coerceIn(0f, 1f))
    }

    fun keyString(): String =
        "$swapAxes|$invertX|$invertY|%.4f|%.4f|%.4f|%.4f".format(scaleX, offsetX, scaleY, offsetY)

    fun serialize(): String = "$swapAxes,$invertX,$invertY,$scaleX,$offsetX,$scaleY,$offsetY"

    companion object {
        fun deserialize(text: String?): TouchTransform {
            if (text.isNullOrBlank()) return TouchTransform()
            val parts = text.split(",")
            if (parts.size != 7) return TouchTransform()
            return try {
                TouchTransform(
                    swapAxes = parts[0].toBooleanStrict(),
                    invertX = parts[1].toBooleanStrict(),
                    invertY = parts[2].toBooleanStrict(),
                    scaleX = parts[3].toFloat(),
                    offsetX = parts[4].toFloat(),
                    scaleY = parts[5].toFloat(),
                    offsetY = parts[6].toFloat()
                )
            } catch (_: Throwable) {
                TouchTransform()
            }
        }
    }
}

/**
 * 原始触控流与 Android 框架精确触点坐标的配对自动标定器（纯 Kotlin，可单测）。
 *
 * 原理：用户在本 App 界面内触控时，Android 框架给出的触点归一化位置 (uiX, uiY) 是精确真值。
 * 与此同时 Shizuku 读取 /dev/input 得到原始归一化位置 (rawX, rawY)。把两者按时间戳配对：
 * - 先用 8 种二面体对称变换（恒等、对调 XY、X 反相、Y 反相及组合）计算平均欧氏误差，找出匹配最好且与次优有显著差距的候选；
 * - 若所有二面体对称误差都偏大（说明存在非 1 的缩放/非对称偏移），改用最小二乘线性回归拟合
 *   uiX = a*inX + b、uiY = c*inY + d，在回归误差小且斜率物理合理时采用线性变换；
 * - 同时要求样本分布覆盖一定宽度/高度范围（避免用户只在一个点反复点导致退化方程误拟合）。
 */
class TouchTransformCalibrator {

    private data class RawSample(val x: Float, val y: Float, val tMs: Long)
    private data class PairSample(val uiX: Float, val uiY: Float, val rawX: Float, val rawY: Float, val uiTimeMs: Long)

    private val rawSamples = ArrayDeque<RawSample>()
    private val pairs = ArrayList<PairSample>()
    private val lock = Any()

    fun addRawTouch(xNorm: Float, yNorm: Float, tMs: Long) {
        if (xNorm < 0f || yNorm < 0f) return
        synchronized(lock) {
            if (rawSamples.isNotEmpty() && tMs - rawSamples.last().tMs < 12L) {
                // 极密集的重复帧只更新最后一个位置，保持时间序列紧凑且高保真
                rawSamples.removeLast()
            }
            rawSamples.addLast(RawSample(xNorm, yNorm, tMs))
            while (rawSamples.size > 160) rawSamples.removeFirst()
            // 清理超过 1.5 秒的过期原始样本
            while (rawSamples.isNotEmpty() && tMs - rawSamples.first().tMs > 1500L) rawSamples.removeFirst()
        }
    }

    /**
     * 记录一次 Android 框架 UI 触点（建议 ACTION_DOWN 时调用）。
     */
    fun addUiTouch(uiXNorm: Float, uiYNorm: Float, uiTimeMs: Long): TouchTransform? {
        synchronized(lock) {
            // 找到时间差在 120ms 内最接近的原始触点样本（收紧窗口防把上一次远处触点配进来）
            var best: RawSample? = null
            var bestDt = Long.MAX_VALUE
            for (r in rawSamples) {
                val dt = abs(r.tMs - uiTimeMs)
                if (dt <= 120L && dt < bestDt) {
                    bestDt = dt
                    best = r
                }
            }
            val matched = best ?: return estimateLocked()
            // 若上一次 UI 触点距离本次过近（<120ms 连击抖动），替换上一个样本而非堆积
            if (pairs.isNotEmpty() && uiTimeMs - pairs.last().uiTimeMs < 120L) {
                pairs.removeAt(pairs.lastIndex)
            }
            pairs.add(PairSample(uiXNorm, uiYNorm, matched.x, matched.y, uiTimeMs))
            while (pairs.size > 10) pairs.removeAt(0)
            return estimateLocked()
        }
    }

    fun currentPairCount(): Int = synchronized(lock) { pairs.size }

    fun reset() {
        synchronized(lock) {
            pairs.clear()
            rawSamples.clear()
        }
    }

    private fun estimateLocked(): TouchTransform? {
        if (pairs.size < 5) return null

        val uiXMin = pairs.minOf { it.uiX }
        val uiXMax = pairs.maxOf { it.uiX }
        val uiYMin = pairs.minOf { it.uiY }
        val uiYMax = pairs.maxOf { it.uiY }
        val uiXSpread = uiXMax - uiXMin
        val uiYSpread = uiYMax - uiYMin

        // 恒等变换残差作为基准参照：非恒等变换必须「在两侧都有样本且显著优于恒等」才允许采用
        val identityErr = pairs.map { p ->
            hypotF(p.rawX - p.uiX, p.rawY - p.uiY)
        }.average().toFloat()
        if (identityErr < 0.035f && uiXSpread > 0.25f) return TouchTransform()

        // 覆盖度硬约束：必须横向覆盖屏幕左右两侧（min<0.25 且 max>0.75 且跨距≥0.35）且纵向有分布，
        // 否则绝不做 X 反相 / XY 对调 / 缩放拟合（根治「只在屏幕一侧点了几下就学出 invertX 并永久翻转左右」）
        val wellSpread = uiXSpread >= 0.35f && uiYSpread >= 0.20f && uiXMin < 0.25f && uiXMax > 0.75f
        if (!wellSpread) return null

        val symCandidates = listOf(
            TouchTransform(false, false, false),
            TouchTransform(false, true, false),
            TouchTransform(false, false, true),
            TouchTransform(false, true, true),
            TouchTransform(true, false, false),
            TouchTransform(true, true, false),
            TouchTransform(true, false, true),
            TouchTransform(true, true, true)
        )
        val symScores = symCandidates.map { t ->
            val meanErr = pairs.map { p ->
                val (tx, ty) = t.apply(p.rawX, p.rawY)
                val dx = (tx - p.uiX).toDouble()
                val dy = (ty - p.uiY).toDouble()
                sqrt(dx * dx + dy * dy).toFloat()
            }.average().toFloat()
            Pair(t, meanErr)
        }.sortedBy { it.second }

        val bestSym = symScores[0]
        val secondSym = symScores.getOrElse(1) { Pair(TouchTransform(), Float.MAX_VALUE) }

        // 0. 二面体近乎完美拟合且显著优于恒等时才采用（恒等完美拟合在上面已返回恒等）
        if (bestSym.second < 0.015f && identityErr > 0.08f) return bestSym.first

        val linearCandidates = ArrayList<Pair<TouchTransform, Float>>()
        if (uiXSpread > 0.30f && uiYSpread > 0.18f) {
            for (swap in listOf(false, true)) {
                val inXs = pairs.map { if (swap) it.rawY else it.rawX }
                val inYs = pairs.map { if (swap) it.rawX else it.rawY }
                val inXSpread = (inXs.maxOrNull() ?: 0f) - (inXs.minOrNull() ?: 0f)
                val inYSpread = (inYs.maxOrNull() ?: 0f) - (inYs.minOrNull() ?: 0f)
                if (inXSpread < 0.20f || inYSpread < 0.15f) continue

                val ux = linearFit(inXs, pairs.map { it.uiX }) ?: continue
                val uy = linearFit(inYs, pairs.map { it.uiY }) ?: continue
                // 原始坐标已按 getevent 标称量程归一化到 [0,1]，缩放倍率物理上接近 1（收紧到 0.75..1.35 防拟合噪声）
                if (abs(ux.first) !in 0.75f..1.35f || abs(uy.first) !in 0.75f..1.35f) continue

                val sx = abs(ux.first)
                val offX = if (ux.first >= 0f) ux.second else 1f - ux.second
                val invX = ux.first < 0f
                val sy = abs(uy.first)
                val offY = if (uy.first >= 0f) uy.second else 1f - uy.second
                val invY = uy.first < 0f
                // 对 TouchTransform 实际偏移量设限（斜率为负时截距≈1，对应 off≈0）
                if (offX !in -0.15f..0.15f || offY !in -0.15f..0.15f) continue

                val t = TouchTransform(swapAxes = swap, invertX = invX, invertY = invY, scaleX = sx, offsetX = offX, scaleY = sy, offsetY = offY)
                val err = pairs.map { p ->
                    val (tx, ty) = t.apply(p.rawX, p.rawY)
                    hypotF(tx - p.uiX, ty - p.uiY)
                }.average().toFloat()
                if (err < 0.05f) linearCandidates.add(Pair(t, err))
            }
        }
        linearCandidates.sortBy { it.second }
        val bestLin = linearCandidates.firstOrNull()

        // 非恒等候选必须显著优于恒等映射（误差下降 ≥ 0.05 且绝对误差足够小），否则宁可保持恒等也不翻转左右
        if (identityErr < 0.08f) return TouchTransform()

        if (bestLin != null && bestLin.second < identityErr - 0.05f &&
            (bestLin.second < bestSym.second - 0.015f || bestSym.second >= 0.08f)
        ) {
            return bestLin.first
        }

        if (bestSym.first.isIdentity) return TouchTransform()
        if (bestSym.second < 0.06f && bestSym.second < identityErr - 0.06f &&
            (secondSym.second - bestSym.second > 0.05f || bestSym.second < 0.03f)
        ) {
            return bestSym.first
        }

        return null
    }

    private fun linearFit(xs: List<Float>, ys: List<Float>): Pair<Float, Float>? {
        if (xs.size < 4) return null
        val meanX = xs.average()
        val meanY = ys.average()
        var num = 0.0
        var den = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - meanX
            num += dx * (ys[i] - meanY)
            den += dx * dx
        }
        if (den < 1e-6) return null
        val slope = num / den
        val intercept = meanY - slope * meanX
        if (!slope.isFinite() || !intercept.isFinite()) return null
        return Pair(slope.toFloat(), intercept.toFloat())
    }

    private fun hypotF(a: Float, b: Float): Float = sqrt((a * a + b * b).toDouble()).toFloat()
}
