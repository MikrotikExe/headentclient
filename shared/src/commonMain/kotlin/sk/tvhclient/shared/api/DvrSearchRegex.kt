package sk.tvhclient.shared.api

/**
 * M800: a search the Tvheadend server can run itself. The grid API filters a text field with a
 * POSIX extended regular expression, case-insensitive for ASCII only (idnode.c: regcomp with
 * REG_ICASE | REG_EXTENDED). To find "správy" when "spravy" is typed, as the search in the app
 * does, every letter becomes an alternation of its accented forms in both cases.
 */
object DvrSearchRegex {
    private val groups = listOf(
        "aáäàâãåą", "cčćç", "dď", "eéěèêëę", "iíìîï", "lĺľł", "nňńñ", "oóôöòõőø",
        "rŕř", "sšś", "tťţ", "uúůüùûű", "yýÿ", "zžźż"
    )
    private val byChar: Map<Char, String> = HashMap<Char, String>().also { m ->
        for (g in groups) for (c in g) { m[c] = g; m[c.uppercaseChar()] = g }
    }
    private const val META = ".[]{}()*+?^$|\\"

    private fun literal(c: Char): String = if (c in META) "\\" + c else c.toString()

    /** [query] anywhere in the field, accents and case ignored. Blank -> null. */
    fun contains(query: String): String? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val sb = StringBuilder()
        for (c in q) {
            val g = byChar[c]
            when {
                g != null -> sb.append('(').append((g + g.uppercase()).toList().distinct().joinToString("|")).append(')')
                c.isLetter() && c.code > 127 -> {
                    val lo = c.lowercaseChar(); val up = c.uppercaseChar()
                    if (lo != up) sb.append('(').append(lo).append('|').append(up).append(')') else sb.append(c)
                }
                else -> sb.append(literal(c))
            }
        }
        return sb.toString()
    }

    /** Exactly [text] (a channel name). */
    fun exact(text: String): String = "^" + text.map { literal(it) }.joinToString("") + "$"
}
