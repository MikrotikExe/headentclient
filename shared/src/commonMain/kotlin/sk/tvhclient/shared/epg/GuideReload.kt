package sk.tvhclient.shared.epg

/**
 * When a channel of the TV guide is loaded again over HTTP (issue #119): what happened to its last
 * load, and whether the next one is due. Two occasions ask:
 *  - the row comes on screen ([dueOnShow]): anything but a good load of the last [FRESH_MS] is due,
 *    and always a channel whose guide is empty or ends soon (as before);
 *  - the row stays on screen ([dueWhileShown], asked every 30 s): a failed load is due after
 *    a growing wait, a good one when it is old or from another day — the rules of the HTSP guide (M830) —,
 *    and sooner when the guide is empty or ends soon: the server may still be collecting it.
 *
 * Times are a monotonic clock in ms, days are any number that changes with the calendar day.
 * Not thread-safe (the main thread of the app).
 */
class GuideReload {
    private class State(val at: Long, val day: Int, val fails: Int, val short: Boolean = false)

    private val states = HashMap<String, State>()

    /** What the server has for the channel arrived; [short] = nothing, or only the next few hours. */
    fun loaded(uuid: String, nowMs: Long, day: Int, short: Boolean = false) {
        states[uuid] = State(nowMs, day, 0, short)
    }

    /** The load failed or was cut short. */
    fun failed(uuid: String, nowMs: Long, day: Int) {
        states[uuid] = State(nowMs, day, (states[uuid]?.fails ?: 0) + 1)
    }

    /** A refresh / another server: nothing is known any more. */
    fun clear() = states.clear()

    fun dueOnShow(uuid: String, nowMs: Long): Boolean {
        val s = states[uuid] ?: return true
        return s.fails > 0 || s.short || nowMs - s.at >= FRESH_MS
    }

    /** False for a channel that has not been loaded yet: its row asks by itself. */
    fun dueWhileShown(uuid: String, nowMs: Long, day: Int): Boolean {
        val s = states[uuid] ?: return false
        return if (s.fails > 0) nowMs - s.at >= retryWaitMs(s.fails)
        else nowMs - s.at >= (if (s.short) SHORT_RELOAD_MS else RELOAD_MS) || day != s.day
    }

    companion object {
        const val FRESH_MS = 10 * 60_000L
        const val RELOAD_MS = 3 * 3600_000L
        const val SHORT_RELOAD_MS = 30 * 60_000L

        /** The wait before an automatic retry: 60 s, 120 s, 240 s, then every 5 min. */
        fun retryWaitMs(fails: Int): Long = (60_000L shl (fails - 1).coerceIn(0, 3)).coerceAtMost(300_000L)
    }
}
