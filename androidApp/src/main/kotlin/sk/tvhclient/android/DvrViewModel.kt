package sk.tvhclient.android

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.model.DvrClassifier
import sk.tvhclient.shared.model.DvrEntry
import sk.tvhclient.shared.model.DvrFolderTree
import sk.tvhclient.shared.model.DvrFolders

sealed class DvrState {
    data object Loading : DvrState()
    data object NoServer : DvrState()
    // channelOrder: channel name -> number (for sorting the archive as in the list)
    // channelPicons: channel name -> picon URL (the logo in the archive)
    data class Loaded(
        val entries: List<DvrEntry>,
        val channelOrder: Map<String, Int>,
        val channelPicons: Map<String, String?>,
        val recording: List<DvrEntry> = emptyList(),
        /** M792: the archive is paged — [entries] hold only the recordings of the last days (for the
         *  programme guide) and the ones being watched, not the whole archive. */
        val partial: Boolean = false
    ) : DvrState()
    data class Error(val message: String) : DvrState()
}

/** M792: one page of "All recordings" as the server returned it (the archive paged over the HTTP API). */
data class ArchivePage(
    val index: Int,
    val size: Int,
    val total: Int,
    val entries: List<DvrEntry>
) {
    val pages: Int get() = if (size <= 0) 1 else ((total + size - 1) / size).coerceAtLeast(1)
}

/**
 * M831: the recordings of one loaded archive sorted into the genre categories (DvrClassifier.classify),
 * worked out off the main thread. [source] = the list it was made from, [catOf] = the category of
 * every recording of [source] (same index), [byCat] = category -> its recordings in the order of [source].
 * Not a data class on purpose: comparing two of them must not walk the whole archive.
 */
class DvrCats(
    val source: List<DvrEntry>,
    val partial: Boolean,
    val catOf: List<String>,
    val byCat: Map<String, List<DvrEntry>>
)

/**
 * DVR is a read-only archive (deleting/scheduling are admin functions, they are not here).
 * Loads all finished recordings + the list of channels (for the ordering) once;
 * navigation through folders is done by the screen in memory.
 */
class DvrViewModel : ViewModel(), MemStat.Holder {

    private val _state = MutableStateFlow<DvrState>(DvrState.Loading)
    val state: StateFlow<DvrState> = _state

    private var loadedOnce = false
    private var reloadToken = -1

    // ---- M831: the genre categories, classified off the main thread ----
    private val _cats = MutableStateFlow<DvrCats?>(null)
    /**
     * The categories of the loaded archive; null until the first classification is done. After a
     * refresh the previous result stays until the new one replaces it (a moment), so the screens
     * do not lose the genres on every refresh — compare [DvrCats.partial] with the state before use.
     */
    val cats: StateFlow<DvrCats?> = _cats
    /** Waits for the categories of exactly this loaded list ([DvrState.Loaded.entries]). */
    suspend fun catsFor(entries: List<DvrEntry>): DvrCats = _cats.first { it != null && it.source === entries }!!
    private var catsJob: kotlinx.coroutines.Job? = null
    /**
     * uuid -> (fingerprint of what the category is made from, category). classify() reads only the
     * genre nibble, the channel name, the title, the subtitle and the description — not the title
     * corpus and not IMDb (those decide the sub-genres only) — so nothing else invalidates it.
     */
    @Volatile private var catMemo: Map<String, Pair<Long, String>> = emptyMap()

    private fun catInputs(e: DvrEntry): Long {
        var h = e.dvbGenreTop.toLong()
        h = h * 1000003L + e.channelName.hashCode()
        h = h * 1000003L + e.dispTitle.hashCode()
        h = h * 1000003L + e.dispSubtitle.hashCode()
        h = h * 1000003L + e.dispDescription.hashCode()
        return h
    }

    /** No archive on screen (loading, another server, no server): its categories go with it. */
    private fun dropCats() {
        catsJob?.cancel()
        catsJob = null
        _cats.value = null
        // MXD1: the folders and what is known about the file paths belong to the same archive
        dropFolders()
        ArchiveFolderPref.serverPaths.value = null
    }

