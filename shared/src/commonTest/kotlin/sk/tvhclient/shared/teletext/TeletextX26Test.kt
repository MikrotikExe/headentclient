package sk.tvhclient.shared.teletext

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * MXT1: X/26 "G0 character with diacritical mark" (modes 0x10–0x1F). Czech and Slovak teletext
 * sends the accented capitals this way: the Level 1 row holds "ZPRAVY", a triplet puts "Á" over
 * the A. The same characters must reach the page view and the teletext subtitles.
 */
class TeletextX26Test {
    private val czech = 6   // national option 6 (C12–C14 = 110), region 0: Czech/Slovak

    private fun row(col: Int, text: String): ByteArray {
        val r = ByteArray(40) { 0x20 }
        for (i in text.indices) r[col + i] = text[i].code.toByte()
        return r
    }

    private fun text(cells: Array<TeletextCell>, col: Int, n: Int): String =
        CharArray(n) { cells[col + it].ch }.concatToString()

    // ------------------------------------------------------------------ composition table

    @Test fun composesLatinLettersWithTheG2Diacritics() {
        assertEquals('Á', TeletextCharset.composed(2, 0x41))    // acute
        assertEquals('Č', TeletextCharset.composed(15, 0x43))   // caron
        assertEquals('ů', TeletextCharset.composed(10, 0x75))   // ring
        assertEquals('Ů', TeletextCharset.composed(10, 0x55))
        assertEquals('Ř', TeletextCharset.composed(15, 0x52))
        assertEquals('Ď', TeletextCharset.composed(15, 0x44))
        assertEquals('ľ', TeletextCharset.composed(15, 0x6C))
        assertEquals('Ô', TeletextCharset.composed(3, 0x4F))    // circumflex
        assertEquals('Ä', TeletextCharset.composed(8, 0x41))    // diaeresis
        assertEquals('Ő', TeletextCharset.composed(13, 0x4F))   // double acute
        assertEquals('Ą', TeletextCharset.composed(14, 0x41))   // ogonek
        assertEquals('Ç', TeletextCharset.composed(11, 0x43))   // cedilla
        assertEquals('Ż', TeletextCharset.composed(7, 0x5A))    // dot above
        assertEquals('È', TeletextCharset.composed(1, 0x45))    // grave
        assertEquals('Ñ', TeletextCharset.composed(4, 0x4E))    // tilde
        assertEquals('Ā', TeletextCharset.composed(5, 0x41))    // macron
        assertEquals('Ğ', TeletextCharset.composed(6, 0x47))    // breve
        // no diacritic = the basic Latin character, never the national one ("#" stays "#")
        assertEquals('A', TeletextCharset.composed(0, 0x41))
        assertEquals('#', TeletextCharset.composed(0, 0x23))
        assertEquals('@', TeletextCharset.composed(0, 0x2A))   // the table's exception
        // a combination Unicode has no single character for keeps the bare letter
        assertEquals('Q', TeletextCharset.composed(2, 0x51))
        assertEquals('A', TeletextCharset.composed(12, 0x41))
    }

    @Test fun latinG2Characters() {
        assertEquals('§', TeletextCharset.latinG2(0x27))
        assertEquals('©', TeletextCharset.latinG2(0x53))
        assertEquals('´', TeletextCharset.latinG2(0x42))
        assertEquals('ˇ', TeletextCharset.latinG2(0x4F))
        assertEquals('ß', TeletextCharset.latinG2(0x7B))
    }

    // ------------------------------------------------------------------ renderer

