package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh
import java.util.Locale
import kotlin.math.sqrt

/**
 * 用户专属左右手握姿传感器分类器（多模板 kNN，纯 Kotlin，无 Android 依赖，可单测与持久化）。
 *
 * 文献依据与为什么抛弃旧的「单一滚转角均值 EMA + 固定正反比」：
 * 1. Avery et al. (IHM 2019, "Holding Patterns: Detecting Handedness With A Moving Smartphone At Pickup")：
 *    通用静态阈值跨人接近随机（51.8%–62.5%）且明显偏向右手（右手召回 79.4% vs 左手 55.3%）；
 *    而用户专属模型只需每人每侧 2–5 个样本就能达到约 76%–83.6% 的左右手识别率。
 * 2. Löchtefeld et al. (MUM 2015)：kNN 对用户本人的传感器读数做近邻匹配可达 98.5%。
 * 3. Khargonkar et al. (ISEC 2025) 与 BB-MAS 实测数据：不同用户持机静态滚转角中位数在 -6°~+6° 之间重叠，
 *    同一人左右手差异常只有 3°~15°，因此：
 *    - 采用 kNN（k=min(3, 每侧样本数)）在多套个人握姿模板（坐姿、站姿、不同握高）中找最近邻，而不是只用一个全局均值角；
 *    - 显式速记/校准样本永久独立保存（online 学习绝不覆盖 explicit 模板）；
 *    - 在线学习按 dtSec 指数时间常数更新（修复旧版「每帧固定 alpha=0.03 在 50Hz 下 1 秒冲掉 80% 模板」的严重 bug）；
 *    - 处于两手决策中点、陌生姿态（离所有模板都远）或手机未平稳时，主动压低置信度弃权，不强行输出方向。
 */
class PosturePrototypeModel {

    data class PrototypeSnapshot(
        val leftRoll: Float,
        val leftPitch: Float,
        val rightRoll: Float,
        val rightPitch: Float,
        val leftWeight: Float,
        val rightWeight: Float,
        val leftSamplesData: String = "",
        val rightSamplesData: String = ""
    )

    private data class Sample(
        var roll: Float,
        var pitch: Float,
        var weight: Float,
        val explicit: Boolean
    )

    private val lock = Any()
    private val leftSamples = ArrayList<Sample>()
    private val rightSamples = ArrayList<Sample>()
    private var leftWeight: Double = 0.0
    private var rightWeight: Double = 0.0

    val isReady: Boolean
        get() = synchronized(lock) { computeIsReady() }

    private fun crossClassSeparation(): Float {
        if (leftSamples.isEmpty() || rightSamples.isEmpty()) return 0f
        val crossL = leftSamples.map { l ->
            rightSamples.minOf { r -> dist(l.roll, l.pitch, r.roll, r.pitch) }
        }.average().toFloat()
        val crossR = rightSamples.map { r ->
            leftSamples.minOf { l -> dist(r.roll, r.pitch, l.roll, l.pitch) }
        }.average().toFloat()
        return (crossL + crossR) * 0.5f
    }

    /**
     * 留一法（LOO）1-NN 局部可分率：检查每个样本离「同手最近邻」是否严格近于「对手最近邻」。
     * 与全局均值方差不同，多场景校准（坐姿/低头/举高/躺姿）即使跨场景倾角跨度大，
     * 只要每个场景内左右手局部可分，LOO 准确率仍为 100%，不会被误判为未就绪。
     */
    private fun leaveOneOutAccuracy(): Float {
        if (leftSamples.isEmpty() || rightSamples.isEmpty()) return 0f
        var correct = 0
        var total = 0
        for (i in leftSamples.indices) {
            val s = leftSamples[i]
            val dOpp = rightSamples.minOf { r -> dist(s.roll, s.pitch, r.roll, r.pitch) }
            val dSame = if (leftSamples.size >= 2) {
                var best = Float.MAX_VALUE
                for (j in leftSamples.indices) {
                    if (j == i) continue
                    val d = dist(s.roll, s.pitch, leftSamples[j].roll, leftSamples[j].pitch)
                    if (d < best) best = d
                }
                best
            } else {
                0f
            }
            if (dOpp >= 0.035f && dOpp > dSame) correct++
            total++
        }
        for (i in rightSamples.indices) {
            val s = rightSamples[i]
            val dOpp = leftSamples.minOf { l -> dist(s.roll, s.pitch, l.roll, l.pitch) }
            val dSame = if (rightSamples.size >= 2) {
                var best = Float.MAX_VALUE
                for (j in rightSamples.indices) {
                    if (j == i) continue
                    val d = dist(s.roll, s.pitch, rightSamples[j].roll, rightSamples[j].pitch)
                    if (d < best) best = d
                }
                best
            } else {
                0f
            }
            if (dOpp >= 0.035f && dOpp > dSame) correct++
            total++
        }
        return if (total > 0) correct.toFloat() / total.toFloat() else 0f
    }

