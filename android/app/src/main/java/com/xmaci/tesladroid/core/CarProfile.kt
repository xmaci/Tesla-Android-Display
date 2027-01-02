package com.xmaci.tesladroid.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class CarKind { MCU1, CHROMIUM, UNKNOWN }

/**
 * What a car's browser can take. MCU1 (Tegra, QtCarBrowser = old WebKit): 2.4 GHz only, small MJPEG picture,
 * at most 15 frames/s (no trip ever held more; half of a 30 fps video); Intel/Ryzen (Chromium): 5 GHz, larger picture, 30 frames/s.
 */
data class CarProfile(
    val kind: CarKind,
    val maxFps: Int,
    val quality: Int,
    /** Car-screen sizes offered in the car's settings: share of the browser area. */
    val sizes: List<String>,
    val defaultSize: String,
    /** Wi‑Fi band for the hotspot: 2 = 2.4 GHz, 5 = 5 GHz. */
    val band: Int,
) {
    companion object {
        val MCU1 = CarProfile(CarKind.MCU1, 15, 35, listOf("xs", "s", "m"), "s", 2)
        val CHROMIUM = CarProfile(CarKind.CHROMIUM, 30, 55, listOf("s", "m", "f"), "m", 5)
        val UNKNOWN = MCU1.copy(kind = CarKind.UNKNOWN)

        fun kindOf(userAgent: String): CarKind = when {
            userAgent.contains("QtCarBrowser") -> CarKind.MCU1
            userAgent.contains("Chrome") || userAgent.contains("Chromium") -> CarKind.CHROMIUM
            else -> CarKind.UNKNOWN
        }

        /**
         * The kind to keep for a linked car. MCU1 stays MCU1: a laptop or a friend's car may open the page while the
         * linked car is on Bluetooth nearby, and a 5 GHz hotspot would then hide from MCU1.
         */
        fun remember(known: CarKind, seen: CarKind) = if (seen == CarKind.UNKNOWN || known == CarKind.MCU1) known else seen

        fun of(kind: CarKind) = when (kind) { CarKind.MCU1 -> MCU1; CarKind.CHROMIUM -> CHROMIUM; CarKind.UNKNOWN -> UNKNOWN }

        fun sizeFactor(size: String) = when (size) { "xs" -> 0.4; "s" -> 0.55; "m" -> 0.8; else -> 1.0 }
        fun scaleFactor(scale: String) = when (scale) { "s" -> 1.2; "l" -> 1.9; else -> 1.5 }
    }

    /**
     * Car-screen size and density for a browser area of [aw]×[ah] CSS px. [fit] = the picture is stretched to
     * fill the area (else shown pixel for pixel). Density keeps icons and text the same size whatever the
     * picture size: 1 dp ≈ scale × 1 CSS px once shown.
     */
    fun screen(aw: Int, ah: Int, size: String, scale: String, fit: Boolean): Triple<Int, Int, Int> {
        val s = if (size in sizes) size else defaultSize
        val f = sizeFactor(s)
        var w = max(aw, 320) * f
        var h = max(ah, 320) * f
        val cap = min(1.0, 1600.0 / max(w, h))
        w *= cap; h *= cap
        val wi = (w.roundToInt() / 2) * 2
        val hi = (h.roundToInt() / 2) * 2
        val shown = if (fit) min(aw.toDouble() / wi, ah.toDouble() / hi) else 1.0
        val dpi = (160 * scaleFactor(scale) / shown).roundToInt().coerceIn(90, 480)
        return Triple(wi, hi, dpi)
    }
}
