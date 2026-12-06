package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * Interface mode: the classic look or the modern one (navy/teal palette; on TV additionally
 * a hero home screen + rows of cards). Default = classic, so that existing
 * users see no change after an update. We also hold live state (MutableState),
 * so the look switches immediately after a change in the settings, without a restart.
 */
object UiModePref {
    const val CLASSIC = "classic"
    const val MODERN = "modern"

    val options = listOf(CLASSIC, MODERN)

    private val pref = StringPref("ui_mode", CLASSIC)   // M834

    /** Live state of the mode — reading .value in a @Composable makes the look refresh on a change. */
    fun stateOf(context: Context): MutableState<String> = pref.stateOf(context)

    fun get(context: Context): String = stateOf(context).value

    fun set(context: Context, value: String) {
        pref.set(context, value)
    }
}
