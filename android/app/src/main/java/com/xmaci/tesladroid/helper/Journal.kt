package com.xmaci.tesladroid.helper

import java.io.File

/**
 * Every phone setting the helper changes is written here BEFORE it is changed, with its old value. The value is
 * put back when the change ends (screen closed, hotspot off, Stop) — and also when a helper starts and finds
 * entries left by one that died or by a reboot. Keys: "pip:<pkg>", "bright", "ap", "global:<name>", "mute".
 */
object Journal {
    private val file = File("/data/local/tmp/tesladroid-journal.txt")
    private val map = LinkedHashMap<String, String>()
    private var loaded = false

    @Synchronized private fun load() {
        if (loaded) return
        loaded = true
        try { if (file.exists()) file.readLines().forEach { l -> val i = l.indexOf(' '); if (i > 0) map[l.substring(0, i)] = l.substring(i + 1) } }
        catch (_: Exception) {}
    }

    @Synchronized private fun save() {
        try { if (map.isEmpty()) file.delete() else file.writeText(map.entries.joinToString("\n") { "${it.key} ${it.value}" }) }
        catch (_: Exception) {}
    }

    /** Remembers [old] for [key] unless already remembered (a second change must not save our own value). */
    @Synchronized fun keep(key: String, old: String) { load(); if (!map.containsKey(key)) { map[key] = old; save() } }

    @Synchronized fun has(key: String): Boolean { load(); return map.containsKey(key) }

    /** Removes and returns the entries whose key starts with [prefix]. */
    @Synchronized fun take(prefix: String): Map<String, String> {
        load()
        val out = map.filterKeys { it.startsWith(prefix) }
        out.keys.forEach { map.remove(it) }
        if (out.isNotEmpty()) save()
        return out
    }

    @Synchronized fun keys(): List<String> { load(); return map.keys.toList() }

    /** Puts back everything; returns a line for the log, or null if nothing was left. */
    fun restoreAll(): String? {
        val r = ArrayList<String>()
        restorePip()?.let { r += it }
        Phone.undim()?.let { r += it }
        restoreGlobals()?.let { r += it }
        take("ap").values.firstOrNull()?.let { r += SoftAp.restore(it) }
        legacy()?.let { r += it }
        return if (r.isEmpty()) null else "restored: " + r.joinToString(", ")
    }

    fun restorePip(): String? {
        val e = take("pip:")
        for ((k, v) in e) Sh.run("appops", "set", k.removePrefix("pip:"), "PICTURE_IN_PICTURE", v)
        return if (e.isEmpty()) null else "picture-in-picture (${e.size})"
    }

    fun restoreGlobals(): String? {
        val e = take("global:")
        for ((k, v) in e) {
            val name = k.removePrefix("global:")
            if (v == "null" || v.isBlank()) Sh.run("settings", "delete", "global", name) else Sh.run("settings", "put", "global", name, v)
        }
        return if (e.isEmpty()) null else "settings (${e.size})"
    }

    /** Files left by v1 helpers (0.x/1.x): picture-in-picture and animations. */
    private fun legacy(): String? {
        var n = 0
        val pip = File("/data/local/tmp/tesladroid-pip.txt")
        try { if (pip.exists()) { pip.readLines().forEach { l -> l.split(' ').takeIf { it.size == 2 }?.let { Sh.run("appops", "set", it[0], "PICTURE_IN_PICTURE", it[1]); n++ } }; pip.delete() } } catch (_: Exception) {}
        val trip = File("/data/local/tmp/tesladroid-trip.txt")
        try {
            if (trip.exists()) {
                trip.readLines().forEach { l ->
                    val i = l.indexOf(' '); if (i <= 0) return@forEach
                    val k = l.substring(0, i); val v = l.substring(i + 1)
                    when {
                        k.startsWith("g:") -> { val name = k.removePrefix("g:"); if (v == "null" || v.isBlank()) Sh.run("settings", "delete", "global", name) else Sh.run("settings", "put", "global", name, v); n++ }
                        k == "notifmute" -> { Sh.run("cmd", "audio", "adj-unmute", "5"); n++ }
                        k == "ap" -> { SoftAp.restore(v); n++ }
                    }
                }
                trip.delete()
            }
        } catch (_: Exception) {}
        return if (n == 0) null else "old helper leftovers ($n)"
    }
}

/** Shell commands, run as the shell user. */
object Sh {
    private val killer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "sh-timeout").apply { isDaemon = true } }

    /** At most 20 s: a hung «am start» or «dumpsys» would otherwise hold up touches or the app watch for good. */
    fun run(vararg cmd: String): String = try {
        val pr = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val kill = killer.schedule({ pr.destroyForcibly(); HelperMain.log("timeout: ${cmd.joinToString(" ").take(80)}") }, 20, java.util.concurrent.TimeUnit.SECONDS)
        try { pr.inputStream.bufferedReader().readText().trim().also { pr.waitFor() } } finally { kill.cancel(false) }
    } catch (_: Exception) { "" }
}
