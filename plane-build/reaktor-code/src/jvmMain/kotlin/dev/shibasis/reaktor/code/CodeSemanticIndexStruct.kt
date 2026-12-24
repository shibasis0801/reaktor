package dev.shibasis.reaktor.code

import dev.shibasis.reaktor.graph.core.*
import dev.shibasis.reaktor.struct.InternedStruct
import dev.shibasis.reaktor.struct.memory.FfmBlockView
import dev.shibasis.reaktor.struct.memory.MappedBlock
import dev.shibasis.reaktor.struct.memory.compareUnsignedUtf8
import dev.shibasis.reaktor.struct.schema.CanonicalShapes
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

data class CodeOccRow(
    val pathId: Int,
    val symbolId: Int,
    val startLine: Int,
    val startCol: Int,
    val endLine: Int,
    val endCol: Int,
    val roles: Int,
    val text: String,
) : InternedStruct

data class CodeSymbolRow(
    val identity: String,
    val rawSymbol: String,
    val occStart: Int,
    val occCount: Int,
    val relStart: Int,
    val relCount: Int,
    val bestOccIdx: Int,
    val portFlags: Int,
) : InternedStruct

data class CodePathRow(
    val path: String,
    val sourceDigest: String,
    val docOrder: Int,
    val occStart: Int,
    val occCount: Int,
    val portFlags: Int,
) : InternedStruct

data class CodeNameRow(
    val text: String,
    val matchStart: Int,
    val matchCount: Int,
) : InternedStruct

data class CodeMetaRow(
    val key: String,
    val value: String,
) : InternedStruct

internal object CodeIndexRootLayout {
    const val FORMAT_VERSION: Int = 2
    const val SHAPE_COUNT: Int = 6
    const val SID_OCC: Int = 1
    const val SID_SYM: Int = 2
    const val SID_PATH: Int = 3
    const val SID_NAME: Int = 4
    const val SID_META: Int = 5
    const val SID_ROOT: Int = 6

    const val FLAG_HAS_DEF: Int = 1
    const val FLAG_HAS_REF: Int = 2
    const val FLAG_DEF_FIRST: Int = 4
    const val FLAG_HAS_MULTILINE: Int = 8
    const val FLAG_PATHS_UTF16_MONOTONE: Int = 16

    val rootShape: ShapeDef
    val rootFingerprint: Long

    val offFormatVersion: Int
    val offSourceDigest: Int
    val offProvider: Int
    val offCompiler: Int
    val offTarget: Int
    val offRootPath: Int
    val offOccurrences: Int
    val offSymbols: Int
    val offPaths: Int
    val offNames: Int
    val offOccBySymbol: Int
    val offOccByPath: Int
    val offRelTargets: Int
    val offBestOccByName: Int
    val offInputs: Int
    val offBinaryInputs: Int

    init {
        val probe = BlockBuilder(features = 0, initialCap = 256)
        val sidOcc = CodeOccRowSchema.registerShapes(probe)
        val sidSym = CodeSymbolRowSchema.registerShapes(probe)
        val sidPath = CodePathRowSchema.registerShapes(probe)
        val sidName = CodeNameRowSchema.registerShapes(probe)
        val sidMeta = CodeMetaRowSchema.registerShapes(probe)
        check(
            sidOcc == SID_OCC &&
                sidSym == SID_SYM &&
                sidPath == SID_PATH &&
                sidName == SID_NAME &&
                sidMeta == SID_META,
        )

        val root = createRootShape(probe.shapes, sidOcc, sidSym, sidPath, sidName, sidMeta)
        val sidRoot = probe.addShape(root)
        check(sidRoot == SID_ROOT)
        rootFingerprint = CanonicalShapes.fingerprint(probe.shapes, sidRoot)
        root.fingerprint = rootFingerprint
        rootShape = root

        offFormatVersion = root.fieldOffset("formatVersion")
        offSourceDigest = root.fieldOffset("sourceDigest")
        offProvider = root.fieldOffset("provider")
        offCompiler = root.fieldOffset("compiler")
        offTarget = root.fieldOffset("target")
        offRootPath = root.fieldOffset("rootPath")
        offOccurrences = root.fieldOffset("occurrences")
        offSymbols = root.fieldOffset("symbols")
        offPaths = root.fieldOffset("paths")
        offNames = root.fieldOffset("names")
        offOccBySymbol = root.fieldOffset("occBySymbol")
        offOccByPath = root.fieldOffset("occByPath")
        offRelTargets = root.fieldOffset("relTargets")
        offBestOccByName = root.fieldOffset("bestOccByName")
        offInputs = root.fieldOffset("inputs")
        offBinaryInputs = root.fieldOffset("binaryInputs")
    }

    fun registerAllShapes(builder: BlockBuilder): Int {
        val sidOcc = CodeOccRowSchema.registerShapes(builder)
        val sidSym = CodeSymbolRowSchema.registerShapes(builder)
        val sidPath = CodePathRowSchema.registerShapes(builder)
        val sidName = CodeNameRowSchema.registerShapes(builder)
        val sidMeta = CodeMetaRowSchema.registerShapes(builder)
        return builder.addShape(createRootShape(builder.shapes, sidOcc, sidSym, sidPath, sidName, sidMeta))
    }

