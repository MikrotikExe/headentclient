package sk.tvhclient.shared.api

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** M832: the per-server session cache and the service types kept in it. */
class ServerSessionCacheTest {
    private var now = 1_000_000L

    @Test
    fun aValueLivesUntilTheTtlAndOnlyForItsConnection() {
        val c = ServerSessionCache<String>(ttlSec = 60, nowSec = { now })
        assertNull(c.get("s1", "k"))
        c.put("s1", "k", "v")
        assertEquals("v", c.get("s1", "k"))
        assertNull(c.get("s1", "other account"))
        assertNull(c.get("s2", "k"))
        now += 59
        assertEquals("v", c.get("s1", "k"))
        now += 1
        assertNull(c.get("s1", "k"))
    }

    @Test
    fun aClockSetBackEndsTheEntry() {
        val c = ServerSessionCache<String>(ttlSec = 60, nowSec = { now })
        c.put("s1", "k", "v")
        now -= 10
        assertNull(c.get("s1", "k"))
    }

    @Test
    fun forgetDropsOnlyThatServer() {
        val c = ServerSessionCache<String>(ttlSec = 60, nowSec = { now })
        c.put("s1", "k", "a")
        c.put("s2", "k", "b")
        c.forget("s1")
        assertNull(c.get("s1", "k"))
        assertEquals("b", c.get("s2", "k"))
    }

    @Test
    fun theGridIsReadOnceAndOnlyTheNeededServicesAreKept() = runTest {
        val c = ServiceTypeCache(ttlSec = 60, nowSec = { now })
        var fetches = 0
        val grid = mapOf("a" to "TV", "b" to "Radio", "unused" to "TV")
        val fetch: suspend () -> Map<String, String> = { fetches++; grid }
        val first = c.get("s1", "k", setOf("a", "b", "untyped"), fetch)
        assertEquals(mapOf("a" to "TV", "b" to "Radio", "untyped" to ""), first)
        assertEquals(first, c.get("s1", "k", setOf("a", "b", "untyped"), fetch))
        assertEquals(first, c.get("s1", "k", setOf("b"), fetch))   // a subset (the Radio tab)
        assertEquals(1, fetches)
    }

    @Test
    fun aNewServiceAnotherAccountTheTtlAndForgetReadTheGridAgain() = runTest {
        val c = ServiceTypeCache(ttlSec = 60, nowSec = { now })
        var fetches = 0
        val fetch: suspend () -> Map<String, String> = { fetches++; mapOf("a" to "TV", "new" to "Radio") }
        c.get("s1", "k", setOf("a"), fetch)
        assertEquals("Radio", c.get("s1", "k", setOf("a", "new"), fetch)["new"])   // a channel added on the server
        assertEquals(2, fetches)
        c.get("s1", "k2", setOf("a"), fetch)
        assertEquals(3, fetches)
        now += 60
        c.get("s1", "k2", setOf("a"), fetch)
        assertEquals(4, fetches)
        c.forget("s1")
        c.get("s1", "k2", setOf("a"), fetch)
        assertEquals(5, fetches)
    }

    @Test
    fun anEmptyOrFailedGridIsNotKept() = runTest {
        val c = ServiceTypeCache(ttlSec = 60, nowSec = { now })
        var fetches = 0
        assertEquals(emptyMap(), c.get("s1", "k", setOf("a")) { fetches++; emptyMap() })
        assertFailsWith<IllegalStateException> {
            c.get("s1", "k", setOf("a")) { fetches++; throw IllegalStateException("403") }
        }
        assertEquals("TV", c.get("s1", "k", setOf("a")) { fetches++; mapOf("a" to "TV") }["a"])
        assertEquals(3, fetches)
    }
}