    private fun computeIsReady(): Boolean {
        if (leftSamples.isEmpty() || rightSamples.isEmpty()) return false
        val weightsOk = (leftWeight >= 0.25 && rightWeight >= 0.25) || hasExplicitBothLocked()
        if (!weightsOk) return false
        val separation = crossClassSeparation()
        if (separation < 0.035f) return false
        return leaveOneOutAccuracy() >= 0.70f
    }

    /**
     * 校准质量分 0..100；样本不足返回 -1（界面显示「数据不足」而非假分）。
     * 结合跨类近邻分离度与留一法局部可分率，兼容单场景与多场景校准。
     */
    fun calibrationQuality(): Int = synchronized(lock) {
        if (leftSamples.isEmpty() || rightSamples.isEmpty()) return@synchronized -1
        val separation = crossClassSeparation()
        val loo = leaveOneOutAccuracy()
        val sepScore = ((separation - 0.02f) / 0.14f).coerceIn(0f, 1f)
        val combined = sepScore * 0.55f + loo * 0.45f
        (combined * 100f).toInt().coerceIn(5, 100)
    }

    private fun hasExplicitBothLocked(): Boolean =
        leftSamples.any { it.explicit } && rightSamples.any { it.explicit }

    fun restore(snap: PrototypeSnapshot?) {
        if (snap == null) return
        synchronized(lock) {
            leftSamples.clear()
            rightSamples.clear()
            leftSamples.addAll(parseSamples(snap.leftSamplesData))
            rightSamples.addAll(parseSamples(snap.rightSamplesData))
            if (leftSamples.isEmpty() && snap.leftWeight >= 0.25f && snap.leftRoll.isFinite() && snap.leftPitch.isFinite()) {
                leftSamples.add(Sample(snap.leftRoll, snap.leftPitch, snap.leftWeight, false))
            }
            if (rightSamples.isEmpty() && snap.rightWeight >= 0.25f && snap.rightRoll.isFinite() && snap.rightPitch.isFinite()) {
                rightSamples.add(Sample(snap.rightRoll, snap.rightPitch, snap.rightWeight, false))
            }
            leftWeight = max(snap.leftWeight.toDouble(), leftSamples.sumOf { it.weight.toDouble() }.coerceAtMost(40.0))
            rightWeight = max(snap.rightWeight.toDouble(), rightSamples.sumOf { it.weight.toDouble() }.coerceAtMost(40.0))
        }
    }

    fun toSnapshot(): PrototypeSnapshot = synchronized(lock) {
        val lRoll = if (leftSamples.isEmpty()) 0f else leftSamples.map { it.roll }.average().toFloat()
        val rRoll = if (rightSamples.isEmpty()) 0f else rightSamples.map { it.roll }.average().toFloat()
        val lPitch = if (leftSamples.isEmpty()) 0f else leftSamples.map { it.pitch }.average().toFloat()
        val rPitch = if (rightSamples.isEmpty()) 0f else rightSamples.map { it.pitch }.average().toFloat()
        PrototypeSnapshot(
            leftRoll = lRoll,
            leftPitch = lPitch,
            rightRoll = rRoll,
            rightPitch = rPitch,
            leftWeight = max(leftWeight, leftSamples.sumOf { it.weight.toDouble() }.coerceAtMost(40.0)).toFloat(),
            rightWeight = max(rightWeight, rightSamples.sumOf { it.weight.toDouble() }.coerceAtMost(40.0)).toFloat(),
            leftSamplesData = formatSamples(leftSamples),
            rightSamplesData = formatSamples(rightSamples)
        )
    }

