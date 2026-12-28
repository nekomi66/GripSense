package com.gripsense.caller.engine

/**
 * 触控特征提取器输出的压缩特征快照（纯 Kotlin，不携带原始坐标序列，可安全跨进程压缩传递）。
 *
 * 新鲜度契约（极其重要）：
 * - [timestampMs] 是快照生成时刻；
 * - [evidenceTimestampMs] 是「最近一次真实产生方向/位置证据的触控时刻」。
 * 融合引擎只能用 evidenceTimestampMs 计算触控年龄，绝不能拿快照轮询时刻当证据时间，
 * 否则只要定时拉取快照，旧触控记忆就永远不会过期。
 */
data class TouchFeatureData(
    val directionScore: Float = 0f,
    val confidence: Float = 0f,
    val instantDirectionScore: Float = 0f,
    val palmDirectionScore: Float = 0f,
    val arcScore: Float = 0f,
    val xBiasScore: Float = 0f,
    val slopeScore: Float = 0f,
    val thumbEmaYNorm: Float = -1f,
    val thumbLiveYNorm: Float = -1f,
    val hasPalmContact: Boolean = false,
    val palmYNorm: Float = 0f,
    val palmIsLeft: Boolean = false,
    val palmLastMs: Long = 0L,
    val liveTouchActive: Boolean = false,
    val multiFingerSuppressed: Boolean = false,
    val validSampleCount: Int = 0,
    val evidenceTimestampMs: Long = 0L,
    val timestampMs: Long = 0L,
    val keyboardFiltered: Boolean = false,
    val lastTouchXNorm: Float = -1f,
    val lastTouchYNorm: Float = -1f,
    val lastTouchElapsedMs: Long = 0L,
    val totalTouchFrames: Int = 0,
    val rawXNorm: Float = -1f,
    val rawYNorm: Float = -1f,
    val rawInputTimeMs: Long = 0L,
    val leftGripYNorm: Float = -1f,
    val rightGripYNorm: Float = -1f,
    val leftGripLastMs: Long = 0L,
    val rightGripLastMs: Long = 0L,
    val leftThumbEmaYNorm: Float = -1f,
    val rightThumbEmaYNorm: Float = -1f
)
