package sk.tvhclient.android

import androidx.compose.runtime.mutableStateOf
import sk.tvhclient.shared.model.TvhServer

/**
 * M639: the state of live playback (zapping) in one place — the node most of the
 * clusters of PlayerActivity reach for (liveUuids/liveIndex/playKind/server + compose states
 * for PlayerUi). For now just a data holder with no logic: the activity accesses it through
 * delegating properties with the original names, so the behaviour does not change. Further
 * splitting steps (context menu, groups, modern overlay, switchToIndex) will get
 * this object instead of a dozen lambdas.
 */
internal class LiveSession {
    // Live zapping (switching channels in the player)
    var uuids: List<String> = emptyList()
    var names: List<String> = emptyList()
    var index: Int = -1
    /**
     * M903 (issue #69): the uuid of the live channel that is really open. [index] is a place in the
     * shown list: switching the group moves it (to 0 when the channel is not in the group) and
     * zapping previews move [uuidState] before anything is opened. A reconnect, a replay and the
     * lock check must go by this one. null = no live channel opened yet (the first one may still
     * wait for its PIN), or a recording.
     */
    @Volatile var playingUuid: String? = null
    /** The live channel that plays; before the first one is opened, the one [index] points at. */
    fun currentUuid(): String? = playingUuid ?: uuids.getOrNull(index)
    /** [i] is the channel that already plays (picking it again must not reload it). */
    fun isPlayingIndex(i: Int): Boolean =
        i == index && playingUuid != null && uuids.getOrNull(i) == playingUuid && pinOwed != playingUuid
    /**
     * M904 (issue #63): the locked channel whose PIN was asked for on a return to the player and has
     * not been entered yet. The prompt can be left through the channel list; Play, a reconnect or
     * picking the channel again must not start it without the PIN. null = nothing owed.
     */
    @Volatile var pinOwed: String? = null
    /** The channel that is open waits for its PIN. */
    fun isPinOwed(): Boolean = pinOwed != null && pinOwed == currentUuid()
    /**
     * M914 (issues #81, #87): the first start of the channel the player was opened with, while it waits
     * for its PIN. The prompt can be left through the channel list and the PIN entered later through
     * Play - nothing is open then, so this has to run instead of a resume. null = started, or another
     * channel was opened.
     */
    var firstStart: (() -> Unit)? = null
    var playKind: String = "tv"
    var server: TvhServer? = null

    // compose states for PlayerUi
    val titleState = mutableStateOf("")
    val uuidState = mutableStateOf<String?>(null)
    val progStartState = mutableStateOf(0L)
    val progStopState = mutableStateOf(0L)
    val progTitleState = mutableStateOf("")
    val nextTitleState = mutableStateOf("")
    val nextStartState = mutableStateOf(0L)
    val nextStopState = mutableStateOf(0L)
    val indexState = mutableStateOf(-1)
    val channelsState = mutableStateOf<List<LivePlaylist.LiveChannel>>(emptyList())
    /** M407: an increment = a new channel/preview — PlayerUi restarts the zapping bar timer. */
    val zapPokeState = mutableStateOf(0)

    /**
     * M826 (B3): the switching list as a whole — the rows ([channelsState]) and the [uuids] / [names]
     * derived from them are set together, so an index is valid in all three. The index is the
     * caller's business (it depends on why the list changed).
     */
    fun setList(list: List<LivePlaylist.LiveChannel>) {
        channelsState.value = list
        uuids = list.map { it.uuid }
        names = list.map { it.name }
    }

    /** M652: now/next programme of channel [ch] into the compose states (null = unknown programme, hide the progress). */
    fun showProgramme(ch: LivePlaylist.LiveChannel?) {
        progStartState.value = ch?.nowStart ?: 0L
        progStopState.value = ch?.nowStop ?: 0L
        progTitleState.value = ch?.nowTitle ?: ""
        nextTitleState.value = ch?.nextTitle ?: ""
        nextStartState.value = ch?.nextStart ?: 0L
        nextStopState.value = ch?.nextStop ?: 0L
        zapPokeState.value = zapPokeState.value + 1
    }

    /** The channel at the current index according to the compose state (indexState), null if out of range. */
    fun currentChannel(): LivePlaylist.LiveChannel? = channelsState.value.getOrNull(indexState.value)
}
