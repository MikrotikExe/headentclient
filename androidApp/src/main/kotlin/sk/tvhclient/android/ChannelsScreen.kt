package sk.tvhclient.android

import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Voicemail
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.scale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.CalendarViewDay
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import coil.request.ImageRequest
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.ChannelRow

@Composable
fun ChannelsScreen(vm: ChannelsViewModel = viewModel(), resetSignal: Int = 0, onGoToNav: () -> Unit = {},
                   /** MXS2 (phone): BACK from a grid opened from the Home screen goes back to Home. */
                   onGridBackHome: (() -> Unit)? = null) {
    val state by vm.state.collectAsState()
    val query by vm.query.collectAsState()
    val epgMap by vm.epgMap.collectAsState()
    val viewMode by vm.viewMode.collectAsState()
    var viewMenu by remember { mutableStateOf(false) }
    var selectedTag by remember { mutableStateOf<String?>(null) } // tag uuid or null = all
    // M505: the last group choice is restored (it is set below, once the serverId is known)
    var tagRestored by remember { mutableStateOf(false) }
    var favOnly by remember { mutableStateOf(false) }
    var epgFor by remember { mutableStateOf<ChannelRow?>(null) }
    var contextRow by remember { mutableStateOf<ChannelRow?>(null) }
    var favTick by remember { mutableStateOf(0) }
    // M723 (issue #7): favourites changed elsewhere (the home row, the player) -> the list refreshes in place
    val favRev by Favorites.revision.collectAsState()
    LaunchedEffect(favRev) { if (favRev > 0) favTick++ }
    var lockTick by remember { mutableStateOf(0) }
    var hiddenTick by remember { mutableStateOf(0) }
    // For a locked channel / settings: the action performed after the correct PIN
    var pinAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    // EPG key on the remote -> open the TV guide (the grid). Derived directly from
    // the signal (not via a delayed LaunchedEffect), so that the list does not flash.
    val epgSignal by TabController.epgGrid
    // baseline: on a fresh entry the grid does not open; on a cold start from
    // the player (epgFromPlayer, the signal already incremented in onCreate) it does
    var epgDismissedGen by remember {
        mutableStateOf(
            if (TabController.epgFromPlayer || TabController.epgColdOpen) TabController.epgGrid.value - 1
            else TabController.epgGrid.value
        )
    }
    androidx.compose.runtime.SideEffect { TabController.consumeEpgColdOpen() }   // M827
    val showGrid = epgSignal > epgDismissedGen
    // when returning to the player we leave the grid displayed (so the list does not flash)
    // and hide it only once MainActivity comes back to the foreground (after the player closes)
    var pendingGridDismiss by remember { mutableStateOf(false) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && pendingGridDismiss) {
                epgDismissedGen = epgSignal
                pendingGridDismiss = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    // Shared DvrViewModel — we know which channels are currently recording
    val dvrVm: DvrViewModel = viewModel()
    // M587: radio as another group in the TV guide grid (shared VM, activity scope)
    val raVm: RadioViewModel = viewModel()
    val raState by raVm.state.collectAsState()
    val dvrState by dvrVm.state.collectAsState()
    // We match the recording indicator to a channel by UUID (not by name) — otherwise it would
    // light up on all of them with duplicate names/LCNs (e.g. the regional "ITV1 HD" 103).
    // The name is only a fallback for old servers without a UUID in the DVR entry.
    val recordingFor: (ChannelRow) -> sk.tvhclient.shared.model.DvrEntry? = remember(dvrState, state) {
        val recs = (dvrState as? DvrState.Loaded)?.recording ?: emptyList()
        val byUuid = recs.filter { it.channelUuid.isNotBlank() }.associateBy { it.channelUuid }
        // M556: the name fallback also for entries whose channelUuid matches NO
        // channel in the list — after switching HTSP <-> HTTP the old DVR state carries different keys
        // (HTSP channelId vs HTTP hex uuid) and the dots disappeared until the DVR was loaded again.
        val known = (state as? ChannelsState.Loaded)?.allRows?.map { it.channel.uuid }?.toSet() ?: emptySet()
        val byName = recs.filter { it.channelUuid.isBlank() || it.channelUuid !in known }.associateBy { it.channelName }
        val resolver: (ChannelRow) -> sk.tvhclient.shared.model.DvrEntry? =
            { row -> byUuid[row.channel.uuid] ?: byName[row.channel.name] }
        resolver
    }
    var recChoice by remember { mutableStateOf<Pair<ChannelRow, sk.tvhclient.shared.model.DvrEntry>?>(null) }
    val ctx = LocalContext.current
    val serverId = remember { Tvh.store.active()?.id }
    // M505: restore the last selected channel group for this server
    LaunchedEffect(serverId) {
        if (!tagRestored) {
            tagRestored = true
            val t = LastTag.get(ctx, serverId, radio = false)
            if (t == LastTag.FAV) favOnly = true else selectedTag = t   // M541: Favourites too
        }
    }
    // The scroll positions survive a hop into the EPG and back (remember in the screen's scope)
    val listStateMain = androidx.compose.foundation.lazy.rememberLazyListState()
    val listStateSearch = androidx.compose.foundation.lazy.rememberLazyListState()
    val searchFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) { vm.loadIfNeeded() }
    // M529: `loadIfNeeded` returns immediately on reopening when it already has the data —
    // a recording just scheduled therefore did not show up in the list. `refresh` keeps the old
    // data and fetches the new without flicker.
    LaunchedEffect(Unit) { if (!dvrVm.loadIfNeeded()) dvrVm.refresh() }   // M721: not both at once

    // The channel list for zapping and the list in the player (CH+/CH-, overlay).
    // Hidden channels do not belong here (they are not shown in the player).
    // M566: also on a change of the selected tag / Favourites / the order of favourites — the player gets
    // the same group the user has selected in the list (CH+/- and the list in the player
    // switch only within it), not always "All"
    LaunchedEffect(state, epgMap, hiddenTick, favOnly, selectedTag, favTick) {
        val srv = Tvh.store.active()
        (state as? ChannelsState.Loaded)?.let { st ->
            FavoriteShortcuts.rowsLoaded(ctx, srv?.id, st.allRows, epgMap, st.radioRows)   // M573 / M580 / M809
            val nowS = System.currentTimeMillis() / 1000
            val hidden = HiddenChannels.all(ctx, srv?.id)
            // M825: built in one place (LivePlaylistBuilder.kt); this screen adds now/next from the
            // EPG to the visible channels and leaves the hidden ones without a programme
            val pl = buildLivePlaylist(
                st.allRows, st.categories, hidden,
                hiddenChannel = { r ->
                    LivePlaylist.LiveChannel(
                        uuid = r.channel.uuid, name = r.channel.name,
                        number = r.channel.number ?: 0, numberMinor = r.channel.numberMinor, piconUrl = r.piconUrl,
                        nowTitle = "", nowStart = 0, nowStop = 0
                    )
                },
                channel = { r ->
                    val (nt, ns, ne) = currentNow(r, epgMap[r.channel.uuid], nowS)
                    val nx = epgMap[r.channel.uuid]?.firstOrNull { it.start >= (if (ne > 0) ne else nowS) }
                    LivePlaylist.LiveChannel(
                        uuid = r.channel.uuid,
                        name = r.channel.name,
                        number = r.channel.number ?: 0, numberMinor = r.channel.numberMinor,
                        piconUrl = r.piconUrl,
                        nowTitle = nt ?: "",
                        nowStart = ns,
                        nowStop = ne,
                        nextTitle = nx?.title ?: "",
                        nextStart = nx?.start ?: 0,
                        nextStop = nx?.stop ?: 0
                    )
                }
            )
            val full = pl.full
            val grps = pl.groups
            // M541: hidden channels and the order of favourites for the player on a phone too
            val hiddenList = pl.hidden
            val favList = srv?.id?.let { Favorites.list(ctx, it) } ?: emptyList()
            // M566: the player's group = the current selection in the list (Favourites / tag / All)
            val restore = when {
                favOnly && favList.isNotEmpty() -> LivePlaylist.GROUP_FAV
                selectedTag != null && grps.any { it.key == selectedTag } -> selectedTag
                else -> null
            }
            LivePlaylist.setChannels(full, grps, restore, favs = favList, hidden = hiddenList)
        }
    }

    // A click on the Channels tab (even an already selected one) returns the screen to the start.
    // We skip the first (initial) run, so that a grid opened via EPG is not extinguished.
    var resetInitDone by remember { mutableStateOf(false) }
    LaunchedEffect(resetSignal) {
        if (!resetInitDone) { resetInitDone = true; return@LaunchedEffect }
        epgFor = null
        epgDismissedGen = epgSignal
        TabController.clearEpgFromPlayer()   // M827
        selectedTag = null
        LastTag.set(ctx, serverId, false, null)   // M505: reset = forget as well
        favOnly = false
        contextRow = null
        recChoice = null
        vm.setQuery("")
    }

    // a ticking clock for the live progress line (redraw every 30s)
    var nowTick by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(30_000)
            nowTick = System.currentTimeMillis() / 1000
        }
    }

    val epgRow = epgFor
    if (epgRow != null) {
        EpgScreen(
            channelUuid = epgRow.channel.uuid,
            channelName = epgRow.channel.name,
            onBack = { epgFor = null }
        )
        return
    }

    LaunchedEffect(showGrid) { if (showGrid) raVm.loadIfNeeded() }   // M587
    val st0 = state
    if (showGrid) {
        if (st0 is ChannelsState.Loaded) {
            // M750 (performance audit U9): built once per radio state / numbering setting, not on every
            // redraw (live EPG ticks) — new rows made the grid's radio group start over each time
            val radioNumOn = RadioNumberingPref.get(ctx)
            val gridRadioRows = androidx.compose.runtime.remember(raState, radioNumOn) {
                RadioNumberingPref.apply(ctx, (raState as? RadioState.Loaded)?.rows ?: emptyList())
            }
            val gridRadioCats = androidx.compose.runtime.remember(raState, radioNumOn) {
                ((raState as? RadioState.Loaded)?.categories ?: emptyList())
                    .map { c -> c.copy(rows = RadioNumberingPref.apply(ctx, c.rows)) }
            }
            EpgGridScreen(
                allRows = st0.allRows,
                categories = st0.categories,
                seed = epgMap,
                onBack = {
                    if (TabController.epgFromPlayer) {
                        val uuid = TabController.epgReturnUuid
                        TabController.clearEpgReturn()   // M827
                        if (uuid != null) {
                            // M815: the return from the guide to the RADIO player must go as radio (as the
                            // TV host does since M604) — the station used to open in the TV player. The
                            // playlist here is the Channels tab's TV list, so the player gets the station
                            // list the radio handed over (the same as RadioCenter.openFull, M740).
                            val radio = TabController.epgRadio
                            val stations = RadioCenter.stations
                            if (radio && stations.any { it.uuid == uuid }) {
                                LivePlaylist.setFlat(stations.mapIndexed { i, s ->
                                    LivePlaylist.LiveChannel(uuid = s.uuid, name = s.name, number = i + 1, piconUrl = s.picon,
                                        nowTitle = s.nowTitle, nowStart = s.nowStart, nowStop = s.nowStop)
                                })
                            }
                            LivePlaylist.setIndexForUuid(uuid)
                            val title = LivePlaylist.channels.firstOrNull { it.uuid == uuid }?.name ?: ""
                            val pi = android.content.Intent(ctx, PlayerActivity::class.java).apply {
                                putExtra(PlayerActivity.EXTRA_UUID, uuid)
                                putExtra(PlayerActivity.EXTRA_TITLE, title)
                                if (radio) putExtra(PlayerActivity.EXTRA_KIND, "radio")
                            }
                            // I leave the grid displayed, it is hidden only after returning from the player
                            pendingGridDismiss = true
                            runCatching { ctx.startActivity(pi) }
                        } else {
                            epgDismissedGen = epgSignal
                        }
                    } else if (TabController.epgFromHome && onGridBackHome != null) {
                        // MXS2: the grid stays shown until this tab is left (no flash of the list)
                        TabController.clearEpgFromHome()
                        onGridBackHome()
                    } else {
                        epgDismissedGen = epgSignal
                    }
                },
                // M587: the "Radios" item in the filter; starting goes the same way as
                // from the Radios tab (the mini player on a phone, PIN, LastRadio)
                startInRadio = TabController.epgRadio,   // M591
                focusUuid = TabController.epgReturnUuid,   // M592
                openToken = TabController.epgGrid.value,   // M593-fix
                radioRows = gridRadioRows,   // M602
                radioCategories = gridRadioCats,
                onPlayRadio = { row, ev ->
                    val all = (raState as? RadioState.Loaded)?.rows ?: listOf(row)
                    playRadio(
                        ctx, all, row,
                        epgTitle = ev?.title ?: row.nowTitle ?: "",
                        epgStart = ev?.start ?: row.nowStart,
                        epgStop = ev?.stop ?: row.nowStop
                    )
                }
            )
        } else {
            // until the channels load, so that the list does not flash
            androidx.compose.foundation.layout.Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) { androidx.compose.material3.CircularProgressIndicator() }
        }
        return
    }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvSearchBar(
                query = query,
                placeholder = stringResource(R.string.search_channels),
                onQueryChange = { vm.setQuery(it) },
                focusRequester = searchFocus,
                onUp = onGoToNav,
                modifier = Modifier.weight(1f)
            )
            androidx.compose.material3.IconButton(onClick = { TabController.openEpgGrid() }) {
                androidx.compose.material3.Icon(
                    Icons.Default.CalendarViewDay,
                    contentDescription = stringResource(R.string.tv_guide)
                )
            }
            // M529: refresh the recordings list too, so the red dot is redrawn
            androidx.compose.material3.IconButton(onClick = { vm.load(true); dvrVm.refresh() }) {
                androidx.compose.material3.Icon(
                    Icons.Default.Refresh,
                    contentDescription = stringResource(R.string.retry)
                )
            }
            Box {
                androidx.compose.material3.IconButton(onClick = { viewMenu = true }) {
                    androidx.compose.material3.Icon(
                        when (viewMode) {
                            ChannelViewMode.LIST -> Icons.AutoMirrored.Filled.ViewList
                            ChannelViewMode.GRID -> Icons.Default.GridView
                            ChannelViewMode.TILES -> Icons.Default.ViewModule
                        },
                        contentDescription = stringResource(R.string.view_mode)
                    )
                }
                androidx.compose.material3.DropdownMenu(
                    expanded = viewMenu,
                    onDismissRequest = { viewMenu = false }
                ) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.view_list)) },
                        leadingIcon = { androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.ViewList, null) },
                        onClick = { vm.setViewMode(ChannelViewMode.LIST); viewMenu = false }
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.view_grid)) },
                        leadingIcon = { androidx.compose.material3.Icon(Icons.Default.GridView, null) },
                        onClick = { vm.setViewMode(ChannelViewMode.GRID); viewMenu = false }
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.view_tiles)) },
                        leadingIcon = { androidx.compose.material3.Icon(Icons.Default.ViewModule, null) },
                        onClick = { vm.setViewMode(ChannelViewMode.TILES); viewMenu = false }
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        when (val s = state) {
            is ChannelsState.Loading -> LoadingStatus()
            is ChannelsState.NoServer -> NoServerStatus()
            is ChannelsState.Error -> ErrorStatus(s.message, onRetry = { vm.load(true) })
            is ChannelsState.Loaded -> {
                if (query.isNotBlank()) {
                    // Search: a flat filtered list
                    // Remembered: the screen recomposes on every guide update and clock tick
                    val results = remember(s, query) {
                        val q = query.trim().lowercase()
                        s.allRows.filter { it.channel.name.lowercase().contains(q) }
                    }
                    ChannelView(viewMode, results, listStateSearch, nowTick, epgMap, recordingFor, onRecordingTap = { r, rec -> recChoice = r to rec }, onTopUp = { runCatching { searchFocus.requestFocus() } }, onShowEpg = { contextRow = it }, lockTick = lockTick, hiddenTick = hiddenTick)
                } else {
                    // Filters by tags
                    val tags = s.categories.mapNotNull { it.tag }
                    // M505: the stored group may no longer exist on the server -> fall back to "all"
                    if (selectedTag != null && tags.none { it.uuid == selectedTag }) selectedTag = null
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item("fav") {
                            FilterChip(
                                selected = favOnly,
                                onClick = {
                                    favOnly = true
                                    LastTag.set(ctx, serverId, false, LastTag.FAV)   // M541
                                },
                                label = { Text("\u2605 " + stringResource(R.string.favorites)) }
                            )
                        }
                        item("all") {
                            FilterChip(
                                selected = !favOnly && selectedTag == null,
                                onClick = {
                                    favOnly = false; selectedTag = null
                                    LastTag.set(ctx, serverId, false, null)   // M505
                                },
                                label = { Text(stringResource(R.string.all_channels)) }
                            )
                        }
                        items(tags, key = { it.uuid }) { tag ->
                            FilterChip(
                                selected = !favOnly && selectedTag == tag.uuid,
                                onClick = {
                                    favOnly = false; selectedTag = tag.uuid
                                    LastTag.set(ctx, serverId, false, tag.uuid)   // M505
                                },
                                label = { Text(tag.name) }
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val favs = remember(favTick, serverId) {
                        if (serverId != null) Favorites.list(ctx, serverId) else emptyList()
                    }
                    // Remembered: the screen recomposes on every guide update and clock tick. Rebuilt
                    // each time, the list was sorted again and (favourites) every row was copied, so
                    // no row of the list could skip its recomposition.
                    val rows = remember(s, favOnly, favs, selectedTag) { when {
                        // M541: in the order of favourites and numbered 1..n
                        favOnly -> {
                            val byUuid = s.allRows.associateBy { it.channel.uuid }
                            favs.mapNotNull { u -> byUuid[u] }
                                .mapIndexed { i, r -> r.copy(channel = r.channel.copy(number = i + 1, numberMinor = 0)) }
                        }
                        // M533: "All" must be sorted by channel NUMBER.
                        // Until now the categories were merely concatenated, so the order
                        // was determined by the order of the tags — a channel with a different tag ended up out of
                        // its place (e.g. 155 and 156 only after 167).
                        selectedTag == null ->
                            s.categories.flatMap { it.rows }
                                .distinctBy { it.channel.uuid }
                                // M786 (issue #42): the same order as everywhere else — major number,
                                // subchannel, name. The subchannel was left out here, so 2.1, 2.2, 2.3
                                // came in the order of their names.
                                .sortedWith(compareBy(sk.tvhclient.shared.model.Channel.byNumber) { it.channel })
                        else ->
                            s.categories.firstOrNull { it.tag?.uuid == selectedTag }?.rows ?: emptyList()
                    } }
                    // M571: jumping to the last watched channel is a remote-control matter —
                    // on TV it must have the focus. On a touch device the user sees it
                    // as "the list opens somewhere in the middle / at the end", so there it starts at the top.
                    val focusUuid = remember(rows, serverId) {
                        if (isTvUiMode(ctx))
                            LastChannel.get(ctx, serverId)?.takeIf { u -> rows.any { it.channel.uuid == u } }
                                ?: rows.firstOrNull()?.channel?.uuid
                        else null
                    }
                    // M560: in the Favourites group on a touch device the order can be changed by dragging
                    // by the handle; it is saved immediately (Favorites.move, the same data as in TV mode)
                    val moveFav: ((Int, Int) -> Unit)? =
                        if (favOnly && serverId != null && !isTvUiMode(ctx)) { from, to ->
                            // M583: by uuid — the favourites list is shared with radios,
                            // the index in the displayed (TV) list is not the index in the stored order
                            val a = rows.getOrNull(from)?.channel?.uuid
                            val b = rows.getOrNull(to)?.channel?.uuid
                            if (a != null && b != null) { Favorites.moveUuid(ctx, serverId, a, b); favTick++ }
                        } else null
                    val favMarks = remember(favs, favOnly) { if (favOnly) emptySet() else favs.toSet() }   // M564
                    ChannelView(viewMode, rows, listStateMain, nowTick, epgMap, recordingFor, onRecordingTap = { r, rec -> recChoice = r to rec }, focusUuid = focusUuid, onTopUp = { runCatching { searchFocus.requestFocus() } }, onShowEpg = { contextRow = it }, lockTick = lockTick, hiddenTick = hiddenTick, onMove = moveFav, favUuids = favMarks)
                }
            }
        }
    }

    // The channel is recording — a choice: live or from the start (the ongoing recording)
    val rc = recChoice
    if (rc != null) {
        val (rcRow, rcRec) = rc
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { recChoice = null },
            title = {
                Text(rcRow.channel.name, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            },
            text = {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(rcRec.title, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.channel_archived),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            Icons.Default.Voicemail, contentDescription = null,
                            tint = Color(0xFFE53935), modifier = Modifier.size(18.dp).scale(scaleX = 1f, scaleY = -1f)
                        )
                    }
                }
            },
            // live on the left (focus), from start on the right — stretched to the full width
            confirmButton = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    val liveFocus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { runCatching { liveFocus.requestFocus() } }
                    androidx.compose.material3.TextButton(
                        onClick = { playChannel(ctx, rcRow, null, 0, 0); recChoice = null },
                        modifier = Modifier.focusRequester(liveFocus)
                    ) { AutoSizeText(stringResource(R.string.play_live), maxLines = 1) }
                    androidx.compose.material3.TextButton(onClick = {
                        val (_, ns, ne) = currentNow(rcRow, epgMap[rcRow.channel.uuid], System.currentTimeMillis() / 1000)
                        playDvrFile(ctx, rcRec, ns, ne); recChoice = null
                    }) { AutoSizeText(stringResource(R.string.play_from_start), maxLines = 1) }
                }
            }
        )
    }

    // Channel context menu (long click): Guide / Favourites / Profile / Lock
    val cr = contextRow
    if (cr != null && serverId != null) {
        val dlgServer = remember { Tvh.store.active() }
        val loader = remember(dlgServer?.id) { PiconImageLoader.get(ctx, dlgServer) }
        val isFav = remember(favTick) { Favorites.isFav(ctx, serverId, cr.channel.uuid) }
        val isLocked = remember(lockTick) {
            ParentalLock.isChannelLocked(ctx, serverId, cr.channel.uuid)
        }
        val isHidden = remember(hiddenTick) {
            HiddenChannels.isHidden(ctx, serverId, cr.channel.uuid)
        }
        ChannelActionDialog(
            channelName = cr.channel.name,
            isFav = isFav,
            isLocked = isLocked,
            isHidden = isHidden,
            lockEnabled = ParentalLock.isEnabled(ctx),
            piconUrl = cr.piconUrl,
            piconLoader = loader,
            onProgram = { epgFor = cr; contextRow = null },
            onToggleFav = {
                Favorites.toggle(ctx, serverId, cr.channel.uuid); favTick++; contextRow = null
            },
            onToggleLock = {
                val uuid = cr.channel.uuid
                val doToggle: () -> Unit = {
                    ParentalLock.setChannelLocked(ctx, serverId, uuid, !isLocked); lockTick++
                }
                contextRow = null
                if (ParentalLock.needsPin(ctx)) pinAction = doToggle else doToggle()
            },
            onToggleHide = {
                HiddenChannels.setHidden(ctx, serverId, cr.channel.uuid, !isHidden)
                hiddenTick++; contextRow = null
            },
            onDismiss = { contextRow = null }
        )
    }

    // PIN dialog (locking a channel / unlocking before a protected action)
    val pa = pinAction
    if (pa != null) {
        PinDialog(
            title = stringResource(R.string.plock_enter),
            onDismiss = { pinAction = null },
            onComplete = { pin ->
                if (ParentalLock.checkPin(ctx, pin)) {
                    pinAction = null
                    pa()
                    true
                } else false
            }
        )
    }

}

