package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import sk.tvhclient.shared.model.TvhServer
import sk.tvhclient.shared.stream.StreamUrlBuilder
import sk.tvhclient.shared.teletext.TeletextDecoder
import sk.tvhclient.shared.teletext.TeletextSubtitles
import sk.tvhclient.shared.teletext.TeletextTsTap
import java.util.concurrent.TimeUnit

/**
 * M552 — teletext of the current live channel: one decoder, two data sources.
 *
 *  - HTSP: HtspTsFeeder feeds the PES payload of the TELETEXT track via [feedHtsp]
 *    (it flows the whole time the channel is playing — pages are collected even when teletext is not
 *    open, so after opening most of them are available immediately).
 *  - HTTP: the TS goes straight into libVLC, we cannot get at the data. So when teletext
 *    is opened we open a second connection to the same channel (the pass profile,
 *    so the server does not drop the teletext PID) and [TeletextTsTap] extracts only the
 *    teletext from it. The connection lives as long as teletext is open (+ a short run-out).
 *  - M713: HTTP live played through HttpTsFeeder — the teletext is read from the player's own
 *    stream ([attachFeeder]), no second connection. If the side branch is refused because of the
 *    account's connection limit, the player restarts the channel through the feeder.
 *
 *  - M808: teletext subtitles (HTSP only) — the subtitle pages found in the stream (header bit C6)
 *    are listed in [subPagesState]; the one chosen with [selectSubPage] is handed to [onSubCue]
 *    every time it changes, with the time it belongs to on the player's timeline.
 *
 * State for the UI: [availableState] (the channel has teletext), [pageVersion] (grows with
 * every received page — Compose redraws), [httpNoTeletext] (HTTP: the PMT was
 * read, the teletext PID is missing).
 */
class TeletextSession(private val ctx: Context) {

    val decoder = TeletextDecoder().also { it.now = { System.currentTimeMillis() } }

    val availableState = mutableStateOf(false)
    val pageVersion = mutableStateOf(0)
    val httpNoTeletext = mutableStateOf(false)

    /** M829: the teletext overlay is on the screen (set by TeletextController) — only then is every page announced. */
    @Volatile private var overlayOpen = false

    /** M829: the overlay opened / closed (main thread). Opening redraws once with the pages collected so far. */
    fun setOverlayOpen(open: Boolean) {
        overlayOpen = open
        if (open) pageVersion.value++
    }

    private var httpJob: Job? = null
    private var mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * MXT3: the TELETEXT tracks after the first one (HTSP) — only their subtitle pages are used, and
     * only those the first track does not carry (the page view keeps showing the first track).
     */
    private val extraDecoder = TeletextDecoder().also { it.now = { System.currentTimeMillis() } }
    /** MXT3: subtitle pages seen on the first track; the extra tracks' copies of them are ignored (decoder thread). */
    @Volatile private var primarySubPages: Set<Int> = emptySet()

    init {
        decoder.onPageUpdated = { _ ->
            // M567 (audit): the diagnostic log of the first page was removed — in normal operation
            // it only filled up the diagnostic record on every channel
            // M829: pages arrive the whole time the channel plays; the main thread is woken only
            // while somebody draws them (the overlay) or the channel is not yet known to have teletext
            if (overlayOpen || !availableState.value) {
                mainHandler.post { pageVersion.value++ ; if (!availableState.value) availableState.value = true }
            }
        }
        decoder.onSubtitlePage = { pg -> onSubtitlePage(pg, false) }   // M808
        extraDecoder.onSubtitlePage = { pg -> onSubtitlePage(pg, true) }   // MXT3
    }

    // ---- M808: teletext subtitles ----

    /** The subtitle pages seen on this channel so far (hex page numbers, 0x888 first) — for the subtitle menu. */
    val subPagesState = mutableStateOf<List<Int>>(emptyList())
    /** Called on the main thread when [subPagesState] has grown (the automatic subtitle choice runs again). */
    var onSubPagesChanged: (() -> Unit)? = null
    /** A cue of the selected page (decoder thread): what to show and when (ms on the player's timeline). */
    @Volatile var onSubCue: ((TeletextSubtitles.Cue, Long) -> Unit)? = null

