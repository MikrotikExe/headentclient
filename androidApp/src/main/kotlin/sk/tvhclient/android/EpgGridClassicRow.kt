package sk.tvhclient.android

// The programme blocks of one CLASSIC TV guide row, drawn on a single canvas — the classic counterpart
// of ModernGridRowCanvas (EpgGridRowCanvas.kt).
//
// WHY: the classic guide on a TV still composed one GridBlock per programme (EpgGridScreen.kt): about
// a dozen per row that enters the list, each five layout nodes and two text layouts of its own, with
// no cache shared between rows. Measured on a slow TV box (DOWN x20): 46-60 % janky frames, p90 65-150
// ms, against 30-38 % / 53-57 ms of the modern guide that draws its rows on a canvas (M839) and keeps
// them as offscreen layers while the list scrolls (M840). Here a classic row is ONE layout node: the
// geometry and the text layouts of a block are made once, when it enters the culling window, through
// the guide's shared text measurer (a row that comes back, or one measured ahead in idle time, finds
// them there); a 30 s tick and a selection change only redraw.
//
// The drawing mirrors GridBlock (EpgGridScreen.kt) for a block that is NOT selected, with the same
// rounding as the layout system (every dp value is rounded to px on its own):
//  - the block: x = startMin * pxMin dp, width = (endMin - startMin) * pxMin dp, the row's height;
//  - the card: the block inset by 2 dp on every side, a 4 dp rounded background in the state colour
//    (a narrow block, below GRID_BLOCK_CLIP_BELOW_DP, is a plain fill clipped to the rounded shape);
//  - the progress: the card's own rounded shape painted from the card's left edge up to
//    min(progress, width) minutes x pxMin dp, between the background and the texts;
//  - the texts: a column inset by 6 / 4 dp (compact 5 / 2 dp) — the TITLE (bodySmall, "● " before a
//    recording in progress, "▶ " before a finished one) above the TIME (labelSmall), one line each,
//    ellipsised, each cut to the height the column leaves it;
//  - no frame: GridBlock has a border only when selected, and the selected block is not drawn here.
// The selected block stays a real GridBlock composed on top (the 2.5 dp frame, the M377 bubble), the
// canvas leaves it out. Whoever changes a visual in GridBlock must change it here as well.

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min

/**
 * The classic TV guide draws its rows on one canvas each (ClassicGridRowCanvas). Set to false to
 * compose one GridBlock per programme again, as before.
 */
internal const val GUIDE_CLASSIC_CANVAS = true

/**
 * A classic canvas row is kept as offscreen layers while the list scrolls (the timeline viewport and
 * the channel cell), as the modern rows are since M840 — see EpgGridRow. The classic blocks are
 * translucent, so a layer composites them in two steps instead of one: the result can differ by one
 * level of a colour channel from drawing them directly. Set to false to draw the rows directly.
 */
internal const val GUIDE_CLASSIC_ROW_LAYER = true

/** The colours of GridBlock as EpgGridRow hands them over, resolved once per theme. */
internal class ClassicGuideColors(cs: ColorScheme, light: Boolean) {
    val bgNow = if (light) cs.primaryContainer else lerp(cs.primaryContainer, Color.Black, 0.38f)
    val bgPast = if (light) Color(0x33000000) else Color(0x22FFFFFF)
    val bgFuture = if (light) Color(0x0F000000) else Color(0x14FFFFFF)
    val progressNow = if (light) lerp(cs.primaryContainer, cs.primary, 0.50f) else cs.primaryContainer
    val bgRec = Color(0x2EEF5350)          // lighter = not recorded yet (past the line)
    val progressRec = Color(0x80EF5350)    // darker = already recorded (before the line)
    val bgRecorded = if (light) Color(0xA643A047) else Color(0x5C43A047)
    val titleNow = cs.onPrimaryContainer
    val timeNow = cs.onPrimaryContainer.copy(alpha = 0.75f)
    val title = cs.onSurface
    val time = cs.onSurfaceVariant

