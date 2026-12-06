package sk.tvhclient.android

import android.content.Context

/** Remote diagnostics: show the key code of pressed keys (off by default). */
object RemoteDebugPref {
    private val pref = BoolPref("remote_debug_keycodes", false)   // M834
    fun isEnabled(c: Context): Boolean = pref.get(c)
    fun setEnabled(c: Context, on: Boolean) {
        pref.set(c, on)
    }
}
