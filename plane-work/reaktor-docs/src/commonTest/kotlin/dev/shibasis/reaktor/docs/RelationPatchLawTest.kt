package dev.shibasis.reaktor.docs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RelationPatchLawTest {
    private val samplePlanDoc = """
        ---
        # Top authored comment must never be lost
        title: Delivery Plan
        reaktor_graph:
          version: 1
          # Port comment preserved verbatim
          ports:
            - {id: page, anchor: '', profile: document}
            - {id: store, anchor: store-sec, profile: component}
            - {id: api, anchor: api-sec, profile: component}
            - {id: verify, anchor: verify-sec, profile: check}
          # Relations header comment
          relations:
            - {id: api-after-store, kind: requires, from: api, to: delivery#store}
            # Comment between relation entries stays intact
            - {id: store-ref, kind: references, from: store, to: delivery#verify}
        owner_note: keep-me # inline comment
        ---
        # Delivery Plan

        ## Store {#store-sec}
        Store body.

        ## API {#api-sec}
        API body.

        ## Verify {#verify-sec}
        Verify body.
    """.trimIndent() + "\n"

    @Test
    fun addReplaceRemoveSatisfyCommutationLawAndPreserveCommentsAndUntouchedBytes() {
        val addRel = GraphRelation.Binary(
            "verify-after-api",
            RelationKind.Requires,
            "verify",
            Endpoint("delivery", "api"),
        )
        val replaceRel = GraphRelation.Binary(
            "store-ref",
            RelationKind.Explains,
            "store",
            Endpoint("delivery", "api"),
        )
        val patches = listOf(
            RelationPatch.Add(addRel),
            RelationPatch.Replace(replaceRel),
            RelationPatch.Remove("api-after-store"),
            RelationPatch.Remove("store-ref"),
            RelationPatch.Remove("verify-after-api"),
        )
        var current = samplePlanDoc
        for (patch in patches) {
            val beforeDoc = MarkdownDocs.parse(current).value!!
            val beforeGraph = MarkdownDocs.graph(beforeDoc, "delivery", DocsProfile.PlanDag).value!!
            val beforeRelSpan = beforeDoc.map.relations!!
            val prefixBefore = current.substring(0, beforeRelSpan.start)
            val suffixBefore = current.substring(beforeRelSpan.end)

            val written = assertIs<Written.Changed>(
                RelationPatches.apply(patch, current, "delivery", DocsProfile.PlanDag),
            )
            val afterDoc = MarkdownDocs.parse(written.markdown).value!!
            val afterGraph = MarkdownDocs.graph(afterDoc, "delivery", DocsProfile.PlanDag).value!!
            assertEquals(RelationPatches.apply(patch, beforeGraph), afterGraph)
            assertTrue(written.markdown.startsWith(prefixBefore), "Bytes before relations span changed")
            assertTrue(written.markdown.endsWith(suffixBefore), "Bytes after relations span changed")
            assertTrue("# Top authored comment must never be lost" in written.markdown)
            assertTrue("# Port comment preserved verbatim" in written.markdown)
            assertTrue("# Relations header comment" in written.markdown)
            assertTrue("owner_note: keep-me # inline comment" in written.markdown)
            current = written.markdown
        }
        assertTrue("relations: []" in current)
    }

    @Test
    fun addIsIdempotentWhileConflictingAddUnknownReplaceAndUnknownRemoveRefuse() {
        val newRel = GraphRelation.Binary(
            "verify-after-api",
            RelationKind.Requires,
            "verify",
            Endpoint("delivery", "api"),
        )
        val firstAdd = assertIs<Written.Changed>(applyPlanPatch(RelationPatch.Add(newRel), samplePlanDoc))
        assertEquals(Written.Unchanged, applyPlanPatch(RelationPatch.Add(newRel), firstAdd.markdown))

        val conflict = GraphRelation.Binary(
            "api-after-store",
            RelationKind.Explains,
            "api",
            Endpoint("delivery", "verify"),
        )
        assertIs<Written.Refused>(applyPlanPatch(RelationPatch.Add(conflict), samplePlanDoc))

        val missing = GraphRelation.Binary(
            "does-not-exist",
            RelationKind.Requires,
            "verify",
            Endpoint("delivery", "api"),
        )
        assertIs<Written.Refused>(applyPlanPatch(RelationPatch.Replace(missing), samplePlanDoc))

        val firstRem = assertIs<Written.Changed>(
            applyPlanPatch(RelationPatch.Remove("verify-after-api"), firstAdd.markdown),
        )
        assertIs<Written.Refused>(applyPlanPatch(RelationPatch.Remove("verify-after-api"), firstRem.markdown))
        assertIs<Written.Refused>(applyPlanPatch(RelationPatch.Remove("nonexistent"), samplePlanDoc))
    }

    private fun applyPlanPatch(patch: RelationPatch, markdown: String): Written =
        RelationPatches.apply(patch, markdown, "delivery", DocsProfile.PlanDag)

    @Test
    fun blockStyleMultilineRelationsSupportAddReplaceRemoveAndPreserveComments() {
        val blockDoc = """
            ---
            reaktor_graph:
              version: 1
              ports:
                - {id: a, anchor: a, profile: task}
                - {id: b, anchor: b, profile: task}
                - {id: c, anchor: c, profile: task}
              relations: # keep header comment
                # keep item comment
                - id: b-after-a
                  kind: requires
                  from: b
                  to: plan#a
            ---
            ## A {#a}
            ## B {#b}
            ## C {#c}
        """.trimIndent() + "\n"
        val replacedRel = GraphRelation.Binary("b-after-a", RelationKind.Explains, "b", Endpoint("plan", "a"))
        val replaced = assertIs<Written.Changed>(
            RelationPatches.apply(RelationPatch.Replace(replacedRel), blockDoc, "plan", DocsProfile.PlanDag),
        )
        val addedRel = RelationPatches.connectRelation(from = "b", to = "c", documentId = "plan")
        val added = assertIs<Written.Changed>(
            RelationPatches.apply(RelationPatch.Add(addedRel), replaced.markdown, "plan", DocsProfile.PlanDag),
        )
        val remAdded = assertIs<Written.Changed>(
            RelationPatches.apply(RelationPatch.Remove(addedRel.id), added.markdown, "plan", DocsProfile.PlanDag),
        )
        val remLast = assertIs<Written.Changed>(
            RelationPatches.apply(RelationPatch.Remove("b-after-a"), remAdded.markdown, "plan", DocsProfile.PlanDag),
        )
        val directLast = assertIs<Written.Changed>(
            RelationPatches.apply(RelationPatch.Remove("b-after-a"), blockDoc, "plan", DocsProfile.PlanDag),
        )
        for (md in listOf(remLast.markdown, directLast.markdown)) {
            assertTrue("relations: []" in md)
            assertTrue("# keep header comment" in md)
            assertTrue("# keep item comment" in md)
            val parsed = MarkdownDocs.graph(MarkdownDocs.parse(md).value!!, "plan", DocsProfile.PlanDag).value!!
            assertEquals(emptyList(), parsed.relations)
        }
    }

    @Test
    fun handlesFlowRelationsLineCrlfAndMissingRelationsKey() {
        val flowCrlf = listOf(
            "---",
            "# Keep CRLF",
            "reaktor_graph:",
            "  version: 1",
            "  ports:",
            "    - {id: a, anchor: a, profile: task}",
            "    - {id: b, anchor: b, profile: task}",
            "  relations: [] # keep inline",
            "---",
            "## A {#a}",
            "## B {#b}",
            "",
        ).joinToString("\r\n")
        val rel = RelationPatches.connectRelation(from = "a", to = "b", documentId = "plan")
        val added = assertIs<Written.Changed>(
            RelationPatches.apply(RelationPatch.Add(rel), flowCrlf, "plan", DocsProfile.PlanDag),
        )
        assertTrue("\r\n" in added.markdown)
        assertTrue("# keep inline" in added.markdown)
        val doc = MarkdownDocs.parse(added.markdown).value!!
        val parsedGraph = MarkdownDocs.graph(doc, "plan", DocsProfile.PlanDag).value!!
        assertEquals(listOf(rel), parsedGraph.relations)

        val noRelations = """
            ---
            reaktor_graph:
              version: 1
              ports:
                - {id: a, anchor: a, profile: task}
                - {id: b, anchor: b, profile: task}
            ---
            ## A {#a}
            ## B {#b}
        """.trimIndent() + "\n"
        val inserted = RelationPatches.apply(RelationPatch.Add(rel), noRelations, "plan", DocsProfile.PlanDag)
        assertIs<Written.Refused>(inserted)
    }

    @Test
    fun dagConnectRoundTripMapsWaitDependencyAndRefusesInvalidRelations() {
        val rel = RelationPatches.connectRelation(from = "store", to = "verify", documentId = "delivery")
        assertEquals("verify-after-store", rel.id)
        assertEquals(RelationKind.Requires, rel.kind)
        assertEquals("verify", rel.from)
        assertEquals(Endpoint("delivery", "store"), rel.to)

        val longId = RelationPatches.connectRelationId("very-long-upstream-item-name", "very-long-downstream-item-name")
        assertTrue(DocsGrammar.validKey(longId))
        assertTrue(longId.startsWith("after-"))

        val written = assertIs<Written.Changed>(
            RelationPatches.apply(RelationPatch.Add(rel), samplePlanDoc, "delivery", DocsProfile.PlanDag),
        )
        val afterDoc = MarkdownDocs.parse(written.markdown).value!!
        val after = MarkdownDocs.graph(afterDoc, "delivery", DocsProfile.PlanDag).value!!
        assertTrue(rel in after.relations)

        val invalid = GraphRelation.Binary(
            "bad-link",
            RelationKind.Requires,
            "missing-port",
            Endpoint("delivery", "store"),
        )
        assertIs<Written.Refused>(
            RelationPatches.apply(RelationPatch.Add(invalid), samplePlanDoc, "delivery", DocsProfile.PlanDag),
        )

        val hyper = GraphRelation.Hyper(
            "multi",
            RelationKind.Explains,
            listOf(Participant(null, "store", "source"), Participant("delivery", "api", "target")),
        )
        assertIs<Written.Refused>(
            RelationPatches.apply(RelationPatch.Add(hyper), samplePlanDoc, "delivery", DocsProfile.PlanDag),
        )
        val siteChanged = assertIs<Written.Changed>(
            RelationPatches.apply(RelationPatch.Add(hyper), samplePlanDoc, "delivery", DocsProfile.Site),
        )
        val siteDoc = MarkdownDocs.parse(siteChanged.markdown).value!!
        val siteAfter = MarkdownDocs.graph(siteDoc, "delivery", DocsProfile.Site).value!!
        assertTrue(hyper in siteAfter.relations)
    }
}
