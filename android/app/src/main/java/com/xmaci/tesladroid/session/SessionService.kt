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
import com.xmaci.tesladroid.core.PhoneGuard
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
        fun appsChanged() { self?.let { s -> s.handler.post { s.conn?.sendText(Proto.Car.APPS) } } }
    }

    private val thread = HandlerThread("session").apply { start() }
    private val handler = Handler(thread.looper)
    private lateinit var machine: Machine

    private var server: CarServer? = null
    private val hub = FrameHub()
    @Volatile private var profile = CarProfile.UNKNOWN
    private val mjpeg = Mjpeg(hub, profile.maxFps, profile.quality, true)
    /** The start command being worked on (session thread). A newer one may already be waiting: see [finish]. */
    private var handledId = 0
    /** Held for changes of [conn]: they come from the connections' threads. */
    private val connLock = Any()
    @Volatile private var conn: CarServer.Conn? = null
    @Volatile private var lastFromCar = 0L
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
        try { getSystemService(android.os.PowerManager::class.java).addThermalStatusListener(heat) } catch (e: Exception) { BlackBox.add("power", "heat: $e") }
        // «Bluetooth switched off» is not sent to receivers in the manifest: listen for it while a session runs.
        registerReceiver(btOff, IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { startForeground(NOTIF_ID, notification("Запуск… · Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
        catch (e: Exception) { BlackBox.add("sess", "could not start in the foreground: $e", true); stopSelfResult(startId); return START_NOT_STICKY }
        when {
            // Android killed the app in the middle of a trip and starts the service again: go on only if the car is here.
            intent == null -> {
                val here = CarLink.carConnectedNow(this)
                BlackBox.add("sess", "Android restarted the app" + if (here) " while the Tesla is on Bluetooth: starting again" else ", no Tesla here: not starting", true)
                command(startId, if (here) Machine.Ev.Start("bt") else null)
            }
            intent.action == ACTION_STOP -> command(startId, Machine.Ev.Stop("Стоп у сповіщенні · Stop in the notification"))
            else -> {
                var by = intent.getStringExtra("by") ?: "app"
                // Started by hand (or after the app restarted) while the car is on Bluetooth: count it as the car's start.
                if (by != "bt" && CarLink.carConnectedNow(this)) { BlackBox.add("bt", "car already on Bluetooth"); by = "bt" }
                command(startId, Machine.Ev.Start(by))
            }
        }
        return START_STICKY
    }

    private fun command(id: Int, ev: Machine.Ev?) {
        handler.post {
            handledId = id
            val idle = machine.phase == Machine.Phase.IDLE
            if (ev != null) dispatch(ev)
            if (idle && ev !is Machine.Ev.Start) finish()          // nothing to do: no notification left hanging
        }
    }

    /**
     * The session is over. A start that arrived while it was stopping (the Tesla back on Bluetooth) must live: the
     * service used to be stopped with it, and nothing started until the app was opened by hand.
     */
    private fun finish() {
        awake(false)
        if (stopSelfResult(handledId)) stopForeground(STOP_FOREGROUND_REMOVE)
        else BlackBox.add("sess", "a new start is waiting: going on")
    }

    private val wake by lazy { getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TeslaDroid:session").apply { setReferenceCounted(false) } }

    /**
     * The phone's processor stays on for the whole session (its screen may be off). Without this the phone fell asleep
     * while waiting for the car (reports 16–19.12: the helper's «every minute» line missing for 2–7 minutes, on 19.12
     * exactly while the Tesla joined the hotspot and its browser got no answer), and every timer here stood still.
     */
    private fun awake(on: Boolean) { try { if (on) wake.acquire() else if (wake.isHeld) wake.release() } catch (e: Exception) { BlackBox.add("sess", "wake lock: $e", true) } }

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

    private fun bringUp(by: String) {
        awake(true)
        waitingSince = 0L; carHome = false; lastSweep = 0L; carOnApSince = 0L; linkLine = ""; lastLink = ""; screenTries = 0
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
            if (Net.waitHotspot(true, 8000, this)) { Prefs.setHotspotOurs(this, true); BlackBox.add("hot", "hotspot: " + HelperClient.apText(HelperClient.apInfo(this))) }
            else BlackBox.add("hot", "hotspot did not come on — switch it on by hand", true)
        } else BlackBox.add("hot", "hotspot already on")
        CarVpnService.start(this)
        var up = false
        for (i in 0 until 30) { if (CarVpnService.running) { up = true; break }; Thread.sleep(100) }
        if (!up) return fail("адреса для машини · car address: ${CarVpnService.lastError.ifEmpty { "VPN did not start" }}")
        fun newServer() = CarServer({ name -> try { assets.open(name).use { it.readBytes() } } catch (_: Exception) { null } }, this,
            { BlackBox.add("net", it) }, { local -> local == Prefs.CAR_IP || local.startsWith("127.") || local == "::1" || local == "::ffff:127.0.0.1" })
        // The car opens port 7777 only. If another app holds it (TeslaDroid 3 lab, an old copy), starting on the spare
        // ports looked fine here while the car talked to that other app.
        var srv = newServer(); var tries = 0
        while (!(srv.start() && Prefs.CAR_PORT in srv.ports)) {
            val why = srv.lastError
            srv.stop()
            if (++tries >= 8) return fail("порт ${Prefs.CAR_PORT} зайнятий іншим додатком (TeslaDroid 3?) — зупиніть або видаліть його · port ${Prefs.CAR_PORT} is taken by another app: $why")
            Thread.sleep(500); srv = newServer()
        }
        server = srv
        guardTicks = 0; waitFrom = 0L; lowTold = false
        handler.postDelayed(tick, 2000)
        BlackBox.add("sess", "ready (by $by): car opens ${Prefs.CAR_URL}")
        dispatch(Machine.Ev.Ready)
    }

    private fun tearDown(why: String) {
        BlackBox.add("sess", "stopping: $why", true)
        handler.removeCallbacks(tick)
        handler.removeCallbacks(retryScreen)
        try { conn?.sendText("${Proto.Car.NOTE} Зупинено · Stopped: $why") } catch (_: Throwable) {}
        val link = screen; screen = null; link?.stop()        // null first: a last frame of this trip must not stay for the next
        hub.clear()
        shapes = com.xmaci.tesladroid.core.ShapeByApp()
        server?.stop(); server = null
        synchronized(connLock) { conn = null; carConnected = false }
        mjpeg.end()
        CarVpnService.stop(this)
        if (Prefs.hotspotOurs(this)) { HelperClient.hotspot(this, false, 0); Prefs.setHotspotOurs(this, false) }
        HelperClient.restore(this)
        BlackBox.save()
        dispatch(Machine.Ev.Stopped)
        finish()
    }

    // ---------------- the car screen ----------------

    private fun wantedScreen(): Triple<Int, Int, Int> {
        val base = profile.screen(areaW, areaH, size, scale, fit)
        if (!shapeActive()) return base
        return com.xmaci.tesladroid.core.ShapeByApp.size(base.first, base.second, base.third, shapes.shape, shapes.video, areaW, areaH)
    }

    private fun shapeActive() = shapeOn && profile.kind == CarKind.MCU1

    /** The shape changed: resize the car screen and tell the page (for its 16:9 button). */
    private fun applyShape(why: String) {
        val (w, h, d) = wantedScreen()
        BlackBox.add("shape", "$why → ${shapes.shape}${if (shapes.video) " video" else ""} ${w}x$h@$d")
        screen?.resize(w, h, d)
        sendShape()
    }

    private fun sendShape() { conn?.sendText("${Proto.Car.SHAPE} ${if (shapeActive()) shapes.shape else "fixed"} ${if (shapeActive() && shapes.video) 1 else 0}") }

    private fun topChanged(pkg: String, orient: String) {
        if (!shapeActive()) return
        when (val r = shapes.onTop(pkg, orient, SystemClock.uptimeMillis())) {
            is com.xmaci.tesladroid.core.ShapeByApp.Top.Changed -> applyShape("top $pkg $orient")
            is com.xmaci.tesladroid.core.ShapeByApp.Top.Recheck -> handler.postDelayed({ if (topLine == "$pkg $orient") topChanged(pkg, orient) }, r.inMs)
            else -> {}
        }
    }
    @Volatile private var topLine = ""

    private fun ensureScreen() {
        if (!machine.active || areaW == 0) return
        val (w, h, dpi) = wantedScreen()
        val s = screen
        if (s != null) { s.resize(w, h, dpi); return }      // the helper ignores an unchanged size
        screenStatus = "запуск екрана · starting the car screen"
        BlackBox.add("scr", "car screen ${w}x$h@$dpi, ${fpsNow()} fps max (${profile.kind})")
        hub.clear()          // the last picture of an earlier car screen is not this one's
        homeRetry.reset(SystemClock.uptimeMillis())
        var me: ScreenLink? = null
        val link = ScreenLink(this, { px, fw, fh -> if (screen === me) hub.put(px, fw, fh) }, { t -> if (screen === me) onScreenText(t) }, { why -> if (screen === me) onScreenEnded(why) })
        me = link
        screen = link
        link.start(w, h, dpi, fpsNow()); applyRate()
    }

    /** Opens [c] on the car screen (car page, car home); remembered among the recent apps. */
    private fun launch(c: String) {
        val s = screen ?: return
        s.launch(c)
        homeRetry.opening(SystemClock.uptimeMillis(), c != com.xmaci.tesladroid.ui.CarHomeActivity.COMPONENT)
        BlackBox.add("car", "launch $c")
        if (shapeActive() && shapes.onLaunch(c.substringBefore('/'), SystemClock.uptimeMillis())) applyShape("open ${c.substringBefore('/')}")
        if (c != com.xmaci.tesladroid.ui.CarHomeActivity.COMPONENT) { Apps.addRecent(this, c); conn?.sendText(Proto.Car.APPS) }
    }

    /** MCU1: the car home on the car screen (drawn by the phone, not by the car's browser). */
    @Volatile private var menuAndroid = false
    @Volatile private var homeSize = "m"

    private val homeRetry = com.xmaci.tesladroid.core.HomeRetry()

    private fun home(recents: Boolean) {
        com.xmaci.tesladroid.ui.CarHomeActivity.recentMode = recents
        com.xmaci.tesladroid.ui.CarHomeActivity.size = homeSize
        launch(com.xmaci.tesladroid.ui.CarHomeActivity.COMPONENT)
    }

    /** Android app screen chosen, nothing on the car screen for 1.5 s: it comes up by itself. */
    private val autoHome = Runnable { if (top == "-" && menuAndroid && screen != null && machine.active) { BlackBox.add("scr", "empty car screen: car home"); home(false) } }

    private fun onScreenText(t: String) {
        when {
            t.startsWith("ok ") -> { screenStatus = "ok"; screenTries = 0; BlackBox.add("scr", t) }
            t.startsWith("src ") -> source = t.drop(4).replace(' ', '/')          // pictures a second of the app itself / every which one is taken
            t.startsWith("top ") -> {
                val p = t.split(' ')
                top = p.getOrNull(1) ?: "-"
                val orient = p.getOrNull(2) ?: "-"
                conn?.sendText("${Proto.Car.TOP} $top")
                BlackBox.add("scr", t)
                handler.post {
                    homeRetry.top(p.getOrNull(1) ?: "-", SystemClock.uptimeMillis())
                    topLine = "$top $orient"; topChanged(top, orient)
                    handler.removeCallbacks(autoHome); if (top == "-") handler.postDelayed(autoHome, 1500)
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
        screen = null
        screenStatus = "✗ $why"
        conn?.sendText("${Proto.Car.NOTE} ✗ Екран авто зупинився · Car screen stopped: $why")
        // Three quick tries, then a slow one for as long as the car is here (the helper may come back).
        if (machine.active) { screenTries++; handler.removeCallbacks(retryScreen); handler.postDelayed(retryScreen, if (screenTries <= 3) 3000 else 10_000) }
    }

    private val retryScreen = Runnable { if (conn != null && screen == null) ensureScreen() }

    private val btOff = CarBtReceiver()

    /** The phone locked with the power key: keep it drawing for the car, darkest; unlocked: brightness back. */
    private val power = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val s = screen ?: return
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> { s.dim(true); BlackBox.add("scr", "phone locked: kept awake, dimmed") }
                Intent.ACTION_USER_PRESENT -> s.dim(false)
            }
        }
    }

    // ---------------- the car page ----------------

    override fun onOpen(conn: CarServer.Conn) {
        synchronized(connLock) { this.conn = conn; lastFromCar = SystemClock.uptimeMillis() }
        conn.sendText("${Proto.Car.VER} ${BlackBox.version(this)}")
        server?.ports?.filter { it != Prefs.CAR_PORT }?.let { conn.sendText("${Proto.Car.PORTS} ${it.joinToString(" ")}") }
    }

    override fun onClose(conn: CarServer.Conn) {
        synchronized(connLock) { if (this.conn !== conn) return; this.conn = null; carConnected = false }
        BlackBox.add("car", "page disconnected")
        post(Machine.Ev.CarClosed)
    }

    override fun onText(conn: CarServer.Conn, text: String) {
        if (this.conn !== conn) return              // a page already replaced by a newer one
        lastFromCar = SystemClock.uptimeMillis()
        mjpeg.heard(text == Proto.Car.PING)
        val p = text.split(' ')
        val s = screen
        fun fl(i: Int) = p.getOrNull(i)?.toFloatOrNull() ?: 0f
        when (p[0]) {
            Proto.Car.HELLO, Proto.Car.AREA -> handler.post { hello(conn, p, text) }
            Proto.Car.TOUCH -> s?.touch(p[1], fl(2), fl(3))
            Proto.Car.MULTI -> if (s == null) BlackBox.add("car", "pinch: no car screen") else s.multi(p[1], p.getOrNull(2)?.toIntOrNull() ?: 0, fl(3), fl(4), fl(5), fl(6))
            Proto.Car.KEY -> s?.key(p[1])
            Proto.Car.ZOOM -> s?.zoom(p.getOrNull(1) == "in")
            Proto.Car.LAUNCH -> { val c = p.getOrNull(1) ?: return; handler.post { launch(c) } }
            Proto.Car.HOME -> handler.post { homeSize = p.getOrNull(2) ?: homeSize; home(p.getOrNull(1) == "recents") }
            Proto.Car.MENU -> handler.post { menuAndroid = p.getOrNull(1) == "android"; homeSize = p.getOrNull(2) ?: homeSize; BlackBox.add("car", text) }
            Proto.Car.LOAD -> {
                val lag = p.getOrNull(1)?.toIntOrNull() ?: 0
                mjpeg.load(lag); applyRate()
            }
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
        // The page may be gone by now (it reloads right after opening): its «hello» must not mark the car as connected,
        // or the session counts as streaming for ever and the car address is never repaired.
        synchronized(connLock) { if (this.conn !== conn) return; if (p[0] == Proto.Car.HELLO) carConnected = true }
        if (p[0] == Proto.Car.HELLO) {
            mjpeg.newPage()
            val ua = p.drop(9).joinToString(" ")
            val kind = CarProfile.kindOf(ua)
            if (CarLink.carConnectedNow(this)) Prefs.setLastCar(this, kind)      // the linked Tesla is here: this is its page
            if (kind != profile.kind) {
                profile = CarProfile.of(kind)
                mjpeg.quality = profile.quality; mjpeg.paced = kind != CarKind.CHROMIUM
                applyFps()
            }
            areaW = p.getOrNull(2)?.toIntOrNull() ?: 0; areaH = p.getOrNull(3)?.toIntOrNull() ?: 0
            size = p.getOrNull(5) ?: ""; scale = p.getOrNull(6) ?: "m"; fit = p.getOrNull(7) != "0"; shapeOn = p.getOrNull(8) == "1"
            BlackBox.add("car", "page: ${text.take(300)} → ${profile.kind}")
            linkLine = ""; lastLink = ""; waitingSince = 0L; carHome = false; learnCar(conn.ip)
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
        val js = "{\"kind\":\"${profile.kind}\",\"w\":$w,\"h\":$h,\"dpi\":$dpi,\"fw\":${hub.w},\"fh\":${hub.h},\"sizes\":\"${profile.sizes.joinToString(",")}\"," +
            "\"size\":\"${if (size in profile.sizes) size else profile.defaultSize}\",\"scr\":${JSONObject.quote(screenStatus)},${mjpeg.stats()}}"
        c.sendText("${Proto.Car.STATE} $js")
        // Into the black box every ~10 s (and the page shows it in ⚙): picture rate, size, encode, car lag.
        if (++stateCount % 5 == 0) BlackBox.add("stat", js.replace("\"", "").take(300) + " src:$source," + mjpeg.detail())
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
    /** One look at a time: a sweep of the home Wi‑Fi takes longer than the 6 s between looks. */
    private val looking = java.util.concurrent.atomic.AtomicBoolean(false)
    private var vpnTried = -100_000L
    private fun watchLink() {
        if (!looking.compareAndSet(false, true)) return
        Thread { try { look() } catch (e: Exception) { BlackBox.add("link", "look: $e", true) } finally { looking.set(false) } }.start()
    }

    private fun look() {
            val all = HelperClient.neighbours(this)
            val ap = all?.filter { it.onHotspot }
            // The hotspot went off (or was never on): switch it on again while we wait for the car.
            if (machine.phase == Machine.Phase.WAITING && ap.isNullOrEmpty() && !Net.hotspotOn(this) && SystemClock.uptimeMillis() - hotspotTried > 30_000) {
                hotspotTried = SystemClock.uptimeMillis()
                HelperClient.hotspot(this, true, CarProfile.of(Prefs.lastCar(this)).band)
                val on = Net.waitHotspot(true, 8000, this)
                if (on && !machine.active) { HelperClient.hotspot(this, false, 0); return }       // stopped meanwhile: do not leave it on
                if (on) { Prefs.setHotspotOurs(this, true); BlackBox.add("hot", "hotspot was off — switched on: " + HelperClient.apText(HelperClient.apInfo(this)), true) }
                else BlackBox.add("hot", "hotspot was off and did not come on — switch it on by hand", true)
            }
            var addr = CarVpnService.running && CarVpnService.instance?.carAddressUp() == true
            // The car address went away (another VPN app, Android stopped the service): put it back while we wait.
            if (!addr && machine.phase == Machine.Phase.WAITING && SystemClock.uptimeMillis() - vpnTried > 30_000 && VpnService.prepare(this) == null) {
                vpnTried = SystemClock.uptimeMillis()
                CarVpnService.start(this)
                for (i in 0 until 30) { if (CarVpnService.running) break; Thread.sleep(100) }
                addr = CarVpnService.running
                BlackBox.add("vpn", "car address was down — ${if (addr) "put back" else "could not put it back: ${CarVpnService.lastError}"}", true)
            }
            val carMac = Prefs.carWifiMac(this)
            val now = System.currentTimeMillis()
            // The Tesla is the device with the MAC learnt from its first page; before that, any device on the hotspot
            // (report 17.12: two other devices on the hotspot were taken for the car).
            val car = if (carMac != null) ap?.firstOrNull { it.mac == carMac } else ap?.firstOrNull()
            if (car == null) carOnApSince = 0L else if (carOnApSince == 0L) carOnApSince = now
            if (waitingSince == 0L) waitingSince = now
            // Not on the hotspot after 30 s: is the Tesla on the phone's own Wi‑Fi (home)? There 7.7.7.8 leads to the
            // internet and its browser hangs on a white page (report 17.12: the car joined the hotspot only after 4 min).
            if (car == null && carMac != null && all != null && now - waitingSince > 30_000 && now - lastSweep > 60_000) {
                lastSweep = now
                val station = Net.stationIfaces(this).ifEmpty { all.filter { !it.onHotspot }.map { it.dev }.toSet() }
                carHome = station.any { dev -> HelperClient.sweep(this, dev)?.any { it.mac == carMac } == true }
            }
            if (car != null) carHome = false
            val silent = carOnApSince > 0 && now - carOnApSince > 20_000 && CarServer.lastConnect < carOnApSince
            val others = (ap ?: emptyList()).filter { it != car }.map { it.ip }
            val dev = when {
                ap == null -> "hotspot devices ?"
                car != null -> "Tesla on the hotspot: ${car.ip}" + (if (carMac == null) " (not yet known)" else "") + (if (others.isNotEmpty()) " · others: " + others.joinToString(", ") else "")
                carHome -> "Tesla on the phone's own Wi‑Fi, not the hotspot" + (if (others.isNotEmpty()) " · on the hotspot: " + others.joinToString(", ") else "")
                else -> "Tesla not on the hotspot" + (if (others.isNotEmpty()) " · others: " + others.joinToString(", ") else "")
            }
            val line = "car address ${if (addr) "up" else "DOWN"} · $dev" + if (silent) " · car browser sent nothing for ${(now - carOnApSince) / 1000 / 20 * 20}+ s" else ""
            linkLine = when {
                carHome -> "Tesla на домашньому Wi‑Fi, а не на роздачі телефона: у Tesla виберіть роздачу або забудьте домашню мережу · Tesla is on your home Wi‑Fi: pick the phone's hotspot in the car"
                car == null && ap != null -> "Tesla не підключена до роздачі · Tesla not on the hotspot"
                !addr -> "адреса для машини не працює · car address down"
                silent -> "Tesla на роздачі, але браузер не відкриває сторінку: відкрийте в ньому будь-який інший сайт, потім знову 7.7.7.8.sslip.io:7777 · Tesla is on the hotspot but its browser is stuck: open any other site, then the address again"
                else -> "" }
            if (line != lastLink) { lastLink = line; BlackBox.add("link", line, !addr || car == null || silent); handler.post { updateStatus() } }
    }

    /** The car's page connected: remember the Tesla's Wi‑Fi MAC so it is told apart from other devices on the hotspot. */
    private fun learnCar(from: String) {
        Thread {
            // Another Tesla (a friend's): do not forget the Wi‑Fi of the linked one.
            if (Prefs.carBtMac(this) != null && Prefs.carWifiMac(this) != null && !CarLink.carConnectedNow(this)) return@Thread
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

    /** Every 2 s: state to the page (also its heartbeat); a silent car is gone (sleep, Wi‑Fi lost). MCU1's browser can
     * hang for 7–10 s and go on by itself (report 30.12): it gets longer, or a hang costs a new connection too. */
    private fun silentMs() = if (profile.kind == CarKind.MCU1) 20_000L else 10_000L

    private val tick = object : Runnable {
        override fun run() {
            val c = conn
            if (c != null) {
                if (SystemClock.uptimeMillis() - lastFromCar > silentMs()) { BlackBox.add("car", "page silent ${silentMs() / 1000} s: dropped", true); c.close() }
                else {
                    // The page answers every second, yet its browser takes no picture (report 01.01 18:56: not one in 15 s):
                    // that stream is dead. End it: the page hears «no stream» and opens a new one.
                    val stuck = mjpeg.stuckMs()
                    if (stuck > 6000 && SystemClock.uptimeMillis() - lastFromCar < 2500) {
                        BlackBox.add("car", "the browser takes no picture for ${stuck / 1000} s but the page answers: stream closed", true)
                        mjpeg.end()
                    }
                    applyRate(); sendState()
                    if (menuAndroid && screen != null && screenStatus == "ok" && homeRetry.due(SystemClock.uptimeMillis())) { BlackBox.add("scr", "car screen still empty: car home again", true); home(false) }
                }
            } else if (++waitTicks % 3 == 0) watchLink()
            if (machine.phase != Machine.Phase.WAITING) waitFrom = 0L else if (waitFrom == 0L) waitFrom = SystemClock.uptimeMillis()
            if (guardTicks++ % 15 == 0) guard()
            if (machine.active) handler.postDelayed(this, 2000)
        }
    }

    // ---------------- battery and heat ----------------

    @Volatile private var thermal = 0
    private var waitFrom = 0L
    private var guardTicks = 0
    private var lowTold = false
    private val heat = android.os.PowerManager.OnThermalStatusChangedListener { s -> handler.post { heatChanged(s) } }

    private fun fpsNow() = PhoneGuard.fps(profile.maxFps, thermal)
    private fun applyFps() { mjpeg.maxFps = fpsNow(); applyRate() }

    private var ratedScreen: ScreenLink? = null
    private var rated = 0.0
    @Volatile private var source = "?"
    /** Tell the helper the rate the car can take now: it picks the pictures (see FrameClock). */
    @Synchronized private fun applyRate() {
        val s = screen ?: return; val r = mjpeg.fps()
        if (s === ratedScreen && r == rated) return
        ratedScreen = s; rated = r; s.fps(r)
    }

    private fun heatChanged(s: Int) {
        if (s == thermal) return
        val was = fpsNow(); thermal = s; applyFps()
        BlackBox.add("power", "phone heat level $s: at most ${fpsNow()} fps", s >= 3)
        if (fpsNow() < was && s >= 3) conn?.sendText("${Proto.Car.NOTE} Телефон гарячий — менше кадрів, поки охолоне · Phone is hot: fewer frames until it cools down")
    }

    /** Every 30 s: warn about a low battery; do not run it flat waiting for a car that is not opening the page. */
    private fun guard() {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val raw = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val level = if (raw < 0) -1 else raw * 100 / scale
        val plugged = i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
        if (guardTicks % 150 == 1) BlackBox.add("power", "battery $level%${if (plugged) ", charging" else ""} · ${i.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10} °C · heat level $thermal")
        if (!PhoneGuard.low(level, plugged)) lowTold = false
        else if (!lowTold && conn?.sendText("${Proto.Car.NOTE} Батарея телефона $level% — підключіть зарядку · Phone battery $level%: plug it in") == true) lowTold = true
        if (waitFrom > 0 && PhoneGuard.stopWaiting(level, plugged, SystemClock.uptimeMillis() - waitFrom))
            dispatch(Machine.Ev.Stop("батарея $level%, машина не відкрила сторінку · battery $level%, no car page"))
    }

    override fun onHttp(path: String, sock: Socket, out: OutputStream, cors: String): Boolean {
        when {
            path == "/mjpeg" -> { mjpeg.serve(sock, out) { machine.active }; return true }
            path == "/apps" -> body(out, Apps.allJson(this).toByteArray(), "application/json; charset=utf-8", cors)
            path == "/panel" -> body(out, Apps.panelJson(this).toByteArray(), "application/json; charset=utf-8", cors)
            path.startsWith("/icon/") -> {
                val c = path.removePrefix("/icon/")
                val png = if (c.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+"))) Apps.iconPng(this, c, 96) else null
                if (png == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush() }
                else body(out, png, "image/png", cors, "max-age=86400")
            }
            else -> return false
        }
        try { sock.close() } catch (_: Exception) {}
        return true
    }

    private fun body(out: OutputStream, b: ByteArray, type: String, cors: String, cache: String = "no-store") {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${b.size}\r\nCache-Control: $cache\r\n${cors}Connection: close\r\n\r\n".toByteArray())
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
        try { unregisterReceiver(btOff) } catch (_: Exception) {}
        try { getSystemService(android.os.PowerManager::class.java).removeThermalStatusListener(heat) } catch (_: Exception) {}
        awake(false)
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
    fun hotspotOn(c: android.content.Context? = null): Boolean {
        // The shell's view first (core/Ifaces: an address and no way to the internet = the hotspot); from the main
        // thread, where no socket may be opened, the last answer of the last 15 s.
        val main = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        if (c != null && !main) {
            val r = try { com.xmaci.tesladroid.adb.HelperClient.hotspotIface(c) } catch (_: Throwable) { null }
            if (r != null) {
                val name = r.second?.let { "${it.dev} ${it.ip}" } ?: "-"
                if (name != lastIface) { lastIface = name; com.xmaci.tesladroid.core.BlackBox.add("hot", "hotspot interface: " + (r.second?.let { "${it.dev} · ${it.ip}" } ?: "none")) }
                lastIfaceAt = SystemClock.uptimeMillis(); return r.second != null
            }
        }
        if (SystemClock.uptimeMillis() - lastIfaceAt < 15_000) return lastIface != "-"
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
        while (SystemClock.uptimeMillis() < end) { if (hotspotOn(c) == on) return true; Thread.sleep(200) }
        return false
    }
}