    /**
     * 显式写入（速记、校准向导、用户手动纠正确认）：
     * 同侧相近（<0.05 rad）显式模板做加权合并，差异明显的姿态追加为新模板，每侧最多保留 16 个显式模板。
     */
    fun learnExplicit(side: HandSide, roll: Float, pitch: Float) {
        synchronized(lock) {
            if (!roll.isFinite() || !pitch.isFinite()) return
            val list = if (side == HandSide.LEFT) leftSamples else rightSamples
            val near = list.filter { it.explicit }.minByOrNull { dist(it.roll, it.pitch, roll, pitch) }
            if (near != null && dist(near.roll, near.pitch, roll, pitch) < 0.05f) {
                near.roll = near.roll * 0.7f + roll * 0.3f
                near.pitch = near.pitch * 0.7f + pitch * 0.3f
                near.weight = (near.weight + 1f).coerceAtMost(20f)
            } else {
                val explicitCount = list.count { it.explicit }
                if (explicitCount >= MAX_EXPLICIT_PER_SIDE) {
                    val oldestIdx = list.indexOfFirst { it.explicit }
                    if (oldestIdx >= 0) list.removeAt(oldestIdx)
                }
                list.add(Sample(roll, pitch, 5f, true))
            }
            if (side == HandSide.LEFT) leftWeight = max(leftWeight, 15.0) else rightWeight = max(rightWeight, 15.0)
        }
    }

    /**
     * 整体替换某一只手的手握模板样本（重录校准专用）：
     * 清除该侧旧的显式与在线模板，防止旧错误角度残留干扰新 kNN；只写入本次新采集的干净样本。
     */
    fun replaceSamplesForHand(side: HandSide, samples: List<Pair<Float, Float>>) {
        synchronized(lock) {
            val clean = samples.filter { it.first.isFinite() && it.second.isFinite() }.take(MAX_EXPLICIT_PER_SIDE)
            val list = if (side == HandSide.LEFT) leftSamples else rightSamples
            list.clear()
            if (clean.isNotEmpty()) {
                for (p in clean) list.add(Sample(p.first, p.second, 6f, true))
                // 重录必须重置可信度，不能保留旧模板攒下的权重（v9）
                if (side == HandSide.LEFT) leftWeight = 16.0 else rightWeight = 16.0
            } else {
                if (side == HandSide.LEFT) leftWeight = 0.0 else rightWeight = 0.0
            }
        }
    }

    /**
     * 在线自学习（仅在高置信触控标签 + 机身平稳时由外层调用）：
     * - 只更新 online 样本，绝不修改 explicit 模板；
     * - alpha 由 dtSec 按 τ=4s 指数衰减公式计算，严格时间尺度一致（与帧率无关）。
     */
    fun learnOnline(side: HandSide, roll: Float, pitch: Float, dtSec: Double) {
        synchronized(lock) {
            if (!roll.isFinite() || !pitch.isFinite()) return
            val d = dtSec.coerceIn(0.001, 0.5)
            val list = if (side == HandSide.LEFT) leftSamples else rightSamples

            // 已有显式校准模板时，离所有显式模板都远的在线样本大概率是误标（跨手点击/双手/桌面），拒绝（v9）
            val explicitList = list.filter { it.explicit }
            if (explicitList.isNotEmpty() && explicitList.minOf { dist(it.roll, it.pitch, roll, pitch) } > 0.16f) return
            val onlineList = list.filter { !it.explicit }
            val nearest = onlineList.minByOrNull { dist(it.roll, it.pitch, roll, pitch) }
            val alpha = (1.0 - exp(-d / 4.0)).toFloat().coerceIn(0.002f, 0.12f)
            var accepted = false
            if (nearest != null && dist(nearest.roll, nearest.pitch, roll, pitch) < 0.09f) {
                nearest.roll += (roll - nearest.roll) * alpha
                nearest.pitch += (pitch - nearest.pitch) * alpha
                nearest.weight = (nearest.weight + d.toFloat() * 2f).coerceAtMost(2.5f)
                accepted = true
            } else if (onlineList.size < MAX_ONLINE_PER_SIDE) {
                list.add(Sample(roll, pitch, d.toFloat().coerceAtLeast(0.05f), false))
                accepted = true
            } else if (nearest != null && dist(nearest.roll, nearest.pitch, roll, pitch) < 0.12f) {
                // 远距离样本不得把已有模板拖向另一只手的姿势区（v9）
                nearest.roll += (roll - nearest.roll) * alpha
                nearest.pitch += (pitch - nearest.pitch) * alpha
                accepted = true
            }
            if (accepted) {
                if (side == HandSide.LEFT) leftWeight = (leftWeight + d).coerceAtMost(40.0)
                else rightWeight = (rightWeight + d).coerceAtMost(40.0)
            }
        }
    }

