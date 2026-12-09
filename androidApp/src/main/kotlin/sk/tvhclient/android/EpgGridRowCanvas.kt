package sk.tvhclient.android

// M839: the programme blocks of one TV guide row, drawn on a single canvas.
//
// WHY: on a slow Android TV box (4x Cortex-A35, Mali, 1080p UI at 59.94 Hz) the guide was measured
// on the release build, after the earlier optimisations (M830, M837): DOWN x20 = 268 frames (13.4 per
// key press), median frame 43.5 ms, 18 % janky. A typical frame costs the UI thread about 3 ms, but
// the tail is the newly composed row of every step — 10-14 programme blocks, each 5-7 layout nodes
// and two text layouts — and the render thread (sync + issue about 13 ms, then about 7 ms to
// completion), which has to walk all those nodes. Here the whole row is ONE layout node: the block
// geometry and the text layouts are computed once, when a programme enters the culling window, and
// the draw pass only replays them. The 30 s "now" tick and a selection change only redraw; scrolling
// only translates the row.
//
// The drawing mirrors ModernGridBlock (EpgGridScreen.kt) for a block that is NOT selected, with the
// same rounding as the layout system (every dp value is rounded to px on its own). The selected
// block stays a real ModernGridBlock composed on top of the canvas (frame, M377 bubble); the canvas
// leaves that block out. Whoever changes a visual in ModernGridBlock must change it here as well.

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import sk.tvhclient.shared.formatTimeHm

internal const val GUIDE_CELL_PLAIN = 0      // a programme: FUTURE / NOW / PAST is decided by the time
internal const val GUIDE_CELL_REC = 1        // a recording in progress
internal const val GUIDE_CELL_RECORDED = 2   // a finished recording

/**
 * M839: a block narrower than GRID_BLOCK_CLIP_BELOW_DP is clipped to its rounded shape. The composable
 * does it with a clip layer, the canvas with a clip path — the only visual that is not the very same
 * drawing primitive. Set to false to keep such blocks on the old composable path.
 */
internal const val GUIDE_CANVAS_NARROW = true

/**
 * M840: a modern TV guide row is rasterised once into offscreen layers (the timeline viewport and the
 * channel cell) and the list scroll only moves the textures — see EpgGridRow. Set to false to draw the
 * rows directly on every frame again (M839).
 */
internal const val GUIDE_ROW_LAYER = true

/**
 * M840: while the timeline scrolls HORIZONTALLY every frame changes the rows' content; a cached layer
 * would be rendered again on each of them (plus one render target switch per row), so the rows are
 * drawn directly for that time and become textures again when the scroll stops. Set to false to keep
 * the layers during a horizontal scroll as well.
 */
internal const val GUIDE_ROW_LAYER_DIRECT_ON_HSCROLL = true

/**
 * The labels (time, badge, title) of a block that begins left of the visible timeline are drawn from
 * the visible left edge on — see drawPinnedLabels. Set to false to leave them at the block's start.
 */
internal const val GUIDE_PIN_LABELS = true

/**
 * M839: one block of a guide row — a programme or a merged recording. [start]/[stop] are the times
 * shown in the label (and the identity of the cell, as in the D-pad model); [progStart]/[progStop]
 * are the bounds the progress is computed from — the span of the drawn block, i.e. [startMin]/[endMin],
 * the minutes of the day the block spans, as times. [payload] is what a tap opens (an EpgEvent or a DvrEntry).
 */
internal class GuideCell(
    val start: Long,
    val stop: Long,
    val progStart: Long,
    val progStop: Long,
    val startMin: Int,
    val endMin: Int,
    val title: String,
    val rec: Int,
    val payload: Any,
    // where a classic block's progress counts from (GridBlock): a recording from its drawn start, a
    // programme from its own start; the modern blocks use [progStart] / [progStop]
    val progFrom: Long = start
) {
    private var label: String? = null

    /** Formatted on first use only (the list holds the whole day, the window a part of it). */
    fun timeLabel(): String =
        label ?: (formatTimeHm(start) + " - " + formatTimeHm(stop)).also { label = it }
}

/**
 * Where the row's now-line crosses a block drawn over [from, to): the part of the block's width left
 * of the line, in whole minutes as the line itself is placed.
 */
internal fun guideNowFrac(now: Long, from: Long, to: Long): Float =
    (((now - from) / 60).toFloat() / ((to - from) / 60).coerceAtLeast(1)).coerceIn(0f, 1f)

/** M839: the dp values of ModernGridBlock, each rounded to px the way the layout system rounds it. */
internal class GuideMetrics(d: Density, val rowH: Int, val compact: Boolean, val pxMin: Int, val clipBelowDp: Int) {
    val rowHPx = with(d) { rowH.dp.roundToPx() }
    val padH = with(d) { 2.dp.roundToPx() }
    val padV = with(d) { 3.dp.roundToPx() }
    val radius = with(d) { 12.dp.toPx() }
    val strip = with(d) { 4.dp.roundToPx() }.toFloat()
    val startPlain = with(d) { 8.dp.roundToPx() }
    val startRec = with(d) { 10.dp.roundToPx() }
    val end = with(d) { 6.dp.roundToPx() }
    val padTB = with(d) { (if (compact) 3.dp else 5.dp).roundToPx() }
    val bar = with(d) { 4.dp.roundToPx() }
    val barRadius = with(d) { 2.dp.toPx() }
    val gap6 = with(d) { 6.dp.roundToPx() }
    val badgePadH = with(d) { 6.dp.roundToPx() }
    val badgePadV = with(d) { 1.dp.roundToPx() }
    val dot = with(d) { 6.dp.roundToPx() }
    val gap4 = with(d) { 4.dp.roundToPx() }
    val border1 = with(d) { 1.dp.toPx() }
    val border15 = with(d) { 1.5.dp.toPx() }
    val density = d
}

