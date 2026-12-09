package sk.tvhclient.shared.teletext

import kotlin.concurrent.Volatile

/**
 * M552 — decoder for EBU teletext (EN 300 706, Level 1) from DVB data units
 * (EN 300 472). Shared by HTSP (the payload of a muxpkt TELETEXT track) and HTTP
 * (the PES payload of the teletext PID from the TS). It collects pages in memory, the UI
 * asks for them through [page]/[subpages]; it learns about changes through [onPageUpdated].
 *
 * It does nothing about rendering — [TeletextRenderer] turns a stored line
 * (40 bytes, 7-bit) into cells with colour, mosaic graphics and double height.
 */
class TeletextDecoder {

    /** A received page. [rows] = 25 rows × 40 bytes (row 0 = header, 24 = Fastext). */
    class Page(
        val number: Int,          // hex, e.g. 0x100
        val subpage: Int,         // hex, 0 if there are no subpages
        val rows: Array<ByteArray>,
        val rowPresent: BooleanArray,
        val charset: Int,         // character set designation: region×8 + national option (TeletextCharset)
        val flags: Int,           // C4..C14 bits as in the header
        val links: IntArray,      // Fastext: 6 page numbers (hex) or -1
        val receivedAt: Long,
        // M810: second G0 set designation (X/28/0 or M/29/0, the set ESC switches to), -1 = not designated
        val secondSet: Int = -1,
        // M810: X/26 enhancement — G2 characters per row (40 bytes, 0 = none), null = the row has none
        val g2: Array<ByteArray?>? = null,
        // MXT1: X/26 modes 0x10–0x1F — a G0 character with a diacritical mark, already composed
        // (per row, 40 chars, '\u0000' = none), null = the page has none
        val dia: Array<CharArray?>? = null
    ) {
        val isSubtitle: Boolean get() = (flags and FLAG_SUBTITLE) != 0
        val isNewsflash: Boolean get() = (flags and FLAG_NEWSFLASH) != 0
        val inhibitDisplay: Boolean get() = (flags and FLAG_INHIBIT) != 0
    }

    private class Building(
        val number: Int, val subpage: Int, val natOpt: Int, val flags: Int,
        val rows: Array<ByteArray>, val rowPresent: BooleanArray, val links: IntArray
    ) {
        /** M555: X/28/0 — the page's full character set designation (region + national option), -1 = not present. */
        var x28Set: Int = -1
        /** M808: changed since it was last handed to [onSubtitlePage] (a new header or a row). */
        var dirty: Boolean = true
        /** M810: X/28/0 — second G0 set designation, -1 = not present. */
        var x28Second: Int = -1
        /** M810: X/26 — G2 characters (see [Page.g2]) and the state of the triplet parser. */
        val g2: Array<ByteArray?> = arrayOfNulls(25)
        /** MXT1: X/26 — composed G0 characters with a diacritical mark (see [Page.dia]). */
        val dia: Array<CharArray?> = arrayOfNulls(25)
        var x26Seen = false       // the first X/26 of this transmission wipes the inherited G2 characters
        var x26Next = 0           // the designation code expected next (a gap = the active row is unknown)
        var x26Row = -1           // active row, -1 = unknown
        var x26Stop = false       // termination marker / an object definition reached
    }

    /** M555: M/29/0 — default set designation for the magazine (index 0..7, mag 8 = 0), -1 = not present. */
    private val magSet = IntArray(8) { -1 }
    /** M810: M/29/0 — second G0 set designation for the magazine, -1 = not present. */
    private val magSecond = IntArray(8) { -1 }

    // pages: number -> (subpage -> Page). Copy-on-write snapshot: a single thread
    // writes (the decoder), the UI reads — without a lock (common code, no synchronized).
    // M833: the outer map is copied only when a NEW page number appears; a new version of a known
    // page replaces the (immutable) subpage map in its [Slot] through a volatile field. Copying the
    // whole map (hundreds of entries) for every decoded page was the decoder's main garbage source.
    @Volatile private var pages: Map<Int, Slot> = emptyMap()
    private class Slot(initial: Map<Int, Page>) {
        @Volatile var subs: Map<Int, Page> = initial
    }
    private val building = arrayOfNulls<Building>(8)

    /** Called (from the decoder thread!) once a complete page has been received. */
    var onPageUpdated: ((Int) -> Unit)? = null

    /**
     * M808: a subtitle page (header bit C6) as it stands at the end of the PES packet that changed
     * it — called from the decoder thread, without waiting for the next header of the magazine
     * (that is when a page is "complete" for [onPageUpdated]; for a subtitle it may be seconds
     * late, or exactly when the page is erased again). An erased page arrives with no row present.
     */
    var onSubtitlePage: ((Page) -> Unit)? = null

    /** The last received header (32 characters, already with the character set applied) — the "rolling" clock. */
    @Volatile var lastHeader: String = ""
        private set
    @Volatile var lastHeaderPage: Int = -1
        private set
    @Volatile var packetsSeen: Long = 0
        private set
    @Volatile var pagesSeen: Long = 0
        private set

    var now: () -> Long = { 0L }

    fun clear() {
        pages = emptyMap()
        for (i in building.indices) building[i] = null
        for (i in magSet.indices) magSet[i] = -1
        for (i in magSecond.indices) magSecond[i] = -1   // M810
        lastHeader = ""; lastHeaderPage = -1
    }

    fun page(number: Int, subpage: Int = -1): Page? {
        val m = pages[number]?.subs ?: return null
        if (subpage >= 0) return m[subpage]
        // no subpages / unspecified: the last one received
        return m.values.lastOrNull()
    }

    fun subpages(number: Int): List<Int> = pages[number]?.subs?.keys?.sorted() ?: emptyList()

    fun knownPages(): List<Int> = pages.keys.sorted()

    // ------------------------------------------------------------------ input

    /**
     * Teletext PES payload (EN 300 472): data_identifier (0x10..0x1F) + data
     * units of 46 B each (id, length 0x2C, field/line, framing 0xE4, 42 B of data).
     * Tolerant of a missing data_identifier.
     */
    fun feedPes(buf: ByteArray, off: Int = 0, len: Int = buf.size - off) {
        var p = off
        val end = off + len
        if (p < end) {
            val id = buf[p].toInt() and 0xFF
            if (id in 0x10..0x1F) p++
        }
        while (p + 2 <= end) {
            val unitId = buf[p].toInt() and 0xFF
            val unitLen = buf[p + 1].toInt() and 0xFF
            p += 2
            if (p + unitLen > end) break
            if ((unitId == 0x02 || unitId == 0x03) && unitLen >= 44) {
                // p: field/line, p+1: framing code, p+2.. 42 B
                // framing code 0xE4 — some servers do not transmit it reliably, we take the line
                // anyway (the hamming of the address filters out the garbage)
                feedLine(buf, p + 2)
            }
            p += unitLen
        }
        flushSubtitles()   // M808
    }

