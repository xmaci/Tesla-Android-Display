package com.xmaci.tesladroid

import android.content.Context
import android.util.Log
import com.xmaci.tesladroid.helper.HelperMain
import io.github.muntashirakon.adb.AdbPairingRequiredException
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom

/** App side of the privileged helper: start it over Wireless debugging and talk to it. */
object Helper {
    private const val TAG = "TeslaDroid"

    /** Last known state, refreshed by [ping]. */
    @Volatile var info: String? = null
        private set

    /** Random secret shared with the helper so other apps cannot drive it. */
    fun token(ctx: Context): String {
        val f = File(ctx.filesDir, "helper.token")
        if (f.exists()) return f.readText().trim()
        val t = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        f.writeText(t)
        return t
    }

    /** Sends one command line; returns the reply or null if the helper is not running. */
    fun request(ctx: Context, cmd: String, timeoutMs: Int = 800): String? = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", HelperMain.PORT), timeoutMs)
            s.soTimeout = timeoutMs
            s.getOutputStream().write("${token(ctx)} $cmd\n".toByteArray())
            s.getInputStream().bufferedReader().readLine()
        }
    } catch (_: Exception) { null }

    /** Version of the running helper, 0 if none. v2+ can make the car screen; v3 also keeps it alive when locked. */
    fun runningVersion(ctx: Context): Int =
        Regex("v=(\\d+)").find(ping(ctx) ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Hotspot on/off through the helper (v11+). Returns the helper's answer, or null if not running. */
    fun hotspot(ctx: Context, on: Boolean): String? {
        // v25: the band for this car (MCU1 → 2.4 GHz, Intel/Ryzen → 5 GHz) — only when switching on, never on
        // a running hotspot (changing it restarts the hotspot and drops the car).
        val band = if (on && !HotspotCtl.isOn()) " ${TripPrefs.hotspotBand(ctx)}" else ""
        return request(ctx, "hotspot ${if (on) "on$band" else "off"}", 12_000).also { DiagLog.add("hot", "hotspot ${if (on) "on$band" else "off"}: $it") }
    }

    /** Trip settings on (notification sound, animations, unrestricted background) or back as they were (v25). */
    fun trip(ctx: Context, on: Boolean): String? {
        val cmd = if (on) "trip on ${if (TripPrefs.muteNotifications(ctx)) 1 else 0} ${if (TripPrefs.noAnimations(ctx)) 1 else 0} ${ctx.packageName}"
                  else "trip off"
        return request(ctx, cmd, 10_000).also { DiagLog.add("trip", it ?: "$cmd: helper not running", important = it == null) }
    }

    /** Turns TeslaDroid's touch (accessibility) service back on through the helper (no Wi‑Fi needed). */
    fun enableTouch(ctx: Context): String? =
        request(ctx, "touchsvc ${ctx.packageName}/${TouchService::class.java.name}", 5000)
            .also { DiagLog.add("help", "touch service: ${it ?: "no answer"}") }

    fun ping(ctx: Context): String? = request(ctx, "hello").takeIf { it?.startsWith("TDHELPER") == true }.also { info = it }

    /**
     * Connects to this phone's adbd (Wireless debugging must be on and the app paired) and
     * starts the helper detached, so it survives turning debugging off. Blocking; call off the UI thread.
     */
    /**
     * One start at a time: the app (on open) and the background job started the helper together, and each
     * start kills older copies first — they killed each other's fresh helper ("did not answer", empty logs;
     * report 12.12, Pixel 10). The second caller waits and then finds the helper running.
     */
    /**
     * Keep «USB debugging» (adb_enabled) on. With it off, adbd lives only while Wireless debugging is on; when
     * that goes off (Wi‑Fi gone, hotspot, our auto start switching it back off) adbd stops and Android kills
     * everything it started — the helper died mid-trip with nothing in its log (report 12.12, Pixel 10 Pro,
     * Android 16). The app holds WRITE_SECURE_SETTINGS (granted by the helper's first start).
     */
    fun keepAdbOn(ctx: Context): String {
        val cr = ctx.contentResolver
        val usb = android.provider.Settings.Global.getInt(cr, android.provider.Settings.Global.ADB_ENABLED, 0)
        if (usb == 1) return "usb debugging on"
        return try {
            android.provider.Settings.Global.putInt(cr, android.provider.Settings.Global.ADB_ENABLED, 1)
            "usb debugging was off → switched on (keeps the helper alive without Wi‑Fi)"
        } catch (e: Exception) { "usb debugging off, cannot switch: ${e.javaClass.simpleName}" }
    }

    @Synchronized
    fun start(ctx: Context): String {
        DiagLog.init(ctx)
        DiagLog.add("help", keepAdbOn(ctx))
        ping(ctx)?.let { p -> if ((Regex("v=(\\d+)").find(p)?.groupValues?.get(1)?.toIntOrNull() ?: 0) >= HelperMain.VERSION) return "already running: $p" }
        return startInner(ctx).also {
            DiagLog.add("help", "start: " + it.lineSequence().first(), important = !it.startsWith("running") && !it.startsWith("already"))
            // The rest (why the last helper stopped, or why this one does not answer) into the report too.
            it.lineSequence().drop(1).filter { l -> l.isNotBlank() }.take(40).forEach { l -> DiagLog.add("help", "  $l") }
        }
    }

    private fun startInner(ctx: Context): String {
        ping(ctx)?.let {
            // An older helper (from a previous app version) lacks newer commands: replace it.
            val v = Regex("v=(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (v >= HelperMain.VERSION) return "already running: $it"
            if (v >= 3) upgrade(ctx)?.let { r -> return r }
            request(ctx, "quit"); Thread.sleep(400)
        }
        val adb = AdbManager.get(ctx)
        try {
            if (!adb.isConnected && !adb.connectTls(ctx, 10_000)) {
                return "no Wireless debugging found (turn it on, phone must be on Wi‑Fi)"
            }
            Config.setPaired(ctx, true)
        } catch (_: AdbPairingRequiredException) {
            Config.setPaired(ctx, false)
            return "not paired yet — use Pair first"
        } catch (e: Exception) {
            return "adb connect failed: ${e.message}"
        }
        // Sideloaded apps can't switch on Accessibility on newer Android ("restricted setting",
        // and the "Allow restricted settings" menu may be hidden). With shell rights we can:
        // allow it and turn on TeslaDroid's touch service directly.
        val pkg = ctx.packageName
        val svc = "$pkg/${TouchService::class.java.name}"
        // PROJECT_MEDIA allow: Android stops asking "Share your screen with TeslaDroid?" every start.
        // WRITE_SECURE_SETTINGS: from now on the app restarts the helper by itself on Wi‑Fi (AutoHelperJob).
        runShell(adb, "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS; " +
            "appops set $pkg PROJECT_MEDIA allow; appops set $pkg ACCESS_RESTRICTED_SETTINGS allow; " +
            "S=\$(settings get secure enabled_accessibility_services); " +
            "case \"\$S\" in *$svc*) ;; null|\"\") settings put secure enabled_accessibility_services $svc ;; " +
            "*) settings put secure enabled_accessibility_services \"\$S:$svc\" ;; esac; " +
            "settings put secure accessibility_enabled 1", 1500)

        // Why did the previous helper stop? Keep its log and how long the phone has been on
        // (a short uptime = the phone rebooted, which always ends the helper).
        // The log is appended across starts (kept to ~200 KB), so the end of the run that died is still there.
        val prev = runShell(adb, "L=/data/local/tmp/tesladroid-helper.log; tail -c 1500 \$L 2>/dev/null; " +
            "[ \$(wc -c < \$L 2>/dev/null || echo 0) -gt 200000 ] && mv -f \$L \$L.prev; echo; " +
            "echo \"phone on: \$(cut -d. -f1 /proc/uptime)s\"; " +
            // Who killed the last helper? Native crash (crash buffer), low-memory killer or adbd (system log).
            "echo '--- crash'; logcat -b crash -d -t 15 2>/dev/null | grep -iE 'app_process|HelperMain|tesladroid|signal|Abort' | tail -8; " +
            "echo '--- kills'; logcat -d -b main,system,events -t 4000 2>/dev/null | " +
            "grep -iE 'lowmemorykiller|lmkd|am_kill|Killing [0-9]+:|HelperMain|app_process|adbd.*(kill|exit|stop)|adb_wifi' | tail -12", 3500).trim()
        // A helper that hangs keeps the port and ignores "quit": kill every old copy first.
        runShell(adb, "pkill -f tesladroid.helper.HelperMain; sleep 0.5", 1200)
        val apk = ctx.applicationInfo.sourceDir
        val launch = runShell(adb, "CLASSPATH=$apk setsid app_process /system/bin ${HelperMain::class.java.name} ${token(ctx)}" +
            " >>/data/local/tmp/tesladroid-helper.log 2>&1 </dev/null & echo launched", 1500)
        repeat(40) {          // up to 10 s: the first start on a phone can be slow
            ping(ctx)?.let { return "running: $it\n— попередній запуск · last run —\n${prev.takeLast(3000)}" }
            Thread.sleep(250)
        }
        // Not answering: show what happened. The detached copy's log may be empty, so also run the helper
        // in the foreground for 4 s and capture everything it prints (the real error, if it dies).
        val diag = runShell(adb, "cat /data/local/tmp/tesladroid-helper.log 2>&1 | tail -c 500; echo ---ps; " +
            "ps -A -o PID,ARGS 2>/dev/null | grep -e HelperMain | grep -v grep; echo ---port; " +
            "(ss -ltn 2>/dev/null || netstat -ltn 2>/dev/null) | grep 7790", 2500)
        val fg = runShell(adb, "pkill -f tesladroid.helper.HelperMain; sleep 0.3; " +
            "CLASSPATH=$apk timeout 4 app_process /system/bin ${HelperMain::class.java.name} ${token(ctx)} 2>&1 | tail -c 1500; " +
            "echo \"exit=\$?\"", 6500)
        // The foreground run was stopped by timeout: start the detached helper again for real use.
        runShell(adb, "CLASSPATH=$apk setsid app_process /system/bin ${HelperMain::class.java.name} ${token(ctx)}" +
            " >>/data/local/tmp/tesladroid-helper.log 2>&1 </dev/null & echo launched", 1500)
        repeat(20) { ping(ctx)?.let { return "running: $it (slow start)" }; Thread.sleep(250) }
        return "helper did not answer.\nlaunch: ${launch.trim().ifEmpty { "(no output)" }}\n" +
            "log/ps/port:\n${diag.trim().take(600)}\n— foreground run —\n${fg.trim().take(1500)}"
    }

    /**
     * Helper v3+ restarts itself from the installed (newer) APK: no Wireless debugging or Wi‑Fi needed,
     * so it works in the car. Returns a status line if the new helper answers, null otherwise.
     */
    fun upgrade(ctx: Context): String? = upgradeInner(ctx).also { DiagLog.add("help", "upgrade: ${it ?: "failed"}", important = true) }

    private fun upgradeInner(ctx: Context): String? {
        if (request(ctx, "upgrade ${ctx.applicationInfo.sourceDir}")?.startsWith("UPGRADING") != true) return null
        // Up to 90 s: a new APK's first start can be slow. Old helpers (≤ v12) exit at once and leave a
        // gap; v13+ keep serving until the new copy takes over, so wait for the new version itself.
        repeat(360) {
            Thread.sleep(250)
            ping(ctx)?.let { p ->
                val v = Regex("v=(\\d+)").find(p)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (v >= HelperMain.VERSION) return "updated: $p"
            }
        }
        return null
    }

    fun stop(ctx: Context) { request(ctx, "quit"); info = null }

    /** Runs a shell command over ADB and drains its output for up to [waitMs]. */
    private fun runShell(adb: AdbManager, command: String, waitMs: Long): String {
        val out = StringBuilder()
        try {
            adb.openStream("shell:$command").use { stream ->
                val input = stream.openInputStream()
                val buf = ByteArray(1024)
                val until = System.currentTimeMillis() + waitMs
                while (System.currentTimeMillis() < until && !stream.isClosed) {
                    if (input.available() > 0) {
                        val n = input.read(buf)
                        if (n > 0) out.append(String(buf, 0, n))
                    } else Thread.sleep(50)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "shell: $command", e)
            out.append("[adb error: ${e.javaClass.simpleName}: ${e.message}]")
        }
        return out.toString()
    }
}
