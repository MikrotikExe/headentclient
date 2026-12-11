package sk.tvhclient.shared.htsp

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import sk.tvhclient.shared.monoSeconds

/**
 * M693: one live HTSP subscription on the shared [HtspSession] connection, remuxed into MPEG-TS.
 *
 * Until now every stream had its own HTSP connection with its own receive loop
 * (HtspClient.streamSubscribe). Like Kodi (pvr.hts), the stream now runs as a subscription on the
 * app's single connection: the session's reader hands this subscription its messages (muxpkt,
 * subscriptionStart/Stop, timeshiftStatus...) through [inbox] and [run] processes them — the logic is
 * the same as the former streamSubscribe loop (M162, M552, M659, M673). Tvheadend only re-launches
 * the same connection as a streaming one, so an account with a connection limit of 1 is no longer
 * refused when the app loads EPG, channels or recordings during playback.
 */
class HtspSubscription internal constructor(
    private val session: HtspSession,
    val subscriptionId: Int
) {
    /**
     * Messages from the session reader. M715: unlimited, the reader never waits; the number of
     * waiting media packets is bounded in [fromReader] (a muxpkt can carry a 100 kB key frame).
     */
    internal val inbox = Channel<Map<String, Any?>>(capacity = Channel.UNLIMITED)

    // M715: media packets waiting in [inbox] = pktIn - pktOut. Each counter has a single writer
    // (pktIn the session reader, pktOut [run]), so @Volatile is enough without atomics.
    @kotlin.concurrent.Volatile private var pktIn = 0L
    @kotlin.concurrent.Volatile private var pktOut = 0L
    /** M715: the stream has a video track (set by [run] on subscriptionStart). */
    @kotlin.concurrent.Volatile private var hasVideo = false
    /** M732 (audit R3): the muxer's audio-minus-video input pts offset in ms, null = unknown. */
    fun avDeltaMs(): Long? = muxer?.avDeltaMs()
    /** M732: media packets waiting for the pipe right now. */
    fun pendingPackets(): Long = pktIn - pktOut

    /** M732: when the first media packet arrived (epoch s), 0 = none yet — the session holds the EPG burst until the player has a buffer. */
    @kotlin.concurrent.Volatile internal var firstDataSec = 0L
        private set
    // reader-only state
    private var dropping = false
    private var dropSince = 0L

    /**
     * M715: called by the session reader for every message of this subscription; never waits.
     * Control messages (start/stop/status/queueStatus/signalStatus/timeshiftStatus) always go
     * through, in order. Media packets beyond [MAX_PENDING] waiting ones are dropped, and then
     * dropped until the backlog has halved and a video key frame arrives (so the decoder does not
     * get broken references); a stream without video, or after [RESYNC_MAX_SEC], resumes as soon
     * as there is room.
     */
    internal fun fromReader(m: Map<String, Any?>) {
        if (m["method"] == "muxpkt") {
            if (firstDataSec == 0L) firstDataSec = monoSeconds()
            val pending = pktIn - pktOut
            if (dropping) {
                val key = (m["frametype"] as? Long)?.toInt() == 'I'.code
                val late = monoSeconds() - dropSince >= RESYNC_MAX_SEC
                if (pending <= MAX_PENDING / 2 && (!hasVideo || key || late)) dropping = false else return
            } else if (pending >= MAX_PENDING) {
                dropping = true
                dropSince = monoSeconds()
                return
            }
            pktIn++
        }
        inbox.trySend(m)   // unlimited: fails only once the subscription has ended
    }

    /**
     * Drop the packets of the old position after [skip] (set by the player from the
     * "flush on seek" setting). [onSkipEvent] receives "confirmed", "timeout", "error" and
     * "first-data" (for the timing log); called on the [run] coroutine.
     */
    @kotlin.concurrent.Volatile var dropOnSkip = false
    var onSkipEvent: ((String) -> Unit)? = null
    @kotlin.concurrent.Volatile private var skipDropping = false
    @kotlin.concurrent.Volatile private var skipDropMark: kotlin.time.TimeMark? = null
    private var awaitKeyAfterSkip = false
    private var reportFirstAfterSkip = false
    private var videoEs = -1

    /**
     * Called right before [skip] (synchronously, so nothing of the old position slips
     * through): everything still waiting in the inbox belongs to the old position — it is dropped
     * until the server confirms the jump (its subscriptionSkip notification comes in order with the
     * packets, right before the data of the new position). No-op unless [dropOnSkip].
     */
    fun beginSkipDrop() {
        if (!dropOnSkip) return
        skipDropMark = kotlin.time.TimeSource.Monotonic.markNow()
        skipsRequested++
        skipDropping = true
    }

    /**
     * Jumps requested with dropping vs. confirmed by the server. With two jumps sent
     * before the first confirmation, the first confirmation must not end the dropping (the data
     * between the two would leak through). Each counter has a single writer: [skipsRequested] the
     * caller (main thread), [skipsConfirmed] the [run] loop.
     */
    @kotlin.concurrent.Volatile private var skipsRequested = 0L
    @kotlin.concurrent.Volatile private var skipsConfirmed = 0L

    /** A jump sent through [beginSkipDrop]/[beginCleanSkip] is not confirmed by the server yet. */
    val jumpPending: Boolean get() = skipsConfirmed < skipsRequested

    /**
     * The "clean jump": the player opens a NEW libVLC medium for the new position, so
     * the muxer starts afresh too (its own timeline from zero, PAT/PMT first). Everything of the old
     * position is dropped, whatever [dropOnSkip] says, and the new medium starts on a video key frame.
     * No timestamp rewriting across the jump at all — nothing can drift from one jump to the next.
     */
    fun beginCleanSkip() {
        subResetPending = true   // M804: the subtitle decoder starts afresh with the new position
        skipDropMark = kotlin.time.TimeSource.Monotonic.markNow()
        cleanSkipPending = true
        skipsRequested++
        skipDropping = true
    }
    @kotlin.concurrent.Volatile private var cleanSkipPending = false
    /** The stream list of the last subscriptionStart (to build a fresh muxer). */
    private var lastStreams: List<TsMuxer.Stream> = emptyList()

    private var muxer: TsMuxer? = null
    private val subDecoder = DvbSubtitleDecoder()
    @kotlin.concurrent.Volatile private var subDecodeEs = -1   // which ES is decoded into subtitles (-1 = none)

    /** Set the subtitle track that is to be decoded and rendered (esIndex; -1 = none).
     *  Subtitles are NOT sent to libVLC — we decode and render them ourselves. */
    fun selectSubtitle(esIndex: Int) {
        subDecodeEs = esIndex
        // M737 (audit R4): the decoder belongs to the run() loop — resetting it from the UI thread
        // raced with a decode in progress; the loop resets it before its next packet instead
        subResetPending = true
    }
    @kotlin.concurrent.Volatile private var subResetPending = false

    internal companion object {
        /** M715: ~5 s of packets of an HD channel; more is dropped (see [fromReader]). */
        const val MAX_PENDING = 512L
        const val RESYNC_MAX_SEC = 3L
        /** How long the old position is dropped at most when no confirmation comes. */
        const val SKIP_CONFIRM_TIMEOUT_MS = 2000L
        val VIDEO_TYPES = setOf("MPEG2VIDEO", "H264", "HEVC", "VP8", "VP9", "AV1", "MPEG4VIDEO", "THEORA")
        val TUNER_LOST = setOf("subscriptionOverridden", "noFreeAdapter")

        /** MXT3: the stream types logged by [subtitleStreamsDiag]. */
        private val SUB_TYPES = setOf("TELETEXT", "TEXTSUB", "DVBSUB")

        /**
         * MXT3: one diagnostic line about the teletext / subtitle streams of a subscriptionStart
         * ([streams] = its "streams" list): every field the server sent for them, so a device log
         * shows what arrives (page numbers, ids…). null = the channel has none.
         */
        fun subtitleStreamsDiag(streams: List<Any?>): String? {
            val parts = ArrayList<String>()
            for (it in streams) {
                val sm = it as? Map<*, *> ?: continue
                val typ = sm["type"] as? String ?: continue
                if (typ !in SUB_TYPES) continue
                val sb = StringBuilder()
                sb.append(typ).append(" idx=").append(sm["index"] ?: "?")
                val keys = sm.keys.mapNotNull { k -> k as? String }.filter { k -> k != "type" && k != "index" }.sorted()
                for (k in keys) {
                    val v = sm[k]
                    sb.append(' ').append(k).append('=').append(if (v is Htsmsg.Bin) "bin(${v.length})" else v.toString())
                }
                parts.add(sb.toString())
            }
            return if (parts.isEmpty()) null else parts.joinToString("; ")
        }

        /** MXT3: a TEXTSUB payload as a short single-line sample for the log (UTF-8, NUL and line breaks shown). */
        fun textSubSample(buf: ByteArray, off: Int, len: Int, max: Int = 120): String {
            val t = buf.decodeToString(off, off + len)
            val sb = StringBuilder()
            for (ch in t) {
                when {
                    ch == '\n' -> sb.append(" | ")
                    ch == '\u0000' -> sb.append("\\0")
                    ch < ' ' -> sb.append('?')
                    else -> sb.append(ch)
                }
                if (sb.length >= max) { sb.append('…'); break }
            }
            return sb.toString()
        }
    }

    /** subscriptionSpeed: 0 = pause, 100 = normal (positive FF, negative RW). */
    suspend fun setSpeed(speed: Int) {
        session.sendNoReply("subscriptionSpeed", mapOf(
            "subscriptionId" to subscriptionId.toLong(), "speed" to speed.toLong()))
    }

    /**
     * Relative seek within the buffer. Since we subscribe with 90khz=1, the server reads `time`
     * in 90 kHz ticks (htsp_server.c: skip.time = hs_90khz ? s64 : rescale). Negative =
     * backwards, positive = forwards. Without `absolute` => a relative seek.
     */
    suspend fun skip(seconds: Int) {
        val ticks = seconds.toLong() * 90000L
        session.sendNoReply("subscriptionSkip", mapOf(
            "subscriptionId" to subscriptionId.toLong(), "time" to ticks))
    }

    /**
     * Processes the subscription until subscriptionStop arrives, the connection dies (throws) or
     * the coroutine is cancelled. Always unsubscribes at the end.
     *
     * [onStatus]: M508-fix2 — the state of the timeshift buffer (`timeshiftStatus`, once per second):
     * [shift] = the CURRENT POSITION relative to live (0 = at live), [startPts]/[endPts] = the PTS of
     * the first and last frame in the buffer, all in 90 kHz ticks.
     */
    suspend fun run(
        onTs: suspend (ByteArray) -> Unit,
        onStatus: (shift: Long, full: Boolean, startPts: Long, endPts: Long) -> Unit = { _, _, _, _ -> },
        onStop: (String?) -> Unit = {},
        onSubtitles: (List<TsMuxer.SubtitleInfo>) -> Unit = {},
        onSubtitlePage: (DvbSubtitleDecoder.DecodedPage, Long) -> Unit = { _, _ -> },
        /** M552: the channel has a teletext track (from subscriptionStart). */
        onTeletextAvailable: (Boolean) -> Unit = {},
        /** M722: the type of the first video track (from subscriptionStart), e.g. "MPEG2VIDEO", and
         *  M730: its picture height in lines (0 = the server does not know it yet). */
        onVideoCodec: (codec: String, height: Int, fps: Int) -> Unit = { _, _, _ -> },
        /** M724: the source of the stream (subscriptionStart: sourceinfo + the tracks) for the info window. */
        onSourceInfo: (HtspSourceInfo) -> Unit = {},
        /** M724: signalStatus (about once a second) for the info window. */
        onSignal: (HtspSignal) -> Unit = {},
        /**
         * M552: the teletext PES payload (the TELETEXT track does not go to libVLC, the app decodes it).
         * M808: + when its content belongs on the screen, in ms on the player's timeline (as the
         * target time of [onSubtitlePage]); TeletextSubtitles.NO_TIME = unknown / a jump in progress.
         */
        onTeletext: (ByteArray, Int, Int, Long) -> Unit = { _, _, _, _ -> },   // M833: a slice (array, offset, length) + the time
        /**
         * M808: the languages of the channel's teletext subtitle pages (subscriptionStart: Tvheadend
         * announces every subtitle page of the PMT's teletext descriptor as a TEXTSUB stream).
         */
        onTeletextSubLangs: (List<String>) -> Unit = {},
        /** M714: subscriptionStatus — [status] text and [error] code (e.g. "noFreeAdapter"); both null = OK again. */
        onSubStatus: (status: String?, error: String?) -> Unit = { _, _ -> },
        /**
         * M715 (R3): a running stream lost its tuner (subscriptionStop "subscriptionOverridden" /
         * "noFreeAdapter" — a recording or a client with a higher priority took it). Tvheadend keeps
         * the subscription and starts it again once a tuner is free (subscriptions.c reschedule);
         * the subscription therefore waits instead of ending. [run] returns when the server starts
         * it again, so the caller opens a fresh stream (a new timeline for libVLC).
         */
        onWaitingForTuner: ((String?) -> Unit)? = null,
        /**
         * M757 (audit H2): queueStatus (about once a second) — the frames the SERVER has dropped for
         * this subscription so far (its queue was full: B first, then P, then everything) and the
         * bytes waiting in its queue.
         */
        onQueueStatus: (bDrops: Long, pDrops: Long, iDrops: Long, queuedBytes: Long) -> Unit = { _, _, _, _ -> },
        /**
         * MXT3: a TELETEXT stream other than the first one (the first goes to [onTeletext]) — the same
         * slice and time; the app reads only its subtitle pages (a broadcaster may carry them on a
         * separate teletext PID).
         */
        onTeletextExtra: (ByteArray, Int, Int, Long) -> Unit = { _, _, _, _ -> },
        /** MXT3: diagnostic lines about the teletext / subtitle streams (once per change of the stream list, first TEXTSUB packets). */
        onSubsDiag: (String) -> Unit = {}
    ) {
        var teletextEs = -1   // M552
        var teletextExtra: Set<Int> = emptySet()   // MXT3: the other TELETEXT streams
        var textSubEs: Set<Int> = emptySet()       // MXT3: TEXTSUB streams (logged, not shown yet)
        val textSubLogged = HashSet<Int>()         // MXT3: "first packet" logged (index), "first text" logged (-1 - index)
        var lastSubsDiag: String? = null
        var lastAvPts: Long? = null   // M808: the pts of the picture (sound on radio) muxed last
        var waitingForTuner = false   // M715
        try {
            while (true) {
                val m = try {
                    inbox.receive()
                } catch (e: ClosedReceiveChannelException) {
                    // the session was closed (connection lost) — the caller handles it like a broken stream
                    throw IllegalStateException("HTSP: connection closed")
                }
                when (m["method"] as? String) {
                    "subscriptionStart" -> {
                        // M715: the tuner is back after a takeover — end here, the caller starts afresh
                        if (waitingForTuner) return
                        @Suppress("UNCHECKED_CAST")
                        val sl = (m["streams"] as? List<Any?>) ?: emptyList()
                        val streams = sl.mapNotNull {
                            val sm = it as? Map<*, *> ?: return@mapNotNull null
                            val idx = (sm["index"] as? Long)?.toInt() ?: return@mapNotNull null
                            val typ = sm["type"] as? String ?: return@mapNotNull null
                            val lang = (sm["language"] as? String) ?: ""
                            val comp = (sm["composition_id"] as? Long)?.toInt() ?: 0
                            val anc = (sm["ancillary_id"] as? Long)?.toInt() ?: 0
                            val ch = (sm["channels"] as? Long)?.toInt() ?: 0
                            val sri = (sm["rate"] as? Long)?.toInt() ?: 0   // es_sri = sample-rate index
                            TsMuxer.Stream(idx, typ, lang, comp, anc, ch, sri)
                        }
                        // M552: teletext — the first track of type TELETEXT
                        val ttxAll = streams.filter { it.type == "TELETEXT" }.map { it.index }
                        teletextEs = ttxAll.firstOrNull() ?: -1
                        teletextExtra = ttxAll.drop(1).toSet()   // MXT3
                        textSubEs = streams.filter { it.type == "TEXTSUB" }.map { it.index }.toSet()
                        subtitleStreamsDiag(sl)?.let { d ->   // MXT3: once per stream list
                            if (d != lastSubsDiag) { lastSubsDiag = d; onSubsDiag("subscriptionStart: $d") }
                        }
                        hasVideo = streams.any { it.type in VIDEO_TYPES }   // M715
                        videoEs = streams.firstOrNull { it.type in VIDEO_TYPES }?.index ?: -1
                        onTeletextAvailable(teletextEs >= 0)
                        onTeletextSubLangs(streams.filter { it.type == "TEXTSUB" }.map { it.language })   // M808
                        streams.firstOrNull { it.type in VIDEO_TYPES }?.let { v ->   // M722 / M730
                            val vm = sl.firstOrNull { (it as? Map<*, *>)?.get("index") == v.index.toLong() } as? Map<*, *>
                            // M758: the frame duration (90 kHz ticks, we subscribe with 90khz=1) -> frames
                            // per second; 0 = unknown (the server has not measured it yet)
                            val dur = (vm?.get("duration") as? Long) ?: 0L
                            val fps = if (dur in 600L..9000L) ((90_000L + dur / 2) / dur).toInt() else 0
                            onVideoCodec(v.type, (vm?.get("height") as? Long)?.toInt() ?: 0, fps)
                        }
                        onSourceInfo(HtspSourceInfo.from(m, sl))   // M724
                        lastStreams = streams
                        val existing = muxer
                        if (existing == null) {
                            val mx = TsMuxer(streams)
                            muxer = mx
                            onSubtitles(mx.subtitleStreams())
                            if (mx.hasTracks()) onTs(mx.start())
                        } else {
                            // another subscriptionStart (e.g. after a seek) — keep a continuous
                            // timeline, just send PAT/PMT again; M732 (audit B2): with a different
                            // stream list (the service restarted with other tracks) the tracks are
                            // rebuilt first and the subtitle menu refreshed
                            if (existing.replaceStreams(streams)) onSubtitles(existing.subtitleStreams())
                            onTs(existing.start())
                        }
                    }
                    "muxpkt" -> {
                        pktOut++   // M715: every dequeued media packet, before any early continue
                        var mx = muxer ?: continue
                        val esBin = (m["payload"] as? Htsmsg.Bin) ?: continue   // M673: a slice without a copy
                        val streamIdx = (m["stream"] as? Long)?.toInt() ?: continue
                        val pts = m["pts"] as? Long
                        val dts = m["dts"] as? Long
                        if (streamIdx in textSubEs) {
                            // MXT3: Tvheadend's own decoding of a teletext subtitle page (UTF-8 text,
                            // empty = clear). Not shown yet — the first packet and the first text of
                            // each stream go to the log with their size and timing.
                            // M866: without the subtitle text itself — the log is written even with
                            // detailed logging off and the user may share it.
                            val empty = esBin.length <= 1
                            val key = if (empty) streamIdx else -1 - streamIdx
                            if (textSubLogged.add(key)) {
                                onSubsDiag("TEXTSUB idx=$streamIdx ${if (empty) "first packet" else "first text"}: len=${esBin.length} pts=$pts " +
                                    "duration=${m["duration"]}")
                            }
                            continue
                        }
                        if (streamIdx in teletextExtra) {   // MXT3: as below, for the subtitle pages only
                            val ttxMs = if (skipDropping || cleanSkipPending) {
                                lastAvPts = null
                                sk.tvhclient.shared.teletext.TeletextSubtitles.NO_TIME
                            } else {
                                sk.tvhclient.shared.teletext.TeletextSubtitles.targetMs(pts, lastAvPts, mx.timelineOriginPts())
                            }
                            onTeletextExtra(esBin.data, esBin.offset, esBin.length, ttxMs)
                            continue
                        }
                        if (streamIdx == teletextEs) {   // M552
                            // M808: the time for teletext subtitles; none while the old position of a
                            // jump is being dropped (as the DVB subtitles below, M804)
                            val ttxMs = if (skipDropping || cleanSkipPending) {
                                lastAvPts = null
                                sk.tvhclient.shared.teletext.TeletextSubtitles.NO_TIME
                            } else {
                                sk.tvhclient.shared.teletext.TeletextSubtitles.targetMs(pts, lastAvPts, mx.timelineOriginPts())
                            }
                            onTeletext(esBin.data, esBin.offset, esBin.length, ttxMs)   // M833: the slice, no copy
                            continue
                        }
                        if (streamIdx == subDecodeEs) {
                            // M804: subtitles of the old position are dropped with the rest of it, and
                            // nothing is decoded until the fresh muxer of a clean jump gives the new timeline
                            if (skipDropping || cleanSkipPending) continue
                            // the selected subtitle track: we decode and render it ourselves (it does not go to libVLC)
                            if (subResetPending) { subResetPending = false; subDecoder.reset() }
                            val page = if (pts != null) subDecoder.decode(pts, esBin.toByteArray()) else null
                            if (page != null) {
                                val origin = mx.timelineOriginPts()
                                val targetMs = if (origin != null) (page.pts - origin) / 90L else page.pts / 90L
                                onSubtitlePage(page, targetMs)
                            }
                            continue
                        }
                        val rap = ((m["frametype"] as? Long)?.toInt() ?: 0) == 'I'.code
                        // After a jump, drop the old position until the server confirms
                        // (fallback: after SKIP_CONFIRM_TIMEOUT_MS), then wait for a video key frame
                        if (skipDropping) {
                            val since = skipDropMark?.elapsedNow()?.inWholeMilliseconds ?: 0L
                            if (since < SKIP_CONFIRM_TIMEOUT_MS) continue
                            skipsConfirmed = skipsRequested   // give up waiting for the confirmations
                            skipDropping = false
                            awaitKeyAfterSkip = hasVideo
                            reportFirstAfterSkip = true
                            if (!cleanSkipPending) mx.markSkip(skipDropMark)
                            onSkipEvent?.invoke("timeout")
                        }
                        if (awaitKeyAfterSkip) {
                            val waited = skipDropMark?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
                            if ((streamIdx != videoEs || !rap) && waited < 2 * SKIP_CONFIRM_TIMEOUT_MS) continue
                            awaitKeyAfterSkip = false
                        }
                        if (cleanSkipPending) {
                            // the new medium: a fresh muxer, PAT/PMT first, timeline from this packet
                            cleanSkipPending = false
                            val fresh = TsMuxer(lastStreams)
                            muxer = fresh
                            mx = fresh
                            onTs(fresh.start())
                        }
                        if (reportFirstAfterSkip) { reportFirstAfterSkip = false; onSkipEvent?.invoke("first-data") }
                        if (pts != null && (streamIdx == videoEs || !hasVideo)) lastAvPts = pts   // M808
                        val ts = mx.mux(streamIdx, esBin.data, esBin.offset, esBin.length, pts, dts, rap)
                        if (ts.isNotEmpty()) onTs(ts)
                    }
                    "timeshiftStatus" -> {
                        val shift = (m["shift"] as? Long) ?: 0L
                        val full = ((m["full"] as? Long) ?: 0L) != 0L
                        // start/end are optional — when they are missing, the caller uses a fallback
                        val st = (m["start"] as? Long) ?: 0L
                        val en = (m["end"] as? Long) ?: 0L
                        onStatus(shift, full, st, en)
                    }
                    "subscriptionSkip" -> {
                        // The server performed (or refused) the jump; what follows is the
                        // new position. It seeks to a key frame itself, the wait for one is a safety net.
                        val failed = ((m["error"] as? Long) ?: 0L) != 0L
                        lastAvPts = null   // M808: the reference pts of the old position
                        val wasDropping = skipDropping
                        if (skipsConfirmed < skipsRequested) skipsConfirmed++
                        // still more jumps on the way -> keep dropping until the last one is confirmed
                        if (skipDropping && skipsConfirmed < skipsRequested) {
                            onSkipEvent?.invoke(if (failed) "error (more pending)" else "confirmed (more pending)")
                            continue
                        }
                        if (skipDropping) {
                            skipDropping = false
                            // a clean jump starts a new decoder: it needs a key frame even if the jump failed
                            awaitKeyAfterSkip = hasVideo && (!failed || cleanSkipPending)
                        }
                        // the gap since the jump was requested counts only when the old data was dropped
                        // (a clean jump gets a fresh muxer instead — no re-base)
                        if (!failed && !cleanSkipPending) muxer?.markSkip(if (wasDropping) skipDropMark else null)
                        reportFirstAfterSkip = true
                        onSkipEvent?.invoke(if (failed) "error" else "confirmed")
                    }
                    "queueStatus" -> {   // M757
                        onQueueStatus(
                            (m["Bdrops"] as? Long) ?: 0L, (m["Pdrops"] as? Long) ?: 0L,
                            (m["Idrops"] as? Long) ?: 0L, (m["bytes"] as? Long) ?: 0L)
                    }
                    "signalStatus" -> {   // M724
                        onSignal(HtspSignal(
                            status = m["feStatus"] as? String,
                            snr = (m["feSNR"] as? Long)?.toInt() ?: -1,
                            signal = (m["feSignal"] as? Long)?.toInt() ?: -1,
                            ber = (m["feBER"] as? Long)?.toInt() ?: -1,
                            unc = (m["feUNC"] as? Long)?.toInt() ?: -1
                        ))
                    }
                    "subscriptionStatus" -> {
                        // M714: sent while the server cannot start the subscription (SMT_NOSTART:
                        // no free tuner, scrambled, bad signal...) and when packets flow again
                        onSubStatus(m["status"] as? String, m["subscriptionError"] as? String)
                    }
                    "subscriptionStop" -> {
                        val err = m["subscriptionError"] as? String
                        // M715 (R3): a running stream whose tuner was taken — wait for the restart
                        if (onWaitingForTuner != null && muxer != null && err in TUNER_LOST) {
                            waitingForTuner = true
                            onWaitingForTuner(err)
                            continue
                        }
                        onStop(err)
                        return
                    }
                }
            }
        } finally {
            session.endSubscription(this)
        }
    }
}

