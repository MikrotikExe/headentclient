package sk.tvhclient.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.ChannelRow
import sk.tvhclient.shared.epg.EpgSearch
import sk.tvhclient.shared.model.EpgEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * M887: what the guide search holds while it is open — kept by the guide screen, so the text, the
 * results and the place in the list survive a visit to the detail of a programme.
 */
internal class EpgSearchState {
    var query by mutableStateOf("")
    var fulltext by mutableStateOf(false)
    var loading by mutableStateOf(false)
    /** null = nothing searched yet (the text is too short). */
    var results by mutableStateOf<List<Hit>?>(null)
    var error by mutableStateOf<String?>(null)
    /** The search the [results] belong to; the same one is not sent again. */
    var doneKey: String? = null
    /** The row that had the focus last (TV: it gets it back after the detail closes). */
    var focused by mutableStateOf(0)

    class Hit(val row: ChannelRow, val ev: EpgEvent)

    fun reset() { query = ""; fulltext = false; loading = false; results = null; error = null; doneKey = null; focused = 0 }
}

/**
 * M887: search of the programme guide (the magnifier in the guide's top bar). The server searches
 * its whole guide — not only the days the grid has loaded — over HTSP as well as the HTTP API.
 * A result opens the same programme detail as a cell of the grid ([onOpen]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EpgSearchScreen(
    state: EpgSearchState,
    rows: List<ChannelRow>,
    onBack: () -> Unit,
    onOpen: (ChannelRow, EpgEvent) -> Unit
) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val modern = isModernUi()
    val isTv = remember { isTvUiMode(context) }
    val server = remember { Tvh.store.active() }
    val byUuid = remember(rows) { rows.associateBy { it.channel.uuid } }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val clockFmt = ClockPref.hm(context)
    val hm = remember(locale, clockFmt) { SimpleDateFormat(clockFmt, locale) }
    val dayFmt = remember(locale) { SimpleDateFormat("EEEE d. M.", locale) }
    val fieldFocus = remember { FocusRequester() }
    val rowFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    // the search itself: a moment after the typing stops, once per text and mode
    LaunchedEffect(state.query, state.fulltext) {
        val q = EpgSearch.clean(state.query)
        if (!EpgSearch.usable(q)) {
            state.results = null; state.error = null; state.loading = false; state.doneKey = null
            return@LaunchedEffect
        }
        val key = (if (state.fulltext) "f:" else "t:") + q
        if (state.doneKey == key) {
            // M915 (issue #107): back to the finished search - the one cancelled meanwhile left its circle on
            state.loading = false; state.error = null
            return@LaunchedEffect
        }
        delay(600)
        val srv = server ?: return@LaunchedEffect
        state.loading = true
        state.error = null
        val res = withContext(Dispatchers.IO) {
            runCatching {
                withTimeoutOrNull(30_000L) {
                    val api = Tvh.apiFor(srv)
                    try { Tvh.searchEpg(srv, api, q, state.fulltext) } finally { api.close() }
                } ?: throw java.io.IOException("timeout")
            }
        }
        res.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
        state.loading = false
        val list = res.getOrNull()
        if (list == null) {
            state.results = emptyList()
            state.error = res.exceptionOrNull()?.message ?: ""
            state.doneKey = null
            CrashLogger.report(context, "EpgSearch", res.exceptionOrNull() ?: RuntimeException("search failed"))
            return@LaunchedEffect
        }
        val nowSec = System.currentTimeMillis() / 1000L
        // only channels the guide knows, and none that needs the PIN first
        state.results = list.mapNotNull { ev ->
            val row = ev.channelUuid?.let { byUuid[it] } ?: return@mapNotNull null
            if (ev.stop <= nowSec) return@mapNotNull null
            if (ParentalLock.channelNeedsPin(context, srv.id, row.channel.uuid)) return@mapNotNull null
            EpgSearchState.Hit(row, ev)
        }
        state.focused = 0
        state.doneKey = key
    }

    // on opening: the field on a new search, the remembered row after a return from the detail
    LaunchedEffect(Unit) {
        delay(120)
        if (state.results.isNullOrEmpty()) runCatching { fieldFocus.requestFocus() }
        else if (isTv) runCatching { rowFocus.requestFocus() }
    }

    Scaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
                title = { Text(stringResource(R.string.epg_search)) },
                navigationIcon = {
                    Text(
                        "  \u2190  ",
                        modifier = Modifier.padding(8.dp).clickable { onBack() },
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                actions = {
                    val n = state.results?.size ?: 0
                    if (n > 0) Text(
                        stringResource(R.string.dvr_search_results) + " \u00B7 " + n,
                        color = cs.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(end = 16.dp)
                    )
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = if (isTv) 24.dp else 12.dp)
        ) {
            // ---- the text and the two modes ----
            if (isTv) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvSearchBar(
                        query = state.query,
                        placeholder = stringResource(R.string.epg_search_hint),
                        onQueryChange = { state.query = it.take(EpgSearch.MAX_CHARS) },
                        focusRequester = fieldFocus,
                        modifier = Modifier.weight(1f)
                    )
                    ModeChip(stringResource(R.string.epg_search_title_only), !state.fulltext) { state.fulltext = false }
                    ModeChip(stringResource(R.string.epg_search_fulltext), state.fulltext) { state.fulltext = true }
                }
            } else {
                OutlinedTextField(
                    value = state.query,
                    onValueChange = { state.query = it.take(EpgSearch.MAX_CHARS) },
                    singleLine = true,
                    shape = if (modern) RoundedCornerShape(999.dp) else androidx.compose.material3.OutlinedTextFieldDefaults.shape,
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    placeholder = { Text(stringResource(R.string.epg_search_hint)) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus)
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModeChip(stringResource(R.string.epg_search_title_only), !state.fulltext) { state.fulltext = false }
                    ModeChip(stringResource(R.string.epg_search_fulltext), state.fulltext) { state.fulltext = true }
                }
            }
            Spacer(Modifier.height(12.dp))

            // ---- the results ----
            val hits = state.results
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                hits == null -> Hint(stringResource(R.string.epg_search_min), null)
                state.error != null -> Hint(
                    stringResource(R.string.error_connection_title), state.error?.takeIf { it.isNotBlank() }
                )
                hits.isEmpty() -> Hint(
                    stringResource(R.string.dvr_search_empty), stringResource(R.string.epg_search_empty_note)
                )
                else -> {
                    val nowSec = System.currentTimeMillis() / 1000L
                    val todayKey = remember(nowSec / 3600) { dayKey(nowSec) }
                    val listState = rememberLazyListState(
                        initialFirstVisibleItemIndex = (state.focused - 2).coerceIn(0, (hits.size - 1).coerceAtLeast(0))
                    )
                    fun dayLabel(ev: EpgEvent): String =
                        if (dayKey(ev.start) == todayKey) context.getString(R.string.epg_today)
                        else dayFmt.format(Date(ev.start * 1000L)).replaceFirstChar { it.titlecase(locale) }
                    fun timeLabel(ev: EpgEvent): String =
                        hm.format(Date(ev.start * 1000L)) + " \u2013 " + hm.format(Date(ev.stop * 1000L))
                    Row(Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1.25f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            itemsIndexed(hits) { i, hit ->
                                HitRow(
                                    hit = hit,
                                    query = state.query,
                                    day = dayLabel(hit.ev),
                                    time = timeLabel(hit.ev),
                                    running = hit.ev.start <= nowSec && nowSec < hit.ev.stop,
                                    modern = modern,
                                    modifier = (if (i == state.focused) Modifier.focusRequester(rowFocus) else Modifier)
                                        .onFocusChanged { if (it.isFocused) state.focused = i },
                                    onClick = { state.focused = i; keyboard?.hide(); onOpen(hit.row, hit.ev) }
                                )
                            }
                            item { Spacer(Modifier.height(16.dp)) }
                        }
                        if (isTv) {
                            // the programme under the cursor: what the detail will show, without its buttons
                            val cur = hits.getOrNull(state.focused)
                            Spacer(Modifier.width(24.dp))
                            Column(
                                Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())
                            ) {
                                if (cur != null) {
                                    Text(
                                        cur.ev.title, style = MaterialTheme.typography.headlineSmall,
                                        fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        dayLabel(cur.ev) + " " + timeLabel(cur.ev) + " \u00B7 " + channelLabel(cur.row),
                                        color = cs.primary, style = MaterialTheme.typography.bodyMedium
                                    )
                                    if (cur.ev.subtitle.isNotBlank()) {
                                        Spacer(Modifier.height(8.dp))
                                        Text(cur.ev.subtitle, style = MaterialTheme.typography.titleSmall)
                                    }
                                    val text = cur.ev.description.ifBlank { cur.ev.summary }
                                    if (text.isNotBlank()) {
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text, color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 12, overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun dayKey(sec: Long): Int {
    val c = java.util.Calendar.getInstance()
    c.timeInMillis = sec * 1000L
    return c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
}

private fun channelLabel(row: ChannelRow): String {
    val n = row.channel.number
    return if (n != null && n > 0) "$n \u00B7 ${row.channel.name}" else row.channel.name
}

@Composable
private fun ModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier
            .dpadFocusable(shape)
            .clip(shape)
            .background(if (selected) cs.primaryContainer else cs.surfaceContainerHigh)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(
            label,
            color = if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge
        )
    }
}

@Composable
private fun Hint(title: String, detail: String?) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (detail != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    detail, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun HitRow(
    hit: EpgSearchState.Hit,
    query: String,
    day: String,
    time: String,
    running: Boolean,
    modern: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(if (modern) 14.dp else 8.dp)
    val title = remember(hit.ev.title, query) {
        val range = EpgSearch.matchRange(hit.ev.title, query)
        buildAnnotatedString {
            if (range == null) append(hit.ev.title)
            else {
                append(hit.ev.title.substring(0, range.first))
                withStyle(SpanStyle(color = cs.primary, fontWeight = FontWeight.SemiBold)) {
                    append(hit.ev.title.substring(range.first, range.second))
                }
                append(hit.ev.title.substring(range.second))
            }
        }
    }
    Row(
        modifier
            .fillMaxWidth()
            .dpadFocusable(shape)
            .clip(shape)
            .background(if (modern) cs.surfaceContainer else cs.surfaceVariant.copy(alpha = 0.35f))
            .then(if (modern) Modifier else Modifier.border(1.dp, cs.outlineVariant, shape))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.width(132.dp)) {
            Text(day, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                time, color = if (running) cs.primary else cs.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, maxLines = 1
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                channelLabel(hit.row), color = cs.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        if (running) {
            Spacer(Modifier.width(10.dp))
            Box(Modifier.size(10.dp).clip(CircleShape).background(cs.primary))
        }
    }
}
