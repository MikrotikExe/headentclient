package sk.tvhclient.shared.epg

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.Volatile
import sk.tvhclient.shared.currentTimeSeconds
import sk.tvhclient.shared.api.TvhApi
import sk.tvhclient.shared.api.TvhHttpException
import sk.tvhclient.shared.model.TvhServer

/**
 * M720: keeps the HTTP server's [LiveEpgStore] current.
 *
 * The window (now .. now + [LiveEpg.WINDOW_SEC]) is loaded with one paged grid query, then the
 * server's comet mailbox is polled (`/comet/poll`, a 10 s long poll — what the web interface
 * does) and every `epg` notification (created / updated / deleted event ids, notify.c) is applied:
 * the changed events are loaded by id, the deleted ones dropped. The window is reloaded as a whole
 * every [FULL_RELOAD_SEC] anyway (the comet carries ids only, so a created event is loaded and the
 * store keeps it when it falls into the window).
 *
 * Accounts without the "Web interface" right get 401/403 on the comet: then the window is simply
 * reloaded every [POLL_RELOAD_SEC] (the store is "fresh" for 15 minutes after a load) — still
 * current for the channel list and the player, just not to the second.
 *
 * One feed per server, started lazily by the first reader ([ensure]) and stopped after
 * [IDLE_STOP_SEC] without a reader (the app in the background): the data stays in the store.
 */
object HttpEpgFeed {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    @Volatile private var jobs: Map<String, Job> = emptyMap()

    private inline fun <T> locked(block: () -> T): T {
        while (!lock.tryLock()) { /* spin */ }
        try { return block() } finally { lock.unlock() }
    }

    /** Starts the feed for [server] if it is not running; a running one is only touched. */
    fun ensure(server: TvhServer) {
        val store = LiveEpg.store(server.id)
        store.touch()
        // MXC1: the app is in the background / the box in standby — the comet long poll would keep a
        // connection busy on the server; the first reader in front starts the feed again
        if (sk.tvhclient.shared.htsp.HtspSessions.backgroundHold) return
        locked {
            val j = jobs[server.id]
            if (j != null && j.isActive) return
            jobs = jobs + (server.id to scope.launch { run(server, store) })
        }
    }

    /** Stops the server's feed (server edited / removed). */
    fun stop(serverId: String) {
        locked { jobs[serverId]?.cancel(); jobs = jobs - serverId }
    }

    /** MXC1: stops the feeds of every server (the app went to the background); returns how many ran. */
    fun stopAll(): Int = locked {
        val running = jobs.values.count { it.isActive }
        for (j in jobs.values) j.cancel()
        jobs = emptyMap()
        running
    }