/** M839: the colours of ModernGridBlock, resolved once per theme. */
internal class GuideColors(cs: ColorScheme, light: Boolean) {
    val bgBase = if (light) cs.surfaceContainerLowest else cs.surfaceContainer
    val bgNow = lerp(bgBase, cs.primaryContainer, 0.6f)
    val bgPast = if (light) cs.surfaceContainer else cs.surfaceContainerLowest
    val titlePast = cs.onSurfaceVariant
    val titleNow = cs.onPrimaryContainer
    val titleElse = cs.onSurface
    val timePast = cs.onSurfaceVariant.copy(alpha = 0.7f)
    val timeNow = cs.onPrimaryContainer.copy(alpha = 0.8f)
    val timeElse = cs.onSurfaceVariant
    val primary = cs.primary
    val outline = cs.outlineVariant
    val recRed = Color(0xFFE53935)
    val recTrack = recRed.copy(alpha = 0.25f)
    val recordedStrip = if (light) Color(0xFF43A047) else Color(0xFF66BB6A)
    val recBadgeBg = if (light) Color(0xFFFDECEA) else Color(0xFF3A1D20)
    val recBadgeFg = if (light) Color(0xFFC62828) else Color(0xFFEF8A88)
    val recordedBadgeBg = if (light) Color(0xFFE6F3E7) else Color(0xFF1C3122)
    val recordedBadgeFg = if (light) Color(0xFF2E7D32) else Color(0xFFA5D6A7)
}

/** M839: the measured block — everything the draw pass needs, in px of the row's timeline. */
private class CellLayout(val cell: GuideCell) {
    // the card (the block without its outer 2 / 3 dp padding)
    var left = 0f
    var top = 0f
    var width = 0f
    var height = 0f
    var radius = 0f
    var narrow = false
    var clip: Path? = null
    // the text column
    var innerLeft = 0f
    var innerW = 0f
    var innerTop = 0f
    var lineW = 0       // the first line: the time, for a recording up to the end of its badge
    var contentW = 0    // the wider of the first line and the title
    var time: TextLayoutResult? = null
    var timeX = 0f
    var timeY = 0f
    var title: TextLayoutResult? = null
    var titleY = 0f
    var barTop = 0f
    var barH = 0f
    // the recording badge
    var badge: TextLayoutResult? = null
    var badgeX = 0f
    var badgeY = 0f
    var badgeW = 0f
    var badgeH = 0f
    var badgeTextX = 0f
    var badgeTextY = 0f
    var dotX = 0f
    var dotY = 0f
    var dotSize = 0f
    // a recording: the time at its natural width (one line, not constrained) — the pinned first line
    // puts the time first and needs it whole, while [time] above is what the badge-first rule of the
    // card left over for it (measureRecLine); null for a programme, whose [time] already is the whole time
    var timeFull: TextLayoutResult? = null
    // the pinned labels once the timeline stands (drawPinnedLabels): the time and the title laid out
    // again for the part of the block right of the visible left edge, and the inset they were made for
    var pinTime: TextLayoutResult? = null
    var pinTitle: TextLayoutResult? = null
    var pinInset = -1
}

/** M839: the text styles and the measurer of a row; the layouts are valid for exactly these. */
internal class GuideText(
    val measurer: TextMeasurer,
    val time: TextStyle,
    val title: TextStyle,
    val badge: TextStyle,
    val recordedBadge: String
) {
    /** The tick of the finished-recording badge alone — what a pinned badge shrinks to (drawPinnedLabels). */
    val check: TextLayoutResult by lazy { measureLine(this, "✓", badge, Int.MAX_VALUE, ellipsis = false) }
}

/**
 * How many text layouts the guide's shared measurer keeps (least recently used first out). A screen of
 * rows needs about 250 (8 rows x 10-17 blocks in the culling window x time and title); the rest is
 * for the rows around it and the ones just left.
 */
internal const val GUIDE_TEXT_CACHE = 1024

/**
 * What all rows of a guide share: the text measurer with its styles, the colours and the px metrics.
 *
 * WHY: every row used to have its own measurer without a cache and its own layouts, thrown away when
 * the row left the list. A row step brings one row in, and that row's 20-30 text layouts were made
 * inside the frame of the step — every time, also for a row shown a moment ago. With one measurer
 * that keeps its results, a text measured once (the same string, style and width) is a lookup: for a
 * row that comes back, and for a row whose texts were measured ahead in idle time ([prewarm]).
 * The per-row map of measured blocks stays as it was; it only gets its layouts from here.
 * Used on the main thread only.
 */
