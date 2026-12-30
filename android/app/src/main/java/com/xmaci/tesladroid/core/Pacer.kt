package com.xmaci.tesladroid.core

/**
 * MCU1: how many frames per second its browser can take, from how late the page's timers fire.
 *
 * On some days the browser is late by about a second whatever we send (report 30.12: median 0.9 s with a still black
 * picture, 1.0 s with a moving one). Fewer frames do not help then, yet the rate stayed at 3 for the whole trip. So the
 * lateness seen at the lowest rate is taken as the browser's own, and only what comes on top of it counts as our load.
 */
class Pacer(@Volatile var maxFps: Int) {
    companion object {
        const val MIN = 3.0
        private const val N = 5
        private const val FREE = 12.0
        /** Page reports (one a second) to stay at the lowest rate after a hang. */
        private const val HOLD = 15
    }

    @Volatile private var auto = 12.0            // starts low and climbs while the page keeps up
    private val last = ArrayDeque<Int>()
    /** The browser's own lateness, ms; learnt at the lowest rate. 0 = not known, or none. */
    var own = 0.0
        private set
    private var atMin = 0
    private var hold = 0

    fun fps(): Int = auto.toInt().coerceIn(MIN.toInt(), maxOf(maxFps, MIN.toInt()))

    @Synchronized fun load(lagMs: Int) {
        last.addLast(lagMs); if (last.size > N) last.removeFirst()
        val mid = last.sorted()[last.size / 2]
        if (auto < MIN + 0.5) {
            // The first reports at the lowest rate still carry the load from before.
            if (++atMin > N) own = if (own == 0.0) mid.toDouble() else own * 0.8 + mid * 0.2
        } else atMin = 0
        // The browser is quick again (report 30.12 10:32: from 2–6 s to 0.2–0.8 s within seconds, at 8 fps).
        if (mid < 200 || mid < own * 0.6) own = own * 0.9 + mid * 0.1
        val slow = own > 300
        // One late second is not overload: the middle of the last five counts (report 30.12 15:00: 0.22 s whether 5 or 9
        // frames a second, yet single spikes held the rate at 6.5). Above FREE only a page with no spikes at all goes on.
        val limit = if (slow) (own * 1.6).coerceAtMost(1800.0) else 350.0
        val lag = if (slow || lagMs < 1000) mid else lagMs
        val calm = if (slow) limit * 0.85 else if (auto >= FREE) 0.0 else 260.0
        auto = when {
            // While it hangs for seconds, more frames make it hang more often (15 of 39 at 3 fps, 9 of 15 above 4).
            lagMs > 4000 -> { hold = HOLD; MIN }
            hold > 0 -> { hold--; auto }
            lag > limit * 2 -> auto * 0.6
            lag > limit -> auto * 0.85
            lag < calm || (!slow && last.all { it < 200 }) -> auto + 1.0
            else -> auto
        }.coerceIn(MIN, maxOf(MIN, if (slow) minOf(maxFps.toDouble(), if (own > 900) 8.0 else 12.0) else maxFps.toDouble()))
    }

    /** No report from the page for a while: it is frozen. */
    @Synchronized fun silent() { auto = (auto * 0.7).coerceAtLeast(MIN) }
}
