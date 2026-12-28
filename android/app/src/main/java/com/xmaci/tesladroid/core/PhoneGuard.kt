package com.xmaci.tesladroid.core

/** Keeps the phone from overheating and from running flat while it waits for the car. Navigation in progress is never cut. */
object PhoneGuard {
    const val LOW = 15
    const val FLAT = 10
    const val WAIT_MS = 120_000L

    /** Frames per second allowed at Android's thermal status (0 none … 2 moderate, 3 severe, 4 critical and worse). */
    fun fps(max: Int, thermal: Int) = when { thermal >= 4 -> 4; thermal == 3 -> 8; thermal == 2 -> 15; else -> max }.coerceAtMost(max)

    /** Tell the driver to plug the phone in. [level] < 0 = unknown. */
    fun low(level: Int, plugged: Boolean) = level in 0..LOW && !plugged

    /** Waiting for a car page with a nearly flat battery and no charger: stop (hotspot and processor use it up). */
    fun stopWaiting(level: Int, plugged: Boolean, waitedMs: Long) = level in 0..FLAT && !plugged && waitedMs >= WAIT_MS
}
