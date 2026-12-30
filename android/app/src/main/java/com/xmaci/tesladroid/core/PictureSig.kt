package com.xmaci.tesladroid.core

/**
 * A tiny fingerprint of the picture sent to the car: brightness of 4×4 cells, 8×8 points each, as 32 hex digits. The page
 * compares it with what its <img> really shows: MCU1 can go on taking the stream and stop painting it (30.12 15:17).
 */
object PictureSig {
    fun of(w: Int, h: Int, pixel: (Int, Int) -> Int): String {
        val sb = StringBuilder(32)
        for (cy in 0 until 4) for (cx in 0 until 4) {
            var sum = 0
            for (py in 0 until 8) for (px in 0 until 8) {
                val c = pixel(((cx * 8 + px) * 2 + 1) * w / 64, ((cy * 8 + py) * 2 + 1) * h / 64)
                sum += ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
            }
            sb.append((sum / 64).toString(16).padStart(2, '0'))
        }
        return sb.toString()
    }
}
