package sk.tvhclient.android

import android.app.Activity
import android.content.Context
import android.os.Build

/**
 * M777: the refresh rate of the display on TV boxes and TVs.
 *
 * A fixed choice (50 / 60 / 24 Hz) is asked for by the player window as soon as it opens, so the
 * display switches once on entering the player and then stays — nothing blinks on zapping and no
 * frame rate has to be measured. AUTO is the former AFR (the player follows the stream, see
 * AfrController), OFF leaves the display alone.
 *
 * M778: the player only, not the menu. Android ignores a window's display mode wish for the whole
 * of every transition between activities (RefreshRatePolicy.getPreferredModeId returns 0 while
 * the window is in a transition), so with the menu at the same rate the display went
 * 50 -> 60 -> 50 Hz on every entry into the player and back: two HDMI resyncs instead of one.
 *
 * Phones and tablets have no such modes; there the AFR switch (AfrPref) stays as it was.
 */
object DisplayRatePref {
    const val HZ50 = "50"
    const val HZ60 = "60"
    const val HZ24 = "24"
    const val AUTO = "auto"
    const val OFF = "off"
    val options = listOf(HZ50, HZ60, HZ24, AUTO, OFF)

    private const val PREFS = "app_prefs"
    private const val KEY = "display_rate"
    private const val KEY_OLD_AFR = "afr_enabled"

    fun get(context: Context): String {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val v = p.getString(KEY, null)
        if (v != null && v in options) return v
        // Not chosen yet: who had turned AFR off wants the display left alone, everybody else gets
        // the automatic mode (M778). A fixed 50 Hz as the default would have made 30/60 fps
        // broadcasts judder for users who had a smooth picture until then.
        return if (!p.getBoolean(KEY_OLD_AFR, true)) OFF else AUTO
    }

    fun set(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, value).apply()
    }

    /** A display mode switch (an HDMI resync, a black screen) into the diagnostic log, with the modes the display offers. */
    internal fun logSwitch(ctx: Context, why: String, from: android.view.Display.Mode,
                           to: android.view.Display.Mode, modes: List<android.view.Display.Mode>) {
        fun m(x: android.view.Display.Mode) = "#${x.modeId} ${x.physicalWidth}x${x.physicalHeight}@${String.format(java.util.Locale.US, "%.3f", x.refreshRate)}"
        runCatching {
            CrashLogger.report(ctx, "Display", "switch ($why): ${m(from)} -> ${m(to)}; modes: ${modes.joinToString { m(it) }}")
        }
    }

    /** Asks for the chosen mode on the player's window; a mode the display lacks changes nothing. */
    fun apply(activity: Activity) {
        if (!isTvUiMode(activity)) return
        runCatching {
            val choice = get(activity)
            val lp = activity.window.attributes
            // the wanted rates, the first one the display has wins (broadcast "60" is 59.94, film "24" is 23.976)
            val wanted = when (choice) {
                HZ50 -> floatArrayOf(50f)
                HZ60 -> floatArrayOf(59.94f, 60f)
                HZ24 -> floatArrayOf(23.976f, 24f)
                else -> null
            }
            if (wanted == null) {
                // AUTO: in the player the AfrController decides; elsewhere, and with OFF, nothing is asked for
                if (choice == OFF && lp.preferredDisplayModeId != 0) {
                    lp.preferredDisplayModeId = 0
                    activity.window.attributes = lp
                }
                return
            }
            val disp = if (Build.VERSION.SDK_INT >= 30) activity.display
                else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay
            val cur = disp?.mode ?: return
            val modes = disp.supportedModes.filter {
                it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight
            }
            // The display already runs at the wanted rate: ask for nothing. Asking for "the" mode of
            // that rate could name another mode with the same rate (a box can list a rate several
            // times, e.g. per colour format) and the display resynced (a black screen) for nothing.
            // M801: the current mode is pinned rather than left unasked. With nothing asked, a player
            // opened while another window still held the display at this rate (a second player on top,
            // or the next channel right after leaving) lost the rate once that window went away: the
            // system fell back to its default and nothing asked again. The same mode id = no resync.
            if (wanted.any { kotlin.math.abs(cur.refreshRate - it) < 0.01f }) {
                if (lp.preferredDisplayModeId != cur.modeId) {
                    lp.preferredDisplayModeId = cur.modeId
                    activity.window.attributes = lp
                }
                return
            }
            var best: android.view.Display.Mode? = null
            for (hz in wanted) {
                best = modes.firstOrNull { kotlin.math.abs(it.refreshRate - hz) < 0.01f }
                if (best != null) break
            }
            val mode = best ?: return
            if (lp.preferredDisplayModeId != mode.modeId) logSwitch(activity, "fixed $choice Hz", cur, mode, modes)
            if (lp.preferredDisplayModeId != mode.modeId) {
                lp.preferredDisplayModeId = mode.modeId
                activity.window.attributes = lp
            }
        }
    }
}
