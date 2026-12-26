package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import org.json.JSONArray
import org.json.JSONObject
import sk.tvhclient.shared.model.DvrEntry
import sk.tvhclient.shared.model.TvhServer
import java.io.File

/**
 * M802 (issue #36, step 1): recordings downloaded to the device for playback without the server.
 *
 * [DownloadPref] — the settings (on/off, where to store, Wi-Fi only).
 * [DownloadStore] — the list of downloads (kept in SharedPreferences as JSON, mirrored in a Compose
 * state) and the operations on it; the transfer itself is done by [DownloadService].
 *
 * A finished download is served by [DvrProxy] under the recording's own /dvrfile URL, so the
 * player (container check, time index, seeking) works exactly as with the server.
 * Files live in the app's own folder on the chosen volume (no storage permission needed);
 * uninstalling the app removes them.
 */
object DownloadPref {
    private const val PREFS = "app_prefs"
    private const val KEY_ON = "dl_enabled"
    private const val KEY_DIR = "dl_dir"
    private const val KEY_WIFI = "dl_wifi_only"

    private var onState: MutableState<Boolean>? = null

    /** On by default on phones and tablets, off on TV devices (little storage; an option for an external disk). */
    fun enabled(c: Context): Boolean {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (p.contains(KEY_ON)) p.getBoolean(KEY_ON, false) else !isTvUiMode(c)
    }
    fun enabledState(c: Context): MutableState<Boolean> = onState ?: mutableStateOf(enabled(c)).also { onState = it }
    fun setEnabled(c: Context, on: Boolean) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        enabledState(c).value = on
    }

    fun wifiOnly(c: Context): Boolean = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WIFI, true)
    fun setWifiOnly(c: Context, on: Boolean) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_WIFI, on).apply()
    }

    /** The app's folders on the mounted volumes: the first is the device's own storage, the rest are disks/cards. */
    fun volumes(c: Context): List<File> {
        val ext = runCatching { c.getExternalFilesDirs(null).filterNotNull() }.getOrDefault(emptyList())
        return ext.ifEmpty { listOf(c.filesDir) }
    }

    /** The chosen volume if it is still mounted, the device's own storage otherwise. */
    fun dir(c: Context): File {
        val vols = volumes(c)
        val want = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DIR, null)
        val base = vols.firstOrNull { it.absolutePath == want } ?: vols.first()
        return File(base, "recordings").also { runCatching { it.mkdirs() } }
    }
    fun chosen(c: Context): String = volumes(c).let { v ->
        val want = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DIR, null)
        (v.firstOrNull { it.absolutePath == want } ?: v.first()).absolutePath
    }
    fun setDir(c: Context, path: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DIR, path).apply()
    }
}

data class DlItem(
    val serverId: String,
    val uuid: String,
    val commandId: String,
    val title: String,
    val subtitle: String,
    val description: String,
    val channel: String,
    val start: Long,
    val stop: Long,
    val startReal: Long,
    val stopReal: Long,
    val startExtra: Long,
    val stopExtra: Long,
    val totalBytes: Long,
    val doneBytes: Long,
    val state: String,
    val path: String,
    /** Why it failed ("space" = not enough room), "" otherwise. */
    val reason: String = "",
    /** M903 (issue #73): the recording's channel, for the parental lock ("" = a download made before M903). */
    val channelUuid: String = ""
) {
    val key: String get() = "$serverId:$uuid"
    val fraction: Float get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
    /** Still to be transferred (the service keeps running for these). */
    val pending: Boolean get() = state == DownloadStore.QUEUED || state == DownloadStore.RUNNING || state == DownloadStore.WAITING

    fun toEntry(): DvrEntry = DvrEntry(
        uuid = uuid, dispTitle = title, dispSubtitle = subtitle, dispDescription = description,
        channelName = channel, start = start, stop = stop, startReal = startReal, stopReal = stopReal,
        startExtra = startExtra, stopExtra = stopExtra,
        duration = if (stop > start) stop - start else 0, fileSize = totalBytes,
        status = "completed", dvrId = if (commandId != uuid) commandId else "",
        channelUuid = channelUuid   // M903 (issue #73)
    )
}

object DownloadStore {
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val WAITING = "waiting"   // for an unmetered network, or for the next try after a network error
    const val PAUSED = "paused"
    const val DONE = "done"
    const val FAILED = "failed"

    private const val PREFS = "downloads"
    private const val KEY = "items"

    /** Every download, in the order they were added. */
    val items: MutableState<List<DlItem>> = mutableStateOf(emptyList())
    private var loaded = false
    private val lock = Any()

