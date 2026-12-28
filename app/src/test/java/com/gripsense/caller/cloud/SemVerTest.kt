package com.gripsense.caller.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemVerTest {

    @Test
    fun parsesReleaseTags() {
        assertEquals(SemVer(2, 19, 0), SemVer.parse("v2.19.0"))
        assertEquals(SemVer(2, 19, 0), SemVer.parse("2.19.0"))
        assertEquals(SemVer(2, 19, 0), SemVer.parse("2.19.0-gripsense-v27"))
        assertEquals(SemVer(3, 0, 1), SemVer.parse("V3.0.1-beta"))
        assertEquals(SemVer(1, 2, 0), SemVer.parse("1.2"))
    }

    @Test
    fun ignoresNonVersionTags() {
        assertNull(SemVer.parse("build-96"))
        assertNull(SemVer.parse(""))
        assertNull(SemVer.parse(null))
        assertNull(SemVer.parse("release"))
    }

    @Test
    fun ordersVersionsNumerically() {
        assertTrue(SemVer.parse("2.19.0")!! > SemVer.parse("2.18.9")!!)
        assertTrue(SemVer.parse("2.20.0")!! > SemVer.parse("2.19.99")!!)
        assertTrue(SemVer.parse("3.0.0")!! > SemVer.parse("2.99.99")!!)
        assertTrue(SemVer.parse("v2.19.0")!! > SemVer.parse("v2.18.0")!!)
    }
}
