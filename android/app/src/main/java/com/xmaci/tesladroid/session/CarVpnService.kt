package com.xmaci.tesladroid.session

import com.xmaci.tesladroid.core.BlackBox
import com.xmaci.tesladroid.core.Prefs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.system.OsConstants

/**
 * Puts a non-private address (default 7.7.7.8/32) on a TUN interface.
 *
 * Only that one /32 is routed into the tunnel and other traffic bypasses it, so the
 * phone's own internet is untouched. The car reaches the address over the hotspot
 * (the phone is its gateway) and Linux delivers those packets locally to sockets
 * bound to 0.0.0.0 — no packet forwarding and no root needed.
 */
class CarVpnService : VpnService() {

    companion object {
        private const val TAG = "TeslaDroid"
        private const val CHANNEL = "vpn"
        private const val NOTIF_ID = 2
        /** Second tunnel's address; it becomes the active VPN instead of the car address. */
        private const val HELPER_IP = "192.168.229.230"

        @Volatile var running = false
            private set
        @Volatile var address: String = ""
            private set
        @Volatile var lastError: String = ""
            private set
        /** How many times the tunnels were re-created after a network change (diagnostics). */
        @Volatile var rebuilds = 0
            private set
        @Volatile var instance: CarVpnService? = null

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, CarVpnService::class.java))
        }

        /** VpnService is bound by the system; closing the fd is what tears the tunnel down. */
        fun stop(ctx: Context) {
            instance?.shutdown()
            ctx.stopService(Intent(ctx, CarVpnService::class.java))
        }
    }

    @Volatile private var tun: ParcelFileDescriptor? = null      // car address, e.g. 7.7.7.8
    @Volatile private var tun2: ParcelFileDescriptor? = null     // helper tunnel that becomes the active VPN

    private val main = Handler(Looper.getMainLooper())
    private var netCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var ready = false        // ignore the callbacks fired right after registering

    /** Re-creates both tunnels; posted with a delay so a burst of network events causes one rebuild. */
    private val rebuild = Runnable {
        if (instance !== this || !running) return@Runnable
        val original = tun ?: return@Runnable
        val helper = tun2 ?: return@Runnable
        // A car that is streaming fine proves the link works; don't cut it for a harmless blip.
        if (SessionService.carConnected) return@Runnable
        // Car address still on an interface that is up: the link is fine, leave it alone (rebuilding
        // while the car reconnects to the hotspot only makes it miss the address).
        if (carAddressUp()) { BlackBox.add("vpn", "network changed — car link still up, kept"); return@Runnable }
        synchronized(this) {
            if (instance !== this || !running || tun !== original || tun2 !== helper ||
                SessionService.carConnected) return@synchronized
            Log.i(TAG, "network changed — rebuilding car link")
            BlackBox.add("vpn", "network changed — rebuilding car link", important = true)
            rebuilds++
            establish()
        }
    }

    /**
     * Is the car address on a live tunnel? Asked of the system's VPN networks, with our own tunnel as the fallback:
     * the interface list apps get (NetworkInterface) does not show it on Android 16/17, so this always said «down»
     * (reports 14–16.12: «car address DOWN» while the car was streaming) and every network change rebuilt the
     * tunnels — exactly when the car joined the hotspot, so its first requests were lost and the car browser hung.
     */
    fun carAddressUp(): Boolean = try {
        val ip = Prefs.CAR_IP
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val bySystem = cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true &&
                cm.getLinkProperties(n)?.linkAddresses?.any { it.address.hostAddress == ip } == true
        }
        bySystem || (tun?.fileDescriptor?.valid() == true && tun2?.fileDescriptor?.valid() == true)
    } catch (_: Throwable) { tun?.fileDescriptor?.valid() == true && tun2?.fileDescriptor?.valid() == true }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
        }
        try {
            // Only real networks (Wi‑Fi, mobile), not our own tunnels — rebuilding must not trigger itself.
            cm.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), cb)
            netCb = cb
        } catch (t: Throwable) { Log.w(TAG, "network callback", t) }
        main.postDelayed({ ready = true }, 3000)
    }

    private fun failedStart(reason: String): Boolean {
        shutdown()
        lastError = reason
        stopSelf()
        return false
    }

    @Synchronized
    private fun changed() {
        if (!ready || instance !== this || !running) return
        main.removeCallbacks(rebuild)
        main.postDelayed(rebuild, 2000)
    }

    /**
     * Two tunnels, as NavMirror does (MIT, github.com/ShineCharon/NavMirror):
     *
     * Android drops packets that arrive on another interface (the hotspot) but are addressed
     * to the *active* VPN's own address. Establishing a second interface makes that one the
     * active VPN; the first interface stays up with the car address as an ordinary local
     * address, so the car's packets are delivered to our 0.0.0.0 server.
     * Nothing is read from the tunnels; the phone's own traffic is untouched (allowBypass,
     * /32 routes only).
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return if (establish()) START_STICKY else START_NOT_STICKY
    }

    @Synchronized
    private fun establish(): Boolean {
        val ip = Prefs.CAR_IP
        try {
            shutdown()
            tun = Builder()
                .setSession("TeslaDroid · car link")
                .addAddress(ip, 32)
                .addRoute(ip, 32)
                .setMtu(1500)
                .allowBypass()
                .allowFamily(OsConstants.AF_INET)
                .allowFamily(OsConstants.AF_INET6)
                .establish()
            if (tun == null) return failedStart("Car VPN unavailable")
            tun2 = Builder()
                .setSession("TeslaDroid · helper")
                .addAddress(HELPER_IP, 32)
                .addRoute(HELPER_IP, 32)
                .setMtu(1500)
                .allowBypass()
                .allowFamily(OsConstants.AF_INET)
                .establish()
            if (tun2 == null) return failedStart("Helper VPN unavailable")
            address = ip
            running = true
            lastError = ""
            Log.i(TAG, "car link up on $ip/32 (+ helper $HELPER_IP)")
        } catch (t: Throwable) {
            Log.e(TAG, "VPN establish failed", t)
            return failedStart(t.message ?: t.toString())
        }
        return true
    }

    @Synchronized
    fun shutdown() {
        main.removeCallbacks(rebuild)
        address = ""
        running = false
        try { tun?.close() } catch (_: Throwable) {}
        try { tun2?.close() } catch (_: Throwable) {}
        tun = null
        tun2 = null
    }

    override fun onRevoke() {
        shutdown()
        lastError = "VPN revoked"
        super.onRevoke()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        netCb?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Throwable) {} }
        netCb = null
        shutdown()
        instance = null
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Car link", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("TeslaDroid")
            .setContentText("Адреса для Tesla активна · Car address active")
            .setOngoing(true)
            .build()
    }
}
