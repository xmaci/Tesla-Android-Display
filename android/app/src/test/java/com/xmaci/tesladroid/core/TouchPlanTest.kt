package com.xmaci.tesladroid.core

import com.xmaci.tesladroid.core.TouchPlan.A
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The exact event stream an app (Waze) gets for the page's touch messages. */
class TouchPlanTest {
    private fun acts(s: List<TouchPlan.Step>) = s.map { it.a }

    @Test fun tapAndDrag() {
        val p = TouchPlan()
        assertEquals(listOf(A.DOWN), acts(p.touch("d", 10f, 10f)))
        assertEquals(listOf(A.MOVE), acts(p.touch("m", 12f, 30f)))
        val up = p.touch("u", 12f, 40f).single()
        assertEquals(A.UP, up.a); assertEquals(0, up.ptrs.single().id)
    }

    // MCU1 as in the car (report 17.12 23:58): t d, mt pd, (no moves), mt pu, t u.
    @Test fun mcu1PinchIsReplayedWhole() {
        val p = TouchPlan()
        p.touch("d", 100f, 400f)
        val pd = p.multi("pd", 1, 100f, 400f, 450f, 400f)
        assertEquals("first finger cancelled, nothing else", listOf(A.CANCEL), acts(pd))
        val pu = p.multi("pu", 0, 230f, 400f, 320f, 400f)
        val a = acts(pu)
        assertEquals(A.DOWN, a.first()); assertEquals(A.POINTER_DOWN, a[1])
        assertEquals(12, a.count { it == A.MOVE })
        assertEquals(listOf(A.POINTER_UP, A.UP), a.takeLast(2))
        assertTrue("one new gesture", pu.first().newGesture)
        // starts at the touch-down points, ends at the lift points, span shrinks steadily (a pinch in)
        assertEquals(listOf(100f, 450f), pu[1].ptrs.map { it.x })
        val moves = pu.filter { it.a == A.MOVE }.map { it.ptrs[1].x - it.ptrs[0].x }
        assertTrue(moves.zipWithNext().all { (x, y) -> y <= x })
        assertEquals(90f, moves.last(), 0.01f)
        // lifted finger index and the one left: finger 0 lifted → POINTER_UP index 0, UP for pointer 1
        assertEquals(0, pu[pu.size - 2].index); assertEquals(1, pu.last().ptrs.single().id)
        // the whole replay runs in ~200 ms, no long rest
        val ms = pu.sumOf { it.waitMs }
        assertTrue("$ms ms", ms in 150..300)
        // the page's last «u» is not passed on again
        assertEquals(emptyList<TouchPlan.Step>(), p.touch("u", 320f, 400f))
        // and the next tap works normally
        assertEquals(listOf(A.DOWN), acts(p.touch("d", 5f, 5f)))
    }

    @Test fun pointerIdsStayConsistent() {
        val p = TouchPlan(); p.touch("d", 0f, 0f); p.multi("pd", 1, 0f, 0f, 100f, 0f)
        val pu = p.multi("pu", 1, 0f, 0f, 300f, 0f)
        for (s in pu.filter { it.a == A.MOVE || it.a == A.POINTER_DOWN || it.a == A.POINTER_UP }) assertEquals(listOf(0, 1), s.ptrs.map { it.id })
        assertEquals(1, pu[pu.size - 2].index); assertEquals(0, pu.last().ptrs.single().id)
    }

    // MCU2/3: the browser sends moves — passed on live, no replay.
    @Test fun livePinchWhenMovesArrive() {
        val p = TouchPlan(); p.touch("d", 100f, 400f)
        assertEquals(listOf(A.CANCEL), acts(p.multi("pd", 1, 100f, 400f, 200f, 400f)))
        assertEquals(listOf(A.DOWN, A.POINTER_DOWN, A.MOVE), acts(p.multi("m", 0, 90f, 400f, 210f, 400f)))
        assertEquals(listOf(A.MOVE), acts(p.multi("m", 0, 80f, 400f, 220f, 400f)))
        assertEquals(listOf(A.POINTER_UP), acts(p.multi("pu", 1, 80f, 400f, 220f, 400f)))
        val up = p.touch("u", 80f, 400f).single()
        assertEquals(A.UP, up.a); assertEquals(0, up.ptrs.single().id)
    }

    @Test fun pdWithoutFirstFingerAndStrayMessages() {
        val p = TouchPlan()
        assertEquals(emptyList<TouchPlan.Step>(), p.multi("pu", 0, 1f, 1f, 2f, 2f))   // pu without pd: nothing
        assertEquals(emptyList<TouchPlan.Step>(), p.multi("pd", 1, 1f, 1f, 2f, 2f))   // no first finger: nothing to cancel
        assertEquals(A.DOWN, p.multi("pu", 0, 1f, 1f, 9f, 9f).first().a)
    }
}
