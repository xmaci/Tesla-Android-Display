package com.xmaci.tesladroid.helper

import android.os.Parcel
import java.io.File

/**
 * Phone settings changed for the length of a trip (helper v25, DroidTeslaNew stage 1), always put back:
 *  - notification sound off (1.2),
 *  - animations off (1.3),
 *  - hotspot band / security (1.4): MCU1 sees only 2.4 GHz WPA2; Intel/Ryzen may use 5 GHz.
 * Whatever was there before is written to [file] first, so a helper that dies mid-trip (or a phone
 * that reboots) still restores it: on the next helper start [restoreLeftovers] runs.
 */
object Trip {
    private val file = File("/data/local/tmp/tesladroid-trip.txt")
    private val saved = java.util.LinkedHashMap<String, String>()
    private val ANIM = listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
    private const val STREAM_RING = 2
    private const val STREAM_NOTIFICATION = 5

    @Synchronized private fun load() {
        if (saved.isNotEmpty() || !file.exists()) return
        try { file.readLines().forEach { l -> val i = l.indexOf(' '); if (i > 0) saved[l.substring(0, i)] = l.substring(i + 1) } } catch (_: Exception) {}
    }
    @Synchronized private fun persist() {
        try { if (saved.isEmpty()) file.delete() else file.writeText(saved.entries.joinToString("\n") { "${it.key} ${it.value}" }) } catch (_: Exception) {}
    }
    /** Remembers the original value only once: a second "trip on" must not save our own changed value. */
    @Synchronized private fun keep(key: String, value: String) { load(); if (!saved.containsKey(key)) { saved[key] = value; persist() } }

    private fun sh(vararg cmd: String): String = try {
        val pr = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        pr.inputStream.bufferedReader().readText().trim().also { pr.waitFor() }
    } catch (_: Exception) { "" }

    private val audio: android.media.AudioManager? get() = try {
        ShellEnv.context.getSystemService(android.media.AudioManager::class.java)
    } catch (_: Throwable) { null }

    /** "trip on <mute 1|0> <anim 1|0> <pkg>": returns one line for the black box. */
    fun on(mute: Boolean, noAnim: Boolean, pkg: String?): String {
        val r = ArrayList<String>()
        if (pkg != null) r += bgFree(pkg)
        if (mute) r += muteNotifications() else r += "sound: unchanged"
        if (noAnim) {
            for (k in ANIM) { keep("g:$k", sh("settings", "get", "global", k)); sh("settings", "put", "global", k, "0") }
            r += "animations off"
        }
        return "trip on: " + r.joinToString(" · ")
    }

    /**
     * Notification sound off by MUTING the notification stream (its volume level stays as it is), not by
     * setting the level to 0: report 12.12 — after the level was put back to 2 the phone still read 0
     * ("already silent"), so the next trip saved nothing to put back. Mute / unmute leaves the level alone.
     * On phones where notifications are linked to the ringer, muting would silence calls too: then left on.
     */
    private fun muteNotifications(): String {
        val am = audio ?: return "sound: no audio service"
        return try {
            val ringer = when (am.ringerMode) { 0 -> "silent"; 1 -> "vibrate"; else -> "normal" }
            val n = am.getStreamVolume(STREAM_NOTIFICATION); val ring = am.getStreamVolume(STREAM_RING)
            if (am.isStreamMute(STREAM_NOTIFICATION)) return "sound: already muted (level $n, ringer $ringer)"
            if (ringer != "normal") return "sound: phone on $ringer — nothing to do"
            keep("notifmute", "1")
            am.adjustStreamVolume(STREAM_NOTIFICATION, android.media.AudioManager.ADJUST_MUTE, 0)
            Thread.sleep(150)
            if (ring > 0 && (am.isStreamMute(STREAM_RING) || am.getStreamVolume(STREAM_RING) != ring)) {
                am.adjustStreamVolume(STREAM_NOTIFICATION, android.media.AudioManager.ADJUST_UNMUTE, 0)
                am.adjustStreamVolume(STREAM_RING, android.media.AudioManager.ADJUST_UNMUTE, 0)
                synchronized(this) { saved.remove("notifmute"); persist() }
                "sound: linked to the ringer — left on"
            } else "notification sound muted (level $n kept)"
        } catch (t: Throwable) { "sound: ${t.javaClass.simpleName} ${t.message}" }
    }

