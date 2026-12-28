package com.gripsense.caller.engine

import com.gripsense.caller.statemachine.HandSide
import org.junit.Assert.assertEquals
import org.junit.Test

class ShadowDecisionLogTest {
    @Test
    fun correctionWithinWindowCounted() {
        val log = ShadowDecisionLog()
        log.record(1_000, HandSide.RIGHT, manual = false, confidence = 0.8f)
        log.record(3_000, HandSide.LEFT, manual = true, confidence = 1f)
        val s = log.stats()
        assertEquals(1, s.autoSwitches)
        assertEquals(1, s.manualSwitches)
        assertEquals(1, s.corrections)
        assertEquals(1f, s.correctionRate, 0.001f)
    }

    @Test
    fun lateManualSwitchNotCorrection() {
        val log = ShadowDecisionLog()
        log.record(1_000, HandSide.RIGHT, manual = false, confidence = 0.8f)
        log.record(30_000, HandSide.LEFT, manual = true, confidence = 1f)
        assertEquals(0, log.stats().corrections)
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val log = ShadowDecisionLog()
        log.record(1_000, HandSide.LEFT, manual = false, confidence = 0.5f)
        log.record(2_000, HandSide.RIGHT, manual = true, confidence = 1f)
        val restored = ShadowDecisionLog()
        restored.decode(log.encode())
        assertEquals(log.stats(), restored.stats())
    }

    @Test
    fun capacityEvictsOldest() {
        val log = ShadowDecisionLog(capacity = 3)
        repeat(5) { log.record(it * 1_000L, HandSide.LEFT, manual = false, confidence = 0.5f) }
        assertEquals(3, log.stats().autoSwitches)
    }
}
