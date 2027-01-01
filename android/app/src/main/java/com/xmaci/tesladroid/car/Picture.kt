package com.xmaci.tesladroid.car

import android.graphics.Bitmap
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/** The newest car-screen frame from the helper. */
class FrameHub {
    private val lock = Object()
    private var frame: Bitmap? = null
    @Volatile var seq = 0L
        private set
    @Volatile var w = 0
        private set
    @Volatile var h = 0
        private set

    /** Raw RGBA from the helper (valid only during the call). */
    fun put(px: ByteArray, fw: Int, fh: Int) {
        synchronized(lock) {
            var b = frame
            if (b == null || b.width != fw || b.height != fh) { b?.recycle(); b = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888); frame = b }
            b!!.copyPixelsFromBuffer(ByteBuffer.wrap(px, 0, fw * fh * 4))
            w = fw; h = fh; seq++
            lock.notifyAll()
        }
    }

    /** A copy of the frame if it is newer than [after] (or [force]); waits up to [waitMs]. */
    fun take(after: Long, force: Boolean, waitMs: Long): Pair<Bitmap, Long>? = synchronized(lock) {
        if (frame == null || (seq == after && !force)) lock.wait(waitMs)
        val b = frame ?: return null
        if (seq == after && !force) return null
        Pair(b.copy(Bitmap.Config.ARGB_8888, false), seq)
    }

    fun clear() = synchronized(lock) { frame?.recycle(); frame = null; w = 0; h = 0; lock.notifyAll() }
}

/**
 * GET /mjpeg: the car screen as a multipart/x-mixed-replace stream of JPEGs for an <img> — the browser
 * decodes and paints it natively, no JavaScript per frame (MCU1's single JS thread is its bottleneck).
 * Pacing: at most [maxFps]; on MCU1 the page reports how late its timers fire and the rate follows ([load]).
 * A small send buffer makes write() block while the car is behind, so frames never pile up.
 */
class Mjpeg(private val hub: FrameHub, maxFps: Int, @Volatile var quality: Int, @Volatile var paced: Boolean) {
    private val gen = AtomicInteger(0)
    private var current: Socket? = null
    private val pacer = com.xmaci.tesladroid.core.Pacer(maxFps)
    var maxFps: Int
        get() = pacer.maxFps
        set(v) { pacer.maxFps = v }
    @Volatile private var lastLoadAt = 0L
    /** Fingerprint of the last picture sent, at most one a second; and MB sent on the running stream. */
    @Volatile private var sig = ""
    @Volatile private var streamBytes = 0L

    // stats, read and reset by [stats]
    @Volatile private var frames = 0
    @Volatile private var bytes = 0L
    @Volatile private var encMs = 0L
    @Volatile private var blockedMs = 0L
    private val streamCount = AtomicInteger(0)
    val streams get() = streamCount.get()
    /** Streams ended because the picture size changed (the page reopens them). */
    @Volatile var sizeChanges = 0
        private set

    fun fps(): Int = if (paced) pacer.fps() else maxFps

    /** The page's timer lag in ms (MCU1): see [com.xmaci.tesladroid.core.Pacer]. */
    fun load(lagMs: Int) {
        if (!paced) return
        lastLoadAt = SystemClock.uptimeMillis()
        lastLag = lagMs
        pacer.load(lagMs)
    }

    @Volatile private var statsAt = SystemClock.uptimeMillis()
    @Volatile var lastLag = 0
        private set

    /** Since the last call: frames per second (not per call), KB/frame, encode and blocked ms/frame, cap, page lag. */
    fun stats(): String {
        val now = SystemClock.uptimeMillis()
        val secs = ((now - statsAt) / 1000.0).coerceAtLeast(0.5)
        statsAt = now
        val n = frames.coerceAtLeast(1)
        val fps = Math.round(frames / secs * 10) / 10.0
        val s = "\"fps\":$fps,\"lag\":$lastLag,\"own\":${pacer.own.toInt()},\"kb\":${bytes / n / 1024},\"enc\":${encMs / n},\"block\":${blockedMs / n},\"cap\":${fps()},\"q\":$quality,\"streams\":$streams,\"mb\":${streamBytes / 1_000_000},\"sig\":\"$sig\""
        frames = 0; bytes = 0; encMs = 0; blockedMs = 0
        return s
    }

