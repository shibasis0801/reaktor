package dev.shibasis.reaktor.docs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SectionPatchLawTest {
    private val docText = """
        ---
        # Frontmatter comment preserved
        title: Notes
        ---
        # Overview

        ## Alpha {#alpha}
        Initial alpha paragraph.

        > [!quote] source:book-1 p.12
        > Exact quote line.

        My reading of it.

        ## Beta {#beta}
        Beta paragraph stays untouched.
    """.trimIndent() + "\n"

    @Test
    fun replaceBodyUpdatesOnlyTargetSectionSpanAndPreservesAllSurroundingBytes() {
        val doc = MarkdownDocs.parse(docText).value!!
        val alpha = doc.section("alpha")!!
        val digest = assertNotNull(SectionPatches.digest(doc, "alpha"))
        assertEquals(64, digest.length)

        val newBody = "Updated alpha intro.\n\n> [!quote] source:book-1 p.12\n" +
            "> Exact quote line.\n\nNew interpretation.\n"
        val written = assertIs<Written.Changed>(
            SectionPatches.apply(SectionPatch.ReplaceBody("alpha", newBody, digest), docText),
        )
        val prefix = docText.substring(0, alpha.bodySpan.start)
        val suffix = docText.substring(alpha.bodySpan.end)
        assertTrue(written.markdown.startsWith(prefix))
        assertTrue(written.markdown.endsWith(suffix))

        val reparsed = MarkdownDocs.parse(written.markdown).value!!
        assertEquals(newBody, reparsed.section("alpha")!!.body)
        assertEquals("Beta paragraph stays untouched.", reparsed.section("beta")!!.body)

        val updatedDigest = SectionPatches.digest(reparsed, "alpha")!!
        assertEquals(
            Written.Unchanged,
            SectionPatches.apply(SectionPatch.ReplaceBody("alpha", newBody, updatedDigest), written.markdown),
        )
    }

    @Test
    fun refusesStaleDigestMissingAnchorDuplicateAnchorAndInjectedHeadings() {
        val doc = MarkdownDocs.parse(docText).value!!
        val digest = SectionPatches.digest(doc, "alpha")!!

        assertIs<Written.Refused>(
            SectionPatches.apply(SectionPatch.ReplaceBody("alpha", "Changed", "0".repeat(64)), docText),
        )
        assertIs<Written.Refused>(
            SectionPatches.apply(SectionPatch.ReplaceBody("missing", "Changed", digest), docText),
        )

        val dupDoc = "## One {#dup}\nA\n## Two {#dup}\nB\n"
        assertNull(SectionPatches.digest(MarkdownDocs.parse(dupDoc).value!!, "dup"))
        assertIs<Written.Refused>(
            SectionPatches.apply(SectionPatch.ReplaceBody("dup", "C", "0".repeat(64)), dupDoc),
        )

        val injected = "Clean text\n## Sneaky {#injected}\nHijacked"
        assertIs<Written.Refused>(
            SectionPatches.apply(SectionPatch.ReplaceBody("alpha", injected, digest), docText),
        )
    }

    @Test
    fun modelAuthoredSectionPatchEnforcesQuoteZoneIntegrity() {
        val doc = MarkdownDocs.parse(docText).value!!
        val digest = SectionPatches.digest(doc, "alpha")!!

        val tampered = "Rewritten.\n\n> [!quote] source:book-1 p.12\n> Altered quote text.\n"
        val refused = assertIs<Written.Refused>(
            SectionPatches.apply(
                SectionPatch.ReplaceBody("alpha", tampered, digest, author = PatchAuthor.Model),
                docText,
            ),
        )
        assertTrue(refused.problems.any { "existing quote" in it.message })

        val preservedWithNewInterp = "Model summary.\n\n> [!quote] source:book-1 p.12\n" +
            "> Exact quote line.\n\nExpanded analysis.\n"
        val allowed = assertIs<Written.Changed>(
            SectionPatches.apply(
                SectionPatch.ReplaceBody("alpha", preservedWithNewInterp, digest, author = PatchAuthor.Model),
                docText,
            ),
        )
        assertEquals(preservedWithNewInterp, MarkdownDocs.parse(allowed.markdown).value!!.section("alpha")!!.body)
    }

    @Test
    fun defaultAuthorIsFailClosedModelAndFromWireRequiresExactHuman() {
        val doc = MarkdownDocs.parse(docText).value!!
        val digest = SectionPatches.digest(doc, "alpha")!!
        val tampered = "Rewritten.\n\n> [!quote] source:book-1 p.12\n> Altered quote text.\n"

        assertIs<Written.Refused>(
            SectionPatches.apply(SectionPatch.ReplaceBody("alpha", tampered, digest), docText),
        )
        assertIs<Written.Changed>(
            SectionPatches.apply(
                SectionPatch.ReplaceBody("alpha", tampered, digest, author = PatchAuthor.Human),
                docText,
            ),
        )

        assertEquals(PatchAuthor.Human, PatchAuthor.fromWire("human"))
        assertEquals(PatchAuthor.Human, PatchAuthor.fromWire("HUMAN"))
        assertEquals(PatchAuthor.Model, PatchAuthor.fromWire(null))
        assertEquals(PatchAuthor.Model, PatchAuthor.fromWire(""))
        assertEquals(PatchAuthor.Model, PatchAuthor.fromWire("model"))
        assertEquals(PatchAuthor.Model, PatchAuthor.fromWire("bot"))
        assertEquals(PatchAuthor.Model, PatchAuthor.fromWire("humann"))
        assertEquals(PatchAuthor.Model, PatchAuthor.fromWire(" human "))
    }
}
