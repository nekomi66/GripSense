package com.gripsense.caller.engine

import java.io.BufferedReader
import java.io.DataInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Properties
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * 随 APK 打包的内置数据集驱动模型（纯 Kotlin、无 Android 依赖，便于在 JVM 单元测试中直接加载同一资产验证）。
 *
 * 数据来源与运行方式：
 * - 数据集 CSV 原文件直接存放在 APK 的 assets/hand_model/dataset/ 下：
 *   1) clean_subtraces_train.csv：15,118 行来自 107 名训练用户的真实带左右手标签子轨迹（每行 16 个轨迹特征 + 标签）；
 *   2) clean_clicks_train.csv：405 次真实左右手点击的 X 坐标；
 *   3) clean_imu_windows.csv：30,833 个来自 BB-MAS 三星 S6 等真机手持态 1 秒加速度计/陀螺仪窗口统计特征（用于标定 IMU 门控阈值）。
 * - 本类在加载时直接逐行解析 clean_subtraces_train.csv 与 clean_clicks_train.csv 建立样本库，
 *   运行时判定规则对每一次真实轨迹执行：
 *   - 子轨迹 kNN（直接比对 CSV 数据集中的近邻样本行，距离加权投票）；
 *   - 点击 Parzen 高斯核密度似然比（直接基于 CSV 中的真实点击样本估计 P(x|左) 与 P(x|右)）；
 *   - 位置样条基（tanh knots）逻辑回归（权重来自 hand_model.bin，训练集 GroupKFold 交叉验证选择超参数）；
 *   - 二维经验对数似然比概率表 P(xMean, yMean)（双线性插值查表）。
 * - 判定权重与 OOF 校准偏置在训练阶段按受试者分组交叉验证得到（防止同人泄漏），并在 20% 完全未参与训练的用户上独立验证。
 */