    /** The background of a block that is not a recording ([isNow] / [isPast] by the time), or of a recording. */
    fun bg(rec: Int, isNow: Boolean, isPast: Boolean): Color = when {
        rec == GUIDE_CELL_REC -> bgRec
        rec == GUIDE_CELL_RECORDED -> bgRecorded
        isNow -> bgNow
        isPast -> bgPast
        else -> bgFuture
    }
}

/** The dp values of GridBlock, each rounded to px the way the layout system rounds it. */
internal class ClassicMetrics(d: Density, val rowH: Int, val compact: Boolean, val pxMin: Int, val clipBelowDp: Int) {
    val rowHPx = with(d) { rowH.dp.roundToPx() }
    val pad = with(d) { 2.dp.roundToPx() }
    val radius = with(d) { 4.dp.toPx() }
    val textPadH = with(d) { (if (compact) 5.dp else 6.dp).roundToPx() }
    val textPadV = with(d) { (if (compact) 2.dp else 4.dp).roundToPx() }
    val density = d
}

/** The title of a classic block as GridBlock shows it: a recording carries its mark before it. */
internal fun classicTitle(cell: GuideCell): String = when (cell.rec) {
    GUIDE_CELL_REC -> "● " + cell.title
    GUIDE_CELL_RECORDED -> "▶ " + cell.title
    else -> cell.title
}

/**
 * The minutes of progress GridBlock fills from the block's left edge: a recording in progress from its
 * drawn start, a running programme from its own start (also when it began the day before); else 0.
 */
internal fun classicProgressMin(cell: GuideCell, now: Long, isNow: Boolean): Int = when {
    cell.rec == GUIDE_CELL_REC -> ((now - cell.progFrom) / 60).toInt()
    cell.rec == GUIDE_CELL_PLAIN && isNow -> ((now - cell.progFrom) / 60).toInt()
    else -> 0
}

/**
 * What the rows of a classic TV guide share: the text measurer with its cache (GUIDE_TEXT_CACHE), the
 * two text styles, the colours and the px metrics. Used on the main thread only.
 */
internal class ClassicGuideKit(
    val measurer: TextMeasurer,
    val title: TextStyle,
    val time: TextStyle,
    val colors: ClassicGuideColors
) : GuidePrewarm {
    private var metrics: ClassicMetrics? = null

    fun metricsFor(d: Density, rowH: Int, compact: Boolean, pxMin: Int, clipBelowDp: Int): ClassicMetrics {
        val m = metrics
        if (m != null && m.density.density == d.density && m.density.fontScale == d.fontScale &&
            m.rowH == rowH && m.compact == compact && m.pxMin == pxMin && m.clipBelowDp == clipBelowDp
        ) return m
        val fresh = ClassicMetrics(d, rowH, compact, pxMin, clipBelowDp)
        metrics = fresh
        return fresh
    }

    /** As GuideRowKit.prewarm: the texts of a programme block, measured into the shared cache. */
    override fun prewarm(start: Long, stop: Long, startMin: Int, endMin: Int, title: String) {
        val m = metrics ?: return
        if (startMin >= endMin) return
        measureClassicCell(GuideCell(start, stop, start, stop, startMin, endMin, title, GUIDE_CELL_PLAIN, title), m, this)
    }
}

/** The shared part of the classic guide rows, valid for the current theme, typography and density. */
@Composable
internal fun rememberClassicGuideKit(): ClassicGuideKit {
    val cs = MaterialTheme.colorScheme
    val light = isLightTheme()
    val typography = MaterialTheme.typography
    val measurer = rememberTextMeasurer(cacheSize = GUIDE_TEXT_CACHE)
    return remember(measurer, cs, light, typography) {
        ClassicGuideKit(measurer, typography.bodySmall, typography.labelSmall, ClassicGuideColors(cs, light))
    }
}

