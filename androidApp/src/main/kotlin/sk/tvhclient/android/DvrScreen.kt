package sk.tvhclient.android

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.dateKey
import sk.tvhclient.shared.formatDateFull
import sk.tvhclient.shared.formatTimeHm
import sk.tvhclient.shared.model.DvrClassifier
import sk.tvhclient.shared.model.DvrEntry
import sk.tvhclient.shared.model.DvrFolder
import sk.tvhclient.shared.model.DvrFolderTree
import sk.tvhclient.shared.model.DvrFolders
import sk.tvhclient.shared.model.ImdbLookup
import androidx.compose.foundation.lazy.grid.items as gridItems

// Navigation in the archive (read-only folders)
private sealed class DvrNav {
    data object Root : DvrNav()
    data object Recent : DvrNav()
    data object All : DvrNav()           // M728 (issue #35): every recording, newest first
    data object Downloads : DvrNav()     // M802 (issue #36): recordings downloaded to the device
    data object RecordingNow : DvrNav()  // M728 (issue #34): recordings still running
    data object Scheduled : DvrNav()   // M696
    data object Timers : DvrNav()      // M696
    data object Channels : DvrNav()
    data object Profiles : DvrNav()                     // M707
    data class Profile(val id: String) : DvrNav()       // M707
    data class Folders(val path: List<String> = emptyList()) : DvrNav()   // MXD1: folder names from the root down
    data class Dates(val channel: String) : DvrNav()
    data class Day(val channel: String, val dateKey: String) : DvrNav()
    data class Category(val catKey: String) : DvrNav()
    data class Subgenre(val catKey: String, val subKey: String) : DvrNav()
    data class Series(val catKey: String, val subKey: String, val seriesTitle: String) : DvrNav()
}

/**
 * M483: a request to delete a recording from the archive.
 *
 * Both the row and the card are rendered by functions called from dozens of places, so pushing
 * a callback all the way down would mean changing every call. The request therefore goes through
 * this small shared state and the dialog is rendered by the screen that has the
 * ViewModel at hand for refreshing the list.
 */
internal object DvrDeleteRequest {
    /** The entry awaiting confirmation; null = the dialog is not shown. */
    var pending by mutableStateOf<DvrEntry?>(null)
    /** Does the user have the right to record/delete? Determined once when the archive is opened. */
    var allowed by mutableStateOf(false)

    fun ask(entry: DvrEntry) { if (allowed) pending = entry }
}

/**
 * M483: confirming and performing the deletion (phone and TV archive alike).
 *
 * Deleting is irreversible — the server deletes the file too — so it always asks. After success
 * the list is loaded again, so that the recording disappears from the TV guide grid as well.
 */
