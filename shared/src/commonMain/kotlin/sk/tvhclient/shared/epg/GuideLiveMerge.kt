package sk.tvhclient.shared.epg

import sk.tvhclient.shared.model.EpgEvent
import sk.tvhclient.shared.storage.EpgCacheCodec

/** M937 (issue #52): the loaded guide of a channel brought up to date from the live window. */
object GuideLiveMerge {

    /**
     * [have] with the hours of the live [window] replaced by it: an entry the server rewrote, moved or
     * deleted there is gone, the past before the window and the days after it stay. Null when that
     * changes nothing (the caller then keeps its list, and the guide is not drawn again).
     */
    fun merge(have: List<EpgEvent>, window: List<EpgEvent>, windowEnd: Long): List<EpgEvent>? {
        if (window.isEmpty()) return null
        val fresh = EpgCacheCodec.compact(LiveEpg.mergeWindow(have, window, windowEnd))
        val merged = EpgCacheCodec.mergeChannel(mapOf(KEY to have), KEY, fresh)[KEY] ?: return null
        return if (merged == have) null else merged
    }

    /** [list] as it is, with the programme the [window] knows to be running past its end (M874). */
    fun withOverrun(list: List<EpgEvent>, window: List<EpgEvent>): List<EpgEvent> {
        val run = window.filter { w -> w.running && list.none { it.eventId == w.eventId } }
        return if (run.isEmpty()) list else (run + list).sortedBy { it.start }
    }

    private const val KEY = "c"
}