    @Test fun renderRowAppliesDiacriticsOnLatinSets() {
        val dia = CharArray(40)
        dia[3] = 'Á'
        val cells = TeletextRenderer.renderRow(row(0, "ZPRAVY"), czech, false, null, -1, dia)
        assertEquals("ZPRÁVY", text(cells, 0, 6))
        // without X/26 the row is unchanged, national characters included (0x7B = á in Czech)
        val plain = TeletextRenderer.renderRow(row(0, "ZPRAVY{"), czech, false)
        assertEquals("ZPRAVYá", text(plain, 0, 7))
        // a G2 character on a Latin page comes from the Latin G2 set
        val g2 = ByteArray(40)
        g2[0] = 0x53
        assertEquals('©', TeletextRenderer.renderRow(row(0, "C"), czech, false, g2)[0].ch)
        // a concealed cell stays hidden
        val hidden = TeletextRenderer.renderRow(byteArrayOf(0x18) + row(0, "ZPRAVY").copyOf(39), czech, false, null, -1, CharArray(40).also { it[4] = 'Á' })
        assertEquals(' ', hidden[4].ch)
        // a Cyrillic page does not take Latin diacritics
        val cyr = TeletextRenderer.renderRow(row(0, "A"), 0x24, false, null, -1, CharArray(40).also { it[0] = 'Á' })
        assertEquals(TeletextCharset.g0(0x41, 0x24), cyr[0].ch)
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

    private fun unit(mag: Int, packet: Int, payload: IntArray): ByteArray {
        val u = ByteArray(46)
        u[0] = 0x02; u[1] = 0x2C; u[2] = 0xE7.toByte(); u[3] = 0xE4.toByte()
        u[4] = rev(ham8((mag and 7) or ((packet and 1) shl 3))).toByte()
        u[5] = rev(ham8(packet shr 1)).toByte()
        for (i in 0 until 40) u[6 + i] = rev(payload[i]).toByte()
        return u
    }

    /** A page header; [subtitle] sets C6 (byte 6 bit 3 of the hamming nibbles). */
    private fun headerUnit(mag: Int, tens: Int, units: Int, natOpt: Int, subtitle: Boolean = false): ByteArray {
        val p = IntArray(40) { odd(0x20) }
        val c1214 = (((natOpt shr 2) and 1) shl 1) or (((natOpt shr 1) and 1) shl 2) or ((natOpt and 1) shl 3)
        val h = intArrayOf(units, tens, 0, 0x8, 0, if (subtitle) 0x8 else 0, 0, c1214)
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

    @Test fun decoderComposesAccentedCapitals() {
        val dec = TeletextDecoder()
        dec.feedPes(pes(
            headerUnit(1, 0, 0, natOpt = czech),
            tripletUnit(1, 26, 0, intArrayOf(
                triplet(41, 0x04, 0), triplet(3, 0x12, 0x41),     // row 1, column 3: A + acute
                triplet(42, 0x04, 0), triplet(0, 0x1F, 0x43),     // row 2, column 0: C + caron
                triplet(43, 0x04, 0), triplet(0, 0x1A, 0x75)      // row 3, column 0: u + ring
            )),
            textUnit(1, 1, row(0, "ZPRAVY")),
            textUnit(1, 2, row(0, "CT")),
            textUnit(1, 3, row(0, "ulice")),
            headerUnit(1, 0, 1, natOpt = czech)       // commits page 100
        ))
        val page = assertNotNull(dec.page(0x100))
        val cells = TeletextRenderer.render(page)
        assertEquals("ZPRÁVY", text(assertNotNull(cells[1]), 0, 6))
        assertEquals("ČT", text(assertNotNull(cells[2]), 0, 2))
        assertEquals("ůlice", text(assertNotNull(cells[3]), 0, 5))
    }

    /** A page header carrying [text] from column 8 (the header's display columns). */
    private fun headerUnitText(mag: Int, tens: Int, units: Int, natOpt: Int, text: String): ByteArray {
        val u = headerUnit(mag, tens, units, natOpt)
        for (i in text.indices) u[6 + 8 + i] = rev(odd(text[i].code and 0x7F)).toByte()
        return u
    }

    // MXC4: X/26 reaches the header row only through "address display row 0" (mode 0x07, address 63;
    // the row address group 40..63 means rows 24 and 1..23). The decoder applies it to row 0 of the
    // page like to any other row, and the teletext view draws a found page's own row 0 (columns
    // 8..31) — so a header without "Č" means the broadcaster sent no row-0 triplets for it.
    @Test fun headerRowTakesX26AddressedToRow0() {
        val dec = TeletextDecoder()
        dec.feedPes(pes(
            headerUnitText(1, 0, 0, natOpt = czech, text = "CT HD 100 Ct 10.12."),
            tripletUnit(1, 26, 0, intArrayOf(
                triplet(63, 0x07, 0),          // address display row 0
                triplet(8, 0x1F, 0x43),        // column 8: C + caron
                triplet(18, 0x1F, 0x43)        // column 18: C + caron
            )),
            headerUnit(1, 0, 1, natOpt = czech)       // commits page 100
        ))
        val page = assertNotNull(dec.page(0x100))
        val hdr = assertNotNull(TeletextRenderer.render(page)[0])
        assertEquals("ČT HD 100 Čt 10.12.", text(hdr, 8, 19))
    }

    @Test fun pageWithoutX26RendersAsBefore() {
        val dec = TeletextDecoder()
        dec.feedPes(pes(
            headerUnit(1, 0, 0, natOpt = czech),
            textUnit(1, 1, row(0, "POCASI ~")),        // 0x7E = š in the Czech option
            headerUnit(1, 0, 1, natOpt = czech)
        ))
        val page = assertNotNull(dec.page(0x100))
        assertNull(page.dia)
        assertNull(page.g2)
        assertEquals("POCASI š", text(assertNotNull(TeletextRenderer.render(page)[1]), 0, 8))
    }

    @Test fun subtitlesGetTheAccentsToo() {
        val dec = TeletextDecoder()
        val cues = ArrayList<TeletextSubtitles.Cue>()
        dec.onSubtitlePage = { cues.add(TeletextSubtitles.extract(it)) }
        // Start Box twice, then "S" + ť (0x5B) + "astn" + ý (0x5D) + "ch"; X/26 puts a caron on the S
        val r = ByteArray(40) { 0x20 }
        val codes = intArrayOf(0x0B, 0x0B, 0x53, 0x5B, 0x61, 0x73, 0x74, 0x6E, 0x5D, 0x63, 0x68, 0x0A)
        for (i in codes.indices) r[i] = codes[i].toByte()
        dec.feedPes(pes(
            headerUnit(8, 8, 8, natOpt = czech, subtitle = true),
            tripletUnit(8, 26, 0, intArrayOf(triplet(62, 0x04, 0), triplet(2, 0x1F, 0x53))),   // row 22
            textUnit(8, 22, r)
        ))
        val cue = cues.last { !it.isEmpty }
        assertEquals(0x888, cue.page)
        assertEquals("Šťastných", cue.text)
    }
}
