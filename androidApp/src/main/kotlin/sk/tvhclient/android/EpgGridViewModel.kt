package sk.tvhclient.android

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.model.EpgEvent
import sk.tvhclient.shared.storage.EpgCacheCodec

/**
 * EPG for the grid. Kept in a cache (Activity-scoped ViewModel), so switching
 * tabs or reopening the grid no longer downloads the same thing again.
 *
 * On top of that the EPG is persisted to disk (EpgCache) — the app thus remembers past days
 * even when Tvheadend has already deleted them from its EPG. On startup the cache is loaded (trimmed by
 * EpgRangePref.daysBack), fresh data is merged into it and saved as it arrives.
 *
 * HTTP: per channel on demand (ensureChannel) when the row is visible.
 * HTSP: ONE connection, all channels progressively (loadHtsp).
 */
class EpgGridViewModel(app: Application) : AndroidViewModel(app), MemStat.Holder {

    private val appCtx = app.applicationContext

    private fun serverId(): String = Tvh.store.active()?.id ?: "default"
    private fun daysBack(): Int = EpgRangePref.daysBack(appCtx)
    private fun nowSec(): Long = System.currentTimeMillis() / 1000

    // M611: the grid's disk cache is read in the background (previously synchronously in the constructor
    // on the main thread — ANR with a large EPG). Fresh data takes precedence, the cache fills in the gaps.
    private val _epg = MutableStateFlow<Map<String, List<EpgEvent>>>(emptyMap())
    val epg: StateFlow<Map<String, List<EpgEvent>>> = _epg
    // M830: the channels that got network data since the grid was last emptied / refreshed. The disk
    // read used to be merged with "disk + _epg.value", which replaced the WHOLE list of every channel
    // whose fresh data had already arrived (usually the first visible ones) — their past days were
    // gone from the grid and the next persist() wrote the truncated map back to disk. Now those
    // channels are merged per channel (EpgCacheCodec.mergeChannel, M690: fresh is authoritative for
    // its span, the cached past stays); the others take the disk list as before.
    private val freshUuids: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    // M830: disk reads in progress (main thread only) — a save in that window would write the grid
    // without the history that is still being read, so it waits for the read to finish
    private var diskLoads = 0
    private var persistAfterDisk: String? = null
    private fun loadDiskAsync(replace: Boolean, reopen: Boolean = false) {
        val sid = serverId()
        diskLoads++
        viewModelScope.launch {
            try {
                val disk = withContext(Dispatchers.IO) {
                    runCatching { EpgCache.load(appCtx, sid, nowSec(), daysBack()) }.getOrDefault(emptyMap())
                }
                if (serverId() != sid) return@launch   // M738: the server changed meanwhile
                if (released) return@launch   // MXM5: the grid was let go while the file was being read
                // MXN2: a released grid is read back from disk without asking the server again; with
                // nothing on disk the server is asked after all (the generation makes the screen call
                // the loaders)
                if (reopen && disk.isEmpty()) {
                    resetHtsp()
                    _gen.value = _gen.value + 1
                }
                if (!replace && disk.isEmpty()) return@launch
                _epg.update { cur ->
                    var m = disk
                    // replace: only what the network delivered since refresh() / ensureServer() survives
                    val keep = if (replace) freshUuids.toList() else cur.keys
                    for (u in keep) {
                        val evs = cur[u] ?: continue
                        m = EpgCacheCodec.mergeChannel(m, u, evs)
                    }
                    m
                }
            } finally {
                diskLoads--
                // MXN2: the "loading" shown for the read of a reopened grid ends with it, unless a
                // load from the server is running
                if (reopen && htspJob?.isActive != true && !rowLoads.asking) _loading.value = false
                val p = persistAfterDisk
                if (diskLoads == 0 && p != null) { persistAfterDisk = null; persist(p) }
            }
        }
    }
    init { loadDiskAsync(replace = false) }

    /** M738: the server (and its configuration generation) whose grid [_epg] holds. */
    private var forKey: String = Tvh.store.active()?.id + "#" + TabController.dataReload.value

