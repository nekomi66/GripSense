package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * 针对「左手握着却显示右手判定」的专项回归测试套件（直接驱动生产算法类）。
 */
class HandednessReliabilityTest {

    private fun normalGate(rollRad: Float = 0f) = GateSnapshot(
        status = GateStatus.NORMAL,
        allowTouch = true,
        allowTouchSwitch = true,
        allowImuSwitch = true,
        allowStaticGravity = abs(rollRad) < 0.9f
    )

    @Test
    fun leftThumbNaturalPositionsAcrossLeftHalfAllJudgeLeftReliably() {
        // 真实数据左手点击 X 均值约 0.44、滑动均值约 0.31：验证 0.25~0.44 常见左手拇指位置全部稳定判左
        for (x in listOf(0.25f, 0.31f, 0.36f, 0.41f, 0.44f)) {
            val ext = TouchFeatureExtractor().apply { setScreenMetrics(1080, 2340) }
            val engine = GripFusionEngine().apply {
                updateTuning(ImuTuning())
                beginNewSession(HandSide.RIGHT, 0f, 100_000L)
            }
            var now = 100_000L
            var lastDir = 0f
            // 模拟左手拇指自然放在该位置并轻微移动 0.6s 后抬起，再静握 6 秒
            for (i in 0 until 30) {
                now += 20L
                val px = (x + 0.006f * sin(i.toDouble() * 0.5).toFloat()).coerceIn(0.02f, 0.98f)
                ext.onTouchFrame(listOf(RawTouchPoint(0, 1, px, 0.62f, 9, 0)), now)
                val snap = ext.getFeatureData(now)
                lastDir = snap.directionScore
                val r = engine.fuse(snap, ImuEstimate(rollRad = 0.12f), normalGate(0.12f), true, now, 20L, false)
                if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
            }
            ext.onTouchFrame(emptyList(), now)
            for (i in 0 until 300) {
                now += 20L
                val r = engine.fuse(ext.getFeatureData(now), ImuEstimate(rollRad = 0.12f), normalGate(0.12f), true, now, 20L, false)
                if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
            }
            assertTrue("x=$x 左手拇指触控方向分应明确偏左，实际 $lastDir", lastDir < -0.25f)
            assertEquals("x=$x 左手拇指触控后应判左手并长期保持", HandSide.LEFT, engine.committedSide())
        }
    }

    @Test
    fun leftThumbPlusWrappingFingersOnRightEdgeIsNotSuppressedOrMisreadAsRightPalm() {
        val ext = TouchFeatureExtractor().apply { setScreenMetrics(1080, 2340) }
        val engine = GripFusionEngine().apply {
            updateTuning(ImuTuning())
            beginNewSession(HandSide.RIGHT, 0f, 50_000L)
        }
        var now = 50_000L
        // 左手拇指按在 x=0.30，左手另外四指环握碰到右边缘 x=0.955（major 与拇指相同、无大面积掌肉）
        val wrapFinger = RawTouchPoint(1, 101, 0.955f, 0.66f, 9, 0)
        for (i in 0 until 50) {
            now += 20L
            val thumbX = if (i < 15) 0.30f + 0.04f * sin(i.toDouble() * 0.4).toFloat() else 0.30f
            val thumb = RawTouchPoint(0, 100, thumbX, 0.60f, 9, 0)
            ext.onTouchFrame(listOf(thumb, wrapFinger), now)
            val snap = ext.getFeatureData(now)
            val r = engine.fuse(snap, ImuEstimate(rollRad = 0.1f), normalGate(0.1f), true, now, 20L, false)
            if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
            assertFalse("环握右边缘的四指不应触发双手打字多指抑制", snap.multiFingerSuppressed)
            assertFalse("同面积环握手指不应被当成右手大鱼际掌肉", snap.hasPalmContact && !snap.palmIsLeft)
        }
        assertEquals("左手拇指在左、右边缘为环握手指时应稳定判左手", HandSide.LEFT, engine.committedSide())
        // 继续静握 8 秒不抬手，仍应保持左手
        for (i in 0 until 400) {
            now += 20L
            ext.onTouchFrame(listOf(RawTouchPoint(0, 100, 0.31f, 0.60f, 9, 0), wrapFinger), now)
            val r = engine.fuse(ext.getFeatureData(now), ImuEstimate(rollRad = 0.1f), normalGate(0.1f), true, now, 20L, false)
            if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
        }
        assertEquals(HandSide.LEFT, engine.committedSide())
    }

