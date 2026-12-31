package sk.tvhclient.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.focusable
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ViewComfy
import androidx.compose.material.icons.filled.ViewCompact
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.ChannelRow
import sk.tvhclient.shared.currentTimeSeconds
import sk.tvhclient.shared.formatDayLabel
import sk.tvhclient.shared.formatTimeHm
import sk.tvhclient.shared.model.EpgEvent
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private const val PX_PER_MIN = 4          // the width of 1 minute in dp
private const val DAY_MIN = 24 * 60
private const val PICON_COL = 64           // the minimum width of the channel column (narrow screens)
// M377: wide screens (TV/tablet >=600dp) — the channel column carries picon + number + name
private const val CHAN_COL_WIDE = 188
// M387: adaptive — the channel column is a percentage of the window width (narrow 19 %, wide 22 %),
// the font and picon on narrow screens scaled by a factor k = width / 390 (0.9–1.3)
private fun chanColFor(screenWidthDp: Int, compact: Boolean = false): Int =
    if (screenWidthDp >= 600) {
        // M388-fix: compact on a phone applies in landscape too (a narrower column)
        if (compact) (screenWidthDp * 16 / 100).coerceIn(140, 180)
        else (screenWidthDp * 22 / 100).coerceIn(CHAN_COL_WIDE - 28, 200)
    }
    else if (compact) (screenWidthDp * 18 / 100).coerceIn(60, 100)
    else (screenWidthDp * 19 / 100).coerceIn(PICON_COL, 110)
private fun epgScaleK(screenWidthDp: Int): Float =
    (screenWidthDp / 390f).coerceIn(0.9f, 1.3f)
private const val ROW_H = 64
// Modern mode: a taller row — the card carries the time ABOVE the name + a progress bar + the channel number under the picon
private const val ROW_H_M = 84
private const val DAY_SWITCH_DP = 64       // the threshold for dragging past the edge to switch the day
private const val NOW_TICK_MS = 30_000L    // how often to redraw the live line/progress
private const val DVR_REFRESH_MS = 150_000L // a silent DVR refresh (new/finished recordings)
// M837: a programme block narrower than this (dp) keeps its rounded clip: its paddings (up to 20 dp)
// leave no room for a glyph, and whatever the text still paints must not reach the neighbour
private const val GRID_BLOCK_CLIP_BELOW_DP = 48

// Where to land after switching the day by a gesture: to the end (previous day) or the start (next day)
private enum class DayJump { END, START }

/**
 * Merges multiple recordings of the same programme into a single block for the grid.
 * The same programme tends to be recorded several times with slightly different times (padding),
 * so an exact time match is not enough. We group by title and within a title
 * merge entries that overlap in time; from each cluster we keep
 * the one with the largest file (the most complete copy to play).
 * Different broadcasts of the same title (which do not overlap) stay separate.
 */
private fun collapseDvrOverlaps(
    list: List<sk.tvhclient.shared.model.DvrEntry>
): List<sk.tvhclient.shared.model.DvrEntry> {
    val out = ArrayList<sk.tvhclient.shared.model.DvrEntry>()
    for ((_, group) in list.groupBy { it.title }) {
        val sorted = group.sortedBy { it.start }
        val cluster = ArrayList<sk.tvhclient.shared.model.DvrEntry>()
        var clusterEnd = Long.MIN_VALUE
        for (e in sorted) {
            // M915 (issue #89): copies share most of their time; episodes in a row may touch by a minute
            if (cluster.isEmpty() || (clusterEnd - e.start) * 10 >= minOf(e.stop - e.start, clusterEnd - cluster.first().start) * 4 &&
                e.start < clusterEnd) {
                cluster.add(e)
                if (e.stop > clusterEnd) clusterEnd = e.stop
            } else {
                out.add(cluster.maxByOrNull { it.fileSize } ?: cluster.first())
                cluster.clear()
                cluster.add(e)
                clusterEnd = e.stop
            }
        }
        if (cluster.isNotEmpty()) out.add(cluster.maxByOrNull { it.fileSize } ?: cluster.first())
    }
    return out
}

/**
 * M830: the finished recordings of the guide's days, per channel (uuid, the name as a fallback),
 * with overlapping copies of one programme collapsed. Only the recordings inside [from, to) are
 * grouped — in HTSP mode the list is the whole archive and all of it used to be grouped and sorted.
 */
private fun dvrByChannelFor(
    entries: List<sk.tvhclient.shared.model.DvrEntry>?,
    from: Long,
    to: Long
): Map<String, List<sk.tvhclient.shared.model.DvrEntry>> {
    if (entries == null) return emptyMap()
    return entries.filter { it.stop > from && it.start < to }
        .groupBy { it.channelUuid.ifBlank { it.channelName } }
        .mapValues { (_, list) -> collapseDvrOverlaps(list) }
}

/** M837: the same channels, each with the very same list instance. */
private fun sameChannelLists(a: Map<String, List<EpgEvent>>, b: Map<String, List<EpgEvent>>): Boolean {
    if (a.size != b.size) return false
    for ((k, v) in a) if (b[k] !== v) return false
    return true
}

/**
 * M837: centres the selected cell after a horizontal D-pad step. [selStart] and [centre] are read
 * here, so a step restarts this effect without recomposing the grid screen; [onCentre] is always
 * the latest one (it closes over the current rows / EPG / day).
 */
@Composable
private fun CenterSelectionEffect(
    selStart: () -> Long?,
    centre: () -> Boolean,
    onCentre: suspend (Long) -> Unit
) {
    val currentOnCentre by androidx.compose.runtime.rememberUpdatedState(onCentre)
    val s = selStart()
    val c = centre()
    LaunchedEffect(s, c) {
        if (!c) return@LaunchedEffect
        currentOnCentre(s ?: return@LaunchedEffect)
    }
}

/**
 * M839: a D-pad row step that has to scroll. animateScrollToItem's default spring took 13-15 frames
 * (450-700 ms) per row on a slow TV box — far longer than the pause between two key presses, so
 * every step was cut short by the next one. Here the list scrolls by the exact distance that
 * brings the row [newFirst] to the top, in a fixed 130 ms. All guide rows have the same height and
 * there is no spacing between them, so the distance follows from the first visible row. The final
 * scrollToItem is the guarantee that the list ends precisely where the instant step would: on the
 * row's edge (it changes nothing when the animation already got there, e.g. at the end of the list).
 */
private suspend fun animateRowStep(listState: androidx.compose.foundation.lazy.LazyListState, newFirst: Int) {
    val first = listState.layoutInfo.visibleItemsInfo.firstOrNull()
    if (first == null || first.size <= 0) {
        listState.scrollToItem(newFirst)
        return
    }
    val delta = (newFirst - first.index) * first.size + first.offset
    if (delta != 0) listState.animateScrollBy(
        delta.toFloat(),
        androidx.compose.animation.core.tween(130, easing = androidx.compose.animation.core.LinearOutSlowInEasing)
    )
    if (listState.firstVisibleItemIndex != newFirst || listState.firstVisibleItemScrollOffset != 0) {
        listState.scrollToItem(newFirst)
    }
}

private const val GUIDE_PREWARM_DELAY_MS = 48L        // after the list came to rest, before measuring ahead
private const val GUIDE_PREWARM_SLICE_NS = 2_000_000L  // the longest stretch of measuring in one go

/** What [GuidePrewarmEffect] reads when it runs: the current channels and programmes. */
private class GuidePrewarmSource {
    var rows: List<ChannelRow> = emptyList()
    var epg: Map<String, List<EpgEvent>> = emptyMap()
    // counts the programme maps handed over: a new one (a channel's EPG has arrived) restarts the
    // measuring ahead — compared as a number, the map itself is never compared
    val epgGen = androidx.compose.runtime.mutableIntStateOf(0)
}

/** The values whose change restarts [GuidePrewarmEffect]. */
private data class GuidePrewarmKey(val first: Int, val scrolling: Boolean, val bucket: Int, val epgGen: Int)

/**
 * TV guide: measures the texts of the rows NEXT to the visible ones while the list rests, so that the
 * row a step brings in finds its text layouts in the shared measurer's cache ([GuideRowKit] for the
 * modern rows, [ClassicGuideKit] for the classic ones).
 *
 * WHY: a row step puts one new row into the list and that row's 20-30 text layouts were made inside
 * the frame of the step (or by the list's own prefetch between two frames of the step's animation) —
 * the largest single piece of main-thread work of a step on a slow TV box. Here the same work is
 * done ahead, between the steps, in slices of about 2 ms with a return to the message loop after
 * each (a key press or a frame is served first). It starts only when the list stands still and is
 * dropped by the next step. Only the measuring is done ahead, nothing is composed and nothing is
 * kept here: the rows are built exactly as before, and a text that was not prepared (a recording, a
 * programme that changed meanwhile) is measured when its row is composed, as always.
 * The rows in the direction of the last step go first: four ahead (nearest first), one behind. A
 * pause between steps is then enough for a few quick steps after it; the next step drops whatever
 * is not done yet, so the longer list costs no frame time.
 * After them the visible rows are measured for the next windows to the side (a horizontal step that
 * shifts the window brings a programme or two into EVERY visible row, all measured in one frame);
 * the nearest row ahead and the next window in the direction of the last shift go before all else.
 * A horizontal scroll pauses the measuring like a vertical one, so it never competes with its frames.
 * A programme map that arrives (the guide loads the channels' EPG as their rows appear) starts it
 * again: right after the guide opens, the first run found no programmes yet and measured nothing,
 * so the first steps measured everything inside their frames.
 */
@Composable
private fun GuidePrewarmEffect(
    kit: GuidePrewarm,
    listState: androidx.compose.foundation.lazy.LazyListState,
    rows: List<ChannelRow>,
    epg: Map<String, List<EpgEvent>>,
    dayStart: Long,
    bucket: () -> Int,
    visBeforeMin: Int,
    visAfterMin: Int,
    hScrolling: () -> Boolean
) {
    val currentBucket by androidx.compose.runtime.rememberUpdatedState(bucket)
    val currentHScrolling by androidx.compose.runtime.rememberUpdatedState(hScrolling)
    // The channels and the programmes are not keys of the effect (and not states): a key or a state is
    // compared with equals, and for these two that walks every list of the whole guide. The effect
    // takes whatever is current when it runs.
    val source = remember { GuidePrewarmSource() }
    androidx.compose.runtime.SideEffect {
        source.rows = rows
        if (source.epg !== epg) {
            source.epg = epg
            source.epgGen.intValue++
        }
    }
    LaunchedEffect(kit, listState, dayStart, visBeforeMin, visAfterMin) {
        var lastFirst = -1
        var lastBucket = -1
        var down = true    // the direction of the last vertical step
        var right = true   // the direction of the last horizontal shift of the window
        snapshotFlow {
            // a horizontal scroll counts as moving too: nothing is measured ahead during its frames
            GuidePrewarmKey(
                listState.firstVisibleItemIndex,
                listState.isScrollInProgress || currentHScrolling(),
                currentBucket(),
                source.epgGen.intValue
            )
        }.collectLatest { key ->
            val firstIdx = key.first
            val b = key.bucket
            if (lastFirst >= 0 && firstIdx != lastFirst) down = firstIdx > lastFirst
            lastFirst = firstIdx
            if (lastBucket >= 0 && b != lastBucket) right = b > lastBucket
            lastBucket = b
            if (key.scrolling) return@collectLatest
            kotlinx.coroutines.delay(GUIDE_PREWARM_DELAY_MS)
            val visible = listState.layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) return@collectLatest
            val lo = visible.first().index
            val hi = visible.last().index
            // the same window and the same minutes as the rows use (EpgGridTimeline / rememberGuideCells)
            val visStartMin = b * 30 - visBeforeMin
            val visEndMin = b * 30 + visAfterMin
            val dayEnd = dayStart + DAY_MIN * 60
            var sliceStart = System.nanoTime()

            // the programmes of the channel at [i] inside [fromMin, toMin), except the ones inside
            // [skipFrom, skipTo) (measured already)
            suspend fun warm(i: Int, fromMin: Int, toMin: Int, skipFrom: Int, skipTo: Int) {
                val r = source.rows.getOrNull(i) ?: return
                val events = source.epg[r.channel.uuid] ?: return
                for (ev in events) {
                    if (ev.stop <= dayStart || ev.start >= dayEnd) continue
                    val startMin = (((ev.start - dayStart) / 60).toInt()).coerceAtLeast(0)
                    val endMin = (((ev.stop - dayStart) / 60).toInt()).coerceAtMost(DAY_MIN)
                    if (startMin >= endMin || endMin <= fromMin || startMin >= toMin) continue
                    if (endMin > skipFrom && startMin < skipTo) continue
                    kit.prewarm(ev.start, ev.stop, startMin, endMin, ev.title.ifBlank { "—" })
                    if (System.nanoTime() - sliceStart > GUIDE_PREWARM_SLICE_NS) {
                        kotlinx.coroutines.delay(1)
                        sliceStart = System.nanoTime()
                    }
                }
            }
            // The visible rows for a NEXT window to the side: the programmes that a shift of the window
            // by one bucket (30 min of horizontal scroll) brings into the visible rows, which are
            // otherwise measured inside the frame of that step (every visible row at once); only the
            // programmes outside the current window (the ones inside it are measured already).
            suspend fun warmBucket(nb: Int) {
                if (nb < 0) return
                for (i in lo..hi) warm(i, nb * 30 - visBeforeMin, nb * 30 + visAfterMin, visStartMin, visEndMin)
            }

            // The rows in the direction of the last step go first: four ahead (nearest first), one behind.
            val order = if (down) intArrayOf(hi + 1, hi + 2, hi + 3, hi + 4, lo - 1)
            else intArrayOf(lo - 1, lo - 2, lo - 3, lo - 4, hi + 1)
            val dir = if (right) 1 else -1
            // What the very next key press needs comes first, whichever way it goes: the row one step
            // ahead and the next window in the direction of the last shift. It used to be the five rows
            // and only then the windows to the side, so a step to the side soon after opening the guide
            // (or after a vertical step) still measured its newcomers inside its frame.
            warm(order[0], visStartMin, visEndMin, 0, 0)
            warmBucket(b + dir)
            for (k in 1 until order.size) warm(order[k], visStartMin, visEndMin, 0, 0)
            warmBucket(b + 2 * dir)
            warmBucket(b - dir)
        }
    }
}

/** A single merged recording block for the grid (finished = green, in progress = red). */
private data class RecBlock(
    val start: Long,
    val stop: Long,
    val title: String,
    val inProgress: Boolean,
    val entry: sk.tvhclient.shared.model.DvrEntry
)

/** A navigation cell (D-pad): the time range + what opens on OK. Identical with the render. */
private class NavCell(val start: Long, val stop: Long, val detail: GridDetail)

/** Normalises a title for duplicate comparison: lower case, without "(ST)" and without "(number)". */
private fun normRecTitle(t: String): String {
    var s = t.lowercase()
    s = s.replace("(st)", " ")
    s = REC_TITLE_NUM.replace(s, " ")
    s = REC_TITLE_WS.replace(s, " ").trim()
    return s
}
// M837: compiled once — two patterns used to be compiled for every recording of every composed row
private val REC_TITLE_NUM = Regex("\\(\\d+\\)")
private val REC_TITLE_WS = Regex("\\s+")

/**
 * Merges both finished (green) and currently in-progress (red) recordings of one channel
 * into a single set of blocks. The same programme tends to be recorded several times with a different title
 * ("(ST)" variants) and time (padding) — so it merges entries whose titles match after
 * normalisation, OR that overlap in time substantially (>=40 % of the shorter of the two,
 * so that merely adjacent programmes touching through padding are not merged). In a cluster with
 * an in-progress recording the block is red (in progress), otherwise green. For a click/playback
 * the entry with the largest file (the most complete copy) is chosen.
 */
private fun mergeRecordings(
    dvrPast: List<sk.tvhclient.shared.model.DvrEntry>,
    inProgress: List<sk.tvhclient.shared.model.DvrEntry>
): List<RecBlock> {
    data class Item(val e: sk.tvhclient.shared.model.DvrEntry, val live: Boolean)
    val all = ArrayList<Item>()
    dvrPast.forEach { all.add(Item(it, false)) }
    inProgress.forEach { all.add(Item(it, true)) }
    if (all.isEmpty()) return emptyList()
    all.sortBy { it.e.start }

    val out = ArrayList<RecBlock>()
    val cluster = ArrayList<Item>()
    val cTitles = HashSet<String>()
    var cEnd = Long.MIN_VALUE

    fun flush() {
        if (cluster.isEmpty()) return
        val live = cluster.any { it.live }
        val start = cluster.minOf { it.e.start }
        val stop = cluster.maxOf { it.e.stop }
        val pick = (if (live) cluster.filter { it.live } else cluster)
            .maxByOrNull { it.e.fileSize }?.e ?: cluster.first().e
        out.add(RecBlock(start, stop, pick.title, live, pick))
        cluster.clear(); cTitles.clear(); cEnd = Long.MIN_VALUE
    }

    for (item in all) {
        val e = item.e
        val len = (e.stop - e.start).coerceAtLeast(1)
        val overlap = (minOf(cEnd, e.stop) - e.start).coerceAtLeast(0)
        // M915 (issue #89): the same title alone is not enough - the news at noon and in the evening became
        // one block over the whole afternoon. For the same title the shorter of the two decides.
        val shorter = if (cluster.isEmpty()) len else minOf(len, (cEnd - cluster.first().e.start).coerceAtLeast(1))
        val joins = cluster.isNotEmpty() && overlap > 0 &&
            (overlap >= len * 4 / 10 || (normRecTitle(e.title) in cTitles && overlap >= shorter * 4 / 10))
        if (cluster.isEmpty() || joins) {
            cluster.add(item); cTitles.add(normRecTitle(e.title))
            if (e.stop > cEnd) cEnd = e.stop
        } else {
            flush()
            cluster.add(item); cTitles.add(normRecTitle(e.title)); cEnd = e.stop
        }
    }
    flush()
    return out
}

// A sentinel for the "Favourites" item in the EPG filter (distinguishes it from a tag uuid and from null=All).
private const val EPG_FILTER_FAV = "\u0000fav"

// M587: a sentinel for the "Radio" item — the grid switches to radio stations.
private const val EPG_FILTER_RADIO = "\u0000radio"

