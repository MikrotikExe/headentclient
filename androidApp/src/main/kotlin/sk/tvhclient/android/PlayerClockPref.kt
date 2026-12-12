package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

/**
 * M875: the clock in the top right corner of the picture while watching (Settings → Appearance,
 * the clock button of the control bar, "More" in the modern TV overlay). Off by default. The value
 * is mirrored in a Compose state so the player follows a change at once.
 */
object PlayerClockPref {
    private const val PREFS = "app_prefs"
    private const val KEY = "player_clock"
    private val state = mutableStateOf(false)
    private var loaded = false

    fun stateOf(context: Context): MutableState<Boolean> {
        if (!loaded) {
            state.value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)
            loaded = true
        }
        return state
    }

    fun get(context: Context): Boolean = stateOf(context).value

    fun set(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
        loaded = true
        state.value = enabled
    }

    fun toggle(context: Context) = set(context, !get(context))
}
