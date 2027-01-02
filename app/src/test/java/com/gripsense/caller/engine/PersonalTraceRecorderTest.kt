package com.gripsense.caller.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 个人训练数据采集记录器与导出格式验证。
 */
class PersonalTraceRecorderTest {

    private fun feedStroke(
        rec: PersonalTraceRecorder,
        slot: Int,
        trackId: Int,
        startX: Float,
        startY: Float,
        dx: Float,
        dy: Float,
        n: Int = 20,
        startMs: Long = 10_000L
    ): Long {
        var now = startMs
        for (i in 0 until n) {
            val f = i / (n - 1f)
            rec.onFrame(listOf(RawTouchPoint(slot, trackId, startX + dx * f, startY + dy * f, 10, 0)), now, 1080f, 2340f)
            now += 16L
        }
        // 抬手帧：空点列表触发立即结算
        rec.onFrame(emptyList(), now + 16L, 1080f, 2340f)
        return now + 16L
    }

    @Test
    fun labelsBindAtStrokeStartAndSurviveLabelSwitchMidStroke() {
        val rec = PersonalTraceRecorder()
        rec.activeLabel = "left"
        // 先手动投喂前半段（不抬手），中途切标签到 right
        var now = 10_000L
        for (i in 0 until 10) {
            rec.onFrame(listOf(RawTouchPoint(0, 1, 0.20f + i * 0.01f, 0.60f - i * 0.01f, 9, 0)), now, 1080f, 2340f)
            now += 16L
        }
        rec.activeLabel = "right"
        for (i in 10 until 20) {
            rec.onFrame(listOf(RawTouchPoint(0, 1, 0.20f + i * 0.01f, 0.60f - i * 0.01f, 9, 0)), now, 1080f, 2340f)
            now += 16L
        }
        rec.onFrame(emptyList(), now + 20L, 1080f, 2340f)
        val firstBatch = rec.drainSamples()
        assertEquals(1, firstBatch.size)
        assertEquals("left", firstBatch[0].label)

        // 再划一条右手轨迹
        rec.activeLabel = "right"
        feedStroke(rec, 0, 2, 0.8f, 0.7f, -0.15f, -0.12f, 20, now + 100L)
        val secondBatch = rec.drainSamples()
        assertEquals(1, secondBatch.size)
        assertEquals("right", secondBatch[0].label)
    }

    @Test
    fun tinyJitterIsFilteredAndTimeoutExpiresStalledStroke() {
        val rec = PersonalTraceRecorder()
        rec.activeLabel = "right"
        // 极短抖动（1mm 级）不应成为样本
        for (i in 0 until 12) {
            rec.onFrame(listOf(RawTouchPoint(1, 5, 0.5f + i * 0.0002f, 0.5f, 8, 0)), 20_000L + i * 16L, 1080f, 2340f)
        }
        rec.expireStale(20_500L)
        assertTrue(rec.drainSamples().isEmpty())

        // 有效轨迹但一直没有抬手（无新帧），停顿超时后应自动结算
        rec.onFrame(listOf(RawTouchPoint(2, 7, 0.70f, 0.70f, 9, 0)), 30_000L, 1080f, 2340f)
        for (i in 1 until 15) {
            rec.onFrame(listOf(RawTouchPoint(2, 7, 0.70f - i * 0.012f, 0.70f - i * 0.012f, 9, 0)), 30_000L + i * 16L, 1080f, 2340f)
        }
        assertTrue("未抬手前不应立即输出未超时轨迹", rec.pendingCount() == 0)
        rec.expireStale(31_000L)
        val out = rec.drainSamples()
        assertEquals(1, out.size)
        assertEquals("right", out[0].label)
        assertTrue(out[0].nPoints >= 10)
    }

