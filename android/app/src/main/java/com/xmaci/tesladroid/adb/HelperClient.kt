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

    /**
     * Running helper's version, 0 = none. A helper slow to answer (the phone just woke up in the pocket) is not a
     * missing one: a single 800 ms question that timed out made the start fail with «helper not running», and
     * [ensure] would even kill the good helper. So ask again, longer; only a refused connection is «none» (asked twice:
     * during an upgrade the port changes hands).
     */
    fun version(c: Context): Int {
        for (ms in intArrayOf(800, 2000, 4000)) {
            val v = Regex("v=(\\d+)").find(request(c, Proto.Cmd.HELLO, ms) ?: "")?.groupValues?.get(1)?.toIntOrNull()
            if (v != null) return v
            if (!portOpen()) { Thread.sleep(200); if (!portOpen()) return 0 }
        }
        return 0
    }

    private fun portOpen(): Boolean = try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", Proto.HELPER_PORT), 1000); true } } catch (_: Exception) { false }

    fun ready(c: Context) = version(c) >= Proto.HELPER_VERSION

    fun hotspot(c: Context, on: Boolean, band: Int): String =
        (request(c, if (on) "${Proto.Cmd.HOTSPOT} on $band" else "${Proto.Cmd.HOTSPOT} off", 15_000) ?: "helper not answering")
            .also { BlackBox.add("hot", "hotspot ${if (on) "on ($band GHz band)" else "off"}: $it") }

    fun apInfo(c: Context): String? = request(c, Proto.Cmd.AP_INFO, 6000)

    /** "ssid=Name band=1 sec=1" → "Name · 2,4 ГГц · WPA2". */
    fun apText(info: String?): String {
        if (info == null || !info.startsWith("ssid=")) return info ?: "?"
        val m = info.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
        val band = when (m["band"]?.toIntOrNull()) { 1 -> "2,4 ГГц"; 2 -> "5 ГГц"; 3 -> "2,4/5 ГГц"; else -> "діапазон ${m["band"]}" }
        val sec = when (m["sec"]?.toIntOrNull()) { 0 -> "без пароля"; 1 -> "WPA2"; 2 -> "WPA2/WPA3"; 3 -> "WPA3"; else -> "захист ${m["sec"]}" }
        return "«${m["ssid"]?.replace('\u00a0', ' ')}» · $band · $sec"
    }

    /** Devices on the phone's networks other than mobile data and our tunnels: "10.x.x.x wlan2 REACHABLE", … */
    fun clients(c: Context): List<String>? = request(c, Proto.Cmd.CLIENTS, 3000)?.takeIf { !it.startsWith("ERR") }?.let { r ->
        if (r == "-") emptyList() else r.split('|').map { it.trim() }.filter { l -> !l.contains(" rmnet") && !l.contains(" tun") && !l.contains(" dummy") && !l.contains(" lo ") }
            .map { l -> val p = l.split(Regex("\\s+")); "${p[0]} ${p.getOrElse(p.indexOf("dev") + 1) { "?" }} ${p.last()}" } }

    /** The hotspot interface as the shell sees it (null: the helper can't tell; Addr? inside: none / which). */
    fun hotspotIface(c: Context): Pair<Boolean, com.xmaci.tesladroid.core.Ifaces.Addr?>? = request(c, Proto.Cmd.IFACES, 2500)
        ?.takeIf { !it.startsWith("ERR") && it.contains("##") }?.let { r ->
            val parts = r.split('|'); val k = parts.indexOf("##")
            true to com.xmaci.tesladroid.core.Ifaces.hotspot(parts.subList(0, k), parts.subList(k + 1, parts.size)) }

    /** Every device the phone sees, with its MAC (hotspot and the phone's own Wi‑Fi). */
    fun neighbours(c: Context): List<com.xmaci.tesladroid.core.Neigh>? = request(c, Proto.Cmd.CLIENTS, 3000)?.takeIf { !it.startsWith("ERR") }
        ?.let { r -> if (r == "-") emptyList() else com.xmaci.tesladroid.core.Neigh.parse(r.split('|')) }

    /** Ping every address of one of the phone's networks and list who answered (to find the Tesla on the home Wi‑Fi). */
    fun sweep(c: Context, dev: String): List<com.xmaci.tesladroid.core.Neigh>? = request(c, Proto.Cmd.SWEEP + " " + dev, 20_000)?.takeIf { !it.startsWith("ERR") }
        ?.let { r -> if (r == "-") emptyList() else com.xmaci.tesladroid.core.Neigh.parse(r.split('|')) }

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
        // Double fork + setsid + nohup, and the adb stream stays open (trailing sleep) until the helper answers:
        // report 13.12 (Pixel 7, Android 17): with the stream closed after 1.5 s the detached helper was gone,
        // while the same helper run in the foreground started fine.
        val launch = "(CLASSPATH=$apk setsid nohup app_process /system/bin ${HelperMain::class.java.name} ${token(c)} " +
            ">>${HelperMain.LOG_FILE} 2>&1 </dev/null &); echo launched; sleep 30"
        var answered: String? = null
        val out = shellUntil(adb, launch, 25_000) { ping(c)?.also { answered = it } != null }
        BlackBox.add("help", "launch: ${out.trim().replace('\n', ' ').take(200)} · answered ${answered != null}")
        if (answered != null) {
            // Still there once the adb stream is closed?
            Thread.sleep(2000)
            val still = ping(c)
            prev.lines().filter { it.isNotBlank() }.takeLast(15).forEach { BlackBox.add("help", "  previous: $it") }
            if (still != null) return "started: $still"
            BlackBox.add("help", "helper answered, then died when the adb stream closed", true)
        }
        val diag = shell(adb, "echo '--- log'; tail -c 1500 ${HelperMain.LOG_FILE}; echo '--- ps'; ps -A -o PID,PPID,ARGS 2>/dev/null | grep -e HelperMain | grep -v grep; " +
            "echo '--- port'; (ss -ltn 2>/dev/null || netstat -ltn 2>/dev/null) | grep 7790; echo '--- uptime'; cut -d. -f1 /proc/uptime", 4000)
        diag.lines().filter { it.isNotBlank() }.takeLast(40).forEach { BlackBox.add("help", "  diag: $it") }
        return "помічник не відповідає · helper did not answer (details in the report)"
    }

    /** Runs [command] with its adb stream open until [done] (checked every 250 ms) or [maxMs]; returns its output. */
    private fun shellUntil(adb: AdbIdentity, command: String, maxMs: Long, done: () -> Boolean): String {
        val out = StringBuilder()
        try {
            adb.openStream("shell:$command").use { st ->
                val input = st.openInputStream()
                val buf = ByteArray(1024)
                val until = System.currentTimeMillis() + maxMs
                var nextCheck = System.currentTimeMillis() + 500
                while (System.currentTimeMillis() < until && !st.isClosed) {
                    if (input.available() > 0) { val n = input.read(buf); if (n > 0) out.append(String(buf, 0, n)) } else Thread.sleep(50)
                    if (System.currentTimeMillis() >= nextCheck) { if (done()) break; nextCheck = System.currentTimeMillis() + 250 }
                }
            }
        } catch (e: Exception) { out.append("[adb: ${e.javaClass.simpleName} ${e.message}]") }
        return out.toString()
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
