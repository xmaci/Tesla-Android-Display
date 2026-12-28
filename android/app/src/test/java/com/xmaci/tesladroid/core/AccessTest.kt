package com.xmaci.tesladroid.core

import org.junit.Assert.*
import org.junit.Test

class AccessTest {
    @Test fun ourPageByNameAndByPlainAddress() {
        for (h in listOf("7.7.7.8.sslip.io:7777", "7.7.7.8:7777", "7.7.7.8", "localhost:7777", "127.0.0.1:17777", "7.7.7.8.SSLIP.IO", "[::1]:7777")) {
            assertTrue(h, Access.hostOk(h)); assertTrue(h, Access.originOk("http://$h"))
        }
        assertTrue(Access.hostOk(null)); assertTrue(Access.originOk(null))
    }
    @Test fun foreignSitesAreRefused() {
        for (h in listOf("evil.example", "7.7.7.8.evil.example", "7.7.7.80", "x7.7.7.8.sslip.io", "7.7.7.8.sslip.io.evil.example:7777")) {
            assertFalse(h, Access.hostOk(h)); assertFalse(h, Access.originOk("http://$h"))
        }
        assertFalse(Access.originOk("null")); assertFalse(Access.originOk("")); assertFalse(Access.originOk("http://7.7.7.8@evil.example"))
        assertFalse(Access.originOk("http://7.7.7.8:7777@evil.example".replace(":7777", "")))
    }
    @Test fun passengerDoesNotTakeTheTeslasPlace() {
        val tesla = "Mozilla/5.0 (X11; GNU/Linux) AppleWebKit/601.1 (KHTML, like Gecko) Tesla QtCarBrowser Safari/601.1"
        assertTrue(Access.taken(true, true, "10.0.0.2", "10.0.0.3", "iPhone Safari"))
        assertTrue(Access.taken(true, true, "10.0.0.2", "10.0.0.3", null))
        assertFalse(Access.taken(true, true, "10.0.0.2", "10.0.0.3", tesla))       // the car with a new address
        assertFalse(Access.taken(true, true, "10.0.0.2", "10.0.0.2", null))
        assertFalse(Access.taken(true, false, "10.0.0.3", "10.0.0.2", tesla))      // a passenger was first: the car wins
        assertFalse(Access.taken(false, true, "10.0.0.2", "10.0.0.3", "iPhone"))
    }
    @Test fun carKindOfMcu1Stays() {
        assertEquals(CarKind.MCU1, CarProfile.remember(CarKind.MCU1, CarKind.CHROMIUM))
        assertEquals(CarKind.MCU1, CarProfile.remember(CarKind.CHROMIUM, CarKind.MCU1))
        assertEquals(CarKind.CHROMIUM, CarProfile.remember(CarKind.UNKNOWN, CarKind.CHROMIUM))
        assertEquals(CarKind.CHROMIUM, CarProfile.remember(CarKind.CHROMIUM, CarKind.UNKNOWN))
        assertEquals(2, CarProfile.of(CarKind.UNKNOWN).band)
    }
    @Test fun phoneGuard() {
        assertEquals(listOf(20, 20, 15, 8, 4, 4, 4), (0..6).map { PhoneGuard.fps(20, it) })
        assertTrue(PhoneGuard.low(15, false)); assertFalse(PhoneGuard.low(15, true)); assertFalse(PhoneGuard.low(-1, false)); assertFalse(PhoneGuard.low(16, false))
        assertTrue(PhoneGuard.stopWaiting(10, false, 120_000)); assertFalse(PhoneGuard.stopWaiting(10, false, 119_000))
        assertFalse(PhoneGuard.stopWaiting(10, true, 999_999)); assertFalse(PhoneGuard.stopWaiting(-1, false, 999_999)); assertFalse(PhoneGuard.stopWaiting(11, false, 999_999))
    }
}