    /**
     * M738 (audit K10): the grid belongs to one server. The ViewModel lives for the whole activity,
     * and after "Use server B" it kept server A's programmes, htspStarted stayed true (B's grid was
     * never fetched) and the next persist() wrote A's events into B's disk cache. Called by every
     * loader; the grid screen calls it too when it is shown.
     */
    fun ensureServer() {
        val key = Tvh.store.active()?.id + "#" + TabController.dataReload.value
        if (key == forKey) {
            if (!released) return
            // MXN2: the same server's grid was let go (the guide was off screen for a while, or the
            // system asked for memory) and the guide is back: read it from disk again. The HTSP
            // load keeps its age (M830: reloaded after 3 h / on a new day), HTTP rows load again as
            // they are shown — the same as opening the guide in a fresh process, without a second
            // full download when the last one is recent.
            released = false
            resetHttp()
            _loading.value = true
            loadDiskAsync(replace = true, reopen = true)
            return
        }
        released = false
        forKey = key
        dataServerId = Tvh.store.active()?.id   // MXM5
        _epg.value = emptyMap()
        liveSeen.clear()   // M937
        freshUuids.clear()   // M830
        resetHttp()   // M830
        closeHttpApi()
        resetHtsp()   // M830
        loadDiskAsync(replace = true)
        _gen.value = _gen.value + 1
    }

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    // generation: bumped after a refresh and loading restarts from scratch
    private val _gen = MutableStateFlow(0)
    val gen: StateFlow<Int> = _gen

    private var htspStarted = false
    // M830: htspStarted used to stay true for the life of the activity — after a failed load (server
    // unreachable, connlimit backoff) the grid showed only now/next until a manual refresh, and on a
    // box running for days the far end of the guide stayed at the day it was first opened.
    // All of this is touched on the main thread only.
    private var htspRun = 0            // the current load; an older one must not touch the state below
    private var htspLoadedAt = 0L      // elapsedRealtime of the last successful load, 0 = none / running
    private var htspLoadedDay = 0      // the calendar day of that load
    private var htspFailedAt = 0L      // elapsedRealtime of the last failed load, 0 = none
    private var htspFails = 0
    private fun today(): Int = java.util.Calendar.getInstance().let {
        it.get(java.util.Calendar.YEAR) * 1000 + it.get(java.util.Calendar.DAY_OF_YEAR)
    }
    /** M830: a new server / a manual refresh — the next loadHtsp() starts at once, as before. */
    private fun resetHtsp() {
        htspStarted = false
        htspRun++
        htspLoadedAt = 0L
        htspFailedAt = 0L
        htspFails = 0
    }

    // M830: HTTP mode. Every row entering the viewport used to download its whole EPG again (up to
    // 8 pages of 500 events), each time through a NEW TvhApi (its own HTTP client), all rows at once.
    // Now: a channel loaded less than 10 min ago is skipped, one TvhApi serves the server, and at most
    // two downloads run at a time. All of this is touched on the main thread only.
    // issue #119: how the last load of each channel went and when the next one is due
    private val reload = sk.tvhclient.shared.epg.GuideReload()
    // issue #118: the queue of the rows - a channel whose row has scrolled away is not downloaded
    private val rowLoads = sk.tvhclient.shared.epg.GuideRowLoads(parallel = 2)
    private var httpApi: sk.tvhclient.shared.api.TvhApi? = null
    private var httpApiServer: sk.tvhclient.shared.model.TvhServer? = null
    private fun httpApiFor(server: sk.tvhclient.shared.model.TvhServer): sk.tvhclient.shared.api.TvhApi {
        val cur = httpApi
        if (cur != null && httpApiServer == server) return cur
        closeHttpApi()   // the server's settings changed
        val api = Tvh.apiFor(server)
        httpApi = api
        httpApiServer = server
        return api
    }
    private fun closeHttpApi() {
        val api = httpApi ?: return
        httpApi = null
        httpApiServer = null
        runCatching { api.close() }
    }
    /** M830: a manual refresh / a new server — every row loads again, as before. */
    private fun resetHttp() {
        reload.clear()
        rowLoads.reset()
    }

    /** HTTP: loads the EPG for a single channel if we do not have it yet (called when the row is shown). */
    fun ensureChannel(uuid: String) {
        lastSeenMs = android.os.SystemClock.elapsedRealtime()   // MXN2: the guide is on screen
        ensureServer()
        val server = Tvh.store.active() ?: return
        if (server.connectionMode == "htsp") return   // HTSP goes through loadHtsp()
        // M830: not when it was loaded a moment ago (the row only scrolled out and back)
        val due = reload.dueOnShow(uuid, android.os.SystemClock.elapsedRealtime())
        val start = rowLoads.request(uuid, isFresh = !due)
        // issue #119: also when an automatic reload of the row is waiting already - now somebody asked for it
        if (rowLoads.asking) _loading.value = true
        if (start) loadRow(server, uuid)
    }

