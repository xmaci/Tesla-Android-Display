package com.xmaci.tesladroid.core

/**
 * Which interface is the phone's hotspot, from `ip -4 -o addr` and the default routes (`ip -4 route show table all`),
 * read by the helper (shell) — pure, unit-tested (IfacesTest).
 *
 * The app's own view (NetworkInterface, ConnectivityManager) failed three ways on Android 16/17: the home Wi‑Fi on
 * wlan1 taken for the hotspot (14.12), the hotspot listed as a Wi‑Fi network and dropped (16.12), and a hotspot
 * with a new name/subnet not seen at all (19.12: «did not come on» and error 18 every 30 s while it was on).
 * Here: the hotspot is a Wi‑Fi-type interface with an IPv4 address and NO default route — the phone's own Wi‑Fi
 * connection has one (it leads to the internet); the hotspot only serves its devices.
 */
object Ifaces {
    data class Addr(val dev: String, val ip: String)

    fun addrs(lines: List<String>): List<Addr> = lines.mapNotNull { l ->
        val p = l.trim().split(Regex("\\s+"))
        val i = p.indexOf("inet"); if (i < 1 || i + 1 >= p.size) return@mapNotNull null
        val dev = p[i - 1].removeSuffix(":"); val ip = p[i + 1].substringBefore('/')
        if (ip.startsWith("127.")) null else Addr(dev, ip)
    }

    /** Interfaces with a default route (in any table): the ways out to the internet. */
    fun defaults(routes: List<String>): Set<String> = routes.filter { it.trim().startsWith("default") }
        .mapNotNull { r -> r.trim().split(Regex("\\s+")).let { p -> p.getOrNull(p.indexOf("dev") + 1)?.takeIf { p.indexOf("dev") >= 0 } } }.toSet()

    private fun wifiLike(d: String) = d.startsWith("ap") || d.startsWith("swlan") || d.startsWith("softap") || d.startsWith("wlan")
    private fun apNamed(d: String) = d.startsWith("ap") || d.startsWith("swlan") || d.startsWith("softap")

    /** The hotspot interface and its address, or null when there is none. */
    fun hotspot(addrLines: List<String>, routeLines: List<String>): Addr? {
        val out = defaults(routeLines)
        val c = addrs(addrLines).filter { wifiLike(it.dev) && it.dev !in out }
        return c.firstOrNull { apNamed(it.dev) } ?: c.firstOrNull()
    }
}
