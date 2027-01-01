package com.gripsense.caller.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import kotlin.math.sin

/**
 * 灵序模型（LingSeq）打包资产与接入链路验证。
 */
class LingSeqModelTest {

    private fun loadModel(): LingSeqModel {
        val f = File("src/main/assets/hand_model/ling_seq/ling_seq_model.bin")
        assertTrue("灵序模型资产应存在于 main/assets 且约 51KB，实际存在=${f.exists()} 大小=${f.length()}", f.exists() && f.length() in 45_000L..60_000L)
        return FileInputStream(f).use { LingSeqModel.load(it) }
    }

    @Test
    fun modelAssetLoadsAndProducesBoundedScores() {
        val m = loadModel()
        val xs = FloatArray(20) { 0.20f + it * 0.006f }
        val ys = FloatArray(20) { -0.002f * it }
        val p = m.scorePhysical(xs, ys)
        assertTrue(p.directionScore in -1f..1f)
        assertTrue(p.probRight in 0f..1f)
        assertTrue("左侧位置滑动 probRight 应 < 0.5，实际 ${p.probRight}", p.probRight < 0.5f)
    }

    @Test
    fun mirrorAntisymmetryHoldsOnRealisticArcs() {
        val m = loadModel()
        for (k in 0 until 12) {
            val n = 18
            val baseX = if (k % 2 == 0) 0.18f else 0.62f
            val dx = if (k % 2 == 0) 0.14f else 0.12f
            val xs = FloatArray(n) { baseX + dx * (it.toFloat() / (n - 1)) + 0.012f * sin(it * 0.4f).toFloat() }
            val ysW = FloatArray(n) { -0.32f * (it.toFloat() / (n - 1)) }
            val fwd = m.scorePhysical(xs, ysW).directionScore
            val mirrorXs = FloatArray(n) { 1f - xs[it] }
            val mir = m.scorePhysical(mirrorXs, ysW).directionScore
            assertEquals("镜像后方向分应严格取反", -fwd, mir, 1e-4f)
        }
    }

    @Test
    fun leftAndRightThumbStrokesScoreInExpectedDirection() {
        val m = loadModel()
        // 左手拇指自然上滑弧线：起点靠左下 (0.20, 0)，向右上弯曲至 (0.34, -0.32*width)
        val lx = FloatArray(24) { 0.20f + 0.13f * (it / 23f) + 0.015f * sin(it / 23f * 3.14f).toFloat() }
        val ly = FloatArray(24) { -0.30f * (it / 23f) }
        // 右手拇指自然上滑弧线：起点靠右下 (0.82, 0)，向左上弯曲至 (0.66, -0.32*width)
        val rx = FloatArray(24) { 0.82f - 0.15f * (it / 23f) - 0.015f * sin(it / 23f * 3.14f).toFloat() }
        val ry = FloatArray(24) { -0.30f * (it / 23f) }
        val lScore = m.scorePhysical(lx, ly).directionScore
        val rScore = m.scorePhysical(rx, ry).directionScore
        assertTrue("左手典型弧线方向分应 < 0，实际 $lScore", lScore < 0f)
        assertTrue("右手典型弧线方向分应 > 0，实际 $rScore", rScore > 0f)
    }

    @Test
    fun defaultModeIsLingSeqAndLegacyNamesMigrate() {
        assertEquals(HandModelMode.LING_SEQ, HandModelModeRegistry.mode)
        assertEquals(HandModelMode.LING_SEQ, HandModelMode.fromName(null))
        assertEquals(HandModelMode.LING_SEQ, HandModelMode.fromName("NEW_LR"))
        assertEquals(HandModelMode.LING_SEQ, HandModelMode.fromName("UNKNOWN"))
        assertEquals(HandModelMode.BLEND, HandModelMode.fromName("BLEND"))
        assertEquals(HandModelMode.CLASSIC, HandModelMode.fromName("CLASSIC"))
    }

    @Test
    fun touchExtractorUsesLingSeqInDefaultModeWithoutCrashing() {
        val m = loadModel()
        val oldMode = HandModelModeRegistry.mode
        try {
            HandModelModeRegistry.mode = HandModelMode.LING_SEQ
            val ext = TouchFeatureExtractor().apply {
                setScreenMetrics(1080, 2340)
                explicitLingSeqModel = m
            }
            var now = 50_000L
            // 模拟右手拇指在右半屏连续上滑（物理距离 0.25 屏高 ≈ 0.54 屏宽，触发子轨迹结算）
            for (i in 0 until 30) {
                now += 20L
                val f = i / 29f
                val x = 0.80f - 0.12f * f
                val y = 0.76f - 0.20f * f
                ext.onTouchFrame(listOf(RawTouchPoint(0, 1, x, y, 8, 0)), now)
            }
            ext.onTouchFrame(emptyList(), now + 40L)
            val snap = ext.getFeatureData(now + 40L)
            assertTrue("右手侧滑动经灵序模型接入后方向分应为正，实际 ${snap.directionScore}", snap.directionScore > 0f)
        } finally {
            HandModelModeRegistry.mode = oldMode
        }
    }
}
