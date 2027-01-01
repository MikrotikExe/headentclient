package sk.tvhclient.android

import android.content.Context
import android.view.KeyEvent
import androidx.compose.runtime.MutableState

/**
 * M651: keys during normal playback (block 4 of dispatchKeyEvent), split out of PlayerActivity.
 *
 * Called only after all the overlays (dialogs, channel list, menu, modern overlay…),
 * once the player has been created. Handles: zapping (CH+/-, Page+/-, up/down arrows on live
 * broadcast), digits = channel selection by number (+ OK confirms immediately), control bar navigation
 * (D-pad + OK, and on the archive also smooth seeking with the cursor — M597/M598) and the keys with the
 * controls hidden (OK = play/pause, channel list or modern overlay; arrows = bar/seeking).
 *
 * [handleKey] returns true/false when it handled the key, or null = let the system have it
 * (super.dispatchKeyEvent: volume, BACK for the Compose BackHandler…). Both the logic and the order
 * of the conditions are identical to the original block.
 */
internal class PlaybackKeys(
    private val ctx: Context,
    private val live: LiveSession,
    private val scrub: ScrubController,
    private val numEntry: ChannelNumberEntry,
    private val controlNav: MutableState<Int>,
    private val seekable: () -> Boolean,
    private val controlsShown: () -> Boolean,
    private val modernTvActive: () -> Boolean,
    /** Order of the control bar's items for the given state (playerControlOrder). */
    private val controlOrder: (canZap: Boolean) -> List<String>,
    private val actions: Actions
) {
    interface Actions {
        fun switchLive(delta: Int)
        fun showZapBar()
        fun openModernOverlayAtCurrent()
        fun openModernOverlay()
        /** Timeshift navigation mode: left/right in plain playback -> overlay opened on the seek bar, cursor moved. */
        fun openModernOverlayForSeek(dir: Int, event: KeyEvent)
        /** Timeshift seeking is possible now. */
        fun timeshiftAvailable(): Boolean
        /** M806: the current stream has timeshift at all (the navigation mode applies only then). */
        fun timeshiftStream(): Boolean
        /** Timeshift navigation mode, classic UI: one timeshift step (TimeshiftTuningPref.stepSec) in [dir]. */
        fun timeshiftStep(dir: Int)
        fun showControlsFocused()
        /** M941: the control bar with the highlight on the "Skip commercials" button above it. */
        fun showControlsOnSkip()
        fun isPlaying(): Boolean
        fun pokeControls()
        fun activateControl(id: String?)
        fun togglePlayPause()
        /** Opens the channel list and sets okLongFired (swallows the OK-up). */
        fun openChannelListLong()
        /** Modern TV overlay: short OK -> overlay on UP, hold -> list (M328/M642). */
        fun modernPlaybackOk(down: Boolean, event: KeyEvent): Boolean
        fun beginScrub(dir: Int)
        fun initScrub()
    }

    /** M717: the controls were opened by OK (OkControlsFirstPref) — the next OK opens the channel list.
     *  Any other key cancels it, so after moving in the bar OK activates the highlighted item again. */
    private var okListArmed = false

    /** After a zap: the zap bar, the modern overlay at the new channel or the focused controls.
     *  MXA4: also called by the digit zap (PlayerActivity numEntry), so it shows the same bar. */
    fun afterZap() {
        if (!ZapOverlayPref.get(ctx)) actions.showZapBar()
        else if (modernTvActive()) actions.openModernOverlayAtCurrent()
        else actions.showControlsFocused()
    }

    /** Timeshift navigation mode (TimeshiftTuningPref.navMode): the D-pad never switches channel. */
    // M806: only while the current stream has timeshift (HTSP with a buffer) — on an HTTP profile,
    // a server without timeshift or the radio the arrows keep switching channels
    private fun navMode(): Boolean = TimeshiftTuningPref.navMode(ctx) && actions.timeshiftStream()

    /**
     * Left/right on live with the controls hidden. Timeshift navigation mode: browse the timeshift
     * buffer (modern overlay: it opens on the seek bar and the cursor moves; classic: one step + the
     * bar). Otherwise, or without timeshift, it only opens the controls, as before.
     */
    private fun liveLeftRight(dir: Int, event: KeyEvent) {
        if (!navMode()) {
            if (modernTvActive()) actions.openModernOverlay() else actions.showControlsFocused()
            return
        }
        if (modernTvActive()) {
            if (actions.timeshiftAvailable()) actions.openModernOverlayForSeek(dir, event)
            else actions.openModernOverlay()
        } else {
            if (actions.timeshiftAvailable() && event.repeatCount == 0) actions.timeshiftStep(dir)
            actions.showControlsFocused()
        }
    }

    fun handleKey(kc: Int, down: Boolean, event: KeyEvent): Boolean? {
        val seekablePlayback = seekable()
        // M798 (issue #44): the "Skip commercials" offer is on screen and the controls are hidden —
        // OK takes it (on the key-up, the key-down is only swallowed)
        if (DialogKeys.isOk(kc) && seekablePlayback && !controlsShown() && CommBreaks.offerEnd.value != null) {
            if (!down) CommBreaks.skipNow()
            return true
        }
        // M941 (issue #124): the button that came with the control bar
        if (seekablePlayback && controlsShown() && CommBreaks.withBar) {
            val onSkip = CommBreaks.focused.value
            when (kc) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (down) {
                        scrub.cancelAuto()
                        CommBreaks.focused.value = true
                        actions.pokeControls()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (onSkip) {
                    // back to the item of the bar that was highlighted before
                    if (down) { CommBreaks.focused.value = false; actions.pokeControls() }
                    return true
                }
                // left / right: back in the bar, moving from the item highlighted before
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) CommBreaks.focused.value = false
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (onSkip) {
                    if (down && event.repeatCount == 0) { CommBreaks.skipNow(); actions.pokeControls() }
                    return true
                }
            }
        }
        if (down && !DialogKeys.isOk(kc)) okListArmed = false
        // M598-fix2: releasing the arrow ends the smooth seeking and schedules the jump
        if (!down && seekablePlayback &&
            (kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT) &&
            scrub.holding
        ) { scrub.stopHold(); return true }
        val canZap = !seekablePlayback && live.uuids.size > 1
        // channel switching: Channel+/-, Page+/-, and the up/down arrows = zap
        // M407-fix: CH+/- and Page+/- no longer filter on repeatCount — thanks to the debounce
        // in switchLive() fast presses only move the target and the loading starts only once
        // it stops, so switching stays brisk even with the bar shown and also
        // when held / clicked rapidly. D-pad up/down stays on the first press
        // (repeatCount==0), because there it collides with navigation in the bar.
        // Timeshift navigation mode: the D-pad never switches channel (it lost the timeshift buffer
        // by accident) — only CH+/CH- (and Page+/-), or OK on a channel card / in the channel list.
        val dpadZap = canZap && !navMode()
        val zapDelta = when (kc) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (down && canZap) +1 else 0
            KeyEvent.KEYCODE_DPAD_UP -> if (down && dpadZap && event.repeatCount == 0) +1 else 0
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (down && canZap) -1 else 0
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down && dpadZap && event.repeatCount == 0) -1 else 0
            else -> 0
        }
        if (zapDelta != 0) {
            actions.switchLive(zapDelta)
            afterZap()
            return true
        }
        // digits 0-9 (the numeric keypad too) = channel selection by number
        val digit = when (kc) {
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> kc - KeyEvent.KEYCODE_0
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> kc - KeyEvent.KEYCODE_NUMPAD_0
            else -> -1
        }
        if (digit >= 0) { if (down && live.uuids.isNotEmpty()) numEntry.digit(digit); return true }
        // a partly typed channel number + OK => confirm immediately (faster switching,
        // no need to wait for the 1.5 s timer)
        if (numEntry.isPending && DialogKeys.isOk(kc)) {
            if (down && event.repeatCount == 0) numEntry.commitNow()
            return true
        }
        // controls shown -> left/right navigate the panel, OK activates
        // the highlighted item (up/down switch the channel — handled above)
        if (controlsShown()) {
            val order = controlOrder(canZap)
            val n = order.size
            fun moveNav(delta: Int) {
                controlNav.value = (controlNav.value + delta + n) % n
                if (order.getOrNull(controlNav.value) == "seek") actions.initScrub()
            }
            if (seekablePlayback) {
                val onSeek = order.getOrNull(controlNav.value) == "seek"
                // M838: one branch per axis; up / left = -1, down / right = +1
                val dir = if (kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_LEFT) -1 else +1
                when (kc) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                        scrub.cancelAuto()   // M597
                        moveNav(dir)
                        actions.pokeControls(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) {
                        if (onSeek) {
                            if (event.repeatCount == 0) scrub.tapOrHold(dir)   // M598-fix2/fix4: click + smooth hold
                        } else {
                            scrub.cancelAuto()
                            moveNav(dir)
                        }
                        actions.pokeControls(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (down && event.repeatCount == 0) {
                            if (onSeek) {
                                scrub.commit()   // M597: OK confirms immediately (the same path)
                                actions.pokeControls()
                            } else actions.activateControl(order.getOrNull(controlNav.value))
                        }
                        return true
                    }
                }
            } else {
                // live: left/right navigate the panel (up/down switch the channel — handled above;
                // in the timeshift navigation mode they do nothing)
                when (kc) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (navMode()) {
                        if (down) actions.pokeControls()
                        return true
                    }
                    // M838: one branch for both directions (the two index formulas are kept as they were)
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) {
                        controlNav.value = if (kc == KeyEvent.KEYCODE_DPAD_LEFT) (controlNav.value - 1 + n) % n
                                           else (controlNav.value + 1) % n
                        actions.pokeControls(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (down && event.repeatCount == 0) {
                            if (okListArmed) {
                                okListArmed = false
                                actions.openChannelListLong()   // M717: second OK -> channel list
                            } else actions.activateControl(order.getOrNull(controlNav.value))
                        }
                        return true
                    }
                }
            }
            // BACK we leave to the Compose BackHandler (it hides the controls); volume/the rest too
            return null
        }
        // controls hidden
        when (kc) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (seekablePlayback) {
                    // M941 (issue #124): during a break OK brings the skip button back instead of pausing
                    // (the next OK skips); a paused recording is started again by OK as always
                    if (CommBreaks.inside.value && actions.isPlaying()) {
                        if (down && event.repeatCount == 0) actions.showControlsOnSkip()
                        return true
                    }
                    if (down && event.repeatCount == 0) { actions.togglePlayPause(); actions.showControlsFocused() }
                    return true
                }
                if (modernTvActive()) {
                    // Short OK -> overlay only on UP; holding -> straight to the big list (M328, M642).
                    return actions.modernPlaybackOk(down, event)
                }
                // M717 (issue #24): first OK = controls, the next OK = channel list
                if (OkControlsFirstPref.get(ctx)) {
                    if (down && event.repeatCount == 0) {
                        actions.showControlsFocused()
                        okListArmed = true
                    }
                    return true
                }
                if (down && event.repeatCount == 0) {
                    actions.openChannelListLong()  // okLongFired swallows the following OK-up
                    return true
                }
                if (down) return true
            }
            // M838: one branch for both directions
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) {
                val dir = if (kc == KeyEvent.KEYCODE_DPAD_LEFT) -1 else +1
                if (seekablePlayback) {
                    if (event.repeatCount == 0) {
                        if (!scrub.continues(dir)) actions.beginScrub(dir)   // M598-fix4
                        scrub.startHold(dir)
                    }
                    return true
                }
                liveLeftRight(dir, event); return true
            }
            // up/down get here when zapping is not possible (e.g. DVR) or in the timeshift navigation
            // mode -> open the controls (modern overlay on the control bar, play/pause focused)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN ->
                if (down) {
                    if (!navMode()) { actions.showControlsFocused(); return true }
                    if (event.repeatCount == 0) {
                        if (modernTvActive()) actions.openModernOverlay() else actions.showControlsFocused()
                    }
                    return true
                }
        }
        return null
    }
}
