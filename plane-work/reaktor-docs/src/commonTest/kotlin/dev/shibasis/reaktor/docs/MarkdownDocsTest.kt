package dev.shibasis.reaktor.docs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class MarkdownDocsTest {
    @Test
    fun parsesUnifiedAnchorGrammarTracksFencesAndDropsDuplicateAnchors() {
        val md = """
            ---
            ## Ignored {#yaml}
            ---
            # Launch plan
            ## API v2 {#api.v2:core_1}
            ```markdown
            ## Inside backtick fence {#hidden-1}
            ```
            ~~~yaml
            ## Inside tilde fence {#hidden-2}
            ~~~
            ### Dup one {#dup}
            ### Dup two {#dup}
            ## Verify {#verify}
            Check output.
        """.trimIndent()
        val parsed = MarkdownDocs.parse(md)
        assertTrue(parsed.ok, parsed.problems.joinToString())
        val doc = parsed.value!!
        assertEquals(setOf("api.v2:core_1", "verify"), doc.anchors.keys)
        assertEquals(setOf("dup"), doc.duplicateAnchors)
        assertNull(doc.section("dup"))
        assertNull(doc.section("hidden-1"))
        assertNull(doc.section("hidden-2"))
        val apiSec = doc.section("api.v2:core_1")!!
        assertTrue(apiSec.blocks.filterIsInstance<Block.Fence>().size == 2)
        assertTrue(doc.section("verify")!!.rawMarkdown.startsWith("## Verify\n"))
        assertEquals("Check output.", doc.section("verify")!!.body)
        assertEquals("api.v2:core_1", MarkdownDocs.heading("## API v2 {#api.v2:core_1}")?.anchor)
        assertNull(MarkdownDocs.heading("## Plain heading")?.anchor)
    }

    @Test
    fun rejectsUnclosedFrontmatterDuplicateKeysAliasesTagsAndDeepNesting() {
        assertFalse(MarkdownDocs.parse("---\ntitle: Unclosed\n## Sec {#sec}").ok)
        val hostile = listOf(
            "reaktor_graph: {}\nreaktor_graph: {}",
            "defaults: &items []\nreaktor_graph: {version: 1, ports: *items, relations: []}",
            "reaktor_graph: ${"[".repeat(30)}0${"]".repeat(30)}",
            "reaktor_graph: !!java.net.URL [https://example.com]",
            "reaktor_graph: [",
        )
        for (fm in hostile) {
            val res = MarkdownDocs.graphFromFrontmatter(fm, emptySet(), "doc", DocsProfile.PlanDag)
            assertFalse(res.ok, "Hostile YAML must fail: $fm")
            assertTrue(res.value?.declared == true)
        }
        val huge = "reaktor_graph: {}\n#${"x".repeat(DocsGrammar.MAX_BYTES + 16)}"
        val hugeRead = MarkdownDocs.graphFromFrontmatter(huge, emptySet(), "doc", DocsProfile.PlanDag)
        assertFalse(hugeRead.ok)
        assertTrue(hugeRead.value?.declared == true)
    }

    @Test
    fun enforcesPlanDagVsSiteProfilesAndHyperedgeRules() {
        val siteDoc = """
            ---
            reaktor_graph:
              version: 1
              ports:
                - {id: Legacy_Port, anchor: intro, profile: section}
                - {id: page, anchor: '', profile: document}
              relations:
                - id: ctx
                  kind: explains
                  participants:
                    - {port: page, role: explanation}
                    - {document: b, port: page, role: subject, ordinal: 0}
                    - {document: c, port: topic, role: subject, ordinal: 1}
            ---
            ## Intro {#intro}
            Body.
        """.trimIndent()
        val parsed = MarkdownDocs.parse(siteDoc).value!!
        val siteGraph = MarkdownDocs.graph(parsed, "a", DocsProfile.Site)
        assertTrue(siteGraph.ok, siteGraph.errors.joinToString())
        assertTrue(siteGraph.warnings.any { "Legacy_Port" in it.path || "matching" in it.message })
        val hyper = siteGraph.value!!.relations.single() as GraphRelation.Hyper
        assertEquals(3, hyper.participants.size)

        val planGraph = MarkdownDocs.graph(parsed, "a", DocsProfile.PlanDag)
        assertFalse(planGraph.ok)
        assertTrue(planGraph.errors.any { "DAG item key" in it.message })
        assertTrue(planGraph.errors.any { "participants" in it.message })

        val docRelationsFm = "doc_relations: []\nreaktor_graph: {version: 1, ports: [], relations: []}"
        val siteDocRel = MarkdownDocs.graphFromFrontmatter(docRelationsFm, emptySet(), "a", DocsProfile.Site)
        assertFalse(siteDocRel.ok)
        assertTrue(siteDocRel.errors.any { "doc_relations" in it.message })
    }

    @Test
    fun corpusValidatesAllEndpointsAndBlocksPublicToPrivateDisclosures() {
        val publicDecl = GraphDeclaration(
            ports = listOf(GraphPort("page", "", "document")),
            relations = listOf(
                GraphRelation.Binary("leak", RelationKind.References, "page", Endpoint("private/secret", "page")),
                GraphRelation.Binary("missing", RelationKind.Requires, "page", Endpoint("ghost", "node")),
            ),
            declared = true,
        )
        val privateDecl = GraphDeclaration(
            ports = listOf(GraphPort("page", "", "document")),
            relations = listOf(
                GraphRelation.Binary("ok-ref", RelationKind.References, "page", Endpoint("public-doc", "page")),
            ),
            declared = true,
        )
        val problems = DocsCorpus.validate(mapOf("public-doc" to publicDecl, "private/secret" to privateDecl))
        assertTrue(problems.any { "public relationship targets private content" in it.message })
        assertTrue(problems.any { "unknown graph endpoint ghost#node" in it.message })

        val cleanPublic = publicDecl.copy(relations = emptyList())
        val okProblems = DocsCorpus.validate(mapOf("public-doc" to cleanPublic, "private/secret" to privateDecl))
        assertEquals(emptyList(), okProblems)
        assertNotNull(Endpoint.parse("public-doc#page"))
    }

    @Test
    fun headingParserHandlesPathologicalSpacesInLinearTime() {
        val spaces = " ".repeat(20_000)
        val start = TimeSource.Monotonic.markNow()
        val plain = MarkdownDocs.heading("# $spaces" + "x")
        val badAnchor = MarkdownDocs.heading("# $spaces" + "x {#not valid}")
        val elapsed = start.elapsedNow()
        assertTrue(elapsed < 500.milliseconds, "Heading parse took $elapsed")
        assertEquals(1, plain?.level)
        assertEquals("x", plain?.title)
        assertNull(plain?.anchor)
        assertNull(badAnchor?.anchor)
        assertEquals("C#", MarkdownDocs.heading("# C#")?.title)
        assertNull(MarkdownDocs.heading("#   "))
    }

    @Test
    fun unclosedFlowYamlFailsInLinearTimeWithoutQuadraticRescan() {
        val payload = "reaktor_graph: [\n" + "x\n".repeat(10_000)
        val start = TimeSource.Monotonic.markNow()
        val res = MarkdownDocs.graphFromFrontmatter(payload, emptySet(), "doc", DocsProfile.PlanDag)
        val elapsed = start.elapsedNow()
        assertFalse(res.ok)
        assertTrue(elapsed < 500.milliseconds, "Unclosed flow YAML parse took $elapsed")
    }

    @Test
    fun quoteHeaderAndGraphMentionScannersStayLinearOnHostileWhitespace() {
        val hostileQuote = "## Notes {#notes}\n> [!quote] source:x" + " ".repeat(5_000) + "\u2028y\n> Verbatim.\n"
        val quoteStart = TimeSource.Monotonic.markNow()
        val parsed = MarkdownDocs.parse(hostileQuote)
        val quoteElapsed = quoteStart.elapsedNow()
        assertTrue(parsed.ok, parsed.problems.joinToString())
        assertTrue(quoteElapsed < 250.milliseconds, "Quote header parse took $quoteElapsed")
        val quote = Zones.quotes(parsed.value!!).single()
        assertEquals("source:x", quote.source)
        assertEquals("\u2028y", quote.locator)

        val hostileNewlines = "a: 1" + "\n".repeat(3_000) + "b: 2"
        val graphStart = TimeSource.Monotonic.markNow()
        val graphRead = MarkdownDocs.graphFromFrontmatter(hostileNewlines, emptySet(), "doc", DocsProfile.PlanDag)
        val graphElapsed = graphStart.elapsedNow()
        assertTrue(graphRead.ok, graphRead.errors.joinToString())
        assertFalse(graphRead.value!!.declared)
        assertTrue(graphElapsed < 250.milliseconds, "Graph mention scan took $graphElapsed")
    }

    @Test
    fun frontmatterHandlesApostrophesWrappedPlainLinesAndUnrelatedLegacyDocs() {
        val fm = """
            title: Don't # draft comment
            tags: [Bob's, release]
            summary: line one
              line two
            reaktor_graph:
              version: 1
              ports: [{id: a, anchor: a, profile: task}]
              relations: []
        """.trimIndent()
        val parsed = assertIs<YamlParseResult.Parsed>(FrontmatterYaml.parse(fm))
        val root = assertIs<YamlNode.Mapping>(parsed.root)
        assertEquals(YamlNode.Text("Don't"), root.entries["title"])
        assertEquals(
            YamlNode.Sequence(listOf(YamlNode.Text("Bob's"), YamlNode.Text("release"))),
            root.entries["tags"],
        )
        assertEquals(YamlNode.Text("line one line two"), root.entries["summary"])

        val graphRead = MarkdownDocs.graphFromFrontmatter(fm, setOf("a"), "doc", DocsProfile.PlanDag)
        assertTrue(graphRead.ok, graphRead.errors.joinToString())

        val badIndent = "reaktor_graph:\n  version: 1\n    stray_key: 2"
        assertFalse(MarkdownDocs.graphFromFrontmatter(badIndent, emptySet(), "doc", DocsProfile.PlanDag).ok)

        val unrelatedBroken = "title: [unclosed legacy frontmatter"
        val planRead = MarkdownDocs.graphFromFrontmatter(unrelatedBroken, emptySet(), "doc", DocsProfile.PlanDag)
        assertTrue(planRead.ok)
        assertFalse(planRead.value!!.declared)
        val siteRead = MarkdownDocs.graphFromFrontmatter(unrelatedBroken, emptySet(), "doc", DocsProfile.Site)
        assertFalse(siteRead.ok)
    }
}
