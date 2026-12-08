package sk.tvhclient.android

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.ConnectionResult
import sk.tvhclient.shared.model.TvhServer

sealed class TestState {
    data object Idle : TestState()
    data object Running : TestState()
    data class Done(val result: ConnectionResult) : TestState()
}

class ServersViewModel : ViewModel() {

    private val store = Tvh.store

    private val _servers = MutableStateFlow(store.list())
    val servers: StateFlow<List<TvhServer>> = _servers

    private val _activeId = MutableStateFlow(store.activeId)
    val activeId: StateFlow<String?> = _activeId

    private val _testState = MutableStateFlow<TestState>(TestState.Idle)
    val testState: StateFlow<TestState> = _testState

    /**
     * M380: stream profiles loaded from the server for the menu in settings.
     * An empty list = not loaded yet / server unreachable -> the form
     * uses the default list (ChannelPrefs.profileOptions).
     */
    private val _profiles = MutableStateFlow<List<String>>(emptyList())
    val profiles: StateFlow<List<String>> = _profiles

    /** Automatic loading of profiles; errors are ignored (the fallback stays). */
    fun loadProfiles(server: TvhServer) {
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { Tvh.streamProfiles(server) }
            if (list.isNotEmpty()) _profiles.value = list
        }
    }

    fun clearProfiles() { _profiles.value = emptyList() }

    /**
     * M486: DVR profiles (recording configurations) from the server. An empty list =
     * not loaded or the server does not offer them -> the choice is not shown in settings.
     */
    private val _dvrConfigs = MutableStateFlow<List<sk.tvhclient.shared.api.DvrConfig>>(emptyList())
    val dvrConfigs: StateFlow<List<sk.tvhclient.shared.api.DvrConfig>> = _dvrConfigs

    fun loadDvrConfigs(server: TvhServer) {
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { Tvh.dvrConfigs(server) }
            if (list.isNotEmpty()) _dvrConfigs.value = list
        }
    }

    fun clearDvrConfigs() { _dvrConfigs.value = emptyList() }

    fun refresh() {
        _servers.value = store.list()
        _activeId.value = store.activeId
    }

    fun save(server: TvhServer) {
        val old = store.list().firstOrNull { it.id == server.id }
        store.upsert(server)
        // a change of server configuration (e.g. the connection method) -> the old cache and connection are invalid
        sk.tvhclient.shared.htsp.HtspData.reset(server.id)   // M721
        forgetLiveEpg(server.id)   // M720: the live window belongs to the old configuration
        DvrProfileAsk.clear(server.id)   // M738: the DVR profiles may differ after the edit
        DvrController.reset(server.id)   // M817: the rights and the recording lists belong to the old configuration
        // M557: a different connection method = different channel identifiers (HTSP channelId vs HTTP
        // uuid) -> the player's process playlist and the remembered "last watched" are invalid
        if (old != null && old.connectionMode != server.connectionMode) {
            LivePlaylist.reset()
            runCatching {
                val ctx = sk.tvhclient.shared.storage.AppContextHolder.context
                LastPlayback.clear(ctx)
                LastChannel.clear(ctx, server.id)
            }
        }
        refresh()
        TabController.dataReload.value++
        syncTvHomeRefresh()   // M822: the first server -> the background refresh can be scheduled
    }

    /** M822: the background refresh of the TV home row follows the server list (none = cancelled). */
    private fun syncTvHomeRefresh() {
        runCatching { TvHomeRefresh.sync(sk.tvhclient.shared.storage.AppContextHolder.context) }
    }

    fun delete(id: String) {
        val wasActive = store.activeId == id
        sk.tvhclient.shared.htsp.HtspData.reset(id)   // M721
        forgetLiveEpg(id)   // M720
        DvrController.reset(id)   // M817
        store.delete(id)
        // M738 (audit B21): everything kept under the deleted server's id; its shortcuts / TV home row
        runCatching {
            val ctx = sk.tvhclient.shared.storage.AppContextHolder.context
            ServerDataReset.onServerRemoved(ctx, id)
            if (wasActive || store.list().isEmpty()) {
                FavoriteShortcuts.clearAll(ctx)
                LivePlaylist.reset()
                if (RadioCenter.active.value) RadioCenter.stop(ctx)   // the radio of a deleted server stops
            }
        }
        refresh()
        TabController.dataReload.value++
        syncTvHomeRefresh()   // M822: no server left -> nothing to refresh
    }

    fun setActive(id: String) {
        val old = store.activeId
        store.activeId = id
        refresh()
        // a different active server -> reload the data
        TabController.dataReload.value++
        if (old != null && old != id) {
            releaseServerLater(old)   // MXM3
            // MXM4: the player's process cache of now/next belongs to the old server. It was never
            // cleared on a switch: the next player started from it (programmes of the other server
            // under channels with the same HTSP ids) and it only ever grew by the new server's
            // channels. Empty, the player reads the new server's own disk cache (hydrateEpgFromDisk).
            LivePlaylist.clearEpg()
        }
    }

    /**
     * MXM3: the server that was active until now. Its HTSP connection (with the metadata of all its
     * channels and recordings) stayed open for up to six minutes and its last snapshot for good,
     * so after every "Use server" the app carried the previous server along. Released a moment
     * after the switch — the screens cancel their loads of the old server first — and only when
     * nothing uses the connection (a stream, the radio or a recording playing from that server
     * keeps it); asked a few times, after that the idle close takes care of it as before.
     */
    private fun releaseServerLater(oldId: String) {
        viewModelScope.launch {
            repeat(6) {
                kotlinx.coroutines.delay(20_000)
                if (store.activeId == oldId) return@launch   // switched back meanwhile
                val done = runCatching { sk.tvhclient.shared.htsp.HtspData.releaseIfQuiet(oldId) }.getOrDefault(false)
                if (done) return@launch
            }
        }
    }

    /** M720: stops the HTTP comet feed and drops the live EPG window of the server. */
    private fun forgetLiveEpg(id: String) {
        sk.tvhclient.shared.epg.HttpEpgFeed.stop(id)
        // M738 (audit B18): HtspData.reset keeps the connection of a playing stream open — its live
        // window is still the server's own and keeps updating; forgetting it then left the window
        // "never fresh" for the rest of that connection (no now/next, every reader waiting 12 s)
        if (sk.tvhclient.shared.htsp.HtspSessions.peek(id) != null) return
        viewModelScope.launch { sk.tvhclient.shared.epg.LiveEpg.forget(id) }
    }

    fun newId(): String = Tvh.newServerId()


    /**
     * Tests the server EXACTLY as it is configured in the form (the
     * "Test connection" button). Unlike [testAuto] it does not try the fallback between
     * HTSP and HTTP and does not change the mode — the user wants to know whether what
     * they have just entered works. Called by reference as `vm::test`.
     */
    fun test(server: TvhServer) {
        _testState.value = TestState.Running
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { Tvh.testConnection(server) }
            _testState.value = TestState.Done(result)
        }
    }

    // The server with the mode that worked in the last testAuto (HTSP <-> HTTP fallback). This one gets saved.
    var resolvedServer: TvhServer? = null
        private set

    /** Test with connection auto-detection (HTSP 9982 default -> if unreachable, HTTP 9981 as a safety net). */
    fun testAuto(server: TvhServer) {
        _testState.value = TestState.Running
        resolvedServer = null
        viewModelScope.launch {
            val (result, working) = withContext(Dispatchers.IO) { Tvh.testConnectionAuto(server) }
            resolvedServer = working
            _testState.value = TestState.Done(result)
        }
    }

    fun resetTest() {
        _testState.value = TestState.Idle
    }
}
