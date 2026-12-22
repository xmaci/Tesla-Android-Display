package com.xmaci.tesladroid.session

/**
 * The session as one state machine (no Android here, unit-tested). Every start and stop goes through [on];
 * it answers with the actions to run, in order. Replaces the scattered flags of v1 (startWanted, btGone…).
 *
 *   IDLE ──Start──▶ STARTING ──Ready──▶ WAITING ──CarOpen──▶ STREAMING
 *     ▲                │ Failed            ▲  └─────CarClosed──────┘
 *     └── Stopped ◀── STOPPING ◀── Stop / no viewer for N min / car Bluetooth gone for N s
 */
class Machine(private val noViewerMs: Long, private val btStopMs: Long) {
    enum class Phase { IDLE, STARTING, WAITING, STREAMING, STOPPING }
    enum class Timer { NO_VIEWER, BT_GONE }

    sealed class Ev {
        data class Start(val by: String) : Ev()
        object Ready : Ev()
        data class Failed(val why: String) : Ev()
        object CarOpen : Ev()
        object CarClosed : Ev()
        object BtGone : Ev()
        object BtBack : Ev()
        data class Fired(val timer: Timer) : Ev()
        data class Stop(val why: String) : Ev()
        object Stopped : Ev()
    }

    sealed class Act {
        data class BringUp(val by: String) : Act()
        data class TearDown(val why: String) : Act()
        data class Arm(val timer: Timer, val ms: Long) : Act()
        data class Disarm(val timer: Timer) : Act()
        data class Note(val text: String) : Act()
    }

    var phase = Phase.IDLE
        private set
    var lastWhy = ""
        private set
    private var btGone = false
    /** The car's Bluetooth is connected (a start by Bluetooth, not lost since). */
    private var carBt = false

    val active get() = phase == Phase.STARTING || phase == Phase.WAITING || phase == Phase.STREAMING

    @Synchronized fun on(ev: Ev): List<Act> {
        val acts = ArrayList<Act>()
        when (ev) {
            is Ev.Start -> when (phase) {
                Phase.IDLE -> { phase = Phase.STARTING; btGone = false; carBt = ev.by == "bt"; lastWhy = ""; acts += Act.BringUp(ev.by) }
                Phase.STOPPING -> acts += Act.Note("start (${ev.by}) ignored: still stopping")
                else -> { acts += Act.Note("start (${ev.by}): already ${phase.name.lowercase()}"); if (ev.by == "bt") { btGone = false; carBt = true; acts += Act.Disarm(Timer.BT_GONE) } }
            }
            Ev.Ready -> if (phase == Phase.STARTING) { phase = Phase.WAITING; acts += Act.Arm(Timer.NO_VIEWER, noViewerMs) }
            is Ev.Failed -> if (phase == Phase.STARTING) stop(ev.why, acts)
            Ev.CarOpen -> if (phase == Phase.WAITING) { phase = Phase.STREAMING; acts += Act.Disarm(Timer.NO_VIEWER) }
            Ev.CarClosed -> if (phase == Phase.STREAMING) { phase = Phase.WAITING; acts += Act.Arm(Timer.NO_VIEWER, noViewerMs) }
            Ev.BtGone -> if (active && !btGone) { btGone = true; acts += Act.Arm(Timer.BT_GONE, btStopMs) }
            Ev.BtBack -> { if (btGone) { btGone = false; acts += Act.Disarm(Timer.BT_GONE) }; carBt = true }
            is Ev.Fired -> when {
                // The car is right here on Bluetooth: its browser is just stuck (report 17.12 — stopped after 300 s
                // while the car was on Bluetooth and on the hotspot). Keep waiting.
                ev.timer == Timer.NO_VIEWER && phase == Phase.WAITING && carBt && !btGone -> {
                    acts += Act.Note("no car page for ${noViewerMs / 1000} s, but the car is on Bluetooth: still waiting")
                    acts += Act.Arm(Timer.NO_VIEWER, noViewerMs)
                }
                ev.timer == Timer.NO_VIEWER && phase == Phase.WAITING -> stop("no car page for ${noViewerMs / 1000} s", acts)
                // The car's page is open and answering: the car is here, only its Bluetooth is not (taken by another
                // phone, switched off). Do not cut a trip; once the page goes, the timer stops the session.
                ev.timer == Timer.BT_GONE && phase == Phase.STREAMING && btGone -> {
                    acts += Act.Note("car Bluetooth gone, but its page is open: going on")
                    acts += Act.Arm(Timer.BT_GONE, btStopMs)
                }
                ev.timer == Timer.BT_GONE && active && btGone -> stop("car Bluetooth gone for ${btStopMs / 1000} s", acts)
            }
            is Ev.Stop -> if (active) stop(ev.why, acts)
            Ev.Stopped -> if (phase == Phase.STOPPING) { phase = Phase.IDLE; btGone = false; carBt = false }
        }
        return acts
    }

    private fun stop(why: String, acts: ArrayList<Act>) {
        phase = Phase.STOPPING
        lastWhy = why
        acts += Act.Disarm(Timer.NO_VIEWER); acts += Act.Disarm(Timer.BT_GONE)
        acts += Act.TearDown(why)
    }
}
