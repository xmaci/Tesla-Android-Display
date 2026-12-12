package com.xmaci.tesladroid

import android.app.Activity
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.VpnService
import android.util.Log

/**
 * Start in the car by Bluetooth: the phone is linked once to the Tesla's Bluetooth (Android's companion
 * device pairing — the system dialog «Allow TeslaDroid to …»). Then Android itself tells us when the car is
 * connected or gone (CarPresenceService), and a linked companion app may start its services from the
 * background (Android 14+ forbids that otherwise).
 *  - car connected  → like Start: hotspot, car link, car screen (needs the helper and the VPN consent once);
 *  - car gone       → everything stops after 2 minutes, unless it comes back.
 */
object CarLink {
    private const val TAG = "TeslaDroid"
    private const val PREFS = "tesladroid"
    const val REQ_LINK = 41

    fun linkedName(ctx: Context): String? = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("car_bt_name", null)

    private fun cdm(ctx: Context) = ctx.getSystemService(CompanionDeviceManager::class.java)

    /** Shows the system list of Bluetooth devices; the result comes back in onActivityResult([REQ_LINK]). */
    fun link(a: Activity) {
        val req = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().build())
            .setSingleDevice(false)
            .build()
        cdm(a).associate(req, a.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(sender: IntentSender) {
                try { a.startIntentSenderForResult(sender, REQ_LINK, null, 0, 0, 0) } catch (e: Exception) { Log.w(TAG, "link", e) }
            }
            override fun onAssociationCreated(info: AssociationInfo) { linked(a, info) }
            override fun onFailure(error: CharSequence?) {
                DiagLog.add("bt", "link failed: $error", important = true)
            }
        })
    }

    /** From onActivityResult: the association the person chose. */
    fun onResult(ctx: Context, data: Intent?) {
        val info = data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java) ?: return
        linked(ctx, info)
    }

    private fun linked(ctx: Context, info: AssociationInfo) {
        val mac = info.deviceMacAddress?.toString()?.uppercase() ?: return
        val name = info.displayName?.toString()?.takeIf { it.isNotBlank() } ?: mac
        // Only one car: drop an earlier link.
        cdm(ctx).myAssociations.filter { it.id != info.id }.forEach { unobserve(ctx, it); try { cdm(ctx).disassociate(it.id) } catch (_: Exception) {} }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("car_bt_name", name).putString("car_bt_mac", mac).apply()
        @Suppress("DEPRECATION")
        try { cdm(ctx).startObservingDevicePresence(mac) } catch (e: Exception) { DiagLog.add("bt", "observe failed: ${e.message}", important = true) }
        DiagLog.add("bt", "linked to $name")
    }

    private fun unobserve(ctx: Context, info: AssociationInfo) {
        @Suppress("DEPRECATION")
        try { info.deviceMacAddress?.toString()?.let { cdm(ctx).stopObservingDevicePresence(it) } } catch (_: Exception) {}
    }

    fun unlink(ctx: Context) {
        cdm(ctx).myAssociations.forEach { unobserve(ctx, it); try { cdm(ctx).disassociate(it.id) } catch (_: Exception) {} }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("car_bt_name").remove("car_bt_mac").apply()
        DiagLog.add("bt", "unlinked")
    }

    /** The car's Bluetooth connected: start like the Start button, if everything is ready for it. */
    fun carHere(ctx: Context) {
        val app = ctx.applicationContext
        DiagLog.init(app)
        StreamService.cancelBtStop(app)
        if (StreamService.running) { DiagLog.add("bt", "car connected — already running"); return }
        Thread {
            val why = when {
                !License.state(app).canStart -> "licence"
                VpnService.prepare(app) != null -> "VPN permission not given yet (press Start once)"
                Helper.ping(app) == null -> "helper not running (start it at home on Wi‑Fi)"
                else -> null
            }
            if (why != null) { DiagLog.add("bt", "car connected — not started: $why", important = true); return@Thread }
            DiagLog.add("bt", "car connected — starting")
            if (!HotspotCtl.isOn()) HotspotCtl.switch(app, true, true, backTo = null)
            CarVpnService.start(app)
            StreamService.startWithHelper(app)
        }.start()
    }

    /** The car's Bluetooth is gone: stop in 2 minutes unless it comes back. */
    fun carGone(ctx: Context) {
        DiagLog.init(ctx.applicationContext)
        DiagLog.add("bt", "car disconnected — stopping in ${TripPrefs.label(TripPrefs.btStopSec(ctx))} unless it comes back")
        StreamService.btGone(ctx.applicationContext)
    }
}

/** Android calls this when the linked car's Bluetooth connects or disconnects. */
class CarPresenceService : CompanionDeviceService() {
    override fun onDeviceAppeared(associationInfo: AssociationInfo) { CarLink.carHere(this) }
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) { CarLink.carGone(this) }
    @Deprecated("old API, still called on some versions")
    override fun onDeviceAppeared(address: String) { CarLink.carHere(this) }
    @Deprecated("old API, still called on some versions")
    override fun onDeviceDisappeared(address: String) { CarLink.carGone(this) }
}
