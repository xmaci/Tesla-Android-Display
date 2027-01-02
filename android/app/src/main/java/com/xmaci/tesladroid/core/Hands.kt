package com.xmaci.tesladroid.core

/** Linux input events (24 bytes each: time 16, type 2, code 2, value 4, little endian) read from the phone's own devices. */
object Hands {
    private const val KEY = 1; private const val ABS = 3
    private val KEYS = setOf(116, 143, 330, 325)        // power, wake up, a finger on the glass, a finger on the sensor

    /** Did a person touch the glass or press the power key? Sensors, volume and releases don't count. */
    fun touched(b: ByteArray, n: Int): Boolean {
        fun u16(i: Int) = (b[i].toInt() and 255) or ((b[i + 1].toInt() and 255) shl 8)
        var i = 0
        while (i + 24 <= n) {
            val type = u16(i + 16); val code = u16(i + 18); val value = u16(i + 20) or (u16(i + 22) shl 16)
            if (type == KEY && code in KEYS && value == 1) return true
            if (type == ABS && code == 0x39 && value >= 0) return true          // a new finger (ABS_MT_TRACKING_ID)
            i += 24
        }
        return false
    }
}
