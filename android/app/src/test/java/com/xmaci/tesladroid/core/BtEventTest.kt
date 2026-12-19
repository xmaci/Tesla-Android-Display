package com.xmaci.tesladroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BtEventTest {
    private val car = "AA:BB:CC:DD:EE:FF"
    @Test fun carConnects() = assertEquals(BtEvent.Kind.HERE, BtEvent.decide(BtEvent.ACL_CONNECTED, "aa:bb:cc:dd:ee:ff", car))
    @Test fun carDrops() = assertEquals(BtEvent.Kind.GONE, BtEvent.decide(BtEvent.ACL_DISCONNECTED, car, car))
    @Test fun otherDeviceIgnored() { assertNull(BtEvent.decide(BtEvent.ACL_CONNECTED, "11:22:33:44:55:66", car)); assertNull(BtEvent.decide(BtEvent.ACL_DISCONNECTED, null, car)) }
    @Test fun notLinkedIgnored() = assertNull(BtEvent.decide(BtEvent.ACL_CONNECTED, car, null))
    @Test fun airplaneModeTurnsBluetoothOff() { assertEquals(BtEvent.Kind.GONE, BtEvent.decide(BtEvent.STATE_CHANGED, null, car, 13)); assertEquals(BtEvent.Kind.GONE, BtEvent.decide(BtEvent.STATE_CHANGED, null, car, 10)); assertNull(BtEvent.decide(BtEvent.STATE_CHANGED, null, car, 12)) }
}
