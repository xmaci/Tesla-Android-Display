package com.xmaci.tesladroid.core

import kotlin.math.ceil

/**
 * Which pictures of the car screen go to the car when it shows more of them than the browser can take.
 *
 * Two timers of their own used to choose (20 a second in the helper, then the car's rate in the app): of a 30 fps video
 * the car got steps of 33 to 133 ms at 11 frames a second — jerks, whatever the rate (report 02.01). Here every k-th
 * picture of the source is taken, so each step shows the same stretch of the video. k follows from the source's own
 * rate; the result may be a little under or over the rate asked for.
 */
class FrameClock(fps: Double) {
    private companion object { const val N = 15; const val PAUSE = 250.0 }

    @Volatile var fps = fps
    private val steps = ArrayDeque<Double>()
    private var seen = -1.0
    private var taken = -1e9
    /** Every how many source pictures one is taken. */
    var k = 1
        private set
    /** Time between two pictures of the source, ms; 0 = not known yet (or it stands still). */
    var source = 0.0
        private set

    private fun gap() = 1000.0 / fps.coerceIn(1.0, 60.0)

    /** A picture made at [at] ms: true = send it, false = keep it until [dueIn] in case no other comes. */
    fun fresh(at: Double): Boolean {
        val d = at - seen
        if (seen >= 0 && d <= 0) return false
        if (seen < 0 || d > PAUSE) { steps.clear(); source = 0.0 }
        else {
            steps.addLast(d); if (steps.size > N) steps.removeFirst()
            // 24 fps comes as 33 and 50 ms in turn on a 60 Hz screen: the mean, not the middle. Without the long gaps:
            // an app that misses some of its own pictures must not stretch the step (Android emulator, A11).
            if (steps.size >= 8) source = steps.sorted()[steps.size / 2].let { m -> steps.filter { it > m * 0.5 && it < m * 1.7 }.average() }
        }
        seen = at
        if (source > 0) {
            val r = gap() / source - 0.25
            if (r > k + 0.1 || r < k - 1.1) k = maxOf(1, ceil(r).toInt())
        }
        val wanted = if (source > 0) (k - 0.4) * source else gap() - 8
        if (at - taken < wanted) return false
        taken = at
        return true
    }

    /** ms from [now] until a picture kept back is to be sent after all: the source stopped moving. */
    fun dueIn(now: Double): Long =
        (taken + (if (source > 0) (k + 0.6) * source else gap()) - now).coerceIn(1.0, 1000.0).toLong()

    /** The picture kept back was sent at [at]. */
    fun sent(at: Double) { taken = at }
}
