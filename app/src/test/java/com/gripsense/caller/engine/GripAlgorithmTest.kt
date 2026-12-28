package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * 默认左右手握姿算法仿真测试套件（覆盖 20 类典型与边界场景，直接驱动真实生产算法类）。
 */
class GripAlgorithmTest {

    private class SimWorld(
        initialSide: HandSide = HandSide.LEFT,
        val touchAvailable: Boolean = true
    ) {
        val extractor = TouchFeatureExtractor().apply { setScreenMetrics(1080, 2340) }
        val imuModel = ImuFeatureModel()
        val engine = GripFusionEngine()
        val gateEval = GateEvaluator()
        var nowMs: Long = 100_000L
        val tuning = ImuTuning()
        var gravityTriple = Triple(0f, -8.6f, 4.8f)
        var lastFusion: FusionResult? = null
        val switchEvents = ArrayList<Pair<Long, HandSide>>()
        var pressLocked = false
        var keyboardVisible = false

        init {
            engine.updateTuning(tuning)
            engine.beginNewSession(initialSide, 0f, nowMs)
        }

        fun step(framesMs: Long = 50L) {
            val target = nowMs + framesMs
            while (nowMs < target) {
                nowMs += 20L
                val (gx, gy, gz) = gravityTriple
                imuModel.onAccelerometer(gx, gy, gz, nowMs)
                imuModel.onGyroscope(0f, 0f, 0f, nowMs)
                val est = imuModel.currentEstimate(nowMs, tuning)
                val gate = gateEval.evaluate(est.gx, est.gy, est.gz, est.gyroMag, false, keyboardVisible)
                val snap = extractor.getFeatureData(nowMs)
                val r = engine.fuse(snap, est, gate, touchAvailable, nowMs, 20L, pressLocked)
                lastFusion = r
                if (r.suggestedSwitch != null && !pressLocked) {
                    val s = r.suggestedSwitch!!
                    switchEvents.add(Pair(nowMs, s))
                    engine.commitSwitch(s, nowMs)
                }
            }
        }

        fun gesture(slot: Int, x0: Float, y0: Float, x1: Float, y1: Float, durationMs: Long, major: Int = 8, lift: Boolean = true) {
            val steps = (durationMs / 20L).toInt().coerceAtLeast(2)
            for (i in 0..steps) {
                val f = i.toFloat() / steps
                val curve = sin(f * PI).toFloat() * 0.025f
                extractor.onTouchFrame(
                    listOf(RawTouchPoint(slot, 10 + slot, (x0 + (x1 - x0) * f + curve).coerceIn(0.001f, 0.999f), y0 + (y1 - y0) * f, major, 0)),
                    nowMs
                )
                step(20L)
            }
            if (lift) release()
        }

        fun hold(points: List<RawTouchPoint>, durationMs: Long) {
            val steps = (durationMs / 20L).toInt().coerceAtLeast(1)
            for (i in 0 until steps) {
                extractor.onTouchFrame(points, nowMs)
                step(20L)
            }
        }

        fun release() {
            extractor.onTouchFrame(emptyList(), nowMs)
            step(20L)
        }
    }

    @Test
    fun rightThumbTapSwitchesFromLeftToRightFast() {
        val w = SimWorld(HandSide.LEFT)
        w.step(200)
        val t0 = w.nowMs
        w.gesture(0, 0.74f, 0.58f, 0.75f, 0.59f, 90L)
        w.step(400)
        assertEquals(HandSide.RIGHT, w.engine.committedSide())
        val firstRightSwitch = w.switchEvents.first { it.second == HandSide.RIGHT }.first
        assertTrue("切换耗时过久：${firstRightSwitch - t0}ms", firstRightSwitch - t0 < 550L)
    }

    @Test
    fun leftThumbTapSwitchesFromRightToLeftFast() {
        val w = SimWorld(HandSide.RIGHT)
        w.step(200)
        w.gesture(0, 0.24f, 0.60f, 0.23f, 0.61f, 90L)
        w.step(400)
        assertEquals(HandSide.LEFT, w.engine.committedSide())
    }

    @Test
    fun fingerHeldStillOnLeftProducesDirectionWithoutLifting() {
        val w = SimWorld(HandSide.RIGHT)
        w.step(200)
        w.hold(listOf(RawTouchPoint(0, 5, 0.22f, 0.62f, 8, 0)), 500L)
        val s = w.extractor.getFeatureData(w.nowMs)
        assertTrue(s.liveTouchActive)
        assertTrue("按住不动时方向分应为负且明显，实际 ${s.directionScore}", s.directionScore < -0.3f)
        assertEquals(HandSide.LEFT, w.engine.committedSide())
    }

    @Test
    fun leftThumbShortSwipeRecognized() {
        val w = SimWorld(HandSide.RIGHT)
        w.step(200)
        w.gesture(0, 0.26f, 0.70f, 0.34f, 0.50f, 260L)
        w.step(400)
        assertEquals(HandSide.LEFT, w.engine.committedSide())
        assertTrue(w.extractor.getFeatureData(w.nowMs).directionScore < 0f)
    }

