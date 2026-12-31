package sk.tvhclient.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.currentTimeSeconds
import sk.tvhclient.shared.formatDayLabel
import sk.tvhclient.shared.formatTimeHm
import sk.tvhclient.shared.model.EpgEvent

private sealed class EpgState {
    data object Loading : EpgState()
    data class Loaded(val events: List<EpgEvent>) : EpgState()
    data class Error(val message: String) : EpgState()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpgScreen(channelUuid: String, channelName: String, onBack: () -> Unit) {
    var state by remember { mutableStateOf<EpgState>(EpgState.Loading) }
    var detail by remember { mutableStateOf<EpgEvent?>(null) }

    // The system Back button closes the EPG (returns to the list), not the whole app
    BackHandler { onBack() }

    // Programme detail as a separate screen
    val sel = detail
    if (sel != null) {
        EpgDetailScreen(event = sel, onBack = { detail = null })
        return
    }

    val noActiveServerMsg = stringResource(R.string.no_active_server)
    val context = androidx.compose.ui.platform.LocalContext.current   // M692
    LaunchedEffect(channelUuid) {
        state = EpgState.Loading
        val server = Tvh.store.active()
        if (server == null) {
            state = EpgState.Error(noActiveServerMsg)
            return@LaunchedEffect
        }
        try {
            val events = withContext(Dispatchers.IO) {
                val api = Tvh.apiFor(server)
                try { Tvh.fetchEpgForChannel(server, api, channelUuid) } finally { api.close() }
            }
            state = EpgState.Loaded(events)
            val loadedAt = currentTimeSeconds()
            // M937 (issue #52): while the screen is open, what the server changes in the next hours
            // shows at once - the list used to stay as it was when it was opened
            val live = sk.tvhclient.shared.epg.LiveEpg.store(server.id)
            live.revision.collect {
                // a window without a push feed may be older than what was just loaded
                if (live.syncedAt == 0L || (!live.feedAlive && live.syncedAt < loadedAt)) return@collect
                val cur = (state as? EpgState.Loaded)?.events ?: return@collect
                val win = live.snapshot[channelUuid] ?: return@collect
                val upd = withContext(Dispatchers.Default) {
                    sk.tvhclient.shared.epg.GuideLiveMerge.merge(cur, win, live.windowEnd())
                }
                if (upd != null) state = EpgState.Loaded(upd.distinctBy { it.eventId ?: it.start })
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e   // the screen was left
        } catch (e: Exception) {
            state = EpgState.Error(ConnLimitText.of(context, e.message) ?: e.message ?: context.getString(R.string.load_error))   // M692 / M740
        }
    }

    Scaffold(
        // M788: the outer Scaffold (MainActivity) already insets the content by the system bars; a
        // second inset here pushed the title down by the height of the status bar and ended the
        // content early above the bottom bar (as M386 fixed for the guide grid).
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
                title = { Text(channelName) },
                navigationIcon = {
                    Text(
                        "  \u2715  ",
                        modifier = Modifier
                            .padding(8.dp)
                            .clickable { onBack() },
                        style = MaterialTheme.typography.titleLarge
                    )
                }
            )
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (val s = state) {
                is EpgState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                is EpgState.Error -> Text(
                    s.message,
                    Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.error
                )
                is EpgState.Loaded -> EpgList(s.events) { detail = it }
            }
        }
    }
}

@Composable
private fun EpgList(events: List<EpgEvent>, onClick: (EpgEvent) -> Unit) {
    if (events.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.no_program))
        }
        return
    }
    // M937: the running programme moves on while the list is open
    var now by remember { mutableStateOf(currentTimeSeconds()) }
    LaunchedEffect(events) { while (true) { now = currentTimeSeconds(); kotlinx.coroutines.delay(30_000) } }
    // the running programme takes the focus once, when the list opens - not again when it changes
    val focused = remember { booleanArrayOf(false) }

    // Grouping by days (label taken from the start)
    val grouped = events.groupBy { formatDayLabel(it.start) }

    LazyColumn(Modifier.fillMaxSize()) {
        grouped.forEach { (day, dayEvents) ->
            item(key = "day_$day") {
                Text(
                    day,
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
            }
            items(dayEvents, key = { it.eventId ?: it.start }) { ev ->
                EpgRow(ev, isNow = ev.start <= now && now < ev.stop, focused = focused, onClick = { onClick(ev) })
            }
        }
    }
}

@Composable
private fun EpgRow(ev: EpgEvent, isNow: Boolean, focused: BooleanArray, onClick: () -> Unit) {
    // M740 (audit F16): the D-pad focus ring like every other list, and the running programme takes
    // the focus when the screen opens (on TV nothing was focused and no row showed where the focus was)
    val fr = remember { androidx.compose.ui.focus.FocusRequester() }
    if (isNow) LaunchedEffect(Unit) {
        if (!focused[0]) { focused[0] = true; runCatching { fr.requestFocus() } }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .focusRequester(fr)
            .dpadFocusable()
            .clickable { onClick() }
            .background(if (isNow) Color(0x22FFFFFF) else Color.Transparent)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            formatTimeHm(ev.start),
            style = MaterialTheme.typography.bodyMedium,
            color = if (isNow) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            // M425: a fixed 56.dp was enough for "23:30" but not for "11:30 PM" —
            // the text wrapped onto two lines and threw off the list row height.
            modifier = Modifier.widthIn(min = 56.dp)
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                ev.title.ifBlank { "—" },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (isNow) FontWeight.Bold else FontWeight.Normal
            )
            val sub = ev.subtitle.ifBlank { ev.description }
            if (sub.isNotBlank()) {
                Text(
                    sub,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2
                )
            }
        }
    }
}

