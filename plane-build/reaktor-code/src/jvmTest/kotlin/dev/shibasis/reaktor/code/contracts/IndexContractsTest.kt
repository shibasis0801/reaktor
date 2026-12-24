package dev.shibasis.reaktor.code.contracts

import dev.shibasis.reaktor.code.CodeEvidence
import dev.shibasis.reaktor.code.CodeIndexLimits
import dev.shibasis.reaktor.code.CodeIndexRequest
import dev.shibasis.reaktor.code.CodeIndexResponse
import dev.shibasis.reaktor.code.CodePosition
import dev.shibasis.reaktor.code.CodeSemanticIndex
import dev.shibasis.reaktor.code.CodeSpan
import dev.shibasis.reaktor.code.CodeTextEdit
import dev.shibasis.reaktor.code.CodeWorkspace
import dev.shibasis.reaktor.code.EvidenceTier
import dev.shibasis.reaktor.code.IndexLayerDescriptor
import dev.shibasis.reaktor.code.IndexStorageLayout
import dev.shibasis.reaktor.code.LayerKey
import dev.shibasis.reaktor.code.LayerKeyInput
import dev.shibasis.reaktor.code.MemorySymbolLayer
import dev.shibasis.reaktor.code.StackedCodeIndex
import dev.shibasis.reaktor.code.StackedSymbolLookup
import dev.shibasis.reaktor.code.SymbolEntry
import dev.shibasis.reaktor.code.SymbolKey
import dev.shibasis.reaktor.code.sha256Hex
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IndexContractsTest {

    @Test
    fun evidenceTierOrdersStrictlyAndRefusesParsedForPlanning() {
        assertTrue(EvidenceTier.Parsed < EvidenceTier.Resolved)
        assertTrue(EvidenceTier.Resolved < EvidenceTier.Compiled)
        assertFalse(EvidenceTier.Parsed.qualifiedForPlanning)
        assertTrue(EvidenceTier.Resolved.qualifiedForPlanning)
        assertTrue(EvidenceTier.Compiled.qualifiedForPlanning)

        val dir = Files.createTempDirectory("reaktor-code-evidence-")
        try {
            val file = dir.resolve("Sample.kt")
            Files.writeString(file, "val answer = 41\n")
            val workspace = CodeWorkspace(dir)
            val doc = workspace.read("Sample.kt")

            val parsedEvidence = CodeEvidence(
                tier = EvidenceTier.Parsed,
                provider = "kotlin-psi",
                candidateDigest = doc.digest,
            )
            assertFailsWith<IllegalArgumentException> {
                workspace.planQualifiedEdit("Sample.kt", "41", "42", parsedEvidence)
            }
            val edit = CodeTextEdit("Sample.kt", CodeSpan(CodePosition(0, 13), CodePosition(0, 15)), "42")
            assertFailsWith<IllegalArgumentException> {
                workspace.planQualifiedChange(
                    recipe = "rename-v1",
                    edits = listOf(edit),
                    evidence = parsedEvidence,
                    expectedCandidateDigest = doc.digest,
                )
            }

            val resolvedEvidence = CodeEvidence(
                tier = EvidenceTier.Resolved,
                provider = "kotlin-analysis-api/2.5.0",
                candidateDigest = doc.digest,
            )
            val plan = workspace.planQualifiedEdit("Sample.kt", "41", "42", resolvedEvidence)
            assertEquals(resolvedEvidence.sealTag(), plan.evidence)
            val applied = workspace.apply(plan, plan.fingerprint)
            assertEquals("val answer = 42\n", applied.text)

            val staleDigest = sha256Hex("stale-version")
            val staleEvidence = resolvedEvidence.copy(candidateDigest = staleDigest)
            assertFailsWith<IllegalArgumentException> {
                workspace.planQualifiedEdit("Sample.kt", "42", "43", staleEvidence)
            }
        } finally {
            dir.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun abiKeyedLayerKeyKeepsBodyEditsLocalAndCascadesAbiChanges() {
        val toolchain = sha256Hex("kotlin/2.5.0+jdk25")
        val upstreamV1 = LayerKey.computeModuleAbiDigest(
            moduleId = "reaktor-core",
            exportedSignatures = listOf("fun alpha(x: Int): String", "interface Clock { fun nowMillis(): Long }"),
        )
        val upstreamBodyEdit = LayerKey.computeModuleAbiDigest(
            moduleId = "reaktor-core",
            exportedSignatures = listOf("interface Clock { fun nowMillis(): Long }", "fun alpha(x: Int): String"),
        )
        val upstreamAbiBreak = LayerKey.computeModuleAbiDigest(
            moduleId = "reaktor-core",
            exportedSignatures = listOf("fun alpha(x: Long): String", "interface Clock { fun nowMillis(): Long }"),
        )
        assertEquals(upstreamV1, upstreamBodyEdit)
        assertNotEquals(upstreamV1, upstreamAbiBreak)

        val sourcesAb = mapOf("a.kt" to sha256Hex("a"), "b.kt" to sha256Hex("b"))
        val sourcesBa = mapOf("b.kt" to sha256Hex("b"), "a.kt" to sha256Hex("a"))
        val downstreamA = layerFor(toolchain, sourcesBa, listOf(upstreamV1))
        val downstreamReordered = layerFor(toolchain, sourcesAb, listOf(upstreamBodyEdit))
        val downstreamAfterBreak = layerFor(toolchain, sourcesAb, listOf(upstreamAbiBreak))
        assertEquals(downstreamA, downstreamReordered)
        assertNotEquals(downstreamA, downstreamAfterBreak)
    }

    private fun layerFor(toolchain: String, sources: Map<String, String>, abis: List<String>): LayerKey =
        LayerKey.compute(
            LayerKeyInput(
                provider = "kotlin-analysis-api/2.5.0",
                toolchainDigest = toolchain,
                platformFamily = "jvm",
                target = ":reaktor-io:jvmMain",
                moduleSpecWithoutSources = "jvmTarget=25;api=2.5",
                sourceDigests = sources,
                upstreamAbiDigests = abis,
            ),
        )

    @Test
    fun symbolKey64AndStackedLookupShadowBaseAndTombstoneDeletedFiles() {
        val addr = "kotlin:dev/shibasis/reaktor/code/CodeWorkspace#read(kotlin.String)@jvmMain"
        val key = SymbolKey.of(addr)
        assertEquals(16, key.toHex().length)
        assertEquals(sha256Hex(addr).take(16), key.toHex())

        val baseLayerKey = sha256Hex("base-layer")
        val overlayLayerKey = sha256Hex("overlay-layer")
        val baseLayer = MemorySymbolLayer(
            layerKey = baseLayerKey,
            tier = EvidenceTier.Compiled,
            entries = listOf(
                entry(addr, "src/A.kt", 1, EvidenceTier.Compiled, baseLayerKey, roles = 1),
                entry(addr, "src/B.kt", 5, EvidenceTier.Compiled, baseLayerKey),
                entry(addr, "src/Deleted.kt", 8, EvidenceTier.Compiled, baseLayerKey),
            ),
        )
        val overlayLayer = MemorySymbolLayer(
            layerKey = overlayLayerKey,
            tier = EvidenceTier.Resolved,
            entries = listOf(
                entry(addr, "src/B.kt", 9, EvidenceTier.Resolved, overlayLayerKey),
            ),
            tombstonedPaths = setOf("src/Deleted.kt"),
        )

        val lookup = StackedSymbolLookup(listOf(overlayLayer, baseLayer))
        val result = lookup.lookupQualified(addr, EvidenceTier.Resolved)
        assertEquals(EvidenceTier.Resolved, result.effectiveTier)
        assertEquals(listOf("src/A.kt", "src/B.kt"), result.entries.map { it.path })
        assertEquals(9, result.entries.first { it.path == "src/B.kt" }.span.start.line)
        assertEquals(listOf(overlayLayerKey, baseLayerKey), result.sourceLayerKeys)

        val parsedKey = sha256Hex("parsed-only")
        val parsedOnly = StackedSymbolLookup(
            listOf(
                MemorySymbolLayer(
                    layerKey = parsedKey,
                    tier = EvidenceTier.Parsed,
                    entries = listOf(entry(addr, "src/A.kt", 1, EvidenceTier.Parsed, parsedKey, roles = 1)),
                ),
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            parsedOnly.lookupQualified(addr, EvidenceTier.Resolved)
        }
    }

    @Test
    fun indexStorageLayoutAndMonorepoScaleExceedSixThousandFiles() {
        val base = Files.createTempDirectory("reaktor-idx-root-")
        try {
            val layout = IndexStorageLayout("ws-reaktor-monorepo", base)
            val key = LayerKey(sha256Hex("layer-6500"))
            val expectedManifest = base.toAbsolutePath().normalize().resolve("ws-reaktor-monorepo/manifest.json")
            assertEquals(expectedManifest, layout.manifestFile)
            assertEquals(layout.layersDir.resolve("${key.hex}.rstruct"), layout.layerFile(key))
            assertEquals(layout.abiDir.resolve("reaktor-core.abi"), layout.abiFile("reaktor-core"))
            assertEquals(layout.overlaysDir.resolve("rev-42.rstruct"), layout.overlayFile("rev-42"))
            assertFailsWith<IllegalArgumentException> { IndexStorageLayout("../escape", base) }
            assertFailsWith<IllegalArgumentException> { layout.abiFile("../evil") }

            assertTrue(CodeIndexLimits.DEFAULT_MAX_FILES > 6_000)
            assertTrue(CodeSemanticIndex.MAX_INDEX_DOCUMENTS > 6_000)

            val fileCount = 6_500
            val sourceDigests = HashMap<String, String>(fileCount)
            val dummyDigest = sha256Hex("file-content")
            for (i in 0 until fileCount) {
                sourceDigests["pkg/File$i.kt"] = dummyDigest
            }
            val computed = LayerKey.compute(
                LayerKeyInput(
                    provider = "kotlin-analysis-api/2.5.0",
                    toolchainDigest = sha256Hex("tc"),
                    platformFamily = "jvm",
                    target = ":monorepo:all",
                    moduleSpecWithoutSources = "jvm=25",
                    sourceDigests = sourceDigests,
                ),
            )
            assertEquals(64, computed.hex.length)

            val json = Json { encodeDefaults = true }
            val evidence = CodeEvidence(EvidenceTier.Compiled, "kotlin-analysis-api/2.5.0", dummyDigest, computed.hex)
            val req: CodeIndexRequest = CodeIndexRequest.QualifyPlan(
                workspaceId = layout.workspaceId,
                candidateDigest = dummyDigest,
                evidence = evidence,
            )
            val serialized = json.encodeToString(CodeIndexRequest.serializer(), req)
            val roundTripped = json.decodeFromString(CodeIndexRequest.serializer(), serialized)
            assertEquals(req, roundTripped)
        } finally {
            base.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun codeIndexServiceHandlesSidecarQueriesAndQualification() = runBlocking {
        val service = StackedCodeIndex(providers = listOf("kotlin-analysis-api/2.5.0", "scip-typescript/0.4"))
        val caps = service.handle(CodeIndexRequest.Capabilities) as CodeIndexResponse.Capabilities
        assertTrue(caps.capabilities.maxFiles >= 262_144)
        assertTrue(caps.capabilities.supportsStackedLayers)

        val digest = sha256Hex("candidate-1")
        val baseKey = sha256Hex("base-compiled")
        val overlayKey = sha256Hex("overlay-resolved")
        val symbol = "kotlin:dev/shibasis/reaktor/code/CodeIndexService#handle"
        mountSampleLayer(
            service,
            "ws-sidecar",
            baseKey,
            EvidenceTier.Compiled,
            digest,
            entry(symbol, "src/Service.kt", 10, EvidenceTier.Compiled, baseKey, roles = 1),
        )
        mountSampleLayer(
            service,
            "ws-sidecar",
            overlayKey,
            EvidenceTier.Resolved,
            digest,
            entry(symbol, "src/Service.kt", 14, EvidenceTier.Resolved, overlayKey, roles = 1),
        )

        val hits = service.handle(
            CodeIndexRequest.QuerySymbol("ws-sidecar", symbol, minimumTier = EvidenceTier.Resolved),
        ) as CodeIndexResponse.SymbolHits
        assertEquals(1, hits.totalHits)
        assertEquals(14, hits.hits.single().startLine)

        val rejected = service.handle(
            CodeIndexRequest.QualifyPlan("ws-sidecar", digest, CodeEvidence(EvidenceTier.Parsed, "kotlin-psi", digest)),
        ) as CodeIndexResponse.Qualification
        assertFalse(rejected.admitted)

        val admitted = service.handle(
            CodeIndexRequest.QualifyPlan(
                workspaceId = "ws-sidecar",
                candidateDigest = digest,
                evidence = CodeEvidence(EvidenceTier.Compiled, "kotlin-analysis-api/2.5.0", digest, baseKey),
            ),
        ) as CodeIndexResponse.Qualification
        assertTrue(admitted.admitted)
    }

    @Test
    fun codeIndexServiceEvictsIdleAndInvalidatesLayers() = runBlocking {
        val service = StackedCodeIndex(providers = listOf("kotlin-analysis-api/2.5.0"))
        val digest = sha256Hex("candidate-2")
        val baseKey = sha256Hex("base-evict")
        val overlayKey = sha256Hex("overlay-evict")
        val symbol = "kotlin:dev/shibasis/reaktor/code/CodeIndexService#evictIdle"
        mountSampleLayer(
            service,
            "ws-evict",
            baseKey,
            EvidenceTier.Compiled,
            digest,
            entry(symbol, "src/Service.kt", 10, EvidenceTier.Compiled, baseKey, roles = 1),
        )
        mountSampleLayer(
            service,
            "ws-evict",
            overlayKey,
            EvidenceTier.Resolved,
            digest,
            entry(symbol, "src/Service.kt", 14, EvidenceTier.Resolved, overlayKey, roles = 1),
        )

        val evicted = service.handle(
            CodeIndexRequest.EvictIdle("ws-evict", keepLayers = 1),
        ) as CodeIndexResponse.Evicted
        assertEquals(1, evicted.removedLayers)
        assertEquals(listOf(overlayKey), service.mountedLayers("ws-evict").map { it.layerKey })

        val invalidated = service.handle(
            CodeIndexRequest.InvalidateLayer("ws-evict", overlayKey),
        ) as CodeIndexResponse.Evicted
        assertEquals(1, invalidated.removedLayers)
        assertTrue(service.mountedLayers("ws-evict").isEmpty())
    }

    private fun mountSampleLayer(
        service: StackedCodeIndex,
        workspaceId: String,
        layerKey: String,
        tier: EvidenceTier,
        digest: String,
        symbolEntry: SymbolEntry,
    ) {
        val descriptor = IndexLayerDescriptor(
            layerKey = layerKey,
            moduleId = "reaktor-code",
            provider = "kotlin-analysis-api/2.5.0",
            tier = tier,
            fileCount = if (tier == EvidenceTier.Compiled) 8_192 else 1,
            abiDigest = sha256Hex("abi-v1"),
            candidateDigest = digest,
        )
        val layer = MemorySymbolLayer(layerKey = layerKey, tier = tier, entries = listOf(symbolEntry))
        service.mountLayer(workspaceId, descriptor, layer)
    }

    private fun entry(
        symbol: String,
        path: String,
        line: Int,
        tier: EvidenceTier,
        layerKey: String,
        roles: Int = 0,
    ): SymbolEntry = SymbolEntry(
        key = SymbolKey.of(symbol),
        symbol = symbol,
        path = path,
        span = CodeSpan(CodePosition(line, 0), CodePosition(line, 4)),
        roles = roles,
        tier = tier,
        layerKey = layerKey,
    )
}
