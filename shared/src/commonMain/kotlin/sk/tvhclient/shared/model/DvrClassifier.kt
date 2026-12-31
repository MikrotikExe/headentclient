package sk.tvhclient.shared.model

/**
 * Classifier that sorts DVR recordings into top-level categories. A port of the
 * core of the Enigma2 plugin (classifier.py _determine_top_cat + _is_series_entry +
 * _guess_top_category_from_keywords + _channel_top_hint).
 *
 * Order of the signals (same as the plugin):
 *  1) documentary channels override ct=0/1/2/9
 *  2) explicit DVB ct=2-10 -> category
 *  3) channel hint (children's/sport/music/news channel)
 *  4) series detection -> Series
 *  5) ct=1 -> Film
 *  6) ct=5 -> Children
 *  7) keyword fallback for ct=0/11
 *  8) film heuristic: a year in the title "(YYYY)" -> Film
 *
 * Left out (advanced, next phase): the 1945-title corpus, sub-genres
 * (Action/Crime/Sci-fi...), IMDb lookup.
 */
object DvrClassifier {
    const val FILM = "film"
    const val SERIAL = "serial"
    const val SPORT = "sport"
    const val NEWS = "news"
    const val SHOW = "show"
    const val CHILDREN = "children"
    const val MUSIC = "music"
    const val ARTS = "arts"
    const val DOCUMENTARY = "documentary"
    const val HOBBY = "hobby"
    const val OTHER = "other"

    val order = listOf(
        FILM, SERIAL, SPORT, NEWS, SHOW, CHILDREN,
        MUSIC, ARTS, DOCUMENTARY, HOBBY, OTHER
    )

    private fun ctToCat(ct: Int): String? = when (ct) {
        2 -> NEWS
        3 -> SHOW
        4 -> SPORT
        5 -> CHILDREN
        6 -> MUSIC
        7 -> ARTS
        8 -> SHOW
        9 -> DOCUMENTARY
        10 -> HOBBY
        else -> null
    }

    private val channelTopHints: List<Pair<String, String>> = listOf(
        "ct :d" to CHILDREN, "ct d-art" to CHILDREN, "ct d/art" to CHILDREN,
        "decko" to CHILDREN, "jojko" to CHILDREN, "minimax" to CHILDREN,
        "cartoon" to CHILDREN, "disney" to CHILDREN, "nick" to CHILDREN,
        "boomerang" to CHILDREN, "baby tv" to CHILDREN, "duck tv" to CHILDREN,
        "sport" to SPORT, "eurosport" to SPORT,
        "cnn" to NEWS, "bbc news" to NEWS, "bbc world" to NEWS, "ta3" to NEWS,
        "ct24" to NEWS, "ct 24" to NEWS, "euronews" to NEWS,
        "ocko" to MUSIC, "now 80" to MUSIC, "mtv" to MUSIC, "vh1" to MUSIC,
        "discovery" to DOCUMENTARY, "viasat history" to DOCUMENTARY,
        "viasat explore" to DOCUMENTARY, "viasat nature" to DOCUMENTARY,
        "viasat true crime" to DOCUMENTARY, "national geographic" to DOCUMENTARY,
        "nat geo" to DOCUMENTARY, "spektrum" to DOCUMENTARY,
        "animal planet" to DOCUMENTARY, "history channel" to DOCUMENTARY,
        "history hd" to DOCUMENTARY, "bbc earth" to DOCUMENTARY,
        "bbc knowledge" to DOCUMENTARY, "love nature" to DOCUMENTARY,
        "docubox" to DOCUMENTARY
    )

    // Movie channels -> if it is not a series, it is a film. (the plugin solves this with the corpus;
    // this is a cheap substitute signal until the corpus is ported)
    private val movieChannelHints: List<String> = listOf(
        "hbo", "cinemax", "cinema", "amc", "filmbox", "film europe", "film+",
        "film +", "filmplus", "kviff", "canal+ film", "canal+ action", "warner tv",
        "axn", "paramount", "viasat film", "epic drama", "kino", "nova cinema",
        "prima max", "joj cinema", "markiza klasik"
    )

    private val fallback: List<Pair<Regex, String>> = listOf(
        Regex("""\b(futbal|hokej|tenis|golf|formula|f1|oktagon|liga|majstrov|rally|cyklist|atletik|box|wrestlin|biatlon|lyzovan|sjazd|mma|ufc|pml|soccer|fussball|olympia|olympic)""") to SPORT,
        Regex("""\b(spravodajstvo|spravy|spravi|udalosti|aktualn|reporter|noviny tv|tv noviny|pocasi|uvodnik|nachrichten|tagesschau|tagesthemen|breaking news)""") to NEWS,
        Regex("""\b(rozpravk|pohadk|pre deti|pro deti|pre najmens|kreslen|animovan|loutkov|fidlibum|miniatel|trpaslic|labkova patrol|for kids|kinderprogramm|zeichentrick)""") to CHILDREN,
        Regex("""\b(koncert|hudba|hudobn|hudebni|spevok|zpevak|spevak|piesn|pisni|klasick|jazzfest|jazz fest)""") to MUSIC,
        Regex("""\b(magazin|talk show|talkshow|show|soutez|sutaz|reality|farmer|farma|zabavn|estrada|kucharsk|masterchef|top gear|recept|policie v akci|particka|zamena manzeliek|vymena manzeliek|ano sefe|prostreno|inkognito|nebezpecne vztahy|moja mama vari|s pravdou von|zachranari|na chalupe)""") to SHOW,
        Regex("""\b(byvani|byvanie|zahrad|zahradka|navrhar|dizajn|design interier|remeselni|stolarsk|truhlarsk|rybarsk)""") to HOBBY,
        Regex("""\b(dokument|documentary|prirod|history|vesmir|national geographic|discovery|doku |dokumentation|wildlife|terra x)""") to DOCUMENTARY
    )

