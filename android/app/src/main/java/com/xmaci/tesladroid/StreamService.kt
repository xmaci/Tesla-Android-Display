package com.xmaci.tesladroid

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * M1a: mirrors the phone screen to the car as JPEG frames.
 *
 * Flow control is the whole point (MCU1 decodes an 800x480 JPEG in ~76 ms):
 *  - at most WINDOW frames (default 2) are in flight; the next goes out only after an "ack"
 *  - the capture keeps only the newest screen; older ones are dropped, never queued
 * so delay stays at about one frame instead of growing (the 15 s seen with other apps).
 *
 * Protocol (WebSocket /ws)
 *   car -> phone  "cfg:<width>:<quality>:<window>:<partial 1|0|m>:<max fps, 0 = no cap, a = follow car load>:<crop rows, 0 = none>"
 *                 frame width, JPEG quality, frames in flight, sub-rects ok (m = MJPEG view), MJPEG rate
 *                 "load:<ms>"               car page lag (worst timer delay in the last second)
 *                 "prof:<json>"             5 s profile from the car page
 *                 "full"                    car lost its picture (resized canvas): send a complete frame
 *                 "ack:<seq>:<decodeMs>:<drawMs>:<waitMs>:<shown>"   frame handled (shown=0: skipped, newer one queued)
 *                 "t:<d|m|u>:<x>:<y>"       touch, x/y normalised 0..1
 *                 "k:<back|home|recents|notifications>"
 *                 "mode:<phone|car>"         mirror the phone, or a car-shaped screen of its own (helper needed)
 *                 "vp:<w>:<h>"               car browser area in CSS px (shape of the car screen)
 *                 "cs:<w>:<h>:<dpi>"         car screen size and density chosen on the car page
 *                 "launch:<pkg/cls>"         open an app on the car screen
 *   phone -> car  binary: 20-byte header (seq u32, frame w,h u16, encMs u16, q u16, rect x,y,w,h u16) + JPEG
 *                 of that rectangle only (partial update) or of the whole frame
 *                 "ti:<1|0|x>" touch injected / failed / no touch service
 *                 "s:{json}" stats once per second
 */
class StreamService : Service(), CarServer.Listener, CarDisplay.Listener {

    companion object {
        private const val TAG = "TeslaDroid"
        private const val CHANNEL = "stream"
        private const val NOTIF_ID = 1
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"
        const val EXTRA_USER_STOP = "user_stop"
        /** Stops by itself after this long without the Tesla. */
        const val AUTO_STOP_MS = 5 * 60_000L

        @Volatile var running = false
            private set
        @Volatile var status = "stopped"
            private set
        @Volatile var serverPort = 0
            private set
        @Volatile var carConnected = false
            private set
        @Volatile var statsLine = ""
            private set
        @Volatile var instanceServer: CarServer? = null
            private set
        @Volatile private var self: StreamService? = null
        const val CAR_HOME = "com.xmaci.tesladroid/com.xmaci.tesladroid.CarHomeActivity"

        /** From the car-screen home (CarHomeActivity): open [component] on the car screen. */
        // Called from CarHomeActivity on the main thread: sending to the car is network I/O, which Android
        // forbids there (NetworkOnMainThreadException crashed the whole app, stopping the stream).
        fun launchOnCar(component: String) {
            val svc = self ?: return
            Thread {
                svc.carLaunch = component; TripPrefs.setLastApp(svc, component); svc.shapeForLaunch(component); svc.car?.launch(component)
                CarApps.addRecent(svc, component); svc.panelChanged()
            }.start()
        }

        /** Car home, recent apps: close [component]'s app (long press, or "close all"). */
        fun closeOnCar(component: String) {
            val svc = self ?: return
            Thread {
                svc.car?.closeApp(component.substringBefore('/'))
                CarApps.removeRecent(svc, component); svc.panelChanged()
            }.start()
        }

        /** Car-screen home: long press pins/unpins an app on the car panel. */
        fun favouritesChanged() { val svc = self ?: return; Thread { svc.panelChanged() }.start() }
        /** Last 5 s profile from the car: one-line summary + where the JSON was saved. */
        @Volatile var lastProfile = ""
            private set
        /** Car-shaped screen: step-by-step state, "" when not in use. */
        @Volatile var carStatus = ""
            private set

        const val EXTRA_HELPER = "helper"

        /** Helper v9+ on Android 14+: stream without MediaProjection (no recording chip, no dialog). */
        fun canStreamWithHelper(helperLine: String?): Boolean =
            android.os.Build.VERSION.SDK_INT >= 34 &&
                (Regex("v=(\\d+)").find(helperLine ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: 0) >= 9

        /** The car's Bluetooth went away: stop everything in 2 minutes unless it comes back. */
        fun btGone(ctx: Context) { self?.let { s -> s.captureHandler.removeCallbacks(s.btStop); s.captureHandler.postDelayed(s.btStop, TripPrefs.btStopSec(ctx) * 1000L) } }
        fun cancelBtStop(ctx: Context) { self?.let { s -> s.captureHandler.removeCallbacks(s.btStop) } }

        fun startWithHelper(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, StreamService::class.java).putExtra(EXTRA_HELPER, true))
        }