// Remembering the selected EPG group per server for the app's runtime (default null = All).
private object EpgGroupFilter {
    private val sel = HashMap<String, String?>()
    fun get(serverId: String?): String? = if (serverId == null) null else sel[serverId]
    fun set(serverId: String?, group: String?) { if (serverId != null) sel[serverId] = group }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpgGridScreen(
    allRows: List<ChannelRow>,
    categories: List<sk.tvhclient.shared.api.ChannelCategory>,
    seed: Map<String, List<EpgEvent>>,
    onBack: () -> Unit,
    // M587: radio stations in the grid. From the Radio tab it opens straight in radio
    // mode (radioOnly), from the TV guide it is the "Radio" item in the group filter.
    radioRows: List<ChannelRow> = emptyList(),
    radioCategories: List<sk.tvhclient.shared.api.ChannelCategory> = emptyList(),
    radioOnly: Boolean = false,
    // M591: open straight at the stations (the TV guide from the radio player), but
    // with the option of switching back to TV channels with the filter
    startInRadio: Boolean = false,
    // M592: the channel/station the grid should start at (what is currently playing in the player)
    focusUuid: String? = null,
    // M593-fix: a counter of grid openings. When the screen stays in the composition
    // (a return to the player and the TV guide again), without it the jump to the playing
    // channel would not be repeated and the grid would stay on the previous channel.
    openToken: Int = 0,
    // A phone in modern mode plays radio through the mini player — the Radio tab
    // hands over its own launch, so that the behaviour from the grid does not differ from the list.
    onPlayRadio: ((ChannelRow, EpgEvent?) -> Unit)? = null
) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val modernUi = isModernUi()
    val server = remember { Tvh.store.active() }

    // The filter by group (tag). null = All, EPG_FILTER_FAV = Favourites, otherwise a tag uuid.
    // The choice is remembered for the app's runtime per server (EpgGroupFilter), default All.
    val sid = server?.id
    var selectedGroup by remember(sid) {
        mutableStateOf(
            when {
                radioOnly -> null
                startInRadio -> EPG_FILTER_RADIO   // M591
                else -> EpgGroupFilter.get(sid)
            }
        )
    }
    // M587: the source of the rows — either TV channels, or radio (the Radio tab / the "Radio" item)
    // a tag that has both TV channels and radio stations (e.g. "Slovak") is not taken as
    // a radio one — otherwise selecting it in the TV guide would switch the grid to stations
    val radioTagUuids = remember(radioCategories, categories) {
        // a tag that also has TV channels (e.g. the server has a tag "Radio" with a few TV channels)
        // stays a TV group — the grid does not switch to stations because of it
        val tv = categories.mapNotNull { it.tag?.uuid }.toSet()
        radioCategories.mapNotNull { it.tag?.uuid }.filterNot { it in tv }.toSet()
    }
    val radioMode = radioOnly || selectedGroup == EPG_FILTER_RADIO ||
        (selectedGroup != null && selectedGroup in radioTagUuids)
    // M587: in "radio only" mode (from the Radio tab) the choice is NOT stored in the shared
    // group memory — otherwise the TV guide would open in the radio group when at channels
    var groupPicked by remember { mutableStateOf(0) }   // a pick in the filter menu -> the focus goes to the grid (TV)
    fun pickGroup(g: String?) {
        groupPicked++
        selectedGroup = g
        if (!radioOnly) EpgGroupFilter.set(sid, g)
    }
    val baseRows = if (radioMode) radioRows else allRows
    val baseCats = if (radioMode) radioCategories else categories
    val rows = remember(baseRows, baseCats, selectedGroup, radioMode) {
        when (val g = selectedGroup) {
            null, EPG_FILTER_RADIO -> baseRows
            EPG_FILTER_FAV -> {
                val favs = if (sid != null) Favorites.all(context, sid) else emptySet()
                baseRows.filter { it.channel.uuid in favs }
            }
            else -> baseCats.firstOrNull { it.tag?.uuid == g }?.rows ?: baseRows
        }
    }
    // The channel list for zapping and the list in the player (CH+/CH-, overlay)
    // M740 (audit B13): the grid's list goes to the player only when the player is started FROM the
    // grid (playFromGrid) — writing it on every composition replaced the Channels list's groups too
    val gridPlaylist = remember { mutableStateOf<List<LivePlaylist.LiveChannel>>(emptyList()) }
    val playFromGrid: () -> Unit = { LivePlaylist.setFlat(gridPlaylist.value, HiddenChannels.all(context, server?.id)) }
    LaunchedEffect(rows) {
        val nowS = System.currentTimeMillis() / 1000
        gridPlaylist.value = (rows.map { r ->
            val cur = seed[r.channel.uuid]?.firstOrNull { it.isCurrentAt(nowS) }
            val nt = (cur?.title?.ifBlank { null }) ?: r.nowTitle ?: ""
            val ns = cur?.start ?: r.nowStart
            val ne = cur?.stop ?: r.nowStop
            LivePlaylist.LiveChannel(
                uuid = r.channel.uuid,
                name = r.channel.name,
                number = r.channel.number ?: 0, numberMinor = r.channel.numberMinor,
                piconUrl = r.piconUrl,
                nowTitle = nt,
                nowStart = ns,
                nowStop = ne
            )
        })
    }
    val loader = remember(server?.id) { PiconImageLoader.get(context, server) }

    // The programme/recording detail (overlays the grid); a click on a block opens it
    var detail by remember { mutableStateOf<GridDetail?>(null) }
    // M887: the guide search (the magnifier in the top bar) — an overlay like the detail; its text
    // and results are kept here, so they survive a visit to the detail of a found programme
    var searchOpen by remember { mutableStateOf(false) }
    val searchState = remember { EpgSearchState() }
    // M704 (JiRo): the RECORD key on the remote opened the detail and pressed Record in it
    var recordOnOpen by remember { mutableStateOf(false) }
    // The last focused block (D-pad) -> the INFO key shows its detail
    var lastFocused by remember { mutableStateOf<GridDetail?>(null) }
    val infoSig by TabController.infoKey
    LaunchedEffect(infoSig) {
        if (infoSig > 0 && (!searchOpen || detail != null)) detail = if (detail == null) lastFocused else null   // M887: not over the search
    }
    // M733 (issue #39): the GUIDE key / the TV guide button in the player asks for the GRID — the
    // grid stays composed under the player (so the list does not flash on return), and when the
    // channel had been started from a programme detail, that detail was still open on top of it
    // and the viewer had to press BACK first. A new open request closes the detail.
    val gridSig by TabController.epgGrid
    LaunchedEffect(gridSig) { if (gridSig > 0) { detail = null; recordOnOpen = false } }

    var dayOffset by remember { mutableStateOf(0) }
    // The ticking time (the live line and progress) — redrawn every 30s
    var now by remember { mutableLongStateOf(currentTimeSeconds()) }
    LaunchedEffect(Unit) {
        while (true) { kotlinx.coroutines.delay(NOW_TICK_MS); now = currentTimeSeconds() }
    }
    // The day the offsets count from follows the clock. dayStart used to be computed only when the
    // offset changed: a guide left open over midnight (it also stays composed under the player) kept
    // showing the day it was opened on, while the day strip marked "today".
    val today = remember(now / 60) { dayStartSec(0) }
    val dayStart = remember(dayOffset, today) { dayStartSec(dayOffset) }
    val dayEnd = dayStart + DAY_MIN * 60

    // EPG in bulk (one-off, smooth scrolling) — a shared cache via the VM.
    // A seed from now/next for an immediate first picture, until the bulk load finishes.
    val epgVm: EpgGridViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val epgFull by epgVm.epg.collectAsState()
    val epgLoading by epgVm.loading.collectAsState()
    val epgGen by epgVm.gen.collectAsState()
    // HTSP: one connection, progressively all channels (a no-op for HTTP)
    // M830: also on every opening from the player and about once a minute while the guide is shown —
    // the ViewModel then retries a failed load / reloads a stale one (a no-op otherwise)
    LaunchedEffect(epgGen, openToken, now / 60) { epgVm.loadHtsp() }
    // issue #119: the same for the rows on screen over HTTP (a no-op for HTSP), on every tick of the
    // clock (30 s), so that a retry that is due does not wait up to a minute more
    LaunchedEffect(epgGen, openToken, now) { epgVm.reloadShownRows() }
    // M837: the now/next seed is republished every few seconds while programmes change. Once the
    // full EPG covers a channel, its seed entry is overwritten here anyway — the merged map then has
    // the same content as the previous one, but as a NEW map it dropped the D-pad cell cache
    // (navCellsCache) and ran the grid content and every visible row item again. The previous map is
    // kept when it has the same channels with the very same lists (compared by identity: one lookup
    // per channel, no programme is compared).
    val epgPrev = remember { arrayOfNulls<Map<String, List<EpgEvent>>>(1) }
    val epg = remember(epgFull, seed) {
        // the seed (now/next) as a basis so that something shows at once; per-channel EPG
        // (progressive) overwrites the channels where we already have full data
        val merged = if (epgFull.isEmpty()) seed
        else {
            val m = HashMap<String, List<EpgEvent>>(seed)
            m.putAll(epgFull)
            val prev = epgPrev[0]
            if (prev != null && sameChannelLists(prev, m)) prev else m
        }
        epgPrev[0] = merged
        merged
    }

