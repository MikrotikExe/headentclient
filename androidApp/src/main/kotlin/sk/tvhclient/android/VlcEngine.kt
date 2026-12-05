package sk.tvhclient.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * M656: libVLC + MediaPlayer lifecycle (extracted from PlayerActivity): creation
 * with the options and the audio output, replacement by a new one (M539 stuck AudioTrack), a deferred
 * play() once the new surface is attached (M539-fix2) and asynchronous shutdown on a worker
 * thread (M535/M622 — stop() on the main thread hung on a dead audio output → ANR).
 *
 * The activity accesses the player via [player]/[libVlc] (delegates under the original names),
 * [ready] replaces `::mediaPlayer.isInitialized`. The event listener and the stall watchdog
 * stay in the activity and come in here via the constructor / lambdas.
 */
internal class VlcEngine(
    private val ctx: Context,
    private val media: MediaFactory,
    private val events: MediaPlayer.EventListener,
    /** Number of player replacements so far (StallWatchdog.recreates) — M539-fix opensles fallback. */
    private val recreates: () -> Int,
    /** M539-fix2: a new SurfaceView for the new player (PlayerActivity.videoSurfaceGen++). */
    private val bumpSurfaceGen: () -> Unit,
    /** After (re)creation and before every new medium: StallWatchdog.reset(). */
    private val resetStall: () -> Unit
) {
    lateinit var libVlc: LibVLC
        private set
    lateinit var player: MediaPlayer
        private set
    val ready: Boolean get() = ::player.isInitialized

    /** M535: the teardown has already run — the player must not be touched any more. */
    var tornDown = false
        private set
    /** M539-fix2: after a player replacement the new surface is not attached yet — play() is
     *  deferred to onAttach (playback without a window would have no video). Otherwise immediately. */
    var awaitingSurface = false
        private set
    private var pendingPlayAfterAttach = false
    private val destroyedLatch = CountDownLatch(1)

    /** The player, if it exists and has not been shut down (for the controllers). */
    fun live(): MediaPlayer? = if (!tornDown && ready) player else null

    /**
     * M688: detach the video surface from the player on the main thread, while the surface still exists.
     *
     * Crash from Play (1.0.6, armeabi-v7a, Mali-400/450 boxes): SIGSEGV in eglSwapBuffers inside the Mali
     * driver, on the libVLC video output thread. When the player was closed, [teardownAsync] handed
     * stop() to a worker thread and detachViews() ran only after onDestroy — but the system destroys the
     * SurfaceView's surface as soon as the window is hidden. Until stop() finished, the OpenGL ES output
     * (used with software decoding and with deinterlacing) kept presenting frames into a destroyed
     * surface. Detaching before stop() is the same order [recreate] has used since M539-fix3: while the
     * input thread is still alive the vout releases the surface immediately.
     */
    fun detachSurface() {
        if (tornDown || !ready) return
        runCatching { player.detachViews() }
    }

    /** Creates LibVLC + MediaPlayer, sets the audio output and the event listener.
     *  Called from onCreate and from [recreate]. */
    fun create() {
        val options = arrayListOf(
            "--network-caching=" + BufferPref.ms(ctx),
            if (VlcVerbosePref.get(ctx)) "-vv" else "--quiet",  // M448
            // M539-fix: statistics ON — the stuck-audio watchdog reads
            // playedAbuffers/demuxReadBytes (with --no-stats they are always 0)
            "--http-user-agent=" + media.userAgent()
        )
        // Deinterlacing (global, so that it applies already on the first open; per-medium
        // it is set again on every channel switch)
        // M758 (audit K1): VLC's video output reads the deinterlacing options only from here (the
        // player's LibVLC options), never from a medium. M765: nothing is forced — the channels to
        // deinterlace are decoded in software, whose frames are marked interlaced, so the automatic
        // mode engages on exactly those.
        val (dEn, dMode) = media.deinterlaceSpec()
        options.add("--deinterlace=$dEn")
        if (dMode != null) options.add("--deinterlace-mode=$dMode")
        libVlc = LibVLC(ctx, options)
        player = MediaPlayer(libVlc)
        // Audio output from the settings. Both the module (phone: AudioTrack/OpenSL ES) and
        // the device (TV: passthrough/pcm/stereo) must be set before playback;
        // they only change when the player is (re)opened.
        AudioModulePref.module(ctx)?.let { aout -> runCatching { player.setAudioOutput(aout) } }
        // M539-fix: if even the second new AudioTrack does not play after a wake-up, try OpenSL ES
        // (a different path into the audio HAL); applies only to this player instance.
        val n = recreates()
        if (n >= 2 && AudioModulePref.module(ctx) == null) {
            runCatching { player.setAudioOutput("opensles") }
            CrashLogger.report(ctx, "PlayerActivity.stall", "new player #$n uses opensles")
        }
        AudioOutputPref.deviceId(ctx)?.let { dev -> runCatching { player.setAudioOutputDevice(dev) } }

        player.setEventListener(events)   // M650: VlcEvents.kt
    }

    private fun stoppingAdd(mp: MediaPlayer) { runCatching { stopping.add(mp) } }
    private fun stoppingRemove(mp: MediaPlayer) { runCatching { stopping.remove(mp) } }

    /**
     * M737 (audit K6): libVLC's get_time / get_length / get_position / is_seekable take the input
     * lock that stop() holds while the input thread winds down. stop() runs on a worker thread
     * (teardown, the paused HTTP live drop), but the subtitle overlay (every 40 ms), the DVR tickers and
     * the controls kept reading the clock on the MAIN thread — on a box whose audio decoder hangs that
     * was an ANR / "Activity destroy timeout". true = do not touch the player now.
     */
    val quiet: Boolean get() = !ready || tornDown || isStopping(player)

    /** Replaces libVLC + MediaPlayer with new ones; releases the old ones on a worker thread. */
    fun recreate() {
        if (ready) {
            val oldMp = player
            val oldLib = libVlc
            runCatching { oldMp.setEventListener(null) }
            // M539-fix3: detach the surface from the old player HERE, still BEFORE its stop().
            // detachViews waits until the old vout releases the surface — while the input thread is alive,
            // that is immediate (verified in M539-fix). If stop() were already running, the input thread
            // hangs on the audio decoder, the vout never releases the surface and the wait (including the one
            // Compose does when removing the SurfaceView) would block the main
            // thread — exactly what happened in M539-fix2 (frozen frame, ANR after a minute).
            runCatching { oldMp.detachViews() }
            val appCtx = ctx.applicationContext
            val worker = Thread({
                val t0 = SystemClock.elapsedRealtime()
                runCatching { oldMp.stop() }
                // M539-fix4: release() only after a while — the old composition may still be
                // tearing down and its coroutines may still touch the old object
                runCatching { Thread.sleep(500) }
                releaseVlc(appCtx, oldMp, oldLib, "recreate")   // M622
                val ms = SystemClock.elapsedRealtime() - t0
                if (ms > 3500) CrashLogger.report(appCtx, "PlayerActivity.recreate", "old libVLC released after $ms ms")
            }, "HeadentClient:vlcRelease")
            worker.isDaemon = true
            worker.start()
        }
        create()
        resetStall()
        // M539-fix2: a new SurfaceView for the new player; play() only once it is attached
        awaitingSurface = true
        pendingPlayAfterAttach = false
        bumpSurfaceGen()
    }

    /** Starts playback of the new medium (or defers it until the new surface is attached). */
    fun startPlayback() {
        // M539-fix4: a new medium = new counting; Playing must arrive again, otherwise
        // an ordinary channel start (the demux is already reading, the audio not yet) would look like a stall
        resetStall()
        if (awaitingSurface) { pendingPlayAfterAttach = true; return }
        player.play()
    }

    /** onAttach of the new surface (VideoSurface): if a play() was waiting, start it. Returns true if so. */
    fun onSurfaceAttached(): Boolean {
        awaitingSurface = false
        if (!pendingPlayAfterAttach) return false
        pendingPlayAfterAttach = false
        return true
    }

    /**
     * M535: shutting libVLC down off the main thread.
     *
     * `MediaPlayer.stop()` is synchronous: it waits for the libVLC input thread to finish,
     * and that in turn waits for the decoders. On the Strong (Amlogic) after a wake-up from standby
     * and shortly after boot AudioTrack does not consume data — the audio decoder hangs in a write
     * into it and cannot be interrupted, so stop() on the main thread never finished:
     * after 5 s an ANR, the system "Activity destroy timeout" and the system killed the app
     * (bugreport 1 September 2026, five identical stacks). Closing the player therefore
     * hands the whole libVLC object over to a worker thread; the activity closes immediately.
     * If libVLC hangs, only that background thread hangs and a WARN is written to the
     * diagnostic log. [stopFeeders] is called first — closing the pipe terminates the
     * demux immediately, so in the normal case stop() takes a few tens of ms.
     */
    fun teardownAsync(stopFeeders: () -> Unit) {
        if (tornDown) return
        detachSurface()   // M688: before stop(), still on the main thread
        tornDown = true
        stopFeeders()
        if (!ready) {
            if (::libVlc.isInitialized) runCatching { libVlc.release() }
            return
        }
        val mp = player
        val lib = if (::libVlc.isInitialized) libVlc else null
        val appCtx = ctx.applicationContext
        runCatching { mp.setEventListener(null) }
        val destroyed = destroyedLatch
        stoppingAdd(mp)   // M737: the UI tickers stop reading the clock while this stop() runs
        val worker = Thread({
            val t0 = SystemClock.elapsedRealtime()
            try { runCatching { mp.stop() } } finally { stoppingRemove(mp) }
            // release() only after onDestroy — until then UI loops/handlers may still turn
            // to the (already stopped) player, and a call on a released object
            // would throw IllegalStateException.
            runCatching { destroyed.await(5, TimeUnit.SECONDS) }
            runCatching { mp.detachViews() }
            releaseVlc(appCtx, mp, lib, "teardown")   // M622
            val ms = SystemClock.elapsedRealtime() - t0
            if (ms > 3000) {
                CrashLogger.report(appCtx, "PlayerActivity.teardown", "libVLC stop/release took $ms ms")
            }
        }, "HeadentClient:vlcRelease")
        worker.isDaemon = true
        worker.start()
        Handler(Looper.getMainLooper()).postDelayed({
            if (worker.isAlive) {
                CrashLogger.report(
                    appCtx, "PlayerActivity.teardown",
                    "libVLC stop hangs >8 s (audio output stalled after standby/boot?) — left in background"
                )
            }
        }, 8_000)
    }

    /** onDestroy has run — the worker thread may release(). */
    fun allowRelease() { destroyedLatch.countDown() }

    companion object {
        /** M708: what AFR and the subtitle overlay need from the current video track. */
        data class VideoInfo(val width: Int, val height: Int, val sarNum: Int, val sarDen: Int,
                             val fpsNum: Int, val fpsDen: Int,
                             /** M722: the track's codec fourcc ("mpgv", "h264", "hevc"…). */
                             val codec: String? = null)

        /**
         * M708: native calls on a player from [videoInfoAsync] hold the read lock, [releaseVlc] takes
         * the write lock around release(). A player is therefore never released while another
         * thread is inside one of its native calls (the vlc_mutex_destroy assert).
         */
        private val nativeCallLock = java.util.concurrent.locks.ReentrantReadWriteLock()
        private val queryExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "HeadentClient:vlcQuery").apply { isDaemon = true }
        }
        private val mainHandler = Handler(Looper.getMainLooper())

        /** M730: players whose [stopAsync] has not returned yet — [releaseVlc] waits for them (bounded). */
        private val stopping: MutableSet<MediaPlayer> = java.util.Collections.synchronizedSet(HashSet())

        /** M737: a stop() of [mp] runs on another thread right now (stopAsync / teardown). */
        fun isStopping(mp: MediaPlayer): Boolean = stopping.contains(mp)

        /**
         * Issue #32: stops [mp] OFF the main thread. `stop()` is synchronous and can hang on a box whose
         * audio decoder is stuck (M535: an ANR when it ran on the main thread). Its own thread, so a
         * hanging stop does not block [videoInfoAsync].
         *
         * M730 (audit B3): it no longer holds [nativeCallLock]. A hanging stop() used to keep the
         * read lock for ever: every later [releaseVlc] queued for the write lock 3 s, and while a
         * writer queues the ReentrantReadWriteLock stops admitting NEW readers, so the vlcQuery
         * thread (AFR, codec, info window) froze for those 3 s on every channel change. Instead the
         * player is noted in [stopping] and [releaseVlc] waits for THIS player only.
         */
        /** M747: callbacks waiting for a stop of the player started by [stopThen]. */
        private val afterStop = HashMap<MediaPlayer, MutableList<() -> Unit>>()

        /**
         * M747 (audit R9, Play vitals 1.0.6: ANR libvlc_media_player_set_media -> input_Close -> vlc_join
         * from an archive seek): `setMedia` on a player that still has an input closes and JOINS the old
         * input thread on the calling thread — on a box whose decoder is still starting or stuck, the
         * main thread waited for it. This stops [mp] on a worker thread first and then runs [onMain] on
         * the main thread, where setMedia finds no input and returns at once. Callers that arrive while
         * the stop runs are queued behind it (no second stop), and a stop started by [stopAsync] is waited
         * for by the worker, never by the main thread.
         */
        fun stopThen(mp: MediaPlayer, onMain: () -> Unit) {
            synchronized(afterStop) {
                val pending = afterStop[mp]
                if (pending != null) { pending.add(onMain); return }
                afterStop[mp] = mutableListOf(onMain)
            }
            stopping.add(mp)
            val started = runCatching {
                Thread({
                    try { runCatching { mp.stop() } } finally { stopping.remove(mp) }
                    val cbs = synchronized(afterStop) { afterStop.remove(mp) } ?: emptyList<() -> Unit>()
                    mainHandler.post { for (cb in cbs) runCatching { cb() } }
                }, "HeadentClient:vlcStopThen").apply { isDaemon = true }.start()
            }.isSuccess
            if (!started) {
                stopping.remove(mp)
                val cbs = synchronized(afterStop) { afterStop.remove(mp) } ?: emptyList<() -> Unit>()
                mainHandler.post { for (cb in cbs) runCatching { cb() } }
            }
        }

        fun stopAsync(mp: MediaPlayer) {
            runCatching {
                stopping.add(mp)
                Thread({
                    try { runCatching { mp.stop() } } finally { stopping.remove(mp) }
                }, "HeadentClient:vlcStop").apply { isDaemon = true }.start()
            }.onFailure { stopping.remove(mp) }
        }

        /**
         * M708: reads the current video track OFF the main thread and hands the result to
         * [onResult] on the main thread (null = no video track / not readable).
         *
         * MediaPlayer.getCurrentVideoTrack waits for the input lock of libVLC. While a stream starts,
         * changes or stops, libVLC holds that lock for seconds; AFR and the subtitle overlay called it
         * on the main thread, which gave an ANR (Play Console: maybeApplyAfr -> libvlc_video_get_track
         * -> vlc_mutex_lock, arm64 and armeabi-v7a).
         */
        fun videoInfoAsync(mp: MediaPlayer, onResult: (VideoInfo?) -> Unit) {
            runCatching {
                queryExec.execute {
                    val rl = nativeCallLock.readLock()
                    rl.lock()
                    val info = try {
                        runCatching {
                            mp.currentVideoTrack?.let {
                                VideoInfo(it.width, it.height, it.sarNum, it.sarDen, it.frameRateNum, it.frameRateDen, it.codec)
                            }
                        }.getOrNull()
                    } finally { rl.unlock() }
                    mainHandler.post { onResult(info) }
                }
            }
        }

        /**
         * M775: how many pictures the video output has shown so far (libVLC statistics), read OFF the
         * main thread like [videoInfoAsync]; null = not readable. Two readings give the real frame rate
         * when the track itself does not state one.
         */
        fun displayedPicturesAsync(mp: MediaPlayer, onResult: (Int?) -> Unit) {
            runCatching {
                queryExec.execute {
                    val rl = nativeCallLock.readLock()
                    rl.lock()
                    val n = try {
                        runCatching {
                            val m = mp.media ?: return@runCatching null
                            try { m.stats?.displayedPictures } finally { runCatching { m.release() } }
                        }.getOrNull()
                    } finally { rl.unlock() }
                    mainHandler.post { onResult(n) }
                }
            }
        }

        /**
         * M819: the shown and the lost picture counters together with the moment they were read
         * (elapsedRealtime, ms) — the frame-rate measurement of the AFR needs the real length of
         * its interval and must not trust an interval in which pictures were dropped.
         */
        fun pictureStatsAsync(mp: MediaPlayer, onResult: (Triple<Int, Int, Long>?) -> Unit) {
            runCatching {
                queryExec.execute {
                    val rl = nativeCallLock.readLock()
                    rl.lock()
                    val n = try {
                        runCatching {
                            val m = mp.media ?: return@runCatching null
                            try {
                                val st = m.stats ?: return@runCatching null
                                Triple(st.displayedPictures, st.lostPictures, android.os.SystemClock.elapsedRealtime())
                            } finally { runCatching { m.release() } }
                        }.getOrNull()
                    } finally { rl.unlock() }
                    mainHandler.post { onResult(n) }
                }
            }
        }

        /** M724: the current audio track and the demux bitrate for the info window. */
        data class AudioInfo(val codec: String?, val channels: Int, val rate: Int, val bitrateKbps: Int)

        /**
         * M724: reads the current audio track (codec, channels, sample rate) and the demux bitrate
         * OFF the main thread (the same locking as [videoInfoAsync]); null = not readable.
         */
        fun audioInfoAsync(mp: MediaPlayer, onResult: (AudioInfo?) -> Unit) {
            runCatching {
                queryExec.execute {
                    val rl = nativeCallLock.readLock()
                    rl.lock()
                    val info = try {
                        runCatching {
                            val m = mp.media ?: return@runCatching null
                            try {
                                val id = mp.audioTrack
                                var codec: String? = null; var ch = 0; var rate = 0
                                for (i in 0 until m.trackCount) {
                                    val t = m.getTrack(i) ?: continue
                                    if (t.type != org.videolan.libvlc.interfaces.IMedia.Track.Type.Audio) continue
                                    val at = t as? org.videolan.libvlc.interfaces.IMedia.AudioTrack ?: continue
                                    if (id >= 0 && t.id != id && codec != null) continue
                                    codec = t.codec; ch = at.channels; rate = at.rate
                                    if (t.id == id) break
                                }
                                val kbps = runCatching { (m.stats?.demuxBitrate ?: 0f) * 8000f }.getOrDefault(0f).toInt()
                                AudioInfo(codec, ch, rate, kbps)
                            } finally { runCatching { m.release() } }
                        }.getOrNull()
                    } finally { rl.unlock() }
                    mainHandler.post { onResult(info) }
                }
            }
        }

        /**
         * M622: safe release of libVLC from the worker thread.
         *
         * Crash from Play (1.0.6, armeabi-v7a): SIGABRT in vlc_mutex_destroy, called from
         * libvlc_media_player_release -> MediaPlayer.nativeRelease -> our releasing
         * thread. vlc_mutex_destroy fails on an assert when a mutex is destroyed that someone
         * still holds — that is, the player was being released before its input
         * thread had finished. On slower 32-bit boxes stop() does not manage that within the fixed 500 ms.
         *
         * Therefore before release() we WAIT until the player really stops playing (at most
         * 2 s, sampled every 50 ms), then a short pause for the internal threads to finish,
         * and only then release. LibVLC is released a little later still — never before
         * the player that was created from it. All on the worker thread, the main thread
         * does not wait.
         */
        fun releaseVlc(ctx: Context, mp: MediaPlayer, lib: LibVLC?, where: String) {
            val t0 = SystemClock.elapsedRealtime()
            var waited = 0L
            while (waited < 2_000L) {
                val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                if (!playing) break
                runCatching { Thread.sleep(50) }
                waited += 50
            }
            if (waited >= 2_000L) {
                CrashLogger.report(ctx, "PlayerActivity.$where", "player still playing 2 s after stop()")
            }
            // letting the internal libVLC threads (vout/audio) finish before the mutexes are destroyed
            runCatching { Thread.sleep(150) }
            // M730: not while stopAsync() is still inside stop() on this player (bounded wait)
            var stopWait = 0L
            while (stopping.contains(mp) && stopWait < 3_000L) { runCatching { Thread.sleep(50) }; stopWait += 50 }
            if (stopping.contains(mp)) CrashLogger.report(ctx, "PlayerActivity.$where", "stop() still running after 3 s, releasing anyway")
            // M708: not while a video-track query is inside a native call on this player
            val wl = nativeCallLock.writeLock()
            val locked = runCatching { wl.tryLock(3, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!locked) CrashLogger.report(ctx, "PlayerActivity.$where", "video-track query still running, releasing anyway")
            try { runCatching { mp.release() } } finally { if (locked) wl.unlock() }
            runCatching { Thread.sleep(100) }
            runCatching { lib?.release() }
            val ms = SystemClock.elapsedRealtime() - t0
            if (ms > 3_000L) CrashLogger.report(ctx, "PlayerActivity.$where", "release took $ms ms")
        }
    }
}
