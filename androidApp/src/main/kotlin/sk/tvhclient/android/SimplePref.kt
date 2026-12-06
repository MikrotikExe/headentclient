package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

// M834: the shared body of the trivial settings objects — one value in the "app_prefs" file under
// a fixed key with a fixed default. The objects keep their own names and functions and only
// delegate here. Anything with a side effect, a migration or a device-dependent default stays
// written out in its own object.

private fun appPrefs(c: Context) = c.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)

/** M834: a boolean setting. [stateOf] is the optional live Compose state, created on first use. */
internal class BoolPref(private val key: String, private val default: Boolean) {
    private var state: MutableState<Boolean>? = null

    /** The stored value. */
    fun get(c: Context): Boolean = appPrefs(c).getBoolean(key, default)

    /** Live state shared by every screen, so a change shows up at once. */
    fun stateOf(c: Context): MutableState<Boolean> =
        state ?: mutableStateOf(get(c)).also { state = it }

    fun set(c: Context, v: Boolean) {
        appPrefs(c).edit().putBoolean(key, v).apply()
        state?.value = v   // not created yet = the first stateOf() reads the value just stored
    }
}

/** M834: a string setting. [stateOf] is the optional live Compose state, created on first use. */
internal class StringPref(private val key: String, private val default: String) {
    private var state: MutableState<String>? = null

    /** The stored value. */
    fun get(c: Context): String = appPrefs(c).getString(key, default) ?: default

    /** Live state shared by every screen, so a change shows up at once. */
    fun stateOf(c: Context): MutableState<String> =
        state ?: mutableStateOf(get(c)).also { state = it }

    fun set(c: Context, v: String) {
        appPrefs(c).edit().putString(key, v).apply()
        state?.value = v   // not created yet = the first stateOf() reads the value just stored
    }
}
