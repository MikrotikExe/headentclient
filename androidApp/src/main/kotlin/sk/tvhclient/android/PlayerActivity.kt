package sk.tvhclient.android

import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Voicemail
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.model.DvrEntry
import kotlin.math.roundToInt

/**
 * Live player on libVLC. Decodes MPEG-2 + MP2/AC3/EAC3/DTS in software.
 * The controls are a Compose overlay: play/pause, close, audio track selection
 * (language) and subtitles (libVLC get/setAudioTrack, get/setSpuTrack).
 */
class PlayerActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }


    // M656: libVLC + MediaPlayer lifecycle in VlcEngine.kt (M677: accessed directly via engine)
    private val engine: VlcEngine by lazy {
        VlcEngine(this, mediaFactory, vlcEvents,
            recreates = { stall.recreates },
            bumpSurfaceGen = { videoSurfaceGen.value = videoSurfaceGen.value + 1 },
            resetStall = { stall.reset() })
    }
    // M655: stream state (feeders, HTSP flags, URL) in StreamState.kt (M677: accessed directly via stream)
    private val stream = StreamState()

    // ---- M867: the second engine (ExoPlayer) for live TV over HTSP — ExoEngine.kt ----
    private var exoEngine: ExoEngine? = null
    /** Channels ExoPlayer could not play in this player session — they open in libVLC. */
    private val exoRefused = HashSet<String>()
    private val exoActive: Boolean get() = exoEngine?.active == true

    private fun corePlaying(): Boolean = if (exoActive) exoEngine?.playing == true else engine.player.isPlaying
    private fun corePlay() { if (exoActive) exoEngine?.play() else engine.player.play() }
    private fun corePause() { if (exoActive) exoEngine?.pause() else engine.player.pause() }

    private fun exoWanted(): Boolean {
        if (PlayerEnginePref.live(this) != PlayerEnginePref.EXO) return false
        if (seekablePlayback || live.playKind == "radio" || engine.tornDown) return false
        val uuid = live.currentUuid() ?: return false
        return uuid !in exoRefused
    }

    /** M876: ExoPlayer could not play (or seek) this recording — libVLC has it until the player closes. */
    private var exoDvrRefused = false

    /** M876: recordings and the archive in ExoPlayer (Settings → Playback → Player), unless it was refused. */
    private fun exoDvrWanted(): Boolean =
        seekablePlayback && !exoDvrRefused && !engine.tornDown &&
            PlayerEnginePref.dvr(this) == PlayerEnginePref.EXO

    /** M876: the length of what plays, from whichever engine has it (the fallback when the entry states none). */
    private fun coreLength(): Long =
        if (exoActive) exoEngine?.durationMs() ?: 0L else if (!engine.quiet) engine.player.length else 0L

    private fun exoPrepare(): ExoEngine {
        val e = exoEngine ?: ExoEngine(this, exoCallbacks).also { exoEngine = it }
        ExoLive.engine = e   // the player on the screen
        clearHttpPauseDrop()
        stall.reset()
        afr.cancelPendingResume()
        exoAfrFor = null
        exoVisible.value = true
        // M879: a recording's teletext goes to our teletext decoder (its subtitle pages join the menu)
        e.onTeletext = if (seekablePlayback) { b, o, l, ms -> teletext.feedHtsp(b, o, l, ms) } else null
        ExoLive.ttxItems = { if (seekablePlayback) tracks.ttxSpuItems() else emptyList() }
        ExoLive.ttxCurrent = { if (exoTtxPage >= 0) TTX_SUB_ID_BASE + exoTtxPage else -1 }
        ExoLive.onPickTtx = { page -> pickExoTtx(page) }
        return e
    }

    /** M879: the teletext subtitle page shown over a recording in ExoPlayer, -1 = none. */
    private var exoTtxPage = -1

    private fun pickExoTtx(page: Int) {
        if (page == exoTtxPage) return
        exoTtxPage = page
        resetSubtitles()
        teletext.selectSubPage(page)
        // what is buffered ahead was read before the page was chosen — read it again from here
        if (page >= 0) exoEngine?.refill()
        tracks.bumpListVersion()
    }

    /** M879: ExoPlayer's subtitle menu no longer points at this activity. */
    private fun exoDetachMenu() {
        ExoLive.ttxItems = { emptyList() }
        ExoLive.ttxCurrent = { -1 }
        ExoLive.onPickTtx = {}
    }

    private fun exoOpen(url: String) { exoPrepare().open(url) }
    /** M870: live over HTTP — the feeder's pipe. */
    private fun exoOpenPipe(fd: java.io.FileDescriptor, file: Boolean = false) { exoPrepare().openPipe(fd, file) }
    /** M876: a recording by its URL. */
    private fun exoOpenFile(url: String, startMs: Long) {
        resetSubtitles()   // M879: cues queued for the old position
        exoPrepare().openFile(url, startMs)
    }
    private fun exoSeekFile(url: String, ms: Long): Boolean {
        val ok = exoActive && exoEngine?.seekFile(url, ms) == true
        if (ok) resetSubtitles()   // M879
        return ok
    }

    /**
     * M876: the recording in ExoPlayer ended ([error] false) or its input failed — the same decisions
     * libVLC's EndReached / EncounteredError get in [VlcEvents].
     */
    private fun exoDvrStopped(error: Boolean, what: String) {
        if (!seekablePlayback || dvrReleased) return
        if (!error) isPlayingState.value = false
        if (VlcVerbosePref.get(this)) CrashLogger.info(this, "Exo", "recording ${if (error) "input failed" else "ended"}: $what")
        val stillWritten = dvr.recording &&
            (error || dvr.progStopSec <= 0 || System.currentTimeMillis() / 1000 < dvr.progStopSec)
        when {
            stillWritten -> { if (!error) saveDvrProgress(); reopenDvrLive() }   // newer data / a failed read: reopen at the playhead
            dvrSeek.recoverAfterSeek() -> {}   // M594: the seek hit the end of the file
            error -> {
                reconnect.reconnecting.value = false
                if (!stopOnConnLimit()) Toast.makeText(this, getString(R.string.playback_error, "ExoPlayer"), Toast.LENGTH_LONG).show()
            }
            else -> { dvr.reachedEnd = true; keepScreenOn(false); saveDvrProgress() }
        }
    }

    private fun exoStop() {
        stream.exoLive = false
        val e = exoEngine ?: return
        if (e.active) e.stop()
        if (ExoLive.engine === e) exoVisible.value = false
    }

    /** ExoPlayer cannot play the current channel: libVLC takes it over (setting), otherwise the error is shown. */
    private fun exoCannotPlay(what: String) {
        if (!exoActive || engine.tornDown || isFinishing) return
        if (seekablePlayback) {   // M876: a recording — libVLC reopens it where the clock is
            CrashLogger.report(this, "PlayerActivity.exo", "cannot play the recording: $what" +
                if (PlayerEnginePref.fallback(this)) " -> libVLC" else "")
            if (!PlayerEnginePref.fallback(this)) {
                exoEngine?.halt()
                Toast.makeText(this, getString(R.string.playback_error, "ExoPlayer"), Toast.LENGTH_LONG).show()
                return
            }
            exoDvrRefused = true
            Toast.makeText(this, getString(R.string.player_engine_fell_back), Toast.LENGTH_LONG).show()
            exoStop()
            isPlayingState.value = true
            val pos = dvr.playheadMsState.value
            seekDvrTo(pos, pos, dvr.durationMs)
            return
        }
        val uuid = live.currentUuid()
        CrashLogger.report(this, "PlayerActivity.exo", "cannot play ${uuid ?: "?"}: $what" +
            if (PlayerEnginePref.fallback(this)) " -> libVLC" else "")
        if (!PlayerEnginePref.fallback(this)) {
            exoEngine?.halt()
            Toast.makeText(this, getString(R.string.playback_error, "ExoPlayer"), Toast.LENGTH_LONG).show()
            return
        }
        if (uuid != null) exoRefused.add(uuid)
        Toast.makeText(this, getString(R.string.player_engine_fell_back), Toast.LENGTH_LONG).show()
        exoStop()
        isPlayingState.value = true
        opener.replayCurrentLive()
    }

    private val exoCallbacks = object : ExoEngine.Callbacks {
        override fun onPlayingChanged(playing: Boolean) {
            isPlayingState.value = playing
            if (onCar) { if (playing) audioFocus.onPlaying() else audioFocus.onPaused() }
            keepScreenOn(playing)
            pip.refreshIfActive()
        }
        override fun onStreamActivity() { liveStartGen++ }
        override fun onStarted() {
            reconnect.cancel()
            if (noisyMuted) restoreCarVolume()   // M904
            if (seekablePlayback) { dvrSeek.onPlaying(); reconnect.resetDvrReopen() }   // M876
            hideSeekSpinner()
        }
        override fun onEnded() { exoDvrStopped(error = false, what = "end of the data") }   // M876
        override fun onFirstFrame() {
            vlcEvents.hasVideo.value = true
            resumeFrameShown()   // M920
            AudioRouteDiag.log(this@PlayerActivity, "exo")   // M877
            // M869: the rate from the video track when the HTSP description did not state one
            exoEngine?.frameRate()?.let { if (it >= 10f) exoApplyAfr(it) }
        }
        override fun onTracks(hasVideo: Boolean) {
            vlcEvents.hasVideo.value = hasVideo
            tracks.bumpListVersion()
        }
        override fun onFrameRate(fps: Float) { exoApplyAfr(fps) }   // M871
        override fun onDropout(what: String) {
            if (VlcVerbosePref.get(this@PlayerActivity)) CrashLogger.info(this@PlayerActivity, "Exo", "dropout: $what")
            if (!seekablePlayback) scheduleReconnect() else exoDvrStopped(error = true, what = what)   // M876
        }
        override fun onCannotPlay(what: String) { exoCannotPlay(what) }
        override fun pickAudio(items: List<TrackItem>): Int? {
            val sid = live.server?.id ?: sk.tvhclient.shared.Tvh.store.active()?.id
            val uuid = live.currentUuid()
            val remembered = if (sid != null && uuid != null) ChannelPrefs.getLastAudio(this@PlayerActivity, sid, uuid) else ""
            if (remembered.isNotBlank()) {
                (items.firstOrNull { it.name == remembered } ?: items.firstOrNull { it.name.contains(remembered) })?.let { return it.id }
            }
            for (code in AudioPref.get(this@PlayerActivity)) {
                val cands = items.filter { AudioPref.matches(it.name, code) }
                (cands.firstOrNull { !AudioPref.isDescriptive(it.name) } ?: cands.firstOrNull())?.let { return it.id }
            }
            return null
        }
    }
    // HTSP subtitles: we take the complete language list from the metadata (feeder.subtitleStreams),
    // not from libVLC (which only has the languages that have already "spoken"). We map the selection onto the real
    // libVLC track by the English language name (libVLC does not tag DVB subtitles with a code).
    // M637: track state (audio/subtitles/profile) in TrackState.kt
    private val tracks: TrackState by lazy {
        TrackState(this,
            player = { if (!engine.quiet) engine.player else null },   // M759 (audit S1): not during a stop() elsewhere
            htspFeeder = { stream.htspFeeder },
            // M771 (issue #41): the live channel actually playing (not the fast-zap preview), none for a recording
            liveKey = {
                if (seekablePlayback) null
                else live.server?.id?.let { sid -> live.currentUuid()?.let { sid to it } }
            },
            programmeTitle = { subtitleProgrammeTitle() },
            teletextSubPages = { teletext.subPagesState.value })   // M808
    }
    // M392: the subtitle state from before the stream restart on a profile change (HTTP live) —
    // a new container (e.g. matroska) may have a default subtitle track that
    // libVLC would switch on by itself; after the restart we therefore restore the user's original choice.
    // M392-fix: the user's persistent choice for HTTP live subtitles. Default OFF
    // (same as HTSP, where null = off). Enforced on every ESAdded,
    // so even a late-registered default track (matroska on a slow box)
    // will not turn subtitles on. Only switching them on manually in the menu (D-pad or touch) clears it.
    // M262: whether the HTSP mode has already been determined for this session. doPlay (the initial
    // playback) sets it; if, however, the user switches channel before doPlay (e.g.
    // leaving a locked channel's PIN prompt), switchToIndex initialises HTSP.
    private var htspInitDone = false
    // M647: HTSP timeshift in TimeshiftController.kt (M677: accessed directly via timeshift)
    private val timeshift: TimeshiftController by lazy {
        TimeshiftController(lifecycleScope,
            feeder = { stream.htspFeeder },
            onResumePlayback = {
                if (live.isPinOwed()) {   // M904 (issue #63): a jump back must not start it without the PIN either
                    if (!pin.promptState.value) requestReturnPin(onOk = { togglePlayPause() }, onCancel = { finish() })
                } else {
                    stream.htspFeeder?.resume()
                    isPlayingState.value = true
                    if (engine.ready && !corePlaying()) corePlay()
                }
            },
            onSeekSpinner = { showSeekSpinner() },
            jump = { sec -> timeshiftJump(sec) })
    }

    /**
     * One jump in the timeshift buffer. The clean jump (TimeshiftTuningPref.cleanJumps, default)
     * gives libVLC a NEW medium for the new position (fresh clock and decoders, nothing carried over
     * from the old position); the continuous mode keeps the medium and rewrites the timestamps
     * (TsMuxer re-base). The HTTP bridge path (M754) always uses the continuous mode.
     */
    private fun timeshiftJump(sec: Int) {
        val f = stream.htspFeeder ?: return
        // M872: ExoPlayer always takes the clean jump (a new stream on a new pipe)
        if ((TimeshiftTuningPref.cleanJumps(this) || exoActive) && f.canCleanJump() &&
            f.skipClean(sec) { fd, closeOld ->
                // M804: the new medium starts its clock from zero and the fresh muxer has its own
                // timeline — DVB subtitle pages still queued were timed on the old one: the page on
                // screen would never expire and the queued ones would show up minutes later
                resetSubtitles()
                opener.openTimeshiftPipe(fd, closeOld)
            }) return
        f.skip(sec)
    }
    // timeshift "engaged" (after the first pause) -> only then do RW/FF and the double-tap make sense

    // ===== Modern TV overlay (channel cards + control bar) — ModernOverlayController.kt (M642) =====
    private val modernOv: ModernOverlayController by lazy {
        ModernOverlayController(live, lifecycleScope,
            seekable = { seekablePlayback },
            timeshiftEngaged = { timeshift.engaged.value },
            // M806: only on a stream that has timeshift — on the others the D-pad zaps as always
            navMode = { TimeshiftTuningPref.navMode(this) && stream.htspLive },
            seekAvailable = { timeshiftSeekAvailable() },
            tsOffsetMs = { timeshift.offsetMs.value },
            tsMaxMs = { timeshift.maxRewindMs() },
            stepSec = { TimeshiftTuningPref.stepSec(this) },
            commitDelayMs = { TimeshiftTuningPref.commitDelayMs(this) },
            profileSwitchAvailable = { profileSwitchAvailable() },
            dvrRecordVisible = { dvrRecordVisible() },
            teletextVisible = { teletextVisible() },
            actions = object : ModernOverlayController.Actions {
                override fun hideZapBar() = zapBar.hide()
                override fun togglePlayPause() = this@PlayerActivity.togglePlayPause()
                override fun timeshiftSkip(seconds: Int) = this@PlayerActivity.timeshiftSkip(seconds)
                override fun timeshiftSeekTo(offsetMs: Long) {
                    if (!stream.htspLive) return
                    TsSeekLog.event(this@PlayerActivity, "jump to -${offsetMs / 1000}s")
                    timeshift.seekToOffset(offsetMs)
                }
                override fun seekKeyPressed(what: String) = TsSeekLog.keyPressed(this@PlayerActivity, what)
                override fun switchLive(dir: Int) = this@PlayerActivity.switchLive(dir)
                override fun openChannelList() = this@PlayerActivity.openChannelList()
                override fun openSleepMenu() = this@PlayerActivity.openSleepMenu()
                override fun toggleInfo() = this@PlayerActivity.toggleInfo()
                override fun openProfileMenu() = trackMenu.openProfileMenu()
                override fun toggleRecordCurrent() = this@PlayerActivity.toggleRecordCurrent()
                override fun openTeletext() = this@PlayerActivity.openTeletext()
                override fun openChannelContextMenu(cardIndex: Int) {
                    okLongFired = true   // the guard swallows the OK-up (otherwise it would confirm a menu item)
                    ctxMenu.open(cardIndex)
                }
            })
    }

    private val isTvBox by lazy { isTvUiMode(this) }   // M679

    /** Timeshift seeking is possible now (live HTSP with timeshift engaged). */
    private fun timeshiftSeekAvailable(): Boolean =
        !seekablePlayback && stream.htspLive && timeshift.engaged.value

    /** The modern overlay only makes sense on TV, in modern mode, on live with a channel list. */
    private fun modernTvActive(): Boolean =
        isTvBox && UiModePref.get(this) == UiModePref.MODERN &&
            !seekablePlayback && live.uuids.size > 1

    // ===== M490 / M669: recording the currently running programme — DvrRecordController.kt =====
    // Both the state and the actions are shared by all the entry points (the classic bar, the "More" panel, the TV overlay). M677: only
    // the public delegates the composables read via dvrActivity remain; the rest go directly through dvrRec.
    private val dvrRec: DvrRecordController by lazy {
        DvrRecordController(this, lifecycleScope, live,
            epgUpcoming = epg.upcoming,
            recInProgressByChan = recInProgressByChan,
            refreshRecordingOnly = { epg.refreshRecordingOnly() })
    }
    val dvrExistingState: androidx.compose.runtime.MutableState<sk.tvhclient.shared.model.DvrEntry?> get() = dvrRec.existingState
    /** Should the recording control be shown at all? */
    fun dvrRecordVisible(): Boolean = dvrRec.recordVisible()
    /** Determines the rights and the recording state for the currently watched programme (start, channel switch). */
    fun refreshDvrState() { dvrRec.refreshState() }
    /** Record the currently running programme, or cancel an already scheduled recording. */
    fun toggleRecordCurrent() { dvrRec.toggleRecordCurrent() }

    // M639: live playback state in LiveSession (M677: accessed directly via live)
    private val live = LiveSession()
    // for reattaching the video after returning from the background
    private var videoLayout: VLCVideoLayout? = null
    private var subOverlay: SubtitleOverlayView? = null
    /** M869: the same overlay above ExoPlayer's surface (its SurfaceView would cut a hole into the one above). */
    private var exoSubOverlay: SubtitleOverlayView? = null
    /** The overlay of the engine that has the stream. */
    private fun subtitleView(): SubtitleOverlayView? = if (exoActive) exoSubOverlay ?: subOverlay else subOverlay
    private fun resetSubtitles() { subOverlay?.reset(); exoSubOverlay?.reset() }

    /** M869: ExoPlayer's video view was composed — our subtitle overlay goes on top of its surface. */
    internal fun onExoViewCreated(box: ViewGroup) {
        exoSubOverlay?.let { old -> old.stopTicker(); (old.parent as? ViewGroup)?.removeView(old) }
        val ov = SubtitleOverlayView(box.context)
        ov.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        box.addView(ov)
        exoSubOverlay = ov
        ov.start(
            clockSource = { exoEngine?.positionMs() ?: 0L },
            aspectSource = { exoEngine?.aspect ?: (16f / 9f) }
        )
    }

    internal fun onExoViewReleased(box: android.view.View) {
        val ov = exoSubOverlay ?: return
        if (ov.parent !== box) return
        ov.stopTicker()
        exoSubOverlay = null
    }

    /** M869: the display follows the frame rate of the channel ExoPlayer plays (TV boxes; AfrController). */
    private var exoAfrFor: String? = null
    private fun exoApplyAfr(fps: Float) {
        val e = exoEngine ?: return
        if (!exoActive || fps < 10f) return
        val uuid = live.currentUuid() ?: stream.currentStreamUrl ?: return   // M876: a recording has no channel
        val key = "$uuid@${fps.toInt()}"
        if (exoAfrFor == key) return
        exoAfrFor = key
        afr.applyExternal(fps, isPlaying = { e.playing }, pause = { e.pause() }, play = { e.play() }, same = { exoEngine === e && e.active })
    }
    // ===== M553 / M627: teletext — state and controls in TeletextController, drawing in TeletextOverlay =====
    private val ttx: TeletextController by lazy {
        TeletextController(this,
            liveServer = { live.server },
            liveUuid = { live.uuidState.value },
            seekable = { seekablePlayback },
            onOpened = { modernOv.close() },
            onHttpConnLimit = { restartLiveForTeletext() }).also { c ->
            // M808: teletext subtitles — the cues of the chosen page go to the subtitle overlay; a newly
            // found subtitle page refreshes the menu and lets the automatic choice pick it
            c.session.onSubCue = { cue, ms -> subtitleView()?.onCue(cue, ms) }
            c.session.onSubPagesChanged = {
                if (!engine.quiet) { tracks.bumpListVersion(); trackMenu.applyAutoHtsp() }
            }
        }
    }

    /**
     * M713: teletext in HTTP mode opens a second connection to the channel; an account with a
     * connection limit of 1 refuses it (a late 405). The channel is then played through the feeder
     * (the app downloads the stream itself) and the teletext is read from that same stream.
     * For the rest of the session live goes through the feeder, so it does not repeat.
     */
    private fun restartLiveForTeletext() {
        val srv = live.server ?: return
        val url = stream.currentStreamUrl ?: return
        if (stream.htspStream || stream.httpFeeder != null || seekablePlayback) return
        CrashLogger.report(this, "Teletext", "side branch refused (connection limit) -> live via feeder")
        stream.liveNeedsFeeder = true
        opener.playLiveViaFeeder(srv, url)
        openTeletext()
    }
    /** M552: the current channel's teletext (HTSP: data from the feeder, HTTP: a separate branch of our own). */
    val teletext: TeletextSession get() = ttx.session
    fun teletextVisible(): Boolean = ttx.visible()
    fun openTeletext() { ttx.open() }
    fun closeTeletext() { ttx.close() }

    // Picture-in-Picture
    private val inPipState = androidx.compose.runtime.mutableStateOf(false)
    // false = audio-only (radio) -> show the logo instead of black
    // automatic reconnection of the live stream after a network dropout
    // M636: reconnect timing/state in ReconnectController.kt; what is actually done on an attempt is below
    private val reconnect: ReconnectController by lazy {
        ReconnectController(this,
            playerReady = { engine.ready && !engine.tornDown },   // M737: no reconnect onto a closing player
            isPlaying = { corePlaying() },
            active = { lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) })   // M760
    }
    // the spinner while seeking in timeshift (a short pipe -> libVLC resync)
    private val seekingState = androidx.compose.runtime.mutableStateOf(false)
    /**
     * M756 (issue #40): on an MPEG-2 recording libVLC first lays the picture out with a square pixel
     * aspect (4:3-ish) and corrects it to 16:9 a few frames later — on every start and seek. The
     * video is covered in black from the start/seek until shortly after the first frame, so the
     * jump is not seen. Live playback is not affected (its layout is right from the first frame).
     */
    private val videoCoverState = androidx.compose.runtime.mutableStateOf(false)
    private var videoCoverJob: kotlinx.coroutines.Job? = null
    /** M756-fix: a video output opened since the cover went up (the uncover is then timed from it). */
    private var coverVoutSeen = false

    private fun coverVideo() {
        if (!seekablePlayback) return
        videoCoverState.value = true
        coverVoutSeen = false
        videoCoverJob?.cancel()
        videoCoverJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(if (resumeSeekOwed) 16000 else 4000)   // safety: never longer than this (M918: the resume jump has its own limits)
            while (startJump) kotlinx.coroutines.delay(200)   // M939: bounded by the opener (15 s) and by startJumpJob
            videoCoverState.value = false
        }
    }

    // ---- M939: the start position of a TS recording ----
    /**
     * libVLC opens the recording at its beginning and jumps to the position a moment later. Its video
     * output opens for the first pictures of the beginning, and right after the jump the decoder still
     * mixes them with the new ones until the next key frame - the scene from the start and the broken
     * picture seen for the first seconds after "resume". The cover therefore stays until the new
     * position has been buffered and a key frame has had time to come.
     */
    private var startJump = false
    private var startJumpApplied = false
    private var startJumpJob: kotlinx.coroutines.Job? = null

    private fun onStartPosition(p: StreamOpener.StartPosition) {
        startJumpJob?.cancel()
        startJump = p != StreamOpener.StartPosition.NONE
        startJumpApplied = p == StreamOpener.StartPosition.APPLIED
        when (p) {
            StreamOpener.StartPosition.APPLIED -> endStartJump(4000)   // no buffering report: not for ever
            else -> Unit
        }
    }

    private fun endStartJump(delayMs: Long) {
        startJumpJob?.cancel()
        startJumpJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(delayMs)
            startJump = false
            startJumpApplied = false
            if (resumeAwaitFrame) resumeSeekEnd() else uncoverVideoSoon(100)
        }
    }

    /**
     * M756-fix (issue #40): the timing is taken from the Vout event (the first frame is on the
     * screen), not from Playing. With the hardware decoder Playing comes well before the first
     * decoded frame — the cover went down while the picture was still being laid out with the
     * wrong aspect; with software decoding the two are close and it worked. From Vout the layout
     * correction follows within a few frames, 700 ms covers it on both paths.
     */
    private fun onVoutOpened() {
        resumeFrameShown()   // M920
        if (!videoCoverState.value) return
        coverVoutSeen = true
        uncoverVideoSoon(700)
    }

    /** Playing / buffered without a Vout yet: a fallback only (e.g. an output reused without a new Vout). */
    private fun uncoverVideoAfterPlaying() {
        // M939: buffered again after the jump to the start position
        if (startJumpApplied) { startJumpApplied = false; endStartJump(1200); return }
        if (!videoCoverState.value || coverVoutSeen) return
        uncoverVideoSoon(1500)
    }

    // ---- M918 (issue #112): the resume of a partly watched recording ----
    /** The question "resume?" has not been answered yet - the start waits in [resumeHold]. */
    private var resumeAskFirst = false
    private var resumeHold: (() -> Unit)? = null
    /**
     * The recording will jump to the saved position as soon as the player can seek. Until then its
     * start stays behind the cover and silent, so it is not seen or heard first.
     */
    private var resumeSeekOwed = false
    private var resumeMuted = false
    private var resumeGuardJob: kotlinx.coroutines.Job? = null

    private fun resumeDecided(yes: Boolean) {
        resumeAskFirst = false
        if (yes) resumeSeekOwed = true
        resumeHold?.let { resumeHold = null; it() }
    }

    /** At the start of the playback: the jump may never come (no length, not seekable) - give up after a while. */
    private fun resumeSeekGuard() {
        if (!resumeSeekOwed) return
        resumeGuardJob?.cancel()
        resumeGuardJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(6000)
            resumeSeekEnd()
        }
    }

    private fun resumeMute() {
        if (!resumeSeekOwed || resumeMuted || resumeAwaitFrame) return   // after the jump there is nothing to hide
        resumeMuted = true
        if (exoActive) exoEngine?.volume = 0f
        else if (engine.ready && !engine.tornDown) runCatching {
            resumeVolume = engine.player.volume.takeIf { it > 0 } ?: 100
            engine.player.setVolume(0)
        }
    }
    private var resumeVolume = 100

    private fun resumeUnmute() {
        if (!resumeMuted) return
        resumeMuted = false
        if (carMutedVolume >= 0) return   // muted for the car meanwhile: that mute gives the sound back
        exoEngine?.volume = 1f
        if (engine.ready && !engine.tornDown) runCatching { engine.player.setVolume(resumeVolume) }
    }

    /**
     * The position clock asked for a seek. The first one after "resume" is the jump to the saved
     * position: from then on the cover follows the new picture as after any seek (a seek that
     * rebuilds the stream raised it again), the sound comes back a moment later.
     */
    private fun seekFromClock(ms: Long) {
        if (!resumeSeekOwed) { dvrSeek.seekAbsolute(ms); return }
        // M920: the jump is only asked for here. ExoPlayer keeps showing the old picture (the start
        // of the recording) until the new position is ready - on the box that was several seconds.
        // The cover and the silence therefore stay until the first picture after the jump.
        resumeGuardJob?.cancel()
        // M921: the picture that counts is the first one after the stream was really replaced (the
        // seek by the time index looks the place up first, the old stream plays on meanwhile)
        resumeAwaitFrame = false
        opener.onDvrSeekApplied = {
            opener.onDvrSeekApplied = null
            resumeAwaitFrame = true
            // ExoPlayer seeking inside the open file reports no new first picture
            if (exoActive) lifecycleScope.launch {
                kotlinx.coroutines.delay(1500)
                resumeSeekEnd()
            }
        }
        dvrSeek.seekAbsolute(ms)
        resumeGuardJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(10_000)
            resumeSeekEnd()
        }
    }

    /** M920: asked for the jump, waiting for the first picture from the new position. */
    private var resumeAwaitFrame = false

    /** A picture is on the screen (ExoPlayer's first frame, libVLC's video output). */
    private fun resumeFrameShown() {
        if (resumeAwaitFrame && !startJump) resumeSeekEnd()   // M939
    }

    private fun resumeSeekEnd() {
        if (!resumeSeekOwed) return
        resumeSeekOwed = false
        resumeAwaitFrame = false
        opener.onDvrSeekApplied = null
        resumeGuardJob?.cancel()
        resumeUnmute()
        if (videoCoverState.value) uncoverVideoSoon(300)
    }

    private fun uncoverVideoSoon(delayMs: Long) {
        if (!videoCoverState.value) return
        if (resumeSeekOwed || startJump) return   // M918: the start of the recording stays covered until the jump; M939
        videoCoverJob?.cancel()
        videoCoverJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(delayMs)
            videoCoverState.value = false
        }
    }
    private var seekSpinnerJob: kotlinx.coroutines.Job? = null
    // YouTube-style double-tap seeking: accumulated seconds (+/-), 0 = hidden
    // M648: seek target calculation, M594 recovery and the double-tap in DvrSeek.kt
    private val dvrSeek: DvrSeek by lazy {
        DvrSeek(this, lifecycleScope,
            durMs = { if (dvr.durationMs > 0) dvr.durationMs else coreLength() },
            recording = { dvr.recording },
            playheadMs = { dvr.playheadMsState.value },
            seekable = { engine.ready && seekablePlayback },
            performSeek = { target, from, dur -> seekDvrTo(target, from, dur) })
    }
    // M634: EPG now/next + cache in PlayerEpgStore.kt (M677: accessed directly via epg)
    private val epg: PlayerEpgStore by lazy {
        PlayerEpgStore(this,
            liveServer = { live.server },
            liveChannels = live.channelsState,
            recInProgress = recInProgressByChan,
            onDvrStateChanged = { refreshDvrState() })
    }

    // D-pad / remote: the signal to show the controls, info for seeking and the sw decoder
    private val controlsPokeState = androidx.compose.runtime.mutableStateOf(0)
    private val isPlayingState = androidx.compose.runtime.mutableStateOf(true)
    // D-pad navigation of the channel list in the player
    private val openChannelListState = androidx.compose.runtime.mutableStateOf(0)
    private val navChannelIndexState = androidx.compose.runtime.mutableStateOf(0)
    // M369: the active group filter in the channel list + a flag for whether focus is on the group pill.
    private val activeGroupLabelState = androidx.compose.runtime.mutableStateOf("")
    private val groupPickerState = androidx.compose.runtime.mutableStateOf(false)
    // M370 / M635: channel search by name — state and keys in ChannelSearch.kt
    private val search: ChannelSearch by lazy {
        ChannelSearch(this,
            onSelect = { uuid -> selectLiveByUuid(uuid) },
            onDeactivate = { groupPickerState.value = false })
    }
    private var seekablePlayback = false
    // Entering a channel by digits from the remote (M635: ChannelNumberEntry.kt)
    private val numEntry: ChannelNumberEntry by lazy {
        ChannelNumberEntry(lifecycleScope) { typed ->
            // M824: searched in the player's own list — the index is then used in live.uuids
            val idx = live.channelsState.value.indexOfFirst { it.number == typed }
            // MXA4: the same bar as after CH+/CH- (modern mode: the overlay at the new channel) —
            // pokeControls alone showed nothing there, so the first BACK opened the exit dialog
            if (idx in live.uuids.indices) { switcher.switchToIndex(idx); playbackKeys.afterZap() }
        }
    }

    // M654: building the libVLC Media (URL / feeder, decoder, deinterlacing, demux) in MediaFactory.kt
    private val mediaFactory: MediaFactory by lazy { MediaFactory(this) { engine.libVlc } }

    // M655: opening the stream (HTTP / feeder / DVR / HTSP, auth probe) in StreamOpener.kt
    private val opener: StreamOpener by lazy {
        StreamOpener(this, lifecycleScope, stream, live, mediaFactory, tracks,
            player = { engine.player },
            hooks = object : StreamOpener.Hooks {
                override fun tornDown(): Boolean = engine.tornDown   // M737
                override fun ensureHealthyPlayer() { this@PlayerActivity.ensureHealthyPlayer() }
                override fun startPlayback() { clearHttpPauseDrop(); engine.startPlayback() }   // a new medium ends a paused HTTP live (issue #32)
                override fun deferWhileHidden(open: () -> Unit): Boolean = deferOpenWhileHidden(open)   // M916
                override fun exoWanted(): Boolean = this@PlayerActivity.exoWanted()   // M867
                override fun exoOpen(url: String) { this@PlayerActivity.exoOpen(url) }
                override fun exoOpenPipe(fd: java.io.FileDescriptor, file: Boolean) { this@PlayerActivity.exoOpenPipe(fd, file) }   // M870
                override fun exoDvrWanted(): Boolean = this@PlayerActivity.exoDvrWanted()   // M876
                override fun exoOpenFile(url: String, startMs: Long) { this@PlayerActivity.exoOpenFile(url, startMs) }
                override fun exoSeekFile(url: String, ms: Long): Boolean = this@PlayerActivity.exoSeekFile(url, ms)
                override fun exoStop() { this@PlayerActivity.exoStop() }
                override fun resetTimeshift() { this@PlayerActivity.resetTimeshift() }
                override fun engageTimeshiftAtStart() { timeshift.engageAtStart() }
                override fun keepControlFocus(change: () -> Unit) {
                    // issue #120: the classic bar and the modern overlay each have their own index
                    val focused = currentControlOrder().getOrNull(controlNavState.value)
                    val stripFocused = modernOv.focusedStripId()
                    change()
                    val order = currentControlOrder()
                    controlNavState.value = order.indexOf(if (focused in order) focused else "play").coerceAtLeast(0)
                    modernOv.focusStrip(stripFocused)
                }
                override fun resetTeletext() { closeTeletext(); teletext.reset() }   // M552/M553
                override fun teletextSetHtspAvailable(available: Boolean) { teletext.setHtspAvailable(available) }
                override fun teletextFeedHtsp(es: ByteArray, off: Int, len: Int, targetMs: Long) { teletext.feedHtsp(es, off, len, targetMs) }   // M808: + the time
                override fun teletextFeedHtspExtra(es: ByteArray, off: Int, len: Int, targetMs: Long) { teletext.feedHtspExtra(es, off, len, targetMs) }   // MXT3
                override fun teletextAttachFeeder(feeder: HttpTsFeeder) { teletext.attachFeeder(feeder) }   // M713
                override fun subtitlePage(page: sk.tvhclient.shared.htsp.DvbSubtitleDecoder.DecodedPage, ms: Long) { subtitleView()?.onPage(page, ms) }
                override fun subtitleReset() { resetSubtitles() }
                override fun onDirectLiveStart() { armLiveStartWatchdog() }   // M714
                override fun onWaitingForTuner() {   // M715
                    runOnUiThread {
                        if (!isFinishing) Toast.makeText(this@PlayerActivity, getString(R.string.err_tuner_waiting), Toast.LENGTH_LONG).show()
                    }
                }
                override fun fallbackTitle(): String? = intent.getStringExtra(EXTRA_TITLE)
                override fun onVideoCodec(codec: String, height: Int, fps: Int) { runOnUiThread { this@PlayerActivity.onVideoCodec(codec, height, fps) } }   // M722 / M730 / M758
                override fun onDvrSeekLanded(fileMs: Long) {   // M727: the bar shows where the stream really is
                    val ms = (fileMs - dvrFileOffsetMs()).coerceAtLeast(0L)
                    dvr.playheadMsState.value = ms
                    dvr.seekSeedState.value = ms
                }
                override fun onSourceInfo(info: sk.tvhclient.shared.htsp.HtspSourceInfo?) {   // M724
                    runOnUiThread { streamSource.value = info; if (info == null) streamSignal.value = null }
                }
                override fun onSignal(sig: sk.tvhclient.shared.htsp.HtspSignal) { runOnUiThread { streamSignal.value = sig } }   // M724
                // M771 / M772: the subtitle list is known — remembered choice / priority languages / off
                override fun restoreHtspSub(subs: List<sk.tvhclient.shared.htsp.TsMuxer.SubtitleInfo>) {
                    runOnUiThread { if (!engine.quiet) trackMenu.applyAutoHtsp() }
                }
            }).also { it.onStartPosition = { p -> onStartPosition(p) } }   // M939
    }

    // ---- M722 (issue #23): the decoder follows the channel's codec ----

    /** The live channel whose medium was already restarted once for its codec (never twice). */
    private var codecRestartedFor: String? = null

    // ---- M724: the "Stream" section of the info window (Settings → Advanced → Stream details) ----

    /** M724-fix2: the INFO window is open (set by PlayerUi); the D-pad then scrolls it instead of zapping. */
    val infoWindowOpen = mutableStateOf(false)
    val infoScrollTick = mutableStateOf(0)
    val infoScrollDir = mutableStateOf(0)
    val infoWindowCloseTick = mutableStateOf(0)

    /** HTSP: the source of the playing stream (subscriptionStart) and the last signalStatus. */
    val streamSource = mutableStateOf<sk.tvhclient.shared.htsp.HtspSourceInfo?>(null)
    val streamSignal = mutableStateOf<sk.tvhclient.shared.htsp.HtspSignal?>(null)

    /**
     * One snapshot for the info window: the libVLC video / audio track and the demux bitrate (read
     * off the main thread), the decoder in use, the HTSP source and signal, the connection. [onResult]
     * on the main thread; null when the player is not ready.
     */
    internal fun streamDetails(onResult: (StreamDetails?) -> Unit) {
        if (!engine.ready || engine.tornDown) { onResult(null); return }
        // M867: the stream plays in ExoPlayer — its own formats and decoder
        val exo = if (exoActive) exoEngine?.snapshot() else null
        if (exo != null) {
            val src = streamSource.value
            onResult(StreamDetails(
                videoCodec = exoCodec(exo.videoMime) ?: src?.videoType,
                width = exo.width.takeIf { it > 0 } ?: src?.width ?: 0,
                height = (exo.height.takeIf { it > 0 } ?: src?.height ?: 0).let { h -> if (h == 1088) 1080 else if (h == 544) 540 else h },
                fps = exo.fps.toDouble(),
                audioCodec = exoCodec(exo.audioMime) ?: src?.audioType,
                audioChannels = exo.audioChannels.takeIf { it > 0 } ?: src?.audioChannels ?: 0,
                audioRate = exo.audioRate.takeIf { it > 0 } ?: src?.audioRate ?: 0,
                decoder = if (exo.softwareVideo) StreamDetails.DEC_SOFTWARE else StreamDetails.DEC_HARDWARE,
                source = if (stream.htspStream) src else null,
                signal = if (stream.htspStream) streamSignal.value else null,
                htsp = stream.htspStream,
                live = true,
                profile = tracks.currentProfile.value,
                bitrateKbps = 0,
                player = StreamDetails.PLAYER_EXO
            ))
            return
        }
        val mp = engine.player
        val decoder = when {
            mediaFactory.lastSoftware -> StreamDetails.DEC_SOFTWARE
            mediaFactory.lastSmooth || mediaFactory.noDirectRendering ||   // M751 / M753
            HwDecodePref.get(this) == HwDecodePref.DECODE -> StreamDetails.DEC_DECODE   // M758: an explicit deinterlacing mode is part of lastSmooth now
            else -> StreamDetails.DEC_HARDWARE
        }
        val htsp = stream.htspStream
        val profile = tracks.currentProfile.value
        VlcEngine.videoInfoAsync(mp) { vi ->
            VlcEngine.audioInfoAsync(mp) { ai ->
                val src = streamSource.value
                onResult(StreamDetails(
                    videoCodec = ChannelCodecMemo.fromVlc(vi?.codec) ?: src?.videoType,
                    width = vi?.width?.takeIf { it > 0 } ?: src?.width ?: 0,
                    // M734: libVLC reports the CODED height (1088 for 1080p — 16-line macroblock rows); show the display height
                    height = (vi?.height?.takeIf { it > 0 } ?: src?.height ?: 0).let { h -> if (h == 1088) 1080 else if (h == 544) 540 else h },
                    fps = if (vi != null && vi.fpsDen > 0 && vi.fpsNum > 0) vi.fpsNum.toDouble() / vi.fpsDen else 0.0,
                    audioCodec = ChannelCodecMemo.fromVlc(ai?.codec) ?: src?.audioType,
                    audioChannels = ai?.channels?.takeIf { it > 0 } ?: src?.audioChannels ?: 0,
                    audioRate = ai?.rate?.takeIf { it > 0 } ?: src?.audioRate ?: 0,
                    decoder = decoder,
                    source = if (htsp) src else null,
                    signal = if (htsp) streamSignal.value else null,
                    htsp = htsp,
                    live = !seekablePlayback,
                    profile = profile,
                    bitrateKbps = ai?.bitrateKbps ?: 0
                ))
            }
        }
    }

    /** M867: ExoPlayer's sample MIME type -> the codec names the info window knows ([StreamDetails.codecName]). */
    private fun exoCodec(mime: String?): String? = when (mime) {
        null -> null
        "video/avc" -> "H264"
        "video/hevc" -> "HEVC"
        "video/mpeg2" -> "MPEG2VIDEO"
        "video/mp4v-es" -> "MPEG4VIDEO"
        "audio/mpeg", "audio/mpeg-L2", "audio/mpeg-L1" -> "MPEG2AUDIO"
        "audio/ac3" -> "AC3"
        "audio/eac3", "audio/eac3-joc" -> "EAC3"
        "audio/mp4a-latm" -> "AAC"
        else -> mime.substringAfter('/').uppercase()
    }

    /**
     * The video codec of the playing live channel is known (HTSP: subscriptionStart, before the
     * first frame; HTTP: the libVLC track once it plays). Remembered per channel, so the next
     * opening picks the decoder up front. When the medium already playing was built with the
     * wrong decoder (an MPEG-2 channel in hardware while the quality option is on, or the other
     * way round), the stream is reopened once by the same path — a second or so, like a profile
     * switch — and from then on the channel opens right the first time.
     */
    private fun onVideoCodec(codec: String, height: Int, fps: Int = 0) {
        if (seekablePlayback) return   // recordings keep the global mode
        val uuid = live.currentUuid() ?: return
        val memo = ChannelCodecMemo.set(this, live.server?.id, uuid, codec, height, fps)
        if (exoActive) {   // M867: the decoder choice below is libVLC's
            if (fps in 10..120) exoApplyAfr(fps.toFloat())   // M869
            return
        }
        val wanted = mediaFactory.softwareFor(memo)
        val wantedSmooth = false   // M765: a known channel never takes the no-direct-rendering path (M751) any more
        if ((wanted == mediaFactory.lastSoftware && wantedSmooth == mediaFactory.lastSmooth) || codecRestartedFor == uuid) return
        codecRestartedFor = uuid
        opener.replayCurrentLive()
    }

    /** HTTP live: the codec from the libVLC video track (HTSP has it from subscriptionStart). */
    private fun probeVideoCodec() {
        if (seekablePlayback || stream.htspStream || !engine.ready || engine.tornDown) return
        VlcEngine.videoInfoAsync(engine.player) { vi ->
            // M758: the frame rate of the track too (1080p50 is not an interlaced channel)
            val fps = if (vi != null && vi.fpsNum > 0 && vi.fpsDen > 0)
                ((vi.fpsNum.toLong() + vi.fpsDen / 2) / vi.fpsDen).toInt().takeIf { it in 10..120 } ?: 0 else 0
            ChannelCodecMemo.fromVlc(vi?.codec)?.let { onVideoCodec(it, vi?.height ?: 0, fps) }
        }
    }

    /** The live channel already switched to software decoding in this activity (never twice). */
    private var swFallbackFor: String? = null

    /**
     * M730 (issue #37): the stream has a video track and has been playing for seconds, yet the
     * hardware decoder has not opened a video output — a black picture (Pixel 10, one
     * transponder, HTSP and HTTP alike). The channel is marked for software decoding and
     * reopened once; the mark stays, so the channel opens right next time. Recordings and
     * media already decoded in software are left alone.
     */
    private fun onNoPictureFromHardware() {
        if (seekablePlayback || mediaFactory.lastSoftware) return
        val uuid = live.currentUuid() ?: return
        if (swFallbackFor == uuid) return
        swFallbackFor = uuid
        ChannelCodecMemo.forceSoftware(this, live.server?.id, uuid, true)
        CrashLogger.report(this, "PlayerActivity.hwFallback",
            "hardware decoder gave no picture for $uuid (${if (stream.htspStream) "HTSP" else "HTTP"}) — reopening in software")
        opener.replayCurrentLive()
    }

    private fun pokeControls() {
        zapBar.hide()  // M446
        // Modern mode on TV with live: the old control panel is not shown (M325/M327)
        if (modernTvActive()) return
        // M789 (issue #43): the bar opens with the cursor on the playhead — it used to show where the
        // last seek had ended when the "seek" item still had the focus
        if (!controlsShown && seekablePlayback) scrub.resyncIfIdle()
        controlsPokeState.value = controlsPokeState.value + 1
    }
    // INFO key / button -> a window with the current programme's details
    private val infoPokeState = androidx.compose.runtime.mutableStateOf(0)
    // M768: not over the channel list — the info window opened underneath it and showed through
    // the rows and the preview rectangle (an open window can still be closed)
    private fun toggleInfo() {
        if (channelListOpen && !infoWindowOpen.value) return
        infoPokeState.value = infoPokeState.value + 1
    }
    // EPG key / button -> open the TV guide (the grid) in the main app
    // M383-fix: the EPG may only be opened AFTER the PiP transition has completed — a startActivity
    // fired during the PiP transition is swallowed by the system on many devices (you see
    // only the PiP window, the EPG "catches up" once it is expanded). Hence: enterPip -> wait for
    // onPictureInPictureModeChanged(true) -> only then startActivity.
    private var pendingEpgAfterPip = false

    private fun launchEpgActivity() {
        val i = android.content.Intent(this, MainActivity::class.java).apply {
            putExtra("open_epg", true)
            // M591: from the radio player the STATIONS guide should open, not the TV channels one
            if (live.playKind == "radio") putExtra("epg_radio", true)
            // remember the current live channel so BACK from the EPG returns to the player on it
            if (!seekablePlayback) live.currentUuid()?.let { putExtra("epg_return_uuid", it) }
        }
        runCatching { startActivity(i) }
    }

    private fun openEpgInApp() {
        // M601-fix: radio does not go into PiP — autoPipIfPossible does a handoff to the background
        // (and ends the activity), but it returned true, so the TV guide only opened after
        // the 1.2 s fallback; in the meantime the intro was visible. Open the guide immediately, the handoff
        // (modern mode) comes after it; in classic the player stays under the guide
        // as before.
        if (live.playKind == "radio") {
            launchEpgActivity()
            radioHandoffIfPossible()
            return
        }
        // on phones: enter PiP so the video runs in a floating window above the EPG
        if (autoPipIfPossible()) {
            pendingEpgAfterPip = true
            // fallback: if the callback does not arrive (PiP fails on the way), open the EPG anyway
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (pendingEpgAfterPip) { pendingEpgAfterPip = false; launchEpgActivity() }
            }, 1200)
        } else {
            launchEpgActivity()
        }
    }
    // M829: the one place that builds the control order from the current player state, so every
    // caller passes the same set of arguments as the control bar (PlayerControlBar)
    private fun currentControlOrder(
        canZap: Boolean = !seekablePlayback && live.uuids.size > 1,
        timeshiftEngaged: Boolean = timeshift.engaged.value,
    ): List<String> = playerControlOrder(canZap, seekablePlayback, pipButtonVisible(), timeshiftEngaged,
        profileSwitchAvailable(), dvrRecordVisible(), teletextVisible())

    private fun showControlsFocused() {
        CommBreaks.focused.value = false   // M941
        zapBar.hide()  // M446
        val order = currentControlOrder()
        controlNavState.value = order.indexOf("play").coerceAtLeast(0)
        pokeControls()
    }

    private fun togglePlayPause() {
        if (!engine.ready) return
        afr.cancelPendingResume()   // M739 (audit B4): the user decides now, not the AFR timer
        timeshift.flushNow()   // deliver the accumulated skip so the server stays consistent
        if (isPlayingState.value) {
            if (stream.htspStream) stream.htspFeeder?.pause()         // stop HTSP delivery (even without timeshift)
            if (stream.htspLive) {
                // the first pause "engages" timeshift: from here on the buffer and the red counter are counted
                timeshift.onPaused()
                // engaging timeshift adds the seek controls (tsrew before play) and shifts the
                // indices — re-anchor focus on play/pause so it does not "jump" onto seeking
                // M829: teletext was missing here — with the "txt" button shown the focus landed one early
                val ord = currentControlOrder(timeshiftEngaged = true)
                controlNavState.value = ord.indexOf("play").coerceAtLeast(0)
            }
            isPlayingState.value = false
            corePause()
            if (!seekablePlayback) armHttpPauseDrop()   // issue #32: HTTP live; M790: HTSP without timeshift too
        } else {
            // M904 (issue #63): the PIN prompt was left through the channel list
            if (!seekablePlayback && live.isPinOwed()) {
                if (!pin.promptState.value) requestReturnPin(onOk = { togglePlayPause() }, onCancel = { finish() })
                return
            }
            restoreCarVolume()   // a car, audio focus or headphones (M904) pause muted libVLC (muteForCarPause)
            // M715 (R4): HTSP without timeshift dropped the stream while paused — back to live afresh
            if (stream.htspStream && !stream.htspLive && stream.htspFeeder?.discarding == true) {
                isPlayingState.value = true
                opener.replayCurrentLive()
                return
            }
            // M878: a recording ExoPlayer played to its end — Play starts it again from the beginning
            // M939: libVLC too: its play() after the end does nothing for a stream that came over the
            // proxy, the player then counted as playing with a dead picture (and Back made a black
            // picture-in-picture window of it)
            if (seekablePlayback && (dvr.reachedEnd || (exoActive && exoEngine?.ended == true))) {
                dvr.reachedEnd = false
                dvrReleased = false
                isPlayingState.value = true
                reconnect.resetDvrReopen()
                seekDvrTo(0L, dvr.playheadMsState.value, dvr.durationMs)
                return
            }
            // MXC4: a paused recording that let go of its stream in the background -> reopened at the playhead
            if (dvrReleased) {
                reopenReleasedDvr()
                return
            }
            // issue #32: HTTP live paused past the grace period dropped its input -> back to live afresh;
            // a quick resume just cancels the timer and goes on from libVLC's buffer
            val httpDropped = httpInputDropped
            clearHttpPauseDrop()
            if (httpDropped) {
                isPlayingState.value = true
                opener.replayCurrentLive()
                return
            }
            if (stream.htspStream) stream.htspFeeder?.resume()
            if (stream.htspLive) timeshift.onResumed()
            isPlayingState.value = true
            reconnect.resetDvrReopen()   // manual play -> allow new attempts to load newer data
            if (seekablePlayback) dvr.reachedEnd = false   // M915 (issue #84): played again after its end
            corePlay()
        }
    }

    /** A new live start (a fresh subscription = live) -> clear the timeshift. */
    private fun resetTimeshift() {
        timeshift.reset()
        hideSeekSpinner()
        // M492: the double-tap accumulator and the hint have to be cleared too — otherwise after switching
        // media the starting point from the previous recording would remain. Clear the playhead for the same reason.
        dvrSeek.resetForNewMedia()
        dvr.playheadMsState.value = 0L
    }

    /** Relative skip within timeshift (seconds; negative = backwards). */
    private fun timeshiftSkip(seconds: Int) {
        if (!stream.htspLive) return
        TsSeekLog.keyPressed(this, "skip ${seconds}s")   // timeshift jump timing log
        timeshift.skip(seconds)
    }

    // Issue #32: a paused HTTP live stream. libVLC only pauses the decoding: the server keeps the
    // subscription (and the tuner) until the blocked socket times out, and on Play the stale buffer
    // played out into the end-of-stream recovery ("Reconnecting"). So after a short grace period the
    // input is dropped: the OkHttp feeder is stopped (the pipe closes, the frozen frame stays), or on the
    // direct URL path libVLC itself is stopped (it holds the connection). Play then starts the channel
    // afresh at the live point, as the HTSP no-timeshift branch does. A pause shorter than the grace
    // period continues from libVLC's buffer as before. HTSP and recordings are not affected.
    private var httpPauseDropJob: Job? = null
    /** The paused HTTP live input has been dropped; Play replays the channel instead of continuing. */
    private var httpInputDropped = false

    /**
     * M790: the HTSP live subscription is released the same way. Since 1.0.7 (M715 / M739) a pause —
     * also the one done when the box goes to standby — only told the server to pause and dropped the
     * packets in the app, so nothing ever blocked and the subscription stayed on the server for as long
     * as the app process lived (a box in standby keeps it for days; the "start on wake" service keeps
     * the process alive on purpose). Customers saw their account in Status → Subscriptions with the box
     * switched off. In 1.0.6 the paused libVLC stopped reading, the pipe filled up and the feed gave up
     * after 10 s — the subscription ended by accident.
     *
     * - HTSP without timeshift: the paused data is thrown away anyway and Play restarts at live, so the
     *   subscription goes after the same grace period as HTTP.
     * - HTSP with timeshift: a pause by the user keeps it (that is the feature); in the background
     *   ([background]) it goes after [HTSP_BG_TIMESHIFT_DROP_MS].
     */
    private fun armHttpPauseDrop(background: Boolean = false, delayOverrideMs: Long = -1L) {
        httpPauseDropJob?.cancel()
        if (stream.htspStream && stream.htspLive && !background) return
        val pausedUrl = stream.currentStreamUrl
        val pausedFeeder = stream.htspFeeder
        val htsp = stream.htspStream
        // MXC3 / MXC4: a player nobody sees (the app in the background, the PiP window closed, the
        // screen off) passes its own delay — 5 s or none — also for a timeshift subscription
        val delayMs = if (delayOverrideMs >= 0L) delayOverrideMs
            else if (htsp && stream.htspLive) HTSP_BG_TIMESHIFT_DROP_MS else HTTP_PAUSE_DROP_MS
        httpPauseDropJob = lifecycleScope.launch {
            if (delayMs > 0L) kotlinx.coroutines.delay(delayMs)
            // a zap meanwhile (the switch sets the url before an async auth probe) belongs to the new channel
            if (isPlayingState.value || seekablePlayback || !engine.ready || engine.tornDown) return@launch
            if (htsp) {
                if (!stream.htspStream || stream.htspFeeder !== pausedFeeder || pausedFeeder == null) return@launch
                httpInputDropped = true
                // M867: ExoPlayer stops reading first, so the closed bridge is not taken for a dropout
                if (exoActive) exoEngine?.halt()
                pausedFeeder.stop()   // cancels the subscription coroutine -> unsubscribe (HtspSession.endSubscription)
                if (!exoActive) VlcEngine.stopAsync(engine.player)   // libVLC off the pipe without the end-of-stream recovery
                if (VlcVerbosePref.get(this@PlayerActivity)) CrashLogger.report(this@PlayerActivity, "PlayerActivity.htspPause",
                    "paused ${delayMs / 1000} s${if (background) " in the background" else ""} -> HTSP subscription released, Play starts the channel afresh")
                return@launch
            }
            if (stream.currentStreamUrl != pausedUrl || stream.htspStream) return@launch
            httpInputDropped = true
            val feeder = stream.httpFeeder
            if (exoActive) exoEngine?.halt()   // M870: ExoPlayer stops reading before its pipe closes
            // libVLC's stop() is synchronous and may hang (M535) -> never on the main thread
            if (feeder != null) feeder.stop() else VlcEngine.stopAsync(engine.player)
            ttx.session.stopHttp()   // the teletext side branch (M713) is a second subscription on the same tuner
            // a normal event, not a fault: only with the verbose player log, so the diagnostic log stays clean
            if (VlcVerbosePref.get(this@PlayerActivity)) CrashLogger.report(this@PlayerActivity, "PlayerActivity.httpPause",
                "paused ${HTTP_PAUSE_DROP_MS / 1000} s -> HTTP live input dropped (${if (feeder != null) "feeder" else "libVLC"}), Play starts the channel afresh")
        }
    }

    /** Cancels the pending drop and forgets a done one (resume, or a new medium via startPlayback). */
    private fun clearHttpPauseDrop() {
        httpPauseDropJob?.cancel()
        httpPauseDropJob = null
        httpInputDropped = false
        dvrReleaseJob?.cancel()   // MXC4: the same for a recording
        dvrReleaseJob = null
        dvrReleased = false
    }

    /** MXC4: a paused recording let go of its stream (libVLC and the feeder stopped); Play reopens it at the playhead. */
    private var dvrReleased = false
    private var dvrReleaseJob: Job? = null

    /**
     * MXC3 / MXC4: the player is not seen — its PiP window was closed in the background, the app went
     * to the background, the screen went off. A paused stream holds the account's connection slot on
     * the server (an HTTP socket libVLC keeps open, a /dvrfile read, an HTSP subscription), so it goes
     * after [delayMs] (0 = now): live the way a paused live stream goes (issue #32 / M790; Play starts
     * the channel afresh), a recording by stopping libVLC and its feeder (Play reopens it at the
     * playhead). Pauses a playing stream first. Idempotent.
     */
    private fun releaseHiddenStream(delayMs: Long, why: String) {
        if (!engine.ready || engine.tornDown) return
        if (!seekablePlayback) {
            // M902 (issue #61): a reconnect in progress does not go on behind a hidden player - its next
            // attempt opened the channel again in the background, with sound and a tuner in use. It is cut
            // off here and the channel is started again when the player is back in front.
            if (reconnect.reconnecting.value) {
                reconnect.cancel()
                reconnect.clearPending()
                reconnectCutByHide = true
            }
            if (httpInputDropped) return
            if (stream.htspFeeder == null && stream.currentStreamUrl == null) return   // nothing opened (the list-first start)
            if (isPlayingState.value) togglePlayPause()
            else runCatching { if (corePlaying()) corePause() }
            armHttpPauseDrop(background = true, delayOverrideMs = delayMs)
            ConnSlotGuard.log(this, "player not seen ($why): live stream released in ${delayMs / 1000} s")
            return
        }
        if (dvrReleased) return
        if (isPlayingState.value) togglePlayPause()
        else runCatching { if (corePlaying()) corePause() }
        dvrReleaseJob?.cancel()
        val url = stream.currentStreamUrl
        dvrReleaseJob = lifecycleScope.launch {
            if (delayMs > 0L) kotlinx.coroutines.delay(delayMs)
            if (isPlayingState.value || !seekablePlayback || dvrReleased) return@launch
            if (!engine.ready || engine.tornDown || stream.currentStreamUrl != url) return@launch
            saveDvrProgress()
            dvrReleased = true
            reconnect.cancel()
            reconnect.clearPending()
            runCatching { stream.httpFeeder?.stop() }   // the digest path (HttpTsFeeder) holds its own socket
            if (exoActive) exoEngine?.halt()            // M876: ExoPlayer lets go of its connection the same way
            else VlcEngine.stopAsync(engine.player)     // closes libVLC's HTTP / DvrProxy connection
            ConnSlotGuard.log(this@PlayerActivity, "player not seen ($why): recording released at ${dvr.playheadMsState.value / 1000} s, Play reopens it there")
        }
    }

    /**
     * MXC3: the app went to the background with this player not seen ([screenOff] false), or the
     * screen went off / the box went to standby. Returns true when the player keeps playing in the
     * background and keeps its stream: the radio with "Radio plays in the background" (M623) — on a
     * TV box only while the screen is on, on a phone also with the screen off. Everything else lets go
     * of its stream at once (live: Play / the wake start it afresh; a recording: reopened at the
     * playhead); a picture-in-picture window is closed when the screen goes off.
     */
    private fun onAppHidden(screenOff: Boolean): Boolean {
        if (isFinishing || isDestroyed) return false
        if (inPipState.value) {
            if (!screenOff) return engine.ready && !engine.tornDown && isPlayingState.value
            ConnSlotGuard.log(this, "screen off -> picture-in-picture player closed")
            finishAndRemoveTask()
            return false
        }
        val radioPlaying = live.playKind == "radio" && engine.ready && !engine.tornDown && isPlayingState.value
        if (radioPlaying && (!screenOff || !isTvDevice())) return true
        releaseHiddenStream(0L, if (screenOff) "screen off" else "app in the background")
        return false
    }

    /** MXC4: Play on a recording released by [releaseHiddenStream] — the stream is opened again at the playhead. */
    private fun reopenReleasedDvr() {
        val pos = dvr.playheadMsState.value
        dvrReleased = false
        isPlayingState.value = true
        reconnect.resetDvrReopen()
        seekDvrTo(pos, pos, dvr.durationMs)
    }

    /** Turns off the seek spinner (Playing/Buffering reached 100 %, or a new live start). */
    private fun hideSeekSpinner() {
        if (seekingState.value) TsSeekLog.event(this, "libVLC playing again")   // timeshift jump timing log
        seekSpinnerJob?.cancel(); seekingState.value = false; uncoverVideoAfterPlaying()   // M756, M756-fix
        resumeMute()   // M918: playing, but the jump to the saved position is still to come
    }

    /** The spinner in the middle during a resync; a Playing/Buffering event turns it off, fallback after 4 s. */
    private fun showSeekSpinner() {
        seekingState.value = true
        seekSpinnerJob?.cancel()
        seekSpinnerJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(4000)
            seekingState.value = false
        }
    }

    /** Seek a DVR recording to the target programme-relative time by REBUILDING the stream.
     *  Direct URL -> a new Media with :start-time (libVLC seeks via HTTP Range).
     *  Feeder/pipe -> restart the HTTP feed at an estimated byte offset (a pipe cannot be seeked).
     *  In both cases it seeds the playhead clock to the target time. */
    /** Where the programme starts in the recorded file (the padding before it), ms. */
    private fun dvrFileOffsetMs(): Long =
        if (dvr.progStartSec > 0 && dvr.realStartSec in 1 until dvr.progStartSec)
            (dvr.progStartSec - dvr.realStartSec) * 1000 else 0L

    private fun seekDvrTo(targetMs: Long, fromMs: Long, dur: Long) {
        if (!opener.opened) return   // M940: still being opened - the opening would undo the seek
        dvr.reachedEnd = false   // M915 (issue #84): rewound after the end - watched only when it ends again
        val url = stream.currentStreamUrl ?: return
        if (!engine.ready) return
        val offsetMs = dvrFileOffsetMs()
        val fileMs = (offsetMs + targetMs).coerceAtLeast(0L)   // time in the file (0 = the real start of the recording)
        reconnect.clearPending()
        // An ordinary seek = a short stream restart; show only the light seek spinner, NOT "Reconnecting"
        // (that belongs only to a real dropout/reconnect). A Playing/Buffering event turns it off,
        // fallback after 6 s in case the event never arrives.
        seekingState.value = true
        seekSpinnerJob?.cancel()
        seekSpinnerJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(6000)
            seekingState.value = false
        }
        if (!exoActive) coverVideo()   // M756 (issue #40); ExoPlayer keeps its picture until the new one
        opener.seekDvrFile(url, fileMs, offsetMs, fromMs, dur)   // M670: the body is in StreamOpener
        // M594: the time and target of the last seek — when an end/error arrives right after it,
        // it is a hit EOF (the file is shorter than the duration from the EPG) and not a real end
        dvrSeek.markSeek(targetMs)
        // playhead straight to the target position + a seed for the clock (after the restart player.position is
        // invalid, the clock must not read it - it takes the seed and ticks on from there)
        dvr.playheadMsState.value = targetMs
        dvr.seekSeedState.value = targetMs
    }

    /** A double tap on the left/right side (YouTube-style): a 10 s skip.
     *  DVR -> a seek within the media (accumulated); active timeshift -> subscriptionSkip immediately. */
    private fun doubleTapSeek(forward: Boolean) {
        when {
            seekablePlayback -> dvrSeek.doubleTap(forward, applyImmediately = false)
            stream.htspLive -> {
                if (timeshift.maxRewindMs() <= 0L) return   // timeshift is engaged only by a pause, until then there is nothing to seek through
                timeshiftSkip(if (forward) 10 else -10)   // live timeshift: cheap, seek immediately
                dvrSeek.doubleTap(forward, applyImmediately = true)
            }
            else -> return   // no seeking (live without timeshift) -> ignore
        }
    }

    /** Horizontal dragging (MX Player) -> a skip of the given number of seconds (negative = backwards). */
    private fun scrubSeek(seconds: Int) {
        if (seconds == 0) return
        when {
            seekablePlayback -> dvrSeek.seekRelative(seconds.toLong() * 1000L)
            stream.htspLive -> { if (timeshift.maxRewindMs() > 0L) timeshiftSkip(seconds) }  // the same convention as seekRelative: negative = backwards
            else -> {}
        }
    }

    // M473 / M669: currentEventId / currentLiveEvent / runningRecordingHere / currentEventRecording in DvrRecordController

    /** TV/box (Android TV) — for detecting where the archive choice should be shown. */
    private fun isTvDevice(): Boolean = isTvBox   // M679: DeviceKind.kt; M829: the same lazy value

    // ===== M657: the core of channel switching (selectChannelOrArchive, resolveArchiveChoice,
    // rememberPlayback, playRecordingFromStart, saveLastLive, switchToIndex) — ChannelSwitcher.kt
    // (M677: calls go directly through the switcher) =====
    private val switcher: ChannelSwitcher by lazy {
        ChannelSwitcher(this, lifecycleScope, live, stream, tracks, object : ChannelSwitcher.Actions {
            override fun isTvDevice(): Boolean = this@PlayerActivity.isTvDevice()
            override fun pokeControls() { this@PlayerActivity.pokeControls() }
            override fun closeChannelList() { this@PlayerActivity.closeChannelList() }
            override fun refreshDvrState() { this@PlayerActivity.refreshDvrState() }
            override fun cancelReconnect() { reconnect.cancel() }
            override fun requestPin(onOk: () -> Unit, onCancel: () -> Unit, channelIndex: Int?) {
                this@PlayerActivity.requestPin(onOk = onOk, onCancel = onCancel, channelIndex = channelIndex)
            }
            override fun playHtspLive(server: sk.tvhclient.shared.model.TvhServer, channelId: Long, timeshift: Boolean): Boolean =
                opener.playHtspLive(server, channelId, timeshift)
            override fun playLiveAuto(server: sk.tvhclient.shared.model.TvhServer, url: String) { opener.playLiveAuto(server, url) }
            override fun playDvrViaFeeder(server: sk.tvhclient.shared.model.TvhServer, url: String) { opener.playDvrViaFeeder(server, url) }
            override fun playHttp(url: String) { opener.playHttp(url) }
            override fun setHasVideo(v: Boolean) { vlcEvents.hasVideo.value = v }
            override fun htspInitDone(): Boolean = this@PlayerActivity.htspInitDone
            override fun setHtspInitDone(v: Boolean) { this@PlayerActivity.htspInitDone = v }
            override fun archiveChoiceIdx(): Int = archiveChoiceIdxState.value
            override fun setArchiveChoiceIdx(v: Int) { archiveChoiceIdxState.value = v }
            override fun setArchiveChoiceSel(v: Int) { archiveChoiceSelState.value = v }
            override fun recInProgressByChan(): Map<String, sk.tvhclient.shared.model.DvrEntry> = this@PlayerActivity.recInProgressByChan.value
            override fun dvrUuid(): String? = dvr.uuid
            override fun dvrFinished(): Boolean = seekablePlayback && dvr.uuid != null && !dvr.recording   // M727
            override fun onTsDuration(fileMs: Long): Boolean {   // M727 (issue #28): the file's own length
                if (!seekablePlayback || dvr.recording) return true
                val len = fileMs - dvrFileOffsetMs()
                // M730 (audit R13): plausible only within 1.5x of the planned length (+ 15 min of padding)
                val planned = dvr.durationMs
                if (planned > 0L && len > planned * 3 / 2 + 15 * 60_000L) {
                    CrashLogger.report(this@PlayerActivity, "PlayerActivity.tsDuration",
                        "file clock says ${len / 1000} s, planned ${planned / 1000} s — PCR jump inside the file, index not used")
                    return false
                }
                if (len > 1000L && kotlin.math.abs(len - dvr.durationMs) > 5000L) {
                    if (VlcVerbosePref.get(this@PlayerActivity)) CrashLogger.report(this@PlayerActivity, "PlayerActivity.tsDuration",
                        "recording length ${dvr.durationMs / 1000} s (planned) -> ${len / 1000} s (from the file)")
                    dvr.durationMs = len
                    dvr.durationState.value = len
                    dvr.lengthOpen = false   // M836: the real length is known after all
                }
                return true
            }
            override fun intentUuid(): String? = intent.getStringExtra(EXTRA_UUID)
            override fun startActivity(i: android.content.Intent) { this@PlayerActivity.startActivity(i) }
        })
    }

    /** Closing the player: if it was started via "from the start" from live TV, return to the original channel. */
    /** M342/M344: BACK from playing radio = a handoff to RadioPlayerService.
     *  Returns true if the handoff happened (the activity finished) — the radio keeps playing
     *  in the background with the mini bar. Modern: phone and TV. M624: classic on the
     *  phone too (the mini bar is now in classic as well); classic on TV as before — it has no
     *  panel, so the radio would play with no controls. */
    private fun radioHandoffIfPossible(): Boolean {
        if (live.playKind != "radio") return false
        if (isAutomotive(this)) return false   // parked app: no playback outside the player
        if (UiModePref.get(this) != UiModePref.MODERN && isTvDevice()) return false
        // M914 (issue #86): the station that plays, not the one on the screen - that one can be a preview,
        // wait for its PIN, or be the first of a group switched in the list. The service cannot ask for a PIN.
        val uuid = live.currentUuid() ?: return false
        if (live.isPinOwed()) return false
        val server = live.server ?: sk.tvhclient.shared.Tvh.store.active() ?: return false
        if (!engine.ready || !corePlaying()) return false
        zap.cancel()
        // the list for next / previous has to contain the station
        val list = LivePlaylist.channels.takeIf { l -> l.any { it.uuid == uuid } }
            ?: LivePlaylist.allChannels.takeIf { l -> l.any { it.uuid == uuid } }
            ?: (LivePlaylist.hiddenChannels.filter { it.uuid == uuid } + LivePlaylist.channels)
        val ch = list.firstOrNull { it.uuid == uuid }
        RadioCenter.stations = list.map {
            RadioCenter.RadioStation(it.uuid, it.name, it.piconUrl, it.nowTitle, it.nowStart, it.nowStop)
        }
        // M739 (audit B9): this player lets go of its stream FIRST (feeders closed, libVLC stopped on a
        // worker) — the radio service's request used to arrive while our subscription still held the
        // account's only connection (a late 405, the radio stopped) or both played for a moment
        teardownPlayerAsync()
        // M916 (issue #95): the sleep timer goes with the radio
        RadioCenter.sleepAt = sleep.remainingMs().let { if (it > 0L) android.os.SystemClock.elapsedRealtime() + it else 0L }
        RadioCenter.play(
            this, server, uuid,
            ch?.name ?: "",
            picon = ch?.piconUrl,
            epgTitle = ch?.nowTitle ?: "",
            epgStart = ch?.nowStart ?: 0L,
            epgStop = ch?.nowStop ?: 0L
        )
        finish()
        return true
    }

    private fun closePlayer() {
        // M494: leaving the player = there is nothing left to restore (the user ended up
        // on the list, not on a channel). Returning to a live channel from the archive is not a departure.
        if (returnLiveUuid == null) LastPlayback.clear(this)
        if (radioHandoffIfPossible()) return
        val ru = returnLiveUuid
        if (ru != null) {
            returnLiveUuid = null
            val i = android.content.Intent(this, PlayerActivity::class.java).apply {
                putExtra(EXTRA_UUID, ru)
                putExtra(EXTRA_TITLE, returnLiveTitle ?: "")
            }
            runCatching { startActivity(i) }
            finish()
        } else if (!autoPipIfPossible()) finish()   // M343: respect Auto-PiP being off — BACK = stop, not PiP
    }

    /** Switches to the neighbouring live channel (delta +1 / -1). */
    /** A short haptic tick on a channel switch — phone/tablet in modern mode only (M336). */
    private fun hapticChannelSwitch() {
        if (isTvBox) return
        if (UiModePref.get(this) != UiModePref.MODERN) return
        runCatching {
            window.decorView.performHapticFeedback(
                android.view.HapticFeedbackConstants.KEYBOARD_TAP
            )
        }
    }

    // M407 / M652: fast-zapping debounce in ZapDebounce.kt
    private val zap: ZapDebounce by lazy {
        ZapDebounce(live,
            haptic = { hapticChannelSwitch() },
            pokeOnCommit = { ZapOverlayPref.get(this) },
            commit = { target, poke -> switcher.switchToIndex(target, poke = poke) })
    }
    private fun switchLive(delta: Int) { zap.switchLive(delta) }

    // ===== M369 / M640: the group filter in the channel list — LiveGroups.kt =====
    private val groups: LiveGroups by lazy {
        LiveGroups(this, live,
            epgUpcoming = { epg.upcoming.value },
            navIndex = navChannelIndexState,
            groupLabel = activeGroupLabelState)
    }

    // ===== M370 / M635: channel search — ChannelSearch.kt =====
    /** Picking a channel from the search results: switches (the group too if needed) and starts playing. */
    private fun selectLiveByUuid(uuid: String) {
        okLongFired = true   // swallows the following OK-up, otherwise the list would confirm a different channel (index 0)
        search.close()
        closeChannelList()
        var i = live.uuids.indexOf(uuid)
        if (i < 0) { groups.apply(LivePlaylist.GROUP_ALL); i = live.uuids.indexOf(uuid) }
        if (i >= 0) switcher.selectChannelOrArchive(i, poke = false)
    }

    // overlay state (from Compose) — while one is open the D-pad is handled by us (the list) or by Compose (the menu)
    private var trackMenuOpen = false
    private var channelListOpen = false
    private val closeChannelListState = androidx.compose.runtime.mutableStateOf(0)
    // Options (Audio / Subtitles / SW decoding) — a vertical overlay, navigated from the Activity
    private var optionsOpen = false
    private var remoteDebug = false
    /** The PiP button in the controls (M349-fix2): show it only when Auto-PiP
     *  is OFF in settings — then the only way into PiP is manual. With
     *  Auto-PiP on the button is pointless (BACK enters PiP by itself).
     *  pipSupported also rules out TVs (they do not have FEATURE_PICTURE_IN_PICTURE). */
    // M575: on TV the button is not offered even when the box reports PiP — the window cannot
    // be controlled with the remote (issue #11)
    private fun pipButtonVisible(): Boolean = pip.supported && !isTvDevice() && !AutoPipPref.get(this)

    private var controlsShown = false
    private val openOptionsState = androidx.compose.runtime.mutableStateOf(0)
    private val closeOptionsState = androidx.compose.runtime.mutableStateOf(0)
    private val optionsNavState = androidx.compose.runtime.mutableStateOf(0)
    // Sleep timer
    // M629: the sleep timer in SleepTimer.kt
    private val sleep: SleepTimer by lazy { SleepTimer(this) { finish() } }
    // Control panel navigation (we drive focus from the Activity, not through Compose focus)
    private val controlNavState = androidx.compose.runtime.mutableStateOf(0)
    private var okLongFired = false

    // Parental lock (PIN) — state and keys in PinPrompt.kt (M629), PinDialog drawing in PlayerUi
    private val pin: PinPrompt by lazy {
        PinPrompt(this,
            isTv = { isTvDevice() },
            channelCount = { live.uuids.size },
            openChannelList = { openChannelList() },
            switchToIndex = { idx -> switcher.switchToIndex(idx) },
            onRequested = { okLongFired = false })   // the PIN prompt takes over input; the OK gesture is thereby ended
    }
    /** M737: the subtitle overlay's last clock value (kept while the player is stopping). */
    @Volatile private var lastSubClock = 0L
    /** M737: the player must not be asked anything right now (a stop() runs on another thread). */
    internal fun engineQuiet(): Boolean = engine.quiet

    /** M939: the recording has been played to its end (the position clock must not save over "watched"). */
    internal fun dvrAtEnd(): Boolean = dvr.reachedEnd

    /** M940: the recording's stream has been given to the player (see DvrPositionTicker). */
    internal fun dvrOpened(): Boolean = engine.ready && opener.opened

    /** M737: the channel uuid whose parental lock guards the recording being opened (null = not a recording). */
    private fun dvrLockUuid(): String? {
        if (intent.getStringExtra(EXTRA_DVR_UUID) == null) return null
        intent.getStringExtra(EXTRA_DVR_CHANNEL_UUID)?.takeIf { it.isNotBlank() }?.let { return it }
        // older servers leave the recording's channel empty — match it by name
        val name = intent.getStringExtra(EXTRA_DVR_CHANNEL_NAME)?.takeIf { it.isNotBlank() } ?: return null
        return (LivePlaylist.allChannels + LivePlaylist.hiddenChannels + LivePlaylist.channels).firstOrNull { it.name == name }?.uuid
    }

    /**
     * M903 (issue #73): a recording whose channel cannot be told - it carries only the channel's name
     * (a download made before M903, an older server) and no channel list is loaded to look the name
     * up in, e.g. the app was started with the server out of reach. With locked channels on that
     * server the PIN is asked for; it used to play with no question.
     */
    private fun dvrLockUnknown(serverId: String?): Boolean {
        if (intent.getStringExtra(EXTRA_DVR_UUID) == null) return false
        if (!intent.getStringExtra(EXTRA_DVR_CHANNEL_UUID).isNullOrBlank()) return false
        if (intent.getStringExtra(EXTRA_DVR_CHANNEL_NAME).isNullOrBlank()) return false
        if (LivePlaylist.allChannels.isNotEmpty() || LivePlaylist.hiddenChannels.isNotEmpty() || LivePlaylist.channels.isNotEmpty()) return false
        return ParentalLock.anyLockedProtected(this, serverId)
    }

    private fun requestPin(onOk: () -> Unit, onCancel: () -> Unit, markUnlock: Boolean = true, channelIndex: Int? = null) {
        pin.request(onOk, onCancel, markUnlock, channelIndex)
    }
    /**
     * M904 (issue #63): the PIN for the locked live channel that is already open (a return to the
     * player). Until it is entered the channel stays owed - leaving the prompt through the channel
     * list does not make Play free.
     */
    private fun requestReturnPin(onOk: () -> Unit, onCancel: () -> Unit) {
        live.pinOwed = live.currentUuid()
        requestPin(onOk = {
            live.pinOwed = null
            // M914 (issue #87): the channel was never opened - this is its first start, not a resume
            val first = live.firstStart
            if (first != null) { live.firstStart = null; first() } else onOk()
        }, onCancel = onCancel, channelIndex = live.index)
    }

    /**
     * M914 (issues #81, #87): the PIN before the first start of a live channel. The channel owes its PIN
     * by its uuid from the first moment: leaving the prompt through the list and switching the group
     * does not make Play free, and the correct PIN really clears the debt (the first onStart marks the
     * channel as owed too, and nothing cleared that - no reconnect, and Play asked again).
     */
    private fun requestFirstPin(channelUuid: String, doPlay: () -> Unit) {
        live.playingUuid = channelUuid
        live.pinOwed = channelUuid
        // nothing plays yet: "playing" is the state the player starts with, so the first press of
        // Play/Pause counted as a pause and the second one started the channel
        isPlayingState.value = false
        val start: () -> Unit = {
            live.pinOwed = null
            live.firstStart = null
            isPlayingState.value = true
            doPlay()
        }
        live.firstStart = start
        requestPin(onOk = start, onCancel = { finish() }, channelIndex = live.index)
    }
    // The "Resume playback" dialog — D-pad handling in dispatchKeyEvent (on a box it had no focus)
    private val resumePromptState = androidx.compose.runtime.mutableStateOf(false)
    private val resumeSelState = androidx.compose.runtime.mutableStateOf(1)   // 0=No, 1=Yes (default)
    private val resumeAnswerState = androidx.compose.runtime.mutableStateOf(0) // 0=none, 1=Yes, 2=No
    // The choice on an archived channel (live / from the start) right inside the player
    private val archiveChoiceIdxState = androidx.compose.runtime.mutableStateOf(-1) // index of the channel awaiting the choice, -1 = none
    private val archiveChoiceSelState = androidx.compose.runtime.mutableStateOf(0)   // 0=live, 1=from the start (D-pad)
    private val recInProgressByChan = androidx.compose.runtime.mutableStateOf<Map<String, sk.tvhclient.shared.model.DvrEntry>>(emptyMap())
    // Return to the original live channel after closing a DVR player started via "from the start"
    private var returnLiveUuid: String? = null
    private var returnLiveTitle: String? = null

    // DVR scrub (M597/M598) — ScrubController.kt (M646); accessed directly via scrub
    private val scrub: ScrubController by lazy {
        ScrubController(lifecycleScope,
            barMs = { if (dvr.recording) (dvr.durationMs - 45_000L).coerceAtLeast(1L) else dvr.durationMs },
            durMs = { if (dvr.durationMs > 0) dvr.durationMs else coreLength() },
            playheadMs = { dvr.playheadMsState.value },
            seekable = { engine.ready && seekablePlayback },
            seekAbsolute = { ms -> dvrSeek.seekAbsolute(ms) },
            poke = { pokeControls() })
    }

    // M651: keys during normal playback (block 4 of dispatchKeyEvent) in PlaybackKeys.kt
    private val playbackKeys: PlaybackKeys by lazy {
        PlaybackKeys(this, live, scrub, numEntry, controlNavState,
            seekable = { seekablePlayback },
            controlsShown = { controlsShown },
            modernTvActive = { modernTvActive() },
            controlOrder = { canZap ->
                currentControlOrder(canZap)
            },
            actions = object : PlaybackKeys.Actions {
                override fun switchLive(delta: Int) { this@PlayerActivity.switchLive(delta) }
                override fun showZapBar() { this@PlayerActivity.showZapBar() }
                override fun openModernOverlayAtCurrent() { modernOv.openAtCurrent() }
                override fun openModernOverlay() { modernOv.open() }
                override fun openModernOverlayForSeek(dir: Int, event: android.view.KeyEvent) { modernOv.openForSeek(dir, event) }
                override fun timeshiftAvailable(): Boolean = timeshiftSeekAvailable()
                override fun timeshiftStream(): Boolean = stream.htspLive   // M806
                override fun timeshiftStep(dir: Int) {
                    TsSeekLog.keyPressed(this@PlayerActivity, if (dir > 0) "right (classic)" else "left (classic)")
                    timeshift.skip(dir * TimeshiftTuningPref.stepSec(this@PlayerActivity))
                }
                override fun showControlsFocused() { this@PlayerActivity.showControlsFocused() }
                override fun showControlsOnSkip() {
                    this@PlayerActivity.showControlsFocused()
                    CommBreaks.focused.value = true
                }
                override fun isPlaying(): Boolean = isPlayingState.value
                override fun pokeControls() { this@PlayerActivity.pokeControls() }
                override fun activateControl(id: String?) { this@PlayerActivity.activateControl(id) }
                override fun togglePlayPause() { this@PlayerActivity.togglePlayPause() }
                override fun openChannelListLong() {
                    okLongFired = true; openChannelList()  // okLongFired swallows the following OK-up
                }
                override fun modernPlaybackOk(down: Boolean, event: android.view.KeyEvent): Boolean =
                    modernOv.handlePlaybackOk(down, event) {
                        okLongFired = true   // swallows the OK-up, otherwise the up would immediately confirm the channel and close the list
                        openChannelList()
                    }
                override fun beginScrub(dir: Int) { this@PlayerActivity.beginScrub(dir) }
                override fun initScrub() { scrub.init() }
            })
    }

    /**
     * M598: an arrow with the controls hidden in the archive. Until now it seeked straight away (-15 s / +30 s)
     * — the picture stuttered on every press and while holding, even though the user was still only looking
     * for the spot. Now the bar opens with a cursor, the cursor moves one step and the seek itself
     * is performed only once it settles (M597) or after OK.
     */
    private fun beginScrub(dir: Int) {
        val order = currentControlOrder()
        val seekIdx = order.indexOf("seek")
        if (seekIdx < 0) { showControlsFocused(); return }
        val wasOnSeek = controlsShown && controlNavState.value == seekIdx
        controlNavState.value = seekIdx
        CommBreaks.focused.value = false   // M941
        if (!wasOnSeek) scrub.init()
        scrub.step(dir)
        scrub.scheduleAuto()
        pokeControls()
    }

    // A counter for refreshing the lock icons in the in-player list after a lock change.
    private val lockTickState = androidx.compose.runtime.mutableStateOf(0)

    /** Locks/unlocks a channel in the player's list (like a long press on the phone). PIN-protected. */
    private fun toggleLockAt(idx: Int) {
        val srv = live.server ?: return
        val uuid = live.uuids.getOrNull(idx) ?: return
        val doToggle: () -> Unit = {
            val now = ParentalLock.isChannelLocked(this, srv.id, uuid)
            ParentalLock.setChannelLocked(this, srv.id, uuid, !now)
            lockTickState.value = lockTickState.value + 1
        }
        // if the lock is active and we are outside the window, verify the PIN first; once entered the grace window applies
        // (the same "do not ask for X min after unlocking" rule as when switching) -> markUnlock = true
        if (ParentalLock.needsPin(this)) requestPin(onOk = doToggle, onCancel = { }, markUnlock = true)
        else doToggle()
    }

    /**
     * M544: callbacks for PlayerUi that are passed CONDITIONALLY (`if (...) cb else null`)
     * are fixed fields of the activity, not lambdas created in the composition. Compose memoizes
     * a lambda argument into a slot; when the condition flipped (htspStreamState, canZap)
     * inside `key(videoSurfaceGen)` the slots shifted and on recomposition the slot
     * expected to hold a Function1 contained a different lambda -> ClassCastException
     * "$$ExternalSyntheticLambda7 cannot be cast to Function1" (Pixel 9, 1.0.5).
     * A field takes up no slot, so there is nothing to shift.
     */
    private val pickHtspSpuCb: (Int) -> Unit = { id -> trackMenu.pickHtspSpu(id) }
    private val prevChannelCb: () -> Unit = { switchLive(-1) }
    private val nextChannelCb: () -> Unit = { switchLive(+1) }

    // --- Channel context menu in the player (long-press OK / long press) — ChannelContextMenu.kt (M641) ---
    private val ctxMenu: ChannelContextMenu by lazy {
        ChannelContextMenu(this, live, groups,
            epgUpcoming = { epg.upcoming.value },
            recInProgress = { recInProgressByChan.value },
            canRecord = { dvrRec.canRecordState.value },
            navIndex = navChannelIndexState,
            okLongFired = { okLongFired },
            actions = object : ChannelContextMenu.Actions {
                override fun showInfo(idx: Int) = info.show(idx)
                override fun playFromStart(rec: sk.tvhclient.shared.model.DvrEntry, nowStart: Long, nowStop: Long) =
                    switcher.playRecordingFromStart(rec, nowStart, nowStop)
                override fun switchTo(idx: Int) = switcher.switchToIndex(idx)
                override fun toggleLock(idx: Int) = toggleLockAt(idx)
                override fun record(ch: LivePlaylist.LiveChannel, ev: sk.tvhclient.shared.model.EpgEvent) = dvrRec.recordFromCtxMenu(ch, ev)
                override fun enterReorder() = reorder.enter()
            })
    }

    // ===== M541 / M638: favourites reordering mode (D-pad) — FavReorder.kt =====
    private val reorder: FavReorder by lazy {
        FavReorder(this,
            serverId = { (live.server ?: Tvh.store.active())?.id },
            liveUuids = { live.uuids },
            liveChannels = live.channelsState,
            navIndex = navChannelIndexState,
            groupLabel = activeGroupLabelState,
            groupLabelFor = { key -> groups.labelFor(key) },
            reapplyFavGroup = { groups.refreshFavOrder(); groups.apply(LivePlaylist.GROUP_FAV) },
            okLongFired = { okLongFired })
    }

    // --- Programme info (details) in the player — ChannelInfo.kt (M643) ---
    private val info: ChannelInfo by lazy {
        ChannelInfo(lifecycleScope, live,
            epgUpcoming = { epg.upcoming.value },
            cacheChannelEpg = { uuid, list -> epg.cacheChannelEpg(uuid, list) },
            dvrRecordVisible = { dvrRecordVisible() },
            toggleRecord = { toggleRecordCurrent() },
            onShown = { zapBar.hide() })
    }
    // M280: confirmation of ending live playback (BACK) — like the exit dialog in the menu
    private val exitConfirmState = androidx.compose.runtime.mutableStateOf(false)
    private val exitConfirmSelState = androidx.compose.runtime.mutableStateOf(0) // 0=Cancel, 1=Exit

    // ---- M430 / M628: the compact zapping bar — both state and drawing in ZapBar.kt ----
    private val zapBar: ZapBar by lazy {
        ZapBar(lifecycleScope,
            suppressed = { controlsShown || modernOv.visible.value || info.visible.value })
    }
    private fun showZapBar() { zapBar.show(live.channelsState.value.getOrNull(live.indexState.value)) }

    private val listKeys: ChannelListKeys by lazy {
        ChannelListKeys(this, live, groups, search, reorder, navChannelIndexState, groupPickerState,
            object : ChannelListKeys.Actions {
                override var okLongFired: Boolean
                    get() = this@PlayerActivity.okLongFired
                    set(v) { this@PlayerActivity.okLongFired = v }
                override fun openContextMenu(idx: Int) { ctxMenu.open(idx) }
                override fun closeList() { closeChannelList() }
                override fun switchDelayed(idx: Int) {
                    // M600-fix: wait until the video returns from the preview rectangle to full screen
                    lifecycleScope.launch {
                        kotlinx.coroutines.delay(320)
                        switcher.switchToIndex(idx, poke = false)
                    }
                }
                override fun selectOrArchive(idx: Int) { switcher.selectChannelOrArchive(idx, poke = false) }
                override fun reselectCurrent() {
                    closeChannelList()
                    if (modernTvActive()) modernOv.open() else showControlsFocused()
                }
            })
    }
    /** M605: the "TV channels" / "Radio" tile opened the player with the list right at start. */
    private var listFirst = false

    private fun openChannelList() {
        // M371: open it even with 1 channel if there are groups to switch between (e.g. Favourites with 1 channel),
        // otherwise the filtered list could no longer be opened or switched back.
        groups.refreshFavOrder()   // M541: the favourites may have changed in the Channels list
        if (live.uuids.size < 2 && groups.keys().size <= 1) return
        groupPickerState.value = false
        search.deactivateSilently()
        activeGroupLabelState.value =
            if (groups.keys().size > 1) groups.labelFor(LivePlaylist.activeGroupKey) else ""
        navChannelIndexState.value = live.index.coerceAtLeast(0)
        listKeys.openedAt = android.os.SystemClock.uptimeMillis()
        openChannelListState.value = openChannelListState.value + 1
    }
    private fun closeChannelList() {
        reorder.exit()   // M541
        groupPickerState.value = false
        search.deactivateSilently()
        closeChannelListState.value = closeChannelListState.value + 1
    }
    private fun closeOptions() {
        closeOptionsState.value = closeOptionsState.value + 1
    }

    /** Opens the sleep timer duration picker (available by touch and by D-pad). */
    private fun openSleepMenu() {
        optionsNavState.value = 0
        openOptionsState.value = openOptionsState.value + 1
    }

    /** Sleep timer duration picker. */
    private fun selectOption(idx: Int) {
        sleep.set(sleep.durations.getOrElse(idx) { 0 })
        closeOptions()
    }

    // --- Track menu (audio/subtitles) driven from the Activity; state and helper functions in TrackState (M637) ---
    // M671: track menu actions (HTSP subtitles, profile, D-pad selection) in TrackMenuController.kt
    private val trackMenu: TrackMenuController by lazy {
        TrackMenuController(this, lifecycleScope, tracks, live, stream,
            player = { if (!engine.quiet) engine.player else null },   // M759 (audit S1)
            hooks = object : TrackMenuController.Hooks {
                override fun subtitleReset() { resetSubtitles() }
                override fun selectTeletextSub(page: Int) { teletext.selectSubPage(page) }   // M808
                override fun restartCurrentChannel() {
                    // M914 (issue #103): the channel that plays - after a group change the index points at
                    // another one, and a channel outside the list has no index at all
                    val cur = live.currentUuid() ?: return
                    val i = live.uuids.indexOf(cur)
                    if (i >= 0) { switcher.switchToIndex(i, poke = false, restart = true); return }   // M739 (audit B3)
                    val srv = live.server ?: return
                    stream.currentStreamUrl = sk.tvhclient.shared.Tvh.liveUrl(srv, cur, "", srv.profile.ifBlank { "pass" })
                    opener.replayCurrentLive()
                }
            })
    }

    private fun applyPendingSpuRestore() { tracks.applyPendingSpuRestore(stream.htspStream, seekablePlayback) }

    /** M383: the profile switcher only makes sense on HTTP live (not HTSP, not DVR,
     *  not an external URL — there the profile does not exist or cannot be changed). */
    private fun profileSwitchAvailable(): Boolean = tracks.profileSwitch.value

    // --- Activating the highlighted item of the control panel ---
    private fun activateControl(id: String?) {
        when (id) {
            "close" -> closePlayer()
            "list" -> openChannelList()
            "prev" -> { switchLive(-1); pokeControls() }
            "play" -> { togglePlayPause(); pokeControls() }
            "next" -> { switchLive(+1); pokeControls() }
            "tsrew" -> { timeshiftSkip(-30); pokeControls() }
            "tsff" -> { timeshiftSkip(+30); pokeControls() }
            "audio" -> tracks.openAudioMenu()
            "subs" -> tracks.openSpuMenu()
            "profile" -> trackMenu.openProfileMenu()
            "epg" -> openEpgInApp()
            "pip" -> enterPipAndMinimize()
            "info" -> { toggleInfo(); pokeControls() }
            "sleep" -> openSleepMenu()
            "clock" -> { PlayerClockPref.toggle(this); pokeControls() }   // M875
            "rec" -> { toggleRecordCurrent(); pokeControls() }   // M490
            "txt" -> openTeletext()   // M553
        }
    }

    private fun isCommonKey(c: Int): Boolean {
        return c in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 ||
            c in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_9 ||
            c == android.view.KeyEvent.KEYCODE_DPAD_UP ||
            c == android.view.KeyEvent.KEYCODE_DPAD_DOWN ||
            c == android.view.KeyEvent.KEYCODE_DPAD_LEFT ||
            c == android.view.KeyEvent.KEYCODE_DPAD_RIGHT ||
            c == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
            c == android.view.KeyEvent.KEYCODE_ENTER ||
            c == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER ||
            c == android.view.KeyEvent.KEYCODE_BACK ||
            c == android.view.KeyEvent.KEYCODE_DEL ||
            c == android.view.KeyEvent.KEYCODE_VOLUME_UP ||
            c == android.view.KeyEvent.KEYCODE_VOLUME_DOWN ||
            c == android.view.KeyEvent.KEYCODE_VOLUME_MUTE ||
            c == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
    }

    // M658: the chain of dispatchKeyEvent guards in PlayerKeyRouter.kt (order = behaviour)
    private val keyRouter: PlayerKeyRouter by lazy {
        PlayerKeyRouter(this, search, ttx, pin, ctxMenu, info, listKeys, modernOv, tracks, sleep, engine, playbackKeys,
            resumePromptState, resumeSelState, resumeAnswerState,
            dvrRec.askState, dvrRec.askSelState, archiveChoiceIdxState, archiveChoiceSelState,
            exitConfirmState, exitConfirmSelState, isPlayingState, optionsNavState,
            actions = object : PlayerKeyRouter.Actions {
                override val remoteDebug: Boolean get() = this@PlayerActivity.remoteDebug
                override var okLongFired: Boolean
                    get() = this@PlayerActivity.okLongFired
                    set(v) { this@PlayerActivity.okLongFired = v }
                override val seekablePlayback: Boolean get() = this@PlayerActivity.seekablePlayback
                override val liveIndex: Int get() = live.index
                override val channelListOpen: Boolean get() = this@PlayerActivity.channelListOpen
                override val infoWindowOpen: Boolean get() = this@PlayerActivity.infoWindowOpen.value   // M724-fix2
                override fun scrollInfoWindow(dir: Int) { infoScrollDir.value = dir; infoScrollTick.value++ }
                override fun closeInfoWindow() { infoWindowCloseTick.value++ }
                override val returnLiveUuid: String? get() = this@PlayerActivity.returnLiveUuid
                override val optionsOpen: Boolean get() = this@PlayerActivity.optionsOpen
                override val trackMenuOpen: Boolean get() = this@PlayerActivity.trackMenuOpen
                override val htspStream: Boolean get() = stream.htspStream
                override fun isCommonKey(kc: Int): Boolean = this@PlayerActivity.isCommonKey(kc)
                override fun resolveDvrAsk(name: String?) { dvrRec.resolveAsk(name) }
                override fun resolveArchiveChoice(fromStart: Boolean) { switcher.resolveArchiveChoice(fromStart) }
                override fun finish() { this@PlayerActivity.finish() }
                override fun openEpgInApp() { this@PlayerActivity.openEpgInApp() }
                override fun openSpuMenu() { tracks.openSpuMenu() }
                override fun openAudioMenu() { tracks.openAudioMenu() }
                override fun modernTvActive(): Boolean = this@PlayerActivity.modernTvActive()
                override fun openModernOverlay() { modernOv.open() }
                override fun showControlsFocused() { this@PlayerActivity.showControlsFocused() }
                override fun toggleInfo() { this@PlayerActivity.toggleInfo() }
                override fun togglePlayPause() { this@PlayerActivity.togglePlayPause() }
                override fun pokeControls() { this@PlayerActivity.pokeControls() }
                override fun scrubSeek(seconds: Int) { this@PlayerActivity.scrubSeek(seconds) }
                override fun toggleFavoriteAt(idx: Int, announce: Boolean) { ctxMenu.toggleFavoriteAt(idx, announce) }
                override fun closePlayer() { this@PlayerActivity.closePlayer() }
                override fun openChannelList() { this@PlayerActivity.openChannelList() }
                override fun seekRelative(deltaMs: Long) { dvrSeek.seekRelative(deltaMs) }
                override fun selectOption(idx: Int) { this@PlayerActivity.selectOption(idx) }
                override fun closeOptions() { this@PlayerActivity.closeOptions() }
                override fun selectTrackAtNav() { trackMenu.selectAtNav() }
                override fun closeTrackMenu() { tracks.closeMenu() }
                override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
                    this@PlayerActivity.dispatchKeyEvent(event)
            })
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val down = event.action == android.view.KeyEvent.ACTION_DOWN
        val kc = event.keyCode
        keyRouter.handle(kc, down, event)?.let { return it }
        return super.dispatchKeyEvent(event)
    }

    // DVR progress (position tracking for the archive) — M665: state in DvrPlayback.kt (M677: accessed directly via dvr)
    private val dvr = DvrPlayback(this)
    private val dvrInfoState = androidx.compose.runtime.mutableStateOf<sk.tvhclient.shared.model.DvrEntry?>(null)

    private fun saveDvrProgress() {
        dvr.saveProgress(if (!engine.quiet) engine.player else null)   // M737: not during a stop() elsewhere
    }

    /** M623: radio with the "Radio plays in the background" option (phone and TV) — sending the player
     *  to the background (screen off, lock, home screen, another app) does not pause the radio.
     *  In the player itself the screen stays lit (KEEP_SCREEN_ON as on TV). */
    private fun radioBackground(): Boolean =
        live.playKind == "radio" && RadioBackgroundPref.get(this) && !isAutomotive(this)

    private fun keepScreenOn(on: Boolean) {
        runOnUiThread {
            if (on) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /**
     * When the system destroys the video surface, libVLC detaches itself from it (AWindow.onSurfaceDestroyed
     * calls detachViews) and does not come back when the surface is created again: black picture, the
     * sound goes on. After a return from the background [BackgroundResume.onStart] attaches again, but in
     * picture-in-picture there is no such return and the picture stayed black in full screen too.
     */
    private fun reattachOnNewSurface(layout: VLCVideoLayout) {
        fun firstSurface(v: android.view.View): android.view.SurfaceView? = when (v) {
            is android.view.SurfaceView -> v
            is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { firstSurface(v.getChildAt(it)) }
            else -> null
        }
        val holder = firstSurface(layout)?.holder ?: return
        holder.addCallback(object : android.view.SurfaceHolder.Callback {
            private var lost = false
            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) { lost = true }
            override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                if (!lost) return
                lost = false
                layout.post {
                    // a newer layout took over, or the player is stopping (detachViews could then block)
                    if (videoLayout !== layout || isFinishing || engine.quiet) return@post
                    if (engine.player.vlcVout.areViewsAttached()) return@post   // onStart has already done it
                    runCatching {
                        engine.player.detachViews()
                        engine.player.attachViews(layout, null, true, false)
                    }
                    CrashLogger.report(this@PlayerActivity, "PlayerActivity.surface",
                        "video surface recreated -> attached again (pip=${inPipState.value})")
                }
            }
        })
    }

    /** M658: attaching the video layout from PlayerUi (originally the onAttach lambda in setContent). */
    private fun attachVideo(layout: VLCVideoLayout) {
        videoLayout = layout
        // M766: WITH the subtitle surface. Without it libVLC's direct video output refuses hardware
        // frames ("cannot blend subtitles with an opaque surface, trying next vout") and they take
        // the detour decoder -> SurfaceTexture -> OpenGL ES -> an RGBA surface: extra GPU work on
        // every frame, and the system no longer sees a video layer — an Amlogic box then composes
        // the picture as graphics and its hardware deinterlacer never runs (combing on 1080i,
        // measured over ADB on 11 Nov 2026). With the surface the decoder renders straight into the
        // SurfaceView, as in VLC for Android itself. Software decoding keeps using OpenGL ES.
        engine.player.attachViews(layout, null, true, false)
        reattachOnNewSurface(layout)
        // M539-fix2: the new player was waiting for its own (new) surface — start it now
        if (engine.onSurfaceAttached()) {
            layout.post { runCatching { if (!engine.tornDown) engine.player.play() } }
        }
        // our own subtitle overlay above the video (we decode DVB subtitles ourselves,
        // they do not go into libVLC) — synchronised to the player's time
        subOverlay?.let { old ->
            old.stopTicker()
            (old.parent as? ViewGroup)?.removeView(old)   // do not leave a frozen old overlay behind (doubled text)
        }
        val ov = SubtitleOverlayView(layout.context)
        ov.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        layout.addView(ov)
        subOverlay = ov
        ov.start(
            // M737: not while a stop() runs on another thread — keep the last value (the overlay only times subtitles)
            clockSource = { if (!engine.quiet) engine.player.time.also { lastSubClock = it } else lastSubClock },
            aspectSource = { videoAspect() }   // M708
        )
    }

    /** M675: orientation, keep-screen-on, the stream locks and immersive fullscreen (extracted from onCreate). */
    private fun setupWindow() {
        // default screen rotation per the setting (auto = fullUser as in the manifest)
        // M894: not in a car - its screen has one fixed orientation, and asking for the other one
        // (a setting restored from a phone backup) would letterbox the player
        if (!isAutomotive(this)) runCatching {
            requestedOrientation = when (OrientationPref.get(this)) {
                OrientationPref.PORTRAIT -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                OrientationPref.LANDSCAPE -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            }
        }
        remoteDebug = RemoteDebugPref.isEnabled(this)
        // Keep the screen on from player start (the screensaver/ambient mode on boxes must not kick in)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        streamLocks.acquire()  // M452

        // Immersive fullscreen — hide both the status and the navigation bar so they do
        // not cover the controls. The bars can be pulled out with a swipe.
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
        insetsController.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        insetsController.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /**
     * M919 (issue #100): Android ended the app in the background and brought the player back by
     * itself. The channel list lives only in memory, so the player came back with none: no
     * switching and an empty list until it was closed and opened again. The list is loaded here
     * the way the app's start does it (the remembered group, favourites, hidden channels); radio
     * comes back without the tag groups, those are built by the Radio tab.
     */
    private fun reloadLostList(server: sk.tvhclient.shared.model.TvhServer) {
        if (LivePlaylist.channels.isNotEmpty() || LivePlaylist.allChannels.isNotEmpty()) return
        val radio = live.playKind == "radio"
        lifecycleScope.launch {
            val loaded = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val api = Tvh.apiFor(server)
                    try {
                        val repo = Tvh.channelRepository(server, api)
                        val cats = repo.load(false)
                        (if (radio) repo.radioRows(false) else repo.allRows(false)) to cats
                    } finally {
                        api.close()
                    }
                }
            }.getOrNull() ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            if (LivePlaylist.channels.isNotEmpty() || LivePlaylist.allChannels.isNotEmpty()) return@launch   // the app loaded it meanwhile
            if (Tvh.store.active()?.id != server.id) return@launch
            val hidden = HiddenChannels.all(this@PlayerActivity, server.id)
            val pl = if (radio) buildLivePlaylist(loaded.first, emptyList(), hidden,
                renumber = { RadioNumberingPref.apply(this@PlayerActivity, it) })
            else buildLivePlaylist(loaded.first, loaded.second, hidden)
            if (pl.full.isEmpty()) return@launch
            val favs = Favorites.list(this@PlayerActivity, server.id)
            LivePlaylist.setChannels(pl.full, pl.groups,
                LastTag.toGroupKey(LastTag.get(this@PlayerActivity, server.id, radio)), favs = favs, hidden = pl.hidden)
            // the channel that plays is not in the remembered group: all channels
            val cur = live.currentUuid()
            if (cur != null && LivePlaylist.channels.none { it.uuid == cur } && pl.full.any { it.uuid == cur })
                LivePlaylist.setChannels(pl.full, pl.groups, null, favs = favs, hidden = pl.hidden)
            live.server = server
            groups.apply(LivePlaylist.activeGroupKey)   // the player's list, index and group label
            if (live.uuids.isEmpty()) groups.apply(LivePlaylist.GROUP_ALL)
            epg.hydrateEpgFromDisk(server)
            epg.startLive(server)
            epg.applyCachedEpgToChannels()
        }
    }

    /** M675: preparing the live-zapping state and the state holders before setContent (extracted from onCreate). */
    private fun setupLiveState(
        args: PlayerArgs,
        server: sk.tvhclient.shared.model.TvhServer,
        channelUuid: String?,
        channelTitle: String,
        directUrl: String?,
        streamUrl: String,
        progStart: Long,
        progStop: Long,
        progTitle: String
    ) {
        // Live zapping: prepare the list of neighbouring channels
        if (directUrl == null && channelUuid != null && LivePlaylist.channels.isNotEmpty()) {
            live.uuids = LivePlaylist.channels.map { it.uuid }
            live.names = LivePlaylist.channels.map { it.name }
            // M740 (audit B13): the remembered index only when it really points at the opened channel
            live.index = LivePlaylist.index.takeIf { it in live.uuids.indices && live.uuids[it] == channelUuid }
                ?: live.uuids.indexOf(channelUuid)
            live.server = server
            switcher.saveLastLive(server.id, channelUuid)
            epg.hydrateEpgFromDisk(server)   // M275: load the EPG from disk (survives a box restart)
            epg.startLive(server)            // M720: the live EPG window keeps now/next current
        }
        switcher.rememberPlayback()   // M494: already at start, not only after the first switch
        live.channelsState.value = LivePlaylist.channels
        // M281: fill in now/next from the cache (disk/process) for the visible list straight away, so the programme
        // names under the channels show at once even after a restart (they used to wait for a network refresh).
        epg.applyCachedEpgToChannels()
        // M605-fix: the list first — the last channel starts normally (playing behind the list
        // as a preview) and the list opens straight away; originally nothing played, which the user did not want
        // M920: not again when Android recreated the player (it reopened the list over the picture)
        listFirst = args.listFirst && live.uuids.size > 1 && !recreated
        live.indexState.value = live.index
        live.titleState.value = channelTitle
        live.uuidState.value = channelUuid
        live.progStartState.value = progStart
        live.progStopState.value = progStop
        live.progTitleState.value = progTitle
        val canZap = directUrl == null && live.uuids.size > 1
        seekablePlayback = directUrl != null
        // the control panel's default highlight = play (not the X)
        controlNavState.value = currentControlOrder(canZap).indexOf("play").coerceAtLeast(0)
        stream.currentStreamUrl = streamUrl
    }

    /**
     * M772: the programme the subtitle choice belongs to — live: the EPG title of the channel actually
     * PLAYING (fast zapping already shows the target's programme on screen), a recording: its title.
     */
    private fun subtitleProgrammeTitle(): String? {
        if (seekablePlayback) return live.progTitleState.value.ifBlank { null }
        val playing = live.currentUuid() ?: return null
        if (live.uuidState.value == playing) return live.progTitleState.value.ifBlank { null }
        // M824: the playing channel by its index in the player's own list
        return live.channelsState.value.getOrNull(live.index)?.nowTitle?.ifBlank { null }
    }

    /** M772: a new programme (an episode ends, the next show starts) gets its own subtitle choice. */
    private fun watchProgrammeForSubtitles() {
        lifecycleScope.launch {
            var last: String? = null
            androidx.compose.runtime.snapshotFlow { live.progTitleState.value to live.uuidState.value }
                .collect {
                    val key = sk.tvhclient.shared.subs.SubtitleChoice.titleKey(subtitleProgrammeTitle())
                    if (key == last) return@collect
                    last = key
                    if (engine.quiet) return@collect
                    if (stream.htspStream) trackMenu.applyAutoHtsp() else applyPendingSpuRestore()
                }
        }
    }

    private var recreated = false
    /** M917 (issue #100): the live channel that plays, for a recreation of the activity. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (dvr.uuid != null || intent.getStringExtra(EXTRA_URL) != null) return
        val u = live.currentUuid() ?: return
        outState.putString(STATE_LIVE_UUID, u)
        outState.putString(STATE_LIVE_TITLE, live.titleState.value)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // M777 / M778: the chosen refresh rate for the player. M785: not for radio — there is no
        // picture to fit the display to, the switch would only black the screen out for a moment.
        if (intent.getStringExtra(EXTRA_KIND) != "radio") DisplayRatePref.apply(this)
        // M916 (issue #95): the sleep timer the background radio has been running comes back with it
        val radioSleepLeft = RadioCenter.sleepAt.let { if (it > 0L) it - android.os.SystemClock.elapsedRealtime() else 0L }
        // The mini radio (M340) must not play alongside the full player
        RadioPlayerService.stop(this)
        if (intent.getStringExtra(EXTRA_KIND) == "radio" && radioSleepLeft > 0L) sleep.resume(radioSleepLeft)
        // Close the previous player instance (e.g. one hanging in PiP with the old channel),
        // so that an old PiP does not stay hanging when the channel is switched. The new one opens full screen.
        // M427: if the old instance hangs in PiP, a plain finish() closes the activity,
        // but the pinned PiP window (pinned task) can stay hanging as an empty card
        // — the system has to be told to remove the whole task. Outside PiP finish() is enough.
        liveInstance?.get()?.let { old ->
            if (old !== this) runCatching {
                if (old.isInPictureInPictureMode) old.finishAndRemoveTask() else old.finish()
            }
        }
        liveInstance = java.lang.ref.WeakReference(this)
        val args = PlayerArgs.from(intent)   // M658: all the intent extras in one place
        // Return to the original live channel after closing (for "Play from start" from the player)
        returnLiveUuid = args.returnLiveUuid
        returnLiveTitle = args.returnLiveTitle
        setupWindow()
        registerNoisy()   // M904 (issue #64)

        val directUrl = args.directUrl
        // M917 (issue #100): Android recreated the player (font or display size, language, or the
        // app was ended in the background) - it continues with the channel that was playing, not
        // with the one it was first opened with. Everything below, the lock check included, uses it.
        recreated = savedInstanceState != null
        val keptUuid = savedInstanceState?.getString(STATE_LIVE_UUID)
            ?.takeIf { directUrl == null && args.channelUuid != null && it != args.channelUuid }
        val keptCh = keptUuid?.let { u -> LivePlaylist.channels.firstOrNull { it.uuid == u } ?: LivePlaylist.allChannels.firstOrNull { it.uuid == u } }
        val channelUuid = keptUuid ?: args.channelUuid
        val channelTitle = if (keptUuid != null) savedInstanceState?.getString(STATE_LIVE_TITLE) ?: keptCh?.name ?: "" else args.channelTitle
        live.playKind = args.playKind
        val durationMs = args.durationMs
        val progStart = if (keptUuid != null) keptCh?.nowStart ?: 0L else args.progStart
        val progStop = if (keptUuid != null) keptCh?.nowStop ?: 0L else args.progStop
        val progTitle = if (keptUuid != null) keptCh?.nowTitle ?: "" else args.progTitle
        dvr.uuid = args.dvrUuid
        dvr.commandId = intent.getStringExtra(EXTRA_DVR_CMD_ID)   // M796
        val progStartFrac = args.progStartFrac
        val progStopFrac = args.progStopFrac
        dvr.durationMs = durationMs
        dvr.durationState.value = durationMs
        dvr.recording = args.dvrRecording
        dvr.progStartSec = args.dvrProgStartSec
        dvr.progStopSec = args.dvrProgStopSec
        dvr.realStartSec = args.dvrRealStartSec
        dvrInfoState.value = if (dvr.uuid != null || intent.hasExtra(EXTRA_DVR_CHANNEL_NAME) || intent.hasExtra(EXTRA_DVR_START_SEC) || intent.hasExtra(EXTRA_DVR_STOP_SEC) || intent.hasExtra(EXTRA_DVR_DESCRIPTION)) {
            sk.tvhclient.shared.model.DvrEntry(
                uuid = dvr.uuid.orEmpty(),
                dispTitle = progTitle.ifBlank { intent.getStringExtra(EXTRA_TITLE).orEmpty() },
                dispSubtitle = intent.getStringExtra(EXTRA_DVR_SUBTITLE).orEmpty(),
                dispDescription = intent.getStringExtra(EXTRA_DVR_DESCRIPTION).orEmpty(),
                channelName = intent.getStringExtra(EXTRA_DVR_CHANNEL_NAME).orEmpty(),
                start = intent.getLongExtra(EXTRA_DVR_START_SEC, 0L),
                stop = intent.getLongExtra(EXTRA_DVR_STOP_SEC, 0L),
                fileSize = intent.getLongExtra(EXTRA_DVR_FILE_SIZE, 0L)
            )
        } else null
        // A programme in progress: the duration grows towards the live edge; the bar must ALWAYS be visible.
        // If we have the programme's boundaries we compute relative to its start (capped by the programme's length).
        // If the boundaries are missing (the recording has no start/stop filled in) we keep pace with the length from VLC.
        // M658: the calculation and the one-second loop are in DvrDurationTicker (M528 inside).
        if (dvr.recording) {
            DvrDurationTicker(
                scope = lifecycleScope,
                playerLength = { coreLength() },
                isRecording = { dvr.recording },
                current = { dvr.durationMs },
                set = { dvr.durationMs = it; dvr.durationState.value = it }
            ).start(durationMs, dvr.progStartSec, dvr.progStopSec)
        }
        val server = Tvh.store.active()
        if (server == null || (channelUuid == null && directUrl == null)) {
            finish()
            return
        }
        dvr.serverId = server.id
        startCommBreaks(server)   // M798 (issue #44)

        // Saved position: offer to resume if it has not been watched to the end and is not
        // right at the start/end
        val saved = dvr.uuid?.let { WatchProgress.get(this, server.id, it) }
        val savedPosMs = if (saved != null && !saved.completed && saved.posMs > 30_000 &&
            (durationMs <= 0 || durationMs - saved.posMs > 60_000)
        ) saved.posMs else 0L
        // M918 (issue #112): ask (as before) / continue without asking / always from the start
        val resumeMode = ResumePref.get(this)
        val resumeMs = if (resumeMode == ResumePref.START) 0L else savedPosMs
        val autoResume = resumeMs > 0 && resumeMode == ResumePref.AUTO
        resumeAskFirst = resumeMs > 0 && !autoResume
        if (autoResume) resumeSeekOwed = true

        if (HtspHttpBridgePref.get(this)) LiveHttpBridge.warmUp()   // M754: bind the loopback server off the main thread
        PlayerLogCapture.start(this, this)   // M730: the verbose player log into diag/player.log (only with the setting on); M736: owned by this instance
        engine.create()   // M539: libVLC + MediaPlayer + listener (reusable when recovering from stalled audio)
        stall.start()

        // DVR: a direct dvrfile URL (with creds). Live: the server's profile (M383 — the per-channel
        // override was dropped, the profile can be switched right in the player).
        val streamUrl = directUrl ?: Tvh.liveUrl(
            server, channelUuid!!, channelTitle,
            server.profile.ifBlank { "pass" }
        )

        // The server is needed in DVR mode too (seekDvrTo / reopenDvrLive via the feeder).
        // The live zapping below depends on liveUuids (empty for DVR), not on liveServer.
        live.server = server
        tracks.currentProfile.value = server.profile.ifBlank { "pass" }
        // M476: the profile switcher applies to HTSP as well — the protocol has supported it since v16
        tracks.profileSwitch.value = directUrl == null && channelUuid != null
        // M383: preload the profile list (the touch button opens the menu directly,
        // without openProfileMenu) — fallback immediately, the server list async
        if (tracks.profileItems.value.isEmpty()) {
            tracks.profileItems.value =
                ChannelPrefs.profileOptions.map { it.first }.filter { it.isNotBlank() }
            lifecycleScope.launch {
                val list = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    sk.tvhclient.shared.Tvh.streamProfiles(server)
                }
                if (list.isNotEmpty()) tracks.profileItems.value = list
            }
        }
        setupLiveState(args, server, channelUuid, channelTitle, directUrl, streamUrl, progStart, progStop, progTitle)
        if (savedInstanceState != null && directUrl == null && channelUuid != null) reloadLostList(server)   // M919 (issue #100)
        val canZap = directUrl == null && live.uuids.size > 1
        watchProgrammeForSubtitles()   // M772

        setContent {
            val pThemeMode = PlayerThemePref.stateOf(this).value
            val pDark = when (pThemeMode) {
                PlayerThemePref.DARK -> true
                PlayerThemePref.LIGHT -> false
                // M717 (issue #22): "Like the app" — follows the app theme; the system decides only
                // when the app is on automatic too (Android 9 boxes have no system dark mode)
                else -> when (ThemePref.stateOf(this).value) {
                    ThemePref.DARK -> true
                    ThemePref.LIGHT -> false
                    else -> isSystemInDarkTheme()
                }
            }
            MaterialTheme(
                colorScheme = when {
                    UiModePref.get(this) == UiModePref.MODERN && pDark -> modernColorScheme()
                    UiModePref.get(this) == UiModePref.MODERN -> modernLightColorScheme()
                    pDark -> darkColorScheme()
                    else -> lightColorScheme()
                }
            ) {
            // M539-fix4: the whole of PlayerUi is keyed on the player generation — after replacing
            // the MediaPlayer (stalled audio) it is composed afresh with the new `player`. Without that
            // the LaunchedEffects (e.g. audio track auto-selection) ran against the old, already
            // released object -> IllegalStateException "can't get VLCObject instance".
            androidx.compose.runtime.key(videoSurfaceGen.value) {
            PlayerUi(
                title = live.titleState.value,
                player = engine.player,
                flags = PlaybackFlags(
                    seekable = directUrl != null,  // a DVR recording = seekable; live is not
                    inPip = inPipState.value,
                    pipSupported = pip.supported,
                    pipButton = pipButtonVisible(),
                    hasVideo = vlcEvents.hasVideo.value,
                    reconnecting = reconnect.reconnecting.value,
                    seeking = seekingState.value,
                    videoCover = videoCoverState.value,   // M756
                    playing = isPlayingState.value,
                    sleepDeadline = sleep.deadlineState.value,
                    timeshiftEngaged = timeshift.engaged.value,
                    // M806: the every-second buffer state is read only in the navigation mode (its seek
                    // bar follows the growing buffer); read always, it recomposed the whole player UI
                    // every second in every mode
                    tsMaxMs = if (TimeshiftTuningPref.navMode(this) && stream.htspLiveState.value)
                        maxOf(timeshift.bufferMs.value, timeshift.maxRewindMs()) else timeshift.maxRewindMs(),
                    timeshiftOffsetMs = timeshift.offsetMs.value,
                    returnLiveOnBack = returnLiveUuid != null,
                ),
                dvr = DvrSeekArgs(
                    knownDurationMs = dvr.durationState,  // M833: passed as a State; duration from the DVR entry; for a recording in progress it grows towards the live edge
                    resumeMs = resumeMs,
                    uuid = dvr.uuid,
                    onSkipBack = { timeshiftSkip(-30) },
                    onSkipFwd = { timeshiftSkip(+30) },
                    onDoubleTapSeek = { fwd -> doubleTapSeek(fwd) },
                    onScrubSeek = { secs -> scrubSeek(secs) },
                    seekHint = dvrSeek.hint.value,
                    scrubFrac = scrub.fraction.value,
                    recordingLive = dvr.recording,
                    recordingOffsetMs = dvrFileOffsetMs(),   // M833: the one helper instead of an inline copy
                    onPlayheadMs = { dvr.playheadMsState.value = it },
                    // M836: a finished recording played past its assumed total — the total follows it
                    onLengthOverrun = { ms ->
                        if (!dvr.recording && dvr.durationMs > 0 && ms > dvr.durationMs) {
                            dvr.durationMs = ms
                            dvr.durationState.value = ms
                            dvr.lengthOpen = true
                        }
                    },
                    seekSeedMs = dvr.seekSeedState.value,
                    onSeekSeedHandled = { dvr.seekSeedState.value = -1L },
                    onSeekToMs = { ms -> seekFromClock(ms) },
                    autoResume = autoResume,
                    onResumeDecided = { yes -> resumeDecided(yes) },
                    resumeSel = resumeSelState.value,
                    resumeAnswer = resumeAnswerState.value,
                    onAskResumeChange = {
                        resumePromptState.value = it
                        if (it) { resumeSelState.value = 1; resumeAnswerState.value = 0 }
                    },
                    onResumeAnswerHandled = { resumeAnswerState.value = 0 },
                ),
                programme = ProgrammeArgs(
                    startFrac = progStartFrac,
                    stopFrac = progStopFrac,
                    startSec = live.progStartState.value,
                    stopSec = live.progStopState.value,
                    title = live.progTitleState.value,
                    centerLogoUrl = live.channelsState.value.getOrNull(live.indexState.value)?.piconUrl,
                    nextTitle = live.nextTitleState.value,
                    nextStart = live.nextStartState.value,
                    nextStop = live.nextStopState.value,
                ),
                server = server,
                liveChannelUuid = if (directUrl == null) live.uuidState.value else null,
                preferredAudio = AudioPref.get(this),
                serverId = server.id,
                htspSpuItems = if (stream.htspStreamState.value) {
                    @Suppress("UNUSED_EXPRESSION") tracks.listVersion.value  // refresh when a track appears
                    tracks.htspSpuItems() + tracks.ttxSpuItems()   // M808: + teletext subtitle pages
                } else null,
                htspSpuCurrentId = tracks.selectedSubEs.value,
                onPickHtspSpu = if (stream.htspStreamState.value) pickHtspSpuCb else null,   // M544: no lambda in the composition
                onPickHttpSpu = { id -> tracks.httpSpuUserPick(id) },
                callbacks = PlayerCallbacks(
                    onAttach = { layout -> attachVideo(layout) },
                    onStart = {
                        // M658: the HTSP/HTTP/DVR branching of the first start — ChannelSwitcher.playInitial
                        val play: () -> Unit = { coverVideo(); resumeSeekGuard(); switcher.playInitial(server, channelUuid, directUrl, streamUrl) }   // M756: cover a recording's start
                        // M918 (issue #112): with the question "resume?" on the screen the recording
                        // waits for the answer - it used to play from the start behind the dialog
                        val doPlay: () -> Unit = { if (resumeAskFirst) resumeHold = play else play() }
                        // parental lock: on EVERY opening of the player with a locked channel
                        // ask for the PIN (regardless of the grace window). The grace ("do not ask for X min") applies only
                        // when switching inside an open player (list / background / digits).
                        // M605: the tile with the list first — the list opens right after start
                        if (listFirst) window.decorView.post { openChannelList() }
                        // M737 (audit K1): a recording, the archive, "from the start" and continue-watching
                        // carry no live channel uuid — the lock of the recording's channel applies to them
                        // as well (until now every recording of a locked channel played without the PIN)
                        if (ParentalLock.channelLockedProtected(this, server.id, channelUuid ?: dvrLockUuid()) ||
                            (channelUuid == null && dvrLockUnknown(server.id))   // M903 (issue #73)
                        ) {
                            // M263: cancel the old grace window so that in this session a locked channel
                            // really does require the PIN (even if the user switched away through the prompt and came back).
                            ParentalLock.clearGrace(this)
                            if (channelUuid != null && directUrl == null) requestFirstPin(channelUuid, doPlay)   // M914
                            else requestPin(onOk = doPlay, onCancel = { finish() }, channelIndex = live.index)
                        } else doPlay()
                    },
                    onOpenEpg = { openEpgInApp() },
                    onEnterPip = { enterPipAndMinimize() },
                    onOpenSleep = { openSleepMenu() },
                    onTrackMenuChange = { kind ->
                        // M349-fix: the composable also reports the KIND of menu — without that
                        // trackMenuKind stayed "audio" from last time and selecting subtitles with the D-pad
                        // switched the audio track by mistake
                        trackMenuOpen = kind != null
                        if (kind != null) { tracks.menuKind = kind; tracks.navIndex.value = 0 }
                        // M383: a safeguard — the profile menu opened by touch without a list
                        if (kind == "profile" && tracks.profileItems.value.isEmpty()) {
                            tracks.profileItems.value =
                                ChannelPrefs.profileOptions.map { it.first }.filter { it.isNotBlank() }
                        }
                    },
                    onOptionsSelect = { idx -> selectOption(idx) },
                    onOptionsChange = { optionsOpen = it },
                    onControlsVisibleChange = { shown ->
                        controlsShown = shown
                        if (!shown) CommBreaks.focused.value = false   // M941
                        // M789 (issue #43): once the panel of a recording is gone, the focus returns to
                        // play/pause. Left on "seek", the bar showed the seek cursor instead of the
                        // running position the next time PLAY/PAUSE brought the panel back.
                        if (!shown && seekablePlayback && !scrub.busy) {
                            val order = currentControlOrder(canZap = false)
                            controlNavState.value = order.indexOf("play").coerceAtLeast(0)
                        }
                    },
                    onOrientationLockChange = { locked ->
                        runCatching {
                            requestedOrientation =
                                if (locked) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED
                                else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                        }
                    },
                    onPrevChannel = if (canZap) prevChannelCb else null,   // M544
                    onNextChannel = if (canZap) nextChannelCb else null,   // M544
                    onTogglePlay = { togglePlayPause() },
                    onRequestExit = {
                        // M344: playing radio in modern mode does not end — it goes to the mini player,
                        // so the confirmation question makes no sense; TV live still has it
                        if (!radioHandoffIfPossible()) {
                            // M702 (issue #18): the question can be switched off in the settings
                            if (ConfirmPref.stopPlayback(this@PlayerActivity)) {
                                exitConfirmSelState.value = 0; exitConfirmState.value = true
                            } else closePlayer()
                        }
                    },
                    onClose = { closePlayer() },
                ),
                channelList = ChannelListArgs(
                    navIndex = navChannelIndexState.value,
                    groupLabel = activeGroupLabelState.value,
                    groupPicker = groupPickerState.value,
                    onOpenChange = {
                        channelListOpen = it
                        if (it) navChannelIndexState.value = live.index.coerceAtLeast(0)
                    },
                    onLoadEpg = { uuid, cb ->
                        val cached = epg.upcoming.value[uuid]
                        if (!cached.isNullOrEmpty()) {
                            cb(cached)
                        } else {
                            lifecycleScope.launch {
                                val list = runCatching {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        // MXM9: the HTTP client is closed (one was left open, with its
                                        // connection pool and threads, for every channel looked at)
                                        val api = Tvh.apiFor(server)
                                        try { Tvh.fetchEpgForChannel(server, api, uuid) } finally { api.close() }
                                    }
                                }.getOrDefault(emptyList())
                                epg.cacheChannelEpg(uuid, list)   // M274: memoize for further displays/reopens
                                cb(list)
                            }
                        }
                    },
                    channels = if (canZap) live.channelsState.value else emptyList(),
                    currentIndex = live.indexState.value,
                    onSelect = { idx -> switcher.selectChannelOrArchive(idx) },
                    onLongPress = { idx -> ctxMenu.open(idx) },
                    onRefreshEpg = {
                        lifecycleScope.launch { epg.refreshOverlayEpg() }
                    },
                    onRefreshEpgInitial = { epg.refreshOverlayEpgInitial() },
                    onPrefetchEpg = { epg.prefetchEpgIfStale() },
                    epgLoading = epg.loading.value,
                ),
                search = ChannelSearchArgs(
                    active = search.activeState.value,
                    query = search.queryState.value,
                    onQueryChange = { search.setQuery(it) },
                    fieldFocused = search.fieldFocusedState.value,
                    hits = if (search.isActive) search.results() else emptyList(),
                    navIndex = search.navIndexState.value,
                    focusSignal = search.focusSignalState.value,
                ),
                profile = ProfileArgs(
                    openSignal = tracks.openProfileSignal.value,
                    items = tracks.profileItems.value,
                    current = tracks.currentProfile.value,
                    switchAvailable = profileSwitchAvailable(),
                    onPick = { p -> trackMenu.applyProfileChange(p) },
                ),
                modern = ModernOverlayArgs(
                    moreIdList = modernOv.moreIds(),
                    visible = modernOv.visible.value,
                    row = modernOv.row.value,
                    card = modernOv.card.value,
                    strip = modernOv.strip.value,
                    poke = modernOv.poke.value,
                    exec = modernOv.exec.value,
                    execId = modernOv.execId.value,
                    recNames = recInProgressByChan.value.keys,
                    stripIds = modernOv.stripIds(),
                    navMode = TimeshiftTuningPref.navMode(this) && stream.htspLiveState.value,   // M806
                    seekCursorMs = modernOv.seekCursorMs.value,
                    seekRow = timeshiftSeekAvailable(),
                    moreVisible = modernOv.moreVisible.value,
                    moreIndex = modernOv.moreIdx.value,
                    onMorePick = { i -> modernOv.morePick(i) },
                    onMoreDismiss = { modernOv.moreDismiss() },
                    onDismiss = { modernOv.close() },
                ),
                signals = UiSignals(
                    controlsPoke = controlsPokeState.value,
                    infoPoke = infoPokeState.value,
                    openList = openChannelListState.value,
                    closeList = closeChannelListState.value,
                    openOptions = openOptionsState.value,
                    closeOptions = closeOptionsState.value,
                    optionsNavIndex = optionsNavState.value,
                    // M941: nothing in the bar is highlighted while the skip button is
                    controlNavIndex = if (CommBreaks.withBar && CommBreaks.focused.value) -1 else controlNavState.value,
                    trackNavIndex = tracks.navIndex.value,
                    trackListVersion = tracks.listVersion.value,
                    closeMenu = tracks.closeMenuSignal.value,
                    openAudio = tracks.openAudioSignal.value,
                    openSpu = tracks.openSpuSignal.value,
                    lockTick = lockTickState.value,
                    numberEntry = numEntry.entryState.value,
                    zapPoke = live.zapPokeState.value,
                ),
                pin = PinArgs(
                    prompt = pin.promptState.value,
                    len = pin.entryState.value.length,
                    error = pin.errorState.value,
                    onDigit = { d -> pin.digit(d) },
                    onBack = { pin.del() },
                    onOpenList = { pin.openList() },
                    gridRow = pin.gridRowState.value,
                    gridCol = pin.gridColState.value,
                ),
                dvrInfoEntry = dvrInfoState.value
            )
            }
            if (!inPipState.value) CommSkipOffer()   // M798 (issue #44)
            // The choice on an archived channel (live / from the start) — an overlay in the player's style
            // M553: teletext — above the player, outside PlayerUi
            if (ttx.openState.value) {
                TeletextOverlay(
                    session = teletext,
                    pageNumber = ttx.pageState.value,
                    subpage = ttx.subState.value,
                    entry = ttx.entryState.value,
                    transparent = ttx.transparentState.value,
                    reveal = ttx.revealState.value,
                    isHttp = !ttx.isHtspLiveServer(),
                    onClose = { closeTeletext() },
                    onStep = { d -> ttx.step(d) },
                    onToggleTransparent = { ttx.toggleTransparent() },
                    touchUi = !isTvDevice(),                 // M559: touch controls on the phone
                    onSubStep = { d -> ttx.subStep(d) },
                    onDigit = { d -> ttx.digit(d) }
                )
            }
            if (dvrRec.askState.value.isNotEmpty()) {
                // M606: DVR profile selection before recording
                DvrProfilePickDialog(
                    options = dvrRec.askState.value,
                    subtitle = dvrRec.askTarget?.let { it.first.name + " · " + it.second.title } ?: live.progTitleState.value,
                    lastUsed = Tvh.store.active()?.let { DvrAskPref.lastUsed(this@PlayerActivity, it.id) },
                    selected = dvrRec.askSelState.value,
                    onPick = { dvrRec.resolveAsk(it) },
                    onDismiss = { dvrRec.resolveAsk(null) }
                )
            }
            if (archiveChoiceIdxState.value >= 0) {
                val aCh = live.channelsState.value.getOrNull(archiveChoiceIdxState.value)
                if (aCh != null) {
                    val aSel = archiveChoiceSelState.value
                    Box(
                        Modifier.fillMaxSize().background(Color(0xCC0B1220)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            Modifier.fillMaxWidth(0.8f).widthIn(max = 460.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color(0xFF1B2433))
                                .padding(horizontal = 24.dp, vertical = 28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(aCh.name, color = Color.White,
                                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (aCh.nowTitle.isNotBlank()) {
                                Spacer(Modifier.height(8.dp))
                                Text(aCh.nowTitle, color = Color(0xFFB9C2D0),
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(androidx.compose.ui.res.stringResource(R.string.channel_archived),
                                    color = Color(0xFFB9C2D0), style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.width(6.dp))
                                androidx.compose.material3.Icon(
                                    Icons.Default.Voicemail, contentDescription = null,
                                    tint = Color(0xFFE53935),
                                    modifier = Modifier.size(18.dp).scale(scaleX = 1f, scaleY = -1f))
                            }
                            Spacer(Modifier.height(26.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                Box(
                                    Modifier.clip(RoundedCornerShape(12.dp))
                                        .background(if (aSel == 0) Color(0x553B82F6) else Color.Transparent)
                                        .border(1.dp, if (aSel == 0) Color(0xFF3B82F6) else Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                                        .clickable { switcher.resolveArchiveChoice(false) }
                                        .padding(horizontal = 20.dp, vertical = 12.dp)
                                ) {
                                    Text(androidx.compose.ui.res.stringResource(R.string.play_live),
                                        color = if (aSel == 0) Color.White else Color(0xFFB9C2D0),
                                        fontWeight = FontWeight.SemiBold)
                                }
                                Box(
                                    Modifier.clip(RoundedCornerShape(12.dp))
                                        .background(if (aSel == 1) Color(0x553B82F6) else Color.Transparent)
                                        .border(1.dp, if (aSel == 1) Color(0xFF3B82F6) else Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                                        .clickable { switcher.resolveArchiveChoice(true) }
                                        .padding(horizontal = 20.dp, vertical = 12.dp)
                                ) {
                                    Text(androidx.compose.ui.res.stringResource(R.string.play_from_start),
                                        color = if (aSel == 1) Color.White else Color(0xFFB9C2D0),
                                        fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }
            // Channel context menu (long-press) — an overlay in the player's style
            if (ctxMenu.idxState.value >= 0) {
                val cIdx = ctxMenu.idxState.value
                val cCh = live.channelsState.value.getOrNull(cIdx)
                val cKeys = ctxMenu.keys(cIdx)
                if (cCh != null && cKeys.isNotEmpty()) {
                    val cSel = ctxMenu.selState.value.coerceIn(0, cKeys.size - 1)
                    val cLocked = remember(lockTickState.value, cCh.uuid) {
                        ParentalLock.isChannelLocked(this@PlayerActivity, live.server?.id, cCh.uuid)
                    }
                    val ctxModern = isModernUi()
                    val ctxAccent = playerAccent()
                    Box(
                        Modifier.fillMaxSize().background(Color(0xCC0B1220))
                            .clickable { ctxMenu.close() },   // a tap outside closes it + blocks the background
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            Modifier
                                .then(
                                    if (ctxModern) Modifier.widthIn(min = 300.dp, max = 360.dp)
                                    else Modifier.fillMaxWidth(0.7f).widthIn(max = 440.dp)
                                )
                                .clip(RoundedCornerShape(if (ctxModern) 18.dp else 20.dp))
                                .background(if (ctxModern) Color(0xFF0F1E3D) else Color(0xFF1B2433))
                                .then(
                                    if (ctxModern) Modifier.border(
                                        1.dp, Color(0xFF27407A), RoundedCornerShape(18.dp)
                                    ) else Modifier
                                )
                                .padding(horizontal = 20.dp, vertical = 22.dp)
                        ) {
                            Text(cCh.name, color = Color.White,
                                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (cCh.nowTitle.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(cCh.nowTitle, color = Color(0xFFB9C2D0),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.height(18.dp))
                            cKeys.forEachIndexed { i, key ->
                                val label = when (key) {
                                    "info" -> androidx.compose.ui.res.stringResource(R.string.menu_program)
                                    "fromstart" -> androidx.compose.ui.res.stringResource(R.string.play_from_start)
                                    "lock" -> if (cLocked) androidx.compose.ui.res.stringResource(R.string.plock_unlock)
                                              else androidx.compose.ui.res.stringResource(R.string.plock_lock)
                                    "fav" -> {
                                        val sid = (live.server ?: Tvh.store.active())?.id
                                        val isFav = sid != null && Favorites.isFav(this@PlayerActivity, sid, cCh.uuid)
                                        if (isFav) androidx.compose.ui.res.stringResource(R.string.fav_remove)
                                        else androidx.compose.ui.res.stringResource(R.string.fav_add)
                                    }
                                    "rec" -> androidx.compose.ui.res.stringResource(R.string.dvr_rec_button)   // M607
                                    "hide" -> androidx.compose.ui.res.stringResource(R.string.ch_hide)
                                    "unhide" -> androidx.compose.ui.res.stringResource(R.string.ch_unhide_player)  // M541-fix
                                    "reorder" -> androidx.compose.ui.res.stringResource(R.string.fav_reorder)  // M541
                                    else -> key
                                }
                                val rowSel = i == cSel
                                val selBg = if (ctxModern) ctxAccent.copy(alpha = 0.28f) else Color(0x553B82F6)
                                val selBorder = if (ctxModern) ctxAccent else Color(0xFF3B82F6)
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (rowSel) selBg else Color.Transparent)
                                        .border(1.dp, if (rowSel) selBorder else Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                                        .clickable { ctxMenu.selState.value = i; ctxMenu.activate(key) }
                                        .padding(horizontal = 16.dp, vertical = 13.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (ctxModern) {
                                        androidx.compose.material3.Icon(
                                            when (key) {
                                                "info" -> androidx.compose.material.icons.Icons.Default.GridView
                                                "fromstart" -> androidx.compose.material.icons.Icons.Default.PlayArrow
                                                "fav" -> androidx.compose.material.icons.Icons.Default.Star
                                                "rec" -> androidx.compose.material.icons.Icons.Default.FiberManualRecord   // M607
                                                "hide" -> androidx.compose.material.icons.Icons.Default.VisibilityOff
                                                "unhide" -> androidx.compose.material.icons.Icons.Default.Visibility   // M541
                                                "reorder" -> androidx.compose.material.icons.Icons.Default.SwapVert    // M541
                                                else -> androidx.compose.material.icons.Icons.Default.Lock
                                            },
                                            contentDescription = null,
                                            tint = if (rowSel) ctxAccent else Color(0xFFB9C2D0),
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(12.dp))
                                    }
                                    Text(label,
                                        color = if (rowSel) Color.White else Color(0xFFB9C2D0),
                                        fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }
            // M280: Confirmation of ending live playback (BACK) — styled like the exit dialog in the menu.
            // D-pad/OK/BACK navigation is handled by dispatchKeyEvent (section 0e); here only the visuals + touch.
            if (exitConfirmState.value) {
                val eSel = exitConfirmSelState.value
                Box(
                    Modifier.fillMaxSize().background(Color(0xCC0B1220))
                        .clickable { exitConfirmState.value = false },
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        Modifier.fillMaxWidth(0.7f).widthIn(max = 440.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color(0xFF1B2433))
                            .padding(horizontal = 28.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            androidx.compose.ui.res.stringResource(R.string.player_exit_title),
                            color = Color.White,
                            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            androidx.compose.ui.res.stringResource(R.string.player_exit_msg),
                            color = Color(0xFFB9C2D0),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Spacer(Modifier.height(24.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Box(
                                Modifier.clip(RoundedCornerShape(12.dp))
                                    .background(if (eSel == 0) Color(0x553B82F6) else Color.Transparent)
                                    .border(1.dp, if (eSel == 0) Color(0xFF3B82F6) else Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                                    .clickable { exitConfirmState.value = false }
                                    .padding(horizontal = 22.dp, vertical = 12.dp)
                            ) {
                                Text(androidx.compose.ui.res.stringResource(R.string.exit_no),
                                    color = if (eSel == 0) Color.White else Color(0xFFB9C2D0),
                                    fontWeight = FontWeight.SemiBold)
                            }
                            Box(
                                Modifier.clip(RoundedCornerShape(12.dp))
                                    .background(if (eSel == 1) Color(0x55FF6B6B) else Color.Transparent)
                                    .border(1.dp, if (eSel == 1) Color(0xFFFF6B6B) else Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                                    .clickable { exitConfirmState.value = false; closePlayer() }   // M739 (audit B7)
                                    .padding(horizontal = 22.dp, vertical = 12.dp)
                            ) {
                                Text(androidx.compose.ui.res.stringResource(R.string.exit_yes), color = Color(0xFFFF6B6B),
                                    fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
            // M430 / M628: the compact zapping bar — number · channel / programme · time / progress
            if (zapBar.visible.value && !info.visible.value) {
                ZapBarOverlay(zapBar)
                // M863: BACK first closes the zap bar (after a digit zap or CH+/CH-), not the exit dialog;
                // registered while the bar is shown, so it takes precedence over the player's handlers
                androidx.activity.compose.BackHandler { zapBar.hide() }
            }
            // Programme info (details) — an overlay in the player's style (M630: ChannelInfoOverlay)
            if (info.visible.value) {
                ChannelInfoOverlay(
                    channel = info.channel.value,
                    title = info.title.value,
                    time = info.time.value,
                    desc = info.desc.value,
                    recordLabel = if (dvrRecordVisible()) androidx.compose.ui.res.stringResource(
                        if (dvrExistingState.value != null) R.string.dvr_rec_cancel_button else R.string.dvr_rec_button
                    ) else null,
                    recordActive = dvrExistingState.value != null,
                    recordSelected = info.recSel.value,
                    onClose = { info.close() },
                    onRecord = { toggleRecordCurrent() }
                )
            }
            }
        }
    }

    // ---- Picture-in-Picture (M653: PipController.kt) ----
    private val pip: PipController by lazy {
        PipController(this,
            isPlaying = { isPlayingState.value },
            playerReady = { engine.ready },
            isTv = { isTvDevice() },
            togglePlayPause = { togglePlayPause() },
            close = { closeFromPip() })
    }

    /** Starts PiP (the window floats above the home screen / another app). M349-fix4: no
     *  moveTaskToBack — moving the task to the background right after entering PiP
     *  destroyed the fresh PiP window on many devices (the player "just closed").
     *  Entering PiP folds the activity into the floating window by itself, nothing else is needed —
     *  the auto-PiP path does exactly the same and works. */
    private fun enterPipAndMinimize() {
        // M431-fix: BACK via the Compose BackHandler calls this function directly (outside
        // closePlayer/autoPipIfPossible), so the radio gate has to be here as well —
        // otherwise the radio ends up in a PiP window. Handoff to the background / close.
        if (live.playKind == "radio") {
            if (!radioHandoffIfPossible()) finish()
            return
        }
        // M922: the question "resume?" is still open and nothing plays yet - BACK closes the player.
        // It used to shrink into a picture-in-picture window that showed only the question.
        if (resumeAskFirst) { finish(); return }
        pip.enterIfPossible()
    }

    /**
     * Auto-PiP when navigating inside the app (EPG / back home).
     * It enters PiP only on phones (pipSupported), if it is playing and not already in PiP.
     * Returns true if it went into PiP (the caller can skip finish() accordingly).
     */
    private fun autoPipIfPossible(): Boolean {
        // M431: radio does not belong in PiP (audio with no picture in the window). Instead of PiP, a handoff
        // to RadioPlayerService (modern mode); in classic it returns false and the caller
        // carries on without PiP (close/EPG) — classic's original behaviour with no window.
        if (live.playKind == "radio") return radioHandoffIfPossible()
        return pip.autoEnterIfPossible()
    }

    // update the play/pause icon in PiP to match the real playback state

    private fun closeFromPip() {
        LastPlayback.clear(this)
        finish()
    }

    /** An in-progress recording has reached the end of the written data (EOF on a growing HTTP file).
     *  After a moment (to let another block be appended) reopen the stream and return to the position from
     *  the player clock (offset + the programme's played time) - that way it continues into the newer data.
     *  Backoff against a loop when nothing new is being appended (ReconnectController); reset on a Playing event. */
    private fun reopenDvrLive() {
        if (!seekablePlayback || !dvr.recording) return
        if (dvrReleased) return   // MXC4: stopped on purpose (not seen), Play reopens it
        val url = stream.currentStreamUrl ?: return
        if (!engine.ready) return
        if (stopOnConnLimit()) return   // M694
        val offsetMs = dvrFileOffsetMs()   // M833
        // position in the file = offset + the programme's played time, a few seconds back as a margin
        val startSec = ((offsetMs + dvr.playheadMsState.value) / 1000 - 3).coerceAtLeast(0)
        val fileDurMs = if (dvr.durationMs > 0) offsetMs + dvr.durationMs else 0L   // M706: TS starts by position
        reconnect.reopenDvrLive { opener.reopenDvrAt(url, startSec, fileDurMs) }   // M670
    }

    /**
     * M694: the server refused the stream because of the account's connection limit (HTSP: connlimit
     * on login or subscribe; HTTP: a late 405, see HttpTsFeeder.isConnLimitResponse). Further attempts
     * would only be refused again, so instead of the "Reconnecting" spinner and the generic error the
     * player stops retrying and says why. A new attempt comes from the user (channel switch, reopening).
     * M714: the same for a channel the server could not start (no free tuner / the tuner was taken
     * over by a recording — HtspTsFeeder.noTuner; HTTP: no response at all — HttpTsFeeder.noStart).
     * Returns true when it handled the situation.
     */
    private fun stopOnConnLimit(): Boolean {
        // M701: a recording through DvrProxy — the proxy saw the late 405 (keyed by its time)
        val proxyHit = DvrProxy.lastConnLimitAt.takeIf {
            DvrProxy.isProxyUrl(stream.currentStreamUrl) && it > 0 &&
                android.os.SystemClock.elapsedRealtime() - it < 15_000
        }
        val htspF = stream.htspFeeder
        val httpF = stream.httpFeeder
        val (feeder: Any, msg: Int) = when {
            htspF != null && htspF.connLimited -> htspF to R.string.err_conn_limit
            httpF != null && httpF.connLimited -> httpF to R.string.err_conn_limit
            proxyHit != null -> proxyHit to R.string.err_conn_limit
            htspF != null && htspF.noTuner -> htspF to R.string.err_no_tuner   // M714
            httpF != null && httpF.noStart -> httpF to R.string.err_no_start   // M714
            else -> return false
        }
        reconnect.cancel()
        reconnect.clearPending()
        // libVLC can report both an error and the end of the stream — one message per refused stream
        if (connLimitShownFor != feeder) {   // feeders: identity; M701 proxy: the refusal time
            connLimitShownFor = feeder
            if (msg != R.string.err_conn_limit) CrashLogger.report(this, "PlayerActivity.noStart", getString(msg))
            Toast.makeText(this, getString(msg), Toast.LENGTH_LONG).show()
            if (msg == R.string.err_conn_limit) {
                // MXC3: into the ConnSlot log (HTTP mode wrote nothing) and the player closes instead of
                // staying open black — the same for HTSP and HTTP (both end here); a new attempt is the user's
                val srv = live.server
                val path = when {
                    feeder === htspF -> "HTSP"
                    feeder === httpF -> "HTTP"
                    else -> "HTTP through the recording proxy"
                }
                val sinceSec = (android.os.SystemClock.elapsedRealtime() - openedAtMs) / 1000
                ConnSlotGuard.log(this, "playback refused with connlimit ($path) $sinceSec s after the player opened — server ${srv?.name ?: "?"} [${srv?.id ?: "?"}]" +
                    (if (srv != null) ", " + sk.tvhclient.shared.htsp.HtspSessions.slotSummary(srv.id) else "") + " -> player closed")
                if (!isFinishing) finish()
            }
        }
        return true
    }

    /** MXC3: when this player instance was created (the time of a refusal in the ConnSlot line). */
    private val openedAtMs = android.os.SystemClock.elapsedRealtime()

    /**
     * M714: a live channel played straight by libVLC. When Tvheadend cannot start it (no free
     * tuner), it sends no HTTP response and keeps the connection open (keep-alive); libVLC then
     * waits without any event — a black screen for good. If neither Buffering nor Playing comes
     * within 12 s, a reconnect is started: its first attempt goes through the feeder, which sees
     * why (HttpTsFeeder.noStart / the connection limit) and the player reports it. On a slow but
     * working start it only means one restart.
     */
    @Volatile private var liveStartGen = 0
    private val liveStartHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private fun armLiveStartWatchdog() {
        if (seekablePlayback) return
        val gen = ++liveStartGen
        val url = stream.currentStreamUrl
        liveStartHandler.postDelayed({
            if (gen != liveStartGen || isFinishing) return@postDelayed
            if (seekablePlayback || stream.htspStream || stream.httpFeeder != null) return@postDelayed
            if (stream.currentStreamUrl != url || reconnect.reconnecting.value) return@postDelayed
            if (!engine.ready || engine.tornDown) return@postDelayed
            CrashLogger.report(this, "PlayerActivity.liveStart", "no answer from the server in 12 s -> reconnect via feeder")
            scheduleReconnect()
        }, 12_000L)
    }
    private var connLimitShownFor: Any? = null
    /** M902 (issue #61): a reconnect was cut off because the player was hidden (see releaseHiddenStream). */
    @Volatile private var reconnectCutByHide = false

    /** Schedules a reconnect of the live stream after a dropout (increasing delay — ReconnectController). */
    private fun scheduleReconnect() {
        if (pausedForCar) return   // Android Automotive OS: covered while driving, Play continues after parking
        if (reconnectCutByHide) return   // M902 (issue #61): hidden; the channel starts again on return
        if (httpInputDropped) return   // issue #32: the paused HTTP input was dropped on purpose, Play starts afresh
        if (seekablePlayback) return  // a DVR recording is not reconnected (in-progress is handled by reopenDvrLive)
        if (stopOnConnLimit()) return   // M694
        reconnect.scheduleReconnect { attempt ->
            // M694: also checked here — the controller's 12 s watchdog retries without passing through this function
            if (!stopOnConnLimit()) opener.reconnectAttempt(attempt, seekablePlayback)   // M670
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipState.value = isInPictureInPictureMode
        // M383-fix: deferred EPG opening — only once the PiP transition is done
        if (isInPictureInPictureMode && pendingEpgAfterPip) {
            pendingEpgAfterPip = false
            launchEpgActivity()
        }
        pip.onModeChanged(isInPictureInPictureMode)   // M578 session + action receiver (M653)
        if (!isInPictureInPictureMode) {
            // The PiP window closed by the user while the app was in the background: the activity is already STOPped
            // (state CREATED, onStop has already run and left the video playing). Stop playback for good here,
            // otherwise the audio would keep playing. If the user expanded the PiP to full screen the state is
            // STARTED/RESUMED and we do not stop the player.
            if (lifecycle.currentState < androidx.lifecycle.Lifecycle.State.STARTED &&
                engine.ready
            ) {
                runCatching { if (corePlaying()) corePause() }
                runCatching { engine.player.detachViews() }
                // MXC4: the paused stream must not keep the account's slot on the server; reopening the
                // app and Play start it again. MXC1: the user closed the window = left playback — the
                // stream goes now and a limited account's connection right after its unsubscribe
                releaseHiddenStream(0L, "PiP window closed")
                // M908 (issue #67): the activity stays (stopped), and its wake / Wi-Fi locks stayed held
                // with nothing playing; BackgroundResume.onStart takes them again on a return
                streamLocks.release()
                val sid = (live.server ?: sk.tvhclient.shared.Tvh.store.active())?.id
                if (sid != null) sk.tvhclient.shared.htsp.HtspSessions.releaseAfterPlayer(sid, "PiP window closed")
            }
        }
    }

    // M672: going to the background / returning (M540 standby, M263 PIN, M623 radio in the background) in BackgroundResume.kt
    private val bg: BackgroundResume by lazy {
        BackgroundResume(this, engine, live, object : BackgroundResume.Hooks {
            override fun seekable(): Boolean = seekablePlayback
            override fun isTvDevice(): Boolean = this@PlayerActivity.isTvDevice()
            override fun pinPromptShown(): Boolean = pin.promptState.value
            override fun inPip(): Boolean = inPipState.value
            override fun videoLayout(): VLCVideoLayout? = this@PlayerActivity.videoLayout
            override fun saveDvrProgress() { this@PlayerActivity.saveDvrProgress() }
            override fun teardownPlayerAsync() { this@PlayerActivity.teardownPlayerAsync() }
            override fun radioBackground(): Boolean = this@PlayerActivity.radioBackground()
            override fun radioHandoffIfPossible(): Boolean = this@PlayerActivity.radioHandoffIfPossible()
            override fun recreatePlayer() { engine.recreate() }
            override fun replayCurrentLive() { opener.replayCurrentLive() }
            override fun requestPin(onOk: () -> Unit, onCancel: () -> Unit, channelIndex: Int) {
                requestReturnPin(onOk, onCancel)   // M904 (issue #63)
            }
            override fun pausedForCar(): Boolean = this@PlayerActivity.pausedForCar
            override fun playing(): Boolean = corePlaying()   // M867
            override fun pauseEngine() { corePause() }
            override fun releaseLocks() { streamLocks.release() }   // M902 (issue #67)
            override fun acquireLocks() { streamLocks.acquire() }
            override fun startAfreshOnPlay() { httpInputDropped = true }   // M914
            override fun takeDeferredOpen(): (() -> Unit)? { val o = deferredOpen; deferredOpen = null; return o }   // M916
            override fun takeReconnectCut(): Boolean {              // M902 (issue #61)
                val v = reconnectCutByHide
                reconnectCutByHide = false
                return v
            }
            override fun pauseForBackground() {   // M739
                afr.cancelPendingResume()
                if (isPlayingState.value) togglePlayPause()
                else runCatching { if (corePlaying()) corePause() }
                pausedForBackground = true
                // M790: the server subscription must not outlive the app in the background (standby)
                if (!seekablePlayback && !httpInputDropped) armHttpPauseDrop(background = true)
                streamLocks.release()   // M739 (audit B1): no wake/Wi-Fi lock for a paused player in the background
            }
            override fun resumeFromBackground() {   // M739
                streamLocks.acquire()
                val wasOurs = pausedForBackground
                pausedForBackground = false
                if (!engine.ready || engine.tornDown) return
                if (wasOurs && !isPlayingState.value) togglePlayPause()
                else runCatching { corePlay() }
            }
        })
    }

    /** M739: the player was paused by going to the background (not by the user). */
    private var pausedForBackground = false

    override fun onStart() {
        super.onStart()
        shownNow = true   // M916
        bg.onStart()
    }

    /** Android Automotive OS (DeviceKind.kt), checked once: every car-only path below depends on it. */
    private val onCar by lazy { isAutomotive(this) }

    // Audio focus: another app's audio stops when ours starts; a call/another app pauses us (PlayerAudioFocus.kt).
    // Android Automotive OS only for now: the car arbitrates its media sources by focus. Phone/TV unchanged.
    private val audioFocus: PlayerAudioFocus by lazy {
        PlayerAudioFocus(this,
            isPlaying = { engine.ready && !engine.tornDown && isPlayingState.value },
            // muted like the car pause: a call or another app must not get the ~2 s libVLC tail
            pause = { if (isPlayingState.value) { muteForCarPause(); togglePlayPause() } },
            resume = { if (!isPlayingState.value && !engine.tornDown) togglePlayPause() },
            // not while the player is covered (driving) or a PIN prompt is up (it stays paused then, see onResume)
            canResume = { lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && !pin.promptState.value },
            deferResume = { pausedForCar = true }
        )
    }

    /** Android Automotive OS: playback was paused because the system covered the player (driving started). */
    private var pausedForCar = false
    /** libVLC volume before a car or audio focus pause muted it (-1 = not muted). */
    private var carMutedVolume = -1

    /** libVLC can still play out up to ~2 s of buffered audio after a pause: mute until playback resumes. */
    private fun muteForCarPause() {
        if (exoActive) { exoEngine?.volume = 0f; if (carMutedVolume < 0) carMutedVolume = 100; return }   // M867
        if (carMutedVolume < 0) runCatching { carMutedVolume = engine.player.volume; engine.player.setVolume(0) }
    }

    /**
     * M904 (issue #64): headphones unplugged or Bluetooth gone - Android moves the sound to the
     * loudspeaker and expects a pause. Not on TV: there the same signal also comes when the HDMI
     * output is set up again (a refresh rate change, the TV switched off), which must not pause.
     */
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
            if (i?.action != android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            if (!engine.ready || engine.tornDown || !isPlayingState.value) return
            noisyMuted = true
            muteForCarPause()   // libVLC plays out up to ~2 s after the pause - not through the loudspeaker
            togglePlayPause()
        }
    }
    private var noisyRegistered = false
    /** Muted by [noisyReceiver]: the next start of playback (Play, another channel) gives the volume back. */
    private var noisyMuted = false

    private fun registerNoisy() {
        if (isTvBox || noisyRegistered) return
        noisyRegistered = runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this, noisyReceiver,
                android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.isSuccess
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        noisyRegistered = false
        runCatching { unregisterReceiver(noisyReceiver) }
    }

    private fun restoreCarVolume() {
        noisyMuted = false
        if (carMutedVolume < 0) return
        exoEngine?.volume = 1f   // M867
        if (engine.ready && !engine.tornDown) runCatching { engine.player.setVolume(carMutedVolume) }
        carMutedVolume = -1
    }

    // Android Automotive OS (guideline DD-2): when driving starts the system covers the player
    // with its own activity, which only pauses ours (onStop may not follow). Video and audio must
    // stop right away. Back in front (onResume, parked) playback stays paused with the controls shown:
    // it continues only on an explicit tap on Play (or a PIN entry), not on its own, which would also
    // take the audio back from whatever the driver listened to on the way.
    // The pause is the pause button's (togglePlayPause): it also pauses the HTSP feed / timeshift,
    // so the subscription does not run into the full TS queue during a long drive. libVLC can still play
    // out up to ~2 s of buffered audio after the pause, so the player is also muted until it resumes.
    override fun onPause() {
        super.onPause()
        if (onCar && engine.ready && !engine.tornDown && isPlayingState.value) {
            muteForCarPause()
            togglePlayPause()
            pausedForCar = true
        }
    }

    override fun onResume() {
        super.onResume()
        restoreCarVolume()
        bg.onResumeAfterLeaving()   // MXC2
        if (!pausedForCar) return
        pausedForCar = false
        if (!engine.ready || engine.tornDown || isPlayingState.value || pin.promptState.value) return
        // back from a drive to a locked live channel = PIN again, as BackgroundResume.onStart does when
        // returning from the background on a phone (M263); the car pause left wasPlaying false there, so it
        // is handled here. Not tied to onStop: the driving block may only pause the player.
        val curUuid = live.currentUuid()
        if (!seekablePlayback && ParentalLock.channelLockedProtected(
                this, live.server?.id ?: sk.tvhclient.shared.Tvh.store.active()?.id, curUuid)
        ) {
            ParentalLock.clearGrace(this)
            requestReturnPin(onOk = { togglePlayPause() }, onCancel = { finish() })   // M904
        } else {
            pokeControls()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Auto-PiP on phones when leaving the app.
        // M429: the original assumption "TV boxes do not have FEATURE_PICTURE_IN_PICTURE" DOES NOT HOLD
        // (Homatics, Shield, Raspberry Pi do have it) — auto-PiP on HOME kicked in there
        // as well and the thumbnail stayed hanging over the launcher/YouTube (reported on Reddit).
        // On TV we therefore do not enter PiP when leaving the app; PiP on TV stays only
        // inside the app (BACK -> a thumbnail over the TV guide).
        // M431: HOME during radio — no PiP window; in modern mode a handoff to the background
        if (live.playKind == "radio") { radioHandoffIfPossible(); return }
        if (resumeAskFirst) { finish(); return }   // M922: nothing plays yet, no window for the question alone
        // MXC2: TV (no PiP on leaving) — the picture and the sound stop now, not at the late onStop;
        // muted, so libVLC's buffered audio after the pause is not heard either (onResume restores
        // the volume). The stream itself is let go later (pauseForBackground / ConnSlotGuard).
        if (isTvDevice()) {
            if (!inPipState.value && !isInPictureInPictureMode && bg.onUserLeaving()) muteForCarPause()
            return
        }
        if (!isTvDevice() && AutoPipPref.get(this) && pip.supported && isPlayingState.value &&
            !isInPictureInPictureMode) {
            pip.enterIfPossible()
        }
    }

    override fun onStop() {
        // M688: closing the player — detach the video surface now, before super.onStop() hides the
        // window and the system destroys the surface (VlcEngine.detachSurface)
        if (isFinishing) engine.detachSurface()
        shownNow = false   // M916
        if (bg.onStopBeforeSuper()) { super.onStop(); return }
        super.onStop()
        bg.onStopAfterSuper()
        if (isFinishing) releaseSlotOnExit("player closed")   // MXC1: after the feeders were stopped (teardownPlayerAsync)
    }

    /** M916 (issue #99): between onStart and onStop. */
    private var shownNow = false
    /** M916 (issue #99): an open that came while nobody could see the player; done on the return. */
    private var deferredOpen: (() -> Unit)? = null

    /**
     * M916 (issue #99): a channel or recording whose opening waited for the network (the HTSP check,
     * the login check, the container check) used to start after the player had been left - sound from
     * a locked phone or a TV on its home screen, with a tuner in use. Nothing opens while the player
     * is not seen; [open] runs when it is back. Picture-in-picture and the radio that plays on with
     * the screen off are seen. True = kept for later.
     */
    private fun deferOpenWhileHidden(open: () -> Unit): Boolean {
        if (shownNow || isFinishing || engine.tornDown) return false
        if (inPipState.value || isInPictureInPictureMode) return false
        if (live.playKind == "radio" && radioBackground()) return false
        deferredOpen = open
        ConnSlotGuard.log(this, "player not seen: the stream is opened on the return")
        return true
    }

    /** MXC1: [releaseSlotOnExit] has run for this instance (onStop and onDestroy both lead to it). */
    private var exitSlotReleased = false

    /**
     * MXC1: the user left playback (exit dialog, STOP, BACK, the PiP window closed, a refusal). A
     * limited account's HTSP connection of the player's server is closed as soon as this player's
     * unsubscribe has been sent — not 15 s later (HtspSessions.releaseAfterPlayer). Not when a newer
     * player instance took over (a zap into a new activity): its stream uses the same connection.
     */
    private fun releaseSlotOnExit(why: String) {
        if (exitSlotReleased) return
        val newer = liveInstance?.get()
        if (newer != null && newer !== this) return
        exitSlotReleased = true
        val id = (live.server ?: sk.tvhclient.shared.Tvh.store.active())?.id ?: return
        sk.tvhclient.shared.htsp.HtspSessions.releaseAfterPlayer(id, why)
    }

    // ------------------------------------------------------------------
    // M539: creating the player + recovery after a stalled audio output
    // ------------------------------------------------------------------

    // M650: libVLC events in VlcEvents.kt (the same instance for every (re)created player)
    private val vlcEvents: VlcEvents by lazy {
        VlcEvents(
            player = { if (!engine.quiet) engine.player else null },   // M759 (audit S1)
            seekable = { seekablePlayback },
            dvrRecording = { dvr.recording },
            htspStream = { stream.htspStream },
            dvrProgStopSec = { dvr.progStopSec },
            actions = object : VlcEvents.Actions {
                override fun scheduleReconnect() { this@PlayerActivity.scheduleReconnect() }
                override fun cancelReconnect() { reconnect.cancel() }
                override fun resetDvrReopen() { reconnect.resetDvrReopen() }
                override fun hideReconnecting() { reconnect.reconnecting.value = false }
                override fun reopenDvrLive() { this@PlayerActivity.reopenDvrLive() }
                override fun recoverAfterSeek(): Boolean = dvrSeek.recoverAfterSeek()
                override fun setPlaying(playing: Boolean) {
                    isPlayingState.value = playing
                    if (playing && noisyMuted) restoreCarVolume()   // M904: another channel picked after the headphones were gone
                    if (onCar) { if (playing) audioFocus.onPlaying() else audioFocus.onPaused() }
                }
                override fun refreshPipIfActive() { pip.refreshIfActive() }
                override fun onPlayingForSeek() { dvrSeek.onPlaying() }
                override fun onPlayingForStall() { stall.onPlaying() }
                // M833: the three restores are coalesced into one run per burst of events (syncTracks)
                override fun applyPendingSpuRestore() { tracks.requestSync(TrackState.SYNC_SPU_RESTORE, this@PlayerActivity::syncTracks) }
                override fun restoreSessionAudio() { tracks.requestSync(TrackState.SYNC_AUDIO, this@PlayerActivity::syncTracks) }   // M784
                override fun applyDesiredSpu() { tracks.requestSync(TrackState.SYNC_DESIRED_SPU, this@PlayerActivity::syncTracks) }   // M772: + closed captions
                override fun maybeApplyAfr() { afr.apply(); probeVideoCodec(); AudioRouteDiag.log(this@PlayerActivity, "vlc") }   // M722: the codec too; M877
                override fun keepScreenOn(on: Boolean) { this@PlayerActivity.keepScreenOn(on) }
                override fun hideSeekSpinner() { this@PlayerActivity.hideSeekSpinner() }
                override fun onVoutOpened() { this@PlayerActivity.onVoutOpened() }   // M756-fix
                override fun scheduleTrackRefresh() { tracks.scheduleRefresh() }
                override fun maybeReparseForTracks() { this@PlayerActivity.maybeReparseForTracks() }
                override fun bumpTrackList() { tracks.bumpListVersion() }
                override fun saveDvrProgress() { this@PlayerActivity.saveDvrProgress() }
                override fun onReachedEnd() {
                    if (dvrReleased) return   // MXC4: our own stop is not the end
                    // M915 (issue #84): cut off in the middle - not watched, Play opens it again at the playhead
                    if (dvr.endIsReal()) dvr.reachedEnd = true else dvrReleased = true
                }
                override fun showPlaybackError() {
                    if (dvrReleased) return   // MXC4: stopped on purpose
                    if (stopOnConnLimit()) return   // M694
                    Toast.makeText(this@PlayerActivity, getString(R.string.playback_error, "VLC"), Toast.LENGTH_LONG).show()
                    // M939: a recording that failed is not playing (no window made of it on Back, no screen
                    // kept on); Play opens it again where it was
                    if (seekablePlayback) {
                        isPlayingState.value = false
                        keepScreenOn(false)
                        dvrReleased = true
                    }
                }
                override fun onStreamActivity() { liveStartGen++ }   // M714: disarms the start watchdog
                override fun onNoPictureFromHardware() { this@PlayerActivity.onNoPictureFromHardware() }   // M730 (issue #37)
            })
    }

    /** M833: the collected restores of one burst of libVLC events, in the order the events ran them. */
    private fun syncTracks(mask: Int) {
        if (isDestroyed || engine.quiet) return
        if (mask and TrackState.SYNC_DESIRED_SPU != 0) { tracks.applyDesiredSpu(); trackMenu.applyAutoHtsp() }
        if (mask and TrackState.SYNC_SPU_RESTORE != 0) applyPendingSpuRestore()
        if (mask and TrackState.SYNC_AUDIO != 0) tracks.restoreSessionAudio()
    }

    // M539 / M649: the stalled audio output watchdog in StallWatchdog.kt
    private val stall: StallWatchdog by lazy {
        StallWatchdog(this,
            player = { if (!engine.tornDown && engine.ready) engine.player else null },
            busy = { engine.ready && !engine.tornDown && VlcEngine.isStopping(engine.player) },   // M759 (audit S1)
            recreateAllowed = { !seekablePlayback && !reconnect.reconnecting.value },
            onRecreate = { engine.recreate(); opener.replayCurrentLive() })
    }

    /** Before every new media: if the output is stalled, replace the player (without waiting). */
    private fun ensureHealthyPlayer() {
        if (!engine.ready) return
        if (!stall.outputStalled()) return
        CrashLogger.report(this, "PlayerActivity.stall", "media change on stalled output -> new player")
        engine.recreate()
    }

    /** M539-fix4: the first playback start (onStart from VideoSurface) has happened. */
    internal var initialStartDone = false

    /** M535: stop/release libVLC on a worker thread (VlcEngine.teardownAsync); the feeders and the watchdog first. */
    private fun teardownPlayerAsync() {
        // M737 (audit K7): a reconnect posted up to 8 s earlier, the 12 s watchdog or a pending zap
        // must not open a stream on the player that is being stopped (it used to start a new feeder
        // that nobody stopped, and the release then met a playing player)
        reconnect.destroy()
        zap.cancel()
        // M867: ExoPlayer lets go of the bridge before the feeder closes it (no dropout handling)
        // (the shared state only when it is still this instance's — a newer player may own it already)
        exoEngine?.let { e ->
            e.release()
            if (ExoLive.engine === e) { ExoLive.engine = null; exoVisible.value = false; exoDetachMenu() }
        }
        exoEngine = null
        stream.exoLive = false
        engine.teardownAsync {
            stall.destroy()   // M539
            stream.htspFeeder?.stop(); stream.htspFeeder = null
            stream.httpFeeder?.stop(); stream.httpFeeder = null
        }
    }

    // --- Filling in the tracks after start (audio languages / DVB subtitles) ---
    // On first attaching to the stream libVLC has not yet finished parsing the additional ES; the audio languages
    // M637: refreshing the track list after start and the one-off re-parse in TrackState
    private fun maybeReparseForTracks() {
        tracks.maybeReparse(htspStream = { stream.htspStream }, seekable = { seekablePlayback }, reconnect = { scheduleReconnect() })
    }

    // ---- M626: AFR (M346) and the stream locks (M452) split out into AfrController / StreamLocks ----
    // M708: the video aspect for the subtitle overlay, cached and refreshed off the main thread
    // at most every 2 s (getCurrentVideoTrack on the main thread could wait for libVLC -> ANR)
    private var cachedVideoAspect = 16f / 9f
    private var videoAspectAskedAt = 0L
    private fun videoAspect(): Float {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - videoAspectAskedAt > 2000L && engine.ready && !engine.tornDown) {
            videoAspectAskedAt = now
            VlcEngine.videoInfoAsync(engine.player) { vi ->
                if (vi != null && vi.width > 0 && vi.height > 0) {
                    val sn = if (vi.sarNum > 0) vi.sarNum else 1
                    val sd = if (vi.sarDen > 0) vi.sarDen else 1
                    cachedVideoAspect = (vi.width.toFloat() * sn) / (vi.height.toFloat() * sd)
                }
            }
        }
        return cachedVideoAspect
    }

    private val afr: AfrController by lazy {
        AfrController(this, isTvBox,
            player = { if (!engine.quiet) engine.player else null },   // M759 (audit S1)
            videoLayout = { videoLayout },
            audioOnly = { live.playKind == "radio" })   // M785
    }
    private val streamLocks: StreamLocks by lazy { StreamLocks(this, "HeadentClient:stream") }

    /**
     * M798 (issue #44): the commercial breaks of the recording (Comskip on the server, HTSP only).
     * Marked on the seek bar; inside a break the player offers to skip it for ten seconds, or — with
     * "skip automatically" — jumps to its end once (going back into it by hand is left alone).
     */
    private fun startCommBreaks(server: sk.tvhclient.shared.model.TvhServer) {
        CommBreaks.claim(this)   // M829: reset + this instance owns them
        val mode = CommSkipPref.get(this)
        val id = dvr.commandId
        if (mode == CommSkipPref.OFF || dvr.uuid == null || id == null ||
            server.connectionMode != "htsp") return
        CommBreaks.onSkip = { endMs -> if (engine.ready && seekablePlayback) dvrSeek.seekAbsolute(endMs) }
        lifecycleScope.launch {
            var breaks = emptyList<LongRange>()
            suspend fun load() {
                val off = if (dvr.recording) dvrFileOffsetMs() else 0L
                breaks = CommBreaks.fromCutpoints(DvrController.cutpoints(server, id), dvr.durationMs, off)
                CommBreaks.ranges.value = breaks
            }
            load()
            // M918 (issue #113): a recording still in progress - Comskip can mark it while it is
            // being made, so the breaks are asked for again every 15 s (also when there were none
            // at first). It stops a while after the programme's end; the last answer stays.
            if (dvr.recording) launch {
                val startedAt = android.os.SystemClock.elapsedRealtime()
                while (true) {
                    kotlinx.coroutines.delay(15_000L)
                    load()
                    val over = if (dvr.progStopSec > 0) System.currentTimeMillis() / 1000 > dvr.progStopSec + 600
                        else android.os.SystemClock.elapsedRealtime() - startedAt > 6 * 3_600_000L
                    if (over) break
                }
            } else if (breaks.isEmpty()) return@launch
            val skipped = HashSet<Long>()
            var offered = -1L
            var offeredAt = 0L
            while (true) {
                kotlinx.coroutines.delay(500)
                if (!engine.ready || engine.tornDown || !seekablePlayback) continue
                val pos = dvr.playheadMsState.value
                // M918: in a recording in progress only a break whose end is already recorded (the
                // same margin before the live edge as a seek by hand)
                val edge = if (dvr.recording) dvr.durationMs - 45_000L else Long.MAX_VALUE
                val br = CommBreaks.breakAt(breaks, pos, edge)
                // M941 (issue #124): the button that comes with the control bar
                CommBreaks.near.value = CommBreaks.breakNear(breaks, pos, edge)
                CommBreaks.inside.value = br != null
                if (CommBreaks.near.value == null) CommBreaks.focused.value = false
                if (br == null) { CommBreaks.offerEnd.value = null; offered = -1L; continue }
                if (mode == CommSkipPref.AUTO) {
                    if (skipped.add(br.first)) {
                        dvrSeek.seekAbsolute(br.last)
                        Toast.makeText(this@PlayerActivity, getString(R.string.comm_skipped), Toast.LENGTH_SHORT).show()
                    }
                    continue
                }
                val now = System.currentTimeMillis()
                if (offered != br.first) { offered = br.first; offeredAt = now; CommBreaks.offerEnd.value = br.last }
                else if (now - offeredAt > 10_000L) CommBreaks.offerEnd.value = null
            }
        }
    }

    override fun onDestroy() {
        // MXC1: finished while already stopped (e.g. closed after its PiP window was dismissed) —
        // onStop did not run again; the feeders stop in teardownPlayerAsync below
        if (isFinishing) releaseSlotOnExit("player closed")
        unregisterNoisy()   // M904
        CommBreaks.release(this)   // M798; M829: a newer player instance keeps its breaks
        liveStartHandler.removeCallbacksAndMessages(null)   // M829: the 12 s start watchdog must not hold the finished activity
        PlayerLogCapture.stop(this)   // M730 / M736: a newer player instance keeps its capture
        pip.destroy() // M578 session + receiver (M653)
        if (onCar) audioFocus.release()
        teletext.stopHttp()   // M552
        streamLocks.release()  // M452
        epg.flushEpgPersist()     // M456
        afr.clear()
        zap.cancel()   // M407
        saveDvrProgress()
        super.onDestroy()
        // release the reference only if it still points to this instance (not to a newer one)
        if (liveInstance?.get() === this) liveInstance = null
        vlcEvents.destroy()   // M650
        reconnect.destroy()
        sleep.cancel()
        subOverlay?.stopTicker()   // stop the subtitle ticker before releasing the mediaPlayer
        exoSubOverlay?.stopTicker()
        timeshift.destroy()
        tracks.cancelRefresh()
        tracks.destroy()
        // M535: stop/release libVLC on a worker thread (normally this has already run in onStop
        // when isFinishing; this is a safeguard for a destroy without a preceding stop,
        // e.g. being killed by the system under memory pressure).
        teardownPlayerAsync()
        engine.allowRelease()   // the worker thread may call release()
    }

    companion object {
        /** Issue #32: how long an HTTP live stream stays paused before its input is dropped (tuner released). */
        private const val HTTP_PAUSE_DROP_MS = 5_000L
        /** M790: a timeshift subscription paused by going to the background is kept this long. */
        private const val HTSP_BG_TIMESHIFT_DROP_MS = 60_000L

        /** M539-fix2: the video surface generation (the AndroidView key) — incrementing it = a new SurfaceView. */
        val videoSurfaceGen = androidx.compose.runtime.mutableStateOf(0)
        /** M867: ExoPlayer has the stream — its surface is composed above libVLC's (idle) one. */
        val exoVisible = androidx.compose.runtime.mutableStateOf(false)
        // M539: the stalled output watchdog (one-second samples)
        const val EXTRA_UUID = "channel_uuid"
        const val EXTRA_TITLE = "channel_title"
        const val EXTRA_RETURN_UUID = "return_live_uuid"
        const val EXTRA_RETURN_TITLE = "return_live_title"
        const val EXTRA_URL = "stream_url"
        const val EXTRA_KIND = "play_kind"
        /** M605: open the player with the channel list and WITHOUT a stream — a channel starts only once it is picked. */
        const val EXTRA_LIST_FIRST = "list_first"
        private const val STATE_LIVE_UUID = "live_uuid"     // M917 (issue #100)
        private const val STATE_LIVE_TITLE = "live_title"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val EXTRA_PROG_START = "prog_start"
        const val EXTRA_PROG_STOP = "prog_stop"
        const val EXTRA_PROG_TITLE = "prog_title"
        const val EXTRA_DVR_UUID = "dvr_uuid"
        const val EXTRA_DVR_CHANNEL_NAME = "dvr_channel_name"
        const val EXTRA_DVR_START_SEC = "dvr_start_sec"
        const val EXTRA_DVR_STOP_SEC = "dvr_stop_sec"
        const val EXTRA_DVR_DESCRIPTION = "dvr_description"
        const val EXTRA_DVR_SUBTITLE = "dvr_subtitle"
        const val EXTRA_DVR_FILE_SIZE = "dvr_file_size"

        /** Recording details for the info window - one place for every DVR playback path. */
        fun putDvrInfo(intent: android.content.Intent, e: DvrEntry) {
            intent.putExtra(EXTRA_DVR_CHANNEL_NAME, e.channelName)
            intent.putExtra(EXTRA_DVR_CHANNEL_UUID, e.channelUuid)   // M737: the parental lock of the recording's channel
            intent.putExtra(EXTRA_DVR_START_SEC, e.start)
            intent.putExtra(EXTRA_DVR_STOP_SEC, e.stop)
            intent.putExtra(EXTRA_DVR_DESCRIPTION, e.dispDescription)
            intent.putExtra(EXTRA_DVR_SUBTITLE, e.dispSubtitle)
            intent.putExtra(EXTRA_DVR_FILE_SIZE, e.fileSize)
            intent.putExtra(EXTRA_DVR_CMD_ID, e.commandId)   // M796
        }
        /** M796: the id DVR commands take for this recording (HTSP: the numeric id, HTTP: the uuid). */
        const val EXTRA_DVR_CMD_ID = "dvr_cmd_id"
        const val EXTRA_PROG_START_FRAC = "prog_start_frac"
        const val EXTRA_PROG_STOP_FRAC = "prog_stop_frac"
        const val EXTRA_DVR_RECORDING = "dvr_recording"
        const val EXTRA_DVR_PROG_START_SEC = "dvr_prog_start_sec"
        const val EXTRA_DVR_PROG_STOP_SEC = "dvr_prog_stop_sec"
        const val EXTRA_DVR_REAL_START_SEC = "dvr_real_start_sec"
        /** M737: the channel a recording / catch-up belongs to — its parental lock applies to the recording too. */
        const val EXTRA_DVR_CHANNEL_UUID = "dvr_channel_uuid"

        // A reference to the currently living player instance. When a new channel is opened we close the previous one
        // (including one hanging in PiP), otherwise the old PiP would stay hanging with the old channel.
        private var liveInstance: java.lang.ref.WeakReference<PlayerActivity>? = null
        /** M394-fix: close a running TV player (including PiP) before starting the radio —
         *  the stream holds the single slot and an account with a limit of 1 connection would refuse the radio. */
        fun closeActive(): Boolean {
            val a = liveInstance?.get() ?: return false
            if (a.isFinishing || a.isDestroyed) return false
            a.runOnUiThread { runCatching { a.finish() } }
            return true
        }

        /** MXC1: a player instance is open (not finishing) — e.g. the full player that stops the radio as it starts. */
        fun isOpen(): Boolean {
            val a = liveInstance?.get() ?: return false
            return !a.isFinishing && !a.isDestroyed
        }

        /** MXC3: see the instance's onAppHidden; false when there is no player. Main thread. */
        fun onAppHidden(screenOff: Boolean): Boolean {
            val a = liveInstance?.get() ?: return false
            return runCatching { a.onAppHidden(screenOff) }.getOrDefault(false)
        }

        /** M429: close the player if it is hanging in a PiP thumbnail — including a pinned window.
         *  Called by MainActivity.onStop on TV: when the user leaves the app (another app,
         *  HOME), the thumbnail has no business sitting over someone else's content. */
        fun closeIfInPip(): Boolean {
            val a = liveInstance?.get() ?: return false
            if (a.isFinishing || a.isDestroyed) return false
            if (!a.inPipState.value) return false
            a.runOnUiThread { runCatching { a.finishAndRemoveTask() } }
            return true
        }
    }
}

