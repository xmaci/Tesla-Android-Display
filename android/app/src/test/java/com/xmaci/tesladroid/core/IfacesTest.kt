package com.xmaci.tesladroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IfacesTest {
    private val home = "34: wlan1    inet 192.168.31.71/24 brd 192.168.31.255 scope global wlan1\\       valid_lft forever preferred_lft forever"
    private val homeRoute = "default via 192.168.31.1 dev wlan1 table wlan1 proto static"
    private val mobileRoute = "default via 10.0.0.1 dev rmnet_data1 table rmnet_data1 proto static"
    private val lo = "1: lo    inet 127.0.0.1/8 scope host lo"
    private val tun = "60: tun0    inet 7.7.7.8/32 scope global tun0"

    @Test fun pixel17BridgeOnHomeWifi() {   // 16–17.12: ap_br_wlan2 beside the home Wi‑Fi
        val h = Ifaces.hotspot(listOf(lo, home, tun, "41: ap_br_wlan2    inet 10.175.226.1/24 brd 10.175.226.255 scope global ap_br_wlan2"), listOf(homeRoute, mobileRoute))
        assertEquals("ap_br_wlan2", h?.dev); assertEquals("10.175.226.1", h?.ip)
    }

    @Test fun plainWlan2WithNewSubnet() {   // 19.12: another name and subnet, not seen by the app
        val h = Ifaces.hotspot(listOf(home, "45: wlan2    inet 10.63.116.1/24 brd 10.63.116.255 scope global wlan2"), listOf(homeRoute))
        assertEquals("wlan2", h?.dev)
    }

    @Test fun homeWifiAloneIsNotTheHotspot() {   // 14.12: wlan1 taken for the hotspot
        assertNull(Ifaces.hotspot(listOf(lo, home, tun), listOf(homeRoute, mobileRoute)))
    }

    @Test fun otherPhones() {
        assertEquals("swlan0", Ifaces.hotspot(listOf("9: swlan0    inet 192.168.43.1/24 scope global swlan0"), listOf(mobileRoute))?.dev)
        assertEquals("wlan0", Ifaces.hotspot(listOf("9: wlan0    inet 192.168.43.1/24 scope global wlan0"), listOf(mobileRoute))?.dev)   // Wi‑Fi off, hotspot on wlan0
    }

    @Test fun mobileOnlyNoHotspot() { assertNull(Ifaces.hotspot(listOf(lo, tun), listOf(mobileRoute))) }
}
