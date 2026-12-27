package sk.tvhclient.android

import android.view.KeyEvent
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * M327 / M328 / M642: modern TV overlay (channel cards + control bar) and its
 * "More" menu — state and keys, split out of PlayerActivity. Drawing is done by ModernTvOverlay
 * and ModernMoreMenu in PlayerUi; only signals (poke/exec) and indices come here.
 *
 * Default: two rows, [ROW_CARDS] (the channel cards, focused on open) and [ROW_BAR] (the control
 * bar with channel prev/next and the ±30 s timeshift jumps).
 *
 * Timeshift navigation mode ([navMode], TimeshiftTuningPref.navMode) — three rows, from the top:
 *  - [ROW_CARDS]: the channel cards. Shown ONLY while this row is focused (one goes up to it from
 *    the seek bar); left/right browse, OK switches channel. Going down hides the cards again.
 *  - [ROW_SEEK]: the timeshift seek bar (only when timeshift is available). Left/right move a
 *    cursor through the buffer at once; the real jump is sent [TimeshiftTuningPref.commitDelayMs]
 *    after the last press (one jump per series of presses), or at once with OK.
 *  - [ROW_BAR]: the control bar, without channel prev/next and ±30 s. The overlay opens here, on play/pause.
 * Up/down/left/right never switch channel; only OK on a card (and CH+/CH-) does.
 *
 * [live] supplies the channel count and the current index; [seekable] = a DVR recording (no zapping).
 */
