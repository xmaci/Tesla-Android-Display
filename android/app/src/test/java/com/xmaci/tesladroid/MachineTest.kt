package com.xmaci.tesladroid

import com.xmaci.tesladroid.session.Machine
import com.xmaci.tesladroid.session.Machine.Act
import com.xmaci.tesladroid.session.Machine.Ev
import com.xmaci.tesladroid.session.Machine.Phase
import com.xmaci.tesladroid.session.Machine.Timer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MachineTest {
    private fun m() = Machine(300_000, 30_000)

    @Test fun startReadyCarStop() {
        val m = m()
        assertEquals(listOf(Act.BringUp("app")), m.on(Ev.Start("app")))
        assertEquals(Phase.STARTING, m.phase)
        assertEquals(listOf(Act.Arm(Timer.NO_VIEWER, 300_000)), m.on(Ev.Ready))
        assertEquals(listOf(Act.Disarm(Timer.NO_VIEWER)), m.on(Ev.CarOpen))
        assertEquals(Phase.STREAMING, m.phase)
        val acts = m.on(Ev.Stop("user"))
        assertTrue(acts.last() is Act.TearDown)
        assertEquals(Phase.STOPPING, m.phase)
        m.on(Ev.Stopped)
        assertEquals(Phase.IDLE, m.phase)
        assertEquals("user", m.lastWhy)
    }

    @Test fun secondStartDoesNothing() {
        val m = m(); m.on(Ev.Start("app")); m.on(Ev.Ready)
        assertTrue(m.on(Ev.Start("app")).all { it is Act.Note })
        assertEquals(Phase.WAITING, m.phase)
    }

    @Test fun failedStartTearsDown() {
        val m = m(); m.on(Ev.Start("bt"))
        assertTrue(m.on(Ev.Failed("helper")).last() == Act.TearDown("helper"))
        m.on(Ev.Stopped)
        assertEquals(Phase.IDLE, m.phase)
    }

    @Test fun noViewerStopsOnlyWhileWaiting() {
        val m = m(); m.on(Ev.Start("app")); m.on(Ev.Ready); m.on(Ev.CarOpen)
        assertTrue(m.on(Ev.Fired(Timer.NO_VIEWER)).isEmpty())          // a late timer while streaming: ignored
        assertEquals(listOf(Act.Arm(Timer.NO_VIEWER, 300_000)), m.on(Ev.CarClosed))
        assertTrue(m.on(Ev.Fired(Timer.NO_VIEWER)).last() is Act.TearDown)
    }

    @Test fun noViewerKeepsWaitingWhileCarOnBluetooth() {
        // Report 17.12: the car on Bluetooth and on the hotspot, its browser stuck — the session stopped after 300 s.
        val m = m(); m.on(Ev.Start("bt")); m.on(Ev.Ready)
        val acts = m.on(Ev.Fired(Timer.NO_VIEWER))
        assertTrue(acts.none { it is Act.TearDown })
        assertTrue(acts.contains(Act.Arm(Timer.NO_VIEWER, 300_000)))
        assertEquals(Phase.WAITING, m.phase)
        // Bluetooth lost: then the timer stops it.
        m.on(Ev.BtGone)
        assertTrue(m.on(Ev.Fired(Timer.NO_VIEWER)).last() is Act.TearDown)
    }

    @Test fun bluetoothGoneThenBack() {
        val m = m(); m.on(Ev.Start("bt")); m.on(Ev.Ready); m.on(Ev.CarOpen)
        assertEquals(listOf(Act.Arm(Timer.BT_GONE, 30_000)), m.on(Ev.BtGone))
        assertTrue(m.on(Ev.BtGone).isEmpty())                         // once
        // The car connects again: the start by Bluetooth cancels the pending stop.
        assertTrue(m.on(Ev.Start("bt")).contains(Act.Disarm(Timer.BT_GONE)))
        assertTrue(m.on(Ev.Fired(Timer.BT_GONE)).isEmpty())
        assertEquals(Phase.STREAMING, m.phase)
        m.on(Ev.BtGone)
        assertTrue(m.on(Ev.Fired(Timer.BT_GONE)).last() is Act.TearDown)
    }

    @Test fun stopWhileIdleIsIgnoredAndStartWhileStoppingIsNoted() {
        val m = m()
        assertTrue(m.on(Ev.Stop("x")).isEmpty())
        m.on(Ev.Start("app")); m.on(Ev.Stop("user"))
        assertTrue(m.on(Ev.Start("bt")).single() is Act.Note)
    }
}
