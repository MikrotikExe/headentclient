package sk.tvhclient.shared.htsp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import sk.tvhclient.shared.currentTimeSeconds
import sk.tvhclient.shared.monoSeconds
import sk.tvhclient.shared.epg.LiveEpg
import sk.tvhclient.shared.model.TvhServer

/**
 * M693: ONE persistent HTSP connection per server for the whole app — the way Kodi (pvr.hts) works.
 *
 * Until now the app opened a short-lived HTSP connection for every data request (channels, EPG,
 * recordings, profiles, capabilities) and the stream had one more of its own. Tvheadend counts them
 * against the account's connection limit, so with a limit of 1 every data request during playback was
 * held for 5 s and refused — thousands of "multiple connections are not allowed" a day (M692 stopped
 * the loops, this removes the cause).
 *
 * Now:
 *  - the session connects once (HtspData.connectWithRetry: retries, remembered IP, connlimit backoff),
 *  - a single reader coroutine reads every message: replies go to the waiting [request] by `seq`,
 *    subscription messages to their [HtspSubscription], async metadata to [model],
 *  - channels, tags and recordings come as async metadata (enableAsyncMetadata, epg=0) and the server
 *    keeps them up to date by itself; the daily guide is asked for on demand with getEvents / epgQuery
 *    over the same connection (a full EPG push of all channels was dropped earlier for speed and memory
 *    on weak boxes). M720: the next hours of every channel ARE pushed again — a bounded window
 *    (enableAsyncMetadata epg=1 + epgMaxTime, asked for after the initial sync) kept in LiveEpg, so
 *    now/next everywhere in the app is as current as in Kodi,
 *  - a stream is a subscription on the same connection — Tvheadend only re-launches the connection as
 *    a streaming one, so it still counts as one,
 *  - a keepalive every 10 s (M408) keeps NAT/routers from dropping the idle connection,
 *  - the connection is closed after [IDLE_CLOSE_SEC] without use and without a stream; a dead
 *    connection fails all waiting requests and subscriptions and the next use reconnects.
 */
