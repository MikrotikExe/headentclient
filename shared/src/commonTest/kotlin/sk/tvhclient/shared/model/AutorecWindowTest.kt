package sk.tvhclient.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Issue #82: saving a rule must not narrow a start window made outside the app. */
class AutorecWindowTest {
    private fun hm(s: String) = parseHm(s)

    /** A rule as both services read it from the server. */
    private fun read(after: String, before: String) = DvrAutorec(
        id = "r1", title = "News",
        startMin = autorecAround(hm(after), hm(before)),
        startAfterRead = hm(after), startBeforeRead = hm(before)
    )

    @Test
    fun anUnchangedTimeSendsNoWindow() {
        for ((after, before) in listOf("18:00" to "23:00", "22:00" to "02:00", "18:00" to "23:30", "20:15" to "20:45",
                                       "18:00" to "Any", "Any" to "23:00", "Any" to "Any")) {
            assertNull(autorecWindowToSend(read(after, before).copy(name = "Renamed")), "$after-$before")
        }
    }

    @Test
    fun aTimeChosenInTheAppReplacesTheWindow() {
        val rule = read("18:00", "23:00")
        assertEquals(hm("20:45") to hm("21:15"), autorecWindowToSend(rule.copy(startMin = hm("21:00"))))
        assertEquals(-1 to -1, autorecWindowToSend(rule.copy(startMin = -1)))
    }

    @Test
    fun aNewRuleGetsThirtyMinutesAroundItsTime() {
        assertEquals(hm("19:45") to hm("20:15"), autorecWindowToSend(DvrAutorec(startMin = hm("20:00"))))
        assertEquals(hm("23:45") to hm("00:15"), autorecWindowToSend(DvrAutorec(startMin = 0)))
        assertEquals(-1 to -1, autorecWindowToSend(DvrAutorec()))
    }

    @Test
    fun confirmingTheTimeShownIsNotAChange() {
        val rule = read("18:00", "23:30")   // the middle is 20:45, the form shows 20:30
        assertEquals(hm("20:30"), autorecAroundShown(rule.startMin))
        val same = rule.copy(startMin = autorecAroundPicked(hm("20:30"), rule.startMin))
        assertNull(autorecWindowToSend(same))
        val other = rule.copy(startMin = autorecAroundPicked(hm("21:00"), rule.startMin))
        assertEquals(hm("20:45") to hm("21:15"), autorecWindowToSend(other))
        assertEquals(-1, autorecAroundPicked(-1, rule.startMin))
        assertEquals(-1, autorecAroundPicked(-1, -1))
    }
}