/**
 * M724: what the server says about the stream's source in subscriptionStart (`sourceinfo`, htsp.c)
 * and the first video / audio track — shown in the player's info window ("Stream" section).
 */
data class HtspSourceInfo(
    val adapter: String?,
    val network: String?,
    val mux: String?,
    val provider: String?,
    val service: String?,
    val satpos: String?,
    val videoType: String?,
    val width: Int,
    val height: Int,
    val audioType: String?,
    val audioChannels: Int,
    val audioRate: Int
) {
    companion object {
        /** HTSP `rate` of an audio track is the MPEG sample-rate index (es_sri). */
        private val SRI = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

        fun from(m: Map<String, Any?>, streams: List<Any?>): HtspSourceInfo {
            val si = m["sourceinfo"] as? Map<*, *>
            fun s(k: String) = (si?.get(k) as? String)?.takeIf { it.isNotBlank() }
            val maps = streams.mapNotNull { it as? Map<*, *> }
            val v = maps.firstOrNull { (it["type"] as? String) in HtspSubscription.VIDEO_TYPES }
            val a = maps.firstOrNull { (it["type"] as? String) in AUDIO_TYPES }
            val sri = (a?.get("rate") as? Long)?.toInt() ?: -1
            return HtspSourceInfo(
                adapter = s("adapter"), network = s("network"), mux = s("mux"),
                provider = s("provider"), service = s("service"), satpos = s("satpos"),
                videoType = v?.get("type") as? String,
                width = (v?.get("width") as? Long)?.toInt() ?: 0,
                height = (v?.get("height") as? Long)?.toInt() ?: 0,
                audioType = a?.get("type") as? String,
                audioChannels = (a?.get("channels") as? Long)?.toInt() ?: 0,
                audioRate = if (sri in SRI.indices) SRI[sri] else 0
            )
        }

        val AUDIO_TYPES = setOf("MPEG2AUDIO", "AC3", "EAC3", "AAC", "AAC-LATM", "VORBIS", "OPUS", "AC4")
    }
}

/** M724: HTSP signalStatus. [snr] and [signal] are relative 0..65535 (as Kodi shows them, in %), -1 = unknown. */
data class HtspSignal(val status: String?, val snr: Int, val signal: Int, val ber: Int, val unc: Int)
