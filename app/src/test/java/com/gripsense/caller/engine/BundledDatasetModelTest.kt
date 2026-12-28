package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/**
 * 验证「随 APK 打包的数据集与模型资产」真实存在、体量充足、可加载，且在严格未见用户上端到端有效。
 */
class BundledDatasetModelTest {

    private fun loadBundledModel(): BundledHandModel {
        val base = File("src/main/assets/hand_model")
        val bin = File(base, "model/hand_model.bin")
        val card = File(base, "model/model_card.properties")
        val subCsv = File(base, "dataset/clean_subtraces_train.csv")
        val clkCsv = File(base, "dataset/clean_clicks_train.csv")
        val imuCsv = File(base, "dataset/clean_imu_windows.csv")

        // 确认这些文件都在 main/assets 下（会被 AAPT 打进 APK，而非仅测试目录）
        assertTrue("子轨迹数据集 CSV 应 > 2MB，实际 ${subCsv.length()}", subCsv.length() > 2_000_000L)
        assertTrue("IMU 窗口数据集 CSV 应 > 4MB，实际 ${imuCsv.length()}", imuCsv.length() > 4_000_000L)
        assertTrue("点击数据集 CSV 行数应 > 400", clkCsv.readLines().size - 1 > 400)
        assertTrue("hand_model.bin 应存在且非空", bin.length() > 4_000L)

        val model = FileInputStream(bin).use { binIn ->
            FileInputStream(card).use { cardIn ->
                FileInputStream(subCsv).use { subIn ->
                    FileInputStream(clkCsv).use { clkIn ->
                        BundledHandModel.load(binIn, cardIn, subIn, clkIn)
                    }
                }
            }
        }
        assertEquals(15_118, model.subtraceSampleCount)
        assertTrue(model.clickSampleCount > 400)
        assertTrue("IMU 数据驱动阈值应被正确读取（非默认）", model.imuThresholds.motionStillMax < 0.85f)
        return model
    }

    @Test
    fun bundledCsvDatasetsArePackagedInMainAssetsWithExpectedScale() {
        val m = loadBundledModel()
        val imuLines = File("src/main/assets/hand_model/dataset/clean_imu_windows.csv").readLines()
        assertEquals("IMU 窗口数据集应为 30,833 个真实窗口", 30_833, imuLines.size - 1)

        // 验证 KDE 点击打分与 kNN 子轨迹打分方向合理
        assertTrue("左手典型点击位置 0.30 的 KDE 得分应明显偏左", m.clickScore(0.30f) < -0.3f)
        assertTrue("右手典型点击位置 0.75 的 KDE 得分应明显偏右", m.clickScore(0.75f) > 0.3f)

        // 直接取数据集 CSV 中真实的左手偏左子轨迹行与真实的右手偏右子轨迹行做端到端打分验证（不编造向量）
        val csvLines = File("src/main/assets/hand_model/dataset/clean_subtraces_train.csv").readLines()
        fun rowToF16(p: List<String>) = FloatArray(16) { p[4 + it].toFloat() }
        val leftRow = csvLines.first { l ->
            val p = l.split(',')
            p.size >= 21 && p[3] == "left" && p[5].toFloat() in 0.15f..0.30f && kotlin.math.abs(p[9].toFloat()) > 0.02f
        }
        val rightRow = csvLines.first { l ->
            val p = l.split(',')
            p.size >= 21 && p[3] == "right" && p[5].toFloat() in 0.70f..0.85f && kotlin.math.abs(p[9].toFloat()) > 0.02f
        }
        val sl = m.segmentScore(rowToF16(leftRow.split(',')))
        val sr = m.segmentScore(rowToF16(rightRow.split(',')))
        assertTrue("数据集真实左侧子轨迹综合模型分应偏左 ($sl)", sl < 0f)
        assertTrue("数据集真实右侧子轨迹综合模型分应偏右 ($sr)", sr > 0f)
        assertTrue("左侧分应显著小于右侧分 (sl=$sl, sr=$sr)", sl < sr - 0.3f)
    }

