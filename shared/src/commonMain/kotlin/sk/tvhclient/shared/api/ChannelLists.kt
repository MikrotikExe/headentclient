package sk.tvhclient.shared.api

import sk.tvhclient.shared.model.Channel

/**
 * The lists of the Channels screen, built from one load of the channels. Pure functions, so the
 * screen can remember their result and tests can check the order and numbering without a device.
 */
object ChannelLists {

    /**
     * The rows shown for the selected filter:
     * - [favOnly]: the favourites in their stored order, renumbered 1..n (M541); a favourite that is
     *   not among [allRows] (removed on the server, a radio station) is left out;
     * - [selectedTag] null: every channel of every category once, by channel number (M533 / M786);
     * - otherwise: the rows of that tag, or none when the tag no longer exists.
     */
    fun rows(
        categories: List<ChannelCategory>,
        allRows: List<ChannelRow>,
        favOnly: Boolean,
        favUuids: List<String>,
        selectedTag: String?
    ): List<ChannelRow> = when {
        favOnly -> {
            val byUuid = allRows.associateBy { it.channel.uuid }
            renumbered(favUuids.mapNotNull { u -> byUuid[u] })
        }
        // M533: "All" must be sorted by channel NUMBER. When the categories were merely
        // concatenated, the order was that of the tags — a channel with a different tag ended up
        // out of its place (e.g. 155 and 156 only after 167).
        // M786 (issue #42): the same order as everywhere else — major number, subchannel, name.
        // The subchannel was left out before, so 2.1, 2.2, 2.3 came in the order of their names.
        selectedTag == null ->
            categories.flatMap { it.rows }
                .distinctBy { it.channel.uuid }
                .sortedWith(compareBy(Channel.byNumber) { it.channel })
        else ->
            categories.firstOrNull { it.tag?.uuid == selectedTag }?.rows ?: emptyList()
    }

    /**
     * The rows of the Radio screen. Its own rules, unlike [rows]:
     * - with a [query] (trimmed, case ignored) every station is searched, whatever filter is selected;
     * - [favOnly]: the favourite stations in their stored order, numbered 1..n (M582);
     * - [selectedTag] null: the stations in the order they came (not re-sorted);
     * - otherwise: the rows of that tag, or none when the tag no longer exists;
     * - [numberFromOne] (M602, Settings): outside Favourites the list shown is numbered 1..n in its
     *   order — before the search filter, so a found station keeps its number from the list.
     */
    fun radioRows(
        categories: List<ChannelCategory>,
        rows: List<ChannelRow>,
        favOnly: Boolean,
        favUuids: List<String>,
        selectedTag: String?,
        query: String,
        numberFromOne: Boolean
    ): List<ChannelRow> {
        val q = query.trim().lowercase()
        val base = when {
            q.isNotBlank() -> rows
            favOnly -> {
                val byUuid = rows.associateBy { it.channel.uuid }
                renumbered(favUuids.mapNotNull { u -> byUuid[u] })
            }
            selectedTag == null -> rows
            else -> categories.firstOrNull { it.tag?.uuid == selectedTag }?.rows ?: emptyList()
        }
        val numbered = if (favOnly || !numberFromOne) base else renumbered(base)
        return if (q.isBlank()) numbered else numbered.filter { it.channel.name.lowercase().contains(q) }
    }

    /** Numbers the rows 1..n in their order (no subchannel). */
    private fun renumbered(rows: List<ChannelRow>): List<ChannelRow> =
        rows.mapIndexed { i, r -> r.copy(channel = r.channel.copy(number = i + 1, numberMinor = 0)) }

    /** Search: the channels whose name contains [query] (trimmed, case ignored), in the order of [allRows]. */
    fun search(allRows: List<ChannelRow>, query: String): List<ChannelRow> {
        val q = query.trim().lowercase()
        return allRows.filter { it.channel.name.lowercase().contains(q) }
    }
}