    /**
     * Issue #119: HTTP — the rows that stay on screen. A row asks only when it is shown, so one whose
     * load failed stayed as it was, and a guide left open got old. Called every 30 s while the
     * guide is shown, like [loadHtsp]; without the loading indicator, nobody asked for these.
     */
    fun reloadShownRows() {
        ensureServer()
        val server = Tvh.store.active() ?: return
        if (server.connectionMode == "htsp") return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val day = today()
        for (uuid in rowLoads.shownNow()) {
            if (!reload.dueWhileShown(uuid, nowMs, day)) continue
            if (rowLoads.request(uuid, isFresh = false, silent = true)) loadRow(server, uuid)
        }
    }

    /** Issue #119: the guide has changed since the last save was scheduled. */
    private var rowsToSave = false

    /** Downloads the EPG of one channel when its turn comes ([rowLoads]). */
    private fun loadRow(server: sk.tvhclient.shared.model.TvhServer, uuid: String) {
        val epoch = rowLoads.epoch
        val api = httpApiFor(server)
        viewModelScope.launch {
            try {
                // M830: not run when queued before a refresh / server change — the new round loads it itself
                rowLoads.load(uuid) {
                    val (evs, complete) = withContext(Dispatchers.IO) {
                        val load = Tvh.fetchEpgForChannelLoad(server, api, uuid)
                        EpgCacheCodec.compact(load.events) to load.complete   // MXM6: kept compact
                    }
                    if (Tvh.store.active()?.id == server.id) {
                        freshUuids.add(uuid)   // M830
                        rowAt[uuid] = nowSec()       // M937
                        val before = _epg.value[uuid]
                        _epg.update { EpgCacheCodec.mergeChannel(it, uuid, evs) }
                        if (_epg.value[uuid] != before) rowsToSave = true
                        // M830 / issue #119: only a load without a failed page counts as good
                        if (epoch == rowLoads.epoch) {
                            val at = android.os.SystemClock.elapsedRealtime()
                            // the live window (M720) is merged into evs, so only an event beyond it
                            // proves that the server's own guide of the channel is a long one
                            val far = nowSec() + sk.tvhclient.shared.epg.LiveEpg.WINDOW_SEC + 1200
                            if (complete) reload.loaded(uuid, at, today(), short = evs.none { it.start >= far })
                            else reload.failed(uuid, at, today())
                        }
                    }
                }
            } catch (e: Exception) {
                CrashLogger.report(getApplication(), "EpgGridViewModel", e)
            } finally {
                // issue #119: the automatic reloads still in the queue hold up neither the indicator nor the save
                if (!rowLoads.asking) {
                    if (htspJob?.isActive != true) _loading.value = false   // the HTSP load ends its own
                    // M750; issue #119: not after failed loads only — retries during an outage would
                    // write the whole guide again and again without anything new in it
                    if (rowsToSave) { rowsToSave = false; schedulePersist(server.id) }
                }
            }
        }
    }

    /** Issue #118: a row of the channel is on screen (until [rowGone]). */
    fun rowShown(uuid: String) = rowLoads.shown(uuid)

    /** Issue #118: the row of the channel left the screen — it is not downloaded if it still waits for its turn. */
    fun rowGone(uuid: String) = rowLoads.gone(uuid)

    // M937: channel -> the guide list and the live window it was last checked against
    // M937: when a row came from the server (epoch s) - a window without a push feed may be older
    private val rowAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val liveSeen = java.util.concurrent.ConcurrentHashMap<String, Pair<List<EpgEvent>, List<EpgEvent>>>()