class HtspSession internal constructor(
    val server: TvhServer,
    private val client: HtspClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val pending = HashMap<Int, CompletableDeferred<Map<String, Any?>>>()
    private val subs = HashMap<Int, HtspSubscription>()
    private var nextSubId = 1_000_000   // well away from the request seq numbers (readability of logs)

    @kotlin.concurrent.Volatile var alive = true
        private set
    @kotlin.concurrent.Volatile private var lastRecvSec = monoSeconds()
    @kotlin.concurrent.Volatile internal var lastUseSec = monoSeconds()
        private set

    val serverCapabilities: List<String> get() = client.serverCapabilities
    val serverVersion: Long? get() = client.serverVersion
    val serverSwVersion: String? get() = client.serverSwVersion
    val serverName: String? get() = client.serverName
    /** M471: the rights from accessUpdate (arrives right after login and on every change). */
    val access: HtspClient.Access? get() = client.access
    /** MXC1: the server limits the streams of this account (limitall / limitstreaming > 0). */
    val hasStreamLimit: Boolean get() = client.access?.hasStreamLimit == true

    // ---- async metadata model (channels, tags, recordings) ----
    private val channels = LinkedHashMap<Long, MutableMap<String, Any?>>()
    private val tags = LinkedHashMap<Long, MutableMap<String, Any?>>()
    private val dvr = LinkedHashMap<Long, MutableMap<String, Any?>>()
    // M696: recording rules (autorecEntryAdd / timerecEntryAdd) — their id is a uuid string
    private val autorecs = LinkedHashMap<String, MutableMap<String, Any?>>()
    private val timerecs = LinkedHashMap<String, MutableMap<String, Any?>>()
    private val syncDone = CompletableDeferred<Unit>()
    /**
     * MXN6: the channels and tags of the initial sync are complete. Tvheadend sends them first
     * (htsp_method_async: tags, channels, tags with their channels), then the recording rules and
     * every recording, and only then initialSyncCompleted — so the first rule or recording (or the
     * end of the sync on a server without any) marks the point.
     */
    private val channelsDone = CompletableDeferred<Unit>()
    // M720: the live EPG window the server pushes (eventAdd/Update/Delete) — see LiveEpg
    private val epg = LiveEpg.store(server.id)
    @kotlin.concurrent.Volatile private var epgRequested = false

    /** M715: recordings open over HTSP (HtspDvrFile) — they keep the connection in use like a stream. */
    @kotlin.concurrent.Volatile private var openFiles = 0
    internal suspend fun fileOpened() { lock.withLock { openFiles++; streamed = true; cancelSlotReleaseLocked() } }   // MXC2
    internal suspend fun fileClosed() { lock.withLock {
        if (openFiles > 0) openFiles--
        if (openFiles == 0 && subCount == 0) armSlotReleaseLocked("recording closed")   // MXC2
    } }

    // ---- MXC2: the account's connection slot ----
    // Tvheadend (4.3 / master) turns an HTSP connection into a "streaming" one on its first subscribe
    // or fileOpen and counts it against the account's connection limit until the TCP connection
    // closes — unsubscribe does not give the slot back. 4.2.x counts every HTSP connection. So with a
    // limited account the connection has to be closed once nothing streams on it any more.
    /** MXC2: this connection has subscribed or opened a recording (the server counts it as streaming). */
    @kotlin.concurrent.Volatile var streamed = false
        private set
    /** MXC2: the pending close after the last stream / open recording ended (touched under [lock]). */
    private var slotReleaseJob: Job? = null
    /** MXC2: the last real use (a request, a subscription) — [keepAlive] of a live EPG reader does not count. */
    @kotlin.concurrent.Volatile private var lastRequestSec = monoSeconds()
    /** MXC2: Tvheadend 4.2.x and older counts every HTSP connection, streaming or not.
     *  MXC5: 4.2.x reports htspversion 27 (release/4.2, v4.2.8; 4.0.x 20 or less) — the former
     *  limit of 25 took every 4.2 server for 4.3 (whose tcp_connection_launch counts only streaming). */
    val everyConnectionCounts: Boolean get() = (client.serverVersion ?: 0L) in 1L..LAST_EVERY_CONNECTION_HTSP
    /** MXC2: the account's slot matters — the server reports a stream limit or refused us with connlimit. */
    internal fun slotMatters(): Boolean = hasStreamLimit || HtspSessions.knownLimited(server.id)

    /** MXC2: under [lock]. The last stream / open recording ended: close after a short grace (a zap re-subscribes in it). */
    private fun armSlotReleaseLocked(why: String) {
        if (!streamed || !alive || !slotMatters()) return
        slotReleaseJob?.cancel()
        slotReleaseJob = scope.launch {
            delay(SLOT_RELEASE_GRACE_MS)
            val idle = lock.withLock { subCount == 0 && openFiles == 0 }
            if (!idle || !alive) return@launch
            HtspSessions.closeForSlot(this@HtspSession, "nothing streamed for ${SLOT_RELEASE_GRACE_MS / 1000} s ($why)")
        }
    }

    /** MXC2: under [lock]. A new stream / recording on this connection — it stays. */
    private fun cancelSlotReleaseLocked() {
        slotReleaseJob?.cancel()
        slotReleaseJob = null
    }
    // M838: the size of [subs], written under the lock with every change of the map — the readers
    // below are not suspending and must not touch the HashMap while a writer rehashes it
    @kotlin.concurrent.Volatile private var subCount = 0
    internal fun hasActiveSubscriptions(): Boolean = subCount > 0 || openFiles > 0
    /** MXC1: subscriptions removed whose unsubscribe is still being written (changed under [lock]). */
    @kotlin.concurrent.Volatile private var unsubscribing = 0
    /** MXC1: something streams on this connection or an unsubscribe is still on its way — not to be closed yet. */
    internal fun slotBusy(): Boolean = subCount > 0 || openFiles > 0 || unsubscribing > 0

    /**
     * MXC1: closes the connection now when nothing streams on it and every unsubscribe has been
     * written (the server sees a clean end of the stream). Checked and closed under [lock], so a
     * subscribe cannot slip in between (it checks [alive] under the same lock). False = kept.
     */
    internal suspend fun closeIfIdleNow(): Boolean = lock.withLock {
        if (!alive || subCount > 0 || openFiles > 0 || unsubscribing > 0) {
            false
        } else {
            cancelSlotReleaseLocked()
            die(IllegalStateException("closed"))
            true
        }
    }

    internal fun start() {
        scope.launch(Dispatchers.Default) { readLoop() }
        // MXC2: Tvheadend 4.2.x counts every HTSP connection against the account's limit — with a
        // limit the idle control connection goes after OLD_SERVER_IDLE_CLOSE_SEC without a request
        // (the live EPG readers' keepAlive does not hold it); the next use reconnects
        scope.launch {
            while (isActive && alive) {
                delay(5_000)
                if (!everyConnectionCounts || !slotMatters()) continue
                if (hasActiveSubscriptions() || !syncDone.isCompleted) continue
                if (monoSeconds() - lastRequestSec < OLD_SERVER_IDLE_CLOSE_SEC) continue
                if (lock.withLock { pending.isNotEmpty() }) continue
                HtspSessions.closeForSlot(this@HtspSession, "idle ${OLD_SERVER_IDLE_CLOSE_SEC} s, every connection counts on this server")
                break
            }
        }
        scope.launch {
            // M408: keepalive. M715: the server answers it even without seq (htsp_reply); such a
            // reply has no seq and no subscriptionId, so the reader passes it to applyMetadata,
            // which ignores a message without a known method
            // M916 (issue #90): a server that vanished without closing the connection (power, cable, a
            // router that stopped forwarding) - the writes below go on succeeding until TCP gives up,
            // about 15 minutes later, and live TV or radio stood frozen with no reconnect. The server
            // answers every keepalive, so nothing at all for [SILENCE_SEC] means the connection is dead.
            // Believed at the second look in a row: after the process was frozen the answer may only
            // be waiting to be read.
            client.onHeader = { lastRecvSec = monoSeconds() }
            var silent = 0
            while (isActive && alive) {
                delay(10_000)
                silent = if (monoSeconds() - lastRecvSec >= SILENCE_SEC) silent + 1 else 0
                if (silent >= 2) { die(IllegalStateException("no data for ${monoSeconds() - lastRecvSec} s")); break }
                try { client.send("getDiskSpace", withSeq = false) }
                catch (e: Throwable) { if (e !is kotlinx.coroutines.CancellationException) die(e) }
            }
        }
        scope.launch {
            try {
                val args = HashMap<String, Any?>()
                args["epg"] = 0L
                // M511: the language preference for the metadata as well
                client.epgLanguage.takeIf { it.isNotBlank() }   // M715
                    ?.let { args["language"] = it }
                client.send("enableAsyncMetadata", args, withSeq = false)
            } catch (e: Throwable) { if (e !is kotlinx.coroutines.CancellationException) die(e) }
        }
    }

    private suspend fun readLoop() {
        try {
            while (alive) {
                val m = client.recv()
                lastRecvSec = monoSeconds()
                val seq = (m["seq"] as? Long)?.toInt()
                if (seq != null) {
                    val d = lock.withLock { pending.remove(seq) }
                    d?.complete(m)
                    continue
                }
                val sid = (m["subscriptionId"] as? Long)?.toInt()
                if (sid != null) {
                    val sub = lock.withLock { subs[sid] }
                    // M715: the reader must never wait for a stream — the same connection carries the
                    // EPG/DVR replies, which stalled behind a full inbox (a paused or slow libVLC) and
                    // after 10 s the stream died ("TS queue did not drain"). See HtspSubscription.fromReader.
                    sub?.fromReader(m)
                    continue
                }
                applyMetadata(m)
            }
        } catch (e: Throwable) {
            die(e)
        }
    }

    private suspend fun applyMetadata(m: Map<String, Any?>) {
        fun upsert(map: LinkedHashMap<Long, MutableMap<String, Any?>>, key: String, merge: Boolean) {
            val id = m[key] as? Long ?: return
            val existing = map[id]
            // M799: copy on write — a stored entry is never changed in place, so [metadata] can hand
            // the entries out without copying each of them (see there)
            if (merge && existing != null) map[id] = HashMap(existing).apply { putAll(m) } else map[id] = HashMap(m)
        }
        fun remove(map: LinkedHashMap<Long, MutableMap<String, Any?>>, key: String) {
            (m[key] as? Long)?.let { map.remove(it) }
        }
        // M696: the same for string-keyed entries (autorec / timerec rules)
        fun upsertS(map: LinkedHashMap<String, MutableMap<String, Any?>>, merge: Boolean) {
            val id = m["id"] as? String ?: return
            val existing = map[id]
            if (merge && existing != null) existing.putAll(m) else map[id] = HashMap(m)
        }
        fun removeS(map: LinkedHashMap<String, MutableMap<String, Any?>>) {
            (m["id"] as? String)?.let { map.remove(it) }
        }
        lock.withLock {
            val method = m["method"] as? String
            // MXN6: see channelsDone
            if (!channelsDone.isCompleted && (method == "dvrEntryAdd" || method == "autorecEntryAdd" ||
                    method == "timerecEntryAdd" || method == "initialSyncCompleted")) {
                channelsDone.complete(Unit)
            }
            when (method) {
                "channelAdd" -> { upsert(channels, "channelId", merge = false); nowPointer(m) }
                // M710: a full channelUpdate (with channelName) replaces the entry — optional fields
                // (icon, minor number) are left out when not set, a merge kept the old values.
                // The now/next form (channelId + eventId/nextEventId only) is merged.
                "channelUpdate" -> { upsert(channels, "channelId", merge = !m.containsKey("channelName")); nowPointer(m) }
                // M720: the EPG window pushed by the server (enableAsyncMetadata epg=1)
                "eventAdd", "eventUpdate" -> HtspData.mapEvent(m)?.let { epg.upsert(listOf(it)) }
                "eventDelete" -> (m["eventId"] as? Long)?.let { epg.delete(listOf(it)) }
                "channelDelete" -> remove(channels, "channelId")
                "tagAdd" -> upsert(tags, "tagId", merge = false)
                "tagUpdate" -> upsert(tags, "tagId", merge = !m.containsKey("tagName"))   // M710
                "tagDelete" -> remove(tags, "tagId")
                "dvrEntryAdd" -> { upsert(dvr, "id", merge = false); slimDvr(m["id"] as? Long) }
                // M710: a full dvrEntryUpdate (has "enabled") replaces the entry; the stats-only form
                // (htsp_dvr_entry_update_stats) is merged, but the fields it recomputes are dropped
                // first — they are sent only when set, so a cleared error or a removed file stays stale.
                "dvrEntryUpdate" -> {
                    if (m.containsKey("enabled")) upsert(dvr, "id", merge = false) else {
                        (m["id"] as? Long)?.let { id ->
                            dvr[id]?.let { e -> dvr[id] = HashMap(e).also { c -> for (k in DVR_VOLATILE) c.remove(k) } }   // M799: copy on write
                        }
                        upsert(dvr, "id", merge = true)
                    }
                    slimDvr(m["id"] as? Long)   // MXM2
                }
                "dvrEntryDelete" -> remove(dvr, "id")
                "autorecEntryAdd" -> upsertS(autorecs, merge = false)     // M696
                "autorecEntryUpdate" -> upsertS(autorecs, merge = false)   // M710: always a full entry
                "autorecEntryDelete" -> removeS(autorecs)
                "timerecEntryAdd" -> upsertS(timerecs, merge = false)
                "timerecEntryUpdate" -> upsertS(timerecs, merge = false)   // M710: always a full entry
                "timerecEntryDelete" -> removeS(timerecs)
                "accessUpdate" -> client.applyAccessUpdate(m)
                "initialSyncCompleted" -> { syncDone.complete(Unit); requestEpgWindow() }
            }
        }
    }

    // MXM2: one instance of the few values that repeat in every recording (see slimDvr)
    private val dvrShared = HashMap<String, String>()

    /**
     * MXM2: the recording just stored by applyMetadata, reduced to what the app reads. A server
     * that records everything sends tens of thousands of dvrEntryAdd (44 000 measured) and each one
     * was kept whole for the life of the connection: the message name, owner, creator, comment,
     * images, the retention settings, the stream details of every file... None of that is read —
     * the readers are HtspData.mapDvrEntry / dvrScheduled / dvrFinished / dvrRecording and
     * dvrIdForUuid here. Called under the lock right after the entry was stored, so nobody has seen
     * the entry yet (M799: an entry handed out by metadata() is never changed).
     */
    private fun slimDvr(id: Long?) {
        if (id == null) return
        val full = dvr[id] ?: return
        // MXN4: a map of the size that is kept (removing the fields from the stored copy left its
        // table sized for the whole message)
        val e = HashMap<String, Any?>(32)
        for ((k, v) in full) {
            if (!DVR_UNREAD.contains(k)) e[k] = v
        }
        dvr[id] = e
        // the summary is only the fallback for an empty description (mapDvrEntry)
        if (!(e["description"] as? String).isNullOrBlank()) e.remove("summary")
        // of the files only the last one's time span is read, and its name when "path" is missing
        val last = (e["files"] as? List<Any?>)?.lastOrNull() as? Map<String, Any?>
        if (last != null) {
            val keep = HashMap<String, Any?>(4)
            last["start"]?.let { keep["start"] = it }
            last["stop"]?.let { keep["stop"] = it }
            if ((e["path"] as? String).isNullOrBlank()) last["filename"]?.let { keep["filename"] = it }
            e["files"] = listOf(keep)
        }
        for (k in DVR_SHARED) {
            val v = e[k] as? String ?: continue
            val known = dvrShared[v]
            if (known != null) e[k] = known
            else if (dvrShared.size < 4096) dvrShared[v] = v
        }
    }

    /** M720: the channel's "now" pointer (channelAdd / the now-next channelUpdate carry eventId). */
    private suspend fun nowPointer(m: Map<String, Any?>) {
        if (!m.containsKey("eventId")) return
        val cid = m["channelId"] as? Long ?: return
        epg.setNowPointer(cid.toString(), m["eventId"] as? Long)
    }

    /**
     * M720: asks the server for the EPG window AFTER the initial sync, so that channels, tags and
     * recordings are not held up by thousands of events (htsp_method_async sends the EPG before
     * initialSyncCompleted when epg=1 is in the first request). A second enableAsyncMetadata with
     * epg=1 is allowed in async mode and only sends the waiting events (htsp_epg_send_waiting);
     * the server then slides the window every 30 s and pushes every change. A request with a reply
     * sent right behind it is answered only after the whole burst (one connection, one queue) —
     * its reply marks the window as complete.
     */
    private fun requestEpgWindow() {
        if (epgRequested) return
        epgRequested = true
        scope.launch {
            delay(EPG_REQUEST_DELAY_MS)   // the stream (if any) gets the connection first
            // M732 (audit B1, issues #25/#38): the server's control queue goes ahead of the stream on
            // the one connection, so the EPG burst (6 h x every channel) stalled a stream that had
            // just started — at every connection start: app start, reconnect, the box after standby.
            // With a subscription on this connection the burst now waits until the stream has been
            // flowing for EPG_STREAM_SETTLE_SEC (the player has its buffer); without one it goes
            // right away (the lists want now/next).
            val t0 = monoSeconds()
            while (alive) {
                val sub = lock.withLock { subs.values.firstOrNull() }
                val now = monoSeconds()
                if (sub == null) { if (now - t0 >= EPG_NO_STREAM_WAIT_SEC) break; delay(500); continue }
                val fd = sub.firstDataSec
                if (fd > 0L && now - fd >= EPG_STREAM_SETTLE_SEC) break
                if (now - t0 >= EPG_MAX_WAIT_SEC) break
                delay(500)
            }
            if (!alive) return@launch
            var windowEnd = 0L
            try {
                val args = HashMap<String, Any?>()
                args["epg"] = 1L
                args["epgMaxTime"] = currentTimeSeconds() + LiveEpg.WINDOW_SEC
                windowEnd = args["epgMaxTime"] as Long
                epg.beginBurst()   // M746 (audit R5)
                client.epgLanguage.takeIf { it.isNotBlank() }?.let { args["language"] = it }
                client.send("enableAsyncMetadata", args, withSeq = false)
                request("getDiskSpace", timeoutMs = 300_000)   // the sentinel: replied after the burst (a huge EPG on a slow link takes a while)
                epg.endBurst(complete = alive, windowEnd = windowEnd)
                epg.markSynced(alive = alive)
                if (!alive) epg.markFeedDead()
            } catch (e: Throwable) {
                runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { epg.endBurst(complete = false, windowEnd = windowEnd) } }
                if (e is kotlinx.coroutines.CancellationException) throw e
                // M731 (audit B7): the sentinel timed out but the connection lives — the events ARE
                // in the store (the server keeps pushing and sliding the window), so the window
                // counts as synced; until now it stayed "never fresh" for the whole connection and
                // every reader went the old getEvents way for hours. A dead connection leaves the
                // old data as it was; the next connection asks again.
                if (alive) {
                    runCatching { epg.markSynced(alive = true) }
                }
            }
        }
    }

    /**
     * A snapshot of the metadata in the shape the rest of the app knows (the channelAdd/tagAdd/
     * dvrEntryAdd maps). Waits for the initial sync on a new connection.
     */
    internal suspend fun metadata(timeoutMs: Long = 45_000): HtspClient.Metadata {
        touch()
        withTimeoutOrNull(timeoutMs) { syncDone.await() }
            ?: throw IllegalStateException("HTSP: metadata sync timeout")
        if (!alive) throw IllegalStateException("HTSP: connection closed")
        return lock.withLock {
            // MXN3: checked again under the lock — a session that died meanwhile has been emptied
            if (!alive) throw IllegalStateException("HTSP: connection closed")
            HtspClient.Metadata(
                // M799: the entries themselves are shared, not copied — they are replaced, never
                // changed in place (applyMetadata). Measured on a box with 44 000 recordings
                // (5 Dec 2026): every call copied 44 000 maps, several screens call this at the
                // start, and the garbage collector then ran flat out for about 30 s (HeapTaskDaemon
                // at 100 %) before the archive or the "continue watching" row could appear.
                channels = channels.values.toList(),
                tags = tags.values.toList(),
                events = emptyList(),
                dvr = dvr.values.toList(),
                syncDone = true,
                access = client.access
            )
        }
    }

    /**
     * MXN6: the channels and tags only (no recordings), as soon as the server has sent them — the
     * channel list does not wait for the rest of the initial sync. On a server with 44 000
     * recordings [metadata] returns only after all of them have arrived and been decoded (tens of
     * seconds on a box, measured 37–49 s until the home screen had its channels; past 45 s it failed
     * with a sync timeout), although the channels were there in the first second or two.
     */
    internal suspend fun channelMetadata(timeoutMs: Long = 45_000): HtspClient.Metadata {
        touch()
        withTimeoutOrNull(timeoutMs) { channelsDone.await() }
            ?: throw IllegalStateException("HTSP: metadata sync timeout")
        if (!alive) throw IllegalStateException("HTSP: connection closed")
        return lock.withLock {
            if (!alive) throw IllegalStateException("HTSP: connection closed")
            HtspClient.Metadata(
                channels = channels.values.toList(),
                tags = tags.values.toList(),
                events = emptyList(),
                dvr = emptyList(),
                syncDone = syncDone.isCompleted,
                access = client.access
            )
        }
    }

    /**
     * M696: the recording rules the server pushed (autorecEntryAdd / timerecEntryAdd). Waits for the
     * initial sync like [metadata]; the server sends every add/update/delete afterwards, so the list is
     * always current without another request. Also carries the channel names for the rows.
     */
    internal suspend fun rules(timeoutMs: Long = 45_000): Rules {
        touch()
        withTimeoutOrNull(timeoutMs) { syncDone.await() }
            ?: throw IllegalStateException("HTSP: metadata sync timeout")
        if (!alive) throw IllegalStateException("HTSP: connection closed")
        return lock.withLock {
            if (!alive) throw IllegalStateException("HTSP: connection closed")   // MXN3
            Rules(
                autorecs = autorecs.values.map { HashMap(it) },
                timerecs = timerecs.values.map { HashMap(it) },
                channelNames = channels.values.associate {
                    ((it["channelId"] as? Long) ?: -1L) to ((it["channelName"] as? String) ?: "")
                }
            )
        }
    }

    /** M715: the channel's current "now" event id from the live metadata (0/none = no pointer). */
    internal suspend fun channelNowEventId(channelId: Long): Long? {
        withTimeoutOrNull(15_000) { syncDone.await() }   // a fresh connection: no channels yet
        return channelNowEventId0(channelId)
    }

    private suspend fun channelNowEventId0(channelId: Long): Long? = lock.withLock {
        (channels[channelId]?.get("eventId") as? Long)?.takeIf { it > 0 }
    }

    /** M715: the HTSP numeric id of the recording with the hex [uuid] (/dvrfile form), from the live metadata. */
    internal suspend fun dvrIdForUuid(uuid: String): Long? {
        // a fresh connection has no recordings until the initial sync is done
        withTimeoutOrNull(15_000) { syncDone.await() }
        return dvrIdForUuid0(uuid)
    }

    private suspend fun dvrIdForUuid0(uuid: String): Long? = lock.withLock {
        // the server sends the uuid as "idStr" (htsp_build_dvrentry); "uuid" kept for older builds
        dvr.values.firstOrNull {
            (it["idStr"] as? String).equals(uuid, ignoreCase = true) || (it["uuid"] as? String).equals(uuid, ignoreCase = true)
        }?.get("id") as? Long
    }

    /** M715: the EPG language list of this connection. */
    internal val epgLanguage: String get() = client.epgLanguage

    internal class Rules(
        val autorecs: List<Map<String, Any?>>,
        val timerecs: List<Map<String, Any?>>,
        val channelNames: Map<Long, String>
    )

    /** A request with a reply (getEvents, addDvrEntry...). Throws on a dead connection or a timeout. */
    internal suspend fun request(
        method: String,
        args: Map<String, Any?> = emptyMap(),
        timeoutMs: Long = 20_000
    ): Map<String, Any?> {
        touch()
        if (!alive) throw IllegalStateException("HTSP: connection closed")
        val d = CompletableDeferred<Map<String, Any?>>()
        // the seq is assigned inside send under the write lock; register it right after — the reply
        // cannot be dispatched before we register, because the reader takes the same [lock]
        val reg = lock.withLock {
            val s = client.send(method, args, withSeq = true)
            pending[s] = d
            s
        }
        val r = try {
            withTimeoutOrNull(timeoutMs) { d.await() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                lock.withLock { pending.remove(reg) }   // the caller left — no leftover waiter
            }
            throw e
        }
        if (r == null) {
            lock.withLock { pending.remove(reg) }
            // no reply and nothing at all has arrived for a while — the connection is most likely
            // dead (Wi-Fi <-> LTE, NAT timeout); drop it so that the next use reconnects. While a
            // stream is flowing the connection is fine and the server is only slow.
            if (monoSeconds() - lastRecvSec >= 15) die(IllegalStateException("HTSP: no reply"))
            throw IllegalStateException("HTSP: no reply arrived for $method")
        }
        return r
    }

    /** A message without a reply (subscriptionSpeed / Skip...). */
    internal suspend fun sendNoReply(method: String, args: Map<String, Any?>) {
        touch()
        if (!alive) return
        try { client.send(method, args, withSeq = false) }
        catch (e: Throwable) { if (e !is kotlinx.coroutines.CancellationException) die(e) }
    }

    /**
     * Starts a live subscription. The caller runs [HtspSubscription.run]; it ends on subscriptionStop,
     * on a dead connection or by cancelling its coroutine (then it unsubscribes).
     */
    suspend fun subscribe(channelId: Long, timeshiftPeriodSec: Int = 0, profile: String? = null): HtspSubscription {
        touch()
        if (!alive) throw IllegalStateException("HTSP: connection closed")
        val sub = lock.withLock {
            if (!alive) throw IllegalStateException("HTSP: connection closed")   // MXC1: closed meanwhile (closeIfIdleNow)
            val id = nextSubId++
            streamed = true; cancelSlotReleaseLocked()   // MXC2: a zap re-subscribes inside the grace
            HtspSubscription(this, id).also { subs[id] = it; subCount = subs.size }   // M838
        }
        val args = HashMap<String, Any?>()
        args["channelId"] = channelId
        args["subscriptionId"] = sub.subscriptionId.toLong()
        args["90khz"] = 1L
        args["normts"] = 1L
        // M757 (audit H1): without it Tvheadend keeps only 500 kB per subscription (about a quarter of
        // a second of an HD channel) and, when the client hesitates for a moment (Wi-Fi, a weak box,
        // a GC pause), drops B frames, then P frames (htsp_stream_deliver) — with interlaced H.264
        // single fields, which shows as stripes and a broken picture. Kodi asks for 10 MB.
        args["queueDepth"] = QUEUE_DEPTH_BYTES
        if (timeshiftPeriodSec > 0) args["timeshiftPeriod"] = timeshiftPeriodSec.toLong()
        if (!profile.isNullOrBlank()) args["profile"] = profile
        // With seq: a refused subscribe (e.g. the connection limit is used up by another device)
        // comes back as a reply with noaccess/connlimit instead of a subscriptionStart.
        val r = try {
            request("subscribe", args)
        } catch (e: Throwable) {
            // cancelled or no reply: the subscribe may already be on its way to the server —
            // unsubscribe, otherwise the server would keep streaming into an inbox nobody reads
            endSubscription(sub, unsubscribe = true)
            throw e
        }
        if (((r["noaccess"] as? Long) ?: 0L) != 0L) {
            endSubscription(sub, unsubscribe = false)
            if (((r["connlimit"] as? Long) ?: 0L) != 0L) throw HtspConnLimitException()
            throw IllegalStateException("HTSP: subscription refused")
        }
        (r["error"] as? String)?.let {
            endSubscription(sub, unsubscribe = false)
            throw IllegalStateException("HTSP: $it")
        }
        return sub
    }

    /** Called by the subscription when it ends; never suspends (it runs in `finally`). */
    internal fun endSubscription(sub: HtspSubscription, unsubscribe: Boolean = true) {
        scope.launch {
            var counted = false
            val removed = lock.withLock {
                subs.remove(sub.subscriptionId).also {
                    subCount = subs.size   // M838
                    // MXC1: the unsubscribe below is still on its way — closeIfIdleNow waits for it
                    if (unsubscribe && alive) { unsubscribing++; counted = true }
                    if (subCount == 0 && openFiles == 0) armSlotReleaseLocked("stream ended")   // MXC2
                }
            }
            removed?.inbox?.close()
            try {
                if (unsubscribe && alive) {
                    runCatching {
                        client.send("unsubscribe", mapOf("subscriptionId" to sub.subscriptionId.toLong()), withSeq = false)
                    }
                }
            } finally {
                if (counted) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    lock.withLock { if (unsubscribing > 0) unsubscribing-- }
                }
            }
            touch()
        }
    }

    /**
     * MXM3: nothing uses this connection right now — no stream, no open recording, the initial sync
     * is over, no request waits for its reply and nothing has asked for [idleSec].
     */
    internal suspend fun quiet(idleSec: Long): Boolean = quietReason(idleSec) == null

    /** MXC2: why the connection is not [quiet] (null = it is) — for the ConnSlot lines of the janitor. */
    internal suspend fun quietReason(idleSec: Long): String? {
        if (subCount > 0) return "a stream runs on it"
        if (openFiles > 0) return "a recording is open on it"
        if (!syncDone.isCompleted) return "the initial sync is not done"
        val idle = monoSeconds() - lastUseSec
        if (idle < idleSec) return "used ${idle} s ago by $lastUseBy (needs $idleSec s without use)"
        if (lock.withLock { pending.isNotEmpty() }) return "a request waits for its reply"
        return null
    }

    /** MXC2: what used the connection last (a request, or the reader named in [keepAlive]). */
    @kotlin.concurrent.Volatile private var lastUseBy = "a request"

    private fun touch() { val now = monoSeconds(); lastUseSec = now; lastRequestSec = now; lastUseBy = "a request" }
    /** M720: a screen keeps reading the live EPG window — count it as use (no idle close).
     *  MXC2: not as a request — it does not hold a slot-sensitive connection (see start / armSlotReleaseLocked). */
    internal fun keepAlive(why: String = "the live EPG reader") { lastUseSec = monoSeconds(); lastUseBy = why }

    /** The connection is gone: fail everyone who waits, end the subscriptions, close the socket. */
    internal fun die(cause: Throwable) {
        if (!alive) return
        alive = false
        epg.markFeedDead()   // M720: no more pushes — the window stays, only its freshness goes
        HtspSessions.forget(this)
        scope.launch {
            val (ps, ss) = lock.withLock {
                val p = pending.values.toList(); pending.clear()
                val s = subs.values.toList(); subs.clear(); subCount = 0   // M838
                // MXN3: a dead session holds nothing. The object itself can stay referenced for a
                // long time — by a subscription inside a stopped feeder (the radio service, a
                // finished player), an open recording — and with it stayed every channel and all
                // the recordings of that connection: after the server was used again there were two
                // full copies. The readers refuse a dead session ([metadata], [rules]) or get "not
                // known", as on any lost connection; lists handed out earlier keep their entries.
                channels.clear(); tags.clear(); dvr.clear(); autorecs.clear(); timerecs.clear()
                dvrShared.clear()
                p to s
            }
            val err = IllegalStateException("HTSP: connection lost (${cause.message ?: cause::class.simpleName})")
            ps.forEach { it.completeExceptionally(err) }
            ss.forEach { it.inbox.close() }
            if (!syncDone.isCompleted) syncDone.completeExceptionally(err)
            if (!channelsDone.isCompleted) channelsDone.completeExceptionally(err)   // MXN6
            runCatching { client.close() }
            scope.cancel()
        }
    }

    /** Closes the session deliberately (idle, server changed). */
    internal fun close() = die(IllegalStateException("closed"))

    companion object {
        /** No request and no stream for this long -> the connection is closed. */
        const val IDLE_CLOSE_SEC = 300L
        /** M916 (issue #90): nothing received for this long (two keepalives unanswered) = a dead connection. */
        const val SILENCE_SEC = 25L
        /** MXN3: the same for a server that is not the active one. Longer than the 30 s at which a
         *  player still open on that server marks its connection as used (PlayerEpgStore.startLive). */
        const val INACTIVE_CLOSE_SEC = 45L
        /** MXC2: a limited account's connection is closed this long after its last stream ended
         *  (long enough for a zap or a restart on the same connection, which the server does not re-check). */
        const val SLOT_RELEASE_GRACE_MS = 15_000L
        /** MXC5: the last htspversion of the servers that count every HTSP connection (Tvheadend 4.2.x = 27). */
        const val LAST_EVERY_CONNECTION_HTSP = 27L
        /** MXC2: Tvheadend 4.2.x with a limit — an idle control connection is closed after this. */
        const val OLD_SERVER_IDLE_CLOSE_SEC = 15L
        /** M757: the server-side queue of a subscription (bytes) before it starts dropping frames. */
        const val QUEUE_DEPTH_BYTES = 5_000_000L
        /** M720: the EPG window is asked for this long after the initial sync. */
        const val EPG_REQUEST_DELAY_MS = 1_500L
        /** M732: no subscription appears within this -> the EPG is asked for at once. */
        const val EPG_NO_STREAM_WAIT_SEC = 3L
        /** M732: a stream on the connection has to flow this long before the EPG burst. */
        const val EPG_STREAM_SETTLE_SEC = 8L
        /** M732: the EPG never waits longer than this (a stream that never gets data). */
        const val EPG_MAX_WAIT_SEC = 30L

        /** M710: dvrEntry fields Tvheadend sends only when set (htsp_build_dvrentry). */
        private val DVR_VOLATILE = listOf("error", "subscriptionError", "streamErrors", "dataErrors", "dataSize", "duplicate")
        /** MXM2: dvrEntry fields nothing in the app reads (see slimDvr). */
        private val DVR_UNREAD = hashSetOf(
            "method", "enabled", "eventId", "autorecId", "timerecId", "retention", "removal", "priority",
            "owner", "creator", "comment", "image", "fanartImage", "copyrightYear", "ageRating"
        )
        /** MXM2: dvrEntry values that are the same in thousands of recordings. */
        private val DVR_SHARED = listOf("state", "channelName")
    }
}

