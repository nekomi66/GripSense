package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * 真人场景硬核回归：复刻「校准时坐姿竖握、实测时斜躺/前倾换仰角、带手抖、纯左手/右手拿着不摸屏」，
 * 检验握姿 kNN 模型与融合引擎在完整 IMU 生产链路上能否可靠切换判定侧（悬浮窗收到提议即会横移）。
 */
class RealisticGripReproTest {

    @Test
    fun calibratedUprightStillRecognizesLeftAndRightWhenPhoneTiltPitchDiffers() {
        val proto = PosturePrototypeModel()
        // 校准时坐姿竖握：左手 roll=-3°, pitch=0.42；右手 roll=+3°, pitch=0.45（左右横向差仅 6°，pitch 相近）
        proto.replaceSamplesForHand(HandSide.LEFT, listOf(-0.052f to 0.42f, -0.050f to 0.43f, -0.054f to 0.41f))
        proto.replaceSamplesForHand(HandSide.RIGHT, listOf(0.070f to 0.45f, 0.072f to 0.46f, 0.068f to 0.44f))
        assertTrue(proto.isReady)

        // 实测时：仰角 pitch 大幅变化（0.35 竖直到 1.15 斜躺），对应真实重力分布变化，滚转角只有个人微差 + 手抖
        val scenarios = listOf(
            Triple(true, -0.045f, 1.12f),  // 纯左手斜躺拿着（pitch 比校准时大 0.67 rad）
            Triple(false, 0.065f, 1.12f),  // 纯右手斜躺拿着
            Triple(true, -0.055f, 0.38f),  // 纯左手竖直拿着
            Triple(false, 0.075f, 0.35f)   // 纯右手前倾拿着
        )

        for ((isLeft, rTarget, pitchTarget) in scenarios) {
            val rollNow = rTarget
            val pitchNow = pitchTarget
            val (pDir, pConf) = proto.estimate(rollNow, pitchNow, 0.25f)
            assertTrue("姿态 roll=${rollNow} pitch=${pitchNow} 应识别为 ${if (isLeft) "左" else "右"} (pDir=$pDir, pConf=$pConf)",
                if (isLeft) pDir < -0.3f else pDir > 0.3f)

            // 走完整 GripFusionEngine（含 Schmitt 阈值/迟滞）
            val fusion = GripFusionEngine().apply { updateTuning(ImuTuning()) }
            val wrongInit = if (isLeft) HandSide.RIGHT else HandSide.LEFT
            var now = 10_000L
            fusion.beginNewSession(wrongInit, 0f, now)
            var switchedMs = -1L
            for (i in 0 until 150) { // 最多 3 秒
                now += 20L
                val tremor = 0.012f * sin(i * 0.4).toFloat() // ±0.7° 手抖
                val (d, c) = proto.estimate(rollNow + tremor, pitchNow, 0.25f)
                val imu = ImuEstimate(rollRad = rollNow + tremor, pitchRad = pitchNow, rollFastRad = rollNow, gyroMag = 0.25f, postureDir = d, postureConf = c)
                val gate = GateSnapshot(status = GateStatus.NORMAL, allowTouch = true, allowTouchSwitch = true, allowImuSwitch = true, allowStaticGravity = true, gravityWeightCap = 0.22f, pitchDeg = 50f, lyingOffsetRatio = 0f)
                val r = fusion.fuse(null, imu, gate, false, now, 20L, false)
                if (r.suggestedSwitch != null && r.suggestedSwitch != fusion.committedSide()) {
                    fusion.commitSwitch(r.suggestedSwitch!!, now)
                    if (switchedMs < 0 && fusion.committedSide().isLeft == isLeft) switchedMs = now - 10_000L
                }
            }
            assertEquals("纯${if (isLeft) "左" else "右"}手仰角变化后仍应判对（初始反设）", isLeft, fusion.committedSide().isLeft)
            assertTrue("应在 800ms 内完成切换（实际 ${switchedMs}ms）", switchedMs in 0..800)
        }
    }