/**
 * M537: should BACK during plain live playback show the exit confirmation?
 * Devices without PiP (phones without PiP, Strong): always. TV/leanback with PiP
 * (Homatics, Shield, RPi): yes, unless the auto-PiP handler takes precedence
 * (auto-PiP on -> BACK = thumbnail). A phone with PiP: no.
 * A separate composable so PlayerUi does not grow (the 64 KB method limit).
 */
@Composable
internal fun exitConfirmOnBack(pipSupported: Boolean, autoPipEnabled: Boolean): Boolean {
    if (!pipSupported) return true
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val isTvUi = remember { isTvUiMode(ctx) }   // M679
    return isTvUi && !autoPipEnabled
}


/**
 * M539-fix2: the player's video surface. `PlayerActivity.videoSurfaceGen` changes the key —
 * after replacing the MediaPlayer (stalled audio after standby) the new player gets
 * a completely new SurfaceView. Sharing the old surface with the new player
 * ended in a frozen picture: the old vout still held it as the producer and the new
 * MediaCodec could not attach to it. onStart (the first playback start) runs only
 * on the first surface.
 */
@Composable
private fun VideoSurface(
    modifier: Modifier,
    onAttach: (VLCVideoLayout) -> Unit,
    onStart: () -> Unit
) {
    // M539-fix4: the first-start flag lives in the activity (a remember would be cleared on
    // recomposition through key(videoSurfaceGen) and onStart would run again)
    val act = androidx.compose.ui.platform.LocalContext.current as? PlayerActivity
    val gen = PlayerActivity.videoSurfaceGen.value
    androidx.compose.runtime.key(gen) {
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                val layout = VLCVideoLayout(ctx)
                layout.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                onAttach(layout)
                kickFrameOnVideoResize(layout)   // M767-fix
                // M264: run the gate (the parental lock on opening) only after the surface is attached,
                // on a clean looper tick. Writing pinPromptState directly in the Compose layout phase
                // was sometimes lost on a cold start (the first opening) -> the PIN was never asked for.
                if (act == null || !act.initialStartDone) {
                    act?.initialStartDone = true
                    layout.post { onStart() }
                }
                layout
            }
        )
    }
}

