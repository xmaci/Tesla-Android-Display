package com.xmaci.tesladroid.core

/**
 * When to open the car home again on an empty car screen. It used to be opened once, when the screen became empty; if
 * that start got lost (the display asleep, the phone being unlocked), the car kept a blank picture until somebody
 * touched something (reports 19.12). Now: again after 6 s, five times, then every 30 s, for as long as it is empty.
 */
class HomeRetry {
    private var emptySince = -1L
    private var lastOpen = -100_000L
    private var tries = 0
    /**
     * Some phone may not tell what is on the car screen («empty» for ever): then never open anything over an app a person
     * opened. Until a person opens one, three tries are harmless — and needed when the very first start got lost.
     */
    private var seenApp = false
    private var byPerson = false

    fun top(pkg: String, now: Long) {
        if (pkg != "-") { seenApp = true; emptySince = -1; tries = 0 } else if (emptySince < 0) emptySince = now
    }

    /** Something is being opened on the car screen (by a person or by us): give it time. */
    fun opening(now: Long, person: Boolean) { lastOpen = now; if (person) byPerson = true }

    /** A new car screen starts empty. */
    fun reset(now: Long) { emptySince = now; tries = 0; lastOpen = now; byPerson = false }

    fun due(now: Long): Boolean {
        if (emptySince < 0 || now - emptySince < 3000) return false
        if (!seenApp && (byPerson || tries >= 3)) return false
        if (now - lastOpen < if (tries < 5) 6000 else 30_000) return false
        tries++; lastOpen = now
        return true
    }
}
