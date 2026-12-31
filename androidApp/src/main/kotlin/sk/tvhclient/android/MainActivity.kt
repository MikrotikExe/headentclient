package sk.tvhclient.android

import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.focusGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.automirrored.filled.Dvr
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.SideEffect
import androidx.core.view.WindowCompat
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import sk.tvhclient.shared.model.TvhServer

/** Bridge between the coloured remote-control buttons (dispatchKeyEvent) and the Compose tabs. */
object TabController {
    val requested = mutableStateOf(-1)
    fun request(tab: Int) { requested.value = tab }
    // EPG (TV guide) key of the remote -> open the grid in Channels
    val epgGrid = mutableStateOf(0)
    // M827 (C1): the request to open the guide as ONE immutable value — it used to be five separate
    // vars, each writable from anywhere. It is a plain field (not a compose state) on purpose: the
    // hosts read it during composition and must not be recomposed by it; [epgGrid] is the signal.
    data class EpgOpenRequest(
        val fromPlayer: Boolean = false,
        val returnUuid: String? = null,
        // M591: the grid should open right at the radio stations (from the radio player)
        val radio: Boolean = false,
        // Open the grid also on a fresh mount of Channels (e.g. from the modern Home
        // screen) — without this the baseline would swallow the signal and only the list would open.
        val coldOpen: Boolean = false,
        // M397: one-shot flag "open the grid now" — the hosts consume it already
        // during composition, so the intro screen has no time to flash
        val pending: Boolean = false,
        // MXS2 (phone): opened from the Home screen — the grid's BACK returns to Home, not to the
        // Channels tab that hosts the grid
        val fromHome: Boolean = false
    )
    private var epgRequest = EpgOpenRequest()
    // M827: the old names stay as read-only views of the request; it is written only by the
    // functions below
    val epgFromPlayer: Boolean get() = epgRequest.fromPlayer
    val epgReturnUuid: String? get() = epgRequest.returnUuid
    val epgRadio: Boolean get() = epgRequest.radio
    val epgColdOpen: Boolean get() = epgRequest.coldOpen
    val epgPending: Boolean get() = epgRequest.pending
    val epgFromHome: Boolean get() = epgRequest.fromHome   // MXS2
    // M827: [coldOpen] true sets the flag, false leaves it as it is (as before, when the caller set
    // it itself just before the call)
    fun openEpgGrid(fromPlayer: Boolean = false, returnUuid: String? = null, radio: Boolean = false, coldOpen: Boolean = false,
                    fromHome: Boolean = false) {
        epgRequest = epgRequest.copy(
            fromPlayer = fromPlayer, returnUuid = returnUuid,
            radio = radio,   // M591
            fromHome = fromHome,   // MXS2: every opening states it anew
            coldOpen = coldOpen || epgRequest.coldOpen,
            pending = true
        )
        epgGrid.value = epgGrid.value + 1
    }
    // M813: forget where the guide was opened from (the player's channel, the radio group). Until now
    // only the grid's BACK did it, so after leaving the grid another way the next opening still
    // focused on / returned to the old player channel or stayed in the radio group.
    fun clearEpgOrigin() {
        epgRequest = epgRequest.copy(fromPlayer = false, returnUuid = null, radio = false, fromHome = false)
    }
    // MXS2: the grid's BACK took the way back to Home
    fun clearEpgFromHome() {
        epgRequest = epgRequest.copy(fromHome = false)
    }
    // M827: the grid's BACK took the way back to the player — the radio flag stays (the caller
    // still reads it for the kind of the player)
    fun clearEpgReturn() {
        epgRequest = epgRequest.copy(fromPlayer = false, returnUuid = null)
    }
    // M827: the Channels tab was reset — only "from the player" is dropped
    fun clearEpgFromPlayer() {
        epgRequest = epgRequest.copy(fromPlayer = false)
    }
    // M827: the host has taken the "open the grid now" flag (M397)
    fun consumeEpgPending() {
        epgRequest = epgRequest.copy(pending = false)
    }
    // M827: Channels has been mounted with the cold-open baseline
    fun consumeEpgColdOpen() {
        epgRequest = epgRequest.copy(coldOpen = false)
    }
    // INFO key -> detail of the selected programme (in the grid)
    val infoKey = mutableStateOf(0)
    fun pressInfo() { infoKey.value = infoKey.value + 1 }
    // whether changes were made in the current settings subsection (for the confirmation when leaving)
    val settingsDirty = mutableStateOf(false)
    // M389-fix: true = changes with an explicit Save (server form) -> "without saving" dialog
    val settingsDirtyUnsaved = mutableStateOf(false)
    // incrementing it forces a reload of channels/radios/archive/EPG (after saving/changing a server)
    val dataReload = mutableStateOf(0)
}

class MainActivity : ComponentActivity() {

