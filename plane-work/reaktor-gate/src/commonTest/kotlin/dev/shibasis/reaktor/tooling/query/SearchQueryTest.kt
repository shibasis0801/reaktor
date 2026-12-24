package dev.shibasis.reaktor.tooling.query

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private data class Seen(val key: String?, val value: String, val negated: Boolean, val pattern: String?)

class SearchQueryTest {
    private fun SearchQuery.seen() = mapTerms { key, value, negated, pattern ->
        Seen(key, value, negated, pattern?.pattern)
    }

    private fun SearchQuery.matchesText(text: String) = matches(text) { _, _, _ -> null }

    @Test
    fun aQueryWithoutTermsIsBlankAndMatchesEverything() {
        listOf("", "   ", "-", " - ").forEach { raw ->
            assertTrue(SearchQuery(raw).blank, raw)
            assertTrue(SearchQuery(raw).matchesText("anything"), raw)
        }
        assertFalse(SearchQuery("-x").blank)
    }

    @Test
    fun freeTextTermsMustAllAppearIgnoringCase() {
        val query = SearchQuery("Alpha beta")
        assertTrue(query.matchesText("alphabet BETA soup"))
        assertFalse(query.matchesText("alpha only"))
    }

    @Test
    fun aLeadingDashNegatesATerm() {
        val query = SearchQuery("report -draft")
        assertTrue(query.matchesText("final report"))
        assertFalse(query.matchesText("Draft report"))
    }

    @Test
    fun quotesKeepAPhraseTogetherAndBackslashesEscapeInsideThem() {
        assertEquals(listOf(Seen(null, "needs review", false, null)), SearchQuery("\"needs review\"").seen())
        assertTrue(SearchQuery("\"needs review\"").matchesText("this needs review now"))
        assertFalse(SearchQuery("\"needs review\"").matchesText("review needs"))
        assertEquals(listOf(Seen(null, "say \"hi\"", false, null)), SearchQuery("\"say \\\"hi\\\"\"").seen())
        assertEquals(listOf(Seen(null, "open ended", false, null)), SearchQuery("\"open ended").seen())
    }

    @Test
    fun keyedTermsSplitIntoKeyValueNegationAndPattern() {
        assertEquals(
            listOf(
                Seen("status", "open", false, null),
                Seen("label", "needs review", true, null),
                Seen("name", "^ab", false, "^ab"),
                Seen(null, "free", false, null),
            ),
            SearchQuery("Status:open -label:\"needs review\" name:~^ab free").seen(),
        )
    }

    @Test
    fun onlyLettersAndDashesMakeAKey() {
        assertEquals(
            listOf(
                Seen("due-date", "today", false, null),
                Seen(null, "a1:b", false, null),
                Seen(null, ":x", false, null),
            ),
            SearchQuery("due-date:today a1:b :x").seen(),
        )
    }

    @Test
    fun aKeyedTermAsksTheFieldFirstAndFallsBackToTheText() {
        val query = SearchQuery("status:open")
        assertTrue(query.matches("") { key, value, _ -> key == "status" && value == "open" })
        assertFalse(query.matches("status:open") { _, _, _ -> false })
        assertTrue(query.matches("ticket STATUS:Open") { _, _, _ -> null })
        assertFalse(query.matches("status is open") { _, _, _ -> null })
        assertFalse(SearchQuery("-status:open").matches("") { _, _, _ -> true })
    }

    @Test
    fun theFieldIsHandedTheKeyedPattern() {
        assertTrue(SearchQuery("name:~^ab").matches("") { _, _, pattern -> pattern?.containsMatchIn("ABC") })
        assertFalse(SearchQuery("name:~^ab").matches("") { _, _, pattern -> pattern?.containsMatchIn("cab") })
    }

    @Test
    fun aTildeMakesARegexThatIgnoresCase() {
        val query = SearchQuery("~^re(port|view)")
        assertTrue(query.matchesText("Review notes"))
        assertFalse(query.matchesText("a review"))
        assertEquals(listOf(Seen(null, "~", false, null)), SearchQuery("~").seen())
        assertTrue(SearchQuery("~").matchesText("a ~ b"))
    }

    @Test
    fun anInvalidRegexIsMatchedAsText() {
        val query = SearchQuery("~(")
        assertEquals(listOf(Seen(null, "~(", false, null)), query.seen())
        assertTrue(query.matchesText("x ~( y"))
        assertFalse(query.matchesText("x ( y"))
    }
}
