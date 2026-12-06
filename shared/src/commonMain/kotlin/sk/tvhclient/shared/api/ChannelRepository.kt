package sk.tvhclient.shared.api

import sk.tvhclient.shared.model.Channel
import sk.tvhclient.shared.model.ChannelTag
import sk.tvhclient.shared.model.EpgEvent

/**
 * Channel with now/next EPG and picon — what the UI list needs.
 */
data class ChannelRow(
    val channel: Channel,
    val piconUrl: String?,
    val nowTitle: String?,
    val nowStart: Long,
    val nowStop: Long
)

/**
 * Group of channels by tag (category) for the TV rows and the mobile list.
 */
data class ChannelCategory(
    val tag: ChannelTag?,        // null = "All" / no tag
    val rows: List<ChannelRow>
)

/**
 * Loads channels + tags + now EPG and assembles the categories. Cache 60s as in
 * the plugin's get_channels (ExpiringLRUCache 60s).
 */
class ChannelRepository(
    private val channelsProvider: suspend () -> List<Channel>,
    private val tagsProvider: suspend () -> List<ChannelTag>,
    private val epgNowProvider: suspend () -> Map<String, EpgEvent>,
    private val piconUrlFor: (Channel) -> String?,
    private val nowSec: () -> Long,
    private val cacheTtlSec: Long = 60
) {
    private var cachedChannels: List<Channel>? = null
    private var cachedTags: List<ChannelTag>? = null
    private var cacheTs: Long = 0
    // M586: now/next (HTTP) is asked for only once within a single load — the Radio tab
    // asks for both rows and categories, the TV list for allRows; without this memory that
    // would be three identical HTTP queries in a row. The same TTL applies as for channels.
    private var cachedEpgNow: Map<String, EpgEvent>? = null
    private var epgNowTs: Long = 0

    private suspend fun epgNow(): Map<String, EpgEvent> {
        val now = nowSec()
        val c = cachedEpgNow
        if (c != null && (now - epgNowTs) < cacheTtlSec) return c
        val fresh = runCatching { epgNowProvider() }.onFailure { rethrowIfCancelled(it) }.getOrDefault(emptyMap())   // M832
        // an empty response (HTSP) is not cached as valid — next time it will be tried again
        if (fresh.isNotEmpty()) { cachedEpgNow = fresh; epgNowTs = now }
        return fresh
    }

    suspend fun load(force: Boolean = false): List<ChannelCategory> {
        val now = nowSec()
        if (force || cachedChannels == null || (now - cacheTs) >= cacheTtlSec) {
            cachedChannels = channelsProvider().filter { it.enabled }
            cachedTags = tagsProvider().filter { it.enabled }.sortedBy { it.index }
            cacheTs = now
            if (force) { cachedEpgNow = null; epgNowTs = 0 }   // M586: manual refresh = fresh now/next
        }
        // the cache is read before the now/next request, as before
        val tv = channelsOf(radio = false)   // TV list = everything except radio
        val tags = cachedTags ?: emptyList()
        return categoriesOf(tv, tags, epgNow())
    }

    // ---- M832: what load / allRows / radioCategories / radioRows each spelled out on their own ----

    /** M832: the cached channels of one kind — radio or everything else (see [isRadioChannel]). */
    private fun channelsOf(radio: Boolean): List<Channel> {
        val tagNameOf = (cachedTags ?: emptyList()).associate { it.uuid to it.name }
        return (cachedChannels ?: emptyList()).filter { isRadioChannel(it, tagNameOf) == radio }
    }

    /** M832: the channels as list rows in the order of their numbers, with what is on now. */
    private fun rowsOf(list: List<Channel>, epgNow: Map<String, EpgEvent>): List<ChannelRow> =
        list.sortedWith(Channel.byNumber)   // M711
            .map { ch ->
                val ev: EpgEvent? = epgNow[ch.uuid]
                ChannelRow(
                    channel = ch,
                    piconUrl = piconUrlFor(ch),
                    nowTitle = ev?.title?.ifBlank { null },
                    nowStart = ev?.start ?: 0,
                    nowStop = ev?.stop ?: 0
                )
            }

    /** M832: the channels split into categories by tags (order by tag.index, as on the server). */
    private fun categoriesOf(list: List<Channel>, tags: List<ChannelTag>, epgNow: Map<String, EpgEvent>): List<ChannelCategory> {
        val categories = mutableListOf<ChannelCategory>()
        for (tag in tags) {
            val rows = rowsOf(list.filter { tag.uuid in it.tags }, epgNow)
            if (rows.isNotEmpty()) categories.add(ChannelCategory(tag, rows))
        }
        // Channels without a tag — into "Other" (tag = null), so they don't get lost
        // M738 (audit B15): "without a tag" = in none of the SHOWN categories — a channel whose only tag
        // is disabled (or missing from the tag list) disappeared from every row, as radioCategories knew
        val untagged = list.filter { ch -> tags.none { it.uuid in ch.tags } }
        if (untagged.isNotEmpty()) categories.add(ChannelCategory(tag = null, rows = rowsOf(untagged, epgNow)))
        return categories
    }

    /** Flat list of all TV channels (for searching), without radio. */
    suspend fun allRows(force: Boolean = false): List<ChannelRow> {
        load(force)
        val tv = channelsOf(radio = false)
        return rowsOf(tv, epgNow())
    }

    /**
     * M504: is the channel a radio?
     *
     * The SERVICE TYPE from the DVB tables takes precedence (Kodi determines it the
     * same way) — it is data from the server, independent of how anyone named their
     * tags. Only when the server does not provide the types (older TVH, IPTV without
     * service info, limited rights) is the fallback by tag names used.
     */
    private fun isRadioChannel(ch: Channel, tagNameOf: Map<String, String>): Boolean =
        ch.isRadioByService
            ?: sk.tvhclient.shared.model.RadioDetector.isRadio(
                ch.tags.mapNotNull { tagNameOf[it] }
            )

    /**
     * M505: radio channels split into categories by tags — the Radio tab can thus
     * filter the same way as Channels. Channels without a tag go into the category with
     * tag = null, so they don't get lost (the same as for TV).
     */
    suspend fun radioCategories(force: Boolean = false): List<ChannelCategory> {
        load(force)
        val radio = channelsOf(radio = true)
        val tags = cachedTags ?: emptyList()
        if (radio.isEmpty()) return emptyList()
        return categoriesOf(radio, tags, epgNow())   // M586
    }

    /** List of radio channels (for the Radio tab). */
    suspend fun radioRows(force: Boolean = false): List<ChannelRow> {
        load(force)
        val radio = channelsOf(radio = true)
        // M586: just like allRows it fills in "now playing" (HTTP: now/next comes in the dump
        // of channels). Until now radio always got null, so the Radio tab and the list
        // in the player were left without a programme.
        return rowsOf(radio, epgNow())
    }
}