    private fun createRootShape(
        existing: List<ShapeDef>,
        sidOcc: Int,
        sidSym: Int,
        sidPath: Int,
        sidName: Int,
        sidMeta: Int,
    ): ShapeDef = ShapeDef(
        name = "CodeIndexRoot",
        fields = mutableListOf(
            FieldDef("formatVersion", SlotKind.I32),
            FieldDef("sourceDigest", SlotKind.STR),
            FieldDef("provider", SlotKind.STR),
            FieldDef("compiler", SlotKind.STR),
            FieldDef("target", SlotKind.STR),
            FieldDef("rootPath", SlotKind.STR),
            FieldDef("occurrences", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidOcc),
            FieldDef("symbols", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidSym),
            FieldDef("paths", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidPath),
            FieldDef("names", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidName),
            FieldDef("occBySymbol", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("occByPath", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("relTargets", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("bestOccByName", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("inputs", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidMeta),
            FieldDef("binaryInputs", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidMeta),
        ),
    ).also { it.finalizeLayout(existing) }
}

private class PrimitiveOccDeduplicator(
    expectedSize: Int,
    private val pids: IntArray,
    private val sids: IntArray,
    private val startLines: IntArray,
    private val startCols: IntArray,
    private val endLines: IntArray,
    private val endCols: IntArray,
    private val roles: IntArray,
) {
    private val mask: Int
    private val slots: IntArray

    init {
        var cap = 16
        val target = maxOf(16, (expectedSize * 10) / 6)
        while (cap < target) cap = cap shl 1
        mask = cap - 1
        slots = IntArray(cap) { -1 }
    }

    fun add(occIdx: Int): Boolean {
        val pid = pids[occIdx]
        val sid = sids[occIdx]
        val sl = startLines[occIdx]
        val sc = startCols[occIdx]
        val el = endLines[occIdx]
        val ec = endCols[occIdx]
        val r = roles[occIdx]
        var slot = hash(pid, sid, sl, sc, el, ec, r) and mask
        while (true) {
            val existing = slots[slot]
            if (existing < 0) {
                slots[slot] = occIdx
                return true
            }
            if (pids[existing] == pid &&
                sids[existing] == sid &&
                startLines[existing] == sl &&
                startCols[existing] == sc &&
                endLines[existing] == el &&
                endCols[existing] == ec &&
                roles[existing] == r
            ) {
                return false
            }
            slot = (slot + 1) and mask
        }
    }

    private fun hash(pid: Int, sid: Int, sl: Int, sc: Int, el: Int, ec: Int, r: Int): Int {
        var h = pid * -0x61c88647
        h = (h xor sid) * -0x7a143589
        h = (h xor ((sl shl 12) xor sc)) * -0x61c88647
        h = (h xor ((el shl 12) xor ec)) * -0x7a143589
        h = h xor r
        return h xor (h ushr 16)
    }
}

private class EncodedColumns(
    val occCount: Int,
    val occPid: IntArray,
    val occSid: IntArray,
    val occSL: IntArray,
    val occSC: IntArray,
    val occEL: IntArray,
    val occEC: IntArray,
    val occRoles: IntArray,
    val occTexts: Array<String>,
    val sortedPaths: Array<String>,
    val sortedDigests: Array<String>,
    val sortedDocOrders: IntArray,
    val sortedSymbols: Array<String>,
    val rawSymbolByIdentity: HashMap<String, String>,
    val symbolIdByIdentity: HashMap<String, Int>,
)

private class EncodedCsr(
    val occBySymbolFlat: IntArray,
    val symOccStart: IntArray,
    val symOccCount: IntArray,
    val symBestOcc: IntArray,
    val symPortFlags: IntArray,
    val occByPathFlat: IntArray,
    val pathOccStart: IntArray,
    val pathOccCount: IntArray,
    val pathPortFlags: IntArray,
    val pathsUtf16Monotone: Boolean,
)

private class EncodedNameIndex(
    val sortedNames: Array<String>,
    val matchStart: IntArray,
    val matchCount: IntArray,
    val bestOccByNameFlat: IntArray,
)

object CodeSemanticIndexStructCodec {
    private const val FEATURES: Int = StructSpec.FEAT_CANONICAL_DIGEST or StructSpec.FEAT_STRING_INTERN_POOL

    /**
     * Encodes [index] into a single canonical Rev 4 `.rstruct` block.
     * Split into focused C2-friendly methods so HotSpot compiles every hot loop at Tier 4.
     */
    fun encode(index: CodeSemanticIndex, root: Path): ByteArray {
        val realRoot = root.toRealPath()
        val relMap = index.exportRelationships()
        val cols = extractColumns(index, relMap)
        val csr = buildCsrTables(cols)
        val nameIdx = buildNameIndex(cols, csr)
        return writeStructBlock(index, realRoot, relMap, cols, csr, nameIdx)
    }

    private fun extractColumns(index: CodeSemanticIndex, relMap: Map<String, List<String>>): EncodedColumns {
        val occList = index.occurrences
        val occCount = occList.size
        val docEntries = index.documentDigestsInOrder()

        val pathCount = docEntries.size
        val sortedPathIdx = IntArray(pathCount) { it }
        val rawPaths = Array(pathCount) { docEntries[it].first }
        val rawDigests = Array(pathCount) { docEntries[it].second }
        sortPathIndices(sortedPathIdx, 0, pathCount, rawPaths)

        val sortedPaths = Array(pathCount) { rawPaths[sortedPathIdx[it]] }
        val sortedDigests = Array(pathCount) { rawDigests[sortedPathIdx[it]] }
        val sortedDocOrders = IntArray(pathCount) { sortedPathIdx[it] }
        val pathIdByPath = HashMap<String, Int>(pathCount * 2)
        for (pid in 0 until pathCount) pathIdByPath[sortedPaths[pid]] = pid

        val rawSymbolByIdentity = HashMap<String, String>(maxOf(16, occCount / 4))
        val symbolSet = HashSet<String>(maxOf(16, occCount / 4))
        for (i in 0 until occCount) {
            val occ = occList[i]
            val id = occ.identity
            if (symbolSet.add(id)) rawSymbolByIdentity[id] = occ.symbol
        }
        for ((src, targets) in relMap) {
            symbolSet.add(src)
            for (t in targets) symbolSet.add(t)
        }
        val symCount = symbolSet.size
        val sortedSymbols = symbolSet.toTypedArray()
        java.util.Arrays.sort(sortedSymbols, ::compareUnsignedUtf8)
        val symbolIdByIdentity = HashMap<String, Int>(symCount * 2)
        for (sid in 0 until symCount) symbolIdByIdentity[sortedSymbols[sid]] = sid

        val occPid = IntArray(occCount)
        val occSid = IntArray(occCount)
        val occSL = IntArray(occCount)
        val occSC = IntArray(occCount)
        val occEL = IntArray(occCount)
        val occEC = IntArray(occCount)
        val occRoles = IntArray(occCount)
        val occTexts = Array(occCount) { "" }

        var lastPathStr: String? = null
        var lastPid = 0
        for (i in 0 until occCount) {
            val occ = occList[i]
            val p = occ.path
            val pid = if (p === lastPathStr) lastPid else {
                val resolved = pathIdByPath.getValue(p)
                lastPathStr = p
                lastPid = resolved
                resolved
            }
            occPid[i] = pid
            occSid[i] = symbolIdByIdentity.getValue(occ.identity)
            occSL[i] = occ.span.start.line
            occSC[i] = occ.span.start.column
            occEL[i] = occ.span.end.line
            occEC[i] = occ.span.end.column
            occRoles[i] = occ.roles
            occTexts[i] = occ.text
        }

        return EncodedColumns(
            occCount = occCount,
            occPid = occPid,
            occSid = occSid,
            occSL = occSL,
            occSC = occSC,
            occEL = occEL,
            occEC = occEC,
            occRoles = occRoles,
            occTexts = occTexts,
            sortedPaths = sortedPaths,
            sortedDigests = sortedDigests,
            sortedDocOrders = sortedDocOrders,
            sortedSymbols = sortedSymbols,
            rawSymbolByIdentity = rawSymbolByIdentity,
            symbolIdByIdentity = symbolIdByIdentity,
        )
    }

    private fun buildCsrTables(cols: EncodedColumns): EncodedCsr {
        val occCount = cols.occCount
        val symCount = cols.sortedSymbols.size
        val pathCount = cols.sortedPaths.size
        val occPid = cols.occPid
        val occSid = cols.occSid
        val occSL = cols.occSL
        val occSC = cols.occSC
        val occEL = cols.occEL
        val occEC = cols.occEC
        val occRoles = cols.occRoles

        val dedup = PrimitiveOccDeduplicator(occCount, occPid, occSid, occSL, occSC, occEL, occEC, occRoles)
        val uniqueWireMask = BooleanArray(occCount)
        val symOccCount = IntArray(symCount)
        val pathOccCount = IntArray(pathCount)
        val symPortFlags = IntArray(symCount)
        val pathPortFlags = IntArray(pathCount)
        var totalUniqueWires = 0

        for (i in 0 until occCount) {
            val pid = occPid[i]
            val sid = occSid[i]
            val isDef = (occRoles[i] and 1) != 0
            pathOccCount[pid]++
            if (occEL[i] > occSL[i]) {
                pathPortFlags[pid] = pathPortFlags[pid] or CodeIndexRootLayout.FLAG_HAS_MULTILINE
            }
            if (dedup.add(i)) {
                uniqueWireMask[i] = true
                symOccCount[sid]++
                totalUniqueWires++
                pathPortFlags[pid] = updatePortFlags(pathPortFlags[pid], isDef)
                symPortFlags[sid] = updatePortFlags(symPortFlags[sid], isDef)
            }
        }

        val symOccStart = IntArray(symCount)
        val symOccCursor = IntArray(symCount)
        var cursor = 0
        for (sid in 0 until symCount) {
            symOccStart[sid] = cursor
            symOccCursor[sid] = cursor
            cursor += symOccCount[sid]
        }
        val occBySymbolFlat = IntArray(totalUniqueWires)

        val pathOccStart = IntArray(pathCount)
        val pathOccCursor = IntArray(pathCount)
        cursor = 0
        for (pid in 0 until pathCount) {
            pathOccStart[pid] = cursor
            pathOccCursor[pid] = cursor
            cursor += pathOccCount[pid]
        }
        val occByPathFlat = IntArray(occCount)

        for (i in 0 until occCount) {
            val pid = occPid[i]
            occByPathFlat[pathOccCursor[pid]++] = i
            if (uniqueWireMask[i]) {
                val sid = occSid[i]
                occBySymbolFlat[symOccCursor[sid]++] = i
            }
        }

        for (pid in 0 until pathCount) {
            val s = pathOccStart[pid]
            val c = pathOccCount[pid]
            if (c > 1) sortPathOccurrences(occByPathFlat, s, s + c, occSL, occSC, occEL, occEC)
        }

        val symBestOcc = IntArray(symCount) { -1 }
        val sortedPaths = cols.sortedPaths
        var pathsUtf16Monotone = true
        outer@ for (pid in 0 until pathCount) {
            val p = sortedPaths[pid]
            for (ci in 0 until p.length) {
                if (p[ci].isSurrogate()) {
                    pathsUtf16Monotone = false
                    break@outer
                }
            }
        }
        if (pathsUtf16Monotone && pathCount > 0) {
            pathPortFlags[0] = pathPortFlags[0] or CodeIndexRootLayout.FLAG_PATHS_UTF16_MONOTONE
        }
        for (sid in 0 until symCount) {
            val s = symOccStart[sid]
            val c = symOccCount[sid]
            if (c == 0) continue
            if (c > 1) {
                sortSymbolOccurrences(
                    occBySymbolFlat, s, s + c, occPid, occSL, occSC, occEL, occEC, sortedPaths, pathsUtf16Monotone,
                )
            }
            var best = occBySymbolFlat[s]
            if ((occRoles[best] and 1) == 0) {
                for (k in 1 until c) {
                    val idx = occBySymbolFlat[s + k]
                    if ((occRoles[idx] and 1) != 0) {
                        best = idx
                        break
                    }
                }
            }
            symBestOcc[sid] = best
        }

        return EncodedCsr(
            occBySymbolFlat = occBySymbolFlat,
            symOccStart = symOccStart,
            symOccCount = symOccCount,
            symBestOcc = symBestOcc,
            symPortFlags = symPortFlags,
            occByPathFlat = occByPathFlat,
            pathOccStart = pathOccStart,
            pathOccCount = pathOccCount,
            pathPortFlags = pathPortFlags,
            pathsUtf16Monotone = pathsUtf16Monotone,
        )
    }

    private fun buildNameIndex(cols: EncodedColumns, csr: EncodedCsr): EncodedNameIndex {
        val occBySymbol = csr.occBySymbolFlat
        val symOccStart = csr.symOccStart
        val symOccCount = csr.symOccCount
        val symCount = cols.sortedSymbols.size
        val occTexts = cols.occTexts
        val occSid = cols.occSid
        val occRoles = cols.occRoles
        val occPid = cols.occPid
        val occSL = cols.occSL
        val occSC = cols.occSC
        val occEL = cols.occEL
        val occEC = cols.occEC
        val sortedPaths = cols.sortedPaths
        val sortedSymbols = cols.sortedSymbols
        val pathsUtf16Monotone = csr.pathsUtf16Monotone

        // Because occBySymbol[s ..< s+c] is already sorted by (path, span) for each symbol,
        // the first definition (else first occurrence) with a given text is strictly best.
        // 99.9% of symbols use a single text -> 1 HashMap lookup per symbol, ZERO inner HashMaps/boxing!
        val initCap = maxOf(16, symCount)
        val nameToRawId = HashMap<String, Int>(initCap * 2)
        var rawNames = arrayOfNulls<String>(initCap)
        var rawCounts = IntArray(initCap)
        var nameCount = 0

        var pairCap = maxOf(16, symCount + (symCount ushr 3))
        var pairNameId = IntArray(pairCap)
        var pairOccIdx = IntArray(pairCap)
        var pairCount = 0

        fun emitPair(txt: String, bestOcc: Int) {
            var nid = nameToRawId[txt]
            if (nid == null) {
                nid = nameCount++
                nameToRawId[txt] = nid
                if (nid == rawNames.size) {
                    val newCap = rawNames.size * 2
                    rawNames = rawNames.copyOf(newCap)
                    rawCounts = rawCounts.copyOf(newCap)
                }
                rawNames[nid] = txt
            }
            rawCounts[nid]++
            if (pairCount == pairCap) {
                pairCap *= 2
                pairNameId = pairNameId.copyOf(pairCap)
                pairOccIdx = pairOccIdx.copyOf(pairCap)
            }
            pairNameId[pairCount] = nid
            pairOccIdx[pairCount] = bestOcc
            pairCount++
        }

        // Tiny reusable spill buffer only for rare multi-text symbols
        var extraTexts: Array<String?>? = null
        var extraBest: IntArray? = null
        var extraIsDef: BooleanArray? = null

        for (sid in 0 until symCount) {
            val s = symOccStart[sid]
            val c = symOccCount[sid]
            if (c == 0) continue
            var firstTxt: String? = null
            var firstBest = -1
            var firstIsDef = false
            var extraLen = 0

            for (k in s until (s + c)) {
                val occIdx = occBySymbol[k]
                val txt = occTexts[occIdx]
                if (txt.isEmpty()) continue
                val isDef = (occRoles[occIdx] and 1) != 0
                if (firstTxt == null) {
                    firstTxt = txt
                    firstBest = occIdx
                    firstIsDef = isDef
                } else if (txt === firstTxt || txt == firstTxt) {
                    if (!firstIsDef && isDef) {
                        firstBest = occIdx
                        firstIsDef = true
                    }
                } else {
                    var slot = -1
                    val eT = extraTexts
                    if (eT != null) {
                        for (e in 0 until extraLen) {
                            val cand = eT[e]
                            if (cand === txt || cand == txt) { slot = e; break }
                        }
                    }
                    if (slot >= 0) {
                        val eD = extraIsDef!!
                        if (!eD[slot] && isDef) {
                            extraBest!![slot] = occIdx
                            eD[slot] = true
                        }
                    } else {
                        var eT2 = extraTexts
                        var eB2 = extraBest
                        var eD2 = extraIsDef
                        if (eT2 == null || eB2 == null || eD2 == null) {
                            eT2 = arrayOfNulls(4)
                            eB2 = IntArray(4)
                            eD2 = BooleanArray(4)
                            extraTexts = eT2
                            extraBest = eB2
                            extraIsDef = eD2
                        } else if (extraLen == eT2.size) {
                            val nCap = extraLen * 2
                            eT2 = eT2.copyOf(nCap)
                            eB2 = eB2.copyOf(nCap)
                            eD2 = eD2.copyOf(nCap)
                            extraTexts = eT2
                            extraBest = eB2
                            extraIsDef = eD2
                        }
                        eT2[extraLen] = txt
                        eB2[extraLen] = occIdx
                        eD2[extraLen] = isDef
                        extraLen++
                    }
                }
            }
            if (firstTxt != null) {
                emitPair(firstTxt, firstBest)
                if (extraLen > 0) {
                    val eT = extraTexts!!
                    val eB = extraBest!!
                    for (e in 0 until extraLen) {
                        emitPair(eT[e]!!, eB[e])
                    }
                }
            }
        }

        val nameOrder = IntArray(nameCount) { it }
        if (nameCount > 1) {
            sortIntArray(nameOrder, 0, nameCount) { a, b -> compareUnsignedUtf8(rawNames[a]!!, rawNames[b]!!) }
        }
        val sortedNames = Array(nameCount) { rawNames[nameOrder[it]]!! }
        val rawToSorted = IntArray(nameCount)
        val nameMatchStart = IntArray(nameCount)
        val nameMatchCount = IntArray(nameCount)
        val nameCursor = IntArray(nameCount)
        var totalMatches = 0
        for (si in 0 until nameCount) {
            val rawId = nameOrder[si]
            rawToSorted[rawId] = si
            val cnt = rawCounts[rawId]
            nameMatchStart[si] = totalMatches
            nameCursor[si] = totalMatches
            nameMatchCount[si] = cnt
            totalMatches += cnt
        }
        val bestOccByNameFlat = IntArray(totalMatches)
        for (p in 0 until pairCount) {
            val si = rawToSorted[pairNameId[p]]
            bestOccByNameFlat[nameCursor[si]++] = pairOccIdx[p]
        }
        for (si in 0 until nameCount) {
            val cnt = nameMatchCount[si]
            if (cnt > 1) {
                val start = nameMatchStart[si]
                sortNameMatches(
                    bestOccByNameFlat, start, start + cnt, occPid, occSL, occSC, occSid,
                    sortedPaths, sortedSymbols, pathsUtf16Monotone,
                )
            }
        }
        return EncodedNameIndex(sortedNames, nameMatchStart, nameMatchCount, bestOccByNameFlat)
    }

    private fun writeStructBlock(
        index: CodeSemanticIndex,
        realRoot: Path,
        relMap: Map<String, List<String>>,
        cols: EncodedColumns,
        csr: EncodedCsr,
        nameIdx: EncodedNameIndex,
    ): ByteArray {
        val symCount = cols.sortedSymbols.size
        val pathCount = cols.sortedPaths.size
        val nameCount = nameIdx.sortedNames.size
        val occCount = cols.occCount

        val relTargetLists = Array(symCount) { sid ->
            val targets = relMap[cols.sortedSymbols[sid]]
            if (targets.isNullOrEmpty()) EMPTY_INT_ARRAY
            else targets.distinct().sorted().map { cols.symbolIdByIdentity.getValue(it) }.toIntArray()
        }
        val totalRelTargets = relTargetLists.sumOf { it.size }
        val relTargetsFlat = IntArray(totalRelTargets)
        val symRelStart = IntArray(symCount)
        val symRelCount = IntArray(symCount)
        var cursor = 0
        for (sid in 0 until symCount) {
            val targets = relTargetLists[sid]
            symRelStart[sid] = cursor
            symRelCount[sid] = targets.size
            for (k in targets.indices) relTargetsFlat[cursor++] = targets[k]
        }

        val inputEntries = index.inputs.entries.toList()
        val binaryEntries = index.binaryInputs.entries.toList()

        val estimatedCap = maxOf(
            4096,
            occCount * (CodeOccRowSchema.ROW_SIZE + 16) +
                symCount * (CodeSymbolRowSchema.ROW_SIZE + 48) +
                nameCount * (CodeNameRowSchema.ROW_SIZE + 8) +
                pathCount * (CodePathRowSchema.ROW_SIZE + 96),
        )
        val b = BlockBuilder(features = FEATURES, initialCap = estimatedCap)
        val sidRoot = CodeIndexRootLayout.registerAllShapes(b)
        b.writeShapeTable()

        val rootRowOff = b.allocHeap(CodeIndexRootLayout.rootShape.rowSize, CodeIndexRootLayout.rootShape.alignment)
        b.setRootRef(sidRoot, rootRowOff ushr 3)

        b.putI32(rootRowOff + CodeIndexRootLayout.offFormatVersion, CodeIndexRootLayout.FORMAT_VERSION)
        b.writeStr16(rootRowOff + CodeIndexRootLayout.offSourceDigest, index.digest)
        b.writeStr16(rootRowOff + CodeIndexRootLayout.offProvider, index.provider)
        b.writeStr16(rootRowOff + CodeIndexRootLayout.offCompiler, index.compiler)
        b.writeStr16(rootRowOff + CodeIndexRootLayout.offTarget, index.target)
        b.writeStr16(rootRowOff + CodeIndexRootLayout.offRootPath, realRoot.toString())

        val (occElem0, occRef) = b.allocArray(occCount, CodeOccRowSchema.ROW_SIZE, CodeOccRowSchema.ALIGNMENT, occCount)
        b.putI32(rootRowOff + CodeIndexRootLayout.offOccurrences, occRef)
        writeOccRows(b, occElem0, cols)

        val (symElem0, symRef) = b.allocArray(symCount, CodeSymbolRowSchema.ROW_SIZE, CodeSymbolRowSchema.ALIGNMENT, symCount)
        b.putI32(rootRowOff + CodeIndexRootLayout.offSymbols, symRef)
        writeSymRows(b, symElem0, cols, csr, symRelStart, symRelCount)

        val (pathElem0, pathRef) = b.allocArray(pathCount, CodePathRowSchema.ROW_SIZE, CodePathRowSchema.ALIGNMENT, pathCount)
        b.putI32(rootRowOff + CodeIndexRootLayout.offPaths, pathRef)
        var rowOff = pathElem0
        for (pid in 0 until pathCount) {
            b.writeStr16(rowOff + CodePathRowSchema.OFF_PATH, cols.sortedPaths[pid])
            b.writeStr16(rowOff + CodePathRowSchema.OFF_SOURCEDIGEST, cols.sortedDigests[pid])
            b.putI32(rowOff + CodePathRowSchema.OFF_DOCORDER, cols.sortedDocOrders[pid])
            b.putI32(rowOff + CodePathRowSchema.OFF_OCCSTART, csr.pathOccStart[pid])
            b.putI32(rowOff + CodePathRowSchema.OFF_OCCCOUNT, csr.pathOccCount[pid])
            b.putI32(rowOff + CodePathRowSchema.OFF_PORTFLAGS, csr.pathPortFlags[pid])
            rowOff += CodePathRowSchema.ROW_SIZE
        }

        val (nameElem0, nameRef) = b.allocArray(nameCount, CodeNameRowSchema.ROW_SIZE, CodeNameRowSchema.ALIGNMENT, nameCount)
        b.putI32(rootRowOff + CodeIndexRootLayout.offNames, nameRef)
        rowOff = nameElem0
        for (ni in 0 until nameCount) {
            b.writeStr16(rowOff + CodeNameRowSchema.OFF_TEXT, nameIdx.sortedNames[ni])
            b.putI32(rowOff + CodeNameRowSchema.OFF_MATCHSTART, nameIdx.matchStart[ni])
            b.putI32(rowOff + CodeNameRowSchema.OFF_MATCHCOUNT, nameIdx.matchCount[ni])
            rowOff += CodeNameRowSchema.ROW_SIZE
        }

        val (obsElem0, obsRef) = b.allocArray(csr.occBySymbolFlat.size, 4, 4, csr.occBySymbolFlat.size)
        b.putI32(rootRowOff + CodeIndexRootLayout.offOccBySymbol, obsRef)
        b.putI32Array(obsElem0, csr.occBySymbolFlat)

        val (obpElem0, obpRef) = b.allocArray(csr.occByPathFlat.size, 4, 4, csr.occByPathFlat.size)
        b.putI32(rootRowOff + CodeIndexRootLayout.offOccByPath, obpRef)
        b.putI32Array(obpElem0, csr.occByPathFlat)

        val (relElem0, relRef) = b.allocArray(relTargetsFlat.size, 4, 4, relTargetsFlat.size)
        b.putI32(rootRowOff + CodeIndexRootLayout.offRelTargets, relRef)
        b.putI32Array(relElem0, relTargetsFlat)

        val (bonElem0, bonRef) = b.allocArray(nameIdx.bestOccByNameFlat.size, 4, 4, nameIdx.bestOccByNameFlat.size)
        b.putI32(rootRowOff + CodeIndexRootLayout.offBestOccByName, bonRef)
        b.putI32Array(bonElem0, nameIdx.bestOccByNameFlat)

        val (inElem0, inRef) = b.allocArray(inputEntries.size, CodeMetaRowSchema.ROW_SIZE, CodeMetaRowSchema.ALIGNMENT, inputEntries.size)
        b.putI32(rootRowOff + CodeIndexRootLayout.offInputs, inRef)
        rowOff = inElem0
        for (i in inputEntries.indices) {
            val e = inputEntries[i]
            b.writeStr16(rowOff + CodeMetaRowSchema.OFF_KEY, e.key)
            b.writeStr16(rowOff + CodeMetaRowSchema.OFF_VALUE, e.value)
            rowOff += CodeMetaRowSchema.ROW_SIZE
        }

        val (binElem0, binRef) = b.allocArray(binaryEntries.size, CodeMetaRowSchema.ROW_SIZE, CodeMetaRowSchema.ALIGNMENT, binaryEntries.size)
        b.putI32(rootRowOff + CodeIndexRootLayout.offBinaryInputs, binRef)
        rowOff = binElem0
        for (i in binaryEntries.indices) {
            val e = binaryEntries[i]
            b.writeStr16(rowOff + CodeMetaRowSchema.OFF_KEY, e.key)
            b.writeStr16(rowOff + CodeMetaRowSchema.OFF_VALUE, e.value)
            rowOff += CodeMetaRowSchema.ROW_SIZE
        }

        return b.finish()
    }

    private fun writeOccRows(b: BlockBuilder, elem0: Int, cols: EncodedColumns) {
        val occPid = cols.occPid
        val occSid = cols.occSid
        val occSL = cols.occSL
        val occSC = cols.occSC
        val occEL = cols.occEL
        val occEC = cols.occEC
        val occRoles = cols.occRoles
        val occTexts = cols.occTexts
        var rowOff = elem0
        for (i in 0 until cols.occCount) {
            b.putI32(rowOff + CodeOccRowSchema.OFF_PATHID, occPid[i])
            b.putI32(rowOff + CodeOccRowSchema.OFF_SYMBOLID, occSid[i])
            b.putI32(rowOff + CodeOccRowSchema.OFF_STARTLINE, occSL[i])
            b.putI32(rowOff + CodeOccRowSchema.OFF_STARTCOL, occSC[i])
            b.putI32(rowOff + CodeOccRowSchema.OFF_ENDLINE, occEL[i])
            b.putI32(rowOff + CodeOccRowSchema.OFF_ENDCOL, occEC[i])
            b.putI32(rowOff + CodeOccRowSchema.OFF_ROLES, occRoles[i])
            b.writeStr16(rowOff + CodeOccRowSchema.OFF_TEXT, occTexts[i])
            rowOff += CodeOccRowSchema.ROW_SIZE
        }
    }

    private fun writeSymRows(
        b: BlockBuilder,
        elem0: Int,
        cols: EncodedColumns,
        csr: EncodedCsr,
        symRelStart: IntArray,
        symRelCount: IntArray,
    ) {
        val sortedSymbols = cols.sortedSymbols
        val rawMap = cols.rawSymbolByIdentity
        var rowOff = elem0
        for (sid in sortedSymbols.indices) {
            val id = sortedSymbols[sid]
            b.writeStr16(rowOff + CodeSymbolRowSchema.OFF_IDENTITY, id)
            b.writeStr16(rowOff + CodeSymbolRowSchema.OFF_RAWSYMBOL, rawMap[id] ?: id)
            b.putI32(rowOff + CodeSymbolRowSchema.OFF_OCCSTART, csr.symOccStart[sid])
            b.putI32(rowOff + CodeSymbolRowSchema.OFF_OCCCOUNT, csr.symOccCount[sid])
            b.putI32(rowOff + CodeSymbolRowSchema.OFF_RELSTART, symRelStart[sid])
            b.putI32(rowOff + CodeSymbolRowSchema.OFF_RELCOUNT, symRelCount[sid])
            b.putI32(rowOff + CodeSymbolRowSchema.OFF_BESTOCCIDX, csr.symBestOcc[sid])
            b.putI32(rowOff + CodeSymbolRowSchema.OFF_PORTFLAGS, csr.symPortFlags[sid])
            rowOff += CodeSymbolRowSchema.ROW_SIZE
        }
    }

    private fun updatePortFlags(flags: Int, isDef: Boolean): Int =
        if (isDef) {
            if ((flags and (CodeIndexRootLayout.FLAG_HAS_DEF or CodeIndexRootLayout.FLAG_HAS_REF)) == 0) {
                flags or CodeIndexRootLayout.FLAG_HAS_DEF or CodeIndexRootLayout.FLAG_DEF_FIRST
            } else {
                flags or CodeIndexRootLayout.FLAG_HAS_DEF
            }
        } else {
            flags or CodeIndexRootLayout.FLAG_HAS_REF
        }

    fun writeAtomic(bytes: ByteArray, destination: Path) {
        val parent = destination.parent ?: Path.of(".")
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, ".reaktor-index-", ".rstruct.tmp")
        try {
            Files.write(tmp, bytes)
            Files.move(tmp, destination, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun openMapped(
        file: Path,
        expectedRoot: Path,
        read: (String) -> CodeDocument,
        verifyDigest: Boolean = true,
        verifyFull: Boolean = false,
        limits: RsLimits = RsLimits(),
    ): CodeSemanticIndex {
        val mapped = if (verifyFull) {
            val all = Files.readAllBytes(file)
            MappedBlock.fromNativeBytes(
                bytes = all,
                verifyFull = true,
                verifyDigest = verifyDigest,
                limits = limits,
            )
        } else {
            MappedBlock.openReadOnly(file, verifyDigest = verifyDigest, limits = limits)
        }
        return try {
            bindMapped(mapped, expectedRoot, read)
        } catch (t: Throwable) {
            runCatching { mapped.close() }
            throw t
        }
    }

    internal fun bindMapped(
        mapped: MappedBlock,
        expectedRoot: Path,
        read: (String) -> CodeDocument,
    ): CodeSemanticIndex {
        val view = mapped.view
        require(view.shapeCount() == CodeIndexRootLayout.SHAPE_COUNT) {
            "Semantic index schema mismatch: expected ${CodeIndexRootLayout.SHAPE_COUNT} shapes, found ${view.shapeCount()}"
        }
        val shapeTableOff = view.getU32(StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong()) * 8L
        require(view.getI64(shapeTableOff + 0L * StructSpec.SHAPE_SIZE_BYTES) == CodeOccRowSchema.FINGERPRINT) {
            "Semantic index schema mismatch: CodeOccRow fingerprint differs"
        }
        require(view.getI64(shapeTableOff + 1L * StructSpec.SHAPE_SIZE_BYTES) == CodeSymbolRowSchema.FINGERPRINT) {
            "Semantic index schema mismatch: CodeSymbolRow fingerprint differs"
        }
        require(view.getI64(shapeTableOff + 2L * StructSpec.SHAPE_SIZE_BYTES) == CodePathRowSchema.FINGERPRINT) {
            "Semantic index schema mismatch: CodePathRow fingerprint differs"
        }
        require(view.getI64(shapeTableOff + 3L * StructSpec.SHAPE_SIZE_BYTES) == CodeNameRowSchema.FINGERPRINT) {
            "Semantic index schema mismatch: CodeNameRow fingerprint differs"
        }
        require(view.getI64(shapeTableOff + 4L * StructSpec.SHAPE_SIZE_BYTES) == CodeMetaRowSchema.FINGERPRINT) {
            "Semantic index schema mismatch: CodeMetaRow fingerprint differs"
        }
        require(view.getI64(shapeTableOff + 5L * StructSpec.SHAPE_SIZE_BYTES) == CodeIndexRootLayout.rootFingerprint) {
            "Semantic index schema mismatch: CodeIndexRoot fingerprint differs"
        }
        require(view.rootKind() == SlotKind.REF && view.rootShapeId() == CodeIndexRootLayout.SID_ROOT) {
            "Semantic index root slot is not a CodeIndexRoot REF"
        }

        val rootRowOff = view.rootRef() * 8L
        val formatVersion = view.getI32(rootRowOff + CodeIndexRootLayout.offFormatVersion.toLong())
        require(formatVersion == CodeIndexRootLayout.FORMAT_VERSION) {
            "Unsupported semantic index struct format version: $formatVersion"
        }

        val realRoot = expectedRoot.toRealPath()
        val storedRoot = view.readStr16(rootRowOff + CodeIndexRootLayout.offRootPath.toLong())
        require(storedRoot == realRoot.toString()) { "SCIP index belongs to another workspace" }

        val sourceDigest = view.readStr16(rootRowOff + CodeIndexRootLayout.offSourceDigest.toLong())
        val digest = sourceDigest.ifEmpty { view.digest128Hex() }
        val provider = view.readStr16(rootRowOff + CodeIndexRootLayout.offProvider.toLong())
        val compiler = view.readStr16(rootRowOff + CodeIndexRootLayout.offCompiler.toLong())
        val target = view.readStr16(rootRowOff + CodeIndexRootLayout.offTarget.toLong())

        val occurrencesView = CodeOccRowFfmArrayView.fromArrayRef(view, view.getU32(rootRowOff + CodeIndexRootLayout.offOccurrences.toLong()))
        val symbolsView = CodeSymbolRowFfmArrayView.fromArrayRef(view, view.getU32(rootRowOff + CodeIndexRootLayout.offSymbols.toLong()))
        val pathsView = CodePathRowFfmArrayView.fromArrayRef(view, view.getU32(rootRowOff + CodeIndexRootLayout.offPaths.toLong()))
        val namesView = CodeNameRowFfmArrayView.fromArrayRef(view, view.getU32(rootRowOff + CodeIndexRootLayout.offNames.toLong()))

        val obsRef = view.getU32(rootRowOff + CodeIndexRootLayout.offOccBySymbol.toLong())
        val obpRef = view.getU32(rootRowOff + CodeIndexRootLayout.offOccByPath.toLong())
        val relRef = view.getU32(rootRowOff + CodeIndexRootLayout.offRelTargets.toLong())
        val bonRef = view.getU32(rootRowOff + CodeIndexRootLayout.offBestOccByName.toLong())

        val inputsView = CodeMetaRowFfmArrayView.fromArrayRef(view, view.getU32(rootRowOff + CodeIndexRootLayout.offInputs.toLong()))
        val binaryInputsView = CodeMetaRowFfmArrayView.fromArrayRef(view, view.getU32(rootRowOff + CodeIndexRootLayout.offBinaryInputs.toLong()))

        val backing = MappedSemanticBacking(
            mapped = mapped,
            rootPath = realRoot,
            digest = digest,
            blockDigestHex = view.digest128Hex(),
            provider = provider,
            target = target,
            occurrencesView = occurrencesView,
            symbolsView = symbolsView,
            pathsView = pathsView,
            namesView = namesView,
            inputsView = inputsView,
            binaryInputsView = binaryInputsView,
            occBySymbolElem0 = view.arrayElem0(obsRef),
            occBySymbolLen = view.arrayLength(obsRef),
            occByPathElem0 = view.arrayElem0(obpRef),
            occByPathLen = view.arrayLength(obpRef),
            relTargetsElem0 = view.arrayElem0(relRef),
            relTargetsLen = view.arrayLength(relRef),
            bestOccByNameElem0 = view.arrayElem0(bonRef),
            bestOccByNameLen = view.arrayLength(bonRef),
            readDocument = read,
        )
        return CodeSemanticIndex.fromMappedBacking(
            digest = digest,
            provider = provider,
            compiler = compiler,
            target = target,
            backing = backing,
        )
    }

    private fun sortPathIndices(a: IntArray, from: Int, to: Int, rawPaths: Array<String>) {
        sortIntArray(a, from, to) { x, y -> compareUnsignedUtf8(rawPaths[x], rawPaths[y]) }
    }

    private fun sortPathOccurrences(a: IntArray, from: Int, to: Int, sl: IntArray, sc: IntArray, el: IntArray, ec: IntArray) {
        sortIntArray(a, from, to) { x, y ->
            var d = sl[x] - sl[y]
            if (d != 0) return@sortIntArray d
            d = sc[x] - sc[y]
            if (d != 0) return@sortIntArray d
            d = el[x] - el[y]
            if (d != 0) return@sortIntArray d
            d = ec[x] - ec[y]
            if (d != 0) return@sortIntArray d
            x - y
        }
    }

    private fun sortSymbolOccurrences(
        a: IntArray,
        from: Int,
        to: Int,
        pids: IntArray,
        sl: IntArray,
        sc: IntArray,
        el: IntArray,
        ec: IntArray,
        sortedPaths: Array<String>,
        pathsUtf16Monotone: Boolean,
    ) {
        if (pathsUtf16Monotone) {
            sortIntArray(a, from, to) { x, y ->
                var d = pids[x] - pids[y]
                if (d != 0) return@sortIntArray d
                d = sl[x] - sl[y]
                if (d != 0) return@sortIntArray d
                d = sc[x] - sc[y]
                if (d != 0) return@sortIntArray d
                d = el[x] - el[y]
                if (d != 0) return@sortIntArray d
                ec[x] - ec[y]
            }
            return
        }
        sortIntArray(a, from, to) { x, y ->
            val px = pids[x]
            val py = pids[y]
            if (px != py) {
                val cmp = sortedPaths[px].compareTo(sortedPaths[py])
                if (cmp != 0) return@sortIntArray cmp
            }
            var d = sl[x] - sl[y]
            if (d != 0) return@sortIntArray d
            d = sc[x] - sc[y]
            if (d != 0) return@sortIntArray d
            d = el[x] - el[y]
            if (d != 0) return@sortIntArray d
            ec[x] - ec[y]
        }
    }

    private fun sortNameMatches(
        a: IntArray,
        from: Int,
        to: Int,
        pids: IntArray,
        sl: IntArray,
        sc: IntArray,
        sids: IntArray,
        sortedPaths: Array<String>,
        sortedSymbols: Array<String>,
        pathsUtf16Monotone: Boolean,
    ) {
        sortIntArray(a, from, to) { x, y ->
            val px = pids[x]
            val py = pids[y]
            if (px != py) {
                val cmp = if (pathsUtf16Monotone) px - py else sortedPaths[px].compareTo(sortedPaths[py])
                if (cmp != 0) return@sortIntArray cmp
            }
            var d = sl[x] - sl[y]
            if (d != 0) return@sortIntArray d
            d = sc[x] - sc[y]
            if (d != 0) return@sortIntArray d
            sortedSymbols[sids[x]].compareTo(sortedSymbols[sids[y]])
        }
    }

    private val EMPTY_INT_ARRAY = IntArray(0)
}

/** In-place iterative primitive IntArray quicksort + insertion sort (zero boxing, zero stack alloc for small slices). */
internal inline fun sortIntArray(a: IntArray, from: Int, to: Int, cmp: (Int, Int) -> Int) {
    val len = to - from
    if (len <= 1) return
    if (len <= 20) {
        for (i in (from + 1) until to) {
            val v = a[i]
            var j = i - 1
            while (j >= from && cmp(a[j], v) > 0) {
                a[j + 1] = a[j]
                j--
            }
            a[j + 1] = v
        }
        return
    }
    val stackLo = IntArray(64)
    val stackHi = IntArray(64)
    var sp = 1
    stackLo[0] = from
    stackHi[0] = to - 1
    while (sp > 0) {
        sp--
        var l = stackLo[sp]
        var h = stackHi[sp]
        while (h - l > 16) {
            val mid = (l + h) ushr 1
            if (cmp(a[mid], a[l]) < 0) { val t = a[l]; a[l] = a[mid]; a[mid] = t }
            if (cmp(a[h], a[l]) < 0) { val t = a[l]; a[l] = a[h]; a[h] = t }
            if (cmp(a[h], a[mid]) < 0) { val t = a[mid]; a[mid] = a[h]; a[h] = t }
            val pivot = a[mid]
            var i = l
            var j = h
            while (i <= j) {
                while (cmp(a[i], pivot) < 0) i++
                while (cmp(a[j], pivot) > 0) j--
                if (i <= j) {
                    val t = a[i]; a[i] = a[j]; a[j] = t
                    i++; j--
                }
            }
            if (j - l < h - i) {
                if (i < h) { stackLo[sp] = i; stackHi[sp] = h; sp++ }
                h = j
            } else {
                if (l < j) { stackLo[sp] = l; stackHi[sp] = j; sp++ }
                l = i
            }
        }
        for (i in (l + 1)..h) {
            val v = a[i]
            var j = i - 1
            while (j >= l && cmp(a[j], v) > 0) {
                a[j + 1] = a[j]
                j--
            }
            a[j + 1] = v
        }
    }
}

internal class MappedSemanticBacking(
    val mapped: MappedBlock,
    private val rootPath: Path,
    private val digest: String,
    val blockDigestHex: String,
    private val provider: String,
    private val target: String,
    val occurrencesView: CodeOccRowFfmArrayView,
    val symbolsView: CodeSymbolRowFfmArrayView,
    val pathsView: CodePathRowFfmArrayView,
    val namesView: CodeNameRowFfmArrayView,
    private val inputsView: CodeMetaRowFfmArrayView,
    private val binaryInputsView: CodeMetaRowFfmArrayView,
    private val occBySymbolElem0: Long,
    private val occBySymbolLen: Int,
    private val occByPathElem0: Long,
    private val occByPathLen: Int,
    private val relTargetsElem0: Long,
    private val relTargetsLen: Int,
    private val bestOccByNameElem0: Long,
    private val bestOccByNameLen: Int,
    private val readDocument: (String) -> CodeDocument,
) : AutoCloseable {
    private class PublishedLineStarts(val starts: IntArray)

    private val view: FfmBlockView = mapped.view
    private val occElem0: Long = occurrencesView.elem0
    private val pathsElem0: Long = pathsView.elem0
    private val symbolsElem0: Long = symbolsView.elem0
    private val namesElem0: Long = namesView.elem0
    private val pathsUtf16Monotone: Boolean =
        pathsView.length == 0 || (pathsView.portFlagsAt(0) and CodeIndexRootLayout.FLAG_PATHS_UTF16_MONOTONE) != 0
    private val scope: String = "code:$rootPath:$target"
    private val docCache = arrayOfNulls<CodeDocument>(pathsView.length)
    private val startsCache = arrayOfNulls<PublishedLineStarts>(pathsView.length)
    private val pathCache = arrayOfNulls<String>(pathsView.length)
    private val digestCache = arrayOfNulls<String>(pathsView.length)

    // Lazy per-file node/port string & attribute caches (tiny: 1 slot per file touched by sourceGraph).
    private val fileNodeIdCache = arrayOfNulls<String>(pathsView.length)
    private val fileDefPortIdCache = arrayOfNulls<String>(pathsView.length)
    private val fileRefPortIdCache = arrayOfNulls<String>(pathsView.length)
    private val fileAttrsCache = arrayOfNulls<Map<String, String>>(pathsView.length)
    private val sharedSymbolAttrs: Map<String, String> = mapOf("indexDigest" to digest, "provider" to provider)

    val inputsMap: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) { buildMetaMap(inputsView) }
    val binaryInputsMap: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) { buildMetaMap(binaryInputsView) }

    private fun buildMetaMap(meta: CodeMetaRowFfmArrayView): Map<String, String> {
        val len = meta.length
        if (len == 0) return emptyMap()
        val out = LinkedHashMap<String, String>(len * 2)
        for (i in 0 until len) out[meta.keyAt(i)] = meta.valueAt(i)
        return out
    }

    private fun cachedPath(pid: Int): String = pathCache[pid] ?: pathsView.pathAt(pid).also { pathCache[pid] = it }
    private fun cachedDigest(pid: Int): String = digestCache[pid] ?: pathsView.sourceDigestAt(pid).also { digestCache[pid] = it }
    private fun cachedFileNodeId(pid: Int): String = fileNodeIdCache[pid] ?: "$scope/file:${cachedPath(pid)}".also { fileNodeIdCache[pid] = it }
    private fun cachedFileDefPortId(pid: Int): String = fileDefPortIdCache[pid] ?: "${cachedFileNodeId(pid)}/consume:definition:code.definition".also { fileDefPortIdCache[pid] = it }
    private fun cachedFileRefPortId(pid: Int): String = fileRefPortIdCache[pid] ?: "${cachedFileNodeId(pid)}/consume:reference:code.reference".also { fileRefPortIdCache[pid] = it }
    private fun cachedFileAttrs(pid: Int): Map<String, String> = fileAttrsCache[pid] ?: mapOf(
        "sourceDigest" to cachedDigest(pid),
        "provider" to provider,
        "indexDigest" to digest,
    ).also { fileAttrsCache[pid] = it }

    private val pathIdsByDocOrder: IntArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val out = IntArray(pathsView.length)
        for (pid in 0 until pathsView.length) out[pathsView.docOrderAt(pid)] = pid
        out
    }

    val documentsMap: Map<String, CodeDocument> = object : AbstractMap<String, CodeDocument>() {
        override val size: Int get() = pathsView.length
        override fun containsKey(key: String): Boolean = findPathId(key) >= 0
        override fun get(key: String): CodeDocument? {
            val pid = findPathId(key)
            if (pid < 0) return null
            return documentForPathId(pid, key)
        }
        override val entries: Set<Map.Entry<String, CodeDocument>>
            get() {
                val out = LinkedHashSet<Map.Entry<String, CodeDocument>>(pathsView.length * 2)
                for (pid in pathIdsByDocOrder) {
                    val p = cachedPath(pid)
                    out.add(java.util.AbstractMap.SimpleImmutableEntry(p, documentForPathId(pid, p)))
                }
                return out
            }
    }

    val occurrencesList: List<CodeOccurrence> = object : AbstractList<CodeOccurrence>(), RandomAccess {
        override val size: Int get() = occurrencesView.length
        override fun get(index: Int): CodeOccurrence {
            if (index !in 0 until size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
            return materializeOccurrence(index)
        }
    }

    val graph: GraphShape by lazy(LazyThreadSafetyMode.PUBLICATION) { buildFullGraph() }

    private fun occRowOff(occIdx: Int): Long = occElem0 + occIdx.toLong() * CodeOccRowSchema.ROW_SIZE.toLong()

    fun occBySymbolAt(i: Int): Int = view.getI32(occBySymbolElem0 + i.toLong() * 4L)
    fun occByPathAt(i: Int): Int = view.getI32(occByPathElem0 + i.toLong() * 4L)
    fun relTargetAt(i: Int): Int = view.getI32(relTargetsElem0 + i.toLong() * 4L)
    fun bestOccByNameAt(i: Int): Int = view.getI32(bestOccByNameElem0 + i.toLong() * 4L)

    fun findPathId(path: String): Int {
        var lo = 0
        var hi = pathsView.length - 1
        if (FfmBlockView.isAscii(path)) {
            val prefixBe = FfmBlockView.packAsciiPrefix8Be(path)
            val stride = CodePathRowSchema.ROW_SIZE.toLong()
            val fieldOff = CodePathRowSchema.OFF_PATH.toLong()
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = view.compareStr16Ascii(pathsElem0 + mid.toLong() * stride + fieldOff, path, prefixBe)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }
        val utf8 = path.encodeToByteArray()
        val prefixBe = FfmBlockView.packPrefix8Be(utf8)
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = pathsView.comparePathUtf8At(mid, utf8, prefixBe)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    fun findSymbolId(identity: String): Int {
        var lo = 0
        var hi = symbolsView.length - 1
        if (FfmBlockView.isAscii(identity)) {
            val prefixBe = FfmBlockView.packAsciiPrefix8Be(identity)
            val stride = CodeSymbolRowSchema.ROW_SIZE.toLong()
            val fieldOff = CodeSymbolRowSchema.OFF_IDENTITY.toLong()
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = view.compareStr16Ascii(symbolsElem0 + mid.toLong() * stride + fieldOff, identity, prefixBe)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }
        val utf8 = identity.encodeToByteArray()
        val prefixBe = FfmBlockView.packPrefix8Be(utf8)
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = symbolsView.compareIdentityUtf8At(mid, utf8, prefixBe)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    fun findNameId(name: String): Int {
        var lo = 0
        var hi = namesView.length - 1
        if (FfmBlockView.isAscii(name)) {
            val prefixBe = FfmBlockView.packAsciiPrefix8Be(name)
            val stride = CodeNameRowSchema.ROW_SIZE.toLong()
            val fieldOff = CodeNameRowSchema.OFF_TEXT.toLong()
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = view.compareStr16Ascii(namesElem0 + mid.toLong() * stride + fieldOff, name, prefixBe)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }
        val utf8 = name.encodeToByteArray()
        val prefixBe = FfmBlockView.packPrefix8Be(utf8)
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = namesView.compareTextUtf8At(mid, utf8, prefixBe)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    fun documentForPath(path: String): CodeDocument {
        val pid = findPathId(path)
        require(pid >= 0) { "File is outside this indexed target: $path" }
        return documentForPathId(pid, path)
    }

    private fun documentForPathId(pid: Int, path: String): CodeDocument {
        docCache[pid]?.let { return it }
        val loaded = readDocument(path)
        require(loaded.digest == cachedDigest(pid)) { "SCIP source is unbound or stale: $path" }
        docCache[pid] = loaded
        return loaded
    }

    fun lineStarts(path: String): IntArray = lineStartsForPathId(findPathIdChecked(path), path)

    private fun findPathIdChecked(path: String): Int {
        val pid = findPathId(path)
        require(pid >= 0) { "File is outside this indexed target: $path" }
        return pid
    }

    private fun lineStartsForPathId(pid: Int, path: String): IntArray {
        startsCache[pid]?.let { return it.starts }
        val text = documentForPathId(pid, path).text
        var count = 1
        for (i in text.indices) if (text[i] == '\n') count++
        val arr = IntArray(count)
        var k = 1
        for (i in text.indices) if (text[i] == '\n') arr[k++] = i + 1
        startsCache[pid] = PublishedLineStarts(arr)
        return arr
    }

    fun offsetForPathId(pid: Int, path: String, position: CodePosition): Int {
        val document = documentForPathId(pid, path)
        val lines = lineStartsForPathId(pid, path)
        require(position.line in lines.indices && position.column >= 0)
        val start = lines[position.line]
        val end = if (position.line + 1 < lines.size) lines[position.line + 1] - 1 else document.text.length
        val contentEnd = if (end > start && document.text[end - 1] == '\r') end - 1 else end
        require(position.column <= contentEnd - start) { "Position is outside the source line" }
        val offset = start + position.column
        require(offset == 0 || offset == document.text.length || !(document.text[offset - 1].isHighSurrogate() && document.text[offset].isLowSurrogate())) {
            "Position splits a UTF-16 surrogate pair"
        }
        return offset
    }

    fun offset(path: String, position: CodePosition): Int =
        offsetForPathId(findPathIdChecked(path), path, position)

    fun documentDigestsInOrder(): List<Pair<String, String>> =
        pathIdsByDocOrder.map { pid -> cachedPath(pid) to cachedDigest(pid) }

    fun exportRelationships(): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        for (sid in 0 until symbolsView.length) {
            val rc = symbolsView.relCountAt(sid)
            if (rc > 0) {
                val rs = symbolsView.relStartAt(sid)
                val targets = ArrayList<String>(rc)
                for (i in 0 until rc) targets.add(symbolsView.identityAt(relTargetAt(rs + i)))
                out[symbolsView.identityAt(sid)] = targets
            }
        }
        return out
    }

    fun materializeOccurrence(occIdx: Int): CodeOccurrence {
        val rowOff = occRowOff(occIdx)
        val sid = view.getI32(rowOff + CodeOccRowSchema.OFF_SYMBOLID.toLong())
        return materializeOccurrenceWithSymbolAndText(occIdx, symbolsView.rawSymbolAt(sid), null)
    }

    private fun materializeOccurrenceWithSymbolAndText(occIdx: Int, rawSymbol: String, knownText: String?): CodeOccurrence {
        val rowOff = occRowOff(occIdx)
        val pid = view.getI32(rowOff + CodeOccRowSchema.OFF_PATHID.toLong())
        val startLine = view.getI32(rowOff + CodeOccRowSchema.OFF_STARTLINE.toLong())
        val startCol = view.getI32(rowOff + CodeOccRowSchema.OFF_STARTCOL.toLong())
        val endLine = view.getI32(rowOff + CodeOccRowSchema.OFF_ENDLINE.toLong())
        val endCol = view.getI32(rowOff + CodeOccRowSchema.OFF_ENDCOL.toLong())
        val roles = view.getI32(rowOff + CodeOccRowSchema.OFF_ROLES.toLong())
        val text = knownText ?: view.readStr16(rowOff + CodeOccRowSchema.OFF_TEXT.toLong())
        return CodeOccurrence(
            symbol = rawSymbol,
            path = cachedPath(pid),
            digest = cachedDigest(pid),
            span = CodeSpan(CodePosition(startLine, startCol), CodePosition(endLine, endCol)),
            roles = roles,
            text = text,
        )
    }

    private fun selectedOccIdxAt(pid: Int, at: CodePosition): Int {
        val start = pathsView.occStartAt(pid)
        val count = pathsView.occCountAt(pid)
        val atLine = at.line
        val atCol = at.column
        val hasMultiline = (pathsView.portFlagsAt(pid) and CodeIndexRootLayout.FLAG_HAS_MULTILINE) != 0

        val scanLo: Int
        val scanHi: Int
        if (!hasMultiline) {
            var lo = 0
            var hi = count
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val sl = view.getI32(occRowOff(occByPathAt(start + mid)) + CodeOccRowSchema.OFF_STARTLINE.toLong())
                if (sl < atLine) lo = mid + 1 else hi = mid
            }
            scanLo = lo
            scanHi = count
        } else {
            var lo = 0
            var hi = count
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val sl = view.getI32(occRowOff(occByPathAt(start + mid)) + CodeOccRowSchema.OFF_STARTLINE.toLong())
                if (sl <= atLine) lo = mid + 1 else hi = mid
            }
            scanLo = 0
            scanHi = lo
        }

        var firstOccIdx = -1
        var firstSymId = -1
        var distinctCount = 0
        var extraSyms: IntArray? = null
        var extraLen = 0

        for (i in scanLo until scanHi) {
            val occIdx = occByPathAt(start + i)
            val rowOff = occRowOff(occIdx)
            val sl = view.getI32(rowOff + CodeOccRowSchema.OFF_STARTLINE.toLong())
            if (sl > atLine) break
            val sc = view.getI32(rowOff + CodeOccRowSchema.OFF_STARTCOL.toLong())
            if (sl == atLine && sc > atCol) break
            val el = view.getI32(rowOff + CodeOccRowSchema.OFF_ENDLINE.toLong())
            if (el < atLine) continue
            val ec = view.getI32(rowOff + CodeOccRowSchema.OFF_ENDCOL.toLong())
            if (el == atLine && atCol >= ec) continue

            val sid = view.getI32(rowOff + CodeOccRowSchema.OFF_SYMBOLID.toLong())
            if (distinctCount == 0) {
                firstOccIdx = occIdx
                firstSymId = sid
                distinctCount = 1
            } else if (sid != firstSymId) {
                var seen = false
                for (k in 0 until extraLen) if (extraSyms!![k] == sid) { seen = true; break }
                if (!seen) {
                    if (extraSyms == null) extraSyms = IntArray(4)
                    else if (extraLen == extraSyms.size) extraSyms = extraSyms.copyOf(extraLen * 2)
                    extraSyms[extraLen++] = sid
                    distinctCount++
                }
            }
        }
        require(distinctCount == 1) { "Position must select exactly one indexed symbol; found $distinctCount" }
        return firstOccIdx
    }

    fun selectedAt(path: String, at: CodePosition): CodeOccurrence {
        val pid = findPathIdChecked(path)
        offsetForPathId(pid, path, at)
        return materializeOccurrence(selectedOccIdxAt(pid, at))
    }

    private fun collectRelatedSymbolIds(initialSid: Int): IntArray {
        val rc0 = symbolsView.relCountAt(initialSid)
        if (rc0 == 0) return intArrayOf(initialSid)
        var buf = IntArray(minOf(256, maxOf(8, rc0 * 2 + 2)))
        var count = 0
        var head = 0
        buf[count++] = initialSid
        while (head < count) {
            val cur = buf[head++]
            val rs = symbolsView.relStartAt(cur)
            val rc = symbolsView.relCountAt(cur)
            for (i in 0 until rc) {
                val target = relTargetAt(rs + i)
                var exists = false
                for (k in 0 until count) if (buf[k] == target) { exists = true; break }
                if (!exists) {
                    require(count < 256) { "Symbol relationship expansion is too large" }
                    if (count == buf.size) buf = buf.copyOf(minOf(256, buf.size * 2))
                    buf[count++] = target
                }
            }
        }
        return if (count == buf.size) buf else buf.copyOf(count)
    }

    /**
     * Linear O(N) k-way merge of pre-sorted `occBySymbol` slices.
     * Pre-loads each stream's head `(pid, sl, sc, el, ec)` once so each occurrence row is read
     * from MemorySegment exactly ONCE (replaces O(N log N) quicksort!).
     */
    private fun mergeSortedSymbolSlices(syms: IntArray): IntArray {
        val k = syms.size
        val cur = IntArray(k)
        val end = IntArray(k)
        val headOcc = IntArray(k)
        val headPid = IntArray(k)
        val headSL = IntArray(k)
        val headSC = IntArray(k)
        val headEL = IntArray(k)
        val headEC = IntArray(k)
        var total = 0
        var active = 0

        for (s in 0 until k) {
            val sid = syms[s]
            val oc = symbolsView.occCountAt(sid)
            if (oc == 0) continue
            val os = symbolsView.occStartAt(sid)
            val idx = active++
            cur[idx] = os
            end[idx] = os + oc
            total += oc
            val oi = occBySymbolAt(os)
            headOcc[idx] = oi
            val r = occRowOff(oi)
            headPid[idx] = view.getI32(r + CodeOccRowSchema.OFF_PATHID.toLong())
            headSL[idx] = view.getI32(r + CodeOccRowSchema.OFF_STARTLINE.toLong())
            headSC[idx] = view.getI32(r + CodeOccRowSchema.OFF_STARTCOL.toLong())
            headEL[idx] = view.getI32(r + CodeOccRowSchema.OFF_ENDLINE.toLong())
            headEC[idx] = view.getI32(r + CodeOccRowSchema.OFF_ENDCOL.toLong())
        }

        if (active == 0) return EMPTY_INT_ARRAY
        if (active == 1) {
            val os = cur[0]
            val out = IntArray(total)
            for (i in 0 until total) out[i] = occBySymbolAt(os + i)
            return out
        }

        val out = IntArray(total)
        var outPos = 0
        val monotone = pathsUtf16Monotone
        while (active > 1) {
            var best = 0
            for (i in 1 until active) {
                val pA = headPid[i]
                val pB = headPid[best]
                val cmp = if (pA != pB) {
                    if (monotone) pA - pB else cachedPath(pA).compareTo(cachedPath(pB))
                } else {
                    var d = headSL[i] - headSL[best]
                    if (d == 0) d = headSC[i] - headSC[best]
                    if (d == 0) d = headEL[i] - headEL[best]
                    if (d == 0) d = headEC[i] - headEC[best]
                    d
                }
                if (cmp < 0) best = i
            }
            out[outPos++] = headOcc[best]
            val nextPos = cur[best] + 1
            if (nextPos < end[best]) {
                cur[best] = nextPos
                val oi = occBySymbolAt(nextPos)
                headOcc[best] = oi
                val r = occRowOff(oi)
                headPid[best] = view.getI32(r + CodeOccRowSchema.OFF_PATHID.toLong())
                headSL[best] = view.getI32(r + CodeOccRowSchema.OFF_STARTLINE.toLong())
                headSC[best] = view.getI32(r + CodeOccRowSchema.OFF_STARTCOL.toLong())
                headEL[best] = view.getI32(r + CodeOccRowSchema.OFF_ENDLINE.toLong())
                headEC[best] = view.getI32(r + CodeOccRowSchema.OFF_ENDCOL.toLong())
            } else {
                // Swap-remove exhausted stream
                val last = active - 1
                if (best != last) {
                    cur[best] = cur[last]
                    end[best] = end[last]
                    headOcc[best] = headOcc[last]
                    headPid[best] = headPid[last]
                    headSL[best] = headSL[last]
                    headSC[best] = headSC[last]
                    headEL[best] = headEL[last]
                    headEC[best] = headEC[last]
                }
                active = last
            }
        }
        // Drain final remaining stream directly
        var p = cur[0]
        val e = end[0]
        if (p < e) {
            out[outPos++] = headOcc[0]
            p++
            while (p < e) out[outPos++] = occBySymbolAt(p++)
        }
        return out
    }

    private fun materializeBatch(occIndices: IntArray, count: Int): List<CodeOccurrence> {
        if (count == 0) return emptyList()
        val out = ArrayList<CodeOccurrence>(count)
        var lastSid = -1
        var lastRawSymbol = ""
        var lastTextW0 = 0L
        var lastTextW1 = 0L
        var lastTextStr: String? = null
        var symCacheIds: IntArray? = null
        var symCacheNames: Array<String?>? = null
        var symCacheLen = 0

        for (i in 0 until count) {
            val occIdx = occIndices[i]
            val rowOff = occRowOff(occIdx)
            val sid = view.getI32(rowOff + CodeOccRowSchema.OFF_SYMBOLID.toLong())
            val rawSym = if (sid == lastSid) {
                lastRawSymbol
            } else {
                var found: String? = null
                if (symCacheIds != null) {
                    for (k in 0 until symCacheLen) {
                        if (symCacheIds[k] == sid) { found = symCacheNames!![k]; break }
                    }
                }
                val resolved = found ?: symbolsView.rawSymbolAt(sid).also { s ->
                    var cIds = symCacheIds
                    var cNames = symCacheNames
                    if (cIds == null || cNames == null) {
                        cIds = IntArray(8)
                        cNames = arrayOfNulls(8)
                        symCacheIds = cIds
                        symCacheNames = cNames
                    } else if (symCacheLen == cIds.size) {
                        cIds = cIds.copyOf(symCacheLen * 2)
                        cNames = cNames.copyOf(symCacheLen * 2)
                        symCacheIds = cIds
                        symCacheNames = cNames
                    }
                    cIds[symCacheLen] = sid
                    cNames[symCacheLen] = s
                    symCacheLen++
                }
                lastSid = sid
                lastRawSymbol = resolved
                resolved
            }

            val textOff = rowOff + CodeOccRowSchema.OFF_TEXT.toLong()
            val w0 = view.getI64(textOff)
            val w1 = view.getI64(textOff + 8L)
            val text = if (lastTextStr != null && w0 == lastTextW0 && w1 == lastTextW1) {
                lastTextStr
            } else {
                view.readStr16(textOff).also {
                    lastTextW0 = w0
                    lastTextW1 = w1
                    lastTextStr = it
                }
            }
            out.add(materializeOccurrenceWithSymbolAndText(occIdx, rawSym, text))
        }
        return out
    }

    /**
     * Returns:
     * - `-1` if [sid] has no distinct related symbols (1-symbol cluster),
     * - `otherSid >= 0` if the transitive relationship closure of [sid] is exactly `{sid, otherSid}`,
     * - `-2` if the closure has 3+ distinct symbols (use general [collectRelatedSymbolIds] + k-way merge).
     */
    private fun classifyCluster(sid: Int): Int {
        val rc = symbolsView.relCountAt(sid)
        if (rc == 0) return -1
        if (rc == 1) {
            val other = relTargetAt(symbolsView.relStartAt(sid))
            if (other == sid) return -1
            val orc = symbolsView.relCountAt(other)
            if (orc == 0) return other
            if (orc == 1) {
                val back = relTargetAt(symbolsView.relStartAt(other))
                if (back == sid || back == other) return other
            }
        }
        return -2
    }

    private fun compareOccSpans(rA: Long, rB: Long): Int {
        var d = view.getI32(rA + CodeOccRowSchema.OFF_STARTLINE.toLong()) - view.getI32(rB + CodeOccRowSchema.OFF_STARTLINE.toLong())
        if (d != 0) return d
        d = view.getI32(rA + CodeOccRowSchema.OFF_STARTCOL.toLong()) - view.getI32(rB + CodeOccRowSchema.OFF_STARTCOL.toLong())
        if (d != 0) return d
        d = view.getI32(rA + CodeOccRowSchema.OFF_ENDLINE.toLong()) - view.getI32(rB + CodeOccRowSchema.OFF_ENDLINE.toLong())
        if (d != 0) return d
        return view.getI32(rA + CodeOccRowSchema.OFF_ENDCOL.toLong()) - view.getI32(rB + CodeOccRowSchema.OFF_ENDCOL.toLong())
    }

    fun query(
        owner: CodeSemanticIndex,
        path: String,
        at: CodePosition,
        kind: String,
        limit: Int,
        omissions: (Int, Int) -> List<String>,
    ): CodeSemanticResult {
        val pid = findPathIdChecked(path)
        offsetForPathId(pid, path, at)
        val selectedIdx = selectedOccIdxAt(pid, at)
        val sid = occurrencesView.symbolIdAt(selectedIdx)
        val identity = symbolsView.identityAt(sid)
        val wantDef = kind == "definition"
        val wantRef = kind == "references"

        val chosen: IntArray
        var chosenCount = 0
        var totalMatches = 0

        val cluster = classifyCluster(sid)
        if (cluster == -1) {
            // Zero-alloc fast path: iterate single pre-sorted occBySymbol range directly!
            val os = symbolsView.occStartAt(sid)
            val oc = symbolsView.occCountAt(sid)
            chosen = IntArray(minOf(limit, oc))
            for (i in 0 until oc) {
                val occIdx = occBySymbolAt(os + i)
                if (wantDef || wantRef) {
                    val isDef = (view.getI32(occRowOff(occIdx) + CodeOccRowSchema.OFF_ROLES.toLong()) and 1) != 0
                    if (wantDef && !isDef) continue
                    if (wantRef && isDef) continue
                }
                if (chosenCount < limit) chosen[chosenCount++] = occIdx
                totalMatches++
            }
        } else if (cluster >= 0) {
            // Zero-scratch-array 1-pass 2-way streaming merge for 2-symbol related pairs!
            var pA = symbolsView.occStartAt(sid)
            val eA = pA + symbolsView.occCountAt(sid)
            var pB = symbolsView.occStartAt(cluster)
            val eB = pB + symbolsView.occCountAt(cluster)
            val totalCap = (eA - pA) + (eB - pB)
            chosen = IntArray(minOf(limit, totalCap))
            val monotone = pathsUtf16Monotone

            var occA = if (pA < eA) occBySymbolAt(pA) else -1
            var rA = if (occA >= 0) occRowOff(occA) else 0L
            var pidA = if (occA >= 0) view.getI32(rA + CodeOccRowSchema.OFF_PATHID.toLong()) else 0

            var occB = if (pB < eB) occBySymbolAt(pB) else -1
            var rB = if (occB >= 0) occRowOff(occB) else 0L
            var pidB = if (occB >= 0) view.getI32(rB + CodeOccRowSchema.OFF_PATHID.toLong()) else 0

            while (pA < eA && pB < eB) {
                val cmp = if (pidA != pidB) {
                    if (monotone) pidA - pidB else cachedPath(pidA).compareTo(cachedPath(pidB))
                } else {
                    compareOccSpans(rA, rB)
                }
                val occIdx: Int
                val rowOff: Long
                if (cmp <= 0) {
                    occIdx = occA; rowOff = rA
                    pA++
                    if (pA < eA) {
                        occA = occBySymbolAt(pA)
                        rA = occRowOff(occA)
                        pidA = view.getI32(rA + CodeOccRowSchema.OFF_PATHID.toLong())
                    }
                } else {
                    occIdx = occB; rowOff = rB
                    pB++
                    if (pB < eB) {
                        occB = occBySymbolAt(pB)
                        rB = occRowOff(occB)
                        pidB = view.getI32(rB + CodeOccRowSchema.OFF_PATHID.toLong())
                    }
                }
                if (wantDef || wantRef) {
                    val isDef = (view.getI32(rowOff + CodeOccRowSchema.OFF_ROLES.toLong()) and 1) != 0
                    if (wantDef && !isDef) continue
                    if (wantRef && isDef) continue
                }
                if (chosenCount < limit) chosen[chosenCount++] = occIdx
                totalMatches++
            }
            var remP = if (pA < eA) pA else pB
            val remE = if (pA < eA) eA else eB
            var remFirst = true
            var firstOcc = if (pA < eA) occA else occB
            var firstRow = if (pA < eA) rA else rB
            while (remP < remE) {
                val occIdx: Int
                val rowOff: Long
                if (remFirst) {
                    remFirst = false; occIdx = firstOcc; rowOff = firstRow
                } else {
                    occIdx = occBySymbolAt(remP); rowOff = occRowOff(occIdx)
                }
                remP++
                if (wantDef || wantRef) {
                    val isDef = (view.getI32(rowOff + CodeOccRowSchema.OFF_ROLES.toLong()) and 1) != 0
                    if (wantDef && !isDef) continue
                    if (wantRef && isDef) continue
                }
                if (chosenCount < limit) chosen[chosenCount++] = occIdx
                totalMatches++
            }
        } else {
            val allIndices = mergeSortedSymbolSlices(collectRelatedSymbolIds(sid))
            chosen = IntArray(minOf(limit, allIndices.size))
            for (i in allIndices.indices) {
                val occIdx = allIndices[i]
                if (wantDef || wantRef) {
                    val isDef = (view.getI32(occRowOff(occIdx) + CodeOccRowSchema.OFF_ROLES.toLong()) and 1) != 0
                    if (wantDef && !isDef) continue
                    if (wantRef && isDef) continue
                }
                if (chosenCount < limit) chosen[chosenCount++] = occIdx
                totalMatches++
            }
        }

        val materialized = materializeBatch(chosen, chosenCount)
        val notes = omissions(totalMatches, limit)
        val finalOmissions = if (wantDef && totalMatches == 0) {
            notes + "No definition is recorded in this index; the symbol may be external."
        } else {
            notes
        }
        return CodeSemanticResult(owner, identity, materialized, totalMatches, finalOmissions)
    }

    fun investigateAt(
        owner: CodeSemanticIndex,
        path: String,
        at: CodePosition,
        limit: Int,
        omissions: (Int, Int) -> List<String>,
    ): CodeInvestigation {
        val pid = findPathIdChecked(path)
        offsetForPathId(pid, path, at)
        val selectedIdx = selectedOccIdxAt(pid, at)
        val sid = occurrencesView.symbolIdAt(selectedIdx)
        return investigateBySymbol(owner, sid, selectedIdx, limit, omissions)
    }

    fun investigateSymbol(
        owner: CodeSemanticIndex,
        symbol: String,
        limit: Int,
        omissions: (Int, Int) -> List<String>,
    ): CodeInvestigation {
        val sid = findSymbolId(symbol)
        require(sid >= 0) { "Unknown symbol in this index" }
        val bestIdx = symbolsView.bestOccIdxAt(sid)
        require(bestIdx >= 0) { "No occurrence is recorded for this symbol" }
        return investigateBySymbol(owner, sid, bestIdx, limit, omissions)
    }

    private fun investigateBySymbol(
        owner: CodeSemanticIndex,
        sid: Int,
        selectedIdx: Int,
        limit: Int,
        omissions: (Int, Int) -> List<String>,
    ): CodeInvestigation {
        val identity = symbolsView.identityAt(sid)
        val cluster = classifyCluster(sid)
        val merged: IntArray?
        val total: Int
        var pA = 0
        var eA = 0
        var pB = 0
        var eB = 0
        if (cluster == -1) {
            merged = null
            pA = symbolsView.occStartAt(sid)
            total = symbolsView.occCountAt(sid)
            eA = pA + total
        } else if (cluster >= 0) {
            merged = null
            pA = symbolsView.occStartAt(sid)
            eA = pA + symbolsView.occCountAt(sid)
            pB = symbolsView.occStartAt(cluster)
            eB = pB + symbolsView.occCountAt(cluster)
            total = (eA - pA) + (eB - pB)
        } else {
            val m = mergeSortedSymbolSlices(collectRelatedSymbolIds(sid))
            merged = m
            total = m.size
        }

        val cap = minOf(limit, total.coerceAtLeast(1))
        val retainedIdx = IntArray(cap)
        retainedIdx[0] = selectedIdx
        var defWrite = 1
        var refBuf: IntArray? = null
        var refBufLen = 0
        var defs = 0
        var refs = 0

        val files = LinkedHashMap<String, Int>(minOf(32, maxOf(8, total)))
        var curPid = -1
        var curPidCount = 0

        if (cluster >= 0) {
            // 1-pass zero-scratch-array 2-way streaming accumulation!
            val monotone = pathsUtf16Monotone
            var occA = if (pA < eA) occBySymbolAt(pA) else -1
            var rA = if (occA >= 0) occRowOff(occA) else 0L
            var pidA = if (occA >= 0) view.getI32(rA + CodeOccRowSchema.OFF_PATHID.toLong()) else 0

            var occB = if (pB < eB) occBySymbolAt(pB) else -1
            var rB = if (occB >= 0) occRowOff(occB) else 0L
            var pidB = if (occB >= 0) view.getI32(rB + CodeOccRowSchema.OFF_PATHID.toLong()) else 0

            while (pA < eA || pB < eB) {
                val occIdx: Int
                val rowOff: Long
                val p: Int
                val takeA = when {
                    pB >= eB -> true
                    pA >= eA -> false
                    pidA != pidB -> (if (monotone) pidA - pidB else cachedPath(pidA).compareTo(cachedPath(pidB))) <= 0
                    else -> compareOccSpans(rA, rB) <= 0
                }
                if (takeA) {
                    occIdx = occA; rowOff = rA; p = pidA
                    pA++
                    if (pA < eA) {
                        occA = occBySymbolAt(pA)
                        rA = occRowOff(occA)
                        pidA = view.getI32(rA + CodeOccRowSchema.OFF_PATHID.toLong())
                    }
                } else {
                    occIdx = occB; rowOff = rB; p = pidB
                    pB++
                    if (pB < eB) {
                        occB = occBySymbolAt(pB)
                        rB = occRowOff(occB)
                        pidB = view.getI32(rB + CodeOccRowSchema.OFF_PATHID.toLong())
                    }
                }
                val isDef = (view.getI32(rowOff + CodeOccRowSchema.OFF_ROLES.toLong()) and 1) != 0
                if (isDef) {
                    defs++
                    if (occIdx != selectedIdx && defWrite < cap) retainedIdx[defWrite++] = occIdx
                } else {
                    refs++
                    if (occIdx != selectedIdx && defWrite + refBufLen < cap) {
                        var rb = refBuf
                        if (rb == null) { rb = IntArray(cap); refBuf = rb }
                        rb[refBufLen++] = occIdx
                    }
                }
                if (p == curPid) {
                    curPidCount++
                } else {
                    if (curPid >= 0) files[cachedPath(curPid)] = curPidCount
                    curPid = p
                    curPidCount = 1
                }
            }
        } else {
            for (i in 0 until total) {
                val occIdx = if (merged == null) occBySymbolAt(pA + i) else merged[i]
                val rowOff = occRowOff(occIdx)
                val isDef = (view.getI32(rowOff + CodeOccRowSchema.OFF_ROLES.toLong()) and 1) != 0
                val p = view.getI32(rowOff + CodeOccRowSchema.OFF_PATHID.toLong())
                if (isDef) {
                    defs++
                    if (occIdx != selectedIdx && defWrite < cap) retainedIdx[defWrite++] = occIdx
                } else {
                    refs++
                    if (occIdx != selectedIdx && defWrite + refBufLen < cap) {
                        var rb = refBuf
                        if (rb == null) { rb = IntArray(cap); refBuf = rb }
                        rb[refBufLen++] = occIdx
                    }
                }
                if (p == curPid) {
                    curPidCount++
                } else {
                    if (curPid >= 0) files[cachedPath(curPid)] = curPidCount
                    curPid = p
                    curPidCount = 1
                }
            }
        }
        if (curPid >= 0) files[cachedPath(curPid)] = curPidCount

        var retLen = defWrite
        val rbFinal = refBuf
        if (rbFinal != null) {
            for (i in 0 until refBufLen) {
                if (retLen >= cap) break
                retainedIdx[retLen++] = rbFinal[i]
            }
        }

        val retained = materializeBatch(retainedIdx, retLen)
        val result = CodeSemanticResult(owner, identity, retained, total, omissions(total, limit))
        return CodeInvestigation(result, retained[0], files, defs, refs)
    }

    /**
     * O(log N) `symbols(name)` via sorted `CodeNameRow` + `bestOccByName` index, and
     * O(log N + deg(matching symbols)) `symbols(name, path)` avoiding full-file occurrence scans.
     */
    fun symbols(name: String, path: String?, limit: Int): CodeSymbolSelection {
        if (path == null) {
            val nid = findNameId(name)
            if (nid < 0) return CodeSymbolSelection(emptyList(), 0)
            val start = namesView.matchStartAt(nid)
            val total = namesView.matchCountAt(nid)
            val take = minOf(limit, total)
            if (take == 1) {
                val occIdx = bestOccByNameAt(start)
                val sid = occurrencesView.symbolIdAt(occIdx)
                return CodeSymbolSelection(
                    listOf(materializeOccurrenceWithSymbolAndText(occIdx, symbolsView.rawSymbolAt(sid), name)),
                    total,
                )
            }
            val out = ArrayList<CodeOccurrence>(take)
            for (i in 0 until take) {
                val occIdx = bestOccByNameAt(start + i)
                val sid = occurrencesView.symbolIdAt(occIdx)
                out.add(materializeOccurrenceWithSymbolAndText(occIdx, symbolsView.rawSymbolAt(sid), name))
            }
            return CodeSymbolSelection(out, total)
        }

        val filterPid = findPathIdChecked(path)
        val nid = findNameId(name)
        if (nid < 0) return CodeSymbolSelection(emptyList(), 0)

        val nameStart = namesView.matchStartAt(nid)
        val nameCount = namesView.matchCountAt(nid)
        val ascii = FfmBlockView.isAscii(name)
        val nameUtf8 = if (ascii) null else name.encodeToByteArray()
        val prefix8Le = if (ascii) FfmBlockView.packAsciiPrefix8Le(name) else FfmBlockView.packPrefix8Le(nameUtf8!!)
        val monotone = pathsUtf16Monotone
        val occTextOff = CodeOccRowSchema.OFF_TEXT.toLong()
        val occRolesOff = CodeOccRowSchema.OFF_ROLES.toLong()

        // Fast path: check only the symbols known to carry `name` (typically 1..4 symbols!)
        // instead of scanning all 500..5,000 occurrences in `filterPid`.
        if (nameCount <= 32) {
            val bestOccs = if (nameCount == 1) null else IntArray(nameCount)
            val bestSids = if (nameCount == 1) null else IntArray(nameCount)
            var singleBestOcc = -1
            var singleBestSid = -1
            var matchCount = 0
            for (ni in 0 until nameCount) {
                val globalBestIdx = bestOccByNameAt(nameStart + ni)
                val sid = occurrencesView.symbolIdAt(globalBestIdx)
                val os = symbolsView.occStartAt(sid)
                val oc = symbolsView.occCountAt(sid)
                // occBySymbol is sorted by (path, span): first match in filterPid is earliest span,
                // first definition in filterPid is immediately optimal!
                var bestInFile = -1
                if (oc <= 16) {
                    for (i in 0 until oc) {
                        val oi = occBySymbolAt(os + i)
                        val r = occRowOff(oi)
                        if (view.getI32(r + CodeOccRowSchema.OFF_PATHID.toLong()) != filterPid) continue
                        val eq = if (ascii) view.eqStr16Ascii(r + occTextOff, name, prefix8Le) else view.eqStr16Utf8(r + occTextOff, nameUtf8!!, prefix8Le)
                        if (!eq) continue
                        val isDef = (view.getI32(r + occRolesOff) and 1) != 0
                        if (isDef) { bestInFile = oi; break }
                        if (bestInFile < 0) bestInFile = oi
                    }
                } else {
                    var lo = 0
                    var hi = oc
                    if (monotone) {
                        while (lo < hi) {
                            val mid = (lo + hi) ushr 1
                            val mp = view.getI32(occRowOff(occBySymbolAt(os + mid)) + CodeOccRowSchema.OFF_PATHID.toLong())
                            if (mp < filterPid) lo = mid + 1 else hi = mid
                        }
                    } else {
                        val targetPath = cachedPath(filterPid)
                        while (lo < hi) {
                            val mid = (lo + hi) ushr 1
                            val mp = view.getI32(occRowOff(occBySymbolAt(os + mid)) + CodeOccRowSchema.OFF_PATHID.toLong())
                            val cmp = if (mp == filterPid) 0 else cachedPath(mp).compareTo(targetPath)
                            if (cmp < 0) lo = mid + 1 else hi = mid
                        }
                    }
                    var i = lo
                    while (i < oc) {
                        val oi = occBySymbolAt(os + i)
                        val r = occRowOff(oi)
                        if (view.getI32(r + CodeOccRowSchema.OFF_PATHID.toLong()) != filterPid) break
                        val eq = if (ascii) view.eqStr16Ascii(r + occTextOff, name, prefix8Le) else view.eqStr16Utf8(r + occTextOff, nameUtf8!!, prefix8Le)
                        if (eq) {
                            val isDef = (view.getI32(r + occRolesOff) and 1) != 0
                            if (isDef) { bestInFile = oi; break }
                            if (bestInFile < 0) bestInFile = oi
                        }
                        i++
                    }
                }
                if (bestInFile >= 0) {
                    if (nameCount == 1) {
                        singleBestOcc = bestInFile
                        singleBestSid = sid
                    } else {
                        bestOccs!![matchCount] = bestInFile
                        bestSids!![matchCount] = sid
                    }
                    matchCount++
                }
            }
            if (matchCount == 0) return CodeSymbolSelection(emptyList(), 0)
            if (matchCount == 1) {
                val occIdx = if (nameCount == 1) singleBestOcc else bestOccs!![0]
                val sid = if (nameCount == 1) singleBestSid else bestSids!![0]
                return CodeSymbolSelection(
                    listOf(materializeOccurrenceWithSymbolAndText(occIdx, symbolsView.rawSymbolAt(sid), name)),
                    1,
                )
            }
            val winners = ArrayList<CodeOccurrence>(matchCount)
            for (k in 0 until matchCount) {
                winners.add(materializeOccurrenceWithSymbolAndText(bestOccs!![k], symbolsView.rawSymbolAt(bestSids!![k]), name))
            }
            winners.sortWith(compareBy({ it.path }, { it.span.start }, { it.identity }))
            return CodeSymbolSelection(if (winners.size <= limit) winners else winners.subList(0, limit), matchCount)
        }

        // Fallback for extremely common names (>32 distinct symbols): scan file occurrences.
        val start = pathsView.occStartAt(filterPid)
        val count = pathsView.occCountAt(filterPid)
        var matchedSids = IntArray(8)
        var matchedBestOccs = IntArray(8)
        var matchCount = 0
        for (i in 0 until count) {
            val occIdx = occByPathAt(start + i)
            val r = occRowOff(occIdx)
            val eq = if (ascii) view.eqStr16Ascii(r + occTextOff, name, prefix8Le) else view.eqStr16Utf8(r + occTextOff, nameUtf8!!, prefix8Le)
            if (!eq) continue
            val sid = view.getI32(r + CodeOccRowSchema.OFF_SYMBOLID.toLong())
            var slot = -1
            for (k in 0 until matchCount) if (matchedSids[k] == sid) { slot = k; break }
            if (slot < 0) {
                if (matchCount == matchedSids.size) {
                    matchedSids = matchedSids.copyOf(matchCount * 2)
                    matchedBestOccs = matchedBestOccs.copyOf(matchCount * 2)
                }
                matchedSids[matchCount] = sid
                matchedBestOccs[matchCount] = occIdx
                matchCount++
            } else if (isBetterRowInSameFile(occIdx, matchedBestOccs[slot])) {
                matchedBestOccs[slot] = occIdx
            }
        }
        if (matchCount == 0) return CodeSymbolSelection(emptyList(), 0)
        val winners = ArrayList<CodeOccurrence>(matchCount)
        for (k in 0 until matchCount) {
            winners.add(materializeOccurrenceWithSymbolAndText(matchedBestOccs[k], symbolsView.rawSymbolAt(matchedSids[k]), name))
        }
        if (matchCount > 1) {
            winners.sortWith(compareBy({ it.path }, { it.span.start }, { it.identity }))
        }
        return CodeSymbolSelection(if (winners.size <= limit) winners else winners.subList(0, limit), matchCount)
    }

    private fun isBetterRowInSameFile(a: Int, b: Int): Boolean {
        val ra = occRowOff(a)
        val rb = occRowOff(b)
        val aDef = (view.getI32(ra + CodeOccRowSchema.OFF_ROLES.toLong()) and 1) != 0
        val bDef = (view.getI32(rb + CodeOccRowSchema.OFF_ROLES.toLong()) and 1) != 0
        if (aDef != bDef) return aDef
        var d = view.getI32(ra + CodeOccRowSchema.OFF_STARTLINE.toLong()) - view.getI32(rb + CodeOccRowSchema.OFF_STARTLINE.toLong())
        if (d != 0) return d < 0
        d = view.getI32(ra + CodeOccRowSchema.OFF_STARTCOL.toLong()) - view.getI32(rb + CodeOccRowSchema.OFF_STARTCOL.toLong())
        if (d != 0) return d < 0
        d = view.getI32(ra + CodeOccRowSchema.OFF_ENDLINE.toLong()) - view.getI32(rb + CodeOccRowSchema.OFF_ENDLINE.toLong())
        if (d != 0) return d < 0
        return view.getI32(ra + CodeOccRowSchema.OFF_ENDCOL.toLong()) < view.getI32(rb + CodeOccRowSchema.OFF_ENDCOL.toLong())
    }

    fun occurrencesForSymbol(identity: String): List<CodeOccurrence> {
        val sid = findSymbolId(identity)
        require(sid >= 0) { "Unknown symbol in this index" }
        val os = symbolsView.occStartAt(sid)
        val oc = symbolsView.occCountAt(sid)
        val idx = IntArray(oc) { occBySymbolAt(os + it) }
        return materializeBatch(idx, oc)
    }

    fun occurrencesForPath(path: String): List<CodeOccurrence> {
        val pid = findPathId(path)
        if (pid < 0) return emptyList()
        val os = pathsView.occStartAt(pid)
        val oc = pathsView.occCountAt(pid)
        val idx = IntArray(oc) { occByPathAt(os + it) }
        return materializeBatch(idx, oc)
    }

    fun sourceGraph(result: CodeSemanticResult): GraphShape {
        val resOccs = result.occurrences
        val resCount = resOccs.size

        val symIds = IntArray(maxOf(4, resCount))
        val symIdentities = arrayOfNulls<String>(maxOf(4, resCount))
        var symCountLocal = 0

        val pathIds = IntArray(maxOf(4, resCount))
        val pathNames = arrayOfNulls<String>(maxOf(4, resCount))
        var pathCountLocal = 0

        val resLocalSym = IntArray(resCount)
        val resLocalPath = IntArray(resCount)
        val resPid = IntArray(resCount)
        val resSL = IntArray(resCount)
        val resSC = IntArray(resCount)
        val resEL = IntArray(resCount)
        val resEC = IntArray(resCount)
        val resRoles = IntArray(resCount)

        for (i in 0 until resCount) {
            val occ = resOccs[i]
            val id = occ.identity
            var ls = -1
            for (k in 0 until symCountLocal) if (symIdentities[k] == id) { ls = k; break }
            if (ls < 0) {
                val sid = findSymbolId(id)
                require(sid >= 0) { "Unknown symbol in this index" }
                ls = symCountLocal++
                symIds[ls] = sid
                symIdentities[ls] = id
            }
            val p = occ.path
            var lp = -1
            for (k in 0 until pathCountLocal) if (pathNames[k] == p) { lp = k; break }
            if (lp < 0) {
                val pid = findPathIdChecked(p)
                lp = pathCountLocal++
                pathIds[lp] = pid
                pathNames[lp] = p
            }
            resLocalSym[i] = ls
            resLocalPath[i] = lp
            resPid[i] = pathIds[lp]
            resSL[i] = occ.span.start.line
            resSC[i] = occ.span.start.column
            resEL[i] = occ.span.end.line
            resEC[i] = occ.span.end.column
            resRoles[i] = occ.roles
        }

        val fileNodeIds = Array(pathCountLocal) { cachedFileNodeId(pathIds[it]) }
        val symNodeIds = Array(symCountLocal) { symbolNodeId(symIdentities[it]!!) }

        val fileDefConn = IntArray(pathCountLocal)
        val fileRefConn = IntArray(pathCountLocal)
        val symDefConn = IntArray(symCountLocal)
        val symRefConn = IntArray(symCountLocal)
        val symRelOutConn = IntArray(symCountLocal)
        val symRelInConn = IntArray(symCountLocal)

        val selectedWires = ArrayList<WireShape>(resCount)
        val fileIncluded = BooleanArray(pathCountLocal)
        val symIncluded = BooleanArray(symCountLocal)
        val symWireOrder = IntArray(symCountLocal)
        var symWireOrderLen = 0

        val matchedResIdx = IntArray(resCount)
        val matchedOccIdx = IntArray(resCount)
        val candIdx = IntArray(resCount)
        for (ls in 0 until symCountLocal) {
            val sid = symIds[ls]
            val symNodeId = symNodeIds[ls]
            var candCount = 0
            for (r in 0 until resCount) {
                if (resLocalSym[r] == ls) candIdx[candCount++] = r
            }
            var mCount = 0
            val os = symbolsView.occStartAt(sid)
            val oc = symbolsView.occCountAt(sid)
            for (i in 0 until oc) {
                val occIdx = occBySymbolAt(os + i)
                val rowOff = occRowOff(occIdx)
                val pid = view.getI32(rowOff + CodeOccRowSchema.OFF_PATHID.toLong())
                val sl = view.getI32(rowOff + CodeOccRowSchema.OFF_STARTLINE.toLong())
                val sc = view.getI32(rowOff + CodeOccRowSchema.OFF_STARTCOL.toLong())
                val el = view.getI32(rowOff + CodeOccRowSchema.OFF_ENDLINE.toLong())
                val ec = view.getI32(rowOff + CodeOccRowSchema.OFF_ENDCOL.toLong())
                val roles = view.getI32(rowOff + CodeOccRowSchema.OFF_ROLES.toLong())
                var hit = -1
                for (c in 0 until candCount) {
                    val r = candIdx[c]
                    if (resPid[r] == pid && resSL[r] == sl && resSC[r] == sc &&
                        resEL[r] == el && resEC[r] == ec && resRoles[r] == roles
                    ) {
                        hit = r
                        break
                    }
                }
                if (hit >= 0) {
                    matchedResIdx[mCount] = hit
                    matchedOccIdx[mCount] = occIdx
                    mCount++
                    if (mCount == candCount) break
                }
            }
            for (i in 1 until mCount) {
                val oi = matchedOccIdx[i]
                val ri = matchedResIdx[i]
                var j = i - 1
                while (j >= 0 && matchedOccIdx[j] > oi) {
                    matchedOccIdx[j + 1] = matchedOccIdx[j]
                    matchedResIdx[j + 1] = matchedResIdx[j]
                    j--
                }
                matchedOccIdx[j + 1] = oi
                matchedResIdx[j + 1] = ri
            }

            for (i in 0 until mCount) {
                val r = matchedResIdx[i]
                val occ = resOccs[r]
                val lp = resLocalPath[r]
                val isDef = occ.definition
                val role = if (isDef) "definition" else "reference"
                val wireType = if (isDef) "code.definition" else "code.reference"
                selectedWires.add(WireShape(fileNodeIds[lp], role, symNodeId, role, wireType, CodeSemanticIndex.occurrenceId(occ)))
                fileIncluded[lp] = true
                if (!symIncluded[ls]) {
                    symIncluded[ls] = true
                    symWireOrder[symWireOrderLen++] = ls
                }
                if (isDef) {
                    fileDefConn[lp]++
                    symDefConn[ls]++
                } else {
                    fileRefConn[lp]++
                    symRefConn[ls]++
                }
            }
        }

        val relWires = ArrayList<WireShape>()
        for (idx in 0 until symWireOrderLen) {
            val ls = symWireOrder[idx]
            val sid = symIds[ls]
            val rc = symbolsView.relCountAt(sid)
            if (rc == 0) continue
            val rs = symbolsView.relStartAt(sid)
            val identity = symIdentities[ls]!!
            val srcNodeId = symNodeIds[ls]
            for (i in 0 until rc) {
                val targetSid = relTargetAt(rs + i)
                var targetLocal = -1
                for (k in 0 until symCountLocal) {
                    if (symIds[k] == targetSid && symIncluded[k]) { targetLocal = k; break }
                }
                if (targetLocal >= 0) {
                    val other = symIdentities[targetLocal]!!
                    relWires.add(
                        WireShape(
                            srcNodeId,
                            "references",
                            symNodeIds[targetLocal],
                            "definition",
                            "code.symbol-reference",
                            "$scope/relationship:$identity:$other",
                        ),
                    )
                    symRelOutConn[ls]++
                    symRelInConn[targetLocal]++
                }
            }
        }

        val wires = if (relWires.isEmpty()) selectedWires else ArrayList<WireShape>(selectedWires.size + relWires.size).apply {
            addAll(selectedWires)
            addAll(relWires)
        }

        val incPathLocal = IntArray(pathCountLocal)
        var incPathLen = 0
        for (lp in 0 until pathCountLocal) if (fileIncluded[lp]) incPathLocal[incPathLen++] = lp
        if (incPathLen > 1) {
            sortIntArray(incPathLocal, 0, incPathLen) { a, b ->
                pathsView.docOrderAt(pathIds[a]) - pathsView.docOrderAt(pathIds[b])
            }
        }

        val incSymLocal = IntArray(symCountLocal)
        var incSymLen = 0
        for (ls in 0 until symCountLocal) if (symIncluded[ls]) incSymLocal[incSymLen++] = ls
        if (incSymLen > 1) {
            sortIntArray(incSymLocal, 0, incSymLen) { a, b ->
                symIdentities[a]!!.compareTo(symIdentities[b]!!)
            }
        }

        val nodes = ArrayList<NodeShape>(incPathLen + incSymLen)
        for (k in 0 until incPathLen) {
            val lp = incPathLocal[k]
            val pid = pathIds[lp]
            val nodeId = fileNodeIds[lp]
            val flags = pathsView.portFlagsAt(pid)
            val ports = buildFilePorts(pid, flags, fileDefConn[lp], fileRefConn[lp])
            nodes.add(
                NodeShape(
                    nodeId,
                    scope,
                    pathNames[lp]!!,
                    "CodeDocument",
                    NodeKind.Node,
                    ports = ports,
                    attributes = cachedFileAttrs(pid),
                    definitionId = nodeId,
                ),
            )
        }

        for (k in 0 until incSymLen) {
            val ls = incSymLocal[k]
            val sid = symIds[ls]
            val nodeId = symNodeIds[ls]
            val flags = symbolsView.portFlagsAt(sid)
            val hasRel = symbolsView.relCountAt(sid) > 0
            val ports = buildSymbolPorts(nodeId, flags, hasRel, symDefConn[ls], symRefConn[ls], symRelOutConn[ls], symRelInConn[ls])
            nodes.add(
                NodeShape(
                    nodeId,
                    scope,
                    symIdentities[ls]!!,
                    "CodeSymbol",
                    NodeKind.Node,
                    ports = ports,
                    attributes = sharedSymbolAttrs,
                    definitionId = nodeId,
                ),
            )
        }

        return GraphShape(
            listOf(ScopeShape(scope, target, active = false, definitionId = scope)),
            nodes,
            wires,
            emptyList(),
            digest,
        )
    }

    private fun buildFilePorts(pid: Int, flags: Int, defCount: Int, refCount: Int): List<PortShape> {
        val hasDef = (flags and CodeIndexRootLayout.FLAG_HAS_DEF) != 0
        val hasRef = (flags and CodeIndexRootLayout.FLAG_HAS_REF) != 0
        val defFirst = (flags and CodeIndexRootLayout.FLAG_DEF_FIRST) != 0
        val ports = ArrayList<PortShape>(2)
        fun addDef() {
            ports.add(
                PortShape(
                    "definition",
                    "code.definition",
                    false,
                    if (defCount == 0) PortWiring.Unused else PortWiring.Connected,
                    defCount,
                    definitionId = cachedFileDefPortId(pid),
                ),
            )
        }
        fun addRef() {
            ports.add(
                PortShape(
                    "reference",
                    "code.reference",
                    false,
                    if (refCount == 0) PortWiring.Unused else PortWiring.Connected,
                    refCount,
                    definitionId = cachedFileRefPortId(pid),
                ),
            )
        }
        if (defFirst) {
            if (hasDef) addDef()
            if (hasRef) addRef()
        } else {
            if (hasRef) addRef()
            if (hasDef) addDef()
        }
        return ports
    }

    private fun buildSymbolPorts(
        nodeId: String,
        flags: Int,
        hasRel: Boolean,
        defCount: Int,
        refCount: Int,
        relOutCount: Int,
        relInCount: Int,
    ): List<PortShape> {
        val hasDef = (flags and CodeIndexRootLayout.FLAG_HAS_DEF) != 0
        val hasRef = (flags and CodeIndexRootLayout.FLAG_HAS_REF) != 0
        val defFirst = (flags and CodeIndexRootLayout.FLAG_DEF_FIRST) != 0
        val ports = ArrayList<PortShape>(4)
        if (hasRel) {
            ports.add(
                PortShape(
                    "references",
                    "code.symbol-reference",
                    false,
                    if (relOutCount == 0) PortWiring.Unused else PortWiring.Connected,
                    relOutCount,
                    definitionId = "$nodeId/consume:references:code.symbol-reference",
                ),
            )
        }
        fun addDef() {
            ports.add(
                PortShape(
                    "definition",
                    "code.definition",
                    true,
                    if (defCount == 0) PortWiring.Unused else PortWiring.Connected,
                    defCount,
                    definitionId = "$nodeId/provide:definition:code.definition",
                ),
            )
        }
        fun addRef() {
            ports.add(
                PortShape(
                    "reference",
                    "code.reference",
                    true,
                    if (refCount == 0) PortWiring.Unused else PortWiring.Connected,
                    refCount,
                    definitionId = "$nodeId/provide:reference:code.reference",
                ),
            )
        }
        if (defFirst) {
            if (hasDef) addDef()
            if (hasRef) addRef()
        } else {
            if (hasRef) addRef()
            if (hasDef) addDef()
        }
        if (hasRel) {
            ports.add(
                PortShape(
                    "definition",
                    "code.symbol-reference",
                    true,
                    if (relInCount == 0) PortWiring.Unused else PortWiring.Connected,
                    relInCount,
                    definitionId = "$nodeId/provide:definition:code.symbol-reference",
                ),
            )
        }
        return ports
    }

    private fun buildFullGraph(): GraphShape {
        val occCount = occurrencesView.length
        val occWires = ArrayList<WireShape>(occCount)
        val seen = HashSet<String>(occCount * 2)
        for (i in 0 until occCount) {
            val occ = materializeOccurrence(i)
            val occId = CodeSemanticIndex.occurrenceId(occ)
            if (seen.add(occId)) {
                val role = if (occ.definition) "definition" else "reference"
                occWires.add(WireShape(fileNodeId(occ.path), role, symbolNodeId(occ.identity), role, "code.$role", occId))
            }
        }
        val relWires = ArrayList<WireShape>(relTargetsLen)
        for (sid in 0 until symbolsView.length) {
            val rc = symbolsView.relCountAt(sid)
            if (rc == 0) continue
            val identity = symbolsView.identityAt(sid)
            val rs = symbolsView.relStartAt(sid)
            for (i in 0 until rc) {
                val other = symbolsView.identityAt(relTargetAt(rs + i))
                relWires.add(
                    WireShape(
                        symbolNodeId(identity),
                        "references",
                        symbolNodeId(other),
                        "definition",
                        "code.symbol-reference",
                        "$scope/relationship:$identity:$other",
                    ),
                )
            }
        }
        val wires = occWires + relWires
        val consumers = wires.groupBy { it.consumer }
        val providers = wires.groupBy { it.provider }
        fun ports(id: String) = consumers[id].orEmpty().groupingBy { it.consumerPort to it.type }.eachCount().map { (key, count) ->
            PortShape(key.first, key.second, false, PortWiring.Connected, count, definitionId = "$id/consume:${key.first}:${key.second}")
        } + providers[id].orEmpty().groupingBy { it.providerPort to it.type }.eachCount().map { (key, count) ->
            PortShape(key.first, key.second, true, PortWiring.Connected, count, definitionId = "$id/provide:${key.first}:${key.second}")
        }

        val docNodes = pathIdsByDocOrder.map { pid ->
            val p = cachedPath(pid)
            val nid = cachedFileNodeId(pid)
            NodeShape(
                nid,
                scope,
                p,
                "CodeDocument",
                NodeKind.Node,
                ports = ports(nid),
                attributes = cachedFileAttrs(pid),
                definitionId = nid,
            )
        }
        val symNodes = (0 until symbolsView.length)
            .map { symbolsView.identityAt(it) }
            .sorted()
            .map { sym ->
                val nid = symbolNodeId(sym)
                NodeShape(
                    nid,
                    scope,
                    sym,
                    "CodeSymbol",
                    NodeKind.Node,
                    ports = ports(nid),
                    attributes = sharedSymbolAttrs,
                    definitionId = nid,
                )
            }
        return GraphShape(
            listOf(ScopeShape(scope, target, active = false, definitionId = scope)),
            docNodes + symNodes,
            wires,
            emptyList(),
            digest,
        )
    }

    private fun fileNodeId(path: String) = "$scope/file:$path"
    private fun symbolNodeId(identity: String) = "$scope/symbol:$identity"

    override fun close() {
        docCache.fill(null)
        startsCache.fill(null)
        pathCache.fill(null)
        digestCache.fill(null)
        fileNodeIdCache.fill(null)
        fileDefPortIdCache.fill(null)
        fileRefPortIdCache.fill(null)
        fileAttrsCache.fill(null)
        mapped.close()
    }

    companion object {
        private val EMPTY_INT_ARRAY = IntArray(0)
    }
}
