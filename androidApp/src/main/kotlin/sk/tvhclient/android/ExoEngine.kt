package sk.tvhclient.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import android.util.SparseArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import kotlin.math.roundToInt

/**
 * M867: the second playback engine — Media3 ExoPlayer (Android's own player, the device's decoders),
 * selectable in Settings → Playback next to libVLC. Step 1 plays a live TV channel over HTSP: the
 * feeder's MPEG-TS is read from the loopback HTTP bridge ([LiveHttpBridge], M754) as a progressive
 * stream. Later steps added HTTP live, subtitles and timeshift; M876: recordings and the archive
 * ([openFile], opt-in). Radio stays with libVLC.
 *
 * libVLC keeps existing next to it (idle, no medium) — the activity routes play / pause / tracks to
 * whichever engine has the stream ([active]). Everything here runs on the main thread; the callbacks
 * come on the main thread too.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class ExoEngine(private val ctx: Context, private val cb: Callbacks) {

    interface Callbacks {
        /** The player's play / pause state as the controls show it (true also while it buffers). */
        fun onPlayingChanged(playing: Boolean)
        /** The stream has answered (buffering or ready). */
        fun onStreamActivity()
        /** Playback really runs (after the start, a rebuffer or a resume). */
        fun onStarted()
        /** The first picture of this stream is on the screen. */
        fun onFirstFrame()
        /** The track list is known or changed; [hasVideo] false = audio only. */
        fun onTracks(hasVideo: Boolean)
        /** The input ended or failed on the way (a dropout) — the usual live reconnect applies. */
        fun onDropout(what: String)
        /** M876: the recording played to the end of its data. */
        fun onEnded() {}
        /** This engine cannot play the stream (no decoder, a decoder or parser error, no picture). */
        fun onCannotPlay(what: String)
        /** M871: the frame rate measured from the pictures shown (the track did not state one). */
        fun onFrameRate(fps: Float) {}
        /** The remembered / preferred audio track among [items] (their id), null = keep the default. */
        fun pickAudio(items: List<TrackItem>): Int?
    }

    /** What the info window shows about the stream playing here. */
    class Snapshot(
        val videoMime: String?, val width: Int, val height: Int, val fps: Float,
        val audioMime: String?, val audioChannels: Int, val audioRate: Int,
        val videoDecoder: String?, val audioDecoder: String?, val droppedFrames: Int
    ) {
        /** A software decoder of the platform (not the device's chip). */
        val softwareVideo: Boolean
            get() = videoDecoder?.let { it.startsWith("OMX.google.") || it.startsWith("c2.android.") } ?: false
    }

    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null

    /** A stream is open on this engine (from [open] until [stop] / [release]). */
    var active = false
        private set
    /** Set by [halt]: the input was dropped on purpose, its end is not a dropout. */
    private var halted = false
    private var gen = 0
    private var firstFrame = false
    private var everReady = false
    private var audioPicked = false
    private var reportedPlaying = false
    private var videoDecoder: String? = null
    private var audioDecoder: String? = null
    private var dropped = 0
    private var openedAt = 0L
    /** M876: a recording plays here (its end is an end, not a dropout); [fileUrl] set = opened by URL, it may seek. */
    @Volatile private var fileMode = false
    private var fileUrl: String? = null
    private var fileStartMs = 0L

    private var container: FrameLayout? = null
    private var surface: SurfaceView? = null
    private var cueView: ExoCueView? = null
    private var videoAspect = 0f

    private fun build(): ExoPlayer {
        // the start threshold follows the HTSP buffer of the settings (BufferPref), like the libVLC path
        val startMs = BufferPref.htspMs(ctx).coerceIn(500, 4000)
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(maxOf(15_000, startMs + 1000), 30_000, startMs, startMs + 500)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        // another decoder of the device is tried when the first one fails to start
        val renderers = DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(ctx)
            .setRenderersFactory(renderers)
            .setLoadControl(load)
            .build()
        p.addListener(listener)
        p.addAnalyticsListener(analytics)
        p.setVideoFrameMetadataListener(frameListener)
        surface?.let { p.setVideoSurfaceView(it) }
        return p
    }

    /** Opens the live MPEG-TS at [url] (the loopback bridge of the HTSP feeder) and plays it. */
    fun open(url: String) {
        val http = DefaultHttpDataSource.Factory().setConnectTimeoutMs(8_000).setReadTimeoutMs(20_000)
        val item = MediaItem.Builder().setUri(url).setMimeType(MimeTypes.VIDEO_MP2T).build()
        start(ProgressiveMediaSource.Factory(http, extractors()).createMediaSource(item))
    }

    /**
     * M870: opens the live stream the HTTP feeder ([HttpTsFeeder]) writes into a pipe — the feeder
     * does the request (basic / digest auth, the connection-limit answer) exactly as for libVLC, and
     * the container (MPEG-TS, Matroska) is recognised from the data.
     */
    fun openPipe(fd: java.io.FileDescriptor, file: Boolean = false) {
        val source = DataSource.Factory { PipeDataSource(fd) }
        val item = MediaItem.Builder().setUri(PipeDataSource.URI).build()
        start(ProgressiveMediaSource.Factory(source, extractors()).createMediaSource(item), file = file)
    }

    /**
     * M876: opens a recording at [url] (the server's /dvrfile or the loopback [DvrProxy]) and plays
     * it from [startMs] of the file. ExoPlayer reads it with its own Range requests, so it seeks
     * inside the file ([seekFile]) without the stream being rebuilt. Credentials in the URL
     * (user:pass@, as libVLC gets them) are sent as a Basic header — Android's HTTP stack ignores them.
     */
    fun openFile(url: String, startMs: Long) {
        val http = DefaultHttpDataSource.Factory().setConnectTimeoutMs(8_000).setReadTimeoutMs(20_000)
        basicAuth(url)?.let { http.setDefaultRequestProperties(mapOf("Authorization" to it)) }
        val item = MediaItem.Builder().setUri(MediaFactory.stripCreds(url)).build()
        start(ProgressiveMediaSource.Factory(http, extractors()).createMediaSource(item), file = true, startMs = startMs.coerceAtLeast(0L))
        fileUrl = url
    }

    private fun basicAuth(url: String): String? = runCatching {
        val i = url.indexOf("://")
        if (i < 0) return null
        val rest = url.substring(i + 3)
        val at = rest.indexOf('@')
        val slash = rest.indexOf('/')
        if (at < 0 || (slash in 0 until at)) return null
        val info = rest.substring(0, at)
        val user = java.net.URLDecoder.decode(info.substringBefore(':'), "UTF-8")
        val pass = java.net.URLDecoder.decode(info.substringAfter(':', ""), "UTF-8")
        "Basic " + android.util.Base64.encodeToString("$user:$pass".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
    }.getOrNull()

    /**
     * M876: seeks the recording opened by [openFile] to [ms] of the file and plays. false = it cannot
     * (another file, not ready yet, dropped on purpose, at its end, or a file without seeking) — the
     * caller opens it again at that time.
     */
    fun seekFile(url: String, ms: Long): Boolean {
        val p = player ?: return false
        if (!active || halted || !fileMode || fileUrl != url || !everReady) return false
        if (p.playbackState != Player.STATE_READY && p.playbackState != Player.STATE_BUFFERING) return false
        if (!p.isCurrentMediaItemSeekable) return false
        p.seekTo(ms.coerceAtLeast(0L))
        p.playWhenReady = true
        return true
    }

    /** M876: [seekFile] on whatever recording is open by its URL (the position ticker's one-off jump). */
    fun seekOpenFile(ms: Long): Boolean = fileUrl?.let { seekFile(it, ms) } ?: false

    /**
     * M879: reads the recording again from where it plays — what was buffered ahead was read
     * before a teletext subtitle page was chosen, so its subtitles would only start after the buffer.
     */
    fun refill() {
        val p = player ?: return
        if (!active || halted || !fileMode || fileUrl == null || !everReady) return
        if (p.playbackState != Player.STATE_READY && p.playbackState != Player.STATE_BUFFERING) return
        if (p.isCurrentMediaItemSeekable) p.seekTo(p.currentPosition)
    }

    /** M878: the recording played to its end and stays there (Play then starts it again). */
    val ended: Boolean get() = active && !halted && fileMode && player?.playbackState == Player.STATE_ENDED

    /** M876: the length ExoPlayer read from the file (0 = unknown). */
    fun durationMs(): Long = player?.let { if (active) it.duration.takeIf { d -> d != C.TIME_UNSET && d > 0 } else null } ?: 0L

    /** M876: pictures and sound really advance (not paused, not buffering) — the recording's clock ticks only then. */
    val running: Boolean get() = active && !halted && player?.isPlaying == true

    /**
     * The extractors: Media3's defaults, with our own MPEG-TS extractor tried first. It is built
     * exactly as the default one (same flags, subtitle parsing), only its payload reader factory
     * also takes the teletext stream ([TtxPayloadFactory], M879) — Media3 itself ignores teletext.
     */
    private fun extractors(): ExtractorsFactory {
        // broadcast H.264 often has no IDR pictures and not always access unit delimiters
        val flags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
        val defaults = DefaultExtractorsFactory().setTsExtractorFlags(flags)
        return ExtractorsFactory {
            val ts = TsExtractor(
                TsExtractor.MODE_SINGLE_PMT, 0, DefaultSubtitleParserFactory(), TimestampAdjuster(0),
                TtxPayloadFactory(DefaultTsPayloadReaderFactory(flags)), TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES
            )
            arrayOf<Extractor>(ts, *defaults.createExtractors())
        }
    }

    // ---- M879: teletext of a recording (for its subtitle pages) ----

    /**
     * The teletext packets of the recording ExoPlayer reads, each with its time on the player's
     * timeline (ms, [sk.tvhclient.shared.teletext.TeletextSubtitles.NO_TIME] = unknown). Called on
     * the loading thread, which runs ahead of the picture by the buffer; the buffer passed is
     * reused, so it has to be consumed before returning. Only for recordings — a live HTTP
     * channel's teletext is read from the feeder.
     */
    @Volatile var onTeletext: ((ByteArray, Int, Int, Long) -> Unit)? = null

    /** Media3's readers, plus ours for a private-data stream that carries teletext (descriptor 0x56 / 0x46). */
    private inner class TtxPayloadFactory(private val base: TsPayloadReader.Factory) : TsPayloadReader.Factory {
        override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> = base.createInitialPayloadReaders()

        override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
            base.createPayloadReader(streamType, esInfo)?.let { return it }
            // M883: only for a recording — a live channel's teletext comes from the feeder, and its
            // stream is left exactly as Media3 reads it (no reader, no log entry at every channel switch)
            if (!fileMode || !isTeletext(esInfo.descriptorBytes)) return null
            // M881: one entry per stream — on the box the subtitle pages of a recording never arrived and
            // nothing told whether the teletext stream was found at all
            CrashLogger.info(ctx, "Exo", "teletext stream in the programme table (stream type $streamType, recording=$fileMode)")
            return PesReader(TtxReader())
        }

        private fun isTeletext(d: ByteArray): Boolean {
            var p = 0
            while (p + 2 <= d.size) {
                val tag = d[p].toInt() and 0xFF
                if (tag == 0x56 || tag == 0x46) return true
                p += 2 + (d[p + 1].toInt() and 0xFF)
            }
            return false
        }
    }

    /** Collects one PES packet of teletext and hands its payload on; it creates no track in the player. */
    private inner class TtxReader : ElementaryStreamReader {
        private var buf = ByteArray(2048)
        private var size = 0
        private var open = false
        private var timeMs = sk.tvhclient.shared.teletext.TeletextSubtitles.NO_TIME
        private var packets = 0

        override fun seek() { size = 0; open = false }

        override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {}

        override fun packetStarted(pesTimeUs: Long, flags: Int) {
            size = 0
            open = true
            timeMs = if (pesTimeUs == C.TIME_UNSET) loadedMs else pesTimeUs / 1000L   // M882
        }

        override fun consume(data: ParsableByteArray) {
            if (!open) return
            val n = data.bytesLeft()
            if (n <= 0) return
            if (size + n > MAX_TTX_PES) { open = false; size = 0; return }   // not a teletext packet
            if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n))
            data.readBytes(buf, size, n)
            size += n
        }

        override fun packetFinished(isEndOfInput: Boolean) {
            if (!open) return
            open = false
            val cb = onTeletext
            // M881: the first packet and every 2000th one are noted (is the stream read, with what time, is it handed on)
            if (packets % 2000 == 0) CrashLogger.info(ctx, "Exo", "teletext packet #$packets: $size bytes, time " +
                (if (timeMs == sk.tvhclient.shared.teletext.TeletextSubtitles.NO_TIME) "unknown" else "$timeMs ms") +
                ", first byte 0x${if (size > 0) Integer.toHexString(buf[0].toInt() and 0xFF) else "-"}, handed on=${cb != null && fileMode}")
            packets++
            if (cb != null && fileMode && size > 0) runCatching { cb(buf, 0, size, timeMs) }
            size = 0
        }
    }

    private fun start(source: androidx.media3.exoplayer.source.MediaSource, file: Boolean = false, startMs: Long = 0L) {
        val p = player ?: build().also { player = it }
        fileMode = file
        fileUrl = null
        fileStartMs = startMs
        gen++
        active = true
        halted = false
        firstFrame = false
        everReady = false
        audioPicked = false
        measuredFps = 0f
        loadedMs = sk.tvhclient.shared.teletext.TeletextSubtitles.NO_TIME
        videoDecoder = null
        audioDecoder = null
        dropped = 0
        openedAt = SystemClock.elapsedRealtime()
        main.removeCallbacksAndMessages(null)
        if (file) main.postDelayed(loadTick, 1000L)   // M882
        runCatching {
            // M872: the stream's own subtitles stay off until one is picked in the menu
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        }
        cueView?.setCues(emptyList())
        if (startMs > 0L) p.setMediaSource(source, startMs) else p.setMediaSource(source)
        p.playWhenReady = true
        p.prepare()
        // the extractor waits for the format of every stream in the PMT: one that never sends data
        // (libVLC simply ignores it) would keep the channel buffering for ever
        val g = gen
        main.postDelayed({
            if (g != gen || !active || halted || everReady) return@postDelayed
            if (player?.playbackState == Player.STATE_BUFFERING && player?.playWhenReady == true)
                cb.onCannotPlay("not ready ${NOT_READY_MS / 1000} s after the open")
        }, NOT_READY_MS)
    }

    fun play() { player?.let { if (active) it.playWhenReady = true } }
    fun pause() { player?.let { if (active) it.playWhenReady = false } }

    /** Play is requested and the stream is open (true also while buffering), like libVLC's isPlaying for the controls. */
    val playing: Boolean
        get() {
            val p = player ?: return false
            return active && p.playWhenReady && p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED
        }

    /** M869: the playback position on the stream's own timeline (0 = its first packet), for the subtitle overlay. */
    fun positionMs(): Long = player?.let {
        if (!active) return@let 0L
        loadedMs = it.bufferedPosition   // M882: read here because the subtitle overlay asks on the main thread
        it.currentPosition
    } ?: 0L

    /**
     * M882: how far the loader has read (ms on the player's timeline), as last seen on the main
     * thread. A teletext packet without its own time takes it — measured on the box (13 Dec 2026):
     * a recording's teletext came with "time unknown", and a cue without a time is never shown.
     */
    @Volatile private var loadedMs = sk.tvhclient.shared.teletext.TeletextSubtitles.NO_TIME

    /** M882: keeps [loadedMs] fresh once a second while a recording plays (the overlay asks only when it has cues). */
    private val loadTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (!active || halted || !fileMode) return
            loadedMs = p.bufferedPosition
            main.postDelayed(this, 1000L)
        }
    }

    /** M869: the display aspect of the video (16:9 until it is known). */
    val aspect: Float get() = if (videoAspect > 0f) videoAspect else 16f / 9f

    /** M869: the frame rate the video track states, M871: or the measured one (0 = unknown yet). */
    fun frameRate(): Float = player?.videoFormat?.frameRate?.takeIf { it >= 10f && it <= 130f } ?: measuredFps

    // M871: many broadcast streams state no frame rate (over HTTP nothing else knows it either) — it is
    // measured from the presentation times of the pictures. M873: as the number of pictures over
    // the time they span, not the step between two of them: an interlaced channel comes out of the
    // decoder as 50 pictures a second whose times are not evenly spaced (the second field of a frame
    // gets a made-up time), and the single step read 60 fps for a 25i channel (measured over ADB
    // on 12 Dec 2026 — the display stayed at 59.94 Hz). Runs on the playback thread; the result
    // goes to the main one, snapped to the nearest usual rate.
    @Volatile private var measuredFps = 0f
    private var fpsGen = -1
    private var fpsFirstUs = Long.MIN_VALUE
    private var fpsLastUs = Long.MIN_VALUE
    private var fpsCount = 0
    private var fpsDone = false
    private val frameListener = VideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
        val g = gen
        if (fpsGen != g) { fpsGen = g; fpsCount = 0; fpsFirstUs = Long.MIN_VALUE; fpsDone = false }
        if (fpsDone) return@VideoFrameMetadataListener
        val last = fpsLastUs
        if (fpsFirstUs == Long.MIN_VALUE || presentationTimeUs < last || presentationTimeUs - last > 200_000L) {
            // the first picture, or a jump in the timeline: the count starts here
            fpsFirstUs = presentationTimeUs
            fpsLastUs = presentationTimeUs
            fpsCount = 0
            return@VideoFrameMetadataListener
        }
        fpsLastUs = presentationTimeUs
        fpsCount++
        if (fpsCount >= FPS_SAMPLES) {
            val span = presentationTimeUs - fpsFirstUs
            if (span <= 0L) { fpsFirstUs = Long.MIN_VALUE; return@VideoFrameMetadataListener }
            val raw = fpsCount * 1_000_000f / span
            val fps = USUAL_FPS.minByOrNull { kotlin.math.abs(it - raw) }
            if (fps == null || kotlin.math.abs(fps - raw) > 0.03f * fps) {
                fpsFirstUs = Long.MIN_VALUE   // not a usual rate (pictures were dropped): measure again
                return@VideoFrameMetadataListener
            }
            fpsDone = true
            main.post {
                if (g == gen && active) {
                    measuredFps = fps
                    CrashLogger.info(ctx, "Exo", "frame rate measured: $fps fps (raw $raw over $fpsCount pictures)")
                    cb.onFrameRate(fps)
                }
            }
        }
    }

    var volume: Float
        get() = player?.volume ?: 1f
        set(v) { player?.volume = v.coerceIn(0f, 1f) }

    /**
     * The paused input is dropped on purpose (the server subscription must not outlive a paused or
     * hidden player): the player stops reading and keeps the last picture; [active] stays, so the
     * activity still routes Play here — it then opens the channel afresh.
     */
    fun halt() {
        halted = true
        main.removeCallbacksAndMessages(null)
        runCatching { player?.stop() }
        report(false)
    }

    /** The stream leaves this engine (libVLC takes over, or the player closes). */
    fun stop() {
        if (!active && player == null) return
        active = false
        halted = true
        gen++
        main.removeCallbacksAndMessages(null)
        runCatching { player?.stop() }
        runCatching { player?.clearMediaItems() }
        fileMode = false
        fileUrl = null
        reportedPlaying = false
    }

    fun release() {
        active = false
        halted = true
        gen++
        main.removeCallbacksAndMessages(null)
        val p = player
        player = null
        if (p != null) {
            runCatching { p.removeListener(listener) }
            runCatching { p.clearVideoSurface() }
            runCatching { p.release() }
        }
        surface = null
        container = null
    }

    // ---- the video view ----

    /** The view for the composition: a container with a centred SurfaceView sized to the video's aspect. */
    fun createView(context: Context): View {
        val box = FrameLayout(context)
        box.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val sv = SurfaceView(context)
        // above libVLC's (idle) video surface, still below the window with the controls
        sv.setZOrderMediaOverlay(true)
        box.addView(sv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        box.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or2, ob ->
            if (r - l != or2 - ol || b - t != ob - ot) box.post { applyAspect() }
        }
        // M872: the cues of the stream's own subtitles, drawn over the picture
        val cv = ExoCueView(context) { android.graphics.Rect(sv.left, sv.top, sv.right, sv.bottom) }
        box.addView(cv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        cueView = cv
        container = box
        surface = sv
        player?.setVideoSurfaceView(sv)
        return box
    }

    /** The view left the composition. */
    fun viewReleased(view: View) {
        if (view !== container) return
        runCatching { player?.clearVideoSurfaceView(surface) }
        surface = null
        container = null
        cueView = null
    }

    private fun applyAspect() {
        val box = container ?: return
        val sv = surface ?: return
        val cw = box.width
        val ch = box.height
        if (cw <= 0 || ch <= 0) return
        val lp = sv.layoutParams as? FrameLayout.LayoutParams ?: return
        var w = cw
        var h = ch
        if (videoAspect > 0f) {
            if (videoAspect > cw.toFloat() / ch) h = (cw / videoAspect).roundToInt().coerceIn(1, ch)
            else w = (ch * videoAspect).roundToInt().coerceIn(1, cw)
        }
        if (lp.width != w || lp.height != h || lp.gravity != Gravity.CENTER) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            sv.layoutParams = lp
        }
    }

    // ---- tracks ----

    private fun audioGroups(): List<Tracks.Group> =
        player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 } ?: emptyList()

    /** The audio tracks for the menu; the id is the position among the audio tracks. */
    fun audioItems(): List<TrackItem> = audioGroups().mapIndexed { i, g ->
        val f = g.getTrackFormat(0)
        val lang = langDisplay(f.language)
        val codec = codecLabel(f.sampleMimeType)
        val name = when {
            lang != null && codec != null -> "$lang ($codec)"
            lang != null -> lang
            !f.label.isNullOrBlank() -> f.label!!
            codec != null -> "${ctx.getString(R.string.track_audio)} ${i + 1} ($codec)"
            else -> "${ctx.getString(R.string.track_audio)} ${i + 1}"
        }
        TrackItem(i, name)
    }

    fun currentAudioId(): Int = audioGroups().indexOfFirst { it.isSelected }

    fun selectAudio(id: Int) {
        val p = player ?: return
        val g = audioGroups().getOrNull(id) ?: return
        runCatching {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
        }
    }

    // ---- M872: the subtitles ExoPlayer itself decodes (DVB subtitles of an HTTP stream) ----

    private fun textGroups(): List<Tracks.Group> =
        player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_TEXT && it.length > 0 } ?: emptyList()

    /** The subtitle tracks for the menu; the id is the position among them. */
    fun textItems(): List<TrackItem> = textGroups().mapIndexed { i, g ->
        val f = g.getTrackFormat(0)
        TrackItem(i, langDisplay(f.language) ?: f.label?.takeIf { it.isNotBlank() }
            ?: "${ctx.getString(R.string.track_subtitles)} ${i + 1}")
    }

    /** The chosen subtitle track, -1 = off. */
    fun currentTextId(): Int = textGroups().indexOfFirst { it.isSelected }

    /** [id] from [textItems]; -1 switches the subtitles off. */
    fun selectText(id: Int) {
        val p = player ?: return
        val g = textGroups().getOrNull(id)
        runCatching {
            val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            p.trackSelectionParameters = if (g == null) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                else b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
        }
        if (g == null) cueView?.setCues(emptyList())
    }

    private fun codecLabel(mime: String?): String? = when (mime) {
        null -> null
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L2, MimeTypes.AUDIO_MPEG_L1 -> "MPEG"
        MimeTypes.AUDIO_AC3 -> "AC-3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "E-AC-3"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "DTS"
        else -> null
    }

    fun snapshot(): Snapshot? {
        val p = player ?: return null
        if (!active) return null
        val v: Format? = p.videoFormat
        val a: Format? = p.audioFormat
        return Snapshot(
            videoMime = v?.sampleMimeType,
            width = v?.width?.takeIf { it > 0 } ?: 0,
            height = v?.height?.takeIf { it > 0 } ?: 0,
            fps = v?.frameRate?.takeIf { it > 0f } ?: measuredFps,
            audioMime = a?.sampleMimeType,
            audioChannels = a?.channelCount?.takeIf { it > 0 } ?: 0,
            audioRate = a?.sampleRate?.takeIf { it > 0 } ?: 0,
            videoDecoder = videoDecoder, audioDecoder = audioDecoder, droppedFrames = dropped
        )
    }

    // ---- events ----

    private fun report(playing: Boolean) {
        if (reportedPlaying == playing) return
        reportedPlaying = playing
        cb.onPlayingChanged(playing)
    }

    /** No picture [NO_PICTURE_MS] after a video track was selected = the decoder swallows the frames. */
    private fun armPictureWatch() {
        val g = gen
        main.postDelayed({
            if (g != gen || !active || halted || firstFrame) return@postDelayed
            val p = player ?: return@postDelayed
            if (p.playWhenReady && p.playbackState == Player.STATE_READY) cb.onCannotPlay("no picture after ${NO_PICTURE_MS / 1000} s")
        }, NO_PICTURE_MS)
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!active) return
            when (playbackState) {
                Player.STATE_BUFFERING, Player.STATE_READY -> {
                    if (playbackState == Player.STATE_READY) {
                        // M876: a recording asked to start inside the file, but this file has no seeking
                        // here (no length, no index) — it would play from its beginning under a wrong clock
                        if (!everReady && fileMode && fileUrl != null && fileStartMs > 0L &&
                            player?.isCurrentMediaItemSeekable != true) {
                            everReady = true
                            cb.onCannotPlay("the recording cannot be opened at ${fileStartMs / 1000} s (no seeking)")
                            return
                        }
                        everReady = true
                    }
                    cb.onStreamActivity()
                    report(playing)
                }
                Player.STATE_ENDED -> {
                    report(false)
                    if (!halted) { if (fileMode) cb.onEnded() else cb.onDropout("end of stream") }
                }
                else -> report(false)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (active) report(playing)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (active && isPlaying) cb.onStarted()
        }

        override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
            if (active) cueView?.setCues(cueGroup.cues)
        }

        override fun onRenderedFirstFrame() {
            if (!active || firstFrame) return
            firstFrame = true
            CrashLogger.info(ctx, "Exo", "first picture ${SystemClock.elapsedRealtime() - openedAt} ms after the open" +
                (videoDecoder?.let { ", decoder $it" } ?: ""))
            cb.onFirstFrame()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            val par = if (videoSize.pixelWidthHeightRatio > 0f) videoSize.pixelWidthHeightRatio else 1f
            videoAspect = videoSize.width * par / videoSize.height
            applyAspect()
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!active) return
            val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
            val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
            if (video.isEmpty() && audio.isEmpty()) return
            cb.onTracks(video.isNotEmpty())
            // a track the device has no decoder for is left unselected — the stream would play without it
            if (video.isNotEmpty() && video.none { it.isSelected }) {
                cb.onCannotPlay("no decoder for video ${video[0].getTrackFormat(0).sampleMimeType}")
                return
            }
            if (audio.isNotEmpty() && audio.none { it.isSelected }) {
                cb.onCannotPlay("no decoder for audio ${audio.joinToString { it.getTrackFormat(0).sampleMimeType ?: "?" }}")
                return
            }
            if (video.isNotEmpty() && !firstFrame) armPictureWatch()
            if (!audioPicked && audio.size >= 2) {
                audioPicked = true
                val want = runCatching { cb.pickAudio(audioItems()) }.getOrNull()
                if (want != null && want != currentAudioId()) selectAudio(want)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!active || halted) return
            val what = "${error.errorCodeName} (${error.errorCode})" + (error.cause?.let { ": ${it.javaClass.simpleName} ${it.message ?: ""}" } ?: "")
            report(false)
            // 2xxx = input / network: the same as a dropout of the stream; everything else is this
            // engine's failure (parser 3xxx, decoder 4xxx, audio output 5xxx, unexpected 1xxx)
            if (error.errorCode in 2000..2999) cb.onDropout(what) else cb.onCannotPlay(what)
        }
    }

    private val analytics = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime, decoderName: String,
            initializedTimestampMs: Long, initializationDurationMs: Long
        ) { videoDecoder = decoderName }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime, decoderName: String,
            initializedTimestampMs: Long, initializationDurationMs: Long
        ) { audioDecoder = decoderName }

        override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
            dropped += droppedFrames
            if (VlcVerbosePref.get(ctx)) CrashLogger.info(ctx, "Exo", "dropped $droppedFrames pictures in $elapsedMs ms (total $dropped)")
        }

        override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
            if (VlcVerbosePref.get(ctx)) CrashLogger.info(ctx, "Exo", "audio underrun (buffer $bufferSizeMs ms, last feed $elapsedSinceLastFeedMs ms ago)")
        }
    }

    companion object {
        private const val NO_PICTURE_MS = 10_000L
        private const val NOT_READY_MS = 15_000L
        private const val FPS_SAMPLES = 150
        /** M879: a teletext PES packet is a few kB at most. */
        private const val MAX_TTX_PES = 256 * 1024
        private val USUAL_FPS = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)
    }
}