    /** Unmute the notification stream and, if [level] is given, set it; verified, with shell fallbacks. */
    private fun setNotif(level: Int?): String {
        val am = audio
        try { am?.adjustStreamVolume(STREAM_NOTIFICATION, android.media.AudioManager.ADJUST_UNMUTE, 0) } catch (_: Throwable) {}
        if (level != null) try { am?.setStreamVolume(STREAM_NOTIFICATION, level, 0) } catch (_: Throwable) {}
        fun ok() = try { am != null && !am.isStreamMute(STREAM_NOTIFICATION) && (level == null || am.getStreamVolume(STREAM_NOTIFICATION) == level) } catch (_: Throwable) { false }
        if (!ok()) {
            sh("cmd", "audio", "adj-unmute", STREAM_NOTIFICATION.toString())
            if (level != null) { sh("cmd", "audio", "set-volume", STREAM_NOTIFICATION.toString(), level.toString())
                sh("cmd", "media_session", "volume", "--stream", STREAM_NOTIFICATION.toString(), "--set", level.toString()) }
        }
        val now = try { "${am?.getStreamVolume(STREAM_NOTIFICATION)}${if (am?.isStreamMute(STREAM_NOTIFICATION) == true) " (still muted)" else ""}" } catch (_: Throwable) { "?" }
        return "notification sound → $now"
    }

    /** 1.1 «Unrestricted» background work: battery-saver whitelist + background runs allowed. */
    fun bgFree(pkg: String): String {
        if (!pkg.matches(Regex("[A-Za-z0-9_.]+"))) return "bg: bad name"
        val a = sh("cmd", "deviceidle", "whitelist", "+$pkg")
        sh("appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow")
        sh("appops", "set", pkg, "RUN_IN_BACKGROUND", "allow")
        return "background unrestricted" + if (a.contains("Added", true) || a.isEmpty()) "" else " (${a.take(60)})"
    }

    /**
     * "trip off": everything back as it was. The hotspot settings only with [withAp] — they are put back
     * when the hotspot itself goes off (changing them while it runs restarts it and drops the car).
     */
    @Synchronized fun off(withAp: Boolean = false): String {
        load()
        if (saved.isEmpty() || (!withAp && saved.keys.all { it == "ap" })) return "trip off: nothing to restore"
        val r = ArrayList<String>()
        // Old (v25–27) trips set the level to 0: put the level back; new ones only muted: unmute.
        // Checked after: on Android 17 setStreamVolume(notification, 2) left it at 0 (report 12.12), so the shell
        // command is the fallback.
        saved["notif"]?.toIntOrNull()?.let { v -> r += setNotif(v) }
        if (saved.containsKey("notifmute")) r += setNotif(null)
        for (k in ANIM) saved["g:$k"]?.let { v ->
            if (v == "null" || v.isBlank()) sh("settings", "delete", "global", k) else sh("settings", "put", "global", k, v)
        }
        if (saved.keys.any { it.startsWith("g:") }) r += "animations"
        val ap = saved["ap"]
        if (withAp && ap != null) r += SoftAp.restore(ap)
        saved.clear(); if (!withAp && ap != null) saved["ap"] = ap
        persist()
        return "trip off: restored " + r.joinToString(", ")
    }

    /** Helper start (not a takeover): a trip that ended without Stop — put the phone back. */
    fun restoreLeftovers(): String? = if (file.exists()) off(withAp = true) else null

    /** Saves the hotspot configuration before the first change of this trip. */
    fun keepAp(b64: String) = keep("ap", b64)
    /** Hotspot went off: its settings back as they were before the trip. */
    @Synchronized fun restoreAp(): String? {
        load()
        val ap = saved.remove("ap") ?: return null
        persist()
        return SoftAp.restore(ap)
    }
}

