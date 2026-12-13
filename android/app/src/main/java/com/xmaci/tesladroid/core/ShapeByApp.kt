package com.xmaci.tesladroid.core

import kotlin.math.sqrt

/**
 * MCU1: the car screen's shape follows the app on it (from 1.x «shape by app», tested in the car):
 *  - Waze → tall 9:16, full-screen video → wide 16:9, anything else → the fixed size;
 *  - the same number of pixels as the fixed size, so the Tegra has no more to decode;
 *  - a video app (YouTube, Netflix) gets a phone-like density, or its full screen never asks for landscape;
 *  - the page lagging badly twice within a minute after a change → back to fixed for the rest of the trip.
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
        private const val FREEZE_LAG_MS = 1500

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
    /** Turned off for this trip after freezes. */
    var off = false
        private set
    private var wideBy = ""
    private var lastTop = ""
    private var topSince = 0L
    private var launchedAt = 0L
    private var changedAt = 0L
    private val freezes = ArrayList<Long>()

    sealed class Top { object Same : Top(); object Changed : Top(); data class Recheck(val inMs: Long) : Top() }

    private fun set(sh: String, by: String, now: Long): Boolean {
        // 16:9 by the button stays the button's (report 13.12: a NOSENSOR while already 16:9 turned «manual» into
        // «nosensor», and the next USER orientation took 16:9 away).
        if (sh == WIDE && by.isNotEmpty() && !(shape == WIDE && wideBy == "manual")) wideBy = by
        if (sh == shape) return false
        shape = sh; changedAt = now
        if (sh != WIDE) wideBy = ""
        return true
    }

    /** We open [pkg] ourselves: its shape right away, so it opens in its size. True if shape/density changed. */
    fun onLaunch(pkg: String, now: Long): Boolean {
        if (off) return false
        launchedAt = now
        val v = pkg in VIDEO_APPS
        val changed = v != video
        video = v
        return set(if (pkg == "com.waze") TALL else FIXED, "", now) || changed
    }

    /** "top <pkg> <orientation>" from the helper. */
    fun onTop(pkg: String, orient: String, now: Long): Top {
        if (off) return Top.Same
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
            pkg == "com.waze" -> set(TALL, "", now)
            else -> set(FIXED, "", now)
        } || changed
        return if (changed) Top.Changed else Top.Same
    }

    /** The dock's 16:9 button. */
    fun toggleWide(now: Long): Boolean {
        if (off) return false
        launchedAt = now
        return if (shape == WIDE) set(FIXED, "", now) else set(WIDE, "manual", now)
    }

    /** The car page's timer lag; true when shape-by-app has just been turned off (two freezes within a minute of a change). */
    fun onLag(lagMs: Int, now: Long): Boolean {
        if (off || lagMs < FREEZE_LAG_MS || now - changedAt > 60_000 || changedAt == 0L) return false
        freezes += now
        freezes.removeAll { now - it > 60_000 }
        if (freezes.size < 2) return false
        off = true; shape = FIXED; video = false; freezes.clear()
        return true
    }
}
