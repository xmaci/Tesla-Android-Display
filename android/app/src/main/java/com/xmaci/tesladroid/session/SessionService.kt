package com.xmaci.tesladroid.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import com.xmaci.tesladroid.adb.HelperClient
import com.xmaci.tesladroid.car.Apps
import com.xmaci.tesladroid.car.CarServer
import com.xmaci.tesladroid.car.FrameHub
import com.xmaci.tesladroid.car.Mjpeg
import com.xmaci.tesladroid.core.BlackBox
import com.xmaci.tesladroid.core.CarKind
import com.xmaci.tesladroid.core.CarProfile
import com.xmaci.tesladroid.core.License
import com.xmaci.tesladroid.core.Prefs
import com.xmaci.tesladroid.core.Proto
import com.xmaci.tesladroid.ui.MainActivity
import org.json.JSONObject
import java.io.OutputStream
import java.net.Socket

/**
 * One trip: hotspot, car address (VPN), server for the car page, the car screen. Driven by [Machine]: every
 * event is handled on one thread ("session"), in order; slow steps (helper, hotspot) run there too.
 */
class SessionService : Service(), CarServer.Listener {

    class MediaOffer(val code: String, val enabled: Boolean)
    companion object {
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val CHANNEL = "session"
        private const val NOTIF_ID = 1

        @Volatile private var self: SessionService? = null
        @Volatile var carConnected = false
            private set
        /** For the app's screen: phase and the last reason it stopped or failed. */
        @Volatile var status = "Зупинено · Stopped"
            private set

        val phase get() = self?.machine?.phase ?: Machine.Phase.IDLE

        fun start(c: Context, by: String) {
            c.startForegroundService(Intent(c, SessionService::class.java).setAction(ACTION_START).putExtra("by", by))
        }

        fun stop(c: Context, why: String) {
            self?.post(Machine.Ev.Stop(why)) ?: BlackBox.add("sess", "stop ($why): not running")
        }

        fun event(c: Context, ev: Machine.Ev) { self?.post(ev) }

        /** From the car home (on the car screen): open an app there. */
        fun launchOnCar(component: String) { self?.let { s -> s.handler.post { s.launch(component) } } }
        fun closeOnCar(component: String) { self?.let { s -> s.handler.post { s.screen?.closeApp(component.substringBefore('/')) } } }
        // On the session thread: sending from the main thread crashed the app (report 16.12, NetworkOnMainThreadException).
        /** The tile size was picked in the car home panel: the page keeps it (its next «menu» carries it). */
        fun menuSizeChanged(sz: String) { self?.let { s -> s.handler.post { s.conn?.sendText(Proto.Car.MSIZE + " " + sz) } } }
        fun mediaOffer(): MediaOffer? = self?.mediaOfferNow
        fun acceptMedia(offer: MediaOffer, allow: Boolean): Boolean {
            val server = self ?: return false
            return synchronized(server.connectionLock) {
                if (self !== server || server.mediaOfferNow !== offer || server.conn == null) false
                else {
                    server.mediaOfferNow = MediaOffer(offer.code, allow)
                    true
                }
            }
        }
        fun appsChanged() { self?.let { s -> s.handler.post { s.conn?.sendText(Proto.Car.APPS) } } }
    }

    private val thread = HandlerThread("session").apply { start() }
    private val handler = Handler(thread.looper)
    private lateinit var machine: Machine

    private var server: CarServer? = null
    private val hub = FrameHub()
    private val modern = com.xmaci.tesladroid.car.ModernVideo(hub)
    @Volatile private var modernViewer: CarServer.Conn? = null
    @Volatile private var profile = CarProfile.UNKNOWN
    private val mjpeg = Mjpeg(hub, profile.maxFps, profile.quality, true)
    private var lastStartId = 0 // main thread only
    private var handledStartId = 0 // session thread only
    private val mainHandler = Handler(android.os.Looper.getMainLooper())

    private fun postCommand(id: Int, event: Machine.Ev) {
        val queued = handler.post {
            handledStartId = id
            if (event is Machine.Ev.Stop && machine.phase == Machine.Phase.IDLE) {
                finishIfCurrent(id)
            } else {
                dispatch(event)
            }
        }
        if (!queued) finishIfCurrent(id)
    }

