package sk.tvhclient.shared.epg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Issue #119: a guide row that stays on screen is tried again after a failure, and does not get old. */
class GuideReloadTest {
    private val min = 60_000L

    @Test
    fun aFailedRowIsRetriedAfterAMinuteAndNotBefore() {
        val r = GuideReload()
        r.failed("a", nowMs = 0, day = 1)
        assertFalse(r.dueWhileShown("a", min - 1, 1))
        assertTrue(r.dueWhileShown("a", min, 1))
    }

    @Test
    fun theWaitGrowsUpToFiveMinutes() {
        assertEquals(listOf(1, 2, 4, 5, 5, 5), (1..6).map { (GuideReload.retryWaitMs(it) / min).toInt() })
        val r = GuideReload()
        repeat(3) { r.failed("a", nowMs = 0, day = 1) }
        assertFalse(r.dueWhileShown("a", 3 * min, 1))
        assertTrue(r.dueWhileShown("a", 4 * min, 1))
    }

    @Test
    fun aGoodLoadEndsTheRetries() {
        val r = GuideReload()
        repeat(3) { r.failed("a", nowMs = 0, day = 1) }
        r.loaded("a", nowMs = 0, day = 1)
        assertFalse(r.dueWhileShown("a", 10 * min, 1))
        r.failed("a", nowMs = 0, day = 1)   // and the next failure starts from the shortest wait again
        assertTrue(r.dueWhileShown("a", min, 1))
    }

    @Test
    fun aGoodLoadIsRepeatedAfterThreeHoursOrOnANewDay() {
        val r = GuideReload()
        r.loaded("a", nowMs = 0, day = 1)
        assertFalse(r.dueWhileShown("a", 180 * min - 1, 1))
        assertTrue(r.dueWhileShown("a", 180 * min, 1))
        assertTrue(r.dueWhileShown("a", min, 2))
    }

    @Test
    fun aRowNotLoadedYetIsLeftToItsFirstLoad() {
        val r = GuideReload()
        assertTrue(r.dueOnShow("a", 0))
        assertFalse(r.dueWhileShown("a", 0, 1))
    }

    @Test
    fun aRowShownAgainLoadsAfterTenMinutesOrAfterAFailure() {
        val r = GuideReload()
        r.loaded("a", nowMs = 0, day = 1)
        assertFalse(r.dueOnShow("a", 10 * min - 1))
        assertTrue(r.dueOnShow("a", 10 * min))
        r.failed("a", nowMs = 0, day = 1)
        assertTrue(r.dueOnShow("a", 1))
    }

    @Test
    fun anEmptyOrShortGuideIsAskedForSoonerButNotEveryMinute() {
        val r = GuideReload()
        r.loaded("a", nowMs = 0, day = 1, short = true)
        assertFalse(r.dueWhileShown("a", 30 * min - 1, 1))
        assertTrue(r.dueWhileShown("a", 30 * min, 1))
        assertTrue(r.dueOnShow("a", 1))   // a row that comes back asks at once, as before
    }

    @Test
    fun aRefreshForgetsEverything() {
        val r = GuideReload()
        r.loaded("a", nowMs = 0, day = 1)
        r.clear()
        assertTrue(r.dueOnShow("a", 1))
    }
}
