package com.xmaci.tesladroid.helper

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Android's hidden APIs as the shell user (uid 2000), by reflection — the technique of scrcpy (Apache-2.0):
 * a system Context that says it is com.android.shell, a DisplayManager made on it, and input injection.
 */
object Shell {
    private const val SHELL_PKG = "com.android.shell"
    private const val SHELL_UID = 2000

    val context: Context by lazy {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        try { at.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true) } catch (_: Throwable) {}
        // Android 12+: getSystemContext() needs a ConfigurationController (scrcpy Workarounds).
        try {
            val cc = Class.forName("android.app.ConfigurationController")
            val ctl = cc.getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal")).apply { isAccessible = true }.newInstance(thread)
            at.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(thread, ctl)
        } catch (_: Throwable) {}
        val sys = at.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(thread) as Context
        object : ContextWrapper(sys) {
            override fun getPackageName(): String = SHELL_PKG
            override fun getOpPackageName(): String = SHELL_PKG
            override fun getAttributionSource(): AttributionSource = AttributionSource.Builder(SHELL_UID).setPackageName(SHELL_PKG).build()
            override fun getApplicationContext(): Context = this
        }
    }

    val displayManager: DisplayManager by lazy {
        DisplayManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context)
    }

    /**
     * A system manager made from the system context calls its service as package "android" from uid 2000;
     * Tethering and Wi‑Fi refuse that mismatch (error 14). They read the caller from mContext at each call.
     */
    fun asShell(manager: Any) {
        var c: Class<*>? = manager.javaClass
        while (c != null) {
            try { c.getDeclaredField("mContext").apply { isAccessible = true }.set(manager, context); return }
            catch (_: NoSuchFieldException) { c = c.superclass }
        }
    }

    private val inputManager: Any by lazy {
        try { Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)!! }
        catch (_: Throwable) { android.hardware.input.InputManager::class.java.getDeclaredMethod("getInstance").invoke(null)!! }
    }
    private val injectMethod: Method by lazy { inputManager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType) }
    private val setDisplayId: Method by lazy { InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType) }

    /** Sends [ev] to [displayId], without waiting for the app to handle it. */
    fun inject(ev: InputEvent, displayId: Int): Boolean = try {
        setDisplayId.invoke(ev, displayId)
        injectMethod.invoke(inputManager, ev, 0) as Boolean
    } catch (_: Throwable) { false }

    fun key(code: Int, displayId: Int): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        var ok = true
        for (a in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val ev = KeyEvent(now, now, a, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            ok = inject(ev, displayId) && ok
        }
        return ok
    }

    /** The keyboard of apps on [displayId] opens there, not on the phone (scrcpy --display-ime-policy=local). */
    fun imeLocal(displayId: Int): String = try {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window") as android.os.IBinder
        val wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, b)!!
        wm.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, displayId, 0)
        "keyboard on the car screen"
    } catch (e: Throwable) { "keyboard: ${why(e)}" }

    /** Runs [block] on the main looper and waits up to [ms]; false on timeout. */
    fun onMain(ms: Long, block: () -> Unit): Boolean {
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { try { block() } catch (t: Throwable) { HelperMain.log("main: ${why(t)}") } finally { latch.countDown() } }
        return latch.await(ms, TimeUnit.MILLISECONDS)
    }

    fun why(t: Throwable): String {
        val c = (t as? InvocationTargetException)?.targetException ?: t
        return "${c.javaClass.simpleName} ${c.message ?: ""}".trim().take(200)
    }
}

/** The phone itself while the car screen runs: kept awake, and darkest when locked with the power key. */
object Phone {
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    /**
     * Android stops drawing every display, the car screen too, when the phone sleeps: a screen wake lock held by
     * the shell user keeps it drawing while the car screen exists.
     */
    @Suppress("DEPRECATION")
    @Synchronized fun keepAwake(on: Boolean): String = try {
        if (on && wakeLock == null) {
            val pm = Shell.context.getSystemService(android.os.PowerManager::class.java)
            wakeLock = pm.newWakeLock(android.os.PowerManager.SCREEN_DIM_WAKE_LOCK, "tesladroid:car").also { it.acquire() }
            "phone kept awake"
        } else if (!on) { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null; "phone may sleep" }
        else "phone kept awake"
    } catch (t: Throwable) { "keep awake: ${Shell.why(t)}" }

