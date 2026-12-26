package sk.tvhclient.android

import android.app.Activity
import android.os.SystemClock
import org.videolan.libvlc.util.VLCVideoLayout
import sk.tvhclient.shared.Tvh

/**
 * M672: the player going to the background and coming back (the onStop / onStart bodies, split out of PlayerActivity).
 *
 * onStop: saves the DVR position, in PiP keeps playing, when finishing hands libVLC to a worker thread
 * (M535), radio with the "plays in background" option keeps playing / is handed to the service (M623/M624), otherwise pause
 * and detach the surface. onStart: return after standby on TV = a new player and retuning
 * (M540), parental lock = PIN again (M263), otherwise attachViews + play.
 */
internal class BackgroundResume(
    private val activity: Activity,
    private val engine: VlcEngine,
    private val live: LiveSession,
    private val hooks: Hooks
) {
    interface Hooks {
        fun seekable(): Boolean
        fun isTvDevice(): Boolean
        fun pinPromptShown(): Boolean
        fun inPip(): Boolean
        fun videoLayout(): VLCVideoLayout?
        fun saveDvrProgress()
        fun teardownPlayerAsync()
        fun radioBackground(): Boolean
        fun radioHandoffIfPossible(): Boolean
        fun recreatePlayer()
        fun replayCurrentLive()
        fun requestPin(onOk: () -> Unit, onCancel: () -> Unit, channelIndex: Int)
        /** Android Automotive OS: paused because driving covered the player (always false elsewhere). */
        fun pausedForCar(): Boolean
        /**
         * M739 (audit B1, B5, R18): pause for the background the way the pause button does — the HTSP
         * feeder is paused (timeshift keeps the position, without it the stream is dropped), HTTP live
         * releases the tuner after the grace period — and the wake/Wi-Fi locks are let go.
         */
        fun pauseForBackground()
        /** M739: back in front after [pauseForBackground]: the locks again and play (a dropped stream reopens at live). */
        fun resumeFromBackground()
        /** M867: the engine that has the stream is playing (libVLC or ExoPlayer). */
        fun playing(): Boolean
        /** M867: pause the engine that has the stream, nothing else. */
        fun pauseEngine()
        /** M902 (issue #67): the wake / Wi-Fi locks of the player, let go and taken without touching playback. */
        fun releaseLocks()
        fun acquireLocks()
        /** M916 (issue #99): the open that was put off while the player was not seen (once; null = none). */
        fun takeDeferredOpen(): (() -> Unit)?
        /** M914: nothing is loaded any more - the next Play opens the live channel anew instead of resuming. */
        fun startAfreshOnPlay()
        /**
         * M902 (issue #61): a reconnect was running when the player was hidden and it was cut off there
         * (true once, then cleared). The channel is started again on return, after the PIN where one applies.
         */
        fun takeReconnectCut(): Boolean
    }

    private var wasPlaying = false
    /** MXC2: [onUserLeaving] paused a playing player; onStop has not taken it over yet. */
    private var leftPlaying = false
    /** M540: when we last went to the background (elapsedRealtime). */
    private var stoppedAt = 0L

    /** Call from onStop BEFORE super.onStop(); returns true if the activity should call super immediately and finish (PiP). */
    fun onStopBeforeSuper(): Boolean {
        stoppedAt = SystemClock.elapsedRealtime()
        hooks.saveDvrProgress()
        // Let the PiP window keep playing ONLY if we really are in PiP (our own flag from the callback, not the live
        // isInPictureInPictureMode - that one often still reports true while PiP is closing) and the app is only going
        // to the background. If the activity is finishing, fall through and stop playback.
        if (hooks.inPip() && !activity.isFinishing) return true
        // a car pause is not "was playing": libVLC may still report playing right after the pause,
        // and after the drive the player stays paused until the user taps Play (PlayerActivity.onResume)
        // MXC2: paused already by onUserLeaving (libVLC may or may not report playing by now)
        wasPlaying = engine.ready && (hooks.playing() || leftPlaying) && !hooks.pausedForCar()
        leftPlaying = false
        return false
    }

    /**
     * MXC2: TV — the user leaves the player (HOME, another app). onStop comes only once the launcher
     * is drawn and idle, on a slow box seconds later, and the channel played on over the launcher
     * until then. The player is paused now the way onStop pauses it ([Hooks.pauseForBackground]);
     * onStop and the return work as before. Not in picture-in-picture, not while finishing.
     * Returns true when it paused (the caller mutes libVLC's buffered tail).
     */
    fun onUserLeaving(): Boolean {
        if (!engine.ready || engine.tornDown || activity.isFinishing) return false
        if (hooks.inPip() || hooks.pausedForCar()) return false
        if (!hooks.playing()) return false
        leftPlaying = true
        hooks.pauseForBackground()
        return true
    }

    /**
     * MXC2: onResume — [onUserLeaving] paused the player but the activity did not stop after all
     * (the leaving was cancelled): playback goes on as on a return from the background.
     */
    fun onResumeAfterLeaving() {
        if (!leftPlaying) return
        leftPlaying = false
        if (engine.ready && !engine.tornDown) hooks.resumeFromBackground()
    }

    /** Call from onStop AFTER super.onStop() (when [onStopBeforeSuper] returned false). */
    fun onStopAfterSuper() {
        if (!engine.ready) return
        val mp = engine.player
        if (activity.isFinishing) {
            // M535: stop() MUST NOT be called on the main thread — see teardownPlayerAsync
            hooks.teardownPlayerAsync()
            return
        }
        // M623: "Radio plays in background" — screen off/lock/another app does not pause the radio.
        // HOME is handled by onUserLeaveHint (handoff + finish -> the branch above); what gets
        // here is the screen turning off and being covered by another activity. Modern
        // mode (M624: classic on a phone too): handoff to RadioPlayerService
        // (notification + mini bar; finish() -> onDestroy releases this player).
        // Where there is no handoff (TV), the player itself keeps playing — the wake/wifi lock
        // (M452) holds until onDestroy; we do not detach the surface, on return onStart only
        // does attachViews again (runCatching).
        // TV: no handoff — TvHomeHost has no mini bar, the radio would play with no controls;
        // the player stays playing on its own (e.g. covered by another app; after standby M540
        // onStart recreates the player and retunes).
        if (wasPlaying && hooks.radioBackground()) {
            if (hooks.isTvDevice() || !hooks.radioHandoffIfPossible()) {
                CrashLogger.report(activity, "PlayerActivity.radioBg", "keep playing in background (tv=${hooks.isTvDevice()})")
            }
            return
        }
        if (hooks.playing() || wasPlaying) {
            hooks.pauseForBackground()   // M739: was a bare mp.pause()
        } else {
            // M902 (issue #67): paused before leaving - nothing to pause, but the locks stayed held
            hooks.releaseLocks()
        }
        // release the surface so it can be attached again after returning (otherwise a black screen)
        runCatching { mp.detachViews() }
    }

    /** Call from onStart after super.onStart(). */
    fun onStart() {
        // return from the background: attach the video to the surface again and resume playback
        if (!engine.ready) return
        val mp = engine.player
        hooks.acquireLocks()   // M902 (issue #67): back in front; a later Play must not run without them
        val replay = hooks.takeReconnectCut()   // M902 (issue #61)
        val deferred = hooks.takeDeferredOpen()   // M916 (issue #99)
        val seekable = hooks.seekable()
        // M901 (issue #62): the channel that really plays. A channel opened from outside the selected
        // group has no place in the list (index -1), and the lock was then looked up for nothing.
        val curUuid = live.currentUuid()
        // M901 (issue #63): the lock does not depend on whether it was playing. A locked channel that
        // was paused before leaving came back with no question and Play started it.
        val resumeAfter = wasPlaying
        val lockedChannel = !seekable &&
            ParentalLock.channelLockedProtected(activity, live.server?.id ?: Tvh.store.active()?.id, curUuid)
        val locked = lockedChannel && !hooks.pinPromptShown()
        // M914 (issue #96): a prompt for something else (another channel, a lock change) is open. The
        // channel that was playing used to go on behind it without its own PIN. The open prompt keeps
        // its callbacks; the PIN of this channel is only marked as owed, Play asks for it.
        val owedBehindPrompt = lockedChannel && !locked
        if (owedBehindPrompt) live.pinOwed = curUuid
        // M540: return after standby (the screen went off while we were stopped) — on
        // Amlogic the old AudioTrack is dead after wake-up (M539). Instead of 5 s
        // waiting for the watchdog, go straight to a new player and retune; the PIN still applies.
        if (wasPlaying && !seekable && !engine.tornDown && hooks.isTvDevice() &&
            WakeTracker.screenWentOffSince(stoppedAt)
        ) {
            CrashLogger.report(activity, "PlayerActivity.wake", "resume after standby -> new player")
            hooks.recreatePlayer()
            if (lockedChannel) hooks.startAfreshOnPlay()   // M914: the new player holds nothing to resume
            if (owedBehindPrompt) {
                ParentalLock.clearGrace(activity)
            } else if (locked) {
                ParentalLock.clearGrace(activity)
                hooks.requestPin(
                    onOk = { hooks.replayCurrentLive() },
                    onCancel = { activity.finish() },
                    channelIndex = live.index
                )
            } else {
                hooks.replayCurrentLive()
            }
            return
        }
        // M766: with the subtitle surface (direct video output)
        hooks.videoLayout()?.let { runCatching { mp.attachViews(it, null, true, false) } }
        // M916 (issue #99): the open that came while the player was not seen - now, after the PIN of a
        // locked live channel as on any return. (After standby the replay above has opened the channel.)
        if (deferred != null) {
            when {
                owedBehindPrompt -> { ParentalLock.clearGrace(activity); hooks.startAfreshOnPlay() }
                locked -> {
                    ParentalLock.clearGrace(activity)
                    hooks.requestPin(onOk = deferred, onCancel = { activity.finish() }, channelIndex = live.index)
                }
                else -> deferred()
            }
            return
        }
        // parental lock: if we are returning from the background to a locked LIVE channel,
        // ask for the PIN again (every return to the player = PIN, as at start).
        if (owedBehindPrompt) {   // M914 (issue #96)
            runCatching { if (hooks.playing()) hooks.pauseEngine() }
            ParentalLock.clearGrace(activity)
            if (replay) hooks.startAfreshOnPlay()
        } else if (locked) {
            runCatching { if (hooks.playing()) hooks.pauseEngine() }
            ParentalLock.clearGrace(activity)   // M263: same as at start
            hooks.requestPin(
                // M901: paused before -> stays paused; M902: a reconnect cut off by hiding -> the channel again
                onOk = { if (replay) hooks.replayCurrentLive() else if (resumeAfter) hooks.resumeFromBackground() },
                onCancel = { activity.finish() },
                channelIndex = live.index
            )
        } else if (replay && !seekable) {
            hooks.replayCurrentLive()   // M902 (issue #61)
        } else if (wasPlaying) {
            hooks.resumeFromBackground()   // M739
        }
    }
}
