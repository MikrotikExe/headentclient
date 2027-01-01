package sk.tvhclient.android

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.MediaPlayer
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.htsp.TimeshiftStart
import sk.tvhclient.shared.model.TvhServer

/**
 * M655: opening a stream in the player (extracted from PlayerActivity): direct HTTP, HTTP via
 * feeder (digest-only, M255), DVR via feeder (M253), HTSP live (M162) and auth auto-detection
 * (M390) including the fix for an old HTSP channel identity in HTTP mode (M390-fix4).
 *
 * The order of steps in each path is identical to the original code: ensureHealthyPlayer (M539) ->
 * teletext reset (M552) -> stopping the feeders + HTSP flags -> resetTimeshift -> URL ->
 * medium -> startPlayback (M539-fix2). The state is held by [StreamState]; whatever touches the activity
 * (player, teletext, subtitle overlay, playlist) goes through [Hooks].
 */
internal class StreamOpener(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val stream: StreamState,
    private val live: LiveSession,
    private val media: MediaFactory,
    private val tracks: TrackState,
    private val player: () -> MediaPlayer,
    private val hooks: Hooks
) {
    interface Hooks {
        /** M737 (audit K7): the player was torn down (closing) — nothing may open a stream on it any more. */
        fun tornDown(): Boolean
        fun ensureHealthyPlayer()          // M539
        fun startPlayback()                // M539-fix2
        /** M916 (issue #99): the player is not seen - [open] is kept for the return and nothing starts now. */
        fun deferWhileHidden(open: () -> Unit): Boolean = false
        fun resetTimeshift()
        /** A live HTSP start with timeshift -> engage it right away (TimeshiftTuningPref.autoStart). */
        fun engageTimeshiftAtStart()
        /** Issue #120: [change] adds or takes away buttons of the controls, which may be on screen: the focus stays on its button. */
        fun keepControlFocus(change: () -> Unit)
        /** closeTeletext() + teletext.reset() (M552/M553). */
        fun resetTeletext()
        fun teletextSetHtspAvailable(available: Boolean)
        /** M808: [targetMs] = the packet's time on the player's timeline (teletext subtitles). */
        fun teletextFeedHtsp(es: ByteArray, off: Int, len: Int, targetMs: Long)   // M833: a slice of the HTSP message
        /** MXT3: a TELETEXT track other than the first one (only its subtitle pages are used). */
        fun teletextFeedHtspExtra(es: ByteArray, off: Int, len: Int, targetMs: Long) {}
        /** M713: live HTTP through the feeder — teletext is read from the same stream. */
        fun teletextAttachFeeder(feeder: HttpTsFeeder)
        fun subtitlePage(page: sk.tvhclient.shared.htsp.DvbSubtitleDecoder.DecodedPage, ms: Long)
        fun subtitleReset()
        /** M715: an HTSP stream lost its tuner to a recording and waits for it (any thread). */
        fun onWaitingForTuner()
        /** M714: a live channel went straight into libVLC — the activity arms its start watchdog. */
        fun onDirectLiveStart()
        /** Substitute channel name used when fixing the identity (EXTRA_TITLE from the intent). */
        fun fallbackTitle(): String?
        /** M727: a TS seek landed at file time [fileMs] (read from the file's own clock) — main thread. */
        fun onDvrSeekLanded(fileMs: Long)
        /** M722: the video codec of the live stream is known (HTSP subscriptionStart) — any thread. M730: + height (0 = unknown). */
        fun onVideoCodec(codec: String, height: Int, fps: Int)
        /** M724: the HTSP stream source / signal for the info window — any thread; null = a new stream starts. */
        fun onSourceInfo(info: sk.tvhclient.shared.htsp.HtspSourceInfo?)
        fun onSignal(sig: sk.tvhclient.shared.htsp.HtspSignal)
        /** M771 (issue #41): turn on the channel's remembered HTSP subtitles once the list is known. */
        fun restoreHtspSub(subs: List<sk.tvhclient.shared.htsp.TsMuxer.SubtitleInfo>)
        /** M867: the live HTSP channel about to open should play in ExoPlayer (setting, not radio, not refused before). */
        fun exoWanted(): Boolean = false
        /** M867: ExoPlayer opens the loopback URL of the HTSP feeder and shows its surface. */
        fun exoOpen(url: String) {}
        /** M870: ExoPlayer reads the live stream of the HTTP feeder from its pipe. */
        fun exoOpenPipe(fd: java.io.FileDescriptor, file: Boolean = false) {}
        /** M876: ExoPlayer is chosen for recordings and the archive (and has not been refused). */
        fun exoDvrWanted(): Boolean = false
        /** M876: the recording at [url] opens in ExoPlayer at [startMs] of the file. */
        fun exoOpenFile(url: String, startMs: Long) {}
        /** M876: seek the recording ExoPlayer already plays; false = it has to be opened again. */
        fun exoSeekFile(url: String, ms: Long): Boolean = false
        /** M867: the stream leaves ExoPlayer (libVLC gets a medium); a no-op when it is not in use. */
        fun exoStop() {}
    }

    /** M747: the latest medium handed to [setMediaAndPlay]; an older deferred one is dropped. */
    private var mediaGen = 0

    /**
     * M747 (audit R9): hands [m] to the player and starts playback (+ [after]) WITHOUT the main thread
     * waiting for libVLC. When the player still has a medium (an input thread may be alive), it is
     * stopped on a worker first ([VlcEngine.stopThen]) and the medium is set when that is done; only the
     * newest request is carried out. A player without a medium (the first open) is set directly.
     */
    private fun setMediaAndPlay(m: org.videolan.libvlc.Media, after: () -> Unit = {}) {
        hooks.exoStop()   // M867: every libVLC medium ends an ExoPlayer stream
        val mp = player()
        val gen = ++mediaGen
        val hadMedia = runCatching { mp.media?.let { it.release(); true } ?: false }.getOrDefault(true)
        if (!hadMedia && !VlcEngine.isStopping(mp)) {
            mp.media = m
            m.release()
            hooks.startPlayback()
            after()
            return
        }
        VlcEngine.stopThen(mp) {
            if (gen != mediaGen || hooks.tornDown() || player() !== mp) { runCatching { m.release() }; return@stopThen }
            mp.media = m
            m.release()
            hooks.startPlayback()
            after()
        }
    }

    /** M876: libVLC lets go of what it played (a medium still waiting for its stop is dropped) — ExoPlayer takes the stream. */
    private fun idleVlc() {
        mediaGen++
        startPositionJob?.cancel(); startPositionJob = null
        tsSeekJob?.cancel(); tsSeekJob = null
        val mp = player()
        val hadMedia = runCatching { mp.media?.let { it.release(); true } ?: false }.getOrDefault(false)
        if (hadMedia) VlcEngine.stopThen(mp) {}
    }

    /** M876: a recording (not a live /stream/ URL) that ExoPlayer should play. */
    private fun exoFile(url: String): Boolean = !url.contains("/stream/") && hooks.exoDvrWanted()

    /** M722: what the current live channel's video looked like last time (ChannelCodecMemo), null = unknown. */
    private fun liveCodec(): ChannelCodecMemo.Memo? =
        ChannelCodecMemo.get(ctx, live.server?.id, live.currentUuid())

    /** M255 — live over HTTP on a digest-only server: download via the feeder (same
     *  as DVR), because libVLC cannot handle digest via the URL. No seek is needed for live. */
    fun playLiveViaFeeder(server: TvhServer, url: String) {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        if (hooks.deferWhileHidden { playLiveViaFeeder(server, url) }) return   // M916
        hooks.ensureHealthyPlayer()
        hooks.resetTeletext()
        stream.resetForHttp(keepHttpFeeder = true)
        hooks.resetTimeshift()
        stream.currentStreamUrl = url
        opened = true   // M940: a server without a login opens its recordings this way too
        hooks.onSourceInfo(null)   // M724
        val feeder = HttpTsFeeder(server, MediaFactory.stripCreds(url), 0L)
        stream.httpFeeder = feeder
        hooks.teletextAttachFeeder(feeder)   // M713: before start, so the PMT is not missed
        val fd = feeder.start(scope)
        val m = media.forFeeder(fd, media.feederDemuxFor(url), BufferPref.ms(ctx), liveCodec())   // M381/M509/M722
        setMediaAndPlay(m)   // M747
    }

    /**
     * M870: live over HTTP in ExoPlayer. The stream always goes through [HttpTsFeeder] (OkHttp: basic
     * and digest auth, the connection-limit answer, teletext read from the same stream) and
     * ExoPlayer reads the feeder's pipe; libVLC lets go of whatever it played and idles.
     */
    private fun playLiveExoHttp(server: TvhServer, url: String) {
        if (hooks.tornDown()) return
        if (hooks.deferWhileHidden { playLiveExoHttp(server, url) }) return   // M916
        hooks.resetTeletext()
        stream.resetForHttp(keepHttpFeeder = true)
        hooks.resetTimeshift()
        stream.currentStreamUrl = url
        opened = true   // M940: a server without a login opens its recordings this way too
        hooks.onSourceInfo(null)
        val feeder = HttpTsFeeder(server, MediaFactory.stripCreds(url), 0L)
        stream.httpFeeder = feeder
        hooks.teletextAttachFeeder(feeder)
        val fd = feeder.start(scope)
        mediaGen++   // a libVLC medium still waiting for its stop is dropped
        val mp = player()
        val hadMedia = runCatching { mp.media?.let { it.release(); true } ?: false }.getOrDefault(false)
        if (hadMedia) VlcEngine.stopThen(mp) {}
        stream.exoLive = true
        hooks.exoOpenPipe(fd)
    }

    /** M390-fix4: in HTTP mode an old (HTSP numeric) channel identity arrived —
     *  the server rejects it (HTTP 400). Find the correct uuid via REST by channel name
     *  or number, fix the playlist and play with the corrected uuid.
     *  Returns true if it handles the url itself (it started an asynchronous resolution). */
    private fun healStaleLiveId(server: TvhServer, url: String): Boolean {
        val pathId = MediaFactory.stripCreds(url).substringAfter("/stream/channel/", "").substringBefore('?')
        if (pathId.isBlank() || MediaFactory.looksLikeRestUuid(pathId)) return false
        val entry = LivePlaylist.channels.firstOrNull { it.uuid == pathId }
        val wantName = entry?.name ?: live.names.getOrNull(live.index) ?: hooks.fallbackTitle()
        val wantNum = entry?.number ?: 0
        scope.launch {
            val fixed = withContext(Dispatchers.IO) {
                runCatching {
                    val api = Tvh.apiFor(server)
                    try {
                        val chs = api.channels()
                        (wantName?.let { n -> chs.firstOrNull { it.name.equals(n, ignoreCase = true) } }
                            ?: if (wantNum > 0) chs.firstOrNull { (it.number ?: -1) == wantNum } else null)
                            ?.uuid
                    } finally { api.close() }
                }.getOrNull()
            }
            // M739 (audit B8): the viewer zapped on meanwhile — this answer is for a channel no longer wanted
            if (stream.currentStreamUrl != url) return@launch
            if (fixed != null && MediaFactory.looksLikeRestUuid(fixed)) {
                LivePlaylist.channels = LivePlaylist.channels.map { if (it.uuid == pathId) it.copy(uuid = fixed) else it }
                LivePlaylist.allChannels = LivePlaylist.allChannels.map { if (it.uuid == pathId) it.copy(uuid = fixed) else it }
                live.uuids = live.uuids.map { if (it == pathId) fixed else it }
                if (live.playingUuid == pathId) live.playingUuid = fixed   // M903
                // M832: the player's own rows too — the next EPG refresh enriches THEM by uuid (M818) and
                // writes them back into LivePlaylist.channels, which undid the heal there and left the
                // rows out of step with live.uuids (M826: rows and uuids describe the same list)
                live.channelsState.value = live.channelsState.value.map { if (it.uuid == pathId) it.copy(uuid = fixed) else it }
                val newUrl = Tvh.liveUrl(server, fixed, wantName, server.profile.ifBlank { "pass" })
                stream.currentStreamUrl = newUrl
                playLiveAuto(server, newUrl)
            } else {
                playHttp(url)   // not found -> the original path (reconnect will report it)
            }
        }
        return true
    }

    /** Live HTTP with auth auto-detection: digest-only -> feeder, otherwise the direct path. */
    fun playLiveAuto(server: TvhServer, url: String) {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        if (server.connectionMode != "htsp" && healStaleLiveId(server, url)) return
        if (hooks.exoWanted()) { playLiveExoHttp(server, url); return }   // M870
        // M713: without an account only if teletext has not already switched this session to the feeder
        if (server.username.isEmpty() && stream.liveNeedsFeeder != true) { playHttp(url); return }
        val cached = stream.liveNeedsFeeder
        if (cached != null) {
            if (cached) playLiveViaFeeder(server, url) else playHttp(url)
            return
        }
        scope.launch {
            // M390: null = the probe failed -> try the direct path, but do not cache the result;
            // if the direct path fails, scheduleReconnect switches to the feeder.
            val nf = withContext(Dispatchers.IO) { DvrAuthProbe.needsFeederOrNull(server, MediaFactory.stripCreds(url)) }
            stream.liveNeedsFeeder = nf
            // M739 (audit B8): a slow probe of channel B must not replace channel C started meanwhile
            if (stream.currentStreamUrl != url) return@launch
            if (nf == true) playLiveViaFeeder(server, url) else playHttp(url)
        }
    }

    /**
     * M940: a recording has been handed to the player. Its first opening checks the login and the
     * container over the network first; a seek made before that ended opened the stream by itself
     * and was then replaced by the opening - from the beginning.
     */
    var opened = false
        private set

    /** Ordinary HTTP playback (stops any HTSP feed). */
    fun playHttp(url: String) {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        if (hooks.deferWhileHidden { playHttp(url) }) return   // M916
        hooks.ensureHealthyPlayer()
        hooks.resetTeletext()
        stream.resetForHttp(keepHttpFeeder = false)
        hooks.resetTimeshift()
        stream.currentStreamUrl = url
        opened = true   // M940
        hooks.onSourceInfo(null)   // M724: HTTP has no source info
        if (exoFile(url)) {   // M876: the recording plays in ExoPlayer (its own Range requests, native seeking)
            idleVlc()
            hooks.exoOpenFile(url, 0L)
            return
        }
        // M722: a live channel brings its remembered codec (MPEG-2 -> software); a recording not
        val m = media.forUrl(url, demuxFor(url), if (url.contains("/stream/")) liveCodec() else null)   // M703
        setMediaAndPlay(m) {   // M747
            if (url.contains("/stream/")) hooks.onDirectLiveStart()   // M714
        }
    }

    /** M703: avformat (with a fallback) for a Matroska recording, the default demuxer otherwise. */
    private fun demuxFor(url: String): String? = if (url == stream.avformatUrl) "avformat,any" else null

    /**
     * M253 — DVR/archive via HttpTsFeeder: the app downloads the dvrfile with digest auth
     * (OkHttp + DigestAuthenticator from shared/net) and feeds libVLC through a pipe. Same principle as
     * HTSP live; solves digest-only servers where libVLC cannot handle creds in the URL
     * (user:pass@host). startByte = an optional offset for resume via HTTP Range.
     */
    fun playDvrViaFeeder(server: TvhServer, url: String, startByte: Long = 0L) {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        if (hooks.deferWhileHidden { playDvrViaFeeder(server, url, startByte) }) return   // M916
        hooks.ensureHealthyPlayer()
        hooks.resetTeletext()   // archive: teletext for live only so far
        stream.resetForHttp(keepHttpFeeder = true)
        hooks.resetTimeshift()
        stream.currentStreamUrl = url
        opened = true   // M940
        val feeder = HttpTsFeeder(server, MediaFactory.stripCreds(url), startByte)
        stream.httpFeeder = feeder
        val fd = feeder.start(scope)
        if (exoFile(url)) {   // M876: the pipe goes to ExoPlayer (it cannot seek either — a seek restarts the feed)
            idleVlc()
            hooks.exoOpenPipe(fd, file = true)
            return
        }
        // M509: do NOT force the TS demuxer (demux = null). A recording can be in any container
        // depending on the DVR profile (matroska, mp4, webm) — hard-coded ts meant that
        // VLC did not parse the file, found no video track and the app showed black with
        // the radio logo. The file is read from the beginning, so it determines the container
        // reliably by itself (EBML / ftyp / TS sync header).
        val m = media.forFeeder(fd, null, BufferPref.htspMs(ctx))
        setMediaAndPlay(m)   // M747 (the archive-seek ANR: setMedia joined the old input on the main thread)
    }

    /**
     * M162 — a live channel over HTSP (remuxed to MPEG-TS, fed to libVLC through a pipe).
     * Returns true if it started successfully. Used only if timeshift is enabled and the server
     * supports it; otherwise the HTTP path remains.
     */
    fun playHtspLive(server: TvhServer, channelId: Long, timeshift: Boolean): Boolean {
        if (hooks.tornDown()) return false   // M737
        // M916: "started" for the caller, which then keeps the channel on HTSP
        if (hooks.deferWhileHidden { playHtspLive(server, channelId, timeshift) }) {
            // issue #120: the stream before may still wait for its answer - it must not change what the
            // waiting opening goes by (that one asks on its own connection)
            stream.htspFeeder?.onTimeshiftKnown = null
            return true
        }
        return try {
            hooks.ensureHealthyPlayer()
            stream.htspFeeder?.stop()
            stream.httpFeeder?.stop(); stream.httpFeeder = null
            // M867: live TV in ExoPlayer (M869: with our own subtitles, M872: with timeshift)
            val useExo = hooks.exoWanted()
            // issue #120: the server could not be asked about timeshift — the stream's own connection
            // tells, so the medium is opened in a way that suits both answers
            val late = !timeshift && stream.tsUnknown && TimeshiftPref.get(ctx)
            val mayShift = timeshift || late
            val feeder = HtspTsFeeder(server, if (timeshift) TimeshiftStart.PERIOD_SEC else 0, timeshiftAsked = !late)
            stream.htspFeeder = feeder
            if (late) feeder.onTimeshiftKnown = { has -> timeshiftKnown(feeder, has) }
            // our own subtitles: send the decoded page to the overlay (it syncs on time)
            feeder.onSubtitlePage = { page, ms -> hooks.subtitlePage(page, ms) }
            hooks.subtitleReset()
            // M552: teletext — the TELETEXT track goes to our own decoder, not to libVLC
            hooks.resetTeletext()
            feeder.onTeletextAvailable = { a -> hooks.teletextSetHtspAvailable(a) }
            feeder.onTeletext = { es, off, len, ms -> hooks.teletextFeedHtsp(es, off, len, ms) }   // M808: + the time
            feeder.onTeletextExtra = { es, off, len, ms -> hooks.teletextFeedHtspExtra(es, off, len, ms) }   // MXT3
            feeder.onSubsDiag = { msg -> CrashLogger.info(ctx, "Subs", msg) }   // MXT3
            feeder.onWaitingForTuner = { hooks.onWaitingForTuner() }   // M715
            feeder.onVideoCodec = { c, h, f -> hooks.onVideoCodec(c, h, f) }  // M722 / M730 / M758
            feeder.onSourceInfo = { si -> hooks.onSourceInfo(si) }      // M724
            feeder.onSignal = { sg -> hooks.onSignal(sg) }              // M724
            feeder.onSubtitleStreams = { subs -> hooks.restoreHtspSub(subs) }   // M771
            feeder.onServerDrops = { msg -> CrashLogger.report(ctx, "HTSP.drops", msg) }   // M757
            if (VlcVerbosePref.get(ctx)) feeder.onDiag = { msg -> CrashLogger.report(ctx, "HtspTsFeeder", msg) }   // M732
            hooks.onSourceInfo(null)
            // a new channel = a new subtitle list, reset the chosen language
            tracks.selectedSubEs.value = -1
            tracks.desiredSubName = null
            hooks.resetTimeshift()
            // timeshift tuning: engaged from the start, the old position dropped on a jump, optional
            // timing log of each jump and the libVLC buffer of the timeshift path (all opt-in except the drop)
            if (timeshift && TimeshiftTuningPref.autoStart(ctx)) hooks.engageTimeshiftAtStart()
            feeder.flushOnSeek = TimeshiftTuningPref.flushOnSeek(ctx)
            if (TimeshiftTuningPref.seekLog(ctx)) feeder.onSkipEvent = { e -> TsSeekLog.event(ctx, "feeder: $e") }
            if (useExo) {
                // M867: the feeder's MPEG-TS over the loopback bridge (M754) straight into ExoPlayer;
                // libVLC lets go of whatever it played (a recording, the previous channel) and idles.
                // M872: with timeshift the stream goes through the feeder's pipe instead — a jump
                // swaps in a new pipe (the clean jump), which the bridge cannot do.
                val pipe = if (mayShift) feeder.start(channelId, scope, live.server?.profile) else null
                val url = if (pipe == null) feeder.startHttp(channelId, scope, live.server?.profile) else null
                mediaGen++   // a libVLC medium still waiting for its stop is dropped
                val mp = player()
                val hadMedia = runCatching { mp.media?.let { it.release(); true } ?: false }.getOrDefault(false)
                if (hadMedia) VlcEngine.stopThen(mp) {}
                stream.exoLive = true
                if (pipe != null) hooks.exoOpenPipe(pipe) else hooks.exoOpen(url!!)
                return true
            }
            val cachingMs = if (mayShift) TimeshiftTuningPref.htspLiveCachingMs(ctx) else BufferPref.htspMs(ctx)
            val m = if (HtspHttpBridgePref.get(ctx)) {
                // M754: libVLC reads the stream over loopback HTTP as a live network stream — the
                // network buffer of the HTTP path applies (per medium, the global value may differ)
                val url = feeder.startHttp(channelId, scope, live.server?.profile)
                val netMs = if (mayShift && TimeshiftTuningPref.playerBuffer(ctx) != TimeshiftTuningPref.BUF_AUTO)
                    cachingMs else BufferPref.ms(ctx)
                media.forUrl(url, "ts", liveCodec()).also { it.addOption(":network-caching=$netMs") }
            } else {
                val fd = feeder.start(channelId, scope, live.server?.profile)   // M476
                media.forFeeder(fd, "ts", cachingMs, liveCodec())   // M722
            }
            setMediaAndPlay(m)   // M747
            true
        } catch (e: Throwable) {
            stream.htspFeeder?.stop()
            stream.htspFeeder = null
            hooks.exoStop()   // M867
            false
        }
    }

    /** Issue #120: the open connection of [feeder] told whether the server has timeshift. */
    private fun timeshiftKnown(feeder: HtspTsFeeder, has: Boolean) {
        if (hooks.tornDown() || stream.htspFeeder !== feeder) return   // another channel meanwhile
        stream.tsUnknown = false
        hooks.keepControlFocus {
            stream.htspLive = has
            if (has && TimeshiftTuningPref.autoStart(ctx)) hooks.engageTimeshiftAtStart()
        }
    }

    /**
     * The clean timeshift jump: a NEW libVLC medium on the new pipe of the running
     * HTSP subscription (already moved to the new position). [closeOld] closes the old pipe; it runs
     * once libVLC has stopped the old medium (closing earlier = an end of stream = a reconnect),
     * with a fallback in case a newer jump superseded this one before it started.
     */
    fun openTimeshiftPipe(fd: java.io.FileDescriptor, closeOld: () -> Unit) {
        if (hooks.tornDown()) { closeOld(); return }
        if (stream.exoLive) {
            // M872: ExoPlayer starts afresh on the new pipe; the old one is closed once it has let go
            hooks.exoOpenPipe(fd)
            scope.launch { kotlinx.coroutines.delay(1_500); closeOld() }
            return
        }
        val m = media.forFeeder(fd, "ts", TimeshiftTuningPref.htspLiveCachingMs(ctx), liveCodec())
        setMediaAndPlay(m) { closeOld() }
        scope.launch { kotlinx.coroutines.delay(10_000); closeOld() }
    }

    // ---- M670: reconnect / reopen / seek (lambda bodies from the activity) ----

    /** A direct HTTP medium without resetting the feeders/teletext (reconnect, reopen, seek), optionally with :start-time. */
    private fun playUrlDirect(url: String, startTimeSec: Long?, startFraction: Float? = null) {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        startPositionJob?.cancel(); startPositionJob = null
        onStartPosition?.invoke(StartPosition.NONE)   // M939
        if (exoFile(url)) {   // M876: ExoPlayer starts at the time (it finds the place by the file's own clock)
            idleVlc()
            val ms = startTimeSec?.let { it * 1000L } ?: 0L
            hooks.exoOpenFile(url, ms)
            return
        }
        hooks.ensureHealthyPlayer()   // M539
        // M730 (audit B8): a live reconnect keeps the channel's codec hint — without it the 3rd+ reconnect
        // of an MPEG-2 channel went back to the hardware decoder and the one-off codec restart was spent
        val m = media.forUrl(url, demuxFor(url), if (url.contains("/stream/")) liveCodec() else null)   // M703
        // M706: a TS recording starts at a position, not at a time (see StreamState.tsUrl)
        val byPosition = startFraction != null && url == stream.tsUrl
        if (startTimeSec != null && !byPosition) m.addOption(":start-time=$startTimeSec")
        // M727: the position is a BYTE fraction. Without this libVLC's TS demuxer maps it onto its own
        // time span (pcr first .. the last dts seen so far — near the start right after opening).
        if (byPosition) m.addOption(":ts-seek-percent")
        if (byPosition) onStartPosition?.invoke(StartPosition.PENDING)   // M939
        setMediaAndPlay(m) {   // M747; M539-fix2
            if (byPosition) applyStartPosition(url, startFraction!!)
        }
    }

    /**
     * M939: a TS recording opened at a position starts at its beginning and jumps once libVLC can seek
     * ([applyStartPosition]) - the activity keeps the picture covered until that has happened.
     */
    enum class StartPosition { NONE, PENDING, APPLIED }
    var onStartPosition: ((StartPosition) -> Unit)? = null

    private var startPositionJob: Job? = null
    /** M727: the pending TS seek (locate + restart); a newer seek cancels it. */
    private var tsSeekJob: Job? = null

    /** M706: once libVLC reports the new HTTP stream as seekable, jump to [fraction] (a byte position). */
    private fun applyStartPosition(url: String, fraction: Float) {
        val p = player()
        val f = fraction.coerceIn(0f, 0.999f)
        startPositionJob = scope.launch {
            val until = SystemClock.elapsedRealtime() + 15_000L
            while (SystemClock.elapsedRealtime() < until) {
                if (player() !== p || stream.currentStreamUrl != url) return@launch   // rebuilt / another stream
                if (p.isSeekable) {
                    p.position = f
                    onStartPosition?.invoke(StartPosition.APPLIED)   // M939
                    return@launch
                }
                delay(100)
            }
            onStartPosition?.invoke(StartPosition.APPLIED)   // M939: no jump any more, it plays from where it is
            CrashLogger.report(ctx, "StreamOpener.tsSeek", "stream not seekable, start position $f skipped")
        }
    }

    /** M706: [fileMs] as a fraction of a file [fileDurMs] long (a byte estimate, as with the feeder); null = unknown. */
    private fun fractionOf(fileMs: Long, fileDurMs: Long): Float? =
        if (fileDurMs > 0) (fileMs.toDouble() / fileDurMs).toFloat().coerceIn(0f, 0.999f) else null

    /** One attempt to reconnect the live stream (ReconnectController.scheduleReconnect). */
    fun reconnectAttempt(attempt: Int, seekable: Boolean) {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        if (!seekable && live.isPinOwed()) return   // M904 (issue #63)
        val srv = live.server
        val cid = live.currentUuid()?.toLongOrNull()
        val url = stream.currentStreamUrl
        if (stream.htspStream && srv != null && cid != null) {
            // HTSP channel -> hook it up via HTSP again (keeps HTSP/timeshift)
            playHtspLive(srv, cid, stream.htspLive)
        } else if (srv != null && url != null && hooks.exoWanted()) {
            playLiveExoHttp(srv, url)   // M870
        } else if (stream.liveNeedsFeeder == true && srv != null && url != null) {
            playLiveViaFeeder(srv, url)   // HTTP digest-only -> feeder
        } else if (url != null) {
            // M390: direct HTTP live crashes in libVLC on some boxes (auth/transport),
            // even though the feeder (OkHttp -> pipe) works — after the 2nd failed attempt switch to the feeder.
            if (attempt >= 2 && !seekable && srv != null && srv.username.isNotEmpty()) {
                stream.liveNeedsFeeder = true
                playLiveViaFeeder(srv, url)
            } else if (attempt == 1 && !seekable && srv != null) {
                // M694: the first attempt goes through the feeder (without remembering it): libVLC does
                // not tell us the HTTP status, OkHttp does — so a refusal because of the account's
                // connection limit is recognised here and the player shows it instead of retrying.
                // It is a real playback attempt, not an extra probe (a probe on the stream URL
                // would itself take the account's only slot, M394).
                playLiveViaFeeder(srv, url)
            } else {
                stream.httpFeeder?.stop(); stream.httpFeeder = null   // M694: the attempt-1 feeder must not keep its connection
                playUrlDirect(url, null)   // ordinary HTTP
            }
        }
    }

    /** Restarts the current live channel by the same path (HTSP / feeder / HTTP) — after a player swap. */
    fun replayCurrentLive() {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        if (live.isPinOwed()) return   // M904 (issue #63)
        val srv = live.server
        val cid = live.currentUuid()?.toLongOrNull()
        val url = stream.currentStreamUrl
        runCatching {
            if (stream.htspStream && srv != null && cid != null) {
                playHtspLive(srv, cid, stream.htspLive)
            } else if (srv != null && url != null && hooks.exoWanted()) {
                playLiveExoHttp(srv, url)   // M870
            } else if ((stream.liveNeedsFeeder == true || stream.httpFeeder != null) && srv != null && url != null) {
                // a live feeder is also in use after reconnect attempt 1 (M694), which does not set liveNeedsFeeder
                playLiveViaFeeder(srv, url)
            } else if (url != null) {
                playHttp(url)
            }
        }
    }

    /** In-progress recording: reopen the stream from [startSec] (feeder: from the point we got to). */
    fun reopenDvrAt(url: String, startSec: Long, fileDurMs: Long = 0L) {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        if (stream.dvrViaFeeder) {
            // continue from the point we got to (a growing file) via HTTP Range
            val srv = live.server ?: return
            val from = stream.httpFeeder?.bytesWritten ?: 0L
            playDvrViaFeeder(srv, url, from)
        } else {
            playUrlDirect(url, startSec, fractionOf(startSec * 1000L, fileDurMs))   // M706
        }
    }

    /**
     * Seek a DVR recording by REBUILDING the stream: direct URL -> a new Media with :start-time
     * (libVLC seeks via HTTP Range); feeder/pipe -> restart the HTTP feed at an estimated
     * byte offset (a pipe cannot be seeked). [fileMs] = target time in the file, [offsetMs] = start of the
     * programme in the file, [fromMs] = where we are seeking from, [dur] = currently recorded duration of the programme.
     */
    /**
     * M921: told when a seek of a recording has really replaced the stream. The seek by the file's
     * time index first looks the place up over the network, and until then the old stream goes on
     * playing - the resume after opening a recording must not take its picture for the new one.
     */
    var onDvrSeekApplied: (() -> Unit)? = null

    fun seekDvrFile(url: String, fileMs: Long, offsetMs: Long, fromMs: Long, dur: Long) {
        if (hooks.tornDown()) return   // M737: closing — no stream on a torn-down player
        // M727 (issue #28): a finished TS recording — find the byte by the file's own clock
        // (a few short Range reads), start there and seed the bar with the time actually found.
        // Falls back to the old estimate when the index is not usable.
        if (!stream.dvrViaFeeder && exoFile(url)) {   // M876: ExoPlayer seeks inside the open file, or opens it at the time
            tsSeekJob?.cancel(); tsSeekJob = null
            if (!hooks.exoSeekFile(url, fileMs)) { idleVlc(); hooks.exoOpenFile(url, fileMs) }
            onDvrSeekApplied?.invoke()
            return
        }
        val idx = stream.tsIndex
        if (!stream.dvrViaFeeder && idx != null && url == stream.tsUrl) {
            tsSeekJob?.cancel()
            tsSeekJob = scope.launch {
                val loc = withContext(Dispatchers.IO) { idx.locate(fileMs) }
                if (stream.currentStreamUrl != url || stream.tsIndex !== idx) return@launch
                onDvrSeekApplied?.invoke()
                val size = idx.sizeBytes
                if (loc != null && size > 0) {
                    playUrlDirect(url, null, (loc.first.toDouble() / size).toFloat())
                    hooks.onDvrSeekLanded(loc.second)
                } else {
                    playUrlDirect(url, fileMs / 1000, fractionOf(fileMs, offsetMs + dur))
                }
            }
            return
        }
        onDvrSeekApplied?.invoke()
        runCatching {
            if (stream.dvrViaFeeder) {
                val srv = live.server ?: return
                val feeder = stream.httpFeeder
                // Exact time->byte conversion from the GLOBAL average: total file size
                // (Content-Range "/N") / total file time (offset + recorded duration).
                // A local estimate from bytesWritten/playhead is unreliable (bytes vs time do not match).
                val total = feeder?.totalBytes ?: 0L
                val fileDurMs = offsetMs + dur            // dur = currently recorded duration of the programme
                val targetByte: Long = if (total > 0 && fileDurMs > 0) {
                    (total.toDouble() / fileDurMs * fileMs).toLong().coerceIn(0L, total - 1)
                } else {
                    // fallback: a local estimate if the total size is not known yet
                    val bytes = feeder?.bytesWritten ?: 0L
                    val fromFileMs = (offsetMs + fromMs).coerceAtLeast(1L)
                    val bpms = if (bytes > 0) bytes.toDouble() / fromFileMs else 0.0
                    if (bpms > 0) (bpms * fileMs).toLong().coerceAtLeast(0L) else 0L
                }
                playDvrViaFeeder(srv, url, targetByte)
            } else {
                playUrlDirect(url, fileMs / 1000, fractionOf(fileMs, offsetMs + dur))   // M706
            }
        }
    }
}
