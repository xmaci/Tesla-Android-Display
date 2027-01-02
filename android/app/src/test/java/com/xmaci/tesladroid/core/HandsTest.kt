package com.xmaci.tesladroid.core

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HandsTest {
    private fun ev(vararg e: Triple<Int, Int, Int>) = ByteBuffer.allocate(24 * e.size).order(ByteOrder.LITTLE_ENDIAN).apply {
        for ((t, c, v) in e) { putLong(1); putLong(2); putShort(t.toShort()); putShort(c.toShort()); putInt(v) } }.array()
    private fun t(vararg e: Triple<Int, Int, Int>) = ev(*e).let { Hands.touched(it, it.size) }
    @Test fun fingerAndPowerKey() { assertTrue(t(Triple(3, 0x39, 7), Triple(0, 0, 0))); assertTrue(t(Triple(0, 0, 0), Triple(1, 330, 1))); assertTrue(t(Triple(1, 116, 1))) }
    @Test fun notAHand() { assertFalse(t(Triple(3, 0x39, -1))); assertFalse(t(Triple(1, 116, 0))); assertFalse(t(Triple(1, 115, 1))); assertFalse(t(Triple(3, 0x19, 5))); assertFalse(Hands.touched(ByteArray(10), 10)) }
}
