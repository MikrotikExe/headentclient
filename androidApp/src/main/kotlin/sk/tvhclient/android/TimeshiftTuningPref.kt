package sk.tvhclient.android

import android.content.Context

/**
 * Remote fork: settings of the timeshift navigation (all stored in the same SharedPreferences
 * as the other app settings).
 *
 *  - [autoStart]: timeshift is engaged as soon as a live channel starts (no need to pause first
 *    to be able to go back). The server must not be set to "On-demand" for the buffer to exist.
 *  - [stepSec]: how far one press of left/right moves the seek cursor.
 *  - [commitDelayMs]: how long after the last press the jump is really sent to the server (the
 *    cursor moves at once; only one jump is sent for a whole series of presses).
 *  - [playerBuffer]: libVLC's buffer on the HTSP live path. What is in it still plays after a jump,
 *    so a smaller buffer = a shorter wait after a jump (but less margin for a weak network).
 *  - [flushOnSeek]: drop the data of the old position that is still queued in the app when a
 *    jump is sent (instead of playing it out first).
 *  - [seekLog]: write timings of each jump (key press, jump sent, server confirmation, first new
 *    data) into the diagnostic log, to see where the waiting time goes.
 */
object TimeshiftTuningPref {
    private const val PREFS = "app_prefs"
    private const val KEY_AUTO = "ts_auto_start"
    private const val KEY_STEP = "ts_step_sec"
    private const val KEY_DELAY = "ts_commit_delay_ms"
    private const val KEY_BUF = "ts_player_buffer"
    private const val KEY_FLUSH = "ts_flush_on_seek"
    private const val KEY_LOG = "ts_seek_log"
    private const val KEY_CLEAN = "ts_clean_jumps"

    val stepOptions = listOf("5", "10", "15", "30", "60")
    val delayOptions = listOf("300", "600", "1000")

    const val BUF_AUTO = "auto"
    const val BUF_REDUCED = "reduced"
    const val BUF_MINIMAL = "minimal"
    val bufferOptions = listOf(BUF_AUTO, BUF_REDUCED, BUF_MINIMAL)

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoStart(c: Context): Boolean = p(c).getBoolean(KEY_AUTO, true)
    fun setAutoStart(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_AUTO, v).apply() }

    fun stepSec(c: Context): Int = p(c).getString(KEY_STEP, "10")?.toIntOrNull() ?: 10
    fun setStepSec(c: Context, v: String) { p(c).edit().putString(KEY_STEP, v).apply() }

    fun commitDelayMs(c: Context): Long = p(c).getString(KEY_DELAY, "600")?.toLongOrNull() ?: 600L
    fun setCommitDelayMs(c: Context, v: String) { p(c).edit().putString(KEY_DELAY, v).apply() }

    fun playerBuffer(c: Context): String = p(c).getString(KEY_BUF, BUF_REDUCED) ?: BUF_REDUCED
    fun setPlayerBuffer(c: Context, v: String) { p(c).edit().putString(KEY_BUF, v).apply() }

    /** libVLC file-caching for the HTSP live path (ms), [BufferPref.htspMs] for "auto". */
    fun htspLiveCachingMs(c: Context): Int = when (playerBuffer(c)) {
        BUF_MINIMAL -> 400
        BUF_REDUCED -> 800
        else -> BufferPref.htspMs(c)
    }

    /** Remote fork: the clean jump — a new libVLC medium for every jump (robust, the default). */
    fun cleanJumps(c: Context): Boolean = p(c).getBoolean(KEY_CLEAN, true)
    fun setCleanJumps(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_CLEAN, v).apply() }

    fun flushOnSeek(c: Context): Boolean = p(c).getBoolean(KEY_FLUSH, true)
    fun setFlushOnSeek(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_FLUSH, v).apply() }

    fun seekLog(c: Context): Boolean = p(c).getBoolean(KEY_LOG, false)
    fun setSeekLog(c: Context, v: Boolean) { p(c).edit().putBoolean(KEY_LOG, v).apply() }
}
