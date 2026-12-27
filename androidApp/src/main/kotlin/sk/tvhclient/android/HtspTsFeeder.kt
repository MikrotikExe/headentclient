package sk.tvhclient.android

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.htsp.HtspSessions
import sk.tvhclient.shared.htsp.HtspSubscription
import sk.tvhclient.shared.htsp.TimeshiftStart
import sk.tvhclient.shared.model.TvhServer
import java.io.FileDescriptor
import java.io.OutputStream

/**
 * M162/M163 — bridges the HTSP live stream (remuxed to MPEG-TS) into libVLC through a local pipe.
 * `start` creates the pipe, launches a coroutine that writes TS into the write end and returns the read FileDescriptor
 * for Media(libVlc, fd). It subscribes with a timeshift buffer, so it can be paused via
 * subscriptionSpeed. On `stop`/closing the read end the write breaks and the loop ends.
 */
class HtspTsFeeder(
    private val server: TvhServer,
    timeshiftPeriodSec: Int = 0,
    /** Issue #120: false = timeshift is wanted, but the server could not be asked whether it has it —
     *  the stream's own connection decides ([onTimeshiftKnown]); [timeshiftPeriodSec] is then 0. */
    private val timeshiftAsked: Boolean = true
) {

    private var job: Job? = null
    private var tsQueue: java.util.concurrent.LinkedBlockingQueue<ByteArray>? = null
    private var tsWriter: Thread? = null
    private var readPfd: ParcelFileDescriptor? = null
    private var writePfd: ParcelFileDescriptor? = null
    private var out: OutputStream? = null
    // M693: the stream is a subscription on the app's shared HTSP connection (like Kodi)
    @Volatile private var sub: HtspSubscription? = null
    @Volatile private var pendingSubEs = -1   // a subtitle choice made before the subscription existed
    private var scope: CoroutineScope? = null

    /** Last offset behind live in 90kHz ticks (from timeshiftStatus). 0 = live. */
    /**
     * M508-fix2: LENGTH of the timeshift buffer in 90 kHz ticks (end - start).
     *
     * This is the only reliable indication of how far back one can rewind.
     * An estimate from elapsed time does not hold when the server has timeshift set to "On-demand" —
     * the buffer then only starts forming once a client asks for it (pause/seek), so
     * a seek right after tuning a channel would go into the void and the picture freezes.
     * 0 = the server does not report the range (older TVH, radio) -> the fallback applies.
     */
    @Volatile var bufferTicks: Long = 0L
        private set

    /**
     * The server's real offset behind live (timeshiftStatus `shift`, 90 kHz ticks), -1 = not
     * reported. The server sends it once a second and right before it confirms a jump.
     */
    @Volatile var shiftTicks: Long = -1L
        private set

    /** A jump has been sent and the server has not confirmed it yet. */
    fun jumpPending(): Boolean = sub?.jumpPending == true

    /** M694: the server refused this stream because of the account's connection limit. Set before
     *  the pipe is closed, so the player sees it when libVLC reports the end of the stream. */
    @Volatile var connLimited: Boolean = false
        private set

    /**
     * M714: the server has no free tuner for this channel — before the start (subscriptionStatus
     * noFreeAdapter, sent once it has lasted 2 s, subscriptions.c) or the running stream was taken
     * over by a recording or a client with a higher priority (subscriptionStop subscriptionOverridden).
     * The player then says why instead of retrying. Set before the pipe is closed.
     */
    @Volatile var noTuner: Boolean = false
        private set
    @Volatile private var gotData = false
    /** M732: a diagnostic line about once a minute (the A/V offset, the backlog) — only wired with the verbose player log. */
    @Volatile var onDiag: ((String) -> Unit)? = null
    private var lastDiagMs = 0L

    private class NoTunerException : Exception("HTSP: no free tuner")

    /**
     * M715 (R4): paused without timeshift. The server does not pause such a subscription (it only
     * answers subscriptionSpeed), so the packets are dropped here instead of filling the queues;
     * the player starts the channel afresh on resume.
     */
    @Volatile var discarding: Boolean = false
        private set

    /** The timeshift buffer of the subscription (s), 0 = none. */
    @Volatile private var timeshiftPeriodSec: Int = timeshiftPeriodSec
    /** Issue #120: called (on the main thread) before the subscription, when the open connection
     *  told whether the server has timeshift. */
    @Volatile var onTimeshiftKnown: ((Boolean) -> Unit)? = null

    /** M715: called (on the feeder's thread) when the stream starts waiting for a tuner. */
    @Volatile var onWaitingForTuner: (() -> Unit)? = null


    /** Complete list of the channel's DVB subtitle tracks from subscriptionStart (esIndex + language).
     *  Independent of libVLC, so it is the same on every device. Set after subscriptionStart. */
    @Volatile var subtitleStreams: List<sk.tvhclient.shared.htsp.TsMuxer.SubtitleInfo> = emptyList()
        private set

    /** Callback for a finished subtitle page (custom renderer). page + target time in ms. */
    @Volatile var onSubtitlePage: ((sk.tvhclient.shared.htsp.DvbSubtitleDecoder.DecodedPage, Long) -> Unit)? = null

    /** M552: the channel broadcasts teletext (from subscriptionStart). */
    @Volatile var hasTeletext: Boolean = false
        private set
    /** M552: teletext PES payload for TeletextSession. M808: + its time on the player's timeline (ms; TeletextSubtitles.NO_TIME = unknown). */
    @Volatile var onTeletext: ((ByteArray, Int, Int, Long) -> Unit)? = null   // M833: a slice (array, offset, length), valid as long as it is held
    /** MXT3: the PES payload of a TELETEXT track other than the first (for its subtitle pages), as [onTeletext]. */
    @Volatile var onTeletextExtra: ((ByteArray, Int, Int, Long) -> Unit)? = null
    /** MXT3: diagnostic lines about the channel's teletext / subtitle streams (feeder thread). */
    @Volatile var onSubsDiag: ((String) -> Unit)? = null
    /** M808: the languages of the channel's teletext subtitle pages (TEXTSUB streams of subscriptionStart). */
    @Volatile var teletextSubLangs: List<String> = emptyList()
        private set
    @Volatile var onTeletextAvailable: ((Boolean) -> Unit)? = null
    /** M722: the video codec from subscriptionStart (HTSP type name, e.g. "MPEG2VIDEO") and M730: its height (0 = unknown). */
    @Volatile var onVideoCodec: ((String, Int, Int) -> Unit)? = null
    /** M724: the stream source (subscriptionStart) and the signal (signalStatus) for the info window. */
    @Volatile var onSourceInfo: ((sk.tvhclient.shared.htsp.HtspSourceInfo) -> Unit)? = null
    @Volatile var onSignal: ((sk.tvhclient.shared.htsp.HtspSignal) -> Unit)? = null
    /** M771 (issue #41): the channel's subtitle list arrived (subscriptionStart) — feeder thread. */
    @Volatile var onSubtitleStreams: ((List<sk.tvhclient.shared.htsp.TsMuxer.SubtitleInfo>) -> Unit)? = null
    /**
     * M757 (audit H2): the server dropped frames for this stream (its subscription queue was full —
     * the client did not read fast enough). Called with a ready diagnostic line, at most once per
     * 30 s and only when the counters have grown.
     */
    @Volatile var onServerDrops: ((String) -> Unit)? = null
    private var lastDropTotal = 0L
    private var lastDropReportMs = 0L

    /** Starts the feed for a channel and returns the read FileDescriptor for libVLC. */
    /**
     * M476: `profile` is passed into the HTSP subscribe. HTSP has supported profiles since
     * v16 (getProfiles + the `profile` field in subscribe), yet until now the app
     * only sent them on the HTTP path — over HTSP it therefore always played with the server
     * default. Empty/`null` = let the server decide (the original behaviour).
     */
    // M595: while a transfer is running the app opens no further HTSP connections (the server may
    // limit them to one per user and it would drop playback)
    private var streamMarked = false

    /** M754: the loopback HTTP stream of this feeder (instead of the pipe), see [LiveHttpBridge]. */
    @Volatile private var bridge: LiveHttpBridge.Source? = null

    /**
     * M754 (performance audit P3): the same feed, but libVLC reads it over a loopback HTTP connection
     * ([LiveHttpBridge]) as a live network stream — with the network buffer and the clock correction
     * the pipe (a "file" to libVLC) never had. Returns the URL to open. Call off the main thread.
     */
    fun startHttp(channelId: Long, scope: CoroutineScope, profile: String? = null): String {
        this.scope = scope
        stopped = false   // MXC5
        if (!streamMarked) { streamMarked = true; sk.tvhclient.shared.htsp.HtspData.streamStarted() }   // M595
        val (src, url) = LiveHttpBridge.open()
        bridge = src
        launchFeed(channelId, scope, profile,
            sink = { bytes -> src.offer(bytes) },
            finish = { src.close() })
        return url
    }

    fun start(channelId: Long, scope: CoroutineScope, profile: String? = null): FileDescriptor {
        this.scope = scope
        stopped = false   // MXC5
        if (!streamMarked) { streamMarked = true; sk.tvhclient.shared.htsp.HtspData.streamStarted() }   // M595
        // M838: the pipe and its writer thread (M458) are built by [TsPipe]; this pipe is still
        // closed by [stop] / [startPipeCloser] / the feed's finish below, step by step as before
        val pipe = TsPipe()
        val read = pipe.read
        readPfd = read
        writePfd = pipe.write
        val os = pipe.os
        out = os
        val queue = pipe.queue
        tsQueue = queue
        val writer = pipe.writer
        tsWriter = writer
        launchFeed(channelId, scope, profile,
            // clean jump: once a jump has swapped in a new pipe, the stream goes into that one
            sink = { bytes -> offerUntilStopped(bytes) { jumpPipe?.queue ?: queue } },   // MXC5
            finish = {
                runCatching { queue.offer(ByteArray(0)) }   // M481
                runCatching { writer.interrupt() }
                runCatching { writer.join(500) }
                try { os.close() } catch (_: Throwable) {}
                jumpPipe?.close()
            })
        return read.fileDescriptor
    }

    /**
     * M838: a pipe into libVLC with its writer thread — the one of [start] and the ones a clean
     * jump (timeshift, [skipClean]) swaps in for it. [close] is used by the jump pipes only: it ends
     * the writer and closes the write end (libVLC sees the end of the stream), the read end through
     * LateFdClose (M759). Idempotent. The pipe of [start] keeps its own closing steps.
     */
    private class TsPipe {
        val read: ParcelFileDescriptor
        val write: ParcelFileDescriptor
        val os: OutputStream
        val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(256)
        val writer: Thread
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        init {
            val p = ParcelFileDescriptor.createPipe()
            read = p[0]
            write = p[1]
            os = ParcelFileDescriptor.AutoCloseOutputStream(write)
            // M458: the write into the pipe runs on its OWN thread with a queue.
            //
            // A Linux pipe has a 64 kB buffer. A 10-bit HEVC key frame commonly has
            // 70-100 kB, so it does not fit into the pipe at once and `os.write(bytes)`
            // blocks until libVLC reads the other end out. The receiving HTSP loop
            // stands still meanwhile — and the picture stuttered ONCE PER GOP, i.e. once a second.
            // That is why it only affected HEVC (H.264 has smaller key frames),
            // why the audio was smooth (small packets) and why the HTTP path does not have the problem
            // (libVLC reads straight off the network there, no pipe). In `top` it did
            // not show up — a blocked write consumes no CPU.
            writer = Thread({
                try {
                    while (!Thread.currentThread().isInterrupted) {
                        val b = queue.take()
                        if (b.isEmpty()) break          // signal to finish
                        os.write(b)
                    }
                } catch (_: InterruptedException) {
                } catch (_: Throwable) {
                }
            }, "HeadentClient:tsWriter")
            writer.isDaemon = true
            writer.priority = Thread.MAX_PRIORITY
            writer.start()
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            queue.clear()
            runCatching { queue.offer(ByteArray(0)) }   // M481
            runCatching { writer.interrupt() }
            try { os.close() } catch (_: Throwable) {}
            try { write.close() } catch (_: Throwable) {}
            LateFdClose.close(read)
        }
    }

    /**
     * MXC5: [stop] was called. The feed's thread may be blocked handing a block to a libVLC that does
     * not read (paused, stopping); until now it waited up to 10 s, and only then did the subscription
     * end and the unsubscribe (and the connection's slot release, HtspSession) start.
     */
    @Volatile private var stopped = false

    /**
     * MXC5: the queue's offer in short slices — false (the feed ends) as soon as [stop] is called,
     * or after 10 s without room as before (M481). [target] is read on every slice: a clean jump may
     * swap the pipe meanwhile.
     */
    private fun offerUntilStopped(bytes: ByteArray, target: () -> java.util.concurrent.LinkedBlockingQueue<ByteArray>): Boolean {
        var waitedMs = 0L
        while (!stopped) {
            if (target().offer(bytes, OFFER_SLICE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) return true
            waitedMs += OFFER_SLICE_MS
            if (waitedMs >= OFFER_MAX_WAIT_MS) return false
        }
        return false
    }

    /** Clean jump: the pipe the stream goes into after the last jump (null = still the one of [start]). */
    @Volatile private var jumpPipe: TsPipe? = null
    /** Clean jump: closers of the pipes replaced by a jump that libVLC may still be reading. */
    private val retiring = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()

    /** Closes the pipe of [start] once (the same steps as [stop]); used when a clean jump replaces it. */
    private fun startPipeCloser(): () -> Unit {
        val q = tsQueue; val w = tsWriter; val o = out; val r = readPfd
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        return {
            if (done.compareAndSet(false, true)) {
                runCatching { q?.clear(); q?.offer(ByteArray(0)) }
                runCatching { w?.interrupt() }
                try { o?.close() } catch (_: Throwable) {}
                r?.let { LateFdClose.close(it) }
            }
        }
    }

    /** A clean jump is possible: pipe path ([start]) with a running subscription. */
    fun canCleanJump(): Boolean = sub != null && tsQueue != null && bridge == null

    /**
     * Clean jump: drop the old position, swap in a NEW pipe (the subscription muxes the new
     * position into it with a fresh muxer, starting on a key frame) and hand its read end to
     * [onNewPipe], which opens a new libVLC medium on it. [onNewPipe] also gets a closer for the OLD
     * pipe, to be called once libVLC has stopped reading it: closed earlier, it would look like the
     * end of the stream (reconnect). Returns false when a clean jump is not possible (nothing done).
     */
    fun skipClean(seconds: Int, onNewPipe: (FileDescriptor, closeOld: () -> Unit) -> Unit): Boolean {
        if (!canCleanJump()) return false
        val c = sub ?: return false
        val prev = jumpPipe
        val closeOld: () -> Unit = if (prev != null) { { prev.close() } } else startPipeCloser()
        c.beginCleanSkip()
        val fresh = TsPipe()
        jumpPipe = fresh
        onSkipEvent?.invoke("clean jump sent ${seconds}s")
        scope?.launch { runCatching { c.skip(seconds) } }
        retiring.add(closeOld)
        onNewPipe(fresh.read.fileDescriptor) { retiring.remove(closeOld); closeOld() }
        return true
    }

    /** The subscription loop shared by the pipe and the HTTP bridge: [sink] takes a TS block (false = the
     *  consumer did not drain it in time), [finish] closes the consumer side at the end. */
    private fun launchFeed(channelId: Long, scope: CoroutineScope, profile: String?,
                           sink: (ByteArray) -> Boolean, finish: () -> Unit) {
        job = scope.launch(Dispatchers.IO) {
            // M408: the keepalive is now done by the shared session itself
            try {
                // M694: playback is a user action -> not blocked by the connlimit backoff
                // MXC6: refused with connlimit while our own connection to the server is alive (it may
                // hold the slot from an earlier stream) -> that connection is closed and the start is
                // tried once more on a fresh one; a second refusal is reported as before
                suspend fun open(): HtspSubscription {
                    val session = HtspSessions.get(server, ignoreBackoff = true)
                    // on the main thread, like [pause]: a pause comes either before the decision (the
                    // stream is dropped, Play starts it afresh) or after it (a real timeshift pause)
                    if (!timeshiftAsked) withContext(Dispatchers.Main) {
                        TimeshiftStart.fromConnection(asked = false, discarding, session.serverCapabilities)?.let { has ->
                            timeshiftPeriodSec = if (has) TimeshiftStart.PERIOD_SEC else 0
                            onTimeshiftKnown?.invoke(has)
                        }
                    }
                    return session.subscribe(
                        channelId = channelId,
                        timeshiftPeriodSec = timeshiftPeriodSec,
                        profile = profile?.takeIf { it.isNotBlank() }
                    )
                }
                val subscription = try {
                    open()
                } catch (e: sk.tvhclient.shared.htsp.HtspConnLimitException) {
                    if (stopped || !HtspSessions.releaseAfterRefusal(server.id, "live playback", force = true)) throw e
                    kotlinx.coroutines.delay(REFUSAL_RETRY_DELAY_MS)
                    if (stopped) throw e
                    open()
                }
                sub = subscription
                // issue #120: paused between the decision and here - the server has not heard of it yet
                // (looked at on the main thread, like [pause] and [resume]: Play may have come meanwhile)
                if (timeshiftPeriodSec > 0) scope.launch { if (paused) runCatching { subscription.setSpeed(0) } }
                subscription.dropOnSkip = flushOnSeek
                subscription.onSkipEvent = { e -> onSkipEvent?.invoke(e) }
                if (pendingSubEs >= 0) subscription.selectSubtitle(pendingSubEs)
                subscription.run(
                    onTs = { bytes ->
                        // should the queue fill up (libVLC not reading for a long time), we would
                        // rather wait — it is the same back pressure as before, just
                        // with an extra 256-block reserve
                        // M481: waits at most 10 s. Blocking is deliberate here (back
                        // pressure when libVLC is not reading), but once playback has stopped
                        // nobody drains the queue any more and the loop would hang forever.
                        if (discarding) return@run   // M715: paused without timeshift
                        if (bytes.isNotEmpty()) {
                            gotData = true   // M714
                            onDiag?.let { d ->   // M732 (audit R3): the A/V offset of the server's stream
                                val nowMs = System.currentTimeMillis()
                                if (lastDiagMs == 0L) lastDiagMs = nowMs - 50_000L   // the first line ~10 s in
                                if (nowMs - lastDiagMs >= 60_000L) {
                                    lastDiagMs = nowMs
                                    d("A/V pts offset (audio - video) ${subscription.avDeltaMs() ?: "?"} ms, pending ${subscription.pendingPackets()} pkts, buffer ${bufferTicks / 90} ms")
                                }
                            }
                            if (!sink(bytes)) {
                                throw java.io.IOException("TS queue did not drain")
                            }
                        }
                    },
                    onStatus = { shift, _, startPts, endPts ->
                        if (endPts > startPts) { bufferTicks = endPts - startPts; shiftTicks = shift.coerceAtLeast(0L) }
                    },
                    onSubtitles = { subs -> subtitleStreams = subs; onSubtitleStreams?.invoke(subs) },   // M771
                    onSubtitlePage = { page, targetMs -> onSubtitlePage?.invoke(page, targetMs) },
                    onTeletextAvailable = { a -> hasTeletext = a; onTeletextAvailable?.invoke(a) },   // M552
                    onVideoCodec = { c, h, f -> onVideoCodec?.invoke(c, h, f) },   // M722 / M730 / M758
                    onSourceInfo = { si -> onSourceInfo?.invoke(si) },   // M724
                    onSignal = { sg -> onSignal?.invoke(sg) },           // M724
                    onQueueStatus = { b, p, i, bytes ->                  // M757
                        val total = b + p + i
                        if (total > lastDropTotal) {
                            val nowMs = android.os.SystemClock.elapsedRealtime()
                            if (lastDropReportMs == 0L || nowMs - lastDropReportMs >= 30_000L) {
                                lastDropReportMs = nowMs
                                lastDropTotal = total
                                onServerDrops?.invoke("server dropped frames (queue full): B=$b P=$p I=$i, queued $bytes bytes")
                            }
                        }
                    },
                    onTeletext = { es, off, len, ms -> onTeletext?.invoke(es, off, len, ms) },   // M808: + the time
                    onTeletextSubLangs = { l -> teletextSubLangs = l },   // M808
                    onTeletextExtra = { es, off, len, ms -> onTeletextExtra?.invoke(es, off, len, ms) },   // MXT3
                    onSubsDiag = { msg -> onSubsDiag?.invoke(msg) },   // MXT3
                    // M714: no free tuner before the start -> end with the reason (the server would
                    // keep retrying silently and the player would wait on a black screen)
                    onSubStatus = { _, err ->
                        if (!gotData && err == "noFreeAdapter") { noTuner = true; throw NoTunerException() }
                    },
                    onStop = { err ->
                        if (err == "noFreeAdapter" || err == "subscriptionOverridden") noTuner = true
                    },
                    onWaitingForTuner = { _ -> onWaitingForTuner?.invoke() }   // M715
                )
            } catch (e: Throwable) {
                // cancellation / broken pipe / connection error
                // M692: the stream itself was refused because of the account's connection limit
                // (usually another device playing on the same account) — into the diagnostic log
                if (e is sk.tvhclient.shared.htsp.HtspConnLimitException) {
                    connLimited = true   // M694: the player shows the reason instead of reconnecting
                    sk.tvhclient.shared.htsp.HtspData.reportConnLimit(server)
                }
            } finally {
                sub = null
                runCatching { finish() }
            }
        }
    }

    /** Selection of the subtitle track sent into libVLC (esIndex; -1 = none). */
    fun selectSubtitle(esIndex: Int) {
        pendingSubEs = esIndex
        sub?.selectSubtitle(esIndex)
    }

    /** Paused by the player; a subscription made meanwhile starts paused (with timeshift). */
    @Volatile private var paused = false

    /** Pause of live playback (the server holds the buffer). */
    fun pause() {
        paused = true
        if (timeshiftPeriodSec <= 0) discarding = true   // M715: nothing holds the stream -> drop it
        val c = sub ?: return
        scope?.launch { runCatching { c.setSpeed(0) } }
    }

    /** Resume playback from the point of the pause (timeshift). */
    fun resume() {
        paused = false
        val c = sub ?: return
        scope?.launch { runCatching { c.setSpeed(100) } }
    }

    /** Relative seek within the buffer (seconds; negative = backwards). */
    fun skip(seconds: Int) {
        val c = sub ?: return
        if (flushOnSeek) {
            // the packets of the old position still waiting in the subscription are dropped
            // BEFORE they are muxed. What is already muxed (the queue, the pipe) is left to play:
            // dropping it would leave a hole in the timeline libVLC sees.
            c.dropOnSkip = true
            c.beginSkipDrop()
        }
        onSkipEvent?.invoke("sent ${seconds}s")
        scope?.launch { runCatching { c.skip(seconds) } }
    }

    /** Continuous jump ([skip]): drop the queued data of the old position (TimeshiftTuningPref.flushOnSeek). */
    @Volatile var flushOnSeek: Boolean = true
    /** Timing events of a jump for the diagnostic log (null = no logging). */
    var onSkipEvent: ((String) -> Unit)? = null

    fun stop() {
        stopped = true   // MXC5: a feed blocked on a full queue lets go now (offerUntilStopped)
        if (streamMarked) { streamMarked = false; sk.tvhclient.shared.htsp.HtspData.streamStopped() }   // M595
        // M732 (audit R17): no callbacks from a stopped feeder — a late subscriptionStart of the old
        // subscription could otherwise write the codec memo / source info of the NEXT channel
        onVideoCodec = null; onSourceInfo = null; onSignal = null; onSubtitleStreams = null; onDiag = null; onServerDrops = null; onSkipEvent = null
        onTeletextAvailable = null; onTeletext = null; onSubtitlePage = null; onWaitingForTuner = null
        onTeletextExtra = null; onSubsDiag = null   // MXT3
        job?.cancel()
        job = null
        // M481: terminate the writer thread WITHOUT blocking.
        //
        // Originally there was `tsQueue?.put(ByteArray(0))` here — put() on a full queue
        // WAITS. stop() meanwhile runs on the main thread (channel switch, opening
        // a recording, end of playback), so when the queue was full and the writer
        // thread hung on a full pipe, the main thread got stuck there and the app stopped
        // responding. offer() does not wait for room; the wake-up is handled by the interrupt.
        runCatching { tsQueue?.offer(ByteArray(0)) }
        runCatching { tsWriter?.interrupt() }
        runCatching { bridge?.close() }; bridge = null   // M754
        tsQueue = null
        tsWriter = null
        try { out?.close() } catch (_: Throwable) {}
        readPfd?.let { LateFdClose.close(it) }   // M759 (audit H5)
        try { writePfd?.close() } catch (_: Throwable) {}
        out = null
        readPfd = null
        writePfd = null
        // clean jump: the current pipe and those a jump replaced that libVLC has not released yet
        jumpPipe?.close(); jumpPipe = null
        while (true) { val r = retiring.poll() ?: break; r() }
        sub = null
        scope = null
    }

    private companion object {
        /** MXC5: one wait for room in the queue; [stop] is noticed within it. */
        const val OFFER_SLICE_MS = 200L
        /** M481: the longest wait for a libVLC that does not read. */
        const val OFFER_MAX_WAIT_MS = 10_000L
        /** MXC6: the pause between closing our connection after a connlimit refusal and the one retry. */
        const val REFUSAL_RETRY_DELAY_MS = 1_000L
    }
}
