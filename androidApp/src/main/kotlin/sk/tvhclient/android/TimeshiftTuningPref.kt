package sk.tvhclient.android

import android.content.Context

/**
 * Settings of HTSP timeshift jumps (stored in the same SharedPreferences as the other app settings).
 * Defaults keep the previous behaviour, except [cleanJumps].
 *
 *  - [autoStart]: timeshift is engaged as soon as a live channel starts (no need to pause first to
 *    be able to go back). The server must not be set to "On-demand" for the buffer to exist. Off by default.
 *  - [playerBuffer]: libVLC's buffer on the HTSP live path while timeshift is on. What is in it still
 *    plays after a jump, so a smaller buffer = a shorter wait after a jump, but less margin for a
 *    weak network (issues #25, #38). Default "auto" = the network buffer, as before.
 *  - [cleanJumps]: every jump opens a new libVLC medium on a new pipe, fed by a fresh muxer starting
 *    on a key frame, instead of rewriting timestamps in one continuous stream. On by default: the
 *    continuous mode freezes the picture after a few jumps.
 *  - [flushOnSeek]: continuous mode only: drop the packets of the old position that are still
 *    queued in the subscription when a jump is sent (instead of playing them out first).
 *  - [navMode]: timeshift navigation mode (remote keys), only on a TV in the modern interface
 *    (its overlay is what the mode is about). Off by default = the previous behaviour.
 *    On: the D-pad never switches channel (up/down open the controls, left/right browse the buffer);
 *    the modern TV overlay opens on play/pause, has a focusable seek bar with a cursor instead of
 *    the ±30 s buttons, no channel prev/next buttons, and shows the channel cards only when one
 *    goes up to them.
 *  - [stepSec]: navigation mode: how far one press of left/right moves the seek cursor.
 *  - [commitDelayMs]: navigation mode: how long after the last press the jump is really sent
 *    (the cursor moves at once; only one jump is sent for a whole series of presses).
 *  - [seekLog]: write the timings of each jump (key press, jump sent, server confirmation, first new
 *    data, picture) into the diagnostic log, to see where the waiting time goes.
 */
object TimeshiftTuningPref {
    private const val PREFS = "app_prefs"
    private const val KEY_AUTO = "ts_auto_start"
    private const val KEY_BUF = "ts_player_buffer"
    private const val KEY_FLUSH = "ts_flush_on_seek"
    private const val KEY_LOG = "ts_seek_log"
    private const val KEY_CLEAN = "ts_clean_jumps"
    private const val KEY_NAV = "ts_nav_mode"
    private const val KEY_STEP = "ts_step_sec"
    private const val KEY_DELAY = "ts_commit_delay_ms"

    val stepOptions = listOf("5", "10", "15", "30", "60")
    val delayOptions = listOf("300", "600", "1000")

    const val BUF_AUTO = "auto"
    const val BUF_REDUCED = "reduced"
    const val BUF_MINIMAL = "minimal"
    val bufferOptions = listOf(BUF_AUTO, BUF_REDUCED, BUF_MINIMAL)

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoStart(c: Context): Boolean = p(c).getBoolean(KEY_AUTO, false)
    fun setAutoStart(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_AUTO, v).apply() }

    fun playerBuffer(c: Context): String = p(c).getString(KEY_BUF, BUF_AUTO) ?: BUF_AUTO
    fun setPlayerBuffer(c: Context, v: String) { p(c).edit().putString(KEY_BUF, v).apply() }

    /** libVLC file-caching for the HTSP live path with timeshift (ms); [BufferPref.htspMs] for "auto". */
    fun htspLiveCachingMs(c: Context): Int = when (playerBuffer(c)) {
        BUF_MINIMAL -> 400
        BUF_REDUCED -> 800
        else -> BufferPref.htspMs(c)
    }

    fun cleanJumps(c: Context): Boolean = p(c).getBoolean(KEY_CLEAN, true)
    fun setCleanJumps(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_CLEAN, v).apply() }

    // M804: off by default — the continuous mode (always used by the HTTP bridge) then behaves as before
    fun flushOnSeek(c: Context): Boolean = p(c).getBoolean(KEY_FLUSH, false)
    fun setFlushOnSeek(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_FLUSH, v).apply() }

    /** The switch as set in the settings. */
    fun navModeSetting(c: Context): Boolean = p(c).getBoolean(KEY_NAV, false)
    /** The mode applies: switched on, on a TV, in the modern interface. */
    fun navMode(c: Context): Boolean =
        navModeSetting(c) && UiModePref.get(c) == UiModePref.MODERN && isTvUiMode(c)
    fun setNavMode(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_NAV, v).apply() }

    fun stepSec(c: Context): Int = p(c).getString(KEY_STEP, "10")?.toIntOrNull() ?: 10
    fun setStepSec(c: Context, v: String) { p(c).edit().putString(KEY_STEP, v).apply() }

    fun commitDelayMs(c: Context): Long = p(c).getString(KEY_DELAY, "600")?.toLongOrNull() ?: 600L
    fun setCommitDelayMs(c: Context, v: String) { p(c).edit().putString(KEY_DELAY, v).apply() }

    fun seekLog(c: Context): Boolean = p(c).getBoolean(KEY_LOG, false)
    fun setSeekLog(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_LOG, v).apply() }
}