        fun start(ctx: Context, code: Int, data: Intent) {
            ctx.startForegroundService(Intent(ctx, StreamService::class.java)
                .putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, StreamService::class.java).setAction(ACTION_STOP))
        }
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val captureThread = HandlerThread("capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)
    private var server: CarServer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var screenW = 1080
    private var screenH = 2400
    private var dpi = 420

    // Requested by the car
    @Volatile private var wantWidth = 432

    /** MJPEG frame cap (0 = none). Old WebKit may restart decoding on every new part and never paint
     *  if parts arrive faster than it can draw; a cap leaves it time to show each frame. */
    @Volatile private var maxFps = 20
    /** Auto pacing (maxFps < 0): the car reports how late its page timers fire ("load"); the MJPEG rate
     *  follows so the browser is never fed more frames than it can decode and paint. MCU1 measured: at
     *  432×960 × 13 fps its page froze for 1.3–1.5 s at a time. */
    @Volatile private var autoFps = 12.0
    @Volatile private var autoMax = 20.0
    @Volatile private var carLag = 0
    @Volatile private var lastLoadAt = 0L
    @Volatile private var lastSilentStep = 0L
    private fun effectiveFps(): Int = if (maxFps < 0) autoFps.toInt() else maxFps
    @Synchronized private fun onCarLoad(lag: Int) {
        carLag = lag; lastLoadAt = SystemClock.uptimeMillis()
        if (maxFps >= 0) return
        // MCU1's page lags ~100-200 ms even at 2 fps (measured), so only real overload counts:
        // 432x960 x 13 fps froze it 1.3-1.5 s, 320x710 x 13 fps stayed near 200 ms and felt smooth.
        autoFps = when {
            lag > 600 -> autoFps * 0.6
            lag > 300 -> autoFps * 0.85
            lag < 200 -> autoFps + 1
            else -> autoFps
        }.coerceIn(5.0, autoMax)
    }
    /** No load report for 2.5 s = the car page is frozen: slow down without waiting for it. */
    @Synchronized private fun checkCarSilent(now: Long) {
        if (maxFps >= 0 || !mjpegMode || lastLoadAt == 0L) return
        if (now - lastLoadAt > 2500 && now - lastSilentStep > 1000) { autoFps = (autoFps * 0.7).coerceAtLeast(5.0); lastSilentStep = now }
    }
    @Volatile private var quality = 50

    // Newest captured frame (guarded by lock)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object() as java.lang.Object
    private var frame: Bitmap? = null          // padded to the buffer's row stride
    private var frameW = 0
    private var frameH = 0
    private var captureSeq = 0L
    private var sentCaptureSeq = 0L

    // In-flight tracking
    @Volatile private var conn: CarServer.Conn? = null
    private val inFlight = LinkedHashMap<Long, Long>()   // seq -> send uptime ms, oldest first
    @Volatile private var window = 2
    private var sendSeq = 0L

    // Partial updates: what the car currently shows (pixels of everything sent so far)
    @Volatile private var partialOk = true          // car can draw sub-rectangles (not in 'img' mode)
    @Volatile private var mjpegMode = false         // car shows the /mjpeg stream: WebSocket sends no frames
    @Volatile private var mjpegGen = 0              // newest /mjpeg client wins
    @Volatile private var lastCfgAt = 0L            // when the car last sent its settings
    /** Rows the car can show without scaling (1:1 views), 0 = whole frame. In 1:1 the browser area is
     *  ~650 rows tall but the portrait frame 960: a third of every frame was decoded and never seen. */
    @Volatile private var cropReq = 0
    /** Fraction of the captured height actually sent (touch y is relative to what the car shows). */
    @Volatile private var sentFrac = 1f
    // Car-shaped screen (helper's virtual display) instead of the phone mirror
    @Volatile private var carMode = false
    @Volatile private var car: CarDisplay? = null
    @Volatile private var vpW = 0
    @Volatile private var vpH = 0
    @Volatile private var csW = 0
    @Volatile private var csH = 0
    @Volatile private var csDpi = 0
    @Volatile private var carLaunch = ""

    private fun sendH(fh: Int): Int = if (carMode) fh else if (cropReq in 64 until fh) (cropReq / 2) * 2 else fh
    private val mjOpen = java.util.concurrent.atomic.AtomicInteger(0)   // MJPEG streams being sent now
    @Volatile private var forceFull = true          // next frame must be complete (connect, resize, car request)
    private var shown: IntArray? = null             // car-side picture, frameW*frameH
    private var spare: IntArray? = null             // reused buffer for the next capture
    private var shownW = 0
    private var shownH = 0
    private var lastFullAt = 0L

    // Stats (reset each second)
    private var stFrames = 0
    private var stBytes = 0L
    private var stLatency = 0L
    private var stEnc = 0L
    private var stDecode = 0L
    private var stDraw = 0L
    private var stWait = 0L
    private var stCaptured = 0
    private var stArea = 0L          // sum of sent area in per-mille of the full frame
    private var stSent = 0
    private var stIdle = 0           // captures with no visible change (nothing sent)
    private var lastStats = 0L
    @Volatile private var touchOk = 0
    @Volatile private var touchFail = 0

    // Touch stroke being recorded
    private val stroke = ArrayList<Pair<Float, Float>>()
    private var strokeStart = 0L

    private var sender: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        self = this
        DiagLog.init(this)
        if (intent?.action == ACTION_STOP) {
            // Stop from the notification ends everything, like Stop in the app: car link, and the hotspot
            // if TeslaDroid switched it on. (The app's own Stop already took the hotspot: nothing twice.)
            val user = intent.getBooleanExtra(EXTRA_USER_STOP, false)
            if (user) {
                val ours = HotspotCtl.takeOurs(this)
                DiagLog.add("strm", "Stop in the notification · hotspot ours=$ours")
                // Hotspot first: closing the stream may take a moment and must not hold it up.
                if (ours) HotspotCtl.switch(this, false, true, backTo = null)   // no helper: that step fails fast
                CarVpnService.stop(this)
            }
            stopSelf()          // onDestroy closes everything, off the main thread
            return START_NOT_STICKY
        }
        if (intent?.getBooleanExtra(EXTRA_HELPER, false) == true) {
            // No screen capture at all: the helper makes the picture (no recording chip, no dialog).
            startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            if (running) return START_NOT_STICKY
            try { beginHelper() } catch (t: Throwable) {
                Log.e(TAG, "start failed", t); status = "error: ${t.message}"; shutdown(); stopSelf()
            }
            return START_NOT_STICKY
        }
        // Android 14+: the mediaProjection foreground service must be running first.
        startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val code = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (code != Activity.RESULT_OK || data == null || running) {
            if (!running) { status = "no screen-capture permission"; stopSelf() }
            return START_NOT_STICKY
        }
        try {
            begin(code, data)
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            status = "error: ${t.message}"
            shutdown(); stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin(code: Int, data: Intent) {
        DiagLog.add("strm", "start with screen capture")
        readScreenSize()
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: throw IllegalStateException("projection denied")
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // Android ends screen capture when the phone locks. The car screen does not need it.
                if (carMode) {
                    status = "streaming (car screen; phone mirror stopped by Android)"
                    captureHandler.post { try { display?.release() } catch (_: Throwable) {}; display = null }
                    projection = null
                    return
                }
                status = "screen capture stopped"
                shutdown(); stopSelf()
            }
        }, captureHandler)

        val (w, h) = frameSize(wantWidth)
        val r = newReader(w, h)
        reader = r
        display = mp.createVirtualDisplay("TeslaDroid", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, captureHandler)

        startCommon()
    }

    /** Started without MediaProjection: the phone mirror comes from the helper too. */
    private fun beginHelper() {
        DiagLog.add("strm", "start via helper (no screen capture)")
        readScreenSize()
        helperMode = true
        startCommon()
        startMirror()
    }

    private fun startCommon() {
        // Phone rotated (e.g. Waze in landscape): follow it, so a landscape screen fills the car's wide
        // browser area instead of being letterboxed into a portrait frame.
        getSystemService(DisplayManager::class.java).registerDisplayListener(rotationListener, captureHandler)

        server = CarServer({ name -> try { assets.open(name).use { it.readBytes() } } catch (_: java.io.IOException) { null } },
            this, { Log.i(TAG, it) },
            { local -> local == Config.ip(this) || local.startsWith("127.") || local == "::1" || local == "::ffff:127.0.0.1" }).also {
            instanceServer = it
            if (!it.start()) throw IllegalStateException("server: ${it.lastError}")
            serverPort = it.port
        }
        @Suppress("DEPRECATION")
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "tesladroid:stream")
            .also { it.acquire(6 * 60 * 60 * 1000L) }

        running = true
        status = "streaming"
        Thread({ DiagLog.add("help", Helper.keepAdbOn(this)); Helper.trip(this, true) }, "trip-on").start()
        captureHandler.removeCallbacks(autoStop); captureHandler.postDelayed(autoStop, noViewerMs())
        // Stop interrupts this thread while it waits: that is its normal end, not a crash (it used to
        // kill the whole app — and with it the hotspot switch-off — after every Stop).
        sender = Thread({ try { sendLoop() } catch (_: InterruptedException) {} }, "sender").apply { start() }
    }

    private val rotationListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY) return
            if (car?.mirror == true) {          // helper mirror: follow the phone's rotation
                val oldW = screenW; val oldH = screenH
                readScreenSize()
                if ((oldW > oldH) != (screenW > screenH)) { val (w, h) = frameSize(wantWidth); car?.resize(w, h, 160) }
                return
            }
            if (carMode) return
            val oldW = screenW; val oldH = screenH
            readScreenSize()
            if ((oldW > oldH) != (screenW > screenH)) {
                Log.i(TAG, "rotated: ${screenW}x$screenH")
                forceFull = true
                resize(wantWidth)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readScreenSize() {
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val p = Point()
        d.getRealSize(p)
        screenW = p.x; screenH = p.y
        dpi = resources.displayMetrics.densityDpi
    }

    private fun frameSize(width: Int): Pair<Int, Int> {
        val w = (width.coerceIn(240, screenW) / 2) * 2
        val h = ((w.toLong() * screenH / screenW).toInt() / 2) * 2
        return Pair(w, h)
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ onImage(it) }, captureHandler)
        return r
    }

    /** Car asked for a different width: resize the virtual display onto a new reader. */
    private fun resize(width: Int) {
        if (carMode) {
            car?.let { if (it.mirror) { val (w, h) = frameSize(width); it.resize(w, h, 160) } else { val (w, h, d) = screenSize(); it.resize(w, h, d) } }
            return
        }
        captureHandler.post {
            val (w, h) = frameSize(width)
            if (w == frameW && h == frameH) return@post
            val old = reader
            val r = newReader(w, h)
            reader = r
            display?.resize(w, h, dpi)
            display?.surface = r.surface
            old?.close()
            Log.i(TAG, "frame size ${w}x$h")
        }
    }

    private fun onImage(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        if (carMode) { img.close(); return }
        try {
            val plane = img.planes[0]
            val padW = plane.rowStride / plane.pixelStride
            synchronized(lock) {
                var b = frame
                if (b == null || b.width != padW || b.height != img.height) {
                    b = Bitmap.createBitmap(padW, img.height, Bitmap.Config.ARGB_8888)
                    frame = b
                }
                plane.buffer.rewind()
                b.copyPixelsFromBuffer(plane.buffer)
                frameW = img.width
                frameH = img.height
                captureSeq++
                stCaptured++
                lock.notifyAll()
            }
        } finally {
            img.close()
        }
    }

    // ---------- sender: up to `window` frames in flight, always the newest screen ----------

    private fun sendLoop() {
        val out = ByteArrayOutputStream(256 * 1024)
        while (running) {
            var crop: Bitmap? = null
            var seq = 0L
            var captured = 0L
            synchronized(lock) {
                val now = SystemClock.uptimeMillis()
                // Forget frames whose ack never came, so the window cannot jam. The car acks every frame it
                // receives (shown, skipped or failed), so this is only a safety net: it was 2 s, and MCU1
                // often needs longer in canvas views — the phone then sent more and the car's queue grew to
                // seconds (profile: queue p95 2.8 s).
                val it = inFlight.entries.iterator()
                while (it.hasNext()) if (now - it.next().value > 10000) it.remove()
                val c = conn
                if (mjpegMode || c == null || !c.open || inFlight.size >= window || captureSeq == sentCaptureSeq || frame == null) {
                    lock.wait(50)
                } else {
                    val ch = sendH(frameH)
                    crop = Bitmap.createBitmap(frame!!, 0, 0, frameW, ch)
                    sentFrac = ch.toFloat() / frameH
                    sentCaptureSeq = captureSeq
                    seq = ++sendSeq
                    captured = now
                    inFlight[seq] = now
                }
            }
            val full = crop ?: continue
            val fw = full.width; val fh = full.height
            val cur = spare?.takeIf { it.size == fw * fh } ?: IntArray(fw * fh)
            spare = null
            full.getPixels(cur, 0, fw, 0, 0, fw, fh)

            // What changed since the picture the car already has?
            val now = SystemClock.uptimeMillis()
            val prev = shown
            val needFull = forceFull || !partialOk || prev == null || shownW != fw || shownH != fh
            var rects: List<IntArray> = if (needFull) listOf(intArrayOf(0, 0, fw, fh))
                else FrameDiff.changedRects(cur, prev!!, fw, fh)
            if (rects.isEmpty()) {
                // Nothing visible changed: send nothing, free the slot.
                synchronized(lock) { inFlight.remove(seq); stIdle++ }
                spare = cur
                full.recycle()
                continue
            }
            // Large total change or a stale picture: send the whole frame (cleans JPEG seams too).
            val total = rects.sumOf { it[2].toLong() * it[3] }
            if (total > fw.toLong() * fh * 6 / 10 || now - lastFullAt > 6000) rects = listOf(intArrayOf(0, 0, fw, fh))
            if (rects.size == 1 && rects[0][2] == fw && rects[0][3] == fh) { lastFullAt = now; forceFull = false }
            spare = shown
            shown = cur; shownW = fw; shownH = fh

            // One message per rectangle (typing: keyboard strip + text line, not the screen between).
            // Quality field bit 15 = "more rectangles of this capture follow".
            var sentArea = 0L
            for ((i, r) in rects.withIndex()) {
                val (rx, ry, rw, rh) = r.toList()
                val mseq = if (i == 0) seq else synchronized(lock) { (++sendSeq).also { inFlight[it] = now } }
                val part = if (rw == fw && rh == fh) full else Bitmap.createBitmap(full, rx, ry, rw, rh)
                val t0 = SystemClock.uptimeMillis()
                out.reset()
                part.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val enc = (SystemClock.uptimeMillis() - t0).toInt()
                val jpeg = out.toByteArray()
                if (part !== full) part.recycle()
                val more = if (i < rects.size - 1) 0x8000 else 0
                // seq u32 · frame w,h u16 · enc ms u16 · quality|more u16 · rect x,y,w,h u16  (20 bytes)
                val header = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
                    .putInt(mseq.toInt()).putShort(fw.toShort()).putShort(fh.toShort())
                    .putShort(enc.coerceAtMost(65535).toShort()).putShort((quality or more).toShort())
                    .putShort(rx.toShort()).putShort(ry.toShort()).putShort(rw.toShort()).putShort(rh.toShort())
                    .array()
                val ok = conn?.sendBinary(header, jpeg) ?: false
                synchronized(lock) {
                    if (!ok) { inFlight.remove(mseq); forceFull = true } else inFlight[mseq] = SystemClock.uptimeMillis()
                    stBytes += jpeg.size
                    stEnc += enc
                }
                sentArea += rw.toLong() * rh
                if (!ok) break
                pipeSent++
            }
            full.recycle()
            val areaPm = (sentArea * 1000 / (fw.toLong() * fh)).toInt()
            synchronized(lock) {
                stSent++
                stArea += areaPm
            }
            maybeStats()
        }
    }

    @Synchronized private fun maybeStats() {
        val now = SystemClock.uptimeMillis()
        if (now - lastStats < 1000) return
        val c = conn ?: return
        val json: String
        synchronized(lock) {
            val secs = if (lastStats == 0L) 1.0 else (now - lastStats) / 1000.0
            val n = stFrames.coerceAtLeast(1)
            // lat  = phone sent -> car drew (incl. waiting in the car's queue)
            // net  = lat minus the car's own wait/decode/draw time = network + WebSocket delivery
            val lat = stLatency / n; val dec = stDecode / n; val draw = stDraw / n; val wait = stWait / n
            val sent = stSent.coerceAtLeast(1)
            json = ("{\"fps\":%.1f,\"lat\":%d,\"kb\":%d,\"enc\":%d,\"dec\":%d,\"draw\":%d,\"wait\":%d," +
                "\"net\":%d,\"cap\":%.1f,\"w\":%d,\"h\":%d,\"q\":%d,\"win\":%d,\"touch\":%b," +
                "\"area\":%d,\"idle\":%d,\"tok\":%d,\"tfail\":%d,\"pace\":%d,\"lag\":%d,\"mjs\":%d,\"pend\":%d,\"cd\":%s}").format(
                java.util.Locale.US, stFrames / secs, lat, (stBytes / sent / 1024), stEnc / sent, dec, draw, wait,
                (lat - dec - draw - wait).coerceAtLeast(0), stCaptured / secs, frameW, sendH(frameH), quality, window,
                TouchService.instance != null, stArea / sent / 10, stIdle, touchOk, touchFail,
                if (mjpegMode) effectiveFps() else 0, carLag, mjOpen.get(), inFlight.size,
                org.json.JSONObject.quote(car?.status?.let { st -> (if (carPower.isEmpty()) st else "$st · $carPower").also { carStatus = it } } ?: carStatus))
            statsLine = "%.1f fps · %d ms · %d KB".format(java.util.Locale.US, stFrames / secs, stLatency / n, stBytes / n / 1024)
            stFrames = 0; stBytes = 0; stLatency = 0; stEnc = 0; stDecode = 0; stDraw = 0; stWait = 0; stCaptured = 0
            stArea = 0; stSent = 0; stIdle = 0
            lastStats = now
        }
        c.sendText("s:$json")
        DiagLog.add("stat", statsLine + " · " + (if (car?.mirror == true) "mirror" else if (carMode) "car" else if (mjpegMode) "mjpeg" else "canvas") +
            " ${frameW}x$frameH q$quality")
    }

    // ---------- adaptive resolution ----------

    private var mjPrev: IntArray? = null
    private var mjSpare: IntArray? = null

    // ---------- MJPEG: frames decoded natively by the car browser, no JavaScript per frame ----------

    /**
     * GET /mjpeg -> multipart/x-mixed-replace stream of JPEGs for an <img>.
     * Pacing is TCP backpressure: a small send buffer makes write() block while the car is
     * still busy, and each loop sends only the newest capture, so frames never pile up.
     */
    override fun onHttp(path: String, sock: java.net.Socket, out: java.io.OutputStream): Boolean {
        if (path == "/apps") { sendApps(out); return true }
        if (path == "/panel") { sendBody(out, CarApps.panelJson(this).toByteArray(Charsets.UTF_8), "application/json; charset=utf-8"); return true }
        if (path.startsWith("/icon/")) {
            // /icon/<pkg>/<cls>: app icon, 96 px PNG
            val c = path.removePrefix("/icon/")
            val png = if (c.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+"))) CarApps.iconPng(this, c, 96) else null
            if (png == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush() }
            else sendBody(out, png, "image/png", "max-age=86400")
            return true
        }
        if (path != "/mjpeg") return false
        val gen = ++mjpegGen
        val startedAt = SystemClock.uptimeMillis()
        mjOpen.incrementAndGet()
        lastLoadAt = startedAt                          // fresh stream: give the car time to report
        try {
            sock.tcpNoDelay = true
            sock.sendBufferSize = 32 * 1024
            sock.soTimeout = 0
            // The boundary goes AFTER each frame, not before it: browsers treat a part as complete only
            // when they see the next boundary. With the boundary in front, every frame was shown one frame
            // late, and the last change on a still screen waited for the 2 s resend.
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=tdframe\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n--tdframe\r\n").toByteArray())
            out.flush()
            val buf = ByteArrayOutputStream(256 * 1024)
            var lastSent = -1L
            var lastWrite = 0L
            while (running && gen == mjpegGen && !sock.isClosed) {
                // The car switched to a canvas view: end this stream. Old WebKit may keep a hidden
                // multipart <img> loading, and decoding it in the background starved the canvas views
                // (1:1 fell to ~1 fps on MCU1 after MJPEG was added).
                if (!mjpegMode && lastCfgAt > startedAt) break
                var copy: Bitmap? = null
                synchronized(lock) {
                    val idle = SystemClock.uptimeMillis() - lastWrite
                    // New capture, or resend the current one every 2 s (keeps the stream alive).
                    if (frame != null && (captureSeq != lastSent || idle > 2000)) {
                        val ch = sendH(frameH)
                        copy = Bitmap.createBitmap(frame!!, 0, 0, frameW, ch)
                        sentFrac = ch.toFloat() / frameH
                        lastSent = captureSeq
                    } else lock.wait(40)
                }
                val bmp = copy ?: continue
                var changed = 1000
                run {
                    val w = bmp.width; val h = bmp.height
                    val cur = mjSpare?.takeIf { it.size == w * h } ?: IntArray(w * h)
                    bmp.getPixels(cur, 0, w, 0, 0, w, h)
                    val prev = mjPrev
                    val area = if (prev == null || prev.size != cur.size) 1000 else
                        FrameDiff.changedRect(cur, prev, w, h)?.let { r -> (r[2].toLong() * r[3] * 1000 / (w.toLong() * h)).toInt() } ?: 0
                    mjSpare = prev; mjPrev = cur
                    changed = area
                }
                val t0 = SystemClock.uptimeMillis()
                buf.reset()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, buf)
                bmp.recycle()
                val enc = (SystemClock.uptimeMillis() - t0).toInt()
                val tw = SystemClock.uptimeMillis()
                out.write(("Content-Type: image/jpeg\r\nContent-Length: ${buf.size()}\r\n\r\n").toByteArray())
                buf.writeTo(out)
                out.write("\r\n--tdframe\r\n".toByteArray())          // closes this part at once
                out.flush()                                      // blocks while the car is behind
                lastWrite = SystemClock.uptimeMillis()
                synchronized(lock) {
                    stFrames++
                    stBytes += buf.size()
                    stEnc += enc
                    stSent++
                    stArea += changed                             // real change, so "upd" shows if the phone screen changes
                    stLatency += lastWrite - tw                  // time blocked = how far the car lags
                    stDecode += 0
                }
                maybeStats()
                checkCarSilent(SystemClock.uptimeMillis())
                val cap = effectiveFps()
                if (cap > 0) {
                    val left = 1000L / cap - (SystemClock.uptimeMillis() - t0)
                    if (left > 0) Thread.sleep(left)
                }
            }
        } catch (_: Exception) {
        } finally {
            mjOpen.decrementAndGet()
            try { sock.close() } catch (_: Exception) {}
        }
        return true
    }

    private fun sendBody(out: java.io.OutputStream, body: ByteArray, type: String, cache: String = "no-store") {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: $cache\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body); out.flush()
    }

    /** Car ⚙ → «Send report»: saved to Downloads; a notification on the phone opens the share sheet. */
    private fun sendReport() {
        val extra = "app ${try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }} · " +
            "helper ${Helper.info ?: "not running"} · car ${carStatus.ifEmpty { "-" }} · stream $status"
        val share = DiagLog.report(this, extra)
        val ok = share != null
        conn?.sendText("cd:" + if (ok) "✓ Звіт збережено на телефоні (Завантаження) — надішліть зі сповіщення · Report saved — send it from the phone notification"
            else "✗ Звіт не вдалося зберегти · could not save the report")
        if (!ok) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("report", "Звіт · Report", NotificationManager.IMPORTANCE_HIGH))
        nm.notify(5, Notification.Builder(this, "report").setSmallIcon(android.R.drawable.ic_menu_send)
            .setContentTitle("TeslaDroid · звіт готовий · report ready")
            .setContentText("Натисніть, щоб надіслати · Tap to send")
            .setContentIntent(PendingIntent.getActivity(this, 5, share, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true).build())
    }

    /** Favourites or recents changed: the car page reloads its panel. */
    private fun panelChanged() { try { conn?.sendText("pn") } catch (_: Throwable) {} }

    /** GET /apps -> [{"n":"Maps","c":"pkg/cls"}, …]: apps that can be opened on the car screen. */
    private fun sendApps(out: java.io.OutputStream) {
        val pm = packageManager
        val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .filter { it.activityInfo.packageName != packageName }
            .map { it.loadLabel(pm).toString() to "${it.activityInfo.packageName}/${it.activityInfo.name}" }
            .sortedBy { it.first.lowercase() }
        val arr = org.json.JSONArray()
        for ((n, c) in list) arr.put(org.json.JSONObject().put("n", n).put("c", c))
        val body = arr.toString().toByteArray(Charsets.UTF_8)
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body); out.flush()
    }

    // ---------- CarServer.Listener ----------

    // ---- black box: where the picture stops (phone screen → sent → car answered) and whether touches arrive ----
    @Volatile private var pipeCap = 0
    @Volatile private var pipeSent = 0
    @Volatile private var pipeAcks = 0
    @Volatile private var pipeTouches = 0
    @Volatile private var helperTouchOk = 0
    private var jamLogged = false
    @Volatile private var statsBusy = false
    private val pipeLog = object : Runnable {
        override fun run() {
            val c = conn ?: return
            if (!c.open) return
            // The car went away without closing (sleep, Wi-Fi reconnect): close our end, so frames stop piling
            // into a dead socket and the page's new connection is the only one.
            if (fromCarAt > 0 && SystemClock.uptimeMillis() - fromCarAt > 10_000) {
                DiagLog.add("car", "⚠ car silent 10 s — closing the dead connection", important = true)
                fromCarAt = 0
                try { c.close() } catch (_: Throwable) {}
                return
            }
            var oldest = 0L; var pend = 0
            synchronized(lock) {
                pend = inFlight.size
                val now = SystemClock.uptimeMillis()
                inFlight.values.minOrNull()?.let { oldest = now - it }
            }
            if (carMode) DiagLog.add("pipe", "screen $pipeCap · sent $pipeSent · car answered $pipeAcks · waiting $pend/$window" +
                " · touches car→phone $pipeTouches, helper ok $helperTouchOk")
            pipeCap = 0; pipeSent = 0; pipeAcks = 0; pipeTouches = 0; helperTouchOk = 0
            if (pend > 0 && oldest > 2500) {
                if (!jamLogged) { DiagLog.add("pipe", "⚠ car not answering: $pend frame(s) waiting ${oldest / 1000.0} s", important = true); jamLogged = true }
            } else jamLogged = false
            // Stats (and a heartbeat) to the car even while the screen is still; on its own thread, because a
            // stalled car connection blocks the send.
            if (!statsBusy) { statsBusy = true; Thread({ try { maybeStats() } finally { statsBusy = false } }, "stats").start() }
            captureHandler.postDelayed(this, 2000)
        }
    }

    override fun onOpen(conn: CarServer.Conn) {
        fromCarAt = SystemClock.uptimeMillis()
        // A page left open across an app update reloads itself when this differs from what it saw first.
        try { conn.sendText("ver:" + (packageManager.getPackageInfo(packageName, 0).versionName ?: "")) } catch (_: Throwable) {}
        captureHandler.removeCallbacks(carGone)
        captureHandler.removeCallbacks(autoStop)
        captureHandler.removeCallbacks(pipeLog)
        captureHandler.postDelayed(pipeLog, 2000)
        car?.takeIf { carMode && !it.mirror && dimPhone }?.keepAwake(true)
        DiagLog.add("car", "connected")
        synchronized(lock) {
            this.conn = conn
            inFlight.clear()
            forceFull = true
            sentCaptureSeq = 0          // send the current screen right away
            lock.notifyAll()
        }
        carConnected = true
    }

    override fun onClose(conn: CarServer.Conn) {
        DiagLog.add("car", "⚠ disconnected", important = true)
        synchronized(lock) { if (this.conn === conn) { this.conn = null; carConnected = false } }
        if (carMode) { captureHandler.removeCallbacks(carGone); captureHandler.postDelayed(carGone, 120_000) }
        captureHandler.removeCallbacks(autoStop); captureHandler.postDelayed(autoStop, noViewerMs())
    }

    /** Last message from the car page (it pings every 2 s): silence = the car is gone without closing. */
    @Volatile private var fromCarAt = 0L

    override fun onText(conn: CarServer.Conn, text: String) {
        fromCarAt = SystemClock.uptimeMillis()
        val p = text.split(":")
        when (p[0]) {
            "ack" -> synchronized(lock) {
                // ack:<seq>:<decodeMs>:<drawMs>:<waitMs>:<shown 1|0>
                val seq = p.getOrNull(1)?.toLongOrNull() ?: return
                val sent = inFlight.remove(seq)
                val shown = p.getOrNull(5) != "0"
                if (sent != null) pipeAcks++
                if (sent != null && shown) {
                    stLatency += SystemClock.uptimeMillis() - sent
                    stDecode += p.getOrNull(2)?.toLongOrNull() ?: 0
                    stDraw += p.getOrNull(3)?.toLongOrNull() ?: 0
                    stWait += p.getOrNull(4)?.toLongOrNull() ?: 0
                    stFrames++
                }
                lock.notifyAll()
            }
            "cfg" -> {
                p.getOrNull(2)?.toIntOrNull()?.let { quality = it.coerceIn(20, 90) }
                p.getOrNull(3)?.toIntOrNull()?.let { window = it.coerceIn(1, 4) }
                p.getOrNull(4)?.let { partialOk = it == "1"; mjpegMode = it == "m" }
                lastCfgAt = SystemClock.uptimeMillis()
                forceFull = true
                p.getOrNull(5)?.let { maxFps = if (it == "a") -1 else (it.toIntOrNull() ?: 15).coerceIn(0, 60) }
                cropReq = p.getOrNull(6)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                p.getOrNull(1)?.toIntOrNull()?.let {
                    if (it != wantWidth) { wantWidth = it; resize(it) }
                }
                synchronized(lock) { sentCaptureSeq = 0; lock.notifyAll() }
            }
            "full" -> synchronized(lock) { forceFull = true; sentCaptureSeq = 0; lock.notifyAll() }
            "prof" -> { val json = text.substring(5); Thread({ saveProfile(json) }, "profile-save").start() }
            "load" -> p.getOrNull(1)?.toIntOrNull()?.let { onCarLoad(it) }
            "t" -> touch(conn, p)
            "mt" -> car?.let { c ->
                // mt:<kind>:<idx>:x0:y0:x1:y1 = 7 fields (was checked as 8: every pinch was dropped, report 12.12)
                if (!carMode || p.size < 7) return@let
                val v = p.subList(3, 7).map { it.toFloatOrNull()?.coerceIn(0f, 1f) ?: return@let }
                c.multi(p[1], p[2].toIntOrNull() ?: 0, v[0] * c.w, v[1] * c.h, v[2] * c.w, v[3] * c.h)
            }
            "k" -> {
                val k = p.getOrNull(1) ?: ""; val c = car
                // Our home and "recent apps" (the car screen has no system ones; they would lock with the phone).
                if (carMode && c != null && (k == "home" || k == "recents") && !c.mirror) {
                    CarHomeActivity.recentMode = k == "recents"; carLaunch = ""; shapeForLaunch(CAR_HOME); c.launch(CAR_HOME)
                }
                else if (carMode && c != null && k != "notifications") c.key(k)
                else TouchService.instance?.key(k)
            }
            "mode" -> if (p.getOrNull(1) == "car".also { DiagLog.add("car", "mode ${p.getOrNull(1)}") }) startCar()
                else if (car?.mirror != true) { stopCar(); if (helperMode) startMirror() }
            "vp" -> {
                val w = p.getOrNull(1)?.toIntOrNull() ?: 0; val h = p.getOrNull(2)?.toIntOrNull() ?: 0
                if (w >= 100 && h >= 100 && (w != vpW || h != vpH)) { vpW = w; vpH = h; if (carMode) resize(wantWidth) }
            }
            "lg" -> {
                DiagLog.add("car", text.substring(3), important = text.contains('⚠'))
                // Intel / Ryzen (Chromium browser) keep up with 30 frames a second; MCU1 (QtCarBrowser) with ~20.
                if (text.startsWith("lg:page ")) {
                    autoMax = if (text.contains("QtCarBrowser")) 20.0 else 30.0
                    // Remembered for the next trip's hotspot band (MCU1: 2.4 GHz only).
                    TripPrefs.setCarKind(this, if (text.contains("QtCarBrowser")) "mcu1" else "chromium")
                    carIsMcu1 = text.contains("QtCarBrowser")
                }
            }
            "report" -> Thread { sendReport() }.start()
            // Shape by app (MCU1 test): the helper reports the app on top; Waze gets 9:16, full-screen video 16:9.
            "ad" -> {
                adaptive = p.getOrNull(1) == "1"
                DiagLog.add("shape", "shape by app ${if (adaptive) "on" else "off"}")
                car?.takeIf { !it.mirror }?.let { c ->
                    c.watch(adaptive)
                    if (!adaptive) { videoTop = false; setShape("fixed"); applySize("shape by app off") }
                }
            }
            "wide" -> toggleWide()
            "ph" -> {
                dimPhone = p.getOrNull(1) != "normal"
                car?.takeIf { !it.mirror }?.let { c ->
                    c.keepAwake(dimPhone)
                    if (!dimPhone && dimmed) { dimmed = false; c.phone(true) }
                }
            }
            "cs" -> {
                val w = p.getOrNull(1)?.toIntOrNull() ?: 0; val h = p.getOrNull(2)?.toIntOrNull() ?: 0
                val d = p.getOrNull(3)?.toIntOrNull() ?: 0
                if (w in 160..2560 && h in 160..2560 && d in 80..640 && (w != csW || h != csH || d != csDpi)) {
                    csW = w; csH = h; csDpi = d
                    // Debounced: the Tesla browser animates going full screen — 20 sizes in half a second
                    // (report 7.12) — and every resize makes the apps lay out again; only the last one counts.
                    captureHandler.removeCallbacks(applyCs)
                    captureHandler.postDelayed(applyCs, 600)
                }
            }
            "launch" -> {
                val c = text.substring(7).trim(); carLaunch = c; TripPrefs.setLastApp(this, c)
                // Shape first, so the app opens already in its size (no relayout right after it starts).
                shapeForLaunch(c)
                car?.launch(c)
                CarApps.addRecent(this, c); panelChanged()
            }
        }
    }

    /** Saves a car profile JSON to Downloads (TeslaDroid-prof-<time>.json) and keeps a summary for the app. */
    private fun saveProfile(json: String) {
        val name = "TeslaDroid-prof-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".json"
        val summary = try {
            val o = org.json.JSONObject(json)
            "${o.optString("view")} ${o.optInt("w")}×${o.optInt("h")} · ${o.optDouble("fps")} fps · ${o.optString("verdict").replace('\n', ' ')}"
        } catch (e: Exception) { "unreadable profile (${json.length} chars)" }
        val where = try {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/json")
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            uri?.let { u -> contentResolver.openOutputStream(u)?.use { it.write(json.toByteArray(Charsets.UTF_8)) } }
            "Downloads/$name"
        } catch (e: Exception) {
            java.io.File(filesDir, name).writeText(json); "app files/$name"
        }
        lastProfile = "$summary\n→ $where"
        Log.i(TAG, "profile saved: $where")
    }

    // ---------- car-shaped screen ----------

    /** Car screen size: the car's frame width, the shape of its browser area (800×480 until it reports). */
    // ---- shape by app (MCU1 test) ----
    @Volatile private var adaptive = false
    /** fixed = the size chosen on the car page; tall = 9:16 (Waze); wide = 16:9 (full-screen video). */
    @Volatile private var shape = "fixed"

    /** The car screen size for the current shape: same number of pixels as the fixed size, other proportions. */
    private fun screenSize(): Triple<Int, Int, Int> {
        val (w0, h0, d0) = carSize()
        // YouTube / Netflix on top: a phone-like density (short side under 600 dp) — on a tablet-sized screen
        // YouTube's full screen only fills its window and never asks for landscape.
        // 1.10 scale for the app opened on the car screen (YouTube 140 %: its grid instead of one big column).
        // Not while «shape by app» gives a video app its phone-like density for full screen.
        // Not on MCU1: it is locked to the small Light size, where a lower density makes text unreadable, and every
        // switch between apps re-laid out the whole car screen on the slow Tegra (report 12.12, car RQW).
        val sc = carLaunch.substringBefore('/').takeIf { !carIsMcu1 && it.isNotEmpty() && carLaunch != CAR_HOME }
            ?.let { TripPrefs.appScale(this, it) } ?: 100
        val d = if (adaptive && videoTop) maxOf(d0, Math.ceil(minOf(w0, h0) * 160.0 / 560).toInt())
                else if (sc == 100) d0 else (d0 * 100 / sc).coerceAtLeast(60)
        val w = w0; val h = h0
        if (shape == "fixed") return Triple(w, h, d)
        val px = w.toDouble() * h
        val a = Math.sqrt(px * 9 / 16)            // short side
        val b = Math.sqrt(px * 16 / 9)            // long side
        val s = ((a / 2).toInt()) * 2; val l = ((b / 2).toInt()) * 2
        return if (shape == "tall") Triple(s, l, d) else Triple(l, s, d)
    }

    /** Video app (YouTube, Netflix) on top of the car screen: phone-like density and the 16:9 button. */
    @Volatile private var videoTop = false
    /** How 16:9 was entered: "land" (app asked for landscape), "nosensor", "manual" (the dock button). */
    @Volatile private var wideBy = ""

    private fun setShape(sh: String, by: String = "") {
        if (sh == "wide" && by.isNotEmpty()) wideBy = by
        if (sh == shape) return
        shape = sh
        if (sh != "wide") wideBy = ""
        applySize("car screen $sh${if (by.isNotEmpty()) " ($by)" else ""}")
    }

    private fun setVideoTop(v: Boolean) {
        if (v == videoTop) return
        videoTop = v
        applySize(if (v) "video app: phone-like density" else "video app gone")
    }

    private fun applySize(why: String) {
        val (w, h, d) = screenSize()
        DiagLog.add("shape", "$why → ${w}x$h@$d")
        car?.takeIf { !it.mirror }?.resize(w, h, d)
        try { conn?.sendText("sh:$shape:${if (videoTop) 1 else 0}") } catch (_: Throwable) {}
    }

    /** Opening [c] on the car screen (dock or car home): its shape first, so it opens in its size. */
    private fun shapeForLaunch(c: String) {
        if (!adaptive) {
            // Scale per app (1.10) changes the density only: apply it when it differs from the current one.
            val (w, h, d) = screenSize()
            // The helper ignores a resize to the size it already has.
            if (d != lastAppliedDpi) DiagLog.add("shape", "scale for ${c.substringBefore('/')} → ${w}x$h@$d")
            lastAppliedDpi = d
            car?.takeIf { !it.mirror }?.resize(w, h, d)
            return
        }
        launchedAt = SystemClock.uptimeMillis()
        val pkg = c.substringBefore('/')
        videoTop = pkg in videoApps
        setShape(if (pkg == "com.waze") "tall" else "fixed")
        applySize("open $pkg")
    }

    @Volatile private var lastAppliedDpi = 0
    @Volatile private var carIsMcu1 = false
    private var lastTop = ""
    private var topSince = 0L
    /** Set when TeslaDroid itself opened an app: its shape is already set, the watcher waits a moment. */
    @Volatile private var launchedAt = 0L
    private val videoApps = setOf("com.google.android.youtube", "com.netflix.mediaclient")

    /**
     * "top <pkg> <orientation>" from the helper (every 0.7 s on change). Report 19.11: the top flickers
     * for a moment (a Google sign-in sheet, "-" while locking, the old app while the new one opens) — so a
     * new top must hold for ~1.4 s, and nothing changes for 3 s after TeslaDroid opened an app itself.
     * Full screen video: YouTube asked for NOSENSOR (not LANDSCAPE) on the car screen; once 16:9 it may
     * ask for nothing (UNSPECIFIED), so 16:9 stays until the app asks for portrait or another app comes up.
     */
    private fun onTop(pkg: String, orient: String) {
        if (!adaptive) return
        val now = SystemClock.uptimeMillis()
        val key = "$pkg $orient"
        if (key != lastTop) {
            lastTop = key; topSince = now
            // Check again once it has held; a newer top in between makes this one stale.
            captureHandler.postDelayed({ if (lastTop == key) onTop(pkg, orient) }, 1500)
            return
        }
        if (now - topSince < 1400) return
        if (now - launchedAt < 3000) { captureHandler.postDelayed({ if (lastTop == key) onTop(pkg, orient) }, 3000 - (now - launchedAt) + 50); return }
        if (pkg == "-" || pkg == "com.google.android.gms" || pkg == "android") return
        val video = pkg in videoApps
        setVideoTop(video)
        val land = orient.contains("LANDSCAPE")
        val nosensor = orient.contains("NOSENSOR") && video
        val portrait = orient.contains("PORTRAIT") || orient.endsWith("_USER")
        when {
            land -> setShape("wide", "land")
            nosensor -> setShape("wide", "nosensor")
            // Stay 16:9: by the button until pressed again / another app; by "nosensor" until portrait
            // (once 16:9 YouTube may ask for nothing); by "land" only while landscape is asked for.
            shape == "wide" && video && (wideBy == "manual" || (wideBy == "nosensor" && !portrait)) -> {}
            pkg == "com.waze" -> setShape("tall")
            else -> setShape("fixed")
        }
    }

    /** The dock's 16:9 button: wide ↔ fixed for the video app on top. */
    private fun toggleWide() {
        if (!adaptive) return
        launchedAt = SystemClock.uptimeMillis()          // let the watcher not undo it right away
        if (shape == "wide") setShape("fixed") else setShape("wide", "manual")
    }

    private val applyCs = Runnable {
        car?.let { if (!it.mirror) { val (w, h, d) = screenSize(); it.resize(w, h, d) } }
    }

    private fun carSize(): Triple<Int, Int, Int> {
        if (csW > 0) return Triple(csW, csH, csDpi)      // chosen on the car page (⚙ → Screen size / Scale)
        // At least 640 px: MCU1's default 320 would give an unusable ~320×190 screen; 640×370 is still
        // fewer pixels than the 432×960 phone frame MCU1 already handles.
        val w = (wantWidth.coerceIn(640, 1280) / 2) * 2
        val aspect = if (vpW > 0 && vpH > 0) vpH.toFloat() / vpW else 0.6f
        val h = ((w * aspect).toInt().coerceIn(200, 1600) / 2) * 2
        val dpi = (w / 5).coerceIn(110, 240)          // 800 px → 160 dpi: an 800×480 dp tablet-like layout
        return Triple(w, h, dpi)
    }

    /**
     * Phone locked with the power key while the car screen runs: real sleep would stop the car screen,
     * so the helper wakes the phone (it stays locked) and darkens only its panel. Pressing power again
     * lights the panel (lock screen) — the phone is then used normally; the next press darkens it again.
     */
    /**
     * Car ⚙ → «Phone screen when locked». Android stops drawing every display — the car screen too —
     * when the phone sleeps, so by default ("dim") the helper keeps the phone awake while the car screen
     * runs, and when it is locked with the power key wakes it again at minimum brightness (stays locked);
     * unlocking restores the brightness. "normal" lets the phone sleep (the car screen stops then).
     */
    @Volatile private var carPower = ""
    @Volatile private var dimPhone = true
    @Volatile private var dimmed = false
    private val offTimes = ArrayDeque<Long>()
    private val powerEvents = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val cd = car ?: return
            if (!carMode || cd.mirror) return
            when (i.action) {
                Intent.ACTION_USER_PRESENT -> if (dimmed) { dimmed = false; cd.phone(true); DiagLog.add("pwr", "unlocked: brightness back") }
                Intent.ACTION_SCREEN_OFF -> {
                    if (!dimPhone) { DiagLog.add("pwr", "screen off (normal mode: car screen stops)"); return }
                    val now = SystemClock.uptimeMillis()
                    offTimes.addLast(now)
                    while (offTimes.isNotEmpty() && now - offTimes.first() > 60_000) offTimes.removeFirst()
                    if (offTimes.size > 4) {
                        // Something keeps switching the screen off: stop fighting it (no flashing loop).
                        dimPhone = false; dimmed = false; cd.phone(true); cd.keepAwake(false)
                        DiagLog.add("pwr", "⚠ screen keeps going off — dimming stopped", important = true)
                        conn?.sendText("cd:⚠ Телефон сам гасне — тримання екрана вимкнено · phone keeps sleeping — keep-awake off")
                        return
                    }
                    dimmed = true; cd.phone(false)
                    DiagLog.add("pwr", "locked: woken, dimmed")
                }
            }
        }
    }
    private var powerRegistered = false

    /** Car gone for 2 minutes: brightness back, let the phone sleep normally. */
    /**
     * No Tesla for 5 minutes (never connected after Start, or gone since): stop everything as Stop does —
     * streaming, the car link and the hotspot if TeslaDroid switched it on — so a forgotten session does not
     * drain the battery.
     */
    private fun noViewerMs() = TripPrefs.noViewerSec(this) * 1000L

    /** Some time after the car's Bluetooth went away (⚙ 30 s … 5 min): stop as Stop does (hotspot only if ours). */
    private val btStop = Runnable {
        // The car page still open = the car is here (a Bluetooth drop while driving must not end the trip).
        if (!running || carConnected) return@Runnable
        DiagLog.add("bt", "car Bluetooth gone ${TripPrefs.label(TripPrefs.btStopSec(this))} — stopping", important = true)
        if (HotspotCtl.takeOurs(this)) HotspotCtl.switch(this, false, true, backTo = null)
        CarVpnService.stop(this)
        stopSelf()
    }

    private val autoStop = Runnable {
        if (!running || carConnected) return@Runnable
        DiagLog.add("strm", "no car page for ${TripPrefs.label(TripPrefs.noViewerSec(this))} — stopping by itself", important = true)
        val ours = HotspotCtl.takeOurs(this)
        if (ours) HotspotCtl.switch(this, false, true, backTo = null)
        CarVpnService.stop(this)
        stopSelf()
    }

    private val carGone = Runnable {
        val c = car ?: return@Runnable
        if (carMode && !carConnected && !c.mirror) {
            if (dimmed) { dimmed = false; c.phone(true) }
            c.keepAwake(false)
            DiagLog.add("pwr", "car gone 2 min: phone may sleep")
        }
    }

    @Volatile private var autoAppDone = false

    /** Started via the helper (no MediaProjection): the phone screen is a helper mirror session. */
    @Volatile private var helperMode = false

    @Synchronized private fun startMirror() {
        if (car != null) return
        val (w, h) = frameSize(wantWidth)
        car = CarDisplay(this, this).also { it.start(w, h, 160, false, mirror = true) }
        synchronized(lock) { forceFull = true; sentCaptureSeq = 0 }
    }

    @Synchronized private fun startCar() {
        car?.let { if (it.mirror) stopCar() else if (it.status.startsWith("✗")) stopCar() else return }   // failed attempt: retry
        // carMode (and pausing the phone mirror) waits for the first car frame: if the helper is missing
        // or fails, the car keeps seeing the phone instead of a frozen picture.
        val (w, h, d) = screenSize()
        // No Android system decorations on the car screen: Android 16+ made such a display a "desktop" with
        // the phone's status bar and taskbar (which also showed or hid with the phone's lock state). Our own
        // home and dock replace them; the keyboard stays on the car via the IME policy.
        // ⚙ «Рядок стану Android» (1.8): system decorations on the car screen, off by default (see above).
        car = CarDisplay(this, this).also { it.start(w, h, d, TripPrefs.statusBar(this)); if (dimPhone) it.keepAwake(true) }
        offTimes.clear()
        if (!powerRegistered) {
            registerReceiver(powerEvents, android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
            })
            powerRegistered = true
        }
        synchronized(lock) { forceFull = true; sentCaptureSeq = 0 }
        carStatus = "starting"
    }

    @Synchronized private fun stopCar() {
        val c = car ?: run { carMode = false; return }
        car = null
        if (!c.mirror) { if (dimmed) c.phone(true); c.keepAwake(false); dimmed = false; c.flushAndStop() } else c.stop()
        if (powerRegistered) { try { unregisterReceiver(powerEvents) } catch (_: Throwable) {}; powerRegistered = false }
        carMode = false
        carStatus = ""
        if (projection == null && !helperMode) status = "car screen off; phone mirror was stopped by Android — restart streaming"
        captureHandler.post { display?.surface = reader?.surface }
        synchronized(lock) { forceFull = true; sentCaptureSeq = 0; lock.notifyAll() }
    }

    override fun onCarFrame(px: ByteArray, w: Int, h: Int) {
        if (car == null) return
        if (!carMode) {           // first frame from the car screen: now switch over
            carMode = true
            captureHandler.post { display?.surface = null }   // pause the phone mirror while the car screen runs
        }
        synchronized(lock) {
            var b = frame
            if (b == null || b.width != w || b.height != h) {
                b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                frame = b
                forceFull = true
            }
            b.copyPixelsFromBuffer(ByteBuffer.wrap(px))
            frameW = w; frameH = h
            captureSeq++
            stCaptured++
            pipeCap++
            lock.notifyAll()
        }
    }

    override fun onCarEnded(display: CarDisplay) {
        if (car !== display) return
        val st = display.status
        DiagLog.add("help", "⚠ ${if (display.mirror) "mirror" else "car screen"} ended: $st", important = true)
        stopCar()
        if (helperMode && !display.mirror) startMirror()     // car screen failed: show the phone again
        carStatus = st
        conn?.sendText("cd:" + st + " — показую телефон · showing the phone")
    }

    override fun onCarText(line: String) {
        // The display is ready: open the last app again (the screen is new and empty without a launcher).
        if (line.startsWith("OK ") && car?.mirror != true) {
            car?.launch(CAR_HOME)
            // ⚙ «Застосунок при підключенні» (1.6): the first car screen of a trip opens it (e.g. Waze).
            // …otherwise the app that was on the car screen last time (YouTube paused where it stopped).
            if (carLaunch.isEmpty() && !autoAppDone) {
                autoAppDone = true
                val apps = CarApps.launchable(this)
                val auto = TripPrefs.autoApp(this).takeIf { it.isNotEmpty() && apps.containsKey(it) }
                val last = TripPrefs.lastApp(this).takeIf { TripPrefs.openLast(this) && it.isNotEmpty() && apps.containsKey(it) }
                (auto ?: last)?.let {
                    carLaunch = it; shapeForLaunch(it); CarApps.addRecent(this, it)
                    DiagLog.add("trip", (if (auto != null) "app on connect: " else "last app again: ") + it)
                }
                // ▶ where it stopped, if something was playing when the last car screen closed.
                if (TripPrefs.autoPlay(this)) captureHandler.postDelayed({ car?.resumeMedia() }, 3000)
            }
            if (carLaunch.isNotEmpty() && carLaunch != CAR_HOME) car?.launch(carLaunch)
            if (adaptive) car?.watch(true)
        }
        if (line.startsWith("top ")) {
            val p = line.split(' ')
            DiagLog.add("shape", line)
            onTop(p.getOrElse(1) { "-" }, p.getOrElse(2) { "-" })
            return
        }
        if (line.startsWith("launch:") || line.startsWith("ERR") || line.startsWith("power:")) conn?.sendText("cd:" + line)
        if (line == "touch: ok") helperTouchOk++
        if (!line.startsWith("touch:")) DiagLog.add("help", line, important = line.startsWith("ERR"))
        else if (!line.endsWith("ok")) DiagLog.add("help", "⚠ $line", important = true)
        if (line.startsWith("power:")) carPower = line
    }

    private fun touch(conn: CarServer.Conn, p: List<String>) {
        val c = car
        if (carMode && c != null) {
            val kind = p.getOrNull(1) ?: return
            val x = (p.getOrNull(2)?.toFloatOrNull() ?: return).coerceIn(0f, 1f) * c.w
            val y = (p.getOrNull(3)?.toFloatOrNull() ?: return).coerceIn(0f, 1f) * c.h
            c.touch(kind, x, y)
            if (kind == "u") { touchOk++; pipeTouches++; conn.sendText("ti:1") }
            return
        }
        val x = (p.getOrNull(2)?.toFloatOrNull() ?: return).coerceIn(0f, 1f) * screenW
        val y = (p.getOrNull(3)?.toFloatOrNull() ?: return).coerceIn(0f, 1f) * sentFrac * screenH
        synchronized(stroke) {
            when (p.getOrNull(1)) {
                "d" -> { stroke.clear(); stroke.add(x to y); strokeStart = SystemClock.uptimeMillis() }
                "m" -> if (stroke.isNotEmpty() && stroke.size < 200) stroke.add(x to y)
                "u" -> {
                    if (stroke.isEmpty()) return
                    stroke.add(x to y)
                    val svc = TouchService.instance
                    val ok = svc?.stroke(ArrayList(stroke), SystemClock.uptimeMillis() - strokeStart) ?: false
                    if (ok) touchOk++ else touchFail++
                    // ti:<1 injected | 0 failed | x no touch service>
                    conn.sendText("ti:" + (if (svc == null) "x" else if (ok) "1" else "0"))
                    stroke.clear()
                }
            }
        }
    }

    // ---------- teardown ----------

    @Synchronized private fun shutdown() {
        val wasRunning = running
        if (running) DiagLog.add("strm", "stop · $status", important = true)
        running = false
        // ⚙ «Закривати застосунки на Стоп» (1.7): apps opened in the car, except «keep running» ones.
        car?.takeIf { wasRunning && !it.mirror && TripPrefs.closeOnStop(this) }?.let { c ->
            val keep = TripPrefs.keepApps(this)
            val pkgs = CarApps.recents(this).map { it.substringBefore('/') }.distinct().filter { it !in keep && it != packageName }
            pkgs.forEach { c.closeApp(it) }
            if (pkgs.isNotEmpty()) DiagLog.add("trip", "closed on Stop: ${pkgs.joinToString()}" + if (keep.isNotEmpty()) " · kept: ${keep.joinToString()}" else "")
        }
        stopCar()
        if (wasRunning) Thread({ Helper.trip(this, false) }, "trip-off").start()
        status = if (status == "streaming") "stopped" else status
        sender?.interrupt(); sender = null
        server?.stop(); server = null; instanceServer = null
        carConnected = false
        try { display?.release() } catch (_: Throwable) {}
        display = null
        try { reader?.close() } catch (_: Throwable) {}
        reader = null
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        try { wakeLock?.release() } catch (_: Throwable) {}
        wakeLock = null
        synchronized(lock) { frame?.recycle(); frame = null; conn = null }
    }

    override fun onDestroy() {
        if (self === this) self = null
        try { getSystemService(DisplayManager::class.java).unregisterDisplayListener(rotationListener) } catch (_: Exception) {}
        // Closing the car connection can block on a stalled socket: never on the main thread (it froze the
        // app — "TeslaDroid isn't responding" — after Stop).
        val ct = captureThread
        Thread({ try { shutdown() } catch (t: Throwable) { Log.w(TAG, "shutdown", t) }; ct.quitSafely() }, "shutdown").start()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_USER_STOP, true), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("TeslaDroid")
            .setContentText("Трансляція на Tesla · Streaming to Tesla")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Стоп · Stop", stop).build())
            .setOngoing(true)
            .build()
    }
}
