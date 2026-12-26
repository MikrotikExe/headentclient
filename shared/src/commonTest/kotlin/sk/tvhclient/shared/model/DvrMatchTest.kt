package sk.tvhclient.shared.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Issue #88: "Record" must not cancel another recording that only overlaps the programme. */
class DvrMatchTest {
    private fun t(h: Int, m: Int = 0) = (h * 60L + m) * 60L

    @Test
    fun theProgrammesOwnRecordingMatches() {
        assertTrue(DvrMatch.same(t(20), t(21), t(20), t(21)))
        assertTrue(DvrMatch.same(t(19, 55), t(21, 10), t(20), t(21)))   // a time rule with a margin
        assertTrue(DvrMatch.same(t(20, 10), t(21, 10), t(20), t(21)))   // the guide moved a little
    }

    @Test
    fun aPartlyOverlappingRecordingDoesNot() {
        assertFalse(DvrMatch.same(t(20), t(22), t(21, 30), t(22, 30)))
        assertFalse(DvrMatch.same(t(20), t(22), t(20), t(21)))
        assertFalse(DvrMatch.same(t(20), t(21), t(21), t(22)))
        assertFalse(DvrMatch.same(t(20), t(20), t(20), t(21)))
    }

    @Test
    fun aRunningRecordingInItsPaddingIsNotOfTheNextProgramme() {
        assertFalse(DvrMatch.coversRunning(t(19), t(20), t(20), t(21)))
        assertTrue(DvrMatch.coversRunning(t(20), t(21), t(20), t(21)))
        assertTrue(DvrMatch.coversRunning(t(18), t(23), t(20), t(21)))
        assertFalse(DvrMatch.coversRunning(t(18), t(20, 30), t(20), t(21)))
    }
}
