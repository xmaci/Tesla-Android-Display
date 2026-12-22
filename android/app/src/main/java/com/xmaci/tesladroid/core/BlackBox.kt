package com.xmaci.tesladroid.core

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The black box: the last 30 minutes of events from the phone, the helper and the car page, in one ring.
 * Saved to a file every 30 s and on important events (survives a crash). A report = this log saved to
 * Downloads plus the share sheet.
 */
object BlackBox {
    private const val KEEP_MS = 30 * 60 * 1000L
    private const val MAX_LINES = 6000
    private const val FILE = "blackbox.log"

    private class Line(val at: Long, val text: String)
    private val lines = ArrayDeque<Line>()
    // Not SimpleDateFormat: add() runs on many threads at once, and a shared one garbles times or throws — in the
    // session thread that would have taken the app down.
    private val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.US)
    internal fun stamp(ms: Long): String = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).format(fmt)
    @Volatile private var ctx: Context? = null
    @Volatile private var lastSave = 0L
    @Volatile private var dirty = false

    @Synchronized fun init(c: Context) {
        if (ctx != null) return
        ctx = c.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val at = e.stackTrace.take(6).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                add("crash", "${t.name}: ${e.javaClass.simpleName} ${e.message} @ $at", true)
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
        val f = File(c.filesDir, FILE)
        val cutoff = System.currentTimeMillis() - KEEP_MS
        try { if (f.exists()) f.readLines().forEach { l -> val at = l.substringBefore('\t').toLongOrNull() ?: return@forEach; if (at >= cutoff) lines.addLast(Line(at, l.substringAfter('\t'))) } }
        catch (_: Exception) {}
        add("app", "start ${version(c)} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
    }

    fun version(c: Context): String = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }

    fun add(tag: String, msg: String, important: Boolean = false) {
        val now = System.currentTimeMillis()
        val text = "${stamp(now)} ${tag.padEnd(5)} ${if (important) "⚠ " else ""}${msg.replace('\n', ' ').take(500)}"
        android.util.Log.i("TeslaDroid", text)
        synchronized(this) {
            lines.addLast(Line(now, text))
            while (lines.size > MAX_LINES || (lines.isNotEmpty() && now - lines.first().at > KEEP_MS)) lines.removeFirst()
            dirty = true
        }
        if (important || SystemClock.uptimeMillis() - lastSave > 30_000) save()
    }

    @Synchronized fun save() {
        val c = ctx ?: return
        if (!dirty) return
        lastSave = SystemClock.uptimeMillis(); dirty = false
        try {
            val tmp = File(c.filesDir, "$FILE.tmp")
            tmp.bufferedWriter().use { w -> for (l in lines) w.write("${l.at}\t${l.text}\n") }
            tmp.renameTo(File(c.filesDir, FILE))
        } catch (_: Exception) {}
    }

    @Synchronized fun tail(n: Int): List<String> = lines.toList().takeLast(n).map { it.text }

    @Synchronized private fun text(): String = lines.joinToString("\n") { it.text }

    /** Saves a report to Downloads; returns a share Intent for it, or null. [extra] goes on top. */
    fun report(c: Context, extra: String): Intent? {
        add("app", "report saved", true)
        val name = "TeslaDroid-report-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        val body = "TeslaDroid ${version(c)} report · ${Date()}\n$extra\n\n— last 30 min —\n${text()}\n"
        return try {
            val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "text/plain") }
            val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            c.contentResolver.openOutputStream(uri)?.use { it.write(body.toByteArray()) }
            Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Надіслати звіт · Send report")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) { null }
    }
}
