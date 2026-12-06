package sk.tvhclient.android

import android.content.Context

/**
 * M822: "Refresh the favourites row in the background".
 *
 * The favourites row on the Android TV home screen ([TvHomeChannel]) is rewritten only while the
 * app runs, so a few hours after it was closed the row shows programmes that ended long ago. With
 * the option on, [TvHomeRefreshWorker] loads now/next of the favourite channels about every
 * 30 minutes and rewrites the row — the app then connects to the server even when it is closed,
 * which is why it is off by default. Only offered where the row exists ([TvHomeChannel.supported]).
 */
object TvHomeRefreshPref {
    private const val PREFS = "app_prefs"
    private const val KEY = "tv_home_bg_refresh"

    fun get(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun set(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, enabled).apply()
        TvHomeRefresh.sync(context)   // schedules or cancels the periodic work
    }
}