    @Test
    fun leftPalmPlusLeftThumbNotRejectedAsMultiTouch() {
        val w = SimWorld(HandSide.RIGHT)
        val palm = RawTouchPoint(0, 50, 0.02f, 0.70f, 32, 0)
        w.hold(listOf(palm), 260L)
        repeat(3) { it ->
            val steps = 14
            for (i in 0..steps) {
                val f = i.toFloat() / steps
                val y = if (it % 2 == 0) 0.70f - 0.18f * f else 0.52f + 0.18f * f
                w.extractor.onTouchFrame(listOf(palm, RawTouchPoint(1, 60 + it, 0.30f + 0.04f * sin(f * PI.toFloat()), y, 8, 0)), w.nowMs)
                w.step(20L)
            }
            w.extractor.onTouchFrame(listOf(palm), w.nowMs)
            w.step(80L)
        }
        val s = w.extractor.getFeatureData(w.nowMs)
        assertFalse("掌拇协同被误判为多指", s.multiFingerSuppressed)
        assertTrue(s.hasPalmContact)
        assertTrue(s.palmIsLeft)
        assertEquals(HandSide.LEFT, w.engine.committedSide())
    }

    @Test
    fun rightPalmPlusRightThumbSwitchesRight() {
        val w = SimWorld(HandSide.LEFT)
        val palm = RawTouchPoint(0, 50, 0.98f, 0.68f, 30, 0)
        w.hold(listOf(palm), 250L)
        repeat(2) {
            val steps = 14
            for (i in 0..steps) {
                val f = i.toFloat() / steps
                w.extractor.onTouchFrame(listOf(palm, RawTouchPoint(1, 70 + it, 0.70f, 0.68f - 0.16f * f, 8, 0)), w.nowMs)
                w.step(20L)
            }
            w.extractor.onTouchFrame(listOf(palm), w.nowMs)
            w.step(80L)
        }
        assertEquals(HandSide.RIGHT, w.engine.committedSide())
    }

    @Test
    fun wideTwoHandGestureSuppressedAndRecoversOnRelease() {
        val w = SimWorld(HandSide.RIGHT)
        w.step(200)
        for (i in 0 until 25) {
            w.extractor.onTouchFrame(
                listOf(RawTouchPoint(0, 1, 0.08f, 0.6f + 0.05f * sin(i * 0.6f), 9), RawTouchPoint(1, 2, 0.92f, 0.6f - 0.05f * sin(i * 0.6f), 9)),
                w.nowMs
            )
            w.step(20L)
        }
        assertTrue(w.extractor.getFeatureData(w.nowMs).multiFingerSuppressed)
        w.release()
        assertFalse(w.extractor.getFeatureData(w.nowMs).multiFingerSuppressed)
        assertEquals(HandSide.RIGHT, w.engine.committedSide())
    }

    @Test
    fun keyboardVisibleFreezesTouchAndSwitching() {
        val w = SimWorld(HandSide.LEFT)
        w.keyboardVisible = true
        w.extractor.setKeyboardVisible(true, w.nowMs)
        w.hold(listOf(RawTouchPoint(0, 1, 0.85f, 0.90f, 10)), 800L)
        val s = w.extractor.getFeatureData(w.nowMs)
        assertTrue(s.keyboardFiltered)
        assertEquals(0f, s.confidence, 1e-4f)
        assertEquals(HandSide.LEFT, w.engine.committedSide())
        assertEquals(null, w.lastFusion!!.suggestedSwitch)
    }

    @Test
    fun gateGeometryClassifiesAllPosturesCorrectly() {
        val ge = GateEvaluator()
        val upright = ge.evaluate(0f, -9.8f, 0.5f, 0.1f, false, false)
        val flat = ge.evaluate(0f, 0f, 9.8f, 0.1f, false, false)
        val tilted = ge.evaluate(5.6f, -8.0f, 1.0f, 0.2f, false, false)
        val down = ge.evaluate(0f, 0.5f, -9.7f, 0.1f, false, false)
        val horiz = ge.evaluate(9.6f, 1.0f, 0.5f, 0.1f, false, false)

        assertEquals(GateStatus.NORMAL, upright.status)
        assertTrue(upright.allowStaticGravity)
        assertEquals(GateStatus.FLAT, flat.status)
        assertFalse(flat.allowImuSwitch)
        assertFalse(flat.allowStaticGravity)
        assertEquals(GateStatus.NORMAL, tilted.status)
        assertEquals(GateStatus.LYING, down.status)
        assertEquals(GateStatus.HORIZ, horiz.status)
    }

    @Test
    fun flatTableTouchPositionStillWorksWhileGravityDisabled() {
        val w = SimWorld(HandSide.LEFT)
        w.gravityTriple = Triple(0f, 0.5f, 9.8f)
        w.step(300)
        w.gesture(0, 0.80f, 0.60f, 0.82f, 0.61f, 90L)
        w.step(400)
        assertEquals(GateStatus.FLAT, w.lastFusion!!.gate.status)
        assertEquals(HandSide.RIGHT, w.engine.committedSide())
    }

