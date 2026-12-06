package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * App theme mode.
 *  - AUTO: as per the system (light/dark according to the device setting) — the default
 *  - LIGHT: always light
 *  - DARK: always dark
 * We also hold live state (MutableState) so the theme switches immediately after a change in settings,
 * without needing a restart. Stored globally in SharedPreferences.
 */
object ThemePref {
    const val AUTO = "auto"
    const val LIGHT = "light"
    const val DARK = "dark"

    val options = listOf(AUTO, LIGHT, DARK)

    private val pref = StringPref("app_theme", AUTO)   // M834

    /** Live state of the mode — reading .value in a @Composable refreshes the theme on change. */
    fun stateOf(context: Context): MutableState<String> = pref.stateOf(context)

    fun get(context: Context): String = stateOf(context).value

    fun set(context: Context, value: String) {
        pref.set(context, value)
    }
}
