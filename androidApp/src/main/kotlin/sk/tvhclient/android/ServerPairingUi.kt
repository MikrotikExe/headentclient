package sk.tvhclient.android

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.model.TvhServer

// M888 (issue #53): the screens of the server transfer from a phone to a TV (see ServerPairing).

// M888-fix: a Material button shows the D-pad focus only as a faint tint — on a TV it was hard to tell
// whether "Save and connect" or "Discard" was selected. The app's own focus frame goes around them.
// The frame is in the text colour, not the accent: around a filled (accent) button an accent frame
// would not show.
private fun Modifier.focusRing(): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val ring = MaterialTheme.colorScheme.onSurface
    this
        .onFocusChanged { focused = it.isFocused }
        .border(2.dp, if (focused) ring else Color.Transparent, RoundedCornerShape(999.dp))
        .padding(3.dp)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PairScaffold(title: String, content: @Composable () -> Unit) {
    Scaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
                title = { Text(title) }
            )
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp, vertical = 12.dp)) { content() }
    }
}

// M889: the TV screens of the transfer are laid out in the middle of the screen — a heading with a
// line of explanation, then one panel or two cards with an icon — instead of two rows in the top
// left corner of an otherwise empty screen.

@Composable
private fun TvStage(content: @Composable () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) { content() }
    }
}

@Composable
private fun StageHeading(title: String, sub: String?) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        if (sub != null) {
            Spacer(Modifier.height(4.dp))
            Text(sub, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        }
    }
}

private fun panelShape(): RoundedCornerShape = RoundedCornerShape(20.dp)

@Composable
private fun panelCorner(): RoundedCornerShape = if (isModernUi()) panelShape() else RoundedCornerShape(10.dp)

@Composable
private fun IconChip(icon: androidx.compose.ui.graphics.vector.ImageVector, side: Int, strong: Boolean, warn: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    val bg = when {
        warn -> cs.tertiaryContainer
        strong -> cs.primaryContainer
        else -> cs.surfaceContainerHighest
    }
    val fg = when {
        warn -> cs.onTertiaryContainer
        strong -> cs.onPrimaryContainer
        else -> cs.onSurfaceVariant
    }
    Box(
        Modifier.size(side.dp).clip(RoundedCornerShape(if (isModernUi()) (side / 4).dp else 10.dp)).background(bg),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.material3.Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size((side * 0.58f).dp))
    }
}

/** TV: "Add server" first offers the two ways — from a phone, or the form as before. */
@Composable
internal fun PairChoiceScreen(onPhone: () -> Unit, onManual: () -> Unit, onBack: () -> Unit) {
    BackHandler { onBack() }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(120); runCatching { first.requestFocus() } }
    TvStage {
        StageHeading(stringResource(R.string.add_server), stringResource(R.string.pair_choice_sub))
        Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            ChoiceCard(
                icon = androidx.compose.material.icons.Icons.Filled.QrCodeScanner,
                title = stringResource(R.string.pair_from_phone),
                note = stringResource(R.string.pair_from_phone_note),
                tag = stringResource(R.string.pair_fastest),
                modifier = Modifier.focusRequester(first),
                onClick = onPhone
            )
            ChoiceCard(
                icon = androidx.compose.material.icons.Icons.Filled.Keyboard,
                title = stringResource(R.string.pair_manual),
                note = stringResource(R.string.pair_manual_note),
                tag = null,
                modifier = Modifier,
                onClick = onManual
            )
        }
        Text(
            stringResource(R.string.pair_keys_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun ChoiceCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String, note: String, tag: String?, modifier: Modifier, onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val shape = panelCorner()
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier
            .width(290.dp)
            .height(280.dp)
            .onFocusChanged { focused = it.isFocused }
            .dpadFocusable(shape)
            .clip(shape)
            .background(cs.surfaceContainer)
            .border(1.dp, cs.outlineVariant, shape)
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        IconChip(icon, 84, strong = focused)
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(
            note, color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center, maxLines = 3
        )
        if (tag != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                tag, color = cs.onPrimaryContainer, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(cs.primaryContainer).padding(horizontal = 12.dp, vertical = 3.dp)
            )
        }
    }
}