internal class GuideRowKit(val text: GuideText, val colors: GuideColors) : GuidePrewarm {
    private var metrics: GuideMetrics? = null

    /** The metrics for these values — one instance for all rows, as they all ask for the same. */
    fun metricsFor(d: Density, rowH: Int, compact: Boolean, pxMin: Int, clipBelowDp: Int): GuideMetrics {
        val m = metrics
        if (m != null && m.density.density == d.density && m.density.fontScale == d.fontScale &&
            m.rowH == rowH && m.compact == compact && m.pxMin == pxMin && m.clipBelowDp == clipBelowDp
        ) return m
        val fresh = GuideMetrics(d, rowH, compact, pxMin, clipBelowDp)
        metrics = fresh
        return fresh
    }

    /**
     * Measures the texts of a programme block the way a row will ask for them, so that the row finds
     * them in the measurer's cache. Nothing is kept here and nothing depends on it: a block that is
     * later built differently (a recording, another width) is simply measured then. Does nothing
     * until a row has been composed (the metrics come from the rows).
     */
    override fun prewarm(start: Long, stop: Long, startMin: Int, endMin: Int, title: String) {
        val m = metrics ?: return
        if (startMin >= endMin) return
        measureCell(GuideCell(start, stop, start, stop, startMin, endMin, title, GUIDE_CELL_PLAIN, title), m, text)
    }
}

/**
 * Measures the texts of a programme block into a guide's shared text cache the way its rows will ask
 * for them (GuidePrewarmEffect) — the modern rows (GuideRowKit) and the classic ones (ClassicGuideKit).
 */
internal fun interface GuidePrewarm {
    fun prewarm(start: Long, stop: Long, startMin: Int, endMin: Int, title: String)
}

/** The shared part of the guide rows, valid for the current theme, typography, density and language. */
@Composable
internal fun rememberGuideRowKit(): GuideRowKit {
    val cs = MaterialTheme.colorScheme
    val light = isLightTheme()
    val typography = MaterialTheme.typography
    val recordedBadge = stringResource(R.string.epg_recorded_badge)
    val measurer = rememberTextMeasurer(cacheSize = GUIDE_TEXT_CACHE)
    return remember(measurer, cs, light, typography, recordedBadge) {
        GuideRowKit(
            GuideText(
                measurer,
                time = typography.labelSmall,
                title = typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                badge = typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                recordedBadge = recordedBadge
            ),
            GuideColors(cs, light)
        )
    }
}

/** M839: the layouts of the cells that are inside the window now (cells that left it are dropped). */
private class GuideLayoutCache {
    var map = HashMap<GuideCell, CellLayout>()
}

/** Alignment.CenterVertically. */
private fun centred(space: Int, size: Int): Int = ((space - size) / 2f).roundToInt()

private fun measureLine(t: GuideText, text: String, style: TextStyle, maxWidth: Int, ellipsis: Boolean): TextLayoutResult =
    t.measurer.measure(
        text = text,
        style = style,
        overflow = if (ellipsis) TextOverflow.Ellipsis else TextOverflow.Clip,
        softWrap = true,
        maxLines = 1,
        constraints = Constraints(maxWidth = max(0, maxWidth))
    )

/** The geometry and the text layouts of one block — the layout pass of ModernGridBlock, done by hand. */
private fun measureCell(cell: GuideCell, m: GuideMetrics, t: GuideText): CellLayout {
    val l = CellLayout(cell)
    val cellWDp = (cell.endMin - cell.startMin) * m.pxMin
    val x0 = with(m.density) { (cell.startMin * m.pxMin).dp.roundToPx() }
    val w = with(m.density) { cellWDp.dp.roundToPx() }
    val cardW = max(0, w - 2 * m.padH)
    val cardH = max(0, m.rowHPx - 2 * m.padV)
    l.left = (x0 + m.padH).toFloat()
    l.top = m.padV.toFloat()
    l.width = cardW.toFloat()
    l.height = cardH.toFloat()
    l.radius = min(m.radius, min(cardW, cardH) / 2f)   // RoundedCornerShape never exceeds half a side
    l.narrow = cellWDp < m.clipBelowDp
    if (cardW <= 0 || cardH <= 0) return l
    if (l.narrow) l.clip = Path().apply {
        addRoundRect(RoundRect(l.left, l.top, l.left + l.width, l.top + l.height, CornerRadius(l.radius)))
    }
    val isRec = cell.rec != GUIDE_CELL_PLAIN
    val padStart = if (isRec) m.startRec else m.startPlain
    val innerW = max(0, cardW - padStart - m.end)
    val innerH = max(0, cardH - 2 * m.padTB)
    val innerLeft = x0 + m.padH + padStart
    val innerTop = m.padV + m.padTB
    l.innerLeft = innerLeft.toFloat()
    l.innerW = innerW.toFloat()
    l.innerTop = innerTop.toFloat()
    val lineH: Int
    if (!isRec) {
        val time = measureLine(t, cell.timeLabel(), t.time, innerW, ellipsis = true)
        l.time = time
        l.timeX = innerLeft.toFloat()
        l.timeY = innerTop.toFloat()
        l.lineW = time.size.width
        lineH = min(time.size.height, innerH)
    } else {
        lineH = measureRecLine(l, cell, m, t, innerLeft, innerTop, innerW, innerH)
    }
    val title = measureLine(t, cell.title, t.title, innerW, ellipsis = true)
    l.title = title
    l.titleY = (innerTop + lineH).toFloat()
    val titleH = min(title.size.height, innerH - lineH)
    // the progress bar sits at the bottom (a weighted spacer above it), in whatever height is left
    val barH = min(m.bar, max(0, innerH - lineH - titleH))
    l.barH = barH.toFloat()
    l.barTop = (innerTop + innerH - barH).toFloat()
    l.contentW = max(l.lineW, title.size.width)
    return l
}

