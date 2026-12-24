package dev.shibasis.reaktor.code

import dev.shibasis.reaktor.performance.JvmMemorySampler
import dev.shibasis.reaktor.performance.ReaktorPerformanceCollector
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reproducible hardware benchmark comparing legacy JSON DOM + eager HashMap/GraphShape
 * [CodeSemanticIndex.parse] against frozen Rev 4 `mmap` [CodeSemanticIndex.openMapped]
 * at 20,000 and 100,000 semantic occurrences.
 */
class CodeSemanticIndexBenchmarkTest {

    @Test
    fun benchmarkJsonVsFrozenMappedStructAt20kAnd100kOccurrences() {
        val collector = ReaktorPerformanceCollector("reaktor-code-semantic-index-benchmark")
        JvmMemorySampler().start().use { sampler ->
            runScaleBenchmark(
                label = "20k",
                fileCount = 100,
                occPerFile = 200,
                uniqueSymbols = 2_000,
                relationshipCount = 500,
                sampler = sampler,
                collector = collector,
            )
            runScaleBenchmark(
                label = "100k",
                fileCount = 200,
                occPerFile = 500,
                uniqueSymbols = 5_000,
                relationshipCount = 1_000,
                sampler = sampler,
                collector = collector,
            )
        }
        val report = collector.report()
        assertTrue(report.metrics.isNotEmpty())
    }