/**
 * M910 (issue #53): the way to the QR code on the welcome screen of a TV — on a new TV there is no
 * server yet, so "Add server" in the settings could not be reached without typing one by hand.
 */
@Composable
internal fun PairPhoneCard(modifier: Modifier, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val shape = panelCorner()
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            // the focus frame is in the text colour: the card has an accent border of its own
            .border(if (focused) 3.dp else 1.dp, if (focused) cs.onSurface else cs.primary, shape)
            .padding(3.dp)
            .clip(shape)
            .background(cs.primary.copy(alpha = if (focused) 0.24f else 0.14f))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconChip(androidx.compose.material.icons.Icons.Filled.QrCodeScanner, 44, strong = true)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.pair_from_phone), color = cs.onSurface,
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(R.string.pair_fastest), color = cs.onPrimaryContainer,
                    style = MaterialTheme.typography.labelMedium, maxLines = 1,
                    modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(cs.primaryContainer).padding(horizontal = 10.dp, vertical = 2.dp)
                )
            }
            Text(
                stringResource(R.string.pair_from_phone_note), color = cs.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * M910 (issue #53): the phone's own camera read the TV's code and opened it in the app — straight to
 * the choice of the server. Sending is a part of the settings, so their PIN applies here as well.
 */
@Composable
internal fun PairLinkScreen(offer: ServerPairing.Offer, servers: List<TvhServer>, activeId: String?, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var unlocked by remember { mutableStateOf(!ParentalLock.settingsNeedsPin(ctx)) }
    androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (unlocked) {
            Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                // another code read meanwhile starts anew
                androidx.compose.runtime.key(offer) { PairSendScreen(servers, activeId, onClose, initialOffer = offer) }
            }
        } else PinDialog(
            title = stringResource(R.string.plock_unlock_settings),
            onDismiss = onClose,
            onComplete = { pin ->
                if (ParentalLock.checkPin(ctx, pin)) { ParentalLock.markUnlocked(ctx); unlocked = true; true } else false
            }
        )
    }
}

private fun qrBitmap(text: String, size: Int): Bitmap? = runCatching {
    val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val px = IntArray(size * size)
    for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m.get(x, y)) 0xFF0B1020.toInt() else 0xFFFFFFFF.toInt()
    Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}.getOrNull()

/**
 * TV: the code on the screen while the listener waits, then the entry that arrived with the
 * question whether to save it. Leaving the screen closes the listener.
 */
