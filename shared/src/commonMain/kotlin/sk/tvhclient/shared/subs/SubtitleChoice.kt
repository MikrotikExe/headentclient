package sk.tvhclient.shared.subs

/**
 * M772: which subtitles a programme starts with — pure decision logic, shared by HTSP and HTTP.
 *
 * A remembered choice is stored as a short value:
 *  - "off"          the user turned subtitles off,
 *  - "l:<code>"     a subtitle language (ISO 639-1 when known, e.g. "l:sk"),
 *  - "n:<name>"     a track without a language, by its name,
 *  - "cc:<name>"    closed captions inside the video.
 *
 * Order of the decision: the remembered choice (the programme's, then the channel's) -> with
 * "turn subtitles on automatically" the first available language of the priority list -> off.
 */
object SubtitleChoice {
    /**
     * One subtitle track of the stream. [lang] = ISO 639-1 if known, otherwise the raw code or null.
     * MXT2: [teletext] = libVLC's own teletext track (the whole teletext drawn over the picture —
     * page 100 unless the stream names a subtitle page); it is never chosen automatically or by
     * language, only by its name after the user picked it.
     */
    data class Track(val id: Int, val lang: String?, val name: String, val cc: Boolean = false, val teletext: Boolean = false)

    sealed class Decision {
        /** Subtitles off. */
        object Off : Decision()
        /** Turn on the track [id]. */
        data class Pick(val id: Int) : Decision()
        /** The wanted track is not (yet) in the stream — leave the current state alone. */
        object Keep : Decision()
    }

    const val OFF = "off"

    /** The value to remember for a manual pick; null = off. */
    fun valueFor(track: Track?): String = when {
        track == null -> OFF
        track.cc -> "cc:" + track.name
        track.teletext -> "n:" + track.name   // MXT2: a language would bring back the DVB track instead
        !track.lang.isNullOrBlank() -> "l:" + track.lang.lowercase()
        else -> "n:" + track.name
    }

    /**
     * A stored value in the current form; M771 stored "lang:<ISO 639>" / "name:<track>".
     * [iso1] turns a 3-letter code into the 2-letter one (null when unknown). "" / null = nothing.
     */
    fun normalizeValue(raw: String?, iso1: (String) -> String?): String? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return null
        if (v.startsWith("lang:")) {
            val c = v.removePrefix("lang:").trim().lowercase()
            if (c.isEmpty()) return null
            return "l:" + (iso1(c) ?: c)
        }
        if (v.startsWith("name:")) return v.removePrefix("name:").ifBlank { null }?.let { "n:$it" }
        return v
    }

    /**
     * The decision for [tracks]. [remembered] = the remembered value (null = none), [autoOn] and
     * [langs] = the settings (empty slots are skipped), [matches] = does a track carry a language code.
     */
    fun decide(
        remembered: String?,
        autoOn: Boolean,
        langs: List<String>,
        tracks: List<Track>,
        matches: (Track, String) -> Boolean
    ): Decision {
        val r = remembered?.trim().orEmpty()
        when {
            r == OFF -> return Decision.Off
            r.startsWith("l:") -> {
                val code = r.substring(2)
                return tracks.firstOrNull { !it.cc && !it.teletext && matches(it, code) }?.let { Decision.Pick(it.id) } ?: Decision.Keep
            }
            r.startsWith("n:") -> {
                val name = r.substring(2)
                return tracks.firstOrNull { !it.cc && it.name == name }?.let { Decision.Pick(it.id) } ?: Decision.Keep
            }
            r.startsWith("cc:") -> {
                val name = r.substring(3)
                val t = tracks.firstOrNull { it.cc && it.name == name } ?: tracks.firstOrNull { it.cc }
                return t?.let { Decision.Pick(it.id) } ?: Decision.Keep
            }
        }
        if (!autoOn) return Decision.Off
        for (code in langs) {
            if (code.isBlank()) continue
            tracks.firstOrNull { !it.cc && !it.teletext && matches(it, code) }?.let { return Decision.Pick(it.id) }
        }
        return Decision.Off
    }

    // MXT2: libVLC names its teletext track after the ES description ("Teletext", "Teletext subtitles")
    // and translates it with the device language; the codec description is translated the same way.
    private val teletextWords = listOf("teletext", "telx", "videotext", "télétexte", "teletexto", "televideo", "telegazeta", "teletekst", "text-tv", "tekst-tv")

    /** MXT2: does a libVLC track name or codec description denote a teletext track? */
    fun isTeletextName(s: String?): Boolean {
        if (s.isNullOrBlank()) return false
        val l = s.lowercase()
        return teletextWords.any { l.contains(it) }
    }

    private val episodeTail = Regex("""\s*[(\[]\s*\d+\s*(/\s*\d+)?\s*[)\]]\s*$""")
    private val seasonTail = Regex("""\s+[IVX]{1,6}\.?$""")
    private val separatorTail = Regex("""\s*[,:;\-–—]\s*$""")
    private val spaces = Regex("""\s+""")

    /**
     * The key of a programme (series) from its EPG title: the episode number "(12)", "(12/24)" and a
     * season in Roman numerals at the end are left out, so every episode of every season shares it.
     * null = no title.
     */
    fun titleKey(title: String?): String? {
        var t = title?.trim()?.replace(spaces, " ").orEmpty()
        if (t.isEmpty()) return null
        repeat(3) {
            val before = t
            t = t.replace(episodeTail, "").trim()
            // a season number only when something is left in front of it ("Rocky II" -> "Rocky", "X" stays)
            if (seasonTail.containsMatchIn(t)) t = t.replace(seasonTail, "").trim()
            t = t.replace(separatorTail, "").trim()
            if (t == before) return@repeat
        }
        return t.lowercase().ifEmpty { null }
    }
}
