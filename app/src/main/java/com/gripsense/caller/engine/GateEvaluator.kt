package com.gripsense.caller.engine

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot

/**
 * 第一层：场景门控（几何修正版，纯 Kotlin）。
 *
 * 旧版重大几何 Bug 修正：
 * - 旧版 pitchDeg = atan2(gz, hypot(gx, gy)) 其实是「重力离水平桌面的仰角」（手机完全竖直立起时为 0°，平放桌面时为 90°），
 *   却又用 `pitchDeg in 25..80` 判断正常握持——导致正常竖直握手机（0°~20°）静态重力被关闭，近乎平放桌面（60°）反而开启；
 * - 旧版用 `abs(gz)<3.5 && abs(gx)>7.8` 判横屏，单手正常倾斜握持（滚转 50° 左右，gx≈7.5、gy≈6.3、gz≈0.5）就被误判为横屏锁死换边。
 *
 * 本版统一定义：
 * - pitchDeg = 机身长轴离竖直方向的夹角（0° = 完全竖直，90° = 平放桌面），用归一化重力向量计算，对传感器量程波动免疫；
 * - 横屏物理门控：仅当屏幕横屏配置，或机身物理滚转 >70°（|ny|<0.34 且 |nx|>0.86）才判 HORIZ；
 * - 软键盘期间：禁止触控计分、禁止触控换边、禁止 IMU/重力换边（彻底防止打字换手抖动）；
 * - 平放桌面（FLAT）：禁止纯 IMU/静态重力换边，但允许用户手指在屏幕上明确的点按/触控位置驱动换边（方便桌面测试与随手点按）；
 * - 屏幕朝下躺卧（LYING）：静态重力权重为 0，触控与动态 IMU 仍可工作，Y 高度下移 6%。
 */
class GateEvaluator {

    fun evaluate(
        gx: Float,
        gy: Float,
        gz: Float,
        gyroMagnitude: Float,
        isLandscapeScreen: Boolean,
        keyboardVisible: Boolean
    ): GateSnapshot {
        if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite()) {
            return GateSnapshot(
                status = if (keyboardVisible) GateStatus.KEYBOARD else GateStatus.FLAT,
                allowTouch = !keyboardVisible,
                allowTouchSwitch = !keyboardVisible,
                allowImuSwitch = false,
                allowStaticGravity = false,
                gravityWeightCap = 0f,
                pitchDeg = 90f,
                lyingOffsetRatio = 0f
            )
        }

        val gNorm = hypot(hypot(gx.toDouble(), gy.toDouble()), gz.toDouble()).toFloat().coerceAtLeast(1f)
        val nx = gx / gNorm
        val ny = gy / gNorm
        val nz = gz / gNorm

        // 长轴离竖直的夹角：0° = 竖直立起，90° = 平放
        val tiltFromVerticalDeg = Math.toDegrees(acos(abs(ny).toDouble().coerceIn(0.0, 1.0))).toFloat()

        if (keyboardVisible) {
            return GateSnapshot(
                status = GateStatus.KEYBOARD,
                allowTouch = false,
                allowTouchSwitch = false,
                allowImuSwitch = false,
                allowStaticGravity = false,
                gravityWeightCap = 0f,
                pitchDeg = tiltFromVerticalDeg,
                lyingOffsetRatio = 0f
            )
        }

        // 物理横屏（屏幕横屏配置或机身长轴近乎水平横放）：优先于 LYING 判定
        if (isLandscapeScreen || (abs(ny) < 0.34f && abs(nx) > 0.86f)) {
            return GateSnapshot(
                status = GateStatus.HORIZ,
                allowTouch = true,
                allowTouchSwitch = true,
                allowImuSwitch = false,
                allowStaticGravity = false,
                gravityWeightCap = 0f,
                pitchDeg = tiltFromVerticalDeg,
                lyingOffsetRatio = 0f
            )
        }

        // 屏幕朝下（特定力 Z 分量为负且明显）：躺卧/俯视贴桌姿态；
        // 完全朝下平放（nz < -0.93f）按平放禁用纯 IMU 切边（allowImuSwitch = false）
        if (nz < -0.40f) {
            val faceDownFlat = nz < -0.93f
            return GateSnapshot(
                status = GateStatus.LYING,
                allowTouch = true,
                allowTouchSwitch = true,
                allowImuSwitch = !faceDownFlat,
                allowStaticGravity = false,
                gravityWeightCap = 0f,
                pitchDeg = tiltFromVerticalDeg,
                lyingOffsetRatio = 0.06f
            )
        }

        // 平放桌面（屏幕朝上 nz > 0.93 或离竖直 >70°）
        if (nz > 0.93f || tiltFromVerticalDeg > 70f) {
            return GateSnapshot(
                status = GateStatus.FLAT,
                allowTouch = true,
                allowTouchSwitch = true,
                allowImuSwitch = false,
                allowStaticGravity = false,
                gravityWeightCap = 0f,
                pitchDeg = tiltFromVerticalDeg,
                lyingOffsetRatio = 0f
            )
        }

        val staticGravityOk = gyroMagnitude.isFinite() && gyroMagnitude < 1.8f && tiltFromVerticalDeg <= 74f
        return GateSnapshot(
            status = GateStatus.NORMAL,
            allowTouch = true,
            allowTouchSwitch = true,
            allowImuSwitch = true,
            allowStaticGravity = staticGravityOk,
            gravityWeightCap = if (staticGravityOk) 0.22f else 0f,
            pitchDeg = tiltFromVerticalDeg,
            lyingOffsetRatio = 0f
        )
    }
}
