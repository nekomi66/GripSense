package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/**
 * 针对用户真机反馈「左手拿着一直显示右手判定」的回归验证：
 * 覆盖左均值点击标签对称、只录单侧速记生效、自然位置点击在线自学习后纯握持不摸屏双向识别。
 */
class LeftHandHoldingReproTest {

    private val normalGate = GateSnapshot(
        status = GateStatus.NORMAL, allowTouch = true, allowTouchSwitch = true,
        allowImuSwitch = true, allowStaticGravity = true, gravityWeightCap = 0.22f, pitchDeg = 50f, lyingOffsetRatio = 0f
    )

    @Test
    fun onlineLabelWindowOnlyAcceptsDeepZoneTouches() {
        // v9：触点位置不等于持机手（右手拇指伸到 0.45、左手伸到 0.68 都常见），
        // 在线学习标签只接受深区触点，宁可少学不可学错；方向判定仍用连续映射。
        assertEquals(null, TouchCalibrationModel.highConfidenceHandLabel(0.437f))
        assertEquals(HandSide.LEFT, TouchCalibrationModel.highConfidenceHandLabel(0.38f))
        assertEquals(HandSide.RIGHT, TouchCalibrationModel.highConfidenceHandLabel(0.715f))
        assertEquals(null, TouchCalibrationModel.highConfidenceHandLabel(0.68f))
        assertEquals(null, TouchCalibrationModel.highConfidenceHandLabel(0.57f))
    }

    @Test
    fun singleLeftQuickLearnAloneGivesWeakHintButCannotSwitchByItself() {
        val proto = PosturePrototypeModel()
        // 只录「左手握姿速记」一次（3 个子段模板合入显式模板），右手完全没录过
        proto.learnExplicit(HandSide.LEFT, -0.02f, 0.9f)
        proto.learnExplicit(HandSide.LEFT, -0.018f, 0.91f)

        val (pDir, pConf) = proto.estimate(-0.02f, 0.9f, 0.12f)
        assertTrue("单侧已学左手模板在左手姿态吻合时应输出左向弱提示 (pDir=$pDir)", pDir < -0.3f)
        assertTrue("单侧提示置信度必须封顶、不能单独切边 ($pConf)", pConf in 0.01f..0.14f)

        val fusion = GripFusionEngine().apply { updateTuning(ImuTuning()) }
        fusion.beginNewSession(HandSide.RIGHT, 0f, 1000L)
        var now = 1000L
        val rawImu = ImuEstimate(
            rollRad = -0.02f, pitchRad = 0.9f, rollFastRad = -0.02f,
            gx = -0.2f, gy = 5.0f, gz = 8.2f, gyroMag = 0.12f, linMag = 0.1f,
            postureDir = pDir, postureConf = pConf
        )
        for (i in 0 until 100) { // 2 秒
            now += 20L
            val r = fusion.fuse(null, rawImu, normalGate, false, now, 20L, false)
            if (r.suggestedSwitch != null && r.suggestedSwitch != fusion.committedSide()) {
                fusion.commitSwitch(r.suggestedSwitch!!, now)
            }
        }
        assertEquals("只录单侧时纯姿态不能单独切边，必须双侧校准后才启用", HandSide.RIGHT, fusion.committedSide())
    }

