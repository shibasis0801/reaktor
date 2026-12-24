package dev.shibasis.reaktor.code

import dev.shibasis.reaktor.core.memory.MemoryPressure
import dev.shibasis.reaktor.core.memory.MemoryPressureLevel
import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class CodeSemanticIndexStructTest {

    @Test
    fun k2CompilerPluginSynthesizesRecordsAndKspEmitsFfmViewsForIndexRows() {
        listOf(
            CodeOccRow::class.java,
            CodeSymbolRow::class.java,
            CodePathRow::class.java,
            CodeNameRow::class.java,
            CodeMetaRow::class.java,
        ).forEach { cls ->
            assertTrue(cls.isRecord, "${cls.simpleName} must be synthesized as a real JVM Record by reaktor-compiler-plugin")
            assertEquals<Class<*>>(Record::class.java, cls.superclass)
        }
        assertTrue(CodeOccRowSchema.ROW_SIZE == 48, "Expected 48-byte aligned CodeOccRow, got ${CodeOccRowSchema.ROW_SIZE}")
        assertNotEquals(0L, CodeOccRowSchema.FINGERPRINT)
        assertNotEquals(0L, CodeSymbolRowSchema.FINGERPRINT)
        assertNotEquals(0L, CodePathRowSchema.FINGERPRINT)
        assertNotEquals(0L, CodeNameRowSchema.FINGERPRINT)
        assertNotEquals(0L, CodeMetaRowSchema.FINGERPRINT)
        assertNotEquals(0L, CodeIndexRootLayout.rootFingerprint)
    }

    @Test
    fun frozenMappedStructMatchesJsonParityAcrossTs59AndTs60Fixtures() {
        listOf("index.json", "index-typescript-6.json").forEach { artifactName ->
            fixture(artifactName) { root, code ->
                val jsonIndex = code.index("index.json")
                assertFalse(jsonIndex.isMapped)

                val encoded = jsonIndex.encodeStruct(root)
                val verifyErr = BlockVerifier.verify(encoded)
                assertTrue(verifyErr.ok, "BlockVerifier rejected encoded index ($artifactName): ${verifyErr.code} at ${verifyErr.byteOffset} (${verifyErr.message})")

                val structFile = code.compileStructIndex("index.json", "index.rstruct")
                assertTrue(Files.isRegularFile(structFile))
                assertEquals(encoded.size.toLong(), Files.size(structFile))

                val mappedIndex = code.index("index.rstruct")
                assertTrue(mappedIndex.isMapped)
                assertEquals(encoded.size.toLong(), mappedIndex.mappedByteSize)
                assertSame(mappedIndex, code.index("index.rstruct"), "Repeated loads of identical .rstruct must reuse cached instance")

                // Core metadata & raw collections parity
                assertEquals(jsonIndex.digest, mappedIndex.digest)
                assertEquals(jsonIndex.provider, mappedIndex.provider)
                assertEquals(jsonIndex.compiler, mappedIndex.compiler)
                assertEquals(jsonIndex.target, mappedIndex.target)
                assertEquals(jsonIndex.inputs, mappedIndex.inputs)
                assertEquals(jsonIndex.binaryInputs, mappedIndex.binaryInputs)
                assertEquals(jsonIndex.occurrences, mappedIndex.occurrences)
                assertEquals(jsonIndex.documents.keys, mappedIndex.documents.keys)
                jsonIndex.documents.forEach { (path, doc) ->
                    assertEquals(doc, mappedIndex.documents[path])
                }

                // Symbol name queries
                assertEquals(jsonIndex.symbols("compute"), mappedIndex.symbols("compute"))
                assertEquals(jsonIndex.symbols("compute", "use.ts"), mappedIndex.symbols("compute", "use.ts"))
                assertEquals(jsonIndex.symbols("result"), mappedIndex.symbols("result"))
                assertEquals(jsonIndex.symbols("result", limit = 1), mappedIndex.symbols("result", limit = 1))
                assertEquals(jsonIndex.symbols("computeLonger"), mappedIndex.symbols("computeLonger"))
                assertFailsWith<IllegalArgumentException> { mappedIndex.symbols("compute", "outside.ts") }
                assertFailsWith<IllegalArgumentException> { mappedIndex.investigate("unknown symbol") }

                // Position & identity investigations
                val jsonInvPos = jsonIndex.investigate("use.ts", CodePosition(1, 24))
                val mappedInvPos = mappedIndex.investigate("use.ts", CodePosition(1, 24))
                assertInvestigationParity(jsonInvPos, mappedInvPos)

                val jsonInvLim = jsonIndex.investigate("use.ts", CodePosition(1, 24), limit = 1)
                val mappedInvLim = mappedIndex.investigate("use.ts", CodePosition(1, 24), limit = 1)
                assertInvestigationParity(jsonInvLim, mappedInvLim)

                val computeId = mappedIndex.symbols("compute").candidates.single().identity
                assertInvestigationParity(jsonIndex.investigate(computeId), mappedIndex.investigate(computeId))

                val outerPos = CodePosition(3, 28)
                assertInvestigationParity(jsonIndex.investigate("api.ts", outerPos), mappedIndex.investigate("api.ts", outerPos))

                // Queries & snippets
                listOf("definition", "references", "impact", "graph").forEach { kind ->
                    val jRes = jsonIndex.query("api.ts", CodePosition(0, 18), kind)
                    val mRes = mappedIndex.query("api.ts", CodePosition(0, 18), kind)
                    assertSemanticResultParity(jRes, mRes)
                }
                for (occ in jsonIndex.occurrences) {
                    assertEquals(jsonIndex.snippet(occ), mappedIndex.snippet(occ))
                }

                // Exact GraphShape & surgical sourceGraph parity
                assertEquals(jsonIndex.sourceGraph(jsonInvPos.result), mappedIndex.sourceGraph(mappedInvPos.result))
                assertEquals(jsonIndex.sourceGraph(jsonInvLim.result), mappedIndex.sourceGraph(mappedInvLim.result))
                assertEquals(jsonIndex.graph, mappedIndex.graph)

                // Local rename over mapped .rstruct index
                val renamePlan = code.renameLocal("index.rstruct", "api.ts", CodePosition(3, 28), "computed")
                assertEquals("scip-local-rename-v1", renamePlan.recipe)
                assertEquals(2, renamePlan.replacements)
                assertTrue(renamePlan.after.contains("const computed = value"))
                assertTrue(renamePlan.after.contains("return computed;"))
                assertEquals(renamePlan.after, code.apply(renamePlan, renamePlan.fingerprint).text)
            }
        }
    }

    @Test
    fun mappedIndexPreservesCyclicRelationshipsAndExactSourceGraphPorts() = fixture { root, code ->
        val artifact = Json.parseToJsonElement(Files.readString(root.resolve("index.json"))).jsonObject
        val rawIndex = artifact.getValue("index").jsonObject
        val docs = rawIndex.getValue("documents").jsonArray
        val api = docs.first().jsonObject
        val symbols = api.getValue("symbols").jsonArray
        val addresses = symbols.map { it.jsonObject.getValue("symbol").jsonPrimitive.content }.distinct()
        val compute = addresses.single { it.endsWith("/compute().") }
        val shorthand = addresses.single { it.endsWith("/shorthand().") }
        val updated = JsonArray(symbols.map { raw ->
            val item = raw.jsonObject
            val other = when (item.getValue("symbol").jsonPrimitive.content) {
                compute -> shorthand
                shorthand -> compute
                else -> null
            }
            if (other == null) item
            else JsonObject(item + ("relationships" to buildJsonArray {
                addJsonObject { put("symbol", other); put("is_reference", true) }
            }))
        })
        Files.writeString(
            root.resolve("index.json"),
            JsonObject(artifact + ("index" to JsonObject(rawIndex + ("documents" to JsonArray(listOf(JsonObject(api + ("symbols" to updated))) + docs.drop(1)))))).toString(),
        )

        val jsonIndex = code.index("index.json")
        code.compileStructIndex("index.json", "index.rstruct")
        val mappedIndex = code.index("index.rstruct")

        val jsonInv = jsonIndex.investigate("use.ts", CodePosition(1, 24))
        val mappedInv = mappedIndex.investigate("use.ts", CodePosition(1, 24))
        assertInvestigationParity(jsonInv, mappedInv)
        assertTrue(mappedInv.result.occurrences.any { it.text == "shorthand" && it.definition })

        val jsonGraph = jsonIndex.sourceGraph(jsonInv.result)
        val mappedGraph = mappedIndex.sourceGraph(mappedInv.result)
        assertEquals(2, mappedGraph.wires.count { it.type == "code.symbol-reference" })
        assertEquals(jsonGraph, mappedGraph)
        assertEquals(jsonIndex.graph, mappedIndex.graph)
    }

    @Test
    fun mappedIndexRejectsCorruptionStaleSourcesAndForeignWorkspace() = fixture { root, code ->
        val structPath = code.compileStructIndex("index.json", "index.rstruct")
        val validBytes = Files.readAllBytes(structPath)

        // 1. Corrupt one payload byte -> ERR_DIGEST_MISMATCH
        val corrupted = validBytes.copyOf()
        corrupted[corrupted.lastIndex] = (corrupted[corrupted.lastIndex].toInt() xor 0xFF).toByte()
        Files.write(root.resolve("corrupted.rstruct"), corrupted)
        val digestEx = assertFailsWith<IllegalArgumentException> { code.index("corrupted.rstruct") }
        assertTrue("ERR_DIGEST_MISMATCH" in (digestEx.message ?: ""), "Unexpected error: ${digestEx.message}")

        // 2. Copy valid .rstruct to a different workspace -> workspace mismatch
        val otherRoot = Files.createTempDirectory("code-scip-other-").toRealPath()
        try {
            listOf("api.ts", "use.ts", "tsconfig.json", "package.json").forEach { name ->
                Files.copy(root.resolve(name), otherRoot.resolve(name))
            }
            Files.write(otherRoot.resolve("index.rstruct"), validBytes)
            CodeWorkspace(otherRoot).use { otherCode ->
                val wsEx = assertFailsWith<IllegalArgumentException> { otherCode.index("index.rstruct") }
                assertTrue("another workspace" in (wsEx.message ?: ""), "Unexpected error: ${wsEx.message}")
            }
        } finally {
            Files.walk(otherRoot).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }

        // 3. Mutate a source file -> stale source rejected
        Files.writeString(root.resolve("use.ts"), "export const stale = 1;\n")
        val staleEx = assertFailsWith<IllegalArgumentException> { code.index("index.rstruct") }
        assertTrue("Stale" in (staleEx.message ?: ""), "Unexpected error: ${staleEx.message}")
    }

    @Test
    fun codeWorkspaceNodeReleasesMappedIndexOnMemoryPressureAndGraphClose() = fixture { root, code ->
        Reaktor.web()
        code.compileStructIndex("index.json", "index.rstruct")
        val graph = Graph(label = "semantic-struct-lifecycle")
        val node = CodeWorkspaceNode(graph, root)
        graph.attach(node)

        val first = node.workspace.index("index.rstruct")
        assertTrue(first.isMapped)
        assertSame(first, node.workspace.index("index.rstruct"))

        // Dispatch memory pressure -> workspace trims caches & unmaps active block
        MemoryPressure.dispatch(MemoryPressureLevel.Critical)
        val afterTrim = node.workspace.index("index.rstruct")
        assertNotSame(first, afterTrim, "Critical memory pressure must release cached mapped index")
        assertTrue(afterTrim.isMapped)
        assertEquals(1, afterTrim.symbols("compute").total)

        // Graph close deterministically closes CodeWorkspaceNode -> owned CodeWorkspace -> MappedBlock
        graph.close()
        assertFailsWith<IllegalStateException> {
            afterTrim.symbols("compute")
        }
    }

    @Test
    fun changeEpochSkipsStatValidationAndInvalidatesImmediatelyOnBumpOrLocalEdit() = fixture { root, code ->
        code.compileStructIndex("index.json", "index.rstruct")
        var currentEpoch = 1L
        var active = true
        val epoch = object : WorkspaceChangeEpoch {
            override val isActive: Boolean get() = active
            override val epoch: Long get() = currentEpoch
            override fun covers(path: Path): Boolean = path.startsWith(root)
        }
        code.attachChangeEpoch(epoch)

        val first = code.index("index.rstruct")
        val second = code.index("index.rstruct")
        assertSame(first, second, "Steady-state epoch hit must reuse mapped index with O(1) lookup")

        // Mutate a source file without bumping epoch: while epoch is unchanged the watcher claims no change.
        val useFile = root.resolve("use.ts")
        val original = Files.readString(useFile)
        Files.writeString(useFile, "$original\n// changed\n")
        assertSame(first, code.index("index.rstruct"))

        // The moment the watcher bumps the epoch, stale source must be detected immediately.
        currentEpoch++
        assertFailsWith<IllegalArgumentException> {
            code.index("index.rstruct")
        }

        // Restore source and verify re-validation succeeds again at the new epoch.
        Files.writeString(useFile, original)
        currentEpoch++
        val restored = code.index("index.rstruct")
        assertTrue(restored.isMapped)

        // Local CodeWorkspace.apply() must invalidate synchronously even if external watcher hasn't bumped yet.
        val plan = code.plan("use.ts", "compute", "calcValue")
        code.apply(plan, plan.fingerprint)
        assertFailsWith<IllegalArgumentException> {
            code.index("index.rstruct")
        }

        // Inactive watcher cleanly falls back to stat validation.
        Files.writeString(useFile, original)
        active = false
        assertTrue(code.index("index.rstruct").isMapped)
    }

    private fun assertSemanticResultParity(expected: CodeSemanticResult, actual: CodeSemanticResult) {
        assertEquals(expected.symbol, actual.symbol)
        assertEquals(expected.occurrences, actual.occurrences)
        assertEquals(expected.total, actual.total)
        assertEquals(expected.omissions, actual.omissions)
    }

    private fun assertInvestigationParity(expected: CodeInvestigation, actual: CodeInvestigation) {
        assertSemanticResultParity(expected.result, actual.result)
        assertEquals(expected.selected, actual.selected)
        assertEquals(expected.files, actual.files)
        assertEquals(expected.definitions, actual.definitions)
        assertEquals(expected.references, actual.references)
    }

    private fun fixture(artifact: String = "index.json", block: (Path, CodeWorkspace) -> Unit) {
        val root = Files.createTempDirectory("code-scip-struct-").toRealPath()
        try {
            listOf("api.ts", "use.ts", "tsconfig.json", "package.json").forEach { name ->
                javaClass.getResourceAsStream("/scip/$name")!!.use { Files.copy(it, root.resolve(name)) }
            }
            javaClass.getResourceAsStream("/scip/$artifact")!!.use { Files.copy(it, root.resolve("index.json")) }
            val parsed = Json.parseToJsonElement(Files.readString(root.resolve("index.json"))).jsonObject
            val index = parsed.getValue("index").jsonObject
            val metadata = JsonObject(index.getValue("metadata").jsonObject + ("project_root" to JsonPrimitive(root.toUri().toString().removeSuffix("/"))))
            Files.writeString(root.resolve("index.json"), JsonObject(parsed + ("index" to JsonObject(index + ("metadata" to metadata)))).toString())
            CodeWorkspace(root).use { code ->
                block(root, code)
            }
        } finally {
            Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
