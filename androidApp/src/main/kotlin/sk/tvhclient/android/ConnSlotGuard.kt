package sk.tvhclient.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import sk.tvhclient.shared.htsp.HtspSessions

/**
 * MXC3: the app switched off, the box in standby — no connection may stay on the server.
 *
 * Tvheadend counts a connection that has streamed against the account's connection limit until its
 * TCP connection closes, and an HTTP stream while its socket is open. A customer with a limit of one
 * connection could not watch on another device (or on the same box after waking it) because the app
 * in the background still held the slot: the shared HTSP connection stays open while the process
 * lives, and "Start on wake" (WakeKeeperService) keeps the process alive on purpose.
 *
 * - The app goes to the background (no activity started, so no picture-in-picture either): after
 *   [BACKGROUND_CLOSE_MS] the player that is not seen lets go of its stream, and when nothing plays
 *   on in the background (the radio, a download) every HTSP session of every server is closed and
 *   loaders are held off until an activity starts again ([HtspSessions.backgroundHold]). While
 *   something plays it is looked at again every [BACKGROUND_RECHECK_MS].
 * - The screen goes off / the box goes to standby / the TV screensaver starts: the same at once
 *   (after [SCREEN_OFF_SETTLE_MS], so the activities' own onStop runs first); the player in PiP is
 *   closed, a paused radio stops, a playing one stops on a TV box and plays on on a phone. A running
 *   download and a stream that keeps playing keep their sessions.
 * - Back in front (an activity starts, or the screen comes on with the app in front) everything
 *   reconnects lazily, as on a cold start.
 *
 * Every close goes into the diagnostic log under the tag ConnSlot.
 */
object ConnSlotGuard {
    private const val BACKGROUND_CLOSE_MS = 5_000L
    private const val BACKGROUND_RECHECK_MS = 30_000L
    private const val SCREEN_OFF_SETTLE_MS = 1_000L
    /** MXC1: the second look at the HTTP pool after a close. */
    private const val EVICT_AGAIN_MS = 3_000L
    /** MXC2: an unchanged background decision is logged again after this. */
    private const val DECISION_RELOG_MS = 300_000L
    private var lastDecision: String? = null
    private var lastDecisionAt = 0L

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null

    private val backgroundClose = Runnable { closeIfIdle(screenOff = false) }
    private val screenOffClose = Runnable { closeIfIdle(screenOff = true) }
    /** MXC1: a request that was still running at the close went idle into the pool meanwhile — closed too. */
    private val evictLater = Runnable { releaseHttp(late = true) }

    /** From TvhApplication.onCreate. */
    fun install(ctx: Context) {
        val a = ctx.applicationContext
        app = a
        HtspSessions.onSlotLog = { msg -> log(a, msg) }   // MXC2
        HtspSessions.onSlotInfo = { msg -> info(a, msg) }   // MXA2
    }

    /** MXA2: an informational ConnSlot line (INFO in the diagnostic log, not a warning). */
    fun info(ctx: Context, msg: String) {
        runCatching { android.util.Log.i("ConnSlot", msg) }
        CrashLogger.info(ctx, "ConnSlot", msg)
    }

    /** MXA3: the same without a context at hand — the application's, once [install] ran. */
    fun info(msg: String) {
        val ctx = app
        if (ctx != null) info(ctx, msg) else runCatching { android.util.Log.i("ConnSlot", msg) }
    }

    /**
     * MXC4: one ConnSlot line — into the diagnostic log and into logcat (`adb logcat -s ConnSlot`),
     * so a device test sees the closes as they happen.
     */
    fun log(ctx: Context, msg: String) {
        runCatching { android.util.Log.i("ConnSlot", msg) }
        CrashLogger.report(ctx, "ConnSlot", msg)
    }

    /** MXC3: the same without a context at hand (a feeder) — the application's, once [install] ran. */
    fun log(msg: String) {
        val ctx = app
        if (ctx != null) log(ctx, msg) else runCatching { android.util.Log.i("ConnSlot", msg) }
    }

    /** An activity of the app started (it is visible again). */
    fun onActivityStarted() {
        main.removeCallbacks(backgroundClose)
        main.removeCallbacks(screenOffClose)
        main.removeCallbacks(evictLater)   // MXC1
        HtspSessions.releaseHold()
    }