@Composable
internal fun PairReceiveScreen(vm: ServersViewModel, servers: List<TvhServer>, onClose: () -> Unit) {
    BackHandler { onClose() }
    val cs = MaterialTheme.colorScheme
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    var received by remember { mutableStateOf<TvhServer?>(null) }
    var offer by remember { mutableStateOf<ServerPairing.Offer?>(null) }
    var noNetwork by remember { mutableStateOf(false) }
    var expired by remember { mutableStateOf(false) }
    val totalSec = (ServerPairing.VALID_MS / 1000L).toInt()
    var leftSec by remember { mutableStateOf(totalSec) }
    var attempt by remember { mutableStateOf(0) }
    val receiver = remember {
        ServerPairing.Receiver(newId = { vm.newId() }, onServer = { s -> main.post { received = s } })
    }
    DisposableEffect(Unit) { onDispose { receiver.stop() } }
    LaunchedEffect(attempt) {
        expired = false
        received = null
        leftSec = totalSec
        val o = withContext(Dispatchers.IO) { receiver.start() }
        offer = o
        noNetwork = o == null
        if (o == null) return@LaunchedEffect
        val end = android.os.SystemClock.elapsedRealtime() + ServerPairing.VALID_MS
        while (received == null) {
            val left = end - android.os.SystemClock.elapsedRealtime()
            if (left <= 0) break
            leftSec = (left / 1000L).toInt()
            delay(1000)
        }
        if (received == null) { expired = true; offer = null; receiver.stop() }
    }

    val got = received
    when {
        got != null -> ReceivedCard(
            server = got,
            onSave = {
                // the same server sent again replaces its entry instead of adding a second one
                val same = servers.firstOrNull {
                    it.host.equals(got.host, ignoreCase = true) && it.port == got.port &&
                        it.htspPort == got.htspPort && it.username == got.username
                }
                val s = if (same != null) got.copy(id = same.id) else got
                vm.save(s)
                vm.setActive(s.id)
                onClose()
            },
            onDiscard = onClose
        )
        noNetwork -> EndState(
            androidx.compose.material.icons.Icons.Filled.WifiOff,
            stringResource(R.string.pair_no_network), stringResource(R.string.pair_no_network_sub),
            stringResource(R.string.retry), { attempt++ }, onClose
        )
        expired -> EndState(
            androidx.compose.material.icons.Icons.Filled.Schedule,
            stringResource(R.string.pair_expired), stringResource(R.string.pair_expired_sub),
            stringResource(R.string.pair_new_code), { attempt++ }, onClose
        )
        else -> {
            val o = offer
            val bmp = remember(o) { o?.let { qrBitmap(ServerPairing.toText(it), 720) } }
            val cancel = remember { FocusRequester() }
            LaunchedEffect(Unit) { delay(150); runCatching { cancel.requestFocus() } }
            val shape = panelCorner()
            TvStage {
                StageHeading(stringResource(R.string.pair_tv_title), stringResource(R.string.pair_tv_sub))
                Row(
                    Modifier
                        .clip(shape)
                        .background(cs.surfaceContainer)
                        .border(1.dp, cs.outlineVariant, shape)
                        .padding(horizontal = 26.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(230.dp).clip(RoundedCornerShape(14.dp)).background(Color.White).padding(10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (bmp != null) Image(bmp.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize())
                        else CircularProgressIndicator()
                    }
                    Spacer(Modifier.width(30.dp))
                    Column(Modifier.width(370.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        StepLine(1, stringResource(R.string.pair_step1))
                        StepLine(2, stringResource(R.string.pair_step2))
                        StepLine(3, stringResource(R.string.pair_step3))
                    }
                }
                Row(Modifier.width(682.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.pair_valid_short, "%d:%02d".format(leftSec / 60, leftSec % 60)),
                        color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(Modifier.width(16.dp))
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { (leftSec.toFloat() / totalSec).coerceIn(0f, 1f) },
                        modifier = Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(999.dp))
                    )
                    Spacer(Modifier.width(16.dp))
                    OutlinedButton(onClick = onClose, modifier = Modifier.focusRequester(cancel).focusRing()) {
                        Text(stringResource(R.string.cancel))
                    }
                }
                Text(
                    stringResource(R.string.pair_same_net),
                    color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun StepLine(n: Int, text: String) {
    val cs = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        Box(
            Modifier.size(30.dp).clip(RoundedCornerShape(999.dp)).background(cs.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(n.toString(), color = cs.onPrimaryContainer, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
private fun EndState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String, sub: String, action: String, onAction: () -> Unit, onClose: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(150); runCatching { fr.requestFocus() } }
    val shape = panelCorner()
    TvStage {
        Column(
            Modifier
                .width(440.dp)
                .clip(shape)
                .background(cs.surfaceContainer)
                .border(1.dp, cs.outlineVariant, shape)
                .padding(horizontal = 26.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            IconChip(icon, 76, strong = false, warn = true)
            Spacer(Modifier.height(14.dp))
            Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Text(sub, color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onAction, modifier = Modifier.focusRequester(fr).focusRing()) { Text(action) }
                OutlinedButton(onClick = onClose, modifier = Modifier.focusRing()) { Text(stringResource(R.string.close)) }
            }
        }
    }
}

@Composable
private fun ReceivedCard(server: TvhServer, onSave: () -> Unit, onDiscard: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val save = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(150); runCatching { save.requestFocus() } }
    val shape = panelCorner()
    TvStage {
        Column(
            Modifier
                .width(560.dp)
                .clip(shape)
                .background(cs.surfaceContainer)
                .border(1.dp, cs.outlineVariant, shape)
                .padding(horizontal = 26.dp, vertical = 22.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconChip(androidx.compose.material.icons.Icons.Filled.Download, 56, strong = true)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(stringResource(R.string.pair_received_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.pair_received_sub), color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Spacer(Modifier.height(14.dp))
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(cs.surfaceContainerLow).padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                InfoLine(stringResource(R.string.field_name), server.name.ifBlank { server.host })
                InfoLine(
                    stringResource(R.string.field_host),
                    server.host + " : " + server.port + if (server.useHttps) " (HTTPS)" else ""
                )
                InfoLine(
                    stringResource(R.string.field_conn_mode),
                    if (server.connectionMode == "htsp") "HTSP (" + server.htspPort + ")" else "HTTP API (" + server.port + ")"
                )
                if (server.username.isNotBlank()) InfoLine(stringResource(R.string.field_username), server.username)
                if (server.password.isNotEmpty()) InfoLine(stringResource(R.string.field_password), "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022")
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onSave, modifier = Modifier.focusRequester(save).focusRing()) { Text(stringResource(R.string.pair_save)) }
                OutlinedButton(onClick = onDiscard, modifier = Modifier.focusRing()) { Text(stringResource(R.string.pair_discard)) }
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.padding(vertical = 3.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(190.dp))
        Text(value, fontWeight = FontWeight.SemiBold)
    }
}

private enum class SendStage { SCAN, PICK, SENDING, DONE, FAILED }

/** Phone: scan the code on the TV, pick the server, send it. [initialOffer] (M910) = already scanned. */
@Composable
internal fun PairSendScreen(
    servers: List<TvhServer>, activeId: String?, onClose: () -> Unit, initialOffer: ServerPairing.Offer? = null
) {
    BackHandler { onClose() }
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var stage by remember { mutableStateOf(if (initialOffer != null) SendStage.PICK else SendStage.SCAN) }
    var failure by remember { mutableStateOf<ServerPairing.SendResult?>(null) }
    var offer by remember { mutableStateOf(initialOffer) }
    var badCode by remember { mutableStateOf(false) }
    var pickedId by remember { mutableStateOf(activeId ?: servers.firstOrNull()?.id) }
    var camGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val askCam = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camGranted = it }
    // M910: only when the app's own scanner is shown
    LaunchedEffect(stage == SendStage.SCAN) {
        if (stage == SendStage.SCAN && !camGranted) runCatching { askCam.launch(Manifest.permission.CAMERA) }
    }

    val title = when (stage) {
        SendStage.SCAN -> stringResource(R.string.pair_scan_title)
        SendStage.PICK -> stringResource(R.string.pair_pick_title)
        else -> stringResource(R.string.pair_send_btn)
    }
    PairScaffold(title) {
        when (stage) {
            SendStage.SCAN -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (camGranted) {
                    QrScanner(
                        Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    ) { text ->
                        val o = ServerPairing.parse(text)
                        if (o == null) badCode = true else { badCode = false; offer = o; stage = SendStage.PICK }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (badCode) stringResource(R.string.pair_bad_code) else stringResource(R.string.pair_step3),
                        color = if (badCode) cs.error else cs.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                    Text(stringResource(R.string.pair_cam_needed), textAlign = TextAlign.Center)
                    Spacer(Modifier.height(14.dp))
                    Button(onClick = { runCatching { askCam.launch(Manifest.permission.CAMERA) } }) {
                        Text(stringResource(R.string.retry))
                    }
                    Spacer(Modifier.weight(1f))
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) }
            }
            SendStage.PICK -> Column(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    servers.forEach { s ->
                        val sel = s.id == pickedId
                        val shape = RoundedCornerShape(12.dp)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(cs.surfaceContainer)
                                .border(if (sel) 2.dp else 1.dp, if (sel) cs.primary else cs.outlineVariant, shape)
                                .clickable { pickedId = s.id }
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(s.name.ifBlank { s.host }, fontWeight = FontWeight.SemiBold)
                            Text(
                                s.host + ":" + s.port + " \u00B7 " + if (s.connectionMode == "htsp") "HTSP" else "HTTP API",
                                color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.pair_pick_note), color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { stage = SendStage.SENDING },
                    enabled = pickedId != null,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.pair_send)) }
                OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) }
            }
            SendStage.SENDING -> {
                LaunchedEffect(Unit) {
                    val o = offer
                    val s = servers.firstOrNull { it.id == pickedId }
                    val res = if (o == null || s == null) null
                    else withContext(Dispatchers.IO) { runCatching { ServerPairing.send(ctx.applicationContext, o, s) }.getOrNull() }
                    failure = res
                    stage = if (res?.ok == true) SendStage.DONE else SendStage.FAILED
                }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            SendStage.DONE -> Column(
                Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("\u2713", color = cs.primary, style = MaterialTheme.typography.displayMedium)
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.pair_sent), textAlign = TextAlign.Center)
                Spacer(Modifier.height(18.dp))
                Button(onClick = onClose) { Text(stringResource(R.string.close)) }
            }
            SendStage.FAILED -> Column(
                Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // M891: say which of the three it was, and show the address tried - "same network"
                // alone did not help when the phone was on that network and still could not connect
                val f = failure
                Text(
                    stringResource(
                        when {
                            f?.noLocalNetwork == true -> R.string.pair_fail_no_wifi
                            f?.rejected == true -> R.string.pair_fail_rejected
                            else -> R.string.pair_send_failed
                        }
                    ),
                    textAlign = TextAlign.Center
                )
                // M892: the phone is on Wi-Fi and the TV still did not answer - on a router that keeps
                // wireless clients apart "same network" is true and the transfer cannot work
                if (f != null && !f.noLocalNetwork && !f.rejected) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(R.string.pair_fail_isolated), textAlign = TextAlign.Center,
                        color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
                    )
                }
                if (!f?.detail.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        f?.detail.orEmpty(), textAlign = TextAlign.Center,
                        color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
                    )
                }
                Spacer(Modifier.height(18.dp))
                Button(onClick = { offer = null; badCode = false; stage = SendStage.SCAN }) { Text(stringResource(R.string.retry)) }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = onClose) { Text(stringResource(R.string.close)) }
            }
        }
    }
}

