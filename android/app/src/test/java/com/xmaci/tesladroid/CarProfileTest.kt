package com.xmaci.tesladroid

import com.xmaci.tesladroid.core.CarKind
import com.xmaci.tesladroid.core.CarProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarProfileTest {
    @Test fun detectsCars() {
        assertEquals(CarKind.MCU1, CarProfile.kindOf("Mozilla/5.0 (X11; Linux) AppleWebKit/601.1 (KHTML, like Gecko) QtCarBrowser Safari/601.1"))
        assertEquals(CarKind.CHROMIUM, CarProfile.kindOf("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0 Safari/537.36"))
        assertEquals(CarKind.UNKNOWN, CarProfile.kindOf("curl/8"))
    }

    @Test fun mcu1IsTwoPointFourAndSmall() {
        assertEquals(2, CarProfile.MCU1.band)
        assertEquals(2, CarProfile.UNKNOWN.band)
        assertEquals(5, CarProfile.CHROMIUM.band)
        val (w, h, _) = CarProfile.MCU1.screen(1160, 1290, "", "m", true)      // default size: Light
        assertEquals(638, w); assertEquals(710, h)
        // A size MCU1 does not offer falls back to its default.
        assertEquals(Triple(w, h, CarProfile.MCU1.screen(1160, 1290, "", "m", true).third), CarProfile.MCU1.screen(1160, 1290, "f", "m", true))
    }

    @Test fun evenSizesCappedAndDensityInRange() {
        val (w, h, dpi) = CarProfile.CHROMIUM.screen(2400, 1500, "f", "l", true)
        assertTrue(w <= 1600 && h <= 1600 && w % 2 == 0 && h % 2 == 0)
        assertTrue(dpi in 90..480)
        // 1:1 shows each frame pixel as one CSS pixel: density then follows the scale only.
        assertEquals(240, CarProfile.CHROMIUM.screen(1000, 800, "m", "m", false).third)
    }
}
