package sk.tvhclient.android

import android.content.Context

/**
 * When an archived (currently recording) channel is selected in the player, offer the choice
 * "Play live / Play from start". Off by default. When off, selecting a
 * channel switches straight to live (no question). Stored globally in SharedPreferences.
 */
object ArchiveChoicePref {
    private val pref = BoolPref("archive_choice", false)   // M834

    fun get(context: Context): Boolean = pref.get(context)

    fun set(context: Context, enabled: Boolean) {
        pref.set(context, enabled)
    }
}
