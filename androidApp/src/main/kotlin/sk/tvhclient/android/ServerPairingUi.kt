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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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

/** TV: "Add server" first offers the two ways — from a phone, or the form as before. */
@Composable
internal fun PairChoiceScreen(onPhone: () -> Unit, onManual: () -> Unit, onBack: () -> Unit) {
    BackHandler { onBack() }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(120); runCatching { first.requestFocus() } }
    PairScaffold(stringResource(R.string.add_server)) {
        Column(Modifier.widthIn(max = 640.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ChoiceCard(
                stringResource(R.string.pair_from_phone), stringResource(R.string.pair_from_phone_note),
                Modifier.focusRequester(first), onPhone
            )
            ChoiceCard(stringResource(R.string.pair_manual), stringResource(R.string.pair_manual_note), Modifier, onManual)
        }
    }
}

@Composable
private fun ChoiceCard(title: String, note: String, modifier: Modifier, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(if (isModernUi()) 14.dp else 8.dp)
    Column(
        modifier
            .fillMaxWidth()
            .dpadFocusable(shape)
            .clip(shape)
            .background(cs.surfaceContainer)
            .border(1.dp, cs.outlineVariant, shape)
            .clickable { onClick() }
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(2.dp))
        Text(note, color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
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
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    var received by remember { mutableStateOf<TvhServer?>(null) }
    var offer by remember { mutableStateOf<ServerPairing.Offer?>(null) }
    var noNetwork by remember { mutableStateOf(false) }
    var expired by remember { mutableStateOf(false) }
    var leftSec by remember { mutableStateOf((ServerPairing.VALID_MS / 1000L).toInt()) }
    var attempt by remember { mutableStateOf(0) }
    val receiver = remember {
        ServerPairing.Receiver(newId = { vm.newId() }, onServer = { s -> main.post { received = s } })
    }
    DisposableEffect(Unit) { onDispose { receiver.stop() } }
    LaunchedEffect(attempt) {
        expired = false
        received = null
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

    PairScaffold(stringResource(R.string.pair_tv_title)) {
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
            noNetwork -> EndState(stringResource(R.string.pair_no_network), stringResource(R.string.retry), { attempt++ }, onClose)
            expired -> EndState(stringResource(R.string.pair_expired), stringResource(R.string.pair_new_code), { attempt++ }, onClose)
            else -> {
                val o = offer
                val bmp = remember(o) { o?.let { qrBitmap(ServerPairing.toText(it), 720) } }
                val cancel = remember { FocusRequester() }
                LaunchedEffect(Unit) { delay(150); runCatching { cancel.requestFocus() } }
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(260.dp).clip(RoundedCornerShape(16.dp)).background(Color.White).padding(12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (bmp != null) Image(bmp.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize())
                            else CircularProgressIndicator()
                        }
                        Spacer(Modifier.width(36.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("1. " + stringResource(R.string.pair_step1), style = MaterialTheme.typography.bodyLarge)
                            Text("2. " + stringResource(R.string.pair_step2), style = MaterialTheme.typography.bodyLarge)
                            Text("3. " + stringResource(R.string.pair_step3), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.pair_valid, "%d:%02d".format(leftSec / 60, leftSec % 60)),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(onClick = onClose, modifier = Modifier.focusRequester(cancel).focusRing()) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EndState(text: String, action: String, onAction: () -> Unit, onClose: () -> Unit) {
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(150); runCatching { fr.requestFocus() } }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onAction, modifier = Modifier.focusRequester(fr).focusRing()) { Text(action) }
            OutlinedButton(onClick = onClose, modifier = Modifier.focusRing()) { Text(stringResource(R.string.close)) }
        }
    }
}

@Composable
private fun ReceivedCard(server: TvhServer, onSave: () -> Unit, onDiscard: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val save = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(150); runCatching { save.requestFocus() } }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .widthIn(max = 620.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(cs.surfaceContainerHigh)
                .padding(horizontal = 28.dp, vertical = 24.dp)
        ) {
            Text(stringResource(R.string.pair_received_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(14.dp))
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
            Spacer(Modifier.height(18.dp))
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
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(170.dp))
        Text(value, fontWeight = FontWeight.SemiBold)
    }
}

private enum class SendStage { SCAN, PICK, SENDING, DONE, FAILED }

/** Phone: scan the code on the TV, pick the server, send it. */
@Composable
internal fun PairSendScreen(servers: List<TvhServer>, activeId: String?, onClose: () -> Unit) {
    BackHandler { onClose() }
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var stage by remember { mutableStateOf(SendStage.SCAN) }
    var offer by remember { mutableStateOf<ServerPairing.Offer?>(null) }
    var badCode by remember { mutableStateOf(false) }
    var pickedId by remember { mutableStateOf(activeId ?: servers.firstOrNull()?.id) }
    var camGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val askCam = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camGranted = it }
    LaunchedEffect(Unit) { if (!camGranted) runCatching { askCam.launch(Manifest.permission.CAMERA) } }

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
                    val ok = if (o == null || s == null) false
                    else withContext(Dispatchers.IO) { runCatching { ServerPairing.send(o, s) }.getOrDefault(false) }
                    stage = if (ok) SendStage.DONE else SendStage.FAILED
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
                Text(stringResource(R.string.pair_send_failed), textAlign = TextAlign.Center)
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