@Composable
internal fun DvrDeleteDialog(vm: DvrViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val srv = Tvh.store.active()
        DvrDeleteRequest.allowed = srv != null && DvrController.access(srv).canRecord
    }
    val entry = DvrDeleteRequest.pending ?: return
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { if (!busy) DvrDeleteRequest.pending = null },
        title = { Text(stringResource(R.string.dvr_del_title)) },
        text = { Text(stringResource(R.string.dvr_del_msg, entry.title)) },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = !busy,
                onClick = {
                    val srv = Tvh.store.active() ?: return@TextButton
                    busy = true
                    scope.launch {
                        val r = DvrController.delete(srv, entry)
                        busy = false
                        DvrDeleteRequest.pending = null
                        android.widget.Toast.makeText(
                            context,
                            if (r.success) context.getString(R.string.dvr_del_done)
                            else ConnLimitText.of(context, r.error) ?: context.getString(   // M692
                                if (r.timeout) R.string.err_timeout else R.string.dvr_del_failed
                            ),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                        if (r.success) vm.refresh(byUser = true)
                    }
                }
            ) {
                Text(stringResource(
                    if (busy) R.string.dvr_del_working else R.string.delete
                ))
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(
                enabled = !busy,
                onClick = { DvrDeleteRequest.pending = null }
            ) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
fun DvrScreen(vm: DvrViewModel = viewModel(), resetSignal: Int = 0) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    // M589: a refresh keeps the old data, so with an unchanged archive nothing was visible —
    // the button turns into a spinner during the load and failure is reported by a message
    val refreshing by vm.refreshing.collectAsState()
    val refreshFailed by vm.refreshFailed.collectAsState()
    var seenRefreshFail by remember { mutableStateOf(refreshFailed) }
    LaunchedEffect(refreshFailed) {
        if (refreshFailed != seenRefreshFail) {
            seenRefreshFail = refreshFailed
            android.widget.Toast.makeText(
                context, context.getString(R.string.load_error), android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }
    var nav by remember { mutableStateOf<DvrNav>(DvrNav.Root) }
    var search by remember { mutableStateOf("") }
    var viewMode by remember { mutableStateOf(DvrViewPref.get(context)) }
    var viewMenu by remember { mutableStateOf(false) }
    // A click on the Archive tab (even an already selected one) returns to the start (root + search cancelled)
    LaunchedEffect(resetSignal) {
        nav = DvrNav.Root
        search = ""
    }
    val subsToken = remember { Any() }   // M907: results of an earlier opening are not taken for current
    // The corpus of titles for sub-genres (loaded once from an asset)
    var corpusReady by remember { mutableStateOf(DvrClassifier.hasCorpus()) }
    LaunchedEffect(Unit) {
        if (!DvrClassifier.hasCorpus()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { loadCorpusFromAssets(context) }
            corpusReady = true
        }
    }

    // After returning from the player, refresh the watch flags (star/position)
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var progressTick by remember { mutableStateOf(0) }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) progressTick++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(Unit) { if (!vm.loadIfNeeded()) vm.refreshIfStale() }   // M906 (issue #77)

    // M792: the archive paged (ArchivePagePref) — see DvrViewModel.loadPage / ensureFull
    val server0 = remember { Tvh.store.active() }
    val pageSize = ArchivePagePref.stateOf(context).value.toIntOrNull() ?: 0
    val serverPaged = pageSize > 0 && server0 != null && server0.connectionMode != "htsp"
    val srvPage by vm.page.collectAsState()
    val srvSearch by vm.search.collectAsState()   // M801
    val dvrCats by vm.cats.collectAsState()   // M831
    val foldersOn = ArchiveFolderPref.stateOf(context).value   // MXD1
    val folderTree by vm.folders.collectAsState()
    var localPage by remember { mutableStateOf(0) }
    LaunchedEffect(serverPaged, pageSize) { if (serverPaged) vm.loadPage(0) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { vm.releaseFull() } }
    // paging was switched off while only a part of the archive is loaded -> load all of it
    val stalePartial = (state as? DvrState.Loaded)?.partial == true && !serverPaged
    LaunchedEffect(stalePartial) { if (stalePartial) vm.load() }
    // back from the player: a recording watched for the first time may not be among the loaded ones
    // (the first resume is the screen opening)
    LaunchedEffect(progressTick) { if (progressTick > 1 && serverPaged && (state as? DvrState.Loaded)?.partial == true) vm.refresh() }

    // IMDb online lookup: load the cache from disk + fill in uncached
    // films/series in the background (Slovak/Czech titles the corpus does not know).
    var imdbTick by remember { mutableStateOf(0) }
    LaunchedEffect(state) {
        val s = state
        if (s !is DvrState.Loaded) return@LaunchedEffect
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            loadImdbCache(context)
        }
        imdbTick++
        // the titles of films/series that need looking up — M740 (audit B12): classified off the main
        // thread (thousands of recordings made the phone stutter)
        // M831: the categories come from the ViewModel (classified once, in the background) — this
        // waits for the ones of this very list; a newer list restarts the effect
        val cats = vm.catsFor(s.entries)
        // M935: titles go to IMDb only when the user has turned the lookup on (off by default)
        if (!ImdbGenresPref.get(context)) return@LaunchedEffect
        val pending = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val p = LinkedHashSet<String>()
            for ((i, e) in s.entries.withIndex()) {
                val cat = cats.catOf.getOrNull(i) ?: continue
                if (cat != DvrClassifier.FILM && cat != DvrClassifier.SERIAL) continue
                val title = e.title
                if (ImdbLookup.isCached(title) || !ImdbLookup.worthSearching(title)) continue
                p.add(title)
            }
            p
        }
        var done = 0
        for (title in pending) {
            if (ImdbLookup.fetch(title)) {
                done++
                // M740 (audit B12): saved every 20, but the list is redrawn only at the end — every
                // redraw rebuilt the whole Archive (key below): the list jumped to the top every ~22 s
                if (done % 20 == 0) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { saveImdbCache(context) }
                }
                kotlinx.coroutines.delay(1100)  // IMDb rate-limit
            }
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { saveImdbCache(context) }
        imdbTick++
    }

    // Back: if we are searching, cancel the search; otherwise, if we are not at the root, go up
    BackHandler(enabled = nav != DvrNav.Root || search.isNotBlank()) {
        if (search.isNotBlank()) {
            search = ""
        } else {
            nav = when (val n = nav) {
                is DvrNav.Day -> DvrNav.Dates(n.channel)
                is DvrNav.Dates -> DvrNav.Channels
                is DvrNav.Channels -> DvrNav.Root
                is DvrNav.Profile -> DvrNav.Profiles   // M707
                is DvrNav.Profiles -> DvrNav.Root
                is DvrNav.Folders -> if (n.path.isEmpty()) DvrNav.Root else DvrNav.Folders(n.path.dropLast(1))   // MXD1
                is DvrNav.Recent -> DvrNav.Root
                is DvrNav.All, is DvrNav.RecordingNow, is DvrNav.Downloads -> DvrNav.Root   // M728, M802
                is DvrNav.Scheduled, is DvrNav.Timers -> DvrNav.Root   // M696
                is DvrNav.Series -> DvrNav.Subgenre(n.catKey, n.subKey)
                is DvrNav.Subgenre -> DvrNav.Category(n.catKey)
                is DvrNav.Category -> DvrNav.Root
                else -> DvrNav.Root
            }
        }
    }

    DvrDeleteDialog(vm)   // M483: deleting a recording (long press on an item)

    Column(Modifier.fillMaxSize()) {
        // Searching recordings (across all of them, by title) — the keyboard only after OK
        val searchFocus = remember { FocusRequester() }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // MXB4: the archive's own field — the keyboard closed (BACK) or another view opened ends
            // the editing and clears the focus, so the keyboard comes back only after a tap on the field
            ArcSearchField(
                query = search,
                placeholder = stringResource(R.string.dvr_search),
                onQueryChange = { search = it },
                focusRequester = searchFocus,
                modifier = Modifier.weight(1f),
                tv = false,
                closeSignal = Pair(nav, resetSignal)
            )
            // M836: clears the query (the same as Back while searching); only while there is one
            if (search.isNotBlank()) {
                androidx.compose.material3.IconButton(onClick = { search = "" }) {
                    androidx.compose.material3.Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel),
                        tint = MaterialTheme.colorScheme.onSurface)
                }
            }
            androidx.compose.material3.IconButton(
                onClick = { vm.refresh(byUser = true) },
                enabled = !refreshing   // M589
            ) {
                if (refreshing) {
                    androidx.compose.material3.CircularProgressIndicator(
                        modifier = Modifier.size(22.dp), strokeWidth = 2.dp
                    )
                } else {
                    androidx.compose.material3.Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.retry),
                        tint = MaterialTheme.colorScheme.onSurface)
                }
            }
            Box {
                androidx.compose.material3.IconButton(onClick = { viewMenu = true }) {
                    androidx.compose.material3.Icon(
                        when (viewMode) {
                            ChannelViewMode.LIST -> Icons.AutoMirrored.Filled.ViewList
                            ChannelViewMode.GRID -> Icons.Default.GridView
                            ChannelViewMode.TILES -> Icons.Default.ViewModule
                        },
                        contentDescription = stringResource(R.string.view_mode),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
                androidx.compose.material3.DropdownMenu(expanded = viewMenu, onDismissRequest = { viewMenu = false }) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.view_list)) },
                        leadingIcon = { androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.ViewList, null) },
                        onClick = { viewMode = ChannelViewMode.LIST; DvrViewPref.set(context, viewMode); viewMenu = false }
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.view_grid)) },
                        leadingIcon = { androidx.compose.material3.Icon(Icons.Default.GridView, null) },
                        onClick = { viewMode = ChannelViewMode.GRID; DvrViewPref.set(context, viewMode); viewMenu = false }
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.view_tiles)) },
                        leadingIcon = { androidx.compose.material3.Icon(Icons.Default.ViewModule, null) },
                        onClick = { viewMode = ChannelViewMode.TILES; DvrViewPref.set(context, viewMode); viewMenu = false }
                    )
                }
            }
        }
        val contentFocus = remember { FocusRequester() }
        // After a load / level change, put focus on the content (the first folder), so that
        // entering the archive does not select the search and pop up the keyboard.
        LaunchedEffect(state is DvrState.Loaded, nav) {
            if (state is DvrState.Loaded && search.isBlank()) {
                runCatching { contentFocus.requestFocus() }
            }
        }
        Box(
            Modifier.weight(1f).fillMaxWidth()
                .focusRequester(contentFocus)
                .focusGroup()
        ) {
            when (val s = state) {
                is DvrState.Loading -> LoadingStatus()
                is DvrState.NoServer -> NoServerStatus()
                is DvrState.Error -> {
                    // M802 (issue #36): the server cannot be reached — the downloaded recordings still play
                    val offline = if (DownloadPref.enabledState(context).value)
                        DownloadStore.forServer(server0?.id).filter { it.state == DownloadStore.DONE } else emptyList()
                    if (offline.isNotEmpty()) {
                        RecordingList(offline.map { it.toEntry() }, context, progressTick,
                            header = stringResource(R.string.dl_downloads), viewMode = ChannelViewMode.LIST)
                    } else ErrorStatus(   // M491: empty message -> translation
                        (ConnLimitText.of(LocalContext.current, s.message) ?: s.message)   // M692
                            .ifBlank { stringResource(R.string.load_error) },
                        onRetry = { vm.load() })
                }
                is DvrState.Loaded -> {
                    // M792: with server paging only a part of the archive is loaded; the search and
                    // every folder except these need all of it
                    // M801: the search itself is answered by the server
                    val srvSearchMode = s.partial && serverPaged && search.isNotBlank()
                    val needFull = s.partial && serverPaged && !srvSearchMode && !(nav is DvrNav.Root || nav is DvrNav.All || nav is DvrNav.Downloads ||
                        nav is DvrNav.Recent || nav is DvrNav.RecordingNow || nav is DvrNav.Scheduled || nav is DvrNav.Timers)
                    LaunchedEffect(needFull) { if (needFull) vm.ensureFull() }
                    // MXD1: "By folder" — the tree is built by the ViewModel in the background from the whole
                    // archive; with server paging opening the view loads it, like a genre (needFull above)
                    LaunchedEffect(foldersOn, s.entries, s.partial) { if (foldersOn && !s.partial) vm.ensureFolders() }
                    if (stalePartial) {
                        LoadingStatus()
                    } else if (needFull) {
                        WholeArchiveLoading(refreshing, Modifier.fillMaxSize())
                    } else if (srvSearchMode) {   // M801
                        LaunchedEffect(search) { vm.searchServer(search) }
                        val found = srvSearch?.takeIf { it.key == search.trim() }
                        if (found == null) LoadingStatus()
                        else if (found.entries.isEmpty()) EmptyStatus(stringResource(R.string.dvr_search_empty))
                        else RecordingList(found.entries, context, progressTick,
                            header = stringResource(R.string.dvr_search_results) + " (${found.total})",
                            viewMode = viewMode, showDate = true)   // M836
                    } else if (search.isNotBlank()) {
                        val q = normalizeSearch(search)
                        val results = remember(search, s.entries) {
                            s.entries.filter { normalizeSearch(it.title).contains(q) }
                                .sortedByDescending { it.start }
                        }
                        if (results.isEmpty()) {
                            EmptyStatus(stringResource(R.string.dvr_search_empty))
                        } else {
                            RecordingList(results, context, progressTick,
                                header = stringResource(R.string.dvr_search_results) + " (${results.size})",
                                viewMode = viewMode, showDate = true)   // M836
                        }
                    } else if (s.entries.isEmpty() && s.recording.isEmpty() && (!s.partial || srvPage?.total == 0)) {
                        EmptyStatus(stringResource(R.string.dvr_empty))
                    } else {
                        // M792: the page of "All recordings" — from the server, or cut from the loaded list
                        val pager: ArchivePager? = if (pageSize <= 0) null else if (serverPaged) {
                            val pg = srvPage
                            ArchivePager(pg?.index ?: 0, pg?.pages ?: 1, pg?.total ?: 0, pg?.entries, onGo = { vm.loadPage(it) })
                        } else {
                            val sorted = remember(s.entries) { s.entries.sortedByDescending { it.start } }
                            val pages = ((sorted.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                            val idx = localPage.coerceIn(0, pages - 1)
                            ArchivePager(idx, pages, sorted.size, sorted.drop(idx * pageSize).take(pageSize), onGo = { localPage = it })
                        }
                        // M831: the genre categories are classified by the ViewModel in the background;
                        // null = not ready yet (the previous ones are kept over a refresh)
                        val byCat = dvrCats?.takeIf { it.partial == s.partial }?.byCat
                        androidx.compose.runtime.key(corpusReady, imdbTick) {
                            // M907 (issue #80): the sub-genres depend on the title corpus and the IMDb data
                            DvrContent(Triple(subsToken, corpusReady, imdbTick), s.entries, s.channelOrder, s.channelPicons, nav, context, progressTick, viewMode = viewMode, onNav = { nav = it },
                                recording = s.recording,   // M728
                                partial = s.partial && serverPaged, pager = pager, byCatOrNull = byCat,
                                // MXD1: offered unless the loaded recordings prove the server sends no file paths
                                foldersOffered = foldersOn && !ArchiveFolderPref.noPaths(server0?.id),
                                folderTree = folderTree?.takeIf { !s.partial })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DvrContent(
    subsKey: Any,   // M907
    entries: List<DvrEntry>,
    channelOrder: Map<String, Int>,
    channelPicons: Map<String, String?>,
    nav: DvrNav,
    context: Context,
    progressTick: Int,
    viewMode: ChannelViewMode = ChannelViewMode.LIST,
    onNav: (DvrNav) -> Unit,
    /** M728 (issue #34): recordings still running (played from the start while they record). */
    recording: List<DvrEntry> = emptyList(),
    /** M792: [entries] are only a part of the archive (server paging) — no counts, every genre offered. */
    partial: Boolean = false,
    /** M792: the page of "All recordings" (null = no paging). */
    pager: ArchivePager? = null,
    /** M831: category -> its recordings (DvrViewModel.cats); null = still being classified. */
    byCatOrNull: Map<String, List<DvrEntry>>? = null,
    /** MXD1: the "By folder" view is offered (the setting is on, the server is not known to send no paths). */
    foldersOffered: Boolean = false,
    /** MXD1: the archive by server folders; null = not built yet. */
    folderTree: DvrFolderTree? = null
) {
    val server = remember { Tvh.store.active() }
    val timersOn = TimersPref.stateOf(context).value   // M696
    // M728: one running recording is played straight away, several open their list
    val openRecordingNow: () -> Unit = {
        if (recording.size == 1) playDvrFile(context, recording.first()) else onNav(DvrNav.RecordingNow)
    }
    val recNowSub: String = recording.singleOrNull()?.let { r ->
        listOf(r.title, r.channelName).filter { it.isNotBlank() }.joinToString(" · ")
    } ?: "${recording.size}"
    val profilesOn = ArchiveProfilePref.stateOf(context).value   // M707
    val profileNames = rememberProfileNames(server, profilesOn)
    val piconLoader = remember(server?.id) { PiconImageLoader.get(context, server) }
    // Classification is expensive (stripping diacritics + regexes over title/subtitle/description/channel).
    // M831: it is done by the ViewModel off the main thread and memoised by recording
    // (DvrViewModel.cats) — here it used to run during composition, once per recording and load.
    // M802 (issue #36): the recordings downloaded to this device (of the active server)
    val dlItems = if (DownloadPref.enabledState(context).value) DownloadStore.forServer(server?.id) else emptyList()
    val byCatAll: Map<String, List<DvrEntry>> = byCatOrNull ?: emptyMap()
    // M831: uuid -> recording, one map per loaded list (it was rebuilt on every return from the
    // player), built only when a watched position is looked up
    val byUuid = remember(entries) { lazy(LazyThreadSafetyMode.NONE) { entries.associateBy { it.uuid } } }
    val recNow = rememberRecNow(recording)   // MXR1: the running recordings for the rows and cards
    // M831: a genre folder opened before the categories are ready waits for them
    if (byCatOrNull == null && (nav is DvrNav.Category || nav is DvrNav.Subgenre || nav is DvrNav.Series)) {
        LoadingStatus()
        return
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalRecNow provides recNow) {
    when (nav) {
        is DvrNav.Root -> {
            // Folders: Recently watched + By channel + categories
            val byCat = byCatAll
            val recentCount = remember(progressTick, entries) {
                if (server == null) 0 else {
                    WatchProgress.migrateLegacy(context, server.id, entries)   // M715
                    WatchProgress.recent(context, server.id).count { byUuid.value.containsKey(it.first) }
                }
            }
            val cats = if (partial) DvrClassifier.order else DvrClassifier.order.filter { byCat.containsKey(it) }
            val allCount = if (partial) (pager?.total ?: 0) else entries.size
            val chCount = entries.map { it.channelName }.distinct().size
            val profCount = remember(entries) { entries.map { it.configId }.distinct().size }   // M707
            // MXD1: the number of top-level folders, once the tree is there (never with a part of the archive)
            val folderSub: String = if (folderTree != null) "${folderTree.root.folders.size}" else ""
            if (viewMode == ChannelViewMode.LIST) {
                LazyColumn(Modifier.fillMaxSize()) {
                    item("hdr") { Header(stringResource(R.string.dvr_archive)) }
                    if (recording.isNotEmpty()) {   // M728 (issue #34)
                        item("rec_now") {
                            FolderRow("\uD83D\uDD34  " + stringResource(R.string.dvr_recording_now), sub = recNowSub, iconKey = "recording", onClick = openRecordingNow)
                        }
                    }
                    if (dlItems.isNotEmpty()) {   // M802
                        item("downloads") {
                            FolderRow("\u2B07  " + stringResource(R.string.dl_downloads),
                                sub = "${dlItems.size} \u00B7 ${DownloadStore.fmtSize(DownloadStore.totalBytes(dlItems))}", iconKey = "all") { onNav(DvrNav.Downloads) }
                        }
                    }
                    if (allCount > 0) {   // M728 (issue #35)
                        item("all") {
                            FolderRow("\u2630  " + stringResource(R.string.dvr_all_recordings), sub = "$allCount", iconKey = "all") { onNav(DvrNav.All) }
                        }
                    }
                    if (recentCount > 0) {
                        item("recent") {
                            FolderRow("\u25B6  " + stringResource(R.string.dvr_recent), sub = "$recentCount", iconKey = "recent") { onNav(DvrNav.Recent) }
                        }
                    }
                    item("by_channel") {
                        FolderRow(
                            "\uD83D\uDCFA  " + stringResource(R.string.dvr_by_channel),
                            sub = if (partial) "" else "$chCount " + stringResource(R.string.dvr_channels_count),
                            iconKey = "channels"
                        ) { onNav(DvrNav.Channels) }
                    }
                    if (foldersOffered) {   // MXD1
                        item("by_folder") {
                            FolderRow("\uD83D\uDCC1  " + stringResource(R.string.dvr_by_folder), sub = folderSub, iconKey = "folders") { onNav(DvrNav.Folders()) }
                        }
                    }
                    if (profilesOn) {   // M707
                        item("by_profile") {
                            FolderRow("\uD83D\uDDC2  " + stringResource(R.string.dvr_by_profile), sub = if (partial) "" else "$profCount", iconKey = "profiles") { onNav(DvrNav.Profiles) }
                        }
                    }
                    item("cat_hdr") { Header(stringResource(R.string.dvr_by_genre)) }
                    items(cats, key = { it }) { cat ->
                        FolderRow("\uD83D\uDCC1  " + catLabel(cat), sub = if (partial) "" else "${byCat[cat]?.size ?: 0}", iconKey = cat) {
                            onNav(DvrNav.Category(cat))
                        }
                    }
                    if (timersOn) {   // M696
                        item("plan_hdr") { Header(stringResource(R.string.dvr_planning)) }
                        item("scheduled") {
                            FolderRow("\uD83D\uDCC5  " + stringResource(R.string.dvr_scheduled), sub = "", iconKey = "scheduled") { onNav(DvrNav.Scheduled) }
                        }
                        item("timers") {
                            FolderRow("\u23F0  " + stringResource(R.string.dvr_timers), sub = "", iconKey = "timers") { onNav(DvrNav.Timers) }
                        }
                    }
                }
            } else {
                val cols = if (viewMode == ChannelViewMode.GRID) 2 else 3
                LazyVerticalGrid(columns = GridCells.Fixed(cols), modifier = Modifier.fillMaxSize()) {
                    item(key = "hdr", span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.dvr_archive)) }
                    if (recording.isNotEmpty()) {   // M728 (issue #34)
                        item(key = "rec_now", span = { GridItemSpan(maxLineSpan) }) {
                            FolderRow("\uD83D\uDD34  " + stringResource(R.string.dvr_recording_now), sub = recNowSub, iconKey = "recording", onClick = openRecordingNow)
                        }
                    }
                    if (dlItems.isNotEmpty()) {   // M802
                        item(key = "downloads", span = { GridItemSpan(maxLineSpan) }) {
                            FolderRow("\u2B07  " + stringResource(R.string.dl_downloads),
                                sub = "${dlItems.size} \u00B7 ${DownloadStore.fmtSize(DownloadStore.totalBytes(dlItems))}", iconKey = "all") { onNav(DvrNav.Downloads) }
                        }
                    }
                    if (allCount > 0) {   // M728 (issue #35)
                        item(key = "all", span = { GridItemSpan(maxLineSpan) }) {
                            FolderRow("\u2630  " + stringResource(R.string.dvr_all_recordings), sub = "$allCount", iconKey = "all") { onNav(DvrNav.All) }
                        }
                    }
                    if (recentCount > 0) {
                        item(key = "recent", span = { GridItemSpan(maxLineSpan) }) {
                            FolderRow("\u25B6  " + stringResource(R.string.dvr_recent), sub = "$recentCount", iconKey = "recent") { onNav(DvrNav.Recent) }
                        }
                    }
                    item(key = "by_channel", span = { GridItemSpan(maxLineSpan) }) {
                        FolderRow(
                            "\uD83D\uDCFA  " + stringResource(R.string.dvr_by_channel),
                            sub = if (partial) "" else "$chCount " + stringResource(R.string.dvr_channels_count),
                            iconKey = "channels"
                        ) { onNav(DvrNav.Channels) }
                    }
                    if (foldersOffered) {   // MXD1
                        item(key = "by_folder", span = { GridItemSpan(maxLineSpan) }) {
                            FolderRow("\uD83D\uDCC1  " + stringResource(R.string.dvr_by_folder), sub = folderSub, iconKey = "folders") { onNav(DvrNav.Folders()) }
                        }
                    }
                    if (profilesOn) {   // M707
                        item(key = "by_profile", span = { GridItemSpan(maxLineSpan) }) {
                            FolderRow("\uD83D\uDDC2  " + stringResource(R.string.dvr_by_profile), sub = if (partial) "" else "$profCount", iconKey = "profiles") { onNav(DvrNav.Profiles) }
                        }
                    }
                    item(key = "cat_hdr", span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.dvr_by_genre)) }
                    gridItems(cats, key = { it }) { cat ->
                        FolderCard(catLabel(cat), sub = if (partial) "" else "${byCat[cat]?.size ?: 0}", onClick = { onNav(DvrNav.Category(cat)) })
                    }
                    if (timersOn) {   // M696
                        item(key = "plan_hdr", span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.dvr_planning)) }
                        item(key = "scheduled", span = { GridItemSpan(maxLineSpan) }) {
                            FolderRow("\uD83D\uDCC5  " + stringResource(R.string.dvr_scheduled), sub = "", iconKey = "scheduled") { onNav(DvrNav.Scheduled) }
                        }
                        item(key = "timers", span = { GridItemSpan(maxLineSpan) }) {
                            FolderRow("\u23F0  " + stringResource(R.string.dvr_timers), sub = "", iconKey = "timers") { onNav(DvrNav.Timers) }
                        }
                    }
                }
            }
        }

        is DvrNav.Scheduled -> if (server != null) ScheduledSection(server, header = true)   // M696
        // M728 (issue #35): one flat list, newest first, a header per day
        is DvrNav.All -> if (pager != null) {
            // M792: one page at a time, the bar with the pages pinned below the list
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val list = pager.list
                    if (list == null) LoadingStatus()
                    else androidx.compose.runtime.key(pager.index) {
                        RecordingList(list, context, progressTick, header = stringResource(R.string.dvr_all_recordings),
                            viewMode = viewMode, dayHeaders = true)
                    }
                }
                if (pager.pages > 1) PhonePagerBar(pager)
            }
        } else {
            val sorted = remember(entries) { entries.sortedByDescending { it.start } }
            RecordingList(sorted, context, progressTick, header = stringResource(R.string.dvr_all_recordings),
                viewMode = viewMode, dayHeaders = true)
        }
        // M728 (issue #34): the running recordings, played from the start while they record
        is DvrNav.RecordingNow -> {
            val sorted = remember(recording) { recording.sortedBy { it.start } }
            RecordingList(sorted, context, progressTick, header = stringResource(R.string.dvr_recording_now),
                viewMode = viewMode, onPlay = { playDvrFile(context, it) })
        }
        // M802 (issue #36): the downloads — the button at the end of a row shows the state and opens the options
        is DvrNav.Downloads -> {
            // M807: the last download was deleted -> back to the root instead of an empty list
            if (dlItems.isEmpty()) LaunchedEffect(Unit) { onNav(DvrNav.Root) }
            RecordingList(dlItems.map { it.toEntry() }, context, progressTick,
                header = stringResource(R.string.dl_downloads), viewMode = ChannelViewMode.LIST)
        }
        is DvrNav.Timers -> if (server != null) TimersSection(server, header = true)         // M696

        is DvrNav.Recent -> {
            val list = remember(progressTick, entries) {
                if (server == null) emptyList() else {
                    WatchProgress.migrateLegacy(context, server.id, entries)   // M715
                    WatchProgress.recent(context, server.id).mapNotNull { byUuid.value[it.first] }
                }
            }
            RecordingList(list, context, progressTick, header = stringResource(R.string.dvr_recent), viewMode = viewMode)
        }

        is DvrNav.Channels -> {
            // Channels that have recordings, sorted by channel number (as in the list),
            // channels without a number at the end, alphabetically.
            val byChannel = remember(entries) { entries.groupBy { it.channelName.ifBlank { "—" } } }
            val channels = remember(byChannel, channelOrder) {
                byChannel.keys.sortedWith(
                    compareBy({ channelOrder[it] ?: Int.MAX_VALUE }, { it.lowercase() })
                )
            }
            if (viewMode == ChannelViewMode.LIST) {
                LazyColumn(Modifier.fillMaxSize()) {
                    item("hdr") { Header(stringResource(R.string.dvr_by_channel)) }
                    items(channels, key = { it }) { ch ->
                        val cnt = byChannel[ch]?.size ?: 0
                        ChannelFolderRow(ch, channelPicons[ch], piconLoader, context, sub = "$cnt") {
                            onNav(DvrNav.Dates(ch))
                        }
                    }
                }
            } else {
                val cols = if (viewMode == ChannelViewMode.GRID) 2 else 3
                LazyVerticalGrid(columns = GridCells.Fixed(cols), modifier = Modifier.fillMaxSize()) {
                    item(key = "hdr", span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.dvr_by_channel)) }
                    gridItems(channels, key = { it }) { ch ->
                        val cnt = byChannel[ch]?.size ?: 0
                        val picon = channelPicons[ch]
                        FolderCard(ch, sub = "$cnt", onClick = { onNav(DvrNav.Dates(ch)) }, leading = {
                            if (picon != null) {
                                Box(
                                    Modifier.fillMaxSize()
                                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                                        .background(piconBackground()),
                                    contentAlignment = Alignment.Center
                                ) {
                                    coil.compose.AsyncImage(
                                        model = coil.request.ImageRequest.Builder(context).data(picon).build(),
                                        contentDescription = ch,
                                        imageLoader = piconLoader,
                                        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize().padding(8.dp)
                                    )
                                }
                            } else {
                                Text(ch.take(2).uppercase(), style = MaterialTheme.typography.titleMedium)
                            }
                        })
                    }
                }
            }
        }

        is DvrNav.Profiles -> {   // M707
            val groups = remember(entries) { groupByProfile(entries) }
            if (viewMode == ChannelViewMode.LIST) {
                LazyColumn(Modifier.fillMaxSize()) {
                    item("hdr") { Header(stringResource(R.string.dvr_by_profile)) }
                    items(groups, key = { "p_" + it.first }) { (id, list) ->
                        FolderRow("\uD83D\uDDC2  " + profileLabel(id, profileNames), sub = "${list.size}", iconKey = "profiles") {
                            onNav(DvrNav.Profile(id))
                        }
                    }
                }
            } else {
                val cols = if (viewMode == ChannelViewMode.GRID) 2 else 3
                LazyVerticalGrid(columns = GridCells.Fixed(cols), modifier = Modifier.fillMaxSize()) {
                    item(key = "hdr", span = { GridItemSpan(maxLineSpan) }) { Header(stringResource(R.string.dvr_by_profile)) }
                    gridItems(groups, key = { "p_" + it.first }) { (id, list) ->
                        FolderCard(profileLabel(id, profileNames), sub = "${list.size}", onClick = { onNav(DvrNav.Profile(id)) })
                    }
                }
            }
        }

        is DvrNav.Profile -> {   // M707
            val list = remember(entries, nav.id) {
                entries.filter { it.configId == nav.id }.sortedByDescending { it.start }
            }
            RecordingList(list, context, progressTick, header = profileLabel(nav.id, profileNames), viewMode = viewMode)
        }

        is DvrNav.Folders -> {   // MXD1
            val tree = folderTree
            val openPath = nav.path
            if (!foldersOffered) {
                // the whole archive turned out to have no file paths -> back to the root
                LaunchedEffect(Unit) { onNav(DvrNav.Root) }
            } else if (tree == null) {
                LoadingStatus()   // the tree is being built
            } else {
                val trail = remember(tree, openPath) { DvrFolders.trail(tree.root, openPath) }
                val names = trail.map { it.name }
                val title = (listOf(stringResource(R.string.dvr_by_folder)) + names).joinToString("  \u203A  ")
                // MXE1: where every level was left, so that going up returns to the same place; a level
                // opened downward starts at the top (one list state used to serve every level)
                val scroll = remember { HashMap<List<String>, Pair<Int, Int>>() }
                val at = scroll[names]
                androidx.compose.runtime.key(names) {
                    FolderLevel(trail.lastOrNull() ?: tree.root, title, context, progressTick, viewMode,
                        root = names.isEmpty(), startIndex = at?.first ?: 0, startOffset = at?.second ?: 0,
                        onLeave = { index, offset -> scroll[names] = Pair(index, offset) },
                        onOpen = { name -> scroll.remove(names + name); onNav(DvrNav.Folders(names + name)) })
                }
            }
        }

        is DvrNav.Dates -> {
            val byDate = remember(entries, nav.channel) {
                entries.filter { it.channelName.ifBlank { "—" } == nav.channel }
                    .groupBy { dateKey(it.start) }
            }
            val dates = remember(byDate) { byDate.keys.sortedDescending() }
            if (viewMode == ChannelViewMode.LIST) {
                LazyColumn(Modifier.fillMaxSize()) {
                    item("hdr") { Header(nav.channel) }
                    items(dates, key = { it }) { dk ->
                        val list = byDate[dk] ?: emptyList()
                        val label = list.firstOrNull()?.let { formatDateFull(it.start) } ?: dk
                        FolderRow("\uD83D\uDCC5  $label", sub = "${list.size}", iconKey = "dates") {
                            onNav(DvrNav.Day(nav.channel, dk))
                        }
                    }
                }
            } else {
                val cols = if (viewMode == ChannelViewMode.GRID) 2 else 3
                LazyVerticalGrid(columns = GridCells.Fixed(cols), modifier = Modifier.fillMaxSize()) {
                    item(key = "hdr", span = { GridItemSpan(maxLineSpan) }) { Header(nav.channel) }
                    gridItems(dates, key = { it }) { dk ->
                        val list = byDate[dk] ?: emptyList()
                        val label = list.firstOrNull()?.let { formatDateFull(it.start) } ?: dk
                        FolderCard(label, sub = "${list.size}", onClick = { onNav(DvrNav.Day(nav.channel, dk)) })
                    }
                }
            }
        }

        is DvrNav.Day -> {
            val list = remember(entries, nav.channel, nav.dateKey) {
                entries
                    .filter { it.channelName.ifBlank { "—" } == nav.channel && dateKey(it.start) == nav.dateKey }
                    .sortedByDescending { it.start }
            }
            RecordingList(list, context, progressTick, header = nav.channel, viewMode = viewMode)
        }

        is DvrNav.Category -> {
            val inCat = byCatAll[nav.catKey].orEmpty()
            if (DvrClassifier.hasSubgenres(nav.catKey)) {
                // Sub-genre folders that have entries (series consensus) - memoised
                // M907 (issue #80): in the background; null = the first time, not ready yet
                val bySub = rememberDvrSubs(inCat, nav.catKey, subsKey)?.bySub
                val order = DvrClassifier.subOrderFor(nav.catKey)
                if (bySub == null) DvrSubsLoading()
                else if (viewMode == ChannelViewMode.LIST) {
                    LazyColumn(Modifier.fillMaxSize()) {
                        item("hdr") { Header(catLabel(nav.catKey)) }
                        items(order.filter { bySub.containsKey(it) }, key = { it }) { sub ->
                            FolderRow("\uD83D\uDCC1  " + subLabel(sub), sub = "${bySub[sub]?.size ?: 0}", iconKey = nav.catKey + "|" + sub) {
                                onNav(DvrNav.Subgenre(nav.catKey, sub))
                            }
                        }
                    }
                } else {
                    val cols = if (viewMode == ChannelViewMode.GRID) 2 else 3
                    LazyVerticalGrid(columns = GridCells.Fixed(cols), modifier = Modifier.fillMaxSize()) {
                        item(key = "hdr", span = { GridItemSpan(maxLineSpan) }) { Header(catLabel(nav.catKey)) }
                        gridItems(order.filter { bySub.containsKey(it) }, key = { it }) { sub ->
                            FolderCard(subLabel(sub), sub = "${bySub[sub]?.size ?: 0}", onClick = { onNav(DvrNav.Subgenre(nav.catKey, sub)) })
                        }
                    }
                }
            } else {
                RecordingList(inCat.sortedByDescending { it.start }, context, progressTick, header = catLabel(nav.catKey), viewMode = viewMode)
            }
        }

        is DvrNav.Subgenre -> {
            val catEntries = byCatAll[nav.catKey].orEmpty()
            val subs = rememberDvrSubs(catEntries, nav.catKey, subsKey)   // M907 (issue #80)
            val inSub = subs?.bySub?.get(nav.subKey).orEmpty()
            if (subs == null) DvrSubsLoading()
            else if (DvrClassifier.isSeriesLike(nav.catKey)) {
                // Group episodes under a series (canonical title). Always a folder,
                // even if the series has only one episode (for consistency).
                val bySeries = subs.seriesOf[nav.subKey].orEmpty()
                val titles = remember(bySeries) { bySeries.keys.sortedBy { it.lowercase() } }
                if (viewMode == ChannelViewMode.LIST) {
                    LazyColumn(Modifier.fillMaxSize()) {
                        item("hdr") { Header(subLabel(nav.subKey)) }
                        items(titles, key = { it }) { t ->
                            val grp = bySeries[t] ?: emptyList()
                            FolderRow("\uD83D\uDCFA  $t", sub = "${grp.size}", iconKey = "series") {
                                onNav(DvrNav.Series(nav.catKey, nav.subKey, t))
                            }
                        }
                    }
                } else {
                    val cols = if (viewMode == ChannelViewMode.GRID) 2 else 3
                    LazyVerticalGrid(columns = GridCells.Fixed(cols), modifier = Modifier.fillMaxSize()) {
                        item(key = "hdr", span = { GridItemSpan(maxLineSpan) }) { Header(subLabel(nav.subKey)) }
                        gridItems(titles, key = { it }) { t ->
                            val grp = bySeries[t] ?: emptyList()
                            FolderCard(t, sub = "${grp.size}", onClick = { onNav(DvrNav.Series(nav.catKey, nav.subKey, t)) })
                        }
                    }
                }
            } else {
                RecordingList(inSub.sortedByDescending { it.start }, context, progressTick, header = subLabel(nav.subKey), viewMode = viewMode)
            }
        }

        is DvrNav.Series -> {
            val catEntries = byCatAll[nav.catKey].orEmpty()
            val subs = rememberDvrSubs(catEntries, nav.catKey, subsKey)   // M907 (issue #80)
            val eps = remember(subs, nav.subKey, nav.seriesTitle) {
                subs?.seriesOf?.get(nav.subKey)?.get(nav.seriesTitle).orEmpty().sortedByDescending { it.start }
            }
            if (subs == null) DvrSubsLoading()
            else RecordingList(eps, context, progressTick, header = nav.seriesTitle, viewMode = viewMode, showDate = true)   // M836
        }
    }
    Unit
    }   // MXR1: CompositionLocalProvider
}

