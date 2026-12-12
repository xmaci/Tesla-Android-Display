package com.xmaci.tesladroid.helper

import android.os.Looper
import android.system.Os
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Privileged helper. Started once over Wireless debugging as:
 *   CLASSPATH=<apk> setsid app_process /system/bin com.xmaci.tesladroid.helper.HelperMain <token>
 * so it runs as the `shell` user (uid 2000) and keeps running after debugging is turned off,
 * until the phone reboots.
 *
 * v1: alive and privileged. v2: car-shaped virtual display with input and app launch (CarSession).
 *
 * Control socket: 127.0.0.1:7790, one text line per request. Every request starts with the
 * token the app passed at launch, so other apps on the phone cannot use the helper.
 *   "<token> hello"  -> "TDHELPER v=<version> uid=<uid> pid=<pid>"
 *   "<token> quit"   -> helper exits
 *   "<token> display <w> <h> <dpi> <home 1|0>" -> keeps the socket open as a CarSession
 *   "<token> hotspot <on|off> [2|5]" -> Wi‑Fi hotspot with the phone's saved settings (v11); v25: band for
 *                                       the trip (2 = 2.4 GHz for MCU1, 5 = 5 GHz), WPA3-only → WPA2; put back on off
 *   "<token> trip on <mute 1|0> <anim 1|0> <pkg>" / "trip off" -> trip settings, restored on off (v25)
 *   "<token> mirror <w> <h>" -> the same for a mirror of the phone screen (v9, Android 14+)
 *   "<token> upgrade <apk path>" -> starts the helper from a newer app version and exits (v3+), so
 *                                   app updates don't need Wireless debugging / Wi‑Fi again
 */
object HelperMain {
    const val PORT = 7790
    const val VERSION = 31

    private var server: ServerSocket? = null

    @JvmStatic
    fun main(args: Array<String>) {
        // An uncaught error in any thread would kill the whole helper (and the car screen with it):
        // log it and keep running instead.
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            log("uncaught in ${t.name}: ${android.util.Log.getStackTraceString(e).take(1500)}")
        }
        val token = args.firstOrNull()
        if (token.isNullOrBlank()) { System.err.println("token required"); exitProcess(2) }
        // "takeover" (v13+ upgrade): the old helper keeps serving while this one loads (the first start
        // of a new APK can take tens of seconds); only when ready do we ask the old one to quit and take
        // the port. If this copy fails to start, the old one simply keeps working.
        val takeover = args.getOrNull(1) == "takeover"
        var srv: ServerSocket? = null
        for (i in 0 until (if (takeover) 20 else 1)) {
            srv = try { ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1")) } catch (e: Exception) {
                if (!takeover) { System.err.println("already running or port busy: ${e.message}"); exitProcess(1) }
                try { Socket("127.0.0.1", PORT).use { o -> o.soTimeout = 2000
                    o.getOutputStream().write("$token quit\n".toByteArray()); o.getOutputStream().flush()
                    o.getInputStream().read() } } catch (_: Exception) {}
                Thread.sleep(300); null
            }
            if (srv != null) break
        }
        server = srv ?: run { System.err.println("takeover: port still busy"); exitProcess(1) }
        log("TeslaDroid helper v$VERSION uid=${Os.getuid()} pid=${Os.getpid()} listening")
        // A trip that ended without Stop (helper died, phone rebooted): put notification sound, animations and
        // hotspot settings back. Not on a takeover — that is an app update in the middle of a trip.
        // Why does the helper die on some phones (Pixel 10, Android 16: right after the hotspot came on)?
        // A SIGTERM shows as "stopped by signal"; a SIGKILL leaves the last "alive" line as the time of death.
        Runtime.getRuntime().addShutdownHook(Thread { log("stopped by signal (SIGTERM/SIGHUP) · uptime ${android.os.SystemClock.uptimeMillis() / 1000}s") })
        thread(name = "alive", isDaemon = true) { while (true) { Thread.sleep(30_000); log("alive") } }
        if (!takeover) thread(name = "restore") { try { Trip.restoreLeftovers()?.let { log(it) } } catch (t: Throwable) { log("restore: $t") } }
        // System services (DisplayManager, ImageReader callbacks) expect a main looper. The system
        // context itself is made later, on the first car-screen request, so "hello" always works.
        try { Looper.prepareMainLooper() } catch (t: Throwable) { log("looper: $t") }
        thread(name = "accept") {
            while (true) {
                val s = try { server!!.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { handle(s, token) }
            }
            exitProcess(0)
        }
        while (true) {
            try { Looper.loop() } catch (t: Throwable) { log("main looper: ${android.util.Log.getStackTraceString(t).take(1500)}") }
        }
    }

    private val logTime = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
    fun log(msg: String) { System.err.println(logTime.format(java.util.Date()) + " " + msg); System.err.flush() }