/**
 * M867: the video surface of the ExoPlayer engine ([ExoEngine.createView]) — composed above
 * libVLC's layout only while ExoPlayer has the stream.
 */
@Composable
private fun ExoVideoSurface(modifier: Modifier) {
    val engine = ExoLive.engine ?: return
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val v = engine.createView(ctx)
            (v as? ViewGroup)?.let {
                kickFrameOnVideoResize(it)   // M767-fix applies to any SurfaceView
                (ctx as? PlayerActivity)?.onExoViewCreated(it)   // M869: the subtitle overlay above the surface
            }
            v
        },
        onRelease = { v ->
            (v.context as? PlayerActivity)?.onExoViewReleased(v)
            engine.viewReleased(v)
        }
    )
}

/**
 * M767-fix: with the direct video output (M766) a resized video surface kept its old size on the
 * screen until the window drew its next frame: Android applies the SurfaceView's new geometry
 * together with the next frame of the window, and after the move from the preview rectangle of the
 * channel list to full screen nothing in the window changes any more — the picture stayed
 * preview-sized in the corner until an overlay was opened (measured over ADB on 11 Nov 2026: the
 * views were full-screen, the surface's crop still 555x312, the window's frame counter stood still;
 * opening the panel fixed it at once). With the OpenGL output libVLC redrew the surface itself.
 * M767's first attempt (a holder around the layout) answered a cause that was not the real one and
 * is gone. Whenever one of libVLC's surfaces gets new bounds, the window is now made to draw a real
 * frame — a few times, since libVLC resizes its surfaces one step later than the layout. A frame
 * with no change in it would be skipped by the renderer, so one pixel in the corner, next to
 * invisible (alpha 1 or 2 of 255), switches between two values.
 */
