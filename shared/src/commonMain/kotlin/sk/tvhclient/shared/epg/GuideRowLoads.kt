package sk.tvhclient.shared.epg

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Which rows of the TV guide load their channel over HTTP, and when (issue #118).
 *
 * A row asks for its channel when it is shown ([request]); at most [parallel] channels load at a
 * time, the others wait in the order they were asked for. The caller runs each load outside the row,
 * so a row that scrolls away does not cancel it. A channel that is still waiting then would hold up
 * the rows on screen: whether its row is still shown is therefore checked when its turn comes, and
 * if it is not, nothing is downloaded. A load that has already started always finishes.
 *
 * Not thread-safe: everything here is called on one thread (the main thread of the app).
 */
class GuideRowLoads(parallel: Int = 2) {
    private val gate = Semaphore(parallel)
    // how many rows show the channel: two guides can be composed for a moment (a tab change)
    private val shown = HashMap<String, Int>()
    private val inFlight = HashSet<String>()
    // those of [inFlight] a row has asked for itself, not only an automatic reload (issue #119)
    private val asked = HashSet<String>()

    /** Bumped by [reset]; a load that was waiting before it is dropped (the new round asks itself). */
    var epoch = 0
        private set

    /** No channel is loading or waiting. */
    val idle: Boolean get() = inFlight.isEmpty()

    /** A channel that a row asked for itself is loading or waiting: what the loading indicator shows (issue #119). */
    val asking: Boolean get() = asked.isNotEmpty()

    /** A row of [uuid] came on screen (every call is ended by one of [gone]). */
    fun shown(uuid: String) { shown[uuid] = (shown[uuid] ?: 0) + 1 }

    /** A row of [uuid] left the screen. */
    fun gone(uuid: String) {
        val left = (shown[uuid] ?: return) - 1
        if (left > 0) shown[uuid] = left else shown.remove(uuid)
    }

    /** The channels whose rows are on screen now. */
    fun shownNow(): List<String> = shown.keys.toList()

    /**
     * The row of [uuid], which is on screen, wants its channel. True = the caller starts [load] for it
     * now. False = it is not needed: the channel is loading or waiting already, or it [isFresh].
     * [silent] = an automatic reload, which does not count as [asking]; a row that asks while such
     * a reload is waiting does.
     */
    fun request(uuid: String, isFresh: Boolean, silent: Boolean = false): Boolean {
        if (isFresh) return false
        if (!silent) asked.add(uuid)
        return inFlight.add(uuid)
    }

    /** A refresh / another server: every row asks again, what waits is dropped. The rows stay shown. */
    fun reset() {
        epoch++
        inFlight.clear()
        asked.clear()
    }

    /** Waits for its turn, then runs [block] — unless the row has gone or [reset] was called meanwhile. */
    suspend fun load(uuid: String, block: suspend () -> Unit) {
        val started = epoch
        try {
            gate.withPermit {
                if (started == epoch && uuid in shown) block()
            }
        } finally {
            // after a reset the entry belongs to the new round
            if (started == epoch) { inFlight.remove(uuid); asked.remove(uuid) }
        }
    }
}