    /** Is the phone's screen on? Android draws no display — the car screen neither — while it is off. */
    fun interactive(): Boolean = try { Shell.context.getSystemService(android.os.PowerManager::class.java).isInteractive } catch (_: Throwable) { true }

    /**
     * The car screen needs the phone awake. A screen wake lock keeps a screen that is on from going off, but does not
     * turn on one that is already off — the phone lying locked in a pocket when the car connected (report 18.12:
     * YouTube played and took touches, yet not one frame for the car, which kept showing the last picture). So a
     * sleeping phone is woken here, locked as it was, at the lowest brightness.
     */
    fun wakeIfAsleep(): String? = if (interactive()) null else dim()

    // ---- the car screen's own sleep timer ----
    // The car screen is a display group of its own with its own «screen timeout»: with nobody touching it, Android put
    // it to sleep after the phone's timeout (60 s) although the phone itself was awake — the app on it stopped and the
    // car showed a blank picture (reports 13–19.12: «top -» 60 s after the start, 35 KB frames → 3 KB, and the car home
    // opened again stayed invisible). As scrcpy --keep-active does: tell Android every 4 s that this display is in use.
    private val power: Any by lazy {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "power") as android.os.IBinder
        Class.forName("android.os.IPowerManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, b)!!
    }
    private val INT = Int::class.javaPrimitiveType
    private val LONG = Long::class.javaPrimitiveType

    /** «Somebody uses display [id]»: its sleep timer starts again. Null = ok, else what went wrong. */
    fun keepActive(id: Int): String? = try {
        power.javaClass.getMethod("userActivity", INT, LONG, INT, INT).invoke(power, id, android.os.SystemClock.uptimeMillis(), 0, 0); null
    } catch (t: Throwable) { Shell.why(t) }

    /** Is display [id] awake? Null if this Android can't say (before 14). */
    fun displayAwake(id: Int): Boolean? = try { power.javaClass.getMethod("isDisplayInteractive", INT).invoke(power, id) as Boolean } catch (_: Throwable) { null }

    /** Display [id] fell asleep all the same: wake it (Android 15+ by its id, else a wake key sent to it). */
    fun wakeDisplay(id: Int): String {
        val m = power.javaClass.methods.firstOrNull { it.name == "wakeUpWithDisplayId" && it.parameterTypes.size == 5 }
        val by = try {
            if (m == null) "no wakeUpWithDisplayId" else { m.invoke(power, android.os.SystemClock.uptimeMillis(), 2 /* APPLICATION */, "tesladroid", "com.android.shell", id); "by id" }
        } catch (t: Throwable) { Shell.why(t) }
        if (displayAwake(id) == true) return "woken ($by)"
        val key = Shell.key(KeyEvent.KEYCODE_WAKEUP, id)
        return "wake: $by, key ${if (key) "ok" else "refused"}"
    }

    /** Locked with the power key: wake it (it stays locked) at the lowest brightness. */
    @Synchronized fun dim(): String {
        // Somebody is just trying to unlock it (pressed the power key on the dark screen): on, and bright.
        if (SystemClock.uptimeMillis() - touchedAt < 5000) { undim(); val w = Shell.key(KeyEvent.KEYCODE_WAKEUP, 0); watchHands(); return "phone in hand: screen on, not dimmed (wake ${if (w) "ok" else "refused"})" }
        val woke = Shell.key(KeyEvent.KEYCODE_WAKEUP, 0)
        if (!Journal.has("bright")) Journal.keep("bright",
            Sh.run("settings", "get", "system", "screen_brightness_mode") + " " + Sh.run("settings", "get", "system", "screen_brightness"))
        Sh.run("settings", "put", "system", "screen_brightness_mode", "0")
        Sh.run("settings", "put", "system", "screen_brightness", "1")
        watchHands()
        return "phone dimmed (wake ${if (woke) "ok" else "refused"})"
    }

