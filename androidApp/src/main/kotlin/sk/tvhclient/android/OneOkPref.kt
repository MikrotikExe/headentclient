package sk.tvhclient.android

import android.content.Context

/**
 * M596: "Switch channel with a single OK".
 *
 * In the player's channel list a channel is normally switched only on RELEASE of the OK button
 * (holding OK is the context menu) and for a channel currently being recorded it also asks
 * "live / from the start". Some remotes (IR/CEC) send OK in such a way
 * that the user perceives it as having to press OK twice.
 *
 * With the option on, OK in the list switches the channel right on the press, with no archive
 * question and with a shorter guard window after the list opens. Applies equally to
 * modern and classic mode. Off by default (the original behaviour).
 */
object OneOkPref {
    private val pref = BoolPref("one_ok_switch", false)   // M834

    fun get(context: Context): Boolean = pref.get(context)

    fun set(context: Context, enabled: Boolean) {
        pref.set(context, enabled)
    }
}
