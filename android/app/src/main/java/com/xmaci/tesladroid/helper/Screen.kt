package com.xmaci.tesladroid.helper

import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.xmaci.tesladroid.core.Proto
import java.io.BufferedReader
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The car screen: one virtual display owned by the shell user, alive as long as the app keeps this socket open.
 * Trusted and always unlocked (flags as scrcpy --new-display), so apps on it run while the phone is locked.
 * Frames go to the app as raw RGBA, at most [fps] per second, only when the picture changed.
 */
class Screen(private val sock: Socket, private val input: BufferedReader,
             private var w: Int, private var h: Int, private var dpi: Int, @Volatile private var fps: Int) {

    private companion object {
        const val PUBLIC = 1
        const val OWN_CONTENT_ONLY = 1 shl 3
        const val SUPPORTS_TOUCH = 1 shl 6
        const val ROTATES_WITH_CONTENT = 1 shl 7
        const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        const val TRUSTED = 1 shl 10
        const val OWN_DISPLAY_GROUP = 1 shl 11
        const val ALWAYS_UNLOCKED = 1 shl 12
        const val TOUCH_FEEDBACK_DISABLED = 1 shl 13
        const val OWN_FOCUS = 1 shl 14
        const val DEVICE_DISPLAY_GROUP = 1 shl 15
        const val OWN_PKG = "com.xmaci.tesladroid"
    }

    private val out = DataOutputStream(sock.getOutputStream().buffered(256 * 1024))
    private val thread = HandlerThread("car-screen").apply { start() }
    private val handler = Handler(thread.looper)
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    @Volatile private var displayId = -1
    private var pixels = ByteArray(0)
    private var lastFrameAt = 0L
    private var pullPosted = false
    private var downTime = 0L
    private var soloId = 0
    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    fun run() {
        try {
            if (!create()) return
            watch()
            while (!closed.get()) {
                val line = input.readLine() ?: break
                val p = line.trim().split(' ')
                try { command(p) } catch (t: Throwable) { text("err ${p[0]}: ${Shell.why(t)}") }
            }
        } catch (_: Exception) {
        } finally { close() }
    }

    private fun create(): Boolean {
        var err: Throwable? = null
        if (!Shell.onMain(5000) { try { Shell.displayManager } catch (t: Throwable) { err = t } } || err != null) {
            text("err display: system context ${err?.let { Shell.why(it) } ?: "timeout"}"); return false
        }
        val base = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH or ROTATES_WITH_CONTENT or DESTROY_CONTENT_ON_REMOVAL
        val unlocked = TRUSTED or OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED or TOUCH_FEEDBACK_DISABLED
        // Strongest first; some phones refuse some flags. No PRESENTATION (lock-screen clock covered the car
        // screen), no system decorations (Android 16 made it a desktop with floating windows).
        val tries = listOf("unlocked+focus" to (base or unlocked or OWN_FOCUS or DEVICE_DISPLAY_GROUP), "unlocked" to (base or unlocked), "basic" to base)
        val r = newReader(w, h)
        val errors = StringBuilder()
        for ((name, flags) in tries) {
            var made: VirtualDisplay? = null
            var fail: Throwable? = null
            val done = Shell.onMain(5000) {
                try { made = Shell.displayManager.createVirtualDisplay("TeslaDroid car", w, h, dpi, r.surface, flags) } catch (t: Throwable) { fail = t }
            }
            val vd = made
            if (done && vd != null) {
                display = vd; reader = r; displayId = vd.display.displayId
                val ime = Shell.imeLocal(displayId)
                lockShape()
                val awake = Phone.keepAwake(true)
                HelperMain.log("screen $displayId ($name) ${w}x$h@$dpi · $ime · $awake")
                text("ok $displayId $name ${w}x$h@$dpi · $ime")
                return true
            }
            errors.append(name).append(": ").append(fail?.let { Shell.why(it) } ?: "timeout").append("; ")
        }
        r.close()
        text("err display: $errors")
        return false
    }

    /**
     * The car screen never turns (YouTube asking for landscape laid the picture sideways) and keeps the density
     * the car page asks for (a resized virtual display keeps its first density otherwise).
     */
    private fun lockShape() {
        val id = displayId.toString()
        Sh.run("cmd", "window", "set-ignore-orientation-request", "-d", id, "true")
        Sh.run("cmd", "window", "user-rotation", "-d", id, "lock", "0")
        Sh.run("wm", "density", dpi.toString(), "-d", id)
    }

    private fun newReader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).also { it.setOnImageAvailableListener({ schedulePull() }, handler) }

    /** At most [fps] frames a second; the newest image wins. */
    private fun schedulePull() {
        if (pullPosted) return
        pullPosted = true
        val gap = 1000L / fps.coerceIn(1, 60)
        val wait = (lastFrameAt + gap - SystemClock.uptimeMillis()).coerceAtLeast(0)
        handler.postDelayed({ pullPosted = false; pull() }, wait)
    }

    private fun pull() {
        val img = try { reader?.acquireLatestImage() } catch (_: Throwable) { null } ?: return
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
                out.writeInt(Proto.TYPE_FRAME); out.writeInt(iw); out.writeInt(ih); out.writeInt(pixels.size)
                out.write(pixels); out.flush()
            }
        } catch (_: Exception) { closed.set(true); try { sock.close() } catch (_: Exception) {} }
    }

    private fun text(s: String) {
        val b = s.toByteArray()
        try { synchronized(out) { out.writeInt(Proto.TYPE_TEXT); out.writeInt(b.size); out.writeInt(0); out.writeInt(0); out.write(b); out.flush() } }
        catch (_: Exception) { closed.set(true) }
    }

    private fun command(p: List<String>) {
        when (p[0]) {
            Proto.Scr.TOUCH -> touch(p[1], p[2].toFloat(), p[3].toFloat())
            Proto.Scr.MULTI -> multi(p[1], p[2].toInt(), p[3].toFloat(), p[4].toFloat(), p[5].toFloat(), p[6].toFloat())
            Proto.Scr.KEY -> {
                val code = when (p[1]) { "back" -> KeyEvent.KEYCODE_BACK; "home" -> KeyEvent.KEYCODE_HOME; "recents" -> KeyEvent.KEYCODE_APP_SWITCH; else -> return }
                text("key ${p[1]}: ${if (Shell.key(code, displayId)) "ok" else "refused"}")
            }
            Proto.Scr.LAUNCH -> launch(p[1])
            Proto.Scr.SIZE -> resize(p[1].toInt(), p[2].toInt(), p[3].toInt())
            Proto.Scr.FPS -> { fps = p[1].toInt().coerceIn(1, 60) }
            Proto.Scr.DIM -> text(if (p[1] == "on") Phone.dim() else "phone: ${Phone.undim() ?: "nothing"} back")
            Proto.Scr.ZOOM -> zoom(p.getOrNull(1) == "in")
            Proto.Scr.CLOSE -> if (p[1].matches(Regex("[A-Za-z0-9_.]+")) && p[1] != OWN_PKG) text(Tasks.close(p[1]))
        }
    }

    private fun place(x: Float, y: Float) = Pair(x.coerceIn(0f, w - 1f), y.coerceIn(0f, h - 1f))

    private fun event(now: Long, action: Int, ptrs: List<Pair<Int, Pair<Float, Float>>>): MotionEvent {
        val props = Array(ptrs.size) { i -> MotionEvent.PointerProperties().apply { id = ptrs[i].first; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(ptrs.size) { i -> MotionEvent.PointerCoords().apply { x = ptrs[i].second.first; y = ptrs[i].second.second; pressure = 1f; size = 1f } }
        return MotionEvent.obtain(downTime, now, action, ptrs.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }

    private fun send(ev: MotionEvent): Boolean { val ok = Shell.inject(ev, displayId); ev.recycle(); return ok }

    private fun touch(kind: String, x: Float, y: Float) {
        // The finger left over from a replayed pinch: it was already lifted in the replay.
        if (swallow) { if (kind == "u") swallow = false; if (kind != "d") return }
        val now = SystemClock.uptimeMillis()
        val action = when (kind) { "d" -> { downTime = now; soloId = 0; swallow = false; MotionEvent.ACTION_DOWN }; "m" -> MotionEvent.ACTION_MOVE; "u" -> MotionEvent.ACTION_UP; else -> return }
        val pt = place(x, y); solo = pt
        val ok = send(event(now, action, listOf(soloId to pt)))
        if (kind != "m") text("touch $kind: ${if (ok) "ok" else "refused"}")
    }

    /**
     * Two fingers. MCU1's browser gives where the fingers went down and where they came up, never the movement in
     * between (reports 13–17.12: «move events 0»). Passing that on as it came — both fingers resting ~0.5 s, then
     * walked after the lift — Waze did not zoom (report 17.12 23:58, 6 of 6). So the pinch is replayed whole at the
     * lift, the way the dock's ＋/－ do it: the first finger's touch is cancelled when the second lands (no tap, no
     * long press in the app), and on the lift a normal two-finger gesture runs from the touch-down points to the
     * lift points in ~200 ms. When the browser does send moves (MCU2/3), they are passed on live as before.
     */
    private fun multi(kind: String, idx: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        val i = idx.coerceIn(0, 1)
        val a = place(x0, y0); val b = place(x1, y1)
        when (kind) {
            "pd" -> {
                pinchFrom = floatArrayOf(a.first, a.second, b.first, b.second); live = false
                solo?.let { send(event(SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, listOf(soloId to it))) }
                text("multi pd: held for the replay")
            }
            "m" -> {
                val from = pinchFrom ?: return
                if (!live) {          // real moves: start a live gesture from the touch-down points
                    live = true; val t = SystemClock.uptimeMillis(); downTime = t
                    send(event(t, MotionEvent.ACTION_DOWN, listOf(0 to Pair(from[0], from[1]))))
                    send(event(t, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), listOf(0 to Pair(from[0], from[1]), 1 to Pair(from[2], from[3]))))
                }
                send(event(SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, listOf(0 to a, 1 to b)))
            }
            "pu" -> {
                val from = pinchFrom ?: return
                pinchFrom = null
                val up = MotionEvent.ACTION_POINTER_UP or (i shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                var ok = true
                if (live) {
                    ok = send(event(SystemClock.uptimeMillis(), up, listOf(0 to a, 1 to b)))
                    soloId = 1 - i; text("multi pu: ${if (ok) "ok" else "refused"} · live")
                    return
                }
                // Replay: down, second finger down, eased moves to the lift points, both up.
                var t = SystemClock.uptimeMillis(); downTime = t
                ok = send(event(t, MotionEvent.ACTION_DOWN, listOf(0 to Pair(from[0], from[1])))) && ok
                Thread.sleep(12); t = SystemClock.uptimeMillis()
                ok = send(event(t, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), listOf(0 to Pair(from[0], from[1]), 1 to Pair(from[2], from[3])))) && ok
                val steps = 12
                for (s in 1..steps) {
                    Thread.sleep(16); t = SystemClock.uptimeMillis()
                    val lin = s.toFloat() / steps; val f = lin * lin * (3 - 2 * lin)
                    val p0 = Pair(from[0] + (a.first - from[0]) * f, from[1] + (a.second - from[1]) * f)
                    val p1 = Pair(from[2] + (b.first - from[2]) * f, from[3] + (b.second - from[3]) * f)
                    ok = send(event(t, MotionEvent.ACTION_MOVE, listOf(0 to p0, 1 to p1))) && ok
                }
                Thread.sleep(16); t = SystemClock.uptimeMillis()
                ok = send(event(t, up, listOf(0 to a, 1 to b))) && ok
                Thread.sleep(12); t = SystemClock.uptimeMillis()
                val rest = if (i == 0) b else a
                ok = send(event(t, MotionEvent.ACTION_UP, listOf((1 - i) to rest))) && ok
                swallow = true; soloId = 0
                val span0 = dist(from[0], from[1], from[2], from[3]); val span1 = dist(a.first, a.second, b.first, b.second)
                text("multi pu: ${if (ok) "ok" else "refused"} · replayed pinch ${span0.toInt()}→${span1.toInt()} px")
            }
        }
    }

    /** Where the two fingers went down (pd), for the replay at the lift. */
    private var pinchFrom: FloatArray? = null
    /** The browser sent real two-finger moves: the gesture is passed on live. */
    private var live = false
    /** The single finger's last point (to cancel its touch when a second finger lands). */
    private var solo: Pair<Float, Float>? = null
    /** After a replay the page still lifts its last finger: that «u» (and moves before it) are not passed on. */
    private var swallow = false
    private fun dist(x0: Float, y0: Float, x1: Float, y1: Float) = Math.hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()

    /**
     * A complete two-finger pinch in the middle of the car screen: MCU1's browser gives the page both fingers
     * down but no movement of two fingers (report 13.12: «moves sent 0»), so the dock's zoom buttons ask for it.
     */
    private fun zoom(zoomIn: Boolean) {
        val cx = w / 2f; val cy = h / 2f
        val near = minOf(w, h) * 0.08f; val far = minOf(w, h) * 0.32f
        fun pts(d: Float) = listOf(0 to place(cx - d, cy - d), 1 to place(cx + d, cy + d))
        val steps = 10
        val start = if (zoomIn) near else far; val end = if (zoomIn) far else near
        var t = SystemClock.uptimeMillis(); downTime = t
        var ok = send(event(t, MotionEvent.ACTION_DOWN, listOf(0 to place(cx - start, cy - start))))
        Thread.sleep(16); t = SystemClock.uptimeMillis()
        ok = send(event(t, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pts(start))) && ok
        for (i in 1..steps) {
            Thread.sleep(16); t = SystemClock.uptimeMillis()
            ok = send(event(t, MotionEvent.ACTION_MOVE, pts(start + (end - start) * i / steps))) && ok
        }
        Thread.sleep(16); t = SystemClock.uptimeMillis()
        ok = send(event(t, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pts(end))) && ok
        Thread.sleep(16); t = SystemClock.uptimeMillis()
        ok = send(event(t, MotionEvent.ACTION_UP, listOf(0 to place(cx - end, cy - end)))) && ok
        soloId = 0
        text("zoom ${if (zoomIn) "in" else "out"}: ${if (ok) "ok" else "refused"}")
    }

    /**
     * Opens an app on the car screen. A running app's task is brought over like the recents screen does (a
     * second `am start` of a running task asked to unlock the phone); otherwise `am start` as the shell user,
     * full screen.
     */
    private fun launch(component: String) {
        if (!component.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+"))) { text("launch: bad name"); return }
        val pkg = component.substringBefore('/')
        // TeslaDroid's own car home: always a fresh task on THIS display (NEW_TASK | CLEAR_TASK). Its old task can
        // sit on the phone's own screen, and bringing a task back would open the phone app instead (1.x lesson).
        val own = pkg == OWN_PKG
        if (!own) {
            noPip(pkg)
            Tasks.resume(pkg, displayId)?.let { text("launch: $it"); return }
        }
        val res = Sh.run("am", "start", "--display", displayId.toString(), "-f", if (own) "0x10008000" else "0x10000000", "--windowingMode", "1", "-n", component)
        text("launch: " + (res.lines().lastOrNull { it.isNotBlank() } ?: "").take(200))
    }

    /**
     * Picture-in-picture off for apps on the car screen while it runs: a display without system decorations has
     * no PiP, and Android moved YouTube to the phone. The old mode goes into the journal first.
     */
    private fun noPip(pkg: String) {
        if (pkg == OWN_PKG || Journal.has("pip:$pkg")) return
        val was = Regex("PICTURE_IN_PICTURE: (\\w+)").find(Sh.run("appops", "get", pkg, "PICTURE_IN_PICTURE"))?.groupValues?.get(1) ?: "default"
        Journal.keep("pip:$pkg", was)
        Sh.run("appops", "set", pkg, "PICTURE_IN_PICTURE", "ignore")
    }

    private fun resize(nw: Int, nh: Int, nd: Int) {
        if (nw < 160 || nh < 160 || nw > 2560 || nh > 2560 || nd < 60 || nd > 640) return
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
            if (densityChanged) Thread { lockShape() }.start()
            text("size ${nw}x$nh@$nd")
        }
    }

    /** Reports the app on top of the car screen whenever it changes ("top -" = nothing open). */
    private fun watch() {
        Thread({
            var last = ""
            while (!closed.get()) {
                val pkg = Tasks.top(displayId)
                if (pkg != null) noPip(pkg)
                // Orientation only for apps that may go full screen (dumpsys costs a little): not ours, not Waze.
                val o = if (pkg == null || pkg == OWN_PKG || pkg == "com.waze") "-" else Tasks.orientation(pkg)
                val line = "top ${pkg ?: "-"} $o"
                if (line != last) { last = line; text(line) }
                try { Thread.sleep(700) } catch (_: InterruptedException) { break }
            }
        }, "watch").apply { isDaemon = true }.start()
    }

    private fun close() {
        closed.set(true)
        if (!released.compareAndSet(false, true)) return
        Phone.keepAwake(false)
        Phone.undim()
        // The car screen is gone (Stop, update, crash): pause music and video like ⏸ on headphones.
        if (displayId >= 0) Thread {
            val r = Sh.run("cmd", "media_session", "dispatch", "pause")
            if (r.contains("rror") || r.contains("nknown")) Sh.run("input", "keyevent", "127")
            Journal.restorePip()
            HelperMain.log("screen $displayId closed: media paused, picture-in-picture back")
        }.start()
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
