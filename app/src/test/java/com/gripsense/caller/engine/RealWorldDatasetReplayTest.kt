package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 真实公开数据集回放测试（非人工编造坐标）：
 * 1. PeerJ CS-487（CC-BY 4.0）：抽取自 133 名明确 left/right 标签手机用户的真实点击 X 与滑动平均/起止 X，
 *    逐条喂入生产 TouchFeatureExtractor + GripFusionEngine，验证左右手识别率（尤其左手召回率）。
 * 2. BB-MAS HandPhone：真实三星 Galaxy S6 在手持使用时采集的加速度计 + 陀螺仪原始时序，
 *    喂入生产 ImuFeatureModel + GripFusionEngine，验证真实噪声/微小晃动不会把左手判成右手，也不会产生数值异常。
 */
class RealWorldDatasetReplayTest {

    private fun loadResourceLines(name: String): List<String> {
        val stream = javaClass.classLoader?.getResourceAsStream(name)
            ?: throw AssertionError("找不到测试资源 $name")
        return stream.bufferedReader().use { it.readLines() }
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .drop(1) // header
    }

    @Test
    fun realPeerJTouchSessionsProduceHighLeftAndOverallAccuracyThroughProductionPipeline() {
        val lines = loadResourceLines("peerj_cs487_sample.csv")
        val byUser = LinkedHashMap<Int, MutableList<List<String>>>()
        for (line in lines) {
            val p = line.split(',')
            if (p.size < 7) continue
            byUser.getOrPut(p[0].toInt()) { ArrayList() }.add(p)
        }

        var totalUsers = 0
        var correctUsers = 0
        var leftTotal = 0
        var leftCorrect = 0
        var rightTotal = 0
        var rightCorrect = 0

        for ((uid, events) in byUser) {
            val trueHand = if (events.first()[1] == "left") HandSide.LEFT else HandSide.RIGHT
            val ext = TouchFeatureExtractor().apply { setScreenMetrics(1080, 2340) }
            val engine = GripFusionEngine().apply { updateTuning(ImuTuning()) }
            var now = 100_000L
            // 初始侧按 uid 奇偶各半分配（与真实标签独立），避免测试初始偏置
            val initialSide = if (uid % 2 == 0) HandSide.LEFT else HandSide.RIGHT
            engine.beginNewSession(initialSide, 0f, now)
            val imu = ImuEstimate(rollRad = 0.12f, pitchRad = 0.5f, gx = 1.2f, gy = 8.5f, gz = 4.5f, gyroMag = 0.12f)
            val gate = GateSnapshot(status = GateStatus.NORMAL)

            // 同一受试者连续使用同一只手完成自己的真实手势序列（模拟真人连续操作一段时间）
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
                    val xStart = x0
                    val xEnd = x1
                    val xCtrl = ((4f * xMean - xStart - xEnd) / 2f).coerceIn(0f, 1f)
                    val dy = if (y0 > 0.5f) -0.16f else 0.16f
                    val yEnd = (y0 + dy).coerceIn(0.10f, 0.90f)
                    val steps = 14
                    for (i in 0..steps) {
                        now += 20L
                        val t = i.toFloat() / steps
                        val px = (1 - t) * (1 - t) * xStart + 2 * (1 - t) * t * xCtrl + t * t * xEnd
                        val py = y0 + (yEnd - y0) * t
                        ext.onTouchFrame(listOf(RawTouchPoint(0, 1, px.coerceIn(0.01f, 0.99f), py, 9, 0)), now)
                        val r = engine.fuse(ext.getFeatureData(now), imu, gate, true, now, 20L, false)
                        if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
                    }
                    ext.onTouchFrame(emptyList(), now)
                    now += 250L
                }
            }
            // 会话末尾 500ms 静置收敛
            for (i in 0 until 25) {
                now += 20L
                val r = engine.fuse(ext.getFeatureData(now), imu, gate, true, now, 20L, false)
                if (r.suggestedSwitch != null) engine.commitSwitch(r.suggestedSwitch!!, now)
            }

            val predicted = engine.committedSide()
            totalUsers++
            if (predicted == trueHand) correctUsers++
            if (trueHand == HandSide.LEFT) {
                leftTotal++
                if (predicted == HandSide.LEFT) leftCorrect++
            } else {
                rightTotal++
                if (predicted == HandSide.RIGHT) rightCorrect++
            }
        }

        val overallAcc = correctUsers.toDouble() / totalUsers
        val leftRecall = leftCorrect.toDouble() / leftTotal
        val rightRecall = rightCorrect.toDouble() / rightTotal
        println(
            "PeerJ real per-user sessions ($totalUsers users): overall=${"%.1f".format(overallAcc * 100)}%, " +
                "LEFT recall=${"%.1f".format(leftRecall * 100)}% ($leftCorrect/$leftTotal), " +
                "RIGHT recall=${"%.1f".format(rightRecall * 100)}% ($rightCorrect/$rightTotal)"
        )

        assertTrue("真实受试者会话总准确率应 >= 90%（实际 ${overallAcc * 100}%）", overallAcc >= 0.90)
        assertTrue("左手召回率（用户核心痛点）应 >= 88%（实际 ${leftRecall * 100}%）", leftRecall >= 0.88)
        assertTrue("右手召回率应 >= 88%（实际 ${rightRecall * 100}%）", rightRecall >= 0.88)
    }

    @Test
    fun realBbMasImuStreamDoesNotFlipLeftHandToRightUnderSensorNoise() {
        val lines = loadResourceLines("bbmas_real_imu_sample.csv")
        assertTrue(lines.size > 200)

        val imuModel = ImuFeatureModel()
        val engine = GripFusionEngine()
        engine.updateTuning(ImuTuning())
        var now = 200_000L
        engine.beginNewSession(HandSide.LEFT, 0f, now)

        var countA = 0
        var countG = 0
        for (line in lines) {
            val p = line.split(',')
            if (p.size < 5) continue
            val tRel = p[0].toLong()
            val x = p[2].toFloat()
            val y = p[3].toFloat()
            val z = p[4].toFloat()
            val prevNow = now
            now = 200_000L + tRel
            val dt = (now - prevNow).coerceAtLeast(1L)
            if (p[1] == "A") {
                imuModel.onAccelerometer(x, y, z, now)
                countA++
            } else {
                imuModel.onGyroscope(x, y, z, now)
                countG++
            }
            val est = imuModel.currentEstimate(now, ImuTuning())
            val gate = GateEvaluator().evaluate(est.gx, est.gy, est.gz, est.gyroMag, false, false)
            val r = engine.fuse(null, est, gate, touchStreamAvailable = false, nowElapsedMs = now, dtMs = dt, pressLocked = false)
            assertTrue("方向分 S 不能为 NaN", r.s.isFinite())
            assertEquals("真实传感器噪声下单手静握绝不能无依据切到右手", HandSide.LEFT, r.committedSide)
        }
        assertTrue(countA > 100 && countG > 100)
        val finalEst = imuModel.currentEstimate(now, ImuTuning())
        val gMag = sqrt((finalEst.gx * finalEst.gx + finalEst.gy * finalEst.gy + finalEst.gz * finalEst.gz).toDouble())
        assertTrue("重力向量估计应收敛在地球重力附近（实测 gMag=$gMag）", gMag in 7.5..12.5)
    }
}
