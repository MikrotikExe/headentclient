package sk.tvhclient.shared.epg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Issue #118: a guide row that has scrolled away does not hold up the rows on screen. */
class GuideRowLoadsTest {
    /** Rows whose downloads end only when the test says so. */
    private class Guide(private val scope: CoroutineScope) {
        val loads = GuideRowLoads(parallel = 2)
        val started = ArrayList<String>()
        private val running = HashMap<String, CompletableDeferred<Unit>>()

        fun show(uuid: String, isFresh: Boolean = false) {
            loads.shown(uuid)
            ask(uuid, isFresh)
        }

        /** The row asks again without coming on screen again (a refresh). */
        fun ask(uuid: String, isFresh: Boolean = false, silent: Boolean = false) {
            if (!loads.request(uuid, isFresh, silent)) return
            scope.launch {
                loads.load(uuid) {
                    started.add(uuid)
                    CompletableDeferred<Unit>().also { running[uuid] = it }.await()
                }
            }
        }

        fun finish(uuid: String) { running.remove(uuid)!!.complete(Unit) }
    }

    private fun TestScope.guide() = Guide(backgroundScope)

    @Test
    fun rowsScrolledPastAreNotLoadedBeforeTheVisibleOnes() = runTest {
        val g = guide()
        val passed = (1..50).map { "p$it" }
        passed.forEach { g.show(it); runCurrent() }
        passed.forEach { g.loads.gone(it) }
        g.show("a"); g.show("b"); runCurrent()
        assertEquals(listOf("p1", "p2"), g.started)   // these were loading already

        g.finish("p1"); g.finish("p2"); runCurrent()
        assertEquals(listOf("p1", "p2", "a", "b"), g.started)
        g.finish("a"); g.finish("b"); runCurrent()
        assertTrue(g.loads.idle)
    }

    @Test
    fun atMostTwoLoadAtOnceInTheOrderAsked() = runTest {
        val g = guide()
        listOf("a", "b", "c", "d").forEach { g.show(it) }
        runCurrent()
        assertEquals(listOf("a", "b"), g.started)
        g.finish("b"); runCurrent()
        assertEquals(listOf("a", "b", "c"), g.started)
    }

    @Test
    fun aRowThatComesBackWhileWaitingIsLoadedOnce() = runTest {
        val g = guide()
        listOf("a", "b", "c").forEach { g.show(it) }
        runCurrent()
        g.loads.gone("c")
        g.show("c")
        g.finish("a"); g.finish("b"); runCurrent()
        assertEquals(listOf("a", "b", "c"), g.started)
    }

    @Test
    fun aChannelShownByTwoGuidesStaysUntilBothAreGone() = runTest {
        val g = guide()
        listOf("a", "b", "c").forEach { g.show(it) }
        g.show("c"); runCurrent()   // the new guide asks before the old one is gone
        g.loads.gone("c")
        g.finish("a"); g.finish("b"); runCurrent()
        assertEquals(listOf("a", "b", "c"), g.started)
    }

    @Test
    fun aDroppedRowIsLoadedWhenItIsShownAgain() = runTest {
        val g = guide()
        listOf("a", "b", "c").forEach { g.show(it) }
        runCurrent()
        g.loads.gone("c")
        g.finish("a"); g.finish("b"); runCurrent()
        assertEquals(listOf("a", "b"), g.started)
        assertTrue(g.loads.idle)

        g.show("c"); runCurrent()
        assertEquals(listOf("a", "b", "c"), g.started)
    }

    @Test
    fun aFreshRowIsNotLoaded() = runTest {
        val g = guide()
        g.show("a", isFresh = true); runCurrent()
        assertEquals(emptyList(), g.started)
        assertTrue(g.loads.idle)
    }

    @Test
    fun afterAResetTheOldRoundIsDroppedAndTheNewOneKept() = runTest {
        val g = guide()
        listOf("a", "b", "c").forEach { g.show(it) }
        runCurrent()
        g.loads.reset()
        g.show("c"); runCurrent()   // asked again by the new round, waits behind a and b
        g.finish("a"); runCurrent()
        assertEquals(listOf("a", "b", "c"), g.started)
        g.finish("b"); runCurrent()
        assertFalse(g.loads.idle)   // the old round's a and b do not end the new round's c
        g.finish("c"); runCurrent()
        assertTrue(g.loads.idle)
    }

    @Test
    fun aResetKeepsTheRowsShown() = runTest {
        val g = guide()
        listOf("a", "b", "c").forEach { g.show(it) }
        runCurrent()
        g.loads.reset()
        // a refresh only asks again, the rows have not left the screen
        listOf("a", "b", "c").forEach { g.ask(it) }
        g.finish("a"); g.finish("b"); runCurrent()   // the downloads of the old round
        assertEquals(listOf("a", "b", "a", "b"), g.started)
        g.finish("a"); g.finish("b"); runCurrent()
        assertEquals(listOf("a", "b", "a", "b", "c"), g.started)
    }

    /** Issue #119: the loading indicator is for what the rows asked for, not for the automatic reloads. */
    @Test
    fun automaticReloadsDoNotCountAsAsking() = runTest {
        val g = guide()
        listOf("a", "b", "c").forEach { g.show(it) }
        runCurrent()
        g.finish("a"); g.finish("b"); runCurrent()
        g.ask("a", silent = true); g.ask("b", silent = true); runCurrent()
        assertTrue(g.loads.asking)    // c
        g.finish("c"); runCurrent()
        assertFalse(g.loads.asking)   // a and b are loaded again
        assertFalse(g.loads.idle)
    }

    @Test
    fun aRowThatAsksWhileItsReloadWaitsCounts() = runTest {
        val g = guide()
        listOf("a", "b", "c").forEach { g.loads.shown(it); g.ask(it, silent = true) }
        runCurrent()
        assertFalse(g.loads.asking)
        g.loads.gone("c")
        g.show("c", isFresh = true)
        assertFalse(g.loads.asking)
        g.ask("c")
        assertTrue(g.loads.asking)
        g.finish("a"); g.finish("b"); runCurrent()
        assertEquals(listOf("a", "b", "c"), g.started)   // once
        assertTrue(g.loads.asking)
        g.finish("c"); runCurrent()
        assertFalse(g.loads.asking)
    }

    @Test
    fun afterAResetOnlyTheNewRoundCounts() = runTest {
        val g = guide()
        g.show("a"); g.show("b"); runCurrent()
        g.loads.reset()
        assertFalse(g.loads.asking)   // nothing of the old round holds the indicator on
        g.ask("a"); runCurrent()
        g.finish("a"); g.finish("b"); runCurrent()   // the old round's
        assertTrue(g.loads.asking)
        g.finish("a"); runCurrent()
        assertFalse(g.loads.asking)
    }

    @Test
    fun aFailedLoadFreesItsPlace() = runTest {
        val loads = GuideRowLoads(parallel = 1)
        loads.shown("a"); loads.shown("b")
        assertTrue(loads.request("a", isFresh = false))
        val failed = runCatching { loads.load("a") { throw IllegalStateException("boom") } }
        assertTrue(failed.isFailure)
        assertTrue(loads.idle)
        assertTrue(loads.request("b", isFresh = false))
        var ran = false
        loads.load("b") { ran = true }
        assertTrue(ran)
    }
}