/**
 * The first line of a recording: the time (takes what is left, ellipsised), a 6 dp gap and the badge,
 * centred vertically on each other. Returns the height of the line.
 */
private fun measureRecLine(
    l: CellLayout, cell: GuideCell, m: GuideMetrics, t: GuideText,
    innerLeft: Int, innerTop: Int, innerW: Int, innerH: Int
): Int {
    val gap = min(m.gap6, innerW)
    val badgeMax = innerW - gap
    val contentMax = max(0, badgeMax - 2 * m.badgePadH)
    val live = cell.rec == GUIDE_CELL_REC
    val dot = if (live) min(m.dot, contentMax) else 0
    val gap4 = if (live) min(m.gap4, contentMax - dot) else 0
    val badgeText = measureLine(
        t, if (live) "REC" else "✓ " + t.recordedBadge, t.badge, contentMax - dot - gap4, ellipsis = false
    )
    val contentW = dot + gap4 + badgeText.size.width
    val contentH = max(if (live) m.dot else 0, badgeText.size.height)
    val badgeW = min(contentW + 2 * m.badgePadH, badgeMax)
    val badgeH = contentH + 2 * m.badgePadV
    val time = measureLine(t, cell.timeLabel(), t.time, innerW - gap - badgeW, ellipsis = true)
    val lineH = min(max(time.size.height, badgeH), innerH)
    l.time = time
    // only for the pinned first line (drawPinnedLabels); the card itself draws [time] as before. The same
    // parameters as the selected block's own measuring of the time (measuredTextWidth in
    // EpgGridScreen.kt), so both find one entry in the shared measurer's cache.
    l.timeFull = measureLine(t, cell.timeLabel(), t.time, Int.MAX_VALUE, ellipsis = false)
    l.timeX = innerLeft.toFloat()
    l.timeY = (innerTop + centred(lineH, time.size.height)).toFloat()
    val badgeX = innerLeft + time.size.width + gap
    val badgeY = innerTop + centred(lineH, badgeH)
    l.badge = badgeText
    l.badgeX = badgeX.toFloat()
    l.badgeY = badgeY.toFloat()
    l.badgeW = badgeW.toFloat()
    l.badgeH = badgeH.toFloat()
    l.lineW = time.size.width + gap + badgeW
    l.dotSize = dot.toFloat()
    l.dotX = (badgeX + m.badgePadH).toFloat()
    l.dotY = (badgeY + m.badgePadV + centred(contentH, if (live) m.dot else 0)).toFloat()
    l.badgeTextX = (badgeX + m.badgePadH + dot + gap4).toFloat()
    l.badgeTextY = (badgeY + m.badgePadV + centred(contentH, badgeText.size.height)).toFloat()
    return lineH
}

/** Is the cell left to a composable (the selected one; a narrow one when the canvas does not draw those)? */
private fun composedElsewhere(l: CellLayout, skipStart: Long): Boolean =
    l.cell.start == skipStart || (l.narrow && !GUIDE_CANVAS_NARROW)

/** M839: the cell under a tap — the card itself, as the block's own pointer input had it. */
private fun hitCell(window: List<CellLayout>, pos: Offset, skipStart: Long): GuideCell? {
    for (i in window.indices.reversed()) {   // the last drawn is on top
        val l = window[i]
        if (composedElsewhere(l, skipStart) || l.width <= 0f || l.height <= 0f) continue
        if (pos.x >= l.left && pos.x < l.left + l.width && pos.y >= l.top && pos.y < l.top + l.height) return l.cell
    }
    return null
}

/**
 * M839: the timeline of one guide row. [cells] is the whole day in drawing order (recordings first)
 * and must keep its instance while nothing in the row changes — it is the key of the layout cache.
 * Only the cells inside [visStartMin, visEndMin) are measured and drawn. [skipStart] is the start of
 * the selected cell (composed by the caller on top), Long.MIN_VALUE when the row has no selection.
 * [now] is read in the draw pass only: a tick redraws, it neither recomposes nor measures.
 * [kit] is what the rows share (the measurer and its cache, the styles, the colours).
 * [viewportLeft] is the left edge of the visible timeline in px of this canvas (the horizontal scroll
 * position) and [hScrolling] tells whether that scroll is moving; both are read while drawing the
 * pinned labels only (drawPinnedLabels). Without [viewportLeft] no labels are pinned.
 */
