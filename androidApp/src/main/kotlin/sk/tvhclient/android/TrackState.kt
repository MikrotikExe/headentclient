package sk.tvhclient.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import org.videolan.libvlc.MediaPlayer

/**
 * M637: track state (audio / subtitles / profile) in the player, extracted from PlayerActivity.
 *
 * Holds the compose states for the track menu (open signals, navigation, list version),
 * the HTSP subtitle selection (our own DVB decoder — [selectedSubEs]), the automatic subtitle choice
 * (M772: remembered per programme / channel, priority languages; enforced on every ESAdded),
 * the profile switcher state (M383) and two timers: repeated refresh of the track list after start
 * (ESAdded does not arrive reliably) and a one-off re-parse when the audio tracks have no language.
 *
 * Whatever changes the stream (profile selection, writing the last audio track, switching channel) stays
 * in the activity — only [player] and [htspFeeder] come in here, as lambdas.
 */
internal class TrackState(
    private val ctx: Context,
    private val player: () -> MediaPlayer?,
    private val htspFeeder: () -> HtspTsFeeder?,
    /** M771 (issue #41): server id + uuid of the live channel PLAYING now; null = not live (a recording). */
    val liveKey: () -> Pair<String, String>? = { null },
    /** M772: the title of the programme playing now (live: the channel's EPG; a recording: its title). */
    val programmeTitle: () -> String? = { null },
    /** M808: the teletext subtitle pages found on the HTSP channel playing now (hex numbers, e.g. 0x888). */
    val teletextSubPages: () -> List<Int> = { emptyList() }
) {
    init { AudioSessionPick.name = null }   // M782: a new player starts without the previous one's pick
    // HTSP subtitles: we take the complete language list from the metadata (feeder.subtitleStreams),
    // not from libVLC (which only has the languages that have already "spoken"). We map the selection to the real
    // libVLC track by the English language name (libVLC does not tag DVB subtitles with a code).
    val selectedSubEs = mutableStateOf(-1)  // -1 = Off
    var desiredSubName: String? = null   // English name of the selected language (null = off)

    // signals for PlayerUi (increment = open)
    val openAudioSignal = mutableStateOf(0)
    val openSpuSignal = mutableStateOf(0)
    val openProfileSignal = mutableStateOf(0)
    val closeMenuSignal = mutableStateOf(0)
    // M383: stream profile switcher in the player (HTTP live only)
    val profileItems = mutableStateOf<List<String>>(emptyList())
    val currentProfile = mutableStateOf("")
    // M383-fix: availability MUST be compose state — otherwise the UI would not learn about the change
    val profileSwitch = mutableStateOf(false)
    // Track menu navigation (audio/subtitles) from the Activity
    val navIndex = mutableStateOf(0)
    // Track list version — incremented when libVLC adds/removes a track (ESAdded/ESDeleted).
    val listVersion = mutableStateOf(0)
    var menuKind = "audio"

    fun bumpListVersion() { listVersion.value = listVersion.value + 1 }

    fun openAudioMenu() { menuKind = "audio"; navIndex.value = 0; openAudioSignal.value++ }
    fun openSpuMenu() { menuKind = "spu"; navIndex.value = 0; openSpuSignal.value++ }
    /** Opens the profile menu; the item list is supplied by the activity (the server may replace it later). */
    fun openProfileMenu() { menuKind = "profile"; navIndex.value = 0; openProfileSignal.value++ }
    fun closeMenu() { closeMenuSignal.value++ }

    /** Ids of the items of the currently open menu in display order (for D-pad selection). */
    fun menuIds(htspStream: Boolean): List<Int> {
        val mp = player() ?: return emptyList()
        if (menuKind == "profile") return profileItems.value.indices.toList()
        return if (menuKind == "audio") {
            if (ExoLive.active) ExoLive.engine?.audioItems()?.map { it.id } ?: emptyList()   // M867
            else mp.audioTrackItems().map { it.id }
        } else {
            val spu = if (htspStream) htspSpuItems() + ttxSpuItems() + mp.ccTrackItems()   // M755, M808
                else if (ExoLive.active) ExoLive.engine?.textItems() ?: emptyList()   // M872
                else mp.spuTrackItems()
            listOf(-1) + spu.map { it.id }  // -1 = Off
        }
    }

    /** HTSP: the complete list of subtitle languages from the metadata (the same on every device,
     *  regardless of whether the language has already "spoken"). id = HTSP stream index. */
    fun htspSpuItems(): List<TrackItem> {
        val subs = htspFeeder()?.subtitleStreams ?: return emptyList()
        // M491: track name when the language cannot be determined — it was hard-coded in Slovak
        return subs.map { TrackItem(it.esIndex, langDisplay(it.language) ?: ctx.getString(R.string.sub_dvb)) }
    }

    /** M808: HTSP — the channel's teletext subtitle pages as menu items (ids from [TTX_SUB_ID_BASE]), after the DVB ones. */
    fun ttxSpuItems(): List<TrackItem> = teletextSubPages().map {
        TrackItem(TTX_SUB_ID_BASE + it, ctx.getString(R.string.sub_teletext, sk.tvhclient.shared.teletext.TeletextSubtitles.pageLabel(it)))
    }

    /** Sets the libVLC subtitle track by the wanted (English) language name, if it already exists. */
    fun applyDesiredSpu() {
        val mp = player() ?: return
        val want = desiredSubName ?: return
        val tracks = mp.spuTracks ?: return
        val m = tracks.firstOrNull { it.id >= 0 && (it.name?.contains(want, ignoreCase = true) == true) } ?: return
        if (mp.spuTrack != m.id) mp.spuTrack = m.id
    }

    // ---- M772: automatic subtitle choice (shared logic: sk.tvhclient.shared.subs.SubtitleChoice) ----
    // The choice made by hand in this programme on this channel (the value format of SubtitleChoice);
    // it wins over everything until the channel or the programme changes. It replaces M392's
    // httpSpuWantOff / httpSpuWantName and also covers the stream restart after a profile change.
    private var sessionPick: String? = null
    private var sessionFor: String? = null

    /** The channel + programme the current session pick belongs to. */
    private fun contextKey(): String =
        (liveKey()?.second ?: "rec") + "|" + (sk.tvhclient.shared.subs.SubtitleChoice.titleKey(programmeTitle()) ?: "")

    private fun ensureSession() {
        val k = contextKey()
        if (k == sessionFor) return
        // the EPG title only arrived now (same channel, no programme before) — the pick made meanwhile stays
        val old = sessionFor
        val titleArrived = old != null && old.endsWith("|") && k.startsWith(old)
        sessionFor = k
        if (!titleArrived) sessionPick = null
    }

    /** M772: a different channel — the previous channel's hand-made choice does not carry over. */
    fun resetSubSession() { sessionPick = null; sessionFor = null; AudioSessionPick.name = null; audioFor = null }

    // ---- M782: the audio track chosen by hand survives a rebuilt stream ----
    // A seek in a recording (and a reconnect) opens the stream afresh and libVLC starts with its
    // default audio track again; reported on the forum as "scrubbing resets the audio track".
    private var audioFor: String? = null

    /** Called together with the subtitle restore (Playing, ESAdded, ESSelected) for streams libVLC plays itself. */
    fun restoreSessionAudio() {
        val k = contextKey()
        if (k != audioFor) {
            // another channel or programme; the EPG title merely arriving keeps the pick (as with subtitles)
            val old = audioFor
            val titleArrived = old != null && old.endsWith("|") && k.startsWith(old)
            audioFor = k
            if (!titleArrived) AudioSessionPick.name = null
        }
        val want = AudioSessionPick.name ?: return
        val mp = player() ?: return
        runCatching {
            val real = mp.audioTracks?.filter { it.id >= 0 } ?: return
            val cur = real.firstOrNull { it.id == mp.audioTrack }?.name
            if (cur == want) return
            val m = real.firstOrNull { it.name == want } ?: return
            mp.audioTrack = m.id
        }
    }

    /** The remembered value: this programme's hand-made choice, then the series, then the channel. */
    private fun rememberedValue(): String? {
        ensureSession()
        sessionPick?.let { return it }
        if (!SubtitlePref.remember(ctx)) return null
        sk.tvhclient.shared.subs.SubtitleChoice.titleKey(programmeTitle())?.let { k ->
            SubtitleMemory.get(ctx, k)?.let { return it }
        }
        val (sid, uuid) = liveKey() ?: return null
        return sk.tvhclient.shared.subs.SubtitleChoice.normalizeValue(ChannelPrefs.getLastSub(ctx, sid, uuid)) { iso639to1(it) }
    }

    /** M772: what the current programme should show among [tracks]. */
    fun decideSubtitles(tracks: List<sk.tvhclient.shared.subs.SubtitleChoice.Track>): sk.tvhclient.shared.subs.SubtitleChoice.Decision =
        sk.tvhclient.shared.subs.SubtitleChoice.decide(
            rememberedValue(), SubtitlePref.autoOn(ctx), SubtitlePref.langs(ctx), tracks
        ) { t, code ->
            // M773: a known language decides alone; the track name is only a fallback for a track without one
            val lang = t.lang
            if (lang != null && lang.length == 2) lang == code else AudioPref.matches(t.name, code)
        }

    /**
     * M772: a choice made by hand (D-pad or touch menu, HTSP or HTTP) — it holds for this programme and,
     * with "Remember subtitles per programme", it is stored for the series (or for the channel when the
     * EPG has no programme). A short toast says what was remembered.
     */
    fun rememberUserPick(value: String) {
        ensureSession()
        sessionPick = value
        if (!SubtitlePref.remember(ctx)) return
        val title = programmeTitle()?.trim().orEmpty()
        val key = sk.tvhclient.shared.subs.SubtitleChoice.titleKey(title)
        if (key != null) {
            SubtitleMemory.set(ctx, key, value)
            val msg = if (value == sk.tvhclient.shared.subs.SubtitleChoice.OFF) R.string.sub_saved_off else R.string.sub_saved_on
            runCatching { android.widget.Toast.makeText(ctx, ctx.getString(msg, title), android.widget.Toast.LENGTH_SHORT).show() }
            return
        }
        liveKey()?.let { (sid, uuid) -> ChannelPrefs.setLastSub(ctx, sid, uuid, value) }
    }

    /** The libVLC subtitle tracks of the stream as SubtitleChoice tracks (raw names, ISO 639-1 languages). */
    private fun vlcSubTracks(mp: MediaPlayer): List<sk.tvhclient.shared.subs.SubtitleChoice.Track> {
        val descs = runCatching { mp.spuTracks }.getOrNull() ?: return emptyList()
        val langs = mp.trackLanguages()
        val ttx = mp.teletextTrackIds()   // MXT2
        return descs.filter { it.id >= 0 }.map { d ->
            val name = d.name ?: ""
            sk.tvhclient.shared.subs.SubtitleChoice.Track(
                d.id, iso639to1(langs[d.id]) ?: langs[d.id]?.lowercase()?.ifBlank { null }, name,
                cc = name.contains("caption", ignoreCase = true),
                teletext = d.id in ttx || sk.tvhclient.shared.subs.SubtitleChoice.isTeletextName(name)
            )
        }
    }

    /**
     * M392-fix / M772: subtitles of a stream played by libVLC itself (HTTP live and recordings) — called on
     * Playing, ESAdded, ESSelected and when the programme changes. HTSP live has its own decoder
     * ([TrackMenuController.applyAutoHtsp]).
     */
    fun applyPendingSpuRestore(htspStream: Boolean, @Suppress("UNUSED_PARAMETER") seekable: Boolean) {
        if (htspStream) return
        val mp = player() ?: return
        val tracks = vlcSubTracks(mp)
        when (val d = decideSubtitles(tracks)) {
            is sk.tvhclient.shared.subs.SubtitleChoice.Decision.Pick -> if (mp.spuTrack != d.id) mp.spuTrack = d.id
            sk.tvhclient.shared.subs.SubtitleChoice.Decision.Off -> if (mp.spuTrack != -1) mp.spuTrack = -1
            sk.tvhclient.shared.subs.SubtitleChoice.Decision.Keep -> {
                // MXT2: libVLC selects its teletext track on its own (seen on Czech public channels:
                // the whole page 100 drawn over the picture). Only a pick by hand (remembered by its
                // name, so the decision above returns Pick for it) may keep it.
                val cur = mp.spuTrack
                if (cur >= 0 && tracks.any { it.id == cur && it.teletext }) mp.spuTrack = -1
            }
        }
    }

    /** M392-fix / M772: manual subtitle selection of a libVLC stream (both D-pad and touch menu). */
    fun httpSpuUserPick(id: Int) {
        val mp = player()
        val track = if (id >= 0 && mp != null) vlcSubTracks(mp).firstOrNull { it.id == id } else null
        rememberUserPick(sk.tvhclient.shared.subs.SubtitleChoice.valueFor(track))
    }

    /** M392: keep the current choice over the stream restart on a profile change (not stored, this programme only). */
    fun captureHttpSpuFromPlayer() {
        val mp = player() ?: return
        val cur = runCatching { mp.spuTrack }.getOrDefault(-1)
        ensureSession()
        sessionPick = sk.tvhclient.shared.subs.SubtitleChoice.valueFor(
            if (cur >= 0) vlcSubTracks(mp).firstOrNull { it.id == cur } else null
        )
    }

    // ---- track list refresh after start ----
    // Tracks and DVB subtitle tracks only appear a few seconds after start. On some
    // streams ESAdded does not arrive reliably, so after Event.Playing we poll briefly and refresh
    // any open track menu (by incrementing listVersion) until the tracks fill in.
    private val refreshHandler = Handler(Looper.getMainLooper())
    fun scheduleRefresh() {
        refreshHandler.removeCallbacksAndMessages(null)
        // several waves over ~8 s — enough for the languages and the DVB subtitles to finish parsing
        for (delay in longArrayOf(800L, 1600L, 2600L, 4000L, 6000L, 8000L)) {
            refreshHandler.postDelayed({ bumpListVersion() }, delay)
        }
    }
    fun cancelRefresh() = refreshHandler.removeCallbacksAndMessages(null)

    // ---- one-off re-parse because of the tracks ----
    // If no audio track has a language after start, libVLC created the ES before it had parsed the PMT
    // with the language descriptors (common on multi-audio TS). Only a fresh attach to the stream helps.
    // We do it ONCE per channel and ONLY when the languages are genuinely missing (otherwise no needless flicker).
    private var reparseDone = false
    private val reparseHandler = Handler(Looper.getMainLooper())
    fun maybeReparse(htspStream: () -> Boolean, seekable: () -> Boolean, reconnect: () -> Unit) {
        if (reparseDone || seekable() || htspStream()) return  // HTSP takes the languages from the PMT
        reparseHandler.removeCallbacksAndMessages(null)
        reparseHandler.postDelayed({
            val mp = player()
            if (reparseDone || seekable() || htspStream() || mp == null) return@postDelayed
            val langs = runCatching { mp.trackLanguages() }.getOrDefault(emptyMap())
            val anyLang = langs.values.any { !it.isNullOrBlank() && !it.equals("und", true) }
            reparseDone = true  // either way, try only once
            // re-attach via the PROVEN reconnect path (it recovers by itself and fills the tracks)
            if (!anyLang) reconnect()
        }, 1800)
    }

    /** New channel -> allow a one-off track re-parse. */
    fun resetReparse() { reparseDone = false; reparseHandler.removeCallbacksAndMessages(null); cancelSync() }

    // ---- M833: one run per burst of libVLC track events ----
    // Playing and every ESAdded / ESDeleted / ESSelected used to run the subtitle and audio restore
    // at once, each reading the track lists over JNI on the main thread; a zap delivers 5-15 such
    // events within a second. The requests are now collected and run together [SYNC_DELAY_MS] after
    // the FIRST event of a burst (the delay is not pushed back by later events, so a long burst
    // cannot starve it), and an event arriving after a run schedules the next one — the last state
    // is always processed.
    private val syncHandler = Handler(Looper.getMainLooper())
    private val syncLock = Any()
    private var syncMask = 0
    private var syncPosted = false

    /** Asks for the [what] part (SYNC_* bits) of the restore; [run] gets all the parts collected meanwhile. */
    fun requestSync(what: Int, run: (Int) -> Unit) {
        synchronized(syncLock) {
            syncMask = syncMask or what
            if (syncPosted) return
            syncPosted = true
        }
        syncHandler.postDelayed({
            val mask = synchronized(syncLock) {
                syncPosted = false
                val m = syncMask
                syncMask = 0
                m
            }
            if (mask != 0) run(mask)
        }, SYNC_DELAY_MS)
    }

    /** M833: drops a pending run (a new channel, the end of the player). */
    fun cancelSync() {
        synchronized(syncLock) { syncMask = 0; syncPosted = false }
        syncHandler.removeCallbacksAndMessages(null)
    }

    fun destroy() {
        refreshHandler.removeCallbacksAndMessages(null)
        reparseHandler.removeCallbacksAndMessages(null)
        cancelSync()   // M833
    }

    companion object {
        // M833: the parts of the coalesced restore
        const val SYNC_SPU_RESTORE = 1
        const val SYNC_AUDIO = 2
        const val SYNC_DESIRED_SPU = 4
        private const val SYNC_DELAY_MS = 100L
    }
}

