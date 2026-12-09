package sk.tvhclient.shared.teletext

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * M810: Arabic teletext (EN 300 706 Arabic G0/G2). The rows below are built the way a broadcaster
 * transmits them: in visual order (column 0 = the leftmost cell, so a word is stored last letter
 * first) and as positional glyphs.
 */
class TeletextArabicTest {
    private val arabic = 0x47          // region 8, national option 7: Arabic G0 + Arabic G2
    private val arabicHebrewRegion = 0x57

    /** A 40-byte row of spaces with [codes] written from column [col]. */
    private fun row(col: Int, vararg codes: Int): ByteArray {
        val r = ByteArray(40) { 0x20 }
        for (i in codes.indices) r[col + i] = codes[i].toByte()
        return r
    }

    private fun text(cells: Array<TeletextCell>, col: Int, n: Int): String =
        CharArray(n) { cells[col + it].ch }.concatToString()

    private fun render(row: ByteArray, set: Int = arabic, g2: ByteArray? = null, second: Int = -1) =
        TeletextRenderer.renderRow(row, set, false, g2, second)

    // ------------------------------------------------------------------ mapping

    @Test fun g0MapsToPresentationForms() {
        for (set in intArrayOf(arabic, arabicHebrewRegion)) {
            assertEquals('\uFE8D', TeletextCharset.g0(0x47, set))   // alef, isolated
            assertEquals('\uFE8E', TeletextCharset.g0(0x46, set))   // alef, final
            assertEquals('\uFE91', TeletextCharset.g0(0x48, set))   // beh, initial
            assertEquals('\uFE92', TeletextCharset.g0(0x42, set))   // beh, medial
            assertEquals('\uFE8F', TeletextCharset.g0(0x43, set))   // beh, isolated
            assertEquals('\uFEB3', TeletextCharset.g0(0x53, set))   // seen, initial
            assertEquals('\uFEDF', TeletextCharset.g0(0x64, set))   // lam, initial
            assertEquals('\uFEFB', TeletextCharset.g0(0x7E, set))   // lam-alef
            assertEquals('\u0640', TeletextCharset.g0(0x60, set))   // tatweel
            assertEquals('\u061F', TeletextCharset.g0(0x3F, set))   // Arabic question mark
            assertEquals('\u060C', TeletextCharset.g0(0x2C, set))   // Arabic comma
            assertEquals(')', TeletextCharset.g0(0x28, set))        // drawn mirrored in the code chart
            assertEquals('(', TeletextCharset.g0(0x29, set))
            assertEquals('#', TeletextCharset.g0(0x5F, set))
            assertEquals('█', TeletextCharset.g0(0x7F, set))
            // every letter position holds an Arabic glyph
            for (c in 0x40..0x7E) if (c != 0x5F) assertTrue(TeletextCharset.isArabic(TeletextCharset.g0(c, set)), "code $c")
        }
    }

    @Test fun g2MapsLettersDigitsAndLatin() {
        assertEquals('\uFEC9', TeletextCharset.arabicG2(0x21))   // ain, isolated
        assertEquals('\uFE83', TeletextCharset.arabicG2(0x23))   // alef with hamza above
        assertEquals('\uFEEA', TeletextCharset.arabicG2(0x3E))   // heh, final
        assertEquals('\uFECA', TeletextCharset.arabicG2(0x5F))   // ain, final
        assertEquals('\u0660', TeletextCharset.arabicG2(0x30))   // Arabic-Indic digits
        assertEquals('\u0669', TeletextCharset.arabicG2(0x39))
        assertEquals('A', TeletextCharset.arabicG2(0x41))
        assertEquals('z', TeletextCharset.arabicG2(0x7A))
        assertEquals('é', TeletextCharset.arabicG2(0x60))
        assertEquals(' ', TeletextCharset.arabicG2(0x20))
    }

    @Test fun otherDesignationsAreUntouched() {
        assertEquals('A', TeletextCharset.g0(0x41, 0x40))        // region 8, English
        assertEquals('é', TeletextCharset.g0(0x23, 0x44))        // region 8, French
        assertEquals('א', TeletextCharset.g0(0x60, 0x55))        // region 10, Hebrew
        assertEquals('A', TeletextCharset.g0(0x41, 0x07))        // C12–C14 = 111 without a region: Latin
        assertFalse(TeletextCharset.isArabicG0(0x07))
        assertFalse(TeletextCharset.isArabicG0(0x55))
        assertTrue(TeletextCharset.hasArabicG2(0x40))
        assertTrue(TeletextCharset.hasArabicG2(0x55))
        assertFalse(TeletextCharset.hasArabicG2(0x06))
        // ESC does nothing on a Latin page
        val cells = render(row(0, 0x41, 0x1B, 0x42), set = 0x06, second = arabic)
        assertEquals("A B", text(cells, 0, 3))
    }