    @Test
    fun rightThumbPlusWrappingFingersOnLeftEdgeJudgesRight() {
        val ext = TouchFeatureExtractor().apply { setScreenMetrics(1080, 2340) }
        val engine = GripFusionEngine().apply {
            updateTuning(ImuTuning())
            beginNewSession(HandSide.LEFT, 0f, 50_000L)
        }
        var now = 50_000L
        val wrapFinger = RawTouchPoint(1, 201, 0.045f, 0.64f, 9, 0)
        for (i in 0 until 50) {
            now += 20L
            val thumb = RawTouchPoint(0, 200, 0.72f, 0.60f, 9, 0)
            ext.onTouchFrame(listOf(thumb, wrapFinger), now)
            val snap = ext.getFeatureData(now)
            val r = engine.fuse(snap, ImuEstimate(rollRad = 0.3f), normalGate(0.3f), true, now, 20L, false)
            if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
            assertFalse(snap.multiFingerSuppressed)
        }
        assertEquals(HandSide.RIGHT, engine.committedSide())
    }

    @Test
    fun touchCalibratorNeverLearnsInvertXFromOneSidedClusteredTaps() {
        // 场景 1：用户只在右半屏点过 8 次，原始流存在噪声偏移 → 绝不能学出 invertX 或 swapAxes
        run {
            val c = TouchTransformCalibrator()
            var t = 1000L
            for (i in 0 until 8) {
                val ux = 0.55f + 0.04f * (i % 5)
                val uy = 0.40f + 0.05f * (i % 4)
                val noisyRx = ux + if (i % 2 == 0) 0.30f else -0.20f
                c.addRawTouch(noisyRx, uy + 0.1f, t)
                val est = c.addUiTouch(ux, uy, t + 20L)
                assertTrue("单侧乱点下绝不能返回反相变换", est == null || (!est.invertX && !est.swapAxes))
                t += 300L
            }
        }
        // 场景 2：用户只在左半屏点过 → 同样不能学出 invertX
        run {
            val c = TouchTransformCalibrator()
            var t = 10_000L
            for (i in 0 until 8) {
                val ux = 0.12f + 0.03f * (i % 5)
                val uy = 0.30f + 0.06f * (i % 4)
                c.addRawTouch(ux - 0.25f, uy, t)
                val est = c.addUiTouch(ux, uy, t + 20L)
                assertTrue("左半屏聚集触点绝不能触发 X 反相", est == null || (!est.invertX && !est.swapAxes))
                t += 300L
            }
        }
    }

    @Test
    fun explicitPostureTemplatesCannotBeOverwrittenByMislabeledOnlineLearning() {
        val proto = PosturePrototypeModel()
        val leftRoll = 0.18f
        val rightRoll = 0.48f
        proto.learnExplicit(HandSide.LEFT, leftRoll, 0.35f)
        proto.learnExplicit(HandSide.RIGHT, rightRoll, 0.35f)
        assertTrue(proto.isReady)

        // 模拟持续 30 秒的恶意/错误标签在线学习：把左手角度全部错标成 RIGHT
        for (i in 0 until 1500) {
            proto.learnOnline(HandSide.RIGHT, leftRoll, 0.35f, 0.02)
        }
        val (dir, _) = proto.estimate(leftRoll, 0.35f, 0.1f)
        assertTrue("即使在线学习收到大量错误 RIGHT 标签，显式左手模板也不应被冲掉，实际 dir=$dir", dir < -0.5f)
        assertEquals(HandSide.LEFT, if (dir < 0f) HandSide.LEFT else HandSide.RIGHT)
    }

    @Test
    fun postureKnnSupportsMultiplePosturesPerHandAndSnapshotRoundtrip() {
        val proto = PosturePrototypeModel()
        // 左手两种常见姿态（坐姿较竖、斜躺略横），右手两种对应姿态
        proto.learnExplicit(HandSide.LEFT, 0.05f, 0.45f)
        proto.learnExplicit(HandSide.LEFT, 0.16f, 0.60f)
        proto.learnExplicit(HandSide.RIGHT, -0.22f, 0.45f)
        proto.learnExplicit(HandSide.RIGHT, -0.12f, 0.60f)

        assertEquals(HandSide.LEFT, if (proto.estimate(0.06f, 0.46f, 0.1f).first < 0) HandSide.LEFT else HandSide.RIGHT)
        assertEquals(HandSide.LEFT, if (proto.estimate(0.15f, 0.58f, 0.1f).first < 0) HandSide.LEFT else HandSide.RIGHT)
        assertEquals(HandSide.RIGHT, if (proto.estimate(-0.21f, 0.46f, 0.1f).first < 0) HandSide.LEFT else HandSide.RIGHT)
        assertEquals(HandSide.RIGHT, if (proto.estimate(-0.13f, 0.59f, 0.1f).first < 0) HandSide.LEFT else HandSide.RIGHT)

        val restored = PosturePrototypeModel().apply { restore(proto.toSnapshot()) }
        assertTrue(restored.isReady)
        val orig = proto.estimate(0.06f, 0.46f, 0.1f)
        val rec = restored.estimate(0.06f, 0.46f, 0.1f)
        assertEquals(orig.first, rec.first, 1e-3f)
        assertEquals(orig.second, rec.second, 1e-3f)
    }

