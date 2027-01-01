package com.gripsense.caller.engine

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 灵序模型（LingSeq，全称「灵序 · 时序几何网络」）纯 Kotlin 参考推理类。
 *
 * 与旧 HandLrModel（16 维静态逻辑回归）不同，灵序模型直接对有序触控子轨迹做物理尺度几何建模：
 * - 输入：屏幕宽度物理尺度的 x（x/width）与局部相对 y（(y - y_start)/width）；
 * - 特征：按累积弧长重采样为 32 点 × 6 通道序列，外加 45 维镜像严格对称的全局几何特征；
 * - 结构：2 个时序卷积摘要混合网络（种子 1100/2200）+ 2 个几何 MLP（种子 1100/2200），共 12,484 参数，无 BatchNorm；
 * - 对称约束：每个成员前向均做精确镜像平均 f_sym(x) = 0.5 * (f(x) - f(mirror(x)))，满足 s(镜像) = -s(x)；
 *   组合无截距，判向零点精确为 logit = 0，不存在右手多数类先验偏置。
 *
 * 训练数据与许可：PeerJ Computer Science CS-487（Fernández et al., 2021, DOI 10.7717/peerj-cs.487，CC BY 4.0），
 * 训练时做了点 ID 排序、屏宽尺度坐标换算、非重叠子轨迹切分与跨用户重复轨迹分组去重。
 *
 * 本类零 Android / 第三方依赖；生产资产位于 assets/hand_model/ling_seq/ling_seq_model.bin，
 * 数值一致性已在 Kotlin 2.1.21 编译后的 JVM 上与 PyTorch 核对（最大 logit 误差 < 1e-5）。
 */