private fun kickFrameOnVideoResize(layout: ViewGroup) {
    val pixel = android.view.View(layout.context)
    pixel.layoutParams = FrameLayout.LayoutParams(1, 1)
    pixel.setBackgroundColor(0x01000000)
    layout.addView(pixel)
    var flip = false
    val kick = Runnable {
        flip = !flip
        pixel.setBackgroundColor(if (flip) 0x02000000 else 0x01000000)
        pixel.invalidate()
    }
    val listener = android.view.View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, oldR, ob ->
        if (l != ol || t != ot || r != oldR || b != ob) {
            for (delay in longArrayOf(0L, 120L, 400L, 1000L)) pixel.postDelayed(kick, delay)
        }
    }
    fun walk(v: android.view.View) {
        if (v is android.view.SurfaceView) v.addOnLayoutChangeListener(listener)
        else if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
    }
    walk(layout)
    layout.addOnLayoutChangeListener(listener)
}

/** A single track (audio or subtitles) from libVLC. */
internal data class TrackItem(val id: Int, val name: String)

/** ISO-639-2 (3-letter, both B and T variants) -> ISO-639-1 for the common languages. */
private val ISO639_2to1 = mapOf(
    "slo" to "sk", "slk" to "sk", "cze" to "cs", "ces" to "cs",
    "eng" to "en", "ger" to "de", "deu" to "de", "hun" to "hu",
    "pol" to "pl", "rus" to "ru", "fre" to "fr", "fra" to "fr",
    "spa" to "es", "ita" to "it", "dut" to "nl", "nld" to "nl",
    "por" to "pt", "rum" to "ro", "ron" to "ro", "ukr" to "uk",
    "gre" to "el", "ell" to "el", "hrv" to "hr", "srp" to "sr",
    "tur" to "tr", "ara" to "ar", "jpn" to "ja", "kor" to "ko",
    "zho" to "zh", "chi" to "zh", "mkd" to "mk", "mac" to "mk",
    "slv" to "sl", "bul" to "bg", "scc" to "sr", "scr" to "hr"
)

