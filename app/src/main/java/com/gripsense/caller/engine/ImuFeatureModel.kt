package com.gripsense.caller.engine

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * IMU 物理特征纯数学模型（无 Android Sensor 依赖，可精确回放传感器轨迹做单元测试）。
 *
 * 设计改进（相对旧版的四处实质增强）：
 * 1. 极性只输出「纯几何观测量」，绝不在这里乘 prefs.imuPolaritySign——
 *    旧版在采样器乘了一次极性，融合引擎又乘一次 effectiveImuSign（初始化值同为极性），
 *    当校准结果为 -1 时两次取反相互抵消（(-1)×(-1)=+1），导致校准页设负极性完全失效！本模型彻底消除该 Bug。
 * 2. 双独立时间戳与真实 dt：加速度计与陀螺仪回调频率不同步，分别维护 lastAccMs / lastGyroMs 计算 dt。
 * 3. 双重时间尺度 IMU 特征：
 *    - 连续漏积分器（τ=0.40s 的线速度与角速度漏积分）：即使不在固定 1.2s 窗口内，手腕微调也有连续观测量；
 *    - 1.2s 高权重动态窗口：由「拿起加速度突跳 / 距离传感器近变远 / 光线暗变亮 / 翻腕冲击后稳定」触发，
 *      窗口内置信度叠加钟形正弦包络（平稳起峰归零，不在窗口边界产生阶跃跳变）。
 * 4. 线程安全：所有公开方法加锁，主线程 openDynamicWindow 与采样线程 onAccel/onGyro 并发安全。
 */
class ImuFeatureModel {

    sealed class ImuEvent {
        data class Pickup(val reason: String) : ImuEvent()
        object WristFlip : ImuEvent()
    }

    private val lock = Any()

    // 重力向量估计（特定力低通滤波）
    private var gravityX: Float = 0f
    private var gravityY: Float = 9.8f
    private var gravityZ: Float = 0f
    private var gravityFastX: Float = 0f
    private var gravityFastY: Float = 9.8f
    private var gravityInitialized: Boolean = false
    private var rollCompRad: Float = 0f
    private var rollCompInitialized: Boolean = false
    private var hasSeenNonZeroGyro: Boolean = false
    private var gyroYShort: Float = 0f
    private var linXShort: Float = 0f
    private var shortAccEnergy: Float = 0f
    private var shortGyroEnergy: Float = 0f
    private var lastLinMag: Float = 0f

    private var lastAccMs: Long = 0L
    private var lastGyroMs: Long = 0L

    private var gyroMagnitude: Float = 0f
    private var gyroMagSmooth: Float = 0f
    private var rawGyroYValue: Float = 0f
    private var rawLinXValue: Float = 0f
    private var gyroZShort: Float = 0f
    private var lastAccNs: Long = 0L
    private var lastGyroNs: Long = 0L

    // 连续漏积分（指数遗忘积分器，时间常数 0.36s）
    private var leakyLinVx: Float = 0f
    private var leakyRollAngleY: Float = 0f
    private var leakyMotionEnergy: Float = 0f

    // 1.2s 高权重动态窗口状态
    private var windowStartMs: Long = 0L
    private var windowEndMs: Long = 0L
    private var winVxAccum: Float = 0f
    private var winAngleYAccum: Float = 0f
    private var windowEnergy: Float = 0f

    // 拿起跳变基线与节流
    private var stillSinceMs: Long = 0L
    private var lastWindowTriggerMs: Long = 0L
    private var lightBaselineLux: Float = -1f

    // 翻腕冲击状态机
    private var inFlipCandidate: Boolean = false
    private var flipStartMs: Long = 0L
    private var lastFlipEventMs: Long = 0L

    private val pendingEvents = ArrayList<ImuEvent>(4)

    fun openDynamicWindow(nowMs: Long, durationMs: Long = 1200L) {
        synchronized(lock) {
            val remaining = windowEndMs - nowMs
            if (remaining > 700L && durationMs <= remaining) return
            windowStartMs = nowMs
            windowEndMs = nowMs + durationMs
            winVxAccum = 0f
            winAngleYAccum = 0f
            windowEnergy = 0f
            lastWindowTriggerMs = nowMs
        }
    }

    fun forceOpenDynamicWindow(nowMs: Long, durationMs: Long = 1200L) {
        synchronized(lock) {
            windowStartMs = nowMs
            windowEndMs = nowMs + durationMs
            winVxAccum = 0f
            winAngleYAccum = 0f
            windowEnergy = 0f
            lastWindowTriggerMs = nowMs
        }
    }

