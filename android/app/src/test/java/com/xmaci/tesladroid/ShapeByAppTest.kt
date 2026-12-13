package com.xmaci.tesladroid

import com.xmaci.tesladroid.core.ShapeByApp
import com.xmaci.tesladroid.core.ShapeByApp.Top
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShapeByAppTest {
    @Test fun samePixelsTallAndWideFitTheArea() {
        val (w, h, _) = ShapeByApp.size(638, 708, 240, ShapeByApp.TALL, false, 1160, 1288)
        assertTrue(h > w && w % 2 == 0 && h % 2 == 0)
        assertTrue(Math.abs(w * h - 638 * 708) < 638 * 708 / 50)
        val (ww, wh, _) = ShapeByApp.size(928, 1030, 240, ShapeByApp.TALL, false, 1160, 1288)
        assertTrue(ww <= 1160 && wh <= 1288)                // Medium tall would be 1302 high: fitted
        val (vw, vh, _) = ShapeByApp.size(638, 708, 240, ShapeByApp.WIDE, false, 1160, 1288)
        assertTrue(vw > vh)
        assertEquals(Triple(638, 708, 240), ShapeByApp.size(638, 708, 240, ShapeByApp.FIXED, false, 1160, 1288))
    }

    @Test fun wazeTallOnLaunchVideoWideWhenLandscapeHeld() {
        val s = ShapeByApp()
        assertTrue(s.onLaunch("com.waze", 0)); assertEquals(ShapeByApp.TALL, s.shape)
        // YouTube asks for landscape: must hold 1.4 s, and not within 3 s of our own launch.
        assertTrue(s.onTop("com.google.android.youtube", "SENSOR_LANDSCAPE", 10_000) is Top.Recheck)
        assertTrue(s.onTop("com.google.android.youtube", "SENSOR_LANDSCAPE", 10_500) is Top.Recheck)
        assertEquals(Top.Changed, s.onTop("com.google.android.youtube", "SENSOR_LANDSCAPE", 11_500))
        assertEquals(ShapeByApp.WIDE, s.shape); assertTrue(s.video)
        // Back to portrait → fixed.
        s.onTop("com.google.android.youtube", "PORTRAIT", 20_000)
        assertEquals(Top.Changed, s.onTop("com.google.android.youtube", "PORTRAIT", 21_500))
        assertEquals(ShapeByApp.FIXED, s.shape)
    }

    @Test fun twoFreezesAfterAChangeTurnItOff() {
        val s = ShapeByApp()
        s.onLaunch("com.waze", 1000)
        assertFalse(s.onLag(2000, 5000))
        assertTrue(s.onLag(2000, 9000))
        assertTrue(s.off); assertEquals(ShapeByApp.FIXED, s.shape)
        assertFalse(s.onLaunch("com.waze", 20_000))
    }
}