    /** M808: hands the subtitle pages changed by this PES packet to [onSubtitlePage] (a copy, they are still being received). */
    private fun flushSubtitles() {
        val cb = onSubtitlePage ?: return
        for (i in building.indices) {
            val b = building[i] ?: continue
            if (!b.dirty || (b.flags and FLAG_SUBTITLE) == 0) continue
            b.dirty = false
            // MXT1: the X/26 characters travel with the subtitle too (accented capitals)
            val g2 = if (b.g2.any { it != null }) Array(25) { r -> b.g2[r]?.copyOf() } else null
            val dia = if (b.dia.any { it != null }) Array(25) { r -> b.dia[r]?.copyOf() } else null
            cb(Page(
                b.number, b.subpage, Array(25) { r -> b.rows[r].copyOf() }, b.rowPresent.copyOf(),
                charsetOf(i, b), b.flags, b.links.copyOf(), now(), secondOf(i, b), g2, dia
            ))
        }
    }

    /** M555: page set: X/28/0 > (M/29/0 region + C12–C14) > (region 0 + C12–C14) */
    private fun charsetOf(idx: Int, b: Building): Int =
        if (b.x28Set >= 0) b.x28Set else TeletextCharset.compose(magSet[idx], b.natOpt)

    /** M810: the second G0 set of the page (X/28/0 > M/29/0), -1 = not designated. */
    private fun secondOf(idx: Int, b: Building): Int =
        if (b.x28Second >= 0) b.x28Second else magSecond[idx]

    /** M833: scratch buffers of the single decoder thread (one VBI line with the bits reversed; the header's hamming nibbles). */
    private val lineBuf = ByteArray(42)
    private val hdrBuf = IntArray(8)

    /** 42 bytes of a VBI line (2 B address + 40 B of data), bits in transmission order (LSB first). */
    private fun feedLine(buf: ByteArray, off: Int) {
        val d = lineBuf   // M833: a scratch buffer — nothing below keeps a reference to it
        for (i in 0 until 42) d[i] = REV[buf[off + i].toInt() and 0xFF].toByte()
        val h1 = unham(d[0]); val h2 = unham(d[1])
        if (h1 < 0 || h2 < 0) return
        packetsSeen++
        var mag = h1 and 7
        val packet = ((h2 shl 1) or (h1 shr 3)) and 0x1F
        if (mag == 0) mag = 8
        when {
            packet == 0 -> header(mag, d)
            packet in 1..24 -> row(mag, packet, d)
            packet == 26 -> x26(mag, d)          // M810: G2 characters (Arabic needs them)
            packet == 27 -> fastext(mag, d)
            packet == 28 -> x28(mag, d)          // M555: page character set
            packet == 29 -> m29(mag, d)          // M555: magazine character set
            // 30/31: broadcast service data — we ignore them
        }
    }

    private fun header(mag: Int, d: ByteArray) {
        val h = hdrBuf   // M833: scratch, fully rewritten below
        for (i in 0 until 8) { h[i] = unham(d[2 + i]); if (h[i] < 0) return }
        val units = h[0]; val tens = h[1]
        val idx = mag and 7
        // the previous page of this magazine is finished; in serial mode (C11)
        // a header terminates the page of any magazine
        commit(idx)
        if ((h[7] and 0x1) != 0) for (i in 0 until 8) commit(i)
        // a header with number xFF = filler/time, it does not start a page
        if (units == 0xF && tens == 0xF) {
            lastHeader = headerText(d, 0); lastHeaderPage = -1
            return
        }
        val number = (mag shl 8) or (tens shl 4) or units
        val subpage = (h[2]) or ((h[3] and 0x7) shl 4) or (h[4] shl 8) or ((h[5] and 0x3) shl 12)
        val erase = (h[3] and 0x8) != 0
        val flags = (if (erase) FLAG_ERASE else 0) or
            (if ((h[5] and 0x4) != 0) FLAG_NEWSFLASH else 0) or
            (if ((h[5] and 0x8) != 0) FLAG_SUBTITLE else 0) or
            (if ((h[6] and 0x1) != 0) FLAG_SUPPRESS_HDR else 0) or
            (if ((h[6] and 0x2) != 0) FLAG_UPDATE else 0) or
            (if ((h[6] and 0x4) != 0) FLAG_INTERRUPTED else 0) or
            (if ((h[6] and 0x8) != 0) FLAG_INHIBIT else 0) or
            (if ((h[7] and 0x1) != 0) FLAG_SERIAL else 0)
        // C12 C13 C14 (bits 1..3 of byte 8) — in the national sets table C12 is the HIGHEST bit
        // (M553-fix: the reverse order gave Italian (011) for Czech/Slovak (110)).
        val natOpt = (((h[7] shr 1) and 1) shl 2) or (((h[7] shr 2) and 1) shl 1) or ((h[7] shr 3) and 1)
        val charset = TeletextCharset.compose(magSet[idx], natOpt)
        // a new page: without erase it takes the rows from the stored version (only changed ones are transmitted)
        val prev = if (!erase) page(number, subpage) else null
        val rows = Array(25) { i -> if (prev != null && i > 0) prev.rows[i].copyOf() else ByteArray(40) { 0x20 } }
        val present = BooleanArray(25) { i -> prev != null && i > 0 && prev.rowPresent[i] }
        val links = if (prev != null) prev.links.copyOf() else IntArray(6) { -1 }
        // row 0 = header: the first 8 bytes are not characters (they are address bytes), display starts at column 8
        for (i in 0 until 8) rows[0][i] = 0x20
        for (i in 8 until 40) rows[0][i] = parity(d[2 + i])
        present[0] = true
        val nb = Building(number, subpage, natOpt, flags, rows, present, links)
        // M810: the G2 characters are kept like the rows (a new X/26 transmission replaces them all)
        val pg2 = prev?.g2
        if (pg2 != null) for (i in 1 until 25) nb.g2[i] = pg2[i]?.copyOf()
        val pdia = prev?.dia   // MXT1
        if (pdia != null) for (i in 1 until 25) nb.dia[i] = pdia[i]?.copyOf()
        building[idx] = nb
        lastHeader = headerText(d, charset); lastHeaderPage = number
    }