    private val seriesKeywords = listOf(
        "serial", "serie", " diel ", " dil ", "epizoda", "season ", "episode "
    )

    private val subtitleSeries = Regex("""^\s*\d+/\d+\b""")

    private val episodeSuffix = Regex("""\((\d{1,4})\)\s*(?:\([A-Za-z]{1,3}\))?\s*$""")

    private val techMarker = Regex(
        """\s*\(\s*(?:DD5\.1|DTS-HD|DTS-MA|UHD|DTS|5\.1|7\.1|ST|HD|AD|SS|3D|DD|TT|P)(?:\s*[,/]\s*(?:DD5\.1|DTS-HD|DTS-MA|UHD|DTS|5\.1|7\.1|ST|HD|AD|SS|3D|DD|TT|P))*\s*\)\s*""",
        RegexOption.IGNORE_CASE
    )

    private val yearSuffix = Regex("""\((19|20)\d{2}\)""")

    private fun stripAccentsLower(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s.lowercase()) {
            sb.append(
                when (c) {
                    'á', 'ä', 'à', 'â', 'ã', 'å' -> 'a'
                    'č', 'ç', 'ć' -> 'c'
                    'ď' -> 'd'
                    'é', 'ě', 'è', 'ê', 'ë' -> 'e'
                    'í', 'ì', 'î', 'ï' -> 'i'
                    'ĺ', 'ľ', 'ł' -> 'l'
                    'ň', 'ñ' -> 'n'
                    'ó', 'ô', 'ö', 'ò', 'õ', 'ø' -> 'o'
                    'ŕ', 'ř' -> 'r'
                    'š', 'ś', 'ş', 'ș' -> 's'
                    'ť', 'ţ', 'ț' -> 't'
                    'ú', 'ů', 'ü', 'ù', 'û', 'ű' -> 'u'
                    'ý', 'ÿ' -> 'y'
                    'ž', 'ź', 'ż' -> 'z'
                    'ğ' -> 'g'
                    'ı' -> 'i'
                    'ő' -> 'o'
                    'ă', 'ą' -> 'a'
                    'ę' -> 'e'
                    // Greek tonos/dialytika (EPG of Greek stations)
                    'ά' -> 'α'
                    'έ' -> 'ε'
                    'ή' -> 'η'
                    'ί', 'ΐ', 'ϊ' -> 'ι'
                    'ό' -> 'ο'
                    'ύ', 'ΰ', 'ϋ' -> 'υ'
                    'ώ' -> 'ω'
                    // Russian ё -> е
                    'ё' -> 'е'
                    else -> c
                }
            )
        }
        return sb.toString()
    }

    private fun hasEpisodeSuffix(title: String): Boolean {
        val clean = techMarker.replace(title, " ").trim()
        val m = episodeSuffix.find(clean) ?: return false
        val n = m.groupValues[1].toIntOrNull() ?: return false
        if (n in 1900..2099) return false
        return n in 1..9999
    }

    private fun isSeriesEntry(entry: DvrEntry): Boolean {
        val subtitle = entry.dispSubtitle.trim()
        if (subtitle.isNotEmpty() && subtitleSeries.containsMatchIn(subtitle)) return true
        if (hasEpisodeSuffix(entry.dispTitle.trim())) return true
        val desc = (entry.dispDescription + " " + subtitle).lowercase()
        for (kw in seriesKeywords) if (desc.contains(kw)) return true
        return false
    }

    private fun channelTopHint(entry: DvrEntry): String? {
        val ch = entry.channelName.lowercase()
        if (ch.isBlank()) return null
        for ((sub, cat) in channelTopHints) if (ch.contains(sub)) return cat
        return null
    }

    fun classify(entry: DvrEntry): String {
        val ct = entry.dvbGenreTop
        val channelTop = channelTopHint(entry)

        if (channelTop == DOCUMENTARY && (ct == 0 || ct == 1 || ct == 2 || ct == 9)) return DOCUMENTARY

        if (ct == 2 || ct == 3 || ct == 4 || ct == 6 || ct == 7 || ct == 8 || ct == 9 || ct == 10) {
            ctToCat(ct)?.let { return it }
        }

        if (channelTop == CHILDREN || channelTop == SPORT ||
            channelTop == MUSIC || channelTop == NEWS) {
            return channelTop
        }

        if (isSeriesEntry(entry)) return SERIAL

        if (ct == 1) return FILM

        if (ct == 5) return CHILDREN

        val text = stripAccentsLower(
            listOf(entry.dispTitle, entry.dispSubtitle, entry.dispDescription, entry.channelName)
                .filter { it.isNotBlank() }
                .joinToString(" ")
        )
        if (text.isNotBlank()) {
            for ((pattern, cat) in fallback) {
                if (pattern.containsMatchIn(text)) return cat
            }
            // M330: international tokens (31 languages) only after the native regexes
            intlMatch(text, intlTopCat)?.let { return it }
        }

        if (yearSuffix.containsMatchIn(entry.dispTitle)) return FILM

        // Movie channel + not a series -> Film (a substitute for the corpus)
        val ch = entry.channelName.lowercase()
        if (ch.isNotBlank() && movieChannelHints.any { ch.contains(it) }) return FILM

        return OTHER
    }

    // ----------------------------------------------------------------------
    // Sub-genres (Level 2). Taken from the classifier.py keyword map for each
    // category. Used for: Film/Series (movie), Sport, News, Show,
    // Children, Music, Arts, Documentaries, Hobby.
    // ----------------------------------------------------------------------

    // -- Film/Series sub-genres --
    // M684: the identifiers are English; the string VALUES stay as they were — they are
    // persisted in the preferences (saved filters/order), so renaming them would reset
    // the user's settings.
    const val MV_ACTION = "mv_akcny"
    const val MV_COMEDY = "mv_komedia"
    const val MV_CRIME = "mv_krimi"
    const val MV_DRAMA = "mv_drama"
    const val MV_SCIFI = "mv_scifi"
    const val MV_ROMANCE = "mv_romantika"
    const val MV_HORROR = "mv_horor"
    const val MV_ADVENTURE = "mv_dobrodruzny"
    const val MV_ANIMATED = "mv_animovany"
    const val MV_HISTORICAL = "mv_historicky"
    const val MV_WESTERN = "mv_western"
    const val MV_OTHER = "mv_ine"
    val movieSubOrder = listOf(
        MV_ACTION, MV_COMEDY, MV_CRIME, MV_DRAMA, MV_SCIFI, MV_ROMANCE,
        MV_HORROR, MV_ADVENTURE, MV_ANIMATED, MV_HISTORICAL, MV_WESTERN, MV_OTHER
    )
    private val movieKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(detektiv|kriminal|krimi|thriller|vraz|policajn|vysetrov|crime|detective|murder|inspector|kommissar|tatort|mord)""") to MV_CRIME,
        Regex("""\b(sci-?fi|sci\.\s?fi|fantasy|vedeckofant|vesmirn|mimozem|robot|kybern|science fiction|alien)""") to MV_SCIFI,
        Regex("""\b(komedi|veselohra|humor|grotesk|sitcom|comedy|komodie|romcom)""") to MV_COMEDY,
        Regex("""\b(romantick|milostn|romant|zamilovan|romance|liebesfilm|liebeskomodie)""") to MV_ROMANCE,
        Regex("""\b(akcn|action|honic|prestrelk|katastrof|komiks|superhrdin)""") to MV_ACTION,
        Regex("""\b(western|kovbo)""") to MV_WESTERN,
        Regex("""\b(historick|valecn|vojensk|vojnov|histori|stredovek|world war|weltkrieg|krieg |medieval)""") to MV_HISTORICAL,
        Regex("""\b(dobrodruz|adventur|exped|cestopis|abenteuer)""") to MV_ADVENTURE,
        Regex("""\b(animovan|kreslen|animak|loutkov|cartoon|anime|animated|animation|zeichentrick|trickfilm)""") to MV_ANIMATED,
        Regex("""\b(drama|dramati)""") to MV_DRAMA
    )
    private val horrorTitle = Regex("""\b(horor|horror|hruza|strasidel|zombie|upir|krvav|haunted|exorcis|nightmare|geister|damon )""")

    // ---- Title corpus (~1945) + DVB full-byte map (port of classifier.py) ----
    // Corpus: canonical title -> MV_ constant. The platform fills it from its source
    // (the Android asset title_genre_corpus.json) via setCorpus().
    private var corpus: Map<String, String> = emptyMap()
    fun setCorpus(m: Map<String, String>) { corpus = m }
    fun hasCorpus(): Boolean = corpus.isNotEmpty()

    // Full DVB genre byte -> sub-category (ETSI EN 300 468, table 28) — M329.
    // Language INDEPENDENT: valid for German, British, Polish... broadcasts.
    // Available if the server provides the full byte (HTSP with the minor nibble); HTTP gives only the major one.
    private val dvbGenreToSubcat: Map<Int, String> = mapOf(
        // 0x1 Movie/Drama
        0x11 to MV_CRIME, 0x12 to MV_ADVENTURE, 0x13 to MV_SCIFI, 0x14 to MV_COMEDY,
        0x15 to MV_DRAMA, 0x16 to MV_ROMANCE, 0x17 to MV_HISTORICAL, 0x18 to MV_DRAMA,
        // 0x2 News/Current affairs
        0x21 to NW_POCASIE, 0x22 to NW_MAGAZINY, 0x23 to NW_MAGAZINY, 0x24 to NW_POLITIKA,
        // 0x3 Show/Game show
        0x31 to SH_SUTAZ, 0x32 to SH_ZABAVA, 0x33 to SH_TALK,
        // 0x4 Sports
        0x42 to SP_NEWS, 0x43 to SP_FUTBAL, 0x44 to SP_TENIS, 0x46 to SP_ATLETIKA,
        0x47 to SP_MOTORSPORT, 0x48 to SP_VODNE, 0x49 to SP_ZIMNE, 0x4B to SP_BOJOVE,
        // 0x5 Children's/Youth
        0x51 to CH_ROZPRAVKY, 0x54 to CH_VZDELAVAC, 0x55 to CH_ANIMATED,
        // 0x6 Music/Ballet/Dance
        0x61 to MU_HITY, 0x62 to MU_KLASIKA, 0x63 to MU_FOLK, 0x64 to MU_KONCERT,
        0x65 to MU_KLASIKA, 0x66 to MU_KLASIKA,
        // 0x7 Arts/Culture
        0x71 to AR_DIVADLO, 0x72 to AR_VYTVARNE, 0x75 to AR_LITERATURA,
        0x76 to AR_MOVIE, 0x77 to AR_MOVIE,
        // 0x9 Education/Science/Factual (documentaries)
        0x91 to DC_PRIRODA, 0x92 to DC_VEDA, 0x93 to DC_VEDA, 0x94 to DC_CESTOPIS
    )

    private val yearSuffixEnd = Regex("""\s*\(\s*(?:19|20)\d{2}\s*\)\s*$""")
    // Series suffix at the end: a Roman numeral (i, ii, viii, xxv...) or a number
    private val seasonSuffix = Regex("""\s+(?:[ivxlcdm]{1,6}|\d{1,3})$""")

    /** Sub-genre consensus for a whole series: every episode of a series gets the
     *  same sub-genre (the most frequent non-OTHER one), so that a series does not
     *  show up in several folders at once. Empty map for non-series categories. */
    fun consensusSubgenres(catEntries: List<DvrEntry>, topCat: String): Map<String, String> {
        if (!isSeriesLike(topCat)) return emptyMap()
        val out = HashMap<String, String>()
        catEntries.groupBy { seriesCanonicalTitle(it.title) }.forEach { (key, eps) ->
            val votes = eps.map { subgenre(it, topCat) }
            val nonOther = votes.filter { !it.endsWith("_ine") }
            val pool = if (nonOther.isNotEmpty()) nonOther else votes
            val counts = pool.groupingBy { it }.eachCount()
            val order = subOrderFor(topCat)
            // the most frequent one; on a tie the earlier one in the order (lower index)
            out[key] = counts.entries.maxWith(
                compareBy({ it.value }, { -(order.indexOf(it.key).let { i -> if (i < 0) 999 else i }) })
            ).key
        }
        return out
    }

    /** Sub-genre for a record, taking the series consensus into account. */
    fun subgenreOf(entry: DvrEntry, topCat: String, consensus: Map<String, String>): String =
        consensus[seriesCanonicalTitle(entry.title)] ?: subgenre(entry, topCat)

    /** Canonicalization of a title for the corpus lookup (must match how the corpus JSON is built). */
    private fun canonicalTitleForCorpus(title: String): String {
        if (title.isBlank()) return ""
        val noEp = seriesCanonicalTitle(title)        // strip technical markers + the episode suffix
        val noYear = yearSuffixEnd.replace(noEp, "").trim()
        return stripAccentsLower(noYear)
    }

    /** Public: the base title without the series suffix (for the IMDb query — more matches). */
    fun canonicalForImdb(title: String): String {
        val k = canonicalTitleForCorpus(title)
        return seasonSuffix.replace(k, "").trim()
    }

    // -- Sport sub-genres --
    const val SP_FUTBAL = "sp_futbal"
    const val SP_HOKEJ = "sp_hokej"
    const val SP_BASKETBAL = "sp_basketbal"
    const val SP_TENIS = "sp_tenis"
    const val SP_VOLEJBAL = "sp_volejbal"
    const val SP_HADZANA = "sp_hadzana"
    const val SP_BOJOVE = "sp_bojove"
    const val SP_ATLETIKA = "sp_atletika"
    const val SP_CYKLISTIKA = "sp_cyklistika"
    const val SP_MOTORSPORT = "sp_motorsport"
    const val SP_ZIMNE = "sp_zimne"
    const val SP_VODNE = "sp_vodne"
    const val SP_NEWS = "sp_news"
    const val SP_OTHER = "sp_ine"
    val sportSubOrder = listOf(
        SP_FUTBAL, SP_HOKEJ, SP_BASKETBAL, SP_TENIS, SP_VOLEJBAL, SP_HADZANA,
        SP_BOJOVE, SP_ATLETIKA, SP_CYKLISTIKA, SP_MOTORSPORT, SP_ZIMNE,
        SP_VODNE, SP_NEWS, SP_OTHER
    )
    private val sportKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(sportove noviny|sportovni noviny|sport news|spravy zo sportu|sportovni studio|sportschau|sportstudio|sport aktuell)""") to SP_NEWS,
        Regex("""\b(hokej|hockey|nhl|iihf|khl)""") to SP_HOKEJ,
        Regex("""\b(ufc|mma|oktagon|pml|kickbox|judo|karate|wrestl|zapas|sumo|kampfsport|martial arts)""") to SP_BOJOVE,
        Regex("""\bbox(er|ing|u|y)?\b""") to SP_BOJOVE,
        Regex("""\b(futbal|football|uefa|nike liga|fortuna liga|premier league|bundesliga|la liga|champions league|europa league|ligue 1|serie a|soccer|fussball|dfb.pokal)""") to SP_FUTBAL,
        Regex("""\b(basketbal|nba|wnba|sbl)""") to SP_BASKETBAL,
        Regex("""\b(volejbal|volleyball)""") to SP_VOLEJBAL,
        Regex("""\b(hadzana|handball)""") to SP_HADZANA,
        Regex("""\b(tenis|tennis|atp|wta|grand slam|wimbledon|roland garros)""") to SP_TENIS,
        Regex("""\b(atletik|athletics|maraton|marathon|leichtathletik)""") to SP_ATLETIKA,
        Regex("""\b(cyklist|cycling|tour de france|giro d|vuelta|radsport)""") to SP_CYKLISTIKA,
        Regex("""\b(formula|f1|motogp|moto gp|rally|nascar|motorsport|formel|grand prix|dtm)""") to SP_MOTORSPORT,
        Regex("""\b(lyzov|sjazd|biatlon|snowboard|curling|zjazd|biathlon|ski alpin|skiing|slalom|langlauf)""") to SP_ZIMNE,
        Regex("""\b(plavan|vodne|kanoist|veslov|water polo|swimming|schwimmen|rowing)""") to SP_VODNE
    )

    // -- News sub-genres --
    const val NW_HLAVNE = "nw_hlavne"
    const val NW_POLITIKA = "nw_politika"
    const val NW_CRIME = "nw_krimi"
    const val NW_MAGAZINY = "nw_magaziny"
    const val NW_POCASIE = "nw_pocasie"
    const val NW_OTHER = "nw_ine"
    val newsSubOrder = listOf(NW_HLAVNE, NW_POLITIKA, NW_CRIME, NW_MAGAZINY, NW_POCASIE, NW_OTHER)
    private val newsKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(pocasi|predpoved|predpovid|weather|wetter)""") to NW_POCASIE,
        Regex("""\b(krimi noviny|reporter|reportaz|investigativ|tajomstv|kriminal|policie|policajt|na stope|cerne ovce)""") to NW_CRIME,
        Regex("""\b(politik|diskusia|diskuse|debata|otazky vaclava|studio 6|polemika|interview plus|partia|politics|debate|anne will|maybrit|hart aber fair)""") to NW_POLITIKA,
        Regex("""\b(spravodajsky magazin|reflex|7 dni|plus 7|fokus|profil|lifestyle|smotanka|exkluziv|damsky klub|showtime|zoom in)""") to NW_MAGAZINY,
        Regex("""\b(noviny|spravy|spravi|zprav|udalosti|hlavni sprav|hlavne sprav|tv noviny|telerano|spravodajstv|nachrichten|tagesschau|tagesthemen|evening news)""") to NW_HLAVNE
    )

    // -- Show sub-genres --
    const val SH_REALITY = "sh_reality"
    const val SH_TALK = "sh_talk"
    const val SH_SUTAZ = "sh_sutaz"
    const val SH_KUCHARSKE = "sh_kucharske"
    const val SH_ZABAVA = "sh_zabava"
    const val SH_MAGAZINY = "sh_magaziny"
    const val SH_OTHER = "sh_ine"
    val showSubOrder = listOf(SH_REALITY, SH_TALK, SH_SUTAZ, SH_KUCHARSKE, SH_ZABAVA, SH_MAGAZINY, SH_OTHER)
    private val showKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(kucharsk|masterchef|hell|ano sefe|jamie oliver|recept|kuchar|gordon ramsay|cooking|kitchen|koch)""") to SH_KUCHARSKE,
        Regex("""\b(reality|farmer|farma|survivor|big brother|rande|love island|prezit|holky z|dating|bachelor|dschungel)""") to SH_REALITY,
        Regex("""\b(talent|x factor|got talent|the voice|superstar|tvoja tvar|dancing with|stardance|lets dance|quiz|wer wird millionar|jeopardy|wheel of fortune)""") to SH_SUTAZ,
        Regex("""\b(talk show|talkshow|jana krausa|late night|kraus|particka|cestou necestou)""") to SH_TALK,
        Regex("""\b(magazin|reflex|zivot v luxuse|5 proti 5|inkognito|klic|lifestyle|polopate)""") to SH_MAGAZINY,
        Regex("""\b(zabavn|humor|estrad|skecz|stand-?up|parodi|sranda|veselohra|kabaret|satira|comedy|kabarett|sketch)""") to SH_ZABAVA
    )

    // -- Children sub-genres --
    const val CH_ANIMATED = "ch_animak"
    const val CH_ROZPRAVKY = "ch_rozpravky"
    const val CH_VZDELAVAC = "ch_vzdelavac"
    const val CH_MOVIES = "ch_filmy"
    const val CH_OTHER = "ch_ine"
    val childrenSubOrder = listOf(CH_ANIMATED, CH_ROZPRAVKY, CH_VZDELAVAC, CH_MOVIES, CH_OTHER)
    private val childrenKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(rozpravk|pohadk|princ|princezn|kralovstvo|carodej|fairy tale|marchen)""") to CH_ROZPRAVKY,
        Regex("""\b(animovan|kreslen|loutkov|cartoon|anime|animak)""") to CH_ANIMATED,
        Regex("""\b(kouzeln. skolk|studio kamar|vzdelavac|vyuka|naucn|edukacn|do skoly|sesame|educational)""") to CH_VZDELAVAC,
        Regex("""\b(detsky film|pre deti film|family film|rodinny film)""") to CH_MOVIES
    )

    // -- Music sub-genres --
    const val MU_KLASIKA = "mu_klasika"
    const val MU_KONCERT = "mu_koncert"
    const val MU_HITY = "mu_hity"
    const val MU_FOLK = "mu_folk"
    const val MU_MAGAZINY = "mu_magaziny"
    const val MU_OTHER = "mu_ine"
    val musicSubOrder = listOf(MU_KLASIKA, MU_KONCERT, MU_HITY, MU_FOLK, MU_MAGAZINY, MU_OTHER)
    private val musicKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(klasick. hudb|opera|symfoni|filharmon|orchester|orchestr|arie|smetanova|ma vlast|classical|klassik|philharmon|concerto)""") to MU_KLASIKA,
        Regex("""\b(koncert|live concert|tour|mtv live|unplugged)""") to MU_KONCERT,
        Regex("""\b(folk|country|ludova hudba|lidova hudba|cimbal|ludovk|lidovk|folklor|volksmusik|schlager)""") to MU_FOLK,
        Regex("""\b(hitparad|chart|charts|pop|popmusic|videoklip)""") to MU_HITY,
        Regex("""\b(hudobn. magaz|music news|hudobnik)""") to MU_MAGAZINY
    )

    // -- Arts sub-genres --
    const val AR_DIVADLO = "ar_divadlo"
    const val AR_VYTVARNE = "ar_vytvarne"
    const val AR_LITERATURA = "ar_literatura"
    const val AR_MOVIE = "ar_film"
    const val AR_OTHER = "ar_ine"
    val artsSubOrder = listOf(AR_DIVADLO, AR_VYTVARNE, AR_LITERATURA, AR_MOVIE, AR_OTHER)
    private val artsKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(divadl|theater|inscenace|cinohra|opera plus|baletn|cinoherni|theatre|ballet|buhne)""") to AR_DIVADLO,
        Regex("""\b(vytvarn|malba|maliarstv|socharst|galeri|umelci|umelec|art gallery|vystav)""") to AR_VYTVARNE,
        Regex("""\b(literatur|literar|knih|kniha|spisovate|roman|prozaik|poezi|basen|kniznic|literature|author|lesung)""") to AR_LITERATURA,
        Regex("""\b(filmov. umen|filmov. klasik|filmovi tvorco|reziser|kameraman|filmari)""") to AR_MOVIE
    )

    // -- Documentary sub-genres --
    const val DC_PRIRODA = "dc_priroda"
    const val DC_HISTORIA = "dc_historia"
    const val DC_VEDA = "dc_veda"
    const val DC_CESTOPIS = "dc_cestopis"
    const val DC_OSOBNOSTI = "dc_osobnosti"
    const val DC_SPOLOCNOST = "dc_spolocnost"
    const val DC_OTHER = "dc_ine"
    val docSubOrder = listOf(DC_PRIRODA, DC_HISTORIA, DC_VEDA, DC_CESTOPIS, DC_OSOBNOSTI, DC_SPOLOCNOST, DC_OTHER)
    private val docKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(prirod|zviera|zvire|zivocich|fauna|flora|narodny park|narodni park|safari|ocean|dzungla|tiger|delfin|velryba|animal planet|nature|wildlife|natur|tierwelt|planet earth)""") to DC_PRIRODA,
        Regex("""\b(histori|dejiny|stredovek|archeo|antick|stara civiliza|imperi|cisar|kral|pyramid|rimsk|history|geschichte|ancient|weltkrieg)""") to DC_HISTORIA,
        Regex("""\b(veda|vedeck|fyzik|chemi|biolog|matematik|technika|technolog|vesmir|kozmos|planeta|nasa|raketa|vynalez|umela inteligenci|science|wissenschaft|technik|universe)""") to DC_VEDA,
        Regex("""\b(cestopis|cesty|krajiny|cestovate|expedici|expedice|geografi|narody sveta|travel|reise|journey|unterwegs)""") to DC_CESTOPIS,
        Regex("""\b(biografi|portret osob|osobnost|zivotopis|zivot a dielo|pamati|memoare|spomienky na)""") to DC_OSOBNOSTI,
        Regex("""\b(spoloc|spolecn|ekonom|politick. dokum|kapitalizm|globali|chudoba|migra)""") to DC_SPOLOCNOST
    )

    // -- Hobby sub-genres --
    const val HB_ZAHRADA = "hb_zahrada"
    const val HB_BYVANIE = "hb_byvanie"
    const val HB_VARENIE = "hb_varenie"
    const val HB_AUTO = "hb_auto"
    const val HB_CESTOVANIE = "hb_cestovanie"
    const val HB_ZDRAVIE = "hb_zdravie"
    const val HB_DIY = "hb_diy"
    const val HB_OTHER = "hb_ine"
    val hobbySubOrder = listOf(HB_ZAHRADA, HB_BYVANIE, HB_VARENIE, HB_AUTO, HB_CESTOVANIE, HB_ZDRAVIE, HB_DIY, HB_OTHER)
    private val hobbyKeyword: List<Pair<Regex, String>> = listOf(
        Regex("""\b(zahrad|kvetin|sklenik|tri v zahrade|okrasn. rastlin)""") to HB_ZAHRADA,
        Regex("""\b(byvan|interier|renovac|architektur|rekonstruk|nabytk|bydleni)""") to HB_BYVANIE,
        Regex("""\b(varen|recept|jedl|kuchar|peciem|babickovy)""") to HB_VARENIE,
        Regex("""\b(auto|moto|automobil|motorka|automotive|autosalon|garaz)""") to HB_AUTO,
        Regex("""\b(cestovan|cestujeme|destinac|vylety|destination|cestopis)""") to HB_CESTOVANIE,
        Regex("""\b(zdrav|fitness|cvicen|wellness)""") to HB_ZDRAVIE,
        Regex("""\b(kutil|diy|hand made|vlastnorucn|svojpomocn)""") to HB_DIY
    )

    // =====================================================================
    // M330: International keywords (the app's 31 languages) — substring
    // matching on stripAccentsLower text. Latin/Cyrillic/Greek tokens must be
    // written without diacritics and in lower case; CJK/Thai works as a substring
    // directly (there is no word boundary \b there). The tokens are curated to be
    // long/unambiguous, so that no false matches arise between languages.
    // It is applied ONLY AFTER the native SK/CS/EN/DE regexes — it changes nothing
    // about the existing behaviour, it only widens the coverage.
    // =====================================================================
    private fun intlMatch(text: String, table: List<Pair<List<String>, String>>): String? {
        for ((toks, sub) in table) for (t in toks) if (text.contains(t)) return sub
        return null
    }

    private val intlMovieSub: List<Pair<List<String>, String>> = listOf(
        listOf("policier","giallo ","kryminal","kriminalist","nyomozo","politiedrama","misdaad",
            "policial","poliziesc","polisiye","cinayet","trinh tham","детектив","кримінал","криминал",
            "αστυνομικ","جريمة","بوليسي","جنایی","کارآگاه","جاسوسی","जासूस","अपराध","গোয়েন্দা",
            "อาชญากรรม","สืบสวน","수사","형사","범죄","刑事","推理","犯罪","サスペンス","スリラー") to MV_CRIME,
        listOf("comedia","commedia","comedie","komedia","komedija","vigjatek","komedi ","komedie",
            "комедия","комедія","κωμωδ","hai kich","كوميديا","کمدی","کامیڈی","कॉमेडी","কমেডি",
            "ตลก","코미디","喜剧","喜劇","コメディ") to MV_COMEDY,
        listOf("любовн","романти","ρομαντ","lang man","رومانسي","عاشقانه","रोमांटिक","প্রেমের",
            "โรแมนติก","로맨스","멜로","爱情","恋愛","ラブストーリー") to MV_ROMANCE,
        listOf("fantascienza","ficcao cientifica","fantastyka","fantastik","bilim kurgu",
            "khoa hoc vien tuong","фантастик","επιστημονικ","خيال علمي","علمی تخیلی","কল্পবিজ্ঞান",
            "ไซไฟ","공상과학","科幻","サイエンスフィクション") to MV_SCIFI,
        listOf("accion ","azione","aksiyon","akcja","akcio","akcijski","actie","боевик","екшън",
            "бойовик","δρασ","hanh dong","اكشن","حركة","اکشن","एक्शन","액션","动作","アクション") to MV_ACTION,
        listOf("ужас","жахи","τρομ","kinh di","korku","رعب","ترسناک","हॉरर","ভৌতিক","สยองขวัญ",
            "공포","恐怖","ホラー") to MV_HORROR,
        listOf("guerra","guerre","wojenny","haboru","ratni","vojni","война","війн","πολεμ","savas",
            "chien tranh","historique","historico","storico","historisch","حرب","جنگی","युद्ध",
            "যুদ্ধ","สงคราม","전쟁","战争","戦争") to MV_HISTORICAL,
        listOf("aventura","avventura","aventure","przygodow","kaland","avontuur","pustolov",
            "приключен","пригод","περιπετει","macera","phieu luu","مغامر","ماجرا","साहसिक",
            "অ্যাডভেঞ্চার","ผจญภัย","모험","冒险","冒険") to MV_ADVENTURE,
        listOf("dibujos animados","animacion","animazione","dessin anime","animowany","rajzfilm",
            "animirani","tekenfilm","animatie","мультф","анимацион","анімац","κινουμενα","cizgi film",
            "hoat hinh","رسوم متحركة","انیمیشن","एनिमेटेड","অ্যানিমেশন","การ์ตูน","애니메이션",
            "만화","动画","アニメ") to MV_ANIMATED
    )

    private val intlShowSub: List<Pair<List<String>, String>> = listOf(
        listOf("cocina","cucina","cuisine","gotowanie","konyha","koken","kuhinja","кулинар",
            "μαγειρ","yemek","nau an","طبخ","مطبخ","آشپزی","রান্না","ทำอาหาร","요리","烹饪","料理") to SH_KUCHARSKE
    )

    private val intlNewsSub: List<Pair<List<String>, String>> = listOf(
        listOf("meteo","pogod","idojaras","vremenska","погод","hava durumu","thoi tiet","الطقس",
            "آب و هوا","मौसम","আবহাওয়া","날씨","天气","天気") to NW_POCASIE
    )

    private val intlDocSub: List<Pair<List<String>, String>> = listOf(
        listOf("naturaleza","przyrod","termeszet","natuur","priroda","природ","doga ","thien nhien",
            "طبيعة","طبیعت","प्रकृति","প্রকৃতি","ธรรมชาติ","야생","野生") to DC_PRIRODA,
        listOf("ciencia","scienza","tudomany","wetenschap","znanost","наука","επιστημ","bilim",
            "khoa hoc","علوم","دانش","विज्ञान","বিজ্ঞান","วิทยาศาสตร์","과학","科学") to DC_VEDA,
        listOf("geschiedenis","tortenelem","povijest","история","історі","ιστορ","tarih","lich su",
            "تاريخ","تاریخ","इतिहास","ইতিহাস","ประวัติศาสตร์","역사","历史","歴史") to DC_HISTORIA
    )

    private val intlTopCat: List<Pair<List<String>, String>> = listOf(
        listOf("deportes","calcio","futebol","pilka nozna","labdarugas","voetbal","nogomet","футбол",
            "спорт","ποδοσφαιρ","bong da","كرة القدم","فوتبال","फुटबॉल","ফুটবল","ฟุตบอล","축구",
            "足球","サッカー","スポーツ") to SPORT,
        listOf("noticias","notizie","le journal","wiadomosci","hirado","journaal","vijesti","dnevnik",
            "новости","новини","вести","ειδησεις","haberler","tin tuc","اخبار","أخبار","خبریں",
            "समाचार","খবর","ข่าว","뉴스","新闻","ニュース") to NEWS,
        listOf("infantil","per bambini","pour enfants","dla dzieci","gyerek","voor kinderen","za djecu",
            "детск","дитяч","παιδικ","cocuk","thieu nhi","اطفال","للأطفال","کودک","बच्चों","শিশুদের",
            "เด็ก","어린이","儿童","子供","こども") to CHILDREN,
        listOf("musique","muzyka","muziek","glazba","музыка","музик","μουσικ","am nhac","موسيقى",
            "موسیقی","संगीत","সংগীত","เพลง","음악","音乐","音楽") to MUSIC,
        listOf("documental","documentario","documentaire","dokumentaln","dokumentumfilm","dokumentarac",
            "документальн","документал","ντοκιμαντερ","belgesel","tai lieu","وثائقي","مستند",
            "डॉक्यूमेंट्री","তথ্যচিত্র","สารคดี","다큐멘터리","纪录片","ドキュメンタリー") to DOCUMENTARY
    )

    private fun intlSubFor(topCat: String): List<Pair<List<String>, String>>? = when (topCat) {
        FILM, SERIAL -> intlMovieSub
        SHOW -> intlShowSub
        NEWS -> intlNewsSub
        DOCUMENTARY -> intlDocSub
        else -> null
    }

    // Map category -> (sub-genre order, keyword map, "other" key)
    private fun subConfig(topCat: String): Triple<List<String>, List<Pair<Regex, String>>, String>? =
        when (topCat) {
            FILM, SERIAL -> Triple(movieSubOrder, movieKeyword, MV_OTHER)
            SPORT -> Triple(sportSubOrder, sportKeyword, SP_OTHER)
            NEWS -> Triple(newsSubOrder, newsKeyword, NW_OTHER)
            SHOW -> Triple(showSubOrder, showKeyword, SH_OTHER)
            CHILDREN -> Triple(childrenSubOrder, childrenKeyword, CH_OTHER)
            MUSIC -> Triple(musicSubOrder, musicKeyword, MU_OTHER)
            ARTS -> Triple(artsSubOrder, artsKeyword, AR_OTHER)
            DOCUMENTARY -> Triple(docSubOrder, docKeyword, DC_OTHER)
            HOBBY -> Triple(hobbySubOrder, hobbyKeyword, HB_OTHER)
            else -> null
        }

    /** Does the given top-level category have sub-genres? (all except Unsorted) */
    fun hasSubgenres(topCat: String): Boolean = subConfig(topCat) != null

    /** Group records under the programme name? (recurring programmes: series,
     *  news, shows, children's, music, arts, documentaries, hobby). Films and sport are not. */
    fun isSeriesLike(topCat: String): Boolean =
        topCat != FILM && topCat != SPORT && topCat != OTHER

    fun subOrderFor(topCat: String): List<String> =
        subConfig(topCat)?.first ?: emptyList()

    /** Sub-genre for a record in the given top-level category. */
    fun subgenre(entry: DvrEntry, topCat: String): String {
        val cfg = subConfig(topCat) ?: return ""
        // DVB full byte from EIT — a language-independent signal, taking priority for ALL
        // categories (M329); the sub-code is only used if it belongs to the given category
        val ctFull = entry.contentType
        if (ctFull > 0x0F) dvbGenreToSubcat[ctFull]?.let { sub ->
            if (cfg.first.contains(sub)) return sub
        }
        // Film/series: then the title corpus, IMDb, and only then the keywords
        if (topCat == FILM || topCat == SERIAL) {
            if (corpus.isNotEmpty()) {
                val key = canonicalTitleForCorpus(entry.dispTitle)
                if (key.isNotEmpty()) {
                    corpus[key]?.let { return it }
                    // a series often has a series suffix (Roman numeral / number) that the
                    // corpus does not have — try the base title
                    val base = seasonSuffix.replace(key, "").trim()
                    if (base != key && base.isNotEmpty()) corpus[base]?.let { return it }
                }
            }
            // 3) genres stored by older versions of the app (M936: no online lookup any more)
            StoredGenres.genreOf(entry.dispTitle)?.let { return it }
        }
        val text = stripAccentsLower(
            listOf(entry.dispTitle, entry.dispSubtitle, entry.dispDescription, entry.channelName)
                .filter { it.isNotBlank() }.joinToString(" ")
        )
        if (text.isNotBlank()) {
            for ((p, sub) in cfg.second) if (p.containsMatchIn(text)) return sub
            // M330: international tokens (31 languages) only after the native regexes
            intlSubFor(topCat)?.let { tbl -> intlMatch(text, tbl)?.let { return it } }
        }
        // film/series: horror only in the title
        if (topCat == FILM || topCat == SERIAL) {
            val titleOnly = stripAccentsLower(entry.dispTitle)
            if (titleOnly.isNotBlank() && horrorTitle.containsMatchIn(titleOnly)) return MV_HORROR
        }
        // children's: on children's animation channels (jojko, minimax...) the content is
        // almost always animated — default to Animated instead of Other
        if (topCat == CHILDREN) {
            val ch = stripAccentsLower(entry.channelName)
            if (ch.isNotBlank() && kidsChannel.containsMatchIn(ch)) return CH_ANIMATED
        }
        return cfg.third
    }

    private val kidsChannel = Regex(
        """(jojko|minimax|cartoon|nickelodeon|nick jr|disney|boomerang|duck ?tv|baby tv|decko|ct :?d|megamax|jim jam)"""
    )

    /** Canonical programme name (without the episode suffix and technical markers) for
     *  grouping. "Otec Brown IV (1)" -> "Otec Brown IV",
     *  "TV Noviny" stays "TV Noviny" (all bulletins under a single folder). */
    fun seriesCanonicalTitle(title: String): String {
        if (title.isBlank()) return ""
        var clean = techMarker.replace(title, " ").trim()
        val m = episodeSuffix.find(clean)
        if (m != null) {
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n !in 1900..2099) {
                clean = clean.substring(0, m.range.first).trim()
            }
        }
        return clean
    }
}
