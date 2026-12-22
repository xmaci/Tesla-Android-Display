package com.xmaci.tesladroid.helper

import android.os.Looper
import android.system.Os
import com.xmaci.tesladroid.core.Proto
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * The privileged helper of TeslaDroid v2. Started over Wireless debugging as
 *   CLASSPATH=<apk> setsid app_process /system/bin com.xmaci.tesladroid.helper.HelperMain <token> [takeover]
 * so it runs as the shell user and keeps running until the phone reboots. Listens on 127.0.0.1:7790; every
 * connection starts with the token the app chose, so other apps cannot use it. Protocol: [Proto].
 *
 * The class name, port, token and the "takeover" argument are the same as in v1 helpers on purpose: a v1 helper
 * already running on the phone starts this one by its "upgrade" command, without Wireless debugging.
 */
object HelperMain {
    const val LOG_FILE = "/data/local/tmp/tesladroid-helper.log"
    // Not SimpleDateFormat: this is called from many threads at once.
    private val time = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", java.util.Locale.US)

    fun log(msg: String) { System.err.println(java.time.LocalDateTime.now().format(time) + " " + msg); System.err.flush() }

    @JvmStatic
    fun main(args: Array<String>) {
        Thread.setDefaultUncaughtExceptionHandler { t, e -> log("uncaught in ${t.name}: ${android.util.Log.getStackTraceString(e).take(1500)}") }
        val token = args.firstOrNull()
        if (token.isNullOrBlank()) { System.err.println("token required"); exitProcess(2) }
        // Takeover (upgrade): the old helper keeps serving while this one loads; when ready, ask it to quit.
        val takeover = args.getOrNull(1) == "takeover"
        var server: ServerSocket? = null
        for (i in 0 until if (takeover) 20 else 1) {
            server = try { ServerSocket(Proto.HELPER_PORT, 8, InetAddress.getByName("127.0.0.1")) } catch (e: Exception) {
                if (!takeover) { System.err.println("already running or port busy: ${e.message}"); exitProcess(1) }
                try { Socket("127.0.0.1", Proto.HELPER_PORT).use { o -> o.soTimeout = 2000
                    o.getOutputStream().write("$token ${Proto.Cmd.QUIT}\n".toByteArray()); o.getOutputStream().flush(); o.getInputStream().read() } } catch (_: Exception) {}
                Thread.sleep(300); null
            }
            if (server != null) break
        }
        val srv = server ?: run { System.err.println("takeover: port still busy"); exitProcess(1) }
        log("TeslaDroid helper v${Proto.HELPER_VERSION} uid=${Os.getuid()} pid=${Os.getpid()}${if (takeover) " (takeover)" else ""}")
        Runtime.getRuntime().addShutdownHook(Thread { log("stopped by signal · uptime ${android.os.SystemClock.uptimeMillis() / 1000}s") })
        thread(name = "alive", isDaemon = true) { while (true) { Thread.sleep(60_000); log("alive") } }
        // Settings left changed by a helper that died or by a reboot: put them back (not on a takeover — that is
        // an app update in the middle of a trip).
        if (!takeover) thread(name = "restore") { try { Journal.restoreAll()?.let { log("start: $it") } } catch (t: Throwable) { log("restore: $t") } }
        try { Looper.prepareMainLooper() } catch (t: Throwable) { log("looper: $t") }
        thread(name = "accept") {
            while (true) {
                val s = try { srv.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { handle(s, token) }
            }
            exitProcess(0)
        }
        while (true) {
            try { Looper.loop() } catch (t: Throwable) { log("main looper: ${Shell.why(t)}") }
        }
    }

    private fun handle(s: Socket, token: String) {
        try {
            s.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val out = s.getOutputStream()
            fun reply(t: String) { out.write((t + "\n").toByteArray()); out.flush() }
            val p = (reader.readLine() ?: return).trim().split(' ')
            if (p.size < 2 || p[0] != token) { reply("ERR auth"); return }
            when (p[1]) {
                Proto.Cmd.HELLO -> reply("TDHELPER v=${Proto.HELPER_VERSION} uid=${Os.getuid()} pid=${Os.getpid()}")
                Proto.Cmd.QUIT -> { reply("BYE"); log("quit"); exitProcess(0) }
                Proto.Cmd.UPGRADE -> {
                    val apk = p.getOrNull(2) ?: ""
                    if (!apk.matches(Regex("/data/app/[A-Za-z0-9_.~=+/-]+/base\\.apk"))) { reply("ERR apk"); return }
                    reply("UPGRADING")
                    ProcessBuilder("setsid", "sh", "-c", "CLASSPATH=$apk app_process /system/bin ${HelperMain::class.java.name} $token takeover " +
                        ">>$LOG_FILE 2>&1 </dev/null").start()
                }
                Proto.Cmd.HOTSPOT -> {
                    s.soTimeout = 15000
                    val on = p.getOrNull(2) == "on"
                    val res = StringBuilder()
                    if (on) {
                        p.getOrNull(3)?.toIntOrNull()?.let { band -> Shell.onMain(5000) { res.append(SoftAp.prepare(band)).append(" · ") } }
                        Shell.onMain(5000) { Shell.context }
                        res.append(Hotspot.set(true))        // waits for its callback: not on the main thread
                    } else {
                        Shell.onMain(5000) { res.append(Hotspot.set(false)) }
                        Thread.sleep(800)                       // settings change only once it is off
                        Shell.onMain(5000) { SoftAp.restoreSaved()?.let { res.append(" · ").append(it) } }
                    }
                    log(res.toString()); reply(res.toString())
                }
                Proto.Cmd.RESTORE -> { s.soTimeout = 10000; val r = Journal.restoreAll() ?: "nothing to restore"; log(r); reply(r) }
                Proto.Cmd.AP_INFO -> { val r = StringBuilder(); Shell.onMain(5000) { r.append(SoftAp.info()) }; reply(r.toString().ifEmpty { "err timeout" }) }
                Proto.Cmd.IFACES -> reply((Sh.run("ip", "-4", "-o", "addr", "show").lines() + "##" +
                    Sh.run("ip", "-4", "route", "show", "table", "all").lines().filter { it.startsWith("default") }).filter { it.isNotBlank() }.joinToString("|"))
                Proto.Cmd.SWEEP -> {
                    s.soTimeout = 20000
                    val dev = p.getOrNull(2)?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]+")) } ?: ""
                    val script = "a=\$(ip -4 -o addr show dev $dev | sed -n 's/.* inet \\([0-9.]*\\)\\/.*/\\1/p' | head -n1); " +
                        "[ -n \"\$a\" ] || exit 0; p=\${a%.*}; for i in \$(seq 1 254); do ping -c1 -W1 \$p.\$i >/dev/null 2>&1 & done; wait; " +
                        "ip -4 neigh show dev $dev"
                    reply(if (dev.isEmpty()) "-" else Sh.run("sh", "-c", script).lines().filter { it.isNotBlank() }
                        .map { if (it.contains(" dev ")) it else it.replaceFirst(" ", " dev $dev ") }.joinToString("|").ifEmpty { "-" })
                }
                Proto.Cmd.CLIENTS -> reply(Sh.run("ip", "-4", "neigh", "show").lines().filter { it.isNotBlank() && !it.contains("FAILED") && !it.contains("INCOMPLETE") }.joinToString("|").ifEmpty { "-" })
                Proto.Cmd.LOG -> reply(Sh.run("tail", "-c", "3000", LOG_FILE).replace('\n', '|'))
                Proto.Cmd.SCREEN -> {
                    s.soTimeout = 0
                    s.tcpNoDelay = true
                    Screen(s, reader, p[2].toInt(), p[3].toInt(), p[4].toInt(), p.getOrNull(5)?.toIntOrNull() ?: 20).run()
                    return
                }
                else -> reply("ERR unknown")
            }
        } catch (e: Exception) {
            log("request: ${Shell.why(e)}")
        } finally { try { s.close() } catch (_: Exception) {} }
    }
}
