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

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null

    private val backgroundClose = Runnable { closeIfIdle(screenOff = false) }
    private val screenOffClose = Runnable { closeIfIdle(screenOff = true) }

    /** From TvhApplication.onCreate. */
    fun install(ctx: Context) {
        val a = ctx.applicationContext
        app = a
        HtspSessions.onSlotLog = { msg -> CrashLogger.report(a, "ConnSlot", msg) }   // MXC2
    }

    /** An activity of the app started (it is visible again). */
    fun onActivityStarted() {
        main.removeCallbacks(backgroundClose)
        main.removeCallbacks(screenOffClose)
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
        if (AppForeground.startedActivities > 0) HtspSessions.releaseHold()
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
        if (!screenOff && keep) {
            // something plays on in the background — look again later (it may stop from the notification)
            main.removeCallbacks(backgroundClose)
            main.postDelayed(backgroundClose, BACKGROUND_RECHECK_MS)
            return
        }
        val why = if (screenOff) "screen off / standby" else "app in the background, nothing playing"
        HtspSessions.closeAllForBackground(why, keepStreaming = keep)
    }
}
