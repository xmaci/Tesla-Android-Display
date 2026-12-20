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

    // Sample at most once a second, without exporting image data.
    @Volatile var motion = 0L
        private set
    @Volatile var dark = false
        private set
    private var sampleAt = -1000L
    private val grid = IntArray(64)

    /** Raw RGBA from the helper (valid only during the call). */
    fun put(px: ByteArray, fw: Int, fh: Int) {
        synchronized(lock) {
            var b = frame
            if (b == null || b.width != fw || b.height != fh) { b?.recycle(); b = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888); frame = b }
            b!!.copyPixelsFromBuffer(ByteBuffer.wrap(px, 0, fw * fh * 4))
            val tick = SystemClock.uptimeMillis()
            // Sample every incoming frame, including the last one before capture stalls.
            dark = grid.indices.all { i ->
                val k = 4 * ((((i / 8) * 2 + 1) * fh / 16) * fw + ((i % 8) * 2 + 1) * fw / 16)
                (px[k].toInt() and 255) < 12 && (px[k+1].toInt() and 255) < 12 && (px[k+2].toInt() and 255) < 12
            }
            if (tick - sampleAt >= 1000) {
                var changes = 0
                for (i in grid.indices) {
                    val offset = 4 * ((((i / 8) * 2 + 1) * fh / 16) * fw + ((i % 8) * 2 + 1) * fw / 16)
                    val brightness = (px[offset].toInt() and 255) + (px[offset+1].toInt() and 255) + (px[offset+2].toInt() and 255)
                    if (kotlin.math.abs(brightness - grid[i]) > 72) changes++
                    grid[i] = brightness
                }
                if (changes >= 6) motion++
                sampleAt = tick
            }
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

    fun clear() = synchronized(lock) { frame?.recycle(); frame = null; dark = false; w = 0; h = 0; lock.notifyAll() }
}

/**
 * GET /mjpeg: the car screen as a multipart/x-mixed-replace stream of JPEGs for an <img> — the browser
 * decodes and paints it natively, no JavaScript per frame (MCU1's single JS thread is its bottleneck).
 * Pacing: at most [maxFps]; on MCU1 the page reports how late its timers fire and the rate follows ([load]).
 * A small send buffer makes write() block while the car is behind, so frames never pile up.
 */
class Mjpeg(private val hub: FrameHub, @Volatile var maxFps: Int, @Volatile var quality: Int, @Volatile var paced: Boolean) {
    private val gen = AtomicInteger(0)
    private var current: Socket? = null
    @Volatile private var autoFps = 12.0      // MCU1 starts low and climbs while its page keeps up
    @Volatile private var lastLoadAt = 0L

    @Volatile private var lastFlush = 0L
    @Volatile private var qualityPenalty = 0
    private var smooth = 0
    private fun jpegQuality() = if (paced) (quality - qualityPenalty).coerceAtLeast(25) else quality

    // stats, read and reset by [stats]
    @Volatile private var frames = 0
    private var repeats = 0
    @Volatile private var bytes = 0L
    @Volatile private var encMs = 0L
    @Volatile private var blockedMs = 0L
    @Volatile var streams = 0
        private set
    /** Streams ended because the picture size changed (the page reopens them). */
    @Volatile var sizeChanges = 0
        private set

    fun fps(): Int = if (paced) autoFps.toInt().coerceIn(3, maxFps) else maxFps

    /** The page's timer lag in ms (MCU1): over 300 ms it is overloaded → fewer frames, under 200 → more. */
    @Synchronized fun load(lagMs: Int) {
        if (!paced) return
        lastLoadAt = SystemClock.uptimeMillis()
        lastLag = lagMs
        if (lagMs > 300) qualityPenalty = (qualityPenalty + 2).coerceAtMost(10)
        smooth = if (lagMs < 150) smooth + 1 else 0
        if (smooth >= 5) { qualityPenalty = (qualityPenalty - 1).coerceAtLeast(0); smooth = 0 }
        autoFps = when { lagMs > 600 -> autoFps * 0.6; lagMs > 300 -> autoFps * 0.85; lagMs < 200 -> autoFps + 1; else -> autoFps }.coerceIn(3.0, maxFps.toDouble())
    }

    @Volatile private var statsAt = SystemClock.uptimeMillis()
    @Volatile var lastLag = 0
        private set