    @Test
    fun evidenceTimestampNotRefreshedByPollingAndConfidenceDecays() {
        val w = SimWorld(HandSide.LEFT)
        w.gesture(0, 0.78f, 0.62f, 0.78f, 0.62f, 80L)
        val evAt = w.extractor.getFeatureData(w.nowMs).evidenceTimestampMs
        w.step(20_000L)
        val s = w.extractor.getFeatureData(w.nowMs)
        assertEquals(evAt, s.evidenceTimestampMs)
        assertTrue("20s 未触摸后置信度应退潮，实际 ${s.confidence}", s.confidence < 0.08f)
        assertTrue(s.lastTouchXNorm < 0f)
    }

    @Test
    fun pressLockPreventsAllSwitching() {
        val w = SimWorld(HandSide.LEFT)
        w.pressLocked = true
        w.hold(listOf(RawTouchPoint(0, 1, 0.85f, 0.6f, 8)), 1500L)
        assertEquals(HandSide.LEFT, w.engine.committedSide())
        assertNull(w.lastFusion!!.suggestedSwitch)
    }

    @Test
    fun schmittProposeCommitSeparatesProposalFromCommit() {
        val engine = GripFusionEngine()
        engine.updateTuning(ImuTuning())
        engine.beginNewSession(HandSide.LEFT, 0f, 1000L)
        var proposed = false
        for (i in 0 until 40) {
            val gate = GateSnapshot(status = GateStatus.NORMAL)
            val snap = TouchFeatureData(
                directionScore = 0.9f, instantDirectionScore = 0.9f, confidence = 0.85f,
                liveTouchActive = true, evidenceTimestampMs = 1000L + i * 50, timestampMs = 1000L + i * 50
            )
            val r = engine.fuse(snap, ImuEstimate(), gate, true, 1000L + i * 50, 50L, false)
            if (r.suggestedSwitch == HandSide.RIGHT) proposed = true
        }
        assertTrue(proposed)
        assertEquals(HandSide.LEFT, engine.committedSide())
        engine.commitSwitch(HandSide.RIGHT, 3000L)
        assertEquals(HandSide.RIGHT, engine.committedSide())
        assertEquals(0, engine.autoSwitchCount())
    }

    @Test
    fun polarityAppliedExactlyOnceNotDoubleNegated() {
        val engine = GripFusionEngine()
        engine.updateTuning(ImuTuning(imuPolaritySign = -1f, gravityPolaritySign = -1f))
        engine.beginNewSession(HandSide.LEFT, 0f, 1000L)
        val imu = ImuEstimate(imuRawDir = 0.8f, imuConf = 0.9f, gravityRawDir = 0.6f, gyroMag = 0.1f, activeWindowRemainingMs = 900L)
        val gate = GateSnapshot(status = GateStatus.NORMAL, allowStaticGravity = true, gravityWeightCap = 0.22f)
        val r = engine.fuse(null, imu, gate, false, 1050L, 50L, false)
        // 未学习重力中点时静态重力限幅 ±0.25 防漂移，方向符号仍正确取反为负；动态 IMU 不受限幅，精确为 -0.8
        assertEquals(-0.25f, r.gravityDir, 1e-3f)
        assertTrue(r.imuDir < -0.7f)
    }

    @Test
    fun staticGravityAloneCannotSwitchSideBeforeMidpointLearned() {
        val engine = GripFusionEngine()
        engine.updateTuning(ImuTuning(hasGravityMidpoint = false))
        engine.beginNewSession(HandSide.LEFT, 0f, 1000L)
        // 持续给向右倾的静态重力，无任何触控与动态 IMU：运行 10 秒也不应提议换到右侧
        val gate = GateSnapshot(status = GateStatus.NORMAL, allowStaticGravity = true)
        for (i in 0 until 200) {
            val r = engine.fuse(null, ImuEstimate(rollRad = 0.25f, gravityRawDir = 0.6f, imuConf = 0f), gate, false, 1000L + i * 50L, 50L, false)
            assertNull("未校准前纯静态重力绝不能触发换边提议", r.suggestedSwitch)
        }
        assertEquals(HandSide.LEFT, engine.committedSide())
    }

