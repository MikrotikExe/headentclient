package sk.tvhclient.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import sk.tvhclient.shared.Tvh
import sk.tvhclient.shared.api.DownloadResume
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * M802 (issue #36): downloads the queued recordings ([DownloadStore]) one after another, as a
 * foreground service so the transfer goes on with the screen off.
 *
 * The recording is read through [DvrProxy] (the account's login, digest, and the HTSP file read
 * for accounts without the HTTP right are all handled there). An interrupted transfer continues
 * with a Range request from the bytes already on disk. With "Wi-Fi only" a metered network makes
 * the item wait; the service checks again every few seconds.
 */
class DownloadService : Service() {

    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 4102
        /** M903 (issue #70): the service is up (between its start and its end). */
        @Volatile var running = false
            private set
        /** M903: the last worker of any instance - a new one waits for it, two must never write one file. */
        @Volatile private var lastWorker: Thread? = null

        fun start(c: Context) {
            runCatching {
                val i = Intent(c.applicationContext, DownloadService::class.java)
                if (Build.VERSION.SDK_INT >= 26) c.applicationContext.startForegroundService(i) else c.applicationContext.startService(i)
            }
        }
    }

    private var worker: Thread? = null
    private var wake: PowerManager.WakeLock? = null
    /** M901 (issue #60): the system's time limit for this kind of service ran out - the loop must end. */
    @Volatile private var timedOut = false

    /**
     * M901 (issue #60): Android 15+ gives a dataSync foreground service about 6 hours in the
     * background (a download waiting for Wi-Fi counts too). Without an answer here the system ends
     * the whole app with ForegroundServiceDidNotStopInTimeException - the background radio with it.
     * The transfer in progress goes back to waiting (the partial file stays) and the service ends;
     * the download goes on the next time the service is started.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        runCatching {
            DownloadStore.items.value.filter { it.state == DownloadStore.RUNNING }.forEach { item ->
                DownloadStore.update(this, item.key) { it.copy(state = DownloadStore.WAITING) }
            }
        }
        finish()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat(notification(getString(R.string.dl_state_running), 0, true))
        timedOut = false   // M901: a new start after the limit
        running = true     // M903
        if (worker?.isAlive != true) {
            val prev = lastWorker
            worker = Thread({
                // M903 (issue #70): a service ended at the time limit may still have its worker in a
                // wait; it ends by itself (its transfer stops once the item is back to waiting)
                if (prev != null && prev !== Thread.currentThread()) runCatching { prev.join(30_000) }
                // once more when something was queued while the loop was ending
                do { runCatching { loop() } } while (!timedOut && DownloadStore.items.value.any { it.state == DownloadStore.QUEUED })
                if (!timedOut) finish()   // M903: after the limit onTimeout has ended the service already
            }, "HeadentClient:download").apply { isDaemon = true }
            lastWorker = worker
            worker?.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false   // M903
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    private fun finish() {
        running = false   // M903
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        runCatching { if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true) }
        stopSelf()
    }

    private fun startForegroundCompat(n: Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTIF_ID, n)
        }
    }

    private fun notification(text: String, percent: Int, indeterminate: Boolean): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.dl_downloads), NotificationManager.IMPORTANCE_LOW))
        }
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(android.R.drawable.stat_sys_download)
        b.setContentTitle(getString(R.string.dl_downloads))
        b.setContentText(text)
        b.setOngoing(true)
        b.setOnlyAlertOnce(true)
        b.setProgress(100, percent, indeterminate)
        return b.build()
    }

    private fun notify(text: String, percent: Int, indeterminate: Boolean) {
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, notification(text, percent, indeterminate))
        }
    }

    /** A network the download may use: any, or an unmetered one (Wi-Fi, cable) with "Wi-Fi only". */
    private fun networkOk(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        if (!DownloadPref.wifiOnly(this)) return true
        return !cm.isActiveNetworkMetered && cm.getNetworkCapabilities(net) != null
    }

    private fun loop() {
        DownloadStore.init(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HeadentClient:download").apply { setReferenceCounted(false) }
        var idleRounds = 0
        while (true) {
            if (timedOut) return   // M901
            val next = DownloadStore.items.value.firstOrNull { it.state == DownloadStore.QUEUED || it.state == DownloadStore.WAITING }
                ?: return   // nothing left to do
            if (!networkOk()) {
                DownloadStore.update(this, next.key) { if (it.pending) it.copy(state = DownloadStore.WAITING) else it }
                notify(getString(R.string.dl_state_waiting), 0, true)
                runCatching { wake?.takeIf { it.isHeld }?.release() }
                Thread.sleep(8_000)
                continue
            }
            runCatching { wake?.acquire(6 * 3600_000L) }
            val before = DownloadStore.byKey(next.key)?.doneBytes ?: 0L
            val ok = transfer(next.key)
            val after = DownloadStore.byKey(next.key)
            if (!ok && after != null && after.pending) {
                // a network error: wait a moment and go on from where it stopped; give up after
                // several rounds without a single new byte
                idleRounds = if (after.doneBytes > before) 0 else idleRounds + 1
                if (idleRounds >= 6) {
                    idleRounds = 0
                    DownloadStore.update(this, next.key) { it.copy(state = DownloadStore.FAILED) }
                } else {
                    DownloadStore.update(this, next.key) { if (it.pending) it.copy(state = DownloadStore.WAITING) else it }
                    Thread.sleep(10_000)
                }
            } else idleRounds = 0
        }
    }

    /** One attempt on one item. True = finished or stopped by the user, false = a network error. */
    private fun transfer(key: String): Boolean {
        val item = DownloadStore.byKey(key) ?: return true
        // issue #83: the storage may not open right now (Keystore) — wait and try again like after a
        // network error; thrown from here it would end the loop, which starts over at once
        val server = try { Tvh.store.get(item.serverId) } catch (_: Throwable) { return false }
        if (server == null) { DownloadStore.update(this, key) { it.copy(state = DownloadStore.FAILED) }; return true }
        val file = File(item.path)
        runCatching { file.parentFile?.mkdirs() }
        var have = if (file.isFile) file.length() else 0L
        val need = (item.totalBytes - have).coerceAtLeast(0L)
        val free = runCatching { (file.parentFile ?: file).usableSpace }.getOrDefault(Long.MAX_VALUE)
        if (free < need + 64L * 1024 * 1024) {
            DownloadStore.update(this, key) { it.copy(state = DownloadStore.FAILED, reason = "space") }
            return true
        }
        DownloadStore.update(this, key) { it.copy(state = DownloadStore.RUNNING, doneBytes = have, reason = "") }
        val from = DownloadResume.offset(have)   // issue #110: the last byte again
        var conn: HttpURLConnection? = null
        try {
            val upstream = Tvh.dvrUrl(server, item.uuid)
            val url = DvrProxy.urlFor(server, upstream, viaHtsp = DvrProxy.needsHtspFile(server, upstream))
                ?: run { DownloadStore.update(this, key) { it.copy(state = DownloadStore.FAILED) }; return true }
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 40_000
                if (from > 0) setRequestProperty("Range", "bytes=$from-")
                setRequestProperty(DvrProxy.DOWNLOAD_HEADER, "1")   // M933: not a player's stream
            }
            val code = conn.responseCode
            if (code == 416 && have > 0) {
                // the last byte was asked for, so the file on the server is shorter than ours: complete
                // only if the server says it is just as long
                val size = conn.getHeaderField("Content-Range")?.substringAfter('/', "")?.toLongOrNull()
                if (size == have) markDone(key, have) else DownloadStore.update(this, key) { it.copy(state = DownloadStore.FAILED) }
                return true
            }
            if (code != 200 && code != 206) {
                // refused by the server (no right, deleted recording): not a matter of the network
                if (code == 401 || code == 403 || code == 404) { DownloadStore.update(this, key) { it.copy(state = DownloadStore.FAILED) }; return true }
                return false
            }
            // issue #110: a 200 may only be taken when it is the whole recording
            if (code == 200 && !DownloadResume.mayRestart(have, conn.contentType,
                    conn.getHeaderField("Content-Length")?.toLongOrNull())) {
                DownloadStore.update(this, key) { it.copy(state = DownloadStore.FAILED) }
                return true
            }
            val onDisk = have
            have = if (code == 200) 0L else from   // 200 = the Range was ignored: from the start
            val total = conn.getHeaderField("Content-Range")?.substringAfter('/', "")?.toLongOrNull()
                ?: conn.getHeaderField("Content-Length")?.toLongOrNull()?.let { it + have }
                ?: item.totalBytes
            if (total > 0 && total != item.totalBytes) DownloadStore.update(this, key, persist = false) { it.copy(totalBytes = total) }
            // cancelled (and perhaps queued again) while the request was pending: the file is gone, and
            // going on at the old position would leave a hole in a new one. Checked before opening,
            // which would create an empty file
            if (have > 0 && file.length() != onDisk) return false
            RandomAccessFile(file, "rw").use { raf ->
                if (have > 0 && raf.length() != onDisk) return false   // deleted in between
                if (have == 0L) raf.setLength(0L)   // otherwise nothing is cut off: the last byte is written over
                raf.seek(have)
                val buf = ByteArray(128 * 1024)
                var lastUi = 0L
                var lastSave = System.currentTimeMillis()
                conn.inputStream.use { src ->
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        have += n
                        val now = System.currentTimeMillis()
                        if (now - lastUi >= 1000) {
                            lastUi = now
                            val cur = DownloadStore.byKey(key)
                            // paused, cancelled or removed by the user meanwhile
                            if (cur == null) { runCatching { file.delete() }; return true }
                            if (cur.state != DownloadStore.RUNNING) return true
                            val persist = now - lastSave >= 5000
                            if (persist) lastSave = now
                            DownloadStore.update(this, key, persist = persist) { it.copy(doneBytes = have) }
                            val pct = if (total > 0) (have * 100 / total).toInt().coerceIn(0, 100) else 0
                            notify(item.title, pct, total <= 0)
                            if (!networkOk()) return false   // switched to mobile data with "Wi-Fi only"
                        }
                    }
                }
            }
            if (DownloadStore.byKey(key) == null) { runCatching { file.delete() }; return true }
            if (total > 0 && have < total) {   // the connection ended early
                DownloadStore.update(this, key) { it.copy(doneBytes = have) }
                return false
            }
            markDone(key, have)
            return true
        } catch (_: java.io.IOException) {
            DownloadStore.update(this, key) { it.copy(doneBytes = if (file.isFile) file.length() else 0L) }
            return false
        } catch (e: Throwable) {
            runCatching { CrashLogger.report(this, "DownloadService.transfer", e) }
            DownloadStore.update(this, key) { it.copy(state = DownloadStore.FAILED) }
            return true
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun markDone(key: String, bytes: Long) {
        DownloadStore.update(this, key) { it.copy(state = DownloadStore.DONE, doneBytes = bytes, totalBytes = bytes, reason = "") }
    }
}