/**
 * M693: the registry of the shared sessions — one per server. [get] reuses a live session or
 * connects a new one (serialised, so parallel callers never open two connections).
 */
object HtspSessions {
    private val mutex = Mutex()
    private val sessions = HashMap<String, HtspSession>()
    // M838: what [peek] reads without the mutex — an immutable copy of [sessions], replaced under
    // the mutex after every change of the map
    @kotlin.concurrent.Volatile private var view: Map<String, HtspSession> = emptyMap()
    private fun publish() { view = HashMap(sessions) }
    private val janitorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var janitor: Job? = null

    private fun sameTarget(a: TvhServer, b: TvhServer) =
        a.host == b.host && a.htspPort == b.htspPort && a.username == b.username && a.password == b.password

    /** [ignoreBackoff]: M694 — playback started by the user connects even inside the connlimit backoff.
     *  [ignoreHold]: MXC3 — connects even while the app is held off in the background ([backgroundHold]). */
    suspend fun get(server: TvhServer, ignoreBackoff: Boolean = false, ignoreHold: Boolean = ignoreBackoff): HtspSession {
        // MXC2: one connect per server at a time (parallel callers never open two connections), but
        // the registry's [mutex] is no longer held while connecting. A connect takes up to about a
        // minute when the server does not answer (8 s per attempt, two addresses, three rounds) and
        // every close for the slot (closeForSlot, closeAllForBackground, the janitor, releaseForHttp)
        // waited for the same mutex — a server switch to an unreachable server kept the previous
        // server's connection open for minutes, also in the background.
        val connectLock = mutex.withLock { connectLocks.getOrPut(server.id) { Mutex() } }
        return connectLock.withLock {
            val existing = mutex.withLock { sessions[server.id] }
            if (existing != null && existing.alive && sameTarget(existing.server, server)) existing
            else connectLocked(server, existing, ignoreBackoff, ignoreHold)
        }
    }