    private fun headerText(d: ByteArray, charset: Int): String {
        val sb = StringBuilder(32)
        for (i in 8 until 40) {
            val c = parity(d[2 + i]).toInt()
            sb.append(if (c < 0x20) ' ' else TeletextCharset.g0(c, charset))
        }
        return sb.toString()
    }

    private fun row(mag: Int, packet: Int, d: ByteArray) {
        val b = building[mag and 7] ?: return
        val r = b.rows[packet]
        for (i in 0 until 40) r[i] = parity(d[2 + i])
        b.rowPresent[packet] = true
        b.dirty = true   // M808
    }

    private fun fastext(mag: Int, d: ByteArray) {
        val b = building[mag and 7] ?: return
        val dc = unham(d[2])
        if (dc != 0) return   // only X/27/0 = editorial links
        for (l in 0 until 6) {
            val o = 3 + l * 6
            val u = unham(d[o]); val t = unham(d[o + 1])
            val s2 = unham(d[o + 3]); val s4 = unham(d[o + 5])
            if (u < 0 || t < 0 || s2 < 0 || s4 < 0) { continue }
            val relMag = ((s2 shr 3) and 1) or (((s4 shr 2) and 3) shl 1)
            var lm = (mag and 7) xor relMag
            if (lm == 0) lm = 8
            b.links[l] = if (u == 0xF && t == 0xF) -1 else (lm shl 8) or (t shl 4) or u
        }
    }

    /** X/28/0 format 1: triplet 1, bits 8–14 = designation of the G0 set (region ×8 + national option). */
    private fun x28(mag: Int, d: ByteArray) {
        val b = building[mag and 7] ?: return
        if (unham(d[2]) != 0) return              // only designation code 0
        val t1 = unham24(d, 3) ?: return
        b.x28Set = (t1 shr 7) and 0x7F
        // M810: second G0 set = bits 15–18 of triplet 1 + bits 1–3 of triplet 2
        val t2 = unham24(d, 6) ?: return
        b.x28Second = ((t1 shr 14) and 0xF) or ((t2 and 0x7) shl 4)
    }

    /** M/29/0: the same format, valid for the whole magazine (until an X/28/0 for the page arrives). */
    private fun m29(mag: Int, d: ByteArray) {
        if (unham(d[2]) != 0) return
        val t1 = unham24(d, 3) ?: return
        magSet[mag and 7] = (t1 shr 7) and 0x7F
        val t2 = unham24(d, 6) ?: return      // M810: second G0 set, as in X/28/0
        magSecond[mag and 7] = ((t1 shr 14) and 0xF) or ((t2 and 0x7) shl 4)
    }

    /**
     * M810 — X/26 (EN 300 706 12.3): 13 triplets of address (6 bits), mode (5), data (7). We take only
     * what Level 1.5 needs for the G2 set: row-address triplets (address 40–63) that move the active
     * position, and the column triplet "character from the G2 set" (mode 0x0F). The Arabic G2 set holds
     * letter forms that are missing from G0 (ain, heh, hamza carriers, Persian letters), so without it
     * Arabic pages show the broadcaster's Level 1 fallback characters. Objects (Level 2.5) are skipped.
     *
     * MXT1 — column triplets with mode 0x10–0x1F: "G0 character with diacritical mark" (mode − 0x10 =
     * the G2 column 4 diacritic, 0 = none; data = the basic Latin G0 code). Czech and Slovak teletext
     * sends every accented capital (Á Č Ř Š Ž …) this way — the Level 1 row holds only the bare letter.
     * The character is composed here (it does not depend on the page set); the renderer decides
     * whether to show it. A later triplet for the same cell replaces an earlier one of either kind.
     */
    private fun x26(mag: Int, d: ByteArray) {
        val b = building[mag and 7] ?: return
        val dc = unham(d[2])
        if (dc < 0) { b.x26Row = -1; return }
        if (!b.x26Seen) {
            b.x26Seen = true
            for (i in b.g2.indices) b.g2[i] = null
            for (i in b.dia.indices) b.dia[i] = null   // MXT1
        }
        if (b.x26Stop) return
        if (dc != b.x26Next) b.x26Row = -1          // a packet was lost: wait for the next row address
        b.x26Next = dc + 1
        for (k in 0 until 13) {
            val t = unham24(d, 3 + k * 3)
            if (t == null) { b.x26Row = -1; continue }   // it may have been a row address
            val addr = t and 0x3F
            val mode = (t shr 6) and 0x1F
            val data = (t shr 11) and 0x7F
            if (addr >= 40) {
                when (mode) {
                    0x01, 0x04 -> b.x26Row = if (addr == 40) 24 else addr - 40   // full row colour / set active position
                    0x07 -> if (addr == 63) b.x26Row = 0                         // address display row 0
                    0x15, 0x16, 0x17, 0x1F -> { b.x26Stop = true; return }       // object definition / termination marker
                }
            } else if (mode == 0x0F && data >= 0x20 && b.x26Row in 0..24) {
                val r = b.g2[b.x26Row] ?: ByteArray(40).also { b.g2[b.x26Row] = it }
                r[addr] = data.toByte()
                b.dia[b.x26Row]?.set(addr, '\u0000')   // MXT1: the later triplet wins
                b.dirty = true
            } else if (mode >= 0x10 && data >= 0x20 && b.x26Row in 0..24) {
                // MXT1: G0 character with a diacritical mark
                val r = b.dia[b.x26Row] ?: CharArray(40).also { b.dia[b.x26Row] = it }
                r[addr] = TeletextCharset.composed(mode - 0x10, data)
                b.g2[b.x26Row]?.set(addr, 0)
                b.dirty = true
            }
        }
    }

    /**
     * Hamming 24/18 (EN 300 706 8.3): 3 bytes (already with the bits reversed) → 18 data bits.
     * Check bits at positions 1,2,4,8,16 (+24 overall parity). Without error correction —
     * on a check mismatch it returns null (the packet is repeated regularly).
     */
    private fun unham24(d: ByteArray, off: Int): Int? {
        val t = (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8) or ((d[off + 2].toInt() and 0xFF) shl 16)
        var ref = -1
        for (k in 0 until 5) {
            var c = 0
            for (pos in 1..23) if ((pos and (1 shl k)) != 0 && ((t shr (pos - 1)) and 1) == 1) c = c xor 1
            if (ref < 0) ref = c else if (c != ref) return null
        }
        var data = 0; var n = 0
        for (pos in 1..23) {
            if (pos == 1 || pos == 2 || pos == 4 || pos == 8 || pos == 16) continue
            data = data or (((t shr (pos - 1)) and 1) shl n); n++
        }
        return data
    }

