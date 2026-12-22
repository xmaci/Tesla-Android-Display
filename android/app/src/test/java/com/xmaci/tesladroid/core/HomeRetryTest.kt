package com.xmaci.tesladroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRetryTest {
    /** Opened again and again while the car screen stays empty (the bug: once only), less often after five tries. */
    @Test fun repeatsWhileEmpty() {
        val h = HomeRetry(); h.reset(0); h.top("com.waze", 1000); h.top("-", 10_000)
        assertFalse(h.due(11_000))
        val at = (12_000L..130_000L step 2000).filter { h.due(it) }
        assertTrue("$at", at.size >= 7); assertTrue(at.first() <= 14_000)
        assertTrue(at.zipWithNext().take(4).all { (a, b) -> b - a in 6000..8000 }); assertTrue(at.last() - at[at.size - 2] >= 30_000)
        h.top("com.xmaci.tesladroid", 131_000); assertFalse(h.due(200_000))
    }
    /** An app the person just opened gets its time to start. */
    @Test fun leavesAnOpeningAppAlone() { val h = HomeRetry(); h.top("a", 0); h.top("-", 1000); h.opening(5000, true); assertFalse(h.due(10_000)); assertTrue(h.due(11_000)) }
    /** A phone that never tells what is on top: three tries for a lost first start, then nothing; never over a person's app. */
    @Test fun silentPhoneIsLeftAlone() {
        val h = HomeRetry(); h.reset(0); h.top("-", 1000); assertEquals(3, (0L..600_000L step 2000).count { h.due(it) })
        val g = HomeRetry(); g.reset(0); g.top("-", 1000); g.opening(2000, true); assertEquals(0, (0L..600_000L step 2000).count { g.due(it) })
    }
}