    // ---- MXD1: the archive by server folders (ArchiveFolderPref), built off the main thread ----
    private val _folders = MutableStateFlow<DvrFolderTree?>(null)
    /**
     * The folder tree of the loaded archive; null until it is first built ([ensureFolders]). Like
     * [cats], the previous tree stays over a refresh until the new one replaces it.
     */
    val folders: StateFlow<DvrFolderTree?> = _folders
    private var foldersJob: kotlinx.coroutines.Job? = null
    /** The list the tree was built from, or is being built from. */
    private var foldersSrc: List<DvrEntry>? = null

    private fun dropFolders() {
        foldersJob?.cancel()
        foldersJob = null
        foldersSrc = null
        _folders.value = null
    }

    /**
     * Builds the folder tree of the loaded archive unless it is there already. Only for the whole
     * archive: with server paging just a part is loaded until the view is opened ([ensureFull]),
     * and the folders of a part would mislead.
     */
    fun ensureFolders() {
        val st = _state.value as? DvrState.Loaded ?: return
        if (st.partial || foldersSrc === st.entries) return
        foldersSrc = st.entries
        foldersJob?.cancel()
        foldersJob = viewModelScope.launch {
            val tree = withContext(Dispatchers.Default) { DvrFolders.build(st.entries) }
            if ((_state.value as? DvrState.Loaded)?.entries === st.entries) _folders.value = tree   // M906: only [recording] may have been replaced
        }
    }

    /** Classifies [st] in the background and publishes the result if [st] is still the loaded state. */
    private fun classifyAsync(st: DvrState.Loaded) {
        if (_cats.value?.source === st.entries) return
        catsJob?.cancel()
        catsJob = viewModelScope.launch {
            val res = withContext(Dispatchers.Default) {
                val old = catMemo
                val memo = HashMap<String, Pair<Long, String>>()
                val catOf = ArrayList<String>(st.entries.size)
                val byCat = LinkedHashMap<String, MutableList<DvrEntry>>()
                for ((i, e) in st.entries.withIndex()) {
                    if (i and 0xFF == 0) ensureActive()
                    val cat = if (e.uuid.isBlank()) DvrClassifier.classify(e) else {
                        val fp = catInputs(e)
                        val hit = old[e.uuid]
                        val c = if (hit != null && hit.first == fp) hit.second else DvrClassifier.classify(e)
                        if (!st.partial) memo[e.uuid] = fp to c
                        c
                    }
                    catOf.add(cat)
                    byCat.getOrPut(cat) { ArrayList() }.add(e)
                }
                // a part of the archive (server paging) is small — the memo of the whole one is let go
                catMemo = memo
                DvrCats(st.entries, st.partial, catOf, byCat)
            }
            if ((_state.value as? DvrState.Loaded)?.entries === st.entries) _cats.value = res   // M906
        }
    }

    // M589: a refresh in progress (the "Refresh" button) — without it nothing visible happened
    // with an unchanged archive and it looked as if the button did not work.
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing
    // a counter of failed refreshes (the data stays old) — the screen warns about it
    // with a message, otherwise a silent failure would look like success
    private val _refreshFailed = MutableStateFlow(0)
    val refreshFailed: StateFlow<Int> = _refreshFailed

    // ---- M792: the archive paged (ArchivePagePref) ----
    private val appCtx get() = sk.tvhclient.shared.storage.AppContextHolder.context

    /** The pages come from the server: a page size is set and the server is used over the HTTP API. */
    fun serverPaging(): Boolean {
        val server = Tvh.store.active() ?: return false
        return server.connectionMode != "htsp" && ArchivePagePref.size(appCtx) > 0
    }

    /** A section that needs the whole archive is open (genres, by channel, search) — see [ensureFull]. */
    private var wantFull = false

    private val _page = MutableStateFlow<ArchivePage?>(null)
    /** The page of "All recordings" shown last (server paging only). */
    val page: StateFlow<ArchivePage?> = _page
    private var pageJob: kotlinx.coroutines.Job? = null

