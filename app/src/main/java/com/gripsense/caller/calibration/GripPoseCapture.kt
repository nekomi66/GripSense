package com.gripsense.caller.calibration

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 单手握姿自动采集状态机（纯 Kotlin、零 Android 依赖，可直接在 JVM 单元测试中验证）。
 *
 * 设计目标：更简单、更准、提示更准确——
 * 1. 绝不设「超时强行跳步」：用户没握稳就耐心等，进度条只按「有效稳定采样时长」推进，晃动只暂停、不清零已采进度。
 * 2. 只用稳态重力方向样本（低通重力向量计算的 roll / pitch），严格检查三轴陀螺仪模长 gyroMag 与线加速度模长 linMag，
 *    彻底过滤摆臂、翻腕、放下手机途中的过渡运动帧。
 * 3. 采满后输出 3 组真实子段均值作为该手的专属模板样本（抗单点噪声，贴合 kNN 多模板）。
 */
class GripPoseCapture(
    private val targetStableSec: Float = 1.8f,
    private val allowLying: Boolean = false
) {
    enum class State { NEED_HOLD, CAPTURING, DONE }

    enum class HintCode { NEED_PICK_UP, POSITION_FLAT_OR_DOWN, HOLD_STEADY, SAMPLING_GOOD, MOVING_PAUSED, DONE }

    data class CaptureResult(
        val templatePoints: List<Pair<Float, Float>>,
        val medianRoll: Float,
        val medianPitch: Float,
        val sampleCount: Int,
        val avgGyroMag: Float,
        /** 去除离群点后 roll 的四分位距（rad），越大说明本次采集越散、越不可信。 */
        val rollIqrRad: Float = 0f
    )

    private data class PoseSample(val roll: Float, val pitch: Float)

    var state: State = State.NEED_HOLD
        private set

    var hintCode: HintCode = HintCode.NEED_PICK_UP
        private set

    var stableSec: Float = 0f
        private set

    var lastRollRad: Float = 0f
        private set

    var lastPitchRad: Float = 0f
        private set

    val progress: Float
        get() = (stableSec / targetStableSec).coerceIn(0f, 1f)

    private val samples = ArrayList<PoseSample>(256)
    private var gyroSum = 0f
    private var lastFrameMs: Long = 0L

    /** 重置（例如点击「重录左手」） */
    fun reset() {
        state = State.NEED_HOLD
        hintCode = HintCode.NEED_PICK_UP
        stableSec = 0f
        lastRollRad = 0f
        lastPitchRad = 0f
        samples.clear()
        gyroSum = 0f
        lastFrameMs = 0L
    }

    fun statusText(): String = when (hintCode) {
        HintCode.NEED_PICK_UP -> "请拿起手机，屏幕朝向自己，像平时刷手机那样握住"
        HintCode.POSITION_FLAT_OR_DOWN -> "手机太水平了（快平放了），请竖握一点，屏幕对着自己"
        HintCode.HOLD_STEADY -> "姿势对了！请保持自然握持别动，马上开始采样…"
        HintCode.SAMPLING_GOOD -> "已握稳，正在自动记录你的握姿（剩余 ${"%.1f".format((targetStableSec - stableSec).coerceAtLeast(0f))} 秒）"
        HintCode.MOVING_PAUSED -> "手有点晃动，稳住就会接着采（已采进度已保留，不会清零）"
        HintCode.DONE -> "✓ 已采好，本手握姿记录完成！"
    }

    /**
     * 输入一帧低通重力向量与实时运动强度（gyroMag: rad/s 三轴模长, linMag: m/s² 线加速度模长）。
     */
    fun onFrame(nowMs: Long, gx: Float, gy: Float, gz: Float, gyroMag: Float, linMag: Float) {
        if (state == State.DONE) return
        val dtSec = if (lastFrameMs == 0L) 0.02f else ((nowMs - lastFrameMs) / 1000.0f).coerceIn(0.002f, 0.12f)
        lastFrameMs = nowMs

        val gNorm = sqrt(gx * gx + gy * gy + gz * gz).coerceAtLeast(1f)
        val nx = gx / gNorm
        val ny = gy / gNorm
        val nz = gz / gNorm

        val roll = atan2(gx.toDouble(), abs(gy).toDouble().coerceAtLeast(1.0)).toFloat()
        val pitch = atan2(gz.toDouble(), abs(gy).toDouble().coerceAtLeast(1.0)).toFloat()
        lastRollRad = roll
        lastPitchRad = pitch

        // 自然竖握即可校准（v9 修复）：旧版要求 nz>0.25（至少后仰约 14.5°）且倾角>=12°，
        // 逼用户刻意后仰摆姿势，模板与日常来电握姿系统性不一致。现只排除屏幕明显朝下、
        // 平放桌面和近乎横放，日常竖握/微后仰都可采。
        val tiltDeg = Math.toDegrees(acos(abs(ny).toDouble().coerceIn(0.0, 1.0))).toFloat()
        val positionOk = if (allowLying) {
            nz > -0.88f && nz < 0.94f && tiltDeg <= 84f
        } else {
            nz > -0.15f && nz < 0.94f && tiltDeg <= 72f
        }

        if (!positionOk) {
            // 离开手持位置时不采样本；若尚未开始正式稳定采样，回到等待握持提示
            if (stableSec <= 0f) {
                state = State.NEED_HOLD
                val minNz = if (allowLying) -0.88f else -0.15f
                hintCode = if (nz > minNz) HintCode.NEED_PICK_UP else HintCode.POSITION_FLAT_OR_DOWN
            } else {
                hintCode = HintCode.POSITION_FLAT_OR_DOWN
            }
            return
        }

        state = State.CAPTURING
        val steady = gyroMag < 0.45f && linMag < 0.70f
        val veryClean = gyroMag < 0.38f && linMag < 0.55f

        if (steady && veryClean) {
            // 进度只由真正入选的样本推进（v9）：旧版 borderline 帧不入样本却按 0.35 倍推进度，
            // 先采几帧、之后漂移/换手也能凑满，模板混入另一只手的姿势。
            stableSec += dtSec
            gyroSum += gyroMag * dtSec
            samples.add(PoseSample(roll, pitch))
            hintCode = HintCode.SAMPLING_GOOD
        } else if (steady) {
            hintCode = HintCode.HOLD_STEADY
        } else {
            hintCode = if (samples.isEmpty()) HintCode.HOLD_STEADY else HintCode.MOVING_PAUSED
        }

        if (stableSec >= targetStableSec) {
            state = State.DONE
            hintCode = HintCode.DONE
        }
    }

    fun buildResult(): CaptureResult? {
        if (state != State.DONE || samples.size < 24) return null
        // 中位数 + MAD 离群剔除：少数误帧/过渡帧不能拉偏模板中心
        val medR0 = median(samples.map { it.roll })
        val medP0 = median(samples.map { it.pitch })
        val madR = median(samples.map { abs(it.roll - medR0) }).coerceAtLeast(0.004f)
        val madP = median(samples.map { abs(it.pitch - medP0) }).coerceAtLeast(0.01f)
        val clean = samples.filter {
            abs(it.roll - medR0) <= max(0.055f, 4.5f * madR) &&
                abs(it.pitch - medP0) <= max(0.16f, 4.5f * madP)
        }
        if (clean.size < 20 || clean.size < samples.size * 0.6f) return null

        val rolls = clean.map { it.roll }.sorted()
        val pitches = clean.map { it.pitch }.sorted()
        val medR = median(rolls)
        val medP = median(pitches)
        val iqr = rolls[(rolls.size * 3) / 4] - rolls[rolls.size / 4]
        // 样本太散或呈双峰（中途换手/握姿漂移）时拒绝生成模板，宁可让用户重录，
        // 也不能把一团糊的姿势写成“专属模板”之后长期误判。
        if (iqr > 0.045f || rolls.last() - rolls.first() > 0.17f) return null

        val points = ArrayList<Pair<Float, Float>>(3)
        for (g in 0 until 3) {
            val from = g * clean.size / 3
            val to = ((g + 1) * clean.size / 3).coerceAtMost(clean.size)
            if (to > from) {
                val seg = clean.subList(from, to)
                points.add(Pair(median(seg.map { it.roll }), median(seg.map { it.pitch })))
            }
        }
        val cleanAvgGyro = if (stableSec > 0f) gyroSum / max(1e-4f, stableSec) else 0f
        return CaptureResult(points, medR, medP, clean.size, cleanAvgGyro, iqr)
    }

    private fun median(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    companion object {
        /** 两组 (roll, pitch) 的姿态距离（与 PosturePrototypeModel.dist 同权重定义，单位 rad）。 */
        fun postureDistance(a: Pair<Float, Float>, b: Pair<Float, Float>): Float {
            val dr = (a.first - b.first).toDouble()
            val dp = ((a.second - b.second) * 0.25f).toDouble()
            return sqrt(dr * dr + dp * dp).toFloat()
        }
    }
}
