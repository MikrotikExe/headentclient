package sk.tvhclient.shared.storage

import kotlinx.serialization.json.Json
import sk.tvhclient.shared.model.EpgEvent

/**
 * Pure (platform-independent) EPG cache logic: serialization of the
 * channel -> list of programmes map, trimming of old days and merging of new data.
 * The actual file reading/writing is done by the platform layer (EpgCache on Android),
 * because the file system is accessed through the Context.
 */
object EpgCacheCodec {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Serialization of a SINGLE channel (its array of programmes) — for a streaming,
     * line-by-line write. The result is single-line JSON (strings have \n escaped), so it
     * can safely be stored as one line of the file. Peak memory = one channel, not the whole
     * map (this fixes the OOM on large servers, where the whole map was tens of MB in a single
     * String).
     */
    fun encodeChannel(events: List<EpgEvent>): String =
        json.encodeToString(events)

    /** MXN5: one programme as it stands inside the array [encodeChannel] writes (single-line JSON). */
    fun encodeEvent(event: EpgEvent): String =
        json.encodeToString(EpgEvent.serializer(), event)

    fun decodeChannel(raw: String): List<EpgEvent> =
        try {
            json.decodeFromString(raw)
        } catch (e: Exception) {
            emptyList()
        }

    /**
     * MXM6: the programmes of one channel as they are kept in memory. Decoded from JSON (the disk
     * cache, the HTTP grid) or mapped from HTSP, every event carries its own copy of the channel
     * uuid, the channel name and the genre list, and usually both a summary and a description —
     * with a guide of 100 000+ events that is tens of MB of repeated data. Here the events of the
     * list share one instance of each value that repeats, and the summary is dropped when there is
     * a description (its only reader, [EpgEvent.bestDescription], takes the description then — the
     * same rule as the live window, M838). Events that need no change are returned as they are.
     */
    fun compact(events: List<EpgEvent>): List<EpgEvent> {
        if (events.isEmpty()) return events
        var uuid: String? = null
        var name = ""
        var genre: List<Int> = emptyList()
        val out = ArrayList<EpgEvent>(events.size)
        for (e in events) {
            val u = e.channelUuid
            // an equal value keeps the instance seen first; a new value becomes the shared one
            if (u != null && u != uuid) uuid = u
            val sharedUuid: String? = if (u == null) null else uuid
            if (e.channelName != name) name = e.channelName
            if (e.genre != genre) genre = if (e.genre.isEmpty()) emptyList() else e.genre
            val dropSummary = e.summary.isNotEmpty() && e.description.isNotBlank()
            if (sharedUuid === u && name === e.channelName && genre === e.genre && !dropSummary) {
                out.add(e)
            } else {
                out.add(e.copy(
                    channelUuid = sharedUuid, channelName = name, genre = genre,
                    summary = if (dropSummary) "" else e.summary
                ))
            }
        }
        return out
    }

    /** Removes programmes that ended earlier than (nowSec - daysBack), and empty channels. */
    fun prune(
        data: Map<String, List<EpgEvent>>,
        nowSec: Long,
        daysBack: Int
    ): Map<String, List<EpgEvent>> {
        val cutoff = nowSec - daysBack.toLong() * 86400L
        val out = LinkedHashMap<String, List<EpgEvent>>()
        for ((uuid, evs) in data) {
            val kept = evs.filter { it.stop >= cutoff }
            if (kept.isNotEmpty()) out[uuid] = kept
        }
        return out
    }

    /**
     * Merges fresh programmes for a single channel into the map, the result sorted by start.
     * Old programmes that the server no longer sends are kept (memory of the past).
     *
     * M690: the fresh list is authoritative for the whole time span it covers. Until now the merge
     * deduplicated only by an identical start time, so when the server moved a programme (typically
     * a channel fed by both OTA EIT and XMLTV, whose times differ by a few minutes — Tvheadend keeps
     * only one of them), the cached old version stayed next to the new one and the grid showed the
     * same programme twice, overlapping. Now a cached programme is kept only if it lies entirely
     * outside the fresh span (the past before it, or days the fresh query did not reach).
     */
    fun mergeChannel(
        base: Map<String, List<EpgEvent>>,
        uuid: String,
        fresh: List<EpgEvent>
    ): Map<String, List<EpgEvent>> {
        if (fresh.isEmpty()) return base
        val from = fresh.minOf { it.start }
        val to = fresh.maxOf { it.stop }
        val kept = base[uuid].orEmpty().filter { it.stop <= from || it.start >= to }
        val byStart = LinkedHashMap<Long, EpgEvent>()
        kept.forEach { byStart[it.start] = it }
        fresh.forEach { byStart[it.start] = it }
        val merged = byStart.values.sortedBy { it.start }
        return base + (uuid to merged)
    }
}