    private fun handle(s: Socket, token: String) {
        var keep = false
        try { s.use { sock ->
            sock.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val out = sock.getOutputStream()
            val line = reader.readLine() ?: return
            val parts = line.trim().split(" ")
            if (parts.size < 2 || parts[0] != token) {
                out.write("ERR auth\n".toByteArray()); return
            }
            when (parts[1]) {
                "hello" -> out.write("TDHELPER v=$VERSION uid=${Os.getuid()} pid=${Os.getpid()}\n".toByteArray())
                "quit" -> { out.write("BYE\n".toByteArray()); out.flush(); exitProcess(0) }
                "upgrade" -> {
                    val apk = parts.getOrNull(2) ?: ""
                    if (!apk.matches(Regex("/data/app/[A-Za-z0-9_.~=+/-]+/base\\.apk"))) { out.write("ERR apk\n".toByteArray()); return }
                    out.write("UPGRADING\n".toByteArray()); out.flush()
                    // The new copy loads in the background and asks this one to quit when it is ready
                    // (takeover); until then this one keeps serving, so there is never a gap.
                    ProcessBuilder("setsid", "sh", "-c", "CLASSPATH=$apk app_process /system/bin " +
                        "${HelperMain::class.java.name} $token takeover >>/data/local/tmp/tesladroid-helper.log 2>&1 </dev/null")
                        .redirectErrorStream(true).start()
                }
                "touchsvc" -> {
                    // touchsvc <pkg/cls>: turn TeslaDroid's accessibility (touch) service on — Android may switch it
                    // off when the app is updated, and a sideloaded app cannot turn it on itself.
                    val svc = parts.getOrNull(2) ?: ""
                    if (!svc.matches(Regex("com\\.xmaci\\.tesladroid/[A-Za-z0-9_.$]+"))) { out.write("ERR svc\n".toByteArray()); return }
                    val pkg = svc.substringBefore('/')
                    val pr = ProcessBuilder("sh", "-c", "appops set $pkg ACCESS_RESTRICTED_SETTINGS allow; " +
                        // Remove and add again: a listed but unbound service (after an update) gets bound anew.
                        "S=\$(settings get secure enabled_accessibility_services | sed 's#$svc##g; s#::*#:#g; s#^:##; s#:\$##'); " +
                        "case \"\$S\" in null|\"\") settings delete secure enabled_accessibility_services; S=$svc ;; " +
                        "*) settings put secure enabled_accessibility_services \"\$S\"; S=\"\$S:$svc\" ;; esac; sleep 0.3; " +
                        "settings put secure enabled_accessibility_services \"\$S\"; " +
                        "settings put secure accessibility_enabled 1").redirectErrorStream(true).start()
                    pr.waitFor()
                    log("touch service on")
                    out.write("touch service on\n".toByteArray())
                }
                "hotspot" -> {
                    // hotspot <on|off>: run on the main looper (system services need it), answer when done
                    sock.soTimeout = 15000
                    val on = parts.getOrNull(2) == "on"
                    val res = arrayOf("hotspot: timeout")
                    val latch = java.util.concurrent.CountDownLatch(1)
                    if (on) {
                        // v25: band / security for this trip first (applies when the hotspot starts)
                        parts.getOrNull(3)?.toIntOrNull()?.let { band ->
                            val pl = java.util.concurrent.CountDownLatch(1)
                            android.os.Handler(Looper.getMainLooper()).post { try { log(SoftAp.prepare(band)) } catch (t: Throwable) { log("ap: $t") }; pl.countDown() }
                            pl.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        }
                        // startTethering answers through a callback on this executor: create on main, wait here
                        android.os.Handler(Looper.getMainLooper()).post { try { ShellEnv.context } catch (_: Throwable) {}; latch.countDown() }
                        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        res[0] = Hotspot.set(true)
                    } else {
                        android.os.Handler(Looper.getMainLooper()).post {
                            res[0] = Hotspot.set(false)
                            try { Trip.restoreAp()?.let { res[0] += " · $it" } } catch (_: Throwable) {}
                            latch.countDown()
                        }
                        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    log(res[0])
                    out.write((res[0] + "\n").toByteArray())
                }
                "trip" -> {
                    // trip on <mute 1|0> <anim 1|0> <pkg> | trip off
                    sock.soTimeout = 10000
                    val r = if (parts.getOrNull(2) == "on")
                        Trip.on(parts.getOrNull(3) == "1", parts.getOrNull(4) == "1", parts.getOrNull(5))
                    else Trip.off()
                    log(r)
                    out.write((r + "\n").toByteArray())
                }
                "mirror" -> {
                    // mirror <w> <h>: the phone's own screen, captured by the shell user (no MediaProjection)
                    sock.soTimeout = 0
                    sock.tcpNoDelay = true
                    keep = true
                    CarSession(sock, reader, parts[2].toInt(), parts[3].toInt(), 160, false, mirror = true).run()
                    return
                }
                "display" -> {
                    // display <w> <h> <dpi> <home 1|0>; the session owns the socket until the app closes it
                    sock.soTimeout = 0
                    sock.tcpNoDelay = true
                    keep = true
                    CarSession(sock, reader, parts[2].toInt(), parts[3].toInt(), parts[4].toInt(),
                        parts.getOrNull(5) == "1").run()
                    return
                }
                else -> out.write("ERR unknown\n".toByteArray())
            }
            out.flush()
        } } catch (e: Exception) {
            if (keep) log("session: $e")
        }
    }
}