@Composable
internal fun ModernGridRowCanvas(
    cells: List<GuideCell>,
    visStartMin: Int,
    visEndMin: Int,
    pxMin: Int,
    rowH: Int,
    compact: Boolean,
    clipBelowDp: Int,
    skipStart: Long,
    now: () -> Long,
    onCellClick: (GuideCell) -> Unit,
    kit: GuideRowKit,
    modifier: Modifier = Modifier,
    viewportLeft: (() -> Int)? = null,
    hScrolling: (() -> Boolean)? = null
) {
    val density = LocalDensity.current
    val colors = kit.colors
    val text = kit.text
    val metrics = remember(kit, density.density, density.fontScale, rowH, compact, pxMin, clipBelowDp) {
        kit.metricsFor(density, rowH, compact, pxMin, clipBelowDp)
    }
    // The cache lives as long as its layouts are valid: the same cells (their labels carry the time
    // format and zone), the same px geometry and font scale, the same styles.
    val cache = remember(cells, metrics, text) { GuideLayoutCache() }
    // A programme is measured when it first enters the window, not on a draw; the ones that left are
    // dropped. A shift of the window (every 30 minutes of scrolling) measures only the newcomers.
    val window = remember(cache, visStartMin, visEndMin) {
        val kept = HashMap<GuideCell, CellLayout>()
        val out = ArrayList<CellLayout>()
        for (c in cells) {
            if (c.endMin <= visStartMin || c.startMin >= visEndMin) continue
            val l = cache.map[c] ?: measureCell(c, metrics, text)
            kept[c] = l
            out.add(l)
        }
        cache.map = kept
        out
    }
    val currentWindow by rememberUpdatedState(window)
    val currentSkip by rememberUpdatedState(skipStart)
    val currentClick by rememberUpdatedState(onCellClick)
    Spacer(
        modifier
            .drawBehind {
                val t = now()   // the only state read: the tick invalidates the draw pass alone
                for (i in window.indices) {
                    val l = window[i]
                    if (!composedElsewhere(l, skipStart)) drawGuideCell(l, metrics, colors, t)
                }
            }
            // One tap handler for the row (a mouse / air remote / touch on a TV): the same card
            // bounds and the same click the block would have got. Nothing here is focusable.
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    hitCell(currentWindow, pos, currentSkip)?.let { currentClick(it) }
                }
            }
    )
    // The pinned labels: two layers of their own on top of the row's drawing (see drawPinnedLabels).
    // [pin] says which block crosses the visible left edge and how much of its first line fits; it is
    // derived from the scroll position, so a scroll frame only re-reads it (O(1), PinTracker) and the
    // layers are recorded again only when the value changes. The scroll itself moves the inner layer
    // (translationX, a property of the layer: nothing is recorded again on a scroll frame).
    // The tracker is built once per window and does not depend on the selection: the selected block
    // is left out when [pin] is derived (it reads the selection as a state), so a selection entering
    // or leaving the row (every vertical step: two rows) neither builds the tracker again nor records
    // the layers again unless the pinned block itself changes. A row with no block that could be
    // pinned in its window (no programmes, only narrow ones) composes no layers at all.
    if (GUIDE_PIN_LABELS && viewportLeft != null) {
        val tracker = remember(window, text) { PinTracker(window, text, metrics) }
        if (tracker.size > 0) {
            val pin = remember(tracker, viewportLeft) { derivedStateOf { tracker.state(viewportLeft(), currentSkip) } }
            Spacer(
                modifier
                    .graphicsLayer()
                    // the outer layer stands: the card's background over the block's own labels, and the
                    // clip at the end of the block's text column for the moving labels
                    .drawWithContent {
                        val s = pin.value
                        if (s < 0) return@drawWithContent
                        val l = window[s shr 2]
                        val t = now()
                        val cell = l.cell
                        val isNow = cell.rec == GUIDE_CELL_PLAIN && cell.start <= t && t < cell.stop
                        val isPast = cell.rec == GUIDE_CELL_PLAIN && !isNow && cell.stop <= t
                        val bg = when { isNow -> colors.bgNow; isPast -> colors.bgPast; else -> colors.bgBase }
                        // the text column above the progress bar: nothing but the labels is drawn there
                        drawRect(bg, Offset(l.innerLeft, l.innerTop), Size(l.innerW, max(0f, l.barTop - l.innerTop)))
                        clipRect(l.innerLeft, l.top, l.innerLeft + l.innerW, l.top + l.height) {
                            this@drawWithContent.drawContent()
                        }
                    }
                    // the inner layer moves with the visible left edge
                    .graphicsLayer {
                        val s = pin.value
                        translationX = if (s < 0) 0f else (viewportLeft() - window[s shr 2].left.toInt()).toFloat()
                    }
                    .drawBehind {
                        val s = pin.value
                        if (s >= 0) drawPinnedLabels(
                            window[s shr 2], s and 3, hScrolling != null && hScrolling(), viewportLeft,
                            colors, text, now()
                        )
                    }
            )
        }
    }
}

private const val PIN_FULL = 0    // the first line as it is: the time and the whole badge fit
private const val PIN_CHECK = 1   // the time and the badge shrunk to its tick (a finished recording)
private const val PIN_TIME = 2    // the time alone, the badge is left out
private const val PIN_CUT = 3     // not even the time fits: cut while scrolling, ellipsised when standing

