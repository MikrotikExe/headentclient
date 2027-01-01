package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import org.videolan.libvlc.MediaPlayer

/**
 * M662: the one-second DVR position ticker extracted from PlayerUi (the JVM 64 KB method limit).
 * The body of the LaunchedEffect is 1:1 from PlayerUi; PlayerUi state is read through getters and written
 * through setters, so that the loop sees its own writes within a single tick.
 */
@Composable
internal fun DvrPositionTicker(
    player: MediaPlayer,
    ctx: Context,
    lengthMsLive: State<Long>,
    offsetMsLive: State<Long>,
    seekSeedLive: State<Long>,
    onSeekSeedHandledLive: State<() -> Unit>,
    recordingLive: Boolean,
    liveMarginMs: Long,
    dvrUuid: String?,
    serverId: String?,
    posTimeMs: () -> Long,
    onPosTimeMsSet: (Long) -> Unit,
    posFraction: () -> Float,
    onPosFractionSet: (Float) -> Unit,
    initialSeekDone: () -> Boolean,
    onInitialSeekDoneSet: (Boolean) -> Unit,
    rebuiltBySeek: () -> Boolean,
    onRebuiltBySeekSet: (Boolean) -> Unit,
    pendingResumeMs: () -> Long,
    onPendingResumeMsSet: (Long) -> Unit,
    lastPlayTickMs: () -> Long,
    onLastPlayTickMsSet: (Long) -> Unit,
    askResume: () -> Boolean,
    dragging: () -> Boolean,
    onSeekToMs: (Long) -> Unit,
    onPlayheadMs: (Long) -> Unit,
    /** M737: true = a stop() of the player runs on another thread — do not read position/isSeekable now. */
    busy: () -> Boolean = { false },
    /** M939: played to the end - "watched" has been saved, the position must not replace it. */
    atEnd: () -> Boolean = { false },
    /** M940: the recording has been handed to the player - before that a seek has nothing to work on. */
    opened: () -> Boolean = { true },
    /** M836: a FINISHED recording keeps playing past its assumed total — the new total (ms). */
    onLengthOverrun: (Long) -> Unit = {},
) {
    LaunchedEffect(Unit) {
        var sinceSave = 0
        // M831: what the save below needs to notice a pause and the end of a seek
        var wasPlaying = false
        var lastTickPosMs = -1L
        var lastSavedPosMs = -1L
        // M836: how long the clock has been held at the end of the bar while the player still plays,
        // and whether the total has been proven too short (it then follows the clock)
        var overrunMs = 0L
        var lengthOpen = false
        while (true) {
            if (busy()) { kotlinx.coroutines.delay(1000); continue }   // M737 (audit K6)
            val nowMs = System.currentTimeMillis()
            // M876: ExoPlayer has the recording — libVLC is idle and its position / state mean nothing.
            // The clock then runs purely off the wall clock while ExoPlayer really plays.
            val exo = ExoLive.active
            val enginePlaying = if (exo) ExoLive.engine?.running == true else player.isPlaying
            val curLen = lengthMsLive.value
            val curOff = offsetMsLive.value
            // the reachable range (without the margin) - neither the playhead nor a reopen goes into it
            val curBar = if (recordingLive) (curLen - liveMarginMs).coerceAtLeast(1L) else curLen
            // After a seek (seekDvrTo): adopt the target time as the playhead. With feeder/pipe
            // player.position is invalid after a restart, so the subsequent resync must not read it -
            // the seed gives the clock the right point and it ticks on from there (initialSeekDone=true also
            // silences the one-off jump to the start of the programme).
            val seed = seekSeedLive.value          // M495-fix: a fresh value
            // M495-fix2: wait for a known length. When the player does not know it yet
            // (curLen == 0 — slow media loading or a failed attempt),
            // coerceIn(0, curBar) would clamp the target to ZERO and the seed would also
            // be consumed — the clock would tick from the start. We let the seed wait
            // for the next tick; until then nobody else overwrites it.
            if (seed >= 0L && curLen > 0) {
                onPosTimeMsSet(seed.coerceIn(0L, curBar))
                val denom = (curOff + curLen).coerceAtLeast(1L)
                onPosFractionSet(((curOff + posTimeMs()).toFloat() / denom).coerceIn(0f, 1f))
                onInitialSeekDoneSet(true)
                onRebuiltBySeekSet(true)      // M495
                onSeekSeedHandledLive.value()
            }
            // restore after confirmation (takes precedence over the jump to the start of the programme).
            // CAUTION: a direct player.position does not work with pipe/feeder DVR (and
            // isSeekable tends to be false, so the jump was never performed and the recording
            // played from the beginning) — use the same path as a user
            // seek (onSeekToMs -> seekDvrAbsolute: restart with :start-time,
            // the playhead clock adopts the seed).
            // M940: only once the recording has been opened. The length is known at once (from the
            // entry), while the first opening still checks the login and the container over the network:
            // a jump made before that ended was undone by the opening, and the recording played from
            // the beginning with the bar at the saved position.
            if (pendingResumeMs() > 0 && curLen > 0 && opened()) {
                val tgt = pendingResumeMs().coerceIn(0L, curBar)
                onSeekToMs(tgt)
                onPosTimeMsSet(tgt)
                onPosFractionSet(((curOff + tgt).toFloat() / (curOff + curLen).coerceAtLeast(1L)).coerceIn(0f, 1f))
                onPendingResumeMsSet(0)
                onInitialSeekDoneSet(true)
            }
            // A one-off jump to the start of the programme within the file (a recording in progress with
            // pre-programme content). We seek by POSITION (a fraction), not setTime - on
            // a growing TS that is more reliable. Fraction = offset / (offset + elapsed time of
            // the programme) = the location of the programme start in the current buffer.
            if (exo) {
                // M876: the same one-off jump as a seek inside ExoPlayer's file (done once it can seek)
                if (!initialSeekDone() && recordingLive && curOff > 0 &&
                    !askResume() && pendingResumeMs() == 0L && curLen > 0 &&
                    ExoLive.engine?.seekOpenFile(curOff) == true) {
                    onPosFractionSet((curOff.toFloat() / (curOff + curLen)).coerceIn(0f, 1f))
                    onPosTimeMsSet(0L)
                    onInitialSeekDoneSet(true)
                }
            } else if (!initialSeekDone() && recordingLive && curOff > 0 &&
                !askResume() && pendingResumeMs() == 0L && curLen > 0 && player.isSeekable) {
                val f = (curOff.toFloat() / (curOff + curLen)).coerceIn(0f, 1f)
                player.position = f
                onPosFractionSet(f)
                onPosTimeMsSet(0L)
                onInitialSeekDoneSet(true)
            }
            if (!dragging()) {
                val p = if (exo) -1f else player.position
                if (p in 0f..1f) {
                    // A position jump = a seek occurred (slider/D-pad/double-click) -> align
                    // the playback clock with the real position. We map file->programme time:
                    // (p * (offset + length)) - offset. During normal playback p changes
                    // smoothly (<<5%), so this does not trigger and the clock ticks from the wall clock.
                    // p > 0.02: ignore a spurious zero position reading (common on a growing TS
                    // and right after a reopen), so that the clock does not jump to 0.
                    // M495: only while the media is the original one. After a seek (rebuilt
                    // with :start-time) this recalculation would reset the clock almost to
                    // zero and it would tick from the wrong point — that is exactly what caused
                    // the next seek to start from a long-since played position.
                    if (!rebuiltBySeek() && initialSeekDone() && curLen > 0 && p > 0.02f &&
                        player.isSeekable && kotlin.math.abs(p - posFraction()) > 0.05f) {
                        onPosTimeMsSet((p * (curOff + curLen) - curOff).toLong()
                            .coerceIn(0L, curBar))
                    }
                    if (!rebuiltBySeek()) onPosFractionSet(p)
                }
                // The playback clock: while playing, add the real elapsed time.
                if (lastPlayTickMs() > 0L && enginePlaying) {
                    val d = (nowMs - lastPlayTickMs()).coerceIn(0L, 3000L)
                    val next = posTimeMs() + d
                    // M836: the total of a finished recording comes from the entry (slot + padding) and
                    // is corrected only when the file's own clock could be read (M727). When neither was
                    // right the clock stopped at the end of the bar while the picture went on: the rest
                    // of the file had no time and the recording counted as watched. Playback that goes
                    // on for more than 5 s past the total (the clock may run a little ahead after
                    // stalls) proves the file is longer — from then on the total grows with the clock.
                    if (!recordingLive && curLen > 0 && next > curBar) {
                        if (!lengthOpen) {
                            overrunMs += next - curBar
                            if (overrunMs >= 5000L) lengthOpen = true
                        }
                        if (lengthOpen) {
                            val grown = next + overrunMs
                            overrunMs = 0L
                            onLengthOverrun(grown)
                            onPosTimeMsSet(grown)
                        } else onPosTimeMsSet(curBar)
                    } else {
                        overrunMs = 0L
                        onPosTimeMsSet(next.coerceIn(0L, curBar))
                    }
                }
                // M495: after the media is rebuilt the fraction from player.position is invalid,
                // so the position on the bar must be derived from the clock (otherwise the indicator
                // would jump to the start and would not match the time).
                if (rebuiltBySeek() || exo) {
                    val denom = (curOff + curLen).coerceAtLeast(1L)
                    onPosFractionSet(((curOff + posTimeMs()).toFloat() / denom).coerceIn(0f, 1f))
                }
                // Mirror the playhead into the Activity — it is needed both by the reopen
                // of the in-progress stream AND by seeking (seekRelative/double-click take
                // their starting position from it).
                // M492: this used to be `if (recordingLive)`, so for a FINISHED recording
                // from the archive the playhead in the Activity froze at the value of the last seek
                // and every further seek went from it, not from where playback actually was.
                onPlayheadMs(posTimeMs())
            }
            onLastPlayTickMsSet(nowMs)
            // The end of available data of an in-progress recording (EOF) is handled by reopenDvrLive (it reopens
            // the stream and continues into newer data). The seek clamp (45 s) keeps the playhead
            // safely behind the live edge, so during normal playback EOF is not hit.
            // save the position continuously - from the playback clock (reliable)
            // M831: every ~20 s instead of every 5 s (each save rewrites the whole watch_progress file),
            // and at once when playback was paused or the position jumped (a seek ended: the clock
            // itself moves by 3 s a tick at most). A position already saved is not written again
            // (paused). Leaving the player saves as before (PlayerActivity.saveDvrProgress in
            // onStop/onDestroy and at the end of the recording), and only that tells the server (M796).
            sinceSave++
            val playingNow = enginePlaying
            val pausedNow = wasPlaying && !playingNow
            wasPlaying = playingNow
            val posNow = posTimeMs()
            val jumped = !dragging() && lastTickPosMs >= 0L && kotlin.math.abs(posNow - lastTickPosMs) > 5000L
            if (!dragging()) lastTickPosMs = posNow
            if ((sinceSave >= 20 || pausedNow || jumped) && !askResume() && !atEnd()) {
                sinceSave = 0
                if (posNow > 1000L && posNow != lastSavedPosMs && curLen > 0 && dvrUuid != null && serverId != null) {
                    // M836: with a total that only follows the clock the position is always "at the end"
                    WatchProgress.save(ctx, serverId, dvrUuid, posNow.coerceAtMost(curLen), curLen,
                        openEnded = lengthOpen || recordingLive)   // M915 (issue #104): leaving the player decides
                    lastSavedPosMs = posNow
                }
            }
            kotlinx.coroutines.delay(1000)
        }
    }
}
