package sk.tvhclient.android

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.htsp.HtspData

/**
 * M657: the core of channel switching (split out of PlayerActivity): selecting a channel from the list
 * with the archive choice (live / from start), starting an ongoing recording from the start,
 * remembering the last channel (M494) and switchToIndex itself including the M262 initialisation
 * of the HTSP mode. The order of the steps is identical to the original code. The state is held by [LiveSession],
 * [StreamState] and [TrackState]; what stays in the activity (PIN, DVR state, controls, channel
 * list, opening the stream, archive compose states, intent) goes through [Actions].
 */
internal class ChannelSwitcher(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val live: LiveSession,
    private val stream: StreamState,
    private val tracks: TrackState,
    private val actions: Actions
) {
    interface Actions {
        /** TV/box (Android TV) — to detect where the archive choice should be shown. */
        fun isTvDevice(): Boolean
        fun pokeControls()
        fun closeChannelList()
        fun refreshDvrState()
        fun cancelReconnect()
        fun requestPin(onOk: () -> Unit, onCancel: () -> Unit, channelIndex: Int?)
        fun playHtspLive(server: sk.tvhclient.shared.model.TvhServer, channelId: Long, timeshift: Boolean): Boolean
        fun playLiveAuto(server: sk.tvhclient.shared.model.TvhServer, url: String)
        /** M658: DVR recording via HttpTsFeeder (digest-only server) / the direct HTTP path (playInitial). */
        fun playDvrViaFeeder(server: sk.tvhclient.shared.model.TvhServer, url: String)
        fun playHttp(url: String)
        /** assume video; the check after Playing will correct it */
        fun setHasVideo(v: Boolean)
        /** M262: whether the HTSP mode has already been determined for this session (shared with doPlay). */
        fun htspInitDone(): Boolean
        fun setHtspInitDone(v: Boolean)
        /** index of the channel waiting for the archive choice, -1 = none */
        fun archiveChoiceIdx(): Int
        fun setArchiveChoiceIdx(v: Int)
        /** 0=live, 1=from start (D-pad) */
        fun setArchiveChoiceSel(v: Int)
        fun recInProgressByChan(): Map<String, sk.tvhclient.shared.model.DvrEntry>
        /** M497: the archive is not restored (dvrUuid != null). */
        fun dvrUuid(): String?
        /** EXTRA_UUID from the activity's intent (a substitute uuid for rememberPlayback). */
        fun intentUuid(): String?
        /** A new PlayerActivity in DVR mode (playRecordingFromStart). */
        fun startActivity(intent: android.content.Intent)
        /** M727: a FINISHED recording is being opened (not live, not in progress). */
        fun dvrFinished(): Boolean
        /** M727: the real duration of the TS recording file from its own clock (main thread). */
        /** M727: the finished recording's real length from its PCR; false = not plausible (M730), the index is dropped. */
        fun onTsDuration(fileMs: Long): Boolean
    }

    /**
     * M727 (issue #28): for a finished MPEG-TS recording, start reading its own clock in the
     * background (TsTimeIndex): the real duration replaces the planned one, and seeks land on the
     * right time. Anything else clears the index.
     */
    private fun armTsIndex(server: sk.tvhclient.shared.model.TvhServer, upstreamUrl: String, isTs: Boolean, viaHtsp: Boolean) {
        stream.tsIndex = null
        if (!isTs || !actions.dvrFinished()) return
        val idx = TsTimeIndex(DvrProxy.rangeReader(server, upstreamUrl, viaHtsp))
        stream.tsIndex = idx
        scope.launch {
            val ok = withContext(Dispatchers.IO) { idx.init() }
            if (ok && stream.tsIndex === idx && !actions.onTsDuration(idx.durationMs)) {
                // M730 (audit R13): a PCR jump inside the file (an input failover) gives a length of up to
                // 26 h — such a map would also mislead every seek, so it is not used at all
                idx.disable(); stream.tsIndex = null
            }
        }
    }

    /** M838: the container of a recording decides the demuxer / seek path (M703, M706) and the time index (M727). */
    private fun applyContainer(server: sk.tvhclient.shared.model.TvhServer, upstreamUrl: String, playUrl: String, kind: String?, viaHtsp: Boolean) {
        stream.avformatUrl = if (kind == DvrProxy.MKV) playUrl else null
        stream.tsUrl = if (kind == DvrProxy.TS) playUrl else null
        armTsIndex(server, upstreamUrl, kind == DvrProxy.TS, viaHtsp)
    }

    /** M838: timeshift features only if the pref is on and the server supports it. */
    private suspend fun timeshiftWanted(server: sk.tvhclient.shared.model.TvhServer): Boolean {
        if (!TimeshiftPref.get(ctx)) { tsUnknown = false; return false }
        val (reachable, caps) = withContext(Dispatchers.IO) {
            runCatching { HtspData.capabilities(server, System.currentTimeMillis() / 1000) }
                .getOrDefault(false to emptyList())
        }
        tsUnknown = !reachable
        return reachable && caps.contains("timeshift")
    }

    /**
     * M917 (issue #101): the server could not be asked whether it has timeshift (it was out of
     * reach at that moment). The answer used to stay "no" for as long as the player was open; now
     * the next channel asks again.
     */
    private var tsUnknown = false

    /** M838: the HTSP subscription, or the HTTP stream when it cannot be started. */
    private fun startHtspOrHttp(server: sk.tvhclient.shared.model.TvhServer, cid: Long, ts: Boolean, url: String) {
        if (actions.playHtspLive(server, cid, ts)) {
            stream.htspStream = true
            stream.htspLive = ts
        } else {
            stream.htspStream = false
            stream.htspLive = false
            actions.playLiveAuto(server, url)
        }
    }

    /**
     * M658: the first start after the activity starts (originally doPlay in the onStart lambda of PlayerUi).
     * HTSP channel -> subscription (with timeshift according to the pref + server support), otherwise HTTP;
     * a DVR recording with a login -> auto-detection of the auth (feeder / direct path).
     */
    fun playInitial(server: sk.tvhclient.shared.model.TvhServer, channelUuid: String?, directUrl: String?, streamUrl: String) {
        if (directUrl == null && channelUuid != null) live.playingUuid = channelUuid   // M903 (issue #69)
        live.firstStart = null   // M914
        val cid = channelUuid?.toLongOrNull()
        val htspMode = server.connectionMode == "htsp"
        if (cid != null && directUrl == null && htspMode) {
            // stream over HTSP (9982). Timeshift features only if the pref is on and the server supports it.
            stream.currentStreamUrl = streamUrl  // HTTP fallback for the reconnect/reparse stop
            val startIndex = live.index
            scope.launch {
                val ts = timeshiftWanted(server)
                // M739 (audit B8): a channel switch during the check started its own subscription —
                // the first channel must not replace it
                if (live.index != startIndex && actions.htspInitDone()) return@launch
                startHtspOrHttp(server, cid, ts, streamUrl)
                actions.setHtspInitDone(true)
                actions.pokeControls()
            }
        } else {
            // M802 (issue #36): a downloaded recording plays from the device — the proxy serves the
            // file under the recording's own URL, so the container check, the time index and
            // seeking work as with the server, and no connection is needed
            val localId = directUrl?.let { MediaFactory.stripCreds(it).substringAfter("/dvrfile/", "").substringBefore('?') }
            if (!localId.isNullOrBlank() && DownloadStore.localFile(server.id, localId) != null) {
                scope.launch {
                    val proxied = withContext(Dispatchers.IO) { DvrProxy.urlFor(server, streamUrl) }
                    val kind = withContext(Dispatchers.IO) { DvrProxy.container(server, streamUrl) }
                    val url = proxied ?: streamUrl
                    applyContainer(server, streamUrl, url, kind, viaHtsp = false)
                    stream.dvrViaFeeder = false
                    actions.playHttp(url)
                    actions.pokeControls()
                }
                return
            }
            // the HTTP recording / live paths (M254, M701, M703, M706)
            val startHttpPath: () -> Unit = {
                if (directUrl != null && server.username.isNotEmpty()) {
                    // M254: auto-detection of the auth. A digest-only server -> feeder
                    // (libVLC cannot do digest via the URL); basic/none -> the direct
                    // seekable path.
                    scope.launch {
                        // M701 (issue #19): digest-only -> the local proxy (DvrProxy), so libVLC seeks with
                        // its own Range requests in every container. The pipe feeder stays only as the
                        // fallback when the URL cannot be proxied.
                        val proxied: String? = withContext(Dispatchers.IO) {
                            if (DvrAuthProbe.needsFeeder(server, MediaFactory.stripCreds(streamUrl)))
                                DvrProxy.urlFor(server, streamUrl) ?: FEEDER
                            else null
                        }
                        // M703 (issue #19): Matroska recordings are demuxed by avformat (see
                        // StreamState.avformatUrl); the pipe feeder cannot seek anyway, so it is not probed
                        val url = proxied ?: streamUrl
                        // M706: a TS recording seeks by position (see StreamState.tsUrl)
                        val kind = if (proxied != FEEDER) withContext(Dispatchers.IO) {
                            DvrProxy.container(server, streamUrl)
                        } else null
                        applyContainer(server, streamUrl, url, kind, viaHtsp = false)   // M727
                        when (proxied) {
                            null -> { stream.dvrViaFeeder = false; actions.playHttp(streamUrl) }
                            FEEDER -> { stream.dvrViaFeeder = true; actions.playDvrViaFeeder(server, streamUrl) }
                            else -> { stream.dvrViaFeeder = false; actions.playHttp(proxied) }
                        }
                        actions.pokeControls()
                    }
                } else if (directUrl != null) {
                    // M703 (issue #19): a recording on a server without a login — the same container check
                    stream.dvrViaFeeder = false
                    scope.launch {
                        val kind = withContext(Dispatchers.IO) { DvrProxy.container(server, streamUrl) }
                        applyContainer(server, streamUrl, streamUrl, kind, viaHtsp = false)   // M706, M727
                        actions.playLiveAuto(server, streamUrl)
                        actions.pokeControls()
                    }
                } else {
                    stream.dvrViaFeeder = false
                    actions.playLiveAuto(server, streamUrl)
                    actions.pokeControls()
                }
            }
            if (directUrl != null && server.connectionMode == "htsp") {
                // M715: an HTSP account without an HTTP streaming right gets 403 from /dvrfile —
                // the recording is then read over HTSP behind DvrProxy (seek keeps working)
                scope.launch {
                    val proxied = withContext(Dispatchers.IO) {
                        if (DvrProxy.needsHtspFile(server, streamUrl)) DvrProxy.urlFor(server, streamUrl, viaHtsp = true) else null
                    }
                    if (proxied != null) {
                        val kind = withContext(Dispatchers.IO) { DvrProxy.containerHtsp(server, streamUrl) }
                        applyContainer(server, streamUrl, proxied, kind, viaHtsp = true)   // M727
                        stream.dvrViaFeeder = false
                        actions.playHttp(proxied)
                        actions.pokeControls()
                    } else startHttpPath()
                }
            } else startHttpPath()
        }
    }

    /** Selecting a channel from the list: if it is being archived, offer live/from start, otherwise switch. */
    fun selectChannelOrArchive(idx: Int, poke: Boolean = true) {
        val ch = live.channelsState.value.getOrNull(idx)
        val rec = ch?.let { c -> actions.recInProgressByChan().let { it[c.uuid] ?: it[c.name] } }
        if (rec != null && actions.isTvDevice() && ArchiveChoicePref.get(ctx)) {
            actions.setArchiveChoiceSel(0)
            actions.setArchiveChoiceIdx(idx)
            actions.closeChannelList()
        } else if (!live.isPlayingIndex(idx)) switchToIndex(idx, poke) else actions.pokeControls()
    }

    /** Resolves the choice for an archived channel: live (switches) or from start (starts the recording). */
    fun resolveArchiveChoice(fromStart: Boolean) {
        val idx = actions.archiveChoiceIdx()
        actions.setArchiveChoiceIdx(-1)
        if (idx < 0) return
        // M824: only the player's own list — [idx] was picked in it; the global list can meanwhile
        // belong to another screen
        val ch = live.channelsState.value.getOrNull(idx) ?: return
        if (!fromStart) {
            if (!live.isPlayingIndex(idx)) switchToIndex(idx) else actions.pokeControls()
            return
        }
        val rec = actions.recInProgressByChan().let { it[ch.uuid] ?: it[ch.name] }
        if (rec == null) {
            if (!live.isPlayingIndex(idx)) switchToIndex(idx)
            return
        }
        playRecordingFromStart(rec, ch.nowStart, ch.nowStop)
    }

    /**
     * M494: remember what is currently playing (TV). It is written at start and on
     * every channel switch, so that after the box is turned off and on the app carries on
     * where the user left off.
     */
    fun rememberPlayback() {
        if (!actions.isTvDevice()) return
        if (actions.dvrUuid() != null) return              // M497: the archive is not restored
        val srvId = (live.server ?: Tvh.store.active())?.id ?: return
        val uuid = live.currentUuid() ?: actions.intentUuid()
        LastPlayback.setLive(ctx, srvId, uuid, live.playKind)
    }

    /** Starts an ongoing recording from the start (a new PlayerActivity in DVR mode). */
    fun playRecordingFromStart(rec: sk.tvhclient.shared.model.DvrEntry, progStart: Long, progStop: Long) {
        val srv = live.server ?: return
        val url = Tvh.dvrUrl(srv, rec.uuid)
        val pStart = if (progStart > 0) progStart else rec.start
        val pStop = if (progStop > progStart && progStop > 0) progStop else rec.stop
        val nowSec = System.currentTimeMillis() / 1000
        val inProgress = pStart > 0 && nowSec < pStop
        val i = android.content.Intent(ctx, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_URL, url)
            putExtra(PlayerActivity.EXTRA_TITLE, rec.title)
            putExtra(PlayerActivity.EXTRA_DURATION_MS, rec.durationSec * 1000)
            putExtra(PlayerActivity.EXTRA_DVR_UUID, rec.uuid)
            PlayerActivity.putDvrInfo(this, rec)
            putExtra(PlayerActivity.EXTRA_DVR_RECORDING, inProgress)
            putExtra(PlayerActivity.EXTRA_DVR_PROG_START_SEC, pStart)
            putExtra(PlayerActivity.EXTRA_DVR_PROG_STOP_SEC, pStop)
            putExtra(PlayerActivity.EXTRA_DVR_REAL_START_SEC, rec.realStartSec)
            // where we came from (the live channel) -> back here after Back
            live.currentUuid()?.let { putExtra(PlayerActivity.EXTRA_RETURN_UUID, it) }
            putExtra(PlayerActivity.EXTRA_RETURN_TITLE, live.names.getOrElse(live.index) { "" })
        }
        runCatching { actions.startActivity(i) }
    }

    /** Switches to a specific channel by index, rebuilds the URL and loads it. */
    /** M739: the title / programme / highlight back on the channel that is playing (after a cancelled PIN). */
    private fun restorePreview() {
        val i = live.index
        if (i < 0) return
        live.indexState.value = i
        live.titleState.value = live.names.getOrElse(i) { "" }
        live.uuids.getOrNull(i)?.let { live.uuidState.value = it }
        live.showProgramme(live.channelsState.value.getOrNull(i))   // M824: the list [i] indexes
    }

    fun saveLastLive(serverId: String?, uuid: String?) {
        if (serverId == null || uuid == null) return
        if (live.playKind == "radio") LastRadio.set(ctx, serverId, uuid) else LastChannel.set(ctx, serverId, uuid)
    }

    /**
     * [restart] (M739, audit B3): reopen the CURRENT channel (a profile change). It used to set
     * live.index = -1 first — a cancelled PIN then left the index at -1 and CH+/CH- dead.
     *
     * [pinOkFor] (M914, issue #109): the channel the correct PIN was entered for just now. With
     * "Always ask" there is no unlocked time, so the call after the PIN found the channel locked and
     * asked again, forever.
     */
    fun switchToIndex(i: Int, poke: Boolean = true, restart: Boolean = false, pinOkFor: String? = null) {
        if (i < 0 || i >= live.uuids.size) return
        // the same channel -> do not load it again. M903 (issue #69): only when it really plays - after a
        // group change the index can sit on a channel that was never opened, and a first channel whose
        // PIN was cancelled is not playing either (picking it showed a black screen)
        if (live.isPlayingIndex(i) && !restart) { if (poke) actions.pokeControls(); return }
        val srv = live.server ?: return
        val uuid = live.uuids[i]
        // parental lock: a locked channel outside the 5-min window -> ask for the PIN
        if (uuid != pinOkFor && ParentalLock.channelNeedsPin(ctx, srv.id, uuid)) {
            // M739 (audit B2): a cancelled PIN puts the screen back on the channel that keeps playing
            // (fast zapping had already shown the locked channel's title, EPG and record target)
            actions.requestPin(onOk = {
                // M914: by the channel, the list may have changed while the prompt was open
                val j = if (live.uuids.getOrNull(i) == uuid) i else live.uuids.indexOf(uuid)
                if (j >= 0) switchToIndex(j, poke, restart, pinOkFor = uuid)
            }, onCancel = { restorePreview() }, channelIndex = i)
            return
        }
        // M392-fix3: the subtitle choice applies only to the current channel — when switching to ANOTHER
        // channel reset it to off (like HTSP: desiredSubName = null). M739 (audit B2): compared with
        // the channel actually PLAYING — fast zapping (ZapDebounce.preview) already sets uuidState to
        // the target, so the choice of the previous channel used to carry over.
        // M771 (issue #41): the stream opening then loads the new channel's remembered choice
        if (restart.not() && uuid != live.currentUuid()) {
            tracks.resetSubSession()   // M772
        }
        live.index = i
        live.indexState.value = i
        // M523: ONLY HERE, once the index already points to the NEW channel. The call at the start
        // of switchToIndex still read the old index, so the recording button
        // showed the state of the channel the user had just left — on a
        // recording channel "Record" and on a non-recording one "Cancel recording".
        actions.refreshDvrState()
        val name = live.names.getOrElse(i) { "" }
        live.titleState.value = name
        live.uuidState.value = uuid
        live.playingUuid = uuid   // M903 (issue #69)
        live.pinOwed = null       // M904 (issue #63): past the lock check above
        live.firstStart = null    // M914
        saveLastLive(srv.id, uuid)
        // M494: restore after an app restart. M811: only here, once the index points to the NEW
        // channel — the call at the start of switchToIndex still read the old index, so after a
        // power cycle the box resumed the channel the user had left.
        rememberPlayback()
        // a new channel = an unknown programme; hide the progress bar of the old programme
        // M824: from the player's own list (the one live.uuids / [i] belong to), not the global one
        live.showProgramme(live.channelsState.value.getOrNull(i))   // M652
        // M383: the profile is uniform for the whole server (the per-channel override was removed)
        val prof = srv.profile.ifBlank { "pass" }
        val url = Tvh.liveUrl(srv, uuid, name, prof)
        stream.currentStreamUrl = url
        actions.cancelReconnect()  // a new connection -> cancel the old attempts
        tracks.resetReparse()  // a new channel -> allow a one-off re-parse stop
        actions.setHasVideo(true)  // assume video; the check after Playing will correct it
        val cid = uuid.toLongOrNull()
        // M262: if the HTSP mode has not been determined yet (a switch before doPlay, e.g. leaving
        // the PIN prompt of a locked start-up channel), determine it here the same way as doPlay,
        // so that even the first switched channel gets HTSP/timeshift and not just HTTP.
        if (srv.connectionMode == "htsp" && cid != null && !actions.htspInitDone()) {
            actions.setHtspInitDone(true)
            scope.launch {
                val ts = timeshiftWanted(srv)
                if (live.index != i) return@launch   // M739 (audit B8): zapped on meanwhile
                startHtspOrHttp(srv, cid, ts, url)
                if (poke) actions.pokeControls()
            }
            return
        }
        if (stream.htspStream && cid != null && tsUnknown && !stream.htspLive) {   // M917 (issue #101)
            scope.launch {
                val ts = timeshiftWanted(srv)
                if (live.index != i) return@launch
                startHtspOrHttp(srv, cid, ts, url)
                if (poke) actions.pokeControls()
            }
            return
        }
        if (stream.htspStream && cid != null && actions.playHtspLive(srv, cid, stream.htspLive)) {
            if (poke) actions.pokeControls()
            return
        }
        actions.playLiveAuto(srv, url)
        if (poke) actions.pokeControls()
    }

    private companion object {
        /** M701: marker = the recording cannot be proxied, use the pipe feeder. */
        const val FEEDER = "\u0000feeder"
    }
}
