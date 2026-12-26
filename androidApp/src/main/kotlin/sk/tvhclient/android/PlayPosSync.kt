package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.DvrResult
import sk.tvhclient.shared.model.DvrEntry

/**
 * M796 (issue #27): the position where a recording was left is shared through the Tvheadend server
 * (the `playposition` / `playcount` of a DVR entry — what Kodi's pvr.hts uses too), so a recording
 * started on one device can be continued on another.
 *
 * The app keeps working from its local store ([WatchProgress]); this object only keeps the two in step:
 *  - [push]: the player saved a position -> it is written to the server as well;
 *  - [absorb]: a list of recordings came from the server -> a position that changed there since the
 *    app saw it last (another device) replaces the local one.
 *
 * The server keeps no time of the change, so "which one is newer" is decided by remembering the
 * value the app saw or wrote last (`sp:<server>:<uuid>` = "position|count"): a different value on
 * the server means somebody else changed it.
 *
 * Without the DVR right the server refuses the write; the position then stays local, as before.
 */
object PlayPosSync {
    private const val APP_PREFS = "app_prefs"
    private const val KEY_ON = "playpos_sync"
    private const val PREFS = "play_pos_sync"

    /** Rises when [absorb] changed a local position — the archive re-reads its progress marks. */
    val tick = mutableStateOf(0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Keys written a moment ago: a list fetched before the write must not bring the old value back. */
    private val recentPush = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Keys whose "watched" was already sent in this playback (the end is saved more than once). */
    private val watchedSent = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    /** Servers that refused the write (no DVR right) — not asked again until the app restarts. */
    private val refused = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    private const val PUSH_GUARD_MS = 60_000L

    fun enabled(c: Context): Boolean =
        c.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, true)

    fun setEnabled(c: Context, on: Boolean) {
        c.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
    }

    private fun key(serverId: String, uuid: String) = "sp:$serverId:$uuid"

    private fun parse(v: String?): Pair<Long, Long>? {
        val p = v?.split("|") ?: return null
        if (p.size < 2) return null
        return (p[0].toLongOrNull() ?: return null) to (p[1].toLongOrNull() ?: return null)
    }

    /**
     * Recordings as the server has just sent them (any thread). A position or play count that
     * differs from what the app saw last was changed by another device and replaces the local one.
     * Seen for the first time, a server position is taken only when there is no local one.
     */
    fun absorb(c: Context, serverId: String, entries: List<DvrEntry>) {
        if (!enabled(c)) return
        val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var ed: android.content.SharedPreferences.Editor? = null
        var changed = false
        val now = System.currentTimeMillis()
        for (e in entries) {
            if (e.uuid.isBlank()) continue
            val k = key(serverId, e.uuid)
            val seenRaw = sp.getString(k, null)
            if (seenRaw == null && e.playPosition == 0L && e.playCount == 0L) continue
            val cur = "${e.playPosition}|${e.playCount}"
            if (seenRaw == cur) continue
            val pushed = recentPush[k]
            if (pushed != null) {
                if (now - pushed < PUSH_GUARD_MS) continue   // our own write may not be in this list yet
                recentPush.remove(k)
            }
            (ed ?: sp.edit().also { ed = it }).putString(k, cur)
            // M923: the length the player measured from the file is kept when it is longer than the
            // planned one. The server's entry overwrote it, and "Continue watching" then counted the
            // remaining time from the shorter length (18 min shown, 38 min really left).
            val known = WatchProgress.get(c, serverId, e.uuid, e.dvrId)?.takeIf { !it.completed }?.durMs ?: 0L
            val durMs = maxOf(e.realLengthSec * 1000, known)
            if (durMs <= 0) continue
            val posMs = (e.playPosition * 1000).coerceAtMost(durMs)
            val seen = parse(seenRaw)
            if (seen == null) {
                // the first sight of this recording: what was watched on this device stays; of the
                // server's data only a resume position is taken (not years of Kodi's play counts)
                if (e.playPosition > 0 && WatchProgress.get(c, serverId, e.uuid, e.dvrId) == null) {
                    WatchProgress.save(c, serverId, e.uuid, posMs, durMs)
                    changed = true
                }
                continue
            }
            when {
                e.playPosition > 0 -> WatchProgress.save(c, serverId, e.uuid, posMs, durMs)
                e.playCount > seen.second -> WatchProgress.markCompleted(c, serverId, e.uuid, durMs)   // watched to the end elsewhere
                else -> WatchProgress.clear(c, serverId, e.uuid)   // the position was reset elsewhere
            }
            changed = true
        }
        ed?.apply()
        if (changed) tick.value++
    }

    /**
     * The player saved a position ([watched] = played to the end). [commandId]: the id DVR commands
     * take (HTSP: the numeric id, HTTP: the uuid); without it nothing can be sent over HTSP.
     */
    fun push(c: Context, serverId: String, uuid: String, commandId: String?, posMs: Long, watched: Boolean) {
        if (!enabled(c) || uuid.isBlank() || serverId in refused) return
        val server = Tvh.store.get(serverId) ?: return
        val cmd = if (server.connectionMode == "htsp") commandId?.takeIf { it.toLongOrNull() != null } ?: return else uuid
        val k = key(serverId, uuid)
        val ctx = c.applicationContext
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = parse(sp.getString(k, null))
        val posSec = posMs / 1000
        if (watched) {
            if (!watchedSent.add(k)) return
        } else {
            watchedSent.remove(k)
            if (seen != null && kotlin.math.abs(seen.first - posSec) < 3) return   // nothing new to tell
        }
        val count = seen?.second ?: 0L
        recentPush[k] = System.currentTimeMillis()
        scope.launch {
            val r = runCatching { DvrController.setPlayPosition(server, cmd, posSec, watched, count) }
                .getOrElse { DvrResult.fail(it.message) }
            if (r.success) {
                sp.edit().putString(k, if (watched) "0|${count + 1}" else "$posSec|$count").apply()
                recentPush[k] = System.currentTimeMillis()
            } else {
                recentPush.remove(k)
                if (watched) watchedSent.remove(k)
                // HTSP "noaccess" / HTTP 403: the account may not change recordings
                if (r.error == DvrResult.NO_ACCESS || r.error?.contains("not allowed") == true) refused.add(serverId)
            }
        }
    }
}
