package sk.tvhclient.android

import androidx.compose.runtime.mutableStateOf

/**
 * M655: state of the opened stream (extracted from PlayerActivity) — feeders, HTSP flags,
 * the current URL and the cache "does live HTTP on this server need a feeder?" (M390). A data holder;
 * the activity accesses it through delegates with the original names, opening is handled by [StreamOpener].
 */
internal class StreamState {
    var htspFeeder: HtspTsFeeder? = null
    var httpFeeder: HttpTsFeeder? = null
    /** The DVR recording goes through HttpTsFeeder (digest-only server), not directly via the URL. */
    var dvrViaFeeder = false
    val htspStreamState = mutableStateOf(false)
    /** The current stream goes through HTSP (feeder), not HTTP. */
    var htspStream: Boolean
        get() = htspStreamState.value
        set(v) { htspStreamState.value = v }
    val htspLiveState = mutableStateOf(false)
    /** HTSP subscription with timeshift (the server supports it and it is enabled). */
    // M833: a property over the state (like htspStream) — the flag and the state were always set together
    var htspLive: Boolean
        get() = htspLiveState.value
        set(v) { htspLiveState.value = v }
    /**
     * M917 (issue #101): timeshift is on in the settings, but the server could not be asked whether
     * it has it (it was out of reach at that moment). Issue #120: the stream then asks on its own
     * connection ([HtspTsFeeder.onTimeshiftKnown]); until it has, the next channel asks again too.
     */
    var tsUnknown = false
    /** M867: the live HTSP stream plays in ExoPlayer ([ExoEngine]) — libVLC is idle; never with timeshift. */
    var exoLive = false
    var currentStreamUrl: String? = null
    /**
     * M703 (issue #19): the URL of a Matroska recording, demuxed by libavformat instead of libVLC's
     * own mkv demuxer. Tvheadend writes Matroska cues for the video keyframes only; libVLC's mkv
     * demuxer seeks every track to its own cue, finds none for audio and starts reading from the
     * beginning of the file — a seek or "continue from" effectively restarted the recording.
     * avformat seeks by the video cues (like Kodi). Verified with VLC 3.0.20: --start-time=300 on
     * such a file -> mkv demux requests bytes=123-, avformat requests the cluster at ~300 s.
     */
    var avformatUrl: String? = null
    /**
     * M706 (issue #19): the URL of an MPEG-TS recording played over HTTP (direct or DvrProxy).
     * libVLC's TS demuxer cannot start at a time on an HTTP stream (":start-time" -> "SET_TIME failed
     * or not possible": it knows the duration only on a fast-seekable local file) and played the
     * recording from the beginning. Such a URL is started at a POSITION (a byte fraction, the same
     * estimate the old pipe feeder used) once the stream is seekable. Verified with VLC 3.0.20.
     */
    var tsUrl: String? = null
    /** M727 (issue #28): the time <-> byte map of the finished TS recording at [tsUrl] (null = none). */
    var tsIndex: TsTimeIndex? = null
    /** Cache: does live HTTP on this server require a feeder (digest-only)? null = not determined. */
    var liveNeedsFeeder: Boolean? = null

    /** Common start of every HTTP open: stop the feeders, clear the HTSP flags. */
    fun resetForHttp(keepHttpFeeder: Boolean) {
        htspFeeder?.stop(); htspFeeder = null
        httpFeeder?.stop()
        if (!keepHttpFeeder) httpFeeder = null
        htspStream = false
        htspLive = false
    }
}
