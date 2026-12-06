package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * The theme mode of the player overlay — INDEPENDENT of the app theme.
 *  - AUTO: follow the system (default)
 *  - LIGHT / DARK: forced
 * We also keep live state so that a change takes effect without a restart.
 */
object PlayerThemePref {
    const val AUTO = "auto"
    const val LIGHT = "light"
    const val DARK = "dark"

    val options = listOf(AUTO, LIGHT, DARK)

    private val pref = StringPref("player_theme", AUTO)   // M834

    fun stateOf(context: Context): MutableState<String> = pref.stateOf(context)

    fun get(context: Context): String = stateOf(context).value

    fun set(context: Context, value: String) {
        pref.set(context, value)
    }
}