    /**
     * 保留接口兼容：仅作为温和的 online 样本微调，绝不写入高权重假锚点。
     * 正常业务流中不再由未验证的盲翻转事件调用。
     */
    fun learnFromHandoff(fromSide: HandSide, fromRoll: Float, toSide: HandSide, toRoll: Float) {
        synchronized(lock) {
            learnOnline(fromSide, fromRoll, 0f, 0.3)
            learnOnline(toSide, toRoll, 0f, 0.3)
        }
    }

    /** 只清在线学习样本，保留显式校准模板（坐标变换变化/算法升级时防旧标签污染）。 */
    fun clearOnlineSamples() {
        synchronized(lock) {
            leftSamples.removeAll { !it.explicit }
            rightSamples.removeAll { !it.explicit }
            leftWeight = leftSamples.sumOf { it.weight.toDouble() }.coerceAtMost(40.0)
            rightWeight = rightSamples.sumOf { it.weight.toDouble() }.coerceAtMost(40.0)
        }
    }

    fun clear() {
        synchronized(lock) {
            leftSamples.clear()
            rightSamples.clear()
            leftWeight = 0.0
            rightWeight = 0.0
        }
    }

    /**
     * 多模板 kNN 估计：返回 Pair(direction ∈ [-1,1]（负=左手，正=右手）, confidence ∈ [0,1])。
     * k = min(3, 每侧样本数)；距离同时考虑滚转角与俯仰角（俯仰权重 0.45）。
     */
    fun estimate(roll: Float, pitch: Float, gyroMag: Float): Pair<Float, Float> {
        synchronized(lock) {
            if (!roll.isFinite() || !pitch.isFinite()) return Pair(0f, 0f)
            if (!computeIsReady()) {
                // 双侧模板未完全齐备时，允许「单侧已明确速记/手动学习」的模板在高度吻合且机身平稳时给出温和单侧提示
                // （修复只点一次「左手握姿速记」或只被手动纠正过一侧时 estimate 硬返回 0、界面卡死在 RIGHT 的问题）。
                val lConf = singleSidePostureConfidence(leftSamples, roll, pitch, gyroMag, 1f)
                val rConf = singleSidePostureConfidence(rightSamples, roll, pitch, gyroMag, 1f)
                // 单侧模板只能给弱提示、绝不能单独切边（v9）：只校准了一只手时，
                // 接近该侧不等于另一只手不存在；置信度封顶 0.14，融合层不会据此单独切换。
                return when {
                    lConf > 0f && lConf >= rConf -> Pair(-0.45f, lConf)
                    rConf > 0f -> Pair(0.45f, rConf)
                    else -> Pair(0f, 0f)
                }
            }

            // 两侧用相同 k 且按样本可信度加权（v9）：旧版一侧 1 个、另一侧 3 个直接平均，
            // 模板多的一侧天然占便宜，在线污染样本与显式校准模板同权。
            val k = min(3, min(leftSamples.size, rightSamples.size))
            fun weightedDist(samples: List<Sample>): Float {
                val nearest = samples.sortedBy { dist(it.roll, it.pitch, roll, pitch) }.take(k)
                var wSum = 0.0
                var acc = 0.0
                for (sample in nearest) {
                    val w = sqrt(sample.weight.coerceIn(0.05f, 6f).toDouble())
                    acc += dist(sample.roll, sample.pitch, roll, pitch) * w
                    wSum += w
                }
                return if (wSum > 0) (acc / wSum).toFloat() else Float.MAX_VALUE
            }
            val dL = weightedDist(leftSamples)
            val dR = weightedDist(rightSamples)
            val dLs = leftSamples.map { dist(it.roll, it.pitch, roll, pitch) }.sorted()
            val dRs = rightSamples.map { dist(it.roll, it.pitch, roll, pitch) }.sorted()

            // dL < dR 表示离左手模板更近 → 输出负方向（左手）；离右手更近 → 正方向（右手）
            // 个人左右滚转角差通常只有 3°~8°（0.05~0.14 rad），距离差尺度取 0.032 rad 才能让典型近邻差给出清晰方向
            val dirTan = tanh(((dL - dR) / 0.032).toDouble()).toFloat()
            val dirRatio = ((dL - dR) / (dL + dR + 0.02f)).coerceIn(-1f, 1f)
            val dir = (dirTan * 0.65f + dirRatio * 0.35f).coerceIn(-1f, 1f)

            val separation = crossClassSeparation()
            // 置信度不再设高下限（v9）：旧版 sepQuality/clarity 双双保底 0.55，
            // 方向接近 0（正处两手中间）时置信度仍约 0.3，足以压制触控、误导融合。
            val sepQuality = (separation / 0.09f).coerceIn(0.25f, 1f)
            val clarity = (abs(dir) / 0.70f).coerceIn(0f, 1f)
            val stillness = if (gyroMag <= 0.48f) 1f else (1.8f / (gyroMag + 1.35f)).coerceIn(0.35f, 1f)

            val dNear = min(dLs.first(), dRs.first())
            val familiarity = when {
                dNear <= 0.10f -> 1f
                dNear <= 0.30f -> 1f - (dNear - 0.10f) / 0.20f * 0.60f
                else -> 0.25f
            }
            val sampleSupport = if (leftSamples.size >= 2 && rightSamples.size >= 2) 1f else 0.88f

            val conf = (sepQuality * (0.12f + 0.88f * clarity) * stillness * familiarity * sampleSupport).coerceIn(0f, 1f)
            return Pair(dir, conf)
        }
    }

