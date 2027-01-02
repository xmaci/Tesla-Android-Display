package com.xmaci.tesladroid.core

import org.junit.Assert.*
import org.junit.Test

class PacerTest {
    /** Lags as in the report of 30.12, alpha57 and alpha60, one per 10 s: late whatever is sent. */
    private val report = intArrayOf(586, 1173, 998, 1932, 1131, 3407, 111, 12, 351, 1669, 220, 1367, 1562, 147, 1145, 2851, 1894, 1152, 806, 136, 1628, 561, 2431, 1456, 642, 1512, 1665, 42, 29, 155)

    @Test fun browserSlowByItselfIsNotHeldAtTheLowestRate() {
        val p = Pacer(20); val rates = ArrayList<Double>()
        repeat(6) { for (l in report) { p.load(l); rates += p.fps() } }
        val later = rates.drop(60)
        assertTrue("average ${later.average()} own ${p.own}", later.average() >= 5.0)
        assertTrue(later.max() <= 12.0)
    }

    /** Our own frames are too many: the lag grows with the rate. The rate must stay where the page copes. */
    @Test fun realOverloadStillSlowsDown() {
        val p = Pacer(20); val rates = ArrayList<Double>()
        repeat(300) { p.load(if (p.fps() > 6) 900 else 50); rates += p.fps() }
        assertTrue("${rates.drop(50).average()}", rates.drop(50).average() in 3.5..7.5)
    }
    @Test fun slowBrowserAndOverloadTogether() {
        val p = Pacer(20); val rates = ArrayList<Double>()
        repeat(400) { p.load(if (p.fps() > 5) 3000 else 800); rates += p.fps() }
        assertTrue("${rates.drop(100).average()}", rates.drop(100).average() in 3.0..6.0)
    }
    @Test fun quickBrowserClimbsToTheTopAndBackFromSlow() {
        val p = Pacer(20); repeat(30) { p.load(50) }; assertEquals(20.0, p.fps(), 0.0)
        repeat(60) { p.load(1000) }; assertTrue("${p.own}", p.own > 600 && p.fps() >= 7)
        repeat(40) { p.load(50) }; assertEquals(20.0, p.fps(), 0.0)
    }
    /** Report 30.12: hangs until 10:32, then the browser is quick again; alpha61 stayed at 8 fps for minutes. */
    @Test fun recoversWhenTheBrowserDoes() {
        val p = Pacer(20); val bad = intArrayOf(2655, 5024, 2458, 2011, 6585, 1102, 4135, 2909, 1739, 5482)
        repeat(6) { for (l in bad) p.load(l) }
        assertEquals(3.0, p.fps(), 0.0)
        val good = intArrayOf(843, 549, 292, 459, 1310, 156, 309, 149, 341, 710, 830)
        repeat(4) { for (l in good) p.load(l) }
        assertTrue("${p.fps()} own ${p.own}", p.fps() in 7.5..12.0)
    }
    /** Report 30.12 14:48–15:17: a healthy browser with single spikes, held at 6.5 fps by them. */
    @Test fun singleSpikesDoNotHoldTheRate() {
        val p = Pacer(20); val r = ArrayList<Double>()
        val day = intArrayOf(131, 295, 245, 69, 460, 309, 357, 217, 259, 891, 296, 118, 235, 125, 400, 325, 133, 79, 63, 358, 397, 204, 162, 152, 671, 249, 192, 162, 523, 253, 202, 191)
        repeat(10) { for (l in day) { p.load(l); r += p.fps() } }
        assertTrue("${r.average()}", r.drop(30).average() in 9.0..20.0)
    }
    @Test fun frozenPageGoesToTheLowestAtOnce() { val p = Pacer(20); repeat(30) { p.load(50) }; p.load(7776); assertEquals(3.0, p.fps(), 0.0); }
    @Test fun hotPhoneLimitIsKept() { val p = Pacer(20); repeat(30) { p.load(50) }; p.maxFps = 4; assertEquals(4.0, p.fps(), 0.0); p.load(50); assertEquals(4.0, p.fps(), 0.0) }

    /** The point of the steps (report 02.01: 20 → 7 → 8 → 4 → 11 → 7 → 9 → 4 in two minutes): a usual drive changes the rate rarely. */
    @Test fun theRateStaysSteadyOnAUsualDrive() {
        val p = Pacer(15); val rnd = java.util.Random(5); var changes = 0; var was = p.fps(); val r = ArrayList<Double>()
        repeat(600) { i ->
            val f = p.fps()
            // about 250 ms late at any rate, a spike of a second or two every ~12 s; above 10 fps this car really chokes
            var l = (120 + rnd.nextInt(280)); if (i % 12 == 0) l = 900 + rnd.nextInt(1500); if (f > 10) l += 500
            p.load(l, f); if (i > 60) { r += p.fps(); if (p.fps() != was) changes++ }; was = p.fps()
        }
        assertTrue("$changes changes in 9 min, mean ${r.average()}", changes <= 24 && r.average() >= 9.0)
    }
    /** A still picture costs nothing and proves nothing: the rate must not climb on it and then choke when it moves. */
    @Test fun aStillPictureDoesNotRaiseTheRate() { val p = Pacer(20); repeat(120) { p.load(20, 0.5) }; assertEquals(10.0, p.fps(), 0.0) }
}