/** M772: ISO 639 code (2 or 3 letters) -> ISO 639-1 ("slo" -> "sk", "sk" -> "sk"); null = unknown. */
internal fun iso639to1(code: String?): String? {
    val c = code?.lowercase()?.trim() ?: return null
    if (c.isEmpty() || c == "und" || c == "unknown" || c == "qaa") return null
    return ISO639_2to1[c] ?: if (c.length == 2) c else null
}

/** ISO-639 language code (e.g. "slo","eng") -> a readable name in the device's language.
 *  Returns null if the code is empty / unknown ("und"), so that the fallback is used. */
internal fun langDisplay(code: String?): String? {
    val c = code?.lowercase()?.trim() ?: return null
    if (c.isEmpty() || c == "und" || c == "unknown" || c == "qaa") return null
    val iso2 = ISO639_2to1[c] ?: if (c.length == 2) c else null
    return try {
        if (iso2 != null) {
            val n = java.util.Locale(iso2).displayLanguage
            if (n.isNotBlank() && !n.equals(iso2, ignoreCase = true))
                n.replaceFirstChar { it.uppercase() }
            else c.uppercase()
        } else c.uppercase()
    } catch (_: Throwable) { c.uppercase() }
}

/** ISO-639 code -> the ENGLISH language name. libVLC names DVB subtitles in English
 *  ("DVB subtitles - [Czech]") and does not tag them with a code, so we match the selection from the metadata
 *  to the real libVLC track through this English name. null if it cannot be determined. */