    // DVR recordings (past programmes, backwards) — a shared cache via DvrViewModel
    // (survives a tab switch, is not loaded from the server again)
    val dvrVm: DvrViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val dvrState by dvrVm.state.collectAsState()
    // M797: with the archive paged, the recordings of the guide's days are loaded only while it is open
    androidx.compose.runtime.DisposableEffect(Unit) {
        dvrVm.needGuideDays(true)
        onDispose { dvrVm.needGuideDays(false) }
    }
    LaunchedEffect(Unit) { if (!dvrVm.loadIfNeeded()) dvrVm.refreshIfStale() }   // M906 (issue #77)
    // A periodic (every 2.5 min) silent DVR refresh — new/finished recordings
    // appear in the grid soon (without waiting ~15 min for expiry).
    // Only while the guide can be seen: it stays composed under the player and in the background,
    // where each refresh still cleared the HTSP cache and fetched the whole archive again (44 000
    // recordings on a large server) — during playback too. A refresh that came due meanwhile runs
    // as soon as the guide is shown again. Not while a stream runs (the player in PiP over the guide,
    // M595: no supplementary queries next to a stream).
    val dvrLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    // M906 (issue #78): the loaded guide is saved when the guide is left or covered, rarely while it is shown
    androidx.compose.runtime.DisposableEffect(dvrLifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            if (ev == androidx.lifecycle.Lifecycle.Event.ON_START) epgVm.guideShown(true)
            else if (ev == androidx.lifecycle.Lifecycle.Event.ON_STOP) epgVm.guideShown(false)
        }
        dvrLifecycle.lifecycle.addObserver(obs)
        onDispose { dvrLifecycle.lifecycle.removeObserver(obs); epgVm.guideShown(false) }
    }
    // M937 (issue #52): entries the server rewrites show in the open guide (not under the player)
    LaunchedEffect(dvrLifecycle, epgGen) {
        dvrLifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) { epgVm.followLive() }
    }
    val dvrRefreshedAt = remember { longArrayOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(dvrLifecycle) {
        dvrLifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                val due = dvrRefreshedAt[0] + DVR_REFRESH_MS - android.os.SystemClock.elapsedRealtime()
                if (due > 0) kotlinx.coroutines.delay(due)
                if (!sk.tvhclient.shared.htsp.HtspData.streaming) dvrVm.refresh()
                dvrRefreshedAt[0] = android.os.SystemClock.elapsedRealtime()
            }
        }
    }
    // In the grid we want one block per programme. The same programme may be
    // recorded several times with slightly different times (padding) -> we merge
    // recordings with the same title that overlap in time, and keep
    // the one with the largest file (the most complete copy to play).
    // The archive (DvrScreen) stays untouched — all recordings are visible there.
    // We match to a channel by UUID (not by name), the name is only a fallback — otherwise
    // the block would appear on all identically named channels (e.g. regional ITV1 HD).
    // M830: only the days the guide can show (the range from Settings, one more day on each side so
    // that a copy overlapping the edge still joins its cluster). The first value is computed in
    // place — the marks and the D-pad cells are there in the first frame, as before — every later
    // DVR refresh (every 2.5 min, after a recording...) is computed off the main thread and the
    // previous marks stay until it is done.
    val dvrFrom = remember(EpgRangePref.backStateOf(context).value, now / 3600) {
        dayStartSec(-EpgRangePref.backStateOf(context).value) - 86400L
    }
    val dvrTo = remember(EpgRangePref.fwdStateOf(context).value, now / 3600) {
        dayStartSec(EpgRangePref.fwdStateOf(context).value) + 2 * 86400L
    }
    val dvrInitial = remember { dvrByChannelFor((dvrState as? DvrState.Loaded)?.entries, dvrFrom, dvrTo) }
    val dvrByChannel by androidx.compose.runtime.produceState(dvrInitial, dvrState, dvrFrom, dvrTo) {
        val entries = (dvrState as? DvrState.Loaded)?.entries
        value = if (entries == null) emptyMap()
            else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                dvrByChannelFor(entries, dvrFrom, dvrTo)
            }
    }
    val recordingList = remember(dvrState) {
        (dvrState as? DvrState.Loaded)?.recording ?: emptyList()
    }
    val inProgressByChannel = remember(recordingList) {
        // Just as with finished recordings (green): the same programme may
        // right now be being recorded several times with slightly different times (padding) /
        // on several tuners -> we merge overlapping entries with the same title,
        // so that two red blocks do not overlap in the grid.
        // We match to a channel by UUID (not by name) — with duplicate names/LCNs
        // (e.g. regional "ITV1 HD" 103) the red block would otherwise pop up on all of them.
        // The name is only a fallback for old servers without a UUID in the DVR entry.
        recordingList.groupBy { it.channelUuid.ifBlank { it.channelName } }
            .mapValues { (_, list) -> collapseDvrOverlaps(list) }
    }

    val density = androidx.compose.ui.platform.LocalDensity.current
    val configuration = LocalConfiguration.current
    // M388: compact density (phone <600dp only), toggled by a button in the header
    val ctxDen = LocalContext.current
    // phone = smallest dimension <600dp (compact applies in landscape too); never tablet/TV
    val epgCompact = configuration.smallestScreenWidthDp < 600 &&
        EpgDensityPref.compactStateOf(ctxDen).value
    val pxMin = if (epgCompact) 3 else PX_PER_MIN
    // M830: the grid starts AT the "now" position. It used to start at 0, composed every visible row
    // for the early morning, and only then the effect below jumped to "now" and all rows were built
    // again. The same formula as in the effect (today, "now" centred in the visible timeline).
    val initialNowPx = remember {
        val nowMin = ((currentTimeSeconds() - dayStart) / 60).toInt()
        val halfVisMin = ((configuration.screenWidthDp - chanColFor(configuration.screenWidthDp, epgCompact)) / 2) / pxMin
        with(density) { ((nowMin - halfVisMin).coerceIn(0, DAY_MIN) * pxMin).dp.toPx() }.toInt()
    }
    val hScroll = rememberScrollState(initial = initialNowPx)
    val firstJump = remember { booleanArrayOf(true) }   // M830

    // The visible time window (in minutes) — the rows render only the blocks nearby,
    // not all ~40. We bucket by 30 min, so that there is no redraw on every
    // pixel of horizontal scroll. That fixes the stutters when scrolling vertically.
    val pxPerMinPx = with(density) { pxMin.dp.toPx() }
    val screenWMin = remember(configuration.screenWidthDp, pxMin) {
        (with(density) { configuration.screenWidthDp.dp.toPx() } / pxPerMinPx).toInt()
    }
    val winBucket = remember(pxPerMinPx) {
        androidx.compose.runtime.derivedStateOf { (hScroll.value / pxPerMinPx / 30f).toInt() }
    }
    // M830: the window was [bucket - screen, bucket + 2 x screen + 30] with the FULL screen width
    // (the channel column included) — about four times what is visible, in every row. The scroll
    // position lies in [bucket, bucket + 30), so the visible part ends at most at bucket + 30 + the
    // timeline width. Margins on top of that:
    //  - before: a quarter of the screen, but at least the widest focus bubble (M377, 340 dp) — a
    //    selected short block just left of the edge must stay composed, its bubble reaches into view;
    //  - after: half a screen, but at least 90 min, so that a fast fling on a narrow phone does not
    //    outrun the window (there the result stays close to the old one; the gain is on TV / tablets:
    //    960 dp -> 430 min instead of 750).
    // The D-pad selection (navCells / selectRowAt / moveHorizontal) does not depend on this window;
    // the centring scroll puts the selected block into the visible part, which is always inside it.
    val visWMin = screenWMin - chanColFor(configuration.screenWidthDp, epgCompact) / pxMin
    // M837: only the two margins are computed here; the bucket itself is read in the row items
    // (visStartMin = bucket * 30 - before, visEndMin = bucket * 30 + after). Read in this body, every
    // 30 minutes of horizontal scroll (a D-pad step to the side, a drag) ran the whole screen body,
    // the header and the time ruler again before the rows got their new window.
    val visBeforeMin = maxOf(screenWMin / 4, 340 / pxMin + 5)
    val visAfterMin = 30 + visWMin + maxOf(screenWMin / 2, 90)
    // The window as functions: the rows' programme areas read the bucket themselves (EpgGridTimeline),
    // so a shift of the window restarts those alone, not the list items and the rows around them.
    val visStartFn: () -> Int = remember(winBucket, visBeforeMin) { { winBucket.value * 30 - visBeforeMin } }
    val visEndFn: () -> Int = remember(winBucket, visAfterMin) { { winBucket.value * 30 + visAfterMin } }

    // Smooth scrolling across the day boundary: at the edge of the timeline, switch the day.
    // Detection outside nested-scroll: we observe the finger movement directly (Initial pass,
    // without consuming), so horizontalScroll works normally. When hScroll
    // stands at the edge (0 or maxValue) and the finger keeps dragging in that direction, past a threshold
    // we switch the day. This is more reliable than reading the overscroll via onPostScroll
    // (which the fling phase mostly swallowed -> the edge did not switch).
    var pendingJump by remember { mutableStateOf<DayJump?>(null) }
    // The cursor selection (the purple frame) + the D-pad only make sense on TV; on touch (phone/tablet) it is pointless
    val isTv = remember { isTvUiMode(context) }   // M679
    var pendingCursorEdge by remember { mutableStateOf<DayJump?>(null) }

    // After a switch/opening, set the position: continuity across midnight, otherwise the current time
    LaunchedEffect(dayOffset, dayStart, pxMin) {
        var tries = 0
        while (hScroll.maxValue == 0 && tries < 25) {
            kotlinx.coroutines.delay(20); tries++
        }
        // a D-pad step over the edge of the day (pendingCursorEdge) lands at that edge, like a drag
        val targetPx = when (pendingJump ?: pendingCursorEdge) {
            DayJump.END -> hScroll.maxValue
            DayJump.START -> 0
            // M830: the first run after opening — the position was already set as the initial scroll
            // value (not computed again: a minute later it would shift by a few pixels)
            null -> if (firstJump[0] && dayOffset == 0) initialNowPx.coerceAtMost(hScroll.maxValue) else {
                // Another day: on TV the view goes where the selection effect below puts the cursor
                // (noon) — it used to go to 00:00 and the cursor was selected out of sight, so UP/DOWN
                // moved an invisible frame. Touch has no cursor and starts at 00:00 as before.
                val nowMin = if (dayOffset == 0)
                    (((currentTimeSeconds() - dayStart) / 60).toInt()) else if (isTv) 12 * 60 else 0
                // centre "now" in the middle of the visible part of the timeline (the screen width
                // without the channel logo column), so that a bit of the past is visible on the left too
                val halfVisMin = ((configuration.screenWidthDp - chanColFor(configuration.screenWidthDp, epgCompact)) / 2) / pxMin
                val startMin = (nowMin - halfVisMin).coerceIn(0, DAY_MIN)
                with(density) { (startMin * pxMin).dp.toPx() }.toInt()
                    .coerceAtMost(hScroll.maxValue)
            }
        }
        firstJump[0] = false
        // M830: nothing to do when it already stands there (the first run, or a state restored elsewhere)
        if (targetPx != hScroll.value) hScroll.scroll(androidx.compose.foundation.MutatePriority.PreventUserInput) {
            scrollBy((targetPx - hScroll.value).toFloat())
        }
        pendingJump = null
    }

    // --- D-pad navigation (TV): down/up holds the time column (the "now" line),
    // left/right moves through programmes in time. Our own selection model — automatic
    // Compose focus did not guarantee it (it flew off to the back arrow / outside the time column). ---
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    // One text measurer (with a cache), the styles and the colours for all rows of a modern TV guide:
    // a row that enters the list finds the texts measured before — see GuideRowKit
    val guideKit = if (modernUi && isTv) rememberGuideRowKit() else null
    // ... and the same for the classic guide on a TV, whose rows are drawn on a canvas too (EpgGridClassicRow.kt)
    val classicKit = if (!modernUi && isTv && GUIDE_CLASSIC_CANVAS) rememberClassicGuideKit() else null
    val prewarmKit: GuidePrewarm? = guideKit ?: classicKit
    if (prewarmKit != null) GuidePrewarmEffect(
        kit = prewarmKit, listState = listState, rows = rows, epg = epg, dayStart = dayStart,
        bucket = { winBucket.value }, visBeforeMin = visBeforeMin, visAfterMin = visAfterMin,
        hScrolling = { hScroll.isScrollInProgress }
    )
    val gridFocus = remember { FocusRequester() }
    val coroutineScope = rememberCoroutineScope()
    var scrollJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val daysBack = EpgRangePref.backStateOf(context).value
    val daysForward = EpgRangePref.fwdStateOf(context).value
    var selRow by remember { mutableStateOf(0) }
    var anchorTime by remember { mutableStateOf(now) }        // the time at which we hold the column
    var selStart by remember { mutableStateOf<Long?>(null) }  // the start of the selected cell
    var centerCellOnHorizontal by remember { mutableStateOf(false) }

    val navCellsCache = remember(rows, epg, dvrByChannel, inProgressByChannel, dayStart, now / 60) {
        java.util.concurrent.ConcurrentHashMap<Int, List<NavCell>>()
    }

    // The cells of one channel — identical with the render: merged recordings + programmes without overlap, by time
    fun navCells(idx: Int): List<NavCell> {
        return navCellsCache.getOrPut(idx) {
            val r = rows.getOrNull(idx) ?: return@getOrPut emptyList()
            val uuid = r.channel.uuid
            val evs = (epg[uuid] ?: emptyList()).filter { it.stop > dayStart && it.start < dayEnd }
            val dvr = (dvrByChannel[r.channel.uuid] ?: dvrByChannel[r.channel.name] ?: emptyList()).filter { it.stop > dayStart && it.start < dayEnd }
            val inProg = (inProgressByChannel[r.channel.uuid] ?: inProgressByChannel[r.channel.name] ?: emptyList()).filter { it.stop > dayStart && it.start < dayEnd }
            val recBlocks = mergeRecordings(dvr.filter { it.stop <= now }, inProg)
            val cells = ArrayList<NavCell>()
            recBlocks.forEach { rb ->
                cells.add(NavCell(rb.start, rb.stop,
                    if (rb.inProgress) GridDetail.InProgress(r, rb.entry) else GridDetail.Dvr(r, rb.entry)))
            }
            evs.filter { ev -> recBlocks.none { it.start < ev.stop && it.stop > ev.start } }
                .forEach { ev -> cells.add(NavCell(ev.start, ev.stop, GridDetail.Epg(r, ev))) }
            cells.sortBy { it.start }
            cells
        }
    }
    fun cellAt(cells: List<NavCell>, t: Long): NavCell? =
        cells.firstOrNull { it.start <= t && t < it.stop }
            ?: cells.minByOrNull { kotlin.math.abs(((it.start + it.stop) / 2) - t) }
    fun selectRowAt(idx: Int, t: Long) {
        val c = cellAt(navCells(idx), t)
        selRow = idx
        selStart = c?.start
        lastFocused = c?.detail
    }
    // M839: [held] = the key auto-repeats (it is held down) — such a step scrolls without an animation
    fun moveVertical(delta: Int, pageStep: Boolean = false, held: Boolean = false): Boolean {
        if (rows.isEmpty()) return false
        val layout = listState.layoutInfo
        val visibleItems = layout.visibleItemsInfo
        val viewportStart = layout.viewportStartOffset
        val viewportEnd = layout.viewportEndOffset
        val fullyVisible = visibleItems.filter {
            it.offset >= viewportStart && (it.offset + it.size) <= viewportEnd
        }
        val visibleCount = if (fullyVisible.isNotEmpty()) fullyVisible.size
                           else visibleItems.size.coerceAtLeast(1)

        val step = if (pageStep) visibleCount * delta else delta
        val target = (selRow + step).coerceIn(0, rows.lastIndex)
        if (target == selRow && (target == 0 || target == rows.lastIndex)) {
            return false  // edge -> let it escape (days up / down)
        }
        centerCellOnHorizontal = false
        selectRowAt(target, anchorTime)

        if (pageStep) {
            // Page jump: immediately snap to the new page without multi-frame animation
            scrollJob?.cancel()
            val maxFirstVisible = (rows.size - visibleCount).coerceAtLeast(0)
            val newFirst = if (delta > 0) {
                (listState.firstVisibleItemIndex + visibleCount).coerceIn(0, maxFirstVisible)
            } else {
                (listState.firstVisibleItemIndex - visibleCount).coerceAtLeast(0)
            }
            scrollJob = coroutineScope.launch {
                runCatching { listState.scrollToItem(newFirst) }
            }
        } else {
            val minVisible = fullyVisible.minOfOrNull { it.index } ?: listState.firstVisibleItemIndex
            val maxVisible = fullyVisible.maxOfOrNull { it.index } ?: listState.firstVisibleItemIndex

            if (target < minVisible) {
                val newFirst = target.coerceAtLeast(0)
                val isBusy = scrollJob?.isActive == true
                scrollJob?.cancel()
                scrollJob = coroutineScope.launch {
                    runCatching {
                        if (isBusy || held) listState.scrollToItem(newFirst)   // M839
                        else animateRowStep(listState, newFirst)
                    }
                }
            } else if (target > maxVisible) {
                val newFirst = (target - visibleCount + 1).coerceAtLeast(0)
                val isBusy = scrollJob?.isActive == true
                scrollJob?.cancel()
                scrollJob = coroutineScope.launch {
                    runCatching {
                        if (isBusy || held) listState.scrollToItem(newFirst)   // M839
                        else animateRowStep(listState, newFirst)
                    }
                }
            } else {
                // Target is already fully visible on screen: no scrolling needed
                scrollJob?.cancel()
            }
        }
        return true
    }
    fun moveHorizontal(dir: Int): Boolean {
        centerCellOnHorizontal = true
        val cells = navCells(selRow)
        if (cells.isEmpty()) return true
        var cur = cells.indexOfFirst { it.start == selStart }
        if (cur < 0) cur = cells.indexOfFirst { it.start <= anchorTime && anchorTime < it.stop }
        val ni = (if (cur < 0) 0 else cur) + dir
        if (ni < 0) {                       // before the first cell -> the previous day, jump to the end of the day
            if (dayOffset > -daysBack) { pendingCursorEdge = DayJump.END; dayOffset-- }
            return true
        }
        if (ni > cells.lastIndex) {          // after the last cell -> the next day, jump to the start of the day
            if (dayOffset < daysForward) { pendingCursorEdge = DayJump.START; dayOffset++ }
            return true
        }
        val c = cells[ni]
        selStart = c.start
        anchorTime = c.start
        lastFocused = c.detail
        return true
    }
    val onGridKey: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = handler@{ e ->
        if (e.type != KeyEventType.KeyDown) return@handler false
        when (e.nativeKeyEvent.keyCode) {
            android.view.KeyEvent.KEYCODE_CHANNEL_UP,
            android.view.KeyEvent.KEYCODE_PAGE_UP -> return@handler moveVertical(-1, pageStep = true)
            android.view.KeyEvent.KEYCODE_CHANNEL_DOWN,
            android.view.KeyEvent.KEYCODE_PAGE_DOWN -> return@handler moveVertical(1, pageStep = true)
            // M704: RECORD on a programme = its detail with Record pressed (the same flow as the
            // button: DVR profile choice, cancel when already scheduled, the result message)
            android.view.KeyEvent.KEYCODE_MEDIA_RECORD -> {
                val d = navCells(selRow).firstOrNull { it.start == selStart }?.detail
                if (d is GridDetail.Epg) { recordOnOpen = true; detail = d }
                return@handler true
            }
        }
        when (e.key) {
            Key.DirectionDown -> moveVertical(1, held = e.nativeKeyEvent.repeatCount > 0)   // M839
            Key.DirectionUp -> moveVertical(-1, held = e.nativeKeyEvent.repeatCount > 0)
            Key.DirectionLeft -> moveHorizontal(-1)
            Key.DirectionRight -> moveHorizontal(1)
            Key.DirectionCenter, Key.Enter -> {
                navCells(selRow).firstOrNull { it.start == selStart }?.let { detail = it.detail }
                true
            }
            else -> false
        }
    }
    // The initial selection + a reset on a day change: on the current day the "now" line, otherwise noon
    LaunchedEffect(dayOffset, dayStart, rows.size) {
        if (rows.isEmpty()) return@LaunchedEffect
        if (!isTv) { selStart = null; return@LaunchedEffect }  // touch: no cursor selection
        anchorTime = when (pendingCursorEdge) {
            DayJump.END -> dayStart + DAY_MIN.toLong() * 60 - 60   // the end of the day -> the last cell
            DayJump.START -> dayStart                              // the start of the day -> the first cell
            null -> if (dayOffset == 0) now else dayStart + 12L * 3600
        }
        pendingCursorEdge = null
        val safeRow = selRow.coerceIn(0, rows.lastIndex)
        selectRowAt(safeRow, anchorTime)
        runCatching { listState.scrollToItem(safeRow) }
    }
    // M592: a grid opened from the player starts on the channel that is currently playing —
    // until now it always jumped to the first channel in the list and the user had to hunt for it.
    // It applies once after opening; further navigation is driven by the cursor.
    var didFocusPlaying by remember(openToken) { mutableStateOf(false) }   // M593-fix
    var didLeavePlaying by remember(openToken) { mutableStateOf(false) }   // M593
    LaunchedEffect(rows, focusUuid, openToken) {
        if (didFocusPlaying || focusUuid == null || rows.isEmpty()) return@LaunchedEffect
        val idx = rows.indexOfFirst { it.channel.uuid == focusUuid }
        if (idx < 0) return@LaunchedEffect
        didFocusPlaying = true
        if (isTv) {
            selectRowAt(idx, anchorTime)
        } else {
            // M593: touch has no cursor — we at least mark the channel's currently running programme,
            // so that it is obvious where in the grid the user is moving from
            selRow = idx
            selStart = cellAt(navCells(idx), now)?.start
        }
        runCatching { listState.scrollToItem(idx) }
    }
    // M593-fix: on every opening from the player the correct group is restored too
    // (radio / TV channels), not only the first time
    LaunchedEffect(openToken) {
        if (openToken > 0 && !radioOnly) {
            selectedGroup = if (startInRadio) EPG_FILTER_RADIO else EpgGroupFilter.get(sid)
        }
    }
    // Focus on the grid after opening (TV)
    LaunchedEffect(Unit) {
        if (!isTv) return@LaunchedEffect
        kotlinx.coroutines.delay(150)
        runCatching { gridFocus.requestFocus() }
    }
    // M840: the focus returns to the grid when the programme detail closes (TV). The detail takes the
    // focus for its Play / Record button (M223, M697); when it leaves the composition, its focused
    // button goes with it and the focus falls to the first focusable of the screen — the back arrow
    // in the header. The selected block still looked selected (the selection is our own model, not
    // the focus), but the D-pad moved among the header icons and OK pressed one of them (a tester's
    // OK hit Refresh). It has been so since the detail got its initial focus, in both UI modes.
    // The first run (the guide opens without a detail) is left to the effect above. The request is
    // repeated after one frame in case the focus was reassigned only after this effect started.
    val detailOpen = detail != null
    val hadDetail = remember { booleanArrayOf(false) }
    LaunchedEffect(detailOpen) {
        if (detailOpen) { hadDetail[0] = true; return@LaunchedEffect }
        if (!isTv || !hadDetail[0]) return@LaunchedEffect   // touch: no forced focus
        if (searchOpen) return@LaunchedEffect   // M887: the detail was opened from the search, which takes the focus back itself
        runCatching { gridFocus.requestFocus() }
        androidx.compose.runtime.withFrameNanos { }
        runCatching { gridFocus.requestFocus() }
    }
    // M887: and when the search closes (TV) — its focused row leaves with it
    val hadSearch = remember { booleanArrayOf(false) }
    LaunchedEffect(searchOpen) {
        if (searchOpen) { hadSearch[0] = true; return@LaunchedEffect }
        if (!isTv || !hadSearch[0]) return@LaunchedEffect
        runCatching { gridFocus.requestFocus() }
        androidx.compose.runtime.withFrameNanos { }
        runCatching { gridFocus.requestFocus() }
    }
    // The same after a group is picked in the filter menu (TV): the focus stayed on the filter pill in
    // the header and the next DOWN went to a day chip instead of the programmes.
    LaunchedEffect(groupPicked) {
        if (!isTv || groupPicked == 0) return@LaunchedEffect
        runCatching { gridFocus.requestFocus() }
        androidx.compose.runtime.withFrameNanos { }
        runCatching { gridFocus.requestFocus() }
    }
    // Only scroll horizontally when navigating horizontally (D-pad Left/Right).
    // Moving vertically between channels keeps the current horizontal scroll position steady.
    // M837: the two keys are read inside a small leaf composable. As keys of an effect in this body
    // they made the whole screen body run again on every D-pad step (and once more when the centring
    // finished). The effect restarts on the same changes as before.
    CenterSelectionEffect({ selStart }, { centerCellOnHorizontal }) { s ->
        val cell = navCells(selRow).firstOrNull { it.start == s } ?: return@CenterSelectionEffect
        val visibleTimelineW = (configuration.screenWidthDp - chanColFor(configuration.screenWidthDp, epgCompact)).toFloat()
        val midSec = (cell.start + cell.stop) / 2
        val midMin = (((midSec - dayStart) / 60).toInt()).coerceIn(0, DAY_MIN)
        val halfVisPx = with(density) { (visibleTimelineW / 2f).dp.toPx() }
        val cellTarget = with(density) { (midMin * pxMin).dp.toPx() } - halfVisPx
        runCatching { hScroll.animateScrollTo(cellTarget.toInt().coerceIn(0, hScroll.maxValue)) }
        // M837: runCatching also swallows the cancellation of THIS effect. When the next step to the
        // side arrived during the animation, the cancelled run went on, cleared the flag and thereby
        // stopped the centring that had just started for the new cell — with the key held, every
        // second step was not followed by the scroll. A superseded run now ends here; the flag is
        // cleared only by the run that was not replaced (finished, or interrupted by another scroll).
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        centerCellOnHorizontal = false
    }

    Box(Modifier.fillMaxSize()) {
    // M887-fix: while the search is open the grid is not composed at all. Kept underneath, its
    // focusable surface took the D-pad as soon as the focus left the search field: DOWN moved the
    // grid's cursor and OK opened the detail of a programme the user could not see. The grid's
    // position (day, scroll, selected cell) is state of this screen, so it comes back as it was.
    if (!searchOpen) Scaffold(
        // M386: the outer Scaffold (MainActivity) already insets the content by the system bars;
        // the inner Scaffold + TopAppBar must not add their own insets, otherwise the EPG is
        // shifted lower than the other tabs (both in portrait and landscape).
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
                // M889/M890: one line. With the search icon added the title wrapped on a phone in
                // portrait; on a narrow screen it is also set smaller and the filter pill drops its
                // "all channels" label (the funnel stays), so the whole title fits.
                title = {
                    Text(
                        stringResourceTvGuide(), maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style = if (configuration.screenWidthDp < 480) MaterialTheme.typography.titleMedium
                                else MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    Text(
                        "  \u2190  ",
                        modifier = Modifier.padding(8.dp).clickable { onBack() },
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                actions = {
                    // M887: search the whole guide on the server
                    androidx.compose.material3.IconButton(onClick = { searchOpen = true }) {
                        androidx.compose.material3.Icon(
                            Icons.Default.Search,
                            contentDescription = stringResource(R.string.epg_search)
                        )
                    }
                    // M388: the density toggle (compact/comfortable) — phone <600dp only
                    if (configuration.smallestScreenWidthDp < 600) {
                        androidx.compose.material3.IconButton(onClick = {
                            EpgDensityPref.set(ctxDen, !EpgDensityPref.compactStateOf(ctxDen).value)
                        }) {
                            androidx.compose.material3.Icon(
                                if (epgCompact) Icons.Default.ViewComfy else Icons.Default.ViewCompact,
                                contentDescription = stringResource(R.string.epg_density)
                            )
                        }
                    }
                    if (epgLoading) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(22.dp).padding(end = 4.dp),
                            strokeWidth = 2.dp
                        )
                    }
                    // The filter by group: a pill (a funnel + the current filter), opens a list.
                    // The same mechanism on TV (D-pad + OK) and on a phone (click). BACK closes it.
                    val filterLabel = when (val g = selectedGroup) {
                        null -> if (radioOnly) stringResource(R.string.tab_radio)
                                else stringResource(R.string.all_channels)
                        EPG_FILTER_FAV -> stringResource(R.string.favorites)
                        EPG_FILTER_RADIO -> "\uD83D\uDCFB " + stringResource(R.string.tab_radio)   // M587
                        else -> (categories + radioCategories).firstOrNull { it.tag?.uuid == g }?.tag?.name
                            ?: stringResource(R.string.all_channels)
                    }
                    var filterMenu by remember { mutableStateOf(false) }
                    Box {
                        Row(
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .clickable { filterMenu = true }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            androidx.compose.material3.Icon(
                                Icons.Default.FilterList,
                                contentDescription = stringResource(R.string.epg_filter),
                                modifier = Modifier.size(20.dp)
                            )
                            val plainFilter = selectedGroup == null && !radioOnly
                            if (!(plainFilter && configuration.screenWidthDp < 480)) {
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    filterLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = if (configuration.screenWidthDp < 480) 90.dp else 150.dp),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            androidx.compose.material3.Icon(
                                Icons.Default.ArrowDropDown, contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        // Capping the menu height so that it fits on the screen (both in landscape and portrait,
                        // and on TV) and the bottom tags are reachable by scrolling. DropdownMenu scrolls internally.
                        val maxMenuHeight = (LocalConfiguration.current.screenHeightDp * 0.72f).dp
                        androidx.compose.material3.DropdownMenu(
                            expanded = filterMenu,
                            onDismissRequest = { filterMenu = false },
                            modifier = Modifier.heightIn(max = maxMenuHeight)
                        ) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.all_channels)) },
                                trailingIcon = { if (selectedGroup == null) androidx.compose.material3.Icon(Icons.Default.Check, null) },
                                onClick = { pickGroup(null); filterMenu = false }
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("\u2605 " + stringResource(R.string.favorites)) },
                                trailingIcon = { if (selectedGroup == EPG_FILTER_FAV) androidx.compose.material3.Icon(Icons.Default.Check, null) },
                                onClick = { pickGroup(EPG_FILTER_FAV); filterMenu = false }
                            )
                            // M587-fix: radio comes right after Favourites and has an icon — on the
                            // server a TAG named "Radio" may also exist (with TV channels),
                            // two identical items below each other would be confusing
                            if (!radioOnly && radioRows.isNotEmpty()) {
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text("\uD83D\uDCFB " + stringResource(R.string.tab_radio)) },
                                    trailingIcon = { if (selectedGroup == EPG_FILTER_RADIO) androidx.compose.material3.Icon(Icons.Default.Check, null) },
                                    onClick = { pickGroup(EPG_FILTER_RADIO); filterMenu = false }
                                )
                            }
                            baseCats.mapNotNull { it.tag }.forEach { tag ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text(tag.name) },
                                    trailingIcon = { if (selectedGroup == tag.uuid) androidx.compose.material3.Icon(Icons.Default.Check, null) },
                                    onClick = { pickGroup(tag.uuid); filterMenu = false }
                                )
                            }
                        }
                    }
                    androidx.compose.material3.IconButton(onClick = {
                        epgVm.refresh(); dvrVm.refresh()
                    }) {
                        androidx.compose.material3.Icon(
                            Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.retry)
                        )
                    }
                }
            )
        }
    ) { padding ->
        // M387-fix2: the displayCutout inset REMOVED — on phones with a cutout
        // on the left edge it made a wide white band in landscape and the EPG did not line up with the header;
        // the left margin is now the same as on the other tabs.
        Column(Modifier.fillMaxSize().padding(padding)) {
            // The day picker; the range backwards/forwards follows the setting (EpgRangePref) — daysBack/daysForward are defined above
            LaunchedEffect(daysBack, daysForward) {
                if (dayOffset < -daysBack) dayOffset = -daysBack
                if (dayOffset > daysForward) dayOffset = daysForward
            }
            val offsets = remember(daysBack, daysForward) { (-daysBack..daysForward).toList() }
            val dayListState = androidx.compose.foundation.lazy.rememberLazyListState()
            LaunchedEffect(Unit) {
                val idx = offsets.indexOf(0).coerceAtLeast(0)
                dayListState.scrollToItem(idx)
            }
            LaunchedEffect(dayOffset) {
                val idx = offsets.indexOf(dayOffset).coerceAtLeast(0)
                dayListState.animateScrollToItem(idx)
            }
            LazyRow(
                state = dayListState,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                items(offsets) { off ->
                    val dayAt = remember(off, today) { dayStartSec(off) }   // the labels follow the clock too
                    val label = if (off == 0) stringResource(R.string.epg_today) else formatDayLabel(dayAt)
                    Box(Modifier.padding(end = 8.dp)) {
                        if (modernUi) {
                            // Modern mode: a two-line pill — the day in bold + the date in small print
                            val cs = MaterialTheme.colorScheme
                            val sel = off == dayOffset
                            val dayName = if (off == 0) stringResource(R.string.epg_today) else label.substringBeforeLast(" ")
                            val dayDate = if (off == 0)
                                java.text.SimpleDateFormat("d.M.", java.util.Locale.getDefault())
                                    .format(java.util.Date(dayAt * 1000))
                            else label.substringAfterLast(" ")
                            Column(
                                Modifier
                                    .clip(RoundedCornerShape(24.dp))
                                    .background(
                                        if (sel) cs.primary
                                        else if (isLightTheme()) cs.surfaceContainerLowest
                                        else cs.surfaceContainer
                                    )
                                    .then(
                                        if (sel) Modifier
                                        else Modifier.border(1.dp, cs.outlineVariant, RoundedCornerShape(24.dp))
                                    )
                                    .clickable { pendingJump = null; dayOffset = off }
                                    .padding(horizontal = 18.dp, vertical = 7.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    dayName,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                    color = if (sel) cs.onPrimary else cs.onSurface,
                                    maxLines = 1
                                )
                                Text(
                                    dayDate,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (sel) cs.onPrimary.copy(alpha = 0.8f) else cs.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        } else {
                            FilterChip(
                                selected = off == dayOffset,
                                onClick = { pendingJump = null; dayOffset = off },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }

            // The timeline (header) — scrolls horizontally together with the rows;
            // modern mode: additionally a teal bubble with the current time above the now-line
            Row {
                Spacer(Modifier.width(chanColFor(configuration.screenWidthDp, epgCompact).dp))
                Box(Modifier.horizontalScroll(hScroll)) {
                    Row {
                        // M423-fix2: the ruler respects the 12/24 h option. The tiles and
                        // the "now" bubble go through formatTimeHm, here it was "%02d:00"
                        // hard-coded — the only place where the 24-hour format remained.
                        val ruler12 = !ClockPref.is24(LocalContext.current)
                        val ampm = remember { java.text.DateFormatSymbols.getInstance().amPmStrings }   // M740
                        // M837: formatted once, not 24 String.format calls on every pass of this content
                        val rulerLabels = remember(ruler12, ampm) {
                            List(24) { h ->
                                if (ruler12) {
                                    val h12 = if (h % 12 == 0) 12 else h % 12
                                    "%d:00 %s".format(h12, ampm[if (h < 12) 0 else 1])   // M740: the locale's AM/PM
                                } else "%02d:00".format(h)
                            }
                        }
                        for (h in 0 until 24) {
                            Text(
                                rulerLabels[h],
                                modifier = Modifier.width((60 * pxMin).dp).padding(start = 4.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (modernUi && dayOffset == 0) {
                        val nowMin = ((now - dayStart) / 60).toInt()
                        if (nowMin in 0..DAY_MIN) {
                            Box(
                                Modifier
                                    .offset(x = (nowMin * pxMin).dp)
                                    // M425: previously there was "- 26" here, i.e. half
                                    // of the bubble width estimated for the shape HH:mm.
                                    // With 12-hour time the bubble is wider and
                                    // the marker moved off the line. Now it shifts
                                    // by half of the real measured width.
                                    .layout { measurable, constraints ->
                                        val p = measurable.measure(constraints)
                                        layout(p.width, p.height) {
                                            p.place(-p.width / 2, 0)
                                        }
                                    }
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(MaterialTheme.colorScheme.primary)
                                    .padding(horizontal = 9.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    formatTimeHm(now),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            val onEventClick: (ChannelRow, EpgEvent) -> Unit = remember {
                { r, ev ->
                    if (!isTv) didLeavePlaying = true   // M593: after a programme is selected the marker disappears
                    detail = GridDetail.Epg(r, ev)
                }
            }
            val onDvrClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit = remember {
                { r, e -> detail = GridDetail.Dvr(r, e) }
            }
            val onInProgressClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit = remember {
                { r, rec -> detail = GridDetail.InProgress(r, rec) }
            }

            // The channel rows
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(gridFocus)
                    .focusable()
                    .onPreviewKeyEvent(onGridKey)
                    .pointerInput(daysBack, daysForward) {
                        val edgePx = DAY_SWITCH_DP.dp.toPx()
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var accum = 0f
                            var switched = false
                            while (true) {
                                val ev = awaitPointerEvent(PointerEventPass.Initial)
                                val ch = ev.changes.firstOrNull() ?: break
                                if (!ch.pressed) break
                                val dx = ch.position.x - ch.previousPosition.x
                                val atStart = hScroll.value <= 0
                                val atEnd = hScroll.maxValue > 0 && hScroll.value >= hScroll.maxValue
                                if (!switched && atStart && dx > 0f && dayOffset > -daysBack) {
                                    // the start of the day, dragging to the right (into the past) -> the previous day
                                    accum += dx
                                    if (accum >= edgePx) { pendingJump = DayJump.END; dayOffset--; switched = true }
                                } else if (!switched && atEnd && dx < 0f && dayOffset < daysForward) {
                                    // the end of the day, dragging to the left (into the future) -> the next day
                                    accum += -dx
                                    if (accum >= edgePx) { pendingJump = DayJump.START; dayOffset++; switched = true }
                                } else if (!atStart && !atEnd) {
                                    accum = 0f
                                }
                            }
                        }
                    }
            ) {
                itemsIndexed(
                    items = rows,
                    key = { _, it -> it.channel.uuid },
                    contentType = { _, _ -> "epg_row" }
                ) { idx, row ->
                    val uuid = row.channel.uuid
                    // Progressive: load the EPG for this channel when the row is visible
                    // M830: a short wait first — a row that only flies past during a fast scroll
                    // leaves the composition before it and is not downloaded at all
                    LaunchedEffect(uuid, epgGen) {
                        kotlinx.coroutines.delay(150)
                        epgVm.ensureChannel(uuid)
                    }
                    // issue #118: a row that has scrolled away no longer waits before the rows on screen
                    androidx.compose.runtime.DisposableEffect(uuid) {
                        epgVm.rowShown(uuid)
                        onDispose { epgVm.rowGone(uuid) }
                    }
                    val rowDvr = remember(uuid, dvrByChannel, dayStart, dayEnd) {
                        (dvrByChannel[row.channel.uuid] ?: dvrByChannel[row.channel.name] ?: emptyList())
                            .filter { it.stop > dayStart && it.start < dayEnd }
                    }
                    val rowInProgress = remember(uuid, inProgressByChannel, dayStart, dayEnd) {
                        (inProgressByChannel[row.channel.uuid] ?: inProgressByChannel[row.channel.name] ?: emptyList())
                            .filter { it.stop > dayStart && it.start < dayEnd }
                    }
                    // M750 (performance audit U2): keyed on THIS channel's list, not on the whole map —
                    // the progressive load publishes a new map per channel and every visible row used to
                    // re-filter and redraw; an unchanged list keeps its identity, so the row is skipped
                    val chEvents = epg[uuid]
                    val rowEvents = remember(uuid, chEvents, dayStart, dayEnd) {
                        (chEvents ?: emptyList()).filter { it.stop > dayStart && it.start < dayEnd }
                    }
                    // The selection of THIS row. Read directly (idx == selRow), every row step ran the
                    // item content of all visible rows again, although only two rows change: the one
                    // that loses the selection and the one that gets it. A derived state invalidates
                    // a row only when its own value changes — and it is read by the row's programme
                    // area alone (EpgGridTimeline), so neither this item nor the channel cell runs again.
                    val rowSelected = remember(idx) {
                        androidx.compose.runtime.derivedStateOf { if (idx == selRow) selStart else null }
                    }
                    val rowSelectedFn: () -> Long? = remember(rowSelected) { { rowSelected.value } }
                    EpgGridRow(
                        row = row,
                        events = rowEvents,
                        dvr = rowDvr,
                        inProgress = rowInProgress,
                        dayStart = dayStart,
                        now = now,
                        showNow = dayOffset == 0,
                        visStart = visStartFn,   // M837: the bucket is read by the row's programme area
                        visEnd = visEndFn,
                        hScroll = hScroll,
                        loader = loader,
                        selected = rowSelectedFn,
                        playing = uuid == focusUuid && !didLeavePlaying,   // M593
                        guideKit = guideKit,
                        classicKit = classicKit,
                        onEventClick = onEventClick,
                        onDvrClick = onDvrClick,
                        onInProgressClick = onInProgressClick
                    )
                }
            }
        }
    }

        // M887: the search overlay. While the detail of a found programme is open it leaves the
        // composition (the D-pad must not reach its rows under the detail); its state stays.
        if (searchOpen && detail == null) {
            androidx.compose.material3.Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                EpgSearchScreen(
                    state = searchState,
                    rows = baseRows,
                    onBack = { searchOpen = false },
                    onOpen = { row, ev -> detail = GridDetail.Epg(row, ev) }
                )
            }
        }

        // The detail overlay (overlays the grid, keeps its position)
        detail?.let { d ->
            BackHandler { detail = null }
            androidx.compose.material3.Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                GridDetailContent(
                    detail = d,
                    loader = loader,
                    onBack = { detail = null },
                    onPlay = {
                        // M813: a channel started from the grid — BACK in the grid must no longer
                        // return to the channel the player had when it opened the guide
                        if (d is GridDetail.Epg || d is GridDetail.InProgress) TabController.clearEpgOrigin()
                        when (d) {
                            is GridDetail.Epg ->
                                if (radioMode && onPlayRadio != null) onPlayRadio(d.row, d.ev)
                                else { playFromGrid(); playLive(context, d.row, d.ev, radioMode) }   // M587 / M740
                            is GridDetail.Dvr -> playDvr(context, d.rec)
                            is GridDetail.InProgress ->
                                if (radioMode && onPlayRadio != null) onPlayRadio(d.row, null)
                                else { playFromGrid(); playLiveChannel(context, d.row, radioMode) }   // M740
                        }
                    },
                    onPlayFromStart = (d as? GridDetail.InProgress)?.let { ip ->
                        { playDvr(context, ip.rec) }
                    },
                    playLabelRes = if (d is GridDetail.InProgress) R.string.play_live else R.string.play,
                    // M483: after deleting/stopping, let the block disappear from the grid
                    onDvrChanged = { dvrVm.refresh() },
                    recordOnOpen = recordOnOpen,
                    onRecordOnOpenUsed = { recordOnOpen = false }
                )
            }
        }
    }
}

private sealed class GridDetail {
    abstract val row: ChannelRow   // M786: the channel of every kind of detail
    data class Epg(override val row: ChannelRow, val ev: EpgEvent) : GridDetail()
    data class Dvr(override val row: ChannelRow, val rec: sk.tvhclient.shared.model.DvrEntry) : GridDetail()
    // A recording in progress — it can be played live as well as from the start
    data class InProgress(override val row: ChannelRow, val rec: sk.tvhclient.shared.model.DvrEntry) : GridDetail()
}

@Composable
private fun GridDetailContent(
    detail: GridDetail,
    loader: coil.ImageLoader,
    onBack: () -> Unit,
    onPlay: () -> Unit,
    onPlayFromStart: (() -> Unit)? = null,
    playLabelRes: Int = R.string.play,
    onDvrChanged: () -> Unit = {},
    recordOnOpen: Boolean = false,
    onRecordOnOpenUsed: () -> Unit = {}
) {
    val context = LocalContext.current
    // M704: the RECORD key — from the grid (recordOnOpen) or pressed while the detail is open
    var recordRequest by remember(detail) { mutableStateOf(if (recordOnOpen) 1 else 0) }
    LaunchedEffect(Unit) { if (recordOnOpen) onRecordOnOpenUsed() }
    val playFocus = remember { FocusRequester() }
    // M697: a programme that has not started has no Play button — without an initial focus the
    // D-pad kept driving the grid underneath and OK did nothing in the detail. Record (or the
    // back arrow when the user cannot record) takes the focus instead.
    val recFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }

    // ---- M473: recording a programme from the detail (both modern and classic mode) ----
    val dvrScope = rememberCoroutineScope()
    val recEventId = (detail as? GridDetail.Epg)?.ev?.eventId
    var canRecord by remember { mutableStateOf(false) }
    var recBusy by remember { mutableStateOf(false) }
    var recMsg by remember { mutableStateOf<String?>(null) }
    // M484: an error must be distinguished by colour — "Could not add dvrEntry" in green
    // looked like successful scheduling
    var recOk by remember { mutableStateOf(true) }
    // M483: after a successful deletion/stop we no longer offer the button (the entry is gone)
    var recDone by remember { mutableStateOf(false) }
    // M483: confirming a deletion/stop
    var confirmDvr by remember { mutableStateOf(false) }
    // M475: if the recording already exists, we hold on to it — we offer to cancel it
    var existingRec by remember {
        mutableStateOf<sk.tvhclient.shared.model.DvrEntry?>(null)
    }
    var recReload by remember { mutableStateOf(0) }
    var recKnown by remember(detail) { mutableStateOf(false) }   // M704: existingRec has been determined
    // M483: the rights are needed for a DVR entry too (deleting), not just for an EPG programme
    LaunchedEffect(detail, recReload) {
        val ep = (detail as? GridDetail.Epg)
        val srv = Tvh.store.active()
        canRecord = if (srv == null) false else DvrController.access(srv).canRecord
        existingRec = if (ep == null || srv == null) null
        else DvrController.scheduledFor(srv, ep.row.channel.uuid, ep.ev.start, ep.ev.stop)
        recKnown = true
    }
    // M483: the entry that the delete/stop actions concern
    val dvrEntry: sk.tvhclient.shared.model.DvrEntry? = when (detail) {
        is GridDetail.Dvr -> detail.rec
        is GridDetail.InProgress -> detail.rec
        is GridDetail.Epg -> null
    }
    val stopping = detail is GridDetail.InProgress

    // The fields common to both types
    val title: String
    val subtitle: String
    val channelName: String
    val piconUrl: String?
    val start: Long
    val stop: Long
    val desc: String
    val ageRating: Int
    val episode: String
    // M483: do we have a file on the server that can be played? (previously `recorded` —
    // the same field was also used for the badge, which is why a recording in progress
    // reported "Recorded". The badge is now handled separately, by state.)
    val hasFile: Boolean
    when (detail) {
        is GridDetail.Epg -> {
            title = detail.ev.title.ifBlank { "—" }
            subtitle = detail.ev.subtitle
            channelName = detail.row.channel.name
            piconUrl = detail.row.piconUrl
            start = detail.ev.start; stop = detail.ev.stop
            desc = detail.ev.bestDescription
            ageRating = detail.ev.ageRating
            episode = detail.ev.episodeOnscreen
            hasFile = false
        }
        is GridDetail.Dvr -> {
            title = detail.rec.title
            subtitle = detail.rec.dispSubtitle
            channelName = detail.rec.channelName
            piconUrl = detail.row.piconUrl
            start = detail.rec.start; stop = detail.rec.stop
            desc = detail.rec.dispDescription
            ageRating = 0
            episode = ""
            hasFile = true
        }
        is GridDetail.InProgress -> {
            title = detail.rec.title
            subtitle = detail.rec.dispSubtitle
            channelName = detail.row.channel.name
            piconUrl = detail.row.piconUrl
            start = detail.rec.start; stop = detail.rec.stop
            desc = detail.rec.dispDescription
            ageRating = 0
            episode = ""
            hasFile = true
        }
    }
    val durationMin = ((stop - start) / 60).toInt()

    Column(
        Modifier
            .fillMaxSize()
            // M704: RECORD pressed while the detail is open = the Record button
            .onPreviewKeyEvent { e ->
                if (e.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_RECORD) {
                    if (e.type == KeyEventType.KeyDown) recordRequest++
                    true
                } else false
            }
            .verticalScroll(rememberScrollState())
    ) {
        // The header with the picon and the back button
        val detailModern = isModernUi()
        val dcs = MaterialTheme.colorScheme
        Box(
            Modifier
                .fillMaxWidth()
                .height(160.dp)
                .background(
                    if (detailModern) androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(
                            dcs.primaryContainer.copy(alpha = if (isLightTheme()) 0.55f else 0.45f),
                            dcs.background
                        )
                    ) else androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(dcs.surfaceVariant, dcs.surfaceVariant)
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            if (piconUrl != null) {
                if (detailModern) {
                    // the picon on a light plate (white picons on a dark background)
                    Box(
                        Modifier
                            .clip(androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                            .background(if (isLightTheme()) dcs.surfaceContainerLowest else dcs.surfaceContainerHigh)
                            .border(1.dp, dcs.outlineVariant, androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                            .padding(horizontal = 20.dp, vertical = 12.dp)
                    ) {
                        AsyncImage(
                            model = ImageRequest.Builder(context).data(piconUrl).build(),
                            contentDescription = channelName,
                            imageLoader = loader,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.height(72.dp)
                        )
                    }
                } else {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(piconUrl).build(),
                        contentDescription = channelName,
                        imageLoader = loader,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.height(90.dp).padding(8.dp)
                    )
                }
            } else {
                Text(channelName, style = MaterialTheme.typography.titleLarge)
            }
            if (detailModern) {
                Box(
                    Modifier.align(Alignment.TopStart).padding(10.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(dcs.surfaceContainerHigh.copy(alpha = 0.9f))
                        .focusRequester(backFocus)
                        .dpadFocusable(androidx.compose.foundation.shape.CircleShape)
                        .clickable { onBack() }
                        .padding(10.dp)
                ) {
                    Text("\u2190", style = MaterialTheme.typography.titleMedium, color = dcs.onSurface)
                }
            } else {
                androidx.compose.material3.IconButton(
                    onClick = onBack,
                    modifier = Modifier.align(Alignment.TopStart).padding(4.dp).focusRequester(backFocus)
                        .dpadFocusable(androidx.compose.foundation.shape.CircleShape)   // M698
                ) {
                    Text("\u2190", style = MaterialTheme.typography.titleLarge)
                }
            }
        }

        Column(Modifier.padding(16.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = if (detailModern) androidx.compose.ui.text.font.FontWeight.Bold else null
            )
            // M483: three states instead of one — a recording in progress is red
            // (the same as its block in the grid), finished and scheduled ones are in the accent colour.
            // M485: a scheduled recording of a programme that is already running is "Recording" —
            // the state is read from the entry, not just from where the detail was opened from
            val exRec = existingRec
            val epgRecordingNow = exRec != null && exRec.isRecordingNow
            val badgeRes: Int? = when {
                detail is GridDetail.InProgress -> R.string.epg_recording_badge
                detail is GridDetail.Dvr -> R.string.epg_recorded_badge
                epgRecordingNow -> R.string.epg_recording_badge
                exRec != null -> R.string.epg_scheduled_badge
                else -> null
            }
            if (detailModern && badgeRes != null) {
                val live = detail is GridDetail.InProgress || epgRecordingNow
                val badgeColor = if (live) Color(0xFFE53935) else dcs.primary
                val glyph = when {
                    live -> "\u25CF "
                    detail is GridDetail.Dvr -> "\u2713 "
                    else -> "\u23F1 "
                }
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                        .background(
                            if (live) badgeColor.copy(alpha = 0.18f)
                            else dcs.primaryContainer.copy(alpha = 0.6f)
                        )
                        .padding(horizontal = 10.dp, vertical = 3.dp)
                ) {
                    Text(
                        glyph + stringResource(badgeRes),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        color = badgeColor
                    )
                }
            }
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(subtitle, style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            // The meta row: channel · date · time · length
            val durText = stringResource(R.string.dur_min, durationMin.toInt())   // M740: translated unit
            val meta = buildString {
                // M786 (issue #42): with the channel number — two channels can share a name
                val chNum = detail.row.channel.numberText
                if (chNum.isNotBlank()) { append(chNum); append("  ") }
                append(channelName)
                append("  ·  ")
                append(formatDayLabel(start))
                append("  ·  ")
                append(formatTimeHm(start)); append(" - "); append(formatTimeHm(stop))
                if (durationMin > 0) { append("  ·  "); append(durText) }
                if (episode.isNotBlank()) { append("  ·  "); append(episode) }
                if (ageRating > 0) { append("  ·  "); append(ageRating); append("+") }
            }
            Text(meta, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)

            Spacer(Modifier.height(16.dp))
            // Play only if there is something to play: a DVR recording, or an EPG programme
            // that is running right now (live). A future/unrecorded one cannot be played.
            val nowSec = currentTimeSeconds()
            val playable = hasFile || (nowSec in start..<stop)
            if (playable) {
                // On TV/a remote, put the initial focus on Play, so that OK works straight away
                LaunchedEffect(detail) {
                    kotlinx.coroutines.delay(150)
                    runCatching { playFocus.requestFocus() }
                }
                androidx.compose.material3.Button(
                    onClick = onPlay,
                    // M698: the same focus frame as the other buttons (a filled button showed the focus only faintly on TV)
                    modifier = Modifier.fillMaxWidth().focusRequester(playFocus).dpadFocusable(androidx.compose.foundation.shape.RoundedCornerShape(20.dp))
                ) {
                    androidx.compose.material3.Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = null
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(playLabelRes),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                // A recording in progress — play from the start (you will catch up with the start)
                if (onPlayFromStart != null) {
                    Spacer(Modifier.height(8.dp))
                    androidx.compose.material3.OutlinedButton(
                        onClick = onPlayFromStart,
                        modifier = Modifier.fillMaxWidth().dpadFocusable(androidx.compose.foundation.shape.RoundedCornerShape(20.dp))   // M698
                    ) {
                        androidx.compose.material3.Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = null
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.play_from_start),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }
            } else {
                Text(
                    stringResource(
                        if (start > nowSec) R.string.not_started else R.string.not_available
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // M473: recording — only for an EPG programme that has not ended yet,
            // and only if the user has the right to record on the server
            // M475: record / cancel a scheduled recording
            val rec = existingRec
            val recVisible = canRecord && recEventId != null && stop > nowSec
            if (!playable) {
                // M697: initial focus for a future programme (see recFocus)
                LaunchedEffect(detail, recVisible) {
                    kotlinx.coroutines.delay(150)
                    runCatching { if (recVisible) recFocus.requestFocus() else backFocus.requestFocus() }
                }
            }
            if (recVisible) {
                Spacer(Modifier.height(10.dp))
                // M606: an optional DVR profile selection before recording
                var askProfiles by remember { mutableStateOf<List<String>>(emptyList()) }
                fun doRecord(profile: String?) {
                        val srv = Tvh.store.active() ?: return
                        recBusy = true; recMsg = null
                        dvrScope.launch {
                            if (profile != null) DvrAskPref.setLastUsed(context, srv.id, profile)
                            val r = if (rec != null) DvrController.cancel(srv, rec)
                            // M484: the programme description -> the entry is reflected in the list immediately
                            else DvrController.recordEvent(
                                srv, recEventId,
                                detail.row.channel.uuid,
                                start, stop, title, profile
                            )
                            // M484: on a duplicate the server returns only a terse error —
                            // we look up where the recording already is
                            val dup = if (r.success || rec != null) null
                            else DvrController.duplicateOf(srv, title)
                            recBusy = false
                            recOk = r.success
                            recMsg = when {
                                r.success && rec != null -> context.getString(R.string.dvr_rec_cancelled)
                                r.success -> context.getString(R.string.dvr_rec_scheduled)
                                dup != null && dup.channelName.isNotBlank() ->
                                    context.getString(
                                        R.string.dvr_rec_duplicate, dup.channelName,
                                        formatDayLabel(dup.start) + " " + formatTimeHm(dup.start)
                                    )
                                else -> ConnLimitText.of(context, r.error) ?: context.getString(   // M692
                                    if (r.timeout) R.string.err_timeout else R.string.dvr_rec_failed
                                )
                            }
                            if (r.success) {
                                recReload++          // determine the state again
                                onDvrChanged()       // M485: the blocks in the grid too
                            }
                        }
                }
                if (askProfiles.isNotEmpty()) {
                    val srv = Tvh.store.active()
                    DvrProfilePickDialog(
                        options = askProfiles,
                        subtitle = title,
                        lastUsed = srv?.let { DvrAskPref.lastUsed(context, it.id) },
                        selected = -1,
                        onPick = { name -> askProfiles = emptyList(); doRecord(name) },
                        onDismiss = { askProfiles = emptyList() },
                        dpad = true
                    )
                }
                fun recordClick() {
                    if (recBusy) return
                    val srv = Tvh.store.active() ?: return
                    if (rec != null) { doRecord(null); return }
                    dvrScope.launch {
                        val opts = DvrProfileAsk.options(context, srv)
                        if (opts.isEmpty()) doRecord(null) else askProfiles = opts
                    }
                }
                // M704: RECORD key; waits until the scheduled state is known (existingRec loads async)
                LaunchedEffect(recordRequest, recKnown) {
                    if (recordRequest > 0 && recKnown) { recordRequest = 0; recordClick() }
                }
                androidx.compose.material3.OutlinedButton(
                    onClick = { recordClick() },
                    enabled = !recBusy,
                    // M483: the same width and internal layout as the playback
                    // buttons above — previously the button was narrow, sized to the text
                    modifier = Modifier.fillMaxWidth().focusRequester(recFocus).dpadFocusable()
                ) {
                    androidx.compose.material3.Icon(
                        when {
                            // M485: a running recording is "stopped", not cancelled
                            epgRecordingNow -> Icons.Default.Stop
                            rec != null -> Icons.Default.Close
                            else -> Icons.Default.FiberManualRecord
                        },
                        contentDescription = null
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            recBusy -> stringResource(R.string.dvr_rec_working)
                            epgRecordingNow -> stringResource(R.string.dvr_stop_button)
                            rec != null -> stringResource(R.string.dvr_rec_cancel_button)
                            else -> stringResource(R.string.dvr_rec_button)
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }

            // M483: a DVR entry — a finished recording can be deleted, one in progress
            // stopped. Until now the button was only offered for an EPG programme, so
            // a recording opened from the grid could not be removed at all.
            if (canRecord && dvrEntry != null && !recDone) {
                Spacer(Modifier.height(10.dp))
                androidx.compose.material3.OutlinedButton(
                    onClick = { confirmDvr = true },
                    enabled = !recBusy,
                    modifier = Modifier.fillMaxWidth().dpadFocusable()
                ) {
                    androidx.compose.material3.Icon(
                        if (stopping) Icons.Default.Stop else Icons.Default.Delete,
                        contentDescription = null
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            recBusy -> stringResource(R.string.dvr_del_working)
                            stopping -> stringResource(R.string.dvr_stop_button)
                            else -> stringResource(R.string.dvr_delete_button)
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }

            recMsg?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium,
                    color = if (recOk) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error)
            }

            // M696: a rule for the whole series (EPG programmes only, with "Enable timers" on)
            if (detail is GridDetail.Epg && canRecord) {
                Tvh.store.active()?.let { s ->
                    Spacer(Modifier.height(8.dp))
                    RecordSeriesButton(s, title, detail.row.channel.uuid, canRecord, serieslink = detail.ev.serieslinkUri)
                }
            }

            // M728 (issue #31): the programme image from the EPG (only an EPG programme carries it)
            (detail as? GridDetail.Epg)?.ev?.image?.takeIf { it.isNotBlank() }?.let { img ->
                Spacer(Modifier.height(16.dp))
                ProgrammeImage(img, spaceAfter = 0.dp)
            }
            if (desc.isNotBlank() && detailModern) {
                Spacer(Modifier.height(16.dp))
                Box(
                    Modifier.fillMaxWidth()
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                        .background(if (isLightTheme()) dcs.surfaceContainerLowest else dcs.surfaceContainer)
                        .border(1.dp, dcs.outlineVariant, androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                        .padding(14.dp)
                ) {
                    Text(desc, style = MaterialTheme.typography.bodyMedium)
                }
            } else if (desc.isNotBlank()) {
                Spacer(Modifier.height(16.dp))
                Text(desc, style = MaterialTheme.typography.bodyMedium)
            }
            // M828: optional "Search on ČSFD / IMDb" (a programme and a recording alike); the
            // placeholder of an untitled programme is not a query
            ProgrammeSearchBlock(if (title == "—") "" else title)
        }
    }

    // M483: deleting/stopping always asks — it is irreversible and on a remote
    // control OK is easily pressed by accident.
    if (confirmDvr && dvrEntry != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDvr = false },
            title = {
                Text(stringResource(
                    if (stopping) R.string.dvr_stop_title else R.string.dvr_del_title
                ))
            },
            text = {
                Text(stringResource(
                    if (stopping) R.string.dvr_stop_msg else R.string.dvr_del_msg,
                    dvrEntry.title
                ))
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    confirmDvr = false
                    val srv = Tvh.store.active()
                        ?: return@TextButton
                    recBusy = true; recMsg = null
                    dvrScope.launch {
                        val r = if (stopping) DvrController.stop(srv, dvrEntry)   // M710
                        else DvrController.delete(srv, dvrEntry)
                        recBusy = false
                        recOk = r.success
                        recMsg = when {
                            r.success && stopping -> context.getString(R.string.dvr_stop_done)
                            r.success -> context.getString(R.string.dvr_del_done)
                            else -> ConnLimitText.of(context, r.error) ?: context.getString(   // M715
                                if (r.timeout) R.string.err_timeout else R.string.dvr_del_failed
                            )
                        }
                        if (r.success) {
                            recDone = true
                            onDvrChanged()   // the grid loads the DVR list again
                        }
                    }
                }, modifier = Modifier.dpadFocusable()) {   // M698
                    Text(stringResource(
                        if (stopping) R.string.dvr_stop_button else R.string.delete
                    ))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { confirmDvr = false }, modifier = Modifier.dpadFocusable()) {   // M698
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun EpgGridRow(
    row: ChannelRow,
    events: List<EpgEvent>,
    dvr: List<sk.tvhclient.shared.model.DvrEntry>,
    inProgress: List<sk.tvhclient.shared.model.DvrEntry>,
    dayStart: Long,
    now: Long,
    showNow: Boolean,
    visStart: () -> Int,   // the culling window, read by EpgGridTimeline only
    visEnd: () -> Int,
    hScroll: androidx.compose.foundation.ScrollState,
    loader: coil.ImageLoader,
    selected: () -> Long? = { null },   // the start of this row's selected cell, read by EpgGridTimeline only
    playing: Boolean = false,   // M593: the channel/station that is currently playing in the player
    guideKit: GuideRowKit? = null,   // shared by the rows of a modern TV guide (EpgGridRowCanvas.kt)
    classicKit: ClassicGuideKit? = null,   // shared by the rows of a classic TV guide (EpgGridClassicRow.kt)
    onEventClick: (ChannelRow, EpgEvent) -> Unit,
    onDvrClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    onInProgressClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit
) {
    val context = LocalContext.current
    val modern = isModernUi()
    // M387: adaptive dimensions by window width; wide screens (>=600dp) stay
    // exactly as after M377 (k = 1, the original row heights)
    val conf = LocalConfiguration.current
    // M388: compact density on a phone (the toggle in the EPG header)
    val ctxDen = LocalContext.current
    val epgCompact = conf.smallestScreenWidthDp < 600 && EpgDensityPref.compactStateOf(ctxDen).value
    val pxMin = if (epgCompact) 3 else PX_PER_MIN
    val chanW = chanColFor(conf.screenWidthDp, epgCompact)
    val wide = conf.screenWidthDp >= 600
    val k = if (wide) 1f else epgScaleK(conf.screenWidthDp)
    // narrow screens: the row is a bit taller, so that "number · name" fits under the picon;
    // compact = lower rows (more channels on screen)
    val rowH = if (wide) {
        // M388-fix: a phone in landscape can be compact too (lower rows)
        if (epgCompact) { if (modern) 58 else 50 } else { if (modern) ROW_H_M else ROW_H }
    }
        else if (epgCompact) ((if (modern) 62 else 54) * k).toInt()
        else (((if (modern) ROW_H_M + 6 else ROW_H + 16)) * k).toInt()
    // M830: the row is recomposed on every window shift / tick — the picon request and the blocks'
    // time labels were built again each time (two formatTimeHm per block). The labels are keyed on
    // what they depend on: the times, the 12/24 h pattern (M423) and the time zone.
    val piconRequest = remember(context, row.piconUrl) { ImageRequest.Builder(context).data(row.piconUrl).build() }
    val hmPattern = sk.tvhclient.shared.TimeFormatConfig.hm
    val tzId = java.util.TimeZone.getDefault().id
    // M839: the modern guide on a TV draws a row's blocks on one canvas (EpgGridRowCanvas.kt); the
    // classic mode and phones / tablets keep one composable per block. Set to false to switch it off.
    val canvasRow = modern && isTvUiMode(context)
    // the classic guide on a TV draws its rows on a canvas as well (EpgGridClassicRow.kt); the kit is
    // made by the screen for a TV in the classic mode only (GUIDE_CLASSIC_CANVAS)
    val classicCanvas = !modern && classicKit != null
    // the scroll position as the selected block's bubble reads it while it is placed (ModernGridBlock)
    val viewportLeft: () -> Int = remember(hScroll) { { hScroll.value } }
    // ... and whether the timeline is moving, as the canvas reads it while drawing pinned labels
    val hScrolling: () -> Boolean = remember(hScroll) { { hScroll.isScrollInProgress } }
    Row(Modifier.height(rowH.dp)) {
        // The channel column. M377: on wide screens (TV/tablet)
        // picon → number → name in a row (as in the Tvheadend web UI) for both modes;
        // M387: on narrow phones the picon + "number · name" underneath it.
        if (wide) {
            val cs = MaterialTheme.colorScheme
            // M840: the channel cell (plate, border, picon, number, name) of a modern TV row is a cached
            // layer too — it moves with the row and changes only with the picon or the M593 highlight.
            // Everything in it is drawn inside the cell's bounds, so the layer's clip cuts nothing.
            val cellLayer = if ((canvasRow && GUIDE_ROW_LAYER) || (classicCanvas && GUIDE_CLASSIC_ROW_LAYER))
                Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            else Modifier
            Row(
                Modifier.width(chanW.dp).height(rowH.dp)
                    .then(cellLayer)
                    .padding(horizontal = 4.dp, vertical = 3.dp)
                    .then(
                        // M837: the rounded background is drawn as a shape — no clip layer (nothing in
                        // the cell reaches its corners; the picon and the texts keep to their own bounds)
                        if (modern) Modifier
                            .background(
                                when {
                                    // M593: the playing channel is highlighted in a grid opened from the player
                                    playing -> cs.primaryContainer.copy(alpha = if (isLightTheme()) 0.5f else 0.4f)
                                    isLightTheme() -> cs.surfaceContainerLowest
                                    else -> cs.surfaceContainer
                                },
                                RoundedCornerShape(12.dp)
                            )
                            .border(
                                if (playing) 2.dp else 1.dp,
                                if (playing) cs.primary else cs.outlineVariant,
                                RoundedCornerShape(12.dp)
                            )
                        else if (playing) Modifier   // M593: classic mode — an outline only
                            .border(2.dp, cs.primary, RoundedCornerShape(8.dp))   // M837: no clip
                        else Modifier
                    )
                    .padding(start = 4.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    // M837: the picon is inset by 3 dp and scaled to fit, so it never reaches the
                    // rounded corners (radius 9 / 4 dp) — the plate is drawn as a shape, without a clip
                    Modifier.size((rowH - 18).dp.coerceAtMost(52.dp))
                        .background(piconBackground(), RoundedCornerShape(if (modern) 9.dp else 4.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (row.piconUrl != null) {
                        AsyncImage(
                            model = piconRequest,
                            contentDescription = row.channel.name,
                            imageLoader = loader,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(3.dp)
                        )
                    } else {
                        Text(
                            row.channel.name.take(3).uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1
                        )
                    }
                }
                val num = row.channel.number
                if (num != null && num > 0) {
                    Text(
                        row.channel.numberText,   // M711
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        color = cs.primary,
                        maxLines = 1,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
                Text(
                    row.channel.name,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 6.dp).weight(1f)
                )
            }
        } else {
            // M387: narrow screens (both classic and modern) — the picon on top, under it
            // a single "number · name" line (ellipsised); without a picon, a large number.
            val cs = MaterialTheme.colorScheme
            val num = row.channel.number
            // M786 (issue #42): without a picon the number already stands in its place, in full — the line
            // under it then carries the name alone, so less of it is cut off
            val label = if (num != null && num > 0 && row.piconUrl != null) "${row.channel.numberText} · ${row.channel.name}" else row.channel.name   // M711
            Column(
                Modifier.width(chanW.dp).height(rowH.dp)
                    .padding(horizontal = 4.dp, vertical = 3.dp)
                    .then(
                        if (modern) Modifier   // M837: as in the wide cell
                            .background(
                                when {
                                    playing -> cs.primaryContainer.copy(alpha = if (isLightTheme()) 0.5f else 0.4f)   // M593
                                    isLightTheme() -> cs.surfaceContainerLowest
                                    else -> cs.surfaceContainer
                                },
                                RoundedCornerShape(12.dp)
                            )
                            .border(
                                if (playing) 2.dp else 1.dp,
                                if (playing) cs.primary else cs.outlineVariant,
                                RoundedCornerShape(12.dp)
                            )
                        else if (playing) Modifier   // M593
                            .border(2.dp, cs.primary, RoundedCornerShape(8.dp))   // M837: no clip
                        else Modifier
                    )
                    .padding(bottom = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    Modifier.fillMaxWidth().weight(1f)
                        .padding(
                            start = if (epgCompact) 2.dp else 4.dp,
                            end = if (epgCompact) 2.dp else 4.dp,
                            top = if (epgCompact) 2.dp else 4.dp,
                            bottom = if (epgCompact) 1.dp else 2.dp
                        )
                        // M837: compact keeps the clip — there the picon is inset by 1 dp only and a
                        // full-size picon is cut by the rounded corners
                        .then(
                            if (epgCompact) Modifier
                                .clip(RoundedCornerShape(if (modern) 9.dp else 4.dp))
                                .background(piconBackground())
                            else Modifier.background(piconBackground(), RoundedCornerShape(if (modern) 9.dp else 4.dp))
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (row.piconUrl != null) {
                        AsyncImage(
                            model = piconRequest,
                            contentDescription = row.channel.name,
                            imageLoader = loader,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(if (epgCompact) 1.dp else 3.dp)
                        )
                    } else if (num != null && num > 0) {
                        val full = row.channel.numberText   // M786 (issue #42): "2.1", not just "2"
                        Text(
                            full,
                            fontSize = ((if (epgCompact) 16 else 20) * (if (full.length > 4) 0.75f else 1f) * k).sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            color = cs.primary,
                            maxLines = 1
                        )
                    } else {
                        Text(
                            row.channel.name.take(3).uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1
                        )
                    }
                }
                Text(
                    label,
                    fontSize = ((if (epgCompact) 9 else 10) * k).sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = if (modern) cs.onSurfaceVariant else cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 2.dp)
                )
            }
        }
        // The programme area is a composable of its own — it reads the culling window and the selection
        // (see EpgGridTimeline), so a window shift or a selection step does not run this row again
        EpgGridTimeline(
            row = row, events = events, dvr = dvr, inProgress = inProgress,
            dayStart = dayStart, now = now, showNow = showNow,
            visStart = visStart, visEnd = visEnd, hScroll = hScroll, selected = selected,
            modern = modern, canvasRow = canvasRow, classicCanvas = classicCanvas,
            guideKit = guideKit, classicKit = classicKit,
            rowH = rowH, pxMin = pxMin, epgCompact = epgCompact, hmPattern = hmPattern, tzId = tzId,
            viewportLeft = viewportLeft, hScrolling = hScrolling,
            onEventClick = onEventClick, onDvrClick = onDvrClick, onInProgressClick = onInProgressClick
        )
    }
}

/**
 * The programme area of a guide row (EpgGridRow). [visStart] / [visEnd] (the culling window, from the
 * 30-minute bucket of the horizontal scroll) and [selected] (the start of this row's selected cell,
 * null for none) are READ HERE.
 *
 * WHY: they used to be read by the list item and handed to EpgGridRow as values, so every shift of the
 * window (each 30 minutes of horizontal scroll: a step to the side, all visible rows at once) and every
 * selection step (two rows) ran the whole row again — the channel cell with its plate, picon request,
 * number and name included, although nothing in it depends on them. Read inside this composable, they
 * restart only the programme area; the channel cell is left alone.
 */
@Composable
private fun EpgGridTimeline(
    row: ChannelRow,
    events: List<EpgEvent>,
    dvr: List<sk.tvhclient.shared.model.DvrEntry>,
    inProgress: List<sk.tvhclient.shared.model.DvrEntry>,
    dayStart: Long,
    now: Long,
    showNow: Boolean,
    visStart: () -> Int,
    visEnd: () -> Int,
    hScroll: androidx.compose.foundation.ScrollState,
    selected: () -> Long?,
    modern: Boolean,
    canvasRow: Boolean,
    classicCanvas: Boolean,
    guideKit: GuideRowKit?,
    classicKit: ClassicGuideKit?,
    rowH: Int,
    pxMin: Int,
    epgCompact: Boolean,
    hmPattern: String,
    tzId: String,
    viewportLeft: () -> Int,
    hScrolling: () -> Boolean,
    onEventClick: (ChannelRow, EpgEvent) -> Unit,
    onDvrClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    onInProgressClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit
) {
    val visStartMin = visStart()
    val visEndMin = visEnd()
    val selectedStart = selected()
    // Recordings (finished green + in-progress red) merged into a single
    // set of blocks — without overlaps and duplicates (including "(ST)" title variants);
    // we render only the blocks in the visible window (culling).
    // Keep the object graph minimal for scrolling: do not recompute all titles for every drag event.
    // M840: the two values are computed here, above the timeline, because both of its variants use them
    val recBlocks = remember(dvr, inProgress, now / 60) {
        mergeRecordings(dvr.filter { it.stop <= now }, inProgress)
    }
    // Adjacent recordings of different programmes often overlap by the margin (padding).
    // We cut the overlap in its middle, so that the blocks abut and do not overlap.
    val recBounds = remember(recBlocks) {
        val n = recBlocks.size
        val vs = LongArray(n) { recBlocks[it].start }
        val ve = LongArray(n) { recBlocks[it].stop }
        for (i in 1 until n) {
            if (recBlocks[i].start < ve[i - 1]) {
                val mid = (recBlocks[i].start + ve[i - 1]) / 2
                ve[i - 1] = mid
                if (vs[i] < mid) vs[i] = mid
            }
        }
        vs to ve
    }
    // the cells of a canvas row: once for the row, for both of its parts (rememberGuideCells)
    val guideCells = if (canvasRow || classicCanvas) rememberGuideCells(events, recBlocks, recBounds, dayStart, hmPattern, tzId)
    else emptyList<GuideCell>()
    // M840: the timeline of a modern TV row is rasterised ONCE into a viewport-sized offscreen layer
    // and that texture is moved while the list scrolls. Measured on a slow TV box (4x Cortex-A35,
    // Mali, 1080p at 59.94 Hz, release build, DOWN x20): with one composable per block (M835), with
    // blocks without clip layers (M838) and with one canvas per row (M839) the render thread needed
    // the same 12-14 ms to sync and issue the draw commands plus 7-8 ms to complete the frame — about
    // 20 ms per animated frame against a 16.7 ms budget, whatever the node structure. The cost is
    // the GPU drawing ~100 rounded blocks and ~200 text runs again on every frame of the scroll,
    // although only the rows' positions change.
    //
    // WHERE the layer sits: on the VIEWPORT box (the visible timeline width x the row height, about
    // 1 MB per row), in front of horizontalScroll. The day-wide content inside it (1440 min x pxMin,
    // some 8 000-11 000 px) would exceed the GPU's maximum texture size as a layer of its own.
    //
    // WHAT is outside the layer: the selected block. An offscreen layer clips to its bounds and the
    // M377 bubble casts a shadow beyond the row, so the selected block is composed in a second
    // viewport on top (guideOverlayViewport), not cached. The now-line of that row goes with it,
    // because it is drawn above a selected block (and below an expanded bubble, zIndex) — the
    // order of everything drawn stays: blocks, selected block, now-line.
    //
    // WHEN a row is drawn again: when its content changes (programmes / recordings, the 30 s tick
    // read by the canvas, the selection entering or leaving the row, a shift of the culling window)
    // and when the timeline scrolls horizontally. Nothing in the row reads the vertical scroll
    // position, so a vertical scroll frame only composites the textures.
    if (canvasRow && GUIDE_ROW_LAYER) Box(Modifier.height(rowH.dp)) {
        Box(
            Modifier
                .graphicsLayer {
                    // While the timeline scrolls horizontally the content changes on every frame:
                    // a cached texture would be rendered again each time, with a render target
                    // switch per row on top. The row is then drawn directly, as before M840.
                    compositingStrategy =
                        if (GUIDE_ROW_LAYER_DIRECT_ON_HSCROLL && hScroll.isScrollInProgress) CompositingStrategy.Auto
                        else CompositingStrategy.Offscreen
                }
                .horizontalScroll(hScroll, enabled = true)
                .height(rowH.dp)
        ) {
            Box(Modifier.width((DAY_MIN * pxMin).dp).height(rowH.dp)) {
                ModernTvRowBlocks(
                    row = row, cells = guideCells,
                    now = now, visStartMin = visStartMin, visEndMin = visEndMin,
                    rowH = rowH, pxMin = pxMin, compact = epgCompact, selectedStart = selectedStart,
                    onEventClick = onEventClick, onDvrClick = onDvrClick, onInProgressClick = onInProgressClick,
                    part = ROW_PART_CACHED, viewportLeft = viewportLeft, hScrolling = hScrolling, kit = guideKit
                )
                if (showNow && selectedStart == null) ModernNowLine(now, dayStart, pxMin, rowH)
            }
        }
        if (selectedStart != null) Box(Modifier.matchParentSize().guideOverlayViewport(hScroll)) {
            Box(Modifier.width((DAY_MIN * pxMin).dp).height(rowH.dp)) {
                ModernTvRowBlocks(
                    row = row, cells = guideCells,
                    now = now, visStartMin = visStartMin, visEndMin = visEndMin,
                    rowH = rowH, pxMin = pxMin, compact = epgCompact, selectedStart = selectedStart,
                    onEventClick = onEventClick, onDvrClick = onDvrClick, onInProgressClick = onInProgressClick,
                    part = ROW_PART_SELECTED, viewportLeft = viewportLeft, hScrolling = hScrolling, kit = guideKit
                )
                if (showNow) ModernNowLine(now, dayStart, pxMin, rowH)
            }
        }
    } else if (classicCanvas && GUIDE_CLASSIC_ROW_LAYER && classicKit != null) Box(Modifier.height(rowH.dp)) {
        // the classic row as the modern one above: the canvas (and the now-line of a row without a
        // selection) in the cached layer, the selected GridBlock with the now-line above it
        Box(
            Modifier
                .graphicsLayer {
                    compositingStrategy =
                        if (GUIDE_ROW_LAYER_DIRECT_ON_HSCROLL && hScroll.isScrollInProgress) CompositingStrategy.Auto
                        else CompositingStrategy.Offscreen
                }
                .horizontalScroll(hScroll, enabled = true)
                .height(rowH.dp)
        ) {
            Box(Modifier.width((DAY_MIN * pxMin).dp).height(rowH.dp)) {
                ClassicTvRowBlocks(
                    row = row, cells = guideCells,
                    now = now, visStartMin = visStartMin, visEndMin = visEndMin,
                    rowH = rowH, pxMin = pxMin, compact = epgCompact, selectedStart = selectedStart,
                    onEventClick = onEventClick, onDvrClick = onDvrClick, onInProgressClick = onInProgressClick,
                    part = ROW_PART_CACHED, kit = classicKit
                )
                if (showNow && selectedStart == null) ModernNowLine(now, dayStart, pxMin, rowH, classic = true)
            }
        }
        if (selectedStart != null) Box(Modifier.matchParentSize().guideOverlayViewport(hScroll)) {
            Box(Modifier.width((DAY_MIN * pxMin).dp).height(rowH.dp)) {
                ClassicTvRowBlocks(
                    row = row, cells = guideCells,
                    now = now, visStartMin = visStartMin, visEndMin = visEndMin,
                    rowH = rowH, pxMin = pxMin, compact = epgCompact, selectedStart = selectedStart,
                    onEventClick = onEventClick, onDvrClick = onDvrClick, onInProgressClick = onInProgressClick,
                    part = ROW_PART_SELECTED, kit = classicKit
                )
                if (showNow) ModernNowLine(now, dayStart, pxMin, rowH, classic = true)
            }
        }
    } else
    // The programme area (scrolls horizontally). Keep the horizontal scroll node simple:
    // no nested layout work beyond the timeline width itself; the row content is already culled.
    Box(
        Modifier
            .horizontalScroll(hScroll, enabled = true)
            .height(rowH.dp)
    ) {
        Box(Modifier.width((DAY_MIN * pxMin).dp).height(rowH.dp)) {
            if (canvasRow) ModernTvRowBlocks(   // M839
                row = row, cells = guideCells,
                now = now, visStartMin = visStartMin, visEndMin = visEndMin,
                rowH = rowH, pxMin = pxMin, compact = epgCompact, selectedStart = selectedStart,
                onEventClick = onEventClick, onDvrClick = onDvrClick, onInProgressClick = onInProgressClick,
                viewportLeft = viewportLeft, hScrolling = hScrolling, kit = guideKit
            ) else if (classicCanvas && classicKit != null) ClassicTvRowBlocks(   // the canvas without the layer
                row = row, cells = guideCells,
                now = now, visStartMin = visStartMin, visEndMin = visEndMin,
                rowH = rowH, pxMin = pxMin, compact = epgCompact, selectedStart = selectedStart,
                onEventClick = onEventClick, onDvrClick = onDvrClick, onInProgressClick = onInProgressClick,
                kit = classicKit
            ) else {
            recBlocks.forEachIndexed { i, rb ->
                val vStart = recBounds.first[i]
                val vStop = recBounds.second[i]
                val startMin = (((vStart - dayStart) / 60).toInt()).coerceAtLeast(0)
                val endMin = (((vStop - dayStart) / 60).toInt()).coerceAtMost(DAY_MIN)
                if (endMin <= visStartMin || startMin >= visEndMin || startMin >= endMin) return@forEachIndexed
                androidx.compose.runtime.key(rb.start) {   // M750 (U4)
                val timeLabel = remember(rb.start, rb.stop, hmPattern, tzId) {   // M830
                    formatTimeHm(rb.start) + " - " + formatTimeHm(rb.stop)
                }
                if (rb.inProgress) {
                    if (modern) ModernGridBlock(
                        startMin = startMin,
                        endMin = endMin,
                        rowH = rowH, pxMin = pxMin, compact = epgCompact,
                        title = rb.title,
                        timeLabel = timeLabel,
                        kind = MgKind.REC,
                        progressFrac = guideNowFrac(now, dayStart + startMin * 60L, dayStart + endMin * 60L),
                        selected = selectedStart == rb.start,
                        onClick = { onInProgressClick(row, rb.entry) }
                    ) else GridBlock(
                        rowH = rowH, pxMin = pxMin, compact = epgCompact,
                        startMin = startMin,
                        endMin = endMin,
                        title = rb.title,
                        timeLabel = timeLabel,
                        bg = Color(0x2EEF5350),       // lighter = not recorded yet (past the line)
                        recorded = false,
                        progressMin = ((now - vStart) / 60).toInt(),
                        progressColor = Color(0x80EF5350),  // darker = already recorded (before the line)
                        prefix = "\u25CF ",
                        selected = selectedStart == rb.start,
                        onClick = { onInProgressClick(row, rb.entry) }
                    )
                } else {
                    if (modern) ModernGridBlock(
                        startMin = startMin,
                        endMin = endMin,
                        rowH = rowH, pxMin = pxMin, compact = epgCompact,
                        title = rb.title,
                        timeLabel = timeLabel,
                        kind = MgKind.RECORDED,
                        selected = selectedStart == rb.start,
                        onClick = { onDvrClick(row, rb.entry) }
                    ) else GridBlock(
                        rowH = rowH, pxMin = pxMin, compact = epgCompact,
                        startMin = startMin,
                        endMin = endMin,
                        title = rb.title,
                        timeLabel = timeLabel,
                        bg = if (isLightTheme()) Color(0xA643A047) else Color(0x5C43A047),  // green = recorded
                        recorded = true,
                        selected = selectedStart == rb.start,
                        onClick = { onDvrClick(row, rb.entry) }
                    )
                }
                }
            }
            // Programmes from the EPG including past ones (history); skip those that
            // are already shown by some merged recording block, so that there are not two blocks
            val displayEvents = remember(events, recBlocks) {
                events.filter { ev ->
                    recBlocks.none { it.start < ev.stop && it.stop > ev.start }
                }
            }
            displayEvents.forEach { ev ->
                val startMin = (((ev.start - dayStart) / 60).toInt()).coerceAtLeast(0)
                val endMin = (((ev.stop - dayStart) / 60).toInt()).coerceAtMost(DAY_MIN)
                if (endMin <= visStartMin || startMin >= visEndMin) return@forEach
                // M750 (performance audit U4): a stable identity per programme — when the visible window
                // shifts, the following blocks no longer land in another slot and redraw
                androidx.compose.runtime.key(ev.start) {
                val timeLabel = remember(ev.start, ev.stop, hmPattern, tzId) {   // M830
                    formatTimeHm(ev.start) + " - " + formatTimeHm(ev.stop)
                }
                val isNow = ev.start <= now && now < ev.stop
                val isPast = ev.stop <= now
                if (modern) ModernGridBlock(
                    startMin = startMin,
                    endMin = endMin,
                    rowH = rowH, pxMin = pxMin, compact = epgCompact,
                    title = ev.title.ifBlank { "—" },
                    timeLabel = timeLabel,
                    kind = when { isNow -> MgKind.NOW; isPast -> MgKind.PAST; else -> MgKind.FUTURE },
                    progressFrac = if (isNow) guideNowFrac(now, dayStart + startMin * 60L, dayStart + endMin * 60L)
                    else 0f,
                    selected = selectedStart == ev.start,
                    onClick = { onEventClick(row, ev) }
                ) else GridBlock(
                    rowH = rowH, pxMin = pxMin, compact = epgCompact,
                    startMin = startMin,
                    endMin = endMin,
                    title = ev.title.ifBlank { "—" },
                    timeLabel = timeLabel,
                    bg = when {
                        isNow -> if (isLightTheme())
                            MaterialTheme.colorScheme.primaryContainer
                        else
                            lerp(MaterialTheme.colorScheme.primaryContainer, Color.Black, 0.38f)
                        isPast -> if (isLightTheme()) Color(0x33000000) else Color(0x22FFFFFF)
                        else -> if (isLightTheme()) Color(0x0F000000) else Color(0x14FFFFFF)
                    },
                    recorded = false,
                    progressMin = if (isNow) ((now - ev.start) / 60).toInt() else 0,
                    progressColor = if (isNow) {
                        if (isLightTheme())
                            lerp(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary, 0.50f)
                        else
                            MaterialTheme.colorScheme.primaryContainer
                    } else null,
                    fg = if (isNow) MaterialTheme.colorScheme.onPrimaryContainer else null,
                    fgDim = if (isNow) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f) else null,
                    selected = selectedStart == ev.start,
                    onClick = { onEventClick(row, ev) }
                )
                }
            }
            }   // M839: the end of the composable-per-block path
            // The vertical live line of the current time (subtle, matching the colour);
            // modern mode: a more prominent teal line continuing from the bubble in the axis
            if (showNow) {
                val nowMin = ((now - dayStart) / 60).toInt()
                if (nowMin in 0..DAY_MIN) {
                    Box(
                        Modifier
                            .offset(x = (nowMin * pxMin).dp)
                            .width(if (modern) 2.5.dp else 1.5.dp)
                            .height(rowH.dp)
                            .background(
                                MaterialTheme.colorScheme.primary.copy(
                                    alpha = if (modern) 0.85f else 0.7f
                                )
                            )
                    )
                }
            }
        }
    }
}

// M840: which blocks of a row ModernTvRowBlocks emits. ALL = the canvas and the composed blocks in one
// parent (M839, the layer switched off); CACHED = what goes into the row's offscreen layer (the canvas
// and, with GUIDE_CANVAS_NARROW off, the narrow blocks); SELECTED = the selected block alone.
private const val ROW_PART_ALL = 0
private const val ROW_PART_CACHED = 1
private const val ROW_PART_SELECTED = 2

/**
 * M840: the part of a guide row that lies above its cached layer — the same viewport as the row's
 * horizontalScroll, without being a scroll container itself: the day-wide content is measured
 * unbounded and placed at -hScroll (read in the placement block: a scroll only moves it), and the
 * clip is the one a horizontal scroll container has — the viewport's left and right edge, with room
 * above and below for a shadow (the M377 bubble casts one beyond the row).
 */
private fun Modifier.guideOverlayViewport(hScroll: androidx.compose.foundation.ScrollState): Modifier =
    clip(GuideOverlayClip).layout { measurable, constraints ->
        val p = measurable.measure(
            constraints.copy(minWidth = 0, maxWidth = androidx.compose.ui.unit.Constraints.Infinity)
        )
        val w = p.width.coerceAtMost(constraints.maxWidth)
        val h = p.height.coerceAtMost(constraints.maxHeight)
        layout(w, h) {
            val x = hScroll.value.coerceIn(0, (p.width - w).coerceAtLeast(0))
            p.placeRelativeWithLayer(-x, 0)
        }
    }

private val GuideOverlayClip = object : androidx.compose.ui.graphics.Shape {
    override fun createOutline(
        size: androidx.compose.ui.geometry.Size,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        density: androidx.compose.ui.unit.Density
    ): androidx.compose.ui.graphics.Outline {
        val inflate = with(density) { 30.dp.roundToPx() }.toFloat()   // as the scroll containers' clip
        return androidx.compose.ui.graphics.Outline.Rectangle(
            androidx.compose.ui.geometry.Rect(0f, -inflate, size.width, size.height + inflate)
        )
    }
}

/**
 * M840: the now-line of a modern row, as EpgGridRow draws it (2.5 dp, the primary colour at 85 %);
 * [classic] = the classic row's line (1.5 dp, 70 %).
 */
@Composable
private fun ModernNowLine(now: Long, dayStart: Long, pxMin: Int, rowH: Int, classic: Boolean = false) {
    val nowMin = ((now - dayStart) / 60).toInt()
    if (nowMin !in 0..DAY_MIN) return
    Box(
        Modifier
            .offset(x = (nowMin * pxMin).dp)
            .width(if (classic) 1.5.dp else 2.5.dp)
            .height(rowH.dp)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = if (classic) 0.7f else 0.85f))
    )
}

/**
 * M839: the cells of a modern TV guide row, in drawing order: the merged recordings, then the
 * programmes no recording covers — the same blocks as in the composable path. Built once per row and
 * handed to both parts of the row (the cached layer and the selected block above it): the part with
 * the selected block is composed anew on every row step and used to filter the programmes and build
 * the whole day's cells a second time, inside the frame of the step.
 */
@Composable
private fun rememberGuideCells(
    events: List<EpgEvent>,
    recBlocks: List<RecBlock>,
    recBounds: Pair<LongArray, LongArray>,
    dayStart: Long,
    hmPattern: String,
    tzId: String
): List<GuideCell> {
    val displayEvents = remember(events, recBlocks) {
        events.filter { ev ->
            recBlocks.none { it.start < ev.stop && it.stop > ev.start }
        }
    }
    // The keys are compared by content: the recordings are merged again every minute, but an equal
    // list keeps these cells — and with them the canvas's text layouts. The time format and the zone
    // are keys because the cells carry the formatted labels.
    return remember(displayEvents, recBlocks, recBounds, dayStart, hmPattern, tzId) {
        val out = ArrayList<GuideCell>(recBlocks.size + displayEvents.size)
        recBlocks.forEachIndexed { i, rb ->
            val vStart = recBounds.first[i]
            val vStop = recBounds.second[i]
            val startMin = (((vStart - dayStart) / 60).toInt()).coerceAtLeast(0)
            val endMin = (((vStop - dayStart) / 60).toInt()).coerceAtMost(DAY_MIN)
            if (startMin < endMin) out.add(
                GuideCell(
                    rb.start, rb.stop, dayStart + startMin * 60L, dayStart + endMin * 60L, startMin, endMin, rb.title,
                    if (rb.inProgress) GUIDE_CELL_REC else GUIDE_CELL_RECORDED, rb.entry,
                    progFrom = vStart   // the classic progress of a recording counts from its drawn start
                )
            )
        }
        displayEvents.forEach { ev ->
            val startMin = (((ev.start - dayStart) / 60).toInt()).coerceAtLeast(0)
            val endMin = (((ev.stop - dayStart) / 60).toInt()).coerceAtMost(DAY_MIN)
            if (startMin < endMin) out.add(
                GuideCell(
                    ev.start, ev.stop, dayStart + startMin * 60L, dayStart + endMin * 60L, startMin, endMin,
                    ev.title.ifBlank { "—" },
                    GUIDE_CELL_PLAIN, ev
                )
            )
        }
        out
    }
}

/**
 * M839: the blocks of a modern TV guide row — every block is drawn by [ModernGridRowCanvas]; only the
 * selected one is a real [ModernGridBlock] on top of it (the frame, the M377 bubble), and the canvas
 * leaves that one out. [cells] come from [rememberGuideCells].
 */
@Composable
private fun ModernTvRowBlocks(
    row: ChannelRow,
    cells: List<GuideCell>,
    now: Long,
    visStartMin: Int,
    visEndMin: Int,
    rowH: Int,
    pxMin: Int,
    compact: Boolean,
    selectedStart: Long?,
    onEventClick: (ChannelRow, EpgEvent) -> Unit,
    onDvrClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    onInProgressClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    part: Int = ROW_PART_ALL,   // M840
    viewportLeft: (() -> Int)? = null,   // see ModernGridBlock and ModernGridRowCanvas
    hScrolling: (() -> Boolean)? = null,   // see ModernGridRowCanvas
    kit: GuideRowKit? = null   // what the guide's rows share (EpgGridRowCanvas.kt); null = this row's own
) {
    val rowKit = kit ?: rememberGuideRowKit()
    val currentRow by androidx.compose.runtime.rememberUpdatedState(row)
    val currentOnEvent by androidx.compose.runtime.rememberUpdatedState(onEventClick)
    val currentOnDvr by androidx.compose.runtime.rememberUpdatedState(onDvrClick)
    val currentOnInProgress by androidx.compose.runtime.rememberUpdatedState(onInProgressClick)
    val onCellClick: (GuideCell) -> Unit = remember {
        { c ->
            val p = c.payload
            when {
                p is EpgEvent -> currentOnEvent(currentRow, p)
                p is sk.tvhclient.shared.model.DvrEntry ->
                    if (c.rec == GUIDE_CELL_REC) currentOnInProgress(currentRow, p) else currentOnDvr(currentRow, p)
            }
        }
    }
    // The canvas gets the time as a function it calls while drawing: the 30 s tick recomposes this
    // function (cheap, everything above is remembered) but the canvas is skipped and only redrawn.
    val nowState = androidx.compose.runtime.rememberUpdatedState(now)
    val nowFn: () -> Long = remember { { nowState.value } }
    if (part != ROW_PART_SELECTED) ModernGridRowCanvas(
        cells = cells,
        visStartMin = visStartMin,
        visEndMin = visEndMin,
        pxMin = pxMin,
        rowH = rowH,
        compact = compact,
        clipBelowDp = GRID_BLOCK_CLIP_BELOW_DP,
        skipStart = selectedStart ?: Long.MIN_VALUE,
        now = nowFn,
        onCellClick = onCellClick,
        kit = rowKit,
        viewportLeft = viewportLeft,
        hScrolling = hScrolling,
        modifier = Modifier.width((DAY_MIN * pxMin).dp).height(rowH.dp)
    )
    // The composed blocks: the selected one, exactly as before; with GUIDE_CANVAS_NARROW off also
    // the narrow ones (the canvas then leaves those out as well).
    if (selectedStart == null && GUIDE_CANVAS_NARROW) return
    for (c in cells) {
        if (c.endMin <= visStartMin || c.startMin >= visEndMin) continue
        val selected = selectedStart == c.start
        if (!selected && (GUIDE_CANVAS_NARROW || (c.endMin - c.startMin) * pxMin >= GRID_BLOCK_CLIP_BELOW_DP)) continue
        // M840: the selected block belongs to the part above the cached layer, the others to the layer
        if (if (selected) part == ROW_PART_CACHED else part == ROW_PART_SELECTED) continue
        androidx.compose.runtime.key(c.start) {   // M750 (U4)
            val kind = when {
                c.rec == GUIDE_CELL_REC -> MgKind.REC
                c.rec == GUIDE_CELL_RECORDED -> MgKind.RECORDED
                c.start <= now && now < c.stop -> MgKind.NOW
                c.stop <= now -> MgKind.PAST
                else -> MgKind.FUTURE
            }
            ModernGridBlock(
                startMin = c.startMin,
                endMin = c.endMin,
                rowH = rowH, pxMin = pxMin, compact = compact,
                title = c.title,
                timeLabel = c.timeLabel(),
                kind = kind,
                progressFrac = if (kind == MgKind.NOW || kind == MgKind.REC) guideNowFrac(now, c.progStart, c.progStop)
                else 0f,
                selected = selected,
                viewportLeft = viewportLeft,
                hScrolling = hScrolling,
                measurer = rowKit.text.measurer,
                onClick = { onCellClick(c) }
            )
        }
    }
}

/**
 * The blocks of a classic TV guide row — every block is drawn by [ClassicGridRowCanvas]
 * (EpgGridClassicRow.kt); only the selected one is a real [GridBlock] on top of it (the frame, the
 * M377 bubble), with the very values the composable path below in EpgGridRow hands it. [part] as in
 * [ModernTvRowBlocks].
 */
@Composable
private fun ClassicTvRowBlocks(
    row: ChannelRow,
    cells: List<GuideCell>,
    now: Long,
    visStartMin: Int,
    visEndMin: Int,
    rowH: Int,
    pxMin: Int,
    compact: Boolean,
    selectedStart: Long?,
    onEventClick: (ChannelRow, EpgEvent) -> Unit,
    onDvrClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    onInProgressClick: (ChannelRow, sk.tvhclient.shared.model.DvrEntry) -> Unit,
    part: Int = ROW_PART_ALL,
    kit: ClassicGuideKit
) {
    val currentRow by androidx.compose.runtime.rememberUpdatedState(row)
    val currentOnEvent by androidx.compose.runtime.rememberUpdatedState(onEventClick)
    val currentOnDvr by androidx.compose.runtime.rememberUpdatedState(onDvrClick)
    val currentOnInProgress by androidx.compose.runtime.rememberUpdatedState(onInProgressClick)
    val onCellClick: (GuideCell) -> Unit = remember {
        { c ->
            val p = c.payload
            when {
                p is EpgEvent -> currentOnEvent(currentRow, p)
                p is sk.tvhclient.shared.model.DvrEntry ->
                    if (c.rec == GUIDE_CELL_REC) currentOnInProgress(currentRow, p) else currentOnDvr(currentRow, p)
            }
        }
    }
    // the time as a function the canvas calls while drawing: a tick redraws it, nothing is measured
    val nowState = androidx.compose.runtime.rememberUpdatedState(now)
    val nowFn: () -> Long = remember { { nowState.value } }
    if (part != ROW_PART_SELECTED) ClassicGridRowCanvas(
        cells = cells,
        visStartMin = visStartMin,
        visEndMin = visEndMin,
        pxMin = pxMin,
        rowH = rowH,
        compact = compact,
        clipBelowDp = GRID_BLOCK_CLIP_BELOW_DP,
        skipStart = selectedStart ?: Long.MIN_VALUE,
        now = nowFn,
        onCellClick = onCellClick,
        kit = kit,
        modifier = Modifier.width((DAY_MIN * pxMin).dp).height(rowH.dp)
    )
    if (selectedStart == null || part == ROW_PART_CACHED) return
    val colors = kit.colors
    for (c in cells) {
        if (c.start != selectedStart) continue
        if (c.endMin <= visStartMin || c.startMin >= visEndMin) continue
        androidx.compose.runtime.key(c.start) {
            val isNow = c.rec == GUIDE_CELL_PLAIN && c.start <= now && now < c.stop
            val isPast = c.rec == GUIDE_CELL_PLAIN && !isNow && c.stop <= now
            val live = c.rec == GUIDE_CELL_REC
            GridBlock(
                rowH = rowH, pxMin = pxMin, compact = compact,
                startMin = c.startMin,
                endMin = c.endMin,
                title = c.title,
                timeLabel = c.timeLabel(),
                bg = colors.bg(c.rec, isNow, isPast),
                recorded = c.rec == GUIDE_CELL_RECORDED,
                progressMin = classicProgressMin(c, now, isNow),
                progressColor = if (live) colors.progressRec else if (isNow) colors.progressNow else null,
                prefix = if (live) "\u25CF " else null,
                fg = if (isNow) colors.titleNow else null,
                fgDim = if (isNow) colors.timeNow else null,
                selected = true,
                measurer = kit.measurer,
                onClick = { onCellClick(c) }
            )
        }
    }
}

@Composable
private fun GridBlock(
    startMin: Int,
    endMin: Int,
    title: String,
    timeLabel: String,
    bg: Color,
    rowH: Int = ROW_H,
    pxMin: Int = PX_PER_MIN,
    compact: Boolean = false,
    recorded: Boolean,
    progressMin: Int = 0,
    progressColor: Color? = null,
    prefix: String? = null,
    fg: Color? = null,
    fgDim: Color? = null,
    selected: Boolean = false,
    // the guide's shared text measurer (ClassicGuideKit); null = the block measures with its own
    measurer: androidx.compose.ui.text.TextMeasurer? = null,
    onClick: () -> Unit
) {
    val titleColor = fg ?: MaterialTheme.colorScheme.onSurface
    val timeColor = fgDim ?: MaterialTheme.colorScheme.onSurfaceVariant
    val wMin = endMin - startMin
    if (wMin <= 0) return
    // M830: pointerInput(Unit) keeps the lambda it was started with. The block is keyed by the
    // programme's start, so after an EPG refresh replaced the programme at the same start a tap still
    // opened the OLD one (and Record sent the old eventId). The tap now always calls the current lambda.
    val currentOnClick by androidx.compose.runtime.rememberUpdatedState(onClick)
    val cellW = wMin * pxMin
    val fullTitle = (prefix ?: if (recorded) "\u25B6 " else "") + title
    // M377: focus-expansion — only measure the selected item. Measuring every card title
    // on every recomposition costs more than it helps on low-end TV hardware.
    val titleStyle = MaterialTheme.typography.bodySmall
    val needDp = if (!selected) 0f else measuredTextWidth(fullTitle, titleStyle, measurer)
    val expand = selected && needDp > (cellW - 16f)
    val bubbleW = if (expand) (needDp + 24f).coerceAtMost(320f).coerceAtLeast(cellW.toFloat()) else 0f
    val shiftDp = if (expand) {
        val over = (startMin * pxMin + bubbleW) - (DAY_MIN * pxMin)
        // requiredWidth centres the wider bubble on the block: at the start of the day (a programme
        // that began the day before) its left part would lie before the timeline and be cut off
        val left = startMin * pxMin + (cellW - bubbleW) / 2f
        if (over > 0f) -over else if (left < 0f) -left else 0f
    } else 0f
    // M837: every block was its own graphics layer with a rounded clip outline (about a hundred
    // on a TV screen), and the render thread paid for them on every frame of a scroll. The rounded
    // background is now drawn as a shape; the texts are laid out inside the block and cut themselves
    // (one line, ellipsis). Only a block too narrow for its padding and a glyph keeps the clip.
    val blockShape = RoundedCornerShape(4.dp)
    val narrow = cellW < GRID_BLOCK_CLIP_BELOW_DP
    val progressFill = if (progressMin > 0) progressColor ?: MaterialTheme.colorScheme.primary.copy(alpha = 0.9f) else null
    Box(
        Modifier
            .offset(x = (startMin * pxMin).dp)
            .width(cellW.dp)
            .height(rowH.dp)
            .zIndex(if (expand) 2f else 0f)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(2.dp)
                .then(if (narrow) Modifier.clip(blockShape).background(bg) else Modifier.background(bg, blockShape))
                // Progress from the left: for a live programme the lighter primary colour, for a recording the darker red
                // M837: it used to be a child box cut by the block's clip; now the block's own
                // rounded shape is painted up to the progress width (the same pixels: rounded on the
                // left, a straight edge on the right), between the background and the content
                .then(
                    if (progressFill != null) Modifier.drawBehind {
                        val w = (progressMin.coerceAtMost(wMin) * pxMin).dp.roundToPx().toFloat().coerceAtMost(size.width)
                        clipRect(right = w) {
                            drawOutline(blockShape.createOutline(size, layoutDirection, this), progressFill)
                        }
                    } else Modifier
                )
                .then(
                    if (selected && !expand) Modifier.border(2.5.dp, MaterialTheme.colorScheme.primary, blockShape)
                    else Modifier
                )
                .pointerInput(Unit) { detectTapGestures { currentOnClick() } }
        ) {
            Column(Modifier.padding(horizontal = if (compact) 5.dp else 6.dp, vertical = if (compact) 2.dp else 4.dp)) {
                // with the guide's shared measurer (the selected block of a classic canvas row) both
                // lines come from its cache: the canvas laid out the same texts for the same width
                if (measurer != null) {
                    GuideCachedLine(fullTitle, MaterialTheme.typography.bodySmall, titleColor, measurer)
                    GuideCachedLine(timeLabel, MaterialTheme.typography.labelSmall, timeColor, measurer)
                } else {
                Text(
                    fullTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    timeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = timeColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                }
            }
        }
        if (expand) {
            Box(
                Modifier
                    .offset(x = shiftDp.dp)
                    .requiredWidth(bubbleW.dp)
                    .height(rowH.dp)
                    .padding(2.dp)
                    .shadow(8.dp, RoundedCornerShape(6.dp))
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(2.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp))
                    .pointerInput(Unit) { detectTapGestures { currentOnClick() } }
            ) {
                Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    Text(
                        fullTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private fun playLive(context: android.content.Context, row: ChannelRow, ev: EpgEvent, radio: Boolean = false) {
    val intent = android.content.Intent(context, PlayerActivity::class.java).apply {
        putExtra(PlayerActivity.EXTRA_UUID, row.channel.uuid)
        putExtra(PlayerActivity.EXTRA_TITLE, row.channel.name)
        putExtra(PlayerActivity.EXTRA_PROG_START, ev.start)
        putExtra(PlayerActivity.EXTRA_PROG_STOP, ev.stop)
        putExtra(PlayerActivity.EXTRA_PROG_TITLE, ev.title)
        if (radio) putExtra(PlayerActivity.EXTRA_KIND, "radio")   // M587
    }
    LivePlaylist.setIndexForUuid(row.channel.uuid)
    context.startActivity(intent)
}

/** Live playback of a channel without a specific programme (for a recording in progress). */
private fun playLiveChannel(context: android.content.Context, row: ChannelRow, radio: Boolean = false) {
    val intent = android.content.Intent(context, PlayerActivity::class.java).apply {
        putExtra(PlayerActivity.EXTRA_UUID, row.channel.uuid)
        putExtra(PlayerActivity.EXTRA_TITLE, row.channel.name)
        if (radio) putExtra(PlayerActivity.EXTRA_KIND, "radio")   // M587
    }
    LivePlaylist.setIndexForUuid(row.channel.uuid)
    context.startActivity(intent)
}

/** Playback of a past programme from a DVR recording (including resume/position). */

/** The start of the day (local midnight) + a day offset, in seconds. */
private fun dayStartSec(offset: Int): Long {
    val c = java.util.Calendar.getInstance()
    c.add(java.util.Calendar.DAY_OF_YEAR, offset)
    c.set(java.util.Calendar.HOUR_OF_DAY, 0)
    c.set(java.util.Calendar.MINUTE, 0)
    c.set(java.util.Calendar.SECOND, 0)
    c.set(java.util.Calendar.MILLISECOND, 0)
    return c.timeInMillis / 1000
}

/**
 * The width of [text] on one line, in dp. [shared] is the guide's shared measurer (GuideRowKit, with a
 * large cache) when the caller has one: a measurer remembered here is a new one, with an empty cache,
 * for every block that becomes selected — every horizontal step measured its title (and a recording's
 * time and badge) again inside the frame of the step. The result is the same, only cached.
 */
@Composable
private fun measuredTextWidth(
    text: String,
    style: androidx.compose.ui.text.TextStyle,
    shared: androidx.compose.ui.text.TextMeasurer? = null
): Float {
    val measurer = if (shared != null) shared else androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    return with(density) {
        measurer.measure(
            androidx.compose.ui.text.AnnotatedString(text),
            style = style,
            maxLines = 1
        ).size.width.toDp().value
    }
}

@Composable
private fun stringResourceTvGuide(): String =
    androidx.compose.ui.res.stringResource(R.string.tv_guide)

/** The kind of card in the modern grid. */
private enum class MgKind { NOW, PAST, FUTURE, REC, RECORDED }

/** The recording badge of a modern card: "REC" with a dot while it records, the "recorded" label after. */
@Composable
private fun MgRecBadge(live: Boolean, light: Boolean) {
    val badgeBg = if (live) {
        if (light) Color(0xFFFDECEA) else Color(0xFF3A1D20)
    } else {
        if (light) Color(0xFFE6F3E7) else Color(0xFF1C3122)
    }
    val badgeFg = if (live) {
        if (light) Color(0xFFC62828) else Color(0xFFEF8A88)
    } else {
        if (light) Color(0xFF2E7D32) else Color(0xFFA5D6A7)
    }
    Row(
        Modifier.background(badgeBg, RoundedCornerShape(9.dp))   // M837: no clip
            .padding(horizontal = 6.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (live) {
            Box(
                Modifier.size(6.dp)
                    .background(Color(0xFFE53935), androidx.compose.foundation.shape.CircleShape)   // M837
            )
            Spacer(Modifier.width(4.dp))
            Text(
                "REC",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                color = badgeFg, maxLines = 1
            )
        } else {
            Text(
                "\u2713 " + stringResource(R.string.epg_recorded_badge),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                color = badgeFg, maxLines = 1
            )
        }
    }
}

/**
 * A programme card in modern grid mode: the time in small print ABOVE a bold title,
 * gaps between the cards, recordings have a coloured edge on the left + a badge instead of
 * a full-area fill, the progress is a thin bar at the bottom of the card.
 */
@Composable
private fun ModernGridBlock(
    startMin: Int,
    endMin: Int,
    rowH: Int,
    pxMin: Int = PX_PER_MIN,
    compact: Boolean = false,
    title: String,
    timeLabel: String,
    kind: MgKind,
    progressFrac: Float = 0f,
    selected: Boolean = false,
    // the left edge of the visible timeline in px of the day-wide row (the horizontal scroll position);
    // null = the bubble is not kept inside the view
    viewportLeft: (() -> Int)? = null,
    // whether that scroll is moving (the pinned labels keep their layout meanwhile); null = never
    hScrolling: (() -> Boolean)? = null,
    // the guide's shared text measurer (GuideRowKit); null = the block measures with its own
    measurer: androidx.compose.ui.text.TextMeasurer? = null,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val light = isLightTheme()
    val wMin = endMin - startMin
    if (wMin <= 0) return
    val currentOnClick by androidx.compose.runtime.rememberUpdatedState(onClick)   // M830: see GridBlock
    val cellW = wMin * pxMin
    // M377: focus-expansion of short cards — only measure when the current card is selected.
    val mTitleStyle = MaterialTheme.typography.bodyMedium
    val needDp = if (!selected) 0f else measuredTextWidth(
        title,
        mTitleStyle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
        measurer
    )
    // A recording carries the time and the badge on one line (time, 6 dp, badge with 6 dp padding on
    // each side, REC with a 6 dp dot and a 4 dp gap). That line is measured for every selected
    // recording: it decides the bubble's width (with a short title the line was wider than the bubble
    // and the time and the badge text were squeezed out) and — like the title — whether the block
    // expands at all. A short recording whose title fitted got no bubble, and its card had room only
    // for the tick of the badge: no time, no badge text, while its neighbours showed both.
    val isRecKind = kind == MgKind.REC || kind == MgKind.RECORDED
    val headDp = if (selected && isRecKind) {
        val small = MaterialTheme.typography.labelSmall
        val badgeText = if (kind == MgKind.REC) "REC" else "\u2713 " + stringResource(R.string.epg_recorded_badge)
        measuredTextWidth(timeLabel, small, measurer) + 6f + 12f + (if (kind == MgKind.REC) 10f else 0f) +
            measuredTextWidth(badgeText, small.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), measurer)
    } else 0f
    // the line's room in the card: the block without its 2 dp margins, the 10 dp start (the strip) and
    // the 6 dp end padding; 1 dp is kept for the rounding of the single widths to px
    val expand = selected && (needDp > (cellW - 18f) || (isRecKind && headDp + 1f > cellW - 20f))
    val bubbleW = if (expand) (maxOf(needDp, headDp) + 28f).coerceAtMost(340f).coerceAtLeast(cellW.toFloat()) else 0f
    val shiftDp = if (expand) {
        val over = (startMin * pxMin + bubbleW) - (DAY_MIN * pxMin)
        // requiredWidth centres the wider bubble on the block: at the start of the day (a programme
        // that began the day before) its left part would lie before the timeline and be cut off
        val left = startMin * pxMin + (cellW - bubbleW) / 2f
        if (over > 0f) -over else if (left < 0f) -left else 0f
    } else 0f
    val bg = when (kind) {
        MgKind.NOW -> lerp(
            if (light) cs.surfaceContainerLowest else cs.surfaceContainer,
            cs.primaryContainer, 0.6f
        )
        MgKind.PAST -> if (light) cs.surfaceContainer else cs.surfaceContainerLowest
        else -> if (light) cs.surfaceContainerLowest else cs.surfaceContainer
    }
    val stripColor = when (kind) {
        MgKind.REC -> Color(0xFFE53935)
        MgKind.RECORDED -> if (light) Color(0xFF43A047) else Color(0xFF66BB6A)
        else -> null
    }
    val titleColor = when {
        kind == MgKind.PAST -> cs.onSurfaceVariant
        kind == MgKind.NOW -> cs.onPrimaryContainer
        else -> cs.onSurface
    }
    val timeColor = when (kind) {
        MgKind.PAST -> cs.onSurfaceVariant.copy(alpha = 0.7f)
        MgKind.NOW -> cs.onPrimaryContainer.copy(alpha = 0.8f)
        else -> cs.onSurfaceVariant
    }
    Box(
        Modifier
            .offset(x = (startMin * pxMin).dp)
            .width(cellW.dp)
            .height(rowH.dp)
            .zIndex(if (expand) 2f else 0f)
            .padding(horizontal = 2.dp, vertical = 3.dp)
    ) {
        // M837: see GridBlock — the rounded background is drawn as a shape, without a clip layer;
        // only a card too narrow for its padding and a glyph keeps the clip
        val cardShape = RoundedCornerShape(12.dp)
        val narrow = cellW < GRID_BLOCK_CLIP_BELOW_DP
        // The labels of a card that begins left of the visible timeline start at the visible left
        // edge (with the card's padding) and get what is left of the card's width — the same rule as
        // for the blocks drawn on the row canvas (drawPinnedLabels in EpgGridRowCanvas.kt). The card,
        // its frame and the progress bar keep their place.
        // While the timeline stands, the scroll position is read while measuring. While it MOVES
        // (hScrolling), the labels keep the width they were last laid out for and are only moved to
        // the visible edge — the position is read in the placement block alone — and whatever then
        // reaches past the text column is cut at its end, as on the row canvas while scrolling. The
        // scroll position used to be read while measuring on every frame of a horizontal scroll: both
        // labels were measured again on each frame (for a block that begins left of the view, a new
        // text layout per label and frame). Now a scroll frame places them only; they are laid out
        // again once, when the scroll stops — then exactly as before.
        val pinFrozen = remember { intArrayOf(-1) }   // the inset the labels were last laid out for
        val pinLabel = if (viewportLeft != null && !narrow) Modifier
            .drawWithContent {
                if (hScrolling != null && hScrolling()) {
                    // only the sides are cut (as a horizontal scroll container cuts)
                    clipRect(0f, -size.height, size.width, size.height * 2f) { this@drawWithContent.drawContent() }
                } else drawContent()
            }
            .layout { measurable, constraints ->
                val cardLeft = (startMin * pxMin).dp.roundToPx() + 2.dp.roundToPx()
                val bounded = constraints.hasBoundedWidth
                val moving = bounded && hScrolling != null && hScrolling()
                val inset = when {
                    !bounded -> 0
                    moving && pinFrozen[0] >= 0 -> pinFrozen[0].coerceIn(0, constraints.maxWidth)
                    else -> (viewportLeft() - cardLeft).coerceIn(0, constraints.maxWidth).also { pinFrozen[0] = it }
                }
                val p = measurable.measure(
                    if (inset > 0) constraints.copy(minWidth = 0, maxWidth = constraints.maxWidth - inset) else constraints
                )
                layout(if (inset > 0 || moving) constraints.maxWidth else p.width, p.height) {
                    p.placeRelative(
                        if (moving) (viewportLeft() - cardLeft).coerceIn(0, constraints.maxWidth) else inset, 0
                    )
                }
            } else Modifier
        Box(
            Modifier
                .fillMaxSize()
                .then(if (narrow) Modifier.clip(cardShape).background(bg) else Modifier.background(bg, cardShape))
                // M837: the recording strip (4 dp on the left edge) used to be a child box cut by the
                // card's clip; now the card's own rounded shape is painted up to the strip width
                .then(
                    if (stripColor != null) Modifier.drawBehind {
                        clipRect(right = 4.dp.roundToPx().toFloat().coerceAtMost(size.width)) {
                            drawOutline(cardShape.createOutline(size, layoutDirection, this), stripColor)
                        }
                    } else Modifier
                )
                .then(
                    when {
                        selected && !expand -> Modifier.border(2.5.dp, cs.primary, cardShape)
                        selected -> Modifier
                        kind == MgKind.NOW -> Modifier.border(1.5.dp, cs.primary, cardShape)
                        else -> Modifier.border(1.dp, cs.outlineVariant, cardShape)
                    }
                )
                .pointerInput(Unit) { detectTapGestures { currentOnClick() } }
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(
                        start = if (stripColor != null) 10.dp else 8.dp,
                        end = 6.dp, top = if (compact) 3.dp else 5.dp, bottom = if (compact) 3.dp else 5.dp
                    )
            ) {
                // M837: a plain programme card (no recording badge) has only the time in this line — the
                // Row around a single Text (same width limit, same height) is left out, and so is the
                // weighted Spacer below when no progress bar follows it. Two layout nodes less per
                // card; a newly composed row has about a dozen cards.
                // With the guide's shared measurer the time and the title are laid out through its
                // cache (GuideCachedLine): the canvas laid out the same texts for the same width.
                if (kind != MgKind.REC && kind != MgKind.RECORDED) {
                    if (measurer != null) GuideCachedLine(
                        timeLabel, MaterialTheme.typography.labelSmall, timeColor, measurer, pinLabel
                    ) else Text(
                        timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = timeColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = pinLabel
                    )
                } else Row(pinLabel, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = timeColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (kind == MgKind.REC || kind == MgKind.RECORDED) {
                        Spacer(Modifier.width(6.dp))
                        MgRecBadge(live = kind == MgKind.REC, light = light)
                    }
                }
                if (measurer != null) GuideCachedLine(
                    title, mTitleStyle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
                    titleColor, measurer, pinLabel
                ) else Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = pinLabel
                )
                if ((kind == MgKind.NOW || kind == MgKind.REC) && progressFrac > 0f) {
                    Spacer(Modifier.weight(1f))
                    val fill = if (kind == MgKind.REC) Color(0xFFE53935) else cs.primary
                    val track = if (kind == MgKind.REC) fill.copy(alpha = 0.25f) else cs.outlineVariant
                    // progressFrac is a part of the whole block; the bar is inset by the block's and the
                    // card's padding, so the fill is converted to end at the row's now-line
                    val barStart = if (stripColor != null) 12f else 10f
                    val barW = cellW - barStart - 8f
                    val barFrac = if (barW > 0f) ((cellW * progressFrac - barStart) / barW).coerceIn(0f, 1f) else 0f
                    Box(
                        Modifier.fillMaxWidth().height(4.dp)
                            .background(track, RoundedCornerShape(2.dp))   // M837: no clip, the fill is rounded itself
                    ) {
                        // M837: the fill is drawn as a rounded shape, without a graphics layer of its own
                        Box(
                            Modifier.fillMaxWidth(barFrac).fillMaxHeight()
                                .background(fill, RoundedCornerShape(2.dp))
                        )
                    }
                }
            }
        }
        if (expand) {
            Box(
                Modifier
                    .offset(x = shiftDp.dp)
                    // requiredWidth centres the wider bubble on the block, so its left part (and with
                    // it the first characters of the time and the title) lay outside the view when the
                    // block stood at the left edge of the visible timeline. The bubble moves right
                    // until its left edge is in view. The scroll position is read while placing:
                    // a scroll moves the bubble without recomposing it.
                    .then(
                        if (viewportLeft != null && shiftDp >= 0f) Modifier.offset {
                            val padPx = 2.dp.roundToPx()
                            val cardLeft = (startMin * pxMin).dp.roundToPx() + padPx
                            val innerW = cellW.dp.roundToPx() - 2 * padPx
                            val left = cardLeft + (innerW - bubbleW.dp.roundToPx()) / 2 + shiftDp.dp.roundToPx()
                            // ... and when the block itself begins left of the view, the bubble
                            // follows the visible edge as long as 24 dp of the block are in view
                            val farthest = maxOf(cardLeft, cardLeft + innerW - 24.dp.roundToPx())
                            androidx.compose.ui.unit.IntOffset(
                                (viewportLeft() - left).coerceIn(0, (farthest - left).coerceAtLeast(0)), 0
                            )
                        } else Modifier
                    )
                    .requiredWidth(bubbleW.dp)
                    .fillMaxHeight()
                    .shadow(10.dp, RoundedCornerShape(12.dp))
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (light) cs.surfaceContainerLowest else cs.surfaceContainer)
                    .border(2.5.dp, cs.primary, RoundedCornerShape(12.dp))
                    .pointerInput(Unit) { detectTapGestures { currentOnClick() } }
            ) {
                Column(
                    Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 5.dp, bottom = 5.dp)
                ) {
                    if (kind != MgKind.REC && kind != MgKind.RECORDED) Text(
                        timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    ) else Row(verticalAlignment = Alignment.CenterVertically) {
                        // the bubble covers the card, so it carries the card's recording badge too
                        Text(
                            timeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(6.dp))
                        MgRecBadge(live = kind == MgKind.REC, light = light)
                    }
                    Text(
                        title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        color = cs.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
