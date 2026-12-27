package sk.tvhclient.shared.api

import kotlinx.coroutines.runBlocking
import sk.tvhclient.shared.model.TvhServer
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Issue #119: a failed or cut short channel guide is told apart from a channel without one. */
class EpgLoadTest {
    /** A server that gives [answers] (status, body) one after the other. */
    private fun load(vararg answers: Pair<Int, String>): TvhApi.EpgLoad = ServerSocket(0).use { socket ->
        thread(isDaemon = true) {
            runCatching {
                for ((status, body) in answers) socket.accept().use { c ->
                    val input = c.getInputStream().bufferedReader()
                    while (input.readLine().orEmpty().isNotEmpty()) Unit
                    val bytes = body.encodeToByteArray()
                    c.getOutputStream().apply {
                        write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".encodeToByteArray())
                        write(bytes)
                        flush()
                    }
                }
            }
        }
        val api = TvhApi(TvhServer(id = "t", name = "t", host = "127.0.0.1", port = socket.localPort), retryAttempts = 1)
        try { runBlocking { api.epgForChannelLoad("c", limit = 2) } } finally { api.close() }
    }

    private fun page(total: Int, vararg ids: Int) = 200 to """{"totalCount":$total,"entries":[""" +
        ids.joinToString(",") { """{"eventId":$it,"channelUuid":"c","start":${it * 100},"stop":${it * 100 + 100},"title":"P$it"}""" } + "]}"

    @Test
    fun allPagesAreComplete() {
        val l = load(page(3, 1, 2), page(3, 3))
        assertTrue(l.complete)
        assertEquals(listOf(1L, 2L, 3L), l.events.map { it.eventId })
    }

    @Test
    fun aChannelWithoutAGuideIsComplete() {
        val l = load(page(0))
        assertTrue(l.complete)
        assertTrue(l.events.isEmpty())
    }

    @Test
    fun aFailedFirstPageIsNotAnEmptyGuide() {
        val l = load(500 to "")
        assertFalse(l.complete)
        assertTrue(l.events.isEmpty())
    }

    @Test
    fun aFailedLaterPageKeepsWhatArrivedButIsNotComplete() {
        val l = load(page(3, 1, 2), 500 to "")
        assertFalse(l.complete)
        assertEquals(listOf(1L, 2L), l.events.map { it.eventId })
    }

    @Test
    fun anAnswerThatIsNotAGridIsNotComplete() {
        assertFalse(load(200 to "{}").complete)
    }
}
