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
            favUuids.mapNotNull { u -> byUuid[u] }
                .mapIndexed { i, r -> r.copy(channel = r.channel.copy(number = i + 1, numberMinor = 0)) }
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

    /** Search: the channels whose name contains [query] (trimmed, case ignored), in the order of [allRows]. */
    fun search(allRows: List<ChannelRow>, query: String): List<ChannelRow> {
        val q = query.trim().lowercase()
        return allRows.filter { it.channel.name.lowercase().contains(q) }
    }
}