    private fun finishIfCurrent(id: Int) {
        mainHandler.post {
            if (self === this && lastStartId == id && stopSelfResult(id)) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
    }
    @Volatile private var conn: CarServer.Conn? = null
    private val connectionLock = Any()
    @Volatile private var viewerEpoch = 0L
    private var homeEpoch = -1L
    @Volatile private var mediaOfferNow: MediaOffer? = null
    private val mediaRandom = java.security.SecureRandom()
    private var mediaLastAt = -1000L

    // Audio stays on Android. This is the expected route, not an assertion about any particular player.
    private fun expectedMediaRoute(): String {
        if (android.os.Build.VERSION.SDK_INT < 33) return "system"
        return try {
            val am = getSystemService(android.media.AudioManager::class.java) ?: return "system"
            val attrs = android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build()
            val outputs = am.getAudioDevicesForAttributes(attrs)
            if (outputs.any { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER }) "bt" else "system"
        } catch (_: Exception) { "system" }
    }

    private fun mediaKey(c: CarServer.Conn, text: String) {
        val key = when (text) {
            "media prev" -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "media next" -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
            "media pause" -> android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
            "media play" -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY
            else -> return
        }
        val offer = synchronized(connectionLock) {
            val grant = mediaOfferNow ?: return
            val t = SystemClock.elapsedRealtime()
            if (!grant.enabled || conn !== c || t - mediaLastAt < 350L) return
            mediaLastAt = t
            grant
        }
        handler.post {
            if (self !== this || tripToken == null || profile.kind != CarKind.CHROMIUM) return@post
            val am = getSystemService(android.media.AudioManager::class.java) ?: return@post
            if (conn !== c || mediaOfferNow !== offer) return@post
            try {
                val t = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, key, 0))
                am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, key, 0))
            } catch (_: Exception) { BlackBox.add("media", "Android declined playback command") }
        }
    }

    private var lastFromCar = 0L
    private var sleepSkew = 0L
    private var graceUntil = 0L

    private fun markActivity() {
        lastFromCar = SystemClock.elapsedRealtime()
        sleepSkew = lastFromCar - SystemClock.uptimeMillis()
        graceUntil = 0L
    }
    @Volatile private var screen: ScreenLink? = null
    @Volatile private var screenStatus = "…"
    @Volatile private var screenTries = 0
    @Volatile private var top = "-"
    private var stateCount = 0
    // what the car page asked for
    @Volatile private var areaW = 0
    @Volatile private var areaH = 0
    @Volatile private var size = ""
    @Volatile private var scale = "m"
    @Volatile private var fit = true
    /** Shape by app (MCU1, from the car page's settings). */
    @Volatile private var shapeOn = false
    private var shapes = com.xmaci.tesladroid.core.ShapeByApp()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        BlackBox.init(this)
        machine = Machine(Prefs.noViewerSec(this) * 1000L, Prefs.btStopSec(this) * 1000L)
        self = this
        registerReceiver(power, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        startForeground(NOTIF_ID, notification("Запуск… · Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        when (intent?.action) {
            ACTION_STOP -> postCommand(startId, Machine.Ev.Stop("Стоп у сповіщенні · Stop in the notification"))
            else -> {
                var by = intent?.getStringExtra("by") ?: "app"
                // Started by hand (or after the app restarted) while the car is on Bluetooth: count it as the car's start.
                if (by != "bt" && CarLink.carConnectedNow(this)) { BlackBox.add("bt", "car already on Bluetooth"); by = "bt" }
                postCommand(startId, Machine.Ev.Start(by))
            }
        }
        return START_NOT_STICKY
    }

    fun post(ev: Machine.Ev) { handler.post { dispatch(ev) } }

    private fun dispatch(ev: Machine.Ev) {
        val before = machine.phase
        val acts = machine.on(ev)
        if (machine.phase != before || acts.isNotEmpty())
            BlackBox.add("sess", "$ev: ${before.name} → ${machine.phase.name}${if (acts.isEmpty()) "" else " · " + acts.joinToString { it.javaClass.simpleName }}")
        for (a in acts) when (a) {
            is Machine.Act.BringUp -> bringUp(a.by)
            is Machine.Act.TearDown -> tearDown(a.why)
            is Machine.Act.Arm -> { handler.removeCallbacksAndMessages(a.timer); handler.postAtTime({ fired(a.timer, a.ms) }, a.timer, SystemClock.uptimeMillis() + a.ms) }
            is Machine.Act.Disarm -> handler.removeCallbacksAndMessages(a.timer)
            is Machine.Act.Note -> BlackBox.add("sess", a.text)
        }
        updateStatus()
    }

    private fun updateStatus() {
        status = when (machine.phase) {
            Machine.Phase.IDLE -> "Зупинено · Stopped" + if (machine.lastWhy.isNotEmpty()) " — ${machine.lastWhy}" else ""
            Machine.Phase.STARTING -> "Запуск… · Starting…"
            Machine.Phase.WAITING -> "Чекаю на машину · Waiting for the car — ${Prefs.CAR_URL}" + if (linkLine.isNotEmpty()) "\n⚠ $linkLine" else ""
            Machine.Phase.STREAMING -> "У машині · In the car · ${profile.kind}"
            Machine.Phase.STOPPING -> "Зупинка… · Stopping…"
        }
        if (machine.phase != Machine.Phase.IDLE)
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(status))
    }

    // ---------------- bring up / tear down ----------------

    private var tripToken: Any? = null // session handler only
    private var ownsHotspot = false

    private fun bringUp(by: String) {
        invalidateLink()
        tripToken = Any()
        resetUsed = false
        armedForOff = true
        lastResetAt = -45_000L
        healthySince = -1L
        ownsHotspot = false
        hotspotTried = SystemClock.uptimeMillis()
        val fail = { why: String -> dispatch(Machine.Ev.Failed(why)) }
        val lic = License.state(this)
        if (!lic.canStart) return fail("ліцензія · licence: ${(lic as License.State.Expired).why}")
        if (VpnService.prepare(this) != null) return fail("немає дозволу VPN — натисніть Старт у додатку · VPN permission: press Start in the app once")
        val h = HelperClient.ensure(this)
        BlackBox.add("help", h, !HelperClient.ready(this))
        if (!HelperClient.ready(this)) return fail("помічник не запущено — запустіть удома через Wi‑Fi · helper not running: start it at home on Wi‑Fi ($h)")
        // Hotspot: the band for the car seen last time (MCU1 or unknown → 2.4 GHz).
        if (!Net.hotspotOn(this)) {
            val band = CarProfile.of(Prefs.lastCar(this)).band
            HelperClient.hotspot(this, true, band)
            if (Net.waitHotspot(true, 8000, this)) { ownsHotspot = true; Prefs.setHotspotOurs(this, true); BlackBox.add("hot", "hotspot: " + HelperClient.apText(HelperClient.apInfo(this))) }
            else BlackBox.add("hot", "hotspot did not come on — switch it on by hand", true)
        } else BlackBox.add("hot", "hotspot already on")
        CarVpnService.start(this)
        var up = false
        for (i in 0 until 30) { if (CarVpnService.running) { up = true; break }; Thread.sleep(100) }
        if (!up) return fail("адреса для машини · car address: ${CarVpnService.lastError.ifEmpty { "VPN did not start" }}")
        val srv = CarServer({ name -> try { assets.open(name).use { it.readBytes() } } catch (_: Exception) { null } }, this,
            { BlackBox.add("net", it) }, { local -> local == Prefs.CAR_IP || local.startsWith("127.") || local == "::1" || local == "::ffff:127.0.0.1" })
        if (!srv.start()) return fail("сервер · server: ${srv.lastError}")
        server = srv
        handler.postDelayed(tick, 2000)
        BlackBox.add("sess", "ready (by $by): car opens ${Prefs.CAR_URL}")
        dispatch(Machine.Ev.Ready)
    }

    private fun tearDown(why: String) {
        BlackBox.add("sess", "stopping: $why", true)
        invalidateLink()
        synchronized(connectionLock) { mediaOfferNow = null }
        tripToken = null
        handler.removeCallbacks(tick)
        handler.removeCallbacks(retryScreen)
        try { conn?.sendText("${Proto.Car.NOTE} Зупинено · Stopped: $why") } catch (_: Throwable) {}
        retireScreen()
        shapes = com.xmaci.tesladroid.core.ShapeByApp()
        server?.stop(); server = null
        synchronized(connectionLock) { modernViewer = null; conn = null; carConnected = false }
        CarVpnService.stop(this)
        pendingRetry?.let { settleRetry(it) }
        if (ownsHotspot && Prefs.hotspotOurs(this)) { ownsHotspot = false; HelperClient.hotspot(this, false, 0); Prefs.setHotspotOurs(this, false) }
        HelperClient.restore(this)
        BlackBox.save()
        dispatch(Machine.Ev.Stopped)
        finishIfCurrent(handledStartId)
    }

    // ---------------- the car screen ----------------

    private fun wantedScreen(): Triple<Int, Int, Int> {
        val base = profile.screen(areaW, areaH, size, scale, fit)
        if (!shapeActive()) return base
        return com.xmaci.tesladroid.core.ShapeByApp.size(base.first, base.second, base.third, shapes.shape, shapes.video, areaW, areaH)
    }

    private fun shapeActive() = shapeOn && profile.kind == CarKind.MCU1 && !shapes.off

    /** The shape changed: resize the car screen and tell the page (for its 16:9 button). */
    private fun applyShape(why: String) {
        val (w, h, d) = wantedScreen()
        BlackBox.add("shape", "$why → ${shapes.shape}${if (shapes.video) " video" else ""} ${w}x$h@$d")
        screen?.resize(w, h, d)
        sendShape()
    }

    private fun sendShape() {
        val viewer = conn ?: return
        val message = "${Proto.Car.SHAPE} ${if (shapeActive()) shapes.shape else "fixed"} ${if (shapeActive() && shapes.video) 1 else 0}"
        if (Thread.holdsLock(connectionLock)) {
            handler.post { if (viewer === conn) viewer.sendText("${Proto.Car.SHAPE} ${if (shapeActive()) shapes.shape else "fixed"} ${if (shapeActive() && shapes.video) 1 else 0}") }
        } else viewer.sendText(message)
    }

    private fun topChanged(pkg: String, orient: String) {
        if (!shapeActive()) return
        when (val r = shapes.onTop(pkg, orient, SystemClock.uptimeMillis())) {
            is com.xmaci.tesladroid.core.ShapeByApp.Top.Changed -> applyShape("top $pkg $orient")
            is com.xmaci.tesladroid.core.ShapeByApp.Top.Recheck -> handler.postDelayed({ if (topLine == "$pkg $orient") topChanged(pkg, orient) }, r.inMs)
            else -> {}
        }
    }
    @Volatile private var topLine = ""

    private val frameGate = Any()
    private var resetUsed = false
    private var armedForOff = true
    private var lastResetAt = -45_000L
    private var healthySince = -1L
    private var blankSince = -1L
    private var appLaunchUntil = 0L
    private var triedHome = false
    private var restarting = false

    private fun retireScreen() {
        handler.removeCallbacks(autoHome)
        handler.removeCallbacks(retryScreen)
        val old = synchronized(frameGate) {
            val previous = screen
            screen = null
            hub.clear()
            previous
        }
        old?.stop()
        top = "-"
        healthySince = -1L
        appLaunchUntil = 0L
        topLine = ""
        triedHome = false
        restarting = false
        blankSince = -1L
    }

    private fun checkBlank() {
        val now = SystemClock.uptimeMillis()
        if (top != "-" && hub.w > 0 && !hub.dark && carConnected) {
            if (healthySince < 0L) healthySince = now
            if (now - healthySince >= 10_000L) armedForOff = true
        } else healthySince = -1L
        if (tripToken == null || !machine.active || !carConnected ||
            conn == null || screen == null || profile.kind != CarKind.MCU1 ||
            !menuAndroid || top != "-" || !triedHome || !hub.dark) {
            blankSince = -1L
            return
        }
        if (blankSince < 0) blankSince = now
        if (now - blankSince < 16_000L) return
        val elapsed = SystemClock.elapsedRealtime()
        if (resetUsed || elapsed - lastResetAt < 45_000L) return
        lastResetAt = elapsed
        armedForOff = false
        resetUsed = true
        BlackBox.add("scr", "dark samples + empty display after home 16s: recreate once", true)
        retireScreen()
        restarting = true
        screenStatus = "Відновлення екрана"
        handler.postDelayed(retryScreen, 2000)
    }

    private fun ensureScreen() {
        if (restarting) return
        if (!machine.active || areaW == 0) return
        val (w, h, dpi) = wantedScreen()
        val s = screen
        if (s != null) { s.resize(w, h, dpi); return }      // the helper ignores an unchanged size
        screenStatus = "запуск екрана · starting the car screen"
        BlackBox.add("scr", "car screen ${w}x$h@$dpi, ${profile.maxFps} fps max (${profile.kind})")
        lateinit var link: ScreenLink
        link = ScreenLink(this, { px, fw, fh ->
            synchronized(frameGate) { if (screen === link) hub.put(px, fw, fh) }
        }, { line -> handler.post { if (screen === link) onScreenText(line) } },
           { reason -> handler.post { if (screen === link) onScreenEnded(reason) } })
        screen = link
        link.start(w, h, dpi, profile.maxFps)
    }

    /** Opens [c] on the car screen (car page, car home); remembered among the recent apps. */
    private fun launch(c: String) {
        val s = screen ?: return
        blankSince = -1L
        // Starting another app does not prove Home recovered. Wait for a nonempty top.
        triedHome = triedHome || c == com.xmaci.tesladroid.ui.CarHomeActivity.COMPONENT
        appLaunchUntil = if (c == com.xmaci.tesladroid.ui.CarHomeActivity.COMPONENT) 0L
            else SystemClock.uptimeMillis() + 5_000L
        if (top == "-" && appLaunchUntil != 0L) {
            handler.removeCallbacks(autoHome)
            homeEpoch = viewerEpoch
            handler.postAtTime(autoHome, appLaunchUntil)
        }
        s.launch(c)
        BlackBox.add("car", "launch $c")
        if (shapeActive() && shapes.onLaunch(c.substringBefore('/'), SystemClock.uptimeMillis())) applyShape("open ${c.substringBefore('/')}")
        if (c != com.xmaci.tesladroid.ui.CarHomeActivity.COMPONENT) {
            val viewer = conn
            handler.post {
                Apps.addRecent(this, c)
                if (viewer != null && viewer === conn) viewer.sendText(Proto.Car.APPS)
            }
        }
    }

    /** MCU1: the car home on the car screen (drawn by the phone, not by the car's browser). */
    @Volatile private var menuAndroid = false
    @Volatile private var homeSize = "m"

    private fun home(recents: Boolean) {
        com.xmaci.tesladroid.ui.CarHomeActivity.recentMode = recents
        com.xmaci.tesladroid.ui.CarHomeActivity.size = homeSize
        launch(com.xmaci.tesladroid.ui.CarHomeActivity.COMPONENT)
    }

    /** Android app screen chosen, nothing on the car screen for 1.5 s: it comes up by itself. */
    private val autoHome = Runnable { synchronized(connectionLock) { if (homeEpoch == viewerEpoch && (profile.kind != CarKind.MCU1 || !triedHome || !hub.dark) && conn != null && carConnected && top == "-" && menuAndroid && screen != null && machine.active) { BlackBox.add("scr", "empty car screen: car home"); home(false) } } }

    private fun scheduleHome() {
        homeEpoch = viewerEpoch
        handler.postAtTime(autoHome, maxOf(SystemClock.uptimeMillis() + 1500L, appLaunchUntil))
    }

    private fun onScreenText(t: String) {
        when {
            t.startsWith("ok ") -> { screenStatus = "ok"; screenTries = 0; BlackBox.add("scr", t) }
            t.startsWith("top ") -> {
                val p = t.split(' ')
                top = p.getOrNull(1) ?: "-"
                val orient = p.getOrNull(2) ?: "-"
                conn?.sendText("${Proto.Car.TOP} $top")
                BlackBox.add("scr", t)
                if (top != "-") { triedHome = false; blankSince = -1L }
                run {
                    topLine = "$top $orient"; topChanged(top, orient)
                    handler.removeCallbacks(autoHome); if (top == "-") scheduleHome()
                }
            }
            t.startsWith("size ") -> { BlackBox.add("scr", t); handler.postDelayed({ sendState() }, 300) }   // the page reopens its picture at once
            t.startsWith("err") -> { BlackBox.add("scr", t, true); conn?.sendText("${Proto.Car.NOTE} ✗ $t") }
            t.startsWith("multi") || t.startsWith("zoom") -> BlackBox.add("scr", t, !t.endsWith("ok"))     // pinch: every step in the report
            t.startsWith("touch") -> if (!t.endsWith("ok")) BlackBox.add("scr", t, true)
            else -> BlackBox.add("scr", t)
        }
    }

    private fun onScreenEnded(why: String) {
        BlackBox.add("scr", "car screen ended: $why", true)
        retireScreen()
        screenStatus = "✗ $why"
        conn?.sendText("${Proto.Car.NOTE} ✗ Екран авто зупинився · Car screen stopped: $why")
        if (machine.active && screenTries < 3) { screenTries++; handler.postDelayed(retryScreen, 3000) }
    }

    private val retryScreen = Runnable { restarting = false; if (tripToken != null && conn != null) ensureScreen() }

    /** The phone locked with the power key: keep it drawing for the car, darkest; unlocked: brightness back. */
    private val power = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val s = screen ?: return
            val action = i.action
            handler.post {
                if (screen !== s || tripToken == null || !machine.active) return@post
                when (action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        healthySince = -1L
                        if (armedForOff && profile.kind == CarKind.MCU1) {
                            armedForOff = false
                            resetUsed = false
                            blankSince = -1L
                        }
                        s.dim(true)
                        BlackBox.add("scr", "screen off, dim requested, recovery used=$resetUsed")
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        blankSince = -1L
                        s.dim(false)
                        BlackBox.add("scr", "user present, dark=${hub.dark}, empty=${top == "-"}")
                        if (profile.kind == CarKind.MCU1 && carConnected && menuAndroid &&
                            top == "-" && hub.dark && triedHome && SystemClock.uptimeMillis() >= appLaunchUntil) {
                            handler.removeCallbacks(autoHome)
                            home(false)
                        }
                    }
                }
            }
        }
    }

    // ---------------- the car page ----------------

    override fun onOpen(conn: CarServer.Conn) {
        synchronized(connectionLock) {
            markActivity()
            modernViewer = null
            viewerEpoch++
            menuAndroid = false
            this.conn = conn
            mediaOfferNow = null
        }
        conn.sendText("${Proto.Car.VER} ${BlackBox.version(this)}")
    }

    override fun onClose(conn: CarServer.Conn) {
        synchronized(connectionLock) {
            if (this.conn !== conn) return
            modernViewer = null
            this.conn = null
            mediaOfferNow = null
            carConnected = false
            handler.post {
                if (this.conn == null && tripToken != null) dispatch(Machine.Ev.CarClosed)
            }
        }
        BlackBox.add("car", "page disconnected")
    }

    override fun onText(conn: CarServer.Conn, text: String) {
        synchronized(connectionLock) {
            if (this.conn !== conn) return
            markActivity()
        }
        val p = text.split(' ')
        val s = screen
        fun fl(i: Int) = p.getOrNull(i)?.toFloatOrNull() ?: 0f
        when (p[0]) {
            Proto.Car.HELLO, Proto.Car.AREA -> handler.post { hello(conn, p, text) }
            Proto.Car.TOUCH -> s?.touch(p[1], fl(2), fl(3))
            Proto.Car.MULTI -> if (s == null) BlackBox.add("car", "pinch: no car screen") else s.multi(p[1], p.getOrNull(2)?.toIntOrNull() ?: 0, fl(3), fl(4), fl(5), fl(6))
            Proto.Car.KEY -> s?.key(p[1])
            Proto.Car.ZOOM -> s?.zoom(p.getOrNull(1) == "in")
            Proto.Car.LAUNCH -> { val c = p.getOrNull(1) ?: return; handler.post { synchronized(connectionLock) { if (this.conn === conn) launch(c) } } }
            Proto.Car.HOME -> handler.post {
                synchronized(connectionLock) {
                    if (this.conn !== conn) return@post
                    homeSize = p.getOrNull(2) ?: homeSize
                    home(p.getOrNull(1) == "recents")
                }
            }
            Proto.Car.MENU -> handler.post {
                synchronized(connectionLock) {
                    if (this.conn !== conn) return@post
                    menuAndroid = p.getOrNull(1) == "android"
                    homeSize = p.getOrNull(2) ?: homeSize
                    handler.removeCallbacks(autoHome)
                    if (menuAndroid && top == "-" && screen != null) scheduleHome()
                }
                BlackBox.add("car", text)
            }
            Proto.Car.LOAD -> {
                val lag = p.getOrNull(1)?.toIntOrNull() ?: 0
                mjpeg.load(lag)
                if (shapeActive()) handler.post {
                    if (shapes.onLag(lag, SystemClock.uptimeMillis())) {
                        applyShape("page froze twice after a shape change: back to the fixed size")
                        conn.sendText("${Proto.Car.NOTE} Підвисало — повернуто фіксований розмір екрана · Freezing: back to the fixed size")
                    }
                }
            }
            "media" -> mediaKey(conn, text)
            Proto.Car.WIDE -> handler.post { if (shapeActive() && shapes.toggleWide(SystemClock.uptimeMillis())) applyShape("16:9 button") }
            Proto.Car.LOG -> BlackBox.add("car", text.substringAfter(' '), text.contains("⚠"))
            Proto.Car.REPORT -> Thread {
                HelperClient.helperLog(this).lines().filter { it.isNotBlank() }.takeLast(40).forEach { BlackBox.add("help", "  helper: $it") }
                BlackBox.report(this, "from the car · ${profile.kind} · screen $screenStatus")
                conn.sendText("${Proto.Car.NOTE} Звіт збережено в Завантаження на телефоні · Report saved to the phone's Downloads")
            }.start()
        }
    }

    /** hello <proto> <w> <h> <dpr> <size> <scale> <fit 1|0> <ua…>  ·  area <w> <h> <size> <scale> <fit> */
    private fun hello(conn: CarServer.Conn, p: List<String>, text: String) {
        if (this.conn !== conn || tripToken == null) return
        if (p[0] == Proto.Car.HELLO) {
            val ua = p.drop(9).joinToString(" ")
            val kind = CarProfile.kindOf(ua)
            if (kind != CarKind.UNKNOWN) Prefs.setLastCar(this, kind)
            if (kind != profile.kind) {
                profile = CarProfile.of(kind)
                mjpeg.maxFps = profile.maxFps; mjpeg.quality = profile.quality; mjpeg.paced = kind != CarKind.CHROMIUM
                screen?.fps(profile.maxFps)
            }
            areaW = p.getOrNull(2)?.toIntOrNull() ?: 0; areaH = p.getOrNull(3)?.toIntOrNull() ?: 0
            size = p.getOrNull(5) ?: ""; scale = p.getOrNull(6) ?: "m"; fit = p.getOrNull(7) != "0"; shapeOn = p.getOrNull(8) == "1"
            BlackBox.add("car", "page: ${text.take(300)} → ${profile.kind}")
            invalidateLink()
            synchronized(connectionLock) {
                if (this.conn !== conn) return
                modernViewer = if (kind == CarKind.CHROMIUM) conn else null
                carConnected = true
                mediaOfferNow = if (kind == CarKind.CHROMIUM)
                    MediaOffer((100000 + mediaRandom.nextInt(900000)).toString(), false) else null
            }
            learnCar()
            Prefs.setCarSeen(this)
            dispatch(Machine.Ev.CarOpen)
            conn.sendText("${Proto.Car.TOP} $top")
        } else {
            areaW = p.getOrNull(1)?.toIntOrNull() ?: areaW; areaH = p.getOrNull(2)?.toIntOrNull() ?: areaH
            size = p.getOrNull(3) ?: size; scale = p.getOrNull(4) ?: scale; fit = p.getOrNull(5) != "0"
            val was = shapeOn; shapeOn = p.getOrNull(6) == "1"
            if (was && !shapeOn) shapes = com.xmaci.tesladroid.core.ShapeByApp()      // off: fixed again
            BlackBox.add("car", text)
        }
        ensureScreen()
        sendState()
        sendShape()
    }

    private fun sendState() {
        val c = conn ?: return
        val (w, h, dpi) = if (areaW > 0) wantedScreen() else Triple(0, 0, 0)
        val fallback = carConnected && machine.active && triedHome && SystemClock.uptimeMillis() >= appLaunchUntil && blankSince >= 0L && SystemClock.uptimeMillis() - blankSince >= 4000L && top == "-" && hub.dark && profile.kind == CarKind.MCU1 && menuAndroid
        val js = "{\"kind\":\"${profile.kind}\",\"w\":$w,\"h\":$h,\"dpi\":$dpi,\"fw\":${hub.w},\"fh\":${hub.h},\"sizes\":\"${profile.sizes.joinToString(",")}\"," +
            "\"size\":\"${if (size in profile.sizes) size else profile.defaultSize}\",\"scr\":${JSONObject.quote(screenStatus)},\"pageFallback\":$fallback,\"darkGrid\":${hub.dark},${mjpeg.stats()}}"
        c.sendText("${Proto.Car.STATE} $js")
        val offer = synchronized(connectionLock) { if (conn === c) mediaOfferNow else null }
        if (offer != null) c.sendText("media ${offer.code} ${if (offer.enabled) 1 else 0} ${if (offer.enabled) expectedMediaRoute() else "system"}")

        // Into the black box every ~10 s (and the page shows it in ⚙): picture rate, size, encode, car lag.
        if (++stateCount % 5 == 0) BlackBox.add("stat", js.replace("\"", "").take(300))
    }

    /**
     * While waiting for the car (every 6 s): is anything on the hotspot, and is the car address up? Logged when it
     * changes, so a report tells «Tesla not on the phone's Wi‑Fi» from «our link broken» (reports 13.12: the car
     * browser hung with not one request reaching the phone).
     */
    private var waitTicks = 0
    private var hotspotTried = 0L
    @Volatile private var carOnApSince = 0L
    @Volatile private var waitingSince = 0L
    @Volatile private var lastSweep = 0L
    @Volatile private var carHome = false
    private var lastLink = ""
    @Volatile var linkLine = ""
    // Handler owns retry state. Only the read-only observation runs off-thread.
    private var pendingRetry: java.util.concurrent.FutureTask<Boolean>? = null

    private fun observeRetry() {
        val task = java.util.concurrent.FutureTask<Boolean> {
            Net.waitHotspot(true, 8000, this)
        }
        pendingRetry = task
        Thread({
            task.run()
            handler.post { if (self === this) settleRetry(task) }
        }, "hotspot-observer").start()
    }

    private fun settleRetry(task: java.util.concurrent.FutureTask<Boolean>) {
        if (pendingRetry !== task) return
        pendingRetry = null
        val active = try {
            task.get(11, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: java.util.concurrent.ExecutionException) {
            false
        } catch (_: java.util.concurrent.TimeoutException) {
            task.cancel(true)
            false
        }
        if (active) {
            ownsHotspot = true
            Prefs.setHotspotOurs(this, true)
            BlackBox.add("hot", "hotspot retry confirmed")
        } else BlackBox.add("hot", "hotspot retry unconfirmed", true)
    }

    private var linkProbe: Any? = null

    private fun invalidateLink() {
        linkProbe = null
        linkLine = ""
        lastLink = ""
        waitingSince = 0L
        carHome = false
        lastSweep = 0L
        carOnApSince = 0L
    }

    private fun watchLink() {
        val token = tripToken ?: return
        if (linkProbe != null) return
        val probe = Any()
        linkProbe = probe
        var nextWaitingSince = waitingSince
        var nextCarHome = carHome
        var nextLastSweep = lastSweep
        var nextCarOnApSince = carOnApSince
        Thread {
            try {
                val all = HelperClient.neighbours(this)
                val ap = all?.filter { it.onHotspot }
                // The hotspot went off (or was never on): switch it on again while we wait for the car.
                if (ap.isNullOrEmpty() && !Net.hotspotOn(this)) handler.post {
                    if (linkProbe !== probe || conn != null || tripToken !== token || pendingRetry != null || self !== this || machine.phase != Machine.Phase.WAITING ||
                        SystemClock.uptimeMillis() - hotspotTried <= 30_000 || Net.hotspotOn(this)) return@post
                    hotspotTried = SystemClock.uptimeMillis()
                    HelperClient.hotspot(this, true, CarProfile.of(Prefs.lastCar(this)).band)
                    observeRetry()
                }
                val addr = CarVpnService.instance?.carAddressUp() == true
                val carMac = Prefs.carWifiMac(this)
                val now = System.currentTimeMillis()
                // The Tesla is the device with the MAC learnt from its first page; before that, any device on the hotspot
                // (report 17.12: two other devices on the hotspot were taken for the car).
                val car = if (carMac != null) ap?.firstOrNull { it.mac == carMac } else ap?.firstOrNull()
                if (car == null) nextCarOnApSince = 0L else if (nextCarOnApSince == 0L) nextCarOnApSince = now
                if (nextWaitingSince == 0L) nextWaitingSince = now
                // Not on the hotspot after 30 s: is the Tesla on the phone's own Wi‑Fi (home)? There 7.7.7.8 leads to the
                // internet and its browser hangs on a white page (report 17.12: the car joined the hotspot only after 4 min).
                if (car == null && carMac != null && all != null && now - nextWaitingSince > 30_000 && now - nextLastSweep > 60_000) {
                    nextLastSweep = now
                    val station = Net.stationIfaces(this).ifEmpty { all.filter { !it.onHotspot }.map { it.dev }.toSet() }
                    nextCarHome = station.any { dev -> HelperClient.sweep(this, dev)?.any { it.mac == carMac } == true }
                }
                if (car != null) nextCarHome = false
                val silent = nextCarOnApSince > 0 && now - nextCarOnApSince > 20_000 && CarServer.lastConnect < nextCarOnApSince
                val others = (ap ?: emptyList()).filter { it != car }.map { it.ip }
                val dev = when {
                    ap == null -> "hotspot devices ?"
                    car != null -> "Tesla on the hotspot: ${car.ip}" + (if (carMac == null) " (not yet known)" else "") + (if (others.isNotEmpty()) " · others: " + others.joinToString(", ") else "")
                    nextCarHome -> "Tesla on the phone's own Wi‑Fi, not the hotspot" + (if (others.isNotEmpty()) " · on the hotspot: " + others.joinToString(", ") else "")
                    else -> "Tesla not on the hotspot" + (if (others.isNotEmpty()) " · others: " + others.joinToString(", ") else "")
                }
                val line = "car address ${if (addr) "up" else "DOWN"} · $dev" + if (silent) " · car browser sent nothing for ${(now - nextCarOnApSince) / 1000 / 20 * 20}+ s" else ""
                val message = when {
                    nextCarHome -> "Tesla на домашньому Wi‑Fi, а не на роздачі телефона: у Tesla виберіть роздачу або забудьте домашню мережу · Tesla is on your home Wi‑Fi: pick the phone's hotspot in the car"
                    car == null && ap != null -> "Tesla не підключена до роздачі · Tesla not on the hotspot"
                    !addr -> "адреса для машини не працює · car address down"
                    silent -> "Tesla на роздачі, але браузер не відкриває сторінку: відкрийте в ньому будь-який інший сайт, потім знову 7.7.7.8.sslip.io:7777 · Tesla is on the hotspot but its browser is stuck: open any other site, then the address again"
                    else -> "" }
                handler.post {
                    if (linkProbe !== probe || tripToken !== token || self !== this || conn != null) return@post
                    waitingSince = nextWaitingSince
                    carHome = nextCarHome
                    lastSweep = nextLastSweep
                    carOnApSince = nextCarOnApSince
                    linkLine = message
                    if (line != lastLink) {
                        lastLink = line
                        BlackBox.add("link", line, !addr || car == null || silent)
                        updateStatus()
                    }
                }
            } catch (_: Exception) {
                handler.post {
                    if (linkProbe === probe && tripToken === token && self === this && conn == null)
                        BlackBox.add("link", "link observation failed", true)
                }
            } finally {
                handler.post { if (linkProbe === probe) linkProbe = null }
            }
        }.start()
    }

    /** The car's page connected: remember the Tesla's Wi‑Fi MAC so it is told apart from other devices on the hotspot. */
    private fun learnCar() {
        val from = CarServer.lastFrom
        Thread {
            val n = HelperClient.neighbours(this)?.firstOrNull { it.ip == from && it.onHotspot } ?: return@Thread
            if (Prefs.carWifiMac(this) != n.mac) { Prefs.setCarWifiMac(this, n.mac); BlackBox.add("link", "Tesla Wi‑Fi learnt: ${n.mac} (${n.ip})") }
        }.start()
    }

    /**
     * A timer ran out. «No car page» while the car is on our hotspot does not stop the session: the car is here and its
     * browser is just stuck (report 17.12 — after the app restarted, the Bluetooth state was gone and the session
     * stopped, switching the hotspot off under the car).
     */
    private fun fired(t: Machine.Timer, ms: Long) {
        if (t == Machine.Timer.NO_VIEWER && carOnApSince > 0) {
            BlackBox.add("sess", "no car page for ${ms / 1000} s, but the car is on the hotspot: still waiting")
            handler.postAtTime({ fired(t, ms) }, t, SystemClock.uptimeMillis() + ms)
            return
        }
        dispatch(Machine.Ev.Fired(t))
    }

    /** Every 2 s: state to the page (also its heartbeat); a car silent for 10 s is gone (sleep, Wi‑Fi lost). */
    private val tick = object : Runnable {
        override fun run() {
            val c = conn
            if (c != null) {
                val stale = synchronized(connectionLock) {
                    if (conn !== c) return@synchronized false
                    val elapsed = SystemClock.elapsedRealtime()
                    val awake = SystemClock.uptimeMillis()
                    val skew = elapsed - awake
                    if (skew - sleepSkew > 1_000L) graceUntil = awake + 5_000L
                    sleepSkew = skew
                    elapsed - lastFromCar > 10_000L && awake >= graceUntil
                }
                if (stale) { BlackBox.add("car", "page silent 10 s: dropped", true); c.close() }
                else { checkBlank(); sendState() }
            } else { healthySince = -1L; blankSince = -1L; if (++waitTicks % 3 == 0) watchLink() }
            handler.postDelayed(this, 2000)
        }
    }

    override fun onHttp(path: String, sock: Socket, out: OutputStream): Boolean {
        when {
            path == "/video/avc" || path == "/video/hevc" -> {
                val viewer = conn
                if (viewer == null || !viewer.samePeer(sock)) {
                    try { sock.close() } catch (_: Exception) {}
                    return true
                }
                // A browser fetch may race HELLO posted to the session handler.
                val end = android.os.SystemClock.elapsedRealtime() + 1500L
                while (conn === viewer && modernViewer !== viewer && android.os.SystemClock.elapsedRealtime() < end)
                    android.os.SystemClock.sleep(25)
                modern.serve(sock, out, path == "/video/hevc") {
                    conn === viewer && modernViewer === viewer && carConnected && viewer.samePeer(sock)
                }
                return true
            }
            path == "/mjpeg" -> { mjpeg.serve(sock, out) { machine.active }; return true }
            path == "/apps" -> body(out, Apps.allJson(this).toByteArray(), "application/json; charset=utf-8")
            path == "/panel" -> body(out, Apps.panelJson(this).toByteArray(), "application/json; charset=utf-8")
            path.startsWith("/icon/") -> {
                val c = path.removePrefix("/icon/")
                val png = if (c.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+"))) Apps.iconPng(this, c, 96) else null
                if (png == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush() }
                else body(out, png, "image/png", "max-age=86400")
            }
            else -> return false
        }
        try { sock.close() } catch (_: Exception) {}
        return true
    }

    private fun body(out: OutputStream, b: ByteArray, type: String, cache: String = "no-store") {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${b.size}\r\nCache-Control: $cache\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(b); out.flush()
    }

    // ---------------- notification ----------------

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "TeslaDroid", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, SessionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("TeslaDroid")
            .setContentText(text).setOngoing(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Стоп · Stop", stop).build()).build()
    }

    override fun onDestroy() {
        try { unregisterReceiver(power) } catch (_: Exception) {}
        if (self === this) self = null
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        super.onDestroy()
    }
}

/** The hotspot as the phone shows it. */
object Net {
    /**
     * On if an access-point interface has an IPv4 address (names differ by phone). The phone's own Wi‑Fi connection is
     * not the hotspot: on the Pixel 7 the home Wi‑Fi can be wlan1 (report 14.12: «hotspot already on» while the phone
     * was only on the home Wi‑Fi, so the hotspot was never switched on). Only plain wlanN names are checked against
     * it: Android 17 lists the hotspot itself (ap_br_wlan2) as a Wi‑Fi network too (report 16.12: «did not come on»
     * while the car was on it).
     */
    fun hotspotOn(c: android.content.Context? = null): Boolean = probeHotspot(c, true)

    private fun probeHotspot(c: android.content.Context?, allowCache: Boolean, deadline: Long = Long.MAX_VALUE): Boolean {
        // The shell's view first (core/Ifaces: an address and no way to the internet = the hotspot); from the main
        // thread, where no socket may be opened, the last answer of the last 15 s.
        val main = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        if (c != null && !main && SystemClock.uptimeMillis() < deadline) {
            val r = try { com.xmaci.tesladroid.adb.HelperClient.hotspotIface(c) } catch (_: Throwable) { null }
            if (r != null) {
                val name = r.second?.let { "${it.dev} ${it.ip}" } ?: "-"
                if (name != lastIface) { lastIface = name; com.xmaci.tesladroid.core.BlackBox.add("hot", "hotspot interface: " + (r.second?.let { "${it.dev} · ${it.ip}" } ?: "none")) }
                lastIfaceAt = SystemClock.uptimeMillis(); return r.second != null
            }
        }
        if (allowCache && SystemClock.uptimeMillis() - lastIfaceAt < 15_000) return lastIface != "-"
        return appView(c)
    }
    @Volatile private var lastIface = ""
    @Volatile private var lastIfaceAt = -100_000L

    /** The app's own view of the interfaces (fallback when the helper does not answer). */
    private fun appView(c: android.content.Context?): Boolean = try {
        val station = stationIfaces(c)
        java.net.NetworkInterface.getNetworkInterfaces().toList().any { ni ->
            val n = ni.name.lowercase()
            ni.isUp && (n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") || (Regex("wlan[1-9]").matches(n) && n !in station)) &&
                ni.inetAddresses.toList().any { it is java.net.Inet4Address && !it.isLoopbackAddress }
        }
    } catch (_: Exception) { false }

    /** Interfaces of the Wi‑Fi networks the phone is connected to as a client. */
    fun stationIfaces(c: android.content.Context?): Set<String> = try {
        val cm = c?.getSystemService(android.net.ConnectivityManager::class.java) ?: return emptySet()
        @Suppress("DEPRECATION")
        cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
            .mapNotNull { cm.getLinkProperties(it)?.interfaceName?.lowercase() }.toSet()
    } catch (_: Exception) { emptySet() }

    fun waitHotspot(on: Boolean, ms: Long, c: android.content.Context? = null): Boolean {
        val end = SystemClock.uptimeMillis() + ms
        if (ms <= 0) return false
        while (SystemClock.uptimeMillis() < end) {
            val state = probeHotspot(c, allowCache = false, deadline = end)
            val remaining = end - SystemClock.uptimeMillis()
            if (state == on) return true
            if (remaining <= 0L) return false
            Thread.sleep(minOf(200L, remaining))
        }
        // No helper round trip at the boundary. Only a positive local observation.
        return on && appView(c)
    }
}
