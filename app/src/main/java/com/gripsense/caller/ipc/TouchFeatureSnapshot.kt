package com.gripsense.caller.ipc

import android.os.Parcelable
import com.gripsense.caller.engine.TouchFeatureData
import kotlinx.parcelize.Parcelize

/**
 * AIDL 跨进程压缩触控快照（只含聚合统计量与归一化位置，绝不回传原始触控点序列）。
 * UserService 与主进程共用同一 APK 的 DEX，字段顺序天然一致；
 * 新增字段已同步升级 USER_SERVICE_VERSION 促使 Shizuku 重载探针进程。
 */
@Parcelize
data class TouchFeatureSnapshot(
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
) : Parcelable {

    fun toFeatureData(): TouchFeatureData = TouchFeatureData(
        directionScore = directionScore,
        confidence = confidence,
        instantDirectionScore = instantDirectionScore,
        palmDirectionScore = palmDirectionScore,
        arcScore = arcScore,
        xBiasScore = xBiasScore,
        slopeScore = slopeScore,
        thumbEmaYNorm = thumbEmaYNorm,
        thumbLiveYNorm = thumbLiveYNorm,
        hasPalmContact = hasPalmContact,
        palmYNorm = palmYNorm,
        palmIsLeft = palmIsLeft,
        palmLastMs = palmLastMs,
        liveTouchActive = liveTouchActive,
        multiFingerSuppressed = multiFingerSuppressed,
        validSampleCount = validSampleCount,
        evidenceTimestampMs = evidenceTimestampMs,
        timestampMs = timestampMs,
        keyboardFiltered = keyboardFiltered,
        lastTouchXNorm = lastTouchXNorm,
        lastTouchYNorm = lastTouchYNorm,
        lastTouchElapsedMs = lastTouchElapsedMs,
        totalTouchFrames = totalTouchFrames,
        rawXNorm = rawXNorm,
        rawYNorm = rawYNorm,
        rawInputTimeMs = rawInputTimeMs,
        leftGripYNorm = leftGripYNorm,
        rightGripYNorm = rightGripYNorm,
        leftGripLastMs = leftGripLastMs,
        rightGripLastMs = rightGripLastMs,
        leftThumbEmaYNorm = leftThumbEmaYNorm,
        rightThumbEmaYNorm = rightThumbEmaYNorm
    )

    companion object {
        fun fromData(d: TouchFeatureData): TouchFeatureSnapshot = TouchFeatureSnapshot(
            directionScore = d.directionScore,
            confidence = d.confidence,
            instantDirectionScore = d.instantDirectionScore,
            palmDirectionScore = d.palmDirectionScore,
            arcScore = d.arcScore,
            xBiasScore = d.xBiasScore,
            slopeScore = d.slopeScore,
            thumbEmaYNorm = d.thumbEmaYNorm,
            thumbLiveYNorm = d.thumbLiveYNorm,
            hasPalmContact = d.hasPalmContact,
            palmYNorm = d.palmYNorm,
            palmIsLeft = d.palmIsLeft,
            palmLastMs = d.palmLastMs,
            liveTouchActive = d.liveTouchActive,
            multiFingerSuppressed = d.multiFingerSuppressed,
            validSampleCount = d.validSampleCount,
            evidenceTimestampMs = d.evidenceTimestampMs,
            timestampMs = d.timestampMs,
            keyboardFiltered = d.keyboardFiltered,
            lastTouchXNorm = d.lastTouchXNorm,
            lastTouchYNorm = d.lastTouchYNorm,
            lastTouchElapsedMs = d.lastTouchElapsedMs,
            totalTouchFrames = d.totalTouchFrames,
            rawXNorm = d.rawXNorm,
            rawYNorm = d.rawYNorm,
            rawInputTimeMs = d.rawInputTimeMs,
            leftGripYNorm = d.leftGripYNorm,
            rightGripYNorm = d.rightGripYNorm,
            leftGripLastMs = d.leftGripLastMs,
            rightGripLastMs = d.rightGripLastMs,
            leftThumbEmaYNorm = d.leftThumbEmaYNorm,
            rightThumbEmaYNorm = d.rightThumbEmaYNorm
        )
    }
}
