package sk.tvhclient.android

import android.content.Context
import android.media.tv.TvContract
import android.media.tv.TvInputManager
import android.media.tv.TvInputService
import android.net.Uri
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.model.TvhServer

/**
 * M821: the TV input of the experimental TIF probe (see [TvInputProbe]). Declared DISABLED in the
 * manifest; it exists for the system only while "System TV input (experimental)" is on.
 *
 * The device's TV app binds this service, creates a session, hands it a Surface and tunes a channel
 * URI from the TV provider. The session plays the channel's HTTP live stream with its own libVLC
 * instance straight into that Surface. HTSP is not attempted: a server that cannot be played over
 * HTTP ends as "video unavailable".
 */
class TvInputProbeService : TvInputService() {

    override fun onCreateSession(inputId: String): TvInputService.Session? {
        if (!TvInputPref.get(this)) return null
        return runCatching {
            CrashLogger.report(this, "TvInputProbe", "session created for $inputId")
            ProbeSession(this)
        }.getOrNull()
    }

    private class Target(val server: TvhServer, val uuid: String, val name: String?)

    /** All the callbacks of a session arrive on the main thread; so do the libVLC events. */
    private class ProbeSession(ctx: Context) : TvInputService.Session(ctx) {
        private val app: Context = ctx.applicationContext
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private val locks by lazy { StreamLocks(app, "HeadentClient:tvInput") }
        private val media = MediaFactory(app) { libVlc ?: error("libVLC not created") }

        private var surface: Surface? = null
        private var surfaceW = 0
        private var surfaceH = 0
        private var channelUri: Uri? = null
        private var volume = 1f
        private var released = false

        private var libVlc: LibVLC? = null
        private var player: MediaPlayer? = null
        private var feeder: HttpTsFeeder? = null
        private var tuneJob: Job? = null
        /** notifyVideoAvailable() has been sent for the current player. */
        private var available = false
        /** The player being stopped in the background — the next tune waits for its connection to close. */
        private var releasing: MediaPlayer? = null

        override fun onSetSurface(surface: Surface?): Boolean {
            runCatching {
                if (released) return false
                // the old player renders into the old surface: it goes away with it
                tuneJob?.cancel()
                stopPlayer()
                this.surface = surface
                if (surface == null) { surfaceW = 0; surfaceH = 0 } else startIfReady()
            }.onFailure { CrashLogger.report(app, "TvInputProbe", it) }
            return true
        }

        override fun onSurfaceChanged(format: Int, width: Int, height: Int) {
            surfaceW = width
            surfaceH = height
            runCatching { if (width > 0 && height > 0) player?.vlcVout?.setWindowSize(width, height) }
        }

        override fun onTune(channelUri: Uri?): Boolean {
            if (released || channelUri == null) return false
            runCatching {
                CrashLogger.report(app, "TvInputProbe", "tune $channelUri")
                this.channelUri = channelUri
                notifyVideoUnavailable(TvInputManager.VIDEO_UNAVAILABLE_REASON_TUNING)
                notifyContentAllowed()
                tuneJob?.cancel()
                stopPlayer()
                startIfReady()
            }.onFailure { CrashLogger.report(app, "TvInputProbe", it) }
            return true
        }

        override fun onSetStreamVolume(volume: Float) {
            this.volume = volume.coerceIn(0f, 1f)
            applyVolume()
        }

        override fun onSetCaptionEnabled(enabled: Boolean) { /* no captions in the probe */ }

        override fun onRelease() {
            released = true
            runCatching { tuneJob?.cancel() }
            runCatching { stopPlayer() }
            runCatching { scope.cancel() }
            surface = null
            channelUri = null
        }

        private fun applyVolume() {
            runCatching { player?.setVolume((volume * 100f).toInt()) }
        }

        private fun unavailable(why: String) {
            CrashLogger.report(app, "TvInputProbe", "video unavailable: $why")
            runCatching { notifyVideoUnavailable(TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN) }
        }

        /** Starts the tuned channel once both the channel and a surface are known. */
        private fun startIfReady() {
            val uri = channelUri ?: return
            val s = surface ?: return
            tuneJob?.cancel()
            tuneJob = scope.launch {
                val t = withContext(Dispatchers.IO) { runCatching { resolve(uri) }.getOrNull() }
                if (t == null) { unavailable("channel not resolved"); return@launch }
                // M884: the channel's programme guide for the TV app, once the stream has had time to start
                scope.launch(Dispatchers.IO) {
                    delay(4000)
                    if (released || channelUri != uri) return@launch
                    runCatching {
                        TvInputProbe.refreshProgrammes(app, t.server, t.uuid, android.content.ContentUris.parseId(uri))
                    }.onFailure { CrashLogger.report(app, "TvInputProbe", it) }
                }
                awaitPreviousStop()
                // MXC6: the TV input plays over HTTP — our HTSP connection that has streamed would
                // hold a limited account's slot
                if (t.server.connectionMode == "htsp" &&
                    sk.tvhclient.shared.htsp.HtspSessions.releaseForHttp(t.server.id, "the TV input stream (HTTP)")) {
                    kotlinx.coroutines.delay(500)
                }
                // the same URL and auth decision as the radio service: creds in the URL (basic),
                // a digest-only server through the feeder
                val url = Tvh.liveUrl(t.server, t.uuid, t.name, t.server.profile.ifBlank { "pass" })
                val needsFeeder = t.server.username.isNotEmpty() && withContext(Dispatchers.IO) {
                    runCatching { DvrAuthProbe.needsFeeder(t.server, MediaFactory.stripCreds(url)) }.getOrDefault(false)
                }
                if (released || surface !== s || channelUri != uri) return@launch
                runCatching { open(s, t.server, url, needsFeeder) }.onFailure {
                    CrashLogger.report(app, "TvInputProbe", it)
                    runCatching { stopPlayer() }
                    unavailable("player did not start")
                }
            }
        }

