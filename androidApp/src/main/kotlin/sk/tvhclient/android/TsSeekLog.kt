package sk.tvhclient.android

import android.content.Context
import android.os.SystemClock

/**
 * Remote fork: timing log of the timeshift jumps (TimeshiftTuningPref.seekLog). Every line carries
 * the milliseconds elapsed since the key press that started the jump, so the diagnostic log shows
 * where the waiting goes: key press -> jump sent -> server confirmation -> first new data ->
 * libVLC playing again.
 */
object TsSeekLog {
    @Volatile private var t0 = 0L

    /** The user pressed a key that starts a jump (the reference point of the following lines). */
    fun keyPressed(ctx: Context, what: String) {
        if (!TimeshiftTuningPref.seekLog(ctx)) return
        t0 = SystemClock.elapsedRealtime()
        CrashLogger.report(ctx, "TsSeek", "+0 ms key: $what")
    }

    fun event(ctx: Context, what: String) {
        if (!TimeshiftTuningPref.seekLog(ctx)) return
        val dt = if (t0 > 0L) SystemClock.elapsedRealtime() - t0 else -1L
        CrashLogger.report(ctx, "TsSeek", "+$dt ms $what")
    }
}