    // ------------------------------------------------------------------ order

    @Test fun cellsKeepTheTransmittedVisualOrder() {
        // "kitab" (book): kaf, teh, alef, beh — transmitted right to left: beh, alef, teh, kaf
        val cells = render(row(10, 0x43, 0x46, 0x44, 0x63))
        assertEquals("\uFE8F\uFE8E\uFE98\uFEDB", text(cells, 10, 4))
        // read from the right it is the word in logical order: kaf initial, teh medial, alef final, beh
        assertEquals("\uFEDB\uFE98\uFE8E\uFE8F", text(cells, 10, 4).reversed())
        assertEquals(' ', cells[9].ch)
        assertEquals(' ', cells[14].ch)
        assertEquals(40, cells.size)
    }

    // ------------------------------------------------------------------ shaping

    @Test fun isolatedGlyphBecomesFinalAfterAJoiningLetter() {
        // "kutub" (books): kaf, teh, beh. Teletext has one beh glyph for isolated and final.
        val cells = render(row(0, 0x43, 0x44, 0x63))
        assertEquals("\uFE90\uFE98\uFEDB", text(cells, 0, 3))
        // "kitab": beh follows alef, which does not join to the left -> it stays isolated
        assertEquals('\uFE8F', render(row(0, 0x43, 0x46, 0x44, 0x63))[0].ch)
    }

    @Test fun realisticPhrase() {
        // "as-salam" (peace): alef, lam, seen, lam, alef, meem
        // transmitted: meem isolated, alef final, lam medial, seen, lam initial, alef isolated
        val word = intArrayOf(0x7B, 0x46, 0x78, 0x53, 0x64, 0x47)
        // followed by a space and a second word, "kitab"
        val cells = render(row(3, *word, 0x20, 0x43, 0x46, 0x44, 0x63))
        // seen has a single glyph (initial); between two joining letters it becomes medial
        assertEquals("\uFEE1\uFE8E\uFEE0\uFEB4\uFEDF\uFE8D", text(cells, 3, 6))
        assertEquals(" \uFE8F\uFE8E\uFE98\uFEDB", text(cells, 9, 5))
    }

    @Test fun lettersWithoutAnIsolatedGlyph() {
        // "dars" (lesson): dal, reh, seen -> transmitted seen, reh, dal. Reh does not join to the
        // left and nothing follows the seen: isolated form.
        assertEquals("\uFEB1\uFEAD\uFEA9", text(render(row(0, 0x53, 0x51, 0x4F)), 0, 3))
        // "shams" (sun): sheen, meem, seen -> transmitted seen, meem medial, sheen
        // the last seen is final, the first sheen stays initial
        assertEquals("\uFEB2\uFEE4\uFEB7", text(render(row(0, 0x53, 0x7A, 0x54)), 0, 3))
        // "sadd" (dam): seen, dal -> transmitted dal, seen: seen stays initial, dal becomes final
        assertEquals("\uFEAA\uFEB3", text(render(row(0, 0x4F, 0x53)), 0, 2))
        // in the first column there is no cell on the left at all
        assertEquals('\uFEB1', render(row(0, 0x53))[0].ch)
    }

    @Test fun shapingLeavesOtherCharactersAlone() {
        val chars = "AB 12 \u0661\u0662 א".toCharArray()
        val copy = chars.copyOf()
        TeletextCharset.shapeArabic(chars)
        assertEquals(copy.concatToString(), chars.concatToString())
    }

    @Test fun joinSidesForTheOverlay() {
        assertEquals(0, TeletextCharset.arabicJoin('\uFE8F'))   // isolated
        assertEquals(1, TeletextCharset.arabicJoin('\uFE90'))   // final: connects to the right cell
        assertEquals(2, TeletextCharset.arabicJoin('\uFE91'))   // initial: connects to the left cell
        assertEquals(3, TeletextCharset.arabicJoin('\uFE92'))   // medial
        assertEquals(1, TeletextCharset.arabicJoin('\uFE8E'))   // alef final
        assertEquals(3, TeletextCharset.arabicJoin('\u0640'))   // tatweel
        assertEquals(2, TeletextCharset.arabicJoin('\uFB58'))   // peh initial
        assertEquals(0, TeletextCharset.arabicJoin('\uFE80'))   // hamza
        assertEquals(0, TeletextCharset.arabicJoin('A'))
        assertEquals(0, TeletextCharset.arabicJoin('\u0663'))
        assertEquals(1, TeletextCharset.arabicJoin('\uFEFC'))   // lam-alef final (the last block)
    }

