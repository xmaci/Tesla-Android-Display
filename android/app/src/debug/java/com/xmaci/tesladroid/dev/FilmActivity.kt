package com.xmaci.tesladroid.dev

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.Choreographer
import android.view.View

/** A 30 fps «video»: its number in 12 black/white squares across the top, a moving bar below. */
class FilmActivity : Activity() {
    override fun onCreate(state: Bundle?) { super.onCreate(state); setContentView(Film()) }

    private inner class Film : View(this), Choreographer.FrameCallback {
        private val p = Paint(); private var n = 0L; private var t0 = 0L
        init { Choreographer.getInstance().postFrameCallback(this) }
        override fun doFrame(ns: Long) {
            if (t0 == 0L) t0 = ns
            val k = (ns - t0) * 30 / 1_000_000_000
            if (k != n) { n = k; invalidate() }
            Choreographer.getInstance().postFrameCallback(this)
        }
        override fun onDraw(c: Canvas) {
            c.drawColor(Color.DKGRAY)
            val s = width / 12f
            for (i in 0 until 12) { p.color = if ((n shr i) and 1L == 1L) Color.WHITE else Color.BLACK; c.drawRect(i * s, height / 2f, (i + 1) * s, height / 2f + s, p) }
            p.color = Color.YELLOW; val x = (n * 12 % width).toFloat(); c.drawRect(x, height * 0.75f, x + 40, height * 0.9f, p)
        }
    }
}
