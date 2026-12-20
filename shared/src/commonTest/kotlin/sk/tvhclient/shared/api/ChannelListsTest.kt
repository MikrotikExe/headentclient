package sk.tvhclient.shared.api

import sk.tvhclient.shared.model.Channel
import sk.tvhclient.shared.model.ChannelTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The lists of the Channels screen: order, numbering and filtering (ChannelLists). */
class ChannelListsTest {
    private fun row(uuid: String, number: Int?, minor: Int = 0, name: String = uuid) =
        ChannelRow(Channel(uuid = uuid, name = name, number = number, numberMinor = minor), null, null, 0L, 0L)

    // "news" and "sport" share channel b; a has no number; d is 2.1, e is 2.2 (named so names would sort them the other way)
    private val a = row("a", null)
    private val b = row("b", 5)
    private val c = row("c", 167)
    private val d = row("d", 2, 1, name = "Zeta")
    private val e = row("e", 2, 2, name = "Alpha")
    private val f = row("f", 155)
    private val news = ChannelCategory(ChannelTag(uuid = "news", name = "News"), listOf(c, b, a))
    private val sport = ChannelCategory(ChannelTag(uuid = "sport", name = "Sport"), listOf(e, b, f, d))
    private val categories = listOf(news, sport)
    private val allRows = listOf(a, b, c, d, e, f)

    private fun uuids(rows: List<ChannelRow>) = rows.map { it.channel.uuid }

    @Test
    fun allChannelsOnceByNumberThenSubchannel() {
        val rows = ChannelLists.rows(categories, allRows, favOnly = false, favUuids = emptyList(), selectedTag = null)
        // M533: 155 before 167 although its tag comes later; M786: 2.1 before 2.2 whatever the names;
        // the channel in two tags only once; no number last
        assertEquals(listOf("d", "e", "b", "f", "c", "a"), uuids(rows))
    }

    @Test
    fun tagKeepsItsOwnOrder() {
        val rows = ChannelLists.rows(categories, allRows, favOnly = false, favUuids = emptyList(), selectedTag = "sport")
        assertEquals(listOf("e", "b", "f", "d"), uuids(rows))
    }

    @Test
    fun unknownTagIsEmpty() {
        val rows = ChannelLists.rows(categories, allRows, favOnly = false, favUuids = emptyList(), selectedTag = "gone")
        assertTrue(rows.isEmpty())
    }

    @Test
    fun favouritesInStoredOrderNumberedFromOne() {
        // "radio1" is a favourite that is not a TV channel (the favourites list is shared with radios)
        val rows = ChannelLists.rows(categories, allRows, favOnly = true, favUuids = listOf("c", "radio1", "e", "a"), selectedTag = "sport")
        assertEquals(listOf("c", "e", "a"), uuids(rows))
        assertEquals(listOf(1, 2, 3), rows.map { it.channel.number })
        assertEquals(listOf(0, 0, 0), rows.map { it.channel.numberMinor })
    }

    @Test
    fun favouritesKeepEverythingButTheNumber() {
        val rows = ChannelLists.rows(categories, allRows, favOnly = true, favUuids = listOf("e"), selectedTag = null)
        assertEquals(e.copy(channel = e.channel.copy(number = 1, numberMinor = 0)), rows.single())
    }

    @Test
    fun noFavourites() {
        assertTrue(ChannelLists.rows(categories, allRows, favOnly = true, favUuids = emptyList(), selectedTag = null).isEmpty())
    }

    @Test
    fun searchIgnoresCaseAndSurroundingSpacesKeepsOrder() {
        val rows = listOf(row("1", 1, name = "BBC One"), row("2", 2, name = "Arte"), row("3", 3, name = "bbc two"))
        assertEquals(listOf("1", "3"), uuids(ChannelLists.search(rows, "  Bbc ")))
        assertTrue(ChannelLists.search(rows, "cnn").isEmpty())
    }

    @Test
    fun sameInputsGiveEqualLists() {
        // the screen remembers the result on these inputs; a rebuild must give the same list
        val first = ChannelLists.rows(categories, allRows, favOnly = true, favUuids = listOf("f", "b"), selectedTag = null)
        val again = ChannelLists.rows(categories, allRows, favOnly = true, favUuids = listOf("f", "b"), selectedTag = null)
        assertEquals(first, again)
    }
}
