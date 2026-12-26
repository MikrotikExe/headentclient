package sk.tvhclient.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf

/**
 * M629: player sleep timer (extracted from PlayerActivity). When it expires it calls
 * [onExpire] (the activity does finish(); M535: stop() not on the main thread — it is stopped
 * by the teardown on finish()). [durations] is the menu in minutes, 0 = off.
 */
class SleepTimer(private val ctx: Context, private val onExpire: () -> Unit) {
    val durations = listOf(0, 15, 30, 45, 60, 90)
    val minutesState = mutableStateOf(0)
    val deadlineState = mutableStateOf(0L)
    private val handler = Handler(Looper.getMainLooper())

    /** Sets the timer (0 = off). */
    fun set(minutes: Int) {
        handler.removeCallbacksAndMessages(null)
        minutesState.value = minutes
        if (minutes <= 0) {
            deadlineState.value = 0L
            Toast.makeText(ctx, ctx.getString(R.string.sleep_off), Toast.LENGTH_SHORT).show()
            return
        }
        deadlineState.value = System.currentTimeMillis() + minutes * 60_000L
        handler.postDelayed({ onExpire() }, minutes * 60_000L)
        Toast.makeText(ctx, ctx.getString(R.string.sleep_set, minutes), Toast.LENGTH_SHORT).show()
    }

    /** M916 (issue #95): what is left of the timer (ms), 0 = none. */
    fun remainingMs(): Long =
        if (deadlineState.value > 0L) (deadlineState.value - System.currentTimeMillis()).coerceAtLeast(0L) else 0L

    /** M916 (issue #95): goes on with a timer that ran elsewhere meanwhile (the background radio); no message. */
    fun resume(leftMs: Long) {
        if (leftMs <= 0L) return
        handler.removeCallbacksAndMessages(null)
        minutesState.value = ((leftMs + 59_999L) / 60_000L).toInt()
        deadlineState.value = System.currentTimeMillis() + leftMs
        handler.postDelayed({ onExpire() }, leftMs)
    }

    /** Cancels a pending timer without notifying (onDestroy). */
    fun cancel() = handler.removeCallbacksAndMessages(null)
}
