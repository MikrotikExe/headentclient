package sk.tvhclient.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.model.TvhServer

/**
 * A foreground service for playing radio in the background (M340). It owns its own
 * libVLC instance (audio only, no video output), holds a notification with
 * controls (pause/play, stop) and audio focus. It mirrors the state into
 * RadioCenter for the mini bar in the app. Starting other playback
 * (PlayerActivity) stops the service — two things never play at once.
 */
class RadioPlayerService : Service() {

    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var curName = ""
    private var closedTvForStart = false
    private var curEpg = ""
    // The same auth path as the player (M352): a digest-only server cannot be played
    // from a bare user:pass@ URL — the stream must flow through HttpTsFeeder (OkHttp digest)
    // into VLC via a file descriptor. That is why the service needs its own scope and feeder.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var httpFeeder: HttpTsFeeder? = null
    private var curServer: TvhServer? = null
    // M885 (issue #52): on a server set to HTSP the station plays over HTSP here too, as it does in
    // the player — until now the background radio always asked for the HTTP stream, so a server
    // reachable only on the HTSP port played in the player and went silent once it was left.
    private var htspFeeder: HtspTsFeeder? = null
    /** This start goes over HTTP: the HTSP attempt of the station failed before it played. */
    private var forceHttp = false
    // M623: with the screen off (the "Radio plays in the background" option) neither the CPU nor
    // Wi-Fi may go to sleep — the same locks as the player holds (M452), only while playing.
    // M626: the shared StreamLocks class.
    private val locks by lazy { StreamLocks(this, "HeadentClient:radio") }
    // M625: a media notification (MediaStyle + MediaSession) like Spotify —
    // the picon as the image, prev/pause/next/stop controls, programme progress from the EPG.
    private var session: android.media.session.MediaSession? = null
    private var artwork: android.graphics.Bitmap? = null
    private var artworkFor: String? = null          // the uuid of the station the artwork is for
    private val epgHandler = android.os.Handler(android.os.Looper.getMainLooper())
    /** M902 (issue #66): the HTSP feeder reported that a recording took the station's tuner. */
    @Volatile private var tunerWaited = false
    private val epgExpired = Runnable { updateNotification(player?.isPlaying == true); refreshEpg() }
    // M895 (issue #54): some servers push the guide of a station as it happens - one event per song,
    // replaced before its announced end. The shown programme is therefore asked again every 30 s
    // while the station plays, not only when it runs out.
    private val epgPoll = object : Runnable {
        override fun run() {
            // only what runs now, not the whole guide: this runs ~2,900 times a day while a station plays
            if (player?.isPlaying == true) refreshEpg(nowOnly = true)
            epgHandler.postDelayed(this, 30_000L)
        }
    }
    // M886: the programme in the bar and in the notification is the snapshot taken when the station
    // was started — once it ended the line stayed empty until the station was started again.
    private var epgJob: kotlinx.coroutines.Job? = null
    private var epgAskedAt = 0L
    private var epgRetries = 0
    // MXC4: a paused station lets go of its stream after PAUSE_DROP_MS — libVLC keeps the HTTP socket
    // of a paused stream open and Tvheadend counts it against the account's connection limit (the
    // box in standby held the only slot). Play starts the station afresh at live.
    private var curUrl: String? = null
    private var curUuid = ""
    /** MXC4: the paused stream was dropped; the service, the notification and the mini bar stay. */
    private var streamDropped = false
    private val dropHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val pauseDrop = Runnable { dropPausedStream() }
    // MXC3: a connection-limit refusal of the station's HTTP stream is retried once, after our own
    // HTSP connection to the server (which may still hold the account's slot) is closed
    /** When the stream request went out (elapsedRealtime, at play()); 0 = not yet. */
    private var startSentAt = 0L
    /** The station reached Playing since its start (a later error is not a refusal). */
    private var gotPlaying = false
    /** The one retry after a refusal was used for this start. */
    private var refusalRetried = false
    /** The player whose refusal is being retried (libVLC may report both an error and the end). */
    private var retryingFor: MediaPlayer? = null
    // M916 (issue #90): a station that played and lost its stream (the server or the network went away)
    // is started again a few times instead of stopping the radio for good
    private var dropRetries = 0
    private var playingSince = 0L
    private val dropRetry = Runnable {
        val url = curUrl
        if (url != null && RadioCenter.active.value && !streamDropped) startPlayback(url, curName, curUuid)
    }
    /** M916 (issue #95): the sleep timer handed over by the full player (RadioCenter.sleepAt). */
    private val sleepStop = Runnable {
        ConnSlotGuard.log(this, "radio: sleep timer -> stopped")
        stopEverything()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val name = intent.getStringExtra(EXTRA_NAME) ?: ""
                val uuid = intent.getStringExtra(EXTRA_UUID) ?: ""
                curEpg = intent.getStringExtra(EXTRA_EPG) ?: ""
                curServer = Tvh.store.active()
                dropRetries = 0   // M916
                armSleep()
                startPlayback(url, name, uuid)
            }
            ACTION_TOGGLE -> togglePlayPause()
            ACTION_STOP -> stopEverything()
            ACTION_NEXT -> RadioCenter.switchStation(this, +1)    // M625
            ACTION_PREV -> RadioCenter.switchStation(this, -1)    // M625
        }
        return START_NOT_STICKY
    }

    private fun startPlayback(url: String, name: String, uuid: String, refusalRetry: Boolean = false, viaHttp: Boolean = false) {
        curName = name
        forceHttp = viaHttp || (refusalRetry && forceHttp)   // M885: a retry of an HTTP start stays on HTTP
        startSentAt = 0L; gotPlaying = false; retryingFor = null   // MXC3
        tunerWaited = false   // M904: a new start waits for nothing yet
        if (!refusalRetry) refusalRetried = false
        if (curUuid != uuid) { epgAskedAt = 0L; epgRetries = 0; epgJob?.cancel() }   // M886
        curUrl = url; curUuid = uuid; streamDropped = false   // MXC4
        dropHandler.removeCallbacks(pauseDrop)
        dropHandler.removeCallbacks(dropRetry)   // M916
        createChannel()
        ensureSession()                       // M625
        if (artworkFor != uuid) {             // M625: a new station -> no picon yet
            artwork = RadioArtwork.render(this, null)
            artworkFor = uuid
            loadArtwork(uuid, RadioCenter.piconUrl.value)
        }
        updateSessionMetadata()
        updatePlaybackState(playing = true)
        // M759 (audit S4): refused by the system (started from the background on Android 12+) -> stop cleanly
        val fg = runCatching { startForeground(NOTIF_ID, buildNotification(playing = true)) }
        if (fg.isFailure) {
            CrashLogger.report(this, "RadioPlayerService.startForeground", fg.exceptionOrNull() ?: Exception("startForeground failed"))
            stopEverything()
            return
        }
        acquireLocks()   // M623
        releasePlayer()
        // M394-fix: release any TV stream (including PiP) — with a limit of 1 connection
        // the server would otherwise refuse the radio while the old stream holds the slot
        closedTvForStart = PlayerActivity.closeActive()
        runCatching {
            val vlc = LibVLC(this, arrayListOf(
                "--no-video",
                "--network-caching=1500",
                "--quiet",
                "--no-stats",
                "--http-user-agent=" + sk.tvhclient.shared.ClientIdent.userAgent
            ))
            libVlc = vlc
            val p = MediaPlayer(vlc)
            p.setEventListener { ev ->
                when (ev.type) {
                    MediaPlayer.Event.Playing -> {
                        gotPlaying = true   // MXC3
                        playingSince = android.os.SystemClock.elapsedRealtime()   // M916
                        dropHandler.removeCallbacks(pauseDrop)   // MXC4
                        RadioCenter.playing.value = true
                        acquireLocks()   // M623
                        updateNotification(playing = true)
                        if (currentEpgLine().isBlank()) refreshEpg()   // M886
                        epgHandler.removeCallbacks(epgPoll)            // M895
                        epgHandler.postDelayed(epgPoll, 30_000L)
                        followLiveEpg()                                // M937
                    }
                    MediaPlayer.Event.Paused -> {
                        RadioCenter.playing.value = false
                        releaseLocks()   // M623: while paused the locks are not needed (battery)
                        updateNotification(playing = false)
                        dropHandler.removeCallbacks(pauseDrop)   // MXC4
                        epgHandler.removeCallbacks(epgPoll)      // nothing to ask while paused; Playing starts it again
                        // M885: an HTSP subscription keeps sending while paused — it is let go at once
                        dropHandler.postDelayed(pauseDrop, if (htspFeeder != null) 0L else PAUSE_DROP_MS)
                    }
                    MediaPlayer.Event.EncounteredError,
                    MediaPlayer.Event.EndReached -> {
                        val took = if (htspFeeder != null) htspStartFailed(p) else retryAfterRefusal(p)   // M885 / MXC3
                        val again = curUrl
                        if (!took && tunerWaited && again != null && player === p) {
                            // M902 (issue #66): the stream ended because the tuner came back - once more
                            tunerWaited = false
                            ConnSlotGuard.log(this@RadioPlayerService, "radio: the tuner is back -> station started again")
                            startPlayback(again, curName, curUuid)
                        } else if (!took && !retryAfterDrop(p)) stopEverything()
                    }
                }
            }
            player = p
            requestFocus()
            attachMediaAndPlay(vlc, p, url)
        }.onFailure { CrashLogger.report(this, "RadioPlayerService.startPlayback", it); stopEverything(); return }
        RadioCenter.active.value = true
        RadioCenter.playing.value = true
        RadioCenter.stationName.value = name
        RadioCenter.stationUuid.value = uuid
    }

    /** Decides the same way as the player: digest-only -> feeder (FD), otherwise a direct URL. */
    private fun attachMediaAndPlay(vlc: LibVLC, p: MediaPlayer, url: String) {
        val server = curServer
        // M885 (issue #52): HTSP mode -> the station is an HTSP subscription fed to libVLC through a pipe
        val cid = curUuid.toLongOrNull()
        if (server != null && server.connectionMode == "htsp" && cid != null && !forceHttp) {
            scope.launch {
                if (closedTvForStart) kotlinx.coroutines.delay(400)  // M394-fix
                awaitPreviousStop()   // M737
                if (player !== p) return@launch
                val started = runCatching {
                    val f = HtspTsFeeder(server, 0)
                    htspFeeder = f
                    // M902 (issue #66): a recording took the tuner - say so, and remember it: when the
                    // tuner comes back the server restarts the stream, the pipe ends, and that end is
                    // then a reason to start the station again, not to stop the radio
                    f.onWaitingForTuner = {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            if (htspFeeder === f) {
                                tunerWaited = true
                                updateNotification(player?.isPlaying == true)   // M904: says it is waiting
                                runCatching {
                                    android.widget.Toast.makeText(this@RadioPlayerService, getString(R.string.err_tuner_waiting), android.widget.Toast.LENGTH_LONG).show()
                                }
                                ConnSlotGuard.log(this@RadioPlayerService, "radio: a recording took the tuner, waiting for it")
                            }
                        }
                    }
                    val fd = f.start(cid, scope, server.profile)
                    val m = Media(vlc, fd)
                    m.addOption(":no-video")
                    m.addOption(":demux=ts")
                    m.addOption(":file-caching=1500")
                    p.media = m
                    m.release()
                    startSentAt = android.os.SystemClock.elapsedRealtime()
                    p.play()
                }
                if (started.isFailure) {
                    CrashLogger.report(this@RadioPlayerService, "RadioPlayerService.htsp", started.exceptionOrNull() ?: Exception("HTSP start failed"))
                    runCatching { htspFeeder?.stop() }
                    htspFeeder = null
                    forceHttp = true
                    if (player === p) attachMediaAndPlay(vlc, p, url)
                }
            }
            return
        }
        if (server == null || server.username.isEmpty()) {
            // no creds or an unknown server -> a direct URL
            scope.launch {
                if (closedTvForStart) kotlinx.coroutines.delay(400)  // M394-fix
                awaitPreviousStop()   // M737
                freeSlotForHttp()     // MXC6
                if (player === p) setDirectMedia(vlc, p, url)
            }
            return
        }
        scope.launch {
            if (closedTvForStart) kotlinx.coroutines.delay(400)  // M394-fix: so that the TV has time to release the slot
            awaitPreviousStop()   // M737
            freeSlotForHttp()     // MXC6
            val needsFeeder = withContext(Dispatchers.IO) {
                runCatching { DvrAuthProbe.needsFeeder(server, stripCreds(url)) }.getOrDefault(false)
            }
            if (player !== p) return@launch  // switched/stopped in the meantime
            if (needsFeeder) {
                httpFeeder?.stop()
                val feeder = HttpTsFeeder(server, stripCreds(url), 0L)
                httpFeeder = feeder
                val fd = feeder.start(scope)
                val m = Media(vlc, fd)
                m.addOption(":no-video")
                m.addOption(":demux=ts")
                m.addOption(":file-caching=1500")
                p.media = m
                m.release()
            } else {
                setDirectMedia(vlc, p, url)
                return@launch
            }
            startSentAt = android.os.SystemClock.elapsedRealtime()   // MXC3
            p.play()
        }
    }

    /**
     * MXC6: the station is an HTTP stream. In HTSP mode with a limited account the app's HTSP
     * connection that has streamed (the player just handed the station over) still holds the
     * account's slot until it closes — it is closed first and the server gets a moment.
     */
    private suspend fun freeSlotForHttp() {
        val s = curServer ?: Tvh.store.active() ?: return
        if (s.connectionMode != "htsp") return
        if (sk.tvhclient.shared.htsp.HtspSessions.releaseForHttp(s.id, "the radio stream (HTTP)")) kotlinx.coroutines.delay(SLOT_SETTLE_MS)
    }

    private fun setDirectMedia(vlc: LibVLC, p: MediaPlayer, url: String) {
        val m = Media(vlc, Uri.parse(url))
        m.addOption(":no-video")
        p.media = m
        m.release()
        startSentAt = android.os.SystemClock.elapsedRealtime()   // MXC3: libVLC sends the request now
        p.play()
    }

    /**
     * MXC3: the station's stream ended before it ever played. When that was the account's connection
     * limit — the feeder saw the late 405 (HttpTsFeeder.connLimited), or libVLC playing the URL itself
     * gave up [REFUSAL_MIN_MS]..[REFUSAL_MAX_MS] after the request (Tvheadend holds a request over the
     * limit for 3–5 s and then answers 405; libVLC only reports an error) — and our own HTSP
     * connection to the server was alive and idle, that connection is closed and the station is
     * started once more after [REFUSAL_RETRY_DELAY_MS]. Returns true when it took over (the caller
     * does not stop); a second refusal stops as before, with the connection-limit message when the
     * feeder confirmed it. Main thread.
     */
    private fun retryAfterRefusal(p: MediaPlayer): Boolean {
        if (retryingFor === p) return true   // the second event of the same refusal
        if (player !== p || gotPlaying || startSentAt == 0L) return false
        val server = curServer ?: Tvh.store.active() ?: return false
        val feeder = httpFeeder
        val elapsed = android.os.SystemClock.elapsedRealtime() - startSentAt
        val confirmed = feeder != null && feeder.connLimited
        val likely = feeder == null && elapsed in REFUSAL_MIN_MS..REFUSAL_MAX_MS
        if (!confirmed && !likely) return false
        val url = curUrl
        if (refusalRetried || server.connectionMode != "htsp" || url == null) {
            if (confirmed) showConnLimit()
            return false
        }
        refusalRetried = true
        retryingFor = p
        scope.launch {
            // a refusal seen only by its timing does not teach the app that the account is limited
            val closed = sk.tvhclient.shared.htsp.HtspSessions.releaseAfterRefusal(
                server.id, "the radio stream (HTTP)", learn = confirmed)
            if (player !== p) return@launch
            if (!closed) {
                if (confirmed) showConnLimit()
                stopEverything()
                return@launch
            }
            ConnSlotGuard.log(this@RadioPlayerService, "radio: ${if (confirmed) "connlimit refusal" else "stream failed after ${elapsed / 1000} s"} -> retrying once")
            kotlinx.coroutines.delay(REFUSAL_RETRY_DELAY_MS)
            if (player !== p) return@launch
            startPlayback(url, curName, curUuid, refusalRetry = true)
        }
        return true
    }

    /**
     * M885: the station's HTSP stream ended or failed. Before it ever played: a connection-limit
     * refusal is shown as such; anything else starts the station once more over HTTP (what the
     * service did until now). After it had played, the station stops as before. Returns true when
     * it took over. Main thread.
     */
    private fun htspStartFailed(p: MediaPlayer): Boolean {
        val f = htspFeeder ?: return false
        if (player !== p || gotPlaying) return false
        if (f.connLimited) { showConnLimit(); return false }
        val url = curUrl ?: return false
        ConnSlotGuard.log(this, "radio: the HTSP stream did not start${if (f.noTuner) " (no free tuner)" else ""} -> trying the HTTP stream once")
        if (f.noTuner) return false
        startPlayback(url, curName, curUuid, viaHttp = true)
        return true
    }

    /**
     * M916 (issue #90): the stream of a station that had played ended or failed, or a restart after
     * that did not come up. The station is started again after a growing pause, at most [DROP_RETRIES]
     * times in a row; a station that then plays for a minute gets all of them again. A first start
     * that fails stops as before. Returns true when it took over. Main thread.
     */
    private fun retryAfterDrop(p: MediaPlayer): Boolean {
        if (player !== p || curUrl == null) return false
        if (!RadioCenter.playing.value) return false   // paused by the listener: it stops as before
        if (httpFeeder?.connLimited == true || htspFeeder?.connLimited == true) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (gotPlaying && now - playingSince > 60_000L) dropRetries = 0
        if (!gotPlaying && dropRetries == 0) return false
        if (dropRetries >= DROP_RETRIES) return false
        dropRetries++
        ConnSlotGuard.log(this, "radio: the stream ended -> starting the station again (#$dropRetries)")
        releasePlayer()
        RadioCenter.playing.value = false
        updateNotification(playing = false)
        dropHandler.removeCallbacks(dropRetry)
        dropHandler.postDelayed(dropRetry, 3_000L * dropRetries)
        return true
    }

    /** M916 (issue #95): the radio stops when the sleep timer set in the full player runs out. */
    private fun armSleep() {
        dropHandler.removeCallbacks(sleepStop)
        val at = RadioCenter.sleepAt
        if (at > 0L) dropHandler.postDelayed(sleepStop, (at - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    }

    /** MXC3: the same message as the player shows for a connection-limit refusal (M694). */
    private fun showConnLimit() {
        runCatching { android.widget.Toast.makeText(this, getString(R.string.err_conn_limit), android.widget.Toast.LENGTH_LONG).show() }
    }

    /** Removes user:pass@ from the URL (auth is handled by the feeder via an OkHttp header). M676: shared in MediaFactory. */
    private fun stripCreds(url: String): String = MediaFactory.stripCreds(url)

    private fun togglePlayPause() {
        val p = player ?: run { restartDropped(); return }   // MXC4
        if (p.isPlaying) p.pause() else { requestFocus(); p.play() }
    }

    /** MXC4: the station has been paused for PAUSE_DROP_MS — its stream goes, the paused notification stays. */
    private fun dropPausedStream() {
        val p = player ?: return
        if (p.isPlaying || streamDropped) return
        streamDropped = true
        releasePlayer()
        RadioCenter.playing.value = false
        updateNotification(playing = false)
        ConnSlotGuard.log(this, "radio paused ${PAUSE_DROP_MS / 1000} s -> stream released, Play starts it afresh")
    }

    /** MXC4: Play after [dropPausedStream] — the station starts again at live. */
    private fun restartDropped() {
        val url = curUrl ?: return
        if (!streamDropped) return
        dropRetries = 0   // M916
        startPlayback(url, curName, curUuid)
    }

    /**
     * MXC3: the app went to the background ([screenOff] false) or the screen went off / the box went
     * to standby. Returns true when the station keeps playing (and keeps its stream). In the
     * background a playing station plays on and a paused one goes after [PAUSE_DROP_MS] (MXC4). With
     * the screen off a paused (or dropped) station stops; a playing one stops on a TV box (a box
     * switched off must not hold a connection) and plays on on a phone (radio with the screen off).
     */
    private fun onAppHidden(screenOff: Boolean, tv: Boolean): Boolean {
        val playing = player?.isPlaying == true
        if (!screenOff) return playing
        if (playing && !tv) return true
        ConnSlotGuard.log(this, "screen off -> radio ${if (playing) "playing on a TV box" else "paused"} stopped")
        stopEverything()
        return false
    }

    private fun stopEverything() {
        dropHandler.removeCallbacks(pauseDrop)   // MXC4
        dropHandler.removeCallbacks(dropRetry)   // M916
        dropHandler.removeCallbacks(sleepStop)
        RadioCenter.sleepAt = 0L
        dropRetries = 0
        streamDropped = false
        RadioCenter.active.value = false
        RadioCenter.playing.value = false
        releasePlayer()
        // MXC1: the radio stopped (the mini player's X, the notification, STOP, the screen off) — a
        // limited account's HTSP connection of that server goes now, not after a grace (Tvheadend
        // 4.2 counts it too); not while a full player takes over (it stops the radio as it starts)
        val sid = curServer?.id
        if (sid != null && !PlayerActivity.isOpen()) sk.tvhclient.shared.htsp.HtspSessions.releaseAfterPlayer(sid, "radio stopped")
        releaseLocks()   // M623
        abandonFocus()
        releaseSession()  // M625
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * M737 (audit K8): stop() and release() off the main thread, as the TV player does since M535/M622 —
     * stop() can hang on a stalled AudioTrack (a box after standby: ANR on a station change), and a
     * release() straight after stop() met the still-running input thread (vlc_mutex_destroy abort on
     * weak 32-bit boxes). The feeder is closed first, which ends the demux at once.
     */
    private fun releasePlayer() {
        runCatching { httpFeeder?.stop() }
        httpFeeder = null
        runCatching { htspFeeder?.stop() }   // M885
        htspFeeder = null
        val mp = player
        val lib = libVlc
        player = null
        libVlc = null
        if (mp == null) { runCatching { lib?.release() }; return }
        runCatching { mp.setEventListener(null) }
        val app = applicationContext
        releasing = mp
        VlcEngine.stopAsync(mp)   // its own thread; isStopping(mp) until stop() returns
        runCatching {
            Thread({ VlcEngine.releaseVlc(app, mp, lib, "radio") }, "HeadentClient:radioRelease")
                .apply { isDaemon = true }.start()
        }
    }

    /** M737: the player being stopped in the background — the next station waits for its connection to close. */
    @Volatile private var releasing: MediaPlayer? = null

    /** Waits (max 1.5 s) until the previous station's stop() has returned — with a limit of one
     *  connection the server would refuse the new station while the old one still holds the slot. */
    private suspend fun awaitPreviousStop() {
        val old = releasing ?: return
        var waited = 0L
        while (VlcEngine.isStopping(old) && waited < 1_500L) { kotlinx.coroutines.delay(50); waited += 50 }
        if (releasing === old) releasing = null
    }

    // --- audio focus: pause on loss (a phone call, another app) ---
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> player?.pause()
            AudioManager.AUDIOFOCUS_GAIN -> { /* we leave it to the user */ }
        }
    }

    private fun requestFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(focusListener)
        }
    }

    // --- notification ---
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.radio_notif_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun pending(action: String): PendingIntent =
        PendingIntent.getService(
            this, action.hashCode(),
            Intent(this, RadioPlayerService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * M625: the media notification. The framework MediaStyle (without androidx.media) bound
     * to a MediaSession — Android 13+ draws a large card from it with the image, colours
     * derived from the artwork (RadioArtwork = the app's colours) and a programme progress bar;
     * older versions get the classic MediaStyle with three buttons in the compact view.
     * Prev/next only if there is more than one station in the snapshot.
     */
    private fun buildNotification(playing: Boolean): android.app.Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(this, CHANNEL_ID)
                else @Suppress("DEPRECATION") android.app.Notification.Builder(this)
        val epg = currentEpgLine()
        b.setSmallIcon(R.drawable.ic_stat_radio)
            .setContentTitle(curName)
            // M904 (issue #66): silent because a recording has the tuner - not "playing"
            .setContentText(if (tunerWaited) getString(R.string.err_tuner_waiting) else epg.ifBlank { getString(R.string.tab_radio) })
            .setSubText(if (epg.isBlank()) null else getString(R.string.tab_radio))
            .setContentIntent(openApp)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setColor(RadioArtwork.accent(this))
            .setVisibility(android.app.Notification.VISIBILITY_PUBLIC)
            .setDeleteIntent(pending(ACTION_STOP))
        if (Build.VERSION.SDK_INT >= 26) b.setColorized(true)
        artwork?.let { b.setLargeIcon(it) }

        val multi = RadioCenter.stations.size > 1
        val compact = ArrayList<Int>()
        fun action(icon: Int, title: Int, act: String) {
            b.addAction(android.app.Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, icon),
                getString(title), pending(act)).build())
        }
        if (multi) { action(android.R.drawable.ic_media_previous, R.string.radio_prev_station, ACTION_PREV); compact.add(0) }
        action(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (playing) R.string.pause else R.string.play, ACTION_TOGGLE); compact.add(compact.size)
        if (multi) { action(android.R.drawable.ic_media_next, R.string.radio_next_station, ACTION_NEXT); compact.add(compact.size) }
        action(android.R.drawable.ic_menu_close_clear_cancel, R.string.pm_close, ACTION_STOP)
        if (!multi) compact.add(compact.size)   // without prev/next: pause + close in the compact view

        val style = android.app.Notification.MediaStyle()
        session?.let { style.setMediaSession(it.sessionToken) }
        style.setShowActionsInCompactView(*compact.take(3).toIntArray())
        b.setStyle(style)
        return b.build()
    }

    /** The EPG line, only while the programme is really running (after it ends it would be misleading). */
    private fun currentEpgLine(): String {
        val title = RadioCenter.nowTitle.value.ifBlank { curEpg }
        val stop = RadioCenter.nowStop.value
        if (title.isBlank()) return ""
        if (stop > 0 && System.currentTimeMillis() / 1000 >= stop) return ""
        return title
    }

    /**
     * M886: asks the server what runs on the station now and puts it into the bar, the notification
     * and the station list of the bar. Called when the shown programme has ended or the station was
     * started without one, and every 30 s while it plays (M895). On an account with a connection limit in HTSP mode
     * it asks only when the station itself plays over HTSP (the question then shares that connection).
     *
     * [nowOnly] (the 30 s question): asks only what runs now (Tvh.fetchEpgNowForChannel) instead of the
     * station's whole guide. When that finds nothing, a programme still shown stays until it ends
     * ([epgExpired] then asks the full guide); with nothing shown, the full guide is retried as before.
     */
    private fun refreshEpg(nowOnly: Boolean = false) {
        val server = curServer ?: return
        val uuid = curUuid
        if (uuid.isBlank() || player == null) return
        val t = android.os.SystemClock.elapsedRealtime()
        if (epgAskedAt != 0L && t - epgAskedAt < 25_000L) return   // M895: was a minute
        epgAskedAt = t
        if (server.connectionMode == "htsp" && htspFeeder == null &&
            sk.tvhclient.shared.htsp.HtspSessions.knownLimited(server.id)) return
        epgJob?.cancel()
        epgJob = scope.launch {
            val events = withContext(Dispatchers.IO) {
                runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                        if (nowOnly) Tvh.fetchEpgNowForChannel(server, uuid)
                        else {
                            val api = Tvh.apiFor(server)
                            try { Tvh.fetchEpgForChannel(server, api, uuid) } finally { api.close() }
                        }
                    }
                }.getOrNull()
            }
            if (curUuid != uuid || player == null) return@launch
            // M895: when two events cover this moment (a song pushed before the previous one's announced
            // end), the one that started last is what plays
            val ev = sk.tvhclient.shared.epg.NowPlaying.pick(events, System.currentTimeMillis() / 1000L)
            if (ev == null) {
                // the 30 s question found nothing: a programme still shown stays until it ends ([epgExpired]
                // then asks the full guide); with nothing shown, the full guide is asked as below
                if (nowOnly && currentEpgLine().isNotBlank()) return@launch
                // nothing runs right now (a gap in the guide, the server did not answer): a few more tries,
                // one pending at a time
                if (epgRetries++ < 3) {
                    epgHandler.removeCallbacks(epgExpired)
                    epgHandler.postDelayed(epgExpired, 90_000L)
                }
                return@launch
            }
            epgRetries = 0
            showProgramme(uuid, ev)
        }
    }

    // M937 (issue #52): the guide the server pushes changes the station list at once, the bar and the
    // notification waited for the next 30 s question - for a while the two named different songs.
    private var liveEpgJob: kotlinx.coroutines.Job? = null
    private var liveEpgOf: String? = null

    /**
     * Follows the live guide of the server while the station plays. Only reads what another part of the
     * app keeps current (or the station's own HTSP connection): it opens no connection and keeps none
     * alive. Without a live feed the 30 s question goes on as before.
     */
    private fun followLiveEpg() {
        val server = curServer ?: return
        if (liveEpgJob?.isActive == true && liveEpgOf == server.id) return
        liveEpgJob?.cancel()
        liveEpgOf = server.id
        val live = sk.tvhclient.shared.epg.LiveEpg.store(server.id)
        liveEpgJob = scope.launch {
            live.revision.collect {
                if (!live.feedAlive || player == null || curServer?.id != server.id) return@collect
                val uuid = curUuid
                val ev = sk.tvhclient.shared.epg.NowPlaying.pick(live.snapshot[uuid], System.currentTimeMillis() / 1000L)
                    ?: return@collect
                showProgramme(uuid, ev)
            }
        }
    }

    /** Puts the running programme into the bar, the notification and the station list of the bar. */
    private fun showProgramme(uuid: String, ev: sk.tvhclient.shared.model.EpgEvent) {
        // M895: the regular question mostly finds the same programme - nothing to redraw then
        if (ev.title == RadioCenter.nowTitle.value && ev.start == RadioCenter.nowStart.value &&
            ev.stop == RadioCenter.nowStop.value) return
        curEpg = ev.title
        RadioCenter.nowTitle.value = ev.title
        RadioCenter.nowStart.value = ev.start
        RadioCenter.nowStop.value = ev.stop
        RadioCenter.stations = RadioCenter.stations.map {
            if (it.uuid == uuid) it.copy(nowTitle = ev.title, nowStart = ev.start, nowStop = ev.stop) else it
        }
        updateSessionMetadata()
        updateNotification(player?.isPlaying == true)
    }

    // ---- M625: MediaSession ----
    private fun ensureSession() {
        if (session != null) return
        val ms = runCatching { android.media.session.MediaSession(this, "headent-radio") }.getOrNull() ?: return
        ms.setCallback(object : android.media.session.MediaSession.Callback() {
            override fun onPlay() { val p = player ?: run { restartDropped(); return }; if (!p.isPlaying) { requestFocus(); p.play() } }   // MXC4
            override fun onPause() { player?.let { if (it.isPlaying) it.pause() } }
            override fun onStop() { stopEverything() }
            override fun onSkipToNext() { RadioCenter.switchStation(this@RadioPlayerService, +1) }
            override fun onSkipToPrevious() { RadioCenter.switchStation(this@RadioPlayerService, -1) }
        })
        ms.setSessionActivity(PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        @Suppress("DEPRECATION")
        ms.setFlags(android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
            android.media.session.MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        ms.isActive = true
        session = ms
    }

    private fun releaseSession() {
        epgHandler.removeCallbacks(epgExpired)
        epgHandler.removeCallbacks(epgPoll)
        liveEpgJob?.cancel()   // M937
        liveEpgJob = null
        runCatching { session?.isActive = false; session?.release() }
        session = null
        artwork = null
        artworkFor = null
    }

    /** The station name, the programme, the artwork and the programme length (for the progress bar). */
    private fun updateSessionMetadata() {
        val ms = session ?: return
        val epg = currentEpgLine()
        val start = RadioCenter.nowStart.value
        val stop = RadioCenter.nowStop.value
        val mb = android.media.MediaMetadata.Builder()
            .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, curName)
            .putString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE, curName)
            .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, epg.ifBlank { getString(R.string.tab_radio) })
            .putString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, epg)
        if (epg.isNotBlank() && start > 0 && stop > start) {
            mb.putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, (stop - start) * 1000L)
        } else {
            mb.putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, -1L)   // a live stream without a bar
        }
        artwork?.let {
            mb.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, it)
            mb.putBitmap(android.media.MediaMetadata.METADATA_KEY_ART, it)
        }
        runCatching { ms.setMetadata(mb.build()) }
        // after the programme ends redraw (without the EPG line and without the bar)
        epgHandler.removeCallbacks(epgExpired)
        if (epg.isNotBlank() && stop > 0) {
            val delay = stop * 1000L - System.currentTimeMillis()
            if (delay > 0) epgHandler.postDelayed(epgExpired, delay + 1000L)
        }
    }

    /** Playback state; the position = the time since the start of the programme (the system advances it itself at speed 1). */
    private fun updatePlaybackState(playing: Boolean) {
        val ms = session ?: return
        val start = RadioCenter.nowStart.value
        val pos = if (currentEpgLine().isNotBlank() && start > 0)
            (System.currentTimeMillis() - start * 1000L).coerceAtLeast(0L)
        else android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN
        var actions = android.media.session.PlaybackState.ACTION_PLAY or
            android.media.session.PlaybackState.ACTION_PAUSE or
            android.media.session.PlaybackState.ACTION_PLAY_PAUSE or
            android.media.session.PlaybackState.ACTION_STOP
        if (RadioCenter.stations.size > 1) {
            actions = actions or android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT or
                android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS
        }
        val st = android.media.session.PlaybackState.Builder()
            .setActions(actions)
            .setState(
                if (playing && tunerWaited) android.media.session.PlaybackState.STATE_BUFFERING   // M904 (issue #66)
                else if (playing) android.media.session.PlaybackState.STATE_PLAYING
                else android.media.session.PlaybackState.STATE_PAUSED,
                pos, if (playing && !tunerWaited) 1f else 0f
            )
            .build()
        runCatching { ms.setPlaybackState(st) }
    }

    /** The station's picon in the background; once loaded it redraws the artwork, the metadata and the notification. */
    private fun loadArtwork(uuid: String, piconUrl: String?) {
        if (piconUrl.isNullOrBlank()) return
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { RadioArtwork.loadPicon(this@RadioPlayerService, curServer, piconUrl) }
            if (bmp == null || artworkFor != uuid || session == null) return@launch
            artwork = RadioArtwork.render(this@RadioPlayerService, bmp)
            updateSessionMetadata()
            updateNotification(player?.isPlaying == true)
        }
    }

    private fun updateNotification(playing: Boolean) {
        updatePlaybackState(playing)   // M625
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(NOTIF_ID, buildNotification(playing)) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The app was swiped away from recents -> the radio should go quiet, not keep playing like a "ghost"
        stopEverything()
        super.onTaskRemoved(rootIntent)
    }

    private fun acquireLocks() = locks.acquire()
    private fun releaseLocks() = locks.release()

    // M901 (issue #64): headphones unplugged or Bluetooth gone - Android moves the sound to the
    // loudspeaker and expects the app to pause. Nothing did, so the radio went on out loud.
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && player?.isPlaying == true) {
                runCatching { player?.pause() }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this   // MXC3
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this, noisyReceiver, android.content.IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null   // MXC3
        runCatching { unregisterReceiver(noisyReceiver) }   // M901
        dropHandler.removeCallbacks(pauseDrop)   // MXC4
        releasePlayer()
        releaseLocks()   // M623
        abandonFocus()
        releaseSession()  // M625
        runCatching { scope.cancel() }
        super.onDestroy()
    }

    companion object {
        const val ACTION_PLAY = "sk.tvhclient.radio.PLAY"
        const val ACTION_TOGGLE = "sk.tvhclient.radio.TOGGLE"
        const val ACTION_STOP = "sk.tvhclient.radio.STOP"
        const val ACTION_NEXT = "sk.tvhclient.radio.NEXT"     // M625
        const val ACTION_PREV = "sk.tvhclient.radio.PREV"     // M625
        /** M916 (issue #90): restarts in a row after the stream of a playing station ended. */
        private const val DROP_RETRIES = 5
        const val EXTRA_URL = "url"
        const val EXTRA_NAME = "name"
        const val EXTRA_UUID = "uuid"
        const val EXTRA_EPG = "epg"
        private const val CHANNEL_ID = "radio_playback"
        private const val NOTIF_ID = 4210
        /** MXC4: a paused station keeps its stream this long (the player's HTTP_PAUSE_DROP_MS). */
        private const val PAUSE_DROP_MS = 5_000L
        /** MXC6: after closing our HTSP connection, before the HTTP stream asks for the slot. */
        private const val SLOT_SETTLE_MS = 500L
        /** MXC3: a stream that fails this long after the request may be a connection-limit refusal (3–5 s hold + 405). */
        private const val REFUSAL_MIN_MS = HttpTsFeeder.CONN_LIMIT_MIN_MS
        private const val REFUSAL_MAX_MS = 12_000L
        /** MXC3: after closing our HTSP connection, before the one retry (as the player and DvrProxy). */
        private const val REFUSAL_RETRY_DELAY_MS = 1_000L

        /** MXC3: the running service (main thread only). */
        private var instance: RadioPlayerService? = null

        /** MXC3: see the instance's onAppHidden; false when the service does not run. Main thread. */
        fun onAppHidden(screenOff: Boolean, tv: Boolean): Boolean = instance?.onAppHidden(screenOff, tv) ?: false

        /** Stops the mini radio (e.g. when the full player starts). */
        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, RadioPlayerService::class.java).setAction(ACTION_STOP)
                )
            }
        }
    }
}