    /** M429 (TV only): when the user leaves the app and the player hangs in a PiP
     *  thumbnail, close it along with the pinned window. PiP on TV only lives inside
     *  the app (a thumbnail over the TV guide); it has no business over the launcher/YouTube.
     *  It does not concern phones — there PiP over other apps is desirable. */
    override fun onStop() {
        super.onStop()
        val isTv = isTvUiMode(this)   // M679
        if (isTv && !isChangingConfigurations) {
            PlayerActivity.closeIfInPip()
        }
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    /**
     * M494: after the app starts, continue where the user left off (TV only).
     *
     * Only on a COLD start — `savedInstanceState != null` means the activity is
     * merely being recreated (rotation, return from the background) and opening the player
     * again would throw the user out of the list. The return from the player
     * (open_epg) is skipped likewise, otherwise it would immediately open again and
     * could not be left.
     */
    private fun maybeResumeLastPlayback(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return
        if (intent?.getBooleanExtra("open_epg", false) == true) return
        if (!isTvUiMode(this)) return   // M679
        if (!ResumeLastPref.get(this)) return
        // M496: only prepare the request — it is carried out by the UI, which can wait for the channels
        LastPlayback.prepareRestore(this, sk.tvhclient.shared.Tvh.store.active()?.id)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Draw under the system bars (edge-to-edge), so that the app background fills the whole screen
        // including the navigation bar area / around the keyboard (otherwise a black strip appeared there).
        // The bars are transparent -> the window background (surface) shows through them, so they look the colour of the surface.
        //
        // M538: originally enableEdgeToEdge() from androidx.activity. Its internal class
        // EdgeToEdgeApi28 sets LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES, which the Play
        // Console reports as a deprecated API (SDK 35) — it was never in our code, but
        // the library is packed into the APK whole. We achieve the same result without it: transparent
        // bars, the contrast scrim off and the cutout mode are theme attributes (Theme.Headent,
        // values / values-v28 / values-v29 / values-v35), only turning off fitSystemWindows
        // stays here. R8 then strips the unused EdgeToEdge class out of the APK.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // M573: headentclient://channel/<uuid> — only on a cold start; on a recreation of
        // the activity (language change, density…) the player would otherwise open again
        if (savedInstanceState == null && !ServerPairing.handleLink(this, intent)) DeepLink.handle(intent)   // M910: a pairing link first
        // M812: likewise only on a cold start. setIntent (onNewIntent) keeps the extras, so every
        // recreation of the activity (uiMode, language, a paired keyboard, recreate()) opened the
        // guide again with the old return channel. A warm open goes through onNewIntent.
        if (savedInstanceState == null && intent?.getBooleanExtra("open_epg", false) == true) {
            TabController.openEpgGrid(
                fromPlayer = true, returnUuid = intent.getStringExtra("epg_return_uuid"),
                radio = intent.getBooleanExtra("epg_radio", false)   // M591
            )
        }
        // M688: the first access to the encrypted store (Tvh.store) opens the Keystore master key and
        // the Tink keysets — Binder calls that took several seconds on Strong boxes right after boot
        // (autostart) and ended in an ANR on the main thread (Play vitals 1.0.6:
        // MainActivity.maybeResumeLastPlayback -> buildEncrypted). If the store is not open yet
        // (TvhApplication started opening it in the background, M688), wait for it on an IO thread
        // and only then build the UI; meanwhile the window shows its theme background and the main
        // thread stays responsive. On an activity recreation the store is already open and the UI
        // is built immediately, exactly as before.
        if (sk.tvhclient.shared.Tvh.isStoreReady) {
            showUi(savedInstanceState)
        } else {
            lifecycleScope.launch {
                // a failure is left to the regular access in showUi (M512 recovery), as before
                withContext(Dispatchers.IO) { runCatching { sk.tvhclient.shared.Tvh.store } }
                showUi(savedInstanceState)
            }
        }
    }

    /** M688: the part of onCreate that needs the store (the UI and the resume of the last playback). */
    private fun showUi(savedInstanceState: Bundle?) {
        DeepLink.storeReady()   // M917 (issue #98): a link that arrived before the store was open
        maybeResumeLastPlayback(savedInstanceState)   // M494
        setContent {
            val themeMode = ThemePref.stateOf(this).value
            val dark = when (themeMode) {
                ThemePref.DARK -> true
                ThemePref.LIGHT -> false
                else -> isSystemInDarkTheme()
            }
            // The modern mode has its own teal palette in both the dark (navy) and light variant;
            // it respects the theme choice (light/dark/auto) just like the classic one
            val modernUi = UiModePref.stateOf(this).value == UiModePref.MODERN
            MaterialTheme(colorScheme = when {
                modernUi && dark -> modernColorScheme()
                modernUi -> modernLightColorScheme()
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }) {
                val view = LocalView.current
                val barColor = MaterialTheme.colorScheme.surface
                if (!view.isInEditMode) {
                    SideEffect {
                        val window = (view.context as android.app.Activity).window
                        // The window background set to the surface colour, so that an uncovered area (e.g. when the
                        // keyboard pops up and the window shrinks) does not show a black strip. Transparent
                        // system bars then show through in this colour (a replacement for the deprecated
                        // window.statusBarColor / navigationBarColor, which SDK 35 ignores).
                        window.setBackgroundDrawable(
                            android.graphics.drawable.ColorDrawable(barColor.toArgb())
                        )
                        WindowCompat.getInsetsController(window, view).apply {
                            isAppearanceLightStatusBars = !dark
                            isAppearanceLightNavigationBars = !dark
                        }
                    }
                }
                App()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!ServerPairing.handleLink(this, intent)) DeepLink.handle(intent)   // M573; M910: a pairing link first
        if (intent.getBooleanExtra("open_epg", false)) {
            TabController.openEpgGrid(
                fromPlayer = true, returnUuid = intent.getStringExtra("epg_return_uuid"),
                radio = intent.getBooleanExtra("epg_radio", false)   // M591
            )
        }
    }

    // Coloured buttons on the remote -> tab switch
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            val t = when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_PROG_RED -> 0     // Channels
                android.view.KeyEvent.KEYCODE_PROG_GREEN -> 1   // Radio
                android.view.KeyEvent.KEYCODE_PROG_YELLOW -> 2  // Archive
                android.view.KeyEvent.KEYCODE_PROG_BLUE -> 3    // Settings
                else -> -1
            }
            if (t >= 0) { TabController.request(t); return true }
            when (event.keyCode) {
                // EPG / TV guide key (icon to the left of 0)
                android.view.KeyEvent.KEYCODE_GUIDE,
                android.view.KeyEvent.KEYCODE_CAPTIONS,
                android.view.KeyEvent.KEYCODE_TV_DATA_SERVICE,
                android.view.KeyEvent.KEYCODE_TV_CONTENTS_MENU,
                android.view.KeyEvent.KEYCODE_TV_MEDIA_CONTEXT_MENU -> {
                    TabController.openEpgGrid(); return true
                }
                // INFO key (icon to the right of 0)
                android.view.KeyEvent.KEYCODE_INFO -> { TabController.pressInfo(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
fun App() {
    val serversVm: ServersViewModel = viewModel()
    val servers by serversVm.servers.collectAsState()
    // No server -> welcome screen
    if (servers.isEmpty()) {
        LaunchedEffect(Unit) { ServerPairing.pendingLink.value = null }   // M910: there is nothing to send
        WelcomeScreen(serversVm); return
    }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val isTv = remember { isTvUiMode(ctx) }   // M679
    if (isTv) TvHomeHost() else {
        AppMain()
        // M910 (issue #53): over the app, so that what was open in it stays as it was
        val link = ServerPairing.pendingLink.value
        if (link != null) {
            val activeId by serversVm.activeId.collectAsState()
            PairLinkScreen(link, servers, activeId, onClose = { ServerPairing.pendingLink.value = null })
        }
    }
}

/** TV/box: intro launcher + separate sections (without the bottom bar). Back = launcher.
 *  Channels/Radios go straight into the player (the list is preloaded and populates LivePlaylist,
 *  so that the switching list in the player works). */
@Composable
private fun TvHomeHost() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val chVm: ChannelsViewModel = viewModel()
    val raVm: RadioViewModel = viewModel()
    val chState by chVm.state.collectAsState()
    val epgMap by chVm.epgMap.collectAsState()
    val raState by raVm.state.collectAsState()
    LaunchedEffect(Unit) { chVm.loadIfNeeded(); raVm.load() }   // preload both channels and radios
    // M557: a change of the server configuration (e.g. HTTP <-> HTSP) increments dataReload — the channels
    // must be loaded again NOW, not only when the list is opened. The home screen (Watch,
    // the favourites row) otherwise held channels with stale identifiers (HTSP channelId vs
    // HTTP uuid) and the player could not start a stream with them.
    val reloadTok = TabController.dataReload.value
    LaunchedEffect(reloadTok) { if (reloadTok > 0) { chVm.loadIfNeeded(); raVm.load() } }

    // section: "", "epg", "archive", "settings"; play: "", "tv", "radio"
    // M601: when the player asks for the TV guide (even from radio), we start right in the grid.
    // Until now the signal was handled only in the body of the composition, so when the host started
    // (e.g. after playing radio, when the screen was being composed anew) the intro flashed up.
    var section by remember {
        // M813: the host starts outside the grid (e.g. after a recreation of the activity) -> an origin
        // left over from the player is stale
        if (!TabController.epgPending) TabController.clearEpgOrigin()
        mutableStateOf(if (TabController.epgPending) "epg" else "")
    }
    // The player asks for the TV guide (open_epg intent) -> open the grid in the TV launcher too (M323)
    val epgSigTv by TabController.epgGrid
    // M397: we consume the signal ALREADY DURING composition — LaunchedEffect only ran after
    // the first frame, so when opening the TV guide from the player the intro flashed up.
    // Reading epgSigTv ensures a recomposition on a warm onNewIntent too.
    // M740: the section the guide was opened from ("channels" in the list-only tile mode) — BACK returns there
    var epgFromSection by remember { mutableStateOf("") }
    if (epgSigTv > 0 && TabController.epgPending) {
        TabController.consumeEpgPending()   // M827
        // M740 (audit R12): not out of a settings form with unsaved changes (BACK there asks first)
        val dirty = section == "settings" && TabController.settingsDirtyUnsaved.value
        if (!dirty && section != "epg") { epgFromSection = if (section == "channels" || section == "radio") section else ""; section = "epg" }
    }
    var lastTile by remember { mutableStateOf("channels") }
    var play by remember { mutableStateOf("") }
    // M723 (issue #7): the programme of one channel from the favourites-row menu (section "chepg")
    var chEpg by remember { mutableStateOf<Pair<String, String>?>(null) }
    // M605: the option "tiles open the list" — the player opens with the list open
    // over the last channel playing (the TV channels / Radios tiles, the restore after startup)
    var tileListFirst by remember { mutableStateOf(false) }
    // M814: a start that is given up (timeout, error, no server, the user went elsewhere) must take the
    // requested channel and the list-first flag with it — they used to survive and leak into the next
    // start (the Radio tile then ignored the last station, a deep link opened with the list)
    fun resetPlay() { play = ""; LastPlayback.pendingUuid = null; tileListFirst = false }
    // M723 (issue #14): the TV channels / Radio tile by the three-way option (TileListPref):
    // the player with the last channel, the player with the list over it, or the list screen only
    fun openChannelsTile() {
        LastPlayback.pendingUuid = null   // M814: a tile plays the last channel, not a leftover request
        if (TileListPref.listOnly(ctx)) { resetPlay(); chVm.loadIfNeeded(); section = "channels" }
        else { tileListFirst = TileListPref.get(ctx); chVm.loadIfNeeded(); play = "tv" }
    }
    fun openRadioTile() {
        LastPlayback.pendingUuid = null   // M814
        if (TileListPref.listOnly(ctx)) { resetPlay(); raVm.load(); chVm.loadIfNeeded(); section = "radio" }
        else { tileListFirst = TileListPref.get(ctx); raVm.load(); chVm.loadIfNeeded(); play = "radio" }
    }
    // M613: coloured buttons on the remote on TV as well — red Channels, green Radio,
    // yellow Archive, blue Settings. Until now they were handled only by the phone host
    // (AppMain); on TV the signal from MainActivity.dispatchKeyEvent was never consumed,
    // so the coloured keys on a box did nothing. Applies in both the modern and the classic mode.
    val reqTabTv by TabController.requested
    LaunchedEffect(reqTabTv) {
        if (reqTabTv !in 0..3) return@LaunchedEffect
        val t = reqTabTv
        TabController.requested.value = -1
        // M740 (audit R12): a settings form with unsaved changes is not left by a coloured key —
        // the changes would be lost without the "leave without saving?" question BACK asks
        if (section == "settings" && t != 3 &&
            TabController.settingsDirtyUnsaved.value) return@LaunchedEffect
        TabController.clearEpgOrigin()   // M813: a coloured key leaves the grid without its BACK
        when (t) {
            0 -> {   // Channels: the player with the last channel (the same as the tile)
                lastTile = "channels"; section = ""
                openChannelsTile()
            }
            1 -> {   // Radio
                lastTile = "radio"; section = ""
                openRadioTile()
            }
            2 -> { lastTile = "archive"; resetPlay(); section = "archive" }   // M814
            3 -> { lastTile = "settings"; resetPlay(); section = "settings" }
        }
    }
    // M599: a pending start (restoring the last channel after startup, autostart) is CANCELLED
    // when the user goes elsewhere in the meantime — to the archive, the TV guide, the settings. Otherwise
    // once the channels were fetched the player opened over a half-built screen: the app stuttered,
    // and on weaker boxes it even crashed.
    LaunchedEffect(section) {
        if (section.isNotEmpty() && play.isNotEmpty()) {
            resetPlay()   // M814
            LastPlayback.pendingKind = null
        }
    }
    // M531: a safeguard against the intro screen getting stuck.
    //
    // While `play` waits for the load, the tiles are dead. When the load got stuck in the
    // "loading" state (e.g. the server does not answer and the state never changes again), the
    // screen stayed blocked until the app was restarted. After 20 s we cancel the wait so
    // that the app can be controlled again.
    LaunchedEffect(play) {
        if (play.isNotEmpty()) {
            kotlinx.coroutines.delay(20_000)
            resetPlay()   // M814
        }
    }
    // M496: restoring the last playback after the app starts (TV).
    // A live channel MUST NOT be started directly — the player gets the channel list through
    // LivePlaylist, which on a cold start is not yet populated, so it would play
    // a single channel and CH+/- would not work. That is why we start it the same way as
    // autostart (play = "tv"): it waits for the channels to load, LivePlaylist is populated
    // and only then does the player open.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val kind = LastPlayback.pendingKind
        if (kind != null && play.isEmpty() && section.isEmpty()) {   // M599
            LastPlayback.pendingKind = null
            // M605-fix2: restoring the last channel after the app starts respects the option
            // "tiles open the list" — otherwise the list did not open after switching the box on
            tileListFirst = TileListPref.get(ctx)
            if (kind == "radio") { raVm.load(); chVm.loadIfNeeded(); play = "radio" }
            else { chVm.loadIfNeeded(); play = "tv" }
        }
    }
    // M573: a deep link to a channel (a favourite's shortcut) goes the same way — it waits
    // for the channels, populates LivePlaylist and plays exactly that channel
    // M809: the station a radio deep link asked for (the radio start below must play exactly it)
    var deepRadio by remember { mutableStateOf<String?>(null) }
    val deepUuid = DeepLink.pending.value
    androidx.compose.runtime.LaunchedEffect(deepUuid) {
        if (deepUuid != null) {
            DeepLink.pending.value = null
            LastPlayback.pendingUuid = deepUuid
            section = ""
            chVm.loadIfNeeded()
            // M809: a favourite radio station's shortcut goes the radio way (the Radios tile's path)
            if (DeepLink.pendingRadio) { deepRadio = deepUuid; raVm.loadIfNeeded(); play = "radio" }
            else play = "tv"
        }
    }
    // M573: favourites shortcuts from the current channel list
    LaunchedEffect(chState, epgMap) {
        (chState as? ChannelsState.Loaded)?.let {
            FavoriteShortcuts.rowsLoaded(ctx, sk.tvhclient.shared.Tvh.store.active()?.id, it.allRows, epgMap, it.radioRows)   // M573 / M580 / M809
        }
    }
    var showExit by remember { mutableStateOf(false) }

    fun playUuid(uuid: String, title: String, kind: String = "tv", listFirst: Boolean = false) {
        runCatching {
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_UUID, uuid)
                putExtra(PlayerActivity.EXTRA_TITLE, title)
                putExtra(PlayerActivity.EXTRA_KIND, kind)
                if (listFirst) putExtra(PlayerActivity.EXTRA_LIST_FIRST, true)
            })
        }
    }