/** M907: the sub-genres of a genre are being worked out (the first opening of a large genre). */
@Composable
private fun DvrSubsLoading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        androidx.compose.material3.CircularProgressIndicator()
    }
}

@Composable
private fun RecordingList(
    list: List<DvrEntry>,
    context: Context,
    progressTick: Int,
    header: String,
    viewMode: ChannelViewMode = ChannelViewMode.LIST,
    /** M728: a header for every day (the list must be sorted by start). */
    dayHeaders: Boolean = false,
    /** M728: what a tap does (a running recording plays from the start, playDvrFile). */
    onPlay: ((DvrEntry) -> Unit)? = null,
    /** M836: the row shows the date too (lists that mix days and have no day headers: a series, the search). */
    showDate: Boolean = false
) {
    // M728: the list split into days (the key of a day = yyyyMMdd), only when asked for
    val days: List<Pair<String, List<DvrEntry>>> = remember(list, dayHeaders) {
        if (!dayHeaders) listOf("" to list) else {
            val keyFmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.ROOT)
            list.groupBy { keyFmt.format(java.util.Date(it.start * 1000)) }.toList()
        }
    }
    val dayFmt = remember { java.text.SimpleDateFormat("EEEE d. MMMM yyyy", java.util.Locale.getDefault()) }
    fun dayLabel(day: List<DvrEntry>): String =
        day.firstOrNull()?.let { dayFmt.format(java.util.Date(it.start * 1000)).replaceFirstChar { c -> c.uppercase() } } ?: ""
    when (viewMode) {
        ChannelViewMode.LIST -> LazyColumn(Modifier.fillMaxSize()) {
            item("hdr") { Header(header) }
            for ((key, day) in days) {
                if (dayHeaders) item("day_$key") { DayHeader(dayLabel(day)) }
                items(day.size, key = { i -> recKey(day[i], i) }) { i ->   // M831
                    val entry = day[i]
                    RecordingRow(entry, context, progressTick, onPlay, showDate)
                }
            }
        }
        ChannelViewMode.GRID, ChannelViewMode.TILES -> {
            val cols = if (viewMode == ChannelViewMode.GRID) 2 else 3
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                modifier = Modifier.fillMaxSize()
            ) {
                item(key = "hdr", span = { GridItemSpan(maxLineSpan) }) { Header(header) }
                for ((key, day) in days) {
                    if (dayHeaders) item(key = "day_$key", span = { GridItemSpan(maxLineSpan) }) { DayHeader(dayLabel(day)) }
                    items(day.size, key = { i -> recKey(day[i], i) }) { i ->   // M831
                        val entry = day[i]
                        RecordingCard(entry, context, progressTick, onPlay)
                    }
                }
            }
        }
    }
}

/**
 * MXD1: one level of "By folder" on a phone — the path on top, the sub-folders, then the recordings
 * stored right in the folder as the usual rows (cards in the grid views).
 * MXE1: the level opens at [startIndex] / [startOffset] and reports through [onLeave] where it was
 * left (first visible item, its scroll offset).
 */
