package com.xmaci.tesladroid.adb

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import com.xmaci.tesladroid.core.BlackBox
import com.xmaci.tesladroid.core.Prefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Restarts the helper by itself after a reboot: on Wi‑Fi, if the helper is not running, switch Wireless
 * debugging on, start the helper with the saved pairing, and put Wireless debugging back as it was.
 * (In the car there is no Wi‑Fi: the helper must already run from home.) Needs WRITE_SECURE_SETTINGS.
 */
class AutoStartJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "auto-helper") { try { run(this) } catch (_: Throwable) {}; jobFinished(params, false) }
        return true
    }
    override fun onStopJob(params: JobParameters) = true

    companion object {
        fun schedule(c: Context) {
            val js = c.getSystemService(JobScheduler::class.java) ?: return
            val cn = ComponentName(c, AutoStartJob::class.java)
            try {
                js.schedule(JobInfo.Builder(4301, cn).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setPeriodic(15 * 60 * 1000L).setPersisted(true).build())
                js.schedule(JobInfo.Builder(4302, cn).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setPersisted(true).build())
            } catch (_: Throwable) {}
        }

        fun canAutoStart(c: Context) = c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

        @Synchronized fun run(c: Context): String {
            BlackBox.init(c)
            val r = attempt(c)
            Prefs.setAutoHelperLine(c, SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date()) + " " + r)
            BlackBox.add("help", "auto start: $r")
            return r
        }

        private fun attempt(c: Context): String {
            if (HelperClient.ready(c)) return "вже працює · already running"
            if (!Prefs.paired(c)) return "не сполучено · not paired"
            if (!canAutoStart(c)) return "немає дозволу — запустіть помічника вручну раз · start the helper by hand once"
            val cr = c.contentResolver
            // Android forgets a pairing unused for 7 days; 0 = never.
            try { if (Settings.Global.getLong(cr, "adb_allowed_connection_time", -1L) != 0L) Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L) } catch (_: Throwable) {}
            val was = Settings.Global.getInt(cr, "adb_wifi_enabled", 0)
            try {
                if (was == 0) { Settings.Global.putInt(cr, "adb_wifi_enabled", 1); Thread.sleep(3500) }
                return HelperClient.ensure(c)
            } finally {
                if (was == 0) { Thread.sleep(1500); try { Settings.Global.putInt(cr, "adb_wifi_enabled", 0) } catch (_: Throwable) {} }
            }
        }
    }
}

/** After a reboot or an app update: schedule the auto start. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == Intent.ACTION_BOOT_COMPLETED || i.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            AutoStartJob.schedule(c)
            // After an app update a running older helper upgrades itself (no Wi‑Fi needed).
            if (i.action == Intent.ACTION_MY_PACKAGE_REPLACED) thread {
                BlackBox.init(c)
                if (HelperClient.version(c) in 3 until com.xmaci.tesladroid.core.Proto.HELPER_VERSION) BlackBox.add("help", HelperClient.ensure(c))
                // Updated while the car waits: carry on (report 17.12 — the update stopped the session, the phone took
                // no connection and the car browser stayed white).
                if (com.xmaci.tesladroid.session.CarLink.carConnectedNow(c)) {
                    BlackBox.add("sess", "app updated while the Tesla is on Bluetooth: starting again")
                    try { com.xmaci.tesladroid.session.SessionService.start(c, "bt") } catch (e: Exception) { BlackBox.add("sess", "could not start after the update: $e", true) }
                }
            }
        }
    }
}