    // ------------------------------------------------------------------ digits

    @Test fun digitsStayInPlace() {
        // "2024" next to an Arabic word: digits are G0 0x30..0x39 and are transmitted left to right
        val cells = render(row(0, 0x32, 0x30, 0x32, 0x34, 0x20, 0x43, 0x46, 0x44, 0x63))
        assertEquals("2024 \uFE8F\uFE8E\uFE98\uFEDB", text(cells, 0, 9))
        // Arabic-Indic digits come from G2 (X/26)
        val g2 = ByteArray(40)
        g2[20] = 0x31; g2[21] = 0x39
        val c2 = render(row(0, 0x47), g2 = g2)
        assertEquals("\u0661\u0669", text(c2, 20, 2))
        assertEquals('\uFE8D', c2[0].ch)
    }

    // ------------------------------------------------------------------ mixed Arabic / Latin

    @Test fun escSwitchesToTheLatinSet() {
        // ESC "TV" ESC, then an Arabic word. ESC is set-after and shown as a space.
        val r = row(0, 0x1B, 0x54, 0x56, 0x1B, 0x43, 0x46, 0x44, 0x63)
        val cells = render(r)
        assertEquals(" TV \uFE8F\uFE8E\uFE98\uFEDB", text(cells, 0, 8))
        // the same codes without ESC are Arabic letters (sheen, dad)
        val plain = render(row(0, 0x54, 0x56))
        assertTrue(text(plain, 0, 2).all { TeletextCharset.isArabic(it) })
        // a designated second G0 set wins over the fallback: 0x04 = French, 0x23 -> é
        assertEquals('é', render(row(0, 0x1B, 0x23), second = 0x04)[1].ch)
        assertEquals('£', render(row(0, 0x1B, 0x23))[1].ch)
    }

    @Test fun latinFromG2OnAnArabicPage() {
        val g2 = ByteArray(40)
        g2[0] = 0x54; g2[1] = 0x56                           // "TV" from the Arabic G2 set
        val cells = render(row(3, 0x43, 0x46, 0x44, 0x63), g2 = g2)
        assertEquals("TV \uFE8F\uFE8E\uFE98\uFEDB", text(cells, 0, 7))
        // G2 characters are not applied to designations with a G2 set that is not implemented
        // (MXT1: a Latin designation now takes them from the Latin G2 set — 0x54 = ™)
        val cyr = render(row(0, 0x41), set = 0x24, g2 = g2)
        assertEquals(TeletextCharset.g0(0x41, 0x24), cyr[0].ch)
        assertEquals(' ', cyr[1].ch)
        assertEquals('™', render(row(0, 0x41), set = 0x06, g2 = g2)[0].ch)
    }

    // ------------------------------------------------------------------ the whole decoder

    private fun rev(v: Int): Int {
        var x = v; var r = 0
        for (i in 0 until 8) { r = (r shl 1) or (x and 1); x = x shr 1 }
        return r
    }

    private fun ham8(v: Int): Int {
        val d1 = v and 1; val d2 = (v shr 1) and 1; val d3 = (v shr 2) and 1; val d4 = (v shr 3) and 1
        val p1 = 1 xor d1 xor d3 xor d4
        val p2 = 1 xor d1 xor d2 xor d4
        val p3 = 1 xor d1 xor d2 xor d3
        val p4 = 1 xor p1 xor d1 xor p2 xor d2 xor p3 xor d3 xor d4
        return p1 or (d1 shl 1) or (p2 shl 2) or (d2 shl 3) or (p3 shl 4) or (d3 shl 5) or (p4 shl 6) or (d4 shl 7)
    }

    private fun odd(v: Int): Int = if (v.countOneBits() and 1 == 1) v else v or 0x80

    /** Hamming 24/18: 18 data bits -> 3 bytes (check bits at positions 1, 2, 4, 8, 16, parity at 24). */
    private fun ham24(data: Int): IntArray {
        var t = 0; var n = 0
        for (pos in 1..23) {
            if (pos == 1 || pos == 2 || pos == 4 || pos == 8 || pos == 16) continue
            t = t or (((data shr n) and 1) shl (pos - 1)); n++
        }
        for (k in 0 until 5) {
            var c = 1
            for (pos in 1..23) if ((pos and (1 shl k)) != 0 && ((t shr (pos - 1)) and 1) == 1) c = c xor 1
            t = t or (c shl ((1 shl k) - 1))
        }
        if (t.countOneBits() and 1 == 0) t = t or (1 shl 23)
        return intArrayOf(t and 0xFF, (t shr 8) and 0xFF, (t shr 16) and 0xFF)
    }

