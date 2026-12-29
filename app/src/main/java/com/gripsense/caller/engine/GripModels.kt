package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide

enum class GateStatus(val shortLabel: String) {
    NORMAL("OK"),
    FLAT("FLAT"),
    LYING("LYING"),
    HORIZ("HORIZ"),
    KEYBOARD("KB")
}

/**
 * 场景门控快照（几何定义严格区分「离竖直倾角」与「离桌面仰角」）：
 * - [pitchDeg]：机身长轴离竖直方向的夹角（0° = 完全竖直立起，90° = 平放在桌面）。
 */
data class GateSnapshot(
    val status: GateStatus = GateStatus.NORMAL,
    val allowTouch: Boolean = true,
    val allowTouchSwitch: Boolean = true,
    val allowImuSwitch: Boolean = true,
    val allowStaticGravity: Boolean = true,
    val gravityWeightCap: Float = 0.22f,
    val pitchDeg: Float = 45f,
    val lyingOffsetRatio: Float = 0f
)

/**
 * IMU 模型输出的纯几何观测量（不乘任何极性系数！极性只在 GripFusionEngine 统一乘一次，杜绝双重取反抵消校准值）。
 */
data class ImuEstimate(
    val imuRawDir: Float = 0f,
    val imuConf: Float = 0f,
    val gravityRawDir: Float = 0f,
    val gx: Float = 0f,
    val gy: Float = 9.8f,
    val gz: Float = 0f,
    val gyroMag: Float = 0f,
    val activeWindowRemainingMs: Long = 0L,
    val integratedVx: Float = 0f,
    val integratedAngleY: Float = 0f,
    val rawLinX: Float = 0f,
    val rawGyroY: Float = 0f,
    val rollRad: Float = 0f,
    val rollFastRad: Float = 0f,
    val pitchRad: Float = 0f,
    val gyroYShort: Float = 0f,
    val linXShort: Float = 0f,
    val postureDir: Float = 0f,
    val postureConf: Float = 0f,
    val linMag: Float = 0f,
    /** 加速度计数据年龄（ms）；无数据/传感器停滞时为极大值，下游必须据此弃权而不是用旧姿势判定。 */
    val sensorAgeMs: Long = 999_999L,
    val gxNorm: Float = 0f,
    val gzNorm: Float = 0f,
    val gyroZShort: Float = 0f
)

/**
 * 用户校准/个人参数快照（纯值类型，供纯算法模型读取）。
 */
data class ImuTuning(
    val imuPolaritySign: Float = 1f,
    val gravityRollBiasRad: Float = 0f,
    val gravityPolaritySign: Float = 1f,
    val calibrationDone: Boolean = false,
    val hasGravityMidpoint: Boolean = false,
    val gravityMidpointRad: Float = 0f,
    val gravityMidpointSign: Float = 1f,
    val responseSensitivity: Int = 50
)

/**
 * 融合证据等级：决定施密特触发器的双阈值与持续确认时间。
 */
enum class EvidenceTier(val label: String, val threshold: Float, val confirmMs: Long, val smoothTauMs: Double) {
    /** 手指当前在屏且方向明确：毫秒级极速灵动 */
    TOUCH_STRONG("触控·强", threshold = 0.20f, confirmMs = 90L, smoothTauMs = 28.0),
    /** 已学习左右握持原型且姿态明确：纯握持不摸屏极速切换，静止不衰减 */
    POSTURE("握姿·稳", threshold = 0.25f, confirmMs = 95L, smoothTauMs = 32.0),
    /** 近几秒内有效触控流证据 */
    TOUCH_FRESH("触控·新", threshold = 0.26f, confirmMs = 150L, smoothTauMs = 50.0),
    /** 腕部翻腕/拿起短促冲量或动态窗口：辅助证据（单独使用有上限截断，不能单独切边） */
    IMU_DYNAMIC("IMU·快", threshold = 0.38f, confirmMs = 320L, smoothTauMs = 65.0),
    /** 静态重力微调或慢衰减记忆（阈值 0.48 > 未校准限幅 0.32，绝不漂移） */
    IMU_STATIC("IMU·静", threshold = 0.48f, confirmMs = 580L, smoothTauMs = 220.0),
    /** 键盘弹出或按压锁：冻结切换 */
    FROZEN("冻结", threshold = 1f, confirmMs = 999999L, smoothTauMs = 400.0)
}

data class FusionResult(
    val s: Float = 0f,
    val touchDir: Float = 0f,
    val touchWeight: Float = 0f,
    val touchConf: Float = 0f,
    val touchAgeMs: Long = Long.MAX_VALUE,
    val imuDir: Float = 0f,
    val imuWeight: Float = 0f,
    val gravityDir: Float = 0f,
    val gravityWeight: Float = 0f,
    val postureDir: Float = 0f,
    val postureWeight: Float = 0f,
    val tier: EvidenceTier = EvidenceTier.IMU_STATIC,
    val gate: GateSnapshot = GateSnapshot(),
    val touchStreamState: String = "OFF",
    val committedSide: HandSide = HandSide.RIGHT,
    val suggestedSwitch: HandSide? = null,
    val autoSwitchCount: Int = 0,
    val pressLocked: Boolean = false,
    val imuSignEffective: Float = 1f,
    val gravitySignEffective: Float = 1f,
    val multiFingerSuppressed: Boolean = false,
    val handoffEvent: Boolean = false
)
