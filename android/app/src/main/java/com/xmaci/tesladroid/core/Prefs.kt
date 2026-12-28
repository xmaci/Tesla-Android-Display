package com.xmaci.tesladroid.core

import android.content.Context

/** Settings and remembered state, shared by the activity and the services. */
object Prefs {
    private const val NAME = "tesladroid"
    private fun p(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /**
     * The Tesla browser refuses private addresses and raw IPs: the phone puts a public-looking address on a VPN
     * tunnel and the car opens it by a wildcard-DNS name. Port 80 never got through; 7777 works on MCU1.
     */
    const val CAR_IP = "7.7.7.8"
    const val CAR_PORT = 7777
    const val CAR_URL = "http://$CAR_IP.sslip.io:$CAR_PORT/"

    fun paired(c: Context) = p(c).getBoolean("paired", false)
    fun setPaired(c: Context, v: Boolean) = p(c).edit().putBoolean("paired", v).apply()

    /**
     * Kind of the linked Tesla (picks the hotspot band before the car connects). Kept per car: one kind for all of them
     * meant that after a trip in an MCU2 car the hotspot came up on 5 GHz, which MCU1 can't see. No linked car or not
     * known yet → UNKNOWN → 2.4 GHz, which every Tesla sees.
     */
    fun lastCar(c: Context): CarKind = carBtMac(c)?.let { mac ->
        try { CarKind.valueOf(p(c).getString("car_kind_${mac.uppercase()}", "UNKNOWN")!!) } catch (_: Exception) { CarKind.UNKNOWN } } ?: CarKind.UNKNOWN
    /** Call only while the linked Tesla is on Bluetooth. */
    fun setLastCar(c: Context, k: CarKind) {
        val mac = carBtMac(c) ?: return
        val n = CarProfile.remember(lastCar(c), k)
        if (n != lastCar(c)) p(c).edit().putString("car_kind_${mac.uppercase()}", n.name).apply()
    }

    /** Developer options confirmed on by the person (Android 17 hides their state from apps). */
    fun devConfirmed(c: Context) = p(c).getBoolean("dev_confirmed", false)
    fun setDevConfirmed(c: Context, v: Boolean) = p(c).edit().putBoolean("dev_confirmed", v).apply()

    /** «Auto start by Bluetooth» turned down in the setup steps (can be turned on later in More). */
    fun btDeclined(c: Context) = p(c).getBoolean("bt_declined", false)
    fun setBtDeclined(c: Context, v: Boolean) = p(c).edit().putBoolean("bt_declined", v).apply()

    /** Hotspot check from the setup steps: passed, and what it showed (name · band · security). */
    fun hotspotOk(c: Context) = p(c).getBoolean("hotspot_ok", false)
    fun hotspotLine(c: Context) = p(c).getString("hotspot_line", "") ?: ""
    fun setHotspotCheck(c: Context, ok: Boolean, line: String) = p(c).edit().putBoolean("hotspot_ok", ok).putString("hotspot_line", line).apply()

    /** The car page has connected at least once (the car knows the hotspot and the address). */
    fun carSeen(c: Context) = p(c).getBoolean("car_seen", false)
    fun setCarSeen(c: Context) = p(c).edit().putBoolean("car_seen", true).apply()

    fun carBtName(c: Context): String? = p(c).getString("car_bt_name", null)
    fun carBtMac(c: Context): String? = p(c).getString("car_bt_mac", null)
    /** The Tesla's Wi‑Fi MAC, learnt the first time its page connects over the hotspot. */
    fun carWifiMac(c: Context): String? = p(c).getString("car_wifi_mac", null)
    fun setCarWifiMac(c: Context, mac: String) = p(c).edit().putString("car_wifi_mac", mac).apply()
    fun setCarBt(c: Context, name: String?, mac: String?) = p(c).edit().putString("car_bt_name", name).putString("car_bt_mac", mac)
        .apply { if (mac != carBtMac(c)) remove("car_wifi_mac") }.apply()          // another car: its Wi‑Fi is learnt anew

    /** We switched the hotspot on, so it is ours to switch off. */
    fun hotspotOurs(c: Context) = p(c).getBoolean("hotspot_ours", false)
    fun setHotspotOurs(c: Context, v: Boolean) = p(c).edit().putBoolean("hotspot_ours", v).apply()

    /** Stop this long after the car page went away (no viewer), and after the car's Bluetooth went away. */
    fun noViewerSec(c: Context) = p(c).getInt("no_viewer_sec", 300)
    // 120 s: a waking car drops Bluetooth for over a minute (report 17.12: gone 10:22:42, back 10:24:04); 30 s
    // switched the hotspot off under it, the car lost Wi‑Fi and its browser hung on a white page.
    fun btStopSec(c: Context) = p(c).getInt("bt_stop_sec", 120)

    fun autoHelperLine(c: Context) = p(c).getString("auto_helper", "") ?: ""
    fun setAutoHelperLine(c: Context, s: String) = p(c).edit().putString("auto_helper", s).apply()
}
