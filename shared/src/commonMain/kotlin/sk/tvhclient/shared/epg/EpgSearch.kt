package sk.tvhclient.shared.epg

/**
 * M887: searching the programme guide. Tvheadend does the search itself (HTSP `epgQuery`, HTTP
 * `api/epg/events/grid` with `title`) and takes the text as a case-insensitive regular expression.
 * The text the user types is turned into one that matches literally and regardless of diacritics:
 * "priroda" finds "Príroda", and so does "príroda".
 */
object EpgSearch {
    const val MIN_CHARS = 3
    const val MAX_CHARS = 40
    const val MAX_RESULTS = 200

    // the base letter and the accented forms it stands for (lower case; the server matches caseless)
    private val variants: Map<Char, String> = mapOf(
        'a' to "áàâäãåāăą", 'c' to "çćčĉċ", 'd' to "ďđ", 'e' to "éèêëēėęě", 'g' to "ğģĝġ",
        'i' to "íìîïīįı", 'k' to "ķ", 'l' to "ĺľłļ", 'n' to "ñńňņ", 'o' to "óòôöõøōő",
        'r' to "ŕřŗ", 's' to "śšşșŝ", 't' to "ťţț", 'u' to "úùûüūůűų", 'y' to "ýÿ", 'z' to "źžż"
    )
    private val baseOf: Map<Char, Char> = HashMap<Char, Char>().also { m ->
        variants.forEach { (base, forms) -> forms.forEach { m[it] = base } }
    }
    private const val META = "\\.^$|?*+()[]{}"

    /** One character without its diacritics, in lower case (always one character for one). */
    fun fold(c: Char): Char {
        val l = c.lowercaseChar()
        return baseOf[l] ?: l
    }

    /** [text] folded character by character — the same length, so positions carry over. */
    fun fold(text: String): String = buildString(text.length) { text.forEach { append(fold(it)) } }

    /** The text as the user typed it, trimmed to what is searched. */
    fun clean(query: String): String = query.trim().replace(Regex("\\s+"), " ").take(MAX_CHARS)

    /** Enough to search with? */
    fun usable(query: String): Boolean = clean(query).length >= MIN_CHARS

    /**
     * The regular expression sent to the server. Alternation instead of a character class, so it
     * also works where the server's regex library compares bytes rather than characters.
     */
    fun pattern(query: String): String = buildString {
        for (c in clean(query)) {
            val b = fold(c)
            val forms = variants[b]
            when {
                forms != null -> { append('(').append(b); forms.forEach { append('|').append(it) }; append(')') }
                b in META -> append('\\').append(b)
                else -> append(b)
            }
        }
    }

    /** Where the search text is found in [title] (start, end exclusive), or null. */
    fun matchRange(title: String, query: String): Pair<Int, Int>? {
        val q = fold(clean(query))
        if (q.isEmpty()) return null
        val i = fold(title).indexOf(q)
        return if (i < 0) null else i to (i + q.length)
    }
}
