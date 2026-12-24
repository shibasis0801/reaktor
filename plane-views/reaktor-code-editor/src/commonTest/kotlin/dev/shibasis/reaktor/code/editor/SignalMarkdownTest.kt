package dev.shibasis.reaktor.code.editor

import androidx.compose.ui.text.LinkAnnotation
import dev.shibasis.reaktor.code.editor.markdown.MarkdownBlocks
import dev.shibasis.reaktor.code.editor.markdown.MarkdownInline
import dev.shibasis.reaktor.code.editor.markdown.MarkdownInlines
import dev.shibasis.reaktor.code.editor.markdown.MarkdownLink
import dev.shibasis.reaktor.code.editor.markdown.MarkdownLinkKind
import dev.shibasis.reaktor.code.editor.markdown.MarkdownLook
import dev.shibasis.reaktor.code.editor.markdown.MarkdownMark
import dev.shibasis.reaktor.code.editor.markdown.MarkdownNode
import dev.shibasis.reaktor.code.editor.markdown.markdownText
import dev.shibasis.reaktor.code.editor.markdown.plain
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalFonts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignalMarkdownTest {
    private val opened = mutableListOf<MarkdownLink>()
    private val look = MarkdownLook(MachineSignalFonts(), MachineSignalColors.Board) { opened += it }

    private fun emphasised(inlines: List<MarkdownInline>): Boolean = inlines.any { inline ->
        when (inline) {
            is MarkdownInline.Emphasis, is MarkdownInline.Strong, is MarkdownInline.Strike -> true
            is MarkdownInline.Link -> emphasised(inline.children)
            else -> false
        }
    }

    @Test fun streamingUnclosedCodeFencePreservesItsContents() {
        val blocks = MarkdownBlocks.parse("## Result\n\n```kotlin\nval draft = \"**literal**\"\n")
        assertEquals("Result", assertIs<MarkdownNode.Heading>(blocks[0]).text.plain)
        val code = assertIs<MarkdownNode.Code>(blocks[1])
        assertEquals("kotlin", code.info)
        assertTrue("**literal**" in code.text)
    }

    @Test fun webAndFileLinksOpenWhileUnsafeSchemesStayLiteral() {
        val source = "Use **drafts** in `Tabs.kt`; [docs](https://reaktor.build/docs), " +
            "[Tabs.kt](file:///work/My%20Tabs/Tabs.kt#L111) and [command](javascript:alert(1))"
        val text = markdownText(MarkdownInlines.parse(source), look)
        assertEquals("Use drafts in Tabs.kt; docs, Tabs.kt and [command](javascript:alert(1))", text.text)
        val links = text.getLinkAnnotations(0, text.length)
        assertEquals(2, links.size)
        links.forEach { range -> (range.item as LinkAnnotation.Clickable).linkInteractionListener?.onClick(range.item) }
        assertEquals(listOf(MarkdownLinkKind.Web, MarkdownLinkKind.File), opened.map { it.kind })
        assertEquals("/work/My Tabs/Tabs.kt", opened.last().path)
        assertEquals(111, opened.last().line)
    }

    @Test fun relativeLinksCarryTheirLineAndFragmentsKeepOnlyTheirWords() {
        val inlines = MarkdownInlines.parse("[Rail](hangar/AgentRail.kt:53) and [see](#section)")
        val link = assertIs<MarkdownInline.Link>(inlines.first()).target
        assertEquals("hangar/AgentRail.kt", link.path)
        assertEquals(53, link.line)
        assertEquals("Rail and see", inlines.plain)
        assertEquals(1, inlines.count { it is MarkdownInline.Link })
    }

    @Test fun escapesAndEntitiesRenderTheirCharacters() {
        assertEquals("Total $6.13 & *literal*", markdownText(MarkdownInlines.parse("Total \\$6.13 &amp; \\*literal\\*"), look).text)
    }

    @Test fun aStarInsideStrongOrCodeOpensNoEmphasis() {
        val strong = MarkdownInlines.parse("**Deploy origin-*.example.com first**")
        assertEquals("Deploy origin-*.example.com first", assertIs<MarkdownInline.Strong>(strong.single()).children.plain)
        val code = MarkdownInlines.parse("`origin-*.x` then 2 * 3 * 4 and snake_case_name")
        assertFalse(emphasised(code))
        assertEquals("origin-*.x", assertIs<MarkdownInline.Code>(code.first()).text)
    }

    @Test fun formattingNeverBleedsAcrossLinesOrItems() {
        val items = assertIs<MarkdownNode.Items>(MarkdownBlocks.parse("- one*\n- two*").single())
        assertEquals(listOf("one*", "two*"), items.items.map { (it.blocks.single() as MarkdownNode.Paragraph).text.plain })
        val paragraph = assertIs<MarkdownNode.Paragraph>(MarkdownBlocks.parse("a **b\nc** d").single())
        assertFalse(emphasised(paragraph.text))
        assertEquals("a **b\nc** d", paragraph.text.plain)
    }

    @Test fun headingAnchorsAndClosingHashesAreRemoved() {
        val heading = assertIs<MarkdownNode.Heading>(MarkdownBlocks.parse("## Ship the **plan** {#ship-plan} ##").single())
        assertEquals("Ship the plan", heading.text.plain)
        assertEquals("ship-plan", heading.anchor)
        assertEquals(2, heading.level)
    }

    @Test fun paragraphsListsAndQuotesRemainDistinct() {
        val blocks = MarkdownBlocks.parse("A paragraph\ncontinues here\n\n- First\n- Second\n\n> Evidence\nlazy line")
        assertEquals(3, blocks.size)
        assertEquals("A paragraph\ncontinues here", assertIs<MarkdownNode.Paragraph>(blocks[0]).text.plain)
        val list = assertIs<MarkdownNode.Items>(blocks[1])
        assertNull(list.start)
        assertEquals(listOf("First", "Second"), list.items.map { (it.blocks.single() as MarkdownNode.Paragraph).text.plain })
        val quote = assertIs<MarkdownNode.Quote>(blocks[2])
        assertEquals("Evidence\nlazy line", assertIs<MarkdownNode.Paragraph>(quote.blocks.single()).text.plain)
    }

    @Test fun nestedListsAndTasksKeepTheirShape() {
        val list = assertIs<MarkdownNode.Items>(MarkdownBlocks.parse("3. [x] Done\n4. [ ] Open\n   - nested *one*\n\n   later").single())
        assertEquals(3, list.start)
        assertEquals(listOf(true, false), list.items.map { it.checked })
        val open = list.items[1].blocks
        assertEquals("Open", assertIs<MarkdownNode.Paragraph>(open[0]).text.plain)
        val nested = assertIs<MarkdownNode.Items>(open[1])
        assertIs<MarkdownInline.Emphasis>((nested.items.single().blocks.single() as MarkdownNode.Paragraph).text.last())
        assertEquals("later", assertIs<MarkdownNode.Paragraph>(open[2]).text.plain)
    }

    @Test fun sourceMarksFollowTheParsedSpans() {
        val marks = mutableListOf<Triple<Int, Int, MarkdownMark>>()
        MarkdownInlines.marks("- **a `b`** [l](https://x.dev) \\*", 2) { start, end, mark -> marks += Triple(start, end, mark) }
        assertEquals(listOf(
            Triple(2, 11, MarkdownMark.Emphasis),
            Triple(6, 9, MarkdownMark.Code),
            Triple(12, 30, MarkdownMark.Link),
            Triple(31, 33, MarkdownMark.Escape),
        ), marks)
    }
}
