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
    private val shown = HashSet<String>()
    private val inFlight = HashSet<String>()

    /** Bumped by [reset]; a load that was waiting before it is dropped (the new round asks itself). */
    var epoch = 0
        private set

    /** No channel is loading or waiting. */
    val idle: Boolean get() = inFlight.isEmpty()

    /**
     * The row of [uuid] is on screen. True = the caller starts [load] for it now. False = it is not
     * needed: the channel is loading or waiting already, or it [isFresh]. Even then the row counts as
     * shown, so a row that comes back while its channel waits is loaded.
     */
    fun request(uuid: String, isFresh: Boolean): Boolean {
        shown.add(uuid)
        if (uuid in inFlight || isFresh) return false
        inFlight.add(uuid)
        return true
    }

    /** The row of [uuid] left the screen. */
    fun gone(uuid: String) { shown.remove(uuid) }

    /** A refresh / another server: every row asks again, what waits is dropped. The rows stay shown. */
    fun reset() {
        epoch++
        inFlight.clear()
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
            if (started == epoch) inFlight.remove(uuid)
        }
    }
}