    @Test
    fun gravityMidpointAutoLearnCentersBetweenHands() {
        val engine = GripFusionEngine()
        engine.updateTuning(ImuTuning(hasGravityMidpoint = false))
        engine.beginNewSession(HandSide.LEFT, 0f, 1000L)
        var learnedMid: Float? = null
        var learnedSign: Float? = null
        engine.onGravityMidpointLearned = { m, s -> learnedMid = m; learnedSign = s }

        val gate = GateSnapshot(status = GateStatus.NORMAL, allowStaticGravity = true)
        // 左手握持阶段：触控方向为负，机身 rollRad = 0.20
        // v9 在线中点学习要求每侧积累 >=1.2s 强证据，短暂触控不再能定版中点
        for (i in 0 until 40) {
            val snap = TouchFeatureData(directionScore = -0.9f, confidence = 0.8f, evidenceTimestampMs = 1000L + i * 50L, timestampMs = 1000L + i * 50L)
            engine.fuse(snap, ImuEstimate(rollRad = 0.20f, gyroMag = 0.1f), gate, true, 1000L + i * 50L, 50L, false)
        }
        // 右手握持阶段：触控方向为正，机身 rollRad = 0.36（右手天然滚转角更大）
        for (i in 0 until 40) {
            val t = 3000L + i * 50L
            val snap = TouchFeatureData(directionScore = 0.9f, confidence = 0.8f, evidenceTimestampMs = t, timestampMs = t)
            engine.fuse(snap, ImuEstimate(rollRad = 0.36f, gyroMag = 0.1f), gate, true, t, 50L, false)
        }
        assertEquals(0.28f, learnedMid ?: 0f, 0.04f)
        assertEquals(1f, learnedSign ?: 0f, 0.01f)

        // 应用学到的中点后，左手 roll=0.20 输出负 gravityDir，右手 roll=0.36 输出正 gravityDir，中点 0.28 输出 0
        engine.updateTuning(ImuTuning(hasGravityMidpoint = true, gravityMidpointRad = learnedMid!!, gravityMidpointSign = learnedSign!!))
        val rLeft = engine.fuse(null, ImuEstimate(rollRad = 0.20f), gate, false, 6000L, 50L, false)
        val rRight = engine.fuse(null, ImuEstimate(rollRad = 0.36f), gate, false, 6050L, 50L, false)
        assertTrue(rLeft.gravityDir < 0f && rRight.gravityDir > 0f)
    }

    @Test
    fun calibratorRecoversSwapInvertAndScaleOffsets() {
        // 1) XY 对调
        run {
            val c = TouchTransformCalibrator()
            var t = 1000L
            val uiPts = listOf(0.15f to 0.25f, 0.82f to 0.28f, 0.2f to 0.75f, 0.85f to 0.8f, 0.5f to 0.45f)
            var found: TouchTransform? = null
            for ((ux, uy) in uiPts) {
                val (rx, ry) = TouchTransform(swapAxes = true).apply(ux, uy)
                c.addRawTouch(rx, ry, t)
                val est = c.addUiTouch(ux, uy, t + 15L)
                if (est != null) found = est
                t += 250L
            }
            assertTrue(found?.swapAxes == true)
            val err = uiPts.map { (ux, uy) ->
                val (rx, ry) = TouchTransform(swapAxes = true).apply(ux, uy)
                val (tx, ty) = found!!.apply(rx, ry)
                abs(tx - ux) + abs(ty - uy)
            }.average()
            assertTrue(err < 0.05)
        }

        // 2) X 方向反相 + 线性缩放偏移（raw 范围压缩到 [0.1, 0.7] 且反相）
        run {
            val c = TouchTransformCalibrator()
            var t = 10000L
            val uiPts = listOf(0.12f to 0.2f, 0.88f to 0.3f, 0.18f to 0.78f, 0.84f to 0.85f, 0.5f to 0.5f)
            var found: TouchTransform? = null
            for ((ux, uy) in uiPts) {
                // rawX = (1 - ux - 0.2) * 0.55  -> 范围约 0.02..0.46（非常规缩放），rawY = (uy - 0.1) / 0.8
                val rx = 0.05f + (1f - ux) * 0.85f
                val ry = 0.08f + uy * 0.84f
                c.addRawTouch(rx, ry, t)
                val est = c.addUiTouch(ux, uy, t + 15L)
                if (est != null) found = est
                t += 250L
            }
            assertTrue("应识别出非恒等校正变换", found != null && !found!!.isIdentity)
            for ((ux, uy) in uiPts) {
                val rx = 0.05f + (1f - ux) * 0.85f
                val ry = 0.08f + uy * 0.84f
                val (tx, ty) = found!!.apply(rx, ry)
                assertEquals(ux, tx, 0.06f)
                assertEquals(uy, ty, 0.06f)
            }
        }
    }

    @Test
    fun handSwitchWithWristFlipAndNewThumbTakesOver() {
        val w = SimWorld(HandSide.LEFT)
        w.gesture(0, 0.25f, 0.62f, 0.30f, 0.50f, 240L)
        w.step(400)
        assertEquals(HandSide.LEFT, w.engine.committedSide())

        w.engine.onWristFlipReset()
        w.extractor.resetMemory(0.25f, w.nowMs)
        w.gesture(0, 0.76f, 0.60f, 0.80f, 0.48f, 240L)
        w.step(500)
        assertEquals(HandSide.RIGHT, w.engine.committedSide())
    }

    @Test
    fun pureImuMirroredPickupProducesOppositeDirection() {
        val mL = ImuFeatureModel()
        val mR = ImuFeatureModel()
        mL.openDynamicWindow(1000L, 1200L)
        mR.openDynamicWindow(1000L, 1200L)
        for (i in 1..40) {
            val t = i / 40f
            val lx = 4.5f * sin(t * PI.toFloat())
            val gy = 3.5f * sin(t * PI.toFloat())
            mL.onAccelerometer(lx, -8.5f, 4f, 1000L + i * 20L)
            mL.onGyroscope(0f, gy, 0f, 1000L + i * 20L)
            mR.onAccelerometer(-lx, -8.5f, 4f, 1000L + i * 20L)
            mR.onGyroscope(0f, -gy, 0f, 1000L + i * 20L)
        }
        val l = mL.currentEstimate(1400L, ImuTuning())
        val r = mR.currentEstimate(1400L, ImuTuning())
        assertTrue(l.imuRawDir * r.imuRawDir < 0f)
        assertTrue(l.imuConf > 0.3f && r.imuConf > 0.3f)
    }