    /** MXC2: the body of [get] under the server's connect lock. */
    private suspend fun connectLocked(server: TvhServer, existing: HtspSession?, ignoreBackoff: Boolean, ignoreHold: Boolean): HtspSession {
        mutex.withLock {
            if (sessions[server.id] === existing) sessions.remove(server.id)
            publish()   // M838
        }
        existing?.close()
        // MXC3: the app is in the background with nothing playing (or the screen is off) — no loader
        // reconnects then; playback started by the user and an open recording (a download) still may
        if (!ignoreHold && backgroundHold) throw IllegalStateException("HTSP: app in the background")
        val client = HtspData.connectWithRetry(server, ignoreBackoff)
        // MXC2: the app went to the background while connecting (the close no longer waits for a connect)
        if (!ignoreHold && backgroundHold) {
            runCatching { client.close() }
            throw IllegalStateException("HTSP: app in the background")
        }
        val s = HtspSession(server, client)
        s.start()
        mutex.withLock {
            sessions[server.id] = s
            publish()   // M838
        }
        noteSlotInfo(s)   // MXC2
        janitorScope.launch { slotLog(s, "connected: slot matters=${s.slotMatters()}, every connection counts=${s.everyConnectionCounts}") }   // MXC5
        ensureJanitor()
        return s
    }