    // Channels: once loaded it populates LivePlaylist and plays the last/first channel
    LaunchedEffect(play, chState) {
        if (play == "tv") {
            val st = chState
            if (st is ChannelsState.Loaded) {
                val sid = sk.tvhclient.shared.Tvh.store.active()?.id
                val hidden = HiddenChannels.all(ctx, sid)
                // M825: built in one place (LivePlaylistBuilder.kt)
                val pl = buildLivePlaylist(st.allRows, st.categories, hidden)
                val full = pl.full
                val grps = pl.groups
                // M541: hidden channels separately (a pseudo-group in the player for unhiding)
                val hiddenList = pl.hidden
                // M506: restore the last selected group (the same as in the Channels tab)
                LivePlaylist.setChannels(
                    full, grps, LastTag.toGroupKey(LastTag.get(ctx, sid, radio = false)),
                    favs = if (sid != null) Favorites.list(ctx, sid) else emptyList(), hidden = hiddenList
                )
                // M573: the channel from the deep link (a favourite's shortcut) — if it is not in the restored
                // group, switch to All; if the server does not have it (hidden / deleted), play
                // nothing instead of a random first channel
                val want = LastPlayback.pendingUuid
                if (want != null && LivePlaylist.channels.none { it.uuid == want }) {
                    if (full.any { it.uuid == want }) {
                        LivePlaylist.setChannels(
                            full, grps, null,
                            favs = if (sid != null) Favorites.list(ctx, sid) else emptyList(), hidden = hiddenList
                        )
                    } else {
                        resetPlay()   // M814
                        return@LaunchedEffect
                    }
                }
                // M496: if we are restoring the last broadcast, that channel takes precedence
                val target = (LastPlayback.pendingUuid ?: LastChannel.get(ctx, sid))
                    ?.takeIf { u -> LivePlaylist.channels.any { it.uuid == u } }
                    ?: LivePlaylist.channels.firstOrNull()?.uuid
                LastPlayback.pendingUuid = null
                play = ""
                val listFirst = tileListFirst   // M605
                tileListFirst = false
                if (target != null) {
                    LivePlaylist.setIndexForUuid(target)
                    playUuid(target, LivePlaylist.channels.firstOrNull { it.uuid == target }?.name ?: "", listFirst = listFirst)
                }
            } else if (st is ChannelsState.Error || st is ChannelsState.NoServer) {
                // M886: the tile did nothing at all when the channels could not be loaded (a refused
                // sign-in, the server down) — say why
                if (st is ChannelsState.Error) Toast.makeText(
                    ctx, ctx.getString(R.string.error_connection_title) + ": " + st.message, Toast.LENGTH_LONG
                ).show()
                resetPlay()   // M814
            }
        }
    }
    // Radios: once loaded it populates LivePlaylist and plays the last/first station
    LaunchedEffect(play, raState) {
        if (play == "radio") {
            val st = raState
            if (st is RadioState.Loaded) {
                val sid = sk.tvhclient.shared.Tvh.store.active()?.id
                // M506: radio has groups by tags too — the player can thus
                // switch between them (long-press OK) just as with TV.
                val hiddenR = HiddenChannels.all(ctx, sid)
                // M586: "now playing" for radios from the shared now/next map (HTSP) —
                // the player thus has the programme right away, not only after fetching the EPG itself
                val nowSecR = System.currentTimeMillis() / 1000
                fun radioCh(r: sk.tvhclient.shared.api.ChannelRow): LivePlaylist.LiveChannel {
                    val ev = sk.tvhclient.shared.epg.NowPlaying.forRow(epgMap[r.channel.uuid], nowSecR)   // M937
                    return LivePlaylist.LiveChannel(
                        uuid = r.channel.uuid, name = r.channel.name,
                        number = r.channel.number ?: 0, numberMinor = r.channel.numberMinor, piconUrl = r.piconUrl,
                        nowTitle = ev?.title ?: r.nowTitle ?: "",
                        nowStart = ev?.start ?: r.nowStart, nowStop = ev?.stop ?: r.nowStop
                    )
                }
                // M602: numbering of radios 1…n by their order (excluding hidden ones), if the option is on
                // M825: built in one place (LivePlaylistBuilder.kt); the numbering applies to the visible
                // and to the hidden stations separately, "now" comes from the shared map for both
                val plR = buildLivePlaylist(
                    st.rows, st.categories, hiddenR,
                    renumber = { RadioNumberingPref.apply(ctx, it) },
                    hiddenChannel = { radioCh(it) }, channel = { radioCh(it) }
                )
                val fullR = plR.full
                val grpsR = plR.groups
                // M582: hidden radios separately (a pseudo-group in the player for unhiding) — parity with TV
                // M602-fix: hidden ones are numbered 1…n too (until now they kept the server numbers)
                val hiddenListR = plR.hidden
                LivePlaylist.setChannels(
                    fullR, grpsR, LastTag.toGroupKey(LastTag.get(ctx, sid, radio = true)),
                    favs = if (sid != null) Favorites.list(ctx, sid) else emptyList(), hidden = hiddenListR
                )
                // M809: the station from a deep link (a favourite's shortcut) — the same rule as for TV
                // (M573): if it is not in the restored group, switch to All; if the server does not have
                // it (hidden / deleted), play nothing instead of the last or the first station.
                // Only for a deep link — the tile and the restore after startup behave as before.
                val wantR = LastPlayback.pendingUuid?.takeIf { it == deepRadio }
                deepRadio = null
                if (wantR != null && LivePlaylist.channels.none { it.uuid == wantR }) {
                    if (fullR.any { it.uuid == wantR }) {
                        LivePlaylist.setChannels(
                            fullR, grpsR, null,
                            favs = if (sid != null) Favorites.list(ctx, sid) else emptyList(), hidden = hiddenListR
                        )
                    } else {
                        resetPlay()   // M814
                        return@LaunchedEffect
                    }
                }
                // M497: the station being restored takes precedence over the last one
                val target = (LastPlayback.pendingUuid ?: LastRadio.get(ctx, sid))
                    ?.takeIf { u -> LivePlaylist.channels.any { it.uuid == u } }
                    ?: LivePlaylist.channels.firstOrNull()?.uuid
                LastPlayback.pendingUuid = null
                play = ""
                val listFirstR = tileListFirst   // M605-fix: the Radios tile as well
                tileListFirst = false
                if (target != null) {
                    LivePlaylist.setIndexForUuid(target)
                    playUuid(target, LivePlaylist.channels.firstOrNull { it.uuid == target }?.name ?: "", "radio", listFirst = listFirstR)
                }
            } else if (st is RadioState.Error || st is RadioState.NoServer) {
                if (st is RadioState.Error) Toast.makeText(   // M886
                    ctx, ctx.getString(R.string.error_connection_title) +
                        (if (st.message.isNotBlank()) ": " + st.message else ""), Toast.LENGTH_LONG
                ).show()
                resetPlay()   // M814
            }
        }
    }