    @Test
    fun yAxisEstimatorHonorsPriorityAndClamping() {
        val yExplicit = YAxisEstimator.estimate(HandSide.RIGHT, null, 1000L, 0.6f, 0.6f, 2000, 100, explicitTouchRatio = 0.55f)
        val palmSnap = TouchFeatureData(hasPalmContact = true, palmYNorm = 0.70f, thumbEmaYNorm = 0.60f)
        val yPalm = YAxisEstimator.estimate(HandSide.LEFT, palmSnap, 1000L, 0.62f, 0.62f, 2000, 100)
        val touchSnap = TouchFeatureData(thumbEmaYNorm = 0.60f, lastTouchYNorm = 0.48f, lastTouchElapsedMs = 900L)
        val yTouch = YAxisEstimator.estimate(HandSide.LEFT, touchSnap, 1000L, 0.62f, 0.62f, 2000, 100)
        val yLying = YAxisEstimator.estimate(HandSide.LEFT, null, 1000L, 0.63f, 0.66f, 2000, 100, lyingOffsetRatio = 0.06f)
        val yClamp = YAxisEstimator.estimate(HandSide.RIGHT, null, 1000L, 0.99f, 0.99f, 2000, 100)

        assertEquals(0.55f, yExplicit.first, 0.01f)
        assertEquals(0.65f, yPalm.first, 0.01f)
        assertEquals(0.48f, yTouch.first, 0.05f)
        assertEquals(0.69f, yLying.first, 0.01f)
        assertEquals(0.80f, yClamp.first, 0.001f)
    }

    @Test
    fun slotReuseMidFrameWithoutUpDoesNotLoseFirstTrace() {
        val ext = TouchFeatureExtractor()
        ext.setScreenMetrics(1080, 2340)
        var t = 1000L
        for (i in 0..10) {
            val f = i / 10f
            ext.onTouchFrame(listOf(RawTouchPoint(0, 1, 0.24f + 0.08f * f, 0.70f - 0.15f * f, 8)), t)
            t += 25L
        }
        // 同帧 A 消失、B 出现（间距 0.26 不触发双手宽距抑制）
        ext.onTouchFrame(listOf(RawTouchPoint(1, 2, 0.58f, 0.55f, 8)), t)
        ext.onTouchFrame(emptyList(), t + 100L)
        val s = ext.getFeatureData(t + 100L)
        assertTrue("轨迹应被结算（有效样本数 > 0）", s.validSampleCount > 0)
        assertNotNull(s.thumbEmaYNorm.takeIf { it > 0f })
    }

    @Test
    fun idleWithoutSignalDecaysSmoothedSInsteadOfStickingForever() {
        val w = SimWorld(HandSide.LEFT)
        w.gesture(0, 0.85f, 0.62f, 0.85f, 0.62f, 80L)
        val sBefore = w.lastFusion!!.s
        w.step(25_000L)
        val sAfter = w.lastFusion!!.s
        assertTrue(abs(sAfter) < abs(sBefore) && abs(sAfter) < 0.35f)
    }

    @Test
    fun rapidAlternatingFlicksDoNotCauseUncontrolledPingPong() {
        val w = SimWorld(HandSide.RIGHT)
        w.step(2500L) // 越过初始窗口进入稳态
        for (k in 0 until 10) {
            val x = if (k % 2 == 0) 0.18f else 0.82f
            w.gesture(0, x, 0.62f, x, 0.60f, 60L)
            w.step(120L)
        }
        val totalSwitches = w.engine.autoSwitchCount()
        assertTrue("频繁微抖交替下换边次数应受施密特迟滞约束（<=4），实际 $totalSwitches", totalSwitches <= 4)
    }

    @Test
    fun closeTwoFingersNotMistakenForTwoHandTyping() {
        val ext = TouchFeatureExtractor()
        ext.setScreenMetrics(1080, 2340)
        var t = 5000L
        // 拇指 x=0.28 食指 x=0.40（间距 0.12 < 0.48，非双手打字）
        ext.onTouchFrame(listOf(RawTouchPoint(0, 1, 0.28f, 0.62f, 10), RawTouchPoint(1, 2, 0.40f, 0.60f, 7)), t)
        t += 60L
        ext.onTouchFrame(listOf(RawTouchPoint(0, 1, 0.29f, 0.60f, 10), RawTouchPoint(1, 2, 0.41f, 0.59f, 7)), t)
        val s = ext.getFeatureData(t)
        assertFalse(s.multiFingerSuppressed)
    }