    /** MXC2: the connect lock of each server (the map itself under [mutex]). */
    private val connectLocks = HashMap<String, Mutex>()

    // ---- MXC2: the account's connection slot ----

    /** MXC2: diagnostics hook (the Android app writes it into the diagnostic log, tag ConnSlot). */
    var onSlotLog: ((String) -> Unit)? = null

    /** MXC2: servers whose account has a stream limit — reported by the server, or learned from a connlimit refusal. */
    @kotlin.concurrent.Volatile private var limitedIds: Set<String> = emptySet()
    /** MXC2: servers seen with htspversion <= 27 (Tvheadend 4.2.x: every HTSP connection counts). */
    @kotlin.concurrent.Volatile private var oldIds: Set<String> = emptySet()

    /** MXC2: the account of this server has (or had, in this process) a stream limit. */
    fun knownLimited(serverId: String): Boolean = serverId in limitedIds
    /** MXC2: a limited account on a server that counts every HTSP connection (4.2.x). */
    fun everyConnectionCountsWithLimit(serverId: String): Boolean = serverId in oldIds && serverId in limitedIds

    /** MXC2: the server refused a connection or a stream with connlimit (HtspData.noteConnLimit). */
    fun markLimited(serverId: String) {
        if (serverId !in limitedIds) limitedIds = limitedIds + serverId
    }

