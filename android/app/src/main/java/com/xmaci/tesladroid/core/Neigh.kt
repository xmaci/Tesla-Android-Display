package com.xmaci.tesladroid.core

/** One line of `ip -4 neigh`: a device the phone sees on one of its networks. Pure, unit-tested. */
data class Neigh(val ip: String, val dev: String, val mac: String, val state: String) {
    /** On the phone's hotspot (names differ by phone: ap0, ap_br_wlan2, swlan0, softap0). */
    val onHotspot get() = dev.startsWith("ap") || dev.startsWith("swlan") || dev.startsWith("softap")

    companion object {
        private val SKIP = listOf("rmnet", "tun", "dummy", "lo", "ccmni", "v4-")
        /** "10.175.226.250 dev ap_br_wlan2 lladdr 4c:fc:aa:01:02:03 REACHABLE" → Neigh; lines without a MAC are left out. */
        fun parse(lines: List<String>): List<Neigh> = lines.mapNotNull { l ->
            val p = l.trim().split(Regex("\\s+"))
            val dev = p.getOrNull(p.indexOf("dev") + 1) ?: return@mapNotNull null
            val mac = p.getOrNull(p.indexOf("lladdr") + 1)?.lowercase() ?: return@mapNotNull null
            if (p.indexOf("dev") < 0 || p.indexOf("lladdr") < 0 || SKIP.any { dev.startsWith(it) }) return@mapNotNull null
            if (p.last() == "FAILED" || p.last() == "INCOMPLETE") return@mapNotNull null
            Neigh(p[0], dev, mac, p.last())
        }
    }
}
