package sk.tvhclient.shared.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M801: the regular expression sent to the server for the archive search. */
class DvrSearchRegexTest {
    @Test fun blankIsNull() { assertNull(DvrSearchRegex.contains("   ")) }

    @Test fun lettersGetTheirAccentedForms() {
        val r = Regex(DvrSearchRegex.contains("spravy")!!, RegexOption.IGNORE_CASE)   // the server compiles it with REG_ICASE
        assertTrue(r.containsMatchIn("Večerné SPRÁVY a komentáre"))
        assertTrue(r.containsMatchIn("spravy"))
    }

    @Test fun metaCharactersAreLiteral() {
        val r = Regex(DvrSearchRegex.contains("(2).")!!)
        assertTrue(r.containsMatchIn("Diel (2)."))
        assertFalse(r.containsMatchIn("Diel 2x"))
    }

    @Test fun exactNameIsAnchoredAndEscaped() {
        assertEquals("^Kanal \\+1 \\(HD\\)$", DvrSearchRegex.exact("Kanal +1 (HD)"))
    }
}