    fun describeStatus(): String = synchronized(lock) {
        val ready = computeIsReady()
        val lN = leftSamples.count { it.explicit }
        val rN = rightSamples.count { it.explicit }
        val sepDeg = if (leftSamples.isEmpty() || rightSamples.isEmpty()) 0.0 else {
            val ml = leftSamples.map { it.roll }.average()
            val mr = rightSamples.map { it.roll }.average()
            Math.toDegrees(abs(mr - ml))
        }
        when {
            ready -> "已就绪（kNN模板 左${leftSamples.size}/右${rightSamples.size}个·显式 ${lN}/${rN}，滚转差 ${"%.1f".format(sepDeg)}°）"
            else -> "待学习：请分别用左/右手握稳点一次「握姿速记」，或完成 30 秒校准（当前样本 左${leftSamples.size}/右${rightSamples.size}）"
        }
    }

    private fun singleSidePostureConfidence(list: List<Sample>, roll: Float, pitch: Float, gyroMag: Float, dirWeight: Float): Float {
        if (list.isEmpty() || gyroMag > 0.65f) return 0f
        val explicitCount = list.count { it.explicit }
        val onlineSupport = list.filter { !it.explicit }.sumOf { it.weight.toDouble() }
        // 要求至少有显式模板，或在线样本已积累到足够稳定程度，避免被零星偶然点击误导
        if (explicitCount == 0 && onlineSupport < 2.5) return 0f
        val topSamples = list.sortedBy { dist(it.roll, it.pitch, roll, pitch) }.take(min(3, list.size))
        val dNear = topSamples.map { dist(it.roll, it.pitch, roll, pitch) }.average().toFloat()
        if (dNear > 0.14f) return 0f
        val prox = (1f - (dNear / 0.16f)).coerceIn(0f, 1f)
        val base = if (explicitCount >= 1) 0.14f else 0.10f
        return (base * (0.55f + 0.45f * prox)).coerceIn(0f, 0.14f)
    }

    private fun dist(r1: Float, p1: Float, r2: Float, p2: Float): Float = hypot((r1 - r2).toDouble(), ((p1 - p2) * 0.25f).toDouble()).toFloat()

    private fun formatSamples(list: List<Sample>): String = buildString {
        for ((i, s) in list.withIndex()) {
            if (i > 0) append(';')
            append(String.format(Locale.US, "%.4f,%.4f,%.3f,%d", s.roll, s.pitch, s.weight, if (s.explicit) 1 else 0))
        }
    }

    private fun parseSamples(text: String): List<Sample> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<Sample>()
        for (part in text.split(';')) {
            val p = part.split(',')
            if (p.size != 4) continue
            try {
                val r = p[0].toFloat(); val pi = p[1].toFloat(); val w = p[2].toFloat()
                if (r.isFinite() && pi.isFinite() && w.isFinite() && w > 0f) {
                    out.add(Sample(r, pi, w.coerceAtMost(20f), p[3] == "1"))
                }
            } catch (_: NumberFormatException) {
            }
        }
        return out
    }

    companion object {
        private const val MAX_EXPLICIT_PER_SIDE = 16
        private const val MAX_ONLINE_PER_SIDE = 10
    }
}
