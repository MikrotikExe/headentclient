package sk.tvhclient.shared.net

import okhttp3.HttpUrl

/**
 * M903 (issue #71): is [u] the Tvheadend server itself? The login goes nowhere else (M712, M901).
 * The same host and port - or the same host over https when the server is saved as http: a reverse
 * proxy that redirects http to https changes the port (80 -> 443) and M901 then held the login
 * back, so every request ended in 401. Never from https down to http, never another host.
 * [own] null = the saved address cannot be parsed -> no restriction (as before).
 */
fun isOwnServer(own: HttpUrl?, u: HttpUrl): Boolean {
    if (own == null) return true
    if (!u.host.equals(own.host, ignoreCase = true)) return false
    return u.port == own.port || (!own.isHttps && u.isHttps)
}