    /**
     * M937 (issue #52): the loaded guide follows the changes the server pushes for the next hours.
     * Over HTSP it was loaded once and then again after 3 hours, so an entry rewritten meanwhile
     * stayed old, while the search (which asks the server) found the new one. Runs while the guide is
     * on screen; a channel is touched only when its programmes really changed.
     */
    suspend fun followLive() {
        val server = Tvh.store.active() ?: return
        val live = sk.tvhclient.shared.epg.LiveEpg.store(server.id)
        var last = 0L
        live.revision.collect {
            val since = android.os.SystemClock.elapsedRealtime() - last
            if (since < LIVE_GAP_MS) kotlinx.coroutines.delay(LIVE_GAP_MS - since)
            last = android.os.SystemClock.elapsedRealtime()
            if (live.syncedAt == 0L || released || dataServerId != server.id || serverId() != server.id) return@collect
            val cur = _epg.value
            val win = live.snapshot
            val end = live.windowEnd(nowSec())
            val changed = withContext(Dispatchers.Default) {
                val out = HashMap<String, List<EpgEvent>>()
                for ((u, w) in win) {
                    if (!live.feedAlive && live.syncedAt < (rowAt[u] ?: 0L)) continue
                    val have = cur[u] ?: continue   // not loaded yet: the guide shows the live now/next there
                    val seen = liveSeen[u]
                    if (seen != null && seen.first === have && seen.second == w) continue
                    val m = sk.tvhclient.shared.epg.GuideLiveMerge.merge(have, w, end)
                    if (m != null) out[u] = m
                    liveSeen[u] = (m ?: have) to w
                }
                out
            }
            if (changed.isEmpty() || released || dataServerId != server.id) return@collect
            _epg.update { now ->
                val m = HashMap(now)
                // a list loaded from the server in between is newer - it is checked in the next round
                for ((u, l) in changed) if (now[u] === cur[u]) m[u] = l
                m
            }
        }
    }

