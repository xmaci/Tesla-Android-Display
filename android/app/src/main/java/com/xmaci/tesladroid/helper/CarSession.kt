package com.xmaci.tesladroid.helper

import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.BufferedReader
import java.io.DataOutputStream
import java.net.Socket

/**
 * One car-shaped virtual display, alive as long as the app keeps this socket open.
 *
 * The display belongs to the shell user, so it may be trusted and always unlocked: apps on it keep
 * running while the phone itself is locked (flags as in scrcpy's --new-display).
 *
 * app -> helper, text lines:
 *   t <d|m|u> <x> <y>        touch on the display, pixels
 *   k <back|home|recents>     key on the display
 *   launch <pkg/cls>          start an activity on the display
 *   size <w> <h> <dpi>        resize the display
 *   keep <on|off>             keep the phone from sleeping (screen wake lock) while the car screen runs
 *   phone <dim|undim>         locked with the power key: wake it (stays locked) at minimum brightness / restore
 * helper -> app, 16-byte header + body:
 *   type 1 (frame): w, h, length → RGBA rows, no padding (w*4 bytes each)
 *   type 2 (text):  length, 0, 0 → UTF-8 line ("OK <displayId> <flags>", "launch: …", "ERR …")
 */
class CarSession(private val sock: Socket, private val input: BufferedReader,
                 private var w: Int, private var h: Int, private var dpi: Int, private val deco: Boolean,
                 /** Mirror of the phone's own screen (display 0) instead of a separate car screen: no
                  *  MediaProjection, so no screen-recording chip/timer and no "Share screen" dialog. */
                 private val mirror: Boolean = false) {

    private companion object {
        // DisplayManager.VIRTUAL_DISPLAY_FLAG_* (several are hidden)
        const val PUBLIC = 1
        const val PRESENTATION = 1 shl 1
        const val OWN_CONTENT_ONLY = 1 shl 3
        const val SUPPORTS_TOUCH = 1 shl 6
        const val ROTATES_WITH_CONTENT = 1 shl 7
        const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        const val SHOULD_SHOW_SYSTEM_DECORATIONS = 1 shl 9
        const val TRUSTED = 1 shl 10
        const val OWN_DISPLAY_GROUP = 1 shl 11
        const val ALWAYS_UNLOCKED = 1 shl 12
        const val TOUCH_FEEDBACK_DISABLED = 1 shl 13
        const val OWN_FOCUS = 1 shl 14
        const val DEVICE_DISPLAY_GROUP = 1 shl 15
        const val MIN_FRAME_MS = 33L      // ≤ 30 frames/s to the app; the car takes far fewer
    }

    private val out = DataOutputStream(sock.getOutputStream().buffered(256 * 1024))
    private val thread = HandlerThread("car-display").apply { start() }
    private val handler = Handler(thread.looper)
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var displayId = -1
    private var pixels = ByteArray(0)
    private var lastFrameAt = 0L
    private var pullPosted = false
    private var downTime = 0L
    @Volatile private var panelOff = false
    @Volatile private var closed = false
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)

    fun run() {
        try {
            if (!create()) return
            while (!closed) {
                val line = input.readLine() ?: break
                val p = line.trim().split(" ")
                try { command(p) } catch (t: Throwable) { text("ERR ${p[0]}: ${t.javaClass.simpleName}: ${t.message}") }
            }
        } catch (_: Exception) {
        } finally { close() }
    }

    /** Display that touches and keys go to: the phone itself for a mirror. */
    private val inputDisplay get() = if (mirror) 0 else displayId

    private fun createMirror(): Boolean {
        val r = newReader(w, h)
        var made: VirtualDisplay? = null
        var fail: Throwable? = null
        val done = onMain(5000) {
            try {
                // Android 14+: DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror, surface) (hidden, static)
                val m = android.hardware.display.DisplayManager::class.java.getMethod("createVirtualDisplay",
                    String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, android.view.Surface::class.java)
                made = m.invoke(null, "TeslaDroid mirror", w, h, 0, r.surface) as VirtualDisplay?
            } catch (e: Throwable) { fail = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e }
        }
        val vd = made
        if (!done || vd == null) {
            r.close()
            text("ERR display: mirror: ${fail?.javaClass?.simpleName ?: "timeout"} ${fail?.message ?: ""}")
            return false
        }
        display = vd; reader = r; displayId = vd.display?.displayId ?: -1
        HelperMain.log("mirror $displayId ${w}x$h")
        text("OK $displayId mirror ${w}x$h")
        return true
    }

    /** Car-screen pixels → phone pixels (the mirror is the phone screen fitted into w×h). */
    private fun toPhone(x: Float, y: Float): Pair<Float, Float> {
        val pt = android.graphics.Point()
        @Suppress("DEPRECATION") ShellEnv.displayManager.getDisplay(0).getRealSize(pt)
        val sc = minOf(w / pt.x.toFloat(), h / pt.y.toFloat())
        val ox = (w - pt.x * sc) / 2; val oy = (h - pt.y * sc) / 2
        return Pair(((x - ox) / sc).coerceIn(0f, pt.x - 1f), ((y - oy) / sc).coerceIn(0f, pt.y - 1f))
    }

    private fun create(): Boolean {
        HelperMain.log("display ${w}x$h@$dpi home=$deco: system context…")
        // Built on another thread with a time limit: if Android's internals hang here, the helper
        // reports it instead of hanging itself.
        // Android's display code needs a thread with a Looper: run it on the helper's main looper.
        var err: Throwable? = null
        val done = onMain(5000) { try { ShellEnv.displayManager } catch (e: Throwable) { err = e } }
        if (!done || err != null) {
            val c = err?.let { (it as? java.lang.reflect.InvocationTargetException)?.targetException ?: it }
            val why = if (c == null) "timeout (5 s)" else "${c.javaClass.simpleName} ${c.message}"
            HelperMain.log("system context failed: $why")
            text("ERR display: system context: $why")
            return false
        }
        if (mirror) return createMirror()
        HelperMain.log("display: creating")
        // No PRESENTATION flag: Android shows its lock screen (clock) on every presentation display while
        // the phone is locked, which covered the launcher on the car screen.
        val base = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH or ROTATES_WITH_CONTENT or DESTROY_CONTENT_ON_REMOVAL
        val unlocked = TRUSTED or OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED or TOUCH_FEEDBACK_DISABLED
        val focus = OWN_FOCUS or DEVICE_DISPLAY_GROUP
        val d = if (deco) SHOULD_SHOW_SYSTEM_DECORATIONS else 0
        // Strongest first; older or stricter phones refuse some flags.
        val tries = listOf(
            "unlocked+focus" + (if (deco) "+home" else "") to (base or unlocked or focus or d),
            "unlocked" + (if (deco) "+home" else "") to (base or unlocked or d),
            "unlocked" to (base or unlocked),
            "basic" to base)
        val r = newReader(w, h)
        val errors = StringBuilder()
        for ((name, flags) in tries) {
            try {
                var made: VirtualDisplay? = null
                var fail: Throwable? = null
                if (!onMain(5000) {
                        try { made = ShellEnv.displayManager.createVirtualDisplay("TeslaDroid car", w, h, dpi, r.surface, flags) }
                        catch (e: Throwable) { fail = e }
                    }) throw IllegalStateException("timeout")
                fail?.let { throw it }
                val vd = made ?: throw IllegalStateException("null display")
                display = vd; reader = r; displayId = vd.display.displayId
                val ime = ShellEnv.imeLocal(displayId)
                HelperMain.log("display $displayId ($name), $ime")
                if (!mirror) Thread { lockShape() }.start()
                text("OK $displayId $name ${w}x$h@$dpi, $ime")
                return true
            } catch (t: Throwable) {
                errors.append(name).append(": ").append(t.javaClass.simpleName).append(' ').append(t.message).append("; ")
            }
        }
        r.close()
        text("ERR display: $errors")
        return false
    }

    /** Runs [block] on the main looper thread and waits up to [ms]; false on timeout. */
    private fun onMain(ms: Long, block: () -> Unit): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        Handler(android.os.Looper.getMainLooper()).post { try { block() } finally { latch.countDown() } }
        return latch.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun newReader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).also {
            it.setOnImageAvailableListener({ schedulePull() }, handler)
        }

    /** At most one frame per MIN_FRAME_MS; the newest image wins, older ones are dropped. */
    private fun schedulePull() {
        if (pullPosted) return
        pullPosted = true
        val wait = (lastFrameAt + MIN_FRAME_MS - SystemClock.uptimeMillis()).coerceAtLeast(0)
        handler.postDelayed({ pullPosted = false; pull() }, wait)
    }

    private fun pull() {
        val r = reader ?: return
        val img = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        val iw: Int; val ih: Int
        try {
            iw = img.width; ih = img.height
            val plane = img.planes[0]
            val row = iw * 4
            if (pixels.size != row * ih) pixels = ByteArray(row * ih)
            val buf = plane.buffer
            if (plane.rowStride == row) { buf.rewind(); buf.get(pixels, 0, row * ih) }
            else for (y in 0 until ih) { buf.position(y * plane.rowStride); buf.get(pixels, y * row, row) }
        } finally { img.close() }
        lastFrameAt = SystemClock.uptimeMillis()
        try {
            synchronized(out) {
                out.writeInt(1); out.writeInt(iw); out.writeInt(ih); out.writeInt(pixels.size)
                out.write(pixels); out.flush()
            }
        } catch (_: Exception) { close() }
    }

    private fun text(s: String) {
        val b = s.toByteArray()
        try {
            synchronized(out) { out.writeInt(2); out.writeInt(b.size); out.writeInt(0); out.writeInt(0); out.write(b); out.flush() }
        } catch (_: Exception) { closed = true }
    }

    private fun command(p: List<String>) {
        when (p[0]) {
            "t" -> touch(p[1], p[2].toFloat(), p[3].toFloat())
            "mt" -> multi(p[1], p[2].toInt(), p[3].toFloat(), p[4].toFloat(), p[5].toFloat(), p[6].toFloat())
            "k" -> key(when (p[1]) {
                "back" -> KeyEvent.KEYCODE_BACK
                "home" -> KeyEvent.KEYCODE_HOME
                "recents" -> KeyEvent.KEYCODE_APP_SWITCH
                else -> return
            })
            "launch" -> launch(p[1])
            "size" -> resize(p[1].toInt(), p[2].toInt(), p[3].toInt())
            // keep on|off: the phone must not sleep while the car screen runs — Android stops drawing every
            // display, ours too, when the phone sleeps. A screen wake lock held by the shell user.
            "keep" -> { keepAwake(p[1] == "on"); text("power: keep awake ${p[1]}") }
            // watch on|off (MCU1 test, shape by app): report the app on top of the car screen and the
            // orientation it asks for ("top <pkg> <orientation>"); the app then resizes the screen. While on,
            // the car screen ignores orientation requests (no turning sideways; the app picks a 16:9 size).
            "watch" -> watch(p[1] == "on")
            "close" -> text("close: " + Tasks.close(p[1]))
            "media" -> if (p.getOrNull(1) == "resume") {
                if (playFlag.exists()) {
                    playFlag.delete()
                    sh("cmd", "media_session", "dispatch", "play")
                    text("media: resumed (was playing at the last stop)")
                } else text("media: nothing to resume")
            }
            // dim: the phone was locked with the power key — wake it (stays locked) at minimum brightness.
            // undim: unlocked by the user — brightness back. (Replaces switching the panel off, which made
            // touch fail and the screen flash on some phones.)
            "phone" -> when (p[1]) {
                "dim" -> { val w = Panel.wake(); dim(true); text("power: wake ${if (w) "ok" else "refused"}, dimmed") }
                "undim" -> { dim(false); text("power: brightness restored") }
                else -> { if (panelOff) { Panel.set(true); panelOff = false }; text("power: panel on") }
            }
        }
    }

    private fun touch(kind: String, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val action = when (kind) {
            "d" -> { downTime = now; MotionEvent.ACTION_DOWN }
            "m" -> MotionEvent.ACTION_MOVE
            "u" -> MotionEvent.ACTION_UP
            else -> return
        }
        if (kind == "d") soloId = 0
        val (px, py) = place(x, y)
        val ev = event(now, action, listOf(soloId to (px to py)))
        val ok = try { ShellEnv.inject(ev, inputDisplay) } catch (t: Throwable) { text("ERR inject: ${t.javaClass.simpleName}: ${t.message}"); false }
        ev.recycle()
        if (kind == "u") text("touch: " + (if (ok) "ok" else "refused"))
    }

    private var pinchMoves = 0; private var pinchStart = 0; private var pinchEnd = 0

    /** Pointer id of the finger left after a two-finger gesture (the next single touches carry it). */
    private var soloId = 0

    private fun place(x: Float, y: Float): Pair<Float, Float> =
        if (mirror) toPhone(x, y) else Pair(x.coerceIn(0f, w - 1f), y.coerceIn(0f, h - 1f))

    private fun event(now: Long, action: Int, ptrs: List<Pair<Int, Pair<Float, Float>>>): MotionEvent {
        val props = Array(ptrs.size) { i -> MotionEvent.PointerProperties().apply { id = ptrs[i].first; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(ptrs.size) { i -> MotionEvent.PointerCoords().apply { x = ptrs[i].second.first; y = ptrs[i].second.second; pressure = 1f; size = 1f } }
        return MotionEvent.obtain(downTime, now, action, ptrs.size, props, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0)
    }

    /** Two fingers: pd = second finger down, m = both move, pu = finger [idx] up (the other stays). */
    private fun multi(kind: String, idx: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        val now = SystemClock.uptimeMillis()
        val ptrs = listOf(0 to place(x0, y0), 1 to place(x1, y1))
        val shift = MotionEvent.ACTION_POINTER_INDEX_SHIFT
        val action = when (kind) {
            "pd" -> MotionEvent.ACTION_POINTER_DOWN or (1 shl shift)
            "m" -> MotionEvent.ACTION_MOVE
            "pu" -> MotionEvent.ACTION_POINTER_UP or (idx.coerceIn(0, 1) shl shift)
            else -> return
        }
        val ev = event(now, action, ptrs)
        val ok = try { ShellEnv.inject(ev, inputDisplay) } catch (t: Throwable) { text("ERR inject: ${t.javaClass.simpleName}: ${t.message}"); false }
        ev.recycle()
        val dist = Math.hypot((ptrs[0].second.first - ptrs[1].second.first).toDouble(), (ptrs[0].second.second - ptrs[1].second.second).toDouble()).toInt()
        when (kind) {
            "pd" -> { pinchMoves = 0; pinchStart = dist; text("multi pd: ${if (ok) "ok" else "refused"} · fingers ${dist} px apart") }
            "m" -> { pinchMoves++; pinchEnd = dist; if (!ok) text("multi m: refused") }
            "pu" -> text("multi pu: ${if (ok) "ok" else "refused"} · moves $pinchMoves · distance $pinchStart → $pinchEnd px · top ${Tasks.top(displayId) ?: "-"}")
        }
        if (kind == "pu") soloId = 1 - idx.coerceIn(0, 1)
    }

    /**
     * The car screen never turns: an app asking for landscape (YouTube) rotated the whole screen and its
     * picture lay sideways in the car (report 7.12). And the density the car page asks for is forced, so
     * ⚙ → Scale changes icons and text (a resized virtual display kept its first density).
     */
    private fun lockShape() {
        val id = displayId.toString()
        for (c in listOf(listOf("cmd", "window", "set-ignore-orientation-request", "-d", id, "true"),
                         listOf("cmd", "window", "user-rotation", "-d", id, "lock", "0"),
                         listOf("wm", "density", dpi.toString(), "-d", id))) {
            try { ProcessBuilder(c).redirectErrorStream(true).start().waitFor() } catch (_: Exception) {}
        }
    }

    private fun key(code: Int) {
        val now = SystemClock.uptimeMillis()
        var ok = true
        for (a in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val ev = KeyEvent(now, now, a, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            ok = (try { ShellEnv.inject(ev, inputDisplay) } catch (_: Throwable) { false }) && ok
        }
        text("key $code: ${if (ok) "ok" else "refused"} · top ${Tasks.top(displayId) ?: "-"}")
    }

    /** `am start` as the shell user may put any app on any display. Full screen (windowing mode 1): Android 16+
     *  treats a display with system decorations as a desktop and opened apps in small floating windows. */
    private fun launch(component: String) {
        if (!component.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+"))) { text("launch: bad name"); return }
        noPip(component.substringBefore('/'))
        // Already running (e.g. back to YouTube after Waze): bring its task back like the recents screen
        // does. A second `am start` of a running task asked to unlock the phone first.
        Tasks.lastError = null
        // Not for TeslaDroid itself: its task is the phone app, not the car home (● opened the app instead).
        if (!component.startsWith("com.xmaci.tesladroid/"))
            Tasks.resume(component.substringBefore('/'), displayId)?.let { text("launch: $it"); return }
        Tasks.lastError?.let { text("launch: $it") }
        // Car home (● ■): always a fresh task on this display. Its old task can sit on the phone's own screen
        // (left from an earlier car screen); am start then only "brought it to the front" there and nothing
        // changed in the car (report 12.12: ◀ ● ■ did nothing). NEW_TASK | CLEAR_TASK.
        val flags = if (component.endsWith(".CarHomeActivity")) "0x10008000" else "0x10000000"
        val pr = ProcessBuilder("/system/bin/am", "start", "--display", displayId.toString(),
            "-f", flags, "--windowingMode", "1", "-n", component).redirectErrorStream(true).start()
        val res = pr.inputStream.bufferedReader().readText().trim().lines().lastOrNull { it.isNotBlank() } ?: ""
        pr.waitFor()
        text("launch: ${res.take(200)}")
    }

    private fun resize(nw: Int, nh: Int, nd: Int) {
        if (nw < 160 || nh < 160 || nw > 2560 || nh > 2560) return
        handler.post {
            if (nw == w && nh == h && nd == dpi) return@post
            val old = reader
            val r = newReader(nw, nh)
            reader = r
            display?.resize(nw, nh, nd)
            display?.surface = r.surface
            old?.close()
            val densityChanged = nd != dpi
            w = nw; h = nh; dpi = nd
            if (!mirror && densityChanged) Thread { lockShape() }.start()
            text("size ${nw}x$nh@$nd")
        }
    }

    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var savedBrightness: Pair<String, String>? = null      // mode, level before dimming

    @Suppress("DEPRECATION")
    private fun keepAwake(on: Boolean) {
        try {
            if (on && wakeLock == null) {
                val pm = ShellEnv.context.getSystemService(android.os.PowerManager::class.java)
                wakeLock = pm.newWakeLock(android.os.PowerManager.SCREEN_DIM_WAKE_LOCK, "tesladroid:car").also { it.acquire() }
            } else if (!on) { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null }
        } catch (t: Throwable) { text("ERR keep awake: ${t.javaClass.simpleName} ${t.message}") }
    }

    private fun sh(vararg cmd: String): String = try {
        val pr = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        pr.inputStream.bufferedReader().readText().trim().also { pr.waitFor() }
    } catch (_: Exception) { "" }

    private fun dim(on: Boolean) {
        if (on) {
            if (savedBrightness == null) savedBrightness = Pair(
                sh("settings", "get", "system", "screen_brightness_mode"), sh("settings", "get", "system", "screen_brightness"))
            sh("settings", "put", "system", "screen_brightness_mode", "0")
            sh("settings", "put", "system", "screen_brightness", "1")
        } else savedBrightness?.let { (mode, level) ->
            if (level.toIntOrNull() != null) sh("settings", "put", "system", "screen_brightness", level)
            if (mode.toIntOrNull() != null) sh("settings", "put", "system", "screen_brightness_mode", mode)
            savedBrightness = null
        }
    }

    @Volatile private var watching = false

    /**
     * Picture-in-picture off for apps on the car screen while it runs (restored when it closes): YouTube
     * shrank into a PiP window when another app opened, and a display without system decorations has no
     * PiP, so Android moved it to the phone (report 19.11: YouTube on the phone, not on the car).
     */
    private val pipSaved = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun appops(vararg a: String): String = try {
        val pr = ProcessBuilder(listOf("appops") + a).redirectErrorStream(true).start()
        pr.inputStream.bufferedReader().readText().also { pr.waitFor() }
    } catch (_: Exception) { "" }

    private fun noPip(pkg: String) {
        if (pkg == "com.xmaci.tesladroid" || pipSaved.containsKey(pkg)) return
        val was = Regex("PICTURE_IN_PICTURE: (\\w+)").find(appops("get", pkg, "PICTURE_IN_PICTURE"))?.groupValues?.get(1) ?: "default"
        pipSaved[pkg] = was
        savePip()
        appops("set", pkg, "PICTURE_IN_PICTURE", "ignore")
        text("pip off: $pkg (was $was)")
    }

    private fun restorePip() {
        for ((pkg, mode) in pipSaved) appops("set", pkg, "PICTURE_IN_PICTURE", mode)
        pipSaved.clear()
        pipFile.delete()
    }

    // Kept on disk too: if the helper dies mid-session, the next session puts PiP back first.
    private val pipFile = java.io.File("/data/local/tmp/tesladroid-pip.txt")
    private val playFlag = java.io.File("/data/local/tmp/tesladroid-wasplaying")
    private fun savePip() = try { pipFile.writeText(pipSaved.entries.joinToString("\n") { "${it.key} ${it.value}" }) } catch (_: Exception) {}

    init {
        try {
            if (pipFile.exists()) {
                pipFile.readLines().forEach { l -> l.split(' ').takeIf { it.size == 2 }?.let { appops("set", it[0], "PICTURE_IN_PICTURE", it[1]) } }
                pipFile.delete()
            }
        } catch (_: Exception) {}
    }

    private fun watch(on: Boolean) {
        if (on == watching) return
        watching = on
        // Orientation requests stay ignored either way: the car screen must never turn (lockShape).
        if (!on) return
        Thread({
            var last = ""
            while (watching && !closed) {
                val pkg = Tasks.top(displayId)
                if (pkg != null) noPip(pkg)
                // Orientation only for apps that may go full screen (dumpsys costs a little): not ours, not Waze.
                val o = if (pkg == null || pkg == "com.xmaci.tesladroid" || pkg == "com.waze") "-" else Tasks.orientation(pkg)
                val line = "top ${pkg ?: "-"} $o"
                if (line != last) { last = line; text(line) }
                try { Thread.sleep(700) } catch (_: InterruptedException) { break }
            }
        }, "watch").apply { isDaemon = true }.start()
    }

    private fun close() {
        watching = false
        closed = true
        if (!released.compareAndSet(false, true)) return
        if (panelOff) { Panel.set(true); panelOff = false }   // never leave the phone with a dark panel
        dim(false)                                           // nor dimmed
        keepAwake(false)
        // The car screen is gone (Stop, app update, crash): pause music and video, like ⏸ on headphones —
        // YouTube kept playing into the car after TeslaDroid was reinstalled (report 12.12). Not for a mirror.
        if (!mirror && displayId >= 0) Thread {
            // Remember whether something was playing, so the next trip may press ▶ (TripPrefs.autoPlay).
            // "PlaybackState {state=3, …" (older) or "PlaybackState {state=PLAYING(3), …" (Android 13+)
            val playing = Regex("PlaybackState \\{state=(3|PLAYING)").containsMatchIn(sh("dumpsys", "media_session"))
            try { if (playing) playFlag.writeText("1") else playFlag.delete() } catch (_: Exception) {}
            val r = sh("cmd", "media_session", "dispatch", "pause")
            if (r.contains("rror") || r.contains("nknown")) sh("input", "keyevent", "127")    // KEYCODE_MEDIA_PAUSE
            HelperMain.log("car screen closed: media paused")
        }.start()
        Thread { restorePip() }.start()
        handler.post {
            try { display?.release() } catch (_: Throwable) {}
            display = null
            try { reader?.close() } catch (_: Throwable) {}
            reader = null
            thread.quitSafely()
        }
        try { sock.close() } catch (_: Exception) {}
    }
}