    when {
        section == "epg" -> {
            // M396: the TV guide opened FROM THE PLAYER -> BACK returns to the player
            // on the original channel (as in the Channels tab), not to the launcher intro.
            // M397-fix: we do NOT blank the grid on the return straight away (the intro would flash up
            // while the player starts) — it stays shown until the player covers
            // it, and is blanked only after the return from it (the ChannelsScreen pattern).
            var pendingEpgDismiss by remember { mutableStateOf(false) }
            val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                    if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && pendingEpgDismiss) {
                        pendingEpgDismiss = false
                        section = ""
                    }
                }
                lifecycleOwner.lifecycle.addObserver(obs)
                onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
            }
            val epgBack: () -> Unit = {
                if (TabController.epgFromPlayer) {
                    val uuid = TabController.epgReturnUuid
                    TabController.clearEpgReturn()   // M827
                    if (uuid != null) {
                        LivePlaylist.setIndexForUuid(uuid)
                        val title = LivePlaylist.channels.firstOrNull { it.uuid == uuid }?.name ?: ""
                        pendingEpgDismiss = true
                        // M604: the return from the guide to the RADIO player must go as
                        // radio — otherwise the station was played as a TV channel (without the radio
                        // interface and the station list)
                        playUuid(uuid, title, if (TabController.epgRadio) "radio" else "tv")
                    } else {
                        section = ""
                    }
                } else {
                    section = epgFromSection; epgFromSection = ""   // M740 (audit F15): back to the list it came from
                }
            }
            androidx.activity.compose.BackHandler { epgBack() }
            val st = chState
            if (st is ChannelsState.Loaded) {
                // M750 (performance audit U9): built once per radio state / numbering setting, not on every
                // redraw (live EPG ticks) — new rows made the grid's radio group start over each time
                val radioNumOn = RadioNumberingPref.get(ctx)
                val gridRadioRows = androidx.compose.runtime.remember(raState, radioNumOn) {
                    RadioNumberingPref.apply(ctx, (raState as? RadioState.Loaded)?.rows ?: emptyList())
                }
                val gridRadioCats = androidx.compose.runtime.remember(raState, radioNumOn) {
                    ((raState as? RadioState.Loaded)?.categories ?: emptyList())
                        .map { c -> c.copy(rows = RadioNumberingPref.apply(ctx, c.rows)) }
                }
                EpgGridScreen(
                    allRows = st.allRows, categories = st.categories, seed = epgMap,
                    onBack = { epgBack() },
                    startInRadio = TabController.epgRadio,   // M591
                    focusUuid = TabController.epgReturnUuid,   // M592
                    openToken = TabController.epgGrid.value,   // M593-fix

                    // M587: radio stations as a further group in the grid filter
                    radioRows = gridRadioRows,   // M602
                    radioCategories = gridRadioCats
                )
            } else if (st is ChannelsState.Error) {
                // M741 (audit F11): a failed channel load showed an endless spinner with only BACK
                ErrorStatus(st.message, onRetry = { chVm.load(true) }, focusRetry = true)
            } else if (st is ChannelsState.NoServer) {
                NoServerStatus()
            } else {
                CenterLoading()
            }
        }
        section == "chepg" && chEpg != null -> {
            val (u, n) = chEpg!!
            androidx.activity.compose.BackHandler { section = "" }
            androidx.compose.material3.Surface(
                modifier = Modifier.fillMaxSize(),
                color = androidx.compose.material3.MaterialTheme.colorScheme.background
            ) {
                EpgScreen(channelUuid = u, channelName = n, onBack = { section = "" })
            }
        }
        section == "channels" || section == "radio" -> {
            // M723 (issue #14): "the tile opens the channel list only" — the same list screen as on a
            // phone (groups, search, now/next, long OK = the channel menu); the player starts only
            // after a channel is chosen, BACK returns to home
            androidx.activity.compose.BackHandler { section = "" }
            androidx.compose.material3.Surface(
                modifier = Modifier.fillMaxSize(),
                color = androidx.compose.material3.MaterialTheme.colorScheme.background
            ) {
                if (section == "channels") ChannelsScreen() else RadioScreen()
            }
        }
        section == "archive" -> {
            TvArchiveScreen(onBack = { section = "" })
        }
        section == "settings" -> {
            androidx.activity.compose.BackHandler { section = "" }
            // M620 (issue #15): the parental lock for the settings applied only on a phone
            // (AppMain). On TV the Settings opened directly, so the option
            // "require PIN for -> Settings" did nothing here. The same gate as
            // on a phone: without the correct PIN ServersTab is not composed at all, cancelling
            // the dialog (BACK) returns to the home screen.
            var setUnlocked by remember { mutableStateOf(!ParentalLock.settingsNeedsPin(ctx)) }
            androidx.compose.material3.Surface(
                modifier = Modifier.fillMaxSize(),
                color = androidx.compose.material3.MaterialTheme.colorScheme.background
            ) {
                if (setUnlocked) ServersTab()
                else PinDialog(
                    title = stringResource(R.string.plock_unlock_settings),
                    onDismiss = { section = "" },
                    onComplete = { pin ->
                        if (ParentalLock.checkPin(ctx, pin)) {
                            ParentalLock.markUnlocked(ctx); setUnlocked = true; true
                        } else false
                    }
                )
            }
        }
        else -> {
            androidx.activity.compose.BackHandler(enabled = !showExit) {
                // M702 (issue #18): without the question Back quits right away (the same as the dialog's Exit)
                if (ConfirmPref.exitApp(ctx)) showExit = true
                else { RadioPlayerService.stop(ctx); (ctx as? android.app.Activity)?.finish() }
            }
            Box(Modifier.fillMaxSize()) {
                // Interface mode: the classic launcher (default) or the modern one (UiModePref);
                // it is read on every return to home, so switching it in the settings
                // takes effect immediately without a restart.
                if (UiModePref.get(ctx) == UiModePref.MODERN) {
                    ModernTvHomeScreen(
                        chState = chState,
                        epgMap = epgMap,
                        onPlayChannel = { uuid, title ->
                            lastTile = "channels"
                            // populate the playlist as in the classic flow (play="tv"), otherwise
                            // channel switching would not work in the player
                            (chState as? ChannelsState.Loaded)?.let { st ->
                                val sid2 = sk.tvhclient.shared.Tvh.store.active()?.id
                                val hidden = HiddenChannels.all(ctx, sid2)
                                // M825: built in one place (LivePlaylistBuilder.kt)
                                val pl = buildLivePlaylist(st.allRows, st.categories, hidden)
                                val full = pl.full
                                val grps = pl.groups
                                // M506: restore the group, but only if the selected channel belongs
                                // to it — otherwise the user would click a channel and would not have
                                // it in the CH+/- list
                                val favs2 = if (sid2 != null) Favorites.list(ctx, sid2) else emptyList()
                                val hiddenList2 = pl.hidden
                                val saved = LastTag.toGroupKey(LastTag.get(ctx, sid2, radio = false))
                                    ?.takeIf { k ->
                                        (k == LivePlaylist.GROUP_FAV && uuid in favs2) ||   // M541
                                            grps.firstOrNull { it.key == k }?.uuids?.contains(uuid) == true
                                    }
                                LivePlaylist.setChannels(full, grps, saved, favs = favs2, hidden = hiddenList2)
                            }
                            LivePlaylist.setIndexForUuid(uuid)
                            playUuid(uuid, title)
                        },
                        onProgram = { uuid, name -> chEpg = uuid to name; section = "chepg" },   // M723
                        onChannels = { lastTile = "channels"; openChannelsTile() },   // M531, M605, M723
                        onRadio = { lastTile = "radio"; openRadioTile() },   // M531, M605-fix, M723
                        onTvProgram = { TabController.clearEpgOrigin(); lastTile = "epg"; section = "epg" },   // M813: not from the player
                        onArchive = { lastTile = "archive"; section = "archive" },
                        onSettings = { lastTile = "settings"; section = "settings" },
                    )
                } else {
                TvHomeScreen(   // during a pending (play) the launcher stays visible until the player comes up
                    focusKey = lastTile,
                    onChannels = { lastTile = "channels"; openChannelsTile() },   // M531, M605, M723
                    onRadio = { lastTile = "radio"; openRadioTile() },   // M531, M605-fix, M723
                    onTvProgram = { TabController.clearEpgOrigin(); lastTile = "epg"; section = "epg" },   // M813: not from the player
                    onArchive = { lastTile = "archive"; section = "archive" },
                    onSettings = { lastTile = "settings"; section = "settings" },
                )
                }
                if (showExit) {
                    androidx.activity.compose.BackHandler { showExit = false }
                    TvExitDialog(
                        onConfirm = {
                            // Quitting the app also stops the mini radio (M344-fix5);
                            // the HOME key does not quit the app, the radio plays on there
                            RadioPlayerService.stop(ctx)
                            (ctx as? android.app.Activity)?.finish()
                        },
                        onCancel = { showExit = false }
                    )
                }
            }
        }
    }
}

