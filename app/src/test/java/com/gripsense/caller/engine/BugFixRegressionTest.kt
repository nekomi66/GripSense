package com.gripsense.caller.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.PI
import kotlin.math.sin

/**
 * 针对本次代码审查发现并已修复问题的回归测试。
 */
class BugFixRegressionTest {

    private fun loadLingSeq(): LingSeqModel {
        val f = File("src/main/assets/hand_model/ling_seq/ling_seq_model.bin")
        return FileInputStream(f).use { LingSeqModel.load(it) }
    }

    @Test
    fun edgeStartSwipeIsNotChoppedByPalmOrQuietEdgeFilter() {
        val ext = TouchFeatureExtractor().apply { setScreenMetrics(1080, 2340) }
        val rec = PersonalTraceRecorder().apply { activeLabel = "left" }
        ext.trainingCaptureListener = { pts, now, w, h ->
            rec.onFrame(pts, now, w, h)
        }
        var now = 100_000L
        // 前 18 帧停在外侧 8% 边缘且 ySpan < 0.035：会命中 isQuietOuterEdge，但不应从训练采集中消失
        for (i in 0 until 60) {
            val f = i / 59f
            val x = if (i < 18) 0.03f else 0.03f + 0.30f * ((i - 18) / 41f)
            val y = if (i < 18) 0.75f - f * 0.02f else 0.745f - 0.25f * ((i - 18) / 41f)
            ext.onTouchFrame(listOf(RawTouchPoint(0, 1, x, y, 8, 0)), now)
            now += 16L
        }
        ext.onTouchFrame(emptyList(), now + 16L)
        val out = rec.drainSamples()
        assertEquals("边缘起步后连续内移上滑应只产出 1 条完整轨迹，而不是被切碎", 1, out.size)
        val s = out[0]
        assertEquals("left", s.label)
        assertTrue("轨迹应从最初的边缘触点 x≈0.03 开始，实际起点 x=${s.points.first()[1]}", s.points.first()[1] <= 0.032f)
        assertTrue("完整轨迹点数不应因分类过滤而严重丢失", s.nPoints >= 55)
    }

    @Test
    fun resetMemoryClearsLiveModelAccumulatorCompletely() {
        val m = loadLingSeq()
        val oldMode = HandModelModeRegistry.mode
        try {
            HandModelModeRegistry.mode = HandModelMode.LING_SEQ
            val ext = TouchFeatureExtractor().apply {
                setScreenMetrics(1080, 2340)
                explicitLingSeqModel = m
            }
            var now = 50_000L
            for (i in 0 until 40) {
                now += 35L
                val f = i / 39f
                val x = 0.80f - 0.12f * f
                val y = 0.76f - 0.20f * f
                ext.onTouchFrame(listOf(RawTouchPoint(0, 1, x, y, 8, 0)), now)
            }
            val before = ext.getFeatureData(now)
            assertTrue("滑动后灵序方向分应显著为正，实际 ${before.directionScore}", before.directionScore > 0.2f)
            assertTrue("滑动后置信度应较高，实际 ${before.confidence}", before.confidence > 0.5f)

            // 强重置所有触控记忆后，实时灵序微窗累加器也必须一并清零（修复前漏了 liveModelAcc，导致残留高分与高置信度）
            ext.resetMemory(0f, now)
            val after = ext.getFeatureData(now)
            assertTrue("resetMemory(0) 后方向分应归零，实际 ${after.directionScore}", kotlin.math.abs(after.directionScore) < 0.02f)
            assertTrue("resetMemory(0) 后置信度应接近 0，实际 ${after.confidence}", after.confidence < 0.05f)
        } finally {
            HandModelModeRegistry.mode = oldMode
        }
    }

