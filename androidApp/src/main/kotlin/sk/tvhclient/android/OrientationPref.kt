package sk.tvhclient.android

import android.content.Context

/**
 * Default screen rotation in the player.
 *  - AUTO: by the sensor / device setting (behaves as before, can be pinned with the lock)
 *  - PORTRAIT: forced portrait
 *  - LANDSCAPE: forced landscape
 * With PORTRAIT/LANDSCAPE the orientation is already fixed, so the lock button in the player makes no sense
 * and is hidden. Stored globally in SharedPreferences.
 */
object OrientationPref {
    const val AUTO = "auto"
    const val PORTRAIT = "portrait"
    const val LANDSCAPE = "landscape"

    private val pref = StringPref("player_orientation", AUTO)   // M834

    val options = listOf(AUTO, LANDSCAPE, PORTRAIT)

    fun get(context: Context): String = pref.get(context)

    fun set(context: Context, value: String) {
        pref.set(context, value)
    }
}