@Composable
private fun CenterLoading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        androidx.compose.material3.CircularProgressIndicator()
    }
}

/** Confirmation of quitting the application on the intro launcher (TV/box, D-pad).
 *  We drive the selection ourselves (left/right arrows + OK), because Compose focus on cheap
 *  boxes is not reliable (the first press was "swallowed" to establish focus). */
@Composable
private fun TvExitDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    var sel by remember { mutableStateOf(0) }   // 0 = Cancel (default), 1 = Quit
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { fr.requestFocus() } }
    Box(
        Modifier.fillMaxSize().background(Color(0xCC0B1220)),
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier.fillMaxWidth(0.6f)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF1B2433))
                .padding(horizontal = 28.dp, vertical = 28.dp)
                .focusRequester(fr)
                .focusable()
                .onPreviewKeyEvent { e ->
                    val code = e.nativeKeyEvent.keyCode
                    val activate = code == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                        code == android.view.KeyEvent.KEYCODE_ENTER ||
                        code == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
                    when (e.type) {
                        KeyEventType.KeyDown -> when (code) {
                            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> { sel = 0; true }
                            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> { sel = 1; true }
                            // M740 (audit B10): the overlay is not a window — UP/DOWN moved the focus to the
                            // home tiles behind it and OK then opened a channel while the dialog stayed
                            android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN -> true
                            // M268: we do the activation (OK/Enter) only on KeyUp and consume that one too.
                            // Otherwise, after the dialog is closed (Cancel), the KeyUp is passed to the home tile,
                            // whose clickable fires and opens the player by mistake. Just consume the KeyDown.
                            else -> activate
                        }
                        KeyEventType.KeyUp ->
                            if (activate) { if (sel == 1) onConfirm() else onCancel(); true }
                            else code == android.view.KeyEvent.KEYCODE_DPAD_UP || code == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                        else -> false   // BACK is left to close it via BackHandler
                    }
                },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                stringResource(R.string.exit_title), color = Color.White,
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(10.dp))
            Text(
                stringResource(R.string.exit_msg), color = Color(0xFFB9C2D0),
                style = MaterialTheme.typography.bodyLarge
            )
            Spacer(Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(
                    Modifier.clip(RoundedCornerShape(12.dp))
                        .background(if (sel == 0) Color(0x553B82F6) else Color.Transparent)
                        .border(1.dp, if (sel == 0) Color(0xFF3B82F6) else Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                        .focusProperties { canFocus = false }   // M740: touch only, the dialog holds the focus
                        .clickable { onCancel() }
                        .padding(horizontal = 22.dp, vertical = 12.dp)
                ) {
                    Text(stringResource(R.string.exit_no),
                        color = if (sel == 0) Color.White else Color(0xFFB9C2D0),
                        fontWeight = FontWeight.SemiBold)
                }
                Box(
                    Modifier.clip(RoundedCornerShape(12.dp))
                        .background(if (sel == 1) Color(0x55FF6B6B) else Color.Transparent)
                        .border(1.dp, if (sel == 1) Color(0xFFFF6B6B) else Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                        .focusProperties { canFocus = false }
                        .clickable { onConfirm() }
                        .padding(horizontal = 22.dp, vertical = 12.dp)
                ) {
                    Text(stringResource(R.string.exit_yes), color = Color(0xFFFF6B6B),
                        fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupControls(compact: Boolean = false, onImported: () -> Unit = {}) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val ok = runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(Backup.export(ctx).toByteArray()) }
            }.isSuccess
            Toast.makeText(
                ctx, ctx.getString(if (ok) R.string.backup_exported else R.string.backup_failed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    val importScope = androidx.compose.runtime.rememberCoroutineScope()
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importScope.launch {
            // M737 (audit K11): read (at most Backup.MAX_BYTES — a video picked by mistake is not read
            // into memory) and restore off the main thread; only the result comes back to it
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val text = runCatching {
                    ctx.contentResolver.openInputStream(uri)?.use { ins ->
                        val buf = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(64 * 1024)
                        while (true) {
                            val n = ins.read(chunk)
                            if (n < 0) break
                            buf.write(chunk, 0, n)
                            if (buf.size() > Backup.MAX_BYTES) return@use null
                        }
                        buf.toString("UTF-8")
                    }
                }.getOrNull()
                text != null && Backup.import(ctx, text)
            }
            Toast.makeText(
                ctx, ctx.getString(if (ok) R.string.backup_imported else R.string.backup_failed),
                Toast.LENGTH_LONG
            ).show()
            if (ok) {
                LivePlaylist.reset()                   // M738: the player's list belonged to the old data
                DvrController.reset()                  // M817: so did the cached rights and recording lists
                TabController.dataReload.value++
                onImported()
                // redraw the app (loads the refreshed servers and language), without killing the process
                (ctx as? android.app.Activity)?.recreate()
            }
        }
    }
    // M749 (audit R1): the backup holds the server passwords and the parental PIN in plain text —
    // the user is told so before the file is created
    var exportAsk by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    // M914 (issue #92): the backup shows the PIN and an import can remove the lock, so both need the
    // current PIN. Settings opened through their own PIN count as verified (as in ParentalSettings);
    // the welcome screen ([compact]) is not behind it.
    var pinAction by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<(() -> Unit)?>(null) }
    val guarded: (() -> Unit) -> Unit = { action ->
        if (ParentalLock.isEnabled(ctx) && ParentalLock.hasPin(ctx) && (compact || !ParentalLock.protectSettings(ctx)))
            pinAction = action
        else action()
    }
    val pa = pinAction
    if (pa != null) {
        PinDialog(
            title = stringResource(R.string.plock_enter),
            onDismiss = { pinAction = null },
            onComplete = { pin ->
                if (ParentalLock.checkPin(ctx, pin)) { pinAction = null; pa(); true } else false
            }
        )
    }
    if (exportAsk) {
        val confirmFocus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(100)
            runCatching { confirmFocus.requestFocus() }
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { exportAsk = false },
            icon = { androidx.compose.material3.Icon(Icons.Filled.Warning, contentDescription = null) },
            title = { Text(stringResource(R.string.backup_secrets_title)) },
            text = { Text(stringResource(R.string.backup_secrets_msg)) },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        exportAsk = false
                        runCatching { exportLauncher.launch("tvhclient-zaloha.json") }
                    },
                    modifier = Modifier.focusRequester(confirmFocus)
                ) { Text(stringResource(R.string.backup_export)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { exportAsk = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
    if (compact) {
        androidx.compose.material3.TextButton(
            onClick = { guarded { runCatching { importLauncher.launch(arrayOf("*/*")) } } }
        ) { Text(stringResource(R.string.backup_restore)) }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { guarded { exportAsk = true } }) {
                Text(stringResource(R.string.backup_export))
            }
            OutlinedButton(onClick = { guarded { runCatching { importLauncher.launch(arrayOf("*/*")) } } }) {
                Text(stringResource(R.string.backup_import))
            }
        }
    }
}

@Composable
// M834: the unused dot colour parameter removed
private fun TabLabel(text: String) {
    AutoSizeText(
        text,
        maxLines = 1,
        style = androidx.compose.material3.MaterialTheme.typography.labelMedium
    )
}

@Composable
fun AppMain(initialTab: Int = 0, onExitToHome: (() -> Unit)? = null) {
    val homeCtx = androidx.compose.ui.platform.LocalContext.current
    val modernPhone = UiModePref.stateOf(homeCtx).value == UiModePref.MODERN
    // Fixed logical tab IDs (independent of the presence of the "Home" tab). Thanks to that
    // switching the mode (classic<->modern) neither shifts the indices nor causes a flash
    // of another tab. The "Home" tab exists only in the modern mode (otherwise it is not shown).
    val chIdx = 1; val radioIdx = 2; val dvrIdx = 3; val setIdx = 4
    // Default tab: modern -> Home(0), classic -> Channels(1).
    val homeTab = if (modernPhone) 0 else chIdx
    var tab by remember { mutableStateOf(if (initialTab != 0) initialTab else homeTab) }
    // Reset signals: a click on a tab (even an already selected one) returns that screen to the start
    var resetCh by remember { mutableStateOf(0) }
    var resetDvr by remember { mutableStateOf(0) }
    var resetRadio by remember { mutableStateOf(0) }
    var resetSet by remember { mutableStateOf(0) }
    val navFocus = remember { FocusRequester() }
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    var showExit by remember { mutableStateOf(false) }
    // leaving the settings with unsaved/made changes -> confirmation
    var leaveConfirm by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun guardLeave(action: () -> Unit) {
        if (tab == setIdx && TabController.settingsDirty.value) leaveConfirm = action else action()
    }

    // Coloured buttons on the remote (via TabController) switch the tab
    val reqTab by TabController.requested
    LaunchedEffect(reqTab) {
        if (reqTab in 0..3) {
            // M740 (audit R12): the coloured keys go through the same "unsaved changes" guard as the tabs
            val go: () -> Unit = when (reqTab) {
                0 -> { { resetCh++; tab = chIdx } }
                // M813: leaving the Channels tab (and with it a grid opened from the player)
                1 -> { { TabController.clearEpgOrigin(); resetRadio++; tab = radioIdx } }
                2 -> { { TabController.clearEpgOrigin(); resetDvr++; tab = dvrIdx } }
                else -> { { TabController.clearEpgOrigin(); resetSet++; tab = setIdx } }
            }
            if (reqTab == 3) go() else guardLeave(go)
            TabController.requested.value = -1
        }
    }

    // EPG key -> switch to Channels (without a reset, so that the grid stays open)
    val epgSig by TabController.epgGrid
    LaunchedEffect(epgSig) { if (epgSig > 0 && tab != chIdx) guardLeave { tab = chIdx } }   // M740: guarded too

    // M573: a deep link to a channel (a favourite's shortcut on a phone). The player needs
    // a populated LivePlaylist, which is why it waits for the channels to load (the same ViewModel
    // as the Channels tab) and only then starts.
    val deepUuid = DeepLink.pending.value
    val deepVm: ChannelsViewModel = viewModel()
    val deepState by deepVm.state.collectAsState()
    LaunchedEffect(deepUuid, deepState) {
        if (deepUuid == null) return@LaunchedEffect
        when (val st = deepState) {
            is ChannelsState.Loaded -> {
                DeepLink.pending.value = null
                val sid = sk.tvhclient.shared.Tvh.store.active()?.id
                val hidden = HiddenChannels.all(homeCtx, sid)
                // M809: a radio station (a favourite's shortcut) starts the way the Radio tab starts it —
                // the mini player on a phone, the full player on TV / for a PIN-locked station (playRadio
                // decides). Found by the station list, so a link without the kind parameter works too.
                if (st.radioRows.any { it.channel.uuid == deepUuid && it.channel.uuid !in hidden }) {
                    val radio = RadioNumberingPref.apply(homeCtx, st.radioRows)
                    val rrow = radio.first { it.channel.uuid == deepUuid }
                    val ev = deepVm.epgMap.value[deepUuid]?.firstOrNull { it.isCurrentAt(System.currentTimeMillis() / 1000) }
                    runCatching {
                        playRadio(
                            homeCtx, radio, rrow,
                            epgTitle = ev?.title ?: rrow.nowTitle ?: "",
                            epgStart = ev?.start ?: rrow.nowStart,
                            epgStop = ev?.stop ?: rrow.nowStop
                        )
                    }
                    return@LaunchedEffect
                }
                val row = st.allRows.firstOrNull { it.channel.uuid == deepUuid && it.channel.uuid !in hidden }
                    ?: return@LaunchedEffect   // unknown or hidden channel -> nothing
                // M825: built in one place (LivePlaylistBuilder.kt); the deep link passes no hidden list
                val pl = buildLivePlaylist(st.allRows, st.categories, hidden, withHidden = false)
                val full = pl.full
                val grps = pl.groups
                LivePlaylist.setChannels(
                    full, grps, LastTag.toGroupKey(LastTag.get(homeCtx, sid, radio = false)),
                    favs = if (sid != null) Favorites.list(homeCtx, sid) else emptyList()
                )
                LivePlaylist.setIndexForUuid(deepUuid)
                LastChannel.set(homeCtx, sid, deepUuid)
                runCatching {
                    homeCtx.startActivity(Intent(homeCtx, PlayerActivity::class.java).apply {
                        putExtra(PlayerActivity.EXTRA_UUID, deepUuid)
                        putExtra(PlayerActivity.EXTRA_TITLE, row.channel.name)
                        putExtra(PlayerActivity.EXTRA_KIND, "tv")
                    })
                }
            }
            is ChannelsState.Error, is ChannelsState.NoServer -> DeepLink.pending.value = null
            else -> deepVm.loadIfNeeded()
        }
    }

    // Back: from another tab back to Channels; on Channels -> the quit confirmation.
    // (Inner screens have their own BackHandler, which takes precedence.)
    androidx.activity.compose.BackHandler(enabled = !showExit) {
        if (tab != homeTab) { resetCh++; tab = homeTab }
        else if (onExitToHome != null) onExitToHome()   // TV: back to the launcher
        else {
            // M702 (issue #18): without the question Back quits right away (the same as the dialog's Exit)
            val a = activity
            if (a == null || ConfirmPref.exitApp(a)) showExit = true
            else { RadioPlayerService.stop(a); a.finish() }
        }
    }


    Scaffold(
        bottomBar = {
            androidx.compose.foundation.layout.Column {
            MiniRadioBar()
            NavigationBar {
                if (modernPhone) {
                    NavigationBarItem(
                        selected = tab == 0,
                        onClick = { guardLeave { TabController.clearEpgOrigin(); tab = 0 } },   // M813
                        icon = { androidx.compose.material3.Icon(
                            Icons.Default.Home, contentDescription = null) },
                        label = { TabLabel(stringResource(R.string.mh_home)) }
                    )
                }
                NavigationBarItem(
                    selected = tab == chIdx,
                    onClick = { guardLeave { resetCh++; tab = chIdx } },
                    icon = { androidx.compose.material3.Icon(
                        Icons.Default.LiveTv, contentDescription = null) },
                    label = { TabLabel(stringResource(R.string.tab_channels)) },
                    modifier = Modifier.focusRequester(navFocus)
                )
                NavigationBarItem(
                    selected = tab == radioIdx,
                    onClick = { guardLeave { TabController.clearEpgOrigin(); resetRadio++; tab = radioIdx } },   // M813
                    icon = { androidx.compose.material3.Icon(
                        Icons.Default.Radio, contentDescription = null) },
                    label = { TabLabel(stringResource(R.string.tab_radio)) }
                )
                NavigationBarItem(
                    selected = tab == dvrIdx,
                    onClick = { guardLeave { TabController.clearEpgOrigin(); resetDvr++; tab = dvrIdx } },   // M813
                    icon = { androidx.compose.material3.Icon(
                        Icons.AutoMirrored.Filled.Dvr, contentDescription = null) },
                    label = { TabLabel(stringResource(R.string.tab_dvr)) }
                )
                NavigationBarItem(
                    selected = tab == setIdx,
                    onClick = {
                        if (tab == setIdx) guardLeave { resetSet++ }   // re-tap: back to the root of the settings
                        else { TabController.clearEpgOrigin(); tab = setIdx }   // M813
                    },
                    icon = { androidx.compose.material3.Icon(
                        Icons.Default.Dns, contentDescription = null) },
                    label = { TabLabel(stringResource(R.string.tab_settings)) }
                )
            }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding)) {
            val tabContent: @Composable (Int) -> Unit = { t ->
                when (t) {
                    0 -> if (modernPhone) ModernPhoneHomeScreen(
                        onOpenChannels = { resetCh++; tab = chIdx },
                        onOpenEpg = { TabController.openEpgGrid(coldOpen = true, fromHome = true) },   // M827, MXS2
                    ) else ChannelsScreen(
                        resetSignal = resetCh,
                        onGoToNav = { runCatching { navFocus.requestFocus() } }
                    )
                    chIdx -> ChannelsScreen(
                        resetSignal = resetCh,
                        onGoToNav = { runCatching { navFocus.requestFocus() } },
                        // MXS2: the grid opened from Home returns there with BACK (Home is a tab only
                        // in the modern mode)
                        onGridBackHome = if (modernPhone) ({ tab = 0 }) else null
                    )
                    radioIdx -> RadioScreen(
                        resetSignal = resetRadio,
                        onGoToNav = { runCatching { navFocus.requestFocus() } }
                    )
                    dvrIdx -> DvrScreen(resetSignal = resetDvr)
                    else -> {
                        val ctx = androidx.compose.ui.platform.LocalContext.current
                        var unlocked by remember { mutableStateOf(!ParentalLock.settingsNeedsPin(ctx)) }
                        if (unlocked) {
                            ServersTab(resetSignal = resetSet)
                        } else {
                            PinDialog(
                                title = stringResource(R.string.plock_unlock_settings),
                                onDismiss = { tab = homeTab },
                                onComplete = { pin ->
                                    if (ParentalLock.checkPin(ctx, pin)) {
                                        ParentalLock.markUnlocked(ctx); unlocked = true; true
                                    } else false
                                }
                            )
                        }
                    }
                }
            }
            // Always the same structure (AnimatedContent), so that switching the classic<->modern mode
            // does not unmount the tab content (otherwise e.g. a subpage in the Settings would be lost).
            // The transition fade only in the modern mode; classic = an instant change (no animation).
            val modernNow = isModernUi()
            androidx.compose.animation.AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    if (modernNow) {
                        androidx.compose.animation.fadeIn(
                            androidx.compose.animation.core.tween(180)
                        ) togetherWith androidx.compose.animation.fadeOut(
                            androidx.compose.animation.core.tween(120)
                        )
                    } else {
                        androidx.compose.animation.EnterTransition.None togetherWith
                            androidx.compose.animation.ExitTransition.None
                    }
                },
                label = "tabFade"
            ) { t ->
                // M482: during the transition both cards are on screen at once and without
                // their own background one was visible through the other (the texts
                // overlapped). An opaque background removes that.
                androidx.compose.foundation.layout.Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                ) { tabContent(t) }
            }
        }
    }

    leaveConfirm?.let { action ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { leaveConfirm = null },
            title = { Text(stringResource(
                if (TabController.settingsDirtyUnsaved.value) R.string.srv_leave_title else R.string.set_leave_title)) },
            text = { Text(stringResource(
                if (TabController.settingsDirtyUnsaved.value) R.string.srv_leave_msg else R.string.set_leave_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    TabController.settingsDirty.value = false
                    TabController.settingsDirtyUnsaved.value = false
                    leaveConfirm = null
                    action()
                }) { Text(stringResource(
                    if (TabController.settingsDirtyUnsaved.value) R.string.srv_leave_yes else R.string.set_leave_yes)) }
            },
            dismissButton = {
                TextButton(onClick = { leaveConfirm = null }) {
                    Text(stringResource(R.string.set_leave_no))
                }
            }
        )
    }

    if (showExit) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showExit = false },
            title = { Text(stringResource(R.string.exit_title)) },
            text = { Text(stringResource(R.string.exit_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    showExit = false
                    activity?.let { RadioPlayerService.stop(it) }
                    activity?.finish()
                }) {
                    Text(stringResource(R.string.exit_yes))
                }
            },
            dismissButton = {
                TextButton(onClick = { showExit = false }) {
                    Text(stringResource(R.string.exit_no))
                }
            }
        )
    }
}

