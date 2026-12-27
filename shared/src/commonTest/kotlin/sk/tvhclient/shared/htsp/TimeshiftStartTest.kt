package sk.tvhclient.shared.htsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Issue #120: a stream opened before the server could be asked about timeshift still gets it. */
class TimeshiftStartTest {
    private val with = listOf("caclient", "timeshift", "transcoding")
    private val without = listOf("caclient")

    @Test
    fun theOpenConnectionAnswersWhenNobodyCouldBefore() {
        assertEquals(true, TimeshiftStart.fromConnection(asked = false, paused = false, capabilities = with))
        assertEquals(false, TimeshiftStart.fromConnection(asked = false, paused = false, capabilities = without))
        assertEquals(false, TimeshiftStart.fromConnection(asked = false, paused = false, capabilities = emptyList()))
    }

    @Test
    fun aKnownAnswerIsKept() {
        assertNull(TimeshiftStart.fromConnection(asked = true, paused = false, capabilities = with))
    }

    @Test
    fun aStreamPausedWhileConnectingIsLeftToItsNextStart() {
        assertNull(TimeshiftStart.fromConnection(asked = false, paused = true, capabilities = with))
    }
}