    private fun noteSlotInfo(s: HtspSession) {
        val id = s.server.id
        if (s.everyConnectionCounts) { if (id !in oldIds) oldIds = oldIds + id }
        else if (id in oldIds) oldIds = oldIds - id
        val a = s.access
        if (s.hasStreamLimit) markLimited(id)
        // MXC5: the server reported the account's rights (authenticate reply, htspversion > 25 — 4.2.x
        // too) with no limit: a limit learned earlier from a refusal is gone (removed meanwhile, or
        // another login on the same server entry). Until M855 this needed htspversion >= 26 and not
        // "every connection counts", so a remembered limit was never dropped on 4.2.x.
        else if (a != null && id in limitedIds) limitedIds = limitedIds - id
    }

    /** MXC2: one line for the diagnostic log, with the server version and the limits. */
    internal fun slotLog(s: HtspSession, msg: String) {
        val a = s.access
        runCatching {
            onSlotLog?.invoke("$msg — server ${s.server.name} [${s.server.id}], Tvheadend ${s.serverSwVersion ?: "?"} (htsp ${s.serverVersion ?: "?"})" +
                ", limits all=${a?.connLimitAll ?: "?"} streaming=${a?.connLimitStreaming ?: "?"} dvr=${a?.connLimitDvr ?: "?"}" +
                ", rights reported=${a != null}, limited (reported or learned)=${knownLimited(s.server.id)}, streamed=${s.streamed}")
        }
    }

