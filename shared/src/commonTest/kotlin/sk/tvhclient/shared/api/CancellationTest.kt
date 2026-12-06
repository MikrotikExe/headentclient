package sk.tvhclient.shared.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** M832: a cancelled caller leaves; a failure (even a leaked CancellationException) stays a failure. */
class CancellationTest {
    private suspend fun guarded(block: suspend () -> String): String =
        try { block() } catch (e: Throwable) { rethrowIfCancelled(e); "failed" }

    @Test
    fun anOrdinaryFailureStaysAFailure() = runTest {
        assertEquals("failed", guarded { throw IllegalStateException("boom") })
    }

    @Test
    fun aLeakedCancellationInALiveCoroutineStaysAFailure() = runTest {
        assertEquals("failed", guarded { throw CancellationException("client closed") })
    }

    @Test
    fun aCancelledCallerGetsNoResult() = runTest {
        val started = CompletableDeferred<Unit>()
        var result: String? = null
        val job = launch {
            result = guarded { started.complete(Unit); CompletableDeferred<String>().await() }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(null, result)
    }

    @Test
    fun runCatchingFormRethrowsToo() = runTest {
        val started = CompletableDeferred<Unit>()
        var result: List<Int>? = null
        val job = launch {
            result = runCatching { started.complete(Unit); CompletableDeferred<List<Int>>().await() }
                .onFailure { rethrowIfCancelled(it) }.getOrDefault(emptyList())
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(null, result)
    }
}