        /** Channel URI -> server + uuid from the row's provider data. IO thread. */
        private fun resolve(uri: Uri): Target? {
            var blob: ByteArray? = null
            var name: String? = null
            app.contentResolver.query(
                uri,
                arrayOf(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_DATA, TvContract.Channels.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    blob = c.getBlob(0)
                    name = c.getString(1)
                }
            }
            val (serverId, uuid) = TvInputProbe.parseProviderData(blob) ?: return null
            val server = Tvh.store.get(serverId) ?: return null
            // a channel behind the parental PIN is not played here (there is nowhere to ask for the PIN)
            if (ParentalLock.channelLockedProtected(app, serverId, uuid)) return null
            return Target(server, uuid, name)
        }

        /** A new libVLC + player owned by this session, rendering into [s]. Main thread. */
        private fun open(s: Surface, server: TvhServer, url: String, needsFeeder: Boolean) {
            val options = arrayListOf(
                "--network-caching=" + BufferPref.ms(app),
                if (VlcVerbosePref.get(app)) "-vv" else "--quiet",
                "--http-user-agent=" + media.userAgent()
            )
            val (dEn, dMode) = media.deinterlaceSpec()
            options.add("--deinterlace=$dEn")
            if (dMode != null) options.add("--deinterlace-mode=$dMode")
            val vlc = LibVLC(app, options)
            libVlc = vlc
            val p = MediaPlayer(vlc)
            player = p
            available = false
            AudioModulePref.module(app)?.let { aout -> runCatching { p.setAudioOutput(aout) } }
            AudioOutputPref.deviceId(app)?.let { dev -> runCatching { p.setAudioOutputDevice(dev) } }
            p.setEventListener { ev -> runCatching { onEvent(p, ev) } }
            val vout = p.vlcVout
            vout.setVideoSurface(s, null)
            if (surfaceW > 0 && surfaceH > 0) vout.setWindowSize(surfaceW, surfaceH)
            vout.attachViews()
            val m = if (needsFeeder) {
                val f = HttpTsFeeder(server, MediaFactory.stripCreds(url), 0L)
                feeder = f
                val fd = f.start(scope)
                media.forFeeder(fd, media.feederDemuxFor(url), BufferPref.ms(app))
            } else {
                media.forUrl(url)
            }
            p.media = m
            m.release()
            p.play()
            applyVolume()
        }

        private fun onEvent(p: MediaPlayer, ev: MediaPlayer.Event) {
            if (player !== p || released) return
            when (ev.type) {
                MediaPlayer.Event.Vout -> if (ev.voutCount > 0) videoAvailable()
                MediaPlayer.Event.Playing -> {
                    locks.acquire()
                    applyVolume()
                    // a video output that never reports itself must not leave the TV app on "tuning"
                    scope.launch {
                        delay(3_000)
                        if (player === p && !released) videoAvailable()
                    }
                }
                MediaPlayer.Event.EncounteredError,
                MediaPlayer.Event.EndReached -> {
                    val why = if (ev.type == MediaPlayer.Event.EndReached) "stream ended" else "playback error"
                    stopPlayer()
                    unavailable(why)
                }
            }
        }

        private fun videoAvailable() {
            if (available) return
            available = true
            CrashLogger.report(app, "TvInputProbe", "video available")
            runCatching { notifyVideoAvailable() }
        }

        /**
         * Stops and releases the session's player. The surface is detached here on the main thread
         * before stop() (M688); stop() and release() run on worker threads as everywhere else
         * (M535/M622/M737) — stop() can hang on a stalled audio output.
         */
        private fun stopPlayer() {
            available = false
            runCatching { feeder?.stop() }
            feeder = null
            val mp = player
            val lib = libVlc
            player = null
            libVlc = null
            runCatching { locks.release() }
            if (mp == null) { runCatching { lib?.release() }; return }
            runCatching { mp.setEventListener(null) }
            runCatching { mp.vlcVout.detachViews() }
            releasing = mp
            VlcEngine.stopAsync(mp)
            runCatching {
                Thread({ VlcEngine.releaseVlc(app, mp, lib, "tvInput") }, "HeadentClient:tvInputRelease")
                    .apply { isDaemon = true }.start()
            }
        }

        /** Waits (max 1.5 s) until the previous channel's stop() has returned — with a limit of one
         *  connection the server would refuse the new channel while the old one holds the slot. */
        private suspend fun awaitPreviousStop() {
            val old = releasing ?: return
            var waited = 0L
            while (VlcEngine.isStopping(old) && waited < 1_500L) { delay(50); waited += 50 }
            if (releasing === old) releasing = null
        }
    }
}
