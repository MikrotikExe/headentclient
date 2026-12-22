package sk.tvhclient.android

/**
 * Shared list of live channels for switching (zapping) and for the channel list
 * directly in the player. It is populated when the channel list / grid is shown.
 */
object LivePlaylist {
    data class LiveChannel(
        val uuid: String,
        val name: String,
        val number: Int,
        val piconUrl: String?,
        val nowTitle: String,
        val nowStart: Long,
        val nowStop: Long,
        val nextTitle: String = "",
        val nextStart: Long = 0,
        val nextStop: Long = 0,
        val recording: Boolean = false,
        /** M771 (issue #42): the minor part of the channel number (ATSC 2.1 -> 1, 0 = none). */
        val numberMinor: Int = 0
    ) {
        /** M771 (issue #42): the number as Tvheadend shows it ("2", "2.1"); "" = no number. */
        val numberLabel: String get() =
            if (number <= 0) "" else if (numberMinor > 0) "$number.$numberMinor" else "$number"
    }

    var channels: List<LiveChannel>
        get() = snap.channels
        set(v) = update { it.copy(channels = v) }

    // M369: the full (group-unfiltered) list + groups/tags for the filter.
    // 'channels' is the currently shown subset; 'allChannels' is always the whole list,
    // from which it is rebuilt when the group changes. The groups are only tags; All/Favourites
    // are implicit (Favourites are read dynamically from Favorites in the player).
    data class Group(val key: String, val label: String, val uuids: Set<String>)

    /**
     * M823 (B4): the whole state as one immutable snapshot. The properties below used to be nine
     * separate @Volatile fields, so a reader could see e.g. the new [allChannels] with the old
     * [groups] in the middle of [setChannels]. Now the multi-field setters swap the snapshot in one
     * assignment; the properties keep their names and types and only delegate to it.
     */
    private data class Snapshot(
        val channels: List<LiveChannel> = emptyList(),
        val allChannels: List<LiveChannel> = emptyList(),
        val groups: List<Group> = emptyList(),
        val activeGroupKey: String = GROUP_ALL,
        val favOrder: List<String> = emptyList(),
        val hiddenChannels: List<LiveChannel> = emptyList(),
        val index: Int = -1,
        val epgUpcoming: Map<String, List<sk.tvhclient.shared.model.EpgEvent>> = emptyMap(),
        val epgLastOkMs: Long = 0L
    )

    @Volatile
    private var snap = Snapshot()
    private val writeLock = Any()

    /**
     * M823: copy-on-write. The writers are serialized so that two threads writing different fields
     * cannot lose each other's update (as separate fields they never could); the readers stay
     * lock-free — one volatile read of [snap].
     */
    private inline fun update(f: (Snapshot) -> Snapshot) {
        synchronized(writeLock) { snap = f(snap) }
    }

    const val GROUP_ALL = ""
    const val GROUP_FAV = "\u0000fav"
    /** M541: pseudo-group of hidden channels (only in the player, so they can be unhidden). */
    const val GROUP_HIDDEN = "\u0000hidden"

    /** M541: favourites order (uuid) — in the Favourites group the channels are numbered 1..n by it. */
    var favOrder: List<String>
        get() = snap.favOrder
        set(v) = update { it.copy(favOrder = v) }
    /** M541: hidden channels (they are neither in allChannels nor in the groups). */
    var hiddenChannels: List<LiveChannel>
        get() = snap.hiddenChannels
        set(v) = update { it.copy(hiddenChannels = v) }

    /** M541: favourites in the saved order, renumbered 1..n. */
    fun favChannels(): List<LiveChannel> {
        // M823: both lists from the same snapshot
        val s = snap
        return favOf(s.allChannels, s.favOrder)
    }

    private fun favOf(all: List<LiveChannel>, order: List<String>): List<LiveChannel> {
        val byUuid = all.associateBy { it.uuid }
        return order.mapNotNull { byUuid[it] }.mapIndexed { i, ch -> ch.copy(number = i + 1, numberMinor = 0) }
    }

    var allChannels: List<LiveChannel>
        get() = snap.allChannels
        set(v) = update { it.copy(allChannels = v) }
    var groups: List<Group>
        get() = snap.groups
        set(v) = update { it.copy(groups = v) }
    var activeGroupKey: String
        get() = snap.activeGroupKey
        set(v) = update { it.copy(activeGroupKey = v) }