    private fun commit(idx: Int) {
        val b = building[idx] ?: return
        building[idx] = null
        val charset = charsetOf(idx, b)   // M808: shared with flushSubtitles
        // M810: the second G0 set and the G2 characters travel with the page
        val second = secondOf(idx, b)
        val g2 = if (b.g2.any { it != null }) b.g2 else null
        val dia = if (b.dia.any { it != null }) b.dia else null   // MXT1
        val pg = Page(b.number, b.subpage, b.rows, b.rowPresent, charset, b.flags, b.links, now(), second, g2, dia)
        // M808: a subtitle page closed by a header inside the same PES packet (not flushed yet)
        if (b.dirty && pg.isSubtitle) { b.dirty = false; onSubtitlePage?.invoke(pg) }
        val slot = pages[b.number]
        val m = LinkedHashMap(slot?.subs ?: emptyMap())
        m.remove(b.subpage)
        m[b.subpage] = pg
        // we keep at most 80 subpages per page
        if (m.size > 80) m.remove(m.keys.first())
        if (slot != null) slot.subs = m   // M833: a known page number — no copy of the outer map
        else { val np = HashMap(pages); np[b.number] = Slot(m); pages = np }
        pagesSeen++
        onPageUpdated?.invoke(b.number)
    }

    // ------------------------------------------------------------------ helpers

    private fun parity(b: Byte): Byte {
        val v = b.toInt() and 0xFF
        // odd parity: the number of ones must be odd
        return if (v.countOneBits() and 1 == 1) (v and 0x7F).toByte() else 0x20
    }

    private fun unham(b: Byte): Int = HAM8[b.toInt() and 0xFF]

    companion object {
        const val FLAG_ERASE = 1
        const val FLAG_NEWSFLASH = 2
        const val FLAG_SUBTITLE = 4
        const val FLAG_SUPPRESS_HDR = 8
        const val FLAG_UPDATE = 16
        const val FLAG_INTERRUPTED = 32
        const val FLAG_INHIBIT = 64
        const val FLAG_SERIAL = 128

        /** Reversal of the bits in a byte (VBI transmission is LSB first). */
        private val REV = IntArray(256) { v ->
            var x = v; var r = 0
            for (i in 0 until 8) { r = (r shl 1) or (x and 1); x = x shr 1 }
            r
        }

        /** Hamming 8/4 decoding: a table of 256 → 0..15, -1 = an uncorrectable error.
         *  Code words according to EN 300 706 table 8 (P1 D1 P2 D2 P3 D3 P4 D4, after reversing the bits). */
        private val HAM8: IntArray = run {
            val codes = IntArray(16) { dv ->
                val d1 = dv and 1; val d2 = (dv shr 1) and 1; val d3 = (dv shr 2) and 1; val d4 = (dv shr 3) and 1
                val p1 = 1 xor d1 xor d3 xor d4
                val p2 = 1 xor d1 xor d2 xor d4
                val p3 = 1 xor d1 xor d2 xor d3
                val p4 = 1 xor p1 xor d1 xor p2 xor d2 xor p3 xor d3 xor d4
                p1 or (d1 shl 1) or (p2 shl 2) or (d2 shl 3) or (p3 shl 4) or (d3 shl 5) or (p4 shl 6) or (d4 shl 7)
            }
            val t = IntArray(256) { -1 }
            for (v in 0 until 16) t[codes[v]] = v
            // correction of single-bit errors
            for (v in 0 until 16) for (bit in 0 until 8) {
                val c = codes[v] xor (1 shl bit)
                if (t[c] < 0) t[c] = v
            }
            t
        }
    }
}

/** A displayed cell (Level 1). */
class TeletextCell(
    val ch: Char,
    val fg: Int,           // 0..7 (black, red, green, yellow, blue, magenta, cyan, white)
    val bg: Int,
    val mosaic: Int,       // -1 = text, otherwise a 6-bit pattern (b0 top left … b5 bottom right)
    val separated: Boolean,
    val doubleHeight: Boolean,
    val conceal: Boolean,
    val flash: Boolean
)

object TeletextRenderer {
    /** Converts a page into 25 rows × 40 cells. A row under a double-height one = null (skip it). */
    fun render(page: TeletextDecoder.Page, reveal: Boolean = false): Array<Array<TeletextCell>?> {
        val out = arrayOfNulls<Array<TeletextCell>>(25)
        var skipNext = false
        for (r in 0 until 25) {
            if (skipNext) { out[r] = null; skipNext = false; continue }
            val cells = renderRow(page.rows[r], page.charset, reveal, page.g2?.get(r), page.secondSet, page.dia?.get(r))   // M810, MXT1
            out[r] = cells
            if (cells.any { it.doubleHeight }) skipNext = true
        }
        return out
    }