@Composable
fun ServersTab(vm: ServersViewModel = viewModel(), resetSignal: Int = 0) {
    ServerList(vm = vm, resetSignal = resetSignal)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerList(vm: ServersViewModel, resetSignal: Int = 0) {
    val servers by vm.servers.collectAsState()
    val activeId by vm.activeId.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var section by remember { mutableStateOf<String?>(null) }
    var lastSection by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<TvhServer?>(null) }
    var showForm by remember { mutableStateOf(false) }
    var lastEditedId by remember { mutableStateOf<String?>(null) }
    // M888 (issue #53): the server transfer from a phone to a TV — "choice" / "receive" (TV), "send" (phone)
    var pair by remember { mutableStateOf<String?>(null) }
    val pairTv = remember { isTvUiMode(ctx) }
    val pairCanSend = remember {
        !pairTv && !isAutomotive(ctx) &&
            ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)
    }
    var restoreFocusSignal by remember { mutableStateOf(0) }
    val editRestoreFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val addRestoreFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    // M834: one focus requester per category of the single list (SettingsCats)
    val catFocus = remember {
        SettingsCats.all.associate { it.key to androidx.compose.ui.focus.FocusRequester() }
    }
    val sectionFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    var legalDoc by remember { mutableStateOf<LegalDoc?>(null) }
    // M836: the focus is inside the content of the wide (TV) layout. RIGHT from the category list
    // moves it there without opening the category (section stays null), so Back was not handled
    // here at all and the host closed the whole Settings.
    var contentFocused by remember { mutableStateOf(false) }

    LaunchedEffect(resetSignal) {
        if (resetSignal > 0) { legalDoc = null; section = null; lastSection = null; showForm = false; pair = null; editing = null; contentFocused = false; TabController.settingsDirty.value = false }
    }
    // on every section change start "clean" (changes are marked only by a user action)
    LaunchedEffect(section) { TabController.settingsDirty.value = false }
    // after the return to the list put the focus back on the category it was left from;
    // on entering a section give the focus to the first control
    LaunchedEffect(section) {
        if (section == null) {
            val target = (lastSection?.let { catFocus[it] }) ?: catFocus["general"]
            runCatching { target?.requestFocus() }
        } else runCatching { sectionFocus.requestFocus() }
    }

    // Back: form -> server list (the section stays); legal -> section; section -> root.
    BackHandler(enabled = showForm || legalDoc != null || section != null || contentFocused) {
        when {
            showForm -> { showForm = false; editing = null; vm.resetTest(); restoreFocusSignal++ }
            legalDoc != null -> legalDoc = null
            section != null -> { section = null; TabController.settingsDirty.value = false }
            else -> {
                // M836: entered with RIGHT — back to the category whose content is shown, as after OK
                contentFocused = false
                TabController.settingsDirty.value = false
                runCatching { (catFocus[lastSection ?: "general"])?.requestFocus() }
            }
        }
    }

    // After the form is closed put the focus back where it was entered from (the server being edited / Add)
    LaunchedEffect(restoreFocusSignal) {
        if (restoreFocusSignal > 0) {
            kotlinx.coroutines.delay(120)
            val target = if (lastEditedId != null) editRestoreFocus else addRestoreFocus
            runCatching { target.requestFocus() }
        }
    }

    when (pair) {   // M888
        "choice" -> {
            PairChoiceScreen(
                onPhone = { pair = "receive" },
                onManual = { pair = null; editing = null; lastEditedId = null; showForm = true },
                onBack = { pair = null; restoreFocusSignal++ }
            )
            return
        }
        "receive" -> {
            PairReceiveScreen(vm, servers, onClose = { pair = null; lastEditedId = null; restoreFocusSignal++ })
            return
        }
        "send" -> {
            PairSendScreen(servers, activeId, onClose = { pair = null })
            return
        }
    }

    if (showForm) {
        ServerForm(
            vm = vm,
            existing = editing,
            onClose = { showForm = false; editing = null; vm.resetTest(); restoreFocusSignal++ }
        )
        return
    }

    val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600
    // M393: the Remote control section only makes sense on TV (it enables the receiver on the box);
    // on a phone we hide it — a phone is the remote, not the controlled device.
    val ctxTvChk = androidx.compose.ui.platform.LocalContext.current
    val isTvSettings = remember { isTvUiMode(ctxTvChk) }   // M679
    // M768: after BACK from a section's content to the category list the side panel keeps showing
    // the category that was left (it also keeps the focus) — until now the content jumped to
    // "General" while the focus stayed on the left category
    val effective = section ?: lastSection ?: "general"

    // shared section content (used in both the sidebar and the drill-down mode)
    val renderContent: @Composable (String) -> Unit = { sec ->
        when (sec) {
            "general" -> GeneralSettings(ctx)
            "vzhlad" -> AppearanceSettings(ctx)
            "playback" -> PlaybackSettings(ctx)
            "archive" -> ArchiveSettings(ctx)   // M802
            "plock" -> ParentalSettings(ctx)
            "servers" -> ServersSettings(vm, servers, activeId,
                // M888: on TV "Add server" first offers the transfer from a phone
                onAdd = { editing = null; lastEditedId = null; if (pairTv) pair = "choice" else showForm = true },
                onSendToTv = if (pairCanSend && servers.isNotEmpty()) ({ pair = "send" }) else null,
                onEdit = { editing = it; lastEditedId = it.id; showForm = true },
                restoreEditId = lastEditedId,
                restoreEditFocus = editRestoreFocus,
                addFocus = addRestoreFocus)
            "remote" -> RemoteSettings(ctx, servers, activeId)
            "advanced" -> AdvancedSettings(ctx)   // M724
            "info" -> InfoSettings(ctx, servers, activeId) { legalDoc = it }
            else -> {}
        }
    }

    // M834: the only per-category values that depend on live state (server count, app version)
    val catBadge: (String) -> String? = { key ->
        when (key) {
            "servers" -> servers.size.takeIf { it > 0 }?.toString()
            "info" -> BuildConfig.VERSION_NAME
            else -> null
        }
    }

    val title = if (legalDoc != null) legalDoc!!.title
        else if (wide) stringResource(R.string.tab_settings)
        // M834: the section title comes from the same list as the category items
        else stringResource(SettingsCats.all.firstOrNull { it.key == section }?.titleRes ?: R.string.tab_settings)

    Scaffold(
        // M788: the outer Scaffold (MainActivity) already insets the content by the system bars; a
        // second inset here pushed the title down by the height of the status bar and ended the
        // content early above the bottom bar (as M386 fixed for the guide grid).
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
                title = { Text(title) },
                navigationIcon = {
                    // back arrow: always with a legal document; on a narrow screen also within a section
                    if (legalDoc != null || (!wide && section != null)) {
                        androidx.compose.material3.IconButton(onClick = {
                            if (legalDoc != null) legalDoc = null
                            else { section = null; TabController.settingsDirty.value = false }
                        }) {
                            Text("\u2039", style = MaterialTheme.typography.headlineMedium)
                        }
                    }
                }
            )
        }
    ) { padding ->
        val legal = legalDoc
        if (legal != null) {
            LegalScreen(legal, Modifier.padding(padding)) { legalDoc = null }
        } else if (wide) {
            // TV / wider screen: side panel with categories (icons) + content on the right
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                Column(
                    Modifier
                        .width(300.dp)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .focusGroup()
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                ) {
                    // M834: the categories come from the single ordered list
                    for (cat in SettingsCats.all) {
                        // M393: a TV-only category is left out on a phone
                        if (!cat.tvOnly || isTvSettings) androidx.compose.runtime.key(cat.key) {
                            SettingsNavItem(cat.icon, stringResource(cat.titleRes), effective == cat.key, catFocus[cat.key],
                                // M886: RIGHT landed on the nearest control of the content — in Servers
                                // that was "Delete" of the active server
                                rightTo = sectionFocus,
                                subtitle = stringResource(cat.subtitleRes),
                                badge = catBadge(cat.key),
                                chipBgL = cat.chipBgL, chipFgL = cat.chipFgL, chipBgD = cat.chipBgD, chipFgD = cat.chipFgD
                            ) { lastSection = cat.key; section = cat.key }
                        }
                    }
                }
                Box(
                    Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .onFocusChanged { contentFocused = isTvSettings && it.hasFocus }   // M836
                        .focusRequester(sectionFocus)
                        .focusGroup()
                        .padding(horizontal = 24.dp, vertical = 16.dp)
                ) {
                    renderContent(effective)
                }
            }
        } else {
            // Phone: the original drill-down (list of categories -> detail)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState())
                    .focusRequester(sectionFocus)
                    .focusGroup()
            ) {
                if (section == null) {
                    // M834: the same list as the TV side panel
                    for (cat in SettingsCats.all) {
                        // M393: a TV-only category is left out on a phone
                        if (!cat.tvOnly || isTvSettings) androidx.compose.runtime.key(cat.key) {
                            SettingsCategory(stringResource(cat.titleRes), catFocus[cat.key],
                                icon = cat.icon, subtitle = stringResource(cat.subtitleRes),
                                badge = catBadge(cat.key),
                                chipBgL = cat.chipBgL, chipFgL = cat.chipFgL, chipBgD = cat.chipBgD, chipFgD = cat.chipFgD
                            ) { lastSection = cat.key; section = cat.key }
                        }
                    }
                } else {
                    renderContent(section!!)
                }
            }
        }
    }
}



