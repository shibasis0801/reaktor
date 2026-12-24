package dev.shibasis.reaktor.docs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZonesTest {
    private val baseMarkdown = """
        ## Notes {#notes}
        > [!quote] source:unit-7f3a p.12
        > The exact sentence from the source.

        My reading of it, in my own words.
    """.trimIndent() + "\n"

    @Test
    fun parsesQuoteZonesAndMeasuresVerifiedVsInterpretationShare() {
        val doc = MarkdownDocs.parse(baseMarkdown).value!!
        val quotes = Zones.quotes(doc)
        assertEquals(1, quotes.size)
        val q = quotes.single()
        assertEquals("source:unit-7f3a", q.source)
        assertEquals("p.12", q.locator)
        assertEquals("The exact sentence from the source.", q.verbatim)
        assertEquals(1, Zones.interpretations(doc).size)

        val metrics = Zones.measure(doc) { it.verbatim == "The exact sentence from the source." }
        assertEquals(q.verbatim.length, metrics.quoteChars)
        assertEquals(q.verbatim.length, metrics.verifiedQuoteChars)
        assertTrue(metrics.interpretationChars > 0)
        assertTrue(metrics.quoteShare in 0.1..0.9)
        assertEquals(metrics.quoteShare, metrics.verifiedQuoteShare)
    }

    @Test
    fun protectsExistingQuotesAndRequiresVerificationForModelAddedQuotes() {
        val before = MarkdownDocs.parse(baseMarkdown).value!!
        val editedInterp = MarkdownDocs.parse(
            """
                ## Notes {#notes}
                > [!quote] source:unit-7f3a p.12
                > The exact sentence from the source.

                A clearer interpretation paragraph.
            """.trimIndent(),
        ).value!!
        assertEquals(emptyList(), Zones.checkQuotes(before, editedInterp, PatchAuthor.Model))

        val alteredQuote = MarkdownDocs.parse(
            """
                ## Notes {#notes}
                > [!quote] source:unit-7f3a p.12
                > A paraphrased sentence from the source.

                My reading of it.
            """.trimIndent(),
        ).value!!
        val violations = Zones.checkQuotes(before, alteredQuote, PatchAuthor.Model)
        assertTrue(violations.any { "alter or remove existing quote" in it.message })
        assertEquals(emptyList(), Zones.checkQuotes(before, alteredQuote, PatchAuthor.Human))

        val addedQuote = MarkdownDocs.parse(
            """
                ## Notes {#notes}
                > [!quote] source:unit-7f3a p.12
                > The exact sentence from the source.

                > [!quote] unit:chap-2 s.4
                > Verified new quote.
            """.trimIndent(),
        ).value!!
        val unverifiedViolations = Zones.checkQuotes(before, addedQuote, PatchAuthor.Model, verifier = null)
        assertTrue(unverifiedViolations.any { "failed source verification" in it.message })

        val verifiedViolations = Zones.checkQuotes(before, addedQuote, PatchAuthor.Model) { quote ->
            quote.source == "unit:chap-2" && quote.verbatim == "Verified new quote."
        }
        assertEquals(emptyList(), verifiedViolations)
    }
}
