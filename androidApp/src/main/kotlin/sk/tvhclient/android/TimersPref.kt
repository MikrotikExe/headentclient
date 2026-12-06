package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * M696: "Enable timers" (Settings -> General -> Recordings).
 *
 * Recording rules (record by EPG / by time, "Record series" in the programme detail and the
 * Scheduled/Timers sections in Recordings) are an advanced feature most viewers never touch, and
 * on a shared server they change what the server records for everybody on that account. Off by
 * default; whoever wants them turns them on here. The switch only hides the UI — the server
 * enforces the rights itself.
 */
object TimersPref {
    private val pref = BoolPref("timers_enabled", false)   // M834

    fun get(context: Context): Boolean = pref.get(context)

    /** Compose state shared by every screen, so a change in the Settings shows up at once. */
    fun stateOf(context: Context): MutableState<Boolean> = pref.stateOf(context)

    fun set(context: Context, enabled: Boolean) {
        pref.set(context, enabled)
    }
}
