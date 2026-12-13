package com.xmaci.tesladroid.adb

import android.content.Context
import android.provider.Settings
import com.xmaci.tesladroid.core.BlackBox
import com.xmaci.tesladroid.core.Prefs
import com.xmaci.tesladroid.core.Proto
import com.xmaci.tesladroid.helper.HelperMain
import io.github.muntashirakon.adb.AdbPairingRequiredException
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom

/** App side of the helper: one-line requests, and starting / upgrading it. */
object HelperClient {
    /** Random secret shared with the helper (same file as v1, so a running v1 helper accepts us for "upgrade"). */
    fun token(c: Context): String {
        val f = File(c.filesDir, "helper.token")
        if (f.exists()) return f.readText().trim()
        val t = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        f.writeText(t)
        return t
    }

    fun request(c: Context, cmd: String, timeoutMs: Int = 800): String? = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", Proto.HELPER_PORT), timeoutMs)
            s.soTimeout = timeoutMs
            s.getOutputStream().write("${token(c)} $cmd\n".toByteArray())
            s.getInputStream().bufferedReader().readLine()
        }
    } catch (_: Exception) { null }

    fun ping(c: Context): String? = request(c, Proto.Cmd.HELLO)?.takeIf { it.startsWith("TDHELPER") }

    /** Running helper's version, 0 = none. */
    fun version(c: Context): Int = Regex("v=(\\d+)").find(ping(c) ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun ready(c: Context) = version(c) >= Proto.HELPER_VERSION

    fun hotspot(c: Context, on: Boolean, band: Int): String =
        (request(c, if (on) "${Proto.Cmd.HOTSPOT} on $band" else "${Proto.Cmd.HOTSPOT} off", 15_000) ?: "helper not answering")
            .also { BlackBox.add("hot", "hotspot ${if (on) "on ($band GHz band)" else "off"}: $it") }

    fun restore(c: Context): String? = request(c, Proto.Cmd.RESTORE, 10_000)?.also { BlackBox.add("help", it) }

    fun helperLog(c: Context): String = request(c, Proto.Cmd.LOG, 3000)?.replace('|', '\n') ?: "(helper not answering)"

    /**
     * Makes sure the current helper runs: an older one (v1 or older v2) restarts itself from this APK
     * ("upgrade", no Wireless debugging needed); with none running, start it over Wireless debugging.
     * Blocking. Returns a line for the black box; [ready] tells whether it worked.
     */
    @Synchronized fun ensure(c: Context): String {
        val v = version(c)
        if (v >= Proto.HELPER_VERSION) return "running v$v"
        if (v >= 3) upgrade(c)?.let { return it }
        return start(c)
    }

    private fun upgrade(c: Context): String? {
        if (request(c, "${Proto.Cmd.UPGRADE} ${c.applicationInfo.sourceDir}")?.startsWith("UPGRADING") != true) return null
        repeat(360) {      // up to 90 s: a new APK's first start can be slow; the old one serves meanwhile
            Thread.sleep(250)
            if (version(c) >= Proto.HELPER_VERSION) return "updated: ${ping(c)}".also { BlackBox.add("help", it, true) }
        }
        return null
    }

    /**
     * Keeps «USB debugging» on: with it off adbd lives only while Wireless debugging is on, and Android kills what
     * adbd started (our helper) when that goes off. Needs WRITE_SECURE_SETTINGS (granted at the first start).
     */
    fun keepAdbOn(c: Context): String = try {
        if (Settings.Global.getInt(c.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1) "usb debugging on"
        else { Settings.Global.putInt(c.contentResolver, Settings.Global.ADB_ENABLED, 1); "usb debugging switched on" }
    } catch (e: Exception) { "usb debugging: ${e.javaClass.simpleName}" }

    /** Starts the helper over Wireless debugging (must be on, and paired). */
    @Synchronized fun start(c: Context): String {
        BlackBox.add("help", keepAdbOn(c))
        val adb = AdbIdentity.get(c)
        try {
            if (!adb.isConnected && !adb.connectTls(c, 10_000)) return "немає бездротового налагодження · no Wireless debugging (turn it on, phone on Wi‑Fi)"
            Prefs.setPaired(c, true)
        } catch (_: AdbPairingRequiredException) {
            Prefs.setPaired(c, false); return "не сполучено · not paired yet"
        } catch (e: Exception) { return "adb: ${e.message}" }
        val pkg = c.packageName
        // WRITE_SECURE_SETTINGS: the app can later switch Wireless debugging on to restart the helper by itself.
        shell(adb, "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS; appops set $pkg RUN_ANY_IN_BACKGROUND allow; " +
            "cmd deviceidle whitelist +$pkg", 2000)
        val prev = shell(adb, "tail -c 1200 ${HelperMain.LOG_FILE} 2>/dev/null; L=${HelperMain.LOG_FILE}; " +
            "[ \$(wc -c < \$L 2>/dev/null || echo 0) -gt 200000 ] && mv -f \$L \$L.prev; echo; echo \"phone on: \$(cut -d. -f1 /proc/uptime)s\"", 2500)
        shell(adb, "pkill -f tesladroid.helper.HelperMain; sleep 0.5", 1500)
        val apk = c.applicationInfo.sourceDir
        shell(adb, "CLASSPATH=$apk setsid app_process /system/bin ${HelperMain::class.java.name} ${token(c)} >>${HelperMain.LOG_FILE} 2>&1 </dev/null & echo launched", 1500)
        repeat(60) {
            ping(c)?.let { p -> prev.lines().filter { it.isNotBlank() }.takeLast(15).forEach { BlackBox.add("help", "  previous: $it") }; return "started: $p" }
            Thread.sleep(250)
        }
        // Not answering: run it in the foreground for 4 s to catch what it prints.
        val fg = shell(adb, "CLASSPATH=$apk timeout 4 app_process /system/bin ${HelperMain::class.java.name} ${token(c)} 2>&1 | tail -c 1200", 6000)
        return "помічник не відповідає · helper did not answer: ${fg.trim().replace('\n', ' ').take(800)}"
    }

    private fun shell(adb: AdbIdentity, command: String, waitMs: Long): String {
        val out = StringBuilder()
        try {
            adb.openStream("shell:$command").use { st ->
                val input = st.openInputStream()
                val buf = ByteArray(1024)
                val until = System.currentTimeMillis() + waitMs
                while (System.currentTimeMillis() < until && !st.isClosed) {
                    if (input.available() > 0) { val n = input.read(buf); if (n > 0) out.append(String(buf, 0, n)) } else Thread.sleep(50)
                }
            }
        } catch (e: Exception) { out.append("[adb: ${e.javaClass.simpleName} ${e.message}]") }
        return out.toString()
    }
}