/** The measured classic block, in px of the row's timeline. */
private class ClassicCellLayout(val cell: GuideCell) {
    var left = 0f      // the card (the block without its 2 dp padding)
    var top = 0f
    var width = 0f
    var height = 0f
    var radius = 0f
    var wMin = 0       // the block's width in minutes (the progress is capped to it)
    var pxMin = 0
    var clip: Path? = null
    var textX = 0f
    var title: TextLayoutResult? = null
    var titleY = 0f
    var titleH = 0     // the height the column gave the title (its node height)
    var time: TextLayoutResult? = null
    var timeY = 0f
    var timeH = 0
}

private class ClassicLayoutCache {
    var map = HashMap<GuideCell, ClassicCellLayout>()
}

private fun measureClassicLine(k: ClassicGuideKit, text: String, style: TextStyle, maxWidth: Int): TextLayoutResult =
    k.measurer.measure(
        text = text,
        style = style,
        overflow = TextOverflow.Ellipsis,
        softWrap = true,
        maxLines = 1,
        constraints = Constraints(maxWidth = max(0, maxWidth))
    )

/** The layout pass of GridBlock (not selected), done by hand. */
private fun measureClassicCell(cell: GuideCell, m: ClassicMetrics, k: ClassicGuideKit): ClassicCellLayout {
    val l = ClassicCellLayout(cell)
    val wMin = cell.endMin - cell.startMin
    val cellWDp = wMin * m.pxMin
    val x0 = with(m.density) { (cell.startMin * m.pxMin).dp.roundToPx() }
    val w = with(m.density) { cellWDp.dp.roundToPx() }
    val cardW = max(0, w - 2 * m.pad)
    val cardH = max(0, m.rowHPx - 2 * m.pad)
    l.wMin = wMin
    l.pxMin = m.pxMin
    l.left = (x0 + m.pad).toFloat()
    l.top = m.pad.toFloat()
    l.width = cardW.toFloat()
    l.height = cardH.toFloat()
    l.radius = min(m.radius, min(cardW, cardH) / 2f)   // RoundedCornerShape never exceeds half a side
    if (cardW <= 0 || cardH <= 0) return l
    if (cellWDp < m.clipBelowDp) l.clip = Path().apply {
        addRoundRect(RoundRect(l.left, l.top, l.left + l.width, l.top + l.height, CornerRadius(l.radius)))
    }
    // the Column(padding) inside the card: loose constraints, the title first, the time below it
    val innerW = max(0, cardW - 2 * m.textPadH)
    val innerH = max(0, cardH - 2 * m.textPadV)
    val textX = x0 + m.pad + m.textPadH
    val textY = m.pad + m.textPadV
    l.textX = textX.toFloat()
    val title = measureClassicLine(k, classicTitle(cell), k.title, innerW)
    l.title = title
    l.titleY = textY.toFloat()
    l.titleH = min(title.size.height, innerH)
    val time = measureClassicLine(k, cell.timeLabel(), k.time, innerW)
    l.time = time
    l.timeY = (textY + l.titleH).toFloat()
    l.timeH = min(time.size.height, max(0, innerH - l.titleH))
    return l
}

private fun classicHit(window: List<ClassicCellLayout>, pos: Offset, skipStart: Long): GuideCell? {
    for (i in window.indices.reversed()) {   // the last drawn is on top
        val l = window[i]
        if (l.cell.start == skipStart || l.width <= 0f || l.height <= 0f) continue
        if (pos.x >= l.left && pos.x < l.left + l.width && pos.y >= l.top && pos.y < l.top + l.height) return l.cell
    }
    return null
}

/**
 * The timeline of one classic guide row — the same contract as ModernGridRowCanvas: [cells] is the
 * whole day in drawing order (recordings first) and keeps its instance while nothing in the row
 * changes; only the cells inside [visStartMin, visEndMin) are measured and drawn; [skipStart] is the
 * start of the selected cell (composed by the caller on top), Long.MIN_VALUE for none; [now] is read
 * in the draw pass only.
 */
