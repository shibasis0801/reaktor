package dev.shibasis.reaktor.conductor.rules

import dev.shibasis.reaktor.conductor.memory.MemoryFact
import dev.shibasis.reaktor.conductor.memory.MemoryKind
import dev.shibasis.reaktor.conductor.memory.MemoryProvenance
import dev.shibasis.reaktor.conductor.memory.MemoryReviewState
import dev.shibasis.reaktor.conductor.memory.MemoryScope
import dev.shibasis.reaktor.conductor.memory.MemoryScopeKind
import dev.shibasis.reaktor.conductor.memory.MemoryStatus
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VendorRulesExporterTest {
    private val recorded = 1_765_390_000_000L

    private fun rule(hexChar: Char, title: String) = MemoryFact(
        id = hexChar.toString().repeat(64),
        scope = MemoryScope(MemoryScopeKind.Repository, "reaktor"),
        kind = MemoryKind.Decision,
        title = title,
        text = "$title is the rule",
        links = emptyList(),
        provenance = listOf(MemoryProvenance("agent:codex", source = "verify:jvmTest", sourceDate = recorded)),
        status = MemoryStatus.Kept,
        revision = 2,
        recordedAt = recorded,
        updatedAt = recorded,
        reviewedBy = BoardActor(BoardActorKind.Person, "maintainer"),
        reviewState = MemoryReviewState.Promoted,
    )

    private fun compile(vararg facts: MemoryFact) =
        assertIs<RuleCompileOutcome.Compiled>(VendorRulesCompiler.compile(facts.toList(), asOfMillis = recorded))

    private fun inTemp(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("vendor-rules")
        try {
            block(root)
        } finally {
            root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun writesEveryTargetKeepsManualTextAndReDerivesByteForByte() = inTemp { root ->
        Files.writeString(root.resolve("AGENTS.md"), "# Manual agents guide\n")
        val compiled = compile(rule('a', "Use actors"))
        val exporter = VendorRulesExporter(root)

        val first = exporter.write(compiled)
        assertEquals(VendorRuleTarget.entries, first.written)
        assertEquals(compiled.manifest, first.manifest)
        assertTrue(exporter.drift(compiled).isEmpty())

        val agents = Files.readString(root.resolve("AGENTS.md"))
        assertTrue(agents.startsWith("# Manual agents guide\n"))
        assertTrue("Use actors" in agents)
        val gemini = Files.readString(root.resolve(".gemini/rules/reaktor-memory.md"))
        assertTrue(gemini.startsWith("---\nscope: workspace\n"))
        val snapshot = VendorRuleTarget.entries.map { Files.readString(root.resolve(it.relativePath)) }

        val second = exporter.write(compile(rule('a', "Use actors")))
        assertTrue(second.written.isEmpty())
        assertEquals(VendorRuleTarget.entries, second.unchanged)
        assertEquals(snapshot, VendorRuleTarget.entries.map { Files.readString(root.resolve(it.relativePath)) })

        val claude = root.resolve("CLAUDE.md")
        Files.writeString(claude, Files.readString(claude).replace("actors", "locks"))
        assertEquals(listOf(VendorRuleTarget.ClaudeMd), exporter.drift(compiled))

        val next = compile(rule('a', "Use actors"), rule('b', "Keep lines short"))
        assertEquals(VendorRuleTarget.entries, exporter.drift(next))
        exporter.write(next)
        assertTrue(exporter.drift(next).isEmpty())
        assertTrue(Files.readString(root.resolve("AGENTS.md")).startsWith("# Manual agents guide\n"))
    }

    @Test
    fun refusesSymlinkedTargets() = inTemp { root ->
        val outside = Files.createTempDirectory("vendor-rules-outside")
        try {
            Files.createSymbolicLink(root.resolve("CLAUDE.md"), outside.resolve("CLAUDE.md"))
            val compiled = compile(rule('a', "Use actors"))
            assertFailsWith<IllegalArgumentException> { VendorRulesExporter(root).write(compiled) }
            assertTrue(Files.notExists(outside.resolve("CLAUDE.md")))
        } finally {
            outside.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
