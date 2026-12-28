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
}