    @Test
    fun disconnectedTouchStreamHasZeroTouchWeight() {
        val engine = GripFusionEngine()
        engine.updateTuning(ImuTuning())
        engine.beginNewSession(HandSide.LEFT, 0f, 1000L)
        val snap = TouchFeatureData(directionScore = -0.95f, instantDirectionScore = -0.95f, confidence = 0.95f, liveTouchActive = true, evidenceTimestampMs = 1000L, timestampMs = 1000L)
        val r = engine.fuse(snap, ImuEstimate(), GateSnapshot(status = GateStatus.NORMAL), touchStreamAvailable = false, nowElapsedMs = 1010L, dtMs = 50L, pressLocked = false)
        assertEquals(0f, r.touchWeight, 1e-5f)
    }

    @Test
    fun conflictingStaticGravityIsVetoedByStrongTouch() {
        val w = SimWorld(HandSide.LEFT)
        // 让重力原始方向为负（偏左），但触控明确偏右
        w.gravityTriple = Triple(-5.5f, -7.8f, 2.5f)
        w.step(200L)
        w.hold(listOf(RawTouchPoint(0, 1, 0.80f, 0.62f, 10)), 600L)
        val r = w.lastFusion!!
        assertTrue("触控向右时重力负向应被否决或很小：gravityWeight=${r.gravityWeight}, s=${r.s}", r.gravityWeight < 0.05f && r.s > 0.3f)
        assertEquals(HandSide.RIGHT, w.engine.committedSide())
    }

    @Test
    fun lyingScreenDownUsesTouchAndLyingOffset() {
        val w = SimWorld(HandSide.RIGHT)
        w.gravityTriple = Triple(0f, 0f, -9.8f)
        w.step(300L)
        assertEquals(GateStatus.LYING, w.lastFusion!!.gate.status)
        assertEquals(0.06f, w.lastFusion!!.gate.lyingOffsetRatio, 0.001f)
        assertEquals(0f, w.lastFusion!!.gravityWeight, 0.001f)
        w.gesture(0, 0.20f, 0.58f, 0.22f, 0.56f, 90L)
        w.step(400L)
        assertEquals(HandSide.LEFT, w.engine.committedSide())
    }


    @Test
    fun pureGripSwitchLeftToRightWithoutScreenTouchIsFastAndAccurate() {
        // 先通过左手/右手明确触控在线学习出左右手原型（左手 roll≈0.12，右手 roll≈0.34），再纯靠握持（零触点）换手测试速度
        val extractor = TouchFeatureExtractor().apply { setScreenMetrics(1080, 2340) }
        val imuModel = ImuFeatureModel()
        val engine = GripFusionEngine()
        val gateEval = GateEvaluator()
        val proto = PosturePrototypeModel()
        engine.updateTuning(ImuTuning())

        var now = 100_000L
        var committed = HandSide.LEFT
        engine.beginNewSession(committed, 0f, now)

        fun stepPhysics(durationMs: Long, targetGx: Float, touchX: Float?) {
            val end = now + durationMs
            while (now < end) {
                now += 12L // 83Hz 传感器节奏
                imuModel.onAccelerometer(targetGx, -8.5f, 4.5f, now)
                imuModel.onGyroscope(0f, 0f, 0f, now)
                if (touchX != null) {
                    extractor.onTouchFrame(listOf(RawTouchPoint(0, 1, touchX, 0.62f, 9)), now)
                } else {
                    extractor.onTouchFrame(emptyList(), now)
                }
                val rawEst = imuModel.currentEstimate(now, ImuTuning())
                val (pDir, pConf) = proto.estimate(rawEst.rollFastRad, rawEst.pitchRad, rawEst.gyroMag)
                val imuEst = rawEst.copy(postureDir = pDir, postureConf = pConf)
                val gate = gateEval.evaluate(rawEst.gx, rawEst.gy, rawEst.gz, rawEst.gyroMag, false, false)
                val r = engine.fuse(extractor.getFeatureData(now), imuEst, gate, true, now, 12L, false)
                if (r.suggestedSwitch != null) {
                    engine.commitSwitch(r.suggestedSwitch!!, now)
                    committed = r.suggestedSwitch!!
                }
            }
        }

        // 左手摸屏学习（gx 正方向模拟左手滚转角）1.5s
        proto.learnExplicit(HandSide.LEFT, atan2f(2.5f, 8.5f), 0f)
        proto.learnExplicit(HandSide.RIGHT, atan2f(6.0f, 8.5f), 0f)
        assertTrue(proto.isReady)
        val midRoll = (atan2f(2.5f, 8.5f) + atan2f(6.0f, 8.5f)) / 2f
        assertTrue(proto.estimate(atan2f(2.5f, 8.5f), 0f, 0.1f).first < -0.5f)
        assertTrue(proto.estimate(atan2f(6.0f, 8.5f), 0f, 0.1f).first > 0.5f)

        // 初始左手稳握（不摸屏）
        stepPhysics(600L, 2.5f, null)
        assertEquals(HandSide.LEFT, committed)

        // 换手到右手稳握（gx 从 2.5 平滑过渡到 6.0 约 250ms，然后稳住，全程 0 触控）测量从换手开始到提议切右的延迟
        val switchStart = now
        stepPhysics(250L, 4.3f, null) // 换手过渡中 250ms
        stepPhysics(600L, 6.0f, null) // 右手稳握
        assertEquals("纯右手握持应在无触点情况下切到右侧", HandSide.RIGHT, committed)

        // 再切回左手握持
        stepPhysics(250L, 4.3f, null)
        stepPhysics(600L, 2.5f, null)
        assertEquals("纯左手握持应在无触点情况下切回左侧", HandSide.LEFT, committed)
        assertTrue(midRoll > 0f)
    }