/**
 * Which block of a row crosses the visible left edge [vp] — the value of [state]: -1 for none, else
 * the block's index in the window times 4 plus one of PIN_*. The blocks that can be pinned are
 * collected once per window (not narrow, measured) with the range of [vp] in which they cross the
 * edge and the widths their first line needs; the selected one (its start is the skip of [state])
 * is left out when it is looked up. A scroll frame checks the block found last (or the gap found
 * last) — O(1); the blocks are scanned again only when the edge leaves it or the selection changes.
 * Nothing is allocated per frame.
 */
private class PinTracker(window: List<CellLayout>, t: GuideText, m: GuideMetrics) {
    private val index: IntArray
    private val start: LongArray    // the cell's start: the selected one is left out (composedElsewhere)
    private val lo: IntArray        // the block crosses the edge for lo <= vp < hi
    private val hi: IntArray
    private val left: IntArray
    private val innerW: IntArray
    private val needFull: IntArray  // the width of the first line as it is
    private val needCheck: IntArray // ... with the badge shrunk to its tick
    private val needTime: IntArray  // ... of the time alone
    private var hint = -1
    private var gapLo = 0           // no block crosses the edge for gapLo <= vp < gapHi
    private var gapHi = 0
    private var lastSkip = Long.MIN_VALUE   // the selection the hint and the gap were found for

    /** How many blocks of the window can be pinned at all. */
    val size: Int get() = index.size

    init {
        var n = 0
        for (i in window.indices) if (pinnable(window[i])) n++
        index = IntArray(n)
        start = LongArray(n)
        lo = IntArray(n)
        hi = IntArray(n)
        left = IntArray(n)
        innerW = IntArray(n)
        needFull = IntArray(n)
        needCheck = IntArray(n)
        needTime = IntArray(n)
        var k = 0
        for (i in window.indices) {
            val l = window[i]
            if (!pinnable(l)) continue
            index[k] = i
            start[k] = l.cell.start
            left[k] = l.left.toInt()
            innerW[k] = l.innerW.toInt()
            // inset = vp - left > 0 and something of the text column right of it: innerW - inset > 0
            lo[k] = left[k] + 1
            hi[k] = left[k] + innerW[k]
            // the pinned first line puts the time at its natural width (a recording's [CellLayout.time]
            // may be shortened by the card's badge-first rule) and the badge right after it
            val cardTimeW = l.time?.size?.width ?: 0
            val timeW = (l.timeFull ?: l.time)?.size?.width ?: 0
            val shift = timeW - cardTimeW
            needTime[k] = timeW
            needFull[k] = if (l.badge != null) l.lineW + shift else timeW
            needCheck[k] = if (l.cell.rec == GUIDE_CELL_RECORDED && l.badge != null)
                (l.badgeX - l.innerLeft).toInt() + shift + t.check.size.width + 2 * m.badgePadH
            else Int.MAX_VALUE
            k++
        }
    }

    /** A block that can be pinned, the selection aside (composedElsewhere is checked in [state]). */
    private fun pinnable(l: CellLayout): Boolean = !l.narrow && l.title != null && l.innerW >= 1f

    /** [skip] is the start of the selected cell (Long.MIN_VALUE for none), left out as composedElsewhere. */
    fun state(vp: Int, skip: Long): Int {
        if (skip == lastSkip) {
            val h = hint
            if (h >= 0 && vp >= lo[h] && vp < hi[h]) return pack(h, vp)
            if (h < 0 && vp >= gapLo && vp < gapHi) return -1
        }
        lastSkip = skip
        var found = -1
        var below = Int.MIN_VALUE
        var above = Int.MAX_VALUE
        for (k in lo.indices) {
            if (start[k] == skip) continue
            when {
                vp >= lo[k] && vp < hi[k] -> found = k   // the last one is drawn on top
                hi[k] <= vp -> below = max(below, hi[k])
                else -> above = min(above, lo[k])
            }
        }
        hint = found
        if (found >= 0) return pack(found, vp)
        gapLo = below
        gapHi = above
        return -1
    }

    private fun pack(k: Int, vp: Int): Int {
        val avail = innerW[k] - (vp - left[k])
        val mode = when {
            avail >= needFull[k] -> PIN_FULL
            avail >= needCheck[k] -> PIN_CHECK
            avail >= needTime[k] -> PIN_TIME
            else -> PIN_CUT
        }
        return (index[k] shl 2) or mode
    }
}

