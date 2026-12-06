package sk.tvhclient.android

import sk.tvhclient.shared.api.ChannelCategory
import sk.tvhclient.shared.api.ChannelRow

/** M825 (B1): what [buildLivePlaylist] returns — the arguments for [LivePlaylist.setChannels]. */
internal class LivePlaylistData(
    val full: List<LivePlaylist.LiveChannel>,
    val groups: List<LivePlaylist.Group>,
    val hidden: List<LivePlaylist.LiveChannel>
)

/** M825: a channel row as it comes from the server (number, picon, the row's own "now"). */
internal fun plainLiveChannel(r: ChannelRow): LivePlaylist.LiveChannel =
    LivePlaylist.LiveChannel(
        uuid = r.channel.uuid, name = r.channel.name,
        number = r.channel.number ?: 0, numberMinor = r.channel.numberMinor, piconUrl = r.piconUrl,
        nowTitle = r.nowTitle ?: "", nowStart = r.nowStart, nowStop = r.nowStop
    )

/**
 * M825 (B1): the one place that turns the loaded rows into the player's lists — the visible
 * channels, the tag groups without hidden channels / empty groups, and the hidden channels
 * (M541). It used to exist in five copies (TV start, radio start, modern home, the phone deep
 * link, the Channels tab). Pure: it reads only its parameters; which group to restore and the
 * favourites stay with the caller. The intended differences of the callers are parameters:
 *
 * [withHidden] false = the hidden list is not built (the phone deep link passes none);
 * [renumber] is applied to the visible and to the hidden rows separately (radio numbering 1…n, M602);
 * [channel] / [hiddenChannel] build a visible / a hidden channel (the Channels tab adds now/next
 * from the EPG to the visible ones and leaves the hidden ones without a programme; radio takes
 * "now" from the shared map for both).
 */
internal fun buildLivePlaylist(
    rows: List<ChannelRow>,
    categories: List<ChannelCategory>,
    hidden: Set<String>,
    withHidden: Boolean = true,
    renumber: (List<ChannelRow>) -> List<ChannelRow> = { it },
    hiddenChannel: (ChannelRow) -> LivePlaylist.LiveChannel = { plainLiveChannel(it) },
    channel: (ChannelRow) -> LivePlaylist.LiveChannel = { plainLiveChannel(it) }
): LivePlaylistData {
    val full = renumber(rows.filter { it.channel.uuid !in hidden }).map { channel(it) }
    val groups = categories.mapNotNull { cat ->
        val t = cat.tag ?: return@mapNotNull null
        val u = cat.rows.map { it.channel.uuid }.filter { it !in hidden }.toSet()
        if (u.isEmpty()) null else LivePlaylist.Group(t.uuid, t.name, u)
    }
    val hiddenList: List<LivePlaylist.LiveChannel> =
        if (withHidden) renumber(rows.filter { it.channel.uuid in hidden }).map { hiddenChannel(it) }
        else emptyList()
    return LivePlaylistData(full, groups, hiddenList)
}
