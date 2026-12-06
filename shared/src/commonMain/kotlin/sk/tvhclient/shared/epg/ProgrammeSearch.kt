package sk.tvhclient.shared.epg

/**
 * M828: the web search for a programme (ČSFD / IMDb) — the query and the search addresses.
 *
 * Pure text work: nothing is downloaded, the app only hands the address to the system browser.
 */
object ProgrammeSearch {
    // M828: a trailing parenthesised group of digits, "/" and spaces only — the episode marker
    // "(92)" / "(3/10)" or the year "(2019)". Anything else in parentheses belongs to the title.
    private val trailingNumbers = Regex("""\s*\(\s*\d[\d/\s]*\)\s*$""")

    /**
     * M828: the search query for a programme [title] — the title without a trailing episode
     * marker or year, so the search hits the series / the film itself. Nothing else is cleaned
     * (a roman numeral or a subtitle before the parenthesis stays). A title that is nothing but
     * such a group is returned as it is.
     */
    fun query(title: String): String {
        val original = title.trim()
        var q = original
        while (true) {
            val cut = trailingNumbers.replace(q, "")
            if (cut == q) break
            q = cut
        }
        return q.ifBlank { original }
    }

    /** M828: the ČSFD search for a programme title; empty when there is nothing to search for. */
    fun csfdUrl(title: String): String = url("https://www.csfd.cz/hledat/?q=", title)

    /** M828: the IMDb search for a programme title; empty when there is nothing to search for. */
    fun imdbUrl(title: String): String = url("https://www.imdb.com/find/?q=", title)

    private fun url(prefix: String, title: String): String {
        val q = query(title)
        return if (q.isEmpty()) "" else prefix + encode(q)
    }

    /** M828: percent-encoding of a query value (UTF-8, everything but the unreserved characters). */
    internal fun encode(s: String): String {
        val hex = "0123456789ABCDEF"
        val sb = StringBuilder(s.length * 3)
        for (b in s.encodeToByteArray()) {
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append(c)
            } else {
                sb.append('%').append(hex[v shr 4]).append(hex[v and 0x0F])
            }
        }
        return sb.toString()
    }
}
