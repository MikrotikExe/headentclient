package sk.tvhclient.shared.api

import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * M832: one value per server kept for a while in the process — what several screens ask the server
 * for again and again although it hardly ever changes. An entry belongs to the connection it was
 * read over ([key]: address + account), so another account or address never sees it; it ends after
 * [ttlSec] or by [forget] (a manual reload).
 *
 * Writers may race (two servers stored at the same moment can lose one entry) — that is only a
 * cache miss, the value is then read from the server as before.
 */
internal class ServerSessionCache<T : Any>(
    private val ttlSec: Long,
    private val nowSec: () -> Long = { sk.tvhclient.shared.currentTimeSeconds() }
) {
    private class Entry<T>(val key: String, val ts: Long, val value: T)

    @Volatile private var entries: Map<String, Entry<T>> = emptyMap()   // server id -> entry

    fun get(serverId: String, key: String): T? {
        val e = entries[serverId] ?: return null
        if (e.key != key) return null
        val age = nowSec() - e.ts
        if (age in 0 until ttlSec) return e.value
        // a clock set back also ends the entry. MXM8: an ended entry is dropped — it used to stay
        // (the channel list of every server ever used) until the next load of that server replaced it
        forget(serverId)
        return null
    }

    fun put(serverId: String, key: String, value: T) {
        entries = entries + (serverId to Entry(key, nowSec(), value))
    }

    fun forget(serverId: String) {
        if (serverId in entries) entries = entries - serverId
    }
}

/**
 * M832: service uuid -> service type ("Radio" / "TV", "" = the server gave none) for the services
 * the channels use. api/mpegts/service/grid is usually the largest JSON of a session and was
 * downloaded with every channel load (the TV list, the Radio tab and the archive, each on its own).
 *
 * Only the services of the loaded channels are kept (the grid of a satellite server lists tens of
 * thousands). A channel with a service the entry does not know (a new channel) reads the grid again,
 * as does a failed or empty answer, which is never stored.
 */
internal class ServiceTypeCache(
    ttlSec: Long,
    nowSec: () -> Long = { sk.tvhclient.shared.currentTimeSeconds() }
) {
    private val cache = ServerSessionCache<Map<String, String>>(ttlSec, nowSec)
    // two loads that start together (TV + Radio at start): the second waits for the first one's grid
    private val mutex = Mutex()

    suspend fun get(
        serverId: String,
        key: String,
        needed: Set<String>,
        fetch: suspend () -> Map<String, String>
    ): Map<String, String> = mutex.withLock {
        cache.get(serverId, key)?.let { if (it.keys.containsAll(needed)) return@withLock it }
        val grid = fetch()
        if (grid.isEmpty()) return@withLock grid
        val kept = HashMap<String, String>(needed.size * 2)
        for (uuid in needed) kept[uuid] = grid[uuid] ?: ""
        cache.put(serverId, key, kept)
        kept
    }

    fun forget(serverId: String) = cache.forget(serverId)
}