    /** The page shown as subtitles, -1 = none. */
    @Volatile var subPage: Int = -1
        private set
    @Volatile private var seenSubPages: Set<Int> = emptySet()
    /** Grows with every [reset] — a page list posted for the previous channel is dropped. */
    @Volatile private var subGen = 0
    /** The time of the packet being decoded (set by [feedHtsp]); NO_TIME = do not show (HTTP, a timeshift jump). */
    @Volatile private var feedMs = TeletextSubtitles.NO_TIME
    private var lastCueEmpty = false   // decoder thread

    /** Which subtitle page to show (hex number, e.g. 0x888); -1 = none. */
    fun selectSubPage(page: Int) {
        subPage = page
        lastCueEmpty = false
    }

    private fun onSubtitlePage(pg: TeletextDecoder.Page, extra: Boolean) {
        val n = pg.number
        if (!TeletextSubtitles.isSubtitlePageNumber(n)) return
        if (!extra) {
            if (n !in primarySubPages) primarySubPages = primarySubPages + n
        } else if (n in primarySubPages) {
            return
        }
        if (n !in seenSubPages) {
            // MXT3: which track a subtitle page came from (diagnostics: "page 888 never arrived")
            CrashLogger.info(ctx, "Subs", "teletext subtitle page ${TeletextSubtitles.pageLabel(n)} found on the ${if (extra) "second (or later)" else "first"} TELETEXT track")
            val all = seenSubPages + n
            seenSubPages = all
            val list = TeletextSubtitles.sortPages(all)
            val gen = subGen
            mainHandler.post {
                if (gen != subGen) return@post
                subPagesState.value = list
                onSubPagesChanged?.invoke()
            }
        }
        if (n != subPage) return
        val ms = feedMs
        if (ms == TeletextSubtitles.NO_TIME) return
        val cue = TeletextSubtitles.extract(pg)
        // an idle subtitle page is repeated empty all the time — one "clear" is enough
        if (cue.isEmpty && lastCueEmpty) return
        lastCueEmpty = cue.isEmpty
        onSubCue?.invoke(cue, ms)
    }

    /** New channel / stop: discard the pages and the HTTP side branch. */
    fun reset() {
        stopHttp()
        detachFeeder()   // M713
        // M808: the next channel starts without teletext subtitles
        subGen++
        subPage = -1
        seenSubPages = emptySet()
        primarySubPages = emptySet()   // MXT3
        extraDecoder.clear()
        feedMs = TeletextSubtitles.NO_TIME
        subPagesState.value = emptyList()
        decoder.clear()
        availableState.value = false
        httpNoTeletext.value = false
        pageVersion.value++
    }

    // ---- HTSP ----

    fun setHtspAvailable(a: Boolean) { mainHandler.post { availableState.value = a } }

    /** M808: [targetMs] = when this packet's content belongs on the screen (ms on the player's timeline, NO_TIME = unknown). */
    fun feedHtsp(payload: ByteArray, off: Int, len: Int, targetMs: Long = TeletextSubtitles.NO_TIME) {   // M833: a slice
        feedMs = targetMs
        decoder.feedPes(payload, off, len)
    }

    /** MXT3: a TELETEXT track other than the first — fed to [extraDecoder] for its subtitle pages. */
    fun feedHtspExtra(payload: ByteArray, off: Int, len: Int, targetMs: Long = TeletextSubtitles.NO_TIME) {
        feedMs = targetMs
        extraDecoder.feedPes(payload, off, len)
    }

    // ---- HTTP: the player's own stream (M713) ----

    private var mainFeeder: HttpTsFeeder? = null
    /** 0 = PMT not read yet, 1 = the main stream carries teletext, -1 = unusable (no PMT / no teletext PID). */
    @Volatile private var mainState = 0
    /** The main stream's PMT was read and has no teletext PID (it may still be a profile that drops it). */
    @Volatile private var mainPmtWithoutTtx = false

    /** M713: the main stream stopped being usable for teletext (main thread) — the controller opens the side branch if teletext is open. */
    var onMainTapGaveUp: (() -> Unit)? = null
    /** M713: the side branch was refused because of the account's connection limit (main thread; the channel uuid). */
    var onSideBranchConnLimit: ((String) -> Unit)? = null

    /** The live stream plays through [HttpTsFeeder]: teletext is read from it (also while the overlay is closed, as with HTSP). */
    val mainTapUsable: Boolean get() = mainFeeder != null && mainState >= 0

