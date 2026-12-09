package sk.tvhclient.shared.net

import okhttp3.ConnectionPool

/**
 * MXC1: the one OkHttp connection pool of every HTTP client of the app — the API clients (Ktor,
 * [tvhHttpClient]) and the app's own OkHttp clients (TvhOkHttp: the HTTP feeder, the DVR proxy,
 * teletext, picons). A connection that finished its request waits in the pool (keep-alive, up to
 * 5 minutes); the app in the background or the box in standby must not hold one open on the
 * server, so the connection slot guard empties the pool then ([evictIdle]). A connection still in
 * use (a running download, a playing stream) is not in the idle set and stays.
 */
object TvhHttpPool {
    val pool: ConnectionPool = ConnectionPool()

    /** Closes every idle connection of the pool; returns how many were idle before. */
    fun evictIdle(): Int {
        val before = runCatching { pool.idleConnectionCount() }.getOrDefault(0)
        runCatching { pool.evictAll() }
        return before
    }
}