    /** MXC3: the server's version and limits for a ConnSlot line, as far as they are known. */
    fun slotSummary(serverId: String): String {
        val s = peek(serverId) ?: return "version and limits not known (no HTSP connection), limited (learned)=${knownLimited(serverId)}"
        val a = s.access
        return "Tvheadend ${s.serverSwVersion ?: "?"} (htsp ${s.serverVersion ?: "?"}), limits all=${a?.connLimitAll ?: "?"} streaming=${a?.connLimitStreaming ?: "?"}, limited (reported or learned)=${knownLimited(serverId)}"
    }

    /** MXC2: closes [s] to give the account's slot back to the server (logged). */
    internal fun closeForSlot(s: HtspSession, why: String) {
        janitorScope.launch {
            mutex.withLock { if (sessions[s.server.id] === s) { sessions.remove(s.server.id); publish() } }
            if (!s.alive) return@launch
            slotLog(s, "connection closed: $why")
            s.close()
        }
    }

    /**
     * MXC6: before an HTTP stream of this server (the radio, /dvrfile, a download, the TV input) —
     * when the account has a stream limit, a session that has streamed (4.2.x: any session) but has
     * no running subscription and no open recording is closed, so the HTTP stream gets the slot.
     * A subscription that is just ending (the player handing over to the radio) is waited for up to
     * [waitMs]. Returns true when a session was closed (the caller then gives the server a moment).
     */
    suspend fun releaseForHttp(serverId: String, why: String, waitMs: Long = 1_500L): Boolean {
        val s = peek(serverId) ?: return false
        if (!s.slotMatters()) return false
        if (!s.streamed && !s.everyConnectionCounts) return false
        var waited = 0L
        while (s.slotBusy() && waited < waitMs) { delay(100); waited += 100 }   // MXC1: the unsubscribe written too
        if (s.hasActiveSubscriptions() || !s.alive) return false
        mutex.withLock { if (sessions[serverId] === s) { sessions.remove(serverId); publish() } }
        slotLog(s, "connection closed before $why")
        s.close()
        return true
    }

    /**
     * MXC1: the user left playback — the player closed (exit dialog, STOP, BACK, the PiP window
     * closed), the radio stopped. When the account's slot matters and nothing else streams on the
     * server's connection, it is closed NOW — after the player's unsubscribe has been written, so the
     * server sees a clean end — instead of after the 15 s grace (which stays for a zap or a restart
     * inside an open player). The stream of the closing player ends a moment later (its feeder
     * stops in onStop), so the connection is watched for up to [waitMs]; whatever still streams
     * after that (another player, a recording, a download) keeps it, and the grace applies as before.
     */
    fun releaseAfterPlayer(serverId: String, why: String, waitMs: Long = PLAYER_EXIT_WAIT_MS) {
        janitorScope.launch {
            val s = peek(serverId) ?: return@launch
            if (!s.slotMatters()) return@launch
            if (!s.streamed && !s.everyConnectionCounts) return@launch   // 4.3: a control connection is not counted
            var waited = 0L
            while (s.alive && s.slotBusy() && waited < waitMs) { delay(100); waited += 100 }
            if (!s.alive) return@launch
            if (!s.closeIfIdleNow()) {
                slotLog(s, "user left playback ($why) — connection kept: something else still streams on it (a stream, a recording or a download), it closes ${HtspSession.SLOT_RELEASE_GRACE_MS / 1000} s after that ends")
                return@launch
            }
            mutex.withLock { if (sessions[serverId] === s) { sessions.remove(serverId); publish() } }
            slotLog(s, "connection closed at once: user left playback ($why), unsubscribe sent, waited $waited ms")
        }
    }

    /** MXC1: how long [releaseAfterPlayer] waits for the closing player's stream to end. */
    private const val PLAYER_EXIT_WAIT_MS = 10_000L

    /**
     * MXC6: the server refused playback started by the user with connlimit. When OUR session of that
     * server is alive, it is closed so that one retry gets a fresh connection — unless something
     * still streams on it ([force]: the refused start belongs to the only player, close anyway).
     * Returns true when one was closed. [learn]: MXC3 — false for a refusal guessed from its timing
     * only (the radio played by libVLC itself): the server is not remembered as limited then.
     */
    suspend fun releaseAfterRefusal(serverId: String, why: String, force: Boolean = false, learn: Boolean = true): Boolean {
        if (learn) markLimited(serverId)
        val s = peek(serverId) ?: return false
        if (!force && s.hasActiveSubscriptions()) return false
        mutex.withLock { if (sessions[serverId] === s) { sessions.remove(serverId); publish() } }
        slotLog(s, "connection closed after a connlimit refusal ($why), retrying once")
        s.close()
        return true
    }

