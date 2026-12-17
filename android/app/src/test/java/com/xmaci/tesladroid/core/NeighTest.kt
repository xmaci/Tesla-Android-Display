package com.xmaci.tesladroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class NeighTest {
    // Lines as Android 17 on the Pixel 7 gives them (report 17.12), plus the kinds that must be left out.
    private val lines = listOf(
        "10.175.226.250 dev ap_br_wlan2 lladdr 4C:FC:AA:01:02:03 REACHABLE",
        "10.175.226.44 dev ap_br_wlan2 lladdr a2:11:22:33:44:55 STALE",
        "192.168.31.1 dev wlan1 lladdr 50:64:2b:aa:bb:cc DELAY",
        "192.168.31.9 dev wlan1  FAILED",
        "10.0.0.1 dev rmnet_data1 lladdr 00:00:00:00:00:01 REACHABLE",
        "7.7.7.9 dev tun0 lladdr 00:00:00:00:00:02 REACHABLE",
        "192.168.31.77 dev wlan1 lladdr 4c:fc:aa:01:02:03 INCOMPLETE",
        "")

    @Test fun parsesHotspotAndHomeWifi() {
        val n = Neigh.parse(lines)
        assertEquals(listOf("10.175.226.250", "10.175.226.44", "192.168.31.1"), n.map { it.ip })
        assertEquals("4c:fc:aa:01:02:03", n[0].mac)            // lower case, to compare with the learnt MAC
        assertTrue(n[0].onHotspot); assertTrue(n[1].onHotspot); assertFalse(n[2].onHotspot)
    }

    @Test fun hotspotNamesOfOtherPhones() {
        for (d in listOf("ap0", "ap_br_wlan2", "swlan0", "softap0")) assertTrue(d, Neigh("1.2.3.4", d, "x", "REACHABLE").onHotspot)
        for (d in listOf("wlan0", "wlan1", "p2p0")) assertFalse(d, Neigh("1.2.3.4", d, "x", "REACHABLE").onHotspot)
    }

    @Test fun sweepLinesWithoutDev() {
        // A sweep of one network: lines already carry «dev wlan1» after the helper's fix-up.
        val n = Neigh.parse(listOf("192.168.31.5 dev wlan1 lladdr 4c:fc:aa:01:02:03 REACHABLE"))
        assertEquals("wlan1", n.single().dev)
    }
}