@Composable
internal fun ClassicGridRowCanvas(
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
    kit: ClassicGuideKit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val metrics = remember(kit, density.density, density.fontScale, rowH, compact, pxMin, clipBelowDp) {
        kit.metricsFor(density, rowH, compact, pxMin, clipBelowDp)
    }
    val cache = remember(cells, metrics, kit) { ClassicLayoutCache() }
    val window = remember(cache, visStartMin, visEndMin) {
        val kept = HashMap<GuideCell, ClassicCellLayout>()
        val out = ArrayList<ClassicCellLayout>()
        for (c in cells) {
            if (c.endMin <= visStartMin || c.startMin >= visEndMin) continue
            val l = cache.map[c] ?: measureClassicCell(c, metrics, kit)
            kept[c] = l
            out.add(l)
        }
        cache.map = kept
        out
    }
    val colors = kit.colors
    val currentWindow by rememberUpdatedState(window)
    val currentSkip by rememberUpdatedState(skipStart)
    val currentClick by rememberUpdatedState(onCellClick)
    Spacer(
        modifier
            .drawBehind {
                val t = now()   // the only state read: the tick invalidates the draw pass alone
                for (i in window.indices) {
                    val l = window[i]
                    if (l.cell.start != skipStart) drawClassicCell(l, colors, t)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    classicHit(currentWindow, pos, currentSkip)?.let { currentClick(it) }
                }
            }
    )
}

/** One block: the background, the progress, the title and the time. */
private fun DrawScope.drawClassicCell(l: ClassicCellLayout, c: ClassicGuideColors, now: Long) {
    if (l.width <= 0f || l.height <= 0f) return
    val cell = l.cell
    val isNow = cell.rec == GUIDE_CELL_PLAIN && cell.start <= now && now < cell.stop
    val isPast = cell.rec == GUIDE_CELL_PLAIN && !isNow && cell.stop <= now
    val bg = c.bg(cell.rec, isNow, isPast)
    val clip = l.clip
    if (clip != null) {
        // a narrow block: Modifier.clip(shape).background(bg) — a plain fill, everything cut by the shape
        clipPath(clip) {
            drawRect(bg, Offset(l.left, l.top), Size(l.width, l.height))
            drawClassicContent(l, c, now, isNow)
        }
    } else {
        drawRoundRect(bg, Offset(l.left, l.top), Size(l.width, l.height), CornerRadius(l.radius))
        drawClassicContent(l, c, now, isNow)
    }
}

private fun DrawScope.drawClassicContent(l: ClassicCellLayout, c: ClassicGuideColors, now: Long, isNow: Boolean) {
    val cell = l.cell
    val progressMin = classicProgressMin(cell, now, isNow)
    if (progressMin > 0) {
        val fill = if (cell.rec == GUIDE_CELL_REC) c.progressRec else c.progressNow
        // GridBlock: (min(progress, width) x pxMin).dp.roundToPx(), at most the card's width, from the
        // card's left edge; the card's rounded shape cut at that width
        val fillW = (min(progressMin, l.wMin) * l.pxMin).dp.roundToPx().toFloat().coerceAtMost(l.width)
        if (fillW > 0f) clipRect(l.left, l.top, l.left + fillW, l.top + l.height) {
            drawRoundRect(fill, Offset(l.left, l.top), Size(l.width, l.height), CornerRadius(l.radius))
        }
    }
    val titleColor = if (isNow) c.titleNow else c.title
    val timeColor = if (isNow) c.timeNow else c.time
    l.title?.let { drawClassicText(it, l.textX, l.titleY, l.titleH, titleColor) }
    l.time?.let { drawClassicText(it, l.textX, l.timeY, l.timeH, timeColor) }
}

/**
 * A Text of one line at its node's place: a text taller than the height the column left it is cut
 * to that height, as Text cuts a text that overflows its node (drawText itself cuts a text that
 * overflows its own width).
 */
private fun DrawScope.drawClassicText(t: TextLayoutResult, x: Float, y: Float, nodeH: Int, color: Color) {
    if (nodeH < t.size.height) {
        clipRect(x, y, x + t.size.width, y + nodeH) { drawText(t, color = color, topLeft = Offset(x, y)) }
    } else {
        drawText(t, color = color, topLeft = Offset(x, y))
    }
}