internal class ModernOverlayController(
    private val live: LiveSession,
    private val scope: CoroutineScope,
    private val seekable: () -> Boolean,
    private val timeshiftEngaged: () -> Boolean,
    /** Timeshift navigation mode (TimeshiftTuningPref.navMode); off = the original two-row overlay. */
    private val navMode: () -> Boolean,
    /** Timeshift seeking is possible right now (live HTSP with timeshift engaged). */
    private val seekAvailable: () -> Boolean,
    /** Current position behind live (ms, 0 = live). */
    private val tsOffsetMs: () -> Long,
    /** How far back one can go (ms). */
    private val tsMaxMs: () -> Long,
    private val stepSec: () -> Int,
    private val commitDelayMs: () -> Long,
    private val profileSwitchAvailable: () -> Boolean,
    private val dvrRecordVisible: () -> Boolean,
    private val teletextVisible: () -> Boolean,
    private val actions: Actions
) {
    interface Actions {
        fun hideZapBar()
        fun togglePlayPause()
        fun timeshiftSkip(seconds: Int)
        /** Jump to a position behind live (ms, 0 = live). */
        fun timeshiftSeekTo(offsetMs: Long)
        /** A key that starts a jump was pressed (timing log). */
        fun seekKeyPressed(what: String)
        fun switchLive(dir: Int)
        fun openChannelList()
        fun openSleepMenu()
        fun toggleInfo()
        fun openProfileMenu()
        fun toggleRecordCurrent()
        fun openTeletext()
        /** Holding OK in the overlay = the focused channel's menu (M338). The activity sets okLongFired. */
        fun openChannelContextMenu(cardIndex: Int)
    }

    companion object {
        const val ROW_CARDS = 0
        const val ROW_SEEK = 1
        const val ROW_BAR = 2
    }

    val visible = mutableStateOf(false)
    val row = mutableStateOf(ROW_BAR)
    val card = mutableStateOf(0)
    val strip = mutableStateOf(0)
    val poke = mutableStateOf(0)
    val exec = mutableStateOf(0)     // signal for the composable
    val execId = mutableStateOf("")
    /** Timeshift navigation mode: target position of the seek cursor (ms behind live) while navigating, null = none. */
    val seekCursorMs = mutableStateOf<Long?>(null)
    private var commitJob: Job? = null
    // OK from playback: we open the overlay only on OK-UP, so it does not flash when OK is held (M328)
    private var okPending = false

    // The bar's "More" menu (M327): less used items — headroom for longer translations
    val moreVisible = mutableStateOf(false)
    val moreIdx = mutableStateOf(0)

    val isOpen: Boolean get() = visible.value
    val isMoreOpen: Boolean get() = moreVisible.value

    /** Items of the overlay's control bar (transport in the middle; seeking only with timeshift).
     *  Timeshift navigation mode: no channel prev/next and no ±30 s buttons — channels are switched
     *  from the cards, the buffer is browsed on the seek bar. */
    fun stripIds(): List<String> = buildList {
        add("epg"); add("audio")
        val nav = navMode()
        // channel switching straight from the bar (M323) — only on live with several channels
        val zap = !nav && !seekable() && live.uuids.size > 1
        if (zap) add("chprev")
        if (!nav && timeshiftEngaged()) add("tsrew")
        add("play")
        if (!nav && timeshiftEngaged()) add("tsff")
        if (zap) add("chnext")
        add("subs"); add("more")
    }

    /** Issue #120: the focused button of the bar, to be found again ([focusStrip]) once [stripIds] has changed. */
    fun focusedStripId(): String? = stripIds().getOrNull(strip.value)

    /** Focuses the button [id] of the bar, play/pause when it is gone. */
    fun focusStrip(id: String?) {
        val ids = stripIds()
        strip.value = ids.indexOf(if (id in ids) id else "play").coerceAtLeast(0)
    }

    // M383: "profile" is added only when the switcher is available (HTTP live)
    fun moreIds(): List<String> = buildList {
        add("list"); add("sleep"); add("info")
        add("clock")   // M875: the corner clock on / off
        if (profileSwitchAvailable()) add("profile")
        if (dvrRecordVisible()) add("rec")   // M490
        if (teletextVisible()) add("teletext")   // M553
    }

    fun moreActivate() {
        val id = moreIds().getOrNull(moreIdx.value) ?: return
        moreVisible.value = false
        when (id) {
            "list" -> { close(); actions.openChannelList() }
            "sleep" -> { close(); actions.openSleepMenu() }
            "info" -> { close(); actions.toggleInfo() }
            "clock" -> { close(); PlayerClockPref.toggle(sk.tvhclient.shared.storage.AppContextHolder.context) }   // M875
            "profile" -> { close(); actions.openProfileMenu() }
            "rec" -> { close(); actions.toggleRecordCurrent() }   // M490
            "teletext" -> actions.openTeletext()   // M553
        }
    }

    fun morePick(i: Int) { moreIdx.value = i; moreActivate() }
    fun moreDismiss() { moreVisible.value = false }

    /** Opens on the cards; in the timeshift navigation mode on the control bar with play/pause
     *  focused (the cards stay hidden). */
    fun open() {
        actions.hideZapBar()  // M446
        card.value = live.indexState.value.coerceAtLeast(0)
        strip.value = stripIds().indexOf("play").coerceAtLeast(0)
        row.value = if (navMode()) ROW_BAR else ROW_CARDS
        poke.value++
        visible.value = true
    }

    /** Opens the overlay with the card on the current channel (after a CH+/- switch with the overlay on). */
    fun openAtCurrent() { card.value = live.indexState.value.coerceAtLeast(0); open() }

    /**
     * Timeshift navigation mode: left/right during plain playback -> the overlay opens on the seek bar and the
     * cursor moves right away. Without timeshift it just opens on the control bar.
     */
    fun openForSeek(dir: Int, event: KeyEvent) {
        open()
        if (!seekAvailable()) return
        row.value = ROW_SEEK
        moveCursor(dir, event)
    }

    fun close() {
        cancelCursor()
        visible.value = false
    }

    /** Rows reachable now — the seek bar only in the timeshift navigation mode, with timeshift. */
    private fun hasSeekRow() = navMode() && seekAvailable()

    private fun rowUp() {
        row.value = when (row.value) {
            ROW_BAR -> if (hasSeekRow()) ROW_SEEK else ROW_CARDS
            ROW_SEEK -> {
                // leaving the seek bar with a pending cursor: send the jump now
                commitCursor()
                card.value = live.indexState.value.coerceAtLeast(0)
                ROW_CARDS
            }
            else -> ROW_CARDS
        }
    }

    private fun rowDown() {
        val from = row.value
        row.value = when (from) {
            ROW_CARDS -> if (hasSeekRow()) ROW_SEEK else ROW_BAR
            ROW_SEEK -> { commitCursor(); ROW_BAR }
            else -> ROW_BAR
        }
        // the focus goes to play/pause when coming down to the bar (navigation mode: on every press)
        if (row.value == ROW_BAR && (from != ROW_BAR || navMode()))
            strip.value = stripIds().indexOf("play").coerceAtLeast(0)
    }

    // ---- seek cursor (timeshift navigation mode) ----

    /**
     * Moves the cursor: a single press = one step ([stepSec]); holding the key accelerates
     * (the key repeats ~20 times a second: 2 s per repeat at first, up to 12 s after ~2 s).
     */
    private fun moveCursor(dir: Int, event: KeyEvent) {
        val max = tsMaxMs().coerceAtLeast(0L)
        val base = seekCursorMs.value ?: tsOffsetMs()
        val stepMs = if (event.repeatCount == 0) stepSec() * 1000L
                     else (2L + event.repeatCount / 4).coerceAtMost(12L) * 1000L
        // right = towards live (smaller offset), left = back in time
        val target = (base - dir * stepMs).coerceIn(0L, max)
        if (event.repeatCount == 0) actions.seekKeyPressed(if (dir > 0) "right" else "left")
        seekCursorMs.value = target
        poke.value++
        scheduleCommit()
    }

    private fun scheduleCommit() {
        commitJob?.cancel()
        commitJob = scope.launch {
            delay(commitDelayMs())
            commitCursor()
        }
    }

    /** Sends the jump for the pending cursor (if any). */
    fun commitCursor() {
        commitJob?.cancel(); commitJob = null
        val target = seekCursorMs.value ?: return
        seekCursorMs.value = null
        if (target != tsOffsetMs()) actions.timeshiftSeekTo(target)
        poke.value++
    }

    private fun cancelCursor() {
        commitJob?.cancel(); commitJob = null
        seekCursorMs.value = null
    }

    /** OK in the overlay: card -> switch channel; seek bar -> jump now; bar -> run the action. */
    private fun activate() {
        when (row.value) {
            ROW_CARDS -> {
                execId.value = "card"; exec.value++
                close()
            }
            ROW_SEEK -> {
                if (seekCursorMs.value != null) commitCursor()
                else { actions.togglePlayPause(); poke.value++ }
            }
            else -> when (stripIds().getOrNull(strip.value)) {
                "play" -> { actions.togglePlayPause(); poke.value++ }
                "tsrew" -> { actions.timeshiftSkip(-30); poke.value++ }
                "tsff" -> { actions.timeshiftSkip(+30); poke.value++ }
                "more" -> { moreIdx.value = 0; moreVisible.value = true }
                "chprev" -> { actions.switchLive(-1); syncCard() }
                "chnext" -> { actions.switchLive(+1); syncCard() }
                null -> {}
                else -> {
                    execId.value = stripIds()[strip.value]; exec.value++
                    close()
                }
            }
        }
    }

    /** Keys of the "More" menu (M327). Always consumes. */
    fun handleMoreKey(kc: Int, down: Boolean, event: KeyEvent): Boolean {
        if (down) when (kc) {
            KeyEvent.KEYCODE_DPAD_DOWN -> { moreIdx.value = (moreIdx.value + 1) % moreIds().size; return true }
            KeyEvent.KEYCODE_DPAD_UP -> { moreIdx.value = (moreIdx.value - 1 + moreIds().size) % moreIds().size; return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) moreActivate(); return true
            }
            KeyEvent.KEYCODE_BACK -> { moreVisible.value = false; return true }
        }
        return true
    }

    private fun syncCard() { card.value = live.indexState.value.coerceAtLeast(0); poke.value++ }

    /**
     * Keys of the open overlay. Returns false only for volume (let it go to the system),
     * everything else is consumed.
     */
    fun handleKey(kc: Int, down: Boolean, event: KeyEvent): Boolean {
        val ids = stripIds()
        // the seek bar may have disappeared (timeshift lost) while focused
        if (row.value == ROW_SEEK && !hasSeekRow()) { cancelCursor(); row.value = ROW_BAR }
        if (down) {
            when (kc) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val dir = if (kc == KeyEvent.KEYCODE_DPAD_RIGHT) +1 else -1
                    when (row.value) {
                        ROW_CARDS -> {
                            val n = live.uuids.size
                            if (n > 0) card.value = (card.value + dir + n) % n
                        }
                        ROW_SEEK -> moveCursor(dir, event)
                        else -> strip.value = (strip.value + dir + ids.size) % ids.size
                    }
                    poke.value++; return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.repeatCount == 0 || !navMode()) rowDown()
                    poke.value++; return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.repeatCount == 0 || !navMode()) rowUp()
                    poke.value++; return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    // navigation mode: only on a card (the bar and the seek bar have no long OK)
                    if (event.repeatCount == 1 && (row.value == ROW_CARDS || !navMode())) {
                        // Holding OK on a card = options for the FOCUSED channel
                        // (Info / Play from start / Lock) — M338. The big list
                        // stays reachable via More -> Channels and a long OK from plain playback.
                        // the activity's okLongFired swallows the OK-up
                        actions.openChannelContextMenu(card.value)
                    }
                    return true
                }
                // M407-fix2: CH+/- and Page+/- switch the channel in the modern overlay too
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                    if (!seekable() && live.uuids.size > 1) { cancelCursor(); actions.switchLive(+1); syncCard() }
                    return true
                }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                    if (!seekable() && live.uuids.size > 1) { cancelCursor(); actions.switchLive(-1); syncCard() }
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    // BACK with a pending cursor cancels the navigation; otherwise it closes
                    if (seekCursorMs.value != null) { cancelCursor(); poke.value++ } else close()
                    return true
                }
            }
        } else {
            when (kc) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    activate()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> return true
            }
        }
        when (kc) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> return false
        }
        return true
    }

    /**
     * OK from plain playback on TV (M328): short OK -> overlay only on UP; holding
     * (repeatCount 1) -> straight to the big list with no overlay flash. Always consumes.
     * [onLongOpenList] is called by the activity (it sets okLongFired and opens the list).
     */
    fun handlePlaybackOk(down: Boolean, event: KeyEvent, onLongOpenList: () -> Unit): Boolean {
        if (down && event.repeatCount == 0) { okPending = true; return true }
        if (down && event.repeatCount == 1 && okPending) {
            okPending = false
            onLongOpenList()
            return true
        }
        if (down) return true
        if (okPending) { okPending = false; open() }
        return true
    }
}