    /**
     * M810: [g2] = the row's X/26 G2 characters (0 = none), used when the designation has the Arabic
     * G2 set (MXT1: or the Latin G2 set); [secondSet] = the designated second G0 set (-1 = none), used
     * only when the default G0 set is Arabic (ESC then switches between Arabic and Latin).
     * MXT1: [dia] = the row's X/26 G0 characters with a diacritical mark ('\u0000' = none), shown
     * wherever the cell's G0 set is a Latin one.
     */
    fun renderRow(
        row: ByteArray, charset: Int, reveal: Boolean, g2: ByteArray? = null, secondSet: Int = -1,
        dia: CharArray? = null
    ): Array<TeletextCell> {
        // M810: the other scripts keep the behaviour they had — ESC is evaluated only for Arabic
        val arabicG0 = TeletextCharset.isArabicG0(charset)
        val g2Row = if (g2 != null && TeletextCharset.g2Kind(charset) != TeletextCharset.G2_NONE) g2 else null
        val altSet = if (arabicG0) TeletextCharset.secondG0(charset, secondSet) else charset
        var alt = false
        var arabic = false
        var fg = 7; var bg = 0
        var mosaic = false; var separated = false; var dbl = false
        var hold = false; var conceal = false; var flash = false
        var heldChar = 0x20; var heldSeparated = false
        val cells = ArrayList<TeletextCell>(40)
        for (i in 0 until 40) {
            val c = row[i].toInt() and 0x7F
            if (c < 0x20) {
                // set-at attributes already apply to this cell
                when (c) {
                    0x09 -> flash = false
                    0x0C -> dbl = false
                    0x18 -> conceal = true
                    0x19 -> separated = false
                    0x1A -> separated = true
                    0x1C -> bg = 0
                    0x1D -> bg = fg
                    0x1E -> hold = true
                }
                // a control character is displayed as a space, or as the held mosaic
                if (hold && mosaic) {
                    cells.add(cell(heldChar, fg, bg, true, heldSeparated, dbl, conceal, flash, charset, reveal))
                } else {
                    cells.add(TeletextCell(' ', fg, bg, -1, false, dbl, conceal, flash))
                }
                // set-after
                when (c) {
                    in 0x00..0x07 -> { fg = c; mosaic = false; conceal = false }
                    0x08 -> flash = true
                    0x0D -> dbl = true
                    in 0x10..0x17 -> { fg = c - 0x10; mosaic = true; conceal = false }
                    0x1F -> hold = false
                    0x1B -> alt = !alt        // M810: ESC toggles the default / second G0 set
                }
                continue
            }
            // M810: a G2 character addressed to this cell by X/26 replaces the Level 1 character
            // MXT1: so does a G0 character with a diacritical mark (Latin sets only)
            val xc = x26Char(g2Row, dia, if (alt) altSet else charset, charset, i)
            if (xc != '\u0000') {
                val gc = if (conceal && !reveal) ' ' else xc
                if (TeletextCharset.isArabic(gc)) arabic = true
                cells.add(TeletextCell(gc, fg, bg, -1, false, dbl, conceal && !reveal, flash))
                continue
            }
            if (mosaic && (c in 0x20..0x3F || c in 0x60..0x7F)) {
                heldChar = c; heldSeparated = separated
                cells.add(cell(c, fg, bg, true, separated, dbl, conceal, flash, charset, reveal))
            } else {
                val tc = cell(c, fg, bg, false, false, dbl, conceal, flash, if (alt) altSet else charset, reveal)
                if (TeletextCharset.isArabic(tc.ch)) arabic = true
                cells.add(tc)
            }
        }
        if (arabic) shapeArabic(cells)   // M810
        return cells.toTypedArray()
    }

    /**
     * MXT1: the character X/26 puts into column [i] of a row, '\u0000' = none (the Level 1 character
     * stays). [g2] = the row's G2 codes (0 = none), [dia] = its composed G0 characters with a
     * diacritical mark; [cellSet] = the G0 set in force at the cell (ESC may have switched it),
     * [pageSet] = the page designation (it selects the G2 set). Shared with [TeletextSubtitles].
     */
    fun x26Char(g2: ByteArray?, dia: CharArray?, cellSet: Int, pageSet: Int, i: Int): Char {
        val g = if (g2 != null) g2[i].toInt() and 0x7F else 0
        if (g >= 0x20) {
            return when (TeletextCharset.g2Kind(pageSet)) {
                TeletextCharset.G2_ARABIC -> TeletextCharset.arabicG2(g)
                TeletextCharset.G2_LATIN -> TeletextCharset.latinG2(g)
                else -> '\u0000'
            }
        }
        val d = if (dia != null) dia[i] else '\u0000'
        if (d != '\u0000' && TeletextCharset.isLatinG0(cellSet)) return d
        return '\u0000'
    }

    /** M810: contextual letter forms of the row, see [TeletextCharset.shapeArabic]. */
    private fun shapeArabic(cells: ArrayList<TeletextCell>) {
        val chars = CharArray(cells.size) { cells[it].ch }
        TeletextCharset.shapeArabic(chars)
        for (i in chars.indices) {
            val o = cells[i]
            if (o.ch != chars[i]) {
                cells[i] = TeletextCell(chars[i], o.fg, o.bg, o.mosaic, o.separated, o.doubleHeight, o.conceal, o.flash)
            }
        }
    }

    private fun cell(
        c: Int, fg: Int, bg: Int, mosaic: Boolean, separated: Boolean, dbl: Boolean,
        conceal: Boolean, flash: Boolean, charset: Int, reveal: Boolean
    ): TeletextCell {
        if (conceal && !reveal) return TeletextCell(' ', fg, bg, -1, false, dbl, true, flash)
        if (mosaic) {
            val pattern = (c and 0x1F) or ((c and 0x40) shr 1)
            return TeletextCell(' ', fg, bg, pattern, separated, dbl, false, flash)
        }
        return TeletextCell(TeletextCharset.g0(c, charset), fg, bg, -1, false, dbl, false, flash)
    }
}

/**
 * M555 — G0 character sets according to EN 300 706 tables 32/36 and the non-Latin G0 sets (tables 37–42).
 * Set value = region (bits 6..3, from X/28/0 or M/29/0, otherwise 0) × 8 + national option
 * (bits 2..0, C12–C14 from the header or from X/28/0). All European teletexts are covered:
 * Latin with 13 national subsets, Cyrillic (Serbian/Croatian, Russian/Bulgarian,
 * Ukrainian), Greek, Hebrew.
 *
 * M810 — Arabic (G0 table 44, G2 table 45). Teletext has no notion of writing direction: the
 * broadcaster places every character into its cell, so Arabic arrives in VISUAL order (the first
 * letter of a word in the rightmost cell) and already as positional glyphs (isolated / initial /
 * medial / final) — the G0 set is a repertoire of presentation forms, not of abstract letters. The
 * set is therefore mapped to Unicode Arabic Presentation Forms (one shaped glyph per cell), the cells
 * are never reordered and no bidi algorithm is applied. The only context-dependent step is
 * [shapeArabic]: several teletext glyphs stand for two forms at once and the neighbours decide.
 */
object TeletextCharset {
    fun compose(regionSet: Int, natOpt: Int): Int =
        if (regionSet >= 0) (regionSet and 0x78) or (natOpt and 7) else (natOpt and 7)