@Composable
fun ChannelActionDialog(
    channelName: String,
    isFav: Boolean,
    isLocked: Boolean,
    isHidden: Boolean,
    lockEnabled: Boolean,
    onProgram: () -> Unit,
    onToggleFav: () -> Unit,
    onToggleLock: () -> Unit,
    onToggleHide: () -> Unit,
    onDismiss: () -> Unit,
    piconUrl: String? = null,
    piconLoader: coil.ImageLoader? = null,
) {
    if (isModernUi()) {
        // modern variant: a header with the picon + rows with icons in circles
        // (the same language as the "More" panel in the player); the classic one below is untouched
        val cs = MaterialTheme.colorScheme
        androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
            androidx.compose.material3.Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
                color = if (isLightTheme()) cs.surfaceContainerLowest else cs.surfaceContainer,
                tonalElevation = 6.dp
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Box(
                            Modifier.size(52.dp, 42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(piconBackground()),
                            contentAlignment = Alignment.Center
                        ) {
                            if (piconUrl != null && piconLoader != null) {
                                AsyncImage(
                                    model = ImageRequest.Builder(LocalContext.current).data(piconUrl).size(140).build(),
                                    contentDescription = null,
                                    imageLoader = piconLoader,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize().padding(3.dp)
                                )
                            } else {
                                Text(channelName.take(3).uppercase(),
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(channelName, style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.height(4.dp))
                    ModernActionRow(Icons.Default.CalendarViewDay,
                        stringResource(R.string.menu_program), onProgram)
                    ModernActionRow(Icons.Default.Star,
                        if (isFav) stringResource(R.string.fav_remove) else stringResource(R.string.fav_add),
                        onToggleFav)
                    if (lockEnabled) {
                        ModernActionRow(Icons.Filled.Lock,
                            if (isLocked) stringResource(R.string.plock_unlock) else stringResource(R.string.plock_lock),
                            onToggleLock)
                    }
                    ModernActionRow(Icons.Default.VisibilityOff,
                        if (isHidden) stringResource(R.string.ch_unhide) else stringResource(R.string.ch_hide),
                        onToggleHide)
                }
            }
        }
        return
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        androidx.compose.material3.Surface(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            tonalElevation = 6.dp
        ) {
            Column(Modifier.padding(vertical = 8.dp)) {
                Text(
                    channelName,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                )
                ActionRow(stringResource(R.string.menu_program), onProgram)
                ActionRow(
                    if (isFav) stringResource(R.string.fav_remove) else stringResource(R.string.fav_add),
                    onToggleFav
                )
                if (lockEnabled) {
                    ActionRow(
                        if (isLocked) stringResource(R.string.plock_unlock) else stringResource(R.string.plock_lock),
                        onToggleLock
                    )
                }
                ActionRow(
                    if (isHidden) stringResource(R.string.ch_unhide) else stringResource(R.string.ch_hide),
                    onToggleHide
                )
            }
        }
    }
}

@Composable
internal fun ModernActionRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(14.dp))
            .dpadFocusable(RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(36.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .background(cs.primaryContainer.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center
        ) {
            androidx.compose.material3.Icon(icon, contentDescription = null,
                tint = cs.onSurface, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text("\u203A", color = cs.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
fun ActionRow(label: String, onClick: () -> Unit) {
    Text(
        label,
        modifier = Modifier
            .fillMaxWidth()
            .dpadFocusable()
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 14.dp),
        style = MaterialTheme.typography.bodyLarge
    )
}

private fun playChannel(
    context: android.content.Context,
    row: ChannelRow,
    title: String?,
    start: Long,
    stop: Long
) {
    val intent = android.content.Intent(context, PlayerActivity::class.java).apply {
        putExtra(PlayerActivity.EXTRA_UUID, row.channel.uuid)
        putExtra(PlayerActivity.EXTRA_TITLE, row.channel.name)
        putExtra(PlayerActivity.EXTRA_PROG_START, start)
        putExtra(PlayerActivity.EXTRA_PROG_STOP, stop)
        putExtra(PlayerActivity.EXTRA_PROG_TITLE, title ?: "")
    }
    LivePlaylist.setIndexForUuid(row.channel.uuid)
    LastChannel.set(context, Tvh.store.active()?.id, row.channel.uuid)
    context.startActivity(intent)
}

/** Playing an ongoing/finished recording from the start via /dvrfile/<uuid>. */
internal fun playDvrFile(
    context: android.content.Context,
    rec: sk.tvhclient.shared.model.DvrEntry,
    progStart: Long = 0,
    progStop: Long = 0
) {
    val server = Tvh.store.active() ?: return
    val url = Tvh.dvrUrl(server, rec.uuid)
    // Programme boundaries: primarily from the EPG (reliable), falling back to the boundaries from the recording
    // (those tend to be empty/incomplete for an ongoing archive). We compute the offset
    // relative to the START OF THE PROGRAMME, not to the real start of the file.
    val pStart = if (progStart > 0) progStart else rec.start
    val pStop = if (progStop > progStart && progStop > 0) progStop else rec.stop
    val nowSec = System.currentTimeMillis() / 1000
    val inProgress = pStart > 0 && nowSec < pStop
    val intent = android.content.Intent(context, PlayerActivity::class.java).apply {
        putExtra(PlayerActivity.EXTRA_URL, url)
        putExtra(PlayerActivity.EXTRA_TITLE, rec.title)
        putExtra(PlayerActivity.EXTRA_DURATION_MS, rec.durationSec * 1000)
        putExtra(PlayerActivity.EXTRA_DVR_UUID, rec.uuid)
        PlayerActivity.putDvrInfo(this, rec)
        putExtra(PlayerActivity.EXTRA_DVR_RECORDING, inProgress)
        putExtra(PlayerActivity.EXTRA_DVR_PROG_START_SEC, pStart)
        putExtra(PlayerActivity.EXTRA_DVR_PROG_STOP_SEC, pStop)
        putExtra(PlayerActivity.EXTRA_DVR_REAL_START_SEC, rec.realStartSec)
    }
    context.startActivity(intent)
}

/** The current programme from the HTSP list (auto-transition) or from the row (HTTP). */
private fun currentNow(
    row: ChannelRow,
    epgList: List<sk.tvhclient.shared.model.EpgEvent>?,
    nowSec: Long
): Triple<String?, Long, Long> {
    return if (epgList != null) {
        val cur = epgList.firstOrNull { it.isCurrentAt(nowSec) }
        Triple(cur?.title?.ifBlank { null }, cur?.start ?: 0, cur?.stop ?: 0)
    } else {
        Triple(row.nowTitle, row.nowStart, row.nowStop)
    }
}

@Composable
private fun ChannelView(
    mode: ChannelViewMode,
    rows: List<ChannelRow>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    nowSec: Long,
    epgMap: Map<String, List<sk.tvhclient.shared.model.EpgEvent>>,
    recordingFor: (ChannelRow) -> sk.tvhclient.shared.model.DvrEntry?,
    onRecordingTap: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    focusUuid: String? = null,
    onTopUp: () -> Unit = {},
    onShowEpg: (ChannelRow) -> Unit,
    lockTick: Int = 0,
    hiddenTick: Int = 0,
    onMove: ((Int, Int) -> Unit)? = null,   // M560: move by dragging (Favourites only, touch)
    favUuids: Set<String> = emptySet()      // M564: a star next to favourites outside the Favourites group
) {
    when (mode) {
        ChannelViewMode.LIST -> ChannelList(rows, listState, nowSec, epgMap, recordingFor, onRecordingTap, focusUuid, onTopUp, onShowEpg, lockTick, hiddenTick, onMove, favUuids)
        ChannelViewMode.GRID -> ChannelGrid(rows, nowSec, epgMap, columns = 2, recordingFor, onRecordingTap, onShowEpg, favUuids)
        ChannelViewMode.TILES -> ChannelGrid(rows, nowSec, epgMap, columns = 4, recordingFor, onRecordingTap, onShowEpg, favUuids)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ChannelGrid(
    rows: List<ChannelRow>,
    nowSec: Long,
    epgMap: Map<String, List<sk.tvhclient.shared.model.EpgEvent>>,
    columns: Int,
    recordingFor: (ChannelRow) -> sk.tvhclient.shared.model.DvrEntry?,
    onRecordingTap: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    onShowEpg: (ChannelRow) -> Unit,
    favUuids: Set<String> = emptySet()   // M564
) {
    val context = LocalContext.current
    val server = remember { Tvh.store.active() }
    val loader = remember(server?.id) { PiconImageLoader.get(context, server) }
    if (rows.isEmpty()) {
        EmptyStatus(stringResource(R.string.no_channels))
        return
    }
    val tiles = columns >= 4
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        gridItems(rows, key = { it.channel.uuid }) { row ->
            val (nowTitle, nowStart, nowStop) = currentNow(row, epgMap[row.channel.uuid], nowSec)
            val rec = recordingFor(row)
            Column(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x14FFFFFF))
                    .dpadFocusable()
                    .combinedClickable(
                        onClick = {
                            if (rec != null) onRecordingTap(row, rec)
                            else playChannel(context, row, nowTitle, nowStart, nowStop)
                        },
                        onLongClick = { onShowEpg(row) }
                    )
                    .padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    Modifier.size(if (tiles) 64.dp else 72.dp, if (tiles) 44.dp else 48.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(piconBackground()),
                    contentAlignment = Alignment.Center
                ) {
                    if (row.piconUrl != null) {
                        AsyncImage(
                            model = ImageRequest.Builder(context).data(row.piconUrl).build(),
                            contentDescription = row.channel.name,
                            imageLoader = loader,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(2.dp)
                        )
                    } else {
                        Text(row.channel.name.take(3).uppercase(),
                            style = MaterialTheme.typography.titleMedium)
                    }
                    if (rec != null) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .size(10.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .background(Color(0xFFE53935))
                        )
                    }
                    if (row.channel.uuid in favUuids) {   // M564
                        androidx.compose.material3.Icon(
                            Icons.Filled.Star, contentDescription = null, tint = Color(0xFFFBBF24),
                            modifier = Modifier.align(Alignment.TopStart).padding(2.dp).size(12.dp)
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    row.channel.name,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                if (!tiles && nowTitle != null) {
                    Text(
                        nowTitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (nowStart > 0 && nowStop > nowStart) {
                        val frac = ((nowSec - nowStart).toFloat() /
                            (nowStop - nowStart).toFloat()).coerceIn(0f, 1f)
                        Spacer(Modifier.height(3.dp))
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth().height(3.dp),
                            trackColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelList(
    rows: List<ChannelRow>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    nowSec: Long,
    epgMap: Map<String, List<sk.tvhclient.shared.model.EpgEvent>>,
    recordingFor: (ChannelRow) -> sk.tvhclient.shared.model.DvrEntry?,
    onRecordingTap: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    focusUuid: String? = null,
    onTopUp: () -> Unit = {},
    onShowEpg: (ChannelRow) -> Unit,
    lockTick: Int = 0,
    hiddenTick: Int = 0,
    onMove: ((Int, Int) -> Unit)? = null,
    favUuids: Set<String> = emptySet()
) {
    val context = LocalContext.current
    val server = remember { Tvh.store.active() }
    val loader = remember(server?.id) { PiconImageLoader.get(context, server) }

    if (rows.isEmpty()) {
        EmptyStatus(stringResource(R.string.no_channels))
        return
    }
    // M560: drag state — the uuid of the dragged row + the finger offset relative to its current position.
    // The rows are keyed by uuid, so when the order is swapped the composable (and the running gesture)
    // moves with the row; the offset shrinks by the row height after every swap.
    var dragUuid by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    var dragOffset by remember { androidx.compose.runtime.mutableStateOf(0f) }
    val dragScope = androidx.compose.runtime.rememberCoroutineScope()
    // M583: onMove now maps indexes to uuids via the current `rows`; pointerInput
    // (keyed by uuid) would otherwise hold the lambda from the first composition with the old rows
    val moveNow by androidx.compose.runtime.rememberUpdatedState(onMove)
    // Initial focus on the last selected (or the first) channel -> so that at
    // start the search field is not selected and the keyboard does not pop up.
    val firstFocus = remember { FocusRequester() }
    val jumpFocus = remember { FocusRequester() }
    var jumpTarget by remember { androidx.compose.runtime.mutableStateOf(-1) }
    val targetIndex = remember(rows, focusUuid) {
        (focusUuid?.let { u -> rows.indexOfFirst { it.channel.uuid == u } } ?: 0).coerceAtLeast(0)
    }
    var didFocus by remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(rows) {
        if (!didFocus && rows.isNotEmpty()) {
            listState.scrollToItem(targetIndex)
            runCatching { firstFocus.requestFocus() }
            didFocus = true
        }
    }
    // Jump to an index (wrap up/down, step by 5): first scroll there, wait
    // a frame so the item is created, and only then focus it.
    LaunchedEffect(jumpTarget) {
        val t = jumpTarget
        if (t >= 0) {
            listState.scrollToItem(t)
            androidx.compose.runtime.withFrameNanos { }
            runCatching { jumpFocus.requestFocus() }
            jumpTarget = -1
        }
    }
    val last = rows.lastIndex
    LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        itemsIndexed(rows, key = { _, it -> it.channel.uuid }) { idx, row ->
            val focusMod = when {
                jumpTarget >= 0 && idx == jumpTarget -> Modifier.focusRequester(jumpFocus)
                idx == targetIndex -> Modifier.focusRequester(firstFocus)
                else -> Modifier
            }
            val keyMod = focusMod.onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.nativeKeyEvent.keyCode) {
                    // On the 1st channel, up -> jump to the search field (and from there
                    // with another up to the bottom menu). Down on the last one -> the bottom menu.
                    android.view.KeyEvent.KEYCODE_DPAD_UP ->
                        if (idx == 0) { onTopUp(); true } else false
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> {
                        // -5; if you are already at the start, jump to the end (wrap)
                        jumpTarget = if (idx == 0) last else (idx - 5).coerceAtLeast(0)
                        true
                    }
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        // +5; if you are already at the end, jump to the start (wrap)
                        jumpTarget = if (idx == last) 0 else (idx + 5).coerceAtMost(last)
                        true
                    }
                    else -> false
                }
            }
            if (onMove == null) {
                ChannelItem(row, loader, context, nowSec, epgMap[row.channel.uuid],
                    recordingFor(row), onRecordingTap, onShowEpg,
                    itemModifier = keyMod, lockTick = lockTick, hiddenTick = hiddenTick,
                    favorite = row.channel.uuid in favUuids)
            } else {
                // M560: the row + the drag handle; the dragged row is lifted (offset, shadow, border)
                val dragging = dragUuid == row.channel.uuid
                val accent = MaterialTheme.colorScheme.primary
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(if (dragging) Modifier else Modifier.animateItem())
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer {
                            translationY = if (dragging) dragOffset else 0f
                            shadowElevation = if (dragging) 24f else 0f
                            shape = RoundedCornerShape(8.dp); clip = dragging
                        }
                        .then(if (dragging) Modifier.border(2.dp, accent, RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surface) else Modifier),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.weight(1f)) {
                        ChannelItem(row, loader, context, nowSec, epgMap[row.channel.uuid],
                            recordingFor(row), onRecordingTap, onShowEpg,
                            itemModifier = keyMod, lockTick = lockTick, hiddenTick = hiddenTick,
                            favorite = row.channel.uuid in favUuids)
                    }
                    Icon(
                        Icons.Default.DragHandle, contentDescription = null,
                        tint = if (dragging) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 10.dp)
                            .size(28.dp)
                            .pointerInput(row.channel.uuid) {
                                detectDragGestures(
                                    onDragStart = { dragUuid = row.channel.uuid; dragOffset = 0f },
                                    onDragEnd = { dragUuid = null; dragOffset = 0f },
                                    onDragCancel = { dragUuid = null; dragOffset = 0f },
                                    onDrag = { change, delta ->
                                        change.consume()
                                        dragOffset += delta.y
                                        val info = listState.layoutInfo
                                        val me = info.visibleItemsInfo.firstOrNull { it.key == row.channel.uuid }
                                            ?: return@detectDragGestures
                                        val cur = me.index
                                        val h = me.size.toFloat().coerceAtLeast(1f)
                                        // swap with the neighbour once the row is dragged past half of its height
                                        if (dragOffset > h / 2f && cur < rows.lastIndex) {
                                            moveNow?.invoke(cur, cur + 1); dragOffset -= h
                                        } else if (dragOffset < -h / 2f && cur > 0) {
                                            moveNow?.invoke(cur, cur - 1); dragOffset += h
                                        }
                                        // autoscroll at the edges of the list
                                        val y = me.offset + dragOffset + h / 2f
                                        val vpStart = info.viewportStartOffset.toFloat()
                                        val vpEnd = info.viewportEndOffset.toFloat()
                                        val edge = h
                                        val scrollBy = when {
                                            y < vpStart + edge -> -(vpStart + edge - y) * 0.3f
                                            y > vpEnd - edge -> (y - (vpEnd - edge)) * 0.3f
                                            else -> 0f
                                        }
                                        if (scrollBy != 0f) dragScope.launch { listState.scrollBy(scrollBy) }
                                    }
                                )
                            }
                    )
                }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ChannelItem(
    row: ChannelRow,
    loader: coil.ImageLoader,
    context: android.content.Context,
    nowSec: Long,
    epgList: List<sk.tvhclient.shared.model.EpgEvent>?,
    recording: sk.tvhclient.shared.model.DvrEntry?,
    onRecordingTap: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    onShowEpg: (ChannelRow) -> Unit,
    itemModifier: Modifier = Modifier,
    lockTick: Int = 0,
    hiddenTick: Int = 0,
    favorite: Boolean = false   // M564
) {
    val (curTitle, curStart, curStop) = currentNow(row, epgList, nowSec)
    val locked = remember(lockTick, row.channel.uuid) {
        ParentalLock.isChannelLocked(context, Tvh.store.active()?.id, row.channel.uuid)
    }
    val hidden = remember(hiddenTick, row.channel.uuid) {
        HiddenChannels.isHidden(context, Tvh.store.active()?.id, row.channel.uuid)
    }
    if (isModernUi()) {
        // modern row: a card with "Next:" and the minutes — a shared component;
        // the classic row below stays untouched
        val next = remember(epgList, curStop, nowSec) {
            epgList?.firstOrNull {
                it.start >= (if (curStop > 0) curStop else nowSec) && it.title.isNotBlank()
            }?.title
        }
        ModernChannelTabRow(
            name = row.channel.name,
            number = row.channel.number,
            numberMinor = row.channel.numberMinor,
            piconUrl = row.piconUrl,
            nowTitle = curTitle,
            nowStart = curStart,
            nowStop = curStop,
            nextTitle = next,
            nowSec = nowSec,
            recording = recording != null,
            locked = locked,
            hidden = hidden,
            loader = loader,
            onClick = {
                if (recording != null) onRecordingTap(row, recording)
                else playChannel(context, row, curTitle, curStart, curStop)
            },
            onLongClick = { onShowEpg(row) },
            modifier = itemModifier,
            favorite = favorite,   // M564
        )
        return
    }
    Row(
        modifier = itemModifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .dpadFocusable()
            .combinedClickable(
                onClick = {
                    if (recording != null) onRecordingTap(row, recording)
                    else playChannel(context, row, curTitle, curStart, curStop)
                },
                onLongClick = { onShowEpg(row) }
            )
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(56.dp, 40.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(piconBackground()),
            contentAlignment = Alignment.Center
        ) {
            if (row.piconUrl != null) {
                AsyncImage(
                    model = ImageRequest.Builder(context).data(row.piconUrl).build(),
                    contentDescription = row.channel.name,
                    imageLoader = loader,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(2.dp)
                )
            } else {
                Text(
                    row.channel.name.take(2).uppercase(),
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (row.channel.numberText.isNotEmpty()) {   // M711: "5.1", no "0"
                    Text(
                        "${row.channel.numberText}  ",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    row.channel.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (recording != null) {
                    Spacer(Modifier.width(6.dp))
                    Box(
                        Modifier
                            .size(9.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(Color(0xFFE53935))
                    )
                }
                if (favorite) {
                    Spacer(Modifier.width(6.dp))
                    androidx.compose.material3.Icon(
                        imageVector = Icons.Filled.Star, contentDescription = null,
                        tint = Color(0xFFFBBF24), modifier = Modifier.size(16.dp)   // M564
                    )
                }
                if (locked) {
                    Spacer(Modifier.width(6.dp))
                    androidx.compose.material3.Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
                if (hidden) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "\uD83D\uDEAB",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            // The current programme has already been computed above (curTitle/curStart/curStop)
            if (curTitle != null) {
                Text(
                    curTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (curStart > 0 && curStop > curStart) {
                    val frac = ((nowSec - curStart).toFloat() /
                        (curStop - curStart).toFloat()).coerceIn(0f, 1f)
                    Spacer(Modifier.height(3.dp))
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp),
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
        }
        // Arrow icon -> opens the channel's EPG
        Text(
            "\u203A",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onShowEpg(row) }
                .padding(horizontal = 14.dp, vertical = 4.dp)
        )
    }
}

