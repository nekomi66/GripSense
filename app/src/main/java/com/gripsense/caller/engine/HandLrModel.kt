package com.gripsense.caller.engine

import kotlin.math.exp

/**
 * 左右手判断小模型（测试用，逻辑回归，16 维触摸轨迹段特征）。
 *
 * 训练数据：PeerJ CS-487 (Fernandez et al. 2021, CC-BY 4.0)，phone + 单手拇指用户
 * 134 人（左 31 / 右 103），
 * 滑窗子段 19502 条训练、完整轨迹评估。
 * 按用户分组 5 折 CV：单轨迹准确率 89.7%，
 * 用户聚合准确率 96.2%，
 * 左手召回 85.3%，右手召回 91.0%。
 *
 * 特征顺序与 TouchFeatureExtractor 段特征一致：
 * x0, xMean, xEnd, xMin, xMax, dx, dy, sx, ex, endStartDelta, lengthNorm, straightness, cco, skewX, yStart, yEnd
 * 输出 directionScore ∈ [-1,1]（负=左手，正=右手）；|score| < 0.3 时建议弃权。
 * 这是通用先验，个人校准模板应覆盖它，不要反过来用它污染校准。
 */
object HandLrModel {
    private val WEIGHTS = floatArrayOf(0.489537f, 2.085369f, 0.528513f, 1.740737f, 1.788753f, 0.119811f, -0.056244f, 1.663362f, 1.752561f, 0.580256f, -0.049480f, -0.223094f, -0.103223f, 0.345577f, -0.116668f, -0.135807f)
    private const val BIAS = -4.718932f

    fun directionScore(features: FloatArray): Float {
        if (features.size < WEIGHTS.size) return 0f
        var logit = BIAS.toDouble()
        for (i in WEIGHTS.indices) {
            val v = features[i]
            if (v.isFinite()) logit += WEIGHTS[i] * v
        }
        val probRight = 1.0 / (1.0 + exp(-logit))
        return (2.0 * probRight - 1.0).toFloat().coerceIn(-1f, 1f)
    }
}
