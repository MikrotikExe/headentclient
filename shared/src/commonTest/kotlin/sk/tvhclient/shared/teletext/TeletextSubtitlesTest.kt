package sk.tvhclient.shared.teletext

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M808: teletext subtitles — the decoder hands a subtitle page (header bit C6) over at the end of
 * the PES packet that changed it, and [TeletextSubtitles] turns it into the lines to draw. The test
 * builds real teletext packets (Hamming 8/4 addresses, odd parity, EN 300 472 data units).
 */
class TeletextSubtitlesTest {

    // ---- a tiny teletext encoder ----

    private fun ham(v: Int): Int {
        val d1 = v and 1; val d2 = (v shr 1) and 1; val d3 = (v shr 2) and 1; val d4 = (v shr 3) and 1
        val p1 = 1 xor d1 xor d3 xor d4
        val p2 = 1 xor d1 xor d2 xor d4
        val p3 = 1 xor d1 xor d2 xor d3
        val p4 = 1 xor p1 xor d1 xor p2 xor d2 xor p3 xor d3 xor d4
        return p1 or (d1 shl 1) or (p2 shl 2) or (d2 shl 3) or (p3 shl 4) or (d3 shl 5) or (p4 shl 6) or (d4 shl 7)
    }

    private fun odd(c: Int): Int = if ((c and 0x7F).countOneBits() and 1 == 1) c and 0x7F else (c and 0x7F) or 0x80

    private fun rev(v: Int): Int {
        var x = v; var r = 0
        for (i in 0 until 8) { r = (r shl 1) or (x and 1); x = x shr 1 }
        return r
    }

    /** One data unit: 42 bytes of a teletext packet (as decoded values) wrapped for the PES payload. */
    private fun unit(d: IntArray): ByteArray {
        val out = ByteArray(46)
        out[0] = 0x02; out[1] = 0x2C; out[2] = 0xE0.toByte(); out[3] = 0xE4.toByte()
        for (i in 0 until 42) out[4 + i] = rev(d[i]).toByte()
        return out
    }

    private fun address(mag: Int, packet: Int): Pair<Int, Int> =
        ham((mag and 7) or ((packet and 1) shl 3)) to ham(packet shr 1)

    /** A page header: [page] hex (0x888), [subtitle] = C6, [erase] = C4, Czech/Slovak national option. */
    private fun header(page: Int, subtitle: Boolean = true, erase: Boolean = true, inhibit: Boolean = false): ByteArray {
        val d = IntArray(42)
        val (a, b) = address(page shr 8, 0)
        d[0] = a; d[1] = b
        d[2] = ham(page and 0xF)
        d[3] = ham((page shr 4) and 0xF)
        d[4] = ham(0)
        d[5] = ham(if (erase) 0x8 else 0)
        d[6] = ham(0)
        d[7] = ham(if (subtitle) 0x8 else 0)
        d[8] = ham(if (inhibit) 0x8 else 0)
        d[9] = ham(0x6)   // C12 C13 = 1, C14 = 0 -> Czech / Slovak
        for (i in 10 until 42) d[i] = odd(0x20)
        return unit(d)
    }

    private fun row(mag: Int, packet: Int, cells: IntArray): ByteArray {
        val d = IntArray(42)
        val (a, b) = address(mag, packet)
        d[0] = a; d[1] = b
        for (i in 0 until 40) d[2 + i] = odd(if (i < cells.size) cells[i] else 0x20)
        return unit(d)
    }

    /** Row content: [lead] spaces, then the given codes / text pieces. */
    private fun cells(lead: Int, vararg parts: Any): IntArray {
        val l = ArrayList<Int>()
        repeat(lead) { l.add(0x20) }
        for (p in parts) when (p) {
            is Int -> l.add(p)
            is String -> for (c in p) l.add(c.code)
        }
        return l.toIntArray()
    }