    /**
     * M713: live HTTP played through the feeder — the teletext is read from the same data, so no
     * second connection is needed (an account with a connection limit of 1 refuses it with a late 405).
     */
    fun attachFeeder(feeder: HttpTsFeeder) {
        detachFeeder()
        val tap = TeletextTsTap(decoder)
        var total = 0L
        mainState = 0
        mainPmtWithoutTtx = false
        mainFeeder = feeder
        feeder.onData = { b, o, n ->
            tap.feed(b, o, n)
            total += n
            if (tap.pmtSeen) {
                if (tap.teletextPid >= 0) {
                    mainState = 1
                } else {
                    mainPmtWithoutTtx = true
                    giveUpMain(feeder, "main stream: no teletext PID in PMT")
                }
            } else if (total > 4L * 1024 * 1024) {
                giveUpMain(feeder, "main stream: no PMT in 4 MB")
            }
        }
    }

    private fun giveUpMain(feeder: HttpTsFeeder, why: String) {
        feeder.onData = null
        if (mainFeeder !== feeder || mainState < 0) return
        mainState = -1
        CrashLogger.report(ctx, "Teletext", why)
        mainHandler.post { if (mainFeeder === feeder) onMainTapGaveUp?.invoke() }
    }

    fun detachFeeder() {
        mainFeeder?.onData = null
        mainFeeder = null
        mainState = 0
        mainPmtWithoutTtx = false
    }

    // ---- HTTP: side branch ----

    val httpRunning: Boolean get() = httpJob?.isActive == true

    /**
     * Opens a side branch onto the channel's live HTTP stream and reads only teletext from it.
     * Call it when teletext is opened in HTTP mode; [stopHttp] on close.
     */
    fun startHttp(server: TvhServer, channelUuid: String, scope: CoroutineScope) {
        if (httpRunning) return
        httpNoTeletext.value = false
        val url = StreamUrlBuilder.liveUrlNoCreds(server, channelUuid, "pass", null, htsp = false)
        val builder = TvhOkHttp.authBuilder(server)   // M762
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
        val ok = builder.build()
        val tap = TeletextTsTap(decoder)
        httpJob = scope.launch(Dispatchers.IO) {
            try {
                val sentAt = android.os.SystemClock.elapsedRealtime()
                val c = ok.newCall(Request.Builder().url(url).build())
                httpCall = c
                c.execute().use { resp ->
                    // M713: the account's connection limit (the player's stream holds the only slot)
                    if (HttpTsFeeder.isConnLimitResponse(resp.code, android.os.SystemClock.elapsedRealtime() - sentAt)) {
                        CrashLogger.report(ctx, "Teletext", "http tap refused: connection limit")
                        if (mainPmtWithoutTtx) mainHandler.post { httpNoTeletext.value = true }
                        else mainHandler.post { onSideBranchConnLimit?.invoke(channelUuid) }
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        CrashLogger.report(ctx, "Teletext", "http tap failed: HTTP ${resp.code}")
                        return@use
                    }
                    val src = resp.body?.byteStream() ?: return@use
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (isActive) {
                        val n = src.read(buf)
                        if (n < 0) break
                        total += n
                        tap.feed(buf, 0, n)
                        // the PMT was read and teletext is not in it -> the channel does not broadcast teletext
                        if (tap.pmtSeen && tap.teletextPid < 0) {
                            mainHandler.post { httpNoTeletext.value = true }
                            CrashLogger.report(ctx, "Teletext", "http tap: no teletext PID in PMT")
                            break
                        }
                        // if we have been running for a long time without a PMT (not TS?), finish
                        if (!tap.pmtSeen && total > 4L * 1024 * 1024) {
                            CrashLogger.report(ctx, "Teletext", "http tap: no PMT in 4 MB, giving up")
                            break
                        }
                    }
                }
            } catch (e: Throwable) {
                if (isActive) CrashLogger.report(ctx, "Teletext", e)
            }
        }
    }

    fun stopHttp() {
        runCatching { httpCall?.cancel() }   // M739: a blocking read is not ended by cancelling the coroutine
        httpCall = null
        httpJob?.cancel()
        httpJob = null
    }
    @Volatile private var httpCall: okhttp3.Call? = null
}