    // ---- a hand on the dimmed phone ----
    // Dimmed to the lowest, its lock screen could not be read: neither the digits nor the place for the finger (02.01).
    // So while it is locked and dimmed the helper listens to the phone's own touchscreen and keys (the car's touches
    // don't come that way): the first touch or press gives the brightness back, 30 s without one dims it again.
    @Volatile private var touchedAt = -1_000_000L
    private var hands: Thread? = null
    private var lockSaid = ""
    /** Android 17 gives the shell user no true answer the usual way (device test A13): the window manager's own state then. */
    private fun locked(): Boolean {
        val k = try { Shell.context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked.toString() } catch (t: Throwable) { Shell.why(t) }
        if (k == "true") return true
        val w = Regex("\\bshowing=(true|false)").find(Sh.run("dumpsys", "window", "policy"))?.groupValues?.get(1) ?: "?"
        val said = "$k / $w"; if (said != lockSaid) { lockSaid = said; HelperMain.log("locked? keyguard: $k · window: $w") }
        return w == "true"
    }

    @Synchronized private fun watchHands() {
        if (hands?.isAlive == true) return
        hands = Thread({ try { listen() } catch (t: Throwable) { HelperMain.log("hands: ${Shell.why(t)}") } }, "hands").apply { isDaemon = true; start() }
    }

    private fun listen() {
        val fds = (java.io.File("/dev/input").listFiles()?.map { it.path } ?: (0..15).map { "/dev/input/event$it" }).filter { it.contains("event") }.mapNotNull { p ->
            try { android.system.Os.open(p, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NONBLOCK, 0) } catch (_: Throwable) { null }
        }
        if (fds.isEmpty()) { HelperMain.log("hands: no input device can be read"); return }
        try {
            val polls = fds.map { f -> android.system.StructPollfd().apply { fd = f; events = android.system.OsConstants.POLLIN.toShort() } }.toTypedArray()
            val b = ByteArray(24 * 64); var bright = false; var askAt = 0L
            while (wakeLock != null) {
                android.system.Os.poll(polls, 500)
                var hand = false
                for (p in polls) {
                    if (p.revents.toInt() and android.system.OsConstants.POLLIN == 0) continue
                    val n = try { android.system.Os.read(p.fd, b, 0, b.size) } catch (_: android.system.ErrnoException) { 0 }
                    if (com.xmaci.tesladroid.core.Hands.touched(b, n)) hand = true
                }
                val now = SystemClock.uptimeMillis()
                if (hand) {
                    touchedAt = now
                    if (!bright) { bright = true; val r = undim(); if (!interactive()) Shell.key(KeyEvent.KEYCODE_WAKEUP, 0); HelperMain.log("phone in hand: ${r ?: "nothing"} back") }
                }
                if (now - askAt > 2000) { askAt = now; if (!Journal.has("bright") && !locked()) { HelperMain.log("phone unlocked: brightness as it was"); return } }
                if (bright && now - touchedAt > 30_000) { 
                    bright = false
                    // Not once the session has ended: its end has just given the brightness back, for good.
                    synchronized(this) { if (wakeLock != null) HelperMain.log("phone left alone, still locked: ${dim()}") }
                }
            }
        } finally { fds.forEach { try { android.system.Os.close(it) } catch (_: Throwable) {} } }
    }

    /** Brightness back as it was; null if it was not changed. */
    @Synchronized fun undim(): String? {
        val v = Journal.take("bright")["bright"] ?: return null
        val (mode, level) = v.split(' ').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
        if (level.toIntOrNull() != null) Sh.run("settings", "put", "system", "screen_brightness", level)
        if (mode.toIntOrNull() != null) Sh.run("settings", "put", "system", "screen_brightness_mode", mode)
        return "brightness"
    }
}
