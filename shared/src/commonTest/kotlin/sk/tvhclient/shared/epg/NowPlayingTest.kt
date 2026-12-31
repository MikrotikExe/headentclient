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
    fun sameStartTheNewerEventWins() {
        // issue #52: a placeholder and the entry that replaced it start at the same moment
        val events = listOf(ev(7, now - 30, now + 270, "Station"), ev(8, now - 30, now + 180, "Artist - Song"))
        assertEquals(8L, NowPlaying.pick(events, now)?.eventId)
        assertEquals(8L, NowPlaying.pick(events.reversed(), now)?.eventId)
        // without event ids the result is still one of them, not a crash
        val noIds = events.map { it.copy(eventId = null) }
        assertEquals(now - 30, NowPlaying.pick(noIds, now)?.start)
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

    @Test
    fun theRowNamesTheSameSongAsTheMiniPlayer() {
        val events = listOf(ev(1, now - 200, now + 100), ev(2, now - 10, now + 180))
        assertEquals(NowPlaying.pick(events, now), NowPlaying.forRow(events, now))
        // an overrunning programme is still shown in the row (M715)
        val over = ev(3, now - 600, now - 60).copy(running = true, runningAt = now)
        assertEquals(3L, NowPlaying.forRow(listOf(over), now)?.eventId)
    }
}
