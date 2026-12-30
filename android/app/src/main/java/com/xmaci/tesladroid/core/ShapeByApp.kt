package com.xmaci.tesladroid.core

import kotlin.math.sqrt

/**
 * MCU1: the car screen's shape follows the app on it (from 1.x «shape by app», tested in the car):
 *  - Waze → tall 9:16, full-screen video → wide 16:9, anything else → the fixed size; once Waze was open the other apps
 *    stay tall too: every change of size makes Waze draw itself anew and the picture is black meanwhile (report 30.12
 *    10:33, Waze → YouTube → Waze);
 *  - the same number of pixels as the fixed size, so the Tegra has no more to decode;
 *  - a video app (YouTube, Netflix) gets a phone-like density, or its full screen never asks for landscape;
 * A lagging page does not change the shape back: that was one more resize (Waze starts over, the page hangs again),
 * and the lag was there before the change (report 30.12).
 * No Android here: unit-tested. The session calls it on the session thread.
 */
class ShapeByApp {
    companion object {
        const val FIXED = "fixed"; const val TALL = "tall"; const val WIDE = "wide"
        val VIDEO_APPS = setOf("com.google.android.youtube", "com.netflix.mediaclient")
        private const val HOLD_MS = 1400L         // a new top must hold this long (the top flickers while apps switch)
        // A video app asking for landscape / NOSENSOR (full screen): shorter — YouTube asks NOSENSOR for ~1.5 s
        // only, then UNSPECIFIED once it is 16:9 (report 13.12: 1.51 s, the 1.4 s hold + check missed it).
        private const val HOLD_VIDEO_MS = 600L
        private const val LAUNCH_GRACE_MS = 3000L // after we opened an app ourselves, the watcher waits

        /**
         * Size for [shape] from the fixed size [w]×[h]@[dpi], same pixel count, fitted into the browser area
         * [aw]×[ah] (the picture is shown 1:1 on MCU1). [video]: phone-like density (short side under 560 dp).
         */
        fun size(w: Int, h: Int, dpi: Int, shape: String, video: Boolean, aw: Int, ah: Int): Triple<Int, Int, Int> {
            var nw = w; var nh = h
            if (shape != FIXED) {
                val px = w.toDouble() * h
                val s = sqrt(px * 9 / 16); val l = sqrt(px * 16 / 9)
                var sw = if (shape == TALL) s else l; var sh = if (shape == TALL) l else s
                if (aw > 0 && ah > 0) { val f = minOf(1.0, aw / sw, ah / sh); sw *= f; sh *= f }
                nw = (sw / 2).toInt() * 2; nh = (sh / 2).toInt() * 2
            }
            val d = if (video) maxOf(dpi, Math.ceil(minOf(nw, nh) * 160.0 / 560).toInt()) else dpi
            return Triple(nw, nh, d)
        }
    }

    var shape = FIXED
        private set
    var video = false
        private set
    private var wideBy = ""
    /** The shape of everything but full-screen video. */
    private var base = FIXED
    private var lastTop = ""
    private var topSince = 0L
    private var launchedAt = 0L

    sealed class Top { object Same : Top(); object Changed : Top(); data class Recheck(val inMs: Long) : Top() }

    private fun set(sh: String, by: String, now: Long): Boolean {
        // 16:9 by the button stays the button's (report 13.12: a NOSENSOR while already 16:9 turned «manual» into
        // «nosensor», and the next USER orientation took 16:9 away).
        if (sh == WIDE && by.isNotEmpty() && !(shape == WIDE && wideBy == "manual")) wideBy = by
        if (sh == shape) return false
        shape = sh
        if (sh != WIDE) wideBy = ""
        return true
    }

    /** We open [pkg] ourselves: its shape right away, so it opens in its size. True if shape/density changed. */
    fun onLaunch(pkg: String, now: Long): Boolean {
        launchedAt = now
        val v = pkg in VIDEO_APPS
        val changed = v != video
        video = v
        if (pkg == "com.waze") base = TALL
        return set(base, "", now) || changed
    }

    /** "top <pkg> <orientation>" from the helper. */
    fun onTop(pkg: String, orient: String, now: Long): Top {
        val key = "$pkg $orient"
        val hold = if (pkg in VIDEO_APPS && (orient.contains("LANDSCAPE") || orient.contains("NOSENSOR"))) HOLD_VIDEO_MS else HOLD_MS
        if (key != lastTop) { lastTop = key; topSince = now; return Top.Recheck(hold + 100) }
        if (now - topSince < hold) return Top.Recheck(hold - (now - topSince) + 50)
        if (now - launchedAt < LAUNCH_GRACE_MS) return Top.Recheck(LAUNCH_GRACE_MS - (now - launchedAt) + 50)
        if (pkg == "-" || pkg == "com.google.android.gms" || pkg == "android") return Top.Same
        val v = pkg in VIDEO_APPS
        var changed = v != video
        video = v
        val land = orient.contains("LANDSCAPE")
        val nosensor = orient.contains("NOSENSOR") && v
        val portrait = orient.contains("PORTRAIT") || orient.endsWith("_USER")
        changed = when {
            land -> set(WIDE, "land", now)
            nosensor -> set(WIDE, "nosensor", now)
            // 16:9 stays: by the button until pressed again or another app; by NOSENSOR until portrait (once
            // 16:9, YouTube may ask for nothing); by LANDSCAPE only while landscape is asked for.
            shape == WIDE && v && (wideBy == "manual" || (wideBy == "nosensor" && !portrait)) -> false
            else -> { if (pkg == "com.waze") base = TALL; set(base, "", now) }
        } || changed
        return if (changed) Top.Changed else Top.Same
    }

    /** The dock's 16:9 button. */
    fun toggleWide(now: Long): Boolean {
        launchedAt = now
        return if (shape == WIDE) set(base, "", now) else set(WIDE, "manual", now)
    }
}
