package sk.tvhclient.shared.epg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import sk.tvhclient.shared.model.EpgEvent

/** M937 (issue #52): the open guide brought up to date from the live window. */
class GuideLiveMergeTest {

    private val now = 1_800_000_000L
    private val end = now + LiveEpg.WINDOW_SEC

    private fun ev(id: Long, start: Long, stop: Long, title: String = "t$id") =
        EpgEvent(eventId = id, channelUuid = "5", channelName = "", start = start, stop = stop, title = title)

    private val past = ev(1, now - 7200, now - 3600)
    private val later = ev(9, end + 3600, end + 7200)

    @Test
    fun aRewrittenTitleReplacesThePlaceholder() {
        val have = listOf(past, ev(2, now - 60, now + 240, "Station"), later)
        val win = listOf(ev(2, now - 60, now + 240, "Song"))
        assertEquals(listOf("t1", "Song", "t9"), GuideLiveMerge.merge(have, win, end)?.map { it.title })
    }

    @Test
    fun aReplacementWithAnotherStartLeavesNoTraceOfTheOldOne() {
        val have = listOf(past, ev(2, now - 60, now + 240, "Station"), later)
        for (start in listOf(now - 90, now - 30)) {   // earlier or later than the placeholder
            val win = listOf(ev(3, start, now + 200, "Song"))
            assertEquals(listOf(1L, 3L, 9L), GuideLiveMerge.merge(have, win, end)?.map { it.eventId })
        }
    }

    @Test
    fun nothingChangedIsNull() {
        val have = listOf(past, ev(2, now - 60, now + 240), later)
        assertNull(GuideLiveMerge.merge(have, listOf(ev(2, now - 60, now + 240)), end))
        assertNull(GuideLiveMerge.merge(have, emptyList(), end))
    }

    @Test
    fun withoutAPushFeedTheLoadedListWins() {
        val list = listOf(ev(2, now - 60, now + 240, "Song"))
        val old = ev(2, now - 60, now + 240, "Station")
        assertEquals(listOf("Song"), GuideLiveMerge.withOverrun(list, listOf(old)).map { it.title })
        val over = ev(1, now - 3600, now - 120, "Match").copy(running = true, runningAt = now)
        assertEquals(listOf("Match", "Song"), GuideLiveMerge.withOverrun(list, listOf(over, old)).map { it.title })
    }
}
