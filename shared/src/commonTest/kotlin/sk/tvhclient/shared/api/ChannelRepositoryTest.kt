package sk.tvhclient.shared.api

import kotlinx.coroutines.test.runTest
import sk.tvhclient.shared.model.Channel
import sk.tvhclient.shared.model.ChannelTag
import sk.tvhclient.shared.model.EpgEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/** M832: what the four readers of the repository return (the TV / radio split, categories, rows, now). */
class ChannelRepositoryTest {
    private val tags = listOf(
        ChannelTag("t-news", "News", index = 2),
        ChannelTag("t-movies", "Movies", index = 1),
        ChannelTag("t-radio", "Radio", index = 3),
        ChannelTag("t-off", "Hidden", index = 0, enabled = false)
    )
    private val channels = listOf(
        Channel("c3", "Three", number = 3, tags = listOf("t-news")),
        Channel("c1", "One", number = 1, tags = listOf("t-news", "t-movies")),
        Channel("c2", "Two", number = 2, tags = listOf("t-off")),                 // only a disabled tag -> "Other"
        Channel("c9", "No number"),                                               // no tag -> "Other"
        Channel("cx", "Disabled", number = 4, tags = listOf("t-news"), enabled = false),
        Channel("r2", "Radio by tag", number = 12, tags = listOf("t-radio")),
        Channel("r1", "Radio by service", number = 11, tags = listOf("t-news"), serviceTypes = listOf("Radio")),
        Channel("r3", "Radio untagged", number = 13, serviceTypes = listOf("Radio")),
        Channel("tv", "TV by service in the radio tag", number = 5, tags = listOf("t-radio"), serviceTypes = listOf("HDTV"))
    )
    private var epgCalls = 0
    private var channelCalls = 0
    private var now = 1000L
    private var epg: Map<String, EpgEvent> = mapOf(
        "c1" to EpgEvent(eventId = 1, channelUuid = "c1", start = 10, stop = 20, title = "News"),
        "c3" to EpgEvent(eventId = 3, channelUuid = "c3", start = 30, stop = 40, title = " "),
        "r1" to EpgEvent(eventId = 5, channelUuid = "r1", start = 50, stop = 60, title = "Music")
    )

    private fun repo() = ChannelRepository(
        channelsProvider = { channelCalls++; channels },
        tagsProvider = { tags },
        epgNowProvider = { epgCalls++; epg },
        piconUrlFor = { "picon/" + it.uuid },
        nowSec = { now }
    )

    private fun List<ChannelCategory>.shape() = map { (it.tag?.name ?: "-") to it.rows.map { r -> r.channel.uuid } }

    @Test
    fun tvCategoriesAndRows() = runTest {
        val r = repo()
        assertEquals(
            listOf("Movies" to listOf("c1"), "News" to listOf("c1", "c3"), "Radio" to listOf("tv"), "-" to listOf("c2", "c9")),
            r.load().shape()
        )
        val all = r.allRows()
        assertEquals(listOf("c1", "c2", "c3", "tv", "c9"), all.map { it.channel.uuid })
        val one = all.first()
        assertEquals(ChannelRow(channels[1], "picon/c1", "News", 10, 20), one)
        assertEquals(ChannelRow(channels[0], "picon/c3", null, 30, 40), all[2])   // a blank title = none
        assertEquals(ChannelRow(channels[2], "picon/c2", null, 0, 0), all[1])
        assertEquals(1, channelCalls)
        assertEquals(1, epgCalls)   // M586: one now/next request for the whole load
    }

    @Test
    fun radioCategoriesAndRows() = runTest {
        val r = repo()
        assertEquals(
            listOf("News" to listOf("r1"), "Radio" to listOf("r2"), "-" to listOf("r3")),
            r.radioCategories().shape()
        )
        val rows = r.radioRows()
        assertEquals(listOf("r1", "r2", "r3"), rows.map { it.channel.uuid })
        assertEquals("Music", rows[0].nowTitle)
        assertEquals(1, channelCalls)
        assertEquals(1, epgCalls)
    }

    @Test
    fun anEmptyNowNextIsAskedAgainAndForceReloads() = runTest {
        epg = emptyMap()
        val r = repo()
        r.load()
        r.allRows()
        r.radioRows()
        r.radioCategories()
        assertEquals(1, channelCalls)
        assertEquals(7, epgCalls)   // an empty answer is not cached: every reader (and its load) asks
        epg = mapOf("c1" to EpgEvent(eventId = 1, channelUuid = "c1", start = 10, stop = 20, title = "News"))
        r.load(force = true)
        assertEquals(2, channelCalls)
        assertEquals(8, epgCalls)
        now += 60                 // the 60 s cache ended
        r.allRows()
        assertEquals(3, channelCalls)
        assertEquals(9, epgCalls)
    }

    @Test
    fun noRadioMeansNoRadioRequest() = runTest {
        val r = ChannelRepository(
            channelsProvider = { channels.filter { it.uuid.startsWith("c") } },
            tagsProvider = { tags },
            epgNowProvider = { epgCalls++; emptyMap() },
            piconUrlFor = { null },
            nowSec = { now }
        )
        assertEquals(emptyList(), r.radioCategories())
        assertEquals(1, epgCalls)   // only the load's own request
    }
}
