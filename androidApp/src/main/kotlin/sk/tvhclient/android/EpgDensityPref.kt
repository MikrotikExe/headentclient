package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * M388: the density of the EPG grid on a phone (<600dp).
 *  - true (default) = compact: 1 min = 3 dp, lower rows, a narrower channel column
 *  - false = comfortable: the original dimensions from M387
 * On wide screens (TV/tablet) the value is ignored.
 * We also hold a live state (MutableState), so that a switch takes effect immediately.
 */
object EpgDensityPref {
    private val pref = BoolPref("epg_compact", true)   // M834

    fun compactStateOf(c: Context): MutableState<Boolean> = pref.stateOf(c)

    fun set(c: Context, v: Boolean) {
        pref.set(c, v)
    }
}