// M834: the settings categories in display order — the one list behind the focus map, the
// section title, the TV side panel and the phone list. The content of a section stays in
// ServerList.renderContent (it needs the screen's state).
private class SettingsCat(
    val key: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val titleRes: Int,
    val subtitleRes: Int,
    val chipBgL: Long, val chipFgL: Long, val chipBgD: Long, val chipFgD: Long,
    val tvOnly: Boolean = false
)

private object SettingsCats {
    val all = listOf(
        SettingsCat("general", Icons.Filled.Tune, R.string.set_cat_general, R.string.set_sub_general,
            0xFFE0F2EF, 0xFF0F8A63, 0xFF0F2E22, 0xFF7FE3BF),
        SettingsCat("playback", Icons.Filled.PlayArrow, R.string.set_cat_playback, R.string.set_sub_playback,
            0xFFD8F0FB, 0xFF1877A8, 0xFF12283A, 0xFF7CC4E8),
        SettingsCat("archive", Icons.Filled.VideoLibrary, R.string.dvr_archive, R.string.set_sub_archive,   // M802
            0xFFFDEBD3, 0xFFB3611A, 0xFF3A2812, 0xFFF0B46A),
        SettingsCat("vzhlad", Icons.Filled.Palette, R.string.set_cat_appearance, R.string.set_sub_appearance,
            0xFFEDE7FE, 0xFF534AB7, 0xFF241F45, 0xFFAFA9EC),
        SettingsCat("plock", Icons.Filled.Lock, R.string.plock_title, R.string.set_sub_plock,
            0xFFFFE1E1, 0xFFD64545, 0xFF3A1D20, 0xFFEF8A88),
        SettingsCat("servers", Icons.Filled.Dns, R.string.set_cat_servers, R.string.set_sub_servers,
            0xFFE3E0FB, 0xFF6A5AD8, 0xFF241F45, 0xFFA99BF5),
        // M393: the Remote control section only on TV
        SettingsCat("remote", Icons.Filled.SettingsRemote, R.string.set_cat_remote, R.string.set_sub_remote,
            0xFFFFECCC, 0xFFC07A17, 0xFF3A2B12, 0xFFE8B96A, tvOnly = true),
        SettingsCat("advanced", Icons.Filled.Build, R.string.set_cat_advanced, R.string.set_sub_advanced,   // M724
            0xFFECEFF4, 0xFF5A6678, 0xFF262C36, 0xFFB4BFCF),
        SettingsCat("info", Icons.Filled.Info, R.string.set_cat_info, R.string.set_sub_info,
            0xFFE0F2EF, 0xFF0F8A63, 0xFF0F2E22, 0xFF7FE3BF)
    )
}

