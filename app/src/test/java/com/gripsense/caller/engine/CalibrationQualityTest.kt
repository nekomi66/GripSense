package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationQualityTest {
    @Test
    fun emptySamplesReturnInsufficient() {
        assertEquals(-1, PosturePrototypeModel().calibrationQuality())
    }

    @Test
    fun wellSeparatedTemplatesScoreHigh() {
        val m = PosturePrototypeModel()
        m.replaceSamplesForHand(HandSide.LEFT, listOf(-0.20f to 0.5f, -0.21f to 0.5f, -0.19f to 0.5f))
        m.replaceSamplesForHand(HandSide.RIGHT, listOf(0.20f to 0.5f, 0.21f to 0.5f, 0.19f to 0.5f))
        assertTrue("quality=${m.calibrationQuality()}", m.calibrationQuality() >= 80)
    }

    @Test
    fun overlappingTemplatesScoreLow() {
        val m = PosturePrototypeModel()
        m.replaceSamplesForHand(HandSide.LEFT, listOf(-0.02f to 0.5f, 0.03f to 0.5f, -0.04f to 0.5f))
        m.replaceSamplesForHand(HandSide.RIGHT, listOf(0.02f to 0.5f, -0.03f to 0.5f, 0.04f to 0.5f))
        assertTrue("quality=${m.calibrationQuality()}", m.calibrationQuality() < 55)
    }

    @Test
    fun multiSceneCalibrationIsReadyAndRecognizesBothHands() {
        val m = PosturePrototypeModel()
        // 4 个不同场景（竖握、低头、举高、躺姿），每场景 3 个子段模板
        val leftPts = listOf(
            -0.11f to 0.45f, -0.10f to 0.46f, -0.12f to 0.44f,
            -0.05f to 0.85f, -0.04f to 0.86f, -0.06f to 0.84f,
            -0.15f to 0.15f, -0.14f to 0.16f, -0.16f to 0.14f,
            0.03f to -0.60f, 0.02f to -0.59f, 0.04f to -0.61f
        )
        val rightPts = listOf(
            0.07f to 0.45f, 0.08f to 0.46f, 0.06f to 0.44f,
            0.09f to 0.85f, 0.10f to 0.86f, 0.08f to 0.84f,
            0.05f to 0.15f, 0.06f to 0.16f, 0.04f to 0.14f,
            0.14f to -0.60f, 0.15f to -0.59f, 0.13f to -0.61f
        )
        m.replaceSamplesForHand(HandSide.LEFT, leftPts)
        m.replaceSamplesForHand(HandSide.RIGHT, rightPts)
        assertTrue("multi-scene should be ready", m.isReady)
        assertTrue("quality=${m.calibrationQuality()}", m.calibrationQuality() >= 75)
        val (lDir, lConf) = m.estimate(-0.11f, 0.45f, 0.05f)
        val (rDir, rConf) = m.estimate(0.07f, 0.45f, 0.05f)
        assertTrue("left dir=$lDir conf=$lConf", lDir < -0.5f && lConf >= 0.4f)
        assertTrue("right dir=$rDir conf=$rConf", rDir > 0.5f && rConf >= 0.4f)
    }
}
