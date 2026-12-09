package sk.tvhclient.android

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.ChannelRepository
import sk.tvhclient.shared.api.ChannelRow
import sk.tvhclient.shared.api.TvhApi
import sk.tvhclient.shared.currentTimeSeconds
import sk.tvhclient.shared.epg.LiveEpg
import sk.tvhclient.shared.htsp.HtspData
import sk.tvhclient.shared.model.Channel
import sk.tvhclient.shared.model.ChannelTag
import sk.tvhclient.shared.model.EpgEvent
import sk.tvhclient.shared.model.TvhServer
import java.util.concurrent.TimeUnit

/**
 * M822: scheduling of the background refresh of the favourites row ([TvHomeRefreshPref]).
 *
 * One unique periodic work (30 minutes — WorkManager allows nothing shorter than 15 — and only
 * with a network). It is scheduled when the option is turned on and at every app start while it is
 * on (UPDATE keeps the running period and only refreshes the request), and cancelled when the
 * option is turned off, when the device has no TV home row or when there is no server.
 */
object TvHomeRefresh {
    private const val WORK_NAME = "tv_home_refresh"
    private const val PERIOD_MIN = 30L
    internal const val TAG = "TvHomeRefresh"

    /** Brings the scheduled work in line with the option, the device and the server list. Never throws. */
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            // the encrypted server store is never opened from here (M688 / M737: the first opening
            // belongs to the app start); until it is open the schedule stays as it is
            if (!Tvh.isStoreReady) return
            val on = TvHomeRefreshPref.get(app) && TvHomeChannel.supported(app) && Tvh.store.active() != null
            val wm = WorkManager.getInstance(app)
            if (!on) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<TvHomeRefreshWorker>(PERIOD_MIN, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }.exceptionOrNull()?.let { Log.w(TAG, "sync failed: $it") }
    }
}

/**
 * M822: one background refresh of the favourites row on the Android TV home screen.
 *
 * It does nothing while the app is visible or something plays — the running app rewrites the row
 * itself, and in HTSP mode no second connection may be opened next to a stream (M595). Otherwise it
 * loads the channel list and now/next of the favourite channels of the active server:
 *  - HTTP mode: plain API requests (channel grid, tags, the EPG grid for the next hours) — the
 *    server never counts those against the account's connection limit,
 *  - HTSP mode: one short connection of its own ([HtspData.nowNextOnce]), closed as soon as the
 *    answers are in and bounded to 20 s,
 * and hands them to [FavoriteShortcuts.refreshFromBackground], i.e. to the same publishing as in the
 * running app. Any failure leaves the row as it is and still ends with success: the next attempt
 * is the next period, never a retry with backoff.
 */
class TvHomeRefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        try {
            refresh(applicationContext)
        } catch (e: CancellationException) {
            throw e   // the work was stopped by the system
        } catch (t: Throwable) {
            Log.w(TvHomeRefresh.TAG, "failed: $t")
        } finally {
            // MXC1: the box in standby / the app in the background — the API and picon requests of
            // this refresh leave no idle keep-alive connection on the server
            if (!busy()) runCatching { sk.tvhclient.shared.net.TvhHttpPool.evictIdle() }
        }
        return Result.success()
    }

    private class Loaded(val all: List<ChannelRow>, val radio: List<ChannelRow>, val epg: Map<String, List<EpgEvent>>)

    /** The app is visible (also picture-in-picture) or a stream / the radio plays. */
    private fun busy(): Boolean =
        AppForeground.isForeground || AppForeground.startedActivities > 0 ||
            StreamLocks.anyHeld || HtspData.streaming || RadioCenter.active.value

    private suspend fun refresh(app: Context) {
        if (!TvHomeRefreshPref.get(app) || !TvHomeChannel.supported(app)) { TvHomeRefresh.sync(app); return }
        if (busy()) { Log.i(TvHomeRefresh.TAG, "skipped: the app is in use"); return }
        // M688 / M737: the encrypted store is opened by the app start (TvhApplication) — wait for
        // it, never open it from here
        if (!Tvh.isStoreReady) {
            withTimeoutOrNull(STORE_WAIT_MS) { while (!Tvh.isStoreReady) delay(250) }
            if (!Tvh.isStoreReady) { Log.i(TvHomeRefresh.TAG, "skipped: the server store is not open yet"); return }
        }
        val server = Tvh.store.active() ?: run { TvHomeRefresh.sync(app); return }
        val favs = Favorites.list(app, server.id)
        if (favs.isEmpty()) return   // no favourites, no row
        val htsp = server.connectionMode == "htsp"
        val loaded = (if (htsp) loadHtsp(server, favs) else loadHttp(server, favs))
            ?: run { Log.i(TvHomeRefresh.TAG, "nothing loaded, the row stays"); return }
        // no programme for any favourite (no EPG, or the query returned nothing): the row could only
        // lose its "Now / Next" lines
        if (loaded.epg.isEmpty()) { Log.i(TvHomeRefresh.TAG, "no programme loaded, the row stays"); return }
        // the app came to the front (or the server changed) meanwhile -> its own publishing applies
        if (busy() || Tvh.store.active()?.id != server.id) return
        withTimeoutOrNull(PUBLISH_TIMEOUT_MS) {
            FavoriteShortcuts.refreshFromBackground(app, server.id, loaded.all, loaded.radio, loaded.epg)
        }
        Log.i(TvHomeRefresh.TAG, "refreshed (${if (htsp) "htsp" else "http"}), programmes for ${loaded.epg.size} favourite(s)")
    }

    /** The same rows as the running app builds (Tvh.channelRepository), without starting the live EPG feed. */
    private suspend fun rows(
        server: TvhServer, channels: suspend () -> List<Channel>, tags: suspend () -> List<ChannelTag>,
        epg: Map<String, List<EpgEvent>>
    ): Loaded {
        val repo = ChannelRepository(
            channelsProvider = channels,
            tagsProvider = tags,
            epgNowProvider = { emptyMap() },   // now/next comes with [epg], as in HTSP mode
            piconUrlFor = { ch -> Tvh.piconUrl(server, ch.iconPublicUrl) },
            nowSec = { currentTimeSeconds() }
        )
        return Loaded(repo.allRows(false), repo.radioRows(false), epg)
    }

    private suspend fun loadHttp(server: TvhServer, favs: List<String>): Loaded? {
        val api = TvhApi(server, retryAttempts = 1)
        return try {
            withTimeoutOrNull(HTTP_TIMEOUT_MS) {
                val now = currentTimeSeconds()
                val want = favs.toHashSet()
                // the same query as the live window of the running app (HttpEpgFeed)
                val epg = api.epgWindow(now + LiveEpg.WINDOW_SEC)
                    .filter { it.channelUuid.orEmpty() in want && it.stop > now }
                    .groupBy { it.channelUuid.orEmpty() }
                    .mapValues { (_, l) -> l.sortedBy { it.start }.take(4) }
                rows(server, { api.channels() }, { api.tags() }, epg)
            }
        } finally {
            runCatching { api.close() }
        }
    }

    private suspend fun loadHtsp(server: TvhServer, favs: List<String>): Loaded? {
        // MXC3: Tvheadend 4.2.x counts every HTSP connection against a limited account — the box in
        // standby does not take the account's only slot for the row (it is refreshed in front)
        if (sk.tvhclient.shared.htsp.HtspSessions.everyConnectionCountsWithLimit(server.id)) return null
        // HTSP ids are numbers; the cap only bounds the length of the connection
        val ids = favs.filter { it.toLongOrNull() != null }.take(HTSP_MAX_CHANNELS)
        val r = HtspData.nowNextOnce(server, ids, currentTimeSeconds(), HTSP_TIMEOUT_MS) ?: return null
        return rows(server, { r.channels }, { r.tags }, r.epg)
    }

    private companion object {
        const val HTSP_TIMEOUT_MS = 20_000L
        const val HTTP_TIMEOUT_MS = 45_000L
        const val PUBLISH_TIMEOUT_MS = 30_000L
        const val STORE_WAIT_MS = 15_000L
        const val HTSP_MAX_CHANNELS = 40
    }
}
