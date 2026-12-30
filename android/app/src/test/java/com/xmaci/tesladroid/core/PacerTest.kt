package com.xmaci.tesladroid.core

import org.junit.Assert.*
import org.junit.Test

class PacerTest {
    /** Lags as in the report of 30.12, alpha57 and alpha60, one per 10 s: late whatever is sent. */
    private val report = intArrayOf(586, 1173, 998, 1932, 1131, 3407, 111, 12, 351, 1669, 220, 1367, 1562, 147, 1145, 2851, 1894, 1152, 806, 136, 1628, 561, 2431, 1456, 642, 1512, 1665, 42, 29, 155)

    @Test fun browserSlowByItselfIsNotHeldAtTheLowestRate() {
        val p = Pacer(20); val rates = ArrayList<Int>()
        repeat(6) { for (l in report) { p.load(l); rates += p.fps() } }
        val later = rates.drop(60)
        assertTrue("average ${later.average()} own ${p.own}", later.average() >= 5.0)
        assertTrue(later.max() <= 12)
    }

    /** Our own frames are too many: the lag grows with the rate. The rate must stay where the page copes. */
    @Test fun realOverloadStillSlowsDown() {
        val p = Pacer(20); val rates = ArrayList<Int>()
        repeat(300) { p.load(if (p.fps() > 6) 900 else 50); rates += p.fps() }
        assertTrue("${rates.drop(50).average()}", rates.drop(50).average() in 3.5..7.5)
    }
    @Test fun slowBrowserAndOverloadTogether() {
        val p = Pacer(20); val rates = ArrayList<Int>()
        repeat(400) { p.load(if (p.fps() > 5) 3000 else 800); rates += p.fps() }
        assertTrue("${rates.drop(100).average()}", rates.drop(100).average() in 3.0..6.0)
    }
    @Test fun quickBrowserClimbsToTheTopAndBackFromSlow() {
        val p = Pacer(20); repeat(30) { p.load(50) }; assertEquals(20, p.fps())
        repeat(60) { p.load(1000) }; assertTrue("${p.own}", p.own > 600 && p.fps() >= 7)
        repeat(40) { p.load(50) }; assertEquals(20, p.fps())
    }
    /** Report 30.12: hangs until 10:32, then the browser is quick again; alpha61 stayed at 8 fps for minutes. */
    @Test fun recoversWhenTheBrowserDoes() {
        val p = Pacer(20); val bad = intArrayOf(2655, 5024, 2458, 2011, 6585, 1102, 4135, 2909, 1739, 5482)
        repeat(6) { for (l in bad) p.load(l) }
        assertEquals(3, p.fps())
        val good = intArrayOf(843, 549, 292, 459, 1310, 156, 309, 149, 341, 710, 830)
        repeat(4) { for (l in good) p.load(l) }
        assertTrue("${p.fps()} own ${p.own}", p.fps() in 9..12)
    }
    /** Report 30.12 14:48–15:17: a healthy browser with single spikes, held at 6.5 fps by them. */
    @Test fun singleSpikesDoNotHoldTheRate() {
        val p = Pacer(20); val r = ArrayList<Int>()
        val day = intArrayOf(131, 295, 245, 69, 460, 309, 357, 217, 259, 891, 296, 118, 235, 125, 400, 325, 133, 79, 63, 358, 397, 204, 162, 152, 671, 249, 192, 162, 523, 253, 202, 191)
        repeat(10) { for (l in day) { p.load(l); r += p.fps() } }
        assertTrue("${r.average()}", r.drop(30).average() in 9.0..14.0)
    }
    @Test fun frozenPageGoesToTheLowestAtOnce() { val p = Pacer(20); repeat(30) { p.load(50) }; p.load(7776); assertEquals(3, p.fps()); }
    @Test fun hotPhoneLimitIsKept() { val p = Pacer(20); repeat(30) { p.load(50) }; p.maxFps = 4; assertEquals(4, p.fps()); p.load(50); assertEquals(4, p.fps()) }
}