    @Test
    fun pureImuAndGravityNeverSwitchSideAloneOverLongRandomMotion() {
        val engine = GripFusionEngine()
        engine.updateTuning(ImuTuning(hasGravityMidpoint = true, gravityMidpointRad = 0.1f, gravityMidpointSign = -1f))
        engine.beginNewSession(HandSide.LEFT, 0f, 1000L)
        var now = 1000L
        for (i in 0 until 3000) {
            now += 20L
            val t = i * 0.02f
            val imu = ImuEstimate(
                imuRawDir = sin(t * 3.1).toFloat(),
                imuConf = 0.9f,
                gravityRawDir = sin(t * 0.7).toFloat(),
                rollRad = (0.2f * sin(t * 0.5f)),
                rollFastRad = (0.2f * sin(t * 0.5f)),
                gyroMag = abs(sin(t * 5f)) * 4f,
                linMag = abs(sin(t * 7f)) * 5f
            )
            val r = engine.fuse(null, imu, normalGate(0f), false, now, 20L, false)
            assertNull("无触控无握姿模板时纯 IMU/重力绝不能提议切边", r.suggestedSwitch)
            assertEquals(HandSide.LEFT, r.committedSide)
        }
        assertEquals(HandSide.LEFT, engine.committedSide())
    }

    @Test
    fun handoffMotionSegmentDetectorIgnoresSameHandPickupButDetectsRollShiftAfterSettling() {
        val det = HandoffEventDetector()
        var now = 10_000L
        val baseRoll = 0.2f
        for (i in 0 until 60) {
            det.onFrame(now, baseRoll, 0.12f, 0.2f, true)
            now += 20L
        }
        // 同手拿起：gyro 冲高但 roll 基本不变（0.01 波动）→ 不应发出换手事件
        var events = 0
        for (i in 0 until 20) {
            val g = 4.0f * sin(i / 20f * PI.toFloat())
            if (det.onFrame(now, baseRoll + 0.01f, abs(g), 2.0f, true) != null) events++
            now += 20L
        }
        for (i in 0 until 30) {
            if (det.onFrame(now, baseRoll, 0.1f, 0.2f, true) != null) events++
            now += 20L
        }
        assertEquals(0, events)

        // 真正换握：roll 从 0.2 移到 -0.1（变化 0.3 rad），先运动中再停稳 → 运动停稳后才发出信号
        var sigMidMotion: HandoffEventDetector.HandoffSignal? = null
        var sigSettled: HandoffEventDetector.HandoffSignal? = null
        for (i in 0 until 15) {
            val r = baseRoll + (-0.1f - baseRoll) * (i / 15f)
            val sig = det.onFrame(now, r, 3.5f, 3.0f, true)
            if (sig != null) sigMidMotion = sig
            now += 20L
        }
        for (i in 0 until 30) {
            val sig = det.onFrame(now, -0.1f, 0.12f, 0.2f, true)
            if (sig != null) sigSettled = sig
            now += 20L
        }
        assertNull("运动尚未停稳时不应发出换手信号", sigMidMotion)
        assertNotNullSig(sigSettled)
        assertEquals(-0.1f, sigSettled!!.newRoll, 0.02f)
    }

    @Test
    fun postureKnnIsPolarityAgnosticForUsersWhoseRightHandHasSmallerRoll() {
        // 有些用户右手握持时 gx 反而更小（roll 更负），模型必须从个人样本学习方向映射而不是写死右>左
        val proto = PosturePrototypeModel()
        proto.learnExplicit(HandSide.LEFT, 0.42f, 0.50f)
        proto.learnExplicit(HandSide.LEFT, 0.38f, 0.55f)
        proto.learnExplicit(HandSide.RIGHT, 0.10f, 0.50f)
        proto.learnExplicit(HandSide.RIGHT, 0.14f, 0.55f)
        assertTrue(proto.isReady)

        val (dirL, confL) = proto.estimate(0.40f, 0.52f, 0.1f)
        val (dirR, confR) = proto.estimate(0.12f, 0.52f, 0.1f)
        assertTrue("大滚转属于该用户左手模板，应判左", dirL < -0.5f && confL > 0.3f)
        assertTrue("小滚转属于该用户右手模板，应判右", dirR > 0.5f && confR > 0.3f)
    }

    private fun assertNotNullSig(s: HandoffEventDetector.HandoffSignal?) {
        assertTrue("停稳且滚转发生持续偏移后应发出运动段结束信号", s != null)
    }
}