    // national Latin subsets — positions 0x23 0x24 0x40 0x5B 0x5C 0x5D 0x5E 0x5F 0x60 0x7B 0x7C 0x7D 0x7E
    private val POS = intArrayOf(0x23, 0x24, 0x40, 0x5B, 0x5C, 0x5D, 0x5E, 0x5F, 0x60, 0x7B, 0x7C, 0x7D, 0x7E)
    private const val L_ENGLISH = 0
    private const val L_GERMAN = 1
    private const val L_SWEDISH = 2
    private const val L_ITALIAN = 3
    private const val L_FRENCH = 4
    private const val L_PORTUGUESE = 5
    private const val L_CZECH = 6
    private const val L_POLISH = 7
    private const val L_TURKISH = 8
    private const val L_SERBIAN_LAT = 9
    private const val L_RUMANIAN = 10
    private const val L_ESTONIAN = 11
    private const val L_LETTISH = 12
    private val NATIONAL = arrayOf(
        "£\$@←½→↑#‐¼‖¾÷",   // English
        "#\$§ÄÖÜ^_°äöüß",   // German
        "#¤ÉÄÖÅÜ_éäöåü",     // Swedish / Finnish / Hungarian
        "£\$é°ç→↑#ùàòèì",   // Italian
        "éïàëêùî#èâôûç",     // French
        "ç\$¡áéíóú¿üñèà",   // Portuguese / Spanish
        "#ůčťžýířéáěúš",     // Czech / Slovak
        "#ńąŻŚŁćóężśłź",     // Polish
        "₺ğİŞÖÇÜĞışöçü",     // Turkish
        "#ËČĆŽĐŠëčćžđš",     // Serbian / Croatian / Slovenian (Latin)
        "#¤ŢÂŞĂÎıţâşăî",     // Rumanian
        "#õŠÄÖŽÜÕšäöžü",     // Estonian
        "#\$ŠėęŽčūšąųžį"    // Lettish / Lithuanian
    )
    private const val G_CYR_SERBIAN = 100
    private const val G_CYR_RUSSIAN = 101
    private const val G_CYR_UKRAINIAN = 102
    private const val G_GREEK = 103
    private const val G_HEBREW = 104
    private const val G_ARABIC = 105   // M810

    /** Table 32: region (bits 14..11) × national option (10..8) → Latin subset or a non-Latin set. */
    private fun resolve(set: Int): Int {
        val region = (set shr 3) and 0xF
        val n = set and 7
        return when (region) {
            0 -> intArrayOf(L_ENGLISH, L_GERMAN, L_SWEDISH, L_ITALIAN, L_FRENCH, L_PORTUGUESE, L_CZECH, L_ENGLISH)[n]
            1 -> intArrayOf(L_POLISH, L_GERMAN, L_SWEDISH, L_ITALIAN, L_FRENCH, L_ENGLISH, L_CZECH, L_ENGLISH)[n]
            2 -> intArrayOf(L_ENGLISH, L_GERMAN, L_SWEDISH, L_ITALIAN, L_FRENCH, L_PORTUGUESE, L_TURKISH, L_ENGLISH)[n]
            3 -> intArrayOf(L_ENGLISH, L_ENGLISH, L_ENGLISH, L_ENGLISH, L_ENGLISH, L_SERBIAN_LAT, L_ENGLISH, L_RUMANIAN)[n]
            4 -> intArrayOf(G_CYR_SERBIAN, L_GERMAN, L_ESTONIAN, L_LETTISH, G_CYR_RUSSIAN, G_CYR_UKRAINIAN, L_CZECH, L_ENGLISH)[n]
            6 -> if (n == 7) G_GREEK else if (n == 6) L_TURKISH else L_ENGLISH
            8 -> if (n == 7) G_ARABIC else if (n == 4) L_FRENCH else L_ENGLISH              // M810: 7 = Arabic
            10 -> if (n == 7) G_ARABIC else if (n == 5) G_HEBREW else L_ENGLISH             // M810: 7 = Arabic
            else -> L_ENGLISH
        }
    }

    // non-Latin G0: 0x40..0x7E (63 characters); 0x20..0x3F as ASCII apart from the exceptions listed
    private const val CYR_RU_UP = "ЮАБЦДЕФГХИЙКЛМНОПЯРСТУЖВЬЪЗШЭЩЧЫ"
    private const val CYR_RU_LO = "юабцдефгхийклмнопярстужвьъзшэщч"
    private const val CYR_UA_UP = "ЮАБЦДЕФГХИЙКЛМНОПЯРСТУЖВЬІЗШЄЩЧЇ"
    private const val CYR_UA_LO = "юабцдефгхийклмнопярстужвьізшєщч"
    private const val CYR_SR_UP = "ЧАБЦДЕФГХИЈКЛМНОПЌРСТУВЃЉЊЗЂЖЋШЅ"
    private const val CYR_SR_LO = "чабцдефгхијклмнопќрстувѓљњзђжћш"
    private const val GREEK_UP = "ΐΑΒΓΔΕΖΗΘΙΚΛΜΝΞΟΠΡΣΤΥΦΧΨΩΪΫάέήίΰ"
    private const val GREEK_LO = "ΰαβγδεζηθικλμνξοπρςστυφχψωϊϋόύώ"
    private const val HEBREW_LO = "אבגדהוזחטיךכלםמןנסעףפץצקרשת"

    // M810: Arabic G0 (table 44), 0x20..0x7F, as Arabic Presentation Forms-B. The brackets and the
    // angle brackets are stored the way the table draws them (0x28 = ")", 0x29 = "(", 0x3C = ">",
    // 0x3E = "<") — the text is in visual order, so nothing is mirrored at display time.
    // Unverified cells: 0x26 (the code chart glyph could not be identified with certainty; taken as
    // alef maksura final, the way tuxtxt maps it) and the isolated/final pairing of 0x27, 0x69, 0x70.
    private const val ARABIC_G0 =
        " !\"£\$%\uFEF0\uFEF1)(*+\u060C-./" +
        "0123456789:\u061B>=<\u061F" +
        "\uFE94\uFE80\uFE92\uFE8F\uFE98\uFE95\uFE8E\uFE8D\uFE91\uFE93\uFE97\uFE9B\uFE9F\uFEA3\uFEA7\uFEA9" +
        "\uFEAB\uFEAD\uFEAF\uFEB3\uFEB7\uFEBB\uFEBF\uFEC3\uFEC7\uFECB\uFECF\uFE9C\uFEA0\uFEA4\uFEA8#" +
        "\u0640\uFED3\uFED7\uFEDB\uFEDF\uFEE3\uFEE7\uFEEB\uFEED\uFEEF\uFEF3\uFE99\uFE9D\uFEA1\uFEA5\uFEF4" +
        "\uFEF0\uFECC\uFED0\uFED4\uFED1\uFED8\uFED5\uFED9\uFEE0\uFEDD\uFEE4\uFEE1\uFEE8\uFEE5\uFEFB█"

