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
        val now = SystemClock.uptimeMillis()
        val action = when (kind) { "d" -> { downTime = now; soloId = 0; MotionEvent.ACTION_DOWN }; "m" -> MotionEvent.ACTION_MOVE; "u" -> MotionEvent.ACTION_UP; else -> return }
        val ok = send(event(now, action, listOf(soloId to place(x, y))))
        if (kind != "m") text("touch $kind: ${if (ok) "ok" else "refused"}")
    }

    /** Two fingers: pd = second finger down, m = both move, pu = finger [idx] up (the other stays down). */
    private fun multi(kind: String, idx: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        val i = idx.coerceIn(0, 1)
        val shift = MotionEvent.ACTION_POINTER_INDEX_SHIFT
        val action = when (kind) {
            "pd" -> MotionEvent.ACTION_POINTER_DOWN or (1 shl shift)
            "m" -> MotionEvent.ACTION_MOVE
            "pu" -> MotionEvent.ACTION_POINTER_UP or (i shl shift)
            else -> return
        }
        val a = place(x0, y0); val b = place(x1, y1)
        var moved = 0
        // MCU1's browser gives the page where two fingers went down and where they came up, but no movement in
        // between (reports 13.12: «move events 0»). So the fingers are walked from their last position to where
        // they were lifted before the lift: Waze and maps then see the pinch (or two-finger turn).
        val last = pair
        if (kind == "pu" && last != null) {
            val d = maxOf(dist(last[0], last[1], a.first, a.second), dist(last[2], last[3], b.first, b.second))
            if (d > 6f) {
                // ~250 ms, eased: 8 steps in 0.1 s zoomed Waze only now and then (report 13.12 18:12).
                val steps = 16
                send(event(SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, listOf(0 to Pair(last[0], last[1]), 1 to Pair(last[2], last[3]))))
                Thread.sleep(16)
                for (s in 1..steps) {
                    val lin = s.toFloat() / steps
                    val f = lin * lin * (3 - 2 * lin)
                    val p0 = Pair(last[0] + (a.first - last[0]) * f, last[1] + (a.second - last[1]) * f)
                    val p1 = Pair(last[2] + (b.first - last[2]) * f, last[3] + (b.second - last[3]) * f)
                    send(event(SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, listOf(0 to p0, 1 to p1)))
                    moved++
                    Thread.sleep(16)
                }
            }
        }
        val ok = send(event(SystemClock.uptimeMillis(), action, listOf(0 to a, 1 to b)))
        pair = if (kind == "pu") null else floatArrayOf(a.first, a.second, b.first, b.second)
        if (kind != "m") text("multi $kind: ${if (ok) "ok" else "refused"}" + (if (moved > 0) " · walked $moved" else ""))
        if (kind == "pu") soloId = 1 - i
    }

    /** Last two-finger positions sent to the app (pd / m), for the walk before a lift. */
    private var pair: FloatArray? = null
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