/**
 * MXT2: ids of the libVLC subtitle tracks whose codec is teletext (libVLC-Android reports the codec
 * description, possibly translated, or the fourcc "telx" — see [sk.tvhclient.shared.subs.SubtitleChoice.isTeletextName]).
 */
internal fun MediaPlayer.teletextTrackIds(): Set<Int> {
    val out = HashSet<Int>()
    val m = media ?: return out
    try {
        val count = m.trackCount
        for (i in 0 until count) {
            val t = m.getTrack(i) ?: continue
            if (t.type != org.videolan.libvlc.interfaces.IMedia.Track.Type.Text) continue
            if (sk.tvhclient.shared.subs.SubtitleChoice.isTeletextName(t.codec)) out.add(t.id)
        }
    } catch (_: Throwable) {
    } finally {
        runCatching { m.release() }
    }
    return out
}

/**
 * M808: teletext subtitle pages in the HTSP subtitle menu — id = [TTX_SUB_ID_BASE] + the page number
 * (hex, 0x100..0x899). Above every HTSP stream index and below [CC_ID_BASE].
 */
internal const val TTX_SUB_ID_BASE = 500_000

/** M808: the teletext page of a subtitle menu id, -1 when the id is not a teletext one. */
internal fun ttxSubPageOf(id: Int): Int = if (id in TTX_SUB_ID_BASE until CC_ID_BASE) id - TTX_SUB_ID_BASE else -1

/** M808: the name a teletext subtitle page is remembered under (not translated, so it survives a language change). */
internal fun ttxSubName(page: Int): String = "Teletext " + sk.tvhclient.shared.teletext.TeletextSubtitles.pageLabel(page)

/**
 * M782 / M784: the name of the audio track wanted for what is playing now (libVLC's own track
 * name): picked by hand in a track menu (touch or D-pad), or chosen automatically at the start
 * (remembered for the channel / preferred language). Read by [TrackState.restoreSessionAudio].
 */
internal object AudioSessionPick {
    @Volatile var name: String? = null
    fun set(player: org.videolan.libvlc.MediaPlayer, id: Int) {
        name = runCatching { player.audioTracks?.firstOrNull { it.id == id }?.name }.getOrNull()?.ifBlank { null }
    }
}