    fun onAccelerometer(ax: Float, ay: Float, az: Float, nowMs: Long, sensorTimeNs: Long = 0L) {
        if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return
        synchronized(lock) {
            val dt = if (sensorTimeNs > 0L) {
                val dtNs = if (lastAccNs > 0L) (sensorTimeNs - lastAccNs) else 20_000_000L
                (dtNs.coerceIn(2_000_000L, 80_000_000L)) / 1_000_000_000f
            } else if (lastAccMs > 0L) {
                ((nowMs - lastAccMs).coerceIn(3L, 120L)) / 1000f
            } else 0.02f
            lastAccMs = nowMs
            if (sensorTimeNs > 0L) lastAccNs = sensorTimeNs

            if (!gravityInitialized) {
                gravityX = ax; gravityY = ay; gravityZ = az
                gravityFastX = ax; gravityFastY = ay
                gravityInitialized = true
            } else {
                val fastKeep = exp((-dt / 0.042f).toDouble()).toFloat()
                gravityFastX = fastKeep * gravityFastX + (1f - fastKeep) * ax
                gravityFastY = fastKeep * gravityFastY + (1f - fastKeep) * ay
                val keepOld = exp((-dt / 0.095f).toDouble()).toFloat()
                gravityX = keepOld * gravityX + (1f - keepOld) * ax
                gravityY = keepOld * gravityY + (1f - keepOld) * ay
                gravityZ = keepOld * gravityZ + (1f - keepOld) * az
            }

            val accRollFast = atan2(gravityFastX.toDouble(), abs(gravityFastY).coerceAtLeast(0.5f).toDouble()).toFloat()
            if (!rollCompInitialized) {
                rollCompRad = accRollFast
                rollCompInitialized = true
            } else {
                // 静止或无陀螺仪时快速向重力角收敛；有角速度时由互补滤波低权重校正漂移
                val corrAlpha = if (!hasSeenNonZeroGyro || gyroMagnitude < 0.25f) {
                    1f - exp((-dt / 0.045f).toDouble()).toFloat()
                } else {
                    1f - exp((-dt / 0.18f).toDouble()).toFloat()
                }
                rollCompRad += (accRollFast - rollCompRad) * corrAlpha
            }

            val linX = ax - gravityX
            val linY = ay - gravityY
            val linZ = az - gravityZ
            rawLinXValue = linX
            val linMag = sqrt(linX * linX + linY * linY + linZ * linZ)
            lastLinMag = linMag

            val linShortAlpha = 1f - exp((-dt / 0.06f).toDouble()).toFloat()
            linXShort += (linX - linXShort) * linShortAlpha
            shortAccEnergy = shortAccEnergy * exp((-dt / 0.18f).toDouble()).toFloat() + linMag * dt

            // 连续漏速度积分
            val leak = exp((-dt / 0.36f).toDouble()).toFloat()
            leakyLinVx = (leakyLinVx + linX * dt) * leak
            leakyMotionEnergy = leakyMotionEnergy * leak + linMag * dt

            if (nowMs in windowStartMs..windowEndMs) {
                winVxAccum = (winVxAccum + linX * dt) * exp((-dt / 0.28f).toDouble()).toFloat()
                windowEnergy += abs(linX) * 1.2f * dt
            }

            // 拿起跳变触发：先静止 >=260ms，随后出现明显运动加速度
            val combinedStill = linMag < 0.36f && gyroMagnitude < 0.55f
            if (combinedStill) {
                if (stillSinceMs == 0L) stillSinceMs = nowMs
            } else {
                val stillDuration = if (stillSinceMs > 0L) nowMs - stillSinceMs else 0L
                if (stillDuration >= 260L && linMag > 1.8f && nowMs - lastWindowTriggerMs >= 750L) {
                    forceOpenDynamicWindowInternal(nowMs, 1200L)
                    pendingEvents.add(ImuEvent.Pickup("加速度拿起跳变"))
                }
                stillSinceMs = 0L
            }
        }
    }

    private fun forceOpenDynamicWindowInternal(nowMs: Long, durationMs: Long) {
        windowStartMs = nowMs
        windowEndMs = nowMs + durationMs
        winVxAccum = 0f
        winAngleYAccum = 0f
        windowEnergy = 0f
        lastWindowTriggerMs = nowMs
    }