    private suspend fun run(server: TvhServer, store: LiveEpgStore) {
        val api = TvhApi(server, retryAttempts = 2)
        var boxid: String? = null
        var cometOk = true
        var lastFull = 0L
        var lastProbe = 0L
        var failures = 0
        val me = kotlin.coroutines.coroutineContext[Job]
        try {
            while (kotlin.coroutines.coroutineContext.isActive) {
                val now = currentTimeSeconds()
                if (now - store.lastUseSec > IDLE_STOP_SEC) break
                val reloadEvery = if (cometOk) FULL_RELOAD_SEC else POLL_RELOAD_SEC
                if (lastFull == 0L || now - lastFull >= reloadEvery) {
                    try {
                        val list = api.epgWindow(now + LiveEpg.WINDOW_SEC)
                        store.replaceAll(list, now)
                        store.markSynced(alive = cometOk, nowSec = now)
                        lastFull = now
                        failures = 0
                    } catch (e: Throwable) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        failures++
                        store.markFeedDead()
                        delay(minOf(60_000L, 5_000L * failures))
                        continue
                    }
                }
                // M874: programmes running past their scheduled end (see probeOverruns)
                if (now - lastProbe >= OVERRUN_PROBE_SEC) {
                    lastProbe = now
                    try { probeOverruns(api, store, now) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Throwable) { }
                }
                if (cometOk) {
                    try {
                        val reply = api.cometPoll(boxid, immediate = boxid == null)
                        if (reply.boxid != null) boxid = reply.boxid
                        // M738 (audit B17): the mailbox has already moved on — when loading the changed
                        // events fails, the changes are lost; a full reload of the window right away
                        // replaces them (until now stale now/next counted as fresh for up to 30 min)
                        try { apply(reply.messages, api, store) }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Throwable) { lastFull = 0L }
                        failures = 0
                    } catch (e: TvhHttpException) {
                        when (e.httpCode) {
                            401, 403, 404 -> {            // no "Web interface" right / no comet: polling only
                                cometOk = false
                                store.markSynced(alive = false, nowSec = currentTimeSeconds())
                            }
                            400 -> {                      // the mailbox expired (server restart) -> a new one
                                boxid = null
                                // M731 (audit R11): a proxy that answers 400 for good must not spin
                                failures++; delay(minOf(60_000L, 2_000L * failures))
                            }
                            else -> { failures++; delay(minOf(60_000L, 5_000L * failures)) }
                        }
                    } catch (e: Throwable) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        failures++
                        if (failures >= 3) store.markFeedDead()
                        delay(minOf(60_000L, 5_000L * failures))
                    }
                } else {
                    delay(POLL_IDLE_MS)
                }
            }
        } finally {
            store.markFeedDead()
            runCatching { api.close() }
            locked { if (jobs[server.id] === me) jobs = jobs - server.id }
        }
    }

    /**
     * M874: over HTTP "now" was decided by the schedule alone, so when a broadcast ran late (a match
     * with extra time, a live show) the list showed the next programme while the previous one was
     * still on air — over HTSP the server's pointer keeps the running one (M715). The HTTP API has
     * no such pointer and its grid never returns a programme past its end, but the server keeps an
     * overrunning programme in its schedule (epg.c: the channel timer does not expire the current
     * event while the broadcaster reports it as running) and `events/load` still returns it by id.
     * So the programmes that ended a minute or more ago are asked for by id: the ones the server
     * still has become the channel's pointer, exactly like the HTSP one; the rest is cleared.
     * A programme that is being recorded is left out — the recording keeps it alive on the server
     * after its end (the padding), which says nothing about what is on air.
     */
    private suspend fun probeOverruns(api: TvhApi, store: LiveEpgStore, now: Long) {
        val candidates = store.overrunCandidates(now)
        if (candidates.isEmpty()) { store.retainNowPointers(emptySet()); return }
        val alive = api.epgLoad(candidates.values)
            .filter { it.dvrUuid.isBlank() && it.stop <= now }
            .mapNotNull { it.eventId }.toHashSet()
        val keep = HashSet<String>()
        for ((ch, id) in candidates) {
            if (id in alive) { keep.add(ch); store.setNowPointer(ch, id) }
        }
        store.retainNowPointers(keep)
    }

    /** The `epg` notifications: {"notificationClass":"epg","create":[ids],"update":[ids],"delete":[ids]}. */
    private suspend fun apply(messages: List<JsonObject>, api: TvhApi, store: LiveEpgStore) {
        if (messages.isEmpty()) return
        val created = LinkedHashSet<Long>()
        val updated = LinkedHashSet<Long>()
        val deleted = HashSet<Long>()
        for (m in messages) {
            if ((m["notificationClass"] as? JsonPrimitive)?.content != "epg") continue
            ids(m["create"]).let { created.addAll(it) }
            ids(m["update"]).let { updated.addAll(it) }
            ids(m["delete"]).let { deleted.addAll(it) }
        }
        created.removeAll(deleted); updated.removeAll(deleted)
        if (deleted.isNotEmpty()) store.delete(deleted)
        // M731 (audit R10): an update matters only for an event we hold (the rest is outside the
        // window and the store would drop it anyway — an EIT wave listed hundreds of them); a
        // created event may fall into the window, so creates go first, up to the per-poll cap
        val known = store.knownIds
        val wanted = ArrayList<Long>()
        for (id in created) { if (wanted.size >= MAX_LOAD_PER_POLL) break; wanted.add(id) }
        for (id in updated) { if (wanted.size >= MAX_LOAD_PER_POLL) break; if (id in known && id !in created) wanted.add(id) }
        if (wanted.isNotEmpty()) {
            val list = api.epgLoad(wanted)
            if (list.isNotEmpty()) store.upsert(list)
        }
    }

    private fun ids(el: kotlinx.serialization.json.JsonElement?): List<Long> =
        (el as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.toLongOrNull() } ?: emptyList()

    /** With the comet the window is reloaded this often (a safety net against a missed message). */
    const val FULL_RELOAD_SEC = 30 * 60L
    /** Without the comet (no "Web interface" right) the window is reloaded this often. */
    const val POLL_RELOAD_SEC = 10 * 60L
    const val POLL_IDLE_MS = 30_000L
    /** M874: how often the programmes past their end are checked on the server. */
    const val OVERRUN_PROBE_SEC = 30L
    /** No reader for this long -> the feed stops (the data stays). */
    const val IDLE_STOP_SEC = 300L
    /** An EIT storm can list thousands of ids; one poll loads at most this many (the reload covers the rest). */
    const val MAX_LOAD_PER_POLL = 300
}
