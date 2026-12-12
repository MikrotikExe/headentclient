package sk.tvhclient.android

import android.content.Context

/**
 * M867: which playback engine plays what (Settings → Playback → Player). libVLC is the default
 * everywhere; ExoPlayer can be chosen for live TV over HTSP. With [fallback] on (default) a channel
 * ExoPlayer cannot play opens in libVLC and stays there until the player closes.
 */
object PlayerEnginePref {
    private const val PREFS = "app_prefs"
    private const val KEY_LIVE = "player_engine_live"
    private const val KEY_DVR = "player_engine_dvr"
    private const val KEY_FALLBACK = "player_engine_fallback"

    const val VLC = "vlc"
    const val EXO = "exo"
    val options = listOf(VLC, EXO)

    fun live(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LIVE, VLC)
            ?.takeIf { it in options } ?: VLC

    fun setLive(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LIVE, if (value in options) value else VLC).apply()
    }

    /** M876: the engine for recordings and the archive (experimental, libVLC by default). */
    fun dvr(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DVR, VLC)
            ?.takeIf { it in options } ?: VLC

    fun setDvr(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DVR, if (value in options) value else VLC).apply()
    }

    fun fallback(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_FALLBACK, true)

    fun setFallback(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_FALLBACK, enabled).apply()
    }
}