    @Test
    fun smallThreeDegreeRollDifferenceEndToEndWithRealImuAndTremor() {
        val tuning = ImuTuning()
        val gateEval = GateEvaluator()
        val proto = PosturePrototypeModel()
        // 左右手横向差仅 3.5°（0.061 rad），且同号区间（左 +2°、右 +5.5°）
        val lRoll = Math.toRadians(2.0).toFloat()
        val rRoll = Math.toRadians(5.5).toFloat()
        val pBase = 0.92f
        proto.replaceSamplesForHand(HandSide.LEFT, listOf(lRoll to pBase, (lRoll + 0.006f) to pBase, (lRoll - 0.005f) to pBase))
        proto.replaceSamplesForHand(HandSide.RIGHT, listOf(rRoll to pBase, (rRoll + 0.006f) to pBase, (rRoll - 0.005f) to pBase))

        for (targetIsLeft in listOf(true, false, true)) {
            val targetDeg = if (targetIsLeft) 2.0f else 5.5f
            val imuModel = ImuFeatureModel()
            val fusion = GripFusionEngine().apply { updateTuning(tuning) }
            var now = 50_000L
            for (i in 0 until 80) {
                now += 20L
                val rr = Math.toRadians(targetDeg.toDouble()).toFloat()
                imuModel.onAccelerometer(kotlin.math.sin(rr) * 5.5f, kotlin.math.cos(rr) * 5.5f, 7.2f, now)
                imuModel.onGyroscope(0.08f * sin(i * 0.6).toFloat(), 0.1f * cos(i * 0.4).toFloat(), 0.05f, now)
            }
            // 初始设为相反侧模拟「原来一直显示右手」
            fusion.beginNewSession(if (targetIsLeft) HandSide.RIGHT else HandSide.LEFT, 0f, now)
            val startMs = now
            var switchMs = -1L
            var handoffEvents = 0
            for (i in 0 until 200) { // 4 秒
                now += 20L
                val tremorDeg = 1.1f * sin(i * 0.45).toFloat() + 0.7f * cos(i * 1.17).toFloat()
                val rr = Math.toRadians((targetDeg + tremorDeg).toDouble()).toFloat()
                imuModel.onAccelerometer(kotlin.math.sin(rr) * 5.5f, kotlin.math.cos(rr) * 5.5f, 7.2f, now)
                val gNoise = (0.12f + 0.15f * kotlin.math.abs(sin(i * 0.8))).toFloat()
                imuModel.onGyroscope(gNoise, 0.1f * cos(i * 0.5).toFloat(), 0f, now)
                val raw = imuModel.currentEstimate(now, tuning)
                val (pDir, pConf) = proto.estimate(raw.rollRad, raw.pitchRad, raw.gyroMag)
                val imuEst = raw.copy(postureDir = pDir, postureConf = pConf)
                val gate = gateEval.evaluate(raw.gx, raw.gy, raw.gz, raw.gyroMag, false, false)
                val r = fusion.fuse(null, imuEst, gate, false, now, 20L, false)
                if (r.suggestedSwitch != null && r.suggestedSwitch != fusion.committedSide()) {
                    fusion.commitSwitch(r.suggestedSwitch!!, now)
                    if (fusion.committedSide().isLeft == targetIsLeft && switchMs < 0) switchMs = now - startMs
                }
                if (i > 100 && fusion.committedSide().isLeft != targetIsLeft) {
                    handoffEvents++ // 切对之后又跳回的次数
                }
            }
            println("3.5°小角度带手抖纯${if (isLeft(targetIsLeft)) "左" else "右"}: 判对耗时=${switchMs}ms, 判对后回跳帧数=$handoffEvents")
            assertEquals(targetIsLeft, fusion.committedSide().isLeft)
            assertTrue("小角度差也应在 1.5 秒内切对（实际 ${switchMs}ms）", switchMs in 0..1500)
            assertTrue("切对后不应来回反复跳变（异常回跳帧 $handoffEvents）", handoffEvents <= 2)
        }
    }

    private fun isLeft(v: Boolean) = v
}