    /** An activity stopped; [started] = activities still started after it. */
    fun onActivityStopped(started: Int) {
        if (started > 0) return
        main.removeCallbacks(backgroundClose)
        main.postDelayed(backgroundClose, BACKGROUND_CLOSE_MS)
    }

    /** ACTION_SCREEN_OFF / ACTION_DREAMING_STARTED. */
    fun onScreenOff() {
        main.removeCallbacks(screenOffClose)
        main.postDelayed(screenOffClose, SCREEN_OFF_SETTLE_MS)
    }

    /** ACTION_SCREEN_ON / ACTION_USER_PRESENT / ACTION_DREAMING_STOPPED. */
    fun onScreenOn() {
        main.removeCallbacks(screenOffClose)
        // the app is in front (its activity was not stopped by the standby): loaders may connect again;
        // in the background the hold stays until an activity starts
        if (AppForeground.startedActivities > 0) {
            main.removeCallbacks(evictLater)   // MXC1
            HtspSessions.releaseHold()
        }
    }

    private fun closeIfIdle(screenOff: Boolean) {
        val ctx = app ?: return
        if (!screenOff && AppForeground.startedActivities > 0) return
        val tv = isTvUiMode(ctx)
        // the player and the radio let go of their streams first (a closed session under a paused
        // player would otherwise look like a dropout and reconnect)
        val playerKeeps = PlayerActivity.onAppHidden(screenOff)
        val radioKeeps = RadioPlayerService.onAppHidden(screenOff, tv)
        val downloading = runCatching { DownloadStore.items.value.any { it.pending } }.getOrDefault(false)
        val keep = playerKeeps || radioKeeps || downloading
        // MXC2: the decision in the log (what keeps the connections, if anything) — a repeated
        // "kept" look every 30 s is written once every 5 minutes only
        val decision = "${if (screenOff) "screen off" else "app in the background"}: player keeps=$playerKeeps, radio keeps=$radioKeeps, download running=$downloading -> " +
            when {
                !screenOff && keep -> "nothing closed, looked at again in ${BACKGROUND_RECHECK_MS / 1000} s"
                keep -> "connections without a stream closed"
                else -> "every connection closed"
            }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (decision != lastDecision || nowMs - lastDecisionAt >= DECISION_RELOG_MS) {
            lastDecision = decision
            lastDecisionAt = nowMs
            log(ctx, "background check — $decision")
        }
        // MXC1: the HTTP side as well — the live EPG comet stops and idle keep-alive sockets close
        // (also while the radio or a download plays on: those use their own, busy connections)
        releaseHttp(late = false)
        // MXA3: the recording proxy's loopback listener too, when no player and no download can use it
        DvrProxy.closeIfUnused(if (screenOff) "screen off / standby" else "app in the background")
        if (!screenOff && keep) {
            // something plays on in the background — look again later (it may stop from the notification)
            main.removeCallbacks(backgroundClose)
            main.postDelayed(backgroundClose, BACKGROUND_RECHECK_MS)
            return
        }
        val why = if (screenOff) "screen off / standby" else "app in the background, nothing playing"
        HtspSessions.closeAllForBackground(why, keepStreaming = keep)
    }

    /**
     * MXC1: the app's HTTP connections to the servers. The comet long poll of the live EPG
     * (HttpEpgFeed) is stopped — it keeps a connection busy all the time; while
     * [HtspSessions.backgroundHold] is set it is not started again — and every idle keep-alive
     * connection of the shared pool (the API, picons, the DVR proxy, the feeder) is closed. A busy one
     * (a playing stream, a download) is not touched. Looked at again [EVICT_AGAIN_MS] later for a
     * request that was still running ([late]).
     */
    private fun releaseHttp(late: Boolean) {
        val ctx = app ?: return
        // the late look: not when the app came back in front meanwhile (the hold is set only by a close)
        if (late && !HtspSessions.backgroundHold && AppForeground.startedActivities > 0) return
        val feeds = if (late) 0 else runCatching { sk.tvhclient.shared.epg.HttpEpgFeed.stopAll() }.getOrDefault(0)
        val pooled = sk.tvhclient.shared.net.TvhHttpPool.evictIdle()
        if (feeds > 0 || pooled > 0) {
            log(ctx, "HTTP: ${if (feeds > 0) "live EPG feed stopped ($feeds), " else ""}idle connections closed: $pooled")
        }
        if (!late) {
            main.removeCallbacks(evictLater)
            main.postDelayed(evictLater, EVICT_AGAIN_MS)
        }
    }
}