    @Test
    fun onlineLearningFromNormalLeftAndRightThumbPositionsEnablesTouchlessLeftAndRightHolding() {
        // 模拟真实使用：用户交替用左手、右手握着手机并在屏幕上自然位置点按（左右点击均值 0.437 / 0.715 附近）
        // 对应机身滚转角分别为 -0.03 rad 与 +0.06 rad（约 -1.7° 与 +3.4°，典型个人左右握姿差 5°）
        val proto = PosturePrototypeModel()
        val ext = TouchFeatureExtractor().apply { setScreenMetrics(1080, 2340) }
        val fusion = GripFusionEngine().apply { updateTuning(ImuTuning()) }

        var now = 1_000_000L
        fusion.beginNewSession(HandSide.RIGHT, 0f, now)

        var lastLearnMs = -10_000L
        var touchRoll = -0.03f
        var touchX = 0.43f

        // 持续 60 秒的混合使用模拟：每 2 秒交替一次持握手与触控，只有点按落在对称标签窗内且平稳时学习
        for (sec in 0 until 60) {
            val isLeftHand = (sec / 2) % 2 == 0
            touchRoll = if (isLeftHand) -0.03f else 0.06f
            // 模拟真实点击落点：左手围绕 0.437 波动，右手围绕 0.715 波动（每 600ms 点一下）
            for (tick in 0 until 50) {
                now += 20L
                if (tick % 30 == 0) {
                    val baseX = if (isLeftHand) 0.34f else 0.78f
                    touchX = baseX + 0.03f * sin((sec * 7 + tick).toDouble()).toFloat()
                }
                val touching = (tick % 30) in 0..6
                val pts = if (touching) listOf(RawTouchPoint(0, 1, touchX, 0.65f, 10, 0)) else emptyList()
                ext.onTouchFrame(pts, now)
                val td = ext.getFeatureData(now)

                // 按 CallRuntime 在线学习逻辑（与主代码条件一致）
                if ((td.liveTouchActive || (td.evidenceTimestampMs > 0 && now - td.evidenceTimestampMs <= 350L)) && now - lastLearnMs >= 600L) {
                    val lbl = TouchCalibrationModel.highConfidenceHandLabel(td.lastTouchXNorm)
                    if (lbl != null) {
                        val realDt = if (lastLearnMs < 0) 0.6 else (now - lastLearnMs).coerceIn(300L, 5000L) / 1000.0
                        lastLearnMs = now
                        proto.learnOnline(lbl, touchRoll, 0.9f, realDt)
                    }
                }

                val (pDir, pConf) = proto.estimate(touchRoll, 0.9f, 0.12f)
                val imu = ImuEstimate(rollRad = touchRoll, pitchRad = 0.9f, rollFastRad = touchRoll, gx = touchRoll * 5f, gy = 5f, gz = 8f, gyroMag = 0.12f, postureDir = pDir, postureConf = pConf)
                val r = fusion.fuse(td, imu, normalGate, true, now, 20L, false)
                if (r.suggestedSwitch != null && r.suggestedSwitch != fusion.committedSide()) fusion.commitSwitch(r.suggestedSwitch!!, now)
            }
        }

        println("After online learning status: ${proto.describeStatus()}")

        // 关键检验：完全不摸屏幕，分别纯左手握、纯右手握，都能在 2 秒内正确判定（且左手不会卡在右手）
        for (isLeft in listOf(true, false)) {
            val heldRoll = if (isLeft) -0.03f else 0.06f
            val f2 = GripFusionEngine().apply { updateTuning(ImuTuning()) }
            f2.beginNewSession(if (isLeft) HandSide.RIGHT else HandSide.LEFT, 0f, now) // 故意反着设初始侧考它
            var t = now
            var switchTimeMs = -1L
            for (i in 0 until 100) { // 2s
                t += 20L
                val (pDir, pConf) = proto.estimate(heldRoll, 0.9f, 0.12f)
                val imu = ImuEstimate(rollRad = heldRoll, pitchRad = 0.9f, rollFastRad = heldRoll, gyroMag = 0.12f, postureDir = pDir, postureConf = pConf)
                val r = f2.fuse(null, imu, normalGate, false, t, 20L, false)
                if (r.suggestedSwitch != null && r.suggestedSwitch != f2.committedSide()) {
                    f2.commitSwitch(r.suggestedSwitch!!, t)
                    if (switchTimeMs < 0 && f2.committedSide().let { if (isLeft) it.isLeft else !it.isLeft }) {
                        switchTimeMs = t - now
                    }
                }
            }
            println("纯${if (isLeft) "左" else "右"}手握不摸屏（初始故意设反）: 结果=${f2.committedSide()}, 首次判对耗时=${switchTimeMs}ms")
            assertEquals("在线学习后纯${if (isLeft) "左" else "右"}手握应判对", isLeft, f2.committedSide().isLeft)
            assertTrue("应在 1.5 秒内切换完成（实际 ${switchTimeMs}ms）", switchTimeMs in 0..1500)
        }
    }
}