/** Map of ES id -> language from the current media's metadata (both audio and subtitles have a language). */
internal fun MediaPlayer.trackLanguages(): Map<Int, String?> {
    val out = HashMap<Int, String?>()
    val m = media ?: return out
    try {
        val count = m.trackCount
        for (i in 0 until count) {
            val t = m.getTrack(i) ?: continue
            out[t.id] = t.language
        }
    } catch (_: Throwable) {
    } finally {
        runCatching { m.release() }
    }
    return out
}

/**
 * M527: the track's name when libVLC neither named it nor gave a language.
 * Take the text from the translations — these functions are not @Composable, so
 * stringResource does not work here and we read it through the stored application context.
 */
private fun trackFallbackName(resId: Int, id: Int): String =
    runCatching {
        sk.tvhclient.shared.storage.AppContextHolder.context.getString(resId) + " " + id
    }.getOrDefault("#$id")

internal fun MediaPlayer.audioTrackItems(): List<TrackItem> {
    val descs = audioTracks ?: return emptyList()
    val langs = trackLanguages()
    // id < 0 is libVLC's built-in "Disable" item — skip it (audio is not switched off)
    return descs.filter { it.id >= 0 }.map { d ->
        val disp = langDisplay(langs[d.id])
        val base = d.name
        val name = when {
            disp != null -> disp
            !base.isNullOrBlank() -> base
            // M527: the track name from the translations — hardcoded text was shown
        // in Slovak even in a non-Slovak interface
        else -> trackFallbackName(R.string.track_audio, d.id)
        }
        TrackItem(d.id, name)
    }
}

