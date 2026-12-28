package com.gripsense.caller.engine

import com.gripsense.caller.calibration.GripPoseCapture
import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GripPoseCaptureTest {

    private fun feed(cap: GripPoseCapture, startMs: Long, durMs: Long, gx: Float, gy: Float, gz: Float, gyro: Float, lin: Float): Long {
        var t = startMs
        val end = startMs + durMs
        while (t < end) {
            t += 20L
            cap.onFrame(t, gx, gy, gz, gyro, lin)
        }
        return t
    }

    @Test
    fun neverCompletesOnTimeoutWithoutEnoughStableSamples() {
        val cap = GripPoseCapture(targetStableSec = 1.8f)
        // 模拟用户一直动 30 秒：绝不能像旧向导那样超时强行判完成
        var t = 0L
        t = feed(cap, t, 30_000L, 1.2f, 4.5f, 7.5f, gyro = 1.2f, lin = 1.4f)
        assertEquals(GripPoseCapture.State.CAPTURING, cap.state)
        assertEquals(0f, cap.stableSec, 0.001f)
        assertNull(cap.buildResult())
    }

    @Test
    fun movingPauseKeepsProgressAndOnlyCapturesSteadyGravity() {
        val cap = GripPoseCapture(targetStableSec = 1.8f)
        var t = 0L
        // 先采 0.8 秒稳态（roll 对应 gx=-0.4, gy=5.0）
        t = feed(cap, t, 800L, -0.4f, 5.0f, 8.0f, gyro = 0.15f, lin = 0.2f)
        val halfProgress = cap.progress
        assertTrue("应已累计约 0.8s 进度", cap.stableSec in 0.7f..0.9f)

        // 再猛晃 2 秒（若旧逻辑混入样本会污染均值，新逻辑必须保留原进度且混入 0 个新样本）
        val prevStable = cap.stableSec
        t = feed(cap, t, 2000L, 6.0f, 3.0f, 5.0f, gyro = 2.5f, lin = 3.0f)
        assertEquals("晃动不应推进也不应清零已采进度", prevStable, cap.stableSec, 0.001f)

        // 回到稳态再采 1.2 秒（相同真实握姿 gx=-0.4, gy=5.0）
        t = feed(cap, t, 1400L, -0.4f, 5.0f, 8.0f, gyro = 0.12f, lin = 0.15f)
        assertEquals(GripPoseCapture.State.DONE, cap.state)
        val res = cap.buildResult()
        assertNotNull(res)
        val r = res!!
        assertEquals("median roll 应接近稳态真值（不被中间晃动污染）", kotlin.math.atan2(-0.4, 5.0).toFloat(), r.medianRoll, 0.03f)
        assertEquals(3, r.templatePoints.size)
        assertTrue(halfProgress in 0.4f..0.5f)
    }

    @Test
    fun replaceSamplesForHandClearsStaleWrongTemplates() {
        val proto = PosturePrototypeModel()
        // 预置一组错误的右手模板
        proto.learnExplicit(HandSide.RIGHT, 0.5f, 0.5f)
        // 重录右手为新角度
        proto.replaceSamplesForHand(HandSide.RIGHT, listOf(-0.02f to 0.9f, -0.021f to 0.91f, -0.019f to 0.89f))
        // 再写左手
        proto.replaceSamplesForHand(HandSide.LEFT, listOf(0.07f to 0.9f))
        assertTrue(proto.isReady)
        val (dirAtNewRight, conf) = proto.estimate(-0.02f, 0.9f, 0.1f)
        assertTrue("新右手角度应判右手（dir>0），不能残留旧模板误判 (dir=$dirAtNewRight)", dirAtNewRight > 0.3f)
        val (dirAtLeft, _) = proto.estimate(0.07f, 0.9f, 0.1f)
        assertTrue("左姿态应判左手 (dir<0)，实际 $dirAtLeft", dirAtLeft < -0.3f)
    }
}
