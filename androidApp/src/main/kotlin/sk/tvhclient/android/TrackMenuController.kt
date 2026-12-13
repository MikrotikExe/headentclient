package sk.tvhclient.android

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.MediaPlayer
import sk.tvhclient.shared.Tvh

/**
 * M671: track menu actions (audio / subtitles / profile) extracted from PlayerActivity — the state is
 * held by [TrackState] (M637); these are the operations on the player and the server: HTSP subtitle
 * selection (our own decoder), opening the profile menu with the list from the server (M383), a profile
 * change = new server default + stream restart, and D-pad selection of an item in the open menu.
 */
internal class TrackMenuController(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val tracks: TrackState,
    private val live: LiveSession,
    private val stream: StreamState,
    private val player: () -> MediaPlayer?,
    private val hooks: Hooks
) {
    interface Hooks {
        fun subtitleReset()
        /** M808: which teletext page is shown as subtitles (hex number, e.g. 0x888); -1 = none. */
        fun selectTeletextSub(page: Int)
        /** Restart of the current channel after a profile change (liveIndex = -1; switchToIndex(i, poke = false)). */
        fun restartCurrentChannel()
    }

    /** HTSP subtitle selection: remember the wanted language and try to set it in libVLC straight away; if the
     *  track is not there yet (the language has not spoken), it is applied on ESAdded. id < 0 = Off. */
    fun pickHtspSpu(esIndex: Int, remember: Boolean = true) {
        tracks.selectedSubEs.value = esIndex
        val ttxPage = ttxSubPageOf(esIndex)   // M808: -1 = not a teletext subtitle page
        // M771 / M772: a choice made by hand holds for the programme and is remembered (series / channel)
        if (remember) tracks.rememberUserPick(
            // M808: teletext is remembered by its name — by language it would come back as the DVB track
            if (ttxPage >= 0) "n:" + ttxSubName(ttxPage)
            else sk.tvhclient.shared.subs.SubtitleChoice.valueFor(htspSubTracks().firstOrNull { it.id == esIndex })
        )
        // We decode and render DVB subtitles ourselves; they do not go into libVLC. Selection = which ES to decode.
        hooks.subtitleReset()
        hooks.selectTeletextSub(ttxPage)   // M808: any other choice turns the teletext subtitles off
        if (ttxPage >= 0) {
            // M808: teletext subtitles come from our teletext decoder — the DVB decoder and libVLC's captions off
            stream.htspFeeder?.selectSubtitle(-1)
            runCatching { player()?.let { if (it.spuTrack >= 0) it.spuTrack = -1 } }
            return
        }
        if (esIndex >= CC_ID_BASE) {
            // M755: closed captions live inside the video and libVLC renders them — our DVB decoder off
            stream.htspFeeder?.selectSubtitle(-1)
            runCatching { player()?.spuTrack = esIndex - CC_ID_BASE }
            return
        }
        // a DVB stream or Off: libVLC's own caption track (if one was on) goes off
        runCatching { player()?.let { if (it.spuTrack >= 0) it.spuTrack = -1 } }
        stream.htspFeeder?.selectSubtitle(esIndex)
    }

    /** M772: the HTSP subtitle choices — the server's DVB streams plus libVLC's closed captions (ids above [CC_ID_BASE]). */
    private fun htspSubTracks(): List<sk.tvhclient.shared.subs.SubtitleChoice.Track> {
        val dvb = (stream.htspFeeder?.subtitleStreams ?: emptyList()).map {
            sk.tvhclient.shared.subs.SubtitleChoice.Track(
                it.esIndex, iso639to1(it.language) ?: it.language.lowercase().ifBlank { null }, it.language
            )
        }
        val cc = runCatching { player()?.ccTrackItems() }.getOrNull().orEmpty().map {
            sk.tvhclient.shared.subs.SubtitleChoice.Track(it.id, null, it.name, cc = true)
        }
        // M808: teletext subtitle pages, after the DVB streams (DVB wins within a language). The
        // language is known only when the server announces a single one for the channel's pages.
        val ttxLang = (stream.htspFeeder?.teletextSubLangs ?: emptyList())
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().singleOrNull()
            ?.let { iso639to1(it) ?: it.lowercase() }
        val ttx = tracks.teletextSubPages().map {
            sk.tvhclient.shared.subs.SubtitleChoice.Track(TTX_SUB_ID_BASE + it, ttxLang, ttxSubName(it))
        }
        return dvb + ttx + cc
    }

    /**
     * M772: HTSP live — turn on what the programme should show (remembered choice / priority languages)
     * or switch off. Called when the subtitle list arrives, when libVLC adds a track (closed captions)
     * and when the programme changes; changes nothing when the wanted state is already on.
     */
    fun applyAutoHtsp() {
        if (!stream.htspStream) return
        when (val d = tracks.decideSubtitles(htspSubTracks())) {
            is sk.tvhclient.shared.subs.SubtitleChoice.Decision.Pick ->
                if (tracks.selectedSubEs.value != d.id) pickHtspSpu(d.id, remember = false)
            sk.tvhclient.shared.subs.SubtitleChoice.Decision.Off ->
                if (tracks.selectedSubEs.value != -1) pickHtspSpu(-1, remember = false)
            sk.tvhclient.shared.subs.SubtitleChoice.Decision.Keep -> {}
        }
    }

    fun openProfileMenu() {
        val srv = live.server ?: return
        // immediate fallback, the server may replace the list with its own right afterwards
        if (tracks.profileItems.value.isEmpty()) {
            tracks.profileItems.value =
                ChannelPrefs.profileOptions.map { it.first }.filter { it.isNotBlank() }
        }
        scope.launch {
            val list = withContext(Dispatchers.IO) { Tvh.streamProfiles(srv) }
            if (list.isNotEmpty()) tracks.profileItems.value = list
        }
        tracks.openProfileMenu()
    }

    /** M383: a new profile = a new SERVER default (applies to all further channels,
     *  survives a restart; the same value is in Settings -> server -> Edit).
     *  The stream is restarted with the new URL. */
    fun applyProfileChange(profile: String) {
        val srv = live.server ?: return
        if (profile.isBlank() || profile == srv.profile) return
        // M392: reconcile the wanted state with the actual state before the restart (also covers
        // the case where the user switched subtitles via the touch menu in the meantime)
        if (!stream.htspStream) tracks.captureHttpSpuFromPlayer()
        val updated = srv.copy(profile = profile)
        Tvh.store.upsert(updated)
        live.server = updated
        tracks.currentProfile.value = profile
        hooks.restartCurrentChannel()
    }

    /** D-pad OK in the open track menu: apply the highlighted item and close the menu. */
    fun selectAtNav() {
        val mp = player() ?: return
        val htspStream = stream.htspStream
        val ids = tracks.menuIds(htspStream)
        val id = ids.getOrNull(tracks.navIndex.value) ?: return
        when {
            tracks.menuKind == "profile" -> {
                tracks.profileItems.value.getOrNull(id)?.let { applyProfileChange(it) }
            }
            tracks.menuKind == "audio" && ExoLive.active -> {   // M867
                val exo = ExoLive.engine
                exo?.selectAudio(id)
                val sid = Tvh.store.active()?.id
                val uuid = live.uuidState.value
                val name = exo?.audioItems()?.firstOrNull { it.id == id }?.name
                if (sid != null && uuid != null && !name.isNullOrBlank()) ChannelPrefs.setLastAudio(ctx, sid, uuid, name)
            }
            tracks.menuKind == "audio" -> {
                mp.audioTrack = id
                AudioSessionPick.set(mp, id)   // M782: kept over a seek / reconnect
                // M378: remember the manual selection for the channel from the TV menu too (D-pad);
                // previously it was stored only from the touch menu, so on TV the
                // choice was "forgotten" after switching channel
                val sid = Tvh.store.active()?.id
                val uuid = live.uuidState.value
                if (sid != null && uuid != null) {
                    val name = mp.audioTrackItems().firstOrNull { it.id == id }?.name
                    if (!name.isNullOrBlank()) ChannelPrefs.setLastAudio(ctx, sid, uuid, name)
                }
            }
            htspStream -> pickHtspSpu(id)
            ExoLive.active -> ExoLive.pickText(id)   // M872: ExoPlayer's own subtitle tracks (HTTP); M879: teletext pages
            else -> {
                mp.spuTrack = id
                tracks.httpSpuUserPick(id)   // M392-fix: overwrites the persistent wanted state
            }
        }
        tracks.closeMenu()
    }
}