/**
 * M872: draws the cues of the subtitles ExoPlayer decodes — DVB subtitles are bitmaps placed by
 * fractions of the picture, anything with text goes centred near the bottom. [videoRect] is the
 * picture's rectangle inside this view.
 */
private class ExoCueView(context: Context, private val videoRect: () -> android.graphics.Rect) : View(context) {
    private var cues: List<androidx.media3.common.text.Cue> = emptyList()
    private val bitmapPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
    private val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textAlign = android.graphics.Paint.Align.CENTER
        setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
    }
    private val dst = android.graphics.RectF()

    fun setCues(list: List<androidx.media3.common.text.Cue>) {
        if (cues.isEmpty() && list.isEmpty()) return
        cues = list
        invalidate()
    }

    private fun anchored(start: Float, size: Float, anchor: Int): Float = when (anchor) {
        androidx.media3.common.text.Cue.ANCHOR_TYPE_MIDDLE -> start - size / 2f
        androidx.media3.common.text.Cue.ANCHOR_TYPE_END -> start - size
        else -> start
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        if (cues.isEmpty()) return
        val r = videoRect()
        val vw = r.width().toFloat()
        val vh = r.height().toFloat()
        if (vw <= 0f || vh <= 0f) return
        val unset = androidx.media3.common.text.Cue.DIMEN_UNSET
        var textLine = 0
        for (c in cues) {
            val bmp = c.bitmap
            if (bmp != null) {
                if (c.position == unset || c.line == unset || c.size == unset) continue
                val w = c.size * vw
                val h = if (c.bitmapHeight != unset) c.bitmapHeight * vh else w * bmp.height / bmp.width
                val x = anchored(r.left + c.position * vw, w, c.positionAnchor)
                val y = anchored(r.top + c.line * vh, h, c.lineAnchor)
                dst.set(x, y, x + w, y + h)
                canvas.drawBitmap(bmp, null, dst, bitmapPaint)
            } else {
                val text = c.text?.toString()?.trim().orEmpty()
                if (text.isEmpty()) continue
                textPaint.textSize = vh * 0.05f
                val lines = text.split('\n')
                for (line in lines.asReversed()) {
                    canvas.drawText(line, r.left + vw / 2f, r.bottom - vh * 0.06f - textLine * textPaint.textSize * 1.25f, textPaint)
                    textLine++
                }
            }
        }
    }
}