    /** Loads the list once; a download interrupted by the end of the process goes back to the queue. */
    fun init(c: Context) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val raw = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            val list = ArrayList<DlItem>()
            if (raw != null) runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    var st = o.optString("state", QUEUED)
                    if (st == RUNNING) st = QUEUED
                    val path = o.optString("path")
                    val onDisk = runCatching { File(path).length() }.getOrDefault(0L)
                    list.add(DlItem(
                        o.optString("serverId"), o.optString("uuid"), o.optString("commandId"), o.optString("title"),
                        o.optString("subtitle"), o.optString("description"), o.optString("channel"),
                        o.optLong("start"), o.optLong("stop"), o.optLong("startReal"), o.optLong("stopReal"),
                        o.optLong("startExtra"), o.optLong("stopExtra"), o.optLong("totalBytes"),
                        if (st == DONE) o.optLong("doneBytes") else onDisk, st, path, o.optString("reason"),
                        o.optString("channelUuid")
                    ))
                }
            }
            items.value = list
        }
        DvrProxy.localFileFor = { serverId, id -> localFile(serverId, id) }
        if (items.value.any { it.pending }) DownloadService.start(c)
    }

    /**
     * M903 (issue #70): the app is back in front. A download that still waits while the service is
     * gone (Android 15+ ended it at its time limit) is started again - [init] does that only once
     * per process, and nothing else did.
     */
    fun kick(c: Context) {
        if (!loaded || DownloadService.running) return
        if (items.value.any { it.pending }) DownloadService.start(c)
    }

    private fun save(c: Context) {
        val arr = JSONArray()
        for (it in items.value) arr.put(JSONObject().apply {
            put("serverId", it.serverId); put("uuid", it.uuid); put("commandId", it.commandId); put("title", it.title)
            put("subtitle", it.subtitle); put("description", it.description); put("channel", it.channel)
            put("start", it.start); put("stop", it.stop); put("startReal", it.startReal); put("stopReal", it.stopReal)
            put("startExtra", it.startExtra); put("stopExtra", it.stopExtra); put("totalBytes", it.totalBytes)
            put("doneBytes", it.doneBytes); put("state", it.state); put("path", it.path); put("reason", it.reason)
            put("channelUuid", it.channelUuid)
        })
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    /** Changes one item; [persist] false for the frequent progress updates (saved every few seconds by the service). */
    fun update(c: Context, key: String, persist: Boolean = true, change: (DlItem) -> DlItem) {
        synchronized(lock) {
            items.value = items.value.map { if (it.key == key) change(it) else it }
            if (persist) save(c)
        }
    }

    fun get(serverId: String, uuid: String): DlItem? = items.value.firstOrNull { it.serverId == serverId && it.uuid == uuid }
    fun byKey(key: String): DlItem? = items.value.firstOrNull { it.key == key }
    fun forServer(serverId: String?): List<DlItem> = if (serverId == null) emptyList() else items.value.filter { it.serverId == serverId }

    /** The file of a finished download, null when there is none (or its disk is not mounted). */
    fun localFile(serverId: String, uuid: String): File? {
        val it = get(serverId, uuid) ?: return null
        if (it.state != DONE) return null
        return File(it.path).takeIf { f -> f.isFile && f.length() > 0 }
    }

    /** The disk of a finished download is mounted (its file is there). */
    fun available(it: DlItem): Boolean = it.state != DONE || File(it.path).isFile

    fun enqueue(c: Context, server: TvhServer, e: DvrEntry) {
        init(c)
        if (e.uuid.isBlank() || e.isRecordingNow || get(server.id, e.uuid) != null) return   // M915 (issue #105)
        val file = File(DownloadPref.dir(c), e.uuid.filter { it.isLetterOrDigit() || it == '-' } + ".ts")
        val item = DlItem(server.id, e.uuid, e.commandId, e.title, e.dispSubtitle, e.dispDescription, e.channelName,
            e.start, e.stop, e.startReal, e.stopReal, e.startExtra, e.stopExtra, e.fileSize, 0L, QUEUED, file.absolutePath, channelUuid = e.channelUuid)
        synchronized(lock) { items.value = items.value + item; save(c) }
        DownloadService.start(c)
    }

    fun pause(c: Context, key: String) = update(c, key) { if (it.pending) it.copy(state = PAUSED) else it }

    fun resume(c: Context, key: String) {
        update(c, key) { if (it.state == PAUSED || it.state == FAILED) it.copy(state = QUEUED, reason = "") else it }
        DownloadService.start(c)
    }

    /** Removes the download and its file (a running transfer notices and stops). */
    fun remove(c: Context, key: String) {
        val it = byKey(key) ?: return
        synchronized(lock) { items.value = items.value.filter { x -> x.key != key }; save(c) }
        runCatching { File(it.path).delete() }
    }

    fun totalBytes(list: List<DlItem>): Long = list.sumOf { if (it.state == DONE) it.totalBytes else it.doneBytes }

    /** MXA1: from 1024 GB up in TB (a whole archive used to read "15567,1 GB"). */
    fun fmtSize(bytes: Long): String = when {
        bytes >= 1L shl 40 -> String.format(java.util.Locale.getDefault(), "%.1f TB", bytes / (1L shl 40).toDouble())
        bytes >= 1L shl 30 -> String.format(java.util.Locale.getDefault(), "%.1f GB", bytes / (1L shl 30).toDouble())
        else -> String.format(java.util.Locale.getDefault(), "%d MB", bytes / (1L shl 20))
    }
}