    /** Since the last call: frames per second (not per call), KB/frame, encode and blocked ms/frame, cap, page lag. */
    @Synchronized fun stats(): String {
        val now = SystemClock.uptimeMillis()
        val secs = ((now - statsAt) / 1000.0).coerceAtLeast(0.5)
        statsAt = now
        val n = frames.coerceAtLeast(1)
        val fps = Math.round(frames / secs * 10) / 10.0
        val flushed = lastFlush
        val age = if (flushed == 0L) -1L else (now - flushed).coerceAtLeast(0L)
        val s = "\"fps\":$fps,\"repeats\":$repeats,\"lag\":$lastLag,\"kb\":${bytes / n / 1024},\"enc\":${encMs / n},\"block\":${blockedMs / n},\"cap\":${fps()},\"q\":${jpegQuality()},\"motion\":${hub.motion},\"frameAge\":$age,\"streams\":$streams"
        frames = 0; repeats = 0; bytes = 0; encMs = 0; blockedMs = 0
        return s
    }

    fun serve(sock: Socket, out: OutputStream, running: () -> Boolean) {
        // Publish socket and generation together. Never hold this monitor across I/O.
        val (my, previous) = synchronized(this) {
            val id = gen.incrementAndGet()
            val old = current
            current = sock
            streams++
            lastLoadAt = SystemClock.uptimeMillis()
            id to old
        }
        try {
            if (previous !== sock) try { previous?.close() } catch (_: Exception) {}
            if (gen.get() != my) return
            sock.tcpNoDelay = true
            sock.sendBufferSize = 32 * 1024
            sock.soTimeout = 0
            // The boundary goes AFTER each frame: browsers show a part only once they see the next boundary.
            out.write("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=tdframe\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n--tdframe\r\n".toByteArray())
            out.flush()
            val buf = ByteArrayOutputStream(256 * 1024)
            var last = -1L
            var lastWrite = 0L
            var sentW = 0; var sentH = 0
            while (running() && gen.get() == my && !sock.isClosed) {
                // A still screen: resend every 2 s, keeps the stream (and the car's Wi‑Fi) alive.
                val stale = SystemClock.uptimeMillis() - lastWrite > 2000
                val (bmp, s) = hub.take(last, stale && last >= 0, 100) ?: continue
                if (gen.get() != my) { bmp.recycle(); return }
                val repeated = s == last
                last = s
                // A new picture size: end this stream; the page opens a new one. MCU1's <img> broke (black box,
                // then the whole browser hung, report 13.12) when one stream changed size in the middle.
                if (sentW > 0 && (bmp.width != sentW || bmp.height != sentH)) { bmp.recycle(); synchronized(this) { if (gen.get() == my) sizeChanges++ }; break }
                sentW = bmp.width; sentH = bmp.height
                val t0 = SystemClock.uptimeMillis()
                buf.reset()
                try {
                    if (!bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality(), buf)) return
                } finally {
                    bmp.recycle()
                }
                if (gen.get() != my) return
                val t1 = SystemClock.uptimeMillis()
                out.write("Content-Type: image/jpeg\r\nContent-Length: ${buf.size()}\r\n\r\n".toByteArray())
                buf.writeTo(out)
                out.write("\r\n--tdframe\r\n".toByteArray())
                out.flush()                                   // blocks while the car is behind
                lastWrite = SystemClock.uptimeMillis()
                synchronized(this) {
                    if (gen.get() != my) return
                    lastFlush = lastWrite
                    if (repeated) repeats++
                    frames++; bytes += buf.size(); encMs += t1 - t0; blockedMs += lastWrite - t1
                    // MCU1: no load report for 2.5 s = its page is frozen; slow down without waiting.
                    if (paced && lastWrite - lastLoadAt > 2500) { autoFps = (autoFps * 0.7).coerceAtLeast(3.0); lastLoadAt = lastWrite }
                }
                val gap = 1000L / fps()
                val left = gap - (SystemClock.uptimeMillis() - t0)
                if (left > 0) Thread.sleep(left)
            }
        } catch (_: Exception) {
        } finally {
            synchronized(this) {
                if (current === sock) current = null
                streams--
            }
            try { sock.close() } catch (_: Exception) {}
        }
    }
}