/**
 * M870: a live stream read from the feeder's pipe. Not seekable: it can be opened once, from the
 * start; a second open (ExoPlayer retrying after an error) fails and becomes a dropout, which the
 * player's reconnect answers with a new feeder. The descriptor belongs to the feeder — it is never
 * closed here.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
private class PipeDataSource(private val fd: java.io.FileDescriptor) : BaseDataSource(/* isNetwork = */ true) {
    private var input: java.io.FileInputStream? = null
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        if (opened || dataSpec.position != 0L) throw java.io.IOException("live pipe cannot be reopened or seeked")
        opened = true
        transferInitializing(dataSpec)
        input = java.io.FileInputStream(fd)
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val n = input?.read(buffer, offset, length) ?: -1
        if (n < 0) return C.RESULT_END_OF_INPUT
        bytesTransferred(n)
        return n
    }

    override fun getUri(): android.net.Uri? = if (input != null) URI else null

    override fun close() {
        if (input != null) { input = null; transferEnded() }
    }

    companion object {
        val URI: android.net.Uri = android.net.Uri.parse("pipe://live")
    }
}

/**
 * M867: the ExoPlayer engine of the player on the screen, for the parts of the UI that are built
 * around libVLC's MediaPlayer (the track menu). null / not active = libVLC has the stream.
 */
