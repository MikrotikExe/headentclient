package sk.tvhclient.shared.epg

import sk.tvhclient.shared.model.EpgEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a station plays now, from its guide (NowPlaying, the background radio). */
class NowPlayingTest {
    private val now = 1_000_000L
    private fun ev(id: Long, start: Long, stop: Long, title: String = "Song $id") =
        EpgEvent(eventId = id, start = start, stop = stop, title = title)

    @Test
    fun theRunningProgramme() {
        val events = listOf(ev(1, now - 600, now - 60), ev(2, now - 60, now + 120), ev(3, now + 120, now + 300))
        assertEquals(2L, NowPlaying.pick(events, now)?.eventId)
    }

    @Test
    fun overlappingSongsTheLaterStartWins() {
        // issue #54: a song pushed before the previous one's announced end replaces it
        val events = listOf(ev(1, now - 200, now + 400), ev(2, now - 30, now + 180))
        assertEquals(2L, NowPlaying.pick(events, now)?.eventId)
        // the order of the list does not matter (the HTTP "now" query comes newest first)
        assertEquals(2L, NowPlaying.pick(events.reversed(), now)?.eventId)
    }

    @Test
    fun startsNowCountsEndsNowDoesNot() {
        assertEquals(2L, NowPlaying.pick(listOf(ev(1, now - 100, now), ev(2, now, now + 100)), now)?.eventId)
        assertNull(NowPlaying.pick(listOf(ev(1, now - 100, now)), now))
    }

    @Test
    fun aGapInTheGuide() {
        assertNull(NowPlaying.pick(listOf(ev(1, now - 600, now - 60), ev(2, now + 60, now + 300)), now))
    }

    @Test
    fun noTitleIsSkipped() {
        val events = listOf(ev(1, now - 300, now + 300), ev(2, now - 10, now + 100, title = " "))
        assertEquals(1L, NowPlaying.pick(events, now)?.eventId)
    }

    @Test
    fun noAnswer() {
        assertNull(NowPlaying.pick(null, now))
        assertNull(NowPlaying.pick(emptyList(), now))
    }

    @Test
    fun theNowListAndTheWholeGuideGiveTheSameProgramme() {
        // the 30 s question gets only what has started; the full fetch gets the whole guide ahead —
        // both must lead to the same programme
        val guide = listOf(ev(1, now - 200, now + 400), ev(2, now - 30, now + 180)) +
            (3L..200L).map { ev(it, now + it * 300, now + it * 300 + 300) }
        val nowOnly = guide.filter { it.start <= now }
        assertEquals(NowPlaying.pick(guide, now), NowPlaying.pick(nowOnly, now))
    }
}
