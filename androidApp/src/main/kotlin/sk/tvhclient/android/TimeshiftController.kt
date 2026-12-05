package sk.tvhclient.android

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * M262 / M492 / M508 / M647: HTSP timeshift (pause and jumps behind live), extracted from PlayerActivity.
 *
 * Holds the offset behind live ([offsetMs], growing during a pause at 1 s/s via a ticker), whether timeshift
 * is "engaged" ([engaged], the first pause) and the accumulated jump, which is sent to the server only after
 * the tapping settles (350 ms) as a single relative subscriptionSkip — we return to live
 * by jumping forward, not with subscriptionLive or a restart (the same buffer is kept).
 * Buffer depth: the real one from the server (timeshiftStatus end−start, M508-fix2), otherwise wall-clock.
 */
internal class TimeshiftController(
    private val scope: CoroutineScope,
    private val feeder: () -> HtspTsFeeder?,
    private val onResumePlayback: () -> Unit,
    private val onSeekSpinner: () -> Unit,
    /** Performs the relative jump (seconds): the clean jump or the feeder's skip (null = the feeder's skip). */
    private val jump: ((Int) -> Unit)? = null
) {
    val offsetMs = mutableStateOf(0L)
    val engaged = mutableStateOf(false)
    /** Buffer depth as Compose state (refreshed every second while engaged) — the seek bar of the
     *  timeshift navigation mode follows the growing buffer without waiting for another recomposition. */
    val bufferMs = mutableStateOf(0L)
    private var bufferJob: Job? = null

    private var accumMs = 0L
    private var pauseStartedAt = 0L
    private var startedAt = 0L
    private var pendingSkipMs = 0L
    private var skipFlushJob: Job? = null
    private var tickerJob: Job? = null
    private var syncJob: Job? = null
    /** When the last jump was sent (ms) — the server's offset is not trusted for a moment after it. */
    private var lastJumpAt = 0L
    /** The pending jump goes to an edge of the buffer: [EDGE_START], [EDGE_LIVE] or 0. */
    private var pendingEdge = 0

    private companion object {
        const val EDGE_START = -1
        const val EDGE_LIVE = 1
        /** A target this close to the start of the buffer means "the start". */
        const val START_SNAP_MS = 1500L
        /**
         * A jump to an edge goes this much further: past the start the server lands exactly on the
         * first key frame of the buffer, past the end it returns to live (timeshift_reader.c), while
         * a jump computed from our estimate could stop a few seconds short.
         */
        const val EDGE_OVERSHOOT_S = 30
        /** No resync with the server's offset for this long after a jump was sent. */
        const val SYNC_GUARD_MS = 4000L
        /** Differences below this are left alone (the indicator would flicker by a second). */
        const val SYNC_MIN_DIFF_MS = 1500L
        const val MAX_REWIND_MS = 3600_000L
    }

    /** The first pause "engages" timeshift; returns true if it was the first (the caller re-anchors the focus). */
    fun onPaused(): Boolean {
        // with "On-demand" timeshift the first pause is the moment the server really starts building the buffer
        if (startedAt <= 0L) startedAt = System.currentTimeMillis()
        val first = !engaged.value
        engaged.value = true
        pauseStartedAt = System.currentTimeMillis()
        startTicker()
        startSync()
        startBufferTicker()
        return first
    }

    /**
     * Timeshift engaged right from the start of a live channel (TimeshiftTuningPref.autoStart), so
     * one can go back without pausing first. The depth comes from the server's timeshiftStatus only:
     * with "On-demand" set on the server the buffer does not exist before a pause, and a wall-clock
     * estimate would let the user seek into the void (M508-fix2) — so [startedAt] stays unset here.
     */
    fun engageAtStart() {
        engaged.value = true
        startSync()
        startBufferTicker()
    }

    /**
     * Every second, the offset behind live is corrected with the server's real one (timeshiftStatus
     * `shift`). Our offset is an estimate (wall-clock pauses, jumps that land on a key frame, whole
     * seconds), and the error added up over jumps: a jump "to the start" stopped a few seconds after it.
     */
    private fun startSync() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            while (true) {
                delay(1000)
                syncFromServer()
            }
        }
    }

    private fun syncFromServer() {
        // during a pause the indicator runs on its own ticker; a jump being prepared or performed
        // makes the server's value stale for a moment
        if (pauseStartedAt > 0L || pendingSkipMs != 0L || skipFlushJob?.isActive == true) return
        if (System.currentTimeMillis() - lastJumpAt < SYNC_GUARD_MS) return
        val f = feeder() ?: return
        if (f.jumpPending()) return
        val shift = f.shiftTicks
        if (shift < 0L) return   // the server does not report it (older TVH, radio)
        val shiftMs = shift / 90L
        if (kotlin.math.abs(shiftMs - accumMs) < SYNC_MIN_DIFF_MS) return
        accumMs = shiftMs
        offsetMs.value = shiftMs
    }

    private fun startBufferTicker() {
        if (bufferJob?.isActive == true) return
        bufferJob = scope.launch {
            while (true) {
                bufferMs.value = maxRewindMs()
                delay(1000)
            }
        }
    }

    fun onResumed() {
        if (pauseStartedAt > 0L) {
            accumMs += System.currentTimeMillis() - pauseStartedAt
            pauseStartedAt = 0L
        }
        stopTicker()
        offsetMs.value = accumMs
    }

    /** During a pause the offset behind live grows (1 s/s); updates the indicator every second. */
    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (true) {
                val extra = if (pauseStartedAt > 0L) System.currentTimeMillis() - pauseStartedAt else 0L
                offsetMs.value = accumMs + extra
                delay(1000)
            }
        }
    }

    fun stopTicker() { tickerJob?.cancel(); tickerJob = null }

    /** Deliver the accumulated jump immediately (before pause/play, so the server stays consistent). */
    fun flushNow() { skipFlushJob?.cancel(); flushSkip() }

    /** A new live start (a fresh subscription = live) -> reset timeshift. */
    fun reset() {
        stopTicker()
        syncJob?.cancel(); syncJob = null
        bufferJob?.cancel(); bufferJob = null
        bufferMs.value = 0L
        skipFlushJob?.cancel(); skipFlushJob = null
        pendingSkipMs = 0L
        pendingEdge = 0
        lastJumpAt = 0L
        accumMs = 0L
        pauseStartedAt = 0L
        startedAt = 0L   // a new channel = a new buffer from zero
        engaged.value = false
        offsetMs.value = 0L
    }

    /**
     * How far back it is possible to seek. The REAL buffer length reported by the server takes
     * precedence (M508-fix2); wall-clock is the backup for older TVH / radio (it does not send timeshift info).
     */
    fun maxRewindMs(): Long {
        val fromServer = (feeder()?.bufferTicks ?: 0L) / 90L   // 90 kHz -> ms
        if (fromServer > 0L) return fromServer.coerceAtMost(MAX_REWIND_MS)
        if (startedAt <= 0L) return 0L
        return (System.currentTimeMillis() - startedAt).coerceAtMost(MAX_REWIND_MS)
    }

    /** Which edge of the buffer [wantMs] (behind live, not clamped yet) reaches, if any. */
    private fun edgeOf(wantMs: Long, maxMs: Long): Int = when {
        wantMs <= 0L -> EDGE_LIVE
        // only with the server's real depth (not the wall-clock fallback, not capped at 1 h)
        (feeder()?.bufferTicks ?: 0L) > 0L && maxMs < MAX_REWIND_MS && wantMs >= maxMs - START_SNAP_MS -> EDGE_START
        else -> 0
    }

    /** A relative jump in timeshift (seconds; negative = backwards). Updates the indicator too. */
    fun skip(seconds: Int) {
        // if paused, start playback after the jump (so the result of the jump is visible)
        if (pauseStartedAt > 0L) {
            accumMs += System.currentTimeMillis() - pauseStartedAt
            pauseStartedAt = 0L
            stopTicker()
            onResumePlayback()
        }
        // target position behind live, clamped to <0 .. buffer depth>
        val max = maxRewindMs()
        val want = accumMs - seconds.toLong() * 1000L
        val target = want.coerceIn(0L, max)
        val deltaMs = target - accumMs
        if (deltaMs == 0L) return                   // nowhere to go (start of the buffer or live)
        pendingEdge = edgeOf(want, max)
        accumMs = target
        offsetMs.value = accumMs
        // the indicator reacts immediately, but send the real jump only once the tapping stops —
        // several jumps in a row otherwise force libVLC to keep resynchronising (it stutters)
        pendingSkipMs += deltaMs
        skipFlushJob?.cancel()
        skipFlushJob = scope.launch {
            delay(350)
            flushSkip()
        }
    }

    /**
     * Timeshift navigation mode: jump to an absolute position behind live ([targetMs], 0 = live)
     * chosen with the seek cursor of the overlay. The overlay already waited for the user to stop
     * pressing, so the jump is sent at once (no extra 350 ms debounce).
     */
    fun seekToOffset(targetMs: Long) {
        if (pauseStartedAt > 0L) {
            accumMs += System.currentTimeMillis() - pauseStartedAt
            pauseStartedAt = 0L
            stopTicker()
            onResumePlayback()
        }
        val max = maxRewindMs().coerceAtLeast(0L)
        val target = targetMs.coerceIn(0L, max)
        val deltaMs = target - accumMs
        if (deltaMs == 0L) { offsetMs.value = accumMs; return }
        // the cursor stopped at the start (its limit was the depth at the last press) or at live
        pendingEdge = edgeOf(targetMs, max)
        accumMs = target
        offsetMs.value = accumMs
        pendingSkipMs += deltaMs
        skipFlushJob?.cancel(); skipFlushJob = null
        flushSkip()
    }

    private fun flushSkip() {
        val net = pendingSkipMs
        pendingSkipMs = 0L
        val edge = pendingEdge
        pendingEdge = 0
        if (net != 0L) {
            var sec = (-net / 1000L).toInt()   // backwards => negative, forwards => positive
            // to an edge: go past it, the server stops exactly there
            if (edge == EDGE_START) sec -= EDGE_OVERSHOOT_S
            else if (edge == EDGE_LIVE) sec += EDGE_OVERSHOOT_S
            lastJumpAt = System.currentTimeMillis()
            if (jump != null) jump.invoke(sec) else feeder()?.skip(sec)
            onSeekSpinner()
        }
    }

    fun destroy() { stopTicker(); skipFlushJob?.cancel(); syncJob?.cancel(); bufferJob?.cancel() }
}
