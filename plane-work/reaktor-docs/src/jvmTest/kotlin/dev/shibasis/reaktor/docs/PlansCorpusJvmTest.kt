package dev.shibasis.reaktor.docs

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlansCorpusJvmTest {
    private val bundledPlans = listOf(
        "embedded-delivery" to """
            ---
            title: Delivery Plan
            tags: [Bob's, release]
            reaktor_graph:
              version: 1
              ports:
                - {id: page, anchor: '', profile: document}
                - {id: api, anchor: api-design, profile: component}
                - {id: proof, anchor: verification, profile: check}
              relations:
                - id: proof-after-api
                  kind: requires
                  from: proof
                  to: embedded-delivery#api
            ---
            # Delivery Plan

            ## API design {#api-design}
            Core API contract.

            ## Verification {#verification}
            Verification suite.
        """.trimIndent() + "\n",
        "embedded-legacy" to """
            ---
            title: Legacy Plan
            summary: Don't break legacy docs # inline comment
            ---
            # Legacy

            ## Build {#build}
            Build steps.
        """.trimIndent() + "\n",
    )

    @Test
    fun parsesAndValidatesBundledAndRepositoryPlansNonVacuously() {
        var validatedCount = 0
        for ((name, content) in bundledPlans) {
            verifyPlanDocument(name, content, validateGraph = true)
            validatedCount += 1
        }
        val plansDir = locatePlansDir()
        if (plansDir != null) {
            val files = Files.list(plansDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".md") }
                    .sorted()
                    .toList()
            }
            for (file in files) {
                val docId = file.fileName.toString().removeSuffix(".md")
                verifyPlanDocument(docId, Files.readString(file), validateGraph = false)
                validatedCount += 1
            }
        }
        assertTrue(validatedCount >= bundledPlans.size)
    }

    private fun verifyPlanDocument(docId: String, content: String, validateGraph: Boolean) {
        val parsed = MarkdownDocs.parse(content)
        assertTrue(parsed.ok, "Failed parsing $docId: ${parsed.problems}")
        val doc = assertNotNull(parsed.value)
        if (validateGraph) {
            val graphRead = MarkdownDocs.graph(doc, docId, DocsProfile.PlanDag)
            assertTrue(graphRead.ok, "Failed graph validation on $docId: ${graphRead.errors}")
        }
        for (anchor in doc.anchors.keys) {
            val digest = assertNotNull(SectionPatches.digest(doc, anchor))
            assertEquals(64, digest.length)
            assertEquals(
                Written.Unchanged,
                SectionPatches.apply(
                    SectionPatch.ReplaceBody(anchor, doc.section(anchor)!!.body, digest, PatchAuthor.Human),
                    content,
                ),
            )
        }
        if (docId == "embedded-delivery") {
            val rel = RelationPatches.connectRelation(from = "proof", to = "api", documentId = docId)
            val written = RelationPatches.apply(RelationPatch.Add(rel), content, docId, DocsProfile.PlanDag)
            assertIs<Written.Changed>(written)
        }
    }

    private fun locatePlansDir(): Path? {
        var dir: Path? = Path.of("").toAbsolutePath().normalize()
        repeat(10) {
            val candidate = dir?.resolve("plans")
            if (candidate != null && hasMarkdownFiles(candidate)) return candidate
            dir = dir?.parent
        }
        return null
    }

    private fun hasMarkdownFiles(dir: Path): Boolean {
        if (!Files.isDirectory(dir)) return false
        return Files.list(dir).use { stream ->
            stream.anyMatch { Files.isRegularFile(it) && it.fileName.toString().endsWith(".md") }
        }
    }
}