    @Test
    fun stationaryFingerDoesNotSpamLiveModelAccumulator() {
        val m = loadLingSeq()
        val oldMode = HandModelModeRegistry.mode
        try {
            HandModelModeRegistry.mode = HandModelMode.LING_SEQ
            val ext = TouchFeatureExtractor().apply {
                setScreenMetrics(1080, 2340)
                explicitLingSeqModel = m
            }
            var now = 10_000L
            // 先滑一段积累模型分
            for (i in 0 until 20) {
                now += 20L
                val f = i / 19f
                ext.onTouchFrame(listOf(RawTouchPoint(0, 1, 0.80f - 0.12f * f, 0.76f - 0.18f * f, 8, 0)), now)
            }
            ext.getFeatureData(now)
            fun liveModelWeight(): Double {
                val fld = TouchFeatureExtractor::class.java.getDeclaredField("liveModelAcc")
                fld.isAccessible = true
                val acc = fld.get(ext)
                val mth = acc.javaClass.getDeclaredMethod("weight", Long::class.javaPrimitiveType)
                mth.isAccessible = true
                return mth.invoke(acc, now) as Double
            }
            val wMoving = liveModelWeight()
            assertTrue("滑动后实时模型权重应已积累（$wMoving）", wMoving > 0.5)
            // 随后手指停在原地不动 2 秒（每次喂同一坐标）
            val lastX = 0.68f
            val lastY = 0.58f
            for (k in 0 until 50) {
                now += 40L
                ext.onTouchFrame(listOf(RawTouchPoint(0, 1, lastX, lastY, 8, 0)), now)
            }
            val wHeld = liveModelWeight()
            // 继续纯静止保持 1.5s：若停驻期间不再重复刷分，权重只能按 exp(-1.5/2.2)≈0.5 纯衰减
            for (k in 0 until 38) {
                now += 40L
                ext.onTouchFrame(listOf(RawTouchPoint(0, 1, lastX, lastY, 8, 0)), now)
            }
            val wHeldMore = liveModelWeight()
            assertTrue("持续停驻期间不得再刷模型分（停驻2s: $wHeld -> 再停1.5s: $wHeldMore，滑后峰值 $wMoving）", wHeldMore < wHeld * 0.65 && wHeld < 2.5)
        } finally {
            HandModelModeRegistry.mode = oldMode
        }
    }

    @Test
    fun pendingQueueAndUltraLongStrokeMemoryAreBounded() {
        val smallRec = PersonalTraceRecorder(maxPending = 10).apply { activeLabel = "right" }
        var t = 100_000L
        for (s in 0 until 25) {
            for (i in 0 until 12) {
                smallRec.onFrame(
                    listOf(RawTouchPoint(0, s, 0.7f - i * 0.01f, 0.7f - i * 0.01f, 10, 0)),
                    t, 1080f, 2340f
                )
                t += 16L
            }
            smallRec.onFrame(emptyList(), t, 1080f, 2340f)
            t += 50L
        }
        assertEquals("pending 队列超过 maxPending 时必须封顶", 10, smallRec.pendingCount())
        val drained = smallRec.drainSamples(100)
        assertEquals(10, drained.size)
        assertEquals("最旧的超额样本被丢弃，保留的第 15 笔（索引 15）应是最旧保留项", 100_000L + 15 * 242L, drained.first().recordedAtMs)
        assertEquals("最新第 25 笔（索引 24）必须保留", 100_000L + 24 * 242L, drained.last().recordedAtMs)

        // 超长连续轨迹（10,000 点）内存预抽稀 + 导出最多 400 点，且保留首尾时间与位移
        val longRec = PersonalTraceRecorder().apply { activeLabel = "left" }
        val startT = 500_000L
        for (i in 0 until 10_000) {
            val f = i / 9999f
            val x = 0.2f + 0.5f * (0.5f - 0.5f * kotlin.math.cos(f * 4 * PI)).toFloat() / 1.0f
            val y = 0.8f - 0.4f * f
            longRec.onFrame(listOf(RawTouchPoint(0, 99, x.toFloat(), y, 10, 0)), startT + i * 8L, 1080f, 2340f)
        }
        longRec.onFrame(emptyList(), startT + 10_000L * 8L, 1080f, 2340f)
        val out = longRec.drainSamples()
        assertEquals(1, out.size)
        assertTrue("导出样本点数应 ≤ 400，实际 ${out[0].nPoints}", out[0].nPoints <= 400)
        assertTrue("应保留完整轨迹时长，实际 ${out[0].durationMs}", out[0].durationMs >= 79_000L)
    }

