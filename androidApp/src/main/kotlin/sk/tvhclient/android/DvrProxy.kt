package sk.tvhclient.android

import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import sk.tvhclient.shared.htsp.HtspDvrFile
import okhttp3.OkHttpClient
import okhttp3.Request
import sk.tvhclient.shared.model.TvhServer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * M701 (issue #19): a local HTTP proxy for recordings on digest-only servers.
 *
 * libVLC cannot authenticate with HTTP Digest through the URL, and digest-only is Tvheadend's
 * default. Until now such recordings went through HttpTsFeeder: the app downloaded the file and
 * fed libVLC through a pipe. A pipe cannot seek, so a seek restarted the download at an estimated
 * byte offset. That works for MPEG-TS (the demuxer resyncs on any 188-byte packet), but a Matroska
 * or MP4 recording started in the middle has no header and no index — playback stopped after a
 * forward seek, while the "pass" (TS) profile worked. Exactly what issue #19 describes.
 *
 * Now libVLC gets http://127.0.0.1:<port>/<token>/dvrfile/<id>: it talks plain HTTP to this proxy
 * with its own Range requests (so every container seeks natively, the same path as on a basic-auth
 * server), and the proxy forwards each request to Tvheadend over OkHttp, which does the digest
 * handshake. Only 127.0.0.1 is bound and every path must start with a random per-server token, so
 * other apps on the device cannot use it to reach the server with the user's credentials.
 */
object DvrProxy {
    private var socket: ServerSocket? = null
    private val targets = ConcurrentHashMap<String, TvhServer>()        // token -> server
    private val tokens = ConcurrentHashMap<String, String>()            // server id -> token
    private val clients = ConcurrentHashMap<String, OkHttpClient>()     // server key -> client
    /** M715: tokens whose recordings are read over HTSP instead of /dvrfile. */
    private val htspTokens = ConcurrentHashMap.newKeySet<String>()
    /** M715: server key -> /dvrfile refused with 403 (true) or allowed (false). */
    private val htspFileNeeded = ConcurrentHashMap<String, Boolean>()
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "HeadentClient:dvrProxy").apply { isDaemon = true }
    }

    /** When Tvheadend last refused a proxied request because of the connection limit (elapsedRealtime). */
    @Volatile var lastConnLimitAt = 0L
        private set

    /**
     * MXC6: /dvrfile over HTTP counts against the account's connection limit while its socket is
     * open. In HTSP mode the app's HTSP connection that has streamed holds the slot until it closes —
     * it is closed first (only when nothing streams on it and the account has a limit). Call off the
     * main thread; blocks for a moment when it closed one.
     */
    private fun freeSlotForHttp(server: TvhServer, why: String) {
        if (server.connectionMode != "htsp") return
        // MXA1: never the connection this proxy itself reads a recording over (HTSP fileRead) — a
        // read in progress, or one that ended moments ago (libVLC's next Range request of a seek
        // opens the file again on the same connection)
        if (proxyUsesHtsp(server.id)) return
        // MXA1: once per start — the probes and the first request of one start follow each other
        val now = SystemClock.elapsedRealtime()
        freedAt[server.id]?.let { if (now - it < FREED_RECENTLY_MS) return }
        freedAt[server.id] = now
        val closed = runCatching { runBlocking { sk.tvhclient.shared.htsp.HtspSessions.releaseForHttp(server.id, why, waitMs = 0L) } }.getOrDefault(false)
        if (closed) runCatching { Thread.sleep(SLOT_SETTLE_MS) }
    }

    /**
     * MXA1: tokens whose next proxied request is the start of a playback or a download ([urlFor] was
     * just called for them). Only that request may free the slot or retry after a connlimit refusal —
     * never the Range requests of a recording that already plays (every seek, the TS position seek,
     * libVLC's reconnect), which until now each closed the HTSP connection, slept 500 ms and could
     * retry once more.
     */
    private val startPending = ConcurrentHashMap.newKeySet<String>()
    /** MXA1: when [freeSlotForHttp] last looked at a server (elapsedRealtime) — once per start. */
    private val freedAt = ConcurrentHashMap<String, Long>()
    /** MXA1: HTSP reads of this proxy in progress per server id ([HtspDvrFile] on the shared connection). */
    private val htspReads = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    /** MXA1: when the last HTSP read of this proxy ended, per server id (elapsedRealtime). */
    private val htspReadEndedAt = ConcurrentHashMap<String, Long>()

    private fun htspReadBegin(serverId: String) {
        htspReads.getOrPut(serverId) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
    }

    private fun htspReadEnd(serverId: String) {
        htspReads[serverId]?.decrementAndGet()
        htspReadEndedAt[serverId] = SystemClock.elapsedRealtime()
    }

    /** MXA1: this proxy reads a recording of the server over HTSP now, or did so moments ago. */
    private fun proxyUsesHtsp(serverId: String): Boolean {
        if ((htspReads[serverId]?.get() ?: 0) > 0) return true
        val ended = htspReadEndedAt[serverId] ?: return false
        return SystemClock.elapsedRealtime() - ended < HTSP_READ_GRACE_MS
    }

    /** MXA1: an HTSP read of the proxy that ended this recently still counts as using the connection. */
    private const val HTSP_READ_GRACE_MS = 30_000L
    /** MXA1: the slot was looked at this recently (a probe of the same start) — not again. */
    private const val FREED_RECENTLY_MS = 10_000L

    /** MXC6: after closing our HTSP connection, before the HTTP request asks for the slot. */
    private const val SLOT_SETTLE_MS = 500L
    /** MXC6: after a connlimit refusal and closing our HTSP connection, before the one retry. */
    private const val REFUSAL_RETRY_DELAY_MS = 1_000L
    /** M933: how long a seek waits for the superseded stream of the same recording to close. */
    private const val SUPERSEDE_WAIT_MS = 1_500L
    /** M933: after the superseded stream has closed, before the new request asks for the slot. */
    private const val SUPERSEDE_SETTLE_MS = 150L
    /** M933: marks a request of DownloadService - a download is never closed for a player's seek. */
    const val DOWNLOAD_HEADER = "X-Headent-Download"

    @Synchronized
    private fun ensureStarted(): Int {
        socket?.takeIf { !it.isClosed }?.let { return it.localPort }
        // MXA3: a listener closed by [closeIfUnused] comes back on the same port when it is free, so a
        // URL handed out before still reaches it; otherwise on a new one
        val addr = InetAddress.getByName("127.0.0.1")
        var reopened: ServerSocket? = null
        if (lastPort > 0) {
            val t = ServerSocket()
            try {
                t.reuseAddress = true
                t.bind(java.net.InetSocketAddress(addr, lastPort), 16)
                reopened = t
            } catch (_: Throwable) {
                runCatching { t.close() }
            }
        }
        val s = reopened ?: ServerSocket(0, 16, addr)
        lastPort = s.localPort
        socket = s
        Thread({ LoopbackHttp.acceptLoop(s, pool) { serveCounted(it) } }, "HeadentClient:dvrProxyAccept").apply { isDaemon = true }.start()
        return s.localPort
    }

    // ---- MXA3: the listener is closed when nothing uses it ----

    /** MXA3: proxied connections being handled now. */
    private val activeConns = java.util.concurrent.atomic.AtomicInteger(0)
    /** MXA3: when the last proxied connection ended (elapsedRealtime). */
    @Volatile private var lastConnEndAt = 0L
    /** MXA3: the port of the last listener (see [ensureStarted]). */
    @Volatile private var lastPort = 0
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val idleCheck = Runnable { closeIfUnused("unused for ${IDLE_CLOSE_MS / 1000} s", idle = true) }
    /** MXA3: no connection for this long (and no player, no download) -> the listener is closed. */
    private const val IDLE_CLOSE_MS = 60_000L

    /** MXA3: [handle] with the count of connections in use and the idle check after the last one. */
    private fun serveCounted(sock: Socket) {
        activeConns.incrementAndGet()
        try {
            handle(sock)
        } finally {
            activeConns.decrementAndGet()
            lastConnEndAt = SystemClock.elapsedRealtime()
            main.removeCallbacks(idleCheck)
            main.postDelayed(idleCheck, IDLE_CLOSE_MS)
        }
    }

    /**
     * MXA3: closes the loopback listener when nothing can use it — no proxied connection is open, no
     * player is open (a player keeps its proxied URL for a seek or a resume, also when it released the
     * stream in the background) and no download is queued or running. [urlFor] opens it again. From
     * the idle check ([idle]: only after [IDLE_CLOSE_MS] without a connection) and from the slot guard
     * when the app goes to the background. Main thread.
     */
    fun closeIfUnused(why: String, idle: Boolean = false) {
        var closed = false
        var recheck = false
        synchronized(this) {
            val s = socket
            if (s == null || s.isClosed) {
                socket = null
            } else if (activeConns.get() > 0 ||
                (idle && SystemClock.elapsedRealtime() - lastConnEndAt < IDLE_CLOSE_MS - 1_000L)) {
                // a connection is open, or a newer one ended meanwhile: its own idle check follows
            } else if (PlayerActivity.isOpen() ||
                runCatching { DownloadStore.items.value.any { it.pending } }.getOrDefault(true)) {
                recheck = idle   // looked at again while the listener is open
            } else {
                runCatching { s.close() }
                socket = null
                closed = true
            }
        }
        if (recheck) {
            main.removeCallbacks(idleCheck)
            main.postDelayed(idleCheck, IDLE_CLOSE_MS)
        }
        if (closed) ConnSlotGuard.info("recording proxy closed ($why), the next recording opens it again")
    }

    /**
     * M802 (issue #36): the file of a finished download of the recording (server id, recording
     * uuid), set by DownloadStore. When there is one, the proxy, [container] and [rangeReader] read
     * it instead of asking the server — the player then needs no connection at all.
     */
    @Volatile var localFileFor: ((String, String) -> java.io.File?)? = null

    private fun localFile(server: TvhServer, urlOrPath: String): java.io.File? {
        val id = urlOrPath.substringAfter("/dvrfile/", "").substringBefore('?').substringBefore('/')
        if (id.isBlank()) return null
        return runCatching { localFileFor?.invoke(server.id, id) }.getOrNull()?.takeIf { it.isFile && it.length() > 0 }
    }

    /** Serves [file] with Range support (what libVLC needs to seek). */
    private fun serveLocal(file: java.io.File, method: String, range: String?, out: BufferedOutputStream) {
        val size = file.length()
        var from = 0L
        var to = size - 1
        var partial = false
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-').trim().toLongOrNull()
            val b = spec.substringAfter('-', "").trim().toLongOrNull()
            if (a != null) { from = a; if (b != null) to = minOf(b, size - 1); partial = true }
            else if (b != null) { from = (size - b).coerceAtLeast(0L); partial = true }
        }
        if (from >= size || from > to) {
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush(); return
        }
        val len = to - from + 1
        val sb = StringBuilder()
        sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: video/mp2t\r\nAccept-Ranges: bytes\r\nContent-Length: ").append(len).append("\r\n")
        if (partial) sb.append("Content-Range: bytes ").append(from).append('-').append(to).append('/').append(size).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (method == "GET") {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(from)
                val buf = ByteArray(64 * 1024)
                var left = len
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
            }
        }
        out.flush()
    }

    /** True for a URL this proxy produced. */
    fun isProxyUrl(url: String?): Boolean {
        val s = socket ?: return false
        return url != null && url.startsWith("http://127.0.0.1:${s.localPort}/")
    }

    /**
     * The proxied URL for a recording URL of [server] (creds in the URL are ignored — the proxy
     * authenticates itself). null = cannot be proxied (the caller keeps the old feeder path).
     * Call off the main thread (binds a socket the first time).
     */
    fun urlFor(server: TvhServer, upstreamUrl: String, viaHtsp: Boolean = false): String? = runCatching {
        val base = server.baseUrl.trimEnd('/')
        val bare = MediaFactory.stripCreds(upstreamUrl)
        if (!bare.startsWith(base + "/")) return null
        if (!bare.substring(base.length).startsWith("/dvrfile/")) return null   // M739: recordings only (the proxy serves nothing else)
        val port = ensureStarted()
        // M715: a separate token for the HTSP mode, so one server can use both paths
        val token = tokens.getOrPut(if (viaHtsp) server.id + "|htsp" else server.id) { UUID.randomUUID().toString().replace("-", "") }
        targets[token] = server   // the latest server object (credentials may have been edited)
        if (viaHtsp) htspTokens.add(token)
        startPending.add(token)   // MXA1: the next request of this token starts a playback / a download
        "http://127.0.0.1:$port/$token" + bare.substring(base.length)
    }.getOrNull()

    /**
     * M715: an HTSP server whose account may not use /dvrfile (403 — no "Web streaming",
     * "Advanced streaming" or "Video recorder" right, webui.c page_dvrfile). The recording is then
     * read over HTSP ([HtspDvrFile]) behind this proxy. One request of one byte, cached per account.
     * An unreachable HTTP port (only 9982 open) also means HTSP, but is not cached. Call off the main thread.
     */
    fun needsHtspFile(server: TvhServer, upstreamUrl: String): Boolean {
        if (server.connectionMode != "htsp") return false
        val key = server.id + "|" + server.baseUrl + "|" + server.username + "|" + server.password.hashCode()   // M915
        htspFileNeeded[key]?.let { return it }
        freeSlotForHttp(server, "the /dvrfile probe")   // MXC6
        val code = try {
            val req = Request.Builder().url(MediaFactory.stripCreds(upstreamUrl)).header("Range", "bytes=0-0").build()
            client(server).newBuilder().callTimeout(5, TimeUnit.SECONDS).build().newCall(req).execute().use { it.code }
        } catch (_: java.io.IOException) {
            // the HTTP port cannot be reached (only 9982 open, as for Kodi) — /dvrfile would not
            // work either, HTSP does; remembered like a refusal
            -1
        } catch (_: Throwable) { return false }
        // 403 = logged in without the right; 401 after the authenticator = an anonymous account
        // without it (webui.c http_noaccess_code)
        val needed = code == 403 || code == 401 || code == -1
        // a network error is used for this start only (it may be a short drop), not remembered
        if (code == 403 || code == 401 || code == 200 || code == 206) htspFileNeeded[key] = needed
        return needed
    }

    /** M715: [container] of a recording read over HTSP. */
    fun containerHtsp(server: TvhServer, upstreamUrl: String): String? = runCatching {
        val id = MediaFactory.stripCreds(upstreamUrl).substringAfter("/dvrfile/", "").substringBefore('?')
        htspReadBegin(server.id)   // MXA1
        try {
            runBlocking {
                val f = HtspDvrFile.open(server, id)
                try {
                    val bin = f.read(0, 189)
                    if (bin == null) null else classify(bin.data, bin.offset, bin.length)
                } finally { f.close() }
            }
        } finally { htspReadEnd(server.id) }
    }.getOrNull()

    private fun classify(b: ByteArray, o: Int, n: Int): String? {
        fun u(i: Int) = b[o + i].toInt() and 0xFF
        return when {
            n >= 4 && u(0) == 0x1A && u(1) == 0x45 && u(2) == 0xDF && u(3) == 0xA3 -> MKV
            n >= 189 && u(0) == 0x47 && u(188) == 0x47 -> TS
            n > 0 -> OTHER
            else -> null
        }
    }

    /** M706: the container of a recording, from its first bytes ([container]). */
    const val MKV = "mkv"
    const val TS = "ts"
    const val OTHER = "other"

    /**
     * M703 / M706: the container of the recording — [MKV] (EBML magic 1A 45 DF A3), [TS] (sync byte
     * 0x47 at 0 and at 188) or [OTHER]. Reads the first 189 bytes with the server's own
     * authentication. null = could not tell (network, rights) — the caller keeps the defaults.
     * Call off the main thread.
     */
    fun container(server: TvhServer, upstreamUrl: String): String? = runCatching {
        localFile(server, upstreamUrl)?.let { f ->   // M802: a downloaded recording
            val b = ByteArray(189)
            val n = java.io.RandomAccessFile(f, "r").use { it.read(b) }
            return@runCatching classify(b, 0, n)   // M833: the shared check
        }
        freeSlotForHttp(server, "the recording's container probe")   // MXC6
        val req = Request.Builder().url(MediaFactory.stripCreds(upstreamUrl)).header("Range", "bytes=0-188").build()
        client(server).newBuilder().callTimeout(5, TimeUnit.SECONDS).build().newCall(req).execute().use { resp ->
            if (resp.code != 200 && resp.code != 206) return@use null
            val b = ByteArray(189)
            val src = resp.body?.byteStream() ?: return@use null
            var n = 0
            while (n < b.size) { val r = src.read(b, n, b.size - n); if (r < 0) break; n += r }
            classify(b, 0, n)   // M833
        }
    }.getOrNull()

    /**
     * M727 (issue #28): a Range reader of the recording for [TsTimeIndex] — the same authentication
     * as [container] (OkHttp with digest/basic), or fileRead over HTSP for an HTSP-only account
     * ([viaHtsp], M715). Returns null on any failure; a refusal because of the account's connection
     * limit also returns null (the index then switches itself off) and is not counted as a refused
     * stream (M932). Call off the main thread.
     */
    internal fun rangeReader(server: TvhServer, upstreamUrl: String, viaHtsp: Boolean): suspend (Long, Int) -> TsTimeIndex.RangeRead? {
        localFile(server, upstreamUrl)?.let { f ->   // M802: a downloaded recording
            return { from, len ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        java.io.RandomAccessFile(f, "r").use { raf ->
                            val buf = ByteArray(len)
                            raf.seek(from)
                            var n = 0
                            while (n < len) { val r = raf.read(buf, n, len - n); if (r < 0) break; n += r }
                            if (n > 0) TsTimeIndex.RangeRead(buf, n, raf.length()) else null
                        }
                    }.getOrNull()
                }
            }
        }
        if (viaHtsp) {
            val id = MediaFactory.stripCreds(upstreamUrl).substringAfter("/dvrfile/", "").substringBefore('?')
            return { from, len ->
                htspReadBegin(server.id)   // MXA1
                try { runCatching {
                    val f = HtspDvrFile.open(server, id)
                    try {
                        val buf = ByteArray(len)
                        var n = 0
                        while (n < len) {
                            val c = f.read(from + n, len - n) ?: break
                            if (c.length <= 0) break
                            System.arraycopy(c.data, c.offset, buf, n, c.length)
                            n += c.length
                        }
                        if (n > 0) TsTimeIndex.RangeRead(buf, n, f.size) else null
                    } finally { f.close() }
                }.getOrNull() } finally { htspReadEnd(server.id) }
            }
        }
        val url = MediaFactory.stripCreds(upstreamUrl)
        val http = client(server).newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
        return { from, len ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                // M933: a limited account has no second connection for these probes - each would be
                // held by the server for seconds and refused
                if (sk.tvhclient.shared.htsp.HtspSessions.knownLimited(server.id)) return@withContext null
                runCatching {
                    val req = Request.Builder().url(url).header("Range", "bytes=$from-${from + len - 1}").build()
                    val sentAt = android.os.SystemClock.elapsedRealtime()
                    http.newCall(req).execute().use { resp ->
                        // M932: on an account limited to one connection this probe is always refused while
                        // the recording plays over the other one. It is an extra read, the stream itself
                        // goes on - so it must not be reported as the limit: the next seek reopened the
                        // stream, the player found the fresh refusal time and closed with "connection limit".
                        if (HttpTsFeeder.isConnLimitResponse(resp.code, android.os.SystemClock.elapsedRealtime() - sentAt)) {
                            return@use null
                        }
                        if (resp.code != 206 && resp.code != 200) return@use null
                        val total = resp.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull()
                            ?: if (resp.code == 200) resp.header("Content-Length")?.toLongOrNull() else null
                        if (total == null || total <= 0) return@use null
                        val src = resp.body?.byteStream() ?: return@use null
                        val buf = ByteArray(len)
                        var n = 0
                        while (n < len) { val r = src.read(buf, n, len - n); if (r < 0) break; n += r }
                        // a 200 answer ignored the Range: only a read from 0 is usable then
                        if (resp.code == 200 && from > 0) return@use null
                        if (n > 0) TsTimeIndex.RangeRead(buf, n, total) else null
                    }
                }.getOrNull()
            }
        }
    }

    private fun client(server: TvhServer): OkHttpClient {
        // M915 (issue #91): with the address - since M901 a client sends the login only to the host it was
        // made for, so after the server's address was changed recordings and downloads got 401
        val key = server.id + "|" + server.baseUrl + "|" + server.username + "|" + server.password.hashCode() + "|" + server.authMode
        return clients.getOrPut(key) {
            // the same authentication as HttpTsFeeder (M253) — M762: TvhOkHttp.
            // No transparent gzip: it would drop Content-Length and break Range.
            val b = TvhOkHttp.authBuilder(server, listOf("Accept-Encoding" to "identity"))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
            b.build()
        }
    }

    /**
     * M715: answers libVLC's request from the recording read over HTSP — a Range request becomes
     * fileRead calls from that offset (206 with Content-Range), without Range the whole file (200).
     */
    private fun serveHtsp(server: TvhServer, rest: String, method: String, range: String?,
                          out: java.io.OutputStream, simple: (Int, String) -> Unit) {
        val id = rest.removePrefix("/").removePrefix("dvrfile/").substringBefore('?')
        val f = try { runBlocking { HtspDvrFile.open(server, id) } } catch (_: Throwable) {
            simple(404, "Not Found"); return
        }
        var opened = f
        var watched = false
        try {
            val size = f.size
            var start = 0L
            var end = size - 1
            val partial = range != null && range.startsWith("bytes=")
            if (!partial && size <= 0L) {
                // a recording that has only just started: an empty but valid answer
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                return
            }
            if (partial) {
                val spec = range!!.removePrefix("bytes=").substringBefore(',').trim()
                val a = spec.substringBefore('-').trim()
                val b = spec.substringAfter('-', "").trim()
                if (a.isEmpty()) {
                    start = (size - (b.toLongOrNull() ?: 0L)).coerceAtLeast(0L)   // "bytes=-N" = the last N
                } else {
                    start = a.toLongOrNull() ?: 0L
                    b.toLongOrNull()?.let { end = minOf(it, size - 1) }
                }
            }
            if (start >= size || end < start) {
                out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                out.flush()
                return
            }
            val len = end - start + 1
            val sb = StringBuilder()
            sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            sb.append("Content-Type: application/octet-stream\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Content-Length: ").append(len).append("\r\n")
            if (partial) sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (method == "GET") {
                var pos = start
                var file = f
                var reopened = false
                while (pos <= end) {
                    val chunk = minOf(256L * 1024, end - pos + 1).toInt()
                    val bin = try {
                        runBlocking { file.read(pos, chunk) }
                    } catch (e: Throwable) {
                        // the connection was replaced (network change) or the file handle is gone:
                        // fileRead takes an offset, so one fresh open continues from here
                        if (reopened) throw e
                        reopened = true
                        runCatching { runBlocking { file.close() } }
                        file = runBlocking { HtspDvrFile.open(server, id) }
                        opened = file
                        runBlocking { file.read(pos, chunk) }
                    } ?: break
                    if (bin.length <= 0) break
                    out.write(bin.data, bin.offset, bin.length)   // blocks while libVLC is not reading
                    pos += bin.length
                }
                // read to the very end of the recording = watched (like /dvrfile after the last part)
                watched = pos >= size && size > 0 && end == size - 1
            }
            out.flush()
        } finally {
            val w = watched
            runCatching { runBlocking { opened.close(watched = w) } }
        }
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 30_000
        sock.tcpNoDelay = true
        val input = BufferedInputStream(sock.getInputStream())
        val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
        fun simple(code: Int, msg: String) = LoopbackHttp.simple(out, code, msg)   // M838
        val reqLine = LoopbackHttp.readLine(input) ?: return
        val parts = reqLine.split(' ')
        if (parts.size < 2) { simple(400, "Bad Request"); return }
        val method = parts[0].uppercase()
        val target = parts[1]
        var range: String? = null
        var download = false   // M933: a request of DownloadService, not of a player
        while (true) {
            val h = LoopbackHttp.readLine(input) ?: break
            if (h.isEmpty()) break
            val i = h.indexOf(':')
            if (i > 0 && h.substring(0, i).trim().equals("Range", ignoreCase = true)) range = h.substring(i + 1).trim()
            if (i > 0 && h.substring(0, i).trim().equals(DOWNLOAD_HEADER, ignoreCase = true)) download = true
        }
        if (method != "GET" && method != "HEAD") { simple(405, "Method Not Allowed"); return }
        val path = target.removePrefix("/")
        val token = path.substringBefore('/')
        val server = targets[token] ?: run { simple(404, "Not Found"); return }
        val rest = "/" + path.substringAfter('/', "")
        // MXA1: the first request after urlFor = the start of a playback or a download (see [startPending])
        val atStart = startPending.remove(token)
        // M739 (audit R10): only recordings — the proxy adds the account's login, so it must not
        // forward anything else (e.g. GET-callable /api calls) for whoever learned the token
        if (!rest.startsWith("/dvrfile/") || rest.contains("..")) { simple(403, "Forbidden"); return }
        localFile(server, rest)?.let { serveLocal(it, method, range, out); return }   // M802: a downloaded recording
        if (token in htspTokens) {   // M715
            htspReadBegin(server.id)   // MXA1: this connection must not be closed for an HTTP stream meanwhile
            try { serveHtsp(server, rest, method, range, out, ::simple) } finally { htspReadEnd(server.id) }
            return
        }
        val url = server.baseUrl.trimEnd('/') + rest

        val req = Request.Builder().url(url).apply {
            if (method == "HEAD") head() else get()
            if (range != null) header("Range", range!!)
        }.build()
        // MXA1: only the first request after urlFor (the start of a playback or a download) may free
        // the slot, and only when the container probe has not just done it. A seek's Range request of
        // a recording that already plays goes straight to the server, as before M855.
        if (atStart) freeSlotForHttp(server, "a recording over HTTP (/dvrfile)")   // MXC6
        // M933: libVLC seeks in a recording by asking for the new position on a second connection and
        // lets go of the old one only after the answer has come. On an account limited to one
        // connection the server holds that request until the old stream ends - which waits for the
        // answer: after 5 s the server refuses and libVLC reports "cannot seek". The old stream of the
        // same recording is therefore closed here first. On an account known to be limited before the
        // request is sent; otherwise after the first such refusal, which is remembered for the server.
        val playKey = if (method == "GET" && !download) server.id + rest.substringBefore('?') else null
        if (playKey != null && !atStart && sk.tvhclient.shared.htsp.HtspSessions.knownLimited(server.id)) supersede(playKey, null)
        var sent = SystemClock.elapsedRealtime()
        var tracked = startCall(playKey, client(server).newCall(req))
        try {
        var first = tracked.call.execute()
        // MXC6: refused with the connection limit while our HTSP connection to the server is alive ->
        // that connection is closed and the request is sent once more. MXA1: at the start only, and
        // never the connection this proxy reads a recording over.
        if (atStart && server.connectionMode == "htsp" && !proxyUsesHtsp(server.id) &&
            HttpTsFeeder.isConnLimitResponse(first.code, SystemClock.elapsedRealtime() - sent) &&
            runCatching { runBlocking { sk.tvhclient.shared.htsp.HtspSessions.releaseAfterRefusal(server.id, "a recording over HTTP (/dvrfile)") } }.getOrDefault(false)
        ) {
            runCatching { first.close() }
            runCatching { Thread.sleep(REFUSAL_RETRY_DELAY_MS) }
            sent = SystemClock.elapsedRealtime()
            endCall(playKey, tracked)
            tracked = startCall(playKey, client(server).newCall(req))
            first = tracked.call.execute()
        }
        // M933 (was M932): a seek's request refused with the connection limit - the account is limited
        // and it was not known. Remembered, the old stream of this recording is closed and the request
        // is sent once more.
        if (playKey != null && !atStart &&
            HttpTsFeeder.isConnLimitResponse(first.code, SystemClock.elapsedRealtime() - sent)
        ) {
            runCatching { first.close() }
            sk.tvhclient.shared.htsp.HtspSessions.markLimited(server.id)
            supersede(playKey, tracked)
            sent = SystemClock.elapsedRealtime()
            endCall(playKey, tracked)
            tracked = startCall(playKey, client(server).newCall(req))
            first = tracked.call.execute()
        }
        first.use { resp ->
            // M694: a late 405 = the account's connection limit; the player reports it
            if (HttpTsFeeder.isConnLimitResponse(resp.code, SystemClock.elapsedRealtime() - sent)) {
                lastConnLimitAt = SystemClock.elapsedRealtime()
            }
            val sb = StringBuilder()
            sb.append("HTTP/1.1 ").append(resp.code).append(' ').append(resp.message.ifBlank { "OK" }).append("\r\n")
            for (name in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges",
                                "Last-Modified", "ETag", "Content-Disposition")) {
                resp.header(name)?.let { sb.append(name).append(": ").append(it).append("\r\n") }
            }
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (method == "GET") {
                val src = resp.body?.byteStream()
                if (src != null) {
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)   // blocks while libVLC is not reading (back pressure)
                    }
                }
            }
            out.flush()
        }
        } finally { endCall(playKey, tracked) }
    }

    // ---- M933: the upstream streams of the players, one recording at a time ----

    private class PlayCall(val call: okhttp3.Call) { val done = java.util.concurrent.CountDownLatch(1) }
    private val playCalls = ConcurrentHashMap<String, MutableSet<PlayCall>>()

    private fun startCall(key: String?, call: okhttp3.Call): PlayCall {
        val t = PlayCall(call)
        if (key != null) playCalls.getOrPut(key) { ConcurrentHashMap.newKeySet<PlayCall>() }.add(t)
        return t
    }

    private fun endCall(key: String?, t: PlayCall) {
        if (key != null) playCalls[key]?.remove(t)
        t.done.countDown()
    }

    /** Cancels the other streams of the recording [key] and waits a moment for their connections to close. */
    private fun supersede(key: String, keep: PlayCall?) {
        val others = playCalls[key]?.filter { it !== keep } ?: return
        if (others.isEmpty()) return
        for (o in others) runCatching { o.call.cancel() }
        val until = SystemClock.elapsedRealtime() + SUPERSEDE_WAIT_MS
        for (o in others) {
            val left = until - SystemClock.elapsedRealtime()
            if (left <= 0) break
            runCatching { o.done.await(left, TimeUnit.MILLISECONDS) }
        }
        runCatching { Thread.sleep(SUPERSEDE_SETTLE_MS) }   // the server notices the closed socket a moment later
    }
}