    /**
     * MXC3: the app is in the background with nothing playing, or the screen went off — no loader
     * may connect ([get] refuses unless the user starts playback) until [releaseHold].
     */
    @kotlin.concurrent.Volatile var backgroundHold = false
        private set

    /**
     * MXC3: closes the sessions of every server now and holds new ones off ([backgroundHold]).
     * [keepStreaming]: a session with a running subscription or an open recording stays (the radio
     * played by the player on a phone with the screen off, a download).
     */
    fun closeAllForBackground(why: String, keepStreaming: Boolean = false) {
        backgroundHold = true
        janitorScope.launch {
            val (picked, kept) = mutex.withLock {
                val l = sessions.values.filter { !keepStreaming || !it.hasActiveSubscriptions() }
                val k = sessions.values.filter { it !in l }
                for (s in l) sessions.remove(s.server.id)
                publish()
                l to k
            }
            for (s in kept) slotLog(s, "connection kept ($why): a stream, a recording or a download runs on it")   // MXC2
            for (s in picked) {
                if (!s.alive) continue
                slotLog(s, "connection closed: $why")
                s.close()
            }
        }
    }

    /** MXC3: the app is back in front — loaders may connect again (lazily, as on a cold start). */
    fun releaseHold() { backgroundHold = false }

    /** The live session for the server without connecting (null = none). */
    fun peek(serverId: String): HtspSession? = view[serverId]?.takeIf { it.alive }

    /** M720: marks the server's live session as in use (a reader of the EPG window is in front).
     *  MXC2: a ConnSlot line (once a minute per server) when this holds off a close that matters —
     *  the server is not the active one (the janitor's close) or its account's slot matters. */
    fun keepAlive(serverId: String, why: String = "the live EPG reader") {
        val s = peek(serverId) ?: return
        s.keepAlive(why)
        val active = activeServerId()
        if (serverId != active || s.slotMatters()) {
            // MXA2: an informational line, written when its state changes (or every 10 minutes) — it
            // used to be a warning every minute for as long as a screen read the EPG window
            val state = "active=${serverId == active}, slot matters=${s.slotMatters()}, streamed=${s.streamed}"
            slotInfoOnChange("keep:$serverId", state, "connection kept in use by $why (no idle close while it reads) — server ${s.server.name} [$serverId], $state")
        }
    }

    /** MXA2: diagnostics hook for informational ConnSlot lines (falls back to [onSlotLog]). */
    var onSlotInfo: ((String) -> Unit)? = null

    /** MXA2: the state and time of the last line of each [slotInfoOnChange] key (copy on write). */
    @kotlin.concurrent.Volatile private var infoNotes: Map<String, Pair<String, Long>> = emptyMap()

    /** MXA2: an informational ConnSlot line when [state] differs from the last one of [key], else at most every 10 minutes. */
    fun slotInfoOnChange(key: String, state: String, msg: String) {
        val now = monoSeconds()
        val last = infoNotes[key]
        if (last != null && last.first == state && now - last.second < INFO_RELOG_SEC) return
        infoNotes = infoNotes + (key to (state to now))
        runCatching { (onSlotInfo ?: onSlotLog)?.invoke(msg) }
    }

    /** MXA2: an unchanged informational line is written again after this. */
    private const val INFO_RELOG_SEC = 600L

    /** MXC2: the active server's id, null when the store is not open yet. */
    private fun activeServerId(): String? =
        runCatching { if (sk.tvhclient.shared.Tvh.isStoreReady) sk.tvhclient.shared.Tvh.store.activeId else null }.getOrNull()

    /** MXC2: when each rate-limited ConnSlot line was written last (copy on write). */
    @kotlin.concurrent.Volatile private var noteTimes: Map<String, Long> = emptyMap()

    /** MXC2: a ConnSlot line at most once a minute per [key]. */
    fun slotNote(key: String, msg: String) {
        val now = monoSeconds()
        val last = noteTimes[key]
        if (last != null && now - last < 60) return
        noteTimes = noteTimes + (key to now)
        runCatching { onSlotLog?.invoke(msg) }
    }

    internal fun forget(s: HtspSession) {
        janitorScope.launch {
            mutex.withLock { if (sessions[s.server.id] === s) { sessions.remove(s.server.id); publish() } }   // M838
        }
    }

    /** Closes the server's session (e.g. after the server was edited or removed). */
    fun close(serverId: String) {
        janitorScope.launch { mutex.withLock { sessions.remove(serverId).also { publish() } }?.close() }   // M838
    }

    private fun ensureJanitor() {
        if (janitor?.isActive == true) return
        janitor = janitorScope.launch {
            while (isActive) {
                delay(60_000)
                val now = monoSeconds()
                val idle = mutex.withLock {
                    sessions.values.filter {
                        !it.hasActiveSubscriptions() && now - it.lastUseSec >= HtspSession.IDLE_CLOSE_SEC
                    }.onEach { sessions.remove(it.server.id) }.also { publish() }   // M838
                }
                idle.forEach {
                    if (it.alive) slotLog(it, "connection closed: unused for ${HtspSession.IDLE_CLOSE_SEC} s")   // MXC2
                    it.close()
                }
                // MXN3: a server that is not the active one any more. Its connection is closed as
                // soon as nothing uses it (HtspSession.quiet: no stream, no open recording, no
                // request under way, nothing asked for INACTIVE_CLOSE_SEC) and its last snapshot
                // goes with it. Looked at on every pass, for as long as it takes: a stream or the
                // radio still playing from that server keeps it, and the pass after it ends lets it
                // go (MXM3 asked only for two minutes after the switch — a radio that stopped later
                // left the old server's data in memory for good).
                runCatching {
                    if (sk.tvhclient.shared.Tvh.isStoreReady) {
                        val activeId = sk.tvhclient.shared.Tvh.store.activeId
                        val others = mutex.withLock { sessions.values.filter { it.server.id != activeId } }
                        for (s in others) {
                            // MXC2: every decision about a server that is not the active one in the log
                            val why = s.quietReason(HtspSession.INACTIVE_CLOSE_SEC)
                            if (why != null) {
                                slotNote("janitor:${s.server.id}", "not the active server: connection kept — $why — server ${s.server.name} [${s.server.id}], streamed=${s.streamed}")
                                continue
                            }
                            mutex.withLock { if (sessions[s.server.id] === s) { sessions.remove(s.server.id); publish() } }
                            if (s.alive) slotLog(s, "connection closed: not the active server, nothing used it for ${HtspSession.INACTIVE_CLOSE_SEC} s")
                            s.close()
                        }
                        HtspData.dropInactiveSnapshots(activeId)
                    }
                }
            }
        }
    }
}
