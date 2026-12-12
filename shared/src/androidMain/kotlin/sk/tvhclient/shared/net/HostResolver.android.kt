package sk.tvhclient.shared.net

import java.net.Inet4Address
import java.net.InetAddress

actual fun resolveHostBlocking(host: String): String? = try {
    val all = InetAddress.getAllByName(host)
    (all.firstOrNull { it is Inet4Address } ?: all.firstOrNull())?.hostAddress
} catch (_: Throwable) { null }

actual fun resolveAllHostsBlocking(host: String): List<String> = try {
    InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.distinct()
} catch (_: Throwable) { emptyList() }
