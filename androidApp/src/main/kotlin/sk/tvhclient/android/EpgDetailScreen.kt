package sk.tvhclient.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import sk.tvhclient.shared.formatDayLabel
import sk.tvhclient.shared.formatTimeHm
import sk.tvhclient.shared.model.DvbGenre
import sk.tvhclient.shared.model.EpgEvent
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import kotlinx.coroutines.launch
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Stop
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width

@Composable
fun genreLabel(topNibble: Int): String? {
    val key = DvbGenre.keyFor(topNibble) ?: return null
    val resId = when (key) {
        DvbGenre.FILM -> R.string.genre_film
        DvbGenre.NEWS -> R.string.genre_news
        DvbGenre.SHOW -> R.string.genre_show
        DvbGenre.SPORT -> R.string.genre_sport
        DvbGenre.CHILDREN -> R.string.genre_children
        DvbGenre.MUSIC -> R.string.genre_music
        DvbGenre.ARTS -> R.string.genre_arts
        DvbGenre.SOCIAL -> R.string.genre_social
        DvbGenre.EDUCATION -> R.string.genre_education
        DvbGenre.LEISURE -> R.string.genre_leisure
        else -> return null
    }
    return stringResource(resId)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpgDetailScreen(event: EpgEvent, onBack: () -> Unit) {
    BackHandler { onBack() }

    // ---- M472: recording a programme ----
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var canRecord by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var recording by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var recMessage by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    // M484: we distinguish an error from a confirmation by colour
    var recOk by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(true) }
    // M484: the same logic as in the grid — if the recording already exists, we offer
    // to cancel it instead of letting a second one be scheduled
    var existingRec by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<sk.tvhclient.shared.model.DvrEntry?>(null)
    }
    var recReload by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(0) }
    var server by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<sk.tvhclient.shared.model.TvhServer?>(null)
    }

    // The rights are determined once on opening; if the server does not report them, we show the button
    // and display any error only from the response.
    androidx.compose.runtime.LaunchedEffect(event.eventId, recReload) {
        val s = sk.tvhclient.shared.Tvh.store.active()
        server = s
        canRecord = if (s == null || event.eventId == null) false
        else DvrController.access(s).canRecord
        val chUuid = event.channelUuid
        existingRec = if (s == null || chUuid.isNullOrBlank()) null
        else DvrController.scheduledFor(s, chUuid, event.start, event.stop)
    }

    Scaffold(
        // M788: the outer Scaffold (MainActivity) already insets the content by the system bars; a
        // second inset here pushed the title down by the height of the status bar and ended the
        // content early above the bottom bar (as M386 fixed for the guide grid).
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
                title = { Text(event.title.ifBlank { "—" }, maxLines = 1) },
                navigationIcon = {
                    Text(
                        "  \u2715  ",
                        modifier = Modifier.padding(8.dp).dpadFocusable().clickable { onBack() },   // M698: visible focus on TV
                        style = MaterialTheme.typography.titleLarge
                    )
                }
            )
        }
    ) { padding ->
        // M704: the RECORD key on the remote = the Record button
        var recordRequest by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(0) }
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .onPreviewKeyEvent { e ->
                    if (e.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_RECORD) {
                        if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) recordRequest++
                        true
                    } else false
                }
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            // Time: day + from-to
            val timeLine = buildString {
                if (event.start > 0) {
                    append(formatDayLabel(event.start))
                    append("  ")
                    append(formatTimeHm(event.start))
                    if (event.stop > 0) {
                        append(" – ")
                        append(formatTimeHm(event.stop))
                    }
                }
            }
            if (timeLine.isNotBlank()) {
                Text(timeLine, style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(8.dp))
            }

            // The metadata row: genre, age rating, episode
            val genre = genreLabel(event.dvbGenreTop)
            val meta = buildList {
                if (genre != null) add(genre)
                if (event.episodeOnscreen.isNotBlank()) add(event.episodeOnscreen)
                if (event.ageRating > 0) add(stringResource(R.string.epg_age, event.ageRating))
            }
            if (meta.isNotEmpty()) {
                Text(meta.joinToString("  ·  "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
            }

            // Subtitle (episode title)
            if (event.subtitle.isNotBlank()) {
                Text(event.subtitle, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
            }

            // M472: recording — only if the user has the right and it is a future programme
            // M484: the button toggles Record <-> Cancel, as in the grid
            val nowSec = System.currentTimeMillis() / 1000
            val rec = existingRec
            if (canRecord && event.eventId != null && event.stop > nowSec) {
                Spacer(Modifier.height(4.dp))
                // M697: initial focus on Record, so that OK on a remote works straight away
                val recFocus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
                androidx.compose.runtime.LaunchedEffect(event) {
                    kotlinx.coroutines.delay(150)
                    runCatching { recFocus.requestFocus() }
                }
                // M606: an optional DVR profile selection before recording
                var askProfiles by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<List<String>>(emptyList()) }
                fun doRecord(profile: String?) {
                    val s = server ?: return
                    val eid = event.eventId ?: return
                    recording = true
                    recMessage = null
                    scope.launch {
                        if (profile != null) DvrAskPref.setLastUsed(ctx, s.id, profile)
                        val r = if (rec != null) DvrController.cancel(s, rec)
                        else DvrController.recordEvent(
                            s, eid, event.channelUuid ?: "",
                            event.start, event.stop, event.title, profile
                        )
                            val dup = if (r.success || rec != null) null
                            else DvrController.duplicateOf(s, event.title)
                            recording = false
                            recOk = r.success
                            recMessage = when {
                                r.success && rec != null -> ctx.getString(R.string.dvr_rec_cancelled)
                                r.success -> ctx.getString(R.string.dvr_rec_scheduled)
                                dup != null && dup.channelName.isNotBlank() ->
                                    ctx.getString(
                                        R.string.dvr_rec_duplicate, dup.channelName,
                                        formatDayLabel(dup.start) + " " + formatTimeHm(dup.start)
                                    )
                                else -> ConnLimitText.of(ctx, r.error) ?: ctx.getString(   // M715
                                    if (r.timeout) R.string.err_timeout else R.string.dvr_rec_failed
                                )
                            }
                            if (r.success) recReload++
                    }
                }
                if (askProfiles.isNotEmpty()) {
                    val s = server
                    DvrProfilePickDialog(
                        options = askProfiles,
                        subtitle = event.title,
                        lastUsed = s?.let { DvrAskPref.lastUsed(ctx, it.id) },
                        selected = -1,
                        onPick = { name -> askProfiles = emptyList(); doRecord(name) },
                        onDismiss = { askProfiles = emptyList() },
                        dpad = true
                    )
                }
                fun recordClick() {
                    if (recording) return
                    val s = server ?: return
                    if (rec != null) { doRecord(null); return }
                    scope.launch {
                        val opts = DvrProfileAsk.options(ctx, s)
                        if (opts.isEmpty()) doRecord(null) else askProfiles = opts
                    }
                }
                androidx.compose.runtime.LaunchedEffect(recordRequest) {
                    if (recordRequest > 0) { recordRequest = 0; recordClick() }
                }
                OutlinedButton(
                    onClick = { recordClick() },
                    enabled = !recording,
                    modifier = Modifier.fillMaxWidth().focusRequester(recFocus).dpadFocusable()
                ) {
                    val recNow = rec != null && rec.isRecordingNow   // M485
                    Icon(
                        when {
                            recNow -> Icons.Default.Stop
                            rec != null -> Icons.Default.Close
                            else -> Icons.Default.FiberManualRecord
                        },
                        contentDescription = null
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            recording -> stringResource(R.string.dvr_rec_working)
                            recNow -> stringResource(R.string.dvr_stop_button)
                            rec != null -> stringResource(R.string.dvr_rec_cancel_button)
                            else -> stringResource(R.string.dvr_rec_button)
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                recMessage?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium,
                        color = if (recOk) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error)
                }
                // M696: a rule for the whole series (only with "Enable timers" on)
                server?.let { s ->
                    Spacer(Modifier.height(6.dp))
                    RecordSeriesButton(s, event.title, event.channelUuid ?: "", canRecord, serieslink = event.serieslinkUri)
                }
                Spacer(Modifier.height(12.dp))
            }

            ProgrammeImage(event.image)   // M728 (issue #31)

            // The full description
            val desc = event.bestDescription
            Text(
                desc.ifBlank { stringResource(R.string.epg_no_description) },
                style = MaterialTheme.typography.bodyLarge
            )
            // M828: optional "Search on ČSFD / IMDb"
            ProgrammeSearchBlock(event.title)
        }
    }
}