    /** M391: full reset (a change of the server's connection method — the old ids are invalid). */
    fun reset() {
        // M823: one swap; index and the EPG cache are left as they are, as before
        update {
            it.copy(
                allChannels = emptyList(), channels = emptyList(), groups = emptyList(),
                favOrder = emptyList(), hiddenChannels = emptyList(), activeGroupKey = GROUP_ALL
            )
        }
    }

    /**
     * Populates both the list and the groups.
     *
     * M506: [restoreKey] = the last selected group (from LastTag). If it is found among
     * the groups, the filter is set to it — otherwise it starts from "All".
     * Thanks to that the player comes up after an app restart in the same group the
     * user finished in, just like the Channels list.
     */
    fun setChannels(
        full: List<LiveChannel>, grps: List<Group>, restoreKey: String? = null,
        favs: List<String> = emptyList(), hidden: List<LiveChannel> = emptyList()
    ) {
        // M823: the shown subset and the active group are worked out first (from the parameters
        // only), then everything is published in one swap
        // M541: Favourites are remembered as a group too
        val fav: List<LiveChannel> = if (restoreKey == GROUP_FAV) favOf(full, favs) else emptyList()
        val useFav = fav.isNotEmpty()
        val g = restoreKey?.let { k -> grps.firstOrNull { it.key == k } }
        val key = if (useFav) GROUP_FAV else g?.key ?: GROUP_ALL
        val list: List<LiveChannel> = if (useFav) fav else if (g != null) full.filter { it.uuid in g.uuids } else full
        update {
            it.copy(
                allChannels = full, groups = grps, favOrder = favs, hiddenChannels = hidden,
                activeGroupKey = key, channels = list
            )
        }
    }

    // M271: process EPG cache (uuid -> programmes) + the time of the last successful refresh.
    // It survives closing/opening the player, so it is not downloaded again on every open.
    var epgUpcoming: Map<String, List<sk.tvhclient.shared.model.EpgEvent>>
        get() = snap.epgUpcoming
        set(v) = update { it.copy(epgUpcoming = v) }
    var epgLastOkMs: Long
        get() = snap.epgLastOkMs
        set(v) = update { it.copy(epgLastOkMs = v) }

    fun clearEpg() {
        update { it.copy(epgUpcoming = emptyMap(), epgLastOkMs = 0L) }
    }

    var index: Int
        get() = snap.index
        set(v) = update { it.copy(index = v) }

    /**
     * M740 (audit B13): a plain list without groups (the EPG grid, the phone home, the mini radio).
     * Those writers used to replace only [channels] and left allChannels / groups / the active group
     * of a previous context: the player then showed another group's label, its group cycling and
     * search went back to that other list, and hidden channels became zappable after the grid.
     */
    fun setFlat(list: List<LiveChannel>, hidden: Set<String> = emptySet()) {
        val visible = if (hidden.isEmpty()) list else list.filter { it.uuid !in hidden }
        val hiddenList: List<LiveChannel> = if (hidden.isEmpty()) emptyList() else list.filter { it.uuid in hidden }
        // M823: one swap; favOrder and the EPG cache are left as they are, as before
        update {
            it.copy(
                allChannels = visible, channels = visible, groups = emptyList(),
                activeGroupKey = GROUP_ALL, hiddenChannels = hiddenList, index = -1
            )
        }
    }

    fun setIndexForUuid(uuid: String?) {
        // M823: the index is computed against the list it is stored with
        update { s ->
            if (uuid == null) return@update s.copy(index = -1)
            val i = s.channels.indexOfFirst { it.uuid == uuid }
            if (i >= 0) return@update s.copy(index = i)
            // M901 (issue #62): a channel opened from search while another group is selected is not in
            // the shown list - next / previous then did nothing. The list goes back to All, as the
            // deep link on TV already does (M573).
            val j = s.allChannels.indexOfFirst { it.uuid == uuid }
            if (j >= 0) s.copy(channels = s.allChannels, activeGroupKey = GROUP_ALL, index = j)
            else s.copy(index = -1)
        }
    }
}
