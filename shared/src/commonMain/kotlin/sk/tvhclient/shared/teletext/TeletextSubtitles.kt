package sk.tvhclient.shared.teletext

/**
 * M808 — teletext subtitles (page 888 and the like) as a subtitle source.
 *
 * A subtitle page is an ordinary teletext page whose header carries the subtitle bit (C6); its
 * text sits in "boxes" (Start Box 0x0B … End Box 0x0A) and everything outside a box is meant to
 * stay transparent over the picture. [extract] turns such a page ([TeletextDecoder.onSubtitlePage])
 * into the lines to draw — only the rows with boxed text, with their colours; an erased page gives
 * an empty [Cue] (= clear the screen). Pure logic, rendering is up to the platform.
 */
object TeletextSubtitles {

    /** A run of text in one colour ([fg] 0..7 as in [TeletextCell]: black, red, green, yellow, blue, magenta, cyan, white). */
    class Segment(val text: String, val fg: Int)

    /** One subtitle line: its teletext [row] (1..23) and whether it was sent in double height. */
    class Line(val row: Int, val doubleHeight: Boolean, val segments: List<Segment>) {
        val text: String get() = segments.joinToString("") { it.text }
    }

    /** The content of a subtitle page at one moment; no lines = nothing is shown. */
    class Cue(val page: Int, val lines: List<Line>) {
        val isEmpty: Boolean get() = lines.isEmpty()
        val text: String get() = lines.joinToString("\n") { it.text }
    }

    /** The page used for subtitles in most countries (SK/CZ/DE/AT/PL/UK…); others use 777, 150, 333… */
    const val DEFAULT_PAGE = 0x888

    /** "No usable time" for [targetMs] — the cue is not shown. */
    const val NO_TIME = Long.MIN_VALUE

    /** A teletext pts further than this from the audio/video next to it is not trusted (90 kHz ticks, 5 s). */
    const val MAX_PTS_SKEW = 5L * 90_000L

    /** A page number a viewer can dial (100..899, decimal digits only) — data pages with the C6 bit are not offered. */
    fun isSubtitlePageNumber(number: Int): Boolean =
        number in 0x100..0x899 && ((number shr 4) and 0xF) <= 9 && (number and 0xF) <= 9

    /** The page number as the viewer knows it ("888"). */
    fun pageLabel(number: Int): String = number.toString(16)

    /** The order the subtitle pages are offered in: [DEFAULT_PAGE] first, the rest ascending. */
    fun sortPages(pages: Collection<Int>): List<Int> =
        pages.distinct().sortedWith(compareBy<Int> { if (it == DEFAULT_PAGE) 0 else 1 }.thenBy { it })

    /**
     * When to show a cue, in ms on the player's timeline: [pts] of the teletext packet relative to
     * [originPts] (the pts the player's time 0 corresponds to). A missing teletext pts, or one far
     * from [refPts] (the pts of the audio/video arriving right now — some broadcasters stamp
     * teletext with an unrelated clock), is replaced by [refPts]. [NO_TIME] when nothing is known.
     */
    fun targetMs(pts: Long?, refPts: Long?, originPts: Long?): Long {
        if (originPts == null) return NO_TIME
        val p = when {
            pts == null -> refPts
            refPts != null && (pts - refPts > MAX_PTS_SKEW || refPts - pts > MAX_PTS_SKEW) -> refPts
            else -> pts
        } ?: return NO_TIME
        return (p - originPts) / 90L
    }

    /** The lines of [page] to draw over the picture (empty: erased, inhibited or no text). */
    fun extract(page: TeletextDecoder.Page): Cue {
        if (page.inhibitDisplay) return Cue(page.number, emptyList())
        // a page without any Start Box (seen with some encoders): every row counts as boxed
        var boxed = false
        for (r in 1..23) {
            if (!page.rowPresent[r]) continue
            if (page.rows[r].any { (it.toInt() and 0x7F) == 0x0B }) { boxed = true; break }
        }
        val lines = ArrayList<Line>()
        var skip = false
        for (r in 1..23) {
            if (skip) { skip = false; continue }   // the lower half of a double-height row
            if (!page.rowPresent[r]) continue
            val row = page.rows[r]
            val dbl = row.any { val c = it.toInt() and 0x7F; c == 0x0D || c == 0x0F }
            if (dbl) skip = true
            val segs = extractRow(row, page.charset, boxed, page.g2?.get(r), page.dia?.get(r))   // MXT1
            if (segs.isNotEmpty()) lines.add(Line(r, dbl, segs))
        }
        return Cue(page.number, lines)
    }

    /** MXT1: [g2] / [dia] = the row's X/26 characters (see [TeletextDecoder.Page]), they replace the Level 1 ones. */
    private fun extractRow(
        row: ByteArray, charset: Int, boxed: Boolean, g2: ByteArray? = null, dia: CharArray? = null
    ): List<Segment> {
        val ch = CharArray(40) { ' ' }
        val col = IntArray(40) { 7 }
        var fg = 7
        var mosaic = false
        var box = !boxed
        for (i in 0 until 40) {
            val c = row[i].toInt() and 0x7F
            if (c < 0x20) {
                // a control character is a space on the screen; its effect starts with the next cell
                when (c) {
                    in 0x00..0x07 -> { fg = c; mosaic = false }
                    in 0x10..0x17 -> { fg = c - 0x10; mosaic = true }
                    0x0A -> if (boxed) box = false
                    0x0B -> box = true
                }
                continue
            }
            if (!box) continue
            // MXT1: an accented letter (or a G2 character) addressed to this cell by X/26
            val xc = TeletextRenderer.x26Char(g2, dia, charset, charset, i)
            if (xc != '\u0000') {
                ch[i] = xc
                col[i] = if (fg == 0) 7 else fg
                continue
            }
            if (c == 0x7F) continue
            // mosaic graphics are not text; capital letters stay letters even in mosaic mode
            if (mosaic && c !in 0x40..0x5F) continue
            ch[i] = TeletextCharset.g0(c, charset)
            // black text (on a "new background") would vanish on the dark box it is drawn on
            col[i] = if (fg == 0) 7 else fg
        }
        var first = -1
        var last = -1
        for (i in 0 until 40) if (ch[i] != ' ') { if (first < 0) first = i; last = i }
        if (first < 0) return emptyList()
        val segs = ArrayList<Segment>()
        val sb = StringBuilder()
        var cur = col[first]
        for (i in first..last) {
            val color = if (ch[i] == ' ') cur else col[i]   // a space does not start a new colour run
            if (color != cur) { segs.add(Segment(sb.toString(), cur)); sb.clear(); cur = color }
            sb.append(ch[i])
        }
        segs.add(Segment(sb.toString(), cur))
        return segs
    }
}
