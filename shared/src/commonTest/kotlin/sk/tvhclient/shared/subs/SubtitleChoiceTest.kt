package sk.tvhclient.shared.subs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import sk.tvhclient.shared.subs.SubtitleChoice.Decision
import sk.tvhclient.shared.subs.SubtitleChoice.Track

/** M772: the subtitle decision and the programme key. */
class SubtitleChoiceTest {
    private val sk = Track(3, "sk", "DVB subtitles - [Slovak]")
    private val cs = Track(4, "cs", "DVB subtitles - [Czech]")
    private val noLang = Track(5, null, "Teletext 888")
    private val cc = Track(1_000_007, null, "Closed captions 1", cc = true)
    private val all = listOf(sk, cs, noLang, cc)
    private val byLang: (Track, String) -> Boolean = { t, c -> t.lang == c }

    private fun d(rem: String?, auto: Boolean = false, langs: List<String> = emptyList(), tracks: List<Track> = all) =
        SubtitleChoice.decide(rem, auto, langs, tracks, byLang)

    @Test fun nothingRememberedAndAutoOffIsOff() = assertEquals(Decision.Off, d(null))

    @Test fun rememberedOffWinsOverAuto() = assertEquals(Decision.Off, d("off", auto = true, langs = listOf("sk")))

    @Test fun rememberedLanguagePicksIt() = assertEquals(Decision.Pick(4), d("l:cs"))

    @Test fun rememberedLanguageMissingKeeps() = assertEquals(Decision.Keep, d("l:de"))

    @Test fun rememberedNameAndCc() {
        assertEquals(Decision.Pick(5), d("n:Teletext 888"))
        assertEquals(Decision.Pick(1_000_007), d("cc:Closed captions 2"))   // any CC when the name changed
        assertEquals(Decision.Keep, d("cc:x", tracks = listOf(sk)))
    }

    @Test fun autoTakesFirstAvailableLanguage() {
        assertEquals(Decision.Pick(4), d(null, auto = true, langs = listOf("de", "", "cs", "sk")))
        assertEquals(Decision.Off, d(null, auto = true, langs = listOf("de")))
        assertEquals(Decision.Off, d(null, auto = true, langs = listOf("sk"), tracks = emptyList()))
    }

    @Test fun autoNeverPicksClosedCaptions() =
        assertEquals(Decision.Off, d(null, auto = true, langs = listOf("en"), tracks = listOf(cc)))

    @Test fun valueForPick() {
        assertEquals("off", SubtitleChoice.valueFor(null))
        assertEquals("l:sk", SubtitleChoice.valueFor(sk))
        assertEquals("n:Teletext 888", SubtitleChoice.valueFor(noLang))
        assertEquals("cc:Closed captions 1", SubtitleChoice.valueFor(cc))
    }

    @Test fun oldM771ValuesAreConverted() {
        val iso = { c: String -> if (c == "slo") "sk" else null }
        assertEquals("l:sk", SubtitleChoice.normalizeValue("lang:slo", iso))
        assertEquals("l:xyz", SubtitleChoice.normalizeValue("lang:xyz", iso))
        assertEquals("n:Foo", SubtitleChoice.normalizeValue("name:Foo", iso))
        assertEquals("off", SubtitleChoice.normalizeValue("off", iso))
        assertNull(SubtitleChoice.normalizeValue("", iso))
        assertNull(SubtitleChoice.normalizeValue(null, iso))
    }

    @Test fun titleKeyJoinsEpisodesAndSeasons() {
        assertEquals("komisár rex", SubtitleChoice.titleKey("Komisár Rex VIII (13)"))
        assertEquals("komisár rex", SubtitleChoice.titleKey("Komisár Rex IX (2)"))
        assertEquals("frasier", SubtitleChoice.titleKey("Frasier VII (1)"))
        assertEquals("superstar", SubtitleChoice.titleKey("SuperStar IX (11)"))
        assertEquals("cicavce", SubtitleChoice.titleKey("Cicavce I (5)"))
        assertEquals("seriál", SubtitleChoice.titleKey("Seriál  (12/24)"))
        assertEquals("televízne noviny", SubtitleChoice.titleKey("Televízne noviny"))
        assertEquals("x", SubtitleChoice.titleKey("X"))
        assertNull(SubtitleChoice.titleKey("  "))
        assertNull(SubtitleChoice.titleKey(null))
    }

    // MXT2: libVLC's own teletext track (HTTP streams) is never picked automatically or by language
    private val vlcTtx = Track(7, "cs", "Teletext - [Czech]", teletext = true)
    private val vlcDvb = Track(8, "cs", "DVB subtitles: hearing impaired - [Czech]")

    @Test fun vlcTeletextTrackIsNeverAutoSelected() {
        assertEquals(Decision.Pick(8), d(null, auto = true, langs = listOf("cs"), tracks = listOf(vlcTtx, vlcDvb)))
        assertEquals(Decision.Off, d(null, auto = true, langs = listOf("cs"), tracks = listOf(vlcTtx)))
        assertEquals(Decision.Pick(8), d("l:cs", tracks = listOf(vlcTtx, vlcDvb)))
        assertEquals(Decision.Keep, d("l:cs", tracks = listOf(vlcTtx)))
        assertEquals(Decision.Off, d(null, auto = false, tracks = listOf(vlcTtx, vlcDvb)))
    }

    @Test fun vlcTeletextTrackPickedByHandIsKeptByName() {
        val v = SubtitleChoice.valueFor(vlcTtx)
        assertEquals("n:Teletext - [Czech]", v)
        assertEquals(Decision.Pick(7), d(v, tracks = listOf(vlcTtx, vlcDvb)))
        assertEquals("l:cs", SubtitleChoice.valueFor(vlcDvb))
    }

    @Test fun teletextNames() {
        assertEquals(true, SubtitleChoice.isTeletextName("Teletext - [Czech]"))
        assertEquals(true, SubtitleChoice.isTeletextName("Teletext subtitles"))
        assertEquals(true, SubtitleChoice.isTeletextName("Videotext - [Deutsch]"))
        assertEquals(false, SubtitleChoice.isTeletextName("DVB subtitles: hearing impaired - [Czech]"))
        assertEquals(false, SubtitleChoice.isTeletextName(null))
    }
}