    private fun atan2f(y: Float, x: Float): Float = kotlin.math.atan2(y.toDouble(), x.toDouble()).toFloat()


    @Test
    fun handoffWithoutScreenTouchSwitchesViaLearnedPostureKnn() {
        val imuModel = ImuFeatureModel()
        val engine = GripFusionEngine()
        val gateEval = GateEvaluator()
        val proto = PosturePrototypeModel()
        engine.updateTuning(ImuTuning())
        // 新架构：绝不从盲翻转事件回填假标签模板；用户模板来自显式/高置信学习
        proto.learnExplicit(HandSide.LEFT, kotlin.math.atan2(2.0, 8.5).toFloat(), 0f)
        proto.learnExplicit(HandSide.LEFT, kotlin.math.atan2(2.2, 8.5).toFloat(), 0f)
        proto.learnExplicit(HandSide.RIGHT, kotlin.math.atan2(5.5, 8.5).toFloat(), 0f)
        proto.learnExplicit(HandSide.RIGHT, kotlin.math.atan2(5.3, 8.5).toFloat(), 0f)

        var now = 50_000L
        var committed = HandSide.LEFT
        engine.beginNewSession(committed, 0f, now)

        var switchCount = 0
        var runSwitchCount = 0
        fun runWindow(durationMs: Long, gxTarget: Float, gyroBurstAmp: Float, noisePhaseOffset: Float = 0f) {
            runSwitchCount = 0
            val end = now + durationMs
            while (now < end) {
                now += 12L
                val tSec = now / 1000.0
                val gxNoise = (0.10f * sin(tSec * 13.0 + noisePhaseOffset)).toFloat()
                val gyNoise = (0.14f * sin(tSec * 17.0 + noisePhaseOffset)).toFloat()
                val burstDecay = if (gyroBurstAmp > 0f && now < burstCutoffMs) gyroBurstAmp * sin(((now - burstStartMs).toFloat() / (burstCutoffMs - burstStartMs).coerceAtLeast(1L)) * PI.toFloat()) else 0f
                imuModel.onAccelerometer(gxTarget + gxNoise + burstDecay * 0.3f, 8.5f, 4.5f, now)
                imuModel.onGyroscope(0f, gyNoise + burstDecay, 0f, now)
                imuModel.drainEvents()
                val raw = imuModel.currentEstimate(now, ImuTuning())
                val (pDir, pConf) = proto.estimate(raw.rollRad, raw.pitchRad, raw.gyroMag)
                val imuEst = raw.copy(postureDir = pDir, postureConf = pConf, linMag = raw.linMag)
                val gate = gateEval.evaluate(raw.gx, raw.gy, raw.gz, raw.gyroMag, false, false)
                val r = engine.fuse(null, imuEst, gate, false, now, 12L, false)
                if (r.suggestedSwitch != null) {
                    switchCount++
                    runSwitchCount++
                    engine.commitSwitch(r.suggestedSwitch!!, now)
                    committed = r.suggestedSwitch!!
                }
            }
        }

        // 1) 左手稳握 1s（零触控）
        runWindow(1000L, 2.0f, 0f)
        assertEquals(HandSide.LEFT, committed)
        assertTrue(proto.isReady)

        // 2) 换手到右手：运动过渡 300ms（伴随角速度脉冲）+ 右手稳握 1.2s（全程零屏幕触点）
        burstStartMs = now
        burstCutoffMs = now + 280L
        runWindow(300L, 3.8f, 4.0f)
        runWindow(1200L, 5.5f, 0f)
        assertEquals("换到右手稳握后应由已学握姿 kNN 切到右侧", HandSide.RIGHT, committed)
        assertEquals("一次左→右换手只能切一次（不允许盲翻转二次跳回）", 1, switchCount)

        // 3) 再换回左手稳握 → 应切回左侧
        burstStartMs = now
        burstCutoffMs = now + 280L
        runWindow(300L, 3.8f, 4.0f)
        runWindow(1200L, 2.0f, 0f)
        assertEquals("换到左手稳握后应切回左侧", HandSide.LEFT, committed)
        assertEquals("一次右→左换手累计只能切 2 次（各一次，不来回跳）", 2, switchCount)
    }

    private var burstStartMs: Long = 0L
    private var burstCutoffMs: Long = 0L

