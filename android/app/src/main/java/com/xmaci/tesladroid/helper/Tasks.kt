package com.xmaci.tesladroid.helper

import android.content.ComponentName
import android.os.Bundle

/** Apps' tasks (IActivityTaskManager as the shell user): which app is on top, bring back, close. */
object Tasks {
    private val atm: Any? by lazy {
        try { Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) } catch (_: Throwable) { null }
    }

    private fun tasks(): List<Any> = try {
        val a = atm!!
        val m = a.javaClass.methods.filter { it.name == "getTasks" }.minByOrNull { it.parameterTypes.size }!!
        var firstInt = true
        val args = m.parameterTypes.map<Class<*>, Any?> { t ->
            when (t) {
                Int::class.javaPrimitiveType -> if (firstInt) { firstInt = false; 100 } else -1
                Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }.toTypedArray()
        @Suppress("UNCHECKED_CAST")
        (m.invoke(a, *args) as? List<Any>) ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    private fun field(ti: Any, f: String): Any? = try { ti.javaClass.getField(f).get(ti) } catch (_: Throwable) { null }

    private fun windowingMode(ti: Any): Int = try {
        val cfg = field(ti, "configuration")!!
        val wc = cfg.javaClass.getField("windowConfiguration").get(cfg)!!
        wc.javaClass.getMethod("getWindowingMode").invoke(wc) as Int
    } catch (_: Throwable) { 0 }

    /** Package on top of [displayId] (not a picture-in-picture window), or null when the screen is empty. */
    fun top(displayId: Int): String? = tasks().firstOrNull { ti ->
        field(ti, "displayId") == displayId && (field(ti, "isVisible") as? Boolean ?: true) && windowingMode(ti) != 2
    }?.let { (field(it, "topActivity") as? ComponentName)?.packageName }

    /**
     * The orientation [pkg]'s top activity asks for right now (YouTube asks for landscape or NOSENSOR in full
     * screen), from `dumpsys activity activities <pkg>`; "?" if unknown.
     */
    fun orientation(pkg: String): String = try {
        val pr = ProcessBuilder("dumpsys", "activity", "activities", pkg).redirectErrorStream(true).start()
        val line = pr.inputStream.bufferedReader().useLines { seq -> seq.firstOrNull { it.contains("requestedOrientation=") } }
        pr.destroy()
        line?.substringAfter("requestedOrientation=")?.trim()?.substringBefore(' ') ?: "?"
    } catch (_: Throwable) { "?" }

    private fun findTask(pkg: String): Int? = tasks().firstOrNull { ti ->
        (field(ti, "baseActivity") as? ComponentName)?.packageName == pkg || (field(ti, "topActivity") as? ComponentName)?.packageName == pkg
    }?.let { field(it, "taskId") as? Int }

    /** Brings [pkg]'s running task to [displayId], full screen (what the recents screen does: no unlock asked). */
    fun resume(pkg: String, displayId: Int): String? = try {
        findTask(pkg)?.let { id ->
            val o = android.app.ActivityOptions.makeBasic()
            o.javaClass.getMethod("setLaunchDisplayId", Int::class.javaPrimitiveType).invoke(o, displayId)
            try { o.javaClass.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType).invoke(o, 1) } catch (_: Throwable) {}
            atm!!.javaClass.getMethod("startActivityFromRecents", Int::class.javaPrimitiveType, Bundle::class.java).invoke(atm, id, o.toBundle())
            "resumed $pkg"
        }
    } catch (t: Throwable) { HelperMain.log("resume $pkg: ${Shell.why(t)}"); null }

    /** Removes [pkg]'s tasks, like swiping it away in recent apps. */
    fun close(pkg: String): String {
        var n = 0
        try {
            val rm = atm!!.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType)
            while (n < 5) { val id = findTask(pkg) ?: break; if (rm.invoke(atm, id) != true) break; n++ }
        } catch (_: Throwable) {}
        return if (n > 0) "$pkg closed" else "$pkg not running"
    }
}