class BundledHandModel private constructor(
    val xBins: Int,
    val yBins: Int,
    val tableSeg: FloatArray,
    private val wLr: Float,
    private val wKnn: Float,
    private val wTab: Float,
    private val segBias: Float,
    private val lrTemp: Float,
    private val knots: FloatArray,
    private val knotWidth: Float,
    private val segMean: FloatArray,
    private val segStd: FloatArray,
    private val segCoef: FloatArray,
    private val segIntercept: Float,
    val imuThresholds: HandoffImuThresholds,
    // 行结构 stride=7：[x0, xMean, xEnd, xMin, xMax, dx, label]（label: 0=left, 1=right），按 xMean 升序排列便于二分定位候选区间
    private val allRows: FloatArray,
    private val rowCount: Int,
    private val leftClicks: FloatArray,
    private val rightClicks: FloatArray,
    val cardProperties: Map<String, String>
) {

    val subtraceSampleCount: Int get() = rowCount
    val clickSampleCount: Int get() = leftClicks.size + rightClicks.size

    private val positionWeightsSq = floatArrayOf(1.0f, 2.56f, 1.0f, 0.64f, 0.64f, 0.36f)
    private val knnLeftClassWeight: Double
    private val knnRightClassWeight: Double

    init {
        var lCount = 0
        var rCount = 0
        for (r in 0 until rowCount) {
            if (allRows[r * ROW_STRIDE + 6] > 0.5f) rCount++ else lCount++
        }
        if (lCount > 0 && rCount > 0) {
            knnLeftClassWeight = rowCount.toDouble() / (2.0 * lCount.toDouble())
            knnRightClassWeight = rowCount.toDouble() / (2.0 * rCount.toDouble())
        } else {
            knnLeftClassWeight = 1.0
            knnRightClassWeight = 1.0
        }
    }

    /** 点击 KDE 方向分（-1 左，+1 右），直接在真实点击 CSV 样本上做非参数高斯核密度估计。 */
    fun clickScore(xNorm: Float): Float {
        if (xNorm !in 0f..1f) return TouchCalibrationModel.clickDirection(xNorm)
        if (leftClicks.isEmpty() || rightClicks.isEmpty()) return TouchCalibrationModel.clickDirection(xNorm)
        val bw = 0.055f
        val inv2bw2 = (0.5 / (bw * bw).toDouble())
        var kl = 0.0
        for (v in leftClicks) {
            val d = xNorm - v
            kl += exp(-(d * d) * inv2bw2)
        }
        var kr = 0.0
        for (v in rightClicks) {
            val d = xNorm - v
            kr += exp(-(d * d) * inv2bw2)
        }
        kl /= leftClicks.size.toDouble()
        kr /= rightClicks.size.toDouble()
        val llr = ln((kr + 1e-6) / (kl + 1e-6))
        return tanh(llr / 3.0).toFloat().coerceIn(-1f, 1f)
    }

    /** 二维段概率表查表分（tanh(llr/3)，-1 左，+1 右）。 */
    fun liveTableDir(xNorm: Float, yNorm: Float): Float {
        return tanh(bilinearTable(xNorm, yNorm).toDouble() / 3.0).toFloat().coerceIn(-1f, 1f)
    }

    /** 子轨迹 kNN（在 clean_subtraces_train.csv 加载出的真实样本行上找最近邻并做逆类频距离加权投票）。 */
    fun knnSubtraceScore(feats16: FloatArray): Float {
        if (rowCount == 0 || feats16.size < 6) return 0f
        val q0 = feats16[0]
        val q1 = feats16[1]
        val q2 = feats16[2]
        val q3 = feats16[3]
        val q4 = feats16[4]
        val q5 = feats16[5]
        if (!q0.isFinite() || !q1.isFinite() || !q2.isFinite() || !q3.isFinite() || !q4.isFinite() || !q5.isFinite()) {
            return 0f
        }

        // 二分找到 xMean 在 [q1-0.16, q1+0.16] 区间内的候选行范围
        val lo = lowerBoundByMeanX(max(0f, q1 - 0.16f))
        val hi = lowerBoundByMeanX(min(1f, q1 + 0.16f))
        val candCount = hi - lo
        if (candCount <= 0) return 0f

        val k = min(KNN_K, candCount)
        val topD = FloatArray(k) { Float.MAX_VALUE }
        val topL = IntArray(k) { 0 }

        for (r in lo until hi) {
            val off = r * ROW_STRIDE
            val d0 = allRows[off] - q0
            val d1 = allRows[off + 1] - q1
            val d2 = allRows[off + 2] - q2
            val d3 = allRows[off + 3] - q3
            val d4 = allRows[off + 4] - q4
            val d5 = allRows[off + 5] - q5
            val dist = positionWeightsSq[0] * d0 * d0 +
                positionWeightsSq[1] * d1 * d1 +
                positionWeightsSq[2] * d2 * d2 +
                positionWeightsSq[3] * d3 * d3 +
                positionWeightsSq[4] * d4 * d4 +
                positionWeightsSq[5] * d5 * d5
            if (dist < topD[k - 1]) {
                var pos = k - 1
                while (pos > 0 && topD[pos - 1] > dist) {
                    topD[pos] = topD[pos - 1]
                    topL[pos] = topL[pos - 1]
                    pos--
                }
                topD[pos] = dist
                topL[pos] = if (allRows[off + 6] > 0.5f) 1 else 0
            }
        }

        var sumW = 0.0
        var sumWR = 0.0
        for (i in 0 until k) {
            val baseW = 1.0 / (topD[i].toDouble() + 1e-4)
            if (topL[i] == 1) {
                val wr = baseW * knnRightClassWeight
                sumW += wr
                sumWR += wr
            } else {
                sumW += baseW * knnLeftClassWeight
            }
        }
        if (sumW <= 0.0) return 0f
        return (((sumWR / sumW) * 2.0) - 1.0).toFloat().coerceIn(-1f, 1f)
    }

    /**
     * 子轨迹综合判定分（-1 左，+1 右）：
     * 权重为训练集 OOF 最优混合比例（wLr, wKnn, wTab），加 OOF 校准的类别平衡偏置 segBias。
     */
    fun segmentScore(feats16: FloatArray): Float {
        if (feats16.size < 15) return 0f
        for (i in 0 until 15) {
            if (!feats16[i].isFinite()) return 0f
        }
        val e = expandPositionBasis(feats16)
        var logit = segIntercept.toDouble()
        for (i in 0 until segMean.size) {
            val std = segStd[i]
            if (std > 1e-9f && std.isFinite()) {
                logit += ((e[i] - segMean[i]) / std).toDouble() * segCoef[i].toDouble()
            }
        }
        val lrD = tanh(logit * lrTemp.toDouble()).toFloat()
        val knnD = knnSubtraceScore(feats16)
        val tabD = liveTableDir(feats16[1], feats16[14])
        val score = wLr * lrD + wKnn * knnD + wTab * tabD + segBias
        return if (score.isFinite()) score.coerceIn(-1f, 1f) else 0f
    }

    private fun expandPositionBasis(f: FloatArray): FloatArray {
        val out = FloatArray(segMean.size)
        var idx = 0
        for (col in intArrayOf(0, 1, 2, 7, 8)) {
            val v = f[col]
            out[idx++] = v
            for (kn in knots) {
                out[idx++] = tanh(((v - kn) / knotWidth).toDouble()).toFloat()
            }
        }
        out[idx++] = f[5]
        out[idx++] = f[4] - f[3]
        out[idx++] = f[6] * 0.2f
        out[idx++] = f[14]
        out[idx++] = f[10]
        out[idx++] = f[11]
        return out
    }

    private fun bilinearTable(x: Float, y: Float): Float {
        val xf = (x.coerceIn(0f, 1f) * (xBins - 1)).coerceIn(0f, (xBins - 1).toFloat())
        val yf = (y.coerceIn(0f, 1f) * (yBins - 1)).coerceIn(0f, (yBins - 1).toFloat())
        val x0 = xf.toInt()
        val y0 = yf.toInt()
        val x1 = min(xBins - 1, x0 + 1)
        val y1 = min(yBins - 1, y0 + 1)
        val fx = xf - x0
        val fy = yf - y0
        val v00 = tableSeg[x0 * yBins + y0]
        val v10 = tableSeg[x1 * yBins + y0]
        val v01 = tableSeg[x0 * yBins + y1]
        val v11 = tableSeg[x1 * yBins + y1]
        return ((v00 * (1 - fx) + v10 * fx) * (1 - fy) + (v01 * (1 - fx) + v11 * fx) * fy)
    }

    private fun lowerBoundByMeanX(target: Float): Int {
        var lo = 0
        var hi = rowCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (allRows[mid * ROW_STRIDE + 1] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        private const val ROW_STRIDE = 7
        private const val KNN_K = 31
        private const val FORMAT_VERSION = 4

        /**
         * 从输入流加载全部模型资产（3 个数据集 CSV/属性 + 二进制模型参数）。
         */
        fun load(
            modelBin: InputStream,
            cardProps: InputStream,
            subtracesCsv: InputStream,
            clicksCsv: InputStream
        ): BundledHandModel {
            val props = Properties()
            cardProps.use { props.load(it) }
            val cardMap = HashMap<String, String>()
            for (name in props.stringPropertyNames()) cardMap[name] = props.getProperty(name)

            val xBins: Int
            val yBins: Int
            val tableSeg: FloatArray
            val wLr: Float
            val wKnn: Float
            val wTab: Float
            val segBias: Float
            val lrTemp: Float
            val knots: FloatArray
            val knotWidth: Float
            val segMean: FloatArray
            val segStd: FloatArray
            val segCoef: FloatArray
            val segIntercept: Float
            val imuThresholds: HandoffImuThresholds

            DataInputStream(modelBin).use { dis ->
                val magic = ByteArray(4)
                dis.readFully(magic)
                require(String(magic) == "GSHB") { "hand_model.bin 文件头非法" }
                val version = dis.readInt()
                require(version == FORMAT_VERSION) { "模型格式版本不符: $version" }
                xBins = dis.readInt()
                yBins = dis.readInt()
                tableSeg = FloatArray(xBins * yBins)
                for (i in tableSeg.indices) tableSeg[i] = dis.readFloat()

                wLr = dis.readFloat()
                wKnn = dis.readFloat()
                wTab = dis.readFloat()
                segBias = dis.readFloat()
                lrTemp = dis.readFloat()

                val knotCount = dis.readInt()
                knotWidth = dis.readFloat()
                knots = FloatArray(knotCount)
                for (i in knots.indices) knots[i] = dis.readFloat()

                val dim = dis.readInt()
                segMean = FloatArray(dim)
                segStd = FloatArray(dim)
                segCoef = FloatArray(dim)
                for (i in segMean.indices) segMean[i] = dis.readFloat()
                for (i in segStd.indices) segStd[i] = dis.readFloat()
                for (i in segCoef.indices) segCoef[i] = dis.readFloat()
                segIntercept = dis.readFloat()

                val imuN = dis.readInt()
                val imuArr = FloatArray(imuN)
                for (i in imuArr.indices) imuArr[i] = dis.readFloat()
                imuThresholds = HandoffImuThresholds.fromParams(imuArr)
            }

            // 逐行读取子轨迹数据集 CSV（这就是运行时 kNN 的样本数据源）
            val rowsTmp = ArrayList<FloatArray>(20000)
            BufferedReader(InputStreamReader(subtracesCsv, Charsets.UTF_8)).use { br ->
                br.readLine() // header
                var line = br.readLine()
                while (line != null) {
                    if (line.isNotEmpty()) {
                        val p = line.split(',')
                        if (p.size >= 21) {
                            val lbl = when (p[3]) {
                                "left" -> 0f
                                "right" -> 1f
                                else -> -1f
                            }
                            if (lbl >= 0f) {
                                try {
                                    rowsTmp.add(
                                        floatArrayOf(
                                            p[4].toFloat(), p[5].toFloat(), p[6].toFloat(),
                                            p[7].toFloat(), p[8].toFloat(), p[9].toFloat(), lbl
                                        )
                                    )
                                } catch (_: NumberFormatException) {
                                }
                            }
                        }
                    }
                    line = br.readLine()
                }
            }
            rowsTmp.sortBy { it[1] }
            val allRows = FloatArray(rowsTmp.size * ROW_STRIDE)
            for (i in rowsTmp.indices) {
                System.arraycopy(rowsTmp[i], 0, allRows, i * ROW_STRIDE, ROW_STRIDE)
            }

            val lClicks = ArrayList<Float>(256)
            val rClicks = ArrayList<Float>(512)
            BufferedReader(InputStreamReader(clicksCsv, Charsets.UTF_8)).use { br ->
                br.readLine()
                var line = br.readLine()
                while (line != null) {
                    val p = line.split(',')
                    if (p.size >= 3) {
                        val x = p[2].toFloatOrNull()
                        if (x != null && x in 0f..1f) {
                            if (p[1] == "left") lClicks.add(x) else if (p[1] == "right") rClicks.add(x)
                        }
                    }
                    line = br.readLine()
                }
            }

            return BundledHandModel(
                xBins = xBins,
                yBins = yBins,
                tableSeg = tableSeg,
                wLr = wLr,
                wKnn = wKnn,
                wTab = wTab,
                segBias = segBias,
                lrTemp = lrTemp,
                knots = knots,
                knotWidth = knotWidth,
                segMean = segMean,
                segStd = segStd,
                segCoef = segCoef,
                segIntercept = segIntercept,
                imuThresholds = imuThresholds,
                allRows = allRows,
                rowCount = rowsTmp.size,
                leftClicks = lClicks.toFloatArray(),
                rightClicks = rClicks.toFloatArray(),
                cardProperties = cardMap
            )
        }
    }
}

data class HandoffImuThresholds(
    val stillGyroMax: Float,
    val motionStillMax: Float,
    val motionBurstMin: Float,
    val motionPeakMin: Float
) {
    companion object {
        val DEFAULT = HandoffImuThresholds(
            stillGyroMax = 0.35f,
            motionStillMax = 0.85f,
            motionBurstMin = 1.20f,
            motionPeakMin = 1.30f
        )

        fun fromParams(p: FloatArray): HandoffImuThresholds {
            if (p.size < 4) return DEFAULT
            return HandoffImuThresholds(
                stillGyroMax = p[0].coerceIn(0.25f, 0.55f),
                motionStillMax = p[1].coerceIn(0.6f, 1.1f),
                motionBurstMin = p[2].coerceIn(0.95f, 1.7f),
                motionPeakMin = max(p[3].coerceIn(1.2f, 2.3f), p[2].coerceIn(0.95f, 1.7f) + 0.15f)
            )
        }
    }
}

/** 纯 Kotlin 全局模型注册表（各进程从本进程 assets 加载后挂载，供 TouchFeatureExtractor / HandoffEventDetector 动态读取）。 */
object BundledHandModelRegistry {
    @Volatile
    var model: BundledHandModel? = null

    @Volatile
    var imuThresholds: HandoffImuThresholds = HandoffImuThresholds.DEFAULT

    @Volatile
    var statusSummary: String = "内置数据集模型加载中…"
}
