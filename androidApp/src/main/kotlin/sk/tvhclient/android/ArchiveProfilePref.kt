package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * M707 (issue #18): "Sort the archive by profile" (Settings -> General -> Recordings).
 *
 * Adds a "By profile" section to the archive (phone, modern and classic TV): the recordings grouped
 * by the DVR profile they were recorded with. Most servers have a single profile, so it is off by
 * default; whoever wants it turns it on here.
 */
object ArchiveProfilePref {
    private val pref = BoolPref("archive_by_profile", false)   // M834

    fun get(context: Context): Boolean = pref.get(context)

    /** Compose state shared by every screen, so a change in the Settings shows up at once. */
    fun stateOf(context: Context): MutableState<Boolean> = pref.stateOf(context)

    fun set(context: Context, enabled: Boolean) {
        pref.set(context, enabled)
    }
}