    /** When the write in progress began; 0 = not writing. */
    @Volatile private var writingSince = 0L
    /** How long the car has not taken a picture that is being sent, ms. */
    fun stuckMs(): Long { val w = writingSince; return if (w == 0L) 0L else SystemClock.uptimeMillis() - w }

    /** The session ended: end the stream now, also one stuck in a write to a car that is gone. */
    fun end() { synchronized(this) { gen.incrementAndGet(); try { current?.close() } catch (_: Exception) {}; current = null; writingSince = 0L } }

    fun serve(sock: Socket, out: OutputStream, running: () -> Boolean) {
        // The newest stream wins; older ones end. Number and socket change together: with two streams opening at once
        // the older one could close the newer one's socket and the car kept a dead picture.
        val my: Int
        // An older stream stuck in a write to a car that is gone never sees the new generation (report 18.12: two
        // streams for minutes after the car came back): close its socket so the write fails now.
        synchronized(this) { my = gen.incrementAndGet(); current?.let { if (it !== sock) try { it.close() } catch (_: Exception) {} }; current = sock; writingSince = 0L }
        streamCount.incrementAndGet()
        lastLoadAt = SystemClock.uptimeMillis()
        try {
            sock.tcpNoDelay = true
            sock.sendBufferSize = 32 * 1024
            sock.soTimeout = 0
            // The boundary goes AFTER each frame: browsers show a part only once they see the next boundary.
            out.write("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=tdframe\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n--tdframe\r\n".toByteArray())
            out.flush()
            val buf = ByteArrayOutputStream(256 * 1024)
            var last = -1L
            var lastWrite = 0L
            var sigAt = 0L
            streamBytes = 0L; sig = ""
            var sentW = 0; var sentH = 0
            while (running() && gen.get() == my && !sock.isClosed) {
                // A still screen: resend every 2 s, keeps the stream (and the car's Wi‑Fi) alive.
                val stale = SystemClock.uptimeMillis() - lastWrite > 2000
                val (bmp, s) = hub.take(last, stale && last >= 0, 100) ?: continue
                last = s
                // A new picture size: end this stream; the page opens a new one. MCU1's <img> broke (black box,
                // then the whole browser hung, report 13.12) when one stream changed size in the middle.
                if (sentW > 0 && (bmp.width != sentW || bmp.height != sentH)) { bmp.recycle(); sizeChanges++; break }
                sentW = bmp.width; sentH = bmp.height
                val t0 = SystemClock.uptimeMillis()
                buf.reset()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, buf)
                val now = SystemClock.uptimeMillis()
                val fp = if (now - sigAt >= 1000) { sigAt = now; com.xmaci.tesladroid.core.PictureSig.of(bmp.width, bmp.height) { x, y -> bmp.getPixel(x, y) } } else null
                bmp.recycle()
                val t1 = SystemClock.uptimeMillis()
                if (gen.get() == my) writingSince = t1
                out.write("Content-Type: image/jpeg\r\nContent-Length: ${buf.size()}\r\n\r\n".toByteArray())
                buf.writeTo(out)
                out.write("\r\n--tdframe\r\n".toByteArray())
                out.flush()                                   // blocks while the car is behind
                if (gen.get() == my) writingSince = 0L
                lastWrite = SystemClock.uptimeMillis()
                if (fp != null) sig = fp
                streamBytes += buf.size()
                frames++; bytes += buf.size(); encMs += t1 - t0; blockedMs += lastWrite - t1
                // MCU1: no load report for 2.5 s = its page is frozen; slow down without waiting.
                if (paced && lastWrite - lastLoadAt > 2500) { pacer.silent(); lastLoadAt = lastWrite }
                val gap = 1000L / fps()
                val left = gap - (SystemClock.uptimeMillis() - t0)
                if (left > 0) Thread.sleep(left)
            }
        } catch (_: Exception) {
        } finally {
            streamCount.decrementAndGet()
            synchronized(this) { if (current === sock) current = null }
            try { sock.close() } catch (_: Exception) {}
        }
    }
}