// Settings side panel item (icon + name) for TV/wider screens.
@Composable
private fun SettingsNavItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean,
    focusRequester: androidx.compose.ui.focus.FocusRequester?,
    /** M886: where RIGHT (towards the content) goes — its first control, not whatever lies nearest. */
    rightTo: androidx.compose.ui.focus.FocusRequester? = null,
    subtitle: String? = null,
    badge: String? = null,
    chipBgL: Long = 0xFFE0F2EF, chipFgL: Long = 0xFF0F8A63,
    chipBgD: Long = 0xFF0F2E22, chipFgD: Long = 0xFF7FE3BF,
    onClick: () -> Unit
) {
    if (isModernUi()) {
        // Modern sidebar (M320): a card with a coloured icon chip, a subtitle and a badge
        val cs = MaterialTheme.colorScheme
        val light = isLightTheme()
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(
                    if (selected) cs.primaryContainer.copy(alpha = if (light) 0.45f else 0.5f)
                    else if (light) cs.surfaceContainerLowest else cs.surfaceContainer
                )
                .border(
                    if (selected) 1.5.dp else 1.dp,
                    if (selected) cs.primary else cs.outlineVariant,
                    RoundedCornerShape(14.dp)
                )
                .dpadFocusable(RoundedCornerShape(14.dp))
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .then(if (rightTo != null) Modifier.focusProperties { end = rightTo } else Modifier)
                .clickable { onClick() }
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(36.dp).clip(RoundedCornerShape(10.dp))
                    .background(androidx.compose.ui.graphics.Color(if (light) chipBgL else chipBgD)),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    icon, contentDescription = null,
                    tint = androidx.compose.ui.graphics.Color(if (light) chipFgL else chipFgD),
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = if (selected) cs.primary else cs.onSurface,
                    maxLines = 1
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
            if (badge != null) {
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier.clip(RoundedCornerShape(11.dp))
                        .background(if (light) cs.surfaceContainer else cs.surfaceContainerHigh)
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        color = cs.onSurfaceVariant, maxLines = 1
                    )
                }
            }
        }
        return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.20f)
                else androidx.compose.ui.graphics.Color.Transparent
            )
            .dpadFocusable()
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .then(if (rightTo != null) Modifier.focusProperties { end = rightTo } else Modifier)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        androidx.compose.material3.Icon(
            icon,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary
                   else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(14.dp))
        Text(
            label,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}