    /** Loads page [index] of "All recordings" from the server; the shown page stays until it arrives. */
    fun loadPage(index: Int) {
        val server = Tvh.store.active() ?: return
        val size = ArchivePagePref.size(appCtx)
        if (size <= 0 || server.connectionMode == "htsp") { _page.value = null; return }
        pageJob?.cancel()
        pageJob = viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    val api = Tvh.apiFor(server)
                    try {
                        var idx = index.coerceAtLeast(0)
                        var r = api.dvrFinishedPage(idx * size, size)
                        // past the end (recordings deleted meanwhile) -> the last page
                        if (r.first.isEmpty() && idx > 0 && r.second > 0) {
                            idx = (r.second - 1) / size
                            r = api.dvrFinishedPage(idx * size, size)
                        }
                        PlayPosSync.absorb(appCtx, server.id, r.first)   // M796
                        ArchivePage(idx, size, r.second, r.first)
                    } finally {
                        api.close()
                    }
                }
                if (Tvh.store.active()?.id == server.id) {
                    _page.value = res
                    // MXD1: the first page already tells whether this server sends file paths
                    if (res.entries.isNotEmpty() && ArchiveFolderPref.serverPaths.value?.first != server.id) {
                        ArchiveFolderPref.serverPaths.value = server.id to DvrFolders.hasPaths(res.entries)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                runCatching { CrashLogger.report(appCtx, "DvrViewModel.loadPage", e) }
                _refreshFailed.value = _refreshFailed.value + 1   // the old page stays, the screen says so
            }
        }
    }

    /**
     * The whole archive is needed now (a genre, "By channel", "By profile", "By folder" or the search was opened
     * with server paging on). Loads it once; [releaseFull] lets the next refresh be a light one again.
     */
    fun ensureFull() {
        wantFull = true
        val st = _state.value
        if (st is DvrState.Loaded && !st.partial) return
        if (fullJob?.isActive == true) return   // already on its way
        load(showLoading = false, refreshing = true)
    }
    /** The running load of the whole archive (so that [ensureFull] does not start it twice). */
    private var fullJob: kotlinx.coroutines.Job? = null

    // ---- M801: the search and "By channel" run by the server (archive paged over the HTTP API) ----

    /** A list the server filtered: [key] = the query / the channel it belongs to. */
    data class ServerList(val key: String, val entries: List<DvrEntry>, val total: Int,
        /** M917 (issue #108): the load failed - not "no recordings". */
        val failed: Boolean = false)

    private val _search = MutableStateFlow<ServerList?>(null)
    val search: StateFlow<ServerList?> = _search
    private var searchJob: kotlinx.coroutines.Job? = null
    private val _channelList = MutableStateFlow<ServerList?>(null)
    val channelList: StateFlow<ServerList?> = _channelList
    private var channelJob: kotlinx.coroutines.Job? = null
    private var loadingChannel: String? = null

    private suspend fun matching(field: String, regex: String, limit: Int): Pair<List<DvrEntry>, Int>? {
        val server = Tvh.store.active() ?: return null
        return withContext(Dispatchers.IO) {
            val api = Tvh.apiFor(server)
            try {
                api.dvrFinishedMatching(field, regex, limit).also { PlayPosSync.absorb(appCtx, server.id, it.first) }
            } finally {
                api.close()
            }
        }
    }

    /** Titles containing [query] (accents and case ignored), the newest [SEARCH_LIMIT]; typing is debounced. */
    fun searchServer(query: String) {
        val q = query.trim()
        searchJob?.cancel()
        val regex = sk.tvhclient.shared.api.DvrSearchRegex.contains(q)
        if (regex == null) { _search.value = null; return }
        searchJob = viewModelScope.launch {
            kotlinx.coroutines.delay(450)
            try {
                val r = matching("disp_title", regex, SEARCH_LIMIT) ?: return@launch
                _search.value = ServerList(q, r.first, r.second)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                runCatching { CrashLogger.report(appCtx, "DvrViewModel.searchServer", e) }
                _search.value = ServerList(q, emptyList(), 0)
            }
        }
    }

    /** Every finished recording of the channel [name] (for its date folders). */
    /**
     * M917 (issue #108): [force] loads the same channel again (it was opened again, Refresh, a
     * deleted recording) and keeps the shown list until the new one arrives. A failed load is not
     * kept as "this channel has nothing": it is its own state and the next call tries again.
     */
    fun loadChannel(name: String, force: Boolean = false) {
        val cur = _channelList.value
        if (cur?.key == name && !cur.failed && !force) return
        if (!force && loadingChannel == name && channelJob?.isActive == true) return   // already on its way
        loadingChannel = name
        channelJob?.cancel()
        if (cur?.key != name) _channelList.value = null
        channelJob = viewModelScope.launch {
            try {
                val r = matching("channelname", sk.tvhclient.shared.api.DvrSearchRegex.exact(name), CHANNEL_LIMIT) ?: return@launch
                // the regex ignores case; keep the exact name only
                _channelList.value = ServerList(name, r.first.filter { it.channelName == name }, r.second)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                runCatching { CrashLogger.report(appCtx, "DvrViewModel.loadChannel", e) }
                // a list that is shown stays (a failed refresh does not empty it)
                if (_channelList.value?.key != name || _channelList.value?.failed == true)
                    _channelList.value = ServerList(name, emptyList(), 0, failed = true)
            }
        }
    }

    private companion object {
        const val SEARCH_LIMIT = 200
        const val CHANNEL_LIMIT = 5000
        const val FINISHED_MAX_AGE_MS = 10 * 60_000L   // M906
    }

    /** The archive screen was left: the next refresh loads only what the other screens need. */
    fun releaseFull() { wantFull = false }

    /**
     * M797: the programme guide is open and needs the recordings of the days it can show. Measured
     * on a server that records every channel (5 Dec 2026, 44 000 recordings, about 3 600 a day):
     * those days were two thirds of the archive, so loading them on every start made the "light"
     * load as slow as the full one (49 s until the archive appeared). Now only the guide asks for them.
     */
    fun needGuideDays(on: Boolean) {
        wantWindow = on
        if (!on || !serverPaging()) return
        val st = _state.value
        if (st is DvrState.Loaded && (!st.partial || hasWindow)) return
        load(showLoading = false, refreshing = st is DvrState.Loaded)
    }
    private var wantWindow = false
    /** The loaded part of the archive includes the guide's days. */
    private var hasWindow = false

    /** Loads only if we do not have data yet, or if the server has changed (reload token). */
    /** Returns true when a load was started (M721: the caller then does not refresh on top of it). */
    fun loadIfNeeded(): Boolean {
        val tok = TabController.dataReload.value
        val changed = tok != reloadToken
        if (loadedOnce && _state.value is DvrState.Loaded && !changed) return false
        reloadToken = tok
        load(showLoading = true)
        return true
    }

    /** A forced refresh (e.g. the button) — without flicker, keeps the old data. */
    fun refresh(byUser: Boolean = false) {
        // M917 (issue #108): the open list of one channel as well - always after a failure, otherwise
        // only when the user asked (the timed refresh would load a whole channel every time)
        _channelList.value?.let { if (it.failed || byUser) loadChannel(it.key, force = true) }
        if (_refreshing.value) return   // M589: a double-click does not start a second load
        Tvh.store.active()?.let { sk.tvhclient.shared.htsp.HtspData.clear(it.id) }
        load(showLoading = false, refreshing = true)
        _page.value?.let { loadPage(it.index) }   // M792: the shown page as well
    }

    // ---- M906 (issue #77): only the recordings in progress ----

    private var recJob: kotlinx.coroutines.Job? = null
    /** The finished recordings are known to be behind the server (or old) - see [refreshIfStale]. */
    private var finishedStale = false
    private var finishedAt = 0L

    /**
     * The channel list shows only what is being recorded now. Over HTTP a [refresh] downloaded the
     * whole archive for that on every visit (44 000 recordings = 28 MB); here only the recordings in
     * progress are asked for and the finished ones stay as they are. Over HTSP they come from memory.
     */
    fun refreshRecording() {
        val server = Tvh.store.active() ?: return
        if (server.connectionMode == "htsp" || _state.value !is DvrState.Loaded || loadedFor != server.id) { refresh(); return }
        if (loadJob?.isActive == true) return   // the running load brings them as well
        recJob?.cancel()
        recJob = viewModelScope.launch {
            try {
                val rec = withContext(Dispatchers.IO) {
                    val api = Tvh.apiFor(server)
                    try { Tvh.fetchDvrInProgress(server, api) } finally { api.close() }
                }
                val cur = _state.value as? DvrState.Loaded ?: return@launch
                if (Tvh.store.active()?.id != server.id || loadedFor != server.id || loadJob?.isActive == true) return@launch
                // one that is no longer recorded has finished: the archive does not have it yet
                val now = rec.mapTo(HashSet()) { it.uuid }
                if (cur.recording.any { it.uuid !in now } ||
                    android.os.SystemClock.elapsedRealtime() - finishedAt > FINISHED_MAX_AGE_MS
                ) finishedStale = true
                _state.value = cur.copy(recording = rec)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                runCatching { CrashLogger.report(appCtx, "DvrViewModel.refreshRecording", e) }   // the old marks stay
            }
        }
    }

    /** For the screens that show finished recordings: loads them again when [refreshRecording] found them behind. */
    fun refreshIfStale() { if (finishedStale) refresh() }

    /** M831: what one load brings from the server (it was a List<Any> read back with unchecked casts). */
    private class Fetched(
        val entries: List<DvrEntry>,
        val order: Map<String, Int>,
        val picons: Map<String, String?>,
        val recording: List<DvrEntry>,
        /** MXD1: the recordings came with file paths; null = no recordings to tell from. */
        val hasPaths: Boolean?
    )

    /** M738: the running load (a new one cancels it) and the server the loaded data belongs to. */
    private var loadJob: kotlinx.coroutines.Job? = null
    private var loadedFor: String? = null

    fun load(showLoading: Boolean = true, refreshing: Boolean = false) {
        val server = Tvh.store.active()
        if (server == null) {
            _state.value = DvrState.NoServer
            dropCats()   // M831
            _refreshing.value = false
            return
        }
        if (refreshing) _refreshing.value = true
        // M738 (audit B14): another server than the data on screen -> nothing of the old one may stay
        // (a slow load of server A used to land after the switch to B and show A's recordings)
        if (loadedFor != null && loadedFor != server.id) { _state.value = DvrState.Loading; dropCats() }   // M831
        if (showLoading && _state.value !is DvrState.Loaded) {
            _state.value = DvrState.Loading
            dropCats()   // M831
        }
        // M792: with server paging only the recordings of the last days are loaded (see [lightEntries]),
        // unless a section that needs the whole archive is open
        val light = server.connectionMode != "htsp" && ArchivePagePref.size(appCtx) > 0 && !wantFull
        val window = wantWindow
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            // M792: a load replaced by a newer one must not clear the newer one's "refreshing" flag
            // (the whole archive then looked failed while it was still loading)
            val me = coroutineContext[kotlinx.coroutines.Job]
            fun current() = loadJob == null || loadJob === me
            try {
                suspend fun fetch(): Fetched = withContext(Dispatchers.IO) {
                    val api = Tvh.apiFor(server)
                    try {
                        val e = if (light) lightEntries(server, api, window) else Tvh.fetchDvrFinished(server, api)
                        PlayPosSync.absorb(appCtx, server.id, e)   // M796 (issue #27)
                        val rec = Tvh.fetchDvrInProgress(server, api)
                        // M832: only the order and the picons are needed — the channels the TV list
                        // loaded a moment ago do (HTTP; HTSP reads them from its own metadata cache)
                        val channels = (if (server.connectionMode != "htsp") sk.tvhclient.shared.api.TvhApi.recentChannels(server) else null)
                            ?: Tvh.fetchChannels(server, api)
                        val order = channels
                            .filter { it.number != null }
                            .associate { it.name to it.number!! }
                        val picons = channels.associate {
                            it.name to Tvh.piconUrl(server, it.iconPublicUrl)
                        }
                        Fetched(e, order, picons, rec, if (e.isEmpty()) null else DvrFolders.hasPaths(e))
                    } finally {
                        api.close()
                    }
                }
                // M588: the server occasionally closes an idle connection ("Software caused connection
                // abort" / reset) or the phone switches Wi-Fi<->LTE. The first such failure is
                // quietly retried — only the second failure goes into the log.
                val result = try {
                    fetch()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // only network failures (Ktor wraps them in its own types — we look for
                    // an IOException in the cause chain), not e.g. a bad login
                    val io = generateSequence(e as Throwable) { it.cause }
                        .any { it is java.io.IOException }
                    if (!io) throw e
                    sk.tvhclient.shared.htsp.HtspData.clear(server.id)
                    kotlinx.coroutines.delay(1000)
                    fetch()
                }
                if (Tvh.store.active()?.id != server.id) return@launch   // M738: switched meanwhile
                loadedFor = server.id
                _state.value = DvrState.Loaded(
                    result.entries,
                    result.order,
                    result.picons,
                    result.recording,
                    partial = light
                )
                // M831: the instance the flow holds (an equal list keeps the old one)
                (_state.value as? DvrState.Loaded)?.let { classifyAsync(it) }
                // MXD1: a part of the archive has no folder tree, the one of the whole archive is let go
                if (light) dropFolders()
                // no recordings in this load = nothing new is known (a page may have told already)
                val hasPaths = result.hasPaths
                if (hasPaths != null) ArchiveFolderPref.serverPaths.value = server.id to hasPaths
                hasWindow = !light || window
                loadedOnce = true
                finishedStale = false   // M906
                finishedAt = android.os.SystemClock.elapsedRealtime()
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (current()) _refreshing.value = false   // M589
                throw e   // M588: leaving the screen / a new load is not an error
            } catch (e: Exception) {
                runCatching { CrashLogger.report(sk.tvhclient.shared.storage.AppContextHolder.context, "DvrViewModel.load", e) }   // M556: silent until now
                if (_state.value !is DvrState.Loaded) {
                    _state.value = DvrState.Error(e.message ?: "")   // M491: empty = the UI fills in the translation
                } else if (refreshing) {
                    _refreshFailed.value = _refreshFailed.value + 1   // M589: the old data stays
                }
            } finally {
                if (refreshing && current()) _refreshing.value = false   // M589
            }
        }
        if (!light) fullJob = loadJob   // M792
    }

    /**
     * M792: what the other screens need from the archive when it is paged: the recordings being
     * watched (WatchProgress) and — M797: only while the programme guide is open ([window]) — the
     * recordings of the days the guide can show (EpgRangePref). A failure of the watched part only
     * leaves those out.
     */
    private suspend fun lightEntries(server: sk.tvhclient.shared.model.TvhServer, api: sk.tvhclient.shared.api.TvhApi, window: Boolean): List<DvrEntry> {
        val days = (EpgRangePref.backStateOf(appCtx).value + 1).coerceIn(2, 8)
        val since = System.currentTimeMillis() / 1000 - days * 86400L
        val recent = if (window) api.dvrFinishedSince(since) else emptyList()
        val have = recent.mapTo(HashSet()) { it.uuid }
        val watched = WatchProgress.recent(appCtx, server.id, 100).map { it.first }.filter { it !in have }
        val older = if (watched.isEmpty()) emptyList() else runCatching { api.dvrByUuids(watched) }.getOrDefault(emptyList())
        return recent + older.filter { it.uuid !in have }
    }

    // ---- MXN1: the archive of a server that is no longer the active one ----

    /**
     * MXN1: everything held for the loaded server goes. Until now the loaded archive stayed until
     * a screen asked for a load again: in the classic TV interface only the guide, the archive and
     * the channel list do that, so after "Use server B" the 44 000 recordings of server A (with
     * their titles and descriptions, the categories and the classifier memo — measured as about
     * 55 MB) were kept for as long as none of those screens was opened; and back on server A the
     * stale list was a second copy of every text next to the new connection's metadata.
     */
    private fun dropServerData() {
        loadJob?.cancel()
        loadJob = null
        fullJob = null
        pageJob?.cancel()
        searchJob?.cancel()
        channelJob?.cancel()
        _page.value = null
        _search.value = null
        _channelList.value = null
        catMemo = emptyMap()
        loadedOnce = false
        hasWindow = false
        loadedFor = null
        _refreshing.value = false
        _state.value = DvrState.Loading
        dropCats()
    }

    init {
        // another server was made active (every such change bumps TabController.dataReload)
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { TabController.dataReload.value }.collect { tok ->
                val held = loadedFor
                if (held != null && Tvh.store.active()?.id != held) {
                    dropServerData()
                    // a screen that shows the archive right now gets the new server's at once; the
                    // others load it when they open (loadIfNeeded sees the changed token)
                    if (_state.subscriptionCount.value > 0) {
                        reloadToken = tok
                        load(showLoading = true)
                    }
                }
            }
        }
    }

    /** MXM1: the size of what is held, for the memory measurement of the diagnostics. */
    override fun memLine(): String {
        val st = _state.value
        val of = loadedFor?.let { id -> Tvh.store.list().firstOrNull { it.id == id }?.name ?: id.take(4) } ?: "-"
        val what = if (st is DvrState.Loaded) {
            st.entries.size.toString() + " rec" + (if (st.partial) " (part)" else "") + " of " + of
        } else {
            st::class.simpleName ?: "?"
        }
        return "archive: " + what + ", genres " + (if (_cats.value != null) "yes" else "no") +
            ", memo " + catMemo.size + ", folders " + (if (_folders.value != null) "yes" else "no")
    }

    init { MemStat.register(this) }
}