/**
 * The phone's Wi‑Fi hotspot settings (SoftApConfiguration, hidden/system API through the shell user,
 * which holds NETWORK_SETTINGS). Changes apply when the hotspot next starts.
 */
object SoftAp {
    private const val BAND_2GHZ = 1
    private const val BAND_5GHZ = 2
    private const val SEC_WPA2 = 1
    private const val SEC_WPA3_ONLY = 3

    private fun wifi(): Any {
        val wm = ShellEnv.context.getSystemService("wifi") ?: throw IllegalStateException("no wifi service")
        Hotspot.asShell(wm)
        return wm
    }
    private fun get(wm: Any): Any = wm.javaClass.getMethod("getSoftApConfiguration").invoke(wm)!!
    private fun set(wm: Any, cfg: Any): Boolean =
        wm.javaClass.getMethod("setSoftApConfiguration", Class.forName("android.net.wifi.SoftApConfiguration")).invoke(wm, cfg) as Boolean

    private fun band(cfg: Any): Int = try { cfg.javaClass.getMethod("getBand").invoke(cfg) as Int } catch (_: Throwable) { 0 }
    private fun security(cfg: Any): Int = try { cfg.javaClass.getMethod("getSecurityType").invoke(cfg) as Int } catch (_: Throwable) { -1 }

    private fun b64(cfg: Any): String {
        val p = Parcel.obtain()
        try { (cfg as android.os.Parcelable).writeToParcel(p, 0); return android.util.Base64.encodeToString(p.marshall(), android.util.Base64.NO_WRAP) }
        finally { p.recycle() }
    }

    /** Current settings for the black box: "band 1 sec 1". */
    fun describe(): String = try { val c = get(wifi()); "band ${band(c)} sec ${security(c)}" } catch (t: Throwable) { "ap: ${t.javaClass.simpleName}" }

    /**
     * [wantBand] 2 = 2.4 GHz only (MCU1, or car unknown), 5 = 5 GHz. A WPA3-only hotspot is switched to
     * WPA2 for the trip: the car does not see WPA3-only networks. Returns a line for the black box.
     */
    fun prepare(wantBand: Int): String = try {
        val wm = wifi()
        val cfg = get(wm)
        val b = if (wantBand == 5) BAND_5GHZ else BAND_2GHZ
        val sec = security(cfg)
        val needBand = band(cfg) != b
        val needSec = sec == SEC_WPA3_ONLY
        if (!needBand && !needSec) "ap ok (band $b, sec $sec)"
        else {
            Trip.keepAp(b64(cfg))
            val bc = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val builder = bc.getConstructor(cfg.javaClass).newInstance(cfg)
            if (needBand) bc.getMethod("setBand", Int::class.javaPrimitiveType).invoke(builder, b)
            if (needSec) {
                val pass = cfg.javaClass.getMethod("getPassphrase").invoke(cfg) as String?
                bc.getMethod("setPassphrase", String::class.java, Int::class.javaPrimitiveType).invoke(builder, pass, SEC_WPA2)
            }
            val ok = set(wm, bc.getMethod("build").invoke(builder)!!)
            "ap ${if (ok) "set" else "refused"}: band $b" + (if (needSec) ", WPA3-only → WPA2 for the trip" else "")
        }
    } catch (t: Throwable) {
        val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        "ap: ${c.javaClass.simpleName} ${c.message}".take(160)
    }

    fun restore(b64: String): String = try {
        val bytes = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
        val p = Parcel.obtain()
        val cfg = try {
            p.unmarshall(bytes, 0, bytes.size); p.setDataPosition(0)
            @Suppress("UNCHECKED_CAST")
            val creator = Class.forName("android.net.wifi.SoftApConfiguration").getField("CREATOR").get(null) as android.os.Parcelable.Creator<Any>
            creator.createFromParcel(p)
        } finally { p.recycle() }
        if (set(wifi(), cfg)) "hotspot settings" else "hotspot settings refused"
    } catch (t: Throwable) { "hotspot settings: ${t.javaClass.simpleName}" }
}