    private fun triplet(addr: Int, mode: Int, data: Int): Int = addr or (mode shl 6) or (data shl 11)

    /** One data unit (46 B) for magazine [mag], packet [packet] with 40 payload bytes. */
    private fun unit(mag: Int, packet: Int, payload: IntArray): ByteArray {
        val u = ByteArray(46)
        u[0] = 0x02; u[1] = 0x2C; u[2] = 0xE7.toByte(); u[3] = 0xE4.toByte()
        u[4] = rev(ham8((mag and 7) or ((packet and 1) shl 3))).toByte()
        u[5] = rev(ham8(packet shr 1)).toByte()
        for (i in 0 until 40) u[6 + i] = rev(payload[i]).toByte()
        return u
    }

    private fun headerUnit(mag: Int, tens: Int, units: Int, natOpt: Int): ByteArray {
        val p = IntArray(40) { odd(0x20) }
        val c1214 = (((natOpt shr 2) and 1) shl 1) or (((natOpt shr 1) and 1) shl 2) or ((natOpt and 1) shl 3)
        val h = intArrayOf(units, tens, 0, 0x8, 0, 0, 0, c1214)   // subpage 0, C4 erase
        for (i in 0 until 8) p[i] = ham8(h[i])
        return unit(mag, 0, p)
    }

    private fun textUnit(mag: Int, packet: Int, row: ByteArray): ByteArray =
        unit(mag, packet, IntArray(40) { odd(row[it].toInt() and 0x7F) })

    private fun tripletUnit(mag: Int, packet: Int, designation: Int, triplets: IntArray): ByteArray {
        val p = IntArray(40)
        p[0] = ham8(designation)
        for (k in 0 until 13) {
            val b = ham24(if (k < triplets.size) triplets[k] else triplet(63, 0x1F, 0x7F))
            p[1 + k * 3] = b[0]; p[2 + k * 3] = b[1]; p[3 + k * 3] = b[2]
        }
        return unit(mag, packet, p)
    }

    private fun pes(vararg units: ByteArray): ByteArray {
        var out = byteArrayOf(0x10)
        for (u in units) out += u
        return out
    }

    @Test fun decoderSelectsArabicAndAppliesX26() {
        val dec = TeletextDecoder()
        // "wajh" (face): waw, jeem, heh -> transmitted heh final, jeem initial, waw.
        // Heh final exists only in G2: the Level 1 cell holds a space, X/26 addresses G2 0x3E to it.
        val row1 = row(5, 0x20, 0x4C, 0x68)
        dec.feedPes(pes(
            // M/29/0: default set 0x47 (bits 8–14), second G0 set 0x00 = English (bits 15–21)
            tripletUnit(1, 29, 0, intArrayOf(0x47 shl 7, 0)),
            headerUnit(1, 0, 0, natOpt = 7),
            tripletUnit(1, 26, 0, intArrayOf(triplet(41, 0x04, 0), triplet(5, 0x0F, 0x3E))),
            textUnit(1, 1, row1),
            textUnit(1, 2, row(0, 0x1B, 0x4F, 0x4B, 0x1B, 0x47)),
            headerUnit(1, 0, 1, natOpt = 7)      // the next page commits page 100
        ))
        val page = assertNotNull(dec.page(0x100))
        assertEquals(0x47, page.charset)
        assertEquals(0, page.secondSet)
        val cells = TeletextRenderer.render(page)
        val r1 = assertNotNull(cells[1])
        // heh final comes from G2; waw opens the word (nothing on its right) and stays isolated
        assertEquals("\uFEEA\uFE9F\uFEED", text(r1, 5, 3))
        val r2 = assertNotNull(cells[2])
        assertEquals(" OK \uFE8D", text(r2, 0, 5))
    }

    @Test fun headerBitsAloneStayLatin() {
        // C12–C14 = 111 without X/28 or M/29 is not an Arabic designation in table 32
        val dec = TeletextDecoder()
        dec.feedPes(pes(
            headerUnit(1, 0, 0, natOpt = 7),
            textUnit(1, 1, row(0, 0x41, 0x42)),
            headerUnit(1, 0, 1, natOpt = 7)
        ))
        val page = assertNotNull(dec.page(0x100))
        assertEquals(7, page.charset)
        assertEquals("AB", text(assertNotNull(TeletextRenderer.render(page)[1]), 0, 2))
    }
}