    private fun boxed(text: String, lead: Int = 8) = cells(lead, 0x0B, 0x0B, text, 0x0A, 0x0A)

    private fun pes(vararg units: ByteArray): ByteArray {
        var out = byteArrayOf(0x10)
        for (u in units) out += u
        return out
    }

    private class Rig {
        val decoder = TeletextDecoder()
        val cues = ArrayList<TeletextSubtitles.Cue>()
        val pages = ArrayList<TeletextDecoder.Page>()
        var committed = 0
        init {
            decoder.onSubtitlePage = { pg -> pages.add(pg); cues.add(TeletextSubtitles.extract(pg)) }
            decoder.onPageUpdated = { committed++ }
        }
    }

    // ---- the decoder ----

    @Test fun subtitlePageIsHandedOverAtTheEndOfItsPes() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888), row(8, 20, boxed("Dobry den")), row(8, 22, boxed("Ako sa mas?"))))
        assertEquals(1, r.cues.size)
        assertEquals(0, r.committed, "the page is not complete yet (no next header)")
        assertEquals(0x888, r.cues[0].page)
        assertTrue(r.pages[0].isSubtitle)
        assertEquals("Dobry den\nAko sa mas?", r.cues[0].text)
        assertEquals(listOf(20, 22), r.cues[0].lines.map { it.row })
    }

    @Test fun erasedPageGivesAnEmptyCue() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888), row(8, 22, boxed("Text"))))
        r.decoder.feedPes(pes(header(0x888)))
        assertEquals(2, r.cues.size)
        assertEquals("Text", r.cues[0].text)
        assertTrue(r.cues[1].isEmpty)
    }

    @Test fun ordinaryPageIsNotASubtitle() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x100, subtitle = false), row(1, 5, cells(0, "Spravy"))))
        r.decoder.feedPes(pes(header(0x101, subtitle = false)))
        assertEquals(0, r.cues.size)
        assertEquals(1, r.committed)
    }

    @Test fun pageClosedInsideThePesIsHandedOverOnce() {
        val r = Rig()
        // the subtitle page and the header of the next page of the magazine in one PES packet
        r.decoder.feedPes(pes(header(0x888), row(8, 22, boxed("Raz")), header(0x8FF, subtitle = false)))
        assertEquals(1, r.cues.size)
        assertEquals("Raz", r.cues[0].text)
        assertEquals(1, r.committed)
    }

    @Test fun rowsArrivingInTheNextPesUpdateTheCue() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888), row(8, 20, boxed("Prvy"))))
        r.decoder.feedPes(pes(row(8, 22, boxed("Druhy"))))
        assertEquals(2, r.cues.size)
        assertEquals("Prvy", r.cues[0].text)
        assertEquals("Prvy\nDruhy", r.cues[1].text)
        r.decoder.feedPes(pes(row(1, 3, cells(0, "x"))))   // nothing of the page changed
        assertEquals(2, r.cues.size)
    }

    @Test fun updateWithoutEraseKeepsTheStoredRows() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888), row(8, 20, boxed("Hore")), header(0x8FF, subtitle = false)))
        r.decoder.feedPes(pes(header(0x888, erase = false), row(8, 22, boxed("Dole"))))
        assertEquals("Hore\nDole", r.cues.last().text)
    }

    // ---- the extraction ----

    @Test fun onlyBoxedTextCounts() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888),
            row(8, 1, cells(0, "888 TITULKY")),                                   // outside any box
            row(8, 22, cells(2, "mimo", 0x0B, 0x0B, "v boxe", 0x0A, 0x0A, "za"))))
        assertEquals("v boxe", r.cues[0].text)
    }

    @Test fun pageWithoutAnyBoxShowsItsRows() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888), row(8, 21, cells(5, "Bez boxu"))))
        assertEquals("Bez boxu", r.cues[0].text)
    }

    @Test fun coloursSplitTheLineIntoSegments() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888),
            row(8, 22, cells(4, 0x0B, 0x0B, 0x03, "Zlta", 0x06, "a cyan", 0x0A, 0x0A))))
        val segs = r.cues[0].lines[0].segments
        assertEquals(listOf("Zlta ", "a cyan"), segs.map { it.text })
        assertEquals(listOf(3, 6), segs.map { it.fg })
    }

    @Test fun blackTextBecomesWhiteAndMosaicIsDropped() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888),
            row(8, 22, cells(4, 0x0B, 0x0B, 0x00, "Cierna", 0x13, "##", 0x0A, 0x0A))))
        val line = r.cues[0].lines[0]
        assertEquals("Cierna", line.text)
        assertEquals(listOf(7), line.segments.map { it.fg })
    }

    @Test fun doubleHeightRowHidesTheRowBelow() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888),
            row(8, 20, cells(6, 0x0D, 0x0B, 0x0B, "Velke", 0x0A, 0x0A)),
            row(8, 21, cells(6, 0x0B, 0x0B, "Skryte", 0x0A, 0x0A)),
            row(8, 22, cells(6, 0x0D, 0x0B, 0x0B, "Dalsie", 0x0A, 0x0A))))
        val lines = r.cues[0].lines
        assertEquals(listOf("Velke", "Dalsie"), lines.map { it.text })
        assertTrue(lines.all { it.doubleHeight })
    }

    @Test fun nationalCharactersFollowTheHeader() {
        val r = Rig()
        // Czech / Slovak subset: 0x7B = á, 0x40 = č, 0x7E = š
        r.decoder.feedPes(pes(header(0x888), row(8, 22, cells(8, 0x0B, 0x0B, "M", 0x7B, 0x7E, " ", 0x40, "as", 0x0A, 0x0A))))
        assertEquals("Máš čas", r.cues[0].text)
    }

    @Test fun inhibitedPageIsEmpty() {
        val r = Rig()
        r.decoder.feedPes(pes(header(0x888, inhibit = true), row(8, 22, boxed("Nie"))))
        assertTrue(r.cues[0].isEmpty)
    }

    // ---- helpers ----

    @Test fun pageNumbers() {
        assertTrue(TeletextSubtitles.isSubtitlePageNumber(0x888))
        assertTrue(TeletextSubtitles.isSubtitlePageNumber(0x150))
        assertTrue(!TeletextSubtitles.isSubtitlePageNumber(0x8FF))
        assertTrue(!TeletextSubtitles.isSubtitlePageNumber(0x1A0))
        assertTrue(!TeletextSubtitles.isSubtitlePageNumber(0x099))
        assertEquals("888", TeletextSubtitles.pageLabel(0x888))
        assertEquals(listOf(0x888, 0x150, 0x777), TeletextSubtitles.sortPages(listOf(0x777, 0x888, 0x150, 0x777)))
    }

    @Test fun targetTime() {
        val origin = 1_000_000L
        // a sane teletext pts is used as it is
        assertEquals(2000L, TeletextSubtitles.targetMs(origin + 180_000L, origin + 200_000L, origin))
        // no pts, or one far from the picture: the picture's pts
        assertEquals(1000L, TeletextSubtitles.targetMs(null, origin + 90_000L, origin))
        assertEquals(1000L, TeletextSubtitles.targetMs(origin + 90_000_000L, origin + 90_000L, origin))
        assertEquals(1000L, TeletextSubtitles.targetMs(5L, origin + 90_000L, origin))
        // no reference yet: the teletext pts alone
        assertEquals(3000L, TeletextSubtitles.targetMs(origin + 270_000L, null, origin))
        // nothing to time it by
        assertEquals(TeletextSubtitles.NO_TIME, TeletextSubtitles.targetMs(null, null, origin))
        assertEquals(TeletextSubtitles.NO_TIME, TeletextSubtitles.targetMs(origin, origin, null))
    }
}