    // M810: Arabic G2 (table 45), 0x20..0x7F: the remaining letter forms (ain, ghain, heh, hamza
    // carriers, lam-alef final), Persian letters, Arabic-Indic digits and the Latin letters.
    private const val ARABIC_G2 =
        " \uFEC9\uFE81\uFE83\uFE85\uFE87\uFE8B\uFE89\uFB7C\uFB7D\uFB7A\uFB58\uFB59\uFB56\uFB8A\uFB94" +
        "\u0660\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669\uFECE\uFECD\uFEFC\uFEEC\uFEEA\uFEE9" +
        "àABCDEFGHIJKLMNO" +
        "PQRSTUVWXYZëêùî\uFECA" +
        "éabcdefghijklmno" +
        "pqrstuvwxyzâôûç█"

    /** M810: is the default G0 set of this designation Arabic? */
    fun isArabicG0(set: Int): Boolean = resolve(set) == G_ARABIC

    /** M810: table 32 — the designations whose G2 set is the Arabic one (0x40, 0x44, 0x47, 0x55, 0x57). */
    fun hasArabicG2(set: Int): Boolean {
        val n = set and 7
        return when ((set shr 3) and 0xF) {
            8 -> n == 0 || n == 4 || n == 7
            10 -> n == 5 || n == 7
            else -> false
        }
    }

    /**
     * M810: the G0 set ESC switches to. [second] = the designation from X/28/0 or M/29/0; without it
     * (a Level 1 service) an Arabic page falls back to the Latin set of its own region, the way the
     * two-language decoders for these regions behave.
     */
    fun secondG0(set: Int, second: Int): Int = if (second >= 0) second and 0x7F else set and 0x78

    /** MXT1: which G2 set the designation uses (table 32) — only the Arabic and the Latin one are known. */
    const val G2_NONE = 0
    const val G2_LATIN = 1
    const val G2_ARABIC = 2
    fun g2Kind(set: Int): Int = when {
        hasArabicG2(set) -> G2_ARABIC
        resolve(set) < 100 -> G2_LATIN      // every Latin G0 designation pairs with the Latin G2 set
        else -> G2_NONE                     // Cyrillic / Greek G2 are not implemented
    }

    /** MXT1: is the G0 set of this designation a Latin one (any national option)? */
    fun isLatinG0(set: Int): Boolean = resolve(set) < 100

    // MXT1: Latin G2 (EN 300 706 table 36), 0x20..0x7F. Column 4 (0x41..0x4F) holds the 15
    // diacritical marks as spacing characters; X/26 modes 0x11..0x1F refer to them by number.
    private const val LATIN_G2 =
        "\u00A0¡¢£\$¥#§¤\u2018\u201C«←↑→↓" +
        "°±²³×µ¶·÷\u2019\u201D»¼½¾¿" +
        " `´ˆ˜¯˘˙¨.˚¸_˝˛ˇ" +
        "\u2015¹®©™♪₠‰α   ⅛⅜⅝⅞" +
        "ΩÆĐªĦ ĲĿŁØŒºÞŦŊŉ" +
        "ĸæđðħıĳŀłøœßþŧŋ "

    /** MXT1: a character of the Latin G2 set (X/26, mode 0x0F). */
    fun latinG2(c: Int): Char = if (c < 0x20 || c > 0x7F) ' ' else LATIN_G2[c - 0x20]

    // MXT1: G0 character + diacritical mark (X/26 modes 0x11..0x1F) → the precomposed letter. Index =
    // the diacritic number (G2 column 4): 1 grave, 2 acute, 3 circumflex, 4 tilde, 5 macron, 6 breve,
    // 7 dot above, 8 diaeresis, 9 dot below, 10 ring, 11 cedilla, 12 underline, 13 double acute,
    // 14 ogonek, 15 caron. Generated as the NFC composition of letter + combining mark (only the
    // combinations Unicode has as one character; anything else keeps the bare letter).
    private val DIA_BASE = arrayOf(
        "", "AEINOUWYaeinouwy", "ACEGIKLMNOPRSUWYZacegiklmnoprsuwyz", "ACEGHIJOSUWYZaceghijosuwyz",
        "AEINOUVYaeinouvy", "AEGIOUYaegiouy", "AEGIOUaegiou",
        "ABCDEFGHIMNOPRSTWXYZabcdefghmnoprstwxyz", "AEHIOUWXYaehiotuwxy",
        "ABDEHIKLMNORSTUVWYZabdehiklmnorstuvwyz", "AUauwy", "CDEGHKLNRSTcdeghklnrst", "",
        "OUou", "AEIOUaeiou", "ACDEGHIKLNORSTUZacdeghijklnorstuz"
    )
    private val DIA_COMPOSED = arrayOf(
        "", "ÀÈÌǸÒÙẀỲàèìǹòùẁỳ", "ÁĆÉǴÍḰĹḾŃÓṔŔŚÚẂÝŹáćéǵíḱĺḿńóṕŕśúẃýź", "ÂĈÊĜĤÎĴÔŜÛŴŶẐâĉêĝĥîĵôŝûŵŷẑ",
        "ÃẼĨÑÕŨṼỸãẽĩñõũṽỹ", "ĀĒḠĪŌŪȲāēḡīōūȳ", "ĂĔĞĬŎŬăĕğĭŏŭ",
        "ȦḂĊḊĖḞĠḢİṀṄȮṖṘṠṪẆẊẎŻȧḃċḋėḟġḣṁṅȯṗṙṡṫẇẋẏż", "ÄËḦÏÖÜẄẌŸäëḧïöẗüẅẍÿ",
        "ẠḄḌẸḤỊḲḶṂṆỌṚṢṬỤṾẈỴẒạḅḍẹḥịḳḷṃṇọṛṣṭụṿẉỵẓ", "ÅŮåůẘẙ", "ÇḐȨĢḨĶĻŅŖŞŢçḑȩģḩķļņŗşţ", "",
        "ŐŰőű", "ĄĘĮǪŲąęįǫų", "ǍČĎĚǦȞǏǨĽŇǑŘŠŤǓŽǎčďěǧȟǐǰǩľňǒřšťǔž"
    )

    /**
     * MXT1: X/26 "G0 character with diacritical mark": [diacritic] 0..15 (mode − 0x10), [c] = the
     * code in the basic Latin G0 set (no national option — EN 300 706 12.3.4). Mode 0x10 with data
     * 0x2A is the "@" character (the table's own exception).
     */
    fun composed(diacritic: Int, c: Int): Char {
        if (c < 0x20 || c > 0x7F) return ' '
        if (c == 0x7F) return '█'
        if (diacritic == 0 && c == 0x2A) return '@'
        val base = c.toChar()
        if (diacritic !in 1..15) return base
        val idx = DIA_BASE[diacritic].indexOf(base)
        return if (idx >= 0) DIA_COMPOSED[diacritic][idx] else base
    }

