package com.xmaci.tesladroid.core

import org.junit.Assert.assertTrue
import org.junit.Test

class StampTest {
    /** Many threads at once (page, helper, session): every time right, nothing thrown (a shared SimpleDateFormat fails this). */
    @Test fun manyThreads() {
        val want = (0 until 1000).map { BlackBox.stamp(1_766_000_000_000L + it * 61_007L) }
        val bad = java.util.concurrent.atomic.AtomicInteger()
        (0 until 8).map { Thread { repeat(20) { for (i in 0 until 1000) try { if (BlackBox.stamp(1_766_000_000_000L + i * 61_007L) != want[i]) bad.incrementAndGet() } catch (_: Throwable) { bad.incrementAndGet() } } }.apply { start() } }.forEach { it.join() }
        assertTrue("${bad.get()} wrong", bad.get() == 0)
        assertTrue(want[0].matches(Regex("\\d\\d:\\d\\d:\\d\\d\\.\\d{3}")))
    }
}
