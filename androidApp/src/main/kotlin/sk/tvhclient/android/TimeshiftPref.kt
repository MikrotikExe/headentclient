package sk.tvhclient.android

import android.content.Context

/**
 * Timeshift in the player (pause/seek of live TV over HTSP). On by default.
 * This is only a user option — timeshift is actually enabled only if the server
 * supports it too (HtspData.timeshiftAvailable: HTSP port available + the "timeshift" capability).
 * Stored globally in SharedPreferences.
 */
object TimeshiftPref {
    private val pref = BoolPref("timeshift_enabled", true)   // M834

    fun get(context: Context): Boolean = pref.get(context)

    fun set(context: Context, enabled: Boolean) {
        pref.set(context, enabled)
    }
}