internal object ExoLive {
    @Volatile var engine: ExoEngine? = null
    val active: Boolean get() = engine?.active == true

    // ---- M879: the subtitle menu while ExoPlayer plays — its own subtitle tracks, then the
    // teletext subtitle pages of a recording (ids from TTX_SUB_ID_BASE, as in the HTSP menu) ----

    /** The teletext subtitle pages on offer (the activity supplies them; none outside a recording). */
    @Volatile var ttxItems: () -> List<TrackItem> = { emptyList() }
    /** The menu id of the teletext page shown, -1 = none. */
    @Volatile var ttxCurrent: () -> Int = { -1 }
    /** A teletext page was chosen (its number), or -1 when anything else was. */
    @Volatile var onPickTtx: (Int) -> Unit = {}

    fun textMenuItems(): List<TrackItem> = (engine?.textItems() ?: emptyList()) + ttxItems()

    fun textMenuCurrent(): Int = ttxCurrent().takeIf { it >= 0 } ?: (engine?.currentTextId() ?: -1)

    fun pickText(id: Int) {
        val page = ttxSubPageOf(id)
        if (page >= 0) {
            engine?.selectText(-1)
            onPickTtx(page)
        } else {
            onPickTtx(-1)
            engine?.selectText(id)
        }
    }
}
