package sk.tvhclient.android

import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import sk.tvhclient.shared.model.TvhServer
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * M888 (issue #53): a server entry travels from a phone that already has it to a TV, directly over
 * the local network — no Tvheadend change and no service in between.
 *
 * The TV opens a short-lived TCP listener and shows a QR code holding its local addresses, the port
 * and a random 256-bit key. The phone reads the code with its camera (the key never travels over the
 * network), encrypts the chosen server entry with AES-256-GCM and sends it. Only a device that saw
 * the screen can produce a message the TV accepts; the TV still asks before it saves anything.
 * The listener takes one valid message and closes; it also closes after [VALID_MS] or on Cancel.
 */
object ServerPairing {
    const val VALID_MS = 5 * 60_000L
    private const val SCHEME = "headentpair"
    private const val MAX_MESSAGE = 16 * 1024
    private const val MAX_BAD = 5
    private val AAD = "headentpair-v1".toByteArray()

    class Offer(val hosts: List<String>, val port: Int, val key: ByteArray)

    /** What the QR code holds. */
    fun toText(o: Offer): String =
        "$SCHEME://v1?h=" + o.hosts.joinToString(",") + "&p=" + o.port + "&k=" +
            Base64.encodeToString(o.key, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    /** The offer in a scanned text; null when the code is not ours. */
    fun parse(text: String): Offer? = runCatching {
        val u = Uri.parse(text.trim())
        if (u.scheme != SCHEME || u.host != "v1") return null
        val hosts = (u.getQueryParameter("h") ?: return null).split(',').filter { it.isNotBlank() }.take(4)
        val port = (u.getQueryParameter("p") ?: return null).toInt()
        val key = Base64.decode(u.getQueryParameter("k") ?: return null, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        if (hosts.isEmpty() || port !in 1..65535 || key.size != 32) null else Offer(hosts, port, key)
    }.getOrNull()

    /**
     * M910 (issue #53): the offer in a link that was opened from outside the app (the phone's own camera
     * reads the TV's code and opens it), null when it is not ours. Any web page can open such a link
     * too, so only plain private IPv4 addresses are taken: the login must not be sent to the internet.
     */
    fun parseLink(text: String): Offer? {
        val o = parse(text) ?: return null
        val hosts = o.hosts.filter { isPrivateIpv4(it) }
        return if (hosts.isEmpty()) null else Offer(hosts, o.port, o.key)
    }

    private fun isPrivateIpv4(h: String): Boolean {
        val parts = h.split('.')
        if (parts.size != 4 || parts.any { p -> p.isEmpty() || p.length > 3 || p.any { it !in '0'..'9' } }) return false
        val n = parts.map { it.toInt() }
        if (n.any { it > 255 }) return false
        return n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168)
    }

    /** M910: the code that came as a link and waits for the server to be picked (phone only). */
    val pendingLink = androidx.compose.runtime.mutableStateOf<Offer?>(null)

    /** Takes over a headentpair:// link; false = the intent is something else. */
    fun handleLink(ctx: android.content.Context, intent: android.content.Intent?): Boolean {
        if (intent?.action != android.content.Intent.ACTION_VIEW) return false
        val d = intent.data ?: return false
        if (d.scheme != SCHEME) return false
        // reopened from Recents: the code on the TV is long gone
        if (intent.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return true
        if (isTvUiMode(ctx) || isAutomotive(ctx)) return true   // only a phone or a tablet sends
        val o = parseLink(d.toString())
        pendingLink.value = o
        if (o == null) android.widget.Toast.makeText(ctx, ctx.getString(R.string.pair_bad_code), android.widget.Toast.LENGTH_LONG).show()
        return true
    }

    /** The IPv4 addresses of this device on its local networks (Wi-Fi, Ethernet), not loopback. */
    fun localAddresses(): List<String> = runCatching {
        val out = ArrayList<String>()
        val ifs = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        for (ni in ifs) {
            if (!ni.isUp || ni.isLoopback || ni.isPointToPoint) continue
            for (a in ni.inetAddresses) {
                if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) a.hostAddress?.let { out.add(it) }
            }
        }
        // a private address first: that is the one a phone on the same network reaches
        out.sortedBy { if (it.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.")) 0 else 1 }.take(4)
    }.getOrDefault(emptyList())

    private fun seal(key: ByteArray, plain: ByteArray): ByteArray {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(AAD)
        return nonce + c.doFinal(plain)
    }

    private fun open(key: ByteArray, data: ByteArray): ByteArray? = runCatching {
        if (data.size < 12 + 16) return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, data, 0, 12))
        c.updateAAD(AAD)
        c.doFinal(data, 12, data.size - 12)
    }.getOrNull()

    private fun toJson(s: TvhServer): String = JSONObject().apply {
        put("name", s.name)
        put("host", s.host)
        put("port", s.port)
        put("useHttps", s.useHttps)
        put("username", s.username)
        put("password", s.password)
        put("profile", s.profile)
        put("dvrConfig", s.dvrConfig)
        put("authMode", s.authMode)
        put("connectionMode", s.connectionMode)
        put("htspPort", s.htspPort)
    }.toString()

    /** The received entry; the id is the receiver's business ([id]). */
    private fun fromJson(text: String, id: String): TvhServer? = runCatching {
        val o = JSONObject(text)
        val host = o.optString("host").trim()
        if (host.isEmpty()) return null
        val mode = o.optString("connectionMode", "http").let { if (it == "htsp") "htsp" else "http" }
        TvhServer(
            id = id,
            name = o.optString("name").take(80),
            host = host.take(255),
            port = o.optInt("port", 9981).coerceIn(1, 65535),
            useHttps = o.optBoolean("useHttps", false),
            username = o.optString("username", ""),
            password = o.optString("password", ""),
            profile = o.optString("profile", ""),
            dvrConfig = o.optString("dvrConfig", ""),
            authMode = o.optString("authMode", "auto"),
            connectionMode = mode,
            htspPort = o.optInt("htspPort", 9982).coerceIn(1, 65535)
        )
    }.getOrNull()

    /**
     * The TV side. [start] returns the offer to show (null = no local network); [onServer] is called
     * on the listener's thread with the one entry that arrived, after which the listener is closed.
     */
    class Receiver(private val newId: () -> String, private val onServer: (TvhServer) -> Unit) {
        @Volatile private var socket: ServerSocket? = null

        fun start(): Offer? {
            stop()
            val hosts = localAddresses()
            if (hosts.isEmpty()) return null
            val ss = runCatching { ServerSocket(0) }.getOrNull() ?: return null
            val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
            socket = ss
            Thread({ serve(ss, key) }, "ServerPairing").apply { isDaemon = true }.start()
            return Offer(hosts, ss.localPort, key)
        }

        fun stop() {
            val s = socket
            socket = null
            runCatching { s?.close() }
        }

        private fun serve(ss: ServerSocket, key: ByteArray) {
            val deadline = System.currentTimeMillis() + VALID_MS
            var bad = 0
            try {
                while (socket === ss && bad < MAX_BAD && System.currentTimeMillis() < deadline) {
                    ss.soTimeout = 2000
                    val c = try { ss.accept() } catch (_: java.net.SocketTimeoutException) { continue }
                    val got = runCatching { c.use { receive(it, key) } }.getOrNull()
                    if (got != null) {
                        runCatching { ss.close() }
                        if (socket === ss) { socket = null; onServer(got) }
                        return
                    }
                    bad++
                }
            } catch (_: Exception) {
                // closed by stop()
            } finally {
                runCatching { ss.close() }
                if (socket === ss) socket = null
            }
        }

        private fun receive(c: Socket, key: ByteArray): TvhServer? {
            c.soTimeout = 5000
            val inp = DataInputStream(c.getInputStream())
            val n = inp.readInt()
            if (n <= 0 || n > MAX_MESSAGE) return null
            val buf = ByteArray(n)
            inp.readFully(buf)
            val server = open(key, buf)?.let { fromJson(String(it, Charsets.UTF_8), newId()) }
            runCatching { c.getOutputStream().apply { write(if (server != null) 1 else 0); flush() } }
            return server
        }
    }

    /** How a send ended; [detail] is a short technical line for the failure screen. */
    class SendResult(val ok: Boolean, val rejected: Boolean, val noLocalNetwork: Boolean, val detail: String)

    /**
     * The phone side (call off the main thread).
     *
     * M891: the connection is opened on the phone's Wi-Fi (or Ethernet) network explicitly. A plain
     * socket follows the system's default network, and a phone that has just come back from mobile
     * data can keep the mobile network as its default for a while (or for good, when the system rates
     * the Wi-Fi as worse) - the TV's local address is then unreachable although both devices are on
     * the same Wi-Fi. The default route is still tried last, for networks we cannot tell apart.
     */
    fun send(ctx: android.content.Context, offer: Offer, server: TvhServer): SendResult {
        val msg = seal(offer.key, toJson(server).toByteArray(Charsets.UTF_8))
        val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        @Suppress("DEPRECATION")
        val local = runCatching {
            cm?.allNetworks.orEmpty().filter { n ->
                val c = cm?.getNetworkCapabilities(n)
                c != null && !c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                    (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                        c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        }.getOrDefault(emptyList())
        // null = the default route
        val routes: List<android.net.Network?> = local + listOf<android.net.Network?>(null)
        var detail = ""
        var rejected = false
        for (net in routes) {
            for (h in offer.hosts) {
                try {
                    val s = net?.socketFactory?.createSocket() ?: Socket()
                    s.use {
                        it.connect(InetSocketAddress(h, offer.port), 3000)
                        it.soTimeout = 5000
                        DataOutputStream(it.getOutputStream()).apply { writeInt(msg.size); write(msg); flush() }
                        val r = it.getInputStream().read()
                        if (r == 1) return SendResult(true, false, false, "")
                        // the TV answered but did not take it: an old code, or its listener is closing
                        rejected = true
                        detail = "$h:${offer.port} - " + (if (r == 0) "rejected" else "closed")
                    }
                    if (rejected) return SendResult(false, true, false, detail)
                } catch (e: Exception) {
                    detail = "$h:${offer.port} - " + (e.message ?: e.javaClass.simpleName).take(80) +
                        if (net == null) " (default)" else ""
                }
            }
        }
        return SendResult(false, false, local.isEmpty(), detail)
    }
}
