package com.xmaci.tesladroid

import android.content.Context

/**
 * Trip settings (DroidTeslaNew, stage 1). Every feature is a switch with a safe default; whatever the
 * helper changes on the phone for a trip (notification sound, animations, hotspot band) is saved first
 * and put back on Stop — and on the helper's next start if the trip ended by a crash.
 */
object TripPrefs {
    private const val PREFS = "tesladroid"
    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 1.2 Notifications make no sound during a trip (restored after Stop). */
    fun muteNotifications(ctx: Context) = p(ctx).getBoolean("trip_mute", true)
    fun setMuteNotifications(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("trip_mute", v).apply()

    /** 1.3 No animations during a trip (restored after Stop). */
    fun noAnimations(ctx: Context) = p(ctx).getBoolean("trip_noanim", true)
    fun setNoAnimations(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("trip_noanim", v).apply()

    /** 1.5 Stop this long after the car's Bluetooth went away (30 s … 5 min). */
    val STOP_CHOICES = intArrayOf(30, 60, 120, 180, 300)
    fun btStopSec(ctx: Context) = p(ctx).getInt("trip_bt_stop", 30)
    fun setBtStopSec(ctx: Context, v: Int) = p(ctx).edit().putInt("trip_bt_stop", v).apply()

    /** 1.5 «Auto stop without a viewer»: no car page connected for this long (30 s … 5 min). */
    fun noViewerSec(ctx: Context) = p(ctx).getInt("trip_noviewer", 300)
    fun setNoViewerSec(ctx: Context, v: Int) = p(ctx).edit().putInt("trip_noviewer", v).apply()

    /** 1.6 App opened on the car screen right after the car connects ("" = none). */
    fun autoApp(ctx: Context) = p(ctx).getString("trip_autoapp", "") ?: ""
    fun setAutoApp(ctx: Context, component: String) = p(ctx).edit().putString("trip_autoapp", component).apply()

    /** Last app on the car screen (kept across trips): opened again on the next trip, unless «App on connect» is set. */
    fun openLast(ctx: Context) = p(ctx).getBoolean("trip_openlast", true)
    fun setOpenLast(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("trip_openlast", v).apply()
    fun lastApp(ctx: Context) = p(ctx).getString("trip_lastapp", "") ?: ""
    fun setLastApp(ctx: Context, c: String) { if (c != lastApp(ctx)) p(ctx).edit().putString("trip_lastapp", c).apply() }

    /** Resume playback (▶) a few seconds after the trip starts — only if music/video was playing when the last one ended. */
    fun autoPlay(ctx: Context) = p(ctx).getBoolean("trip_autoplay", true)
    fun setAutoPlay(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("trip_autoplay", v).apply()

    /** 1.7 On Stop, close the apps opened on the car screen (frees GPS and sound), except [keepApps]. */
    fun closeOnStop(ctx: Context) = p(ctx).getBoolean("trip_close", false)
    fun setCloseOnStop(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("trip_close", v).apply()
    fun keepApps(ctx: Context): Set<String> = p(ctx).getStringSet("trip_keep", emptySet()) ?: emptySet()
    fun setKeep(ctx: Context, pkg: String, keep: Boolean) {
        val s = keepApps(ctx).toMutableSet(); if (keep) s.add(pkg) else s.remove(pkg)
        p(ctx).edit().putStringSet("trip_keep", s).apply()
    }

    /** 1.8 Android's status bar on the car screen (system decorations; off = our own bar only). */
    fun statusBar(ctx: Context) = p(ctx).getBoolean("trip_statusbar", false)
    fun setStatusBar(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("trip_statusbar", v).apply()

    /**
     * 1.4 Which browser each car has: "mcu1" (QtCarBrowser, Tegra — 2.4 GHz only) or "chromium" (Intel / Ryzen).
     * Kept per car (its Bluetooth address): after a trip in a friend's MCU2 the own MCU1 must still get 2.4 GHz
     * (it does not see a 5 GHz hotspot, so it would never open the page and correct the guess). The hotspot
     * starts before the page tells us, so the car linked for auto start decides; no linked car → last seen.
     */
    private fun kindKey(ctx: Context) = p(ctx).getString("car_bt_mac", null)?.let { "car_kind_$it" } ?: "car_kind"
    fun carKind(ctx: Context) = p(ctx).getString(kindKey(ctx), "") ?: ""
    fun setCarKind(ctx: Context, v: String) {
        val k = kindKey(ctx)
        if (v != p(ctx).getString(k, "")) p(ctx).edit().putString(k, v).apply()
    }

    /** 1.4 Band for the hotspot: MCU1 or unknown car → 2.4 GHz; Intel/Ryzen → 5 GHz (unless turned off). */
    fun fiveGhzForChromium(ctx: Context) = p(ctx).getBoolean("trip_5ghz", true)
    fun setFiveGhzForChromium(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("trip_5ghz", v).apply()
    fun hotspotBand(ctx: Context): Int = if (carKind(ctx) == "chromium" && fiveGhzForChromium(ctx)) 5 else 2

    /**
     * 1.10 Scale per app on the car screen, in % (100 = as the car page sets it; 140 = everything smaller, the
     * app sees a 1.4× wider screen). YouTube 140 by default: at 100 it showed one huge column of videos
     * (report 12.12, MCU2 860×978) — wider, it switches to its grid.
     */
    val SCALES = intArrayOf(100, 120, 140, 160, 180)
    private val DEFAULT_SCALE = mapOf("com.google.android.youtube" to 140)
    fun appScale(ctx: Context, pkg: String): Int = p(ctx).getInt("scale_$pkg", DEFAULT_SCALE[pkg] ?: 100)
    fun setAppScale(ctx: Context, pkg: String, v: Int) = p(ctx).edit().putInt("scale_$pkg", v).apply()

    fun label(sec: Int) = if (sec < 60) "$sec с" else "${sec / 60} хв"
}