    /** HTSP: one connection, all channels progressively (events arrive channel by channel). */
    fun loadHtsp() {
        lastSeenMs = android.os.SystemClock.elapsedRealtime()   // MXN2: the guide is on screen
        ensureServer()
        val server = Tvh.store.active() ?: return
        if (server.connectionMode != "htsp") return
        // M830: called when the guide is shown and then about once a minute while it stays visible
        val hd = sk.tvhclient.shared.htsp.HtspData
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (htspStarted) {
            if (htspLoadedAt == 0L) return   // still running
            // reload when the last good load is older than 3 h or the day changed (the far end of
            // the guide moves on) — but never by itself during a running stream or inside a
            // connlimit backoff (M595 / M692); the next call tries again
            if (nowMs - htspLoadedAt < HTSP_RELOAD_MS && today() == htspLoadedDay) return
            if (hd.streaming || hd.connLimitActive(server)) return
        } else if (htspFailedAt != 0L) {
            // an automatic retry after a failure: 60 s, 120 s, 240 s, then every 5 min, with the same guards
            val wait = (60_000L shl (htspFails - 1).coerceIn(0, 3)).coerceAtMost(300_000L)
            if (nowMs - htspFailedAt < wait) return
            if (hd.streaming || hd.connLimitActive(server)) return
        }
        htspStarted = true
        htspLoadedAt = 0L
        val run = ++htspRun
        var ok = false
        _loading.value = true
        htspJob = viewModelScope.launch {   // MXM5: kept, so that release() can stop it
            try {
                ok = withContext(Dispatchers.IO) {
                    // M750 (performance audit U2): channels arrive one by one (~300 in ~15 s); publishing
                    // a new map for each redrew the grid 10-50x a second. They are collected and
                    // published at most every 400 ms, and once more at the end (also after a failure).
                    val pending = LinkedHashMap<String, List<sk.tvhclient.shared.model.EpgEvent>>()
                    var lastPub = 0L
                    var calls = 0   // M830
                    fun flush() {
                        if (pending.isEmpty()) return
                        if (Tvh.store.active()?.id == server.id) {
                            freshUuids.addAll(pending.keys)   // M830
                            // M830: atomic — this runs on the IO thread while the disk read merges on main
                            _epg.update { cur ->
                                var m = cur
                                for ((u, evs) in pending) m = EpgCacheCodec.mergeChannel(m, u, evs)
                                m
                            }
                        }
                        pending.clear()
                        lastPub = android.os.SystemClock.elapsedRealtime()
                    }
                    try {
                        Tvh.fetchEpgGridProgressive(server) { uuid, evs ->
                            calls++
                            pending[uuid] = EpgCacheCodec.compact(evs)   // MXM6
                            if (android.os.SystemClock.elapsedRealtime() - lastPub >= 400L) flush()
                        }
                    } finally {
                        flush()
                    }
                    // M830: a load counts as good when the channels were really asked — not when there
                    // were none yet, most of them failed (a connection lost on the way) or the account's
                    // connection limit was hit (those channels are skipped without being counted as
                    // failed). A server that simply has no EPG is good: no point in asking it again soon.
                    calls > 0 && hd.lastGridFailed.size * 2 <= calls && !hd.connLimitActive(server)
                }
                // M697: into the diagnostic log — which channels came back empty or failed,
                // so a sparse grid can be told apart from a server without data
                if (hd.lastGridFailed.isNotEmpty() || hd.lastGridEmpty.isNotEmpty()) {
                    CrashLogger.report(getApplication(), "EpgGrid.htsp",
                        "grid EPG (${hd.epgDaysForward} days): failed=${hd.lastGridFailed.size} ${hd.lastGridFailed.take(20)}, " +
                        "empty=${hd.lastGridEmpty.size} ${hd.lastGridEmpty.take(20)}, lastEpgError=${hd.lastEpgError ?: "none"}")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e   // MXM5: stopped by release() (or the ViewModel is gone) — not an error for the log
            } catch (e: Exception) {
                CrashLogger.report(getApplication(), "EpgGridViewModel", e)
            } finally {
                _loading.value = false
                persist(server.id)
                // M830: not when a refresh / server change / newer load took over meanwhile
                if (run == htspRun) {
                    if (ok) {
                        htspLoadedAt = android.os.SystemClock.elapsedRealtime()
                        htspLoadedDay = today()
                        htspFailedAt = 0L
                        htspFails = 0
                    } else {
                        htspStarted = false   // the next loadHtsp() may retry
                        htspFailedAt = android.os.SystemClock.elapsedRealtime()
                        htspFails++
                    }
                }
            }
        }
    }

    /** Saves the current EPG to disk (trimmed by daysBack) — only for the server it was loaded from (M738). */
    /** M750 (performance audit U8): in HTTP mode the rows load as they scroll into view and the queue
     *  drained again and again, each time serializing the WHOLE grid to disk. One save 3 s after the
     *  last drain instead; a pending save still runs when the ViewModel goes away. */
    private var persistJob: kotlinx.coroutines.Job? = null
    @Volatile private var pendingPersist: String? = null

    private fun schedulePersist(forServerId: String) {
        pendingPersist = forServerId
        persistJob?.cancel()
        // M906 (issue #78): every save writes the whole guide, so while it is being scrolled it is
        // saved at most once in [PERSIST_GAP_MS]; the rest is saved when the guide is left
        val sinceLast = android.os.SystemClock.elapsedRealtime() - lastPersistMs
        val wait = if (shown && lastPersistMs > 0L) (PERSIST_GAP_MS - sinceLast).coerceAtLeast(3_000L) else 3_000L
        persistJob = viewModelScope.launch {
            kotlinx.coroutines.delay(wait)
            pendingPersist = null
            lastPersistMs = android.os.SystemClock.elapsedRealtime()
            persist(forServerId)
        }
    }

    private var shown = false
    private var lastPersistMs = 0L

    /** M906 (issue #78): the guide came on screen / was left or covered - then what waits is saved now. */
    fun guideShown(on: Boolean) {
        shown = on
        if (on) return
        val sid = pendingPersist ?: return
        persistJob?.cancel()
        pendingPersist = null
        lastPersistMs = android.os.SystemClock.elapsedRealtime()
        persist(sid)
    }

    override fun onCleared() {
        closeHttpApi()   // M830
        val sid = pendingPersist
        // M830: not while the disk history is still being read — the snapshot would be without it
        // MXM5: and not a released grid (it is empty or holds only a part)
        if (sid != null && serverId() == sid && diskLoads == 0 && !released) {
            val snapshot = _epg.value
            val db = daysBack()
            val n = nowSec()
            val app = appCtx
            Thread({ runCatching { EpgCache.save(app, sid, snapshot, n, db) } }, "HeadentClient:epgSave").start()
        }
        super.onCleared()
    }

    private fun persist(forServerId: String) {
        if (released) return   // MXM5: the grid was let go — what is in the map now is not the whole guide
        if (serverId() != forServerId) return
        if (diskLoads > 0) { persistAfterDisk = forServerId; return }   // M830
        val snapshot = _epg.value
        val sid = forServerId
        val db = daysBack()
        val n = nowSec()
        viewModelScope.launch(Dispatchers.IO) {
            EpgCache.save(appCtx, sid, snapshot, n, db)
        }
    }

    /** Forced refresh — reloads the remembered days from disk and downloads fresh data. */
    fun refresh() {
        lastSeenMs = android.os.SystemClock.elapsedRealtime()   // MXN2
        if (released) ensureServer()   // MXN2: a released grid is read back first
        freshUuids.clear()   // M830
        loadDiskAsync(replace = true)   // M611
        resetHttp()   // M830
        resetHtsp()   // M830
        _gen.value = _gen.value + 1
    }

    // ---- MXM5: letting the grid go ----

    /** The grid was released: [_epg] is empty (or holds leftovers of a load that was running) until
     *  [ensureServer] loads it again. Main thread only, like the rest of the state here. */
    private var released = false
    /** The server whose programmes [_epg] holds. */
    private var dataServerId: String? = Tvh.store.active()?.id
    /** The running HTSP load. */
    private var htspJob: kotlinx.coroutines.Job? = null

    /**
     * MXM5 / MXN2: drops the grid from memory. The whole guide of a server (every channel, all the
     * days, with the descriptions — tens of MB) used to stay for the life of the activity. It goes
     *  - when another server becomes active,
     *  - when the guide has not been on screen for [IDLE_RELEASE_MS] (the screen calls [loadHtsp]
     *    about once a minute while it is shown — in HTTP mode too — and [ensureChannel] for its rows),
     *  - when the system asks a background app for memory.
     * Nothing is written here (MXN2: saving the whole guide at that moment allocated more than the
     * release freed); the disk cache is as current as the last finished load made it, and a load
     * cut short simply runs again. Nothing is loaded either: the next [ensureServer] — called by
     * the loaders, which only the guide screen calls — reads the grid back. The bumped generation
     * makes a guide that is composed (under the player, or in the background) call them when it is
     * shown again, so it refills in place. A released grid is never saved ([persist], [onCleared]).
     */
    private fun release() {
        if (released) return
        val loading = htspJob?.isActive == true
        if (_epg.value.isEmpty() && !loading) return   // nothing held
        released = true
        if (loading) {
            resetHtsp()          // the cut load must not touch the load state, and runs again later
            htspJob?.cancel()
        }
        htspJob = null
        persistJob?.cancel()
        pendingPersist = null
        freshUuids.clear()
        liveSeen.clear()   // M937
        _epg.value = emptyMap()
        _gen.value = _gen.value + 1
    }

    /** MXN2: when a loader was last called by the guide screen (elapsedRealtime). */
    private var lastSeenMs = android.os.SystemClock.elapsedRealtime()

    init {
        // another server was made active
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { TabController.dataReload.value }.collect {
                if (Tvh.store.active()?.id != dataServerId) release()
            }
        }
        // the system wants memory back while the app is in the background (TvhApplication.onTrimMemory)
        viewModelScope.launch {
            val seen = MemoryPressure.backgroundTrims.value
            MemoryPressure.backgroundTrims.collect { n -> if (n != seen) release() }
        }
        // MXN2: the guide has been off screen for a while (not while a load is still running — it
        // finishes and saves first)
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(IDLE_CHECK_MS)
                val idle = android.os.SystemClock.elapsedRealtime() - lastSeenMs
                if (!released && idle >= IDLE_RELEASE_MS && htspJob?.isActive != true && rowLoads.idle) release()
            }
        }
    }

    private companion object {
        const val HTSP_RELOAD_MS = 3 * 3600_000L   // M830
        const val IDLE_RELEASE_MS = 5 * 60_000L    // MXN2
        const val IDLE_CHECK_MS = 60_000L          // MXN2
        const val LIVE_GAP_MS = 3_000L             // M937
        const val PERSIST_GAP_MS = 3 * 60_000L     // M906
    }

    /** MXM1: the size of the guide held, for the memory measurement of the diagnostics. */
    override fun memLine(): String {
        val m = _epg.value
        return "guide: " + m.size + " ch, " + MemStat.events(m) + " ev" + (if (released) " (released)" else "")
    }

    init { MemStat.register(this) }
}
