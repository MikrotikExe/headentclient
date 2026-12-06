package sk.tvhclient.shared.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * M832: called from a `catch (e: Throwable)` / `runCatching { }.onFailure { }` around a suspend call —
 * a cancelled caller must leave instead of getting a "failed" result or an empty list that it then
 * shows or caches. Rethrows only when the CALLING coroutine is really cancelled; a
 * CancellationException that merely leaked out of something else (an HTTP client closed under a
 * running request) stays the ordinary failure it has always been.
 */
suspend fun rethrowIfCancelled(e: Throwable) {
    if (e is CancellationException) currentCoroutineContext().ensureActive()
}
