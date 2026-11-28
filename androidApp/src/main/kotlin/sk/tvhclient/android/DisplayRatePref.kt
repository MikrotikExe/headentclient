package sk.tvhclient.android

import android.app.Activity
import android.content.Context
import android.os.Build

/**
 * M777: the refresh rate of the display on TV boxes and TVs.
 *
 * A fixed choice (50 / 60 / 24 Hz) is asked for by EVERY window of the app, so the display
 * switches once when the app starts and then stays — nothing blinks on entering the player or on
 * zapping, and no frame rate has to be measured. AUTO is the former AFR (the player follows the
 * stream, see AfrController), OFF leaves the display alone.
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
        // not chosen yet: who had turned AFR off wants the display left alone, everybody else 50 Hz
        return if (!p.getBoolean(KEY_OLD_AFR, true)) OFF else HZ50
    }

    fun set(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, value).apply()
    }

    /** Asks for the chosen mode on this activity's window; a mode the display lacks changes nothing. */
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
                if ((choice == OFF || activity !is PlayerActivity) && lp.preferredDisplayModeId != 0) {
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
            var best: android.view.Display.Mode? = null
            for (hz in wanted) {
                best = modes.firstOrNull { kotlin.math.abs(it.refreshRate - hz) < 0.01f }
                if (best != null) break
            }
            val mode = best ?: return
            if (lp.preferredDisplayModeId != mode.modeId) {
                lp.preferredDisplayModeId = mode.modeId
                activity.window.attributes = lp
            }
        }
    }
}
