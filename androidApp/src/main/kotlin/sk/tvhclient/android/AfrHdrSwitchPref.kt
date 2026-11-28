package sk.tvhclient.android

import android.content.Context

/**
 * Switching to HDR during AFR (TV/box only). A hard display-mode switch
 * (preferredDisplayModeId) triggers an HDMI re-negotiation and the firmware of some
 * boxes switches the output to HDR during it (following its own HDR policy, the app
 * cannot forbid it directly). When this switch is OFF, AFR skips the hard switch
 * and asks for the frame-rate change only the smooth way
 * (Surface.setFrameRate, without a re-sync) — no black screen, no
 * HDR flip; whether the panel really changes the frame rate is up to the system.
 *
 * M500: default OFF. A hard mode switch is unpredictable on various boxes
 * (black screen on every frame-rate change, a flip to HDR even with
 * SDR content) and the app cannot see into the firmware's HDR policy.
 *
 * M775: default ON again. With it off a box whose display cannot change the rate smoothly — the
 * usual case over HDMI — stays at 60 Hz, and 25/50 fps broadcasts judder (measured: every sixth
 * frame shown twice). The switch happens only when the current rate does not fit the video and a
 * fitting mode exists; whoever gets an unwanted HDR flip turns it off in Settings next to AFR.
 */
object AfrHdrSwitchPref {
    private const val PREFS = "app_prefs"
    private const val KEY = "afr_hdr_switch"

    // M777: always on. The switch left Settings together with the AFR switch (TV boxes now choose
    // the display refresh rate, "automatic" being AFR with the hard switch); a value stored earlier
    // must not keep the automatic mode from working with no way to turn it back on.
    @Suppress("UNUSED_PARAMETER")
    fun get(context: Context): Boolean = true

    fun set(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, on).apply()
    }
}