/** The camera picture with a QR reader behind it; [onText] gets what a code says (at most once in 1.5 s). */
@Composable
private fun QrScanner(modifier: Modifier, onText: (String) -> Unit) {
    val ctx = LocalContext.current
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val previewView = remember { PreviewView(ctx) }
    val current = rememberUpdatedState(onText)
    DisposableEffect(owner) {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val mainExecutor = ContextCompat.getMainExecutor(ctx)
        val future = ProcessCameraProvider.getInstance(ctx)
        val bound = arrayOfNulls<ProcessCameraProvider>(1)
        future.addListener({
            runCatching {
                val provider = future.get()
                bound[0] = provider
                val preview = androidx.camera.core.Preview.Builder().build()
                preview.setSurfaceProvider(previewView.surfaceProvider)
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                val reader = QRCodeReader()
                val lastAt = longArrayOf(0L)
                analysis.setAnalyzer(executor) { image ->
                    try {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastAt[0] >= 1500L) {
                            val text = decodeQr(reader, image)
                            if (text != null) {
                                lastAt[0] = now
                                mainExecutor.execute { current.value(text) }
                            }
                        }
                    } finally {
                        image.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }.onFailure { CrashLogger.report(ctx, "ServerPairing.camera", it) }
        }, mainExecutor)
        onDispose {
            runCatching { bound[0]?.unbindAll() }
            executor.shutdown()
        }
    }
    AndroidView(factory = { previewView }, modifier = modifier)
}

private fun decodeQr(reader: QRCodeReader, image: ImageProxy): String? = try {
    val plane = image.planes[0]
    val buf = plane.buffer
    val data = ByteArray(buf.remaining())
    buf.get(data)
    val src = PlanarYUVLuminanceSource(data, plane.rowStride, image.height, 0, 0, image.width, image.height, false)
    reader.decode(BinaryBitmap(HybridBinarizer(src))).text
} catch (_: Exception) {
    null
} finally {
    reader.reset()
}