/**
 * The labels of the block that crosses the left edge of the visible timeline, drawn from that edge on.
 *
 * WHY: a block's time and title stand at the block's start. Of a long programme that began before
 * the visible part of the timeline only the tail of both was seen (or nothing at all), although most
 * of the block was in view. The labels now start at the visible left edge, with the block's own
 * padding, and are laid out in what is left of the block's width. The card, its frame, the recording
 * strip and the progress stay where they are.
 *
 * HOW: the row's drawing is not touched (it does not depend on the scroll position and is not
 * recorded again while scrolling). An outer layer paints the card's background over the label area
 * of that one block and clips to the block's text column; an inner layer draws the labels at their
 * own place and is moved right by the inset (the visible edge minus the card's left edge) as a layer
 * property. While the timeline moves nothing is recorded again, except when the crossing block or
 * the PIN_* mode of its first line changes (a few times per block); the text that does not fit is
 * cut at the end of the text column. When the timeline stands, the title (and in PIN_CUT the time)
 * is laid out once for the remaining width with an ellipsis and kept with the block until the inset
 * changes; everything else stays exactly as it was drawn while scrolling — so the only change when a
 * scroll settles is the ellipsis. The first line keeps the TIME first: the badge shrinks to its tick
 * (a finished recording) and is left out before the time is cut. That time is the whole one
 * (CellLayout.timeFull), and the badge stands right after it: a short recording's card may have
 * shortened its own time for the badge ("08:00 - …"), and pinned that shortened time stood next to
 * the tick although the whole time fitted.
 *
 * WHY not the badge-first rule of measureRecLine (the badge keeps its width, the time is ellipsised
 * into the rest, as an unpinned narrow card has it): that needs the time laid out again for every
 * width, i.e. on every scroll frame, or a time that collapses to an ellipsis when the scroll stops.
 *
 * A block fully inside the view, a narrow block (clipped to its shape) and the selected block
 * (a composable above the row, pinned there) are left alone (PinTracker).
 */
private fun DrawScope.drawPinnedLabels(
    l: CellLayout, mode: Int, scrolling: Boolean, viewportLeft: () -> Int,
    c: GuideColors, t: GuideText, now: Long
) {
    val cell = l.cell
    val isNow = cell.rec == GUIDE_CELL_PLAIN && cell.start <= now && now < cell.stop
    val isPast = cell.rec == GUIDE_CELL_PLAIN && !isNow && cell.stop <= now
    // the time at its natural width (a recording; a programme's time is that already)
    val full = l.timeFull ?: l.time
    var time = full
    var title = l.title
    if (!scrolling) {
        // the scroll position is read only here: while scrolling this layer is not recorded again
        val inset = viewportLeft() - l.left.toInt()
        val avail = l.innerW.toInt() - inset
        if (inset > 0 && avail > 0) {
            if (l.pinInset != inset) {
                val ti = full
                val tt = l.title
                l.pinTime = if (ti != null && ti.size.width > avail)
                    measureLine(t, cell.timeLabel(), t.time, avail, ellipsis = true) else ti
                l.pinTitle = if (tt != null && tt.size.width > avail)
                    measureLine(t, cell.title, t.title, avail, ellipsis = true) else tt
                l.pinInset = inset
            }
            time = l.pinTime
            title = l.pinTitle
        }
    }
    time?.let {
        drawText(
            it,
            color = when { isPast -> c.timePast; isNow -> c.timeNow; else -> c.timeElse },
            topLeft = Offset(l.timeX, l.timeY)
        )
    }
    val badge = l.badge
    if (badge != null) {
        // the badge follows the whole time (6 dp after it), not the card's own badge-first place
        val dx = ((full?.size?.width ?: 0) - (l.time?.size?.width ?: 0)).toFloat()
        if (mode == PIN_FULL) drawGuideBadge(l, badge, c, cell.rec == GUIDE_CELL_REC, dx)
        else if (mode == PIN_CHECK) {
            val check = t.check
            val w = (l.badgeTextX - l.badgeX) * 2f + check.size.width
            if (w > 0f && l.badgeH > 0f) drawRoundRect(
                c.recordedBadgeBg, Offset(l.badgeX + dx, l.badgeY), Size(w, l.badgeH),
                CornerRadius(min(9.dp.toPx(), min(w, l.badgeH) / 2f))
            )
            drawText(check, color = c.recordedBadgeFg, topLeft = Offset(l.badgeTextX + dx, l.badgeTextY))
        }
    }
    title?.let {
        drawText(
            it,
            color = when { isPast -> c.titlePast; isNow -> c.titleNow; else -> c.titleElse },
            topLeft = Offset(l.innerLeft, l.titleY)
        )
    }
}

/** One block: background, recording strip, texts, badge, progress and — last, as a border is — the frame. */
private fun DrawScope.drawGuideCell(l: CellLayout, m: GuideMetrics, c: GuideColors, now: Long) {
    if (l.width <= 0f || l.height <= 0f) return
    val cell = l.cell
    val isNow = cell.rec == GUIDE_CELL_PLAIN && cell.start <= now && now < cell.stop
    val isPast = cell.rec == GUIDE_CELL_PLAIN && !isNow && cell.stop <= now
    val bg = when { isNow -> c.bgNow; isPast -> c.bgPast; else -> c.bgBase }
    val clip = l.clip
    if (clip != null) {
        // a narrow block: a plain fill and everything else, cut by the rounded shape
        clipPath(clip) {
            drawRect(bg, Offset(l.left, l.top), Size(l.width, l.height))
            drawGuideCellContent(l, m, c, now, isNow, isPast)
        }
    } else {
        drawRoundRect(bg, Offset(l.left, l.top), Size(l.width, l.height), CornerRadius(l.radius))
        drawGuideCellContent(l, m, c, now, isNow, isPast)
    }
}

