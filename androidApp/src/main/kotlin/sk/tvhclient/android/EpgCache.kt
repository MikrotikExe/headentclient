package sk.tvhclient.android

import android.content.Context
import sk.tvhclient.shared.model.EpgEvent
import sk.tvhclient.shared.storage.EpgCacheCodec
import java.io.File

/**
 * The on-disk EPG cache on Android. One JSON file per server in internal storage.
 * Tvheadend gradually deletes old programmes from the EPG; with this the app remembers past days
 * (exactly how many is determined by EpgRangePref.daysBack).
 */
object EpgCache {

    private fun file(ctx: Context, serverId: String, kind: String = ""): File {
        val dir = File(ctx.filesDir, "epg_cache")
        if (!dir.exists()) dir.mkdirs()
        val suffix = if (kind.isEmpty()) "" else "_$kind"
        return File(dir, "epg_${serverId}$suffix.json")
    }

    /**
     * Streaming write of the cache line by line: each channel = one line "uuid\t<json array of programmes>".
     * Peak memory = the largest single channel, not the whole map (previously encode() assembled one
     * huge String over the whole map -> OutOfMemoryError on large servers, ~96 MB).
     * Written via .tmp + rename, so that no corrupted file is left behind on failure.
     */
    // M731 (audit R11): two writers (ChannelsViewModel every 60 s, PlayerEpgStore every 30 s) wrote
    // the same live.tmp at once -> a torn file that was dropped silently at the next start
    @Synchronized
    private fun writeStreamed(f: File, data: Map<String, List<EpgEvent>>) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.bufferedWriter().use { w ->
            for ((uuid, evs) in data) {
                // the uuid is a hex/numeric channel identifier — no tab/newline, safe within a line
                w.write(uuid)
                w.write("\t")
                // MXN5: the same single-line JSON array as EpgCacheCodec.encodeChannel(evs), written
                // programme by programme. One String for a whole channel (two weeks of programmes
                // with descriptions: hundreds of kB, built by a growing buffer) was a large
                // allocation per channel — a save of the whole guide pushed the heap up by tens
                // of MB, at the very moment memory was being released.
                w.write("[")
                var first = true
                for (e in evs) {
                    if (!first) w.write(",")
                    first = false
                    w.write(EpgCacheCodec.encodeEvent(e))
                }
                w.write("]")
                w.write("\n")
            }
        }
        // rename over the old file (atomic on Linux) — a reader never sees a missing file
        if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() } }
    }

    /** M906 (issue #79): what each file holds, as [fingerprint] (only files written by this process). */
    private val written = HashMap<String, Long>()

    /** M906: the player saved its live cache at this time; the home screens' reader then leaves it to the player. */
    @Volatile var playerSavedMs = 0L

    /**
     * M906 (issue #79): the live cache was written again every minute with the same content. The same
     * content is not written; only the time of the file moves on, because it says how fresh the cache is.
     */
    @Synchronized
    private fun writeIfChanged(f: File, data: Map<String, List<EpgEvent>>) {
        val fp = fingerprint(data)
        if (written[f.name] == fp && f.exists() && f.setLastModified(System.currentTimeMillis())) return
        written.remove(f.name)   // a failed write leaves nothing known
        writeStreamed(f, data)
        written[f.name] = fp
    }

    /** Of the stored fields only: running / runningAt are not written and change every minute. */
    private fun fingerprint(data: Map<String, List<EpgEvent>>): Long {
        var h = data.size.toLong()
        fun add(v: Int) { h = (h xor v.toLong()) * 1099511628211L }
        for ((uuid, evs) in data) {
            add(uuid.hashCode()); add(evs.size)
            for (e in evs) {
                add(e.eventId.hashCode()); add(e.start.hashCode()); add(e.stop.hashCode())
                add(e.title.hashCode()); add(e.subtitle.hashCode())
                add(e.summary.hashCode()); add(e.description.hashCode())
                add(e.genre.hashCode()); add(e.ageRating); add(e.episodeOnscreen.hashCode())
                add(e.nextEventId.hashCode()); add(e.serieslinkUri.hashCode())
                add(e.image.hashCode()); add(e.dvrUuid.hashCode())
                add(e.channelUuid.hashCode()); add(e.channelName.hashCode())
            }
        }
        return h
    }

    /** Streaming read of the cache line by line — peak memory = one channel. */
    private fun readStreamed(f: File): Map<String, List<EpgEvent>> {
        val out = LinkedHashMap<String, List<EpgEvent>>()
        f.bufferedReader().useLines { lines ->
            for (line in lines) {
                val t = line.indexOf('\t')
                if (t <= 0) continue
                val evs = EpgCacheCodec.decodeChannel(line.substring(t + 1))
                // MXM6: the repeated values shared, no summary next to a description
                if (evs.isNotEmpty()) out[line.substring(0, t)] = EpgCacheCodec.compact(evs)
            }
        }
        return out
    }

    // M834: one implementation for both caches; kind "" = the EPG grid cache, "live" = the player's
    private fun loadKind(ctx: Context, serverId: String, kind: String, nowSec: Long, daysBack: Int): Map<String, List<EpgEvent>> {
        return try {
            val f = file(ctx, serverId, kind)
            if (!f.exists()) emptyMap()
            else EpgCacheCodec.prune(readStreamed(f), nowSec, daysBack)
        } catch (e: Throwable) {
            emptyMap()
        }
    }

    // M834
    private fun saveKind(ctx: Context, serverId: String, kind: String, data: Map<String, List<EpgEvent>>, nowSec: Long, daysBack: Int) {
        try {
            val pruned = EpgCacheCodec.prune(data, nowSec, daysBack)
            writeIfChanged(file(ctx, serverId, kind), pruned)   // M906
        } catch (e: Throwable) {
            // the cache is only an optimisation — a write failure (including OOM) is ignored, it must not bring the app down
        }
    }

    fun load(ctx: Context, serverId: String, nowSec: Long, daysBack: Int): Map<String, List<EpgEvent>> =
        loadKind(ctx, serverId, "", nowSec, daysBack)

    fun save(ctx: Context, serverId: String, data: Map<String, List<EpgEvent>>, nowSec: Long, daysBack: Int) {
        saveKind(ctx, serverId, "", data, nowSec, daysBack)
    }

    // M275: a separate "live" cache for the player (now/next + detail), so that it does not overwrite
    // the richer EPG grid cache (that one uses the base file without a suffix).
    fun loadLive(ctx: Context, serverId: String, nowSec: Long, daysBack: Int): Map<String, List<EpgEvent>> =
        loadKind(ctx, serverId, "live", nowSec, daysBack)

    fun saveLive(ctx: Context, serverId: String, data: Map<String, List<EpgEvent>>, nowSec: Long, daysBack: Int) {
        saveKind(ctx, serverId, "live", data, nowSec, daysBack)
    }

    /** M275: the time of the last save of the live cache (the file's lastModified), 0 if it does not exist. */
    fun lastSavedLive(ctx: Context, serverId: String): Long =
        try {
            val f = file(ctx, serverId, "live")
            if (f.exists()) f.lastModified() else 0L
        } catch (e: Exception) { 0L }

    /** M275: deleting the server's live EPG cache (for the manual "Refresh" in settings). */
    fun clearLive(ctx: Context, serverId: String) {
        try { file(ctx, serverId, "live").delete() } catch (e: Exception) {}
    }

    /** M391: complete deletion of the server's EPG cache (both grid and live) — after a change
     *  of the connection method the channel identifiers are invalid. */
    fun clearAll(ctx: Context, serverId: String) {
        try { file(ctx, serverId).delete() } catch (e: Exception) {}
        clearLive(ctx, serverId)
    }
}
