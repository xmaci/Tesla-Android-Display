package com.xmaci.tesladroid.session

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import com.xmaci.tesladroid.core.BlackBox
import com.xmaci.tesladroid.core.Prefs

/**
 * Start in the car by Bluetooth. The phone is linked once to the Tesla's Bluetooth through Android's companion
 * device pairing; then Android itself tells us when the car connects or goes away ([CarPresenceService]), and a
 * linked companion app may start its services from the background.
 */
object CarLink {
    const val REQ_LINK = 41
    const val REQ_BT = 42
    const val REQ_BT_ON = 43

    /** Bluetooth on? (Linking finds nothing with it off — report 13.12: nothing happened, Bluetooth was off.) */
    fun bluetoothOn(c: Context): Boolean = try { c.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true } catch (_: Exception) { false }

    private fun cdm(c: Context) = c.getSystemService(CompanionDeviceManager::class.java)

    /** Choose the Tesla among the phone's paired devices (Tesla-like names first), or search nearby. */
    @android.annotation.SuppressLint("MissingPermission")
    fun link(a: Activity) {
        if (a.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT); return
        }
        if (!bluetoothOn(a)) {
            BlackBox.add("bt", "link: Bluetooth is off — asking to turn it on")
            try { a.startActivityForResult(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ON) }   // then link() again
            catch (_: Exception) { android.widget.Toast.makeText(a, "Увімкніть Bluetooth · Turn on Bluetooth", android.widget.Toast.LENGTH_LONG).show() }
            return
        }
        val bonded = try { a.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices?.toList() ?: emptyList() } catch (_: Exception) { emptyList() }
        val tesla = Regex("tesla|model ?[s3xy]", RegexOption.IGNORE_CASE)
        val list = bonded.map { (it.name ?: it.address) to it.address }.sortedWith(compareBy({ !tesla.containsMatchIn(it.first) }, { it.first.lowercase() }))
        val items = list.map { "${it.first}  (${it.second.takeLast(5)})" } + "🔍 Шукати поблизу · Search nearby"
        AlertDialog.Builder(a).setTitle("Оберіть свою Tesla · Choose your Tesla")
            .setItems(items.toTypedArray()) { _, i -> associate(a, list.getOrNull(i)?.second) }
            .setNegativeButton("Скасувати · Cancel", null).show()
    }

    private fun associate(a: Activity, mac: String?) {
        val req = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().apply { if (mac != null) setAddress(mac) }.build())
            .setSingleDevice(mac != null).build()
        cdm(a).associate(req, a.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(sender: IntentSender) {
                try { a.startIntentSenderForResult(sender, REQ_LINK, null, 0, 0, 0) } catch (e: Exception) { BlackBox.add("bt", "link: ${e.message}", true) }
            }
            override fun onAssociationCreated(info: AssociationInfo) { linked(a, info) }
            override fun onFailure(error: CharSequence?) { BlackBox.add("bt", "link failed: $error", true) }
        })
    }

    fun onResult(c: Context, data: Intent?) {
        data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)?.let { linked(c, it) }
    }

    private fun linked(c: Context, info: AssociationInfo) {
        val mac = info.deviceMacAddress?.toString()?.uppercase() ?: return
        val name = info.displayName?.toString()?.takeIf { it.isNotBlank() } ?: mac
        cdm(c).myAssociations.filter { it.id != info.id }.forEach { unobserve(c, it); try { cdm(c).disassociate(it.id) } catch (_: Exception) {} }
        Prefs.setCarBt(c, name, mac)
        @Suppress("DEPRECATION")
        try { cdm(c).startObservingDevicePresence(mac) } catch (e: Exception) { BlackBox.add("bt", "observe failed: ${e.message}", true) }
        BlackBox.add("bt", "linked to $name")
    }

    private fun unobserve(c: Context, info: AssociationInfo) {
        @Suppress("DEPRECATION")
        try { info.deviceMacAddress?.toString()?.let { cdm(c).stopObservingDevicePresence(it) } } catch (_: Exception) {}
    }

    fun unlink(c: Context) {
        cdm(c).myAssociations.forEach { unobserve(c, it); try { cdm(c).disassociate(it.id) } catch (_: Exception) {} }
        Prefs.setCarBt(c, null, null)
        BlackBox.add("bt", "unlinked")
    }

    @Volatile var btHere = false
        private set

    /**
     * Is the linked Tesla connected over Bluetooth right now? For a start after the app restarted (the in-memory flag is
     * gone then). Uses BluetoothDevice.isConnected (hidden, read by reflection); false if it can't tell.
     */
    fun carConnectedNow(c: Context): Boolean = try {
        val mac = Prefs.carBtMac(c)
        val dev = c.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(mac)
        dev != null && dev.javaClass.getMethod("isConnected").invoke(dev) == true
    } catch (_: Throwable) { false }

    /** [src]: who told us — the companion presence (cdm) or the system Bluetooth broadcast (acl/adapter). Both may come. */
    fun carHere(c: Context, src: String = "cdm") {
        BlackBox.init(c)
        val dup = btHere && SessionService.phase != Machine.Phase.IDLE
        btHere = true
        if (dup) { BlackBox.add("bt", "car Bluetooth connected ($src, already known)"); SessionService.event(c, Machine.Ev.BtBack); return }
        BlackBox.add("bt", "car Bluetooth connected ($src)")
        try { SessionService.start(c, "bt") } catch (e: Exception) { BlackBox.add("bt", "could not start: $e", true) }
    }
    fun carGone(c: Context, src: String = "cdm") {
        BlackBox.init(c)
        val known = !btHere; btHere = false
        BlackBox.add("bt", "car Bluetooth gone ($src${if (known) ", already known" else ""})")
        SessionService.event(c, Machine.Ev.BtGone)   // the machine takes it once
    }
}

/** Android calls this when the linked car's Bluetooth connects or goes away. */
class CarPresenceService : CompanionDeviceService() {
    override fun onDeviceAppeared(associationInfo: AssociationInfo) { CarLink.carHere(this) }
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) { CarLink.carGone(this) }
    @Deprecated("old API, still called on some versions") override fun onDeviceAppeared(address: String) { CarLink.carHere(this) }
    @Deprecated("old API, still called on some versions") override fun onDeviceDisappeared(address: String) { CarLink.carGone(this) }
}

/**
 * Backup for [CarPresenceService]: the system's own Bluetooth broadcasts (allowed for manifest receivers). After
 * airplane mode on → off Android sent no companion event at all (report 19.12 16:16), so nothing started.
 */
class CarBtReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        @Suppress("DEPRECATION")
        val dev = try { i.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)?.address } catch (_: Throwable) { null }
        val state = i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
        when (com.xmaci.tesladroid.core.BtEvent.decide(i.action, dev, Prefs.carBtMac(c), state)) {
            com.xmaci.tesladroid.core.BtEvent.Kind.HERE -> CarLink.carHere(c, "acl")
            com.xmaci.tesladroid.core.BtEvent.Kind.GONE -> CarLink.carGone(c, if (dev == null) "Bluetooth off" else "acl")
            null -> {}
        }
    }
}
