package sk.tvhclient.shared.teletext

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Issue #106: a PMT section longer than one TS packet. */
class TeletextTsTapTest {
    private val pmtPid = 0x100
    private val ttxPid = 0x1FF0

    private fun packet(pid: Int, pusi: Boolean, cc: Int, payload: ByteArray): ByteArray {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47
        p[1] = (((if (pusi) 0x40 else 0) or (pid shr 8)) and 0xFF).toByte()
        p[2] = (pid and 0xFF).toByte()
        p[3] = (0x10 or (cc and 0x0F)).toByte()
        payload.copyInto(p, 4)
        return p
    }

    private fun pat(): ByteArray {
        val s = byteArrayOf(0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, (0xE0 or (pmtPid shr 8)).toByte(), (pmtPid and 0xFF).toByte(), 0, 0, 0, 0)
        return packet(0, true, 0, byteArrayOf(0) + s)
    }

    /** A PMT with [audio] audio streams (each with a [pad] bytes long descriptor) and teletext last. */
    private fun pmtSection(audio: Int, pad: Int): ByteArray {
        val es = ArrayList<Byte>()
        repeat(audio) { i ->
            val pid = 0x200 + i
            es += 0x04; es += (0xE0 or (pid shr 8)).toByte(); es += (pid and 0xFF).toByte()
            es += (0xF0 or ((pad + 2) shr 8)).toByte(); es += ((pad + 2) and 0xFF).toByte()
            es += 0x0A; es += pad.toByte(); repeat(pad) { es += 0x20 }
        }
        es += 0x06; es += (0xE0 or (ttxPid shr 8)).toByte(); es += (ttxPid and 0xFF).toByte()
        es += 0xF0.toByte(); es += 0x07
        es += 0x56; es += 0x05; es += 0x73; es += 0x6C; es += 0x6B; es += 0x09; es += 0x00
        val len = 9 + es.size + 4
        val head = byteArrayOf(0x02, (0xB0 or (len shr 8)).toByte(), (len and 0xFF).toByte(), 0x00, 0x01, 0xC1.toByte(),
            0x00, 0x00, 0xE1.toByte(), 0x00, 0xF0.toByte(), 0x00)
        return head + es.toByteArray() + byteArrayOf(0, 0, 0, 0)
    }

    private fun packets(section: ByteArray, firstCc: Int = 0): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val first = byteArrayOf(0) + section.copyOfRange(0, minOf(183, section.size))
        out += packet(pmtPid, true, firstCc, first)
        var at = 183
        var cc = firstCc
        while (at < section.size) {
            cc = (cc + 1) and 0x0F
            out += packet(pmtPid, false, cc, section.copyOfRange(at, minOf(at + 184, section.size)))
            at += 184
        }
        return out
    }

    @Test
    fun aShortSectionIsRead() {
        val tap = TeletextTsTap(TeletextDecoder())
        tap.feed(pat())
        val sec = pmtSection(2, 4)
        assertTrue(sec.size <= 183)
        packets(sec).forEach { tap.feed(it) }
        assertTrue(tap.pmtSeen)
        assertEquals(ttxPid, tap.teletextPid)
    }

    @Test
    fun aSectionOverTwoPacketsIsRead() {
        val tap = TeletextTsTap(TeletextDecoder())
        tap.feed(pat())
        val sec = pmtSection(8, 20)
        assertTrue(sec.size > 183)
        val p = packets(sec)
        tap.feed(p[0])
        assertFalse(tap.pmtSeen)   // not decided on half a table
        tap.feed(p[0])             // a repeated packet changes nothing
        p.drop(1).forEach { tap.feed(it) }
        assertTrue(tap.pmtSeen)
        assertEquals(ttxPid, tap.teletextPid)
    }

    @Test
    fun aLostPacketWaitsForTheNextTable() {
        val tap = TeletextTsTap(TeletextDecoder())
        tap.feed(pat())
        val sec = pmtSection(16, 20)
        val p = packets(sec)
        assertTrue(p.size >= 3)
        tap.feed(p[0]); tap.feed(p[2])
        assertFalse(tap.pmtSeen)
        packets(sec, firstCc = 5).forEach { tap.feed(it) }
        assertTrue(tap.pmtSeen)
        assertEquals(ttxPid, tap.teletextPid)
    }
}
