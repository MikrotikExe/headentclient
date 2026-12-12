package sk.tvhclient.shared.net

/**
 * M581-fix: resolves a server name to an IP (preferring IPv4). Returns null when it
 * fails or the platform does not provide resolution. Blocking — call off the main thread.
 * It is used to remember the last working address: on a mobile network DNS sometimes
 * fails for longer than a few seconds, but the server on the old IP keeps running.
 */
expect fun resolveHostBlocking(host: String): String?

/**
 * M868 (issue #51): every address the server name resolves to, in the system's order (IPv6 and
 * IPv4). Empty when the resolution fails or the platform does not provide it. Blocking — call off
 * the main thread.
 */
expect fun resolveAllHostsBlocking(host: String): List<String>

/**
 * M868 (issue #51): the addresses to try for a TCP connection to [host], in order.
 *
 * A name with both an AAAA and an A record used to be handed to the socket as it was: the socket
 * took the first address only (IPv6 on a network that has it) and an HTSP port reachable over IPv4
 * alone never connected, while HTTP (OkHttp tries every address) worked. Now each resolved address
 * is tried in turn; the one that worked last time for this name goes first, so the wait for a dead
 * address is paid once, not on every connection.
 */
object ConnectTargets {
    private val lastGood = HashMap<String, String>()

    fun isIpLiteral(h: String): Boolean =
        h.isNotEmpty() && (h.all { it.isDigit() || it == '.' } || h.contains(':'))

    /** Pure ordering: [good] first when it is still among [resolved]; an unresolved name is tried as it is. */
    fun order(host: String, resolved: List<String>, good: String?): List<String> {
        if (isIpLiteral(host)) return listOf(host)
        val all = resolved.filter { it.isNotBlank() }.distinct()
        if (all.isEmpty()) return listOf(host)
        return if (good != null && good in all) listOf(good) + all.filter { it != good } else all
    }

    @sk.tvhclient.shared.JvmSync fun remembered(host: String): String? = lastGood[host]
    @sk.tvhclient.shared.JvmSync fun remember(host: String, address: String) { lastGood[host] = address }
}