    @Test
    fun heldOut27UnseenUsersEndToEndWithBundledDatasetModelAreAccurate() {
        val model = loadBundledModel()
        // 同时确认全局 Handoff 阈值恢复默认，不污染其他测试
        val oldTh = BundledHandModelRegistry.imuThresholds
        try {
            BundledHandModelRegistry.imuThresholds = HandoffImuThresholds.DEFAULT

            val stream = javaClass.classLoader?.getResourceAsStream("peerj_heldout_test.csv")
                ?: throw AssertionError("缺少 peerj_heldout_test.csv")
            val lines = stream.bufferedReader().use { it.readLines() }
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .drop(1)

            val byUser = LinkedHashMap<Int, MutableList<List<String>>>()
            for (line in lines) {
                val p = line.split(',')
                byUser.getOrPut(p[0].toInt()) { ArrayList() }.add(p)
            }

            var uTot = 0
            var uCor = 0
            var lTot = 0
            var lCor = 0
            var rTot = 0
            var rCor = 0

            for ((uid, events) in byUser) {
                val trueHand = if (events.first()[1] == "left") HandSide.LEFT else HandSide.RIGHT
                val ext = TouchFeatureExtractor().apply {
                    setScreenMetrics(1080, 2340)
                    explicitBundledModel = model
                }
                val engine = GripFusionEngine().apply { updateTuning(ImuTuning()) }
                var now = 100_000L
                val initSide = if (uid % 2 == 0) HandSide.LEFT else HandSide.RIGHT
                engine.beginNewSession(initSide, 0f, now)
                val imu = ImuEstimate(rollRad = 0.12f, pitchRad = 0.5f, gx = 1.2f, gy = 8.5f, gz = 4.5f, gyroMag = 0.12f)
                val gate = GateSnapshot(status = GateStatus.NORMAL)

                for (p in events) {
                    val isClick = p[2] == "c"
                    val x0 = p[3].toFloat()
                    val y0 = p[4].toFloat().coerceIn(0.15f, 0.85f)
                    val xMean = p[5].toFloat()
                    val x1 = p[6].toFloat()
                    if (isClick) {
                        for (i in 0..5) {
                            now += 20L
                            ext.onTouchFrame(listOf(RawTouchPoint(0, 1, x0, y0, 9, 0)), now)
                            val r = engine.fuse(ext.getFeatureData(now), imu, gate, true, now, 20L, false)
                            if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
                        }
                        ext.onTouchFrame(emptyList(), now)
                        now += 120L
                    } else {
                        val xCtrl = ((4f * xMean - x0 - x1) / 2f).coerceIn(0f, 1f)
                        val dy = if (y0 > 0.5f) -0.16f else 0.16f
                        val yEnd = (y0 + dy).coerceIn(0.10f, 0.90f)
                        for (i in 0..14) {
                            now += 20L
                            val t = i.toFloat() / 14f
                            val px = (1 - t) * (1 - t) * x0 + 2 * (1 - t) * t * xCtrl + t * t * x1
                            val py = y0 + (yEnd - y0) * t
                            ext.onTouchFrame(listOf(RawTouchPoint(0, 1, px.coerceIn(0.01f, 0.99f), py, 9, 0)), now)
                            val r = engine.fuse(ext.getFeatureData(now), imu, gate, true, now, 20L, false)
                            if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
                        }
                        ext.onTouchFrame(emptyList(), now)
                        now += 250L
                    }
                }
                for (i in 0 until 25) {
                    now += 20L
                    val r = engine.fuse(ext.getFeatureData(now), imu, gate, true, now, 20L, false)
                    if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
                }

                val pred = engine.committedSide()
                uTot++
                if (pred == trueHand) uCor++
                if (trueHand == HandSide.LEFT) {
                    lTot++; if (pred == HandSide.LEFT) lCor++
                } else {
                    rTot++; if (pred == HandSide.RIGHT) rCor++
                }
            }

            val overall = uCor.toDouble() / uTot
            val lRec = lCor.toDouble() / lTot
            val rRec = rCor.toDouble() / rTot
            println(
                "BUNDLED MODEL HELD-OUT 27 UNSEEN USERS: overall=${"%.1f".format(overall * 100)}% ($uCor/$uTot), " +
                    "L recall=${"%.1f".format(lRec * 100)}% ($lCor/$lTot), R recall=${"%.1f".format(rRec * 100)}% ($rCor/$rTot)"
            )

            assertTrue("27 名完全未见用户总准确率应 >= 92%（实际 ${overall * 100}%）", overall >= 0.92)
            assertTrue("未见用户左手召回应 >= 85%（实际 ${lRec * 100}%）", lRec >= 0.85)
            assertTrue("未见用户右手召回应 >= 85%（实际 ${rRec * 100}%）", rRec >= 0.85)
        } finally {
            BundledHandModelRegistry.imuThresholds = oldTh
        }
    }
}
