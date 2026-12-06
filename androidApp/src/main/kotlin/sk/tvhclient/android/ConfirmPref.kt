package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * M702 (issue #18): the confirmation questions can be switched off in Settings -> General.
 *  - [exitApp]: "Really exit Headent Client?" on Back at the home screen (phone and TV launcher).
 *  - [stopPlayback]: "Stop playback?" on Back / Exit during live playback in the player.
 * Both on by default — nothing changes for users who do not touch them.
 */
object ConfirmPref {
    private val exitPref = BoolPref("confirm_exit_app", true)   // M834
    private val stopPref = BoolPref("confirm_stop_playback", true)   // M834

    fun exitAppState(c: Context): MutableState<Boolean> = exitPref.stateOf(c)

    fun stopPlaybackState(c: Context): MutableState<Boolean> = stopPref.stateOf(c)

    fun exitApp(c: Context): Boolean = exitAppState(c).value
    fun stopPlayback(c: Context): Boolean = stopPlaybackState(c).value

    fun setExitApp(c: Context, v: Boolean) {
        exitPref.set(c, v)
    }

    fun setStopPlayback(c: Context, v: Boolean) {
        stopPref.set(c, v)
    }
}