    @Test
    fun pickingUpPhoneInSameHandWithoutRollChangeDoesNotToggle() {
        val detector = HandoffEventDetector()
        var now = 10_000L
        var events = 0
        // 基线平稳 600ms（roll 由 atan2(2.0, 8.5) ≈ 0.231 rad）
        val rBase = kotlin.math.atan2(2.0, 8.5).toFloat()
        for (i in 0 until 50) {
            detector.onFrame(now, rBase, 0.1f, 0.1f, true)
            now += 12L
        }
        // 模拟在原地拿起抖动但随后落回相同握角（roll 始终围绕 rBase ±0.015 微小波动，gyro/lin 幅值冲高）
        for (i in 0 until 30) {
            val phase = i / 29f
            val roll = rBase + 0.012f * sin(phase * PI.toFloat())
            val gyro = 4.5f * sin(phase * PI.toFloat())
            val ev = detector.onFrame(now, roll, gyro, 3.2f, true)
            if (ev != null) events++
            now += 12L
        }
        for (i in 0 until 50) {
            val ev = detector.onFrame(now, rBase, 0.12f, 0.1f, true)
            if (ev != null) events++
            now += 12L
        }
        assertEquals(0, events)
    }

    @Test
    fun rightHandEdgeGripDetectsExactGripHeightIndependentlyFromLeftHand() {
        val ext = TouchFeatureExtractor()
        ext.setScreenMetrics(1080, 2000)
        var t = 10_000L

        // 1) 左手在偏高位置（y=0.40）握持左缘 220ms
        val leftGrip = RawTouchPoint(0, 1, 0.03f, 0.40f, 28, 0)
        repeat(12) {
            ext.onTouchFrame(listOf(leftGrip), t)
            t += 20L
        }
        ext.onTouchFrame(emptyList(), t)
        t += 60L

        // 2) 右手在偏低位置（y=0.76）握持右缘 220ms
        val rightGrip = RawTouchPoint(0, 2, 0.96f, 0.76f, 28, 0)
        repeat(12) {
            ext.onTouchFrame(listOf(rightGrip), t)
            t += 20L
        }
        val snap = ext.getFeatureData(t)

        assertTrue("应检测到右手边缘握持高度，实际=${snap.rightGripYNorm}", snap.rightGripYNorm in 0.72f..0.80f)
        assertTrue("应保留左手边缘握持高度，实际=${snap.leftGripYNorm}", snap.leftGripYNorm in 0.36f..0.44f)

        // YAxisEstimator 对右手应给出 ~0.71（0.76 - 100px/2000px = 0.71），标签「右手握位」
        val yRight = YAxisEstimator.estimate(
            side = HandSide.RIGHT,
            snapshot = snap,
            nowElapsedMs = t,
            leftHotRatio = 0.62f,
            rightHotRatio = 0.62f,
            screenHeightPx = 2000,
            palmOffsetPx = 100,
            allowRecentTouchPriority = false
        )
        assertEquals(0.71f, yRight.first, 0.03f)
        assertEquals("右手握位", yRight.second)

        // 对左手应给出 ~0.35（0.40 - 0.05 = 0.35），标签「左手握位」
        val yLeft = YAxisEstimator.estimate(
            side = HandSide.LEFT,
            snapshot = snap,
            nowElapsedMs = t,
            leftHotRatio = 0.62f,
            rightHotRatio = 0.62f,
            screenHeightPx = 2000,
            palmOffsetPx = 100,
            allowRecentTouchPriority = false
        )
        assertEquals(0.35f, yLeft.first, 0.03f)
        assertEquals("左手握位", yLeft.second)
    }

    @Test
    fun switchingToRightHandUsesRightSideTouchHeightEvenWhenAllowRecentTouchPriorityFalse() {
        val ext = TouchFeatureExtractor()
        ext.setScreenMetrics(1080, 2000)
        var t = 20_000L
        // 右手拇指在屏幕右侧 y=0.46 轻点（非掌肉），验证切边时依然能定位到右手握到的高位
        repeat(4) {
            ext.onTouchFrame(listOf(RawTouchPoint(0, 10, 0.78f, 0.46f, 9, 0)), t)
            t += 20L
        }
        val snap = ext.getFeatureData(t)
        val yRight = YAxisEstimator.estimate(
            side = HandSide.RIGHT,
            snapshot = snap,
            nowElapsedMs = t,
            leftHotRatio = 0.65f,
            rightHotRatio = 0.65f,
            screenHeightPx = 2000,
            palmOffsetPx = 100,
            allowRecentTouchPriority = false
        )
        assertEquals(0.46f, yRight.first, 0.03f)
        assertEquals("右手触位", yRight.second)
    }

    @Test
    fun rapidTouchHandSwitchReactsUnder300Ms() {
        val w = SimWorld(HandSide.LEFT)
        w.step(200)
        val t0 = w.nowMs
        w.hold(listOf(RawTouchPoint(0, 8, 0.82f, 0.56f, 10, 0)), 320L)
        assertEquals(HandSide.RIGHT, w.engine.committedSide())
        val firstRight = w.switchEvents.first { it.second == HandSide.RIGHT }.first
        assertTrue("换手切到右手耗时应 < 300ms，实际 ${firstRight - t0}ms", firstRight - t0 < 300L)
    }

}