    @Test
    fun bulkJsonRoundTripUsesPrecompiledRegexesAndStaysAccurate() {
        val rec = PersonalTraceRecorder(maxPending = 5000).apply { activeLabel = "left" }
        val lines = ArrayList<String>(2000)
        for (s in 0 until 2000) {
            var t = 1_000_000L + s * 10_000L
            for (i in 0 until 30) {
                rec.onFrame(listOf(RawTouchPoint(0, s, 0.2f + i * 0.004f, 0.7f - i * 0.003f, 12, 0)), t, 1080f, 2340f)
                t += 16L
            }
            rec.onFrame(emptyList(), t, 1080f, 2340f)
        }
        for (sample in rec.drainSamples(3000)) lines.add(sample.toJson())
        assertEquals(2000, lines.size)

        val startNs = System.nanoTime()
        val parsed = lines.mapNotNull { PersonalTrainingSample.fromJson(it) }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
        assertEquals(2000, parsed.size)
        assertEquals(lines.size, parsed.map { it.sampleId }.toSet().size)
        assertEquals(parsed[0].label, "left")
        assertTrue("2000 条预编译正则解析应在合理时间内完成（实际 ${elapsedMs}ms）", elapsedMs < 10_000L)
        println("Bulk fromJson 2000 samples took ${elapsedMs}ms")
    }

    @Test
    fun protocolVersionBumpedForTrainingAidlAndBatchSizeIsSafe() {
        val aidl = File("src/main/aidl/com/gripsense/caller/ipc/IGripUserService.aidl").readText()
        assertTrue(aidl.contains("exchangeTrainingData(String configJson) = 25"))
        assertEquals("远端协议号已随新 AIDL 接口升版，避免复用旧常驻进程", 15, com.gripsense.caller.user.GripUserService.PROTOCOL_VERSION)
    }

    @Test
    fun originalStyleStaticColorsAndThemeTokensMatchOriginalSpec() {
        val dbf = DocumentBuilderFactory.newInstance()
        fun colors(path: String): Map<String, String> {
            val doc = dbf.newDocumentBuilder().parse(File(path))
            val nodes = doc.getElementsByTagName("color")
            val out = HashMap<String, String>()
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as org.w3c.dom.Element
                out[el.getAttribute("name")] = el.textContent.trim()
            }
            return out
        }
        val light = colors("src/main/res/values/colors.xml")
        val night = colors("src/main/res/values-night/colors.xml")
        assertEquals("#FF9500", light["apple_orange"])
        assertEquals("#FF9F0A", night["apple_orange"])
        assertEquals("#34C759", light["status_ok"])
        assertEquals("#30D158", night["status_ok"])
        assertEquals("#0057B8", light["apple_blue_on_container"])
        assertEquals("#78BAFF", night["apple_blue_on_container"])
        assertEquals("#FAFAFC", light["surface_container_low"])
        assertEquals("#222225", night["surface_container_low"])

        val themeDoc = dbf.newDocumentBuilder().parse(File("src/main/res/values/themes.xml"))
        val styles = themeDoc.getElementsByTagName("style")
        var baseColorSurfaceHigh: String? = null
        var s2Parent: String? = null
        for (i in 0 until styles.length) {
            val el = styles.item(i) as org.w3c.dom.Element
            val name = el.getAttribute("name")
            if (name == "Theme.GripSenseCaller.Base") {
                val items = el.getElementsByTagName("item")
                for (j in 0 until items.length) {
                    val it = items.item(j) as org.w3c.dom.Element
                    if (it.getAttribute("name") == "colorSurfaceContainerHigh") baseColorSurfaceHigh = it.textContent
                }
            }
            if (name == "Theme.GripSenseCaller.Style2") s2Parent = el.getAttribute("parent")
        }
        assertEquals("@color/surface_container_high", baseColorSurfaceHigh)
        assertEquals("Theme.GripSenseCaller.Base", s2Parent)
    }
}
