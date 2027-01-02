package com.xmaci.tesladroid.session

import android.content.Context
import com.xmaci.tesladroid.adb.HelperClient
import com.xmaci.tesladroid.core.Proto
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * App side of the car screen: asks the helper for a virtual display, receives its frames, sends touches, keys
 * and launches. Closing the socket removes the display (the helper then pauses media and restores settings).
 */
class ScreenLink(private val ctx: Context, private val onFrame: (ByteArray, Int, Int) -> Unit,
                 private val onText: (String) -> Unit, private val onEnded: (String) -> Unit) {
    @Volatile var displayId = -1
        private set
    @Volatile var w = 0
        private set
    @Volatile var h = 0
        private set
    @Volatile private var sock: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var stopped = false
    private val writer = Executors.newSingleThreadExecutor()

    fun start(width: Int, height: Int, dpi: Int, fps: Int) {
        w = width; h = height
        thread(name = "screen-link", isDaemon = true) {
            var why = "closed"
            try {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", Proto.HELPER_PORT), 2000)
                s.tcpNoDelay = true
                s.receiveBufferSize = 4 * 1024 * 1024
                sock = s; out = s.getOutputStream()
                send("${HelperClient.token(ctx)} ${Proto.Cmd.SCREEN} $width $height $dpi $fps")
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 1 shl 20))
                var px = ByteArray(0)
                while (!stopped) {
                    val type = input.readInt(); val a = input.readInt(); val b = input.readInt(); val c = input.readInt()
                    when (type) {
                        Proto.TYPE_FRAME -> {
                            if (c <= 0 || c > 64 shl 20 || c != a * b * 4) throw IllegalStateException("bad frame $a×$b $c")
                            if (px.size != c) px = ByteArray(c)
                            input.readFully(px)
                            w = a; h = b
                            onFrame(px, a, b)
                        }
                        Proto.TYPE_TEXT -> {
                            val t = ByteArray(a).also { input.readFully(it) }.toString(Charsets.UTF_8)
                            if (t.startsWith("ok ")) displayId = t.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
                            if (t.startsWith("err display")) why = t
                            onText(t)
                        }
                        else -> throw IllegalStateException("unexpected answer $type (old helper?)")
                    }
                }
            } catch (e: Exception) {
                if (why == "closed") why = "${e.javaClass.simpleName}: ${e.message}"
            } finally {
                close()
                if (!stopped) onEnded(why)
            }
        }
    }

    private fun send(line: String) {
        val o = out ?: return
        try { writer.execute { try { o.write((line + "\n").toByteArray()); o.flush() } catch (_: Exception) {} } } catch (_: RejectedExecutionException) {}
    }

    private fun f(v: Float) = String.format(Locale.US, "%.1f", v)

    /** [x], [y] 0..1 of the picture. */
    fun touch(kind: String, x: Float, y: Float) = send("${Proto.Scr.TOUCH} $kind ${f(x * w)} ${f(y * h)}")
    fun multi(kind: String, idx: Int, x0: Float, y0: Float, x1: Float, y1: Float) =
        send("${Proto.Scr.MULTI} $kind $idx ${f(x0 * w)} ${f(y0 * h)} ${f(x1 * w)} ${f(y1 * h)}")
    fun key(name: String) = send("${Proto.Scr.KEY} $name")
    fun launch(component: String) = send("${Proto.Scr.LAUNCH} $component")
    fun resize(width: Int, height: Int, dpi: Int) = send("${Proto.Scr.SIZE} $width $height $dpi")
    fun fps(n: Double) = send(String.format(Locale.US, "%s %.1f", Proto.Scr.FPS, n))
    fun dim(on: Boolean) = send("${Proto.Scr.DIM} ${if (on) "on" else "off"}")
    fun zoom(zoomIn: Boolean) = send("${Proto.Scr.ZOOM} ${if (zoomIn) "in" else "out"}")
    fun closeApp(pkg: String) = send("${Proto.Scr.CLOSE} $pkg")

    fun stop() {
        stopped = true
        try { writer.submit { }.get(1500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        close()
        writer.shutdown()
    }

    private fun close() { try { sock?.close() } catch (_: Exception) {}; sock = null; out = null }
}