@Composable
private fun FolderLevel(folder: DvrFolder, path: String, context: Context, progressTick: Int,
                        viewMode: ChannelViewMode, root: Boolean, startIndex: Int, startOffset: Int,
                        onLeave: (Int, Int) -> Unit, onOpen: (String) -> Unit) {
    val dirs = folder.folders
    val list = folder.entries
    val modern = isModernUi()
    if (viewMode == ChannelViewMode.LIST) {
        val listState = androidx.compose.foundation.lazy.rememberLazyListState(startIndex, startOffset)
        androidx.compose.runtime.DisposableEffect(listState) {
            onDispose { onLeave(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) }
        }
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            item("hdr") {
                Header(path)
                Text(folderSummary(folder, root), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(dirs, key = { "_dir|" + it.name }) { d ->
                // the name goes in as it is: FolderRow strips leading symbols in the modern look
                if (modern) {
                    ModernFolderRow(d.name, "${d.total}", "folders", onClick = { onOpen(d.name) })
                } else {
                    FolderRow("\uD83D\uDCC1  " + d.name, sub = "${d.total}", iconKey = "folders", onClick = { onOpen(d.name) })
                }
            }
            items(list.size, key = { i -> recKey(list[i], i) }) { i ->
                RecordingRow(list[i], context, progressTick, showDate = true)
            }
        }
    } else {
        val cols = if (viewMode == ChannelViewMode.GRID) 2 else 3
        val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState(startIndex, startOffset)
        androidx.compose.runtime.DisposableEffect(gridState) {
            onDispose { onLeave(gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset) }
        }
        LazyVerticalGrid(columns = GridCells.Fixed(cols), modifier = Modifier.fillMaxSize(), state = gridState) {
            item(key = "hdr", span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Header(path)
                    Text(folderSummary(folder, root), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            gridItems(dirs, key = { "_dir|" + it.name }) { d ->
                FolderCard(d.name, sub = "${d.total}", onClick = { onOpen(d.name) })
            }
            // the recordings start on a row of their own
            if (dirs.isNotEmpty() && list.isNotEmpty()) item(key = "_sep", span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(4.dp)) }
            items(list.size, key = { i -> recKey(list[i], i) }) { i ->
                RecordingCard(list[i], context, progressTick)
            }
        }
    }
}

/**
 * MXD1: what lies right in [f] — "Folders: 2 · Recordings: 4 · 5.1 GB". The counts are written
 * with a colon because the app has no plural forms; the size only when the server gave one.
 * MXE2: at the [root] the recordings and the size are those of the whole tree (the root itself
 * usually holds no recordings, so the line said only "Folders: N").
 * MXA2: a folder below the root that holds only sub-folders says just "Folders: N" (it said
 * "Recordings: 0" as well); the recordings stay when they are all the line would have.
 */
@Composable
private fun folderSummary(f: DvrFolder, root: Boolean): String {
    val recs = if (root) f.total else f.entries.size
    val size = if (root) f.totalSize else f.size
    val parts = ArrayList<String>(3)
    if (f.folders.isNotEmpty()) parts.add(stringResource(R.string.dvr_folder_count, f.folders.size))
    if (root || recs > 0 || f.folders.isEmpty()) parts.add(stringResource(R.string.dvr_rec_count, recs))
    if (size > 0) parts.add(DownloadStore.fmtSize(size))
    return parts.joinToString("  \u00B7  ")
}

/**
 * M831: the key of a recording in the archive lists and grids. Recordings without a uuid are kept
 * by the de-duplication, and two of them under the same (empty) key crash the lazy list — such a
 * recording gets a key made of what identifies it and its place in the list.
 */
private fun recKey(e: DvrEntry, index: Int): String =
    e.uuid.ifBlank { "_nouuid|${e.start}|${e.channelName}|${e.dispTitle}|$index" }

/** M728: the day separator in "All recordings" (smaller than a section header). */
@Composable
private fun DayHeader(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 2.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary
    )
}

private fun isMediaPlayKey(code: Int): Boolean = when (code) {
    android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
    android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> true
    else -> false
}

private fun handleMediaPlayKey(k: android.view.KeyEvent, onPlay: () -> Unit): Boolean = when (k.action) {
    android.view.KeyEvent.ACTION_DOWN -> {
        if (k.repeatCount == 0) {
            onPlay()
            true
        } else true
    }
    android.view.KeyEvent.ACTION_UP -> true
    else -> false
}

private fun Modifier.playOnMediaKey(onPlay: () -> Unit): Modifier = this.onPreviewKeyEvent { ev ->
    val k = ev.nativeKeyEvent
    if (!isMediaPlayKey(k.keyCode)) return@onPreviewKeyEvent false
    handleMediaPlayKey(k, onPlay)
}

/** Starts playback of a DVR recording. */
internal fun playDvr(context: Context, entry: DvrEntry) {
    val srv = Tvh.store.active() ?: return
    val url = Tvh.dvrUrl(srv, entry.uuid)
    val intent = Intent(context, PlayerActivity::class.java).apply {
        putExtra(PlayerActivity.EXTRA_URL, url)
        putExtra(PlayerActivity.EXTRA_TITLE, entry.title)
        putExtra(PlayerActivity.EXTRA_DURATION_MS, entry.realLengthSec * 1000)
        putExtra(PlayerActivity.EXTRA_DVR_UUID, entry.uuid)
        PlayerActivity.putDvrInfo(this, entry)
        putExtra(PlayerActivity.EXTRA_PROG_START_FRAC, entry.programStartFraction)
        putExtra(PlayerActivity.EXTRA_PROG_STOP_FRAC, entry.programStopFraction)
    }
    context.startActivity(intent)
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun RecordingCard(entry: DvrEntry, context: Context, progressTick: Int, onPlay: ((DvrEntry) -> Unit)? = null) {
    val play: () -> Unit = { if (onPlay != null) onPlay(entry) else playDvr(context, entry) }   // M728
    val server = remember { Tvh.store.active() }
    val info = remember(entry.uuid, progressTick, PlayPosSync.tick.value) {
        server?.let { WatchProgress.get(context, it.id, entry.uuid, entry.dvrId) }
    }
    val recNow = LocalRecNow.current   // MXR1
    val recOn = recNow?.isOn(entry) ?: entry.isRecordingNow
    val modernRec = isModernUi()
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .padding(6.dp)
            .then(
                if (modernRec) Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (isLightTheme()) cs.surfaceContainerLowest else cs.surfaceContainer)
                    .border(1.dp, cs.outlineVariant, RoundedCornerShape(14.dp))
                    .dpadFocusable(RoundedCornerShape(14.dp))
                else Modifier.dpadFocusable()
            )
            .playOnMediaKey { play() }
            // M483: long press = offer to delete the recording
            .combinedClickable(
                onClick = { play() },
                onLongClick = { DvrDeleteRequest.ask(entry) }
            )
            .then(if (modernRec) Modifier.padding(6.dp) else Modifier),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.fillMaxWidth().height(96.dp)
                .clip(RoundedCornerShape(if (modernRec) 10.dp else 8.dp))
                .background(
                    if (modernRec) cs.primaryContainer.copy(alpha = if (isLightTheme()) 0.45f else 0.4f)
                    else androidx.compose.ui.graphics.Color(0x22FFFFFF)
                ),
            contentAlignment = Alignment.Center
        ) {
            androidx.compose.material3.Icon(
                Icons.Default.Movie,
                contentDescription = null,
                tint = if (modernRec) cs.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(40.dp)
            )
            if (info?.completed == true) {
                Text(
                    "\u2605",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                )
            }
            if (info != null && !info.completed && info.fraction > 0f) {
                LinearProgressIndicator(
                    progress = { info.fraction },
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            } else if (recOn && info?.completed != true) {
                // MXR1: a running recording that is not partly watched — how much is recorded so far
                RecProgressBar(recFraction(entry, recNow),
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp))
            }
            if (recOn) RecPill(Modifier.align(Alignment.TopStart).padding(6.dp))   // MXR1
        }
        Spacer(Modifier.height(4.dp))
        Text(
            entry.title,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        if (entry.channelName.isNotBlank()) {
            Text(
                entry.channelName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

object DvrViewPref {
    private const val KEY = "dvr_view_mode"
    fun get(c: Context): ChannelViewMode {
        val v = c.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return ChannelViewMode.LIST
        return runCatching { ChannelViewMode.valueOf(v) }.getOrDefault(ChannelViewMode.LIST)
    }
    fun set(c: Context, mode: ChannelViewMode) {
        c.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .edit().putString(KEY, mode.name).apply()
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun RecordingRow(entry: DvrEntry, context: Context, progressTick: Int, onPlay: ((DvrEntry) -> Unit)? = null,
                         showDate: Boolean = false) {
    val play: () -> Unit = { if (onPlay != null) onPlay(entry) else playDvr(context, entry) }   // M728
    val server = remember { Tvh.store.active() }
    val info = remember(entry.uuid, progressTick, PlayPosSync.tick.value) {
        server?.let { WatchProgress.get(context, it.id, entry.uuid, entry.dvrId) }
    }
    val recNow = LocalRecNow.current   // MXR1
    val recOn = recNow?.isOn(entry) ?: entry.isRecordingNow
    val modernRec = isModernUi()
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (modernRec) Modifier
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (isLightTheme()) cs.surfaceContainerLowest else cs.surfaceContainer)
                    .border(1.dp, cs.outlineVariant, RoundedCornerShape(14.dp))
                    .animateContentSize(animationSpec = androidx.compose.animation.core.tween(180))
                    .dpadFocusable(RoundedCornerShape(14.dp))
                else Modifier.dpadFocusable()
            )
            .playOnMediaKey { play() }
            // M483: long press = offer to delete the recording
            .combinedClickable(
                onClick = { play() },
                onLongClick = { DvrDeleteRequest.ask(entry) }
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Watched to the end: modern = a teal tick in the chip, classic = a star
        if (info?.completed == true) {
            if (modernRec) {
                Box(
                    Modifier.size(22.dp).clip(androidx.compose.foundation.shape.CircleShape)
                        .background(cs.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Text("\u2713", color = cs.onPrimary,
                        style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(10.dp))
            } else {
                Text("\u2605  ", color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleMedium)
            }
        }
        Column(Modifier.weight(1f)) {
            if (recOn) {
                // MXR1: a running recording — the "● REC" pill of the programme guide before the title
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RecPill()
                    Spacer(Modifier.width(6.dp))
                    Text(entry.title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            } else {
                Text(entry.title, style = MaterialTheme.typography.titleSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val minText = stringResource(R.string.dur_min, (entry.durationSec / 60).toInt())   // M740
            val meta = buildString {
                if (entry.channelName.isNotBlank()) append(entry.channelName)
                if (entry.start > 0) {
                    if (isNotEmpty()) append("  ·  ")
                    if (showDate) append(formatDateFull(entry.start)).append("  ·  ")   // M836
                    append(formatTimeHm(entry.start))
                }
                val mins = entry.durationSec / 60
                if (mins > 0) {
                    if (isNotEmpty()) append("  ·  ")
                    append(minText)
                }
            }
            if (meta.isNotBlank()) {
                Text(meta, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // Partly watched (not watched to the end): position + progress line
            if (info != null && !info.completed && info.posMs > 0) {
                Spacer(Modifier.height(3.dp))
                Text(
                    stringResource(R.string.dvr_resume_at, fmtMs(info.posMs)),   // M679: UiTime.kt
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1
                )
                if (info.fraction > 0f) {
                    Spacer(Modifier.height(2.dp))
                    LinearProgressIndicator(
                        progress = { info.fraction },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
            // MXR1: a running recording without the green line — how much is recorded so far
            val greenShown = info != null && !info.completed && info.posMs > 0 && info.fraction > 0f
            if (recOn && info?.completed != true && !greenShown) {
                Spacer(Modifier.height(4.dp))
                RecProgressBar(recFraction(entry, recNow), Modifier.fillMaxWidth().height(3.dp))
            }
        }
        if (onPlay == null) DownloadButton(entry)   // M802 (issue #36)
        Text("\u25B6", Modifier.padding(start = 8.dp),
            color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun Header(text: String) {
    if (isModernUi()) {
        Text(
            text.uppercase(),
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp,
            color = MaterialTheme.colorScheme.primary
        )
        return
    }
    Text(
        text,
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

// --- Modern archive (M316): folder cards with coloured icon chips ---

/** Icon chip colours: background/foreground for light and dark mode. */

@Composable
private fun ChannelFolderRow(
    name: String,
    piconUrl: String?,
    loader: coil.ImageLoader,
    context: Context,
    sub: String,
    onClick: () -> Unit
) {
    if (isModernUi()) {
        ModernFolderRow(name, sub, iconKey = "channels", leading = {
            Box(
                Modifier.size(width = 56.dp, height = 44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(piconBackground()),
                contentAlignment = Alignment.Center
            ) {
                if (piconUrl != null) {
                    coil.compose.AsyncImage(
                        model = coil.request.ImageRequest.Builder(context).data(piconUrl).build(),
                        contentDescription = name,
                        imageLoader = loader,
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().padding(3.dp)
                    )
                } else {
                    Text(name.take(2).uppercase(), style = MaterialTheme.typography.labelSmall)
                }
            }
        }, onClick = onClick)
        return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .dpadFocusable()
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(width = 56.dp, height = 40.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                .background(piconBackground()),
            contentAlignment = Alignment.Center
        ) {
            if (piconUrl != null) {
                coil.compose.AsyncImage(
                    model = coil.request.ImageRequest.Builder(context).data(piconUrl).build(),
                    contentDescription = name,
                    imageLoader = loader,
                    contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(2.dp)
                )
            } else {
                Text(name.take(2).uppercase(), style = MaterialTheme.typography.labelSmall)
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.width(8.dp))
        Text(sub, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("  \u203A", style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun FolderRow(label: String, sub: String, iconKey: String = "folder", onClick: () -> Unit) {
    if (isModernUi()) {
        // The emoji prefix (📁/📺/▶/📅) is replaced by the icon chip in modern mode
        val clean = label.trimStart { !it.isLetterOrDigit() }
        ModernFolderRow(clean, sub, iconKey, onClick = onClick)
        return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .dpadFocusable()
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.width(8.dp))
        Text(sub, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("  \u203A", style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A folder as a tile (grid/tiles) — keeps both the name and the count. */
@Composable
private fun FolderCard(
    label: String,
    sub: String,
    onClick: () -> Unit,
    leading: (@Composable () -> Unit)? = null
) {
    Column(
        Modifier.fillMaxWidth().padding(6.dp).dpadFocusable().clickable { onClick() },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.fillMaxWidth().height(72.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                .background(androidx.compose.ui.graphics.Color(0x22FFFFFF)),
            contentAlignment = Alignment.Center
        ) {
            if (leading != null) leading()
            else Text("\uD83D\uDCC1", style = MaterialTheme.typography.headlineMedium)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            label, style = MaterialTheme.typography.bodySmall, maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Text(
            sub, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun subLabel(key: String): String {
    val resId = when (key) {
        DvrClassifier.MV_ACTION -> R.string.sub_mv_action
        DvrClassifier.MV_COMEDY -> R.string.sub_mv_comedy
        DvrClassifier.MV_CRIME -> R.string.sub_mv_crime
        DvrClassifier.MV_DRAMA -> R.string.sub_mv_drama
        DvrClassifier.MV_SCIFI -> R.string.sub_mv_scifi
        DvrClassifier.MV_ROMANCE -> R.string.sub_mv_romance
        DvrClassifier.MV_HORROR -> R.string.sub_mv_horror
        DvrClassifier.MV_ADVENTURE -> R.string.sub_mv_adventure
        DvrClassifier.MV_ANIMATED -> R.string.sub_mv_animated
        DvrClassifier.MV_HISTORICAL -> R.string.sub_mv_historical
        DvrClassifier.MV_WESTERN -> R.string.sub_mv_western
        DvrClassifier.MV_OTHER -> R.string.sub_mv_other
        DvrClassifier.SP_FUTBAL -> R.string.sub_sp_futbal
        DvrClassifier.SP_HOKEJ -> R.string.sub_sp_hokej
        DvrClassifier.SP_BASKETBAL -> R.string.sub_sp_basketbal
        DvrClassifier.SP_TENIS -> R.string.sub_sp_tenis
        DvrClassifier.SP_VOLEJBAL -> R.string.sub_sp_volejbal
        DvrClassifier.SP_HADZANA -> R.string.sub_sp_hadzana
        DvrClassifier.SP_BOJOVE -> R.string.sub_sp_bojove
        DvrClassifier.SP_ATLETIKA -> R.string.sub_sp_atletika
        DvrClassifier.SP_CYKLISTIKA -> R.string.sub_sp_cyklistika
        DvrClassifier.SP_MOTORSPORT -> R.string.sub_sp_motorsport
        DvrClassifier.SP_ZIMNE -> R.string.sub_sp_zimne
        DvrClassifier.SP_VODNE -> R.string.sub_sp_vodne
        DvrClassifier.SP_NEWS -> R.string.sub_sp_news
        DvrClassifier.NW_HLAVNE -> R.string.sub_nw_hlavne
        DvrClassifier.NW_POLITIKA -> R.string.sub_nw_politika
        DvrClassifier.NW_CRIME -> R.string.sub_nw_crime
        DvrClassifier.NW_MAGAZINY -> R.string.sub_nw_magaziny
        DvrClassifier.NW_POCASIE -> R.string.sub_nw_pocasie
        DvrClassifier.NW_OTHER -> R.string.sub_nw_other
        DvrClassifier.SH_REALITY -> R.string.sub_sh_reality
        DvrClassifier.SH_TALK -> R.string.sub_sh_talk
        DvrClassifier.SH_SUTAZ -> R.string.sub_sh_sutaz
        DvrClassifier.SH_KUCHARSKE -> R.string.sub_sh_kucharske
        DvrClassifier.SH_ZABAVA -> R.string.sub_sh_zabava
        DvrClassifier.SH_MAGAZINY -> R.string.sub_sh_magaziny
        DvrClassifier.SH_OTHER -> R.string.sub_sh_other
        DvrClassifier.CH_ANIMATED -> R.string.sub_ch_animated
        DvrClassifier.CH_ROZPRAVKY -> R.string.sub_ch_rozpravky
        DvrClassifier.CH_VZDELAVAC -> R.string.sub_ch_vzdelavac
        DvrClassifier.CH_MOVIES -> R.string.sub_ch_movies
        DvrClassifier.CH_OTHER -> R.string.sub_ch_other
        DvrClassifier.MU_KLASIKA -> R.string.sub_mu_klasika
        DvrClassifier.MU_KONCERT -> R.string.sub_mu_koncert
        DvrClassifier.MU_HITY -> R.string.sub_mu_hity
        DvrClassifier.MU_FOLK -> R.string.sub_mu_folk
        DvrClassifier.MU_MAGAZINY -> R.string.sub_mu_magaziny
        DvrClassifier.MU_OTHER -> R.string.sub_mu_other
        DvrClassifier.AR_DIVADLO -> R.string.sub_ar_divadlo
        DvrClassifier.AR_VYTVARNE -> R.string.sub_ar_vytvarne
        DvrClassifier.AR_LITERATURA -> R.string.sub_ar_literatura
        DvrClassifier.AR_MOVIE -> R.string.sub_ar_movie
        DvrClassifier.AR_OTHER -> R.string.sub_ar_other
        DvrClassifier.DC_PRIRODA -> R.string.sub_dc_priroda
        DvrClassifier.DC_HISTORIA -> R.string.sub_dc_historia
        DvrClassifier.DC_VEDA -> R.string.sub_dc_veda
        DvrClassifier.DC_CESTOPIS -> R.string.sub_dc_cestopis
        DvrClassifier.DC_OSOBNOSTI -> R.string.sub_dc_osobnosti
        DvrClassifier.DC_SPOLOCNOST -> R.string.sub_dc_spolocnost
        DvrClassifier.DC_OTHER -> R.string.sub_dc_other
        DvrClassifier.HB_ZAHRADA -> R.string.sub_hb_zahrada
        DvrClassifier.HB_BYVANIE -> R.string.sub_hb_byvanie
        DvrClassifier.HB_VARENIE -> R.string.sub_hb_varenie
        DvrClassifier.HB_AUTO -> R.string.sub_hb_auto
        DvrClassifier.HB_CESTOVANIE -> R.string.sub_hb_cestovanie
        DvrClassifier.HB_ZDRAVIE -> R.string.sub_hb_zdravie
        DvrClassifier.HB_DIY -> R.string.sub_hb_diy
        DvrClassifier.HB_OTHER -> R.string.sub_hb_other
        else -> R.string.sub_mv_other
    }
    return stringResource(resId)
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)   // MXA4: focusProperties.exit
@Composable
/** TV/box Archive: left panel (Search, By channel, All + genres) + programme grid + description. */
fun TvArchiveScreen(vm: DvrViewModel = viewModel(), onBack: () -> Unit) {
    val context = LocalContext.current
    val state by vm.state.collectAsState()
    val refreshingTv by vm.refreshing.collectAsState()   // M589
    val server = remember { Tvh.store.active() }
    val timersOn = TimersPref.stateOf(context).value   // M696
    val profilesOn = ArchiveProfilePref.stateOf(context).value   // M707
    val foldersOn = ArchiveFolderPref.stateOf(context).value   // MXD1
    val profileNames = rememberProfileNames(server, profilesOn)
    val loader = remember(server?.id) { PiconImageLoader.get(context, server) }
    // M528: request a fresh list on every opening of the archive.
    // `loadIfNeeded` returns immediately when it already has data, so a just-finished
    // recording only appeared after an app restart. `refresh` keeps the old data
    // and pulls the new one in without flicker. The TV archive moreover has no refresh button
    // (that is only in the phone version), so there is no other way to refresh it.
    // M721: one load per opening — `refresh` right after `loadIfNeeded` fetched everything twice
    // (and, before M721, closed the shared HTSP connection under the first load).
    LaunchedEffect(Unit) { if (!vm.loadIfNeeded()) vm.refresh() }
    val subsToken = remember { Any() }   // M907
    // M831: the sub-genres are remembered below and depend on the title corpus -> its arrival is a state
    var corpusReady by remember { mutableStateOf(DvrClassifier.hasCorpus()) }
    LaunchedEffect(Unit) {
        if (!DvrClassifier.hasCorpus()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { loadCorpusFromAssets(context) }
            corpusReady = DvrClassifier.hasCorpus()
        }
    }

    // M792: the archive paged (ArchivePagePref) — see DvrViewModel.loadPage / ensureFull
    val pageSize = ArchivePagePref.stateOf(context).value.toIntOrNull() ?: 0
    val serverPaged = pageSize > 0 && server != null && server.connectionMode != "htsp"
    val srvPage by vm.page.collectAsState()
    var localPage by remember { mutableStateOf(0) }
    // the pager in the heading keeps the focus when it turns the page; a tile in the grid hands it to the new page
    var pagedFromHeader by remember { mutableStateOf(false) }
    LaunchedEffect(serverPaged, pageSize) { if (serverPaged) vm.loadPage(0) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { vm.releaseFull() } }
    // paging was switched off while only a part of the archive is loaded -> load all of it
    val stalePartial = (state as? DvrState.Loaded)?.partial == true && !serverPaged
    LaunchedEffect(stalePartial) { if (stalePartial) vm.load() }

    // M802 (issue #36): the recordings downloaded to this device; with the server unreachable they
    // are all the archive has, so the screen opens on them instead of waiting
    val dlItems = if (DownloadPref.enabledState(context).value) DownloadStore.forServer(server?.id) else emptyList()
    val dlEntries = dlItems.map { it.toEntry() }
    val realLoaded = (state as? DvrState.Loaded)?.takeIf { !stalePartial }
    val offline = realLoaded == null && state is DvrState.Error && dlItems.isNotEmpty()
    val loaded = realLoaded ?: if (offline) DvrState.Loaded(emptyList(), emptyMap(), emptyMap()) else null
    if (loaded == null) {
        BackHandler { onBack() }
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
            androidx.compose.material3.CircularProgressIndicator()
        }
        return
    }
    val entries = loaded.entries
    // M792: only a part of the archive is loaded (server paging): every genre is offered, without counts
    val partial = loaded.partial
    // M831: the genre categories are classified by the ViewModel off the main thread (it used to be
    // done here, during composition, for every recording). Not ready yet = no genres in the rail for a
    // moment; over a refresh the previous ones are kept until the new ones arrive.
    val dvrCats = vm.cats.collectAsState().value?.takeIf { realLoaded != null && it.partial == partial }
    val byCat: Map<String, List<DvrEntry>> = dvrCats?.byCat ?: emptyMap()
    var selKey by remember { mutableStateOf(if (offline) "_downloads" else "all") }
    // MXB1: the genres of the rail. The categories of a part of the archive (server paging) do not
    // count once the whole archive is loaded, so for a moment there are none (dvrCats == null) — the
    // genre items vanished with them, the focused one too, and the rail jumped to its top. Meanwhile
    // the previous genres stay (without counts, below). The selected genre stays as well, so that
    // the item with the focus is not removed when the whole archive has no recording of it.
    val catsHold = remember { arrayOf<List<String>>(emptyList()) }
    val cats: List<String> = remember(byCat, partial, dvrCats == null, selKey) {
        when {
            partial -> DvrClassifier.order
            dvrCats == null -> catsHold[0]
            else -> DvrClassifier.order.filter { byCat.containsKey(it) || it == selKey }
        }
    }.also { catsHold[0] = it }
    var selChannel by remember { mutableStateOf<String?>(null) }
    var selChannelDate by remember { mutableStateOf<String?>(null) }
    var selSub by remember { mutableStateOf<String?>(null) }
    var selSeries by remember { mutableStateOf<String?>(null) }
    var selProfile by remember { mutableStateOf<String?>(null) }   // M707
    // MXD1: "By folder" — offered with the setting on for the archive of the server (not offline),
    // unless the loaded recordings prove the server sends no file paths. The tree is built by the
    // ViewModel off the main thread from the whole archive; with server paging opening the section
    // loads it, like a genre (needFull below). selFolder = the open folder, names from the root down.
    val foldersOffered = foldersOn && realLoaded != null && !ArchiveFolderPref.noPaths(server?.id)
    LaunchedEffect(foldersOn, realLoaded?.entries, partial) { if (foldersOn && realLoaded != null && !partial) vm.ensureFolders() }
    val folderTree = vm.folders.collectAsState().value?.takeIf { foldersOffered && !partial }
    var selFolder by remember { mutableStateOf<List<String>>(emptyList()) }
    // MXE1: the folder BACK has just left — its tile takes the focus in the level above
    var folderLeft by remember { mutableStateOf<String?>(null) }
    val folderTrail = remember(folderTree, selFolder) { folderTree?.let { DvrFolders.trail(it.root, selFolder) } ?: emptyList() }
    fun openSection(key: String) { selKey = key; selChannel = null; selChannelDate = null; selSub = null; selSeries = null; selProfile = null; selFolder = emptyList(); folderLeft = null }
    // the whole archive turned out to have no file paths -> its rail item is gone, so leave the section
    LaunchedEffect(foldersOffered, selKey) { if (selKey == "_folders" && !foldersOffered) openSection("all") }
    // M807: the last download was deleted -> its rail item is gone, so leave the empty section
    LaunchedEffect(dlItems.isEmpty(), selKey) { if (selKey == "_downloads" && dlItems.isEmpty()) openSection("all") }
    var query by remember { mutableStateOf("") }
    val searchFocus = remember { FocusRequester() }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var progressTick by remember { mutableStateOf(0) }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) progressTick++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // back from the player: a recording watched for the first time may not be among the loaded ones
    // (the first resume is the screen opening)
    LaunchedEffect(progressTick) { if (progressTick > 1 && serverPaged && partial) vm.refresh() }

    LaunchedEffect(selKey) { selChannel = null; selChannelDate = null; selSub = null; selSeries = null; selProfile = null; selFolder = emptyList() }
    // BACK at the top level with the focus in the right-hand content first returns the focus to the
    // selected item of the left rail (as in the TV Settings, M836); from the rail it leaves the archive.
    // The rail is a lazy list: it is scrolled to the item first, and when the focus still has not left
    // the content after the request, the archive is left — BACK always does one of the two.
    var contentFocused by remember { mutableStateOf(false) }
    val railState = androidx.compose.foundation.lazy.rememberLazyListState()
    val railFocus = remember { FocusRequester() }
    // the keys of the rail items in the order the rail below builds them (keep the two in step)
    val railKeys = ArrayList<String>().apply {
        if (loaded.recording.isNotEmpty()) add("_recnow")
        if (dlItems.isNotEmpty()) add("_downloads")
        add("_recent"); add("_search"); add("_channels")
        if (foldersOffered) add("_folders")   // MXD1
        if (profilesOn) add("_profiles")
        add("all"); addAll(cats)
        if (timersOn) { add("_scheduled"); add("_timers") }
    }
    val railSel: (String) -> Modifier = { k -> if (selKey == k) Modifier.focusRequester(railFocus) else Modifier }
    val backScope = rememberCoroutineScope()
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    // MXB1: the rail item at [idx] (the selected one) takes the focus — scrolled into the rail first
    // when it is out of view (not composed, its requester would throw). True = the focus has left
    // the content. Used by BACK and by LEFT out of the content.
    suspend fun focusSelectedRail(idx: Int): Boolean {
        runCatching {
            if (railState.layoutInfo.visibleItemsInfo.none { it.index == idx }) {
                railState.scrollToItem(idx)
                androidx.compose.runtime.withFrameNanos { }
            }
            railFocus.requestFocus()
            // the focus change reaches onFocusChanged with the next applied frame
            androidx.compose.runtime.withFrameNanos { }
            androidx.compose.runtime.withFrameNanos { }
        }
        // runCatching also swallows the cancellation (the archive was left meanwhile)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        return !contentFocused
    }
    // MXB1: set while LEFT falls back to the default move (the exit below then leaves it alone)
    var railLeftFallback by remember { mutableStateOf(false) }
    BackHandler {
        when {
            selSeries != null -> selSeries = null
            selChannelDate != null -> selChannelDate = null
            selSub != null -> selSub = null
            selChannel != null -> selChannel = null
            selFolder.isNotEmpty() -> {   // MXD1: one folder up
                folderLeft = folderTrail.lastOrNull()?.name   // MXE1
                selFolder = folderTrail.dropLast(1).map { it.name }
            }
            selProfile != null -> selProfile = null   // M707
            contentFocused -> {
                val idx = railKeys.indexOf(selKey)
                if (idx < 0) onBack()
                else backScope.launch { if (!focusSelectedRail(idx)) onBack() }
            }
            else -> onBack()
        }
    }

    val channels = remember(entries) {
        entries.map { it.channelName }.filter { it.isNotBlank() }.distinct()
            .sortedBy { loaded.channelOrder[it] ?: Int.MAX_VALUE }
    }
    // M831: uuid -> recording, one map per loaded list (it was rebuilt on every return from the player)
    val byUuid = remember(entries) { lazy(LazyThreadSafetyMode.NONE) { entries.associateBy { it.uuid } } }
    val recent = remember(progressTick, entries) {
        val sid = server?.id
        if (sid == null) emptyList()
        else {
            WatchProgress.migrateLegacy(context, sid, entries)   // M715
            WatchProgress.recent(context, sid).mapNotNull { byUuid.value[it.first] }
        }
    }

    DvrDeleteDialog(vm)   // M483: deleting a recording (long OK -> info -> Delete)

    // M792: the sections that work with a part of the archive; the others need all of it
    // M801: the search and "By channel" are answered by the server, they do not need all of it either
    val needFull = partial && selKey !in setOf("all", "_recent", "_recnow", "_scheduled", "_timers", "_search", "_channels", "_downloads")
    val srvSearch by vm.search.collectAsState()
    val srvChannel by vm.channelList.collectAsState()
    LaunchedEffect(needFull) { if (needFull) vm.ensureFull() }
    // M792: the page of "All recordings" — from the server, or cut from the loaded list
    val sortedAll = remember(entries, pageSize, serverPaged) {
        if (pageSize > 0 && !serverPaged) entries.sortedByDescending { it.start } else emptyList()
    }
    val pgTotal = if (serverPaged) srvPage?.total ?: 0 else sortedAll.size
    val pgPages = if (pageSize > 0) ((pgTotal + pageSize - 1) / pageSize).coerceAtLeast(1) else 1
    val pgIdx = (if (serverPaged) srvPage?.index ?: 0 else localPage).coerceIn(0, pgPages - 1)
    val goPage: (Int) -> Unit = { i ->
        val t = i.coerceIn(0, pgPages - 1)
        if (t != pgIdx) { if (serverPaged) vm.loadPage(t) else localPage = t }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // M530: the heading on the left, the manual refresh top right. The archive also refreshes itself
        // on opening (M528), but when the app stays open, a just-finished
        // recording would otherwise not appear.
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.dvr_archive).uppercase(),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f).padding(horizontal = 20.dp, vertical = 12.dp)
            )
            if (pageSize > 0 && selKey == "all" && pgPages > 1) {   // M792
                ArcPager(pgIdx, pgPages,
                    onPrev = { pagedFromHeader = true; goPage(pgIdx - 1) },
                    onNext = { pagedFromHeader = true; goPage(pgIdx + 1) })
            }
            ArcReloadButton(loading = refreshingTv) { vm.refresh(byUser = true) }
        }
        Row(Modifier.fillMaxSize()) {
            LazyColumn(
                state = railState,
                modifier = Modifier.fillMaxHeight().weight(0.26f)
                    .background(
                        if (isModernUi()) {
                            if (isLightTheme()) MaterialTheme.colorScheme.surfaceContainerLow
                            else MaterialTheme.colorScheme.surfaceContainerLowest
                        } else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f)
                    )
                    .padding(vertical = 8.dp)
            ) {
                if (loaded.recording.isNotEmpty()) {   // M728 (issue #34)
                    item("_recnow") { Box(railSel("_recnow")) { ArcRailItem(stringResource(R.string.dvr_recording_now), loaded.recording.size, selKey == "_recnow", iconKey = "recording") { openSection("_recnow") } } }
                }
                if (dlItems.isNotEmpty()) {   // M802 (issue #36)
                    item("_downloads") { Box(railSel("_downloads")) { ArcRailItem(stringResource(R.string.dl_downloads), dlItems.size, selKey == "_downloads", iconKey = "all") { openSection("_downloads") } } }
                }
                item("_recent") { Box(railSel("_recent")) { ArcRailItem(stringResource(R.string.dvr_recent), recent.size, selKey == "_recent", iconKey = "recent") { openSection("_recent") } } }
                item("_search") { Box(railSel("_search")) { ArcRailItem(stringResource(R.string.dvr_search), null, selKey == "_search", iconKey = "search") { openSection("_search") } } }
                item("_channels") { Box(railSel("_channels")) { ArcRailItem(stringResource(R.string.dvr_by_channel), null, selKey == "_channels", iconKey = "channels") { openSection("_channels") } } }
                if (foldersOffered) {   // MXD1
                    item("_folders") { Box(railSel("_folders")) { ArcRailItem(stringResource(R.string.dvr_by_folder), null, selKey == "_folders", iconKey = "folders") { openSection("_folders") } } }
                }
                if (profilesOn) {   // M707
                    item("_profiles") { Box(railSel("_profiles")) { ArcRailItem(stringResource(R.string.dvr_by_profile), null, selKey == "_profiles", iconKey = "profiles") { openSection("_profiles") } } }
                }
                item("all") { Box(railSel("all")) { ArcRailItem(stringResource(R.string.dvr_all), if (serverPaged) srvPage?.total else entries.size, selKey == "all", iconKey = "all") { openSection("all") } } }
                items(cats, key = { it }) { c -> Box(railSel(c)) { ArcRailItem(catLabel(c), if (partial || dvrCats == null) null else byCat[c]?.size ?: 0, selKey == c, iconKey = c) { openSection(c) } } }
                if (timersOn) {   // M696
                    item("_scheduled") { Box(railSel("_scheduled")) { ArcRailItem(stringResource(R.string.dvr_scheduled), null, selKey == "_scheduled", iconKey = "scheduled") { openSection("_scheduled") } } }
                    item("_timers") { Box(railSel("_timers")) { ArcRailItem(stringResource(R.string.dvr_timers), null, selKey == "_timers", iconKey = "timers") { openSection("_timers") } } }
                }
            }
            // MXA4: LEFT out of the content lands on the SELECTED item of the rail, not on the one at
            // the same height. The content is a focus group so that it has an exit to redirect; the
            // group itself takes no focus and the focus search still looks through it. With the
            // selected item scrolled out of the rail (not composed, the requester would throw) the
            // move is cancelled and the rail is scrolled to the item first, as BACK does (MXB1); when
            // the focus still has not left the content after that, the default move is made — LEFT
            // is never a dead key.
            val railSelIdx = railKeys.indexOf(selKey)
            Column(Modifier.weight(0.74f).fillMaxHeight().onFocusChanged { contentFocused = it.hasFocus }
                .focusProperties {
                    // MXS1: RIGHT from the rail into the search section lands on the search field (the
                    // default move picked the result tile nearest to the rail item)
                    enter = { if (selKey == "_search") searchFocus else FocusRequester.Default }
                    exit = { dir ->
                        if (dir != FocusDirection.Left || railSelIdx < 0 || railLeftFallback) FocusRequester.Default
                        else if (railState.layoutInfo.visibleItemsInfo.any { it.index == railSelIdx }) railFocus
                        else {
                            backScope.launch {
                                if (!focusSelectedRail(railSelIdx)) {
                                    railLeftFallback = true
                                    try { focusManager.moveFocus(FocusDirection.Left) } finally { railLeftFallback = false }
                                }
                            }
                            FocusRequester.Cancel
                        }
                    }
                }
                .focusGroup()) {
                when {
                    selKey == "_downloads" -> {   // M802 (issue #36)
                        ArcFolderHeader(stringResource(R.string.dl_downloads) + "  \u00B7  " + DownloadStore.fmtSize(DownloadStore.totalBytes(dlItems)))
                        ArcRecGrid(dlEntries, loaded, loader, context, progressTick)
                    }
                    needFull -> WholeArchiveLoading(refreshingTv, Modifier.fillMaxWidth().weight(1f))   // M792
                    dvrCats == null && selKey in DvrClassifier.order -> {   // M831: the genre is still being classified
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            androidx.compose.material3.CircularProgressIndicator()
                        }
                    }
                    selKey == "_recent" -> {
                        ArcFolderHeader(stringResource(R.string.dvr_recent))
                        ArcRecGrid(recent, loaded, loader, context, progressTick)
                    }
                    selKey == "_recnow" -> {   // M728 (issue #34): OK = from the start while it records
                        ArcFolderHeader(stringResource(R.string.dvr_recording_now))
                        val recNow = remember(loaded.recording) { loaded.recording.sortedBy { it.start } }   // M831
                        ArcRecGrid(recNow, loaded, loader, context, progressTick,
                            onPlay = { playDvrFile(context, it) })
                    }
                    selKey == "_scheduled" && server != null -> {   // M696
                        ArcFolderHeader(stringResource(R.string.dvr_scheduled))
                        ScheduledSection(server)
                    }
                    selKey == "_timers" && server != null -> {   // M696
                        ArcFolderHeader(stringResource(R.string.dvr_timers))
                        TimersSection(server)
                    }
                    selKey == "_search" -> {
                        val q = normalizeSearch(query.trim())
                        if (partial) LaunchedEffect(query) { vm.searchServer(query) }   // M801: the server searches the titles
                        // M831: the searchable text of every recording is normalised once (at the first
                        // letter typed), newest first — a keystroke then only filters it. It used to
                        // normalise the whole archive and sort the matches on every keystroke.
                        val searchIdx = remember(entries, partial, q.isBlank()) {
                            if (partial || q.isBlank()) emptyList() else {
                                val chNorm = HashMap<String, String>()
                                entries.sortedByDescending { it.start }.map { e ->
                                    Triple(e, normalizeSearch(e.dispTitle), chNorm.getOrPut(e.channelName) { normalizeSearch(e.channelName) })
                                }
                            }
                        }
                        val found = remember(searchIdx, q) {
                            if (q.isBlank()) emptyList() else searchIdx.filter { it.second.contains(q) || it.third.contains(q) }.map { it.first }
                        }
                        val res = if (q.isBlank()) emptyList()
                            else if (partial) srvSearch?.takeIf { it.key == query.trim() }?.entries ?: emptyList()
                            else found
                        // MXB2: DOWN / Search / ENTER in the field go to the FIRST result (the default move
                        // picked the tile nearest to the middle of the wide field); UP from the first row
                        // returns to the field. A first tile scrolled out of view is scrolled back first.
                        val firstResult = remember { FocusRequester() }
                        val resGrid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
                        val toResults: () -> Boolean = {
                            if (res.isEmpty()) false
                            else if (resGrid.layoutInfo.visibleItemsInfo.any { it.index == 0 }) runCatching { firstResult.requestFocus() }.isSuccess
                            else {
                                backScope.launch {
                                    runCatching {
                                        resGrid.scrollToItem(0)
                                        androidx.compose.runtime.withFrameNanos { }
                                        firstResult.requestFocus()
                                    }
                                }
                                false
                            }
                        }
                        ArcSearchField(query, stringResource(R.string.dvr_search), { query = it }, searchFocus,
                            Modifier.fillMaxWidth().padding(8.dp), tv = true, onToResults = toResults)
                        // M740 (audit B11): the results never take the focus — every keystroke changed the
                        // first card, which grabbed the focus from the text field and closed the keyboard
                        ArcRecGrid(res, loaded, loader, context, progressTick, autoFocus = false,
                            firstFocus = firstResult, gridState = resGrid,
                            onUpFromTop = { runCatching { searchFocus.requestFocus() } })
                    }
                    selKey == "_channels" && selChannel == null -> {
                        ArcFolderHeader(stringResource(R.string.dvr_by_channel))
                        if (partial) {
                            // M801: which channels have recordings is not known without the whole archive —
                            // every channel of the server is offered, without counts
                            val all = remember(loaded.channelPicons, loaded.channelOrder) {
                                loaded.channelPicons.keys.filter { it.isNotBlank() }
                                    .sortedWith(compareBy({ loaded.channelOrder[it] ?: Int.MAX_VALUE }, { it.lowercase() }))
                            }
                            // M917 (issue #108): opened again = loaded again (a recording finished meanwhile)
                            ArcChannelGrid(all, entries, loaded, loader, context, counts = false) { selChannel = it; vm.loadChannel(it, force = true) }
                        } else ArcChannelGrid(channels, entries, loaded, loader, context) { selChannel = it }
                    }
                    selKey == "_channels" && partial && srvChannel?.key != selChannel -> {   // M801: the channel's recordings are on their way
                        LaunchedEffect(selChannel) { selChannel?.let { vm.loadChannel(it) } }
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            androidx.compose.material3.CircularProgressIndicator()
                        }
                    }
                    selKey == "_channels" && partial && srvChannel?.failed == true -> {   // M917 (issue #108)
                        ArcFolderHeader(selChannel ?: "")
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.load_error), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    selKey == "_channels" && selChannelDate == null -> {
                        // M831: remembered (it was filtered, grouped and sorted on every recomposition)
                        val chSrc = if (partial) srvChannel?.entries ?: emptyList() else entries
                        val byDate = remember(chSrc, partial, selChannel) {
                            val chEnt = if (partial) chSrc else chSrc.filter { it.channelName == selChannel }
                            chEnt.groupBy { dateKey(it.start) }
                        }
                        val dateFolders = remember(byDate) {
                            byDate.keys.sortedDescending().map { dk -> Triple(dk, byDate[dk]?.firstOrNull()?.let { formatDateFull(it.start) } ?: dk, byDate[dk]?.size ?: 0) }
                        }
                        ArcFolderHeader(selChannel ?: "")
                        ArcFolderGrid(dateFolders, iconKeyFor = { "dates" }) { selChannelDate = it }
                    }
                    selKey == "_channels" -> {
                        val chSrc = if (partial) srvChannel?.entries ?: emptyList() else entries
                        val list = remember(chSrc, selChannel, selChannelDate) {   // M831
                            chSrc.filter { it.channelName == selChannel && dateKey(it.start) == selChannelDate }
                                .sortedByDescending { it.start }
                        }
                        ArcRecGrid(list, loaded, loader, context, progressTick)
                    }
                    selKey == "_folders" -> {   // MXD1
                        if (folderTree == null) {   // the tree is being built
                            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                androidx.compose.material3.CircularProgressIndicator()
                            }
                        } else {
                            val path = folderTrail.map { it.name }
                            val cur = folderTrail.lastOrNull() ?: folderTree.root
                            ArcFolderHeader(if (path.isEmpty()) stringResource(R.string.dvr_by_folder) else path.joinToString("  \u203A  "))
                            Text(folderSummary(cur, root = path.isEmpty()), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 4.dp))
                            // a level keeps its focus over a refresh; another folder is a new grid
                            androidx.compose.runtime.key(path) {
                                ArcFolderLevel(cur, loaded, loader, context, progressTick, focusName = folderLeft,
                                    onOpen = { name -> folderLeft = null; selFolder = path + name })
                            }
                        }
                    }
                    selKey == "_profiles" && selProfile == null -> {   // M707
                        val groups = remember(entries) { groupByProfile(entries) }   // M831
                        ArcFolderHeader(stringResource(R.string.dvr_by_profile))
                        ArcFolderGrid(groups.map { (id, list) -> Triple(id, profileLabel(id, profileNames), list.size) }, iconKeyFor = { "profiles" }) { selProfile = it }
                    }
                    selKey == "_profiles" -> {   // M707
                        val list = remember(entries, selProfile) {   // M831
                            entries.filter { it.configId == selProfile }.sortedByDescending { it.start }
                        }
                        ArcFolderHeader(profileLabel(selProfile ?: "", profileNames))
                        ArcRecGrid(list, loaded, loader, context, progressTick)
                    }
                    selKey == "all" && pageSize > 0 -> {   // M792: one page at a time
                        val list = if (serverPaged) srvPage?.entries else sortedAll.drop(pgIdx * pageSize).take(pageSize)
                        if (list == null) {
                            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                androidx.compose.material3.CircularProgressIndicator()
                            }
                        } else androidx.compose.runtime.key(pgIdx) {
                            fun range(i: Int) = "${i * pageSize + 1} \u2013 ${minOf((i + 1) * pageSize, pgTotal)}"
                            ArcRecGrid(list, loaded, loader, context, progressTick, autoFocus = !pagedFromHeader,
                                prevPage = if (pgIdx > 0) ArcPageLink(stringResource(R.string.arch_prev_page), range(pgIdx - 1)) { pagedFromHeader = false; goPage(pgIdx - 1) } else null,
                                nextPage = if (pgIdx < pgPages - 1) ArcPageLink(stringResource(R.string.arch_next_page), range(pgIdx + 1)) { pagedFromHeader = false; goPage(pgIdx + 1) } else null)
                        }
                    }
                    selKey == "all" -> {
                        val sorted = remember(entries) { entries.sortedByDescending { it.start } }   // M831
                        ArcRecGrid(sorted, loaded, loader, context, progressTick)
                    }
                    else -> {
                        val cat = selKey
                        val inCat = byCat[cat] ?: emptyList()
                        val hasSub = DvrClassifier.hasSubgenres(cat)
                        val seriesLike = DvrClassifier.isSeriesLike(cat)
                        // M831: the folders and lists of a genre are remembered — they were rebuilt on every
                        // recomposition (the series consensus runs the sub-genre classifier over the genre)
                        // M907 (issue #80): and worked out in the background
                        val subs = if (hasSub) rememberDvrSubs(inCat, cat, Pair(subsToken, corpusReady)) else null
                        when {
                            hasSub && subs == null -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                androidx.compose.material3.CircularProgressIndicator()
                            }
                            hasSub && selSub == null -> {
                                val bySub = subs?.bySub.orEmpty()
                                val order = remember(bySub, cat) { DvrClassifier.subOrderFor(cat).filter { bySub.containsKey(it) } }
                                ArcFolderHeader(catLabel(cat))
                                ArcFolderGrid(order.map { sb -> Triple(sb, subLabel(sb), bySub[sb]?.size ?: 0) }, iconKeyFor = { sb -> cat + "|" + sb }) { selSub = it }
                            }
                            else -> {
                                val scope = if (hasSub) subs?.bySub?.get(selSub).orEmpty() else inCat
                                if (seriesLike && selSeries == null) {
                                    val seriesFolders = remember(scope) {
                                        val bySeries = subs?.seriesOf?.get(selSub) ?: scope.groupBy { DvrClassifier.seriesCanonicalTitle(it.title) }
                                        bySeries.keys.sortedBy { it.lowercase() }.map { t -> Triple(t, t, bySeries[t]?.size ?: 0) }
                                    }
                                    ArcFolderHeader(if (hasSub) subLabel(selSub ?: "") else catLabel(cat))
                                    ArcFolderGrid(seriesFolders, glyph = "\uD83D\uDCFA", iconKeyFor = { "series" }) { selSeries = it }
                                } else if (seriesLike) {
                                    val eps = remember(scope, selSeries) {
                                        (subs?.seriesOf?.get(selSub)?.let { it[selSeries].orEmpty() }
                                            ?: scope.filter { DvrClassifier.seriesCanonicalTitle(it.title) == selSeries })
                                            .sortedByDescending { it.start }
                                    }
                                    ArcRecGrid(eps, loaded, loader, context, progressTick)
                                } else {
                                    val sorted = remember(scope) { scope.sortedByDescending { it.start } }
                                    ArcRecGrid(sorted, loaded, loader, context, progressTick)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * MXB2/MXB4: the search field of the archive (TV and phone) — it looks like [TvSearchBar] (a field
 * without a keyboard until OK / a tap, then a real text field), and it leaves the editing for good:
 * - the keyboard closed (BACK while it is shown, its own hide key) = the editing ends;
 * - BACK with the keyboard hidden = the editing ends (TV: the field keeps the focus; phone: the
 *   focus is cleared, so the keyboard does not come back when the field is recomposed or the window
 *   regains its focus);
 * - TV: ENTER or the Search key end the editing and go to the first result through
 *   [onToResults] (false = no result there / not right now: the field keeps the focus); DOWN from
 *   the field when not editing does the same, and DOWN while editing too when no soft keyboard is
 *   shown (MXS1: a shown keyboard takes the D-pad keys itself, they never reach the app);
 * - [closeSignal] changed (phone: another view of the archive opened) = the editing ends.
 * While editing the field itself (the outer box) stays the parent focus target of the text field,
 * so ending the editing hands the focus to it without a moment with no focus at all.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ArcSearchField(
    query: String,
    placeholder: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
    tv: Boolean,
    onToResults: () -> Boolean = { false },
    closeSignal: Any? = null
) {
    var editing by remember { mutableStateOf(false) }
    var value by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(query)) }
    // the query changed from outside (cleared by the X or BACK) -> the text field follows it
    val shown = if (value.text == query) value
        else androidx.compose.ui.text.input.TextFieldValue(query, androidx.compose.ui.text.TextRange(query.length))
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    fun start() {
        value = androidx.compose.ui.text.input.TextFieldValue(query, androidx.compose.ui.text.TextRange(query.length))
        editing = true
    }
    fun finish(toResults: Boolean) {
        if (!editing) return
        keyboard?.hide()
        // the focus moves while the text field is still there, then the text field goes
        val moved = toResults && onToResults()
        if (!moved) {
            if (tv) runCatching { focusRequester.requestFocus() } else focusManager.clearFocus()
        }
        editing = false
    }
    // the keyboard was shown for this editing and is hidden now -> the editing is over
    val imeVisible = WindowInsets.isImeVisible
    var imeSeen by remember { mutableStateOf(false) }
    LaunchedEffect(editing, imeVisible) {
        if (!editing) imeSeen = false
        else if (imeVisible) imeSeen = true
        else if (imeSeen) finish(toResults = false)
    }
    LaunchedEffect(closeSignal) { if (editing) finish(toResults = false) }

    val modern = isModernUi()
    val shape = if (modern) RoundedCornerShape(999.dp) else RoundedCornerShape(4.dp)
    val bg = if (modern) {
        if (isLightTheme()) MaterialTheme.colorScheme.surfaceContainerLowest
        else MaterialTheme.colorScheme.surfaceContainer
    } else androidx.compose.ui.graphics.Color.Transparent
    val borderColor = if (modern) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.outline
    val clear = androidx.compose.ui.graphics.Color.Transparent
    // one modifier chain in both states (only the values change), so the focus target stays the same node
    Box(
        modifier = modifier
            .focusRequester(focusRequester)
            .onPreviewKeyEvent { e ->
                val k = e.nativeKeyEvent
                val down = k.action == android.view.KeyEvent.ACTION_DOWN
                if (editing) {
                    when (k.keyCode) {
                        android.view.KeyEvent.KEYCODE_BACK -> { if (down) finish(toResults = false); true }
                        android.view.KeyEvent.KEYCODE_ENTER,
                        android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> if (!tv) false else { if (down) finish(toResults = true); true }
                        // MXS1: with a soft keyboard shown the D-pad goes to the keyboard window and never
                        // gets here; with no keyboard shown (a remote / hardware key input) DOWN leaves
                        // the field to the first result, LEFT/RIGHT stay with the text field (caret)
                        android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (!tv || imeVisible) false else { if (down) finish(toResults = true); true }
                        else -> false
                    }
                } else when (k.keyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (!tv) false else { if (down) onToResults(); true }
                    android.view.KeyEvent.KEYCODE_DPAD_UP -> true   // as in TvSearchBar: UP stays in the field
                    else -> false
                }
            }
            .dpadFocusable(shape)
            .heightIn(min = if (editing) 0.dp else 56.dp)
            .clip(if (editing) androidx.compose.ui.graphics.RectangleShape else shape)
            .background(if (editing) clear else bg)
            .clickable { if (!editing) start() }
            .border(1.dp, if (editing) clear else borderColor, shape)
            .padding(if (editing) 0.dp else 16.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        if (editing) {
            val imeFocus = remember { FocusRequester() }
            var hadFocus by remember { mutableStateOf(false) }
            androidx.compose.material3.OutlinedTextField(
                value = shown,
                onValueChange = { v -> value = v; if (v.text != query) onQueryChange(v.text) },
                singleLine = true,
                shape = if (modern) RoundedCornerShape(999.dp) else androidx.compose.material3.OutlinedTextFieldDefaults.shape,
                label = { Text(placeholder) },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                    onDone = { finish(toResults = true) }, onSearch = { finish(toResults = true) }),
                modifier = Modifier.fillMaxWidth()
                    .focusRequester(imeFocus)
                    // the focus went elsewhere (a touch, a move out) -> the editing is over
                    .onFocusChanged { st -> if (st.isFocused) hadFocus = true else if (hadFocus) editing = false }
            )
            LaunchedEffect(Unit) { runCatching { imeFocus.requestFocus() } }
        } else {
            Text(
                if (query.isBlank()) placeholder else query,
                color = if (query.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}

@Composable
private fun ColumnScope.ArcRecGrid(list: List<DvrEntry>, loaded: DvrState.Loaded, loader: coil.ImageLoader, context: Context, progressTick: Int,
                                   /** M728: a running recording plays from the start (playDvrFile). */
                                   onPlay: ((DvrEntry) -> Unit)? = null,
                                   autoFocus: Boolean = true,
                                   /** M792: tiles to the previous/next page before and after the recordings. */
                                   prevPage: ArcPageLink? = null,
                                   nextPage: ArcPageLink? = null,
                                   /** MXB2: attached to the first recording tile. */
                                   firstFocus: FocusRequester? = null,
                                   gridState: androidx.compose.foundation.lazy.grid.LazyGridState =
                                       androidx.compose.foundation.lazy.grid.rememberLazyGridState(),
                                   /** MXB2: UP from a tile of the first row (instead of the default move). */
                                   onUpFromTop: (() -> Unit)? = null) {
    // M740 (audit B11): the first card takes the focus ONCE, when the grid appears — not again
    // whenever a refresh or the Recent re-order puts another recording first
    val grabbed = remember { mutableStateOf(!autoFocus) }
    var focused by remember { mutableStateOf<DvrEntry?>(null) }
    var infoEntry by remember { mutableStateOf<DvrEntry?>(null) }
    val upFromTop = onUpFromTop
    val recNow = rememberRecNow(loaded.recording)   // MXR1
    LazyVerticalGrid(GridCells.Fixed(4), Modifier.fillMaxWidth().weight(1f).padding(8.dp), state = gridState) {
        if (prevPage != null) item(key = "_pgprev") { ArcPageTile(prevPage, forward = false) }
        items(list.size, key = { i -> recKey(list[i], i) }) { i ->   // M831
            val e = list[i]
            val topRow = upFromTop != null && i + (if (prevPage != null) 1 else 0) < 4
            // M514-fix: the recordings grid as well — after picking a date, focus should land
            // on the first programme, not hop back to "Recently watched"
            Box(Modifier.arcAutoFocus(!grabbed.value && e.uuid == list.firstOrNull()?.uuid) { grabbed.value = true }
                .then(if (firstFocus != null && i == 0) Modifier.focusRequester(firstFocus) else Modifier)
                .then(if (topRow && upFromTop != null) Modifier.onPreviewKeyEvent { ev ->
                    val k = ev.nativeKeyEvent
                    if (k.keyCode != android.view.KeyEvent.KEYCODE_DPAD_UP) false
                    else { if (k.action == android.view.KeyEvent.ACTION_DOWN) upFromTop(); true }
                } else Modifier)) {
                ArcRecCard(e, loaded.channelPicons[e.channelName], loader, context, progressTick,
                    onFocus = { focused = e }, onClick = { if (onPlay != null) onPlay(e) else playDvr(context, e) }, onLong = { infoEntry = e },
                    recNow = recNow)
                DownloadBadge(e.uuid, Modifier.align(Alignment.TopEnd))   // M802 (issue #36)
            }
        }
        if (nextPage != null) item(key = "_pgnext") { ArcPageTile(nextPage, forward = true) }
    }
    // M831: looked up when the focus or the list changes, not on every recomposition
    val f = remember(list, focused) { if (focused != null && list.contains(focused)) focused else list.firstOrNull() }
    f?.let { ArcDetail(it) }
    infoEntry?.let { ent -> ArcInfoDialog(ent) { infoEntry = null } }
}


/**
 * MXD1: one level of "By folder" — the sub-folders first, then the recordings stored right in the
 * folder, as the same cards with the same OK / long OK as in [ArcRecGrid]. The strip below
 * describes the focused tile: a folder (name, how much is in it) or a recording.
 * MXE1: [focusName] = the sub-folder BACK came out of — the grid opens scrolled to its tile and
 * that tile takes the focus; null (a level opened downward) = the first tile, at the top.
 */
@Composable
private fun ColumnScope.ArcFolderLevel(folder: DvrFolder, loaded: DvrState.Loaded, loader: coil.ImageLoader, context: Context, progressTick: Int,
                                       focusName: String?, onOpen: (String) -> Unit) {
    val dirs = folder.folders
    val list = folder.entries
    // the first tile takes the focus once, when the level appears (as in ArcRecGrid, M740)
    val grabbed = remember { mutableStateOf(false) }
    // MXE1: the tile to start on, fixed when the level appears. The folder tiles are the first
    // items of the grid (the heading and the summary are outside it), so their index is the item index.
    val startIdx = remember { if (focusName == null) 0 else dirs.indexOfFirst { it.name == focusName }.coerceAtLeast(0) }
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState(initialFirstVisibleItemIndex = startIdx)
    var focusedDir by remember { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf<DvrEntry?>(null) }
    var infoEntry by remember { mutableStateOf<DvrEntry?>(null) }
    val recNow = rememberRecNow(loaded.recording)   // MXR1
    LazyVerticalGrid(GridCells.Fixed(4), Modifier.fillMaxWidth().weight(1f).padding(8.dp), state = gridState) {
        items(dirs.size, key = { i -> "_dir|" + dirs[i].name }) { i ->
            val d = dirs[i]
            val auto = Modifier.arcAutoFocus(!grabbed.value && i == startIdx, onRequested = { grabbed.value = true })
            Box(auto.onFocusChanged { st -> if (st.hasFocus) { focusedDir = d.name; focused = null } }) {
                ArcFolderCard("\uD83D\uDCC1", d.name, d.total, iconKey = "folders", onClick = { onOpen(d.name) })
            }
        }
        // the recordings start on a row of their own
        if (dirs.isNotEmpty() && list.isNotEmpty()) item(key = "_sep", span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(4.dp)) }
        items(list.size, key = { i -> recKey(list[i], i) }) { i ->
            val e = list[i]
            Box(Modifier.arcAutoFocus(!grabbed.value && dirs.isEmpty() && i == 0, onRequested = { grabbed.value = true })) {
                ArcRecCard(e, loaded.channelPicons[e.channelName], loader, context, progressTick,
                    onFocus = { focused = e }, onClick = { playDvr(context, e) }, onLong = { infoEntry = e },
                    recNow = recNow)
                DownloadBadge(e.uuid, Modifier.align(Alignment.TopEnd))
            }
        }
    }
    val f = remember(list, focused) { focused?.takeIf { list.contains(it) } }
    val dir: DvrFolder? = remember(dirs, focusedDir) { dirs.firstOrNull { it.name == focusedDir } ?: dirs.firstOrNull() }
    val first = list.firstOrNull()
    if (f != null) {
        ArcDetail(f)
    } else if (dir != null) {
        ArcFolderDetail(dir)
    } else if (first != null) {
        ArcDetail(first)
    }
    infoEntry?.let { ent -> ArcInfoDialog(ent) { infoEntry = null } }
}

/** MXD1: the strip below the grid for a focused folder — everything in it and below counts. */
@Composable
private fun ArcFolderDetail(f: DvrFolder) {
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Text(f.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val size = if (f.totalSize > 0) "  \u00B7  " + DownloadStore.fmtSize(f.totalSize) else ""
        Text(stringResource(R.string.dvr_folder) + "  \u00B7  " + stringResource(R.string.dvr_rec_count, f.total) + size,
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.dvr_folder_hint), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * M514: the first tile of a new grid requests focus right when it is created.
 *
 * When the user picks a folder, the old grid disappears together with the element that
 * held focus. Compose then searches for it from the start of the tree and finds "Recently
 * watched" in the left rail — which was visible as a brief flicker. Requesting focus
 * only from an outer LaunchedEffect is too late (the flicker has already happened); the tile
 * itself must request it in the very composition in which it appears.
 */
@Composable
private fun Modifier.arcAutoFocus(active: Boolean, onRequested: () -> Unit = {}): Modifier {
    if (!active) return this
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { fr.requestFocus() }; onRequested() }
    return this.focusRequester(fr)
}

@Composable
private fun ColumnScope.ArcChannelGrid(channels: List<String>, entries: List<DvrEntry>, loaded: DvrState.Loaded, loader: coil.ImageLoader, context: Context,
                                       /** M801: false = the counts are not known (the archive paged). */
                                       counts: Boolean = true, onClick: (String) -> Unit) {
    // M831: one pass over the archive (it was counted again for every channel card shown)
    val perChannel = remember(entries, counts) {
        if (counts) entries.groupingBy { it.channelName }.eachCount() else emptyMap()
    }
    LazyVerticalGrid(GridCells.Fixed(4), Modifier.fillMaxWidth().weight(1f).padding(8.dp)) {
        gridItems(channels, key = { it }) { ch ->
            Box(Modifier.arcAutoFocus(ch == channels.firstOrNull())) {   // M514
                ArcChannelCard(ch, loaded.channelPicons[ch], if (counts) perChannel[ch] ?: 0 else null, loader, context) { onClick(ch) }
            }
        }
    }
}

@Composable
private fun ColumnScope.ArcFolderGrid(
    items: List<Triple<String, String, Int>>,
    glyph: String = "\uD83D\uDCC1",
    iconKeyFor: ((String) -> String)? = null,
    onClick: (String) -> Unit
) {
    LazyVerticalGrid(GridCells.Fixed(4), Modifier.fillMaxWidth().weight(1f).padding(8.dp)) {
        gridItems(items, key = { it.first }) { tr ->
            Box(Modifier.arcAutoFocus(tr.first == items.firstOrNull()?.first)) {   // M514
                ArcFolderCard(glyph, tr.second, tr.third, iconKey = iconKeyFor?.invoke(tr.first)) { onClick(tr.first) }
            }
        }
    }
}

/** A folder card of the modern archive: a coloured icon chip + a bold name + a count badge + an arrow. */
@Composable
private fun ModernFolderRow(
    label: String,
    sub: String,
    iconKey: String,
    leading: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val light = isLightTheme()
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (light) cs.surfaceContainerLowest else cs.surfaceContainer)
            .border(1.dp, cs.outlineVariant, RoundedCornerShape(18.dp))
            .dpadFocusable(RoundedCornerShape(18.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leading != null) {
            leading()
        } else {
            val chip = mgChipFor(iconKey)
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(12.dp))
                    .background(androidx.compose.ui.graphics.Color(if (light) chip.bgL else chip.bgD)),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    mgIconFor(iconKey), contentDescription = null,
                    tint = androidx.compose.ui.graphics.Color(if (light) chip.fgL else chip.fgD),
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Text(
            label, Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = cs.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier.clip(RoundedCornerShape(14.dp))
                .background(if (light) cs.surfaceContainer else cs.surfaceContainerHigh)
                .padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Text(
                sub,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = cs.onSurfaceVariant,
                maxLines = 1
            )
        }
        Text(
            "  \u203A",
            style = MaterialTheme.typography.titleMedium,
            color = cs.onSurfaceVariant.copy(alpha = 0.6f)
        )
    }
}

@Composable
private fun ArcFolderHeader(text: String) {
    if (isModernUi()) {
        Text(text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
        return
    }
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
}

@Composable
private fun ArcFolderCard(glyph: String, label: String, count: Int, iconKey: String? = null, onClick: () -> Unit) {
    if (isModernUi() && iconKey != null) {
        // A modern tile (M321): the chip top left, a bold name, a count badge
        val cs = MaterialTheme.colorScheme
        val light = isLightTheme()
        val chip = mgChipFor(iconKey)
        Column(
            Modifier.padding(6.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(if (light) cs.surfaceContainerLowest else cs.surfaceContainer)
                .border(1.dp, cs.outlineVariant, RoundedCornerShape(16.dp))
                .dpadFocusable(RoundedCornerShape(16.dp))
                .clickable { onClick() }
                .padding(12.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.Start
        ) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(11.dp))
                    .background(androidx.compose.ui.graphics.Color(if (light) chip.bgL else chip.bgD)),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    mgIconFor(iconKey), contentDescription = null,
                    tint = androidx.compose.ui.graphics.Color(if (light) chip.fgL else chip.fgD),
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(label, color = cs.onSurface, style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            Box(
                Modifier.clip(RoundedCornerShape(10.dp))
                    .background(if (light) cs.surfaceContainer else cs.surfaceContainerHigh)
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text("$count", color = cs.onSurfaceVariant,
                    fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall)
            }
        }
        return
    }
    Column(
        Modifier.padding(6.dp).dpadFocusable(RoundedCornerShape(10.dp)).clickable { onClick() }
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
            .padding(12.dp).fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(glyph, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(6.dp))
        Text(label, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text("$count", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ArcInfoDialog(e: DvrEntry, onDismiss: () -> Unit) {
    val desc = e.dispDescription.ifBlank { e.dispSubtitle }
    // Close only after a new full press of OK (a fresh DOWN with repeatCount==0). The tail of a long OK (the release) is ignored.
    var sawFreshDown by remember { mutableStateOf(false) }
    // M498: the Surface swallows all keys (OK closes the dialog), so a focusable
    // button never gets to them. The delete item is therefore selected with the DOWN ARROW
    // and confirmed with OK — the same as the info overlay in the player.
    // M802 (issue #36): the selection moves over the download actions and then the delete item
    // (0 = none: OK closes)
    var sel by remember { mutableStateOf(0) }
    val dlActs = downloadActions(e)
    // M828: optional "Search on ČSFD / IMDb" — two more items between the downloads and the
    // delete item (-1 = not offered: the setting is off or the box has no browser)
    val ctx = LocalContext.current
    val search = rememberProgrammeSearch(e.title)
    val csfdIdx = if (search != null) dlActs.size + 1 else -1
    val imdbIdx = if (search != null) dlActs.size + 2 else -1
    val searchCount = if (search != null) 2 else 0
    val csfdLabel = stringResource(R.string.search_on_csfd)
    val imdbLabel = stringResource(R.string.search_on_imdb)
    val delIdx = if (DvrDeleteRequest.allowed) dlActs.size + searchCount + 1 else -1
    val selCount = dlActs.size + searchCount + (if (DvrDeleteRequest.allowed) 1 else 0)
    val delSel = delIdx > 0 && sel == delIdx
    val fr = remember { FocusRequester() }
    Dialog(onDismissRequest = onDismiss) {
        androidx.compose.material3.Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth()
                .focusRequester(fr)
                .focusable()
                .onKeyEvent { ev ->
                    val k = ev.nativeKeyEvent
                    // M498: the arrows toggle the selection of the delete item
                    if (k.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) {
                        if (k.action == android.view.KeyEvent.ACTION_DOWN && sel < selCount) sel++
                        return@onKeyEvent true
                    }
                    if (k.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP) {
                        if (k.action == android.view.KeyEvent.ACTION_DOWN && sel > 0) sel--
                        return@onKeyEvent true
                    }
                    // M828: the two search items sit side by side — left/right moves between them
                    if (k.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT && sel == csfdIdx) {
                        if (k.action == android.view.KeyEvent.ACTION_DOWN) sel = imdbIdx
                        return@onKeyEvent true
                    }
                    if (k.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT && sel == imdbIdx) {
                        if (k.action == android.view.KeyEvent.ACTION_DOWN) sel = csfdIdx
                        return@onKeyEvent true
                    }
                    val ok = k.keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                        k.keyCode == android.view.KeyEvent.KEYCODE_ENTER ||
                        k.keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
                    if (!ok) return@onKeyEvent false
                    when (k.action) {
                        android.view.KeyEvent.ACTION_DOWN -> { if (k.repeatCount == 0) sawFreshDown = true; true }
                        android.view.KeyEvent.ACTION_UP -> {
                            if (sawFreshDown) {
                                // M498: OK on the selected item = delete, otherwise close
                                val s = sel
                                onDismiss()
                                if (s in 1..dlActs.size) dlActs[s - 1].run()
                                else if (search != null && s == csfdIdx) ProgrammeSearchLinks.open(ctx, search.csfdUrl)   // M828
                                else if (search != null && s == imdbIdx) ProgrammeSearchLinks.open(ctx, search.imdbUrl)   // M828
                                else if (s == delIdx) DvrDeleteRequest.ask(e)
                            }
                            true
                        }
                        else -> false
                    }
                }
        ) {
            Column(Modifier.padding(20.dp)) {
                Text(e.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(e.channelName + "  \u00B7  " + formatDateFull(e.start) + "  \u00B7  " + formatTimeHm(e.start),
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
                // M828: the search items take some of the description's height, so the dialog still fits a TV screen
                Column(Modifier.heightIn(max = if (search != null) 240.dp else 300.dp).verticalScroll(rememberScrollState())) {
                    Text(if (desc.isNotBlank()) desc else "\u2014", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface)
                }
                // M802 (issue #36): download / pause / cancel / delete from the device
                dlActs.forEachIndexed { i, a ->
                    Spacer(Modifier.height(if (i == 0) 12.dp else 4.dp))
                    Text(
                        a.label,
                        color = if (a.destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (sel == i + 1) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                                else androidx.compose.ui.graphics.Color.Transparent
                            )
                            .clickable { onDismiss(); a.run() }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
                // M828: "More about the programme" — search on ČSFD / IMDb in the system browser;
                // selectable items like the ones above (the selection draws itself)
                if (search != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.search_links_heading),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 14.dp)
                    )
                    Row {
                        listOf(
                            Triple(csfdIdx, csfdLabel, search.csfdUrl),
                            Triple(imdbIdx, imdbLabel, search.imdbUrl)
                        ).forEach { (idx, label, url) ->
                            Text(
                                label,
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (sel == idx) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                                        else androidx.compose.ui.graphics.Color.Transparent
                                    )
                                    .clickable { onDismiss(); ProgrammeSearchLinks.open(ctx, url) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
                // M483: deleting from the TV archive — down arrow onto the button, OK confirms
                if (DvrDeleteRequest.allowed) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.dvr_delete_button),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            // M498: the selection draws itself — focus does not work here
                            .background(
                                if (delSel) MaterialTheme.colorScheme.error.copy(alpha = 0.18f)
                                else androidx.compose.ui.graphics.Color.Transparent
                            )
                            .clickable { onDismiss(); DvrDeleteRequest.ask(e) }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    // M498: the hint depends on what OK will actually do
                    if (delSel) stringResource(R.string.dvr_delete_button) + "  (OK)"
                    else if (sel in 1..dlActs.size) dlActs[sel - 1].label + "  (OK)"
                    else if (sel == csfdIdx) csfdLabel + "  (OK)"   // M828
                    else if (sel == imdbIdx) imdbLabel + "  (OK)"   // M828
                    else stringResource(R.string.close) + "  (OK)",
                    color = if (delSel) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.End))
            }
        }
    }
    LaunchedEffect(Unit) { fr.requestFocus() }
}

/**
 * M530: the refresh button in the top right corner of the archive.
 *
 * Its look follows the chosen interface, so that it does not stand out from the whole:
 *  - MODERN: a rounded card with a coloured icon chip, like the items in the left rail
 *  - CLASSIC: a flat outline, like the other classic controls
 */
@Composable
private fun ArcReloadButton(loading: Boolean = false, onClick: () -> Unit) {   // M589
    var focused by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val modern = isModernUi()
    val light = isLightTheme()
    val shape = RoundedCornerShape(if (modern) 13.dp else 8.dp)
    Row(
        Modifier
            .padding(end = 20.dp)
            .clip(shape)
            .background(
                when {
                    focused && modern -> cs.primaryContainer.copy(alpha = if (light) 0.45f else 0.5f)
                    focused -> cs.primary.copy(alpha = 0.22f)
                    modern -> cs.surfaceVariant.copy(alpha = if (light) 0.35f else 0.25f)
                    else -> androidx.compose.ui.graphics.Color.Transparent
                }
            )
            .then(
                // classic mode: an outline instead of a fill
                if (!modern) Modifier.border(
                    1.dp,
                    if (focused) cs.primary else cs.outline.copy(alpha = 0.5f),
                    shape
                ) else Modifier
            )
            // MXA3: one focus target only — the one of clickable. With focusable() in front of it there
            // were two, one inside the other: OK on the outer one moved the focus into the inner one
            // and the highlight (drawn for the outer one) went out while the focus stayed in the button.
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (loading) {   // M589: visible progress on TV as well
            androidx.compose.material3.CircularProgressIndicator(
                modifier = Modifier.size(if (modern) 26.dp else 18.dp), strokeWidth = 2.dp
            )
        } else if (modern) {
            // an icon chip as in the left rail
            val chip = mgChipFor("dates")
            Box(
                Modifier.size(26.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(androidx.compose.ui.graphics.Color(if (light) chip.bgL else chip.bgD)),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    Icons.Default.Refresh, contentDescription = null,
                    tint = androidx.compose.ui.graphics.Color(if (light) chip.fgL else chip.fgD),
                    modifier = Modifier.size(16.dp)
                )
            }
        } else {
            androidx.compose.material3.Icon(
                Icons.Default.Refresh, contentDescription = null,
                tint = if (focused) cs.primary else cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.dvr_reload),
            color = if (focused) cs.primary else cs.onSurface,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleSmall
        )
    }
}

@Composable
private fun ArcRailItem(label: String, count: Int?, selected: Boolean, iconKey: String? = null, onClick: () -> Unit) {
    if (isModernUi() && iconKey != null) {
        // Modern rail (M321): a card with a coloured icon chip and a count badge
        val cs = MaterialTheme.colorScheme
        val light = isLightTheme()
        val chip = mgChipFor(iconKey)
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(
                    if (selected) cs.primaryContainer.copy(alpha = if (light) 0.45f else 0.5f)
                    else if (light) cs.surfaceContainerLowest else cs.surfaceContainer
                )
                .border(
                    if (selected) 1.5.dp else 1.dp,
                    if (selected) cs.primary else cs.outlineVariant,
                    RoundedCornerShape(13.dp)
                )
                .dpadFocusable(RoundedCornerShape(13.dp))
                .clickable { onClick() }
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(32.dp).clip(RoundedCornerShape(9.dp))
                    .background(androidx.compose.ui.graphics.Color(if (light) chip.bgL else chip.bgD)),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    mgIconFor(iconKey), contentDescription = null,
                    tint = androidx.compose.ui.graphics.Color(if (light) chip.fgL else chip.fgD),
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(label, Modifier.weight(1f),
                color = if (selected) cs.primary else cs.onSurface,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (count != null) {
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier.clip(RoundedCornerShape(11.dp))
                        .background(if (light) cs.surfaceContainer else cs.surfaceContainerHigh)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text("$count", color = cs.onSurfaceVariant,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().dpadFocusable(RoundedCornerShape(8.dp)).clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, Modifier.weight(1f),
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count != null) Text("$count", color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * MXR1: what the archive knows about the recordings running right now — the uuids of the
 * "Recording now" section (DvrState.Loaded.recording, Tvh.fetchDvrInProgress) and a clock that
 * moves every 30 s while any recording runs. One clock per screen / grid; only the cards of the
 * running recordings read it, so only they redraw.
 */
private class RecNow(val uuids: Set<String>, val nowSec: androidx.compose.runtime.State<Long>) {
    fun isOn(e: DvrEntry): Boolean = e.uuid in uuids || e.isRecordingNow
}

/** MXR1: the phone archive provides it around its lists (DvrContent); null = no running recordings known. */
private val LocalRecNow = androidx.compose.runtime.compositionLocalOf<RecNow?> { null }

@Composable
private fun rememberRecNow(recording: List<DvrEntry>): RecNow {
    val uuids = remember(recording) { recording.mapTo(HashSet()) { it.uuid } }
    val running = uuids.isNotEmpty()
    val now = androidx.compose.runtime.produceState(System.currentTimeMillis() / 1000, running) {
        value = System.currentTimeMillis() / 1000
        while (running) {
            kotlinx.coroutines.delay(30_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    return remember(uuids, now) { RecNow(uuids, now) }
}

/** MXR1: how much of the programme is recorded so far (scheduled start/stop), 0..1. */
@Composable
private fun recFraction(e: DvrEntry, rn: RecNow?): Float {
    val now = rn?.nowSec?.value ?: (System.currentTimeMillis() / 1000)
    val len = e.stop - e.start
    if (len <= 0) return 0f
    return ((now - e.start).toFloat() / len.toFloat()).coerceIn(0f, 1f)
}

/** MXR1: the red line of a running recording — the size and shape of the "partly watched" line. */
@Composable
private fun RecProgressBar(fraction: Float, modifier: Modifier) {
    val red = androidx.compose.ui.graphics.Color(0xFFE53935)
    LinearProgressIndicator(
        progress = { fraction },
        modifier = modifier,
        color = red,
        trackColor = red.copy(alpha = 0.25f)
    )
}

/** MXR1: the "● REC" pill of the programme guide (EpgGridScreen MgRecBadge, live) for the archive. */
@Composable
private fun RecPill(modifier: Modifier = Modifier) {
    val light = isLightTheme()
    val bg = if (light) androidx.compose.ui.graphics.Color(0xFFFDECEA) else androidx.compose.ui.graphics.Color(0xFF3A1D20)
    val fg = if (light) androidx.compose.ui.graphics.Color(0xFFC62828) else androidx.compose.ui.graphics.Color(0xFFEF8A88)
    Row(
        modifier.background(bg, RoundedCornerShape(9.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(6.dp)
                .background(androidx.compose.ui.graphics.Color(0xFFE53935), androidx.compose.foundation.shape.CircleShape)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            "REC",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = fg, maxLines = 1
        )
    }
}

@Composable
private fun ArcPicon(picon: String?, fallback: String, loader: coil.ImageLoader, context: Context) {
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center
    ) {
        if (picon != null) {
            coil.compose.AsyncImage(
                model = coil.request.ImageRequest.Builder(context).data(picon).build(),
                contentDescription = null, imageLoader = loader,
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(8.dp)
            )
        } else {
            Text(fallback.take(3).uppercase(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun ArcRecCard(e: DvrEntry, picon: String?, loader: coil.ImageLoader, context: Context, progressTick: Int,
                       onFocus: () -> Unit, onClick: () -> Unit, onLong: () -> Unit,
                       /** MXR1: the running recordings of the archive (null = none known). */
                       recNow: RecNow? = null) {
    val server = remember { Tvh.store.active() }
    val info = remember(e.uuid, progressTick, PlayPosSync.tick.value) { server?.let { WatchProgress.get(context, it.id, e.uuid, e.dvrId) } }
    val seen = info?.completed == true
    val recOn = recNow?.isOn(e) ?: e.isRecordingNow   // MXR1
    var longFired by remember { mutableStateOf(false) }
    Column(
        Modifier.padding(6.dp).onFocusChanged { if (it.isFocused) onFocus() }
            .dpadFocusable(RoundedCornerShape(10.dp))
            .onPreviewKeyEvent { ev ->
                val k = ev.nativeKeyEvent
                if (isMediaPlayKey(k.keyCode)) return@onPreviewKeyEvent handleMediaPlayKey(k) { onClick() }
                val ok = k.keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                        k.keyCode == android.view.KeyEvent.KEYCODE_ENTER ||
                        k.keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
                if (!ok) return@onPreviewKeyEvent false
                when (k.action) {
                    android.view.KeyEvent.ACTION_DOWN -> when (k.repeatCount) {
                        0 -> { longFired = false; false }          // let clickable keep tracking the short click
                        1 -> { longFired = true; onLong(); true }   // long OK -> info, consume
                        else -> true
                    }
                    android.view.KeyEvent.ACTION_UP -> if (longFired) { longFired = false; true } else false
                    else -> false
                }
            }
            .clickable { onClick() }.padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArcPicon(picon, e.channelName, loader, context)
            if (seen) {
                Box(Modifier.matchParentSize().clip(RoundedCornerShape(8.dp))
                    .background(androidx.compose.ui.graphics.Color(0x99000000)))
                androidx.compose.material3.Icon(
                    Icons.Default.CheckCircle, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.Center).size(34.dp)
                )
            }
            if (info != null && !seen && info.fraction > 0f) {
                LinearProgressIndicator(
                    progress = { info.fraction },
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            } else if (recOn && !seen) {
                // MXR1: a running recording that is not partly watched — how much is recorded so far
                RecProgressBar(recFraction(e, recNow),
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp))
            }
            if (recOn) RecPill(Modifier.align(Alignment.TopStart).padding(6.dp))   // MXR1
        }
        Spacer(Modifier.height(6.dp))
        Text(e.title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(formatDateFull(e.start) + "  \u00B7  " + formatTimeHm(e.start),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis)   // M425: the longer 12-hour time
    }
}

@Composable
private fun ArcChannelCard(name: String, picon: String?, count: Int?, loader: coil.ImageLoader, context: Context, onClick: () -> Unit) {
    Column(
        Modifier.padding(6.dp).dpadFocusable(RoundedCornerShape(10.dp)).clickable { onClick() }.padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ArcPicon(picon, name, loader, context)
        Spacer(Modifier.height(6.dp))
        Text(name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count != null) Text("$count", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ArcDetail(f: DvrEntry) {
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Text(f.title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(f.channelName + "  \u00B7  " + formatDateFull(f.start) + "  \u00B7  " + formatTimeHm(f.start),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
        val desc = f.dispDescription.ifBlank { f.dispSubtitle }
        if (desc.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(desc, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}


@Composable
private fun catLabel(key: String): String {
    val resId = when (key) {
        DvrClassifier.FILM -> R.string.cat_film
        DvrClassifier.SERIAL -> R.string.cat_series
        DvrClassifier.SPORT -> R.string.cat_sport
        DvrClassifier.NEWS -> R.string.cat_news
        DvrClassifier.SHOW -> R.string.cat_show
        DvrClassifier.CHILDREN -> R.string.cat_children
        DvrClassifier.MUSIC -> R.string.cat_music
        DvrClassifier.ARTS -> R.string.cat_arts
        DvrClassifier.DOCUMENTARY -> R.string.cat_documentary
        DvrClassifier.HOBBY -> R.string.cat_hobby
        else -> R.string.cat_other
    }
    return stringResource(resId)
}

private fun normalizeSearch(s: String): String {
    val sb = StringBuilder(s.length)
    for (c in s.lowercase()) {
        sb.append(
            when (c) {
                'á','ä','à','â' -> 'a'; 'č','ç' -> 'c'; 'ď' -> 'd'
                'é','ě','è','ê' -> 'e'; 'í','ì','î' -> 'i'; 'ĺ','ľ' -> 'l'
                'ň' -> 'n'; 'ó','ô','ö','ò' -> 'o'; 'ŕ','ř' -> 'r'
                'š','ś' -> 's'; 'ť' -> 't'; 'ú','ů','ü','ù' -> 'u'
                'ý' -> 'y'; 'ž','ź','ż' -> 'z'
                else -> c
            }
        )
    }
    return sb.toString()
}

/** Loads the corpus of titles from an asset and feeds it into DvrClassifier. Call once, on IO. */
private fun loadCorpusFromAssets(context: Context) {
    if (DvrClassifier.hasCorpus()) return
    try {
        val json = context.assets.open("title_genre_corpus.json")
            .bufferedReader().use { it.readText() }
        val titles = org.json.JSONObject(json).getJSONObject("titles")
        val code2cat = mapOf(
            "ak" to "mv_akcny", "ko" to "mv_komedia", "kr" to "mv_krimi",
            "dr" to "mv_drama", "sf" to "mv_scifi", "ro" to "mv_romantika",
            "ho" to "mv_horor", "do" to "mv_dobrodruzny", "an" to "mv_animovany",
            "hi" to "mv_historicky", "we" to "mv_western"
        )
        val map = HashMap<String, String>(titles.length() * 2)
        val keys = titles.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            code2cat[titles.getString(k)]?.let { map[k] = it }
        }
        DvrClassifier.setCorpus(map)
    } catch (_: Exception) {
    }
}

/** Loads the IMDb cache from filesDir/imdb_cache.json into ImdbLookup. */
private fun loadImdbCache(context: Context) {
    try {
        val f = java.io.File(context.filesDir, "imdb_cache.json")
        if (f.exists()) ImdbLookup.importJson(f.readText())
    } catch (_: Exception) {
    }
}

/** Saves the IMDb cache to disk. */
private fun saveImdbCache(context: Context) {
    try {
        java.io.File(context.filesDir, "imdb_cache.json").writeText(ImdbLookup.exportJson())
    } catch (_: Exception) {
    }
}
/** M707: profile uuid -> name (the server's default profile has an empty name); loaded while the pref is on. */
@Composable
private fun rememberProfileNames(server: sk.tvhclient.shared.model.TvhServer?, enabled: Boolean): Map<String, String> {
    var names by remember(server?.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(server?.id, enabled) {
        if (server == null || !enabled) return@LaunchedEffect
        names = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { Tvh.dvrConfigs(server).associate { it.uuid to it.name } }.getOrDefault(emptyMap())
        }
    }
    return names
}

/** M707: the recordings grouped by their DVR profile, the biggest group first. */
private fun groupByProfile(entries: List<DvrEntry>): List<Pair<String, List<DvrEntry>>> =
    entries.groupBy { it.configId }.toList().sortedByDescending { it.second.size }

/** M707: the name shown for a profile; a profile the server no longer has = "Unknown profile". */
@Composable
private fun profileLabel(id: String, names: Map<String, String>): String {
    val n = names[id]
    return when {
        n == null && names.isEmpty() && id.isNotBlank() ->
            stringResource(R.string.dvr_profile_unknown) + " (" + id.take(8) + ")"   // names not loaded (yet)
        n == null -> stringResource(R.string.dvr_profile_unknown)
        n.isBlank() -> stringResource(R.string.timers_profile_default)
        else -> n
    }
}


// ---------------- M792: the archive paged ----------------

/** The page of "All recordings" on the phone: [list] null = the first page is still loading. */
private class ArchivePager(
    val index: Int,
    val pages: Int,
    val total: Int,
    val list: List<DvrEntry>?,
    val onGo: (Int) -> Unit
)

/** A tile in the TV grid that turns the page ([range] = the recordings it leads to). */
private class ArcPageLink(val label: String, val range: String, val onClick: () -> Unit)

@Composable
private fun ArcPageTile(link: ArcPageLink, forward: Boolean) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(if (isModernUi()) 16.dp else 10.dp)
    Column(
        Modifier.padding(6.dp).dpadFocusable(shape).clickable { link.onClick() }
            .background(cs.surfaceVariant.copy(alpha = 0.4f), shape)
            .padding(horizontal = 12.dp, vertical = 26.dp).fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(if (forward) "\u203A" else "\u2039", color = cs.primary, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(link.label, color = cs.onSurface, style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(link.range, color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

/** The pager in the heading of the TV archive: previous, "Page 3 of 440", next. */
@Composable
private fun ArcPager(index: Int, pages: Int, onPrev: () -> Unit, onNext: () -> Unit) {
    Row(Modifier.padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        ArcPagerButton("\u2039", enabled = index > 0, onClick = onPrev)
        Text(
            stringResource(R.string.arch_page_of, index + 1, pages),
            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = 14.dp)
        )
        ArcPagerButton("\u203A", enabled = index < pages - 1, onClick = onNext)
    }
}

/** Stays focusable at the first/last page (losing the focus there would throw it to the rail); it just does nothing. */
@Composable
private fun ArcPagerButton(glyph: String, enabled: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(if (isModernUi()) 13.dp else 8.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (focused) cs.primary.copy(alpha = 0.22f) else cs.surfaceVariant.copy(alpha = 0.3f))
            .then(if (focused) Modifier.border(2.dp, cs.primary, shape) else Modifier)
            .onFocusChanged { focused = it.isFocused }   // MXA3: one focus target, see ArcReloadButton
            .clickable { if (enabled) onClick() }
            .padding(horizontal = 16.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(glyph,
            color = if (!enabled) cs.onSurface.copy(alpha = 0.3f) else if (focused) cs.primary else cs.onSurface,
            fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
    }
}

/** The bar with the pages under "All recordings" on the phone. */
@Composable
private fun PhonePagerBar(pager: ArchivePager) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(cs.surfaceVariant.copy(alpha = 0.35f)).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        androidx.compose.material3.OutlinedButton(
            onClick = { pager.onGo(pager.index - 1) }, enabled = pager.index > 0
        ) { Text("\u2039 " + stringResource(R.string.arch_prev), maxLines = 1) }
        Text(
            "${pager.index + 1} / ${pager.pages}",
            color = cs.onSurface, fontWeight = FontWeight.SemiBold,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.weight(1f)
        )
        androidx.compose.material3.Button(
            onClick = { pager.onGo(pager.index + 1) }, enabled = pager.index < pager.pages - 1
        ) { Text(stringResource(R.string.arch_next) + " \u203A", maxLines = 1) }
    }
}

/**
 * A section that needs the whole archive was opened while only a part of it is loaded
 * (DvrViewModel.ensureFull). A failed load is reported after a moment; Refresh tries again.
 */
@Composable
private fun WholeArchiveLoading(refreshing: Boolean, modifier: Modifier = Modifier) {
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(refreshing) {
        if (refreshing) failed = false else { kotlinx.coroutines.delay(1500); failed = true }
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
        if (!failed) {
            androidx.compose.material3.CircularProgressIndicator()
            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.arch_loading_all), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text(stringResource(R.string.load_error), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