    /** M810: a character of the Arabic G2 set (X/26, mode 0x0F). */
    fun arabicG2(c: Int): Char = if (c < 0x20 || c > 0x7F) ' ' else ARABIC_G2[c - 0x20]

    /** M810: a character the overlay must draw cell by cell (Arabic letters, signs and digits). */
    fun isArabic(ch: Char): Boolean {
        val c = ch.code
        return c in 0x0600..0x06FF || c in 0xFB50..0xFDFF || c in 0xFE70..0xFEFC
    }

    // M810: the layout of the presentation forms. Every letter owns a block of consecutive code
    // points in the order isolated, final[, initial, medial]; a block of 2 = a letter that joins only
    // to the preceding letter. AR_BLOCKS = the block sizes from U+FE80 (hamza) to U+FEFC.
    private const val AR_BLOCKS = "1222242424444422224444444444444442242222"
    private val AR_START = IntArray(0x7D)      // index = code - 0xFE80 -> first code of the block
    private val AR_SIZE = IntArray(0x7D)

    init {
        var c = 0
        for (ch in AR_BLOCKS) {
            val n = ch - '0'
            for (k in 0 until n) { AR_START[c + k] = 0xFE80 + c; AR_SIZE[c + k] = n }
            c += n
        }
    }

    private fun arStart(c: Int): Int = when (c) {
        in 0xFE80..0xFEFC -> AR_START[c - 0xFE80]
        in 0xFB56..0xFB59 -> 0xFB56      // peh
        in 0xFB7A..0xFB7D -> 0xFB7A      // tcheh
        in 0xFB8A..0xFB8B -> 0xFB8A      // jeh
        in 0xFB92..0xFB95 -> 0xFB92      // gaf
        else -> -1
    }

    private fun arSize(c: Int): Int = when (c) {
        in 0xFE80..0xFEFC -> AR_SIZE[c - 0xFE80]
        in 0xFB8A..0xFB8B -> 2
        in 0xFB56..0xFB59, in 0xFB7A..0xFB7D, in 0xFB92..0xFB95 -> 4
        else -> 0
    }

    /**
     * M810: the sides on which an Arabic glyph connects to its neighbour cell — bit 0 = to the cell
     * on the right (the preceding letter; final and medial forms), bit 1 = to the cell on the left
     * (the following letter; initial and medial forms). The overlay uses it to place the glyph in
     * its cell so that the connecting strokes of neighbouring cells meet.
     */
    fun arabicJoin(ch: Char): Int {
        val c = ch.code
        if (c == 0x0640) return 3            // tatweel
        val s = arStart(c)
        if (s < 0) return 0
        return when (c - s) { 1 -> 1; 2 -> 2; 3 -> 3; else -> 0 }
    }

    /**
     * M810 — contextual forms on the fixed grid, in place. [row] holds the cells of one row in
     * display order (index 0 = the leftmost cell), i.e. the cell to the RIGHT is the preceding letter.
     *
     * The broadcaster transmits positional glyphs, but the teletext repertoire is smaller than
     * Unicode's: one glyph serves as isolated and final form (beh, dal, waw…), one as initial and
     * medial form (seen, sheen, sad, dad, tah, zah…). Unicode has a code point for each, so the form
     * is completed from the neighbours — the glyph that was transmitted is never contradicted:
     *  A. isolated → final and initial → medial, when the cell on the right carries a glyph that
     *     connects to the left (an initial or medial form, tatweel);
     *  B. seen, sheen, sad, dad, tah, zah have no isolated/final glyph in G0 or G2 at all: their
     *     initial/medial glyph becomes isolated/final when the cell on the left cannot take the
     *     connection (not an Arabic letter).
     * Nothing is reordered.
     */
    fun shapeArabic(row: CharArray) {
        var prev = ' '                       // the transmitted glyph of the cell on the left
        for (i in row.indices) {
            val cur = row[i]
            val c = cur.code
            val s = arStart(c)
            if (s >= 0) {
                val size = arSize(c)
                var form = c - s
                val right = if (i + 1 < row.size) row[i + 1] else ' '
                if ((arabicJoin(right) and 2) != 0) {
                    if (form == 0 && size >= 2) form = 1 else if (form == 2) form = 3
                }
                if (s in 0xFEB1..0xFEC5 && form >= 2) {
                    val p = prev.code
                    // a letter takes the connection unless it is itself the start of a joined group
                    val takes = p == 0x0640 || (arSize(p) >= 2 && p - arStart(p) != 2)
                    if (!takes) form -= 2
                }
                row[i] = (s + form).toChar()
            }
            prev = cur
        }
    }

    fun g0(c: Int, set: Int): Char {
        if (c < 0x20 || c > 0x7F) return ' '
        if (c == 0x7F) return '█'
        val r = resolve(set)
        if (r < 100) {
            val idx = POS.indexOf(c)
            if (idx >= 0) return NATIONAL[r][idx]
            return c.toChar()
        }
        return when (r) {
            G_CYR_RUSSIAN -> nonLatin(c, CYR_RU_UP, CYR_RU_LO, 'ы')
            G_CYR_UKRAINIAN -> nonLatin(c, CYR_UA_UP, CYR_UA_LO, 'ї')
            G_CYR_SERBIAN -> nonLatin(c, CYR_SR_UP, CYR_SR_LO, null)
            G_GREEK -> when (c) {
                0x3C -> '«'; 0x3E -> '»'
                else -> nonLatin(c, GREEK_UP, GREEK_LO, null)
            }
            G_HEBREW -> when {
                c in 0x60..0x7A -> HEBREW_LO[c - 0x60]
                else -> { val idx = POS.indexOf(c); if (idx >= 0) NATIONAL[L_ENGLISH][idx] else c.toChar() }
            }
            G_ARABIC -> ARABIC_G0[c - 0x20]      // M810
            else -> c.toChar()
        }
    }

    private fun nonLatin(c: Int, up: String, lo: String, amp: Char?): Char = when {
        c == 0x26 && amp != null -> amp
        c in 0x40..0x5F -> up.getOrElse(c - 0x40) { c.toChar() }
        c in 0x60..0x7E -> lo.getOrElse(c - 0x60) { c.toChar() }
        else -> c.toChar()
    }
}
