package com.xmaci.tesladroid.core

/**
 * MCU1: how many frames per second its browser can take, from how late the page's timers fire.
 *
 * The rate moves in steps and stays: in 1184 readings of all reports (till 02.01) a moving picture makes the page about
 * 0.25 s late at 4 frames a second and at 14 alike, and a limit inside that noise drove the rate up and down between 3
 * and 12 all the time — seen as jerks. So only a page clearly later than that lowers it, a rate that failed is tried
 * again after ever longer waits, and a still picture, which costs nothing, proves nothing and does not raise it.
 *
 * On some days the browser is late by about a second whatever we send (report 30.12). The lateness seen at the lowest
 * rate is taken as the browser's own, and only what comes on top of it counts as our load.
 */
class Pacer(@Volatile var maxFps: Int) {
    companion object {
        const val MIN = 3.0
        val RATES = doubleArrayOf(3.0, 5.0, 7.5, 10.0, 12.0, 15.0, 20.0)
        private const val START = 3
        private const val N = 5
        /** A slow browser's lag jumps about far more: it takes a longer look to judge a rate. */
        private const val SLOW_N = 9
        /** Page reports (one a second) to stay at the lowest rate after a hang. */
        private const val HOLD = 15
        private const val CLIMB = 3
        private const val CLIMB_MAX = 96
    }

    @Volatile private var at = START
    private val last = ArrayDeque<Int>()
    /** The browser's own lateness, ms; learnt at the lowest rate. 0 = not known, or none. */
    @Volatile var own = 0.0
        private set
    private var wasSlow = false
    private var atMin = 0
    private var hold = 0
    private var calmFor = 0
    private var here = 0
    /** Calm seconds wanted before each rate is tried; doubles when that rate failed. */
    private val need = IntArray(RATES.size) { CLIMB }

    fun fps(): Double = minOf(RATES[at], maxOf(maxFps.toDouble(), MIN))

    private fun go(to: Int) { val t = to.coerceIn(0, RATES.size - 1); if (t != at) { at = t; last.clear(); calmFor = 0; here = 0 } }

    /** One page report. [sent] = frames per second sent since the last one. */
    @Synchronized fun load(lagMs: Int, sent: Double = Double.MAX_VALUE) {
        here++
        if (at == 0) {
            // The first reports at the lowest rate still carry the load from before.
            if (++atMin > N) { val m = mid(lagMs); own = if (own == 0.0) m else own * 0.8 + m * 0.2 }
        } else atMin = 0
        last.addLast(lagMs); if (last.size > SLOW_N) last.removeFirst()
        // While it hangs for seconds, more frames make it hang more often (15 of 39 at 3 fps, 9 of 15 above 4).
        if (lagMs > 4000) { hold = HOLD; go(0); return }
        if (hold > 0) { hold--; return }
        if (last.size < 3) return
        val lag = (if (wasSlow) last else last.takeLast(N)).sorted().let { it[it.size / 2] }.toDouble()
        // The browser is quick again (report 30.12 10:32: from 2–6 s to 0.2–0.8 s within seconds, at 8 fps).
        if (lag < 200 || lag < own * 0.6) own = own * 0.9 + lag * 0.1
        val slow = own > 400
        if (wasSlow != slow) need.fill(CLIMB)
        wasSlow = slow
        val limit = if (slow) (own * 1.6).coerceAtMost(1800.0) else 500.0
        val calm = if (slow) limit * 0.85 else 380.0
        val top = if (slow) (if (own > 900) 7.5 else 12.0) else 20.0
        when {
            RATES[at] > top -> go(at - 1)
            lag > limit && at > 0 && (!slow || last.size >= 7) -> { need[at] = (need[at] * 3).coerceAtMost(CLIMB_MAX); go(if (lag > limit * 2) at - 2 else at - 1) }
            lag < calm -> {
                calmFor++
                if (here == 60) need[at] = CLIMB                    // held for a minute: it copes with this one
                val next = at + 1
                if (next < RATES.size && RATES[at] < maxFps && RATES[next] <= top && calmFor >= need[next] && (at < START || sent >= RATES[at] * 0.6)) go(next)
            }
        }
    }

    private fun mid(l: Int): Double = (last.takeLast(N) + l).sorted().let { it[it.size / 2] }.toDouble()

    /** No report from the page for a while: it is frozen. */
    @Synchronized fun silent() { go(at - 1) }
}
