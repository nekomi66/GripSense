package com.gripsense.caller.engine

import com.gripsense.caller.calibration.GripPoseCapture
import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v9 修复回归：自然竖握校准、双峰样本拒绝、姿态弃权、陈旧抑制失效、候选暂停。 */
class GripFixV9Test {

    private val normalGate = GateSnapshot(
        status = GateStatus.NORMAL, allowTouch = true, allowTouchSwitch = true,
        allowImuSwitch = true, allowStaticGravity = true, gravityWeightCap = 0.22f,
        pitchDeg = 40f, lyingOffsetRatio = 0f
    )

    private fun feed(cap: GripPoseCapture, startMs: Long, durMs: Long, gx: Float, gy: Float, gz: Float): Long {
        var t = startMs
        val end = startMs + durMs
        while (t < end) {
            t += 20L
            cap.onFrame(t, gx, gy, gz, gyroMag = 0.12f, linMag = 0.15f)
        }
        return t
    }

    @Test
    fun naturalUprightGripCanCalibrate() {
        // 自然竖握：gy 主导、gz 只有约 1.2（后仰很小）。旧版 nz>0.25 会拒绝采样。
        val cap = GripPoseCapture(targetStableSec = 1.8f)
        feed(cap, 0L, 2200L, gx = -0.7f, gy = 9.5f, gz = 1.2f)
        assertEquals(GripPoseCapture.State.DONE, cap.state)
        assertNotNull(cap.buildResult())
    }

    @Test
    fun bimodalCaptureFromMidCaptureHandSwapIsRejected() {
        val cap = GripPoseCapture(targetStableSec = 1.8f)
        var t = feed(cap, 0L, 1000L, gx = -1.0f, gy = 9.4f, gz = 2.0f)
        t = feed(cap, t, 1200L, gx = 1.0f, gy = 9.4f, gz = 2.0f)
        assertEquals(GripPoseCapture.State.DONE, cap.state)
        assertNull("中途换手的双峰样本必须拒绝生成模板", cap.buildResult())
    }

    @Test
    fun postureAbstainsAtMidpointAndWhenSeparationTooSmall() {
        val proto = PosturePrototypeModel()
        proto.replaceSamplesForHand(HandSide.LEFT, listOf(-0.01f to 0.5f, -0.012f to 0.5f, -0.008f to 0.5f))
        proto.replaceSamplesForHand(HandSide.RIGHT, listOf(0.01f to 0.5f, 0.012f to 0.5f, 0.008f to 0.5f))
        assertTrue("左右中心仅差约 1.1° 时不应宣布就绪", !proto.isReady)

        val proto2 = PosturePrototypeModel()
        proto2.replaceSamplesForHand(HandSide.LEFT, listOf(-0.05f to 0.5f, -0.052f to 0.5f, -0.048f to 0.5f))
        proto2.replaceSamplesForHand(HandSide.RIGHT, listOf(0.05f to 0.5f, 0.052f to 0.5f, 0.048f to 0.5f))
        assertTrue(proto2.isReady)
        val (dirMid, confMid) = proto2.estimate(0f, 0.5f, 0.1f)
        assertTrue("正处两手中间时方向应接近 0 (dir=$dirMid)", kotlin.math.abs(dirMid) < 0.2f)
        assertTrue("正处两手中间时置信度应低、主动弃权 (conf=$confMid)", confMid < 0.25f)
        val (dirLeft, confLeft) = proto2.estimate(-0.05f, 0.5f, 0.1f)
        assertTrue(dirLeft < -0.4f && confLeft > 0.4f)
    }

    @Test
    fun staleMultiFingerSnapshotDoesNotFreezePostureSwitch() {
        val fusion = GripFusionEngine().apply { updateTuning(ImuTuning()) }
        var now = 100_000L
        fusion.beginNewSession(HandSide.RIGHT, 0f, now)
        // 触控流在多指状态下中断留下的陈旧快照（证据已过期 10 秒）
        val stale = TouchFeatureData(
            directionScore = 0.8f, confidence = 0.9f, multiFingerSuppressed = true,
            evidenceTimestampMs = now - 10_000L, timestampMs = now - 10_000L
        )
        val imu = ImuEstimate(
            rollRad = -0.05f, pitchRad = 0.5f, rollFastRad = -0.05f,
            gyroMag = 0.1f, linMag = 0.1f, postureDir = -0.85f, postureConf = 0.8f
        )
        var switched = false
        for (i in 0 until 100) {
            now += 20L
            val r = fusion.fuse(stale, imu, normalGate, true, now, 20L, false)
            if (r.suggestedSwitch == HandSide.LEFT) {
                fusion.commitSwitch(HandSide.LEFT, now)
                switched = true
                break
            }
        }
        assertTrue("陈旧多指标志不应冻结姿态换手", switched)
        assertEquals(HandSide.LEFT, fusion.committedSide())
    }

    @Test
    fun schmittCandidatePausesInsteadOfResettingOnBriefPressLock() {
        val lock = SchmittHandLock()
        lock.resetForNewCall(HandSide.RIGHT, 0L)
        lock.forceSide(HandSide.RIGHT, 0L)
        var now = 0L
        // 累计 200ms 候选（确认需 300ms）
        repeat(10) {
            now += 20L
            assertNull(lock.update(-0.6f, now, 20L, true, false, 0.25f, 300L, false))
        }
        // 短暂按压锁 200ms：只暂停不清零
        repeat(10) {
            now += 20L
            assertNull(lock.update(-0.6f, now, 20L, true, true, 0.25f, 300L, false))
        }
        // 恢复后只需再累计约 100ms 即可提议，而不是重新满 300ms
        var proposed: HandSide? = null
        var elapsed = 0L
        while (proposed == null && elapsed < 300L) {
            now += 20L
            elapsed += 20L
            proposed = lock.update(-0.6f, now, 20L, true, false, 0.25f, 300L, false)
        }
        assertEquals(HandSide.LEFT, proposed)
        assertTrue("暂停恢复后应在约 140ms 内提议 (实际 ${elapsed}ms)", elapsed <= 140L)
    }
}
