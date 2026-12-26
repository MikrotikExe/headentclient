package sk.tvhclient.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.model.DvrEntry

/** M802 (issue #36): the pieces of UI for downloaded recordings shared by the phone and the TV archive. */

/** The state of a download in words ("Downloading · 590 MB of 1.4 GB"). */
@Composable
internal fun dlStatusText(it: DlItem): String {
    val size = DownloadStore.fmtSize(if (it.state == DownloadStore.DONE) it.totalBytes else it.doneBytes)
    val of = if (it.totalBytes > 0 && it.state != DownloadStore.DONE) " / " + DownloadStore.fmtSize(it.totalBytes) else ""
    val word = when (it.state) {
        DownloadStore.DONE -> if (DownloadStore.available(it)) stringResource(R.string.dl_downloads) else stringResource(R.string.dl_disk_missing)
        DownloadStore.RUNNING -> stringResource(R.string.dl_state_running)
        DownloadStore.QUEUED -> stringResource(R.string.dl_state_queued)
        DownloadStore.WAITING -> stringResource(R.string.dl_state_waiting)
        DownloadStore.PAUSED -> stringResource(R.string.dl_state_paused)
        else -> if (it.reason == "space") stringResource(R.string.dl_no_space) else stringResource(R.string.dl_state_failed)
    }
    return "$word · $size$of"
}

/** The download of [uuid] on the active server, null = none. Reads the Compose state, so it follows the progress. */
@Composable
internal fun downloadOf(uuid: String): DlItem? {
    val sid = remember { Tvh.store.active()?.id } ?: return null
    return DownloadStore.items.value.firstOrNull { it.serverId == sid && it.uuid == uuid }
}

/** Phone: the button at the end of a recording's row — download / progress / downloaded (a tap opens the options). */
/**
 * M835: asks for the notification permission (Android 13+, phones) the first time a download is
 * started — without it the download ran with no progress notification at all (the app never asked).
 * A refusal changes nothing: the download runs and the list shows its progress.
 */
@Composable
private fun rememberAskNotifications(): () -> Unit {
    val ctx = LocalContext.current
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { }
    return {
        if (android.os.Build.VERSION.SDK_INT >= 33 && !isTvUiMode(ctx) &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) runCatching { launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
    }
}

@Composable
internal fun DownloadButton(entry: DvrEntry) {
    val ctx = LocalContext.current
    if (!DownloadPref.enabledState(ctx).value || entry.uuid.isBlank()) return
    val item = downloadOf(entry.uuid)
    if (item == null && entry.isRecordingNow) return   // M915 (issue #105): only a part exists yet
    var menu by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val askNotifications = rememberAskNotifications()   // M835
    Box(
        Modifier.padding(start = 6.dp).size(40.dp).clip(CircleShape)
            .clickable {
                if (item == null) { askNotifications(); Tvh.store.active()?.let { DownloadStore.enqueue(ctx, it, entry) } } else menu = true
            },
        contentAlignment = Alignment.Center
    ) {
        when {
            item == null -> Icon(Icons.Filled.Download, contentDescription = stringResource(R.string.dl_download), tint = cs.primary)
            item.state == DownloadStore.DONE -> Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = Color(0xFF1F9D63))
            item.state == DownloadStore.RUNNING ->
                Text("${(item.fraction * 100).toInt()}%", color = cs.primary, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            item.state == DownloadStore.FAILED -> Text("!", color = cs.error, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            else -> Icon(Icons.Filled.Pause, contentDescription = null, tint = cs.onSurfaceVariant)
        }
    }
    if (menu && item != null) DownloadOptionsDialog(item, entry) { menu = false }
}

/** TV: a small mark in the corner of a recording's card — downloaded, or the percentage while downloading. */
@Composable
internal fun DownloadBadge(uuid: String, modifier: Modifier = Modifier) {
    val item = downloadOf(uuid) ?: return
    val shape = RoundedCornerShape(12.dp)
    Box(modifier.padding(10.dp).clip(shape).background(Color(0xCC0E2152)).padding(horizontal = 8.dp, vertical = 3.dp)) {
        when (item.state) {
            DownloadStore.DONE -> Text("✓", color = Color(0xFF5FE0A0), fontWeight = FontWeight.Bold, fontSize = 14.sp)
            DownloadStore.RUNNING -> Text("${(item.fraction * 100).toInt()}%", color = Color(0xFF5FE0A0), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            DownloadStore.FAILED -> Text("!", color = Color(0xFFFF6B6B), fontWeight = FontWeight.Bold, fontSize = 14.sp)
            else -> Text("⏸", color = Color.White, fontSize = 13.sp)
        }
    }
}

/** What can be done with a download now: label, destructive?, action. Shared by the phone dialog and the TV info dialog. */
internal class DlAction(val label: String, val destructive: Boolean, val run: () -> Unit)

@Composable
internal fun downloadActions(entry: DvrEntry): List<DlAction> {
    val ctx = LocalContext.current
    if (!DownloadPref.enabledState(ctx).value || entry.uuid.isBlank() || entry.isRecordingNow) return emptyList()
    val item = downloadOf(entry.uuid)
    val lDownload = stringResource(R.string.dl_download)
    val lPause = stringResource(R.string.dl_pause)
    val lResume = stringResource(R.string.dl_resume)
    val lCancel = stringResource(R.string.dl_cancel)
    val lDelete = stringResource(R.string.dl_delete_local)
    val askNotifications = rememberAskNotifications()   // M835
    return when {
        item == null -> listOf(DlAction(lDownload, false) { askNotifications(); Tvh.store.active()?.let { DownloadStore.enqueue(ctx, it, entry) } })
        item.state == DownloadStore.DONE -> listOf(DlAction(lDelete, true) { DownloadStore.remove(ctx, item.key) })
        item.pending -> listOf(
            DlAction(lPause, false) { DownloadStore.pause(ctx, item.key) },
            DlAction(lCancel, true) { DownloadStore.remove(ctx, item.key) })
        else -> listOf(
            DlAction(lResume, false) { DownloadStore.resume(ctx, item.key) },
            DlAction(lCancel, true) { DownloadStore.remove(ctx, item.key) })
    }
}

/** Phone: the options of a download (pause / resume / cancel / delete from the device, and from the server with the right). */
@Composable
internal fun DownloadOptionsDialog(item: DlItem, entry: DvrEntry, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val actions = downloadActions(entry)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.title, maxLines = 2) },
        text = {
            Column {
                Text(dlStatusText(item), color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (a in actions) {
                    TextButton(onClick = { onDismiss(); a.run() }) {
                        Text(a.label, color = if (a.destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    }
                }
                // from the server too: only with the right to manage recordings
                if (item.state == DownloadStore.DONE && DvrDeleteRequest.allowed) {
                    TextButton(onClick = { onDismiss(); DownloadStore.remove(ctx, item.key); DvrDeleteRequest.ask(entry) }) {
                        Text(stringResource(R.string.dl_delete_server), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
    )
}
