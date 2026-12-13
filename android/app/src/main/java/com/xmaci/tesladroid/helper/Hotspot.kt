package com.xmaci.tesladroid.helper

import android.os.Parcel
import java.lang.reflect.Proxy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Wi‑Fi hotspot on/off with the phone's own saved name and password, like the Quick Settings tile:
 * TetheringManager.startTethering / stopTethering as the shell user. Call on the main looper thread.
 */
object Hotspot {
    private const val TETHERING_WIFI = 0

    fun set(on: Boolean): String = try {
        val tm = Shell.context.getSystemService("tethering") ?: return "hotspot: no tethering service"
        Shell.asShell(tm)          // otherwise Android 17 answers error 14 (see Shell.asShell)
        if (!on) {
            tm.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(tm, TETHERING_WIFI)
            "hotspot off"
        } else {
            val bCls = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
            val req = bCls.getMethod("build").invoke(bCls.getConstructor(Int::class.javaPrimitiveType).newInstance(TETHERING_WIFI))
            val cbCls = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
            val result = ArrayBlockingQueue<String>(1)
            val cb = Proxy.newProxyInstance(cbCls.classLoader, arrayOf(cbCls)) { proxy, m, a ->
                when (m.name) {
                    "onTetheringStarted" -> { result.offer("hotspot on"); null }
                    "onTetheringFailed" -> { result.offer("hotspot failed: error ${a?.getOrNull(0)}"); null }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === a?.getOrNull(0)
                    "toString" -> "TeslaDroidTethering"
                    else -> null
                }
            }
            tm.javaClass.getMethod("startTethering", req.javaClass, Executor::class.java, cbCls).invoke(tm, req, Executor { it.run() }, cb)
            result.poll(8, TimeUnit.SECONDS) ?: "hotspot: no answer"
        }
    } catch (t: Throwable) { "hotspot failed: ${Shell.why(t)}" }
}

/**
 * The hotspot's settings (SoftApConfiguration) for the length of a trip. MCU1 sees only 2.4 GHz and no
 * WPA3-only networks; Intel/Ryzen cars may use 5 GHz. The old configuration goes into the [Journal] first
 * and is put back when the hotspot goes off. Changes apply when the hotspot next starts.
 */
object SoftAp {
    private const val BAND_2GHZ = 1
    private const val BAND_5GHZ = 2
    private const val SEC_WPA2 = 1
    private const val SEC_WPA3_ONLY = 3

    private fun wifi(): Any = (Shell.context.getSystemService("wifi") ?: throw IllegalStateException("no wifi")).also { Shell.asShell(it) }
    private fun get(wm: Any): Any = wm.javaClass.getMethod("getSoftApConfiguration").invoke(wm)!!
    private fun put(wm: Any, cfg: Any): Boolean =
        wm.javaClass.getMethod("setSoftApConfiguration", Class.forName("android.net.wifi.SoftApConfiguration")).invoke(wm, cfg) as Boolean
    private fun band(cfg: Any): Int = try { cfg.javaClass.getMethod("getBand").invoke(cfg) as Int } catch (_: Throwable) { 0 }
    private fun security(cfg: Any): Int = try { cfg.javaClass.getMethod("getSecurityType").invoke(cfg) as Int } catch (_: Throwable) { -1 }

    private fun b64(cfg: Any): String {
        val p = Parcel.obtain()
        try { (cfg as android.os.Parcelable).writeToParcel(p, 0); return android.util.Base64.encodeToString(p.marshall(), android.util.Base64.NO_WRAP) }
        finally { p.recycle() }
    }

    /** [want] 2 = 2.4 GHz only (MCU1, unknown car), 5 = 5 GHz. WPA3-only → WPA2 for the trip. */
    fun prepare(want: Int): String = try {
        val wm = wifi()
        val cfg = get(wm)
        val b = if (want == 5) BAND_5GHZ else BAND_2GHZ
        val sec = security(cfg)
        val needBand = band(cfg) != b
        val needSec = sec == SEC_WPA3_ONLY
        if (!needBand && !needSec) "hotspot settings ok (band $b, security $sec)"
        else {
            Journal.keep("ap", b64(cfg))
            val bc = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val builder = bc.getConstructor(cfg.javaClass).newInstance(cfg)
            if (needBand) bc.getMethod("setBand", Int::class.javaPrimitiveType).invoke(builder, b)
            if (needSec) bc.getMethod("setPassphrase", String::class.java, Int::class.javaPrimitiveType)
                .invoke(builder, cfg.javaClass.getMethod("getPassphrase").invoke(cfg) as String?, SEC_WPA2)
            val ok = put(wm, bc.getMethod("build").invoke(builder)!!)
            "hotspot settings ${if (ok) "set" else "refused"}: ${if (b == BAND_5GHZ) "5" else "2.4"} GHz" + (if (needSec) ", WPA3 → WPA2" else "")
        }
    } catch (t: Throwable) { "hotspot settings: ${Shell.why(t)}" }

    fun restore(b64: String): String = try {
        val bytes = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
        val p = Parcel.obtain()
        val cfg = try {
            p.unmarshall(bytes, 0, bytes.size); p.setDataPosition(0)
            @Suppress("UNCHECKED_CAST")
            (Class.forName("android.net.wifi.SoftApConfiguration").getField("CREATOR").get(null) as android.os.Parcelable.Creator<Any>).createFromParcel(p)
        } finally { p.recycle() }
        if (put(wifi(), cfg)) "hotspot settings" else "hotspot settings refused"
    } catch (t: Throwable) { "hotspot settings: ${Shell.why(t)}" }

    /** Name, band and security of the hotspot, for the setup check: "ssid=<name> band=<n> sec=<n>". */
    fun info(): String = try {
        val c = get(wifi())
        val ssid = try { c.javaClass.getMethod("getSsid").invoke(c) as String? } catch (_: Throwable) { null }
            ?: try { c.javaClass.getMethod("getWifiSsid").invoke(c)?.toString()?.trim('"') } catch (_: Throwable) { null } ?: "?"
        "ssid=${ssid.replace(' ', '\u00a0')} band=${band(c)} sec=${security(c)}"
    } catch (t: Throwable) { "err ${Shell.why(t)}" }

    /** The hotspot went off: its settings back as before the trip. */
    fun restoreSaved(): String? = Journal.take("ap").values.firstOrNull()?.let { restore(it) }
}
