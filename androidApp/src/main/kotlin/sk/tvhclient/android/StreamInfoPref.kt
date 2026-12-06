package sk.tvhclient.android

import android.content.Context

/**
 * M724: "Stream details in the info window" (Settings → Advanced → Display). With it on, the
 * player's info window shows a "Stream" section like Kodi's PlayerProcessInfo: codec, resolution,
 * frame rate, audio, decoder, and over HTSP the service, provider, network / mux, adapter and the
 * signal (sourceinfo + signalStatus). Off by default — the window then looks as before.
 */
object StreamInfoPref {
    private val pref = BoolPref("stream_info", false)   // M834

    fun get(context: Context): Boolean = pref.get(context)

    fun set(context: Context, enabled: Boolean) {
        pref.set(context, enabled)
    }
}