    private fun runScaleBenchmark(
        label: String,
        fileCount: Int,
        occPerFile: Int,
        uniqueSymbols: Int,
        relationshipCount: Int,
        sampler: JvmMemorySampler,
        collector: ReaktorPerformanceCollector,
    ) {
        val totalOcc = fileCount * occPerFile
        val root = Files.createTempDirectory("code-scip-bench-$label-").toRealPath()
        try {
            val fixture = generateSyntheticWorkspace(root, fileCount, occPerFile, uniqueSymbols, relationshipCount)
            val jsonFile = root.resolve("index.json")
            val jsonBytes = Files.readAllBytes(jsonFile)
            val jsonSource = jsonBytes.toString(Charsets.UTF_8)
            val jsonDigest = sha256Hex(jsonBytes)

            val ws = CodeWorkspace(root)
            // Cache raw CodeDocuments in memory for pure parse/open comparison (isolating index engine from filesystem reads of 200 source files).
            val docByPath = fixture.paths.associateWith { ws.read(it) }
            val cachedRead: (String) -> CodeDocument = { p -> docByPath.getValue(p) }

            // Build canonical .rstruct once and run full Rev 4 verification.
            val seedIndex = CodeSemanticIndex.parse(root, jsonDigest, jsonSource, cachedRead)
            val encodeStartNs = System.nanoTime()
            val structBytes = seedIndex.encodeStruct(root)
            val encodeMs = (System.nanoTime() - encodeStartNs) / 1_000_000.0

            val verifyStartNs = System.nanoTime()
            val verifyErr = BlockVerifier.verify(structBytes)
            val verifyMs = (System.nanoTime() - verifyStartNs) / 1_000_000.0
            assertTrue(verifyErr.ok, "BlockVerifier failed for $label: ${verifyErr.code} at ${verifyErr.byteOffset}")

            val structFile = root.resolve("index.rstruct")
            CodeSemanticIndexStructCodec.writeAtomic(structBytes, structFile)

            // ---- 1. Cold Open Latency, Allocation Bytes, and Retained Heap ----
            // Warm up once
            CodeSemanticIndex.openMapped(structFile, root, cachedRead, verifyDigest = true).close()

            val jsonOpenRuns = 3
            val jsonOpenTimesMs = DoubleArray(jsonOpenRuns)
            var jsonOpenAllocBytes = 0L
            var jsonGcCountDelta = 0L
            var heldJsonIndex: CodeSemanticIndex? = null
            for (r in 0 until jsonOpenRuns) {
                heldJsonIndex = null
                val beforeVitals = sampler.sample()
                val allocBefore = currentThreadAllocatedBytes()
                val t0 = System.nanoTime()
                val idx = CodeSemanticIndex.parse(root, jsonDigest, jsonSource, cachedRead)
                val t1 = System.nanoTime()
                val allocAfter = currentThreadAllocatedBytes()
                val afterVitals = sampler.sample()
                jsonOpenTimesMs[r] = (t1 - t0) / 1_000_000.0
                if (r == jsonOpenRuns - 1) {
                    jsonOpenAllocBytes = (allocAfter - allocBefore).coerceAtLeast(0L)
                    jsonGcCountDelta = (afterVitals.gcPauseCount ?: 0L) - (beforeVitals.gcPauseCount ?: 0L)
                    heldJsonIndex = idx
                }
            }
            val jsonOpenMedianMs = median(jsonOpenTimesMs)

            // Measure retained live heap of JSON index vs mmap index after GC settle.
            val jsonRetainedHeapBytes = measureRetainedHeapBytes {
                CodeSemanticIndex.parse(root, jsonDigest, jsonSource, cachedRead)
            }
            val structRetainedHeapBytes = measureRetainedHeapBytes {
                CodeSemanticIndex.openMapped(structFile, root, cachedRead, verifyDigest = true)
            }

            // Cold open .rstruct WITH hardware SHA-256 digest verification
            val structVerifyRuns = 7
            val structVerifyTimesMs = DoubleArray(structVerifyRuns)
            var structVerifyAllocBytes = 0L
            for (r in 0 until structVerifyRuns) {
                val allocBefore = currentThreadAllocatedBytes()
                val t0 = System.nanoTime()
                val idx = CodeSemanticIndex.openMapped(structFile, root, cachedRead, verifyDigest = true)
                val t1 = System.nanoTime()
                val allocAfter = currentThreadAllocatedBytes()
                structVerifyTimesMs[r] = (t1 - t0) / 1_000_000.0
                if (r == structVerifyRuns - 1) {
                    structVerifyAllocBytes = (allocAfter - allocBefore).coerceAtLeast(0L)
                }
                idx.close()
            }
            val structVerifyOpenMedianMs = median(structVerifyTimesMs)

            // Cold open .rstruct WITHOUT digest re-hash (trusted local cache fast path)
            val structFastTimesMs = DoubleArray(structVerifyRuns)
            var structFastAllocBytes = 0L
            for (r in 0 until structVerifyRuns) {
                val allocBefore = currentThreadAllocatedBytes()
                val t0 = System.nanoTime()
                val idx = CodeSemanticIndex.openMapped(structFile, root, cachedRead, verifyDigest = false)
                val t1 = System.nanoTime()
                val allocAfter = currentThreadAllocatedBytes()
                structFastTimesMs[r] = (t1 - t0) / 1_000_000.0
                if (r == structVerifyRuns - 1) {
                    structFastAllocBytes = (allocAfter - allocBefore).coerceAtLeast(0L)
                }
                idx.close()
            }
            val structFastOpenMedianMs = median(structFastTimesMs)

            // ---- 2. Hot Query Latencies & Per-Query Allocations (with exact parity checks) ----
            val jsonIdx = heldJsonIndex!!
            CodeSemanticIndex.openMapped(structFile, root, cachedRead, verifyDigest = true).use { structIdx ->
                val postOpenVitals = sampler.sample(
                    structLiveBytes = structIdx.mappedByteSize,
                    structCapacityBytes = structIdx.mappedByteSize,
                )

                val probePath = fixture.probePath
                val probePos = fixture.probePosition
                val probeSym = fixture.probeSymbolIdentity
                val probeName = fixture.probeIdentifierName

                // Assert exact parity before timing
                val jRef = jsonIdx.query(probePath, probePos, "references")
                val sRef = structIdx.query(probePath, probePos, "references")
                assertEquals(jRef.total, sRef.total)
                assertEquals(jRef.occurrences, sRef.occurrences)

                val jInv = jsonIdx.investigate(probePath, probePos)
                val sInv = structIdx.investigate(probePath, probePos)
                assertEquals(jInv.result.occurrences, sInv.result.occurrences)
                assertEquals(jInv.files, sInv.files)

                val jInvSym = jsonIdx.investigate(probeSym)
                val sInvSym = structIdx.investigate(probeSym)
                assertEquals(jInvSym.result.occurrences, sInvSym.result.occurrences)

                val jSyms = jsonIdx.symbols(probeName)
                val sSyms = structIdx.symbols(probeName)
                assertEquals(jSyms, sSyms)

                val jSymsFile = jsonIdx.symbols(probeName, probePath)
                val sSymsFile = structIdx.symbols(probeName, probePath)
                assertEquals(jSymsFile, sSymsFile)

                assertEquals(jsonIdx.sourceGraph(jInv.result), structIdx.sourceGraph(sInv.result))

                val queryIters = 500
                val warmups = 300

                val qRefJson = timeQueryUs(warmups, queryIters) { jsonIdx.query(probePath, probePos, "references") }
                val qRefStruct = timeQueryUs(warmups, queryIters) { structIdx.query(probePath, probePos, "references") }

                val qInvPosJson = timeQueryUs(warmups, queryIters) { jsonIdx.investigate(probePath, probePos) }
                val qInvPosStruct = timeQueryUs(warmups, queryIters) { structIdx.investigate(probePath, probePos) }

                val qInvSymJson = timeQueryUs(warmups, queryIters) { jsonIdx.investigate(probeSym) }
                val qInvSymStruct = timeQueryUs(warmups, queryIters) { structIdx.investigate(probeSym) }

                val qSymAllJson = timeQueryUs(warmups, queryIters) { jsonIdx.symbols(probeName) }
                val qSymAllStruct = timeQueryUs(warmups, queryIters) { structIdx.symbols(probeName) }

                val qSymFileJson = timeQueryUs(warmups, queryIters) { jsonIdx.symbols(probeName, probePath) }
                val qSymFileStruct = timeQueryUs(warmups, queryIters) { structIdx.symbols(probeName, probePath) }

                val qGraphJson = timeQueryUs(warmups, queryIters) { jsonIdx.sourceGraph(jInv.result) }
                val qGraphStruct = timeQueryUs(warmups, queryIters) { structIdx.sourceGraph(sInv.result) }

                // Also measure end-to-end CodeWorkspace.index() repeated calls (stat-cached AND epoch-linked zero-syscall).
                val wsJsonWarm = CodeWorkspace(root)
                val wsStructWarm = CodeWorkspace(root)
                val steadyEpoch = object : WorkspaceChangeEpoch {
                    override val isActive: Boolean = true
                    override val epoch: Long = 1L
                    override fun covers(path: Path): Boolean = path.startsWith(root)
                }
                val wsStructEpoch = CodeWorkspace(root, { emptyList() }, steadyEpoch)
                val qWsJson = timeQueryUs(2, 5) { wsJsonWarm.index("index.json") }
                val qWsStruct = timeQueryUs(2, 10) { wsStructWarm.index("index.rstruct") }
                val qWsStructEpoch = timeQueryUs(warmups, queryIters) { wsStructEpoch.index("index.rstruct") }
                wsJsonWarm.close()
                wsStructWarm.close()
                wsStructEpoch.close()

                collector.metric("${label}_json_size_bytes", jsonBytes.size.toDouble(), "bytes")
                collector.metric("${label}_rstruct_size_bytes", structBytes.size.toDouble(), "bytes")
                collector.metric("${label}_json_open_ms", jsonOpenMedianMs, "ms")
                collector.metric("${label}_rstruct_open_verified_ms", structVerifyOpenMedianMs, "ms")
                collector.metric("${label}_rstruct_open_fast_ms", structFastOpenMedianMs, "ms")

                val sizeRatio = structBytes.size.toDouble() / jsonBytes.size.toDouble()
                val openSpeedupVerified = jsonOpenMedianMs / structVerifyOpenMedianMs.coerceAtLeast(0.001)
                val openSpeedupFast = jsonOpenMedianMs / structFastOpenMedianMs.coerceAtLeast(0.001)

                println(
                    buildString {
                        appendLine()
                        appendLine("=== CodeSemanticIndex Benchmark [$label: $totalOcc occurrences, $fileCount files, $uniqueSymbols symbols, $relationshipCount rels] ===")
                        appendLine("Artifact Size     : JSON = ${fmtKiB(jsonBytes.size.toLong())} | .rstruct (interned) = ${fmtKiB(structBytes.size.toLong())} (${fmt2(sizeRatio * 100.0)}% of JSON)")
                        appendLine("Encode & Verify   : encode = ${fmt2(encodeMs)} ms | full BlockVerifier = ${fmt2(verifyMs)} ms (OK)")
                        appendLine("Cold Open (med)   : JSON = ${fmt2(jsonOpenMedianMs)} ms | .rstruct(SHA-256) = ${fmt2(structVerifyOpenMedianMs)} ms (${fmt2(openSpeedupVerified)}x) | .rstruct(fast) = ${fmt2(structFastOpenMedianMs)} ms (${fmt2(openSpeedupFast)}x)")
                        appendLine("Cold Open Alloc   : JSON = ${fmtMiB(jsonOpenAllocBytes)} (GC count delta=$jsonGcCountDelta) | .rstruct(SHA-256) = ${fmtKiB(structVerifyAllocBytes)} | .rstruct(fast) = ${fmtKiB(structFastAllocBytes)}")
                        appendLine("Retained JVM Heap : JSON = ${fmtMiB(jsonRetainedHeapBytes)} | .rstruct = ${fmtKiB(structRetainedHeapBytes)} (off-heap mmap = ${fmtMiB(structIdx.mappedByteSize)}, jvm mapped pool = ${fmtKiB(postOpenVitals.mappedBytes ?: 0L)})")
                        appendLine("Query [references]: JSON med=${fmt1(qRefJson.medUs)}us p99=${fmt1(qRefJson.p99Us)}us (${qRefJson.allocB}B) | .rstruct med=${fmt1(qRefStruct.medUs)}us p99=${fmt1(qRefStruct.p99Us)}us (${qRefStruct.allocB}B)")
                        appendLine("Query [inv pos]   : JSON med=${fmt1(qInvPosJson.medUs)}us p99=${fmt1(qInvPosJson.p99Us)}us (${qInvPosJson.allocB}B) | .rstruct med=${fmt1(qInvPosStruct.medUs)}us p99=${fmt1(qInvPosStruct.p99Us)}us (${qInvPosStruct.allocB}B)")
                        appendLine("Query [inv sym]   : JSON med=${fmt1(qInvSymJson.medUs)}us p99=${fmt1(qInvSymJson.p99Us)}us (${qInvSymJson.allocB}B) | .rstruct med=${fmt1(qInvSymStruct.medUs)}us p99=${fmt1(qInvSymStruct.p99Us)}us (${qInvSymStruct.allocB}B)")
                        appendLine("Query [sym all]   : JSON med=${fmt1(qSymAllJson.medUs)}us p99=${fmt1(qSymAllJson.p99Us)}us (${qSymAllJson.allocB}B) | .rstruct med=${fmt1(qSymAllStruct.medUs)}us p99=${fmt1(qSymAllStruct.p99Us)}us (${qSymAllStruct.allocB}B)")
                        appendLine("Query [sym file]  : JSON med=${fmt1(qSymFileJson.medUs)}us p99=${fmt1(qSymFileJson.p99Us)}us (${qSymFileJson.allocB}B) | .rstruct med=${fmt1(qSymFileStruct.medUs)}us p99=${fmt1(qSymFileStruct.p99Us)}us (${qSymFileStruct.allocB}B)")
                        appendLine("Query [srcGraph]  : JSON med=${fmt1(qGraphJson.medUs)}us p99=${fmt1(qGraphJson.p99Us)}us (${qGraphJson.allocB}B) | .rstruct med=${fmt1(qGraphStruct.medUs)}us p99=${fmt1(qGraphStruct.p99Us)}us (${qGraphStruct.allocB}B)")
                        appendLine("Workspace.index() : JSON med=${fmt1(qWsJson.medUs / 1000.0)}ms (${fmtMiB(qWsJson.allocB)}) | .rstruct(stat) med=${fmt1(qWsStruct.medUs / 1000.0)}ms (${fmtKiB(qWsStruct.allocB)}) | .rstruct(epoch) med=${fmt1(qWsStructEpoch.medUs)}us (${qWsStructEpoch.allocB}B)")
                    },
                )

                // Guardrails confirming structural wins hold
                assertTrue(structBytes.size < jsonBytes.size, "Interned .rstruct should be smaller than JSON")
                assertTrue(structVerifyOpenMedianMs < jsonOpenMedianMs, "Verified mmap open should beat full JSON parse")
                assertTrue(structVerifyAllocBytes < jsonOpenAllocBytes / 10, "mmap open should allocate >10x less heap than JSON parse")
            }
            ws.close()
        } finally {
            Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    private data class QueryStats(val medUs: Double, val p99Us: Double, val allocB: Long)

    private fun timeQueryUs(warmups: Int, iters: Int, block: () -> Any?): QueryStats {
        var sink: Any? = null
        repeat(warmups) { sink = block() }
        val samples = DoubleArray(iters)
        val allocBefore = currentThreadAllocatedBytes()
        for (i in 0 until iters) {
            val t0 = System.nanoTime()
            sink = block()
            val t1 = System.nanoTime()
            samples[i] = (t1 - t0) / 1_000.0
        }
        val allocAfter = currentThreadAllocatedBytes()
        if (sink == null) throw AssertionError("Unexpected null")
        samples.sort()
        val med = samples[iters / 2]
        val p99 = samples[((iters - 1) * 0.99).toInt().coerceIn(0, iters - 1)]
        val avgAlloc = ((allocAfter - allocBefore).coerceAtLeast(0L)) / iters
        return QueryStats(med, p99, avgAlloc)
    }

    private fun measureRetainedHeapBytes(factory: () -> AutoCloseable): Long {
        fun settleHeap(): Long {
            repeat(3) {
                System.gc()
                Thread.sleep(20)
            }
            return ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
        }
        val baseline = settleHeap()
        val held = factory()
        return try {
            val withHeld = settleHeap()
            (withHeld - baseline).coerceAtLeast(0L)
        } finally {
            held.close()
        }
    }

    private data class SyntheticFixture(
        val paths: List<String>,
        val probePath: String,
        val probePosition: CodePosition,
        val probeSymbolIdentity: String,
        val probeIdentifierName: String,
    )

    private fun generateSyntheticWorkspace(
        root: Path,
        fileCount: Int,
        occPerFile: Int,
        uniqueSymbols: Int,
        relationshipCount: Int,
    ): SyntheticFixture {
        val srcDir = root.resolve("src")
        Files.createDirectories(srcDir)
        val tsconfig = root.resolve("tsconfig.json")
        Files.writeString(tsconfig, "{\"compilerOptions\":{\"strict\":true}}\n")
        val tsconfigDigest = sha256Hex(Files.readAllBytes(tsconfig))

        // Mix of <=12-byte inline identifiers and >12-byte out-of-line interned identifiers
        val symNames = Array(uniqueSymbols) { s ->
            if (s % 2 == 0) "fn$s" else "computeMetric${s.toString().padStart(4, '0')}"
        }
        val symIdentities = Array(uniqueSymbols) { s ->
            val ownerFile = s % fileCount
            "scip-typescript npm bench 1.0.0 src/mod_${ownerFile.toString().padStart(4, '0')}.ts/${symNames[s]}()."
        }

        val paths = ArrayList<String>(fileCount)
        val inputs = LinkedHashMap<String, String>(fileCount + 1)
        inputs["tsconfig.json"] = tsconfigDigest

        val json = StringBuilder(fileCount * occPerFile * 115)
        json.append("{\"format\":\"reaktor-scip-v1\",\"target\":\"tsconfig.json\",\"compiler\":\"typescript/5.9.3\",\"inputs\":")

        // Generate source files first so we know their exact SHA-256 digests and ranges.
        val docEntries = ArrayList<String>(fileCount)
        var probePath = ""
        var probePos = CodePosition(0, 0)
        var probeSymId = ""
        var probeIdent = ""

        for (f in 0 until fileCount) {
            val relPath = "src/mod_${f.toString().padStart(4, '0')}.ts"
            paths.add(relPath)

            val fileText = StringBuilder(occPerFile * 36)
            val occJson = StringBuilder(occPerFile * 105)
            occJson.append('[')

            val defsInFile = ArrayList<Int>()
            for (k in 0 until occPerFile) {
                val globalOcc = f * occPerFile + k
                val symIdx = if (k < uniqueSymbols / fileCount) {
                    f * (uniqueSymbols / fileCount) + k
                } else {
                    (globalOcc * 7 + f * 13) % uniqueSymbols
                }
                val isDef = k < uniqueSymbols / fileCount
                val ident = symNames[symIdx]
                val linePrefix = if (isDef) "export function " else "const v$k = "
                val lineSuffix = if (isDef) "() { return $k; }\n" else "();\n"
                val startCol = linePrefix.length
                val endCol = startCol + ident.length
                fileText.append(linePrefix).append(ident).append(lineSuffix)

                if (k > 0) occJson.append(',')
                occJson.append("{\"range\":[").append(k).append(',').append(startCol).append(',').append(endCol)
                    .append("],\"symbol\":\"").append(symIdentities[symIdx])
                    .append("\",\"symbol_roles\":").append(if (isDef) 1 else 0).append('}')

                if (isDef) defsInFile.add(symIdx)
                if (f == 0 && k == 1) {
                    probePath = relPath
                    probePos = CodePosition(k, startCol + 1)
                    probeSymId = symIdentities[symIdx]
                    probeIdent = ident
                }
            }
            occJson.append(']')

            val fileBytes = fileText.toString().toByteArray(Charsets.UTF_8)
            Files.write(root.resolve(relPath), fileBytes)
            inputs[relPath] = sha256Hex(fileBytes)

            val symJson = StringBuilder()
            symJson.append('[')
            var firstSym = true
            for (symIdx in defsInFile) {
                // Create realistic 3-symbol interface/implementation clusters (well within the 256-node BFS bound).
                if (symIdx < relationshipCount * 3 && symIdx % 3 == 0 && symIdx + 2 < uniqueSymbols) {
                    if (!firstSym) symJson.append(',')
                    firstSym = false
                    symJson.append("{\"symbol\":\"").append(symIdentities[symIdx])
                        .append("\",\"relationships\":[{\"symbol\":\"").append(symIdentities[symIdx + 1])
                        .append("\",\"is_reference\":true},{\"symbol\":\"").append(symIdentities[symIdx + 2])
                        .append("\",\"is_reference\":true}]}")
                }
            }
            symJson.append(']')

            docEntries.add(
                "{\"relative_path\":\"$relPath\",\"position_encoding\":2,\"occurrences\":$occJson,\"symbols\":$symJson}",
            )
        }

        // Assemble inputs JSON map
        json.append('{')
        inputs.entries.forEachIndexed { i, (k, v) ->
            if (i > 0) json.append(',')
            json.append('"').append(k).append("\":\"").append(v).append('"')
        }
        json.append("},\"index\":{\"metadata\":{\"project_root\":\"")
            .append(root.toUri().toString().removeSuffix("/"))
            .append("\",\"tool_info\":{\"name\":\"scip-typescript\",\"version\":\"0.4.0\"}},\"documents\":[")
        docEntries.forEachIndexed { i, doc ->
            if (i > 0) json.append(',')
            json.append(doc)
        }
        json.append("]}}")

        Files.writeString(root.resolve("index.json"), json.toString())
        return SyntheticFixture(paths, probePath, probePos, probeSymId, probeIdent)
    }

    private fun currentThreadAllocatedBytes(): Long = runCatching {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return@runCatching 0L
        if (!bean.isThreadAllocatedMemorySupported || !bean.isThreadAllocatedMemoryEnabled) return@runCatching 0L
        bean.getCurrentThreadAllocatedBytes().coerceAtLeast(0L)
    }.getOrDefault(0L)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun median(values: DoubleArray): Double {
        val copy = values.copyOf().apply { sort() }
        return copy[copy.size / 2]
    }

    private fun fmt1(v: Double): String = "%.1f".format(v)
    private fun fmt2(v: Double): String = "%.2f".format(v)
    private fun fmtKiB(bytes: Long): String = "%.1f KiB".format(bytes / 1024.0)
    private fun fmtMiB(bytes: Long): String = "%.2f MiB".format(bytes / (1024.0 * 1024.0))
}
