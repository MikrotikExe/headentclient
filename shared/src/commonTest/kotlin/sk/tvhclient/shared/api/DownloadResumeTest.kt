package sk.tvhclient.shared.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Issue #110: downloading again over a complete file must not destroy it. */
class DownloadResumeTest {
    @Test
    fun aCompleteFileIsAskedForItsLastByte() {
        val size = 3_000_000_000L
        assertEquals(size - 1, DownloadResume.offset(size))
    }

    @Test
    fun nothingOnTheDiskStartsFromTheBeginning() {
        assertEquals(0L, DownloadResume.offset(0))
        assertEquals(0L, DownloadResume.offset(1))
    }

    @Test
    fun theServersShortPageNeverReplacesTheFile() {
        assertFalse(DownloadResume.mayRestart(3_000_000L, "text/html; charset=UTF-8", 137))
        assertFalse(DownloadResume.mayRestart(100L, "text/html", 137))
        assertFalse(DownloadResume.mayRestart(3_000_000L, null, 137))
    }

    @Test
    fun aWebPageIsNotARecordingOnAFirstDownloadEither() {
        assertFalse(DownloadResume.mayRestart(0L, "text/html", 137))
        assertFalse(DownloadResume.mayRestart(0L, "Text/HTML; charset=UTF-8", null))
    }

    @Test
    fun aServerWithoutRangesMaySendTheWholeFileAgain() {
        assertTrue(DownloadResume.mayRestart(1_000L, "video/mp2t", 5_000L))
        assertTrue(DownloadResume.mayRestart(1_000L, "application/octet-stream", null))
        assertTrue(DownloadResume.mayRestart(0L, "video/mp2t", 10L))
    }
}
