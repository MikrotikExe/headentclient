package sk.tvhclient.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals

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
    fun anUnchangedTimeKeepsTheServersWindow() {
        for ((after, before) in listOf("18:00" to "23:00", "22:00" to "02:00", "06:00" to "12:00", "20:15" to "20:45")) {
            val rule = read(after, before)
            assertEquals(hm(after) to hm(before), autorecWindowToSave(rule.copy(enabled = false)))
            assertEquals(hm(after) to hm(before), autorecWindowToSave(rule.copy(name = "Renamed")))
        }
    }

    @Test
    fun aWindowWithOnlyOneEndIsKept() {
        // the app shows such a rule as "any time"
        assertEquals(hm("18:00") to -1, autorecWindowToSave(read("18:00", "Any")))
        assertEquals(-1 to hm("23:00"), autorecWindowToSave(read("Any", "23:00")))
    }

    @Test
    fun aTimeChosenInTheAppReplacesTheWindow() {
        val rule = read("18:00", "23:00")
        assertEquals(hm("20:45") to hm("21:15"), autorecWindowToSave(rule.copy(startMin = hm("21:00"))))
        assertEquals(-1 to -1, autorecWindowToSave(rule.copy(startMin = -1)))
    }

    @Test
    fun aNewRuleGetsThirtyMinutesAroundItsTime() {
        assertEquals(hm("19:45") to hm("20:15"), autorecWindowToSave(DvrAutorec(startMin = hm("20:00"))))
        assertEquals(hm("23:45") to hm("00:15"), autorecWindowToSave(DvrAutorec(startMin = 0)))
        assertEquals(-1 to -1, autorecWindowToSave(DvrAutorec()))
    }
}
