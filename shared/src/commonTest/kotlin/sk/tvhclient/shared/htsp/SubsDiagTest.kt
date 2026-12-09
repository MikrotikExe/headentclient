package sk.tvhclient.shared.htsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** MXT3: the diagnostic lines about a channel's teletext / subtitle streams. */
class SubsDiagTest {
    @Test fun listsEveryFieldOfTheSubtitleStreams() {
        val streams = listOf<Any?>(
            mapOf("index" to 1L, "type" to "H264", "width" to 1920L),
            mapOf("index" to 3L, "type" to "TELETEXT", "language" to "cze"),
            mapOf("index" to 4L, "type" to "TEXTSUB", "language" to "cze"),
            mapOf("index" to 5L, "type" to "DVBSUB", "language" to "cze", "composition_id" to 1L, "ancillary_id" to 2L)
        )
        assertEquals(
            "TELETEXT idx=3 language=cze; TEXTSUB idx=4 language=cze; DVBSUB idx=5 ancillary_id=2 composition_id=1 language=cze",
            HtspSubscription.subtitleStreamsDiag(streams)
        )
        assertNull(HtspSubscription.subtitleStreamsDiag(listOf(mapOf("index" to 1L, "type" to "AAC"))))
    }

    @Test fun textSubSampleIsOneLine() {
        val b = "Šťastných\nnový rok\u0000".encodeToByteArray()
        assertEquals("Šťastných | nový rok\\0", HtspSubscription.textSubSample(b, 0, b.size))
        val pad = byteArrayOf(9, 9) + "ab".encodeToByteArray()
        assertEquals("ab", HtspSubscription.textSubSample(pad, 2, 2))
        assertEquals("abc…", HtspSubscription.textSubSample("abcdef".encodeToByteArray(), 0, 6, max = 3))
    }
}
