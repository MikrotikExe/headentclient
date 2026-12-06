package sk.tvhclient.shared.epg

import kotlin.test.Test
import kotlin.test.assertEquals

/** M828: the query and the addresses of the ČSFD / IMDb search for a programme. */
class ProgrammeSearchTest {
    @Test
    fun keepsTitleWithoutMarker() {
        assertEquals("Správy", ProgrammeSearch.query("Správy"))
        assertEquals("Želvy Ninja", ProgrammeSearch.query("  Želvy Ninja  "))
        assertEquals("", ProgrammeSearch.query("   "))
    }

    @Test
    fun stripsEpisodeMarker() {
        assertEquals("Ordinácia v ružovej záhrade", ProgrammeSearch.query("Ordinácia v ružovej záhrade (92)"))
        assertEquals("Případy 1. oddělení", ProgrammeSearch.query("Případy 1. oddělení (3/10)"))
        assertEquals("Šťastný nový rok", ProgrammeSearch.query("Šťastný nový rok ( 3 / 10 )"))
        assertEquals("Kriminálka", ProgrammeSearch.query("Kriminálka(7)"))
    }

    @Test
    fun keepsRomanNumeralBeforeMarker() {
        assertEquals("Mesto tieňov II", ProgrammeSearch.query("Mesto tieňov II (5)"))
        assertEquals("Mesto tieňov II", ProgrammeSearch.query("Mesto tieňov II"))
    }

    @Test
    fun stripsYear() {
        assertEquals("Vlastníci", ProgrammeSearch.query("Vlastníci (2019)"))
        assertEquals("Vlastníci", ProgrammeSearch.query("Vlastníci (2019) (2/6)"))
    }

    @Test
    fun keepsEverythingElse() {
        // a subtitle, a non-numeric group and a number that is part of the title stay
        assertEquals("Univerzita - Nový začiatok", ProgrammeSearch.query("Univerzita - Nový začiatok"))
        assertEquals("Doktor (repríza)", ProgrammeSearch.query("Doktor (repríza)"))
        assertEquals("Leto (1. časť)", ProgrammeSearch.query("Leto (1. časť)"))
        assertEquals("(92) dní", ProgrammeSearch.query("(92) dní"))
        assertEquals("Apollo 13", ProgrammeSearch.query("Apollo 13"))
        assertEquals("Film ()", ProgrammeSearch.query("Film ()"))
        // nothing but the group: there is no better query than the title itself
        assertEquals("(1984)", ProgrammeSearch.query("(1984)"))
    }

    @Test
    fun encodesQueryAsUtf8() {
        assertEquals("%C5%BDelvy%20Ninja", ProgrammeSearch.encode("Želvy Ninja"))
        assertEquals("a-b_c.d~e", ProgrammeSearch.encode("a-b_c.d~e"))
        assertEquals("Tom%20%26%20Jerry%3F%2B%23", ProgrammeSearch.encode("Tom & Jerry?+#"))
        assertEquals("%E6%97%A5", ProgrammeSearch.encode("日"))
    }

    @Test
    fun buildsSearchAddresses() {
        assertEquals("https://www.csfd.cz/hledat/?q=P%C5%99%C3%ADpady%201.%20odd%C4%9Blen%C3%AD",
            ProgrammeSearch.csfdUrl("Případy 1. oddělení (3/10)"))
        assertEquals("https://www.imdb.com/find/?q=Vlastn%C3%ADci", ProgrammeSearch.imdbUrl("Vlastníci (2019)"))
        assertEquals("", ProgrammeSearch.csfdUrl(""))
        assertEquals("", ProgrammeSearch.imdbUrl("  "))
    }
}