class LingSeqModel private constructor(
    val kSteps: Int,
    val seqCh: Int,
    val gDim: Int,
    val splitThrW: Float,
    val minChordW: Float,
    private val seqSigns: DoubleArray,
    private val gSigns: DoubleArray,
    private val members: List<Member>
) {
    data class Prediction(
        val logit: Float,
        val probRight: Float,
        val directionScore: Float
    )

    private class Member(
        val outerW: Double,
        val arch: Int,
        val h1: Int,
        val h2: Int,
        val kernel: Int,
        val gHid: Int,
        val sMu: DoubleArray,
        val sSd: DoubleArray,
        val gMu: DoubleArray,
        val gSd: DoubleArray,
        val t: Map<String, DoubleArray>
    )

    private fun forwardMember(m: Member, seq: DoubleArray, g: DoubleArray): Double {
        val gn = DoubleArray(gDim) { i -> (g[i] - m.gMu[i]) / m.gSd[i] }
        if (m.arch == ARCH_MLP) {
            val w1 = m.t["fc1_w"]!!
            val b1 = m.t["fc1_b"]!!
            val w2 = m.t["fc2_w"]!!
            val b2 = m.t["fc2_b"]!!
            val wo = m.t["fc3_w"]!!
            val biasO = m.t["fc3_b"]!![0]
            val hA = DoubleArray(m.h1) { i ->
                var acc = b1[i]
                val row = i * gDim
                for (j in 0 until gDim) acc += w1[row + j] * gn[j]
                max(0.0, acc)
            }
            val hB = DoubleArray(m.h2) { i ->
                var acc = b2[i]
                val row = i * m.h1
                for (j in 0 until m.h1) acc += w2[row + j] * hA[j]
                max(0.0, acc)
            }
            var out = biasO
            for (j in 0 until m.h2) out += wo[j] * hB[j]
            return out
        }

        val s = DoubleArray(kSteps * seqCh)
        for (idx in 0 until kSteps * seqCh) {
            val c = idx % seqCh
            s[idx] = (seq[idx] - m.sMu[c]) / m.sSd[c]
        }
        val hMat = Array(m.h1) { DoubleArray(kSteps) }
        val cw = m.t["conv_w"]!!
        val cb = m.t["conv_b"]!!
        val pad = m.kernel / 2
        for (co in 0 until m.h1) {
            for (t in 0 until kSteps) {
                var acc = cb[co]
                for (ci in 0 until seqCh) {
                    for (j in 0 until m.kernel) {
                        val ti = t + j - pad
                        if (ti in 0 until kSteps) {
                            acc += cw[(co * seqCh + ci) * m.kernel + j] * s[ti * seqCh + ci]
                        }
                    }
                }
                hMat[co][t] = max(0.0, acc)
            }
        }
        val in1 = 2 * m.h1 + m.gHid
        val zVec = DoubleArray(in1)
        for (co in 0 until m.h1) {
            var sum = 0.0
            var mx = hMat[co][0]
            for (t in 0 until kSteps) {
                sum += hMat[co][t]
                if (hMat[co][t] > mx) mx = hMat[co][t]
            }
            zVec[co] = sum / kSteps.toDouble()
            zVec[m.h1 + co] = mx
        }
        val gw = m.t["gfc_w"]!!
        val gb = m.t["gfc_b"]!!
        for (k in 0 until m.gHid) {
            var acc = gb[k]
            val off = k * gDim
            for (j in 0 until gDim) acc += gw[off + j] * gn[j]
            zVec[2 * m.h1 + k] = max(0.0, acc)
        }
        val w1 = m.t["fc1_w"]!!
        val b1 = m.t["fc1_b"]!!
        val hOut = DoubleArray(m.h2) { i ->
            var acc = b1[i]
            val off = i * in1
            for (j in 0 until in1) acc += w1[off + j] * zVec[j]
            max(0.0, acc)
        }
        val ow = m.t["fc2_w"]!!
        val ob = m.t["fc2_b"]!![0]
        var out = ob
        for (j in 0 until m.h2) out += ow[j] * hOut[j]
        return out
    }

    /** xsW: x/widthPx；ysLocalW: (y - y_start)/widthPx。 */
    fun scorePhysical(xsW: FloatArray, ysLocalW: FloatArray): Prediction {
        require(xsW.size == ysLocalW.size && xsW.size >= 3) { "Segment needs >=3 points" }
        val pair = extractFeatures(xsW, ysLocalW, kSteps)
        val seq = pair.first
        val g = pair.second
        val seqM = DoubleArray(seq.size)
        for (t in 0 until kSteps) {
            seqM[t * seqCh] = 1.0 - seq[t * seqCh]
            for (c in 1 until seqCh) {
                val idx = t * seqCh + c
                seqM[idx] = seq[idx] * seqSigns[c]
            }
        }
        val gM = DoubleArray(gDim) { i -> g[i] * gSigns[i] }
        var logit = 0.0
        for (m in members) {
            val z1 = forwardMember(m, seq, g)
            val z2 = forwardMember(m, seqM, gM)
            logit += m.outerW * 0.5 * (z1 - z2)
        }
        val prob = 1.0 / (1.0 + exp(-logit))
        return Prediction(logit.toFloat(), prob.toFloat(), tanh(logit * 0.5).toFloat())
    }

    /** 直接输入屏幕归一化 xNorm/yNorm 及屏幕像素尺寸，内部自动换算为物理宽度尺度的局部 Y。 */
    fun scoreScreenNormalized(
        xNorm: FloatArray,
        yNorm: FloatArray,
        screenWidthPx: Float,
        screenHeightPx: Float
    ): Prediction {
        val aspect = screenHeightPx.toDouble() / screenWidthPx.toDouble()
        val ysLocal = FloatArray(yNorm.size) { i -> ((yNorm[i] - yNorm[0]) * aspect).toFloat() }
        return scorePhysical(xNorm, ysLocal)
    }

    /** 非重叠子轨迹切分（与训练切分规则完全一致），xsW/ysW 均为屏幕宽度单位坐标。 */
    fun segmentStroke(xsW: FloatArray, ysW: FloatArray): List<Pair<FloatArray, FloatArray>> {
        require(xsW.size == ysW.size)
        val n = xsW.size
        if (n < 3) return emptyList()
        val thr = splitThrW.toDouble()
        val minChord = minChordW.toDouble()
        var segDir = 0
        var start = 0
        val spans = ArrayList<IntArray>()
        for (i in 1 until n) {
            val dy = ysW[i].toDouble() - ysW[start].toDouble()
            val d = when {
                dy > thr -> 1
                dy < -thr -> -1
                else -> 0
            }
            if (d != 0 && segDir != 0 && d != segDir) {
                spans.add(intArrayOf(start, i))
                start = i
                segDir = d
            } else if (segDir == 0 && d != 0) {
                segDir = d
            }
        }
        if (start < n - 1) spans.add(intArrayOf(start, n))
        val out = ArrayList<Pair<FloatArray, FloatArray>>()
        for (seg in spans) {
            val a = seg[0]
            val b = seg[1]
            if (b - a < 3) continue
            val dx = (xsW[b - 1] - xsW[a]).toDouble()
            val dy = (ysW[b - 1] - ysW[a]).toDouble()
            if (sqrt(dx * dx + dy * dy) < minChord) continue
            val xx = FloatArray(b - a) { xsW[a + it] }
            val yy = FloatArray(b - a) { ysW[a + it] - ysW[a] }
            out.add(Pair(xx, yy))
        }
        return out
    }

    companion object {
        const val ARCH_HYBRID = 1
        const val ARCH_MLP = 2

        fun load(file: File): LingSeqModel = file.inputStream().use { load(it) }

        fun load(stream: InputStream): LingSeqModel {
            val dis = DataInputStream(stream.buffered())
            val magic = ByteArray(4)
            dis.readFully(magic)
            require(String(magic, Charsets.US_ASCII) == "GSH2") { "Invalid model magic" }
            require(dis.readInt() == 1) { "Unsupported version" }
            val gDim = dis.readInt()
            val kSteps = dis.readInt()
            val seqCh = dis.readInt()
            val splitThrW = dis.readFloat()
            val minChordW = dis.readFloat()
            val nMembers = dis.readInt()
            val seqSigns = DoubleArray(seqCh) { dis.readFloat().toDouble() }
            val gSigns = DoubleArray(gDim) { dis.readFloat().toDouble() }
            val list = ArrayList<Member>(nMembers)
            for (i in 0 until nMembers) {
                val ow = dis.readFloat().toDouble()
                val arch = dis.readInt()
                val h1 = dis.readInt()
                val h2 = dis.readInt()
                val kernel = dis.readInt()
                val gHid = dis.readInt()
                val sMu = DoubleArray(seqCh) { dis.readFloat().toDouble() }
                val sSd = DoubleArray(seqCh) { dis.readFloat().toDouble() }
                val gMu = DoubleArray(gDim) { dis.readFloat().toDouble() }
                val gSd = DoubleArray(gDim) { dis.readFloat().toDouble() }
                val t = HashMap<String, DoubleArray>()
                fun arr(n: Int) = DoubleArray(n) { dis.readFloat().toDouble() }
                if (arch == ARCH_MLP) {
                    t["fc1_w"] = arr(h1 * gDim)
                    t["fc1_b"] = arr(h1)
                    t["fc2_w"] = arr(h2 * h1)
                    t["fc2_b"] = arr(h2)
                    t["fc3_w"] = arr(h2)
                    t["fc3_b"] = arr(1)
                } else {
                    t["conv_w"] = arr(h1 * seqCh * kernel)
                    t["conv_b"] = arr(h1)
                    t["gfc_w"] = arr(gHid * gDim)
                    t["gfc_b"] = arr(gHid)
                    t["fc1_w"] = arr(h2 * (2 * h1 + gHid))
                    t["fc1_b"] = arr(h2)
                    t["fc2_w"] = arr(h2)
                    t["fc2_b"] = arr(1)
                }
                list.add(Member(ow, arch, h1, h2, kernel, gHid, sMu, sSd, gMu, gSd, t))
            }
            return LingSeqModel(kSteps, seqCh, gDim, splitThrW, minChordW, seqSigns, gSigns, list)
        }


        private fun percentile(sorted: DoubleArray, p: Double): Double {
            if (sorted.isEmpty()) return 0.0
            val pos = (sorted.size - 1) * p / 100.0
            val lo = pos.toInt()
            val hi = min(sorted.size - 1, lo + 1)
            val w = pos - lo.toDouble()
            return (1.0 - w) * sorted[lo] + w * sorted[hi]
        }

        private fun interp1d(t: Double, xp: DoubleArray, fp: DoubleArray): Double {
            val m = xp.size
            if (t <= xp[0]) return fp[0]
            if (t >= xp[m - 1]) return fp[m - 1]
            var lo = 0
            var hi = m
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (xp[mid] <= t) lo = mid + 1 else hi = mid
            }
            val i0 = (lo - 1).coerceIn(0, m - 2)
            val i1 = i0 + 1
            val denom = xp[i1] - xp[i0]
            if (denom <= 0.0) return fp[i1]
            val w = (t - xp[i0]) / denom
            return (1.0 - w) * fp[i0] + w * fp[i1]
        }

        fun extractFeatures(xIn: FloatArray, yIn: FloatArray, K: Int = 32): Pair<DoubleArray, DoubleArray> {
            val n = xIn.size
            val xs = DoubleArray(n) { xIn[it].toDouble().coerceIn(0.0, 1.0) }
            val ys = DoubleArray(n) { yIn[it].toDouble() }
            val dxAll = DoubleArray(n - 1) { xs[it + 1] - xs[it] }
            val dyAll = DoubleArray(n - 1) { ys[it + 1] - ys[it] }
            val stepL = DoubleArray(n - 1) { hypot(dxAll[it], dyAll[it]) }
            val s = DoubleArray(n)
            for (i in 1 until n) s[i] = s[i - 1] + stepL[i - 1]
            val totalS = s[n - 1]
            val rx = DoubleArray(K)
            val ry = DoubleArray(K)
            for (t in 0 until K) {
                val target = totalS * t.toDouble() / (K - 1).toDouble()
                if (totalS > 1e-9) {
                    rx[t] = interp1d(target, s, xs)
                    ry[t] = interp1d(target, s, ys)
                } else {
                    rx[t] = xs[0]
                    ry[t] = ys[0]
                }
            }
            val ryRel = DoubleArray(K) { ry[it] - ry[0] }
            val dxs = DoubleArray(K) { t -> (if (t == 0) 0.0 else rx[t] - rx[t - 1]).coerceIn(-0.4, 0.4) }
            val dys = DoubleArray(K) { t -> (if (t == 0) 0.0 else ry[t] - ry[t - 1]).coerceIn(-0.6, 0.6) }
            val chordX = rx[K - 1] - rx[0]
            val chordY = ryRel[K - 1] - ryRel[0]
            val bx = DoubleArray(K) { t -> (rx[t] - (rx[0] + (t.toDouble() / (K - 1)) * chordX)).coerceIn(-0.4, 0.4) }
            val by = DoubleArray(K) { t -> (ryRel[t] - (ryRel[0] + (t.toDouble() / (K - 1)) * chordY)).coerceIn(-0.4, 0.4) }

            val seqD = DoubleArray(K * 6)
            for (t in 0 until K) {
                seqD[t * 6 + 0] = rx[t]
                seqD[t * 6 + 1] = ryRel[t]
                seqD[t * 6 + 2] = dxs[t]
                seqD[t * 6 + 3] = dys[t]
                seqD[t * 6 + 4] = bx[t]
                seqD[t * 6 + 5] = by[t]
            }

            val x0 = xs[0]
            val xe = xs[n - 1]
            val mx = xs.average()
            val sortedX = xs.sortedArray()
            val mdx = percentile(sortedX, 50.0)
            val h = maxOf(1, n / 2)
            val sx = xs.copyOfRange(0, h).average()
            val ex = xs.copyOfRange(n - h, n).average()
            val dy = ys[n - 1] - ys[0]
            val pathW = stepL.sum()
            val chord = hypot(xe - x0, dy)
            val straight = min(1.0, chord / max(pathW, 1e-6))
            val tort = (pathW / max(chord, 1e-4)).coerceIn(1.0, 30.0)

            val nCross = maxOf(0, n - 2)
            var crossSum = 0.0
            var absCrossSum = 0.0
            var meanTurnSum = 0.0
            val ta = DoubleArray(nCross)
            for (i in 0 until nCross) {
                val cr = dxAll[i] * dyAll[i + 1] - dyAll[i] * dxAll[i + 1]
                crossSum += cr
                absCrossSum += abs(cr)
                val v1x = dxAll[i]
                val v1y = dyAll[i]
                val v2x = dxAll[i + 1]
                val v2y = dyAll[i + 1]
                ta[i] = atan2(abs(v1x * v2y - v1y * v2x), v1x * v2x + v1y * v2y)
                meanTurnSum += ta[i]
            }
            val turnSum = crossSum / max(pathW * pathW, 1e-6)
            val turnAbsSum = absCrossSum / max(pathW * pathW, 1e-6)
            val scaleCurv = pathW / maxOf(n - 1, 1).toDouble() + 0.01
            val meanCurv = if (nCross > 0) (meanTurnSum / nCross) / scaleCurv else 0.0
            val p90Curv = if (nCross > 0) percentile(ta.sortedArray(), 90.0) / scaleCurv else 0.0

            val varX = xs.sumOf { (it - mx) * (it - mx) } / n
            var m3 = 0.0
            var m4 = 0.0
            for (x in xs) {
                val d = x - mx
                m3 += d * d * d
                m4 += d * d * d * d
            }
            val skew = (m3 / n) / (Math.pow(varX, 1.5) + 1e-9)
            val kurt = (m4 / n) / (varX * varX + 1e-12)
            val dirCons: Double = if (stepL.isNotEmpty() && stepL.any { it > 1e-9 }) {
                var ux = 0.0
                var uy = 0.0
                for (i in 0 until n - 1) {
                    ux += dxAll[i] / (stepL[i] + 1e-9)
                    uy += dyAll[i] / (stepL[i] + 1e-9)
                }
                ux /= (n - 1)
                uy /= (n - 1)
                sqrt(ux * ux + uy * uy)
            } else 1.0

            val q10 = percentile(sortedX, 10.0)
            val q20 = percentile(sortedX, 20.0)
            val q30 = percentile(sortedX, 30.0)
            val q70 = percentile(sortedX, 70.0)
            val q80 = percentile(sortedX, 80.0)
            val q90 = percentile(sortedX, 90.0)
            val q25 = percentile(sortedX, 25.0)
            val q75 = percentile(sortedX, 75.0)
            val midrange = 0.5 * (xs.min() + xs.max()) - 0.5
            val qmid = 0.5 * (q25 + q75) - 0.5
            var argPeak = 0
            for (i in 1 until K) if (abs(bx[i]) > abs(bx[argPeak])) argPeak = i
            val peakB = bx[argPeak]
            val mb = K / 2
            val bFirst = bx.copyOfRange(0, mb).average()
            val bSecond = bx.copyOfRange(mb, K).average()
            val bDiff = bSecond - bFirst
            val kq = maxOf(2, K / 8)
            val startDxM = dxs.copyOfRange(1, kq + 1).average()
            val endDxM = dxs.copyOfRange(K - kq, K).average()
            val yFirstH = ryRel[K / 2] - ryRel[0]
            val ySecondH = ryRel[K - 1] - ryRel[K / 2]
            val yEndMean = ryRel[K - 1] - ryRel.average()
            val bulgeRmsX = sqrt(bx.sumOf { it * it } / K)

            val g = doubleArrayOf(
                mx - 0.5, mdx - 0.5, x0 - 0.5, xe - 0.5,
                midrange, qmid, xe - x0, sx - 0.5,
                ex - 0.5, ex - sx, dy.coerceIn(-2.0, 2.0), xs.max() - xs.min(),
                ys.max() - ys.min(), chord, pathW, straight,
                ln(tort), turnSum.coerceIn(-3.0, 3.0), meanCurv.coerceIn(0.0, 5.0), p90Curv.coerceIn(0.0, 8.0),
                bx.average(), peakB, skew.coerceIn(-3.0, 3.0), dirCons,
                ln(pathW + 0.01), ln(1.0 + n.toDouble()),
                0.5 * (q10 + q90) - 0.5, 0.5 * (q20 + q80) - 0.5, 0.5 * (q30 + q70) - 0.5,
                q90 - q10, q80 - q20, q70 - q30,
                startDxM, endDxM, endDxM - startDxM,
                bFirst, bSecond, bDiff,
                yFirstH, ySecondH, yEndMean,
                sqrt(varX), kurt.coerceIn(1.0, 5.0), bulgeRmsX, turnAbsSum.coerceIn(0.0, 5.0)
            )
            val seqF = DoubleArray(seqD.size) { seqD[it].toFloat().toDouble() }
            val gF = DoubleArray(g.size) { g[it].toFloat().toDouble() }
            return Pair(seqF, gF)
        }
    }
}
