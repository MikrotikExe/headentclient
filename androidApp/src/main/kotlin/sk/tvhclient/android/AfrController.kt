package sk.tvhclient.android

import android.app.Activity
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import org.videolan.libvlc.MediaPlayer

/**
 * M346 / M626: AFR — automatic refresh rate (split out of PlayerActivity).
 *
 * Reads fps from the video track (libVLC frameRateNum/Den) and picks a display mode
 * with the same resolution whose Hz is an integer multiple of the fps (25 fps -> 50 Hz;
 * 60 Hz is rejected, 60/25 = 2.4). Prefers the 2x multiple, then 1x. Off by
 * default (AfrPref), TV/box only. On exit the preference is returned to the system ([clear]).
 *
 * Phone/tablet (M348): Surface.setFrameRate — the system itself decides whether the panel
 * switches (LTPO smoothly, without a resync). TV/box goes the display-mode way.
 *
 * [player] and [videoLayout] are lambdas, because the player is created and destroyed
 * in PlayerActivity (M539 recreate) — the controller never holds its own reference.
 */
class AfrController(
    private val activity: Activity,
    private val isTvBox: Boolean,
    private val player: () -> MediaPlayer?,
    private val videoLayout: () -> View?,
    /** M785: a radio station — nothing to fit the display to. */
    private val audioOnly: () -> Boolean = { false }
) {
    private var retryPosted = false
    /** M739 (audit B4): the pending "resume after the HDMI resync" — cancelled by the user or the background. */
    private var resumeRunnable: Runnable? = null

    /** The user paused/played, the player went to the background or the medium changed: no automatic resume. */
    fun cancelPendingResume() {
        resumeRunnable?.let { activity.window.decorView.removeCallbacks(it) }
        resumeRunnable = null
    }

    /** A stream started playing: find its frame rate and fit the display to it. */
    fun apply() {
        // M775: a new start — whatever was found out for the previous stream no longer holds
        unknownTries = 0
        resolved = false
        // M776: until this stream's own rate is known, the rate that fitted last time is assumed —
        // the channels of one provider nearly always share it, and the switch then happens at the
        // very start instead of ten seconds into the programme. A later reading corrects it.
        val mp = player()
        val last = activity.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getFloat(KEY_LAST_FPS, 0f)
        // M785: never for radio — the guess switched the display and paused the sound for the
        // resync at the start of every station.
        if (mp != null && last >= 10f && !audioOnly() && AfrPref.get(activity)) applyFps(mp, last, remember = false)
        query()
    }

    private fun query() {
        if (!AfrPref.get(activity)) return
        if (audioOnly()) return   // M785: radio has no frame rate to look for
        val mp = player() ?: return
        // M708: the track is read off the main thread (the input lock of libVLC -> ANR)
        VlcEngine.videoInfoAsync(mp) { info ->
            if (player() === mp) applyWith(mp, info)
        }
    }

    /** M775: attempts without a frame rate from the track, and a running measurement, per player. */
    private var unknownTries = 0
    private var measuring = false
    /** The frame rate of the current stream was measured and applied — the polling stops. */
    private var resolved = false

    private fun applyWith(mp: MediaPlayer, info: VlcEngine.Companion.VideoInfo?) {
        val num = info?.fpsNum ?: 0
        val den = info?.fpsDen ?: 0
        if (num <= 0 || den <= 0) {
            // the track is not ready yet — a deferred attempt
            if (resolved) return
            // M785: give up after about 40 s. Without a limit a stream that never yields a rate
            // (no video, a stalled or paused stream) was asked every 0.9 s for as long as the
            // player lived, in the background too.
            if (unknownTries >= MAX_UNKNOWN_TRIES) return
            unknownTries++
            // M775: on many channels the track never states a frame rate (measured over ADB on
            // 28 Nov 2026: none after 16 s, so the display stayed at 60 Hz with 50 fps video and every
            // sixth frame was shown twice). After a few attempts the rate is measured from the
            // pictures actually shown.
            if (unknownTries % 3 == 1 && resumeRunnable == null) measureFps(mp)
            if (!retryPosted) {
                retryPosted = true
                activity.window.decorView.postDelayed({ retryPosted = false; query() }, 900L)
            }
            return
        }
        val fps = num.toFloat() / den
        if (fps < 10f) return
        applyFps(mp, fps)
    }

    /**
     * M775 / M776: three readings of the shown-picture counter three seconds apart (M819) -> the nearest usual
     * frame rate. Both intervals must give the same rate: right after the start fewer pictures are
     * shown, and one interval alone once read 50 fps as 24 (the display went to 24 Hz and then to 50).
     */
    private fun measureFps(mp: MediaPlayer) {
        if (measuring) return
        measuring = true
        // M819: the rate comes from the real length of the interval (the reading is posted and
        // answered off the main thread, so it is never exactly MEASURE_MS) and only from an interval
        // without dropped pictures. Measured over ADB on 6 Dec 2026: a 25 fps channel that lost one
        // or two pictures in each 2 s interval was read as 24 fps, the display went from 50 Hz to
        // 23.976 Hz half a minute into the programme and stayed there (a repeated picture about
        // once a second), and the wrong rate was then assumed for the next channel too.
        fun usual(a: Triple<Int, Int, Long>, b: Triple<Int, Int, Long>): Float? {
            val ms = b.third - a.third
            if (ms < MEASURE_MS / 2 || b.second != a.second) return null
            val raw = (b.first - a.first) * 1000f / ms
            val fps = USUAL_FPS.minByOrNull { kotlin.math.abs(it - raw) } ?: return null
            return if (kotlin.math.abs(fps - raw) > MEASURE_TOLERANCE * fps) null else fps
        }
        fun read(after: Long, then: (Triple<Int, Int, Long>?) -> Unit) {
            activity.window.decorView.postDelayed({
                if (player() !== mp) then(null) else VlcEngine.pictureStatsAsync(mp) { then(if (player() === mp) it else null) }
            }, after)
        }
        read(0L) { a ->
            if (a == null) { measuring = false; return@read }
            read(MEASURE_MS) { b ->
                if (b == null) { measuring = false; return@read }
                read(MEASURE_MS) { c ->
                    measuring = false
                    if (c == null || !mp.isPlaying) return@read
                    val first = usual(a, b)
                    val second = usual(b, c)
                    if (first == null || first != second) return@read
                    resolved = true
                    applyFps(mp, first)
                }
            }
        }
    }

    private fun applyFps(mp: MediaPlayer, fps: Float, remember: Boolean = true) {
        if (remember && isTvBox) {
            activity.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putFloat(KEY_LAST_FPS, fps).apply()
        }
        if (!isTvBox) {
            if (Build.VERSION.SDK_INT >= 30) {
                findVideoSurface()?.let { surf ->
                    runCatching { surf.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
                }
            }
            return
        }
        switchMode(fps, isPlaying = { mp.isPlaying }, pause = { mp.pause() }, play = { mp.play() }, same = { player() === mp })
    }

    /**
     * M869: the display fitted to a stream ExoPlayer plays (a TV box; on a phone ExoPlayer asks the
     * surface for the rate itself). [fps] comes from the HTSP stream description or the video track.
     */
    fun applyExternal(fps: Float, isPlaying: () -> Boolean, pause: () -> Unit, play: () -> Unit, same: () -> Boolean) {
        if (!isTvBox || fps < 10f || audioOnly() || !AfrPref.get(activity)) return
        activity.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putFloat(KEY_LAST_FPS, fps).apply()
        switchMode(fps, isPlaying, pause, play, same)
    }

    /** The display mode for [fps] on a TV box; the player is paused over the HDMI resync through the lambdas. */
    private fun switchMode(fps: Float, isPlaying: () -> Boolean, pause: () -> Unit, play: () -> Unit, same: () -> Boolean) {
        val disp = if (Build.VERSION.SDK_INT >= 30) activity.display
            else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay
        val cur = disp?.mode ?: return
        val candidates = disp.supportedModes.filter {
            it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight
        }
        fun score(m: Display.Mode): Int {
            val k = m.refreshRate / fps
            val kr = kotlin.math.round(k)
            if (kr < 1f || kotlin.math.abs(k - kr) > 0.02f * kr) return Int.MIN_VALUE
            // 2x (50 Hz for 25 fps) > 1x > higher. M801: only for slow content — for 50/60 fps the
            // double rate (100/120 Hz) gains nothing and many TVs handle it worse, so 1x comes first.
            return when (kr.toInt()) { 2 -> if (fps < 40f) 3 else 1; 1 -> 2; else -> 1 }
        }
        // The current mode already fits the frame rate (an integer multiple): leave the display
        // alone. Asking for "the best" mode instead could pick another mode of the same rate (a box
        // can list one rate several times, e.g. per colour format) or a higher multiple (100 Hz for
        // 50 fps): an HDMI resync, a black screen, for a picture that was already smooth.
        if (score(cur) != Int.MIN_VALUE) return
        val best = candidates.maxByOrNull { score(it) } ?: return
        if (score(best) == Int.MIN_VALUE) return
        if (best.modeId == cur.modeId) return
        DisplayRatePref.logSwitch(activity, "AFR ${fps} fps", cur, best, candidates)
        runCatching {
            val lp = activity.window.attributes
            // M776: this mode was already asked for and the display did not take it — do not
            // pause the stream for it again
            if (lp.preferredDisplayModeId == best.modeId) return
            lp.preferredDisplayModeId = best.modeId
            activity.window.attributes = lp
            // Pause after a mode change (M347, like Kodi): during the HDMI resync the TV
            // shows nothing and plays nothing — the pause prevents a lost start
            // and audio desync. Once it elapses playback resumes by itself.
            val delaySec = AfrDelayPref.get(activity)
            if (delaySec > 0 && isPlaying()) {
                cancelPendingResume()
                pause()
                val r = Runnable {
                    resumeRunnable = null
                    // M739: only the same player, only while the activity is in front
                    val started = (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState
                        ?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) ?: true
                    if (started && same()) runCatching { play() }
                }
                resumeRunnable = r
                activity.window.decorView.postDelayed(r, delaySec * 1000L)
            }
        }
    }

    private companion object {
        const val MEASURE_MS = 3000L   // M819: 2 s could not tell 24 from 25 fps (one picture = 2 %)
        const val MEASURE_TOLERANCE = 0.015f
        const val MAX_UNKNOWN_TRIES = 45
        const val PREFS = "app_prefs"
        const val KEY_LAST_FPS = "afr_last_fps"
        val USUAL_FPS = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)
    }

    /** Finds the video SurfaceView inside VLCVideoLayout (recursively) — for setFrameRate. */
    private fun findVideoSurface(): Surface? {
        fun find(v: View): SurfaceView? {
            if (v is SurfaceView) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            }
            return null
        }
        val layout = videoLayout() ?: return null
        val sv = find(layout) ?: return null
        val surf = sv.holder.surface
        return if (surf != null && surf.isValid) surf else null
    }

    /** Returns the preferred display mode to the system (when leaving the player). */
    fun clear() {
        cancelPendingResume()
        runCatching {
            val lp = activity.window.attributes
            if (lp.preferredDisplayModeId != 0) {
                lp.preferredDisplayModeId = 0
                activity.window.attributes = lp
            }
        }
    }
}