/**
 * M755: closed captions (CEA-608/708, ATSC — issue from an HDHomeRun user) as libVLC finds them inside
 * the video stream ("Closed captions 1", ...). Over HTSP the subtitle menu lists the server's DVB
 * subtitle streams only, so these are appended to it with ids above [CC_ID_BASE]. Read only while the
 * menu is open (a libVLC call, like the HTTP subtitle list).
 */
internal const val CC_ID_BASE = 1_000_000

internal fun MediaPlayer.ccTrackItems(): List<TrackItem> {
    val descs = runCatching { spuTracks }.getOrNull() ?: return emptyList()
    return descs.filter { it.id >= 0 && it.name?.contains("caption", ignoreCase = true) == true }
        .map { TrackItem(CC_ID_BASE + it.id, it.name ?: "CC") }
}

internal fun MediaPlayer.spuTrackItems(): List<TrackItem> {
    val descs = spuTracks ?: return emptyList()
    val langs = trackLanguages()
    // id < 0 is libVLC's built-in "Disable" item — skip it; switching subtitles off
    // is handled by TrackMenu with its own "Off" row (allowOff), otherwise there would be two
    return descs.filter { it.id >= 0 }.map { d ->
        val disp = langDisplay(langs[d.id])
        val base = d.name
        val name = when {
            disp != null -> disp
            !base.isNullOrBlank() -> base
            else -> trackFallbackName(R.string.track_subtitles, d.id)   // M527
        }
        TrackItem(d.id, name)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlayerUi(
    title: String,
    player: MediaPlayer,
    flags: PlaybackFlags,
    dvr: DvrSeekArgs,
    programme: ProgrammeArgs = ProgrammeArgs(),
    server: sk.tvhclient.shared.model.TvhServer? = null,
    liveChannelUuid: String? = null,
    preferredAudio: List<String> = emptyList(),
    serverId: String? = null,
    htspSpuItems: List<TrackItem>? = null,   // != null => HTSP: the complete subtitle list from the metadata
    htspSpuCurrentId: Int = -1,
    onPickHtspSpu: ((Int) -> Unit)? = null,
    onPickHttpSpu: ((Int) -> Unit)? = null,
    callbacks: PlayerCallbacks,
    modern: ModernOverlayArgs = ModernOverlayArgs(),
    channelList: ChannelListArgs = ChannelListArgs(),
    signals: UiSignals = UiSignals(),
    search: ChannelSearchArgs = ChannelSearchArgs(),
    // M383: the stream profile switcher
    profile: ProfileArgs = ProfileArgs(),
    pin: PinArgs = PinArgs(),
    dvrInfoEntry: DvrEntry? = null
) {
    var controlsVisible by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    // Modern mode (phone): the sliding "More" panel (audio/subtitles/timer/lock/info)
    var showMoreSheet by remember { mutableStateOf(false) }
    // M473: recording the currently running programme from the "More" panel.
    // The composable is outside the activity class, so we reach it through the context.
    val dvrActivity = LocalContext.current as? PlayerActivity
    // M490: the state is held by the Activity (dvrCanRecordState / dvrEventIdState /
    // dvrExistingState) so the classic bar and the TV overlay can see it too.
    // When the panel opens we refresh it once more — the programme may have changed over.
    LaunchedEffect(showMoreSheet) {
        if (showMoreSheet) dvrActivity?.refreshDvrState()
    }
    // sleep timer countdown (updates while the timer is active)
    var sleepNow by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(flags.sleepDeadline) {
        while (flags.sleepDeadline > 0) {
            sleepNow = System.currentTimeMillis()
            kotlinx.coroutines.delay(20_000)
        }
    }
    val sleepLeftMin = if (flags.sleepDeadline > 0)
        (((flags.sleepDeadline - sleepNow) + 59_999) / 60_000).coerceAtLeast(0) else 0L
    var showChannelList by remember { mutableStateOf(false) }
    // visual slide-out of the list from the top: 0 = closed, 1 = open (follows the finger while dragging)
    var listFrac by remember { mutableStateOf(0f) }
    val listScope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(showChannelList) {
        androidx.compose.animation.core.animate(
            initialValue = listFrac,
            targetValue = if (showChannelList) 1f else 0f,
            animationSpec = androidx.compose.animation.core.tween(220)
        ) { v, _ -> listFrac = v }
    }
    // MX Player gestures (phone only): overlays for volume / brightness / seek; -1 = hidden
    var volPctState by remember { mutableStateOf(-1) }
    var brightPctState by remember { mutableStateOf(-1) }
    var scrubSecState by remember { mutableStateOf(Int.MIN_VALUE) }   // MIN_VALUE = hidden
    val ctxTvGest = androidx.compose.ui.platform.LocalContext.current
    val isTvGest = remember { isTvUiMode(ctxTvGest) }   // M679
    LaunchedEffect(volPctState) { if (volPctState >= 0) { kotlinx.coroutines.delay(700); volPctState = -1 } }
    LaunchedEffect(brightPctState) { if (brightPctState >= 0) { kotlinx.coroutines.delay(700); brightPctState = -1 } }
    LaunchedEffect(scrubSecState) { if (scrubSecState != Int.MIN_VALUE) { kotlinx.coroutines.delay(700); scrubSecState = Int.MIN_VALUE } }
    // M833: was a remembered copy of flags.playing set by an effect (one frame late, no other writer)
    val isPlaying = flags.playing
    // Live window: the measured position of the preview box in the EPG browser (for moving the video surface)
    var previewRect by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val density = LocalDensity.current
    var orientationLocked by remember { mutableStateOf(false) }
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // menu: null = none, "audio" = audio tracks, "spu" = subtitles
    var menu by remember { mutableStateOf<String?>(null) }
    var showOptions by remember { mutableStateOf(false) }
    // The pinned control panel (ControlsPinPref.kt, touch only): while pinned the panel stays on
    // screen: shown whenever no menu / list / sheet covers it, no auto-hide, a tap does not hide it.
    // controlsVisible stays the "toggled" state (BackHandlers and D-pad keep using it).
    var pinned by remember { mutableStateOf(!isTvGest && ControlsPinPref.get(ctxTvGest)) }
    val barVisible = controlsVisible || (pinned && !flags.inPip &&
        !(showChannelList || listFrac > 0.001f || showMoreSheet || menu != null || showOptions || showInfo))

    // M941: the "Skip commercials" button comes and goes with the bar, not over a menu or a window
    val skipWithBar = barVisible && !flags.inPip && !showChannelList && listFrac <= 0.001f && !showMoreSheet &&
        menu == null && !showOptions && !showInfo
    LaunchedEffect(skipWithBar) { CommBreaks.barShown.value = skipWithBar }

    // the D-pad / remote sent a signal -> show the controls (panel navigation is handled by the Activity)
    LaunchedEffect(signals.controlsPoke) {
        if (signals.controlsPoke > 0) controlsVisible = true
    }
    // INFO signal -> toggle the programme details window
    LaunchedEffect(signals.infoPoke) {
        if (signals.infoPoke > 0) showInfo = !showInfo
    }
    // in PiP mode hide all the controls (the window is small)
    LaunchedEffect(flags.inPip) {
        if (flags.inPip) {
            controlsVisible = false; showInfo = false; showMoreSheet = false
            showChannelList = false; menu = null; showOptions = false
        }
    }
    // tell the Activity whether the controls are shown (then D-pad navigation is handled by the Activity)
    LaunchedEffect(controlsVisible) { callbacks.onControlsVisibleChange(controlsVisible) }
    // tell the Activity the overlay state (because of D-pad routing)
    LaunchedEffect(menu) { callbacks.onTrackMenuChange(menu) }
    LaunchedEffect(showChannelList) { channelList.onOpenChange(showChannelList) }
    LaunchedEffect(showOptions) { callbacks.onOptionsChange(showOptions) }
    // the Activity asks to open/close the channel list (holding OK)
    LaunchedEffect(signals.openList) {
        if (signals.openList > 0) { showChannelList = true; controlsVisible = false }
    }
    LaunchedEffect(signals.closeList) {
        if (signals.closeList > 0) showChannelList = false
    }
    // Options (Audio/Subtitles/SW) via D-pad DOWN / MENU
    LaunchedEffect(signals.openOptions) {
        if (signals.openOptions > 0) { showOptions = true; controlsVisible = false }
    }
    LaunchedEffect(signals.closeOptions) {
        if (signals.closeOptions > 0) showOptions = false
    }
    LaunchedEffect(signals.openAudio) { if (signals.openAudio > 0) { menu = "audio"; controlsVisible = false } }
    LaunchedEffect(signals.openSpu) { if (signals.openSpu > 0) { menu = "spu"; controlsVisible = false } }
    LaunchedEffect(profile.openSignal) { if (profile.openSignal > 0) { menu = "profile"; controlsVisible = false } }
    LaunchedEffect(signals.closeMenu) { if (signals.closeMenu > 0) menu = null }
    // seek state (DVR only). A TS file carries no duration, so we use:
    //  - the duration from the DVR entry (knownDurationMs), fallback player.length
    //  - position (a fraction 0..1) for both display and seeking (more reliable on TS than setTime)
    var posFraction by remember { mutableStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableStateOf(0f) }
    // Current playback time in ms (player.time) - a smooth position source for the left-hand side.
    var posTimeMs by remember { mutableStateOf(0L) }
    // player.time/position are unreliable for a growing TS (sometimes they run, sometimes they stall, sometimes
    // subtracting the offset zeroes the left-hand side). We therefore compute the left-hand side as played time:
    // from the start of the programme (0) we add the real elapsed time while it plays - the same
    // wall-clock principle that makes the right-hand side (lengthMs) work reliably.
    var lastPlayTickMs by remember { mutableStateOf(0L) }
    // A one-off jump to the programme's start within the file (a recording in progress with pre-programme
    // content), so that "from the start" plays from the programme's start and the player clock matches from 0.
    var initialSeekDone by remember { mutableStateOf(false) }
    // M495: a DVR seek rebuilds the media with :start-time, so from that moment player.position
    // shows the position in the NEW media (it starts at the jump point), not
    // in the whole file. Converting the file position into programme time is from then on
    // invalid — the clock has to run off the wall clock from the seed.
    var rebuiltBySeek by remember { mutableStateOf(false) }

    // Length of the bar = the programme's elapsed time (knownDurationMs, grows smoothly at 1s/s).
    // We do not use player.length for the scale - VLC reports it for a growing TS in coarse
    // jumps, which threw the left-hand side of the timer off. Fall back to the VLC length only when
    // we have no EPG time.
    // M833: the length (it grows every second for a recording in progress) and the position are no
    // longer read in the PlayerUi body — that recomposed the whole player every second of recording
    // playback, controls shown or not. The ticker and the control bar read them through this State.
    val knownDurationState = dvr.knownDurationMs
    val lengthMsLive = remember(knownDurationState, player, dvrActivity) {
        object : androidx.compose.runtime.State<Long> {
            override val value: Long
                get() {
                    val known = knownDurationState.value
                    return if (known > 0) known
                        else if (ExoLive.active) ExoLive.engine?.durationMs() ?: 0L   // M876
                        else if (dvrActivity?.engineQuiet() == true) 0L else player.length.coerceAtLeast(0L)   // M737
                }
        }
    }
    val offsetMsLive = androidx.compose.runtime.rememberUpdatedState(dvr.recordingOffsetMs)
    // M495-fix: the same applies to the seed from a seek. The ticker runs in LaunchedEffect(Unit),
    // so it remembers the parameter's value at the FIRST composition and never sees a new one —
    // the seed therefore never arrived, the clock never switched to the target and the resync knocked it almost
    // to zero (hence the "0:59" right after a jump to minute 40).
    val seekSeedLive = androidx.compose.runtime.rememberUpdatedState(dvr.seekSeedMs)
    val onSeekSeedHandledLive = androidx.compose.runtime.rememberUpdatedState(dvr.onSeekSeedHandled)
    // For a recording in progress do not allow seeking right up to the live edge (the end of the available data).
    // The written data lags the EPG time (the right-hand side) by roughly 20-30 s, so the margin
    // computed from the EPG time has to be larger, otherwise the playhead jumps into a zone not yet written,
    // hits EOF and the TS freezes. A larger margin = the playhead stays within reliably recorded
    // data. A greedy overrun at the end is further sorted out by the automatic stream reopen.
    val liveMarginMs = 45_000L
    // Length for the seekbar = the reachable range (without the 45 s margin for a recording in progress).
    // That way the playhead reaches the end of the bar with no visible gap/"barrier" - the margin is hidden.
    val recordingLiveBar = dvr.recordingLive
    val barLengthMsOf: () -> Long = remember(lengthMsLive, recordingLiveBar) {
        {
            val lengthMs = lengthMsLive.value
            if (recordingLiveBar) (lengthMs - liveMarginMs).coerceAtLeast(1L) else lengthMs
        }
    }

    // Position restore (DVR only): ask, and after confirmation seek once the
    // media is loaded
    var askResume by remember { mutableStateOf(dvr.resumeMs > 0 && !dvr.autoResume) }   // M918 (issue #112)
    var pendingResumeMs by remember { mutableStateOf(if (dvr.autoResume) dvr.resumeMs else 0L) }
    // A bridge to the dialog's D-pad handling in the Activity: report visibility and react to the answer
    LaunchedEffect(askResume) { dvr.onAskResumeChange(askResume) }
    LaunchedEffect(dvr.resumeAnswer) {
        if (dvr.resumeAnswer != 0 && askResume) {
            if (dvr.resumeAnswer == 1) pendingResumeMs = dvr.resumeMs
            askResume = false
            dvr.onResumeDecided(dvr.resumeAnswer == 1)   // M918
            dvr.onResumeAnswerHandled()
        }
    }

    // Update the position every second (only when seekable and not dragging)
    // M662: the ticker's body split out into DvrPositionTicker.kt (the JVM 64 KB method limit).
    if (flags.seekable) {
        DvrPositionTicker(
            player = player,
            busy = { dvrActivity?.engineQuiet() == true },   // M737
            atEnd = { dvrActivity?.dvrAtEnd() == true },     // M939
            opened = { dvrActivity?.dvrOpened() != false },  // M940
            ctx = ctx,
            lengthMsLive = lengthMsLive,
            offsetMsLive = offsetMsLive,
            seekSeedLive = seekSeedLive,
            onSeekSeedHandledLive = onSeekSeedHandledLive,
            recordingLive = dvr.recordingLive,
            liveMarginMs = liveMarginMs,
            dvrUuid = dvr.uuid,
            serverId = serverId,
            posTimeMs = { posTimeMs },
            onPosTimeMsSet = { posTimeMs = it },
            posFraction = { posFraction },
            onPosFractionSet = { posFraction = it },
            initialSeekDone = { initialSeekDone },
            onInitialSeekDoneSet = { initialSeekDone = it },
            rebuiltBySeek = { rebuiltBySeek },
            onRebuiltBySeekSet = { rebuiltBySeek = it },
            pendingResumeMs = { pendingResumeMs },
            onPendingResumeMsSet = { pendingResumeMs = it },
            lastPlayTickMs = { lastPlayTickMs },
            onLastPlayTickMsSet = { lastPlayTickMs = it },
            askResume = { askResume },
            dragging = { dragging },
            onSeekToMs = dvr.onSeekToMs,
            onPlayheadMs = dvr.onPlayheadMs,
            onLengthOverrun = dvr.onLengthOverrun,   // M836
        )
    }

    // Live progress of the current programme (from the EPG): ticks every second
    // M761 (audit V2): held as a State and read only inside the panels that show it — read here it
    // recomposed the whole PlayerUi every second of live playback, controls hidden or not
    val liveNowSec = remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    // The current programme (mutable — when it runs out the next one is loaded)
    var progStart by remember(liveChannelUuid) { mutableStateOf(programme.startSec) }
    var progStop by remember(liveChannelUuid) { mutableStateOf(programme.stopSec) }
    var progTitle by remember(liveChannelUuid) { mutableStateOf(programme.title) }
    var progDesc by remember(liveChannelUuid) { mutableStateOf("") }
    var progImage by remember(liveChannelUuid) { mutableStateOf("") }   // M728 (issue #31)
    var nextTitle by remember(liveChannelUuid) { mutableStateOf(programme.nextTitle) }
    var nextStart by remember(liveChannelUuid) { mutableStateOf(programme.nextStart) }
    var nextStop by remember(liveChannelUuid) { mutableStateOf(programme.nextStop) }
    val hasLiveProg = !flags.seekable && progStart > 0 && progStop > progStart

    // M663: the tick and loading the EPG programme in LiveProgrammeEffects.kt (conditions and keys identical)
    LiveProgrammeEffects(
        seekable = flags.seekable,
        liveChannelUuid = liveChannelUuid,
        server = server,
        hasLiveProg = hasLiveProg,
        progStart = { progStart },
        progStop = { progStop },
        onTick = { liveNowSec.value = it },
        onProgramme = { cur, nx ->
            progStart = cur.start; progStop = cur.stop
            progTitle = cur.title
            progDesc = cur.bestDescription
            progImage = cur.image   // M728
            if (nx != null) {
                nextTitle = nx.title; nextStart = nx.start; nextStop = nx.stop
            } else if (nextStart < cur.stop) {
                // M938: nothing is known after it - the old "next" is the programme that runs now
                nextTitle = ""; nextStart = 0L; nextStop = 0L
            }
        }
    )

    // M662: audio track auto-selection (M378) is in AudioAutoSelect.kt
    AudioAutoSelectEffect(
        player = player,
        ctx = ctx,
        liveChannelUuid = liveChannelUuid,
        serverId = serverId,
        preferredAudio = preferredAudio
    )

    LaunchedEffect(controlsVisible, menu, signals.controlsPoke, dragging) {
        if (controlsVisible && menu == null && !dragging) {
            kotlinx.coroutines.delay(3000)
            controlsVisible = false
        }
    }

    // M663: the chain of BackHandlers in PlayerBackHandlers.kt (order = priority, preserved)
    val autoPipEnabled = remember { AutoPipPref.get(ctx) }
    PlayerBackHandlers(
        autoPipEnabled = autoPipEnabled,
        pipSupported = flags.pipSupported,
        playing = flags.playing,
        seekable = flags.seekable,
        controlsVisible = controlsVisible,
        menu = menu,
        showChannelList = showChannelList,
        showOptions = showOptions,
        showInfo = showInfo,
        returnLiveOnBack = flags.returnLiveOnBack,
        onEnterPip = callbacks.onEnterPip,
        onClose = callbacks.onClose,
        onRequestExit = callbacks.onRequestExit,
        setShowChannelList = { showChannelList = it },
        setMenu = { menu = it },
        setControlsVisible = { controlsVisible = it }
    )

    // M662: the EPG effects (M266 prefetch + M522/M525 periodic refresh) are in PlayerEpgEffects.kt
    PlayerEpgEffects(
        showChannelList = showChannelList,
        controlsVisible = barVisible,
        modernOvVisible = modern.visible,
        onPrefetchEpg = channelList.onPrefetchEpg,
        onRefreshEpgInitial = channelList.onRefreshEpgInitial,
        onRefreshEpg = channelList.onRefreshEpg
    )

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            // M664: MX Player gestures (seek / volume / brightness / sliding the list out) in PlayerGestures.kt
            .playerGestures(
                ctx = ctx,
                isTvGest = isTvGest,
                seekable = flags.seekable,
                timeshiftEngaged = flags.timeshiftEngaged,
                controlsVisible = barVisible,
                overlayOpen = { showChannelList || showMoreSheet || menu != null || showOptions },
                listScope = listScope,
                listFrac = { listFrac },
                setListFrac = { listFrac = it },
                scrubSec = { scrubSecState },
                setScrubSec = { scrubSecState = it },
                setVolPct = { volPctState = it },
                setBrightPct = { brightPctState = it },
                setShowChannelList = { showChannelList = it },
                onScrubSeek = dvr.onScrubSeek
            )
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { if (menu != null) menu = null else if (!pinned) controlsVisible = !controlsVisible },
                    onDoubleTap = { off -> dvr.onDoubleTapSeek(off.x > size.width / 2f) }
                )
            }
    ) {
        val inPreview = showChannelList && isTvGest && channelList.channels.isNotEmpty() && previewRect != null
        // M539-fix2: the AndroidView is in a separate composable (a smaller PlayerUi + surface replacement)
        VideoSurface(
            modifier = if (inPreview) {
                val r = previewRect!!
                Modifier
                    .absoluteOffset { IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                    .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
            } else Modifier.fillMaxSize(),
            onAttach = callbacks.onAttach,
            onStart = callbacks.onStart
        )
        // M867: ExoPlayer's surface, in the same place, while it has the stream
        if (PlayerActivity.exoVisible.value) ExoVideoSurface(
            modifier = if (inPreview) {
                val r = previewRect!!
                Modifier
                    .absoluteOffset { IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                    .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
            } else Modifier.fillMaxSize()
        )

        // M756 (issue #40): black until the recording's first frames have a settled layout
        if (flags.videoCover && !inPreview) Box(Modifier.fillMaxSize().background(Color.Black))
        // M630: the small overlays in PlayerOverlays.kt (order preserved)
        // Audio-only (radio): a centred logo instead of black; on TV with the list in preview
        if (!flags.hasVideo) RadioCenterLogo(programme.centerLogoUrl, server, if (inPreview) previewRect else null)
        // the reconnecting indicator (a network dropout during live broadcast)
        if (flags.reconnecting) ReconnectingOverlay()
        // the spinner in the middle while seeking in timeshift (resync)
        if (flags.seeking && !flags.reconnecting) SeekingSpinner()
        // YouTube-style hint on a double tap (a 10 s skip)
        if (dvr.seekHint != 0) SeekHintOverlay(dvr.seekHint)
        // MX Player overlays: volume / brightness (centred), seek-scrub (top centre)
        if (volPctState >= 0 || brightPctState >= 0) GestureLevelOverlay(volPctState, brightPctState)
        if (scrubSecState != Int.MIN_VALUE) ScrubSecondsOverlay(scrubSecState)
        // the overlay with the channel number currently being typed
        if (signals.numberEntry.isNotEmpty()) NumberEntryOverlay(signals.numberEntry)
        // M875: the clock in the corner — only while nothing else of the player is on the screen
        if (PlayerClockPref.stateOf(ctx).value && !barVisible && !showChannelList && !showInfo && menu == null &&
            !flags.inPip && !modern.visible && !inPreview) PlayerClockOverlay()

        // M661: the control bar (the top info block + seekbar + buttons) is in PlayerControlBar.kt
        PlayerControlsOverlay(
            controlsVisible = barVisible,
            onControlsVisibleSet = { controlsVisible = it },
            pinned = pinned,
            onTogglePin = if (isTvGest) null else ({
                pinned = !pinned
                ControlsPinPref.set(ctx, pinned)
                // unpinned: stay visible for now, then the normal 3 s auto-hide takes over
                if (!pinned) controlsVisible = true
            }),
            ctx = ctx,
            dvrActivity = dvrActivity,
            title = title,
            seekable = flags.seekable,
            pipButton = flags.pipButton,
            pipSupported = flags.pipSupported,
            timeshiftEngaged = flags.timeshiftEngaged,
            profileSwitch = profile.switchAvailable,
            controlNavIndex = signals.controlNavIndex,
            liveChannels = channelList.channels,
            liveCurrentIndex = channelList.currentIndex,
            server = server,
            liveNowSec = liveNowSec,
            progStart = progStart,
            progStop = progStop,
            progTitle = progTitle,
            progDesc = progDesc,
            nextTitle = nextTitle,
            nextStart = nextStart,
            nextStop = nextStop,
            sleepLeftMin = sleepLeftMin,
            timeshiftOffsetMs = flags.timeshiftOffsetMs,
            barLengthMsOf = barLengthMsOf,
            lengthMsLive = lengthMsLive,
            recordingOffsetMs = dvr.recordingOffsetMs,
            scrubFrac = dvr.scrubFrac,
            progStartFrac = programme.startFrac,
            progStopFrac = programme.stopFrac,
            dragging = dragging,
            onDraggingSet = { dragging = it },
            dragValue = dragValue,
            onDragValueSet = { dragValue = it },
            posTimeMsOf = { posTimeMs },
            onPosTimeMsSet = { posTimeMs = it },
            onPosFractionSet = { posFraction = it },
            onSeekToMs = dvr.onSeekToMs,
            isPlaying = isPlaying,
            menu = menu,
            onMenuSet = { menu = it },
            onShowChannelListSet = { showChannelList = it },
            showInfo = showInfo,
            onShowInfoSet = { showInfo = it },
            onShowMoreSheetSet = { showMoreSheet = it },
            orientationLocked = orientationLocked,
            onOrientationLockedSet = { orientationLocked = it },
            onOrientationLockChange = callbacks.onOrientationLockChange,
            onPrevChannel = callbacks.onPrevChannel,
            onNextChannel = callbacks.onNextChannel,
            onTogglePlay = callbacks.onTogglePlay,
            onSkipBack = dvr.onSkipBack,
            onSkipFwd = dvr.onSkipFwd,
            onOpenEpg = callbacks.onOpenEpg,
            onEnterPip = callbacks.onEnterPip,
            onOpenSleep = callbacks.onOpenSleep,
            onClose = callbacks.onClose
        )

        // The modern mode "More" panel (phone) — M663: ModernOverlayEffects.kt
        if (showMoreSheet) {
            PlayerMoreSheetHost(
                ctx = ctx,
                pipSupported = flags.pipSupported,
                pipButton = flags.pipButton,
                profileSwitch = profile.switchAvailable,
                orientationLocked = orientationLocked,
                dvrActivity = dvrActivity,
                onEnterPip = callbacks.onEnterPip,
                onOpenSleep = callbacks.onOpenSleep,
                onOrientationLockChange = callbacks.onOrientationLockChange,
                setShowMoreSheet = { showMoreSheet = it },
                setMenu = { menu = it },
                setShowInfo = { showInfo = it },
                setOrientationLocked = { orientationLocked = it }
            )
        }

        // Modern TV overlay (channel cards + control bar) — exclusivity,
        // auto-hide and running the bar's actions (M663: ModernOverlayEffects.kt)
        ModernOverlayEffects(
            modernOvVisible = modern.visible,
            modernOvPoke = modern.poke,
            modernOvExec = modern.exec,
            modernOvExecId = modern.execId,
            modernOvCard = modern.card,
            onModernOvDismiss = modern.onDismiss,
            onSelectChannel = channelList.onSelect,
            onOpenSleep = callbacks.onOpenSleep,
            onOpenEpg = callbacks.onOpenEpg,
            closeOverlays = {
                controlsVisible = false; menu = null; showChannelList = false
                showInfo = false; showOptions = false
            },
            setMenu = { menu = it },
            setShowInfo = { showInfo = it }
        )
        if (modern.visible && isTvGest) {
            val ovSrv = remember { sk.tvhclient.shared.Tvh.store.active() }
            val ovLoader = remember(ovSrv?.id) { PiconImageLoader.get(ctx, ovSrv) }
            ModernTvOverlay(
                channels = channelList.channels,
                currentIndex = channelList.currentIndex,
                cardIndex = modern.card,
                focusRow = modern.row,
                stripIndex = modern.strip,
                stripIds = modern.stripIds,
                recNames = modern.recNames,
                isPlaying = isPlaying,
                tsEngaged = flags.timeshiftEngaged,
                tsOffsetMs = flags.timeshiftOffsetMs,
                tsMaxMs = flags.tsMaxMs,
                imageLoader = ovLoader,
                navMode = modern.navMode,
                seekRow = modern.seekRow,
                seekCursorMs = modern.seekCursorMs,
            )
        }

        // Info window: details of the currently running programme (INFO key / button) — M661: PlayerInfoWindow.kt
        // M724-fix2: tell the activity the INFO window is open (the key router scrolls it / closes it)
        LaunchedEffect(showInfo) { dvrActivity?.infoWindowOpen?.value = showInfo }
        androidx.compose.runtime.DisposableEffect(Unit) { onDispose { dvrActivity?.infoWindowOpen?.value = false } }
        val infoCloseTick = dvrActivity?.infoWindowCloseTick?.value ?: 0
        LaunchedEffect(infoCloseTick) { if (infoCloseTick > 0 && showInfo) showInfo = false }
        if (showInfo) {
            // M724: the "Stream" section — only with the Advanced setting on; refreshed every second
            // while the window is open (the signal changes), read off the main thread
            var streamDetails by remember { mutableStateOf<StreamDetails?>(null) }
            val streamInfoOn = remember { StreamInfoPref.get(ctx) }
            LaunchedEffect(streamInfoOn) {
                if (!streamInfoOn || dvrActivity == null) return@LaunchedEffect
                while (true) {
                    dvrActivity.streamDetails { d -> streamDetails = d }
                    kotlinx.coroutines.delay(1000)
                }
            }
            PlayerInfoWindow(
                setShowInfo = { v -> showInfo = v },
                title = title,
                seekable = flags.seekable,
                progStart = progStart,
                progStop = progStop,
                progTitle = progTitle,
                progDesc = progDesc,
                nextTitle = nextTitle,
                nextStart = nextStart,
                nextStop = nextStop,
                liveNowSec = liveNowSec,
                liveChannels = channelList.channels,
                liveCurrentIndex = channelList.currentIndex,
                dvrActivity = dvrActivity,
                dvrEntry = dvrInfoEntry,
                streamDetails = streamDetails,   // M724
                progImage = progImage,   // M728
                scrollTick = dvrActivity?.infoScrollTick?.value ?: 0,   // M724-fix2
                scrollDir = dvrActivity?.infoScrollDir?.value ?: 0
            )
        }

        // Overlay: the channel list inside the player (slides down from the top per listFrac) — PHONE (M631: PhoneChannelList.kt)
        if ((showChannelList || listFrac > 0.001f) && !isTvGest && channelList.channels.isNotEmpty()) {
            PhoneChannelListOverlay(
                listFrac = listFrac,
                liveChannels = channelList.channels,
                server = server,
                serverId = serverId,
                liveCurrentIndex = channelList.currentIndex,
                channelNavIndex = channelList.navIndex,
                epgLoading = channelList.epgLoading,
                lockTick = signals.lockTick,
                liveNowSec = liveNowSec,
                onSelectChannel = channelList.onSelect,
                onChannelLongPress = channelList.onLongPress,
                onClose = { showChannelList = false }
            )
        }
        // TV channel list (M632: TvChannelList.kt)
        if (showChannelList && isTvGest && channelList.channels.isNotEmpty()) {
            TvChannelListOverlay(
                liveChannels = channelList.channels,
                server = server,
                serverId = serverId,
                liveCurrentIndex = channelList.currentIndex,
                channelNavIndex = channelList.navIndex,
                epgLoading = channelList.epgLoading,
                lockTick = signals.lockTick,
                liveNowSec = liveNowSec,
                onLoadChannelEpg = channelList.onLoadEpg,
                channelGroupLabel = channelList.groupLabel,
                channelGroupPicker = channelList.groupPicker,
                searchActive = search.active,
                searchQuery = search.query,
                onSearchQueryChange = search.onQueryChange,
                searchFieldFocused = search.fieldFocused,
                searchHits = search.hits,
                searchNavIndex = search.navIndex,
                searchFocusSignal = search.focusSignal,
                inPreview = inPreview,
                previewRect = previewRect,
                onPreviewRect = { r -> previewRect = r }
            )
        }

        // The modern bar's "More" menu (M327): Channels / Sleep timer / Information (M633: PlayerMenus.kt)
        if (modern.moreVisible) {
            ModernMoreMenu(
                ids = modern.moreIdList,
                highlightIndex = if (isTvGest) modern.moreIndex else -1,   // M385-fix
                recActive = dvrActivity?.dvrExistingState?.value != null,
                onPick = modern.onMorePick,
                onDismiss = modern.onMoreDismiss
            )
        }

        // Sleep timer duration picker — vertical, navigated from the Activity (M633: PlayerMenus.kt)
        if (showOptions) {
            SleepOptionsMenu(
                highlightIndex = if (isTvGest) signals.optionsNavIndex else -1,   // M385-fix
                onSelect = callbacks.onOptionsSelect,
                onDismiss = { showOptions = false }
            )
        }

        // Track menu (audio / subtitles) — M661: TrackMenu.kt
        if (menu != null) {
            PlayerTrackMenu(
                menu = menu,
                setMenu = { v -> menu = v },
                ctx = ctx,
                player = player,
                trackListVersion = signals.trackListVersion,
                trackNavIndex = signals.trackNavIndex,
                profileItems = profile.items,
                currentProfile = profile.current,
                onPickProfile = profile.onPick,
                htspSpuItems = htspSpuItems,
                htspSpuCurrentId = htspSpuCurrentId,
                onPickHtspSpu = onPickHtspSpu,
                onPickHttpSpu = onPickHttpSpu,
                liveChannelUuid = liveChannelUuid,
                serverId = serverId
            )
        }

        // Dialog: resume playback from the last position? (M559-fix: pulled out of PlayerUi — the 64 kB limit)
        if (askResume) {
            ResumeDialog(
                resumeMs = dvr.resumeMs, resumeSel = dvr.resumeSel,
                onNo = { askResume = false; dvr.onResumeDecided(false) },
                onYes = { pendingResumeMs = dvr.resumeMs; askResume = false; dvr.onResumeDecided(true) }
            )
        }

        // Parental lock: PIN entry (digits from the remote are handled by the Activity; M633: PlayerMenus.kt)
        if (pin.prompt) {
            PlayerPinPanel(
                pinLen = pin.len, pinError = pin.error,
                gridRow = if (isTvGest) pin.gridRow else -1, gridCol = if (isTvGest) pin.gridCol else -1,
                onDigit = pin.onDigit, onBack = pin.onBack, onOpenList = pin.onOpenList
            )
        }
    }
}

/** M559-fix: the "Resume playback" dialog — a separate composable (PlayerUi is at the method size limit). */
@Composable
private fun ResumeDialog(resumeMs: Long, resumeSel: Int, onNo: () -> Unit, onYes: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(playerScrimSoft())
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { },
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier
                .widthIn(min = 260.dp, max = 460.dp)   // M562
                .clip(RoundedCornerShape(12.dp))
                .background(playerScrim())
                .padding(20.dp)
        ) {
            Text(
                androidx.compose.ui.res.stringResource(R.string.resume_question),
                color = playerFg(),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                fmtMs(resumeMs),
                color = playerFgDim(),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(top = 8.dp)
            )
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.align(Alignment.End),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextChip(androidx.compose.ui.res.stringResource(R.string.no), selected = resumeSel == 0) { onNo() }
                TextChip(androidx.compose.ui.res.stringResource(R.string.yes), selected = resumeSel == 1) { onYes() }
            }
        }
    }
}
