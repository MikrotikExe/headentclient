package sk.tvhclient.android

import android.content.Context

/**
 * M772: subtitle settings (Settings -> Playback -> Preferred subtitles):
 *  - turn subtitles on automatically (off by default — nothing changes until the user wants it),
 *  - up to 3 languages in priority order (the same language menu as the audio, [AudioPref.options]),
 *  - remember a manual choice per programme / channel (on by default).
 */
object SubtitlePref {
    private const val PREFS = "app_prefs"
    private const val KEY_AUTO = "sub_auto"
    private const val KEY_LANGS = "sub_langs"
    private const val KEY_REMEMBER = "sub_remember"

    private fun p(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoOn(context: Context): Boolean = p(context).getBoolean(KEY_AUTO, false)
    fun setAutoOn(context: Context, on: Boolean) { p(context).edit().putBoolean(KEY_AUTO, on).apply() }

    fun remember(context: Context): Boolean = p(context).getBoolean(KEY_REMEMBER, true)
    fun setRemember(context: Context, on: Boolean) { p(context).edit().putBoolean(KEY_REMEMBER, on).apply() }

    /** The 3 slots in order (empty = not chosen); nothing stored = the app/system language first, like the audio. */
    fun langs(context: Context): List<String> {
        val raw = p(context).getString(KEY_LANGS, null) ?: return AudioPref.defaultFromLocale(context)
        return raw.split(",").map { it.trim() }
    }

    fun setLangs(context: Context, langs: List<String>) {
        p(context).edit().putString(KEY_LANGS, langs.joinToString(",")).apply()
    }
}

/**
 * M772: the subtitle choice remembered per programme (series): key = [sk.tvhclient.shared.subs.SubtitleChoice.titleKey],
 * the same on every channel and server. The per-channel choice lives in [ChannelPrefs] (M771).
 */
object SubtitleMemory {
    private const val PREFS = "sub_memory"

    private fun p(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(context: Context, titleKey: String): String? = p(context).getString("t:$titleKey", null)

    fun set(context: Context, titleKey: String, value: String) {
        p(context).edit().putString("t:$titleKey", value).apply()
    }

    /** Programmes + channels with a remembered choice (the number on the "Forget" button). */
    fun count(context: Context): Int = p(context).all.size + ChannelPrefs.subCount(context)

    /** "Forget remembered subtitles": programmes and channels. */
    fun clear(context: Context) {
        p(context).edit().clear().apply()
        ChannelPrefs.clearSubs(context)
    }
}
