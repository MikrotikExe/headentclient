package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * Picon (channel/radio logo) background. Default = the existing behaviour (neutral
 * grey per the theme) so nothing changes for existing users. Optionally
 * transparent or one of the preset colours (swatch). Live state (MutableState)
 * so a change takes effect everywhere at once without a restart. Available on TV and phone.
 */
object PiconBgPref {
    const val DEFAULT = "default"
    const val TRANSPARENT = "transparent"

    // Preset colours (swatch) — the value is a hex that piconBackground() can parse.
    const val BLACK = "#000000"
    const val WHITE = "#FFFFFF"
    const val DARK = "#2B2F36"
    const val LIGHT = "#C3C8D0"
    const val NAVY = "#12294E"

    /** Display order in the swatch picker. */
    val options = listOf(DEFAULT, TRANSPARENT, BLACK, WHITE, DARK, LIGHT, NAVY)

    private val pref = StringPref("picon_bg", DEFAULT)   // M834

    fun stateOf(context: Context): MutableState<String> = pref.stateOf(context)

    fun set(context: Context, value: String) {
        pref.set(context, value)
    }
}