private fun DrawScope.drawGuideCellContent(
    l: CellLayout, m: GuideMetrics, c: GuideColors, now: Long, isNow: Boolean, isPast: Boolean
) {
    val cell = l.cell
    val live = cell.rec == GUIDE_CELL_REC
    val recorded = cell.rec == GUIDE_CELL_RECORDED
    if (live || recorded) {
        // the 4 dp strip: the card's own rounded shape, painted up to the strip width
        clipRect(l.left, l.top, l.left + min(m.strip, l.width), l.top + l.height) {
            drawRoundRect(
                if (live) c.recRed else c.recordedStrip,
                Offset(l.left, l.top), Size(l.width, l.height), CornerRadius(l.radius)
            )
        }
    }
    drawGuideLabels(l, c, 0f, isNow, isPast)
    if (isNow || live) {
        val frac = guideNowFrac(now, cell.progStart, cell.progStop)
        if (frac > 0f) drawGuideProgress(l, m, frac, if (live) c.recRed else c.primary, if (live) c.recTrack else c.outline)
    }
    if (isNow) drawGuideBorder(l, m.border15, c.primary) else drawGuideBorder(l, m.border1, c.outline)
}

/** The labels of a block — the time, the recording badge and the title — moved right by [dx] px. */
private fun DrawScope.drawGuideLabels(l: CellLayout, c: GuideColors, dx: Float, isNow: Boolean, isPast: Boolean) {
    l.time?.let {
        drawText(
            it,
            color = when { isPast -> c.timePast; isNow -> c.timeNow; else -> c.timeElse },
            topLeft = Offset(l.timeX + dx, l.timeY)
        )
    }
    l.badge?.let { drawGuideBadge(l, it, c, l.cell.rec == GUIDE_CELL_REC, dx) }
    l.title?.let {
        drawText(
            it,
            color = when { isPast -> c.titlePast; isNow -> c.titleNow; else -> c.titleElse },
            topLeft = Offset(l.innerLeft + dx, l.titleY)
        )
    }
}

private fun DrawScope.drawGuideBadge(l: CellLayout, text: TextLayoutResult, c: GuideColors, live: Boolean, dx: Float) {
    if (l.badgeW > 0f && l.badgeH > 0f) {
        drawRoundRect(
            if (live) c.recBadgeBg else c.recordedBadgeBg,
            Offset(l.badgeX + dx, l.badgeY), Size(l.badgeW, l.badgeH),
            CornerRadius(min(9.dp.toPx(), min(l.badgeW, l.badgeH) / 2f))
        )
    }
    if (live && l.dotSize > 0f) {
        // a circle is a rounded rectangle with half-size corners (CircleShape)
        drawRoundRect(c.recRed, Offset(l.dotX + dx, l.dotY), Size(l.dotSize, l.dotSize), CornerRadius(l.dotSize / 2f))
    }
    drawText(text, color = if (live) c.recBadgeFg else c.recordedBadgeFg, topLeft = Offset(l.badgeTextX + dx, l.badgeTextY))
}

private fun DrawScope.drawGuideProgress(l: CellLayout, m: GuideMetrics, frac: Float, fill: Color, track: Color) {
    if (l.innerW <= 0f || l.barH <= 0f) return
    drawRoundRect(
        track, Offset(l.innerLeft, l.barTop), Size(l.innerW, l.barH),
        CornerRadius(min(m.barRadius, min(l.innerW, l.barH) / 2f))
    )
    // [frac] is a part of the whole block (the card and its outer padding); the bar is inset, so the
    // fill is converted to end at the row's now-line
    val fillW = (l.left - m.padH + (l.width + 2 * m.padH) * frac - l.innerLeft).roundToInt().toFloat()
        .coerceAtMost(l.innerW)
    if (fillW <= 0f) return
    drawRoundRect(
        fill, Offset(l.innerLeft, l.barTop), Size(fillW, l.barH),
        CornerRadius(min(m.barRadius, min(fillW, l.barH) / 2f))
    )
}

/** Modifier.border(width, colour, RoundedCornerShape) on the card: the same three cases, the same maths. */
private fun DrawScope.drawGuideBorder(l: CellLayout, widthPx: Float, color: Color) {
    val minDim = min(l.width, l.height)
    if (minDim <= 0f) return
    val stroke = min(ceil(widthPx), ceil(minDim / 2f))
    val half = stroke / 2f
    val topLeft = Offset(l.left, l.top)
    val size = Size(l.width, l.height)
    when {
        // the border is as thick as the card: a filled shape
        stroke * 2f > minDim -> drawRoundRect(color, topLeft, size, CornerRadius(l.radius))
        // a corner smaller than the stroke: the shape minus its inner rectangle
        l.radius < half -> clipRect(
            l.left + stroke, l.top + stroke, l.left + l.width - stroke, l.top + l.height - stroke,
            clipOp = ClipOp.Difference
        ) { drawRoundRect(color, topLeft, size, CornerRadius(l.radius)) }
        else -> drawRoundRect(
            color,
            Offset(l.left + half, l.top + half),
            Size(l.width - stroke, l.height - stroke),
            CornerRadius(max(0f, l.radius - half)),
            style = Stroke(stroke)
        )
    }
}
