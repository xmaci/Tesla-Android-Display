package com.xmaci.tesladroid.core

/**
 * What the helper injects into the car screen for the page's touch messages — pure, so the exact event stream an
 * app like Waze receives is unit-tested (TouchPlanTest). The helper only turns each Step into a MotionEvent.
 *
 * MCU1's browser gives where two fingers went down and where they came up, never the movement in between (reports
 * 13–17.12: «move events 0»). Passed on as it came — both fingers resting ~0.5 s, then walked after the lift — Waze
 * did not zoom (report 17.12 23:58, 6 of 6). So the first finger's touch is cancelled when the second lands (no tap or
 * long press in the app) and at the lift the whole pinch is replayed like the dock's ＋/－: down, second down, eased
 * moves from the touch-down to the lift points, both up. Real two-finger moves (MCU2/3) are passed on live.
 */
class TouchPlan {
    enum class A { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }
    data class P(val id: Int, val x: Float, val y: Float)
    /** One event; [index] is the pointer index for POINTER_DOWN/UP; [waitMs] is slept before it. */
    data class Step(val a: A, val ptrs: List<P>, val index: Int = 0, val waitMs: Long = 0, val newGesture: Boolean = false)

    private var soloId = 0
    private var solo: P? = null
    private var from: FloatArray? = null
    private var live = false
    private var swallow = false
    var note = ""; private set

    fun touch(kind: String, x: Float, y: Float): List<Step> {
        if (swallow) { if (kind == "u") swallow = false; if (kind != "d") return emptyList() }
        val p = P(if (kind == "d") 0 else soloId, x, y)
        return when (kind) {
            "d" -> { soloId = 0; swallow = false; solo = p.copy(id = 0); listOf(Step(A.DOWN, listOf(p.copy(id = 0)), newGesture = true)) }
            "m" -> { solo = p; listOf(Step(A.MOVE, listOf(p))) }
            "u" -> { solo = null; listOf(Step(A.UP, listOf(p))) }
            else -> emptyList()
        }
    }

    fun multi(kind: String, idx: Int, x0: Float, y0: Float, x1: Float, y1: Float, steps: Int = 12): List<Step> {
        val i = idx.coerceIn(0, 1)
        return when (kind) {
            "pd" -> {
                from = floatArrayOf(x0, y0, x1, y1); live = false; note = "held for the replay"
                solo?.let { s -> solo = null; listOf(Step(A.CANCEL, listOf(s))) } ?: emptyList()
            }
            "m" -> {
                val f = from ?: return emptyList()
                val out = ArrayList<Step>()
                if (!live) {
                    live = true
                    out += Step(A.DOWN, listOf(P(0, f[0], f[1])), newGesture = true)
                    out += Step(A.POINTER_DOWN, listOf(P(0, f[0], f[1]), P(1, f[2], f[3])), index = 1)
                }
                out += Step(A.MOVE, listOf(P(0, x0, y0), P(1, x1, y1)))
                out
            }
            "pu" -> {
                val f = from ?: return emptyList()
                from = null
                val both = listOf(P(0, x0, y0), P(1, x1, y1))
                if (live) { live = false; soloId = 1 - i; note = "live"; return listOf(Step(A.POINTER_UP, both, index = i)) }
                val out = ArrayList<Step>()
                out += Step(A.DOWN, listOf(P(0, f[0], f[1])), newGesture = true)
                out += Step(A.POINTER_DOWN, listOf(P(0, f[0], f[1]), P(1, f[2], f[3])), index = 1, waitMs = 12)
                for (s in 1..steps) {
                    val lin = s.toFloat() / steps; val e = lin * lin * (3 - 2 * lin)
                    out += Step(A.MOVE, listOf(P(0, f[0] + (x0 - f[0]) * e, f[1] + (y0 - f[1]) * e), P(1, f[2] + (x1 - f[2]) * e, f[3] + (y1 - f[3]) * e)), waitMs = 16)
                }
                out += Step(A.POINTER_UP, both, index = i, waitMs = 16)
                out += Step(A.UP, listOf(both[1 - i]), waitMs = 12)
                swallow = true; soloId = 0
                note = "replayed pinch ${span(f[0], f[1], f[2], f[3]).toInt()}→${span(x0, y0, x1, y1).toInt()} px"
                out
            }
            else -> emptyList()
        }
    }

    private fun span(a: Float, b: Float, c: Float, d: Float) = Math.hypot((c - a).toDouble(), (d - b).toDouble()).toFloat()
}
