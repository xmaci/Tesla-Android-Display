package com.xmaci.tesladroid.core

import org.junit.Assert.*
import org.junit.Test

class PictureSigTest {
    @Test fun cellsAndBounds() {
        assertEquals("ff".repeat(16), PictureSig.of(638, 708) { x, y -> assertTrue(x in 0 until 638 && y in 0 until 708); 0xFFFFFFFF.toInt() })
        assertEquals("00".repeat(16), PictureSig.of(16, 16) { _, _ -> 0xFF000000.toInt() })
        val left = PictureSig.of(504, 896) { x, _ -> if (x < 252) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
        assertEquals("ffff0000".repeat(4), left)
    }
}
