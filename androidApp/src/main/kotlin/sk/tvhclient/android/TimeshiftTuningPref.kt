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

    fun seekLog(c: Context): Boolean = p(c).getBoolean(KEY_LOG, false)
    fun setSeekLog(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_LOG, v).apply() }
}