    fun onGyroscope(gx: Float, gy: Float, gz: Float, nowMs: Long, sensorTimeNs: Long = 0L) {
        if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite()) return
        synchronized(lock) {
            val dt = if (sensorTimeNs > 0L) {
                val dtNs = if (lastGyroNs > 0L) (sensorTimeNs - lastGyroNs) else 20_000_000L
                (dtNs.coerceIn(2_000_000L, 80_000_000L)) / 1_000_000_000f
            } else if (lastGyroMs > 0L) {
                ((nowMs - lastGyroMs).coerceIn(3L, 120L)) / 1000f
            } else 0.02f
            lastGyroMs = nowMs
            if (sensorTimeNs > 0L) lastGyroNs = sensorTimeNs

            rawGyroYValue = gy
            val gyShortAlpha = 1f - exp((-dt / 0.06f).toDouble()).toFloat()
            gyroYShort += (gy - gyroYShort) * gyShortAlpha
            gyroZShort += (gz - gyroZShort) * gyShortAlpha
            shortGyroEnergy = shortGyroEnergy * exp((-dt / 0.18f).toDouble()).toFloat() + abs(gy) * 2.5f * dt
            val mag = sqrt(gx * gx + gy * gy + gz * gz)
            if (mag > 0.05f) hasSeenNonZeroGyro = true
            gyroMagnitude = mag
            val gAlpha = 1f - exp((-dt / 0.075f).toDouble()).toFloat()
            gyroMagSmooth += (mag - gyroMagSmooth) * gAlpha

            // 互补滤波陀螺仪预测项：换手转动时零延迟追踪滚转变化
            if (rollCompInitialized && hasSeenNonZeroGyro) {
                val accRollFast = atan2(gravityFastX.toDouble(), abs(gravityFastY).coerceAtLeast(0.5f).toDouble()).toFloat()
                // 仅在有效竖屏范围内做小幅互补预测，避免坐标系符号差异时反向拉扯
                val predicted = (rollCompRad + gy * dt * 0.35f).coerceIn(-1.45f, 1.45f)
                rollCompRad = predicted * 0.88f + accRollFast * 0.12f
            }

            val leak = exp((-dt / 0.36f).toDouble()).toFloat()
            leakyRollAngleY = (leakyRollAngleY + gy * dt) * leak
            leakyMotionEnergy = leakyMotionEnergy * leak + abs(gy) * 1.8f * dt

            if (nowMs in windowStartMs..windowEndMs) {
                winAngleYAccum += gy * dt
                windowEnergy += abs(gy) * 2.0f * dt
            }

            // 翻腕冲击状态机：短促角速度冲击（45–900ms）随后快速稳定（<1.25 rad/s）→ 触发倒手脉冲事件
            if (!inFlipCandidate) {
                if (mag > 3.6f || abs(gy) > 3.2f) {
                    inFlipCandidate = true
                    flipStartMs = nowMs
                }
            } else {
                val dur = nowMs - flipStartMs
                if (mag < 1.25f) {
                    if (dur in 45L..900L && nowMs - lastFlipEventMs >= 1100L) {
                        lastFlipEventMs = nowMs
                        forceOpenDynamicWindowInternal(nowMs, 1200L)
                        pendingEvents.add(ImuEvent.WristFlip)
                    }
                    inFlipCandidate = false
                } else if (dur > 1100L) {
                    inFlipCandidate = false
                    if (nowMs - lastWindowTriggerMs >= 1000L) {
                        forceOpenDynamicWindowInternal(nowMs, 1200L)
                    }
                }
            }
        }
    }

    fun onLight(lux: Float, nowMs: Long) {
        if (!lux.isFinite()) return
        synchronized(lock) {
            if (lightBaselineLux < 0f) {
                lightBaselineLux = lux
                return
            }
            if (lightBaselineLux < 25f && lux > lightBaselineLux * 2.2f + 20f && nowMs - lastWindowTriggerMs >= 1500L) {
                forceOpenDynamicWindowInternal(nowMs, 1200L)
                pendingEvents.add(ImuEvent.Pickup("暗环境光线骤亮掏出"))
            }
            lightBaselineLux = lightBaselineLux * 0.96f + lux * 0.04f
        }
    }

    fun drainEvents(): List<ImuEvent> {
        synchronized(lock) {
            if (pendingEvents.isEmpty()) return emptyList()
            val out = pendingEvents.toList()
            pendingEvents.clear()
            return out
        }
    }

    fun currentEstimate(nowMs: Long, tuning: ImuTuning): ImuEstimate {
        synchronized(lock) {
            val remaining = (windowEndMs - nowMs).coerceAtLeast(0L)

            val contVxNorm = tanh((leakyLinVx / 0.80f).toDouble()).toFloat()
            val contAngleNorm = tanh((leakyRollAngleY / 0.50f).toDouble()).toFloat()
            val continuousRawDir = (contVxNorm * 0.45f + contAngleNorm * 0.55f).coerceIn(-1f, 1f)

            var windowRawDir = continuousRawDir
            var envelope = 0f
            if (remaining > 0L && windowStartMs > 0L) {
                val dur = (windowEndMs - windowStartMs).toFloat().coerceAtLeast(1f)
                val progress = ((nowMs - windowStartMs) / dur).coerceIn(0f, 1f)
                envelope = sin(Math.PI.toFloat() * progress).coerceIn(0f, 1f)

                val wVx = tanh((winVxAccum / 0.75f).toDouble()).toFloat()
                val wAng = tanh((winAngleYAccum / 0.55f).toDouble()).toFloat()
                windowRawDir = (wVx * 0.45f + wAng * 0.55f).coerceIn(-1f, 1f)
            }

            val burstVxNorm = tanh((linXShort / 2.8f).toDouble()).toFloat()
            val burstAngNorm = tanh((gyroYShort / 2.2f).toDouble()).toFloat()
            val burstRawDir = (burstVxNorm * 0.42f + burstAngNorm * 0.58f).coerceIn(-1f, 1f)

            val shortMotionEnergy = shortAccEnergy + shortGyroEnergy
            val shortStrength = (1.0 - exp((-shortMotionEnergy / 0.90).toDouble())).toFloat().coerceIn(0f, 1f)
            val windowBoost = if (remaining > 0L) (0.80f + 0.20f * envelope).coerceAtMost(1f) else 0.55f
            val imuConf = (shortStrength * windowBoost).coerceIn(0f, 1f)
            val imuRawDir = (burstRawDir * 0.72f + windowRawDir * 0.28f).coerceIn(-1f, 1f)

            // 与校准向导完全同一定义（v9）：分母下限 1.0，gy 接近 0 时角度不再跳到 ±90°
            val rollRad = atan2(gravityX.toDouble(), abs(gravityY).toDouble().coerceAtLeast(1.0)).toFloat()
            val rollFastRad = atan2(gravityFastX.toDouble(), abs(gravityFastY).toDouble().coerceAtLeast(1.0)).toFloat()
            val pitchRad = atan2(gravityZ.toDouble(), abs(gravityY).toDouble().coerceAtLeast(1.0)).toFloat()

            val rawDelta = rollRad - tuning.gravityRollBiasRad
            val delta = if (rawDelta.isFinite()) {
                atan2(sin(rawDelta.toDouble()), cos(rawDelta.toDouble())).toFloat()
            } else 0f
            val gravityRawDir = tanh((delta * 2.6f).toDouble()).toFloat()

            val gMag = sqrt(gravityX * gravityX + gravityY * gravityY + gravityZ * gravityZ).coerceAtLeast(0.5f)
            return ImuEstimate(
                imuRawDir = imuRawDir,
                imuConf = imuConf,
                gravityRawDir = gravityRawDir,
                gx = gravityX,
                gy = gravityY,
                gz = gravityZ,
                gyroMag = gyroMagSmooth,
                activeWindowRemainingMs = remaining,
                integratedVx = winVxAccum,
                integratedAngleY = winAngleYAccum,
                rawLinX = rawLinXValue,
                rawGyroY = rawGyroYValue,
                rollRad = rollRad,
                rollFastRad = rollFastRad,
                pitchRad = pitchRad,
                gyroYShort = gyroYShort,
                linXShort = linXShort,
                linMag = lastLinMag,
                sensorAgeMs = if (lastAccMs > 0L) (nowMs - lastAccMs).coerceAtLeast(0L) else 999_999L,
                gxNorm = gravityX / gMag,
                gzNorm = gravityZ / gMag,
                gyroZShort = gyroZShort
            )
        }
    }

    fun reset() {
        synchronized(lock) {
            // 完整重置所有状态字段回初始默认值
            gravityX = 0f
            gravityY = 9.8f
            gravityZ = 0f
            gravityFastX = 0f
            gravityFastY = 9.8f
            gravityInitialized = false
            rollCompRad = 0f
            rollCompInitialized = false
            hasSeenNonZeroGyro = false
            gyroMagnitude = 0f
            gyroMagSmooth = 0f
            rawGyroYValue = 0f
            rawLinXValue = 0f
            lastLinMag = 0f
            lastAccMs = 0L
            lastGyroMs = 0L
            leakyLinVx = 0f
            leakyRollAngleY = 0f
            leakyMotionEnergy = 0f
            winVxAccum = 0f
            winAngleYAccum = 0f
            windowEnergy = 0f
            windowStartMs = 0L
            windowEndMs = 0L
            stillSinceMs = 0L
            lastWindowTriggerMs = 0L
            lightBaselineLux = -1f
            inFlipCandidate = false
            flipStartMs = 0L
            lastFlipEventMs = 0L
            pendingEvents.clear()
            gyroYShort = 0f
            gyroZShort = 0f
            linXShort = 0f
            shortAccEnergy = 0f
            shortGyroEnergy = 0f
            lastAccNs = 0L
            lastGyroNs = 0L
        }
    }
}
