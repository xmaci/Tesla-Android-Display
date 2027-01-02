package com.xmaci.tesladroid.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ceil

class FrameClockTest {
    private val v = 1000.0 / 60
    /** A video of [f] fps on a 60 Hz screen, some ms of noise: the times its pictures are made. */
    private fun video(f: Double, n: Int, noise: Double = 1.5): List<Double> { val r = java.util.Random(3); return List(n) { ceil(it * 1000 / f / v - 1e-6) * v + r.nextDouble() * noise } }

    /** How far the video moves at each picture sent, in its own frames. */
    private fun steps(f: Double, rate: Double, n: Int = 600): List<Int> {
        val c = FrameClock(rate); val out = ArrayList<Int>()
        video(f, n).forEachIndexed { i, t -> if (c.fresh(t)) out += i }
        return out.zipWithNext { a, b -> b - a }.drop(8)
    }

    @Test fun everyStepOfAVideoIsTheSame() {
        for (f in doubleArrayOf(23.976, 24.0, 25.0, 29.97, 30.0, 50.0, 60.0)) for (rate in Pacer.RATES + 30.0) {
            val s = steps(f, rate)
            // one source picture more or less may slip in only where it can't be seen (50 fps does not fit a 60 Hz screen: 20 ms either way)
            assertTrue("$f fps at $rate: ${s.toSet()}", s.max() - s.min() <= if (f == 50.0) 2 else if (s.min() >= 12) 1 else 0)
            val got = f / s.average()
            assertTrue("$f fps at $rate → $got", got <= rate * 1.35 && got >= minOf(f, rate) * 0.6)
        }
    }
    @Test fun usualVideoAtTheUsualRates() {
        assertEquals(3, steps(30.0, 10.0)[0]); assertEquals(2, steps(30.0, 15.0)[0]); assertEquals(4, steps(30.0, 7.5)[0]); assertEquals(2, steps(24.0, 12.0)[0]); assertEquals(6, steps(60.0, 10.0)[0])
    }
    /** The app itself misses every seventh picture or so: nearly every step is still the usual one. */
    @Test fun anAppThatMissesPictures() {
        for (rate in doubleArrayOf(15.0, 10.0, 7.5, 5.0)) {
            val r = java.util.Random(4); val c = FrameClock(rate); val out = ArrayList<Int>()
            video(30.0, 900).forEachIndexed { i, t -> if (r.nextDouble() > 0.15 && c.fresh(t)) out += i }
            val s = out.zipWithNext { a, b -> b - a }.drop(10); val m = s.groupingBy { it }.eachCount().maxByOrNull { it.value }!!
            assertEquals((30 / rate).toInt(), m.key); assertTrue("$rate: $m of ${s.size}", m.value >= s.size * 0.7)
        }
    }
    /** Nothing moved for a while: the first new picture goes at once (touches feel quick). */
    @Test fun firstPictureAfterAPauseGoesAtOnce() { val c = FrameClock(5.0); video(30.0, 60).forEach { c.fresh(it) }; assertTrue(c.fresh(5000.0)) }
    /** The last picture before the screen stands still must arrive, but not before a next one could have come. */
    @Test fun theLastPictureIsNotLost() {
        val c = FrameClock(10.0); var t = 0.0; var took = false
        for (x in video(30.0, 100)) { took = c.fresh(x); t = x; if (!took && x > 2000) break }
        assertFalse(took); val d = c.dueIn(t); assertTrue("$d", d in 30..130)
    }
    @Test fun sameTimeTwiceIsNotANewPicture() { val c = FrameClock(10.0); assertTrue(c.fresh(100.0)); assertFalse(c.fresh(100.0)) }
    /** Rate changed while a video runs: even again at once. */
    @Test fun rateChange() {
        val c = FrameClock(10.0); val out = ArrayList<Int>()
        video(30.0, 400).forEachIndexed { i, t -> if (i == 200) c.fps = 15.0; if (c.fresh(t)) out += i }
        val s = out.zipWithNext { a, b -> b - a }; assertTrue("$s", s.takeLast(90).all { it == 2 } && abs(s.count { it == 3 } - 64) < 6)
    }
}
