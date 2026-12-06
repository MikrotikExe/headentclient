package sk.tvhclient.android

import android.content.Context

/**
 * M448: the verbose player log (libVLC verbose).
 *
 * OFF by default — the app passes "--quiet" to libVLC, so the player writes
 * nothing into logcat. Once it is enabled, "-vv" is passed, which brings up the messages about
 * the clock (PCR), buffering and decoding. It serves to diagnose reported
 * problems (stuttering, freezing, drifting audio) — the log can then simply be
 * captured with adb logcat or sent via Diagnostics.
 *
 * Having it on costs performance (a lot of writes), so it is turned off after the diagnosis.
 */
object VlcVerbosePref {
    private val pref = BoolPref("vlc_verbose", false)   // M834

    fun get(context: Context): Boolean = pref.get(context)

    fun set(context: Context, enabled: Boolean) {
        pref.set(context, enabled)
    }
}
