package sk.tvhclient.android

import android.content.Context

/**
 * Per-channel settings: playback profile (overriding the server), the remembered
 * last audio track (by name, so it survives a restart) and, since M771, the last subtitle choice.
 * Keyed by serverId+uuid.
 */
object ChannelPrefs {
    private const val PREFS = "channel_prefs"
    private fun audKey(sid: String, uuid: String) = "aud:$sid:$uuid"

    fun getLastAudio(context: Context, serverId: String, uuid: String): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(audKey(serverId, uuid), "") ?: ""

    fun setLastAudio(context: Context, serverId: String, uuid: String, trackName: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(audKey(serverId, uuid), trackName).apply()
    }

    /**
     * M771 (issue #41): the remembered subtitle choice of a channel, so that coming back to it turns
     * the same subtitles on again. M772: the value format of [sk.tvhclient.shared.subs.SubtitleChoice]
     * ("off", "l:<language>", "n:<track>", "cc:<name>"); M771's "lang:" / "name:" are still read
     * (SubtitleChoice.normalizeValue). "" = nothing remembered.
     */
    private fun subKey(sid: String, uuid: String) = "sub:$sid:$uuid"

    fun getLastSub(context: Context, serverId: String, uuid: String): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(subKey(serverId, uuid), "") ?: ""

    fun setLastSub(context: Context, serverId: String, uuid: String, value: String) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (value.isBlank()) p.remove(subKey(serverId, uuid)) else p.putString(subKey(serverId, uuid), value)
        p.apply()
    }

    /** M772: how many channels have a remembered subtitle choice. */
    fun subCount(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.keys.count { it.startsWith("sub:") }

    /** M772: forget every channel's subtitle choice (the audio and the rest stay). */
    fun clearSubs(context: Context) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = sp.edit()
        sp.all.keys.filter { it.startsWith("sub:") }.forEach { e.remove(it) }
        e.apply()
    }

    /**
     * Profile menu (code -> description). "" = the default from the server.
     *
     * M379: the list matches the default stream profiles of a clean Tvheadend
     * server (Configuration -> Stream -> Stream Profiles). Previously there was an
     * invented "mpegts" here (it does not exist on the server — MPEG-TS passthrough is done
     * by "pass") and htsp, webtv-h264-vorbis-mp4 and webtv-vp8-vorbis-webm were missing.
     * The app's default is "pass" (the highest quality, without transcoding).
     */
    val profileOptions: List<Pair<String, String>> = listOf(
        "" to "—",
        "pass" to "pass",
        "htsp" to "htsp",
        "matroska" to "matroska",
        "webtv-h264-aac-matroska" to "webtv-h264-aac-matroska",
        "webtv-h264-aac-mpegts" to "webtv-h264-aac-mpegts",
        "webtv-h264-vorbis-mp4" to "webtv-h264-vorbis-mp4",
        "webtv-vp8-vorbis-webm" to "webtv-vp8-vorbis-webm"
    )
}