    @Test
    fun jsonAndCsvExportRoundTripAndFormatAreValid() {
        val rec = PersonalTraceRecorder()
        rec.activeLabel = "left"
        feedStroke(rec, 0, 1, 0.18f, 0.72f, 0.12f, -0.18f, 24)
        rec.activeLabel = "right"
        feedStroke(rec, 0, 2, 0.82f, 0.72f, -0.12f, -0.18f, 18, startMs = 50_000L)
        val samples = rec.drainSamples()
        assertEquals(2, samples.size)

        for (s in samples) {
            val json = s.toJson()
            val back = PersonalTrainingSample.fromJson(json)
            assertNotNull("JSON 应能被本类解析还原", back)
            assertEquals(s.sampleId, back!!.sampleId)
            assertEquals(s.label, back.label)
            assertEquals(s.nPoints, back.nPoints)
            assertEquals(s.points[0][1], back.points[0][1], 1e-4f)
        }

        val csv = PersonalTrainingSample.toCsv(samples)
        val lines = csv.trim().split("\n")
        val expectedPointRows = samples.sumOf { it.nPoints } + 1
        assertEquals("CSV 应为表头 + 每点一行", expectedPointRows, lines.size)
        assertTrue(lines[0].startsWith("sample_id,label,point_index,t_rel_ms,x_norm,y_norm"))
        for (line in lines.drop(1)) {
            assertEquals(9, line.split(",").size)
        }
    }

    @Test
    fun stopCaptureFlushesLastUnliftedStrokeWithoutLosingLabel() {
        val rec = PersonalTraceRecorder()
        rec.activeLabel = "left"
        for (i in 0 until 12) {
            rec.onFrame(listOf(RawTouchPoint(0, 1, 0.25f + i * 0.012f, 0.6f - i * 0.01f, 9, 0)), 40_000L + i * 16L, 1080f, 2340f)
        }
        // 用户点停止采集（手指还没抬起）：activeLabel 置 null 后仍跟踪该轨迹到抬起
        rec.activeLabel = null
        rec.onFrame(emptyList(), 40_300L, 1080f, 2340f)
        val out = rec.drainSamples()
        assertEquals(1, out.size)
        assertEquals("left", out[0].label)
    }

    @Test
    fun imuSampleJsonAndMixedCsvRoundTrip() {
        val imu = PersonalTrainingSample(
            sampleId = "imu_1000_1",
            label = "left",
            recordedAtMs = 1000L,
            durationMs = 1500L,
            screenWidthPx = 1080f,
            screenHeightPx = 2340f,
            points = emptyList(),
            sampleType = PersonalTrainingSample.TYPE_IMU,
            imuPoints = listOf(
                floatArrayOf(0f, -1.2f, 6.5f, 7.1f, 0.01f, -0.02f, 0.03f),
                floatArrayOf(40f, -1.3f, 6.4f, 7.2f, 0.02f, -0.01f, 0.01f)
            )
        )
        val json = imu.toJson()
        val back = PersonalTrainingSample.fromJson(json)
        assertNotNull("IMU JSON 应能还原", back)
        assertEquals(PersonalTrainingSample.TYPE_IMU, back!!.sampleType)
        assertEquals("left", back.label)
        assertEquals(2, back.nPoints)
        assertEquals(-1.2f, back.imuPoints[0][1], 1e-4f)
        assertEquals(0.03f, back.imuPoints[0][6], 1e-4f)

        val rec = PersonalTraceRecorder()
        rec.activeLabel = "right"
        feedStroke(rec, 0, 1, 0.8f, 0.7f, -0.15f, -0.12f, 10, 2000L)
        val touch = rec.drainSamples().first()

        val csv = PersonalTrainingSample.toCsv(listOf(touch, imu))
        val lines = csv.trim().split("\n")
        assertTrue(lines[0].contains("sample_type,ax,ay,az,gx,gy,gz"))
        assertEquals(1 + touch.nPoints + imu.nPoints, lines.size)
        for (line in lines.drop(1)) {
            assertEquals(16, line.split(",").size)
        }
    }
}
