package dev.shibasis.reaktor.code.semantic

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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.AbstractMap
import java.util.AbstractSet

// =================================================================================================
// 1. Per-file Rev 4 .rstruct segment codec (build/atlas/segments/<platform>/<key>.rstruct)
// =================================================================================================

object SemanticFactSegmentLayout {
    const val FORMAT_VERSION: Int = 3
    const val SHAPE_COUNT: Int = 3
    const val SID_DECL: Int = 1
    const val SID_REF: Int = 2
    const val SID_ROOT: Int = 3

    const val DECL_FLAG_HIDDEN: Int = 1

    val declShape: ShapeDef
    val refShape: ShapeDef
    val rootShape: ShapeDef
    val declFingerprint: Long
    val refFingerprint: Long
    val rootFingerprint: Long

    // Compact 44-byte SegDeclRow (all scalar I32s; strings indexed into root `strings` table!)
    val dOffAddress: Int
    val dOffKindIdx: Int
    val dOffNameIdx: Int
    val dOffLine: Int
    val dOffColumn: Int
    val dOffEnd: Int
    val dOffParent: Int
    val dOffTypeIdx: Int
    val dOffTypeAddress: Int
    val dOffEdgeStart: Int
    val dOffPackedMeta: Int // bit 0 = hidden; bits 1..10 = superCount; bits 11..20 = overCount; bits 21..30 = expectCount (all 1023 -> overflow in edges)

    // Ultra-compact 16-byte SegRefRow (single-target inlined directly in `target`, zero edge-array overhead!)
    val rOffLine: Int
    val rOffColFlags: Int // (column shl 8) or (flags and 0xFF)
    val rOffParent: Int
    val rOffTarget: Int // >=0 single inline target; Int.MIN_VALUE empty; <0 -> -(edgeStart + 1) with count prefix

    // SegRoot offsets
    val rootOffFormatVersion: Int
    val rootOffSegmentVersion: Int
    val rootOffAddrCount: Int
    val rootOffProvider: Int
    val rootOffFamily: Int
    val rootOffPath: Int
    val rootOffDigest: Int
    val rootOffModule: Int
    val rootOffStrings: Int
    val rootOffDeclarations: Int
    val rootOffReferences: Int
    val rootOffEdges: Int

    init {
        val probe = BlockBuilder(features = 0, initialCap = 256)
        declShape = createDeclShape(probe.shapes)
        val sidDecl = probe.addShape(declShape)
        refShape = createRefShape(probe.shapes)
        val sidRef = probe.addShape(refShape)
        rootShape = createRootShape(probe.shapes, sidDecl, sidRef)
        val sidRoot = probe.addShape(rootShape)
        check(sidDecl == SID_DECL && sidRef == SID_REF && sidRoot == SID_ROOT)

        declFingerprint = CanonicalShapes.fingerprint(probe.shapes, sidDecl)
        refFingerprint = CanonicalShapes.fingerprint(probe.shapes, sidRef)
        rootFingerprint = CanonicalShapes.fingerprint(probe.shapes, sidRoot)
        declShape.fingerprint = declFingerprint
        refShape.fingerprint = refFingerprint
        rootShape.fingerprint = rootFingerprint

        dOffAddress = declShape.fieldOffset("a")
        dOffKindIdx = declShape.fieldOffset("k")
        dOffNameIdx = declShape.fieldOffset("n")
        dOffLine = declShape.fieldOffset("l")
        dOffColumn = declShape.fieldOffset("c")
        dOffEnd = declShape.fieldOffset("e")
        dOffParent = declShape.fieldOffset("p")
        dOffTypeIdx = declShape.fieldOffset("t")
        dOffTypeAddress = declShape.fieldOffset("ta")
        dOffEdgeStart = declShape.fieldOffset("es")
        dOffPackedMeta = declShape.fieldOffset("m")

        rOffLine = refShape.fieldOffset("l")
        rOffColFlags = refShape.fieldOffset("cf")
        rOffParent = refShape.fieldOffset("p")
        rOffTarget = refShape.fieldOffset("t")

        rootOffFormatVersion = rootShape.fieldOffset("fv")
        rootOffSegmentVersion = rootShape.fieldOffset("sv")
        rootOffAddrCount = rootShape.fieldOffset("ac")
        rootOffProvider = rootShape.fieldOffset("pr")
        rootOffFamily = rootShape.fieldOffset("fm")
        rootOffPath = rootShape.fieldOffset("pa")
        rootOffDigest = rootShape.fieldOffset("dg")
        rootOffModule = rootShape.fieldOffset("md")
        rootOffStrings = rootShape.fieldOffset("st")
        rootOffDeclarations = rootShape.fieldOffset("dc")
        rootOffReferences = rootShape.fieldOffset("rf")
        rootOffEdges = rootShape.fieldOffset("eg")
    }

    fun registerAllShapes(b: BlockBuilder): Int {
        val sidDecl = b.addShape(createDeclShape(b.shapes))
        val sidRef = b.addShape(createRefShape(b.shapes))
        return b.addShape(createRootShape(b.shapes, sidDecl, sidRef))
    }

    private fun createDeclShape(existing: List<ShapeDef>): ShapeDef = ShapeDef(
        name = "SD",
        fields = mutableListOf(
            FieldDef("a", SlotKind.I32),
            FieldDef("k", SlotKind.I32),
            FieldDef("n", SlotKind.I32),
            FieldDef("l", SlotKind.I32),
            FieldDef("c", SlotKind.I32),
            FieldDef("e", SlotKind.I32),
            FieldDef("p", SlotKind.I32),
            FieldDef("t", SlotKind.I32),
            FieldDef("ta", SlotKind.I32),
            FieldDef("es", SlotKind.I32),
            FieldDef("m", SlotKind.I32),
        ),
    ).also { it.finalizeLayout(existing) }

    private fun createRefShape(existing: List<ShapeDef>): ShapeDef = ShapeDef(
        name = "SR",
        fields = mutableListOf(
            FieldDef("l", SlotKind.I32),
            FieldDef("cf", SlotKind.I32),
            FieldDef("p", SlotKind.I32),
            FieldDef("t", SlotKind.I32),
        ),
    ).also { it.finalizeLayout(existing) }

    private fun createRootShape(existing: List<ShapeDef>, sidDecl: Int, sidRef: Int): ShapeDef = ShapeDef(
        name = "SG",
        fields = mutableListOf(
            FieldDef("fv", SlotKind.I32),
            FieldDef("sv", SlotKind.I32),
            FieldDef("ac", SlotKind.I32),
            FieldDef("pr", SlotKind.STR),
            FieldDef("fm", SlotKind.STR),
            FieldDef("pa", SlotKind.STR),
            FieldDef("dg", SlotKind.STR),
            FieldDef("md", SlotKind.STR),
            FieldDef("st", SlotKind.BYTES),
            FieldDef("dc", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidDecl),
            FieldDef("rf", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidRef),
            FieldDef("eg", SlotKind.ARRAY, elemKind = SlotKind.I32),
        ),
    ).also { it.finalizeLayout(existing) }
}

object SemanticFactSegmentStruct {
    private const val FEATURES: Int = StructSpec.FEAT_CANONICAL_DIGEST or StructSpec.FEAT_STRING_INTERN_POOL
    private const val COUNT_OVERFLOW: Int = 0x3FF

    fun encode(segment: FactSegment): ByteArray {
        val L = SemanticFactSegmentLayout
        val decls = segment.file.declarations
        val refs = segment.file.references
        val addrs = segment.addresses

        // String pool: indices 0 until addrs.size are exact addresses; extra distinct kind/name/type follow.
        val strings = ArrayList<String>(addrs.size + 16)
        val extraStrMap = HashMap<String, Int>(32)
        for (i in addrs.indices) {
            val s = addrs[i]
            strings.add(s)
            extraStrMap.putIfAbsent(s, i)
        }
        fun internStr(s: String): Int = extraStrMap.getOrPut(s) {
            val id = strings.size
            strings.add(s)
            id
        }

        val edgeBuf = IntArray(maxOf(16, decls.size * 2 + refs.size / 4))
        var edges = edgeBuf
        var edgeCursor = 0
        fun appendEdge(v: Int) {
            if (edgeCursor == edges.size) edges = edges.copyOf(edges.size * 2)
            edges[edgeCursor++] = v
        }

        val estCap = maxOf(
            512,
            strings.size * 40 + decls.size * L.declShape.rowSize + refs.size * L.refShape.rowSize + 512,
        )
        val b = BlockBuilder(features = FEATURES, initialCap = estCap)
        val sidRoot = L.registerAllShapes(b)
        b.writeShapeTable()

        val rootOff = b.allocHeap(L.rootShape.rowSize, L.rootShape.alignment)
        b.setRootRef(sidRoot, rootOff ushr 3)
        b.putI32(rootOff + L.rootOffFormatVersion, L.FORMAT_VERSION)
        b.putI32(rootOff + L.rootOffSegmentVersion, segment.version)
        b.putI32(rootOff + L.rootOffAddrCount, addrs.size)
        b.writeStr16(rootOff + L.rootOffProvider, segment.provider)
        b.writeStr16(rootOff + L.rootOffFamily, segment.family)
        b.writeStr16(rootOff + L.rootOffPath, segment.path)
        b.writeStr16(rootOff + L.rootOffDigest, segment.digest)
        b.writeStr16(rootOff + L.rootOffModule, segment.file.module)

        val (declElem0, declRef) = b.allocArray(decls.size, L.declShape.rowSize, L.declShape.alignment, decls.size)
        b.putI32(rootOff + L.rootOffDeclarations, declRef)
        var rowOff = declElem0
        for (i in decls.indices) {
            val d = decls[i]
            val sc = d.supertypes.size
            val oc = d.overrides.size
            val xc = d.expects.size
            val edgeStart = edgeCursor
            val overflow = sc >= COUNT_OVERFLOW || oc >= COUNT_OVERFLOW || xc >= COUNT_OVERFLOW
            if (overflow) {
                appendEdge(sc); appendEdge(oc); appendEdge(xc)
            }
            for (k in d.supertypes.indices) appendEdge(d.supertypes[k])
            for (k in d.overrides.indices) appendEdge(d.overrides[k])
            for (k in d.expects.indices) appendEdge(d.expects[k])

            val packedMeta = (if (d.hidden) L.DECL_FLAG_HIDDEN else 0) or
                ((if (overflow) COUNT_OVERFLOW else sc) shl 1) or
                ((if (overflow) COUNT_OVERFLOW else oc) shl 11) or
                ((if (overflow) COUNT_OVERFLOW else xc) shl 21)

            b.putI32(rowOff + L.dOffAddress, d.address)
            b.putI32(rowOff + L.dOffKindIdx, internStr(d.kind))
            b.putI32(rowOff + L.dOffNameIdx, internStr(d.name))
            b.putI32(rowOff + L.dOffLine, d.line)
            b.putI32(rowOff + L.dOffColumn, d.column)
            b.putI32(rowOff + L.dOffEnd, d.end)
            b.putI32(rowOff + L.dOffParent, d.parent ?: -1)
            b.putI32(rowOff + L.dOffTypeIdx, d.type?.let(::internStr) ?: -1)
            b.putI32(rowOff + L.dOffTypeAddress, d.typeAddress ?: -1)
            b.putI32(rowOff + L.dOffEdgeStart, edgeStart)
            b.putI32(rowOff + L.dOffPackedMeta, packedMeta)
            rowOff += L.declShape.rowSize
        }

        val (refElem0, refRef) = b.allocArray(refs.size, L.refShape.rowSize, L.refShape.alignment, refs.size)
        b.putI32(rootOff + L.rootOffReferences, refRef)
        rowOff = refElem0
        for (i in refs.indices) {
            val r = refs[i]
            val targetField = when (r.targets.size) {
                0 -> Int.MIN_VALUE
                1 -> r.targets[0]
                else -> {
                    val start = edgeCursor
                    appendEdge(r.targets.size)
                    for (k in r.targets.indices) appendEdge(r.targets[k])
                    -(start + 1)
                }
            }
            b.putI32(rowOff + L.rOffLine, r.line)
            b.putI32(rowOff + L.rOffColFlags, (r.column shl 8) or (r.flags and 0xFF))
            b.putI32(rowOff + L.rOffParent, r.parent ?: -1)
            b.putI32(rowOff + L.rOffTarget, targetField)
            rowOff += L.refShape.rowSize
        }

        b.writeBytes16(rootOff + L.rootOffStrings, packStringTable(strings))

        val finalEdges = if (edgeCursor == edges.size) edges else edges.copyOf(edgeCursor)
        val (edgeElem0, edgeRef) = b.allocArray(edgeCursor, 4, 4, edgeCursor)
        b.putI32(rootOff + L.rootOffEdges, edgeRef)
        b.putI32Array(edgeElem0, finalEdges)

        return b.finish()
    }

    private fun packStringTable(strings: List<String>): ByteArray {
        val out = java.io.ByteArrayOutputStream(maxOf(64, strings.size * 24))
        fun writeU16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun writeI32(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF); out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF) }
        writeI32(strings.size)
        for (i in strings.indices) {
            val bytes = strings[i].encodeToByteArray()
            if (bytes.size < 0xFFFF) {
                writeU16(bytes.size)
            } else {
                writeU16(0xFFFF)
                writeI32(bytes.size)
            }
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun unpackStringTable(packed: ByteArray): Array<String> {
        var pos = 0
        fun readU16(): Int {
            val v = (packed[pos].toInt() and 0xFF) or ((packed[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2
            return v
        }
        fun readI32(): Int {
            val v = (packed[pos].toInt() and 0xFF) or
                ((packed[pos + 1].toInt() and 0xFF) shl 8) or
                ((packed[pos + 2].toInt() and 0xFF) shl 16) or
                ((packed[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }
        require(packed.size >= 4)
        val count = readI32()
        require(count in 0..(packed.size - 4) / 2)
        return Array(count) {
            var len = readU16()
            if (len == 0xFFFF) len = readI32()
            require(len in 0..packed.size - pos)
            val s = packed.decodeToString(pos, pos + len, throwOnInvalidSequence = true)
            pos += len
            s
        }.also { require(pos == packed.size) }
    }

    @Suppress("UNUSED_PARAMETER") // All persisted segments require a digest, including legacy callers.
    fun decode(bytes: ByteArray, verifyDigest: Boolean = true): FactSegment? = try {
        decodeSegment(bytes)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    private fun decodeSegment(bytes: ByteArray): FactSegment? {
        val L = SemanticFactSegmentLayout
        MappedBlock.fromBytes(bytes, verifyFull = true, verifyDigest = true).use { block ->
            val v = block.view
            if (v.shapeCount() != L.SHAPE_COUNT) return null
            val stOff = v.getU32(StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong()) * 8L
            if (v.getI64(stOff + 0L * StructSpec.SHAPE_SIZE_BYTES) != L.declFingerprint) return null
            if (v.getI64(stOff + 1L * StructSpec.SHAPE_SIZE_BYTES) != L.refFingerprint) return null
            if (v.getI64(stOff + 2L * StructSpec.SHAPE_SIZE_BYTES) != L.rootFingerprint) return null
            if (v.rootKind() != SlotKind.REF || v.rootShapeId() != L.SID_ROOT) return null

            val rootOff = v.rootRef() * 8L
            if (v.getI32(rootOff + L.rootOffFormatVersion.toLong()) != L.FORMAT_VERSION) return null
            val segVersion = v.getI32(rootOff + L.rootOffSegmentVersion.toLong())
            val addrCount = v.getI32(rootOff + L.rootOffAddrCount.toLong())
            val provider = v.readStr16(rootOff + L.rootOffProvider.toLong())
            val family = v.readStr16(rootOff + L.rootOffFamily.toLong())
            val path = v.readStr16(rootOff + L.rootOffPath.toLong())
            val digest = v.readStr16(rootOff + L.rootOffDigest.toLong())
            val module = v.readStr16(rootOff + L.rootOffModule.toLong())

            val strings = unpackStringTable(v.readBytes16(rootOff + L.rootOffStrings.toLong()))
            require(addrCount in 0..strings.size)
            val addresses = ArrayList<String>(addrCount).apply {
                for (i in 0 until addrCount) add(strings[i])
            }

            val edgeRef = v.getU32(rootOff + L.rootOffEdges.toLong())
            val edgeElem0 = v.arrayElem0(edgeRef)
            val edgeCount = v.arrayLength(edgeRef)
            var nextEdge = 0
            fun address(value: Int): Int = value.also { require(it in 0 until addrCount) }
            fun optionalAddress(value: Int): Int? = if (value == -1) null else address(value)
            fun readIntSlice(start: Int, count: Int): List<Int> {
                require(start == nextEdge && count in 0..edgeCount - start)
                nextEdge += count
                return List(count) { address(v.getI32(edgeElem0 + (start + it).toLong() * 4L)) }
            }

            val declRef = v.getU32(rootOff + L.rootOffDeclarations.toLong())
            val declLen = v.arrayLength(declRef)
            val declElem0 = v.arrayElem0(declRef)
            val declStride = L.declShape.rowSize.toLong()
            val decls = ArrayList<FactDeclaration>(declLen)
            for (i in 0 until declLen) {
                val r = declElem0 + i.toLong() * declStride
                val parent = optionalAddress(v.getI32(r + L.dOffParent.toLong()))
                val typeIdx = v.getI32(r + L.dOffTypeIdx.toLong())
                val typeAddr = optionalAddress(v.getI32(r + L.dOffTypeAddress.toLong()))
                val meta = v.getI32(r + L.dOffPackedMeta.toLong())
                var es = v.getI32(r + L.dOffEdgeStart.toLong())
                var sc = (meta ushr 1) and COUNT_OVERFLOW
                var oc = (meta ushr 11) and COUNT_OVERFLOW
                var xc = (meta ushr 21) and COUNT_OVERFLOW
                require(es == nextEdge && typeIdx >= -1 && meta >= 0)
                if (sc == COUNT_OVERFLOW && oc == COUNT_OVERFLOW && xc == COUNT_OVERFLOW) {
                    require(es <= edgeCount - 3)
                    nextEdge += 3
                    sc = v.getI32(edgeElem0 + es.toLong() * 4L)
                    oc = v.getI32(edgeElem0 + (es + 1).toLong() * 4L)
                    xc = v.getI32(edgeElem0 + (es + 2).toLong() * 4L)
                    es += 3
                }
                val supers = readIntSlice(es, sc)
                val overs = readIntSlice(es + sc, oc)
                val expects = readIntSlice(es + sc + oc, xc)
                decls.add(
                    FactDeclaration(
                        address = address(v.getI32(r + L.dOffAddress.toLong())),
                        kind = strings[v.getI32(r + L.dOffKindIdx.toLong())],
                        name = strings[v.getI32(r + L.dOffNameIdx.toLong())],
                        line = v.getI32(r + L.dOffLine.toLong()),
                        column = v.getI32(r + L.dOffColumn.toLong()),
                        end = v.getI32(r + L.dOffEnd.toLong()),
                        parent = parent,
                        type = if (typeIdx < 0) null else strings[typeIdx],
                        typeAddress = typeAddr,
                        supertypes = supers,
                        overrides = overs,
                        expects = expects,
                        hidden = (meta and L.DECL_FLAG_HIDDEN) != 0,
                    ),
                )
            }

            val refRef = v.getU32(rootOff + L.rootOffReferences.toLong())
            val refLen = v.arrayLength(refRef)
            val refElem0 = v.arrayElem0(refRef)
            val refStride = L.refShape.rowSize.toLong()
            val refs = ArrayList<FactReference>(refLen)
            for (i in 0 until refLen) {
                val r = refElem0 + i.toLong() * refStride
                val colFlags = v.getI32(r + L.rOffColFlags.toLong())
                val parent = optionalAddress(v.getI32(r + L.rOffParent.toLong()))
                val targetField = v.getI32(r + L.rOffTarget.toLong())
                val targets = when {
                    targetField == Int.MIN_VALUE -> emptyList()
                    targetField >= 0 -> listOf(address(targetField))
                    else -> {
                        val start = -(targetField + 1)
                        require(start == nextEdge && start < edgeCount)
                        nextEdge++
                        val count = v.getI32(edgeElem0 + start.toLong() * 4L)
                        require(count >= 2)
                        readIntSlice(start + 1, count)
                    }
                }
                refs.add(
                    FactReference(
                        line = v.getI32(r + L.rOffLine.toLong()),
                        column = colFlags ushr 8,
                        targets = targets,
                        parent = parent,
                        flags = colFlags and 0xFF,
                    ),
                )
            }

            require(nextEdge == edgeCount)
            return FactSegment(segVersion, provider, family, path, digest, addresses, FactFile(path, module, decls, refs))
        }
    }
}

// =================================================================================================
// 2. Consolidated off-heap mmap Rev 4 .rstruct SemanticIndex (replaces 12 lazy JVM HashMaps!)
// =================================================================================================

object SemanticIndexStructLayout {
    const val FORMAT_VERSION: Int = 1
    const val SHAPE_COUNT: Int = 6
    const val SID_FILE: Int = 1
    const val SID_ADDR: Int = 2
    const val SID_NAME: Int = 3
    const val SID_DECL: Int = 4
    const val SID_REF: Int = 5
    const val SID_ROOT: Int = 6

    const val DECL_FLAG_HIDDEN: Int = 1
    const val DECL_FLAG_HAS_TYPE: Int = 2

    val fileShape: ShapeDef
    val addrShape: ShapeDef
    val nameShape: ShapeDef
    val declShape: ShapeDef
    val refShape: ShapeDef
    val rootShape: ShapeDef

    val fileFp: Long
    val addrFp: Long
    val nameFp: Long
    val declFp: Long
    val refFp: Long
    val rootFp: Long

    // SemFileRow
    val fOffPath: Int
    val fOffKey: Int
    val fOffModule: Int
    val fOffDigest: Int
    val fOffFamily: Int
    val fOffDeclStart: Int
    val fOffDeclCount: Int
    val fOffRefStart: Int
    val fOffRefCount: Int

    // SemAddrRow
    val aOffAddress: Int
    val aOffDeclIdx: Int
    val aOffUsesStart: Int
    val aOffUsesCount: Int
    val aOffWithinStart: Int
    val aOffWithinCount: Int
    val aOffSubtypesStart: Int
    val aOffSubtypesCount: Int
    val aOffOverridersStart: Int
    val aOffOverridersCount: Int
    val aOffActualsStart: Int
    val aOffActualsCount: Int
    val aOffTypedStart: Int
    val aOffTypedCount: Int
    val aOffChildrenStart: Int
    val aOffChildrenCount: Int
    val aOffCtorsStart: Int
    val aOffCtorsCount: Int

    // SemNameRow
    val nOffName: Int
    val nOffDeclStart: Int
    val nOffDeclCount: Int

    // SemDeclRow
    val dOffFileId: Int
    val dOffAddrId: Int
    val dOffParentAddrId: Int
    val dOffTypeAddrId: Int
    val dOffLine: Int
    val dOffColumn: Int
    val dOffEnd: Int
    val dOffFlags: Int
    val dOffSuperStart: Int
    val dOffSuperCount: Int
    val dOffOverStart: Int
    val dOffOverCount: Int
    val dOffExpectStart: Int
    val dOffExpectCount: Int
    val dOffKind: Int
    val dOffName: Int
    val dOffType: Int

    // SemRefRow
    val rOffFileId: Int
    val rOffParentAddrId: Int
    val rOffLine: Int
    val rOffColumn: Int
    val rOffFlags: Int
    val rOffTargetStart: Int
    val rOffTargetCount: Int

    // SemIndexRoot
    val rootOffFormatVersion: Int
    val rootOffDeclMapSize: Int
    val rootOffUsesKeyCount: Int
    val rootOffWithinKeyCount: Int
    val rootOffSubtypesKeyCount: Int
    val rootOffOverridersKeyCount: Int
    val rootOffActualsKeyCount: Int
    val rootOffTypedKeyCount: Int
    val rootOffFiles: Int
    val rootOffAddrs: Int
    val rootOffNames: Int
    val rootOffDecls: Int
    val rootOffRefs: Int
    val rootOffDeclEdges: Int
    val rootOffRefTargets: Int
    val rootOffUsesRefIdx: Int
    val rootOffWithinRefIdx: Int
    val rootOffSubtypesDeclIdx: Int
    val rootOffOverridersDeclIdx: Int
    val rootOffActualsDeclIdx: Int
    val rootOffTypedDeclIdx: Int
    val rootOffChildrenDeclIdx: Int
    val rootOffCtorAddrIdx: Int
    val rootOffNameDeclIdx: Int

    init {
        val probe = BlockBuilder(features = 0, initialCap = 512)
        fileShape = createFileShape(probe.shapes)
        val sidFile = probe.addShape(fileShape)
        addrShape = createAddrShape(probe.shapes)
        val sidAddr = probe.addShape(addrShape)
        nameShape = createNameShape(probe.shapes)
        val sidName = probe.addShape(nameShape)
        declShape = createDeclShape(probe.shapes)
        val sidDecl = probe.addShape(declShape)
        refShape = createRefShape(probe.shapes)
        val sidRef = probe.addShape(refShape)
        rootShape = createRootShape(probe.shapes, sidFile, sidAddr, sidName, sidDecl, sidRef)
        val sidRoot = probe.addShape(rootShape)
        check(
            sidFile == SID_FILE && sidAddr == SID_ADDR && sidName == SID_NAME &&
                sidDecl == SID_DECL && sidRef == SID_REF && sidRoot == SID_ROOT,
        )

        fileFp = CanonicalShapes.fingerprint(probe.shapes, sidFile)
        addrFp = CanonicalShapes.fingerprint(probe.shapes, sidAddr)
        nameFp = CanonicalShapes.fingerprint(probe.shapes, sidName)
        declFp = CanonicalShapes.fingerprint(probe.shapes, sidDecl)
        refFp = CanonicalShapes.fingerprint(probe.shapes, sidRef)
        rootFp = CanonicalShapes.fingerprint(probe.shapes, sidRoot)
        fileShape.fingerprint = fileFp
        addrShape.fingerprint = addrFp
        nameShape.fingerprint = nameFp
        declShape.fingerprint = declFp
        refShape.fingerprint = refFp
        rootShape.fingerprint = rootFp

        fOffPath = fileShape.fieldOffset("path")
        fOffKey = fileShape.fieldOffset("key")
        fOffModule = fileShape.fieldOffset("module")
        fOffDigest = fileShape.fieldOffset("digest")
        fOffFamily = fileShape.fieldOffset("family")
        fOffDeclStart = fileShape.fieldOffset("declStart")
        fOffDeclCount = fileShape.fieldOffset("declCount")
        fOffRefStart = fileShape.fieldOffset("refStart")
        fOffRefCount = fileShape.fieldOffset("refCount")

        aOffAddress = addrShape.fieldOffset("address")
        aOffDeclIdx = addrShape.fieldOffset("declIdx")
        aOffUsesStart = addrShape.fieldOffset("usesStart")
        aOffUsesCount = addrShape.fieldOffset("usesCount")
        aOffWithinStart = addrShape.fieldOffset("withinStart")
        aOffWithinCount = addrShape.fieldOffset("withinCount")
        aOffSubtypesStart = addrShape.fieldOffset("subtypesStart")
        aOffSubtypesCount = addrShape.fieldOffset("subtypesCount")
        aOffOverridersStart = addrShape.fieldOffset("overridersStart")
        aOffOverridersCount = addrShape.fieldOffset("overridersCount")
        aOffActualsStart = addrShape.fieldOffset("actualsStart")
        aOffActualsCount = addrShape.fieldOffset("actualsCount")
        aOffTypedStart = addrShape.fieldOffset("typedStart")
        aOffTypedCount = addrShape.fieldOffset("typedCount")
        aOffChildrenStart = addrShape.fieldOffset("childrenStart")
        aOffChildrenCount = addrShape.fieldOffset("childrenCount")
        aOffCtorsStart = addrShape.fieldOffset("ctorsStart")
        aOffCtorsCount = addrShape.fieldOffset("ctorsCount")

        nOffName = nameShape.fieldOffset("name")
        nOffDeclStart = nameShape.fieldOffset("declStart")
        nOffDeclCount = nameShape.fieldOffset("declCount")

        dOffFileId = declShape.fieldOffset("fileId")
        dOffAddrId = declShape.fieldOffset("addrId")
        dOffParentAddrId = declShape.fieldOffset("parentAddrId")
        dOffTypeAddrId = declShape.fieldOffset("typeAddrId")
        dOffLine = declShape.fieldOffset("line")
        dOffColumn = declShape.fieldOffset("column")
        dOffEnd = declShape.fieldOffset("end")
        dOffFlags = declShape.fieldOffset("flags")
        dOffSuperStart = declShape.fieldOffset("superStart")
        dOffSuperCount = declShape.fieldOffset("superCount")
        dOffOverStart = declShape.fieldOffset("overStart")
        dOffOverCount = declShape.fieldOffset("overCount")
        dOffExpectStart = declShape.fieldOffset("expectStart")
        dOffExpectCount = declShape.fieldOffset("expectCount")
        dOffKind = declShape.fieldOffset("kind")
        dOffName = declShape.fieldOffset("name")
        dOffType = declShape.fieldOffset("type")

        rOffFileId = refShape.fieldOffset("fileId")
        rOffParentAddrId = refShape.fieldOffset("parentAddrId")
        rOffLine = refShape.fieldOffset("line")
        rOffColumn = refShape.fieldOffset("column")
        rOffFlags = refShape.fieldOffset("flags")
        rOffTargetStart = refShape.fieldOffset("targetStart")
        rOffTargetCount = refShape.fieldOffset("targetCount")

        rootOffFormatVersion = rootShape.fieldOffset("formatVersion")
        rootOffDeclMapSize = rootShape.fieldOffset("declMapSize")
        rootOffUsesKeyCount = rootShape.fieldOffset("usesKeyCount")
        rootOffWithinKeyCount = rootShape.fieldOffset("withinKeyCount")
        rootOffSubtypesKeyCount = rootShape.fieldOffset("subtypesKeyCount")
        rootOffOverridersKeyCount = rootShape.fieldOffset("overridersKeyCount")
        rootOffActualsKeyCount = rootShape.fieldOffset("actualsKeyCount")
        rootOffTypedKeyCount = rootShape.fieldOffset("typedKeyCount")
        rootOffFiles = rootShape.fieldOffset("files")
        rootOffAddrs = rootShape.fieldOffset("addrs")
        rootOffNames = rootShape.fieldOffset("names")
        rootOffDecls = rootShape.fieldOffset("decls")
        rootOffRefs = rootShape.fieldOffset("refs")
        rootOffDeclEdges = rootShape.fieldOffset("declEdges")
        rootOffRefTargets = rootShape.fieldOffset("refTargets")
        rootOffUsesRefIdx = rootShape.fieldOffset("usesRefIdx")
        rootOffWithinRefIdx = rootShape.fieldOffset("withinRefIdx")
        rootOffSubtypesDeclIdx = rootShape.fieldOffset("subtypesDeclIdx")
        rootOffOverridersDeclIdx = rootShape.fieldOffset("overridersDeclIdx")
        rootOffActualsDeclIdx = rootShape.fieldOffset("actualsDeclIdx")
        rootOffTypedDeclIdx = rootShape.fieldOffset("typedDeclIdx")
        rootOffChildrenDeclIdx = rootShape.fieldOffset("childrenDeclIdx")
        rootOffCtorAddrIdx = rootShape.fieldOffset("ctorAddrIdx")
        rootOffNameDeclIdx = rootShape.fieldOffset("nameDeclIdx")
    }

    fun registerAllShapes(b: BlockBuilder): Int {
        val sidFile = b.addShape(createFileShape(b.shapes))
        val sidAddr = b.addShape(createAddrShape(b.shapes))
        val sidName = b.addShape(createNameShape(b.shapes))
        val sidDecl = b.addShape(createDeclShape(b.shapes))
        val sidRef = b.addShape(createRefShape(b.shapes))
        return b.addShape(createRootShape(b.shapes, sidFile, sidAddr, sidName, sidDecl, sidRef))
    }

    private fun createFileShape(existing: List<ShapeDef>): ShapeDef = ShapeDef(
        name = "SemFileRow",
        fields = mutableListOf(
            FieldDef("path", SlotKind.STR),
            FieldDef("key", SlotKind.STR),
            FieldDef("module", SlotKind.STR),
            FieldDef("digest", SlotKind.STR),
            FieldDef("family", SlotKind.I32),
            FieldDef("declStart", SlotKind.I32),
            FieldDef("declCount", SlotKind.I32),
            FieldDef("refStart", SlotKind.I32),
            FieldDef("refCount", SlotKind.I32),
        ),
    ).also { it.finalizeLayout(existing) }

    private fun createAddrShape(existing: List<ShapeDef>): ShapeDef = ShapeDef(
        name = "SemAddrRow",
        fields = mutableListOf(
            FieldDef("address", SlotKind.STR),
            FieldDef("declIdx", SlotKind.I32),
            FieldDef("usesStart", SlotKind.I32),
            FieldDef("usesCount", SlotKind.I32),
            FieldDef("withinStart", SlotKind.I32),
            FieldDef("withinCount", SlotKind.I32),
            FieldDef("subtypesStart", SlotKind.I32),
            FieldDef("subtypesCount", SlotKind.I32),
            FieldDef("overridersStart", SlotKind.I32),
            FieldDef("overridersCount", SlotKind.I32),
            FieldDef("actualsStart", SlotKind.I32),
            FieldDef("actualsCount", SlotKind.I32),
            FieldDef("typedStart", SlotKind.I32),
            FieldDef("typedCount", SlotKind.I32),
            FieldDef("childrenStart", SlotKind.I32),
            FieldDef("childrenCount", SlotKind.I32),
            FieldDef("ctorsStart", SlotKind.I32),
            FieldDef("ctorsCount", SlotKind.I32),
        ),
    ).also { it.finalizeLayout(existing) }

    private fun createNameShape(existing: List<ShapeDef>): ShapeDef = ShapeDef(
        name = "SemNameRow",
        fields = mutableListOf(
            FieldDef("name", SlotKind.STR),
            FieldDef("declStart", SlotKind.I32),
            FieldDef("declCount", SlotKind.I32),
        ),
    ).also { it.finalizeLayout(existing) }

    private fun createDeclShape(existing: List<ShapeDef>): ShapeDef = ShapeDef(
        name = "SemDeclRow",
        fields = mutableListOf(
            FieldDef("fileId", SlotKind.I32),
            FieldDef("addrId", SlotKind.I32),
            FieldDef("parentAddrId", SlotKind.I32),
            FieldDef("typeAddrId", SlotKind.I32),
            FieldDef("line", SlotKind.I32),
            FieldDef("column", SlotKind.I32),
            FieldDef("end", SlotKind.I32),
            FieldDef("flags", SlotKind.I32),
            FieldDef("superStart", SlotKind.I32),
            FieldDef("superCount", SlotKind.I32),
            FieldDef("overStart", SlotKind.I32),
            FieldDef("overCount", SlotKind.I32),
            FieldDef("expectStart", SlotKind.I32),
            FieldDef("expectCount", SlotKind.I32),
            FieldDef("kind", SlotKind.STR),
            FieldDef("name", SlotKind.STR),
            FieldDef("type", SlotKind.STR),
        ),
    ).also { it.finalizeLayout(existing) }

    private fun createRefShape(existing: List<ShapeDef>): ShapeDef = ShapeDef(
        name = "SemRefRow",
        fields = mutableListOf(
            FieldDef("fileId", SlotKind.I32),
            FieldDef("parentAddrId", SlotKind.I32),
            FieldDef("line", SlotKind.I32),
            FieldDef("column", SlotKind.I32),
            FieldDef("flags", SlotKind.I32),
            FieldDef("targetStart", SlotKind.I32),
            FieldDef("targetCount", SlotKind.I32),
        ),
    ).also { it.finalizeLayout(existing) }

    private fun createRootShape(
        existing: List<ShapeDef>,
        sidFile: Int,
        sidAddr: Int,
        sidName: Int,
        sidDecl: Int,
        sidRef: Int,
    ): ShapeDef = ShapeDef(
        name = "SemIndexRoot",
        fields = mutableListOf(
            FieldDef("formatVersion", SlotKind.I32),
            FieldDef("declMapSize", SlotKind.I32),
            FieldDef("usesKeyCount", SlotKind.I32),
            FieldDef("withinKeyCount", SlotKind.I32),
            FieldDef("subtypesKeyCount", SlotKind.I32),
            FieldDef("overridersKeyCount", SlotKind.I32),
            FieldDef("actualsKeyCount", SlotKind.I32),
            FieldDef("typedKeyCount", SlotKind.I32),
            FieldDef("files", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidFile),
            FieldDef("addrs", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidAddr),
            FieldDef("names", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidName),
            FieldDef("decls", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidDecl),
            FieldDef("refs", SlotKind.ARRAY, elemKind = SlotKind.STRUCT, aux = sidRef),
            FieldDef("declEdges", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("refTargets", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("usesRefIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("withinRefIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("subtypesDeclIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("overridersDeclIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("actualsDeclIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("typedDeclIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("childrenDeclIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("ctorAddrIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
            FieldDef("nameDeclIdx", SlotKind.ARRAY, elemKind = SlotKind.I32),
        ),
    ).also { it.finalizeLayout(existing) }
}

private class CsrAdj(val starts: IntArray, val counts: IntArray, val flat: IntArray, val nonEmptyKeys: Int)

object SemanticIndexStructCodec {
    private const val FEATURES: Int = StructSpec.FEAT_CANONICAL_DIGEST or StructSpec.FEAT_STRING_INTERN_POOL

    fun writeAtomic(bytes: ByteArray, destination: Path) {
        Files.createDirectories(destination.parent)
        val tmp = Files.createTempFile(destination.parent, ".sem-index-", ".rstruct.tmp")
        try {
            Files.write(tmp, bytes)
            Files.move(tmp, destination, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw t
        }
    }

    fun openMappedAuto(path: Path, verifyDigest: Boolean = true): MappedSemanticFactsIndex? {
        if (!Files.isRegularFile(path)) return null
        val mapped = try {
            MappedBlock.openReadOnlyAuto(path, verifyDigest = verifyDigest)
        } catch (_: UnsupportedOperationException) {
            return openFallbackBytesAuto(path, verifyDigest)
        } catch (_: java.io.IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        return try {
            bindMapped(mapped) ?: run {
                mapped.close()
                null
            }
        } catch (_: IllegalArgumentException) {
            mapped.close()
            null
        } catch (_: IndexOutOfBoundsException) {
            mapped.close()
            null
        }
    }

    private fun openFallbackBytesAuto(path: Path, verifyDigest: Boolean): MappedSemanticFactsIndex? = try {
        val length = Files.size(path)
        if (length !in StructSpec.HDR_SIZE_BYTES.toLong()..RsLimits().maxBytes) null
        else {
            val bytes = Files.newInputStream(path).use { it.readNBytes(length.toInt() + 1) }
            if (bytes.size.toLong() != length) null else fromNativeBytesAuto(bytes, verifyDigest = verifyDigest)
        }
    } catch (_: java.io.IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun fromNativeBytesAuto(bytes: ByteArray, verifyDigest: Boolean = true): MappedSemanticFactsIndex {
        val mapped = MappedBlock.fromNativeBytesAuto(bytes, verifyFull = false, verifyDigest = verifyDigest)
        try {
            return requireNotNull(bindMapped(mapped)) { "Invalid SemanticIndex schema or version" }
        } catch (failure: Throwable) {
            mapped.close()
            throw failure
        }
    }

    private fun bindMapped(mapped: MappedBlock): MappedSemanticFactsIndex? {
        val L = SemanticIndexStructLayout
        val v = mapped.view
        val imgLen = v.imageLength()
        if (imgLen !in StructSpec.HDR_SIZE_BYTES.toLong()..v.byteSize()) return null
        if (v.shapeCount() != L.SHAPE_COUNT) return null
        val stOff = v.getU32(StructSpec.HDR_OFF_SHAPE_TABLE_REF.toLong()) * 8L
        if (stOff < StructSpec.HDR_SIZE_BYTES.toLong() || stOff + L.SHAPE_COUNT.toLong() * StructSpec.SHAPE_SIZE_BYTES > imgLen) return null
        if (v.getI64(stOff + 0L * StructSpec.SHAPE_SIZE_BYTES) != L.fileFp) return null
        if (v.getI64(stOff + 1L * StructSpec.SHAPE_SIZE_BYTES) != L.addrFp) return null
        if (v.getI64(stOff + 2L * StructSpec.SHAPE_SIZE_BYTES) != L.nameFp) return null
        if (v.getI64(stOff + 3L * StructSpec.SHAPE_SIZE_BYTES) != L.declFp) return null
        if (v.getI64(stOff + 4L * StructSpec.SHAPE_SIZE_BYTES) != L.refFp) return null
        if (v.getI64(stOff + 5L * StructSpec.SHAPE_SIZE_BYTES) != L.rootFp) return null
        if (v.rootKind() != SlotKind.REF || v.rootShapeId() != L.SID_ROOT) return null

        val rootOff = v.rootRef() * 8L
        if (rootOff < StructSpec.HDR_SIZE_BYTES.toLong() || rootOff + L.rootShape.rowSize.toLong() > imgLen) return null
        if (v.getI32(rootOff + L.rootOffFormatVersion.toLong()) != L.FORMAT_VERSION) return null

        val filesRef = v.getU32(rootOff + L.rootOffFiles.toLong())
        val addrsRef = v.getU32(rootOff + L.rootOffAddrs.toLong())
        val namesRef = v.getU32(rootOff + L.rootOffNames.toLong())
        val declsRef = v.getU32(rootOff + L.rootOffDecls.toLong())
        val refsRef = v.getU32(rootOff + L.rootOffRefs.toLong())
        val declEdgesRef = v.getU32(rootOff + L.rootOffDeclEdges.toLong())
        val refTargetsRef = v.getU32(rootOff + L.rootOffRefTargets.toLong())
        val usesRef = v.getU32(rootOff + L.rootOffUsesRefIdx.toLong())
        val withinRef = v.getU32(rootOff + L.rootOffWithinRefIdx.toLong())
        val subtypesRef = v.getU32(rootOff + L.rootOffSubtypesDeclIdx.toLong())
        val overridersRef = v.getU32(rootOff + L.rootOffOverridersDeclIdx.toLong())
        val actualsRef = v.getU32(rootOff + L.rootOffActualsDeclIdx.toLong())
        val typedRef = v.getU32(rootOff + L.rootOffTypedDeclIdx.toLong())
        val childrenRef = v.getU32(rootOff + L.rootOffChildrenDeclIdx.toLong())
        val ctorsRef = v.getU32(rootOff + L.rootOffCtorAddrIdx.toLong())
        val nameDeclsRef = v.getU32(rootOff + L.rootOffNameDeclIdx.toLong())

        // Validate all 16 array headers and element byte bounds in O(1) without touching table pages.
        val fileCount = v.arrayLength(filesRef, L.fileShape.rowSize)
        val addrCount = v.arrayLength(addrsRef, L.addrShape.rowSize)
        val nameCount = v.arrayLength(namesRef, L.nameShape.rowSize)
        val declCount = v.arrayLength(declsRef, L.declShape.rowSize)
        val refCount = v.arrayLength(refsRef, L.refShape.rowSize)
        v.arrayLength(declEdgesRef, 4)
        v.arrayLength(refTargetsRef, 4)
        val usesLen = v.arrayLength(usesRef, 4)
        val withinLen = v.arrayLength(withinRef, 4)
        val subtypesLen = v.arrayLength(subtypesRef, 4)
        val overridersLen = v.arrayLength(overridersRef, 4)
        val actualsLen = v.arrayLength(actualsRef, 4)
        val typedLen = v.arrayLength(typedRef, 4)
        v.arrayLength(childrenRef, 4)
        v.arrayLength(ctorsRef, 4)
        v.arrayLength(nameDeclsRef, 4)

        val declMapSize = v.getI32(rootOff + L.rootOffDeclMapSize.toLong())
        val usesKeyCount = v.getI32(rootOff + L.rootOffUsesKeyCount.toLong())
        val withinKeyCount = v.getI32(rootOff + L.rootOffWithinKeyCount.toLong())
        val subtypesKeyCount = v.getI32(rootOff + L.rootOffSubtypesKeyCount.toLong())
        val overridersKeyCount = v.getI32(rootOff + L.rootOffOverridersKeyCount.toLong())
        val actualsKeyCount = v.getI32(rootOff + L.rootOffActualsKeyCount.toLong())
        val typedKeyCount = v.getI32(rootOff + L.rootOffTypedKeyCount.toLong())
        require(declMapSize in 0..minOf(addrCount, declCount))
        require(usesKeyCount in 0..minOf(addrCount, usesLen))
        require(withinKeyCount in 0..minOf(addrCount, withinLen))
        require(subtypesKeyCount in 0..minOf(addrCount, subtypesLen))
        require(overridersKeyCount in 0..minOf(addrCount, overridersLen))
        require(actualsKeyCount in 0..minOf(addrCount, actualsLen))
        require(typedKeyCount in 0..minOf(addrCount, typedLen))

        return MappedSemanticFactsIndex(
            mapped = mapped,
            declMapSize = declMapSize,
            usesKeyCount = usesKeyCount,
            withinKeyCount = withinKeyCount,
            subtypesKeyCount = subtypesKeyCount,
            overridersKeyCount = overridersKeyCount,
            actualsKeyCount = actualsKeyCount,
            typedKeyCount = typedKeyCount,
            fileElem0 = v.arrayElem0(filesRef),
            fileCount = fileCount,
            addrElem0 = v.arrayElem0(addrsRef),
            addrCount = addrCount,
            nameElem0 = v.arrayElem0(namesRef),
            nameCount = nameCount,
            declElem0 = v.arrayElem0(declsRef),
            declCount = declCount,
            refElem0 = v.arrayElem0(refsRef),
            refCount = refCount,
            declEdgesElem0 = v.arrayElem0(declEdgesRef),
            refTargetsElem0 = v.arrayElem0(refTargetsRef),
            usesRefIdxElem0 = v.arrayElem0(usesRef),
            withinRefIdxElem0 = v.arrayElem0(withinRef),
            subtypesDeclIdxElem0 = v.arrayElem0(subtypesRef),
            overridersDeclIdxElem0 = v.arrayElem0(overridersRef),
            actualsDeclIdxElem0 = v.arrayElem0(actualsRef),
            typedDeclIdxElem0 = v.arrayElem0(typedRef),
            childrenDeclIdxElem0 = v.arrayElem0(childrenRef),
            ctorAddrIdxElem0 = v.arrayElem0(ctorsRef),
            nameDeclIdxElem0 = v.arrayElem0(nameDeclsRef),
        )
    }

    /**
     * Compiles a collection of [SemanticFile]s into a single canonical Rev 4 `.rstruct` image
     * with pre-sorted files, addresses, names, per-file spans, and all 12 CSR reverse indices.
     */
    fun encode(files: Collection<SemanticFile>): ByteArray {
        val sortedFiles = files.toTypedArray()
        java.util.Arrays.sort(sortedFiles) { a, b -> compareUnsignedUtf8(a.path, b.path) }
        val fileCount = sortedFiles.size

        // 1. Collect unique addresses across all declarations, references, and constructor owners.
        var totalDecls = 0
        var totalRefs = 0
        var totalDeclEdges = 0
        var totalRefTargets = 0
        for (fi in 0 until fileCount) {
            val f = sortedFiles[fi]
            totalDecls += f.declarations.size
            totalRefs += f.references.size
            for (d in f.declarations) totalDeclEdges += d.supertypes.size + d.overrides.size + d.expects.size
            for (r in f.references) totalRefTargets += r.targets.size
        }

        val addrSet = HashSet<String>(maxOf(16, (totalDecls + totalRefs) * 2))
        val nameSet = HashSet<String>(maxOf(16, totalDecls))
        for (fi in 0 until fileCount) {
            val f = sortedFiles[fi]
            for (d in f.declarations) {
                addrSet.add(d.address)
                d.parent?.let(addrSet::add)
                d.typeAddress?.let(addrSet::add)
                for (s in d.supertypes) addrSet.add(s)
                for (o in d.overrides) addrSet.add(o)
                for (x in d.expects) addrSet.add(x)
                nameSet.add(d.name)
            }
            for (r in f.references) {
                r.parent?.let(addrSet::add)
                for (t in r.targets) {
                    addrSet.add(t)
                    val beforeAt = t.substringBefore('@')
                    if ("#<init>(" in beforeAt) {
                        addrSet.add(beforeAt.substringBefore("#<init>(") + "@" + t.substringAfter('@'))
                    }
                }
            }
        }

        val sortedAddrs = addrSet.toTypedArray()
        java.util.Arrays.sort(sortedAddrs, ::compareUnsignedUtf8)
        val addrCount = sortedAddrs.size
        val addrIdMap = HashMap<String, Int>(addrCount * 2)
        for (i in 0 until addrCount) addrIdMap[sortedAddrs[i]] = i

        val sortedNames = nameSet.toTypedArray()
        java.util.Arrays.sort(sortedNames, ::compareUnsignedUtf8)
        val nameCount = sortedNames.size
        val nameIdMap = HashMap<String, Int>(nameCount * 2)
        for (i in 0 until nameCount) nameIdMap[sortedNames[i]] = i

        // 2. Flatten per-file declarations & references (sorted by line, column within each file).
        val fileDeclStart = IntArray(fileCount)
        val fileDeclCount = IntArray(fileCount)
        val fileRefStart = IntArray(fileCount)
        val fileRefCount = IntArray(fileCount)

        val dFileId = IntArray(totalDecls)
        val dAddrId = IntArray(totalDecls)
        val dParentAddrId = IntArray(totalDecls)
        val dTypeAddrId = IntArray(totalDecls)
        val dLine = IntArray(totalDecls)
        val dCol = IntArray(totalDecls)
        val dEnd = IntArray(totalDecls)
        val dFlags = IntArray(totalDecls)
        val dSuperStart = IntArray(totalDecls)
        val dSuperCount = IntArray(totalDecls)
        val dOverStart = IntArray(totalDecls)
        val dOverCount = IntArray(totalDecls)
        val dExpectStart = IntArray(totalDecls)
        val dExpectCount = IntArray(totalDecls)
        val dKind = arrayOfNulls<String>(totalDecls)
        val dName = arrayOfNulls<String>(totalDecls)
        val dType = arrayOfNulls<String>(totalDecls)
        val declEdges = IntArray(totalDeclEdges)

        val rFileId = IntArray(totalRefs)
        val rParentAddrId = IntArray(totalRefs)
        val rLine = IntArray(totalRefs)
        val rCol = IntArray(totalRefs)
        val rFlags = IntArray(totalRefs)
        val rTargetStart = IntArray(totalRefs)
        val rTargetCount = IntArray(totalRefs)
        val refTargets = IntArray(totalRefTargets)

        val addrDeclIdx = IntArray(addrCount) { -1 }

        var dCursor = 0
        var dEdgeCursor = 0
        var rCursor = 0
        var rTargetCursor = 0
        val L = SemanticIndexStructLayout

        for (fi in 0 until fileCount) {
            val f = sortedFiles[fi]
            val fDecls = if (f.declarations.size <= 1) f.declarations else f.declarations.sortedWith(compareBy({ it.line }, { it.column }))
            fileDeclStart[fi] = dCursor
            fileDeclCount[fi] = fDecls.size
            for (k in fDecls.indices) {
                val d = fDecls[k]
                val di = dCursor++
                val aid = addrIdMap.getValue(d.address)
                addrDeclIdx[aid] = di
                dFileId[di] = fi
                dAddrId[di] = aid
                dParentAddrId[di] = d.parent?.let(addrIdMap::getValue) ?: -1
                dTypeAddrId[di] = d.typeAddress?.let(addrIdMap::getValue) ?: -1
                dLine[di] = d.line
                dCol[di] = d.column
                dEnd[di] = d.end
                var fl = 0
                if (d.hidden) fl = fl or L.DECL_FLAG_HIDDEN
                if (d.type != null) fl = fl or L.DECL_FLAG_HAS_TYPE
                dFlags[di] = fl
                dKind[di] = d.kind
                dName[di] = d.name
                dType[di] = d.type ?: ""

                dSuperStart[di] = dEdgeCursor
                dSuperCount[di] = d.supertypes.size
                for (s in d.supertypes) declEdges[dEdgeCursor++] = addrIdMap.getValue(s)

                dOverStart[di] = dEdgeCursor
                dOverCount[di] = d.overrides.size
                for (o in d.overrides) declEdges[dEdgeCursor++] = addrIdMap.getValue(o)

                dExpectStart[di] = dEdgeCursor
                dExpectCount[di] = d.expects.size
                for (x in d.expects) declEdges[dEdgeCursor++] = addrIdMap.getValue(x)
            }

            val fRefs = if (f.references.size <= 1) f.references else f.references.sortedWith(compareBy({ it.line }, { it.column }))
            fileRefStart[fi] = rCursor
            fileRefCount[fi] = fRefs.size
            for (k in fRefs.indices) {
                val r = fRefs[k]
                val ri = rCursor++
                rFileId[ri] = fi
                rParentAddrId[ri] = r.parent?.let(addrIdMap::getValue) ?: -1
                rLine[ri] = r.line
                rCol[ri] = r.column
                rFlags[ri] = r.flags
                rTargetStart[ri] = rTargetCursor
                rTargetCount[ri] = r.targets.size
                for (t in r.targets) refTargets[rTargetCursor++] = addrIdMap.getValue(t)
            }
        }

        // 3. Build all CSR reverse adjacencies in linear primitive passes (zero HashMap/List boxing!).
        var declMapSize = 0
        for (aid in 0 until addrCount) if (addrDeclIdx[aid] >= 0) declMapSize++

        val usesAdj = buildRefTargetCsr(addrCount, totalRefs, rTargetStart, rTargetCount, refTargets)
        val withinAdj = buildRefParentCsr(addrCount, totalRefs, rParentAddrId)
        val subtypesAdj = buildDeclEdgeCsr(addrCount, addrDeclIdx, dSuperStart, dSuperCount, declEdges)
        val overridersAdj = buildDeclEdgeCsr(addrCount, addrDeclIdx, dOverStart, dOverCount, declEdges)
        val actualsAdj = buildDeclEdgeCsr(addrCount, addrDeclIdx, dExpectStart, dExpectCount, declEdges)
        val typedAdj = buildDeclSingleAddrCsr(addrCount, addrDeclIdx, dTypeAddrId)
        val childrenAdj = buildDeclSingleAddrCsr(addrCount, addrDeclIdx, dParentAddrId)
        val ctorsAdj = buildCtorsCsr(addrCount, sortedAddrs, usesAdj.counts, addrIdMap)
        val nameAdj = buildNameCsr(nameCount, addrCount, addrDeclIdx, dName, nameIdMap)

        return writeBlock(
            sortedFiles, sortedAddrs, sortedNames,
            fileDeclStart, fileDeclCount, fileRefStart, fileRefCount,
            addrDeclIdx, declMapSize,
            dFileId, dAddrId, dParentAddrId, dTypeAddrId, dLine, dCol, dEnd, dFlags,
            dSuperStart, dSuperCount, dOverStart, dOverCount, dExpectStart, dExpectCount,
            dKind, dName, dType, declEdges,
            rFileId, rParentAddrId, rLine, rCol, rFlags, rTargetStart, rTargetCount, refTargets,
            usesAdj, withinAdj, subtypesAdj, overridersAdj, actualsAdj, typedAdj, childrenAdj, ctorsAdj, nameAdj,
        )
    }

    private fun buildRefTargetCsr(
        addrCount: Int,
        totalRefs: Int,
        rTargetStart: IntArray,
        rTargetCount: IntArray,
        refTargets: IntArray,
    ): CsrAdj {
        val counts = IntArray(addrCount)
        for (ri in 0 until totalRefs) {
            val s = rTargetStart[ri]
            val c = rTargetCount[ri]
            for (k in 0 until c) counts[refTargets[s + k]]++
        }
        val starts = IntArray(addrCount)
        val cur = IntArray(addrCount)
        var pos = 0
        var nonEmpty = 0
        for (a in 0 until addrCount) {
            starts[a] = pos
            cur[a] = pos
            val c = counts[a]
            if (c > 0) nonEmpty++
            pos += c
        }
        val flat = IntArray(pos)
        for (ri in 0 until totalRefs) {
            val s = rTargetStart[ri]
            val c = rTargetCount[ri]
            for (k in 0 until c) {
                val aid = refTargets[s + k]
                flat[cur[aid]++] = ri
            }
        }
        return CsrAdj(starts, counts, flat, nonEmpty)
    }

    private fun buildRefParentCsr(addrCount: Int, totalRefs: Int, rParentAddrId: IntArray): CsrAdj {
        val counts = IntArray(addrCount)
        for (ri in 0 until totalRefs) {
            val p = rParentAddrId[ri]
            if (p >= 0) counts[p]++
        }
        val starts = IntArray(addrCount)
        val cur = IntArray(addrCount)
        var pos = 0
        var nonEmpty = 0
        for (a in 0 until addrCount) {
            starts[a] = pos
            cur[a] = pos
            val c = counts[a]
            if (c > 0) nonEmpty++
            pos += c
        }
        val flat = IntArray(pos)
        for (ri in 0 until totalRefs) {
            val p = rParentAddrId[ri]
            if (p >= 0) flat[cur[p]++] = ri
        }
        return CsrAdj(starts, counts, flat, nonEmpty)
    }

    private fun buildDeclEdgeCsr(
        addrCount: Int,
        addrDeclIdx: IntArray,
        edgeStart: IntArray,
        edgeCount: IntArray,
        declEdges: IntArray,
    ): CsrAdj {
        val counts = IntArray(addrCount)
        for (aid in 0 until addrCount) {
            val di = addrDeclIdx[aid]
            if (di < 0) continue
            val s = edgeStart[di]
            val c = edgeCount[di]
            for (k in 0 until c) counts[declEdges[s + k]]++
        }
        val starts = IntArray(addrCount)
        val cur = IntArray(addrCount)
        var pos = 0
        var nonEmpty = 0
        for (a in 0 until addrCount) {
            starts[a] = pos
            cur[a] = pos
            val c = counts[a]
            if (c > 0) nonEmpty++
            pos += c
        }
        val flat = IntArray(pos)
        for (aid in 0 until addrCount) {
            val di = addrDeclIdx[aid]
            if (di < 0) continue
            val s = edgeStart[di]
            val c = edgeCount[di]
            for (k in 0 until c) {
                val target = declEdges[s + k]
                flat[cur[target]++] = di
            }
        }
        return CsrAdj(starts, counts, flat, nonEmpty)
    }

    private fun buildDeclSingleAddrCsr(addrCount: Int, addrDeclIdx: IntArray, targetAddrId: IntArray): CsrAdj {
        val counts = IntArray(addrCount)
        for (aid in 0 until addrCount) {
            val di = addrDeclIdx[aid]
            if (di < 0) continue
            val t = targetAddrId[di]
            if (t >= 0) counts[t]++
        }
        val starts = IntArray(addrCount)
        val cur = IntArray(addrCount)
        var pos = 0
        var nonEmpty = 0
        for (a in 0 until addrCount) {
            starts[a] = pos
            cur[a] = pos
            val c = counts[a]
            if (c > 0) nonEmpty++
            pos += c
        }
        val flat = IntArray(pos)
        for (aid in 0 until addrCount) {
            val di = addrDeclIdx[aid]
            if (di < 0) continue
            val t = targetAddrId[di]
            if (t >= 0) flat[cur[t]++] = di
        }
        return CsrAdj(starts, counts, flat, nonEmpty)
    }

    private fun buildCtorsCsr(
        addrCount: Int,
        sortedAddrs: Array<String>,
        usesCounts: IntArray,
        addrIdMap: HashMap<String, Int>,
    ): CsrAdj {
        val counts = IntArray(addrCount)
        val ownerOf = IntArray(addrCount) { -1 }
        for (aid in 0 until addrCount) {
            if (usesCounts[aid] == 0) continue
            val addr = sortedAddrs[aid]
            val beforeAt = addr.substringBefore('@')
            if ("#<init>(" in beforeAt) {
                val owner = beforeAt.substringBefore("#<init>(") + "@" + addr.substringAfter('@')
                val oid = addrIdMap[owner] ?: continue
                ownerOf[aid] = oid
                counts[oid]++
            }
        }
        val starts = IntArray(addrCount)
        val cur = IntArray(addrCount)
        var pos = 0
        var nonEmpty = 0
        for (a in 0 until addrCount) {
            starts[a] = pos
            cur[a] = pos
            val c = counts[a]
            if (c > 0) nonEmpty++
            pos += c
        }
        val flat = IntArray(pos)
        for (aid in 0 until addrCount) {
            val oid = ownerOf[aid]
            if (oid >= 0) flat[cur[oid]++] = aid
        }
        return CsrAdj(starts, counts, flat, nonEmpty)
    }

    private fun buildNameCsr(
        nameCount: Int,
        addrCount: Int,
        addrDeclIdx: IntArray,
        dName: Array<String?>,
        nameIdMap: HashMap<String, Int>,
    ): CsrAdj {
        val counts = IntArray(nameCount)
        for (aid in 0 until addrCount) {
            val di = addrDeclIdx[aid]
            if (di < 0) continue
            val nid = nameIdMap.getValue(dName[di]!!)
            counts[nid]++
        }
        val starts = IntArray(nameCount)
        val cur = IntArray(nameCount)
        var pos = 0
        var nonEmpty = 0
        for (n in 0 until nameCount) {
            starts[n] = pos
            cur[n] = pos
            val c = counts[n]
            if (c > 0) nonEmpty++
            pos += c
        }
        val flat = IntArray(pos)
        for (aid in 0 until addrCount) {
            val di = addrDeclIdx[aid]
            if (di < 0) continue
            val nid = nameIdMap.getValue(dName[di]!!)
            flat[cur[nid]++] = di
        }
        return CsrAdj(starts, counts, flat, nonEmpty)
    }

    private fun writeBlock(
        sortedFiles: Array<SemanticFile>,
        sortedAddrs: Array<String>,
        sortedNames: Array<String>,
        fileDeclStart: IntArray,
        fileDeclCount: IntArray,
        fileRefStart: IntArray,
        fileRefCount: IntArray,
        addrDeclIdx: IntArray,
        declMapSize: Int,
        dFileId: IntArray,
        dAddrId: IntArray,
        dParentAddrId: IntArray,
        dTypeAddrId: IntArray,
        dLine: IntArray,
        dCol: IntArray,
        dEnd: IntArray,
        dFlags: IntArray,
        dSuperStart: IntArray,
        dSuperCount: IntArray,
        dOverStart: IntArray,
        dOverCount: IntArray,
        dExpectStart: IntArray,
        dExpectCount: IntArray,
        dKind: Array<String?>,
        dName: Array<String?>,
        dType: Array<String?>,
        declEdges: IntArray,
        rFileId: IntArray,
        rParentAddrId: IntArray,
        rLine: IntArray,
        rCol: IntArray,
        rFlags: IntArray,
        rTargetStart: IntArray,
        rTargetCount: IntArray,
        refTargets: IntArray,
        usesAdj: CsrAdj,
        withinAdj: CsrAdj,
        subtypesAdj: CsrAdj,
        overridersAdj: CsrAdj,
        actualsAdj: CsrAdj,
        typedAdj: CsrAdj,
        childrenAdj: CsrAdj,
        ctorsAdj: CsrAdj,
        nameAdj: CsrAdj,
    ): ByteArray {
        val L = SemanticIndexStructLayout
        val fileCount = sortedFiles.size
        val addrCount = sortedAddrs.size
        val nameCount = sortedNames.size
        val declCount = dFileId.size
        val refCount = rFileId.size

        val estCap = maxOf(
            4096,
            fileCount * (L.fileShape.rowSize + 96) +
                addrCount * (L.addrShape.rowSize + 40) +
                nameCount * (L.nameShape.rowSize + 16) +
                declCount * (L.declShape.rowSize + 16) +
                refCount * L.refShape.rowSize +
                (declEdges.size + refTargets.size + usesAdj.flat.size + withinAdj.flat.size +
                    subtypesAdj.flat.size + overridersAdj.flat.size + actualsAdj.flat.size +
                    typedAdj.flat.size + childrenAdj.flat.size + ctorsAdj.flat.size + nameAdj.flat.size) * 4,
        )
        val b = BlockBuilder(features = FEATURES, initialCap = estCap)
        val sidRoot = L.registerAllShapes(b)
        b.writeShapeTable()

        val rootOff = b.allocHeap(L.rootShape.rowSize, L.rootShape.alignment)
        b.setRootRef(sidRoot, rootOff ushr 3)

        b.putI32(rootOff + L.rootOffFormatVersion, L.FORMAT_VERSION)
        b.putI32(rootOff + L.rootOffDeclMapSize, declMapSize)
        b.putI32(rootOff + L.rootOffUsesKeyCount, usesAdj.nonEmptyKeys)
        b.putI32(rootOff + L.rootOffWithinKeyCount, withinAdj.nonEmptyKeys)
        b.putI32(rootOff + L.rootOffSubtypesKeyCount, subtypesAdj.nonEmptyKeys)
        b.putI32(rootOff + L.rootOffOverridersKeyCount, overridersAdj.nonEmptyKeys)
        b.putI32(rootOff + L.rootOffActualsKeyCount, actualsAdj.nonEmptyKeys)
        b.putI32(rootOff + L.rootOffTypedKeyCount, typedAdj.nonEmptyKeys)

        // Files
        val (fileElem0, fileRef) = b.allocArray(fileCount, L.fileShape.rowSize, L.fileShape.alignment, fileCount)
        b.putI32(rootOff + L.rootOffFiles, fileRef)
        var rowOff = fileElem0
        for (fi in 0 until fileCount) {
            val f = sortedFiles[fi]
            b.writeStr16(rowOff + L.fOffPath, f.path)
            b.writeStr16(rowOff + L.fOffKey, f.key)
            b.writeStr16(rowOff + L.fOffModule, f.module)
            b.writeStr16(rowOff + L.fOffDigest, f.digest)
            b.putI32(rowOff + L.fOffFamily, f.family?.ordinal ?: -1)
            b.putI32(rowOff + L.fOffDeclStart, fileDeclStart[fi])
            b.putI32(rowOff + L.fOffDeclCount, fileDeclCount[fi])
            b.putI32(rowOff + L.fOffRefStart, fileRefStart[fi])
            b.putI32(rowOff + L.fOffRefCount, fileRefCount[fi])
            rowOff += L.fileShape.rowSize
        }

        // Addresses
        val (addrElem0, addrRef) = b.allocArray(addrCount, L.addrShape.rowSize, L.addrShape.alignment, addrCount)
        b.putI32(rootOff + L.rootOffAddrs, addrRef)
        rowOff = addrElem0
        for (aid in 0 until addrCount) {
            b.writeStr16(rowOff + L.aOffAddress, sortedAddrs[aid])
            b.putI32(rowOff + L.aOffDeclIdx, addrDeclIdx[aid])
            b.putI32(rowOff + L.aOffUsesStart, usesAdj.starts[aid])
            b.putI32(rowOff + L.aOffUsesCount, usesAdj.counts[aid])
            b.putI32(rowOff + L.aOffWithinStart, withinAdj.starts[aid])
            b.putI32(rowOff + L.aOffWithinCount, withinAdj.counts[aid])
            b.putI32(rowOff + L.aOffSubtypesStart, subtypesAdj.starts[aid])
            b.putI32(rowOff + L.aOffSubtypesCount, subtypesAdj.counts[aid])
            b.putI32(rowOff + L.aOffOverridersStart, overridersAdj.starts[aid])
            b.putI32(rowOff + L.aOffOverridersCount, overridersAdj.counts[aid])
            b.putI32(rowOff + L.aOffActualsStart, actualsAdj.starts[aid])
            b.putI32(rowOff + L.aOffActualsCount, actualsAdj.counts[aid])
            b.putI32(rowOff + L.aOffTypedStart, typedAdj.starts[aid])
            b.putI32(rowOff + L.aOffTypedCount, typedAdj.counts[aid])
            b.putI32(rowOff + L.aOffChildrenStart, childrenAdj.starts[aid])
            b.putI32(rowOff + L.aOffChildrenCount, childrenAdj.counts[aid])
            b.putI32(rowOff + L.aOffCtorsStart, ctorsAdj.starts[aid])
            b.putI32(rowOff + L.aOffCtorsCount, ctorsAdj.counts[aid])
            rowOff += L.addrShape.rowSize
        }

        // Names
        val (nameElem0, nameRef) = b.allocArray(nameCount, L.nameShape.rowSize, L.nameShape.alignment, nameCount)
        b.putI32(rootOff + L.rootOffNames, nameRef)
        rowOff = nameElem0
        for (ni in 0 until nameCount) {
            b.writeStr16(rowOff + L.nOffName, sortedNames[ni])
            b.putI32(rowOff + L.nOffDeclStart, nameAdj.starts[ni])
            b.putI32(rowOff + L.nOffDeclCount, nameAdj.counts[ni])
            rowOff += L.nameShape.rowSize
        }

        // Declarations
        val (declElem0, declRef) = b.allocArray(declCount, L.declShape.rowSize, L.declShape.alignment, declCount)
        b.putI32(rootOff + L.rootOffDecls, declRef)
        writeDeclRows(
            b, declElem0, dFileId, dAddrId, dParentAddrId, dTypeAddrId, dLine, dCol, dEnd, dFlags,
            dSuperStart, dSuperCount, dOverStart, dOverCount, dExpectStart, dExpectCount, dKind, dName, dType,
        )

        // References
        val (refElem0, refRef) = b.allocArray(refCount, L.refShape.rowSize, L.refShape.alignment, refCount)
        b.putI32(rootOff + L.rootOffRefs, refRef)
        writeRefRows(b, refElem0, rFileId, rParentAddrId, rLine, rCol, rFlags, rTargetStart, rTargetCount)

        // Flat I32 CSR arrays
        fun writeI32Field(fieldOff: Int, values: IntArray) {
            val (elem0, ref) = b.allocArray(values.size, 4, 4, values.size)
            b.putI32(rootOff + fieldOff, ref)
            b.putI32Array(elem0, values)
        }
        writeI32Field(L.rootOffDeclEdges, declEdges)
        writeI32Field(L.rootOffRefTargets, refTargets)
        writeI32Field(L.rootOffUsesRefIdx, usesAdj.flat)
        writeI32Field(L.rootOffWithinRefIdx, withinAdj.flat)
        writeI32Field(L.rootOffSubtypesDeclIdx, subtypesAdj.flat)
        writeI32Field(L.rootOffOverridersDeclIdx, overridersAdj.flat)
        writeI32Field(L.rootOffActualsDeclIdx, actualsAdj.flat)
        writeI32Field(L.rootOffTypedDeclIdx, typedAdj.flat)
        writeI32Field(L.rootOffChildrenDeclIdx, childrenAdj.flat)
        writeI32Field(L.rootOffCtorAddrIdx, ctorsAdj.flat)
        writeI32Field(L.rootOffNameDeclIdx, nameAdj.flat)

        return b.finish()
    }

    private fun writeDeclRows(
        b: BlockBuilder,
        elem0: Int,
        dFileId: IntArray,
        dAddrId: IntArray,
        dParentAddrId: IntArray,
        dTypeAddrId: IntArray,
        dLine: IntArray,
        dCol: IntArray,
        dEnd: IntArray,
        dFlags: IntArray,
        dSuperStart: IntArray,
        dSuperCount: IntArray,
        dOverStart: IntArray,
        dOverCount: IntArray,
        dExpectStart: IntArray,
        dExpectCount: IntArray,
        dKind: Array<String?>,
        dName: Array<String?>,
        dType: Array<String?>,
    ) {
        val L = SemanticIndexStructLayout
        var rowOff = elem0
        val stride = L.declShape.rowSize
        for (i in dFileId.indices) {
            b.putI32(rowOff + L.dOffFileId, dFileId[i])
            b.putI32(rowOff + L.dOffAddrId, dAddrId[i])
            b.putI32(rowOff + L.dOffParentAddrId, dParentAddrId[i])
            b.putI32(rowOff + L.dOffTypeAddrId, dTypeAddrId[i])
            b.putI32(rowOff + L.dOffLine, dLine[i])
            b.putI32(rowOff + L.dOffColumn, dCol[i])
            b.putI32(rowOff + L.dOffEnd, dEnd[i])
            b.putI32(rowOff + L.dOffFlags, dFlags[i])
            b.putI32(rowOff + L.dOffSuperStart, dSuperStart[i])
            b.putI32(rowOff + L.dOffSuperCount, dSuperCount[i])
            b.putI32(rowOff + L.dOffOverStart, dOverStart[i])
            b.putI32(rowOff + L.dOffOverCount, dOverCount[i])
            b.putI32(rowOff + L.dOffExpectStart, dExpectStart[i])
            b.putI32(rowOff + L.dOffExpectCount, dExpectCount[i])
            b.writeStr16(rowOff + L.dOffKind, dKind[i]!!)
            b.writeStr16(rowOff + L.dOffName, dName[i]!!)
            b.writeStr16(rowOff + L.dOffType, dType[i]!!)
            rowOff += stride
        }
    }

    private fun writeRefRows(
        b: BlockBuilder,
        elem0: Int,
        rFileId: IntArray,
        rParentAddrId: IntArray,
        rLine: IntArray,
        rCol: IntArray,
        rFlags: IntArray,
        rTargetStart: IntArray,
        rTargetCount: IntArray,
    ) {
        val L = SemanticIndexStructLayout
        var rowOff = elem0
        val stride = L.refShape.rowSize
        for (i in rFileId.indices) {
            b.putI32(rowOff + L.rOffFileId, rFileId[i])
            b.putI32(rowOff + L.rOffParentAddrId, rParentAddrId[i])
            b.putI32(rowOff + L.rOffLine, rLine[i])
            b.putI32(rowOff + L.rOffColumn, rCol[i])
            b.putI32(rowOff + L.rOffFlags, rFlags[i])
            b.putI32(rowOff + L.rOffTargetStart, rTargetStart[i])
            b.putI32(rowOff + L.rOffTargetCount, rTargetCount[i])
            rowOff += stride
        }
    }
}

/**
 * Off-heap mmap-backed query engine for [SemanticIndex].
 * Replaces all 12 lazy JVM HashMaps (`declarations`, `uses`, `within`, `subtypes`, `overriders`,
 * `actuals`, `typed`, `constructors`, `places`, `children`, `lines`, `byName`) plus the in-memory
 * `files` object graph with direct JDK 25 FFM MemorySegment reads over dense CSR tables.
 */
class MappedSemanticFactsIndex internal constructor(
    val mapped: MappedBlock,
    private val declMapSize: Int,
    private val usesKeyCount: Int,
    private val withinKeyCount: Int,
    private val subtypesKeyCount: Int,
    private val overridersKeyCount: Int,
    private val actualsKeyCount: Int,
    private val typedKeyCount: Int,
    private val fileElem0: Long,
    val fileCount: Int,
    private val addrElem0: Long,
    val addrCount: Int,
    private val nameElem0: Long,
    val nameCount: Int,
    private val declElem0: Long,
    val declCount: Int,
    private val refElem0: Long,
    val refCount: Int,
    private val declEdgesElem0: Long,
    private val refTargetsElem0: Long,
    private val usesRefIdxElem0: Long,
    private val withinRefIdxElem0: Long,
    private val subtypesDeclIdxElem0: Long,
    private val overridersDeclIdxElem0: Long,
    private val actualsDeclIdxElem0: Long,
    private val typedDeclIdxElem0: Long,
    private val childrenDeclIdxElem0: Long,
    private val ctorAddrIdxElem0: Long,
    private val nameDeclIdxElem0: Long,
) {
    private val view: FfmBlockView = mapped.view
    private val fileStride: Long = SemanticIndexStructLayout.fileShape.rowSize.toLong()
    private val addrStride: Long = SemanticIndexStructLayout.addrShape.rowSize.toLong()
    private val nameStride: Long = SemanticIndexStructLayout.nameShape.rowSize.toLong()
    private val declStride: Long = SemanticIndexStructLayout.declShape.rowSize.toLong()
    private val refStride: Long = SemanticIndexStructLayout.refShape.rowSize.toLong()

    private val pathCache = arrayOfNulls<String>(fileCount)
    private val keyCache = arrayOfNulls<String>(fileCount)
    private val moduleCache = arrayOfNulls<String>(fileCount)
    private val digestCache = arrayOfNulls<String>(fileCount)
    @Volatile
    private var addrCacheRef: java.lang.ref.SoftReference<Array<String?>>? = null
    private val families = KotlinFamily.entries

    val mappedByteSize: Long get() = mapped.byteSize

    private fun fileRow(fid: Int): Long = fileElem0 + fid.toLong() * fileStride
    private fun addrRow(aid: Int): Long = addrElem0 + aid.toLong() * addrStride
    private fun nameRow(nid: Int): Long = nameElem0 + nid.toLong() * nameStride
    private fun declRow(di: Int): Long = declElem0 + di.toLong() * declStride
    private fun refRow(ri: Int): Long = refElem0 + ri.toLong() * refStride

    fun cachedPath(fid: Int): String = pathCache[fid]
        ?: view.readStr16(fileRow(fid) + SemanticIndexStructLayout.fOffPath.toLong()).also { pathCache[fid] = it }

    fun cachedKey(fid: Int): String = keyCache[fid]
        ?: view.readStr16(fileRow(fid) + SemanticIndexStructLayout.fOffKey.toLong()).also { keyCache[fid] = it }

    fun cachedModule(fid: Int): String = moduleCache[fid]
        ?: view.readStr16(fileRow(fid) + SemanticIndexStructLayout.fOffModule.toLong()).also { moduleCache[fid] = it }

    fun cachedDigest(fid: Int): String = digestCache[fid]
        ?: view.readStr16(fileRow(fid) + SemanticIndexStructLayout.fOffDigest.toLong()).also { digestCache[fid] = it }

    private fun addrCache(): Array<String?> {
        addrCacheRef?.get()?.let { return it }
        val fresh = arrayOfNulls<String>(addrCount)
        addrCacheRef = java.lang.ref.SoftReference(fresh)
        return fresh
    }

    private fun addrString(aid: Int): String {
        val cache = addrCache()
        cache[aid]?.let { return it }
        val value = view.readStr16(addrRow(aid) + SemanticIndexStructLayout.aOffAddress.toLong())
        cache[aid] = value
        return value
    }

    private fun readInternedKind(slotOff: Long): String {
        val len = view.str16Length(slotOff)
        if (len in 4..11) {
            val prefix = view.getI64(slotOff + 4L)
            for (i in KNOWN_KIND_STRINGS.indices) {
                if (KNOWN_KIND_LENGTHS[i] == len && KNOWN_KIND_PREFIXES[i] == prefix) {
                    val candidate = KNOWN_KIND_STRINGS[i]
                    if (len <= 8 || view.eqStr16Ascii(slotOff, candidate, prefix)) return candidate
                }
            }
        }
        return view.readStr16(slotOff)
    }

    companion object {
        private val KNOWN_KIND_STRINGS = arrayOf(
            "class", "function", "property", "interface", "object",
            "constructor", "enum", "typealias", "variable", "parameter",
            "field", "method", "companion", "namespace", "module",
        )
        private val KNOWN_KIND_LENGTHS = IntArray(KNOWN_KIND_STRINGS.size) { KNOWN_KIND_STRINGS[it].length }
        private val KNOWN_KIND_PREFIXES = LongArray(KNOWN_KIND_STRINGS.size) { FfmBlockView.packAsciiPrefix8Le(KNOWN_KIND_STRINGS[it]) }
        private val PROJECTION_TYPE_KINDS = setOf("class", "interface", "object", "enum", "typealias")
        private val PROJECTION_TOP_LEVEL_KINDS = setOf("class", "interface", "object", "enum", "typealias", "function", "property")
    }

    fun declFileId(di: Int): Int =
        view.getI32(declRow(di) + SemanticIndexStructLayout.dOffFileId.toLong())

    /** Zero-allocation filter for top-level / type visible declarations before materializing [SemanticDeclaration]. */
    fun isTopLevelOrTypeVisibleDecl(di: Int): Boolean {
        val L = SemanticIndexStructLayout
        val r = declRow(di)
        val flags = view.getI32(r + L.dOffFlags.toLong())
        if ((flags and L.DECL_FLAG_HIDDEN) != 0) return false
        if (view.str16Length(r + L.dOffName.toLong()) == 0) return false
        val parentAid = view.getI32(r + L.dOffParentAddrId.toLong())
        val kind = readInternedKind(r + L.dOffKind.toLong())
        return (parentAid < 0 && kind in PROJECTION_TOP_LEVEL_KINDS) || kind in PROJECTION_TYPE_KINDS
    }

    fun findFileId(path: String): Int =
        binarySearchStr16(fileElem0, fileStride, SemanticIndexStructLayout.fOffPath.toLong(), fileCount, path)

    fun findAddrId(address: String): Int =
        binarySearchStr16(addrElem0, addrStride, SemanticIndexStructLayout.aOffAddress.toLong(), addrCount, address)

    fun findNameId(name: String): Int =
        binarySearchStr16(nameElem0, nameStride, SemanticIndexStructLayout.nOffName.toLong(), nameCount, name)

    /** O(log N) prefix range query over sorted off-heap `addrs` returning matching `(address, uses)` pairs. */
    fun usesByPrefix(prefix: String): List<Pair<String, List<SemanticReference>>> {
        if (addrCount == 0 || usesKeyCount == 0) return emptyList()
        val L = SemanticIndexStructLayout
        val fieldOff = L.aOffAddress.toLong()
        val startAid = lowerBoundStr16(addrElem0, addrStride, fieldOff, addrCount, prefix)
        if (startAid >= addrCount) return emptyList()
        val out = ArrayList<Pair<String, List<SemanticReference>>>()
        val ascii = FfmBlockView.isAscii(prefix)
        val asciiPrefixLe = if (ascii) FfmBlockView.packAsciiPrefix8Le(prefix) else 0L
        val utf8 = if (ascii) null else prefix.encodeToByteArray()
        val utf8PrefixLe = if (utf8 != null) FfmBlockView.packPrefix8Le(utf8) else 0L
        var aid = startAid
        while (aid < addrCount) {
            val r = addrRow(aid)
            val matches = if (ascii) {
                view.startsWithStr16Ascii(r + fieldOff, prefix, asciiPrefixLe)
            } else {
                view.startsWithStr16Utf8(r + fieldOff, utf8!!, utf8PrefixLe)
            }
            if (!matches) break
            val count = view.getI32(r + L.aOffUsesCount.toLong())
            if (count > 0) {
                val start = view.getI32(r + L.aOffUsesStart.toLong())
                out.add(addrString(aid) to materializeRefList(usesRefIdxElem0, start, count))
            }
            aid++
        }
        return out
    }

    private fun lowerBoundStr16(elem0: Long, stride: Long, fieldOff: Long, length: Int, key: String): Int {
        var lo = 0
        var hi = length
        if (FfmBlockView.isAscii(key)) {
            val prefixBe = FfmBlockView.packAsciiPrefix8Be(key)
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (view.compareStr16Ascii(elem0 + mid.toLong() * stride + fieldOff, key, prefixBe) < 0) lo = mid + 1 else hi = mid
            }
            return lo
        }
        val utf8 = key.encodeToByteArray()
        val prefixBe = FfmBlockView.packPrefix8Be(utf8)
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (view.compareStr16Utf8(elem0 + mid.toLong() * stride + fieldOff, utf8, prefixBe) < 0) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun binarySearchStr16(elem0: Long, stride: Long, fieldOff: Long, length: Int, key: String): Int {
        var lo = 0
        var hi = length - 1
        if (FfmBlockView.isAscii(key)) {
            val prefixBe = FfmBlockView.packAsciiPrefix8Be(key)
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = view.compareStr16Ascii(elem0 + mid.toLong() * stride + fieldOff, key, prefixBe)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }
        val utf8 = key.encodeToByteArray()
        val prefixBe = FfmBlockView.packPrefix8Be(utf8)
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = view.compareStr16Utf8(elem0 + mid.toLong() * stride + fieldOff, utf8, prefixBe)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    /** Reads only `(path -> key)` metadata from `SemFileRow` without materializing declarations/references. */
    fun fileKeys(): HashMap<String, String> {
        val out = HashMap<String, String>(maxOf(16, fileCount * 2))
        for (fid in 0 until fileCount) {
            out[cachedPath(fid)] = cachedKey(fid)
        }
        return out
    }

    fun fileKeyFor(path: String): String? {
        val fid = findFileId(path)
        if (fid < 0) return null
        return cachedKey(fid)
    }

    fun fresh(path: String, digest: String): Boolean {
        val fid = findFileId(path)
        if (fid < 0) return false
        return freshByFileId(fid, digest)
    }

    fun freshByFileId(fid: Int, digest: String): Boolean {
        val slotOff = fileRow(fid) + SemanticIndexStructLayout.fOffDigest.toLong()
        return if (FfmBlockView.isAscii(digest)) {
            view.eqStr16Ascii(slotOff, digest, FfmBlockView.packAsciiPrefix8Le(digest))
        } else {
            val utf8 = digest.encodeToByteArray()
            view.eqStr16Utf8(slotOff, utf8, FfmBlockView.packPrefix8Le(utf8))
        }
    }

    fun materializeDecl(di: Int): SemanticDeclaration {
        val L = SemanticIndexStructLayout
        val r = declRow(di)
        val fid = view.getI32(r + L.dOffFileId.toLong())
        val aid = view.getI32(r + L.dOffAddrId.toLong())
        val parentAid = view.getI32(r + L.dOffParentAddrId.toLong())
        val typeAid = view.getI32(r + L.dOffTypeAddrId.toLong())
        val flags = view.getI32(r + L.dOffFlags.toLong())
        return SemanticDeclaration(
            address = addrString(aid),
            kind = readInternedKind(r + L.dOffKind.toLong()),
            name = view.readStr16(r + L.dOffName.toLong()),
            path = cachedPath(fid),
            line = view.getI32(r + L.dOffLine.toLong()),
            column = view.getI32(r + L.dOffColumn.toLong()),
            end = view.getI32(r + L.dOffEnd.toLong()),
            parent = if (parentAid < 0) null else addrString(parentAid),
            type = if ((flags and L.DECL_FLAG_HAS_TYPE) != 0) view.readStr16(r + L.dOffType.toLong()) else null,
            typeAddress = if (typeAid < 0) null else addrString(typeAid),
            supertypes = readEdgeAddresses(view.getI32(r + L.dOffSuperStart.toLong()), view.getI32(r + L.dOffSuperCount.toLong())),
            overrides = readEdgeAddresses(view.getI32(r + L.dOffOverStart.toLong()), view.getI32(r + L.dOffOverCount.toLong())),
            expects = readEdgeAddresses(view.getI32(r + L.dOffExpectStart.toLong()), view.getI32(r + L.dOffExpectCount.toLong())),
            hidden = (flags and L.DECL_FLAG_HIDDEN) != 0,
        )
    }

    fun materializeRef(ri: Int): SemanticReference {
        val L = SemanticIndexStructLayout
        val r = refRow(ri)
        val fid = view.getI32(r + L.rOffFileId.toLong())
        val parentAid = view.getI32(r + L.rOffParentAddrId.toLong())
        val ts = view.getI32(r + L.rOffTargetStart.toLong())
        val tc = view.getI32(r + L.rOffTargetCount.toLong())
        val targets = if (tc == 0) emptyList() else ArrayList<String>(tc).apply {
            for (k in 0 until tc) add(addrString(view.getI32(refTargetsElem0 + (ts + k).toLong() * 4L)))
        }
        return SemanticReference(
            path = cachedPath(fid),
            line = view.getI32(r + L.rOffLine.toLong()),
            column = view.getI32(r + L.rOffColumn.toLong()),
            targets = targets,
            parent = if (parentAid < 0) null else addrString(parentAid),
            flags = view.getI32(r + L.rOffFlags.toLong()),
        )
    }

    fun materializeFile(fid: Int): SemanticFile {
        val L = SemanticIndexStructLayout
        val r = fileRow(fid)
        val path = cachedPath(fid)
        val key = cachedKey(fid)
        val module = cachedModule(fid)
        val digest = cachedDigest(fid)
        val famOrd = view.getI32(r + L.fOffFamily.toLong())
        val family = if (famOrd in families.indices) families[famOrd] else null
        val ds = view.getI32(r + L.fOffDeclStart.toLong())
        val dc = view.getI32(r + L.fOffDeclCount.toLong())
        val decls = if (dc == 0) emptyList() else ArrayList<SemanticDeclaration>(dc).apply {
            for (k in 0 until dc) add(materializeDecl(ds + k))
        }
        val rs = view.getI32(r + L.fOffRefStart.toLong())
        val rc = view.getI32(r + L.fOffRefCount.toLong())
        val refs = if (rc == 0) emptyList() else ArrayList<SemanticReference>(rc).apply {
            for (k in 0 until rc) add(materializeRef(rs + k))
        }
        return SemanticFile(path, key, module, digest, family, decls, refs)
    }

    private fun readEdgeAddresses(start: Int, count: Int): List<String> {
        if (count == 0) return emptyList()
        val out = ArrayList<String>(count)
        for (k in 0 until count) {
            out.add(addrString(view.getI32(declEdgesElem0 + (start + k).toLong() * 4L)))
        }
        return out
    }

    private fun materializeDeclList(elem0: Long, start: Int, count: Int): List<SemanticDeclaration> {
        if (count == 0) return emptyList()
        val out = ArrayList<SemanticDeclaration>(count)
        for (k in 0 until count) out.add(materializeDecl(view.getI32(elem0 + (start + k).toLong() * 4L)))
        return out
    }

    private fun materializeRefList(elem0: Long, start: Int, count: Int): List<SemanticReference> {
        if (count == 0) return emptyList()
        val out = ArrayList<SemanticReference>(count)
        for (k in 0 until count) out.add(materializeRef(view.getI32(elem0 + (start + k).toLong() * 4L)))
        return out
    }

    fun named(name: String): List<SemanticDeclaration> {
        val nid = findNameId(name)
        if (nid < 0) return emptyList()
        val r = nameRow(nid)
        val s = view.getI32(r + SemanticIndexStructLayout.nOffDeclStart.toLong())
        val c = view.getI32(r + SemanticIndexStructLayout.nOffDeclCount.toLong())
        return materializeDeclList(nameDeclIdxElem0, s, c)
    }

    fun members(address: String): List<SemanticDeclaration> {
        val aid = findAddrId(address)
        if (aid < 0) return emptyList()
        val r = addrRow(aid)
        val s = view.getI32(r + SemanticIndexStructLayout.aOffChildrenStart.toLong())
        val c = view.getI32(r + SemanticIndexStructLayout.aOffChildrenCount.toLong())
        return materializeDeclList(childrenDeclIdxElem0, s, c)
    }

    fun declarationAt(path: String, line: Int, column: Int?): SemanticDeclaration? {
        val fid = findFileId(path)
        if (fid < 0) return null
        return declarationAtFile(fid, line, column)
    }

    private fun declarationAtFile(fid: Int, line: Int, column: Int?): SemanticDeclaration? {
        val L = SemanticIndexStructLayout
        val fr = fileRow(fid)
        val ds = view.getI32(fr + L.fOffDeclStart.toLong())
        val dc = view.getI32(fr + L.fOffDeclCount.toLong())
        if (dc == 0) return null
        var lo = 0
        var hi = dc
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (view.getI32(declRow(ds + mid) + L.dOffLine.toLong()) < line) lo = mid + 1 else hi = mid
        }
        var matchCount = 0
        var singleIdx = -1
        var i = lo
        while (i < dc) {
            val di = ds + i
            val dr = declRow(di)
            if (view.getI32(dr + L.dOffLine.toLong()) != line) break
            if (column != null) {
                if (view.getI32(dr + L.dOffColumn.toLong()) == column) return materializeDecl(di)
            } else {
                matchCount++
                singleIdx = di
            }
            i++
        }
        return if (column == null && matchCount == 1) materializeDecl(singleIdx) else null
    }

    fun enclosing(path: String, line: Int, column: Int?): SemanticDeclaration? {
        val fid = findFileId(path)
        if (fid < 0) return null
        if (column != null) {
            declarationAtFile(fid, line, column)?.let { return it }
        }
        val L = SemanticIndexStructLayout
        val fr = fileRow(fid)
        val ds = view.getI32(fr + L.fOffDeclStart.toLong())
        val dc = view.getI32(fr + L.fOffDeclCount.toLong())
        var bestDi = -1
        var bestLine = Int.MIN_VALUE
        var bestNegEnd = Int.MIN_VALUE
        for (i in 0 until dc) {
            val di = ds + i
            val dr = declRow(di)
            val dl = view.getI32(dr + L.dOffLine.toLong())
            if (dl > line) break
            val de = view.getI32(dr + L.dOffEnd.toLong())
            val hi = if (de > dl) de else dl
            if (line <= hi) {
                val negEnd = -de
                if (bestDi < 0 || dl > bestLine || (dl == bestLine && negEnd > bestNegEnd)) {
                    bestDi = di
                    bestLine = dl
                    bestNegEnd = negEnd
                }
            }
        }
        return if (bestDi < 0) null else materializeDecl(bestDi)
    }

    fun referencesAt(path: String, line: Int): List<SemanticReference> {
        val fid = findFileId(path)
        if (fid < 0) return emptyList()
        val L = SemanticIndexStructLayout
        val fr = fileRow(fid)
        val rs = view.getI32(fr + L.fOffRefStart.toLong())
        val rc = view.getI32(fr + L.fOffRefCount.toLong())
        if (rc == 0) return emptyList()
        var lo = 0
        var hi = rc
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (view.getI32(refRow(rs + mid) + L.rOffLine.toLong()) < line) lo = mid + 1 else hi = mid
        }
        var end = lo
        while (end < rc && view.getI32(refRow(rs + end) + L.rOffLine.toLong()) == line) end++
        if (end == lo) return emptyList()
        val out = ArrayList<SemanticReference>(end - lo)
        for (i in lo until end) out.add(materializeRef(rs + i))
        return out
    }

    /** Pure integer `addrId` BFS over off-heap CSR tables (zero intermediate String/object allocs!). */
    fun family(start: Collection<String>): Set<String> {
        val L = SemanticIndexStructLayout
        val out = LinkedHashSet<String>(maxOf(8, start.size * 2))
        var visited = IntArray(maxOf(8, start.size * 2))
        var visLen = 0
        var qHead = 0

        fun enqueue(aid: Int) {
            for (k in 0 until visLen) if (visited[k] == aid) return
            if (visLen == visited.size) visited = visited.copyOf(visLen * 2)
            visited[visLen++] = aid
        }

        for (s in start) {
            out.add(s)
            val aid = findAddrId(s)
            if (aid >= 0) enqueue(aid)
        }

        while (qHead < visLen) {
            val aid = visited[qHead++]
            val ar = addrRow(aid)
            val di = view.getI32(ar + L.aOffDeclIdx.toLong())
            if (di >= 0) {
                val dr = declRow(di)
                val os = view.getI32(dr + L.dOffOverStart.toLong())
                val oc = view.getI32(dr + L.dOffOverCount.toLong())
                for (k in 0 until oc) enqueue(view.getI32(declEdgesElem0 + (os + k).toLong() * 4L))
                val xs = view.getI32(dr + L.dOffExpectStart.toLong())
                val xc = view.getI32(dr + L.dOffExpectCount.toLong())
                for (k in 0 until xc) enqueue(view.getI32(declEdgesElem0 + (xs + k).toLong() * 4L))
            }
            val ovs = view.getI32(ar + L.aOffOverridersStart.toLong())
            val ovc = view.getI32(ar + L.aOffOverridersCount.toLong())
            for (k in 0 until ovc) {
                val childDi = view.getI32(overridersDeclIdxElem0 + (ovs + k).toLong() * 4L)
                enqueue(view.getI32(declRow(childDi) + L.dOffAddrId.toLong()))
            }
            val acs = view.getI32(ar + L.aOffActualsStart.toLong())
            val acc = view.getI32(ar + L.aOffActualsCount.toLong())
            for (k in 0 until acc) {
                val childDi = view.getI32(actualsDeclIdxElem0 + (acs + k).toLong() * 4L)
                enqueue(view.getI32(declRow(childDi) + L.dOffAddrId.toLong()))
            }
        }

        for (i in 0 until visLen) {
            out.add(addrString(visited[i]))
        }
        for (i in 0 until visLen) {
            val ar = addrRow(visited[i])
            val cs = view.getI32(ar + L.aOffCtorsStart.toLong())
            val cc = view.getI32(ar + L.aOffCtorsCount.toLong())
            for (k in 0 until cc) {
                out.add(addrString(view.getI32(ctorAddrIdxElem0 + (cs + k).toLong() * 4L)))
            }
        }
        return out
    }

    /** Pure integer `addrId` BFS over `within` + `children` CSR tables. */
    fun inside(address: String): List<SemanticReference> {
        val startAid = findAddrId(address)
        if (startAid < 0) return emptyList()
        val L = SemanticIndexStructLayout
        var visited = IntArray(8)
        visited[0] = startAid
        var visLen = 1
        var qHead = 0
        val out = ArrayList<SemanticReference>()
        while (qHead < visLen) {
            val aid = visited[qHead++]
            val ar = addrRow(aid)
            val ws = view.getI32(ar + L.aOffWithinStart.toLong())
            val wc = view.getI32(ar + L.aOffWithinCount.toLong())
            for (k in 0 until wc) {
                out.add(materializeRef(view.getI32(withinRefIdxElem0 + (ws + k).toLong() * 4L)))
            }
            val cs = view.getI32(ar + L.aOffChildrenStart.toLong())
            val cc = view.getI32(ar + L.aOffChildrenCount.toLong())
            for (k in 0 until cc) {
                val childDi = view.getI32(childrenDeclIdxElem0 + (cs + k).toLong() * 4L)
                val childAid = view.getI32(declRow(childDi) + L.dOffAddrId.toLong())
                var seen = false
                for (j in 0 until visLen) if (visited[j] == childAid) { seen = true; break }
                if (!seen) {
                    if (visLen == visited.size) visited = visited.copyOf(visLen * 2)
                    visited[visLen++] = childAid
                }
            }
        }
        return out
    }

    fun provided(path: String): Map<String, Map<String, String>>? {
        val fid = findFileId(path)
        if (fid < 0) return null
        val L = SemanticIndexStructLayout
        val fr = fileRow(fid)
        val rs = view.getI32(fr + L.fOffRefStart.toLong())
        val rc = view.getI32(fr + L.fOffRefCount.toLong())
        val found = LinkedHashMap<String, LinkedHashMap<String, String>>()
        for (i in 0 until rc) {
            val rr = refRow(rs + i)
            val ts = view.getI32(rr + L.rOffTargetStart.toLong())
            val tc = view.getI32(rr + L.rOffTargetCount.toLong())
            for (k in 0 until tc) {
                val targetAid = view.getI32(refTargetsElem0 + (ts + k).toLong() * 4L)
                var declDi = view.getI32(addrRow(targetAid) + L.aOffDeclIdx.toLong())
                if (declDi < 0) {
                    val addr = addrString(targetAid)
                    val beforeAt = addr.substringBefore('@')
                    if ("#<init>(" in beforeAt) {
                        val ownerAid = findAddrId(beforeAt.substringBefore("#<init>(") + "@" + addr.substringAfter('@'))
                        if (ownerAid >= 0) declDi = view.getI32(addrRow(ownerAid) + L.aOffDeclIdx.toLong())
                    }
                }
                if (declDi < 0) continue
                val dr = declRow(declDi)
                val declFid = view.getI32(dr + L.dOffFileId.toLong())
                if (declFid == fid) continue
                val parentAid = view.getI32(dr + L.dOffParentAddrId.toLong())
                val name = if (parentAid < 0) view.readStr16(dr + L.dOffName.toLong()) else qualifiedByDeclIdx(declDi)
                val kind = readInternedKind(dr + L.dOffKind.toLong())
                found.getOrPut(cachedPath(declFid)) { LinkedHashMap() }.putIfAbsent(name, kind)
            }
        }
        return found
    }

    fun qualified(address: String): String {
        val aid = findAddrId(address)
        if (aid >= 0) {
            val di = view.getI32(addrRow(aid) + SemanticIndexStructLayout.aOffDeclIdx.toLong())
            if (di >= 0) return qualifiedByDeclIdx(di)
        }
        if (address.startsWith("ts:")) return address.substringAfterLast("`/").replace("()", "").replace('#', '.').replace("..", ".").trim('.')
        val id = address.removePrefix("kotlin:").substringBefore('@')
        return id.substringAfterLast('/').replace("#<init>", "").replace('#', '.').substringBefore('[').substringBefore('(').trim('.')
    }

    private fun qualifiedByDeclIdx(startDi: Int): String {
        val L = SemanticIndexStructLayout
        var parts = arrayOfNulls<String>(4)
        var len = 0
        var di = startDi
        var guard = 0
        while (di >= 0 && guard < 64) {
            val dr = declRow(di)
            if (len == parts.size) parts = parts.copyOf(len * 2)
            parts[len++] = view.readStr16(dr + L.dOffName.toLong())
            val parentAid = view.getI32(dr + L.dOffParentAddrId.toLong())
            di = if (parentAid < 0) -1 else view.getI32(addrRow(parentAid) + L.aOffDeclIdx.toLong())
            guard++
        }
        if (len == 1) return parts[0]!!
        val sb = StringBuilder(len * 16)
        for (i in len - 1 downTo 0) {
            if (i != len - 1) sb.append('.')
            sb.append(parts[i])
        }
        return sb.toString()
    }

    // ---- Lazy zero-heap Map views replacing all 12 HashMaps on SemanticIndex ----

    val filesMap: Map<String, SemanticFile> = object : AbstractMap<String, SemanticFile>() {
        override val size: Int get() = fileCount
        override fun containsKey(key: String): Boolean = findFileId(key) >= 0
        override fun get(key: String): SemanticFile? = findFileId(key).let { if (it < 0) null else materializeFile(it) }
        override val entries: MutableSet<MutableMap.MutableEntry<String, SemanticFile>> = object : AbstractSet<MutableMap.MutableEntry<String, SemanticFile>>() {
            override val size: Int get() = fileCount
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, SemanticFile>> = object : MutableIterator<MutableMap.MutableEntry<String, SemanticFile>> {
                private var i = 0
                override fun hasNext(): Boolean = i < fileCount
                override fun next(): MutableMap.MutableEntry<String, SemanticFile> {
                    val fid = i++
                    return SimpleImmutableEntry(cachedPath(fid), materializeFile(fid))
                }
                override fun remove() = throw UnsupportedOperationException()
            }
        }
    }

    val declarationsMap: Map<String, SemanticDeclaration> = object : AbstractMap<String, SemanticDeclaration>() {
        override val size: Int get() = declMapSize
        override fun containsKey(key: String): Boolean {
            val aid = findAddrId(key)
            return aid >= 0 && view.getI32(addrRow(aid) + SemanticIndexStructLayout.aOffDeclIdx.toLong()) >= 0
        }
        override fun get(key: String): SemanticDeclaration? {
            val aid = findAddrId(key)
            if (aid < 0) return null
            val di = view.getI32(addrRow(aid) + SemanticIndexStructLayout.aOffDeclIdx.toLong())
            return if (di < 0) null else materializeDecl(di)
        }
        override val entries: MutableSet<MutableMap.MutableEntry<String, SemanticDeclaration>> = object : AbstractSet<MutableMap.MutableEntry<String, SemanticDeclaration>>() {
            override val size: Int get() = declMapSize
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, SemanticDeclaration>> = object : MutableIterator<MutableMap.MutableEntry<String, SemanticDeclaration>> {
                private var aid = advance(0)
                private fun advance(from: Int): Int {
                    var cur = from
                    while (cur < addrCount && view.getI32(addrRow(cur) + SemanticIndexStructLayout.aOffDeclIdx.toLong()) < 0) cur++
                    return cur
                }
                override fun hasNext(): Boolean = aid < addrCount
                override fun next(): MutableMap.MutableEntry<String, SemanticDeclaration> {
                    val cur = aid
                    aid = advance(cur + 1)
                    val di = view.getI32(addrRow(cur) + SemanticIndexStructLayout.aOffDeclIdx.toLong())
                    return SimpleImmutableEntry(addrString(cur), materializeDecl(di))
                }
                override fun remove() = throw UnsupportedOperationException()
            }
        }
    }

    val usesMap: Map<String, List<SemanticReference>> = refCsrMap(
        keyCount = usesKeyCount,
        startOff = SemanticIndexStructLayout.aOffUsesStart.toLong(),
        countOff = SemanticIndexStructLayout.aOffUsesCount.toLong(),
        elem0 = usesRefIdxElem0,
    )

    val withinMap: Map<String, List<SemanticReference>> = refCsrMap(
        keyCount = withinKeyCount,
        startOff = SemanticIndexStructLayout.aOffWithinStart.toLong(),
        countOff = SemanticIndexStructLayout.aOffWithinCount.toLong(),
        elem0 = withinRefIdxElem0,
    )

    val subtypesMap: Map<String, List<SemanticDeclaration>> = declCsrMap(
        keyCount = subtypesKeyCount,
        startOff = SemanticIndexStructLayout.aOffSubtypesStart.toLong(),
        countOff = SemanticIndexStructLayout.aOffSubtypesCount.toLong(),
        elem0 = subtypesDeclIdxElem0,
    )

    val overridersMap: Map<String, List<SemanticDeclaration>> = declCsrMap(
        keyCount = overridersKeyCount,
        startOff = SemanticIndexStructLayout.aOffOverridersStart.toLong(),
        countOff = SemanticIndexStructLayout.aOffOverridersCount.toLong(),
        elem0 = overridersDeclIdxElem0,
    )

    val actualsMap: Map<String, List<SemanticDeclaration>> = declCsrMap(
        keyCount = actualsKeyCount,
        startOff = SemanticIndexStructLayout.aOffActualsStart.toLong(),
        countOff = SemanticIndexStructLayout.aOffActualsCount.toLong(),
        elem0 = actualsDeclIdxElem0,
    )

    val typedMap: Map<String, List<SemanticDeclaration>> = declCsrMap(
        keyCount = typedKeyCount,
        startOff = SemanticIndexStructLayout.aOffTypedStart.toLong(),
        countOff = SemanticIndexStructLayout.aOffTypedCount.toLong(),
        elem0 = typedDeclIdxElem0,
    )

    private fun refCsrMap(keyCount: Int, startOff: Long, countOff: Long, elem0: Long): Map<String, List<SemanticReference>> =
        object : AbstractMap<String, List<SemanticReference>>() {
            override val size: Int get() = keyCount
            override fun containsKey(key: String): Boolean {
                val aid = findAddrId(key)
                return aid >= 0 && view.getI32(addrRow(aid) + countOff) > 0
            }
            override fun get(key: String): List<SemanticReference>? {
                val aid = findAddrId(key)
                if (aid < 0) return null
                val r = addrRow(aid)
                val c = view.getI32(r + countOff)
                if (c == 0) return null
                return materializeRefList(elem0, view.getI32(r + startOff), c)
            }
            override val entries: MutableSet<MutableMap.MutableEntry<String, List<SemanticReference>>> =
                object : AbstractSet<MutableMap.MutableEntry<String, List<SemanticReference>>>() {
                    override val size: Int get() = keyCount
                    override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, List<SemanticReference>>> =
                        object : MutableIterator<MutableMap.MutableEntry<String, List<SemanticReference>>> {
                            private var aid = advance(0)
                            private fun advance(from: Int): Int {
                                var cur = from
                                while (cur < addrCount && view.getI32(addrRow(cur) + countOff) == 0) cur++
                                return cur
                            }
                            override fun hasNext(): Boolean = aid < addrCount
                            override fun next(): MutableMap.MutableEntry<String, List<SemanticReference>> {
                                val cur = aid
                                aid = advance(cur + 1)
                                val r = addrRow(cur)
                                return SimpleImmutableEntry(
                                    addrString(cur),
                                    materializeRefList(elem0, view.getI32(r + startOff), view.getI32(r + countOff)),
                                )
                            }
                            override fun remove() = throw UnsupportedOperationException()
                        }
                }
        }

    private fun declCsrMap(keyCount: Int, startOff: Long, countOff: Long, elem0: Long): Map<String, List<SemanticDeclaration>> =
        object : AbstractMap<String, List<SemanticDeclaration>>() {
            override val size: Int get() = keyCount
            override fun containsKey(key: String): Boolean {
                val aid = findAddrId(key)
                return aid >= 0 && view.getI32(addrRow(aid) + countOff) > 0
            }
            override fun get(key: String): List<SemanticDeclaration>? {
                val aid = findAddrId(key)
                if (aid < 0) return null
                val r = addrRow(aid)
                val c = view.getI32(r + countOff)
                if (c == 0) return null
                return materializeDeclList(elem0, view.getI32(r + startOff), c)
            }
            override val entries: MutableSet<MutableMap.MutableEntry<String, List<SemanticDeclaration>>> =
                object : AbstractSet<MutableMap.MutableEntry<String, List<SemanticDeclaration>>>() {
                    override val size: Int get() = keyCount
                    override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, List<SemanticDeclaration>>> =
                        object : MutableIterator<MutableMap.MutableEntry<String, List<SemanticDeclaration>>> {
                            private var aid = advance(0)
                            private fun advance(from: Int): Int {
                                var cur = from
                                while (cur < addrCount && view.getI32(addrRow(cur) + countOff) == 0) cur++
                                return cur
                            }
                            override fun hasNext(): Boolean = aid < addrCount
                            override fun next(): MutableMap.MutableEntry<String, List<SemanticDeclaration>> {
                                val cur = aid
                                aid = advance(cur + 1)
                                val r = addrRow(cur)
                                return SimpleImmutableEntry(
                                    addrString(cur),
                                    materializeDeclList(elem0, view.getI32(r + startOff), view.getI32(r + countOff)),
                                )
                            }
                            override fun remove() = throw UnsupportedOperationException()
                        }
                }
        }
}

// =================================================================================================
// 3. Zero-JSON RKFACT01 binary batch codec (shared with kotlin-analysis Main.kt & scip-index.mjs)
// =================================================================================================

data class BinaryFactFile(
    val path: String,
    val module: String,
    val digest: String?,
    val declarations: List<FactDeclaration>,
    val references: List<FactReference>,
)

data class DecodedFactsBatch(
    val addresses: List<String>,
    val files: List<BinaryFactFile>,
    val compilers: List<String>,
    val skipped: List<String>,
    val error: String?,
    val warm: Boolean,
    val millis: Long,
) {
    fun toFactsReply(): FactsReply = FactsReply(
        addresses = addresses,
        files = files.map { FactFile(it.path, it.module, it.declarations, it.references, it.digest) },
        skipped = skipped,
        error = error,
    )
}

object SemanticFactsBinaryBatch {
    private val MAGIC = "RKFACT01".toByteArray(Charsets.US_ASCII)
    private const val VERSION = 1
    private const val HEADER_BYTES = 64
    private const val FLAG_WARM = 1
    private const val FLAG_DIGEST = 2
    private const val DECL_FLAG_HIDDEN = 1

    // RKFACT01 is the compiler batch transport. It has its own envelope and is never a Struct fallback.
    @Suppress("UNUSED_PARAMETER")
    fun decode(bytes: ByteArray, verifyDigest: Boolean = true): DecodedFactsBatch? {
        if (bytes.size.toLong() !in HEADER_BYTES.toLong()..RsLimits().maxBytes) return null
        return decodeOwned(bytes.copyOf())
    }

    private fun decodeOwned(bytes: ByteArray): DecodedFactsBatch? {
        for (i in 0 until 8) if (bytes[i] != MAGIC[i]) return null
        val version = getI32LE(bytes, 8)
        if (version != VERSION) return null
        val flags = getI32LE(bytes, 12)
        if (flags != FLAG_DIGEST && flags != (FLAG_WARM or FLAG_DIGEST)) return null
        run {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update(bytes, 0, 48)
            md.update(ByteArray(16))
            if (bytes.size > HEADER_BYTES) md.update(bytes, HEADER_BYTES, bytes.size - HEADER_BYTES)
            val computed = md.digest()
            for (i in 0 until 16) {
                if (bytes[48 + i] != computed[i]) return null
            }
        }
        val millis = getI64LE(bytes, 16)
        val errorStrIdx = getI32LE(bytes, 24)
        val addrCount = getI32LE(bytes, 28)
        val stringCount = getI32LE(bytes, 32)
        val fileCount = getI32LE(bytes, 36)
        val compilerCount = getI32LE(bytes, 40)
        val skippedCount = getI32LE(bytes, 44)
        if (addrCount < 0 || stringCount < addrCount || fileCount < 0 || compilerCount < 0 || skippedCount < 0) return null

        val minimum = 2L * stringCount + 20L * fileCount + 4L * (compilerCount.toLong() + skippedCount)
        if (minimum > bytes.size - HEADER_BYTES || errorStrIdx < -1) return null
        var pos = HEADER_BYTES
        fun readU16(): Int {
            if (pos + 2 > bytes.size) error("RKFACT01 truncated u16")
            val v = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2
            return v
        }
        fun readI32(): Int {
            if (pos + 4 > bytes.size) error("RKFACT01 truncated i32")
            val v = getI32LE(bytes, pos)
            pos += 4
            return v
        }
        fun readIntList(count: Int): List<Int> {
            require(count in 0..(bytes.size - pos) / 4)
            return List(count) { readI32().also { require(it in 0 until addrCount) } }
        }

        return runCatching {
            val strings = Array(stringCount) {
                var len = readU16()
                if (len == 0xFFFF) len = readI32()
                if (len !in 0..bytes.size - pos) error("RKFACT01 invalid string len=$len")
                val s = bytes.decodeToString(pos, pos + len, throwOnInvalidSequence = true)
                pos += len
                s
            }
            val addresses = ArrayList<String>(addrCount).apply {
                for (i in 0 until addrCount) add(strings[i])
            }
            val compilers = ArrayList<String>(compilerCount).apply {
                for (i in 0 until compilerCount) add(strings[readI32()])
            }
            val skipped = ArrayList<String>(skippedCount).apply {
                for (i in 0 until skippedCount) add(strings[readI32()])
            }
            val files = ArrayList<BinaryFactFile>(fileCount)
            for (fi in 0 until fileCount) {
                val path = strings[readI32()]
                val module = strings[readI32()]
                val digestIdx = readI32()
                val digest = if (digestIdx < 0) null else strings[digestIdx]
                val declCount = readI32()
                val refCount = readI32()
                require(declCount >= 0 && refCount >= 0 && 52L * declCount + 20L * refCount <= bytes.size - pos)
                require(digestIdx >= -1)
                val decls = ArrayList<FactDeclaration>(declCount)
                for (di in 0 until declCount) {
                    val addr = readI32().also { require(it in 0 until addrCount) }
                    val kind = strings[readI32()]
                    val name = strings[readI32()]
                    val line = readI32()
                    val col = readI32()
                    val end = readI32()
                    val parent = readI32().also { require(it in -1 until addrCount) }.takeIf { it >= 0 }
                    val typeIdx = readI32()
                    val type = if (typeIdx < 0) null else strings[typeIdx]
                    val typeAddr = readI32().also { require(it in -1 until addrCount) }.takeIf { it >= 0 }
                    val dFlags = readI32()
                    val supers = readIntList(readI32())
                    val overs = readIntList(readI32())
                    val expects = readIntList(readI32())
                    decls.add(
                        FactDeclaration(
                            address = addr,
                            kind = kind,
                            name = name,
                            line = line,
                            column = col,
                            end = end,
                            parent = parent,
                            type = type,
                            typeAddress = typeAddr,
                            supertypes = supers,
                            overrides = overs,
                            expects = expects,
                            hidden = (dFlags and DECL_FLAG_HIDDEN) != 0,
                        ),
                    )
                }
                val refs = ArrayList<FactReference>(refCount)
                for (ri in 0 until refCount) {
                    val line = readI32()
                    val col = readI32()
                    val parent = readI32().also { require(it in -1 until addrCount) }.takeIf { it >= 0 }
                    val rFlags = readI32()
                    val targets = readIntList(readI32())
                    refs.add(FactReference(line, col, targets, parent, rFlags))
                }
                files.add(BinaryFactFile(path, module, digest, decls, refs))
            }
            require(pos == bytes.size)
            val error = if (errorStrIdx < 0) null else strings[errorStrIdx]
            DecodedFactsBatch(
                addresses = addresses,
                files = files,
                compilers = compilers,
                skipped = skipped,
                error = error,
                warm = (flags and FLAG_WARM) != 0,
                millis = millis,
            )
        }.getOrNull()
    }

    fun encode(
        addresses: List<String>,
        files: List<BinaryFactFile>,
        compilers: List<String> = emptyList(),
        skipped: List<String> = emptyList(),
        error: String? = null,
        warm: Boolean = false,
        millis: Long = 0L,
    ): ByteArray {
        val strings = ArrayList<String>(addresses.size + 64)
        strings.addAll(addresses)
        val extra = LinkedHashMap<String, Int>()
        fun intern(s: String): Int = extra.getOrPut(s) {
            val idx = strings.size
            strings.add(s)
            idx
        }
        val errIdx = error?.let(::intern) ?: -1
        val compilerIdxs = compilers.map(::intern)
        val skippedIdxs = skipped.map(::intern)

        val body = java.io.ByteArrayOutputStream(maxOf(256, files.size * 512))
        fun putI32(out: java.io.ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun putI64(out: java.io.ByteArrayOutputStream, v: Long) {
            putI32(out, v.toInt())
            putI32(out, (v ushr 32).toInt())
        }
        fun putU16(out: java.io.ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }

        for (c in compilerIdxs) putI32(body, c)
        for (sk in skippedIdxs) putI32(body, sk)
        for (f in files) {
            putI32(body, intern(f.path))
            putI32(body, intern(f.module))
            putI32(body, f.digest?.let(::intern) ?: -1)
            putI32(body, f.declarations.size)
            putI32(body, f.references.size)
            for (d in f.declarations) {
                putI32(body, d.address)
                putI32(body, intern(d.kind))
                putI32(body, intern(d.name))
                putI32(body, d.line)
                putI32(body, d.column)
                putI32(body, d.end)
                putI32(body, d.parent ?: -1)
                putI32(body, d.type?.let(::intern) ?: -1)
                putI32(body, d.typeAddress ?: -1)
                putI32(body, if (d.hidden) DECL_FLAG_HIDDEN else 0)
                putI32(body, d.supertypes.size); for (s in d.supertypes) putI32(body, s)
                putI32(body, d.overrides.size); for (o in d.overrides) putI32(body, o)
                putI32(body, d.expects.size); for (x in d.expects) putI32(body, x)
            }
            for (r in f.references) {
                putI32(body, r.line)
                putI32(body, r.column)
                putI32(body, r.parent ?: -1)
                putI32(body, r.flags)
                putI32(body, r.targets.size); for (t in r.targets) putI32(body, t)
            }
        }

        val out = java.io.ByteArrayOutputStream(HEADER_BYTES + strings.size * 24 + body.size())
        out.write(MAGIC)
        putI32(out, VERSION)
        putI32(out, (if (warm) FLAG_WARM else 0) or FLAG_DIGEST)
        putI64(out, millis)
        putI32(out, errIdx)
        putI32(out, addresses.size)
        putI32(out, strings.size)
        putI32(out, files.size)
        putI32(out, compilerIdxs.size)
        putI32(out, skippedIdxs.size)
        out.write(ByteArray(16))
        for (s in strings) {
            val utf8 = s.toByteArray(Charsets.UTF_8)
            if (utf8.size < 0xFFFF) {
                putU16(out, utf8.size)
            } else {
                putU16(out, 0xFFFF)
                putI32(out, utf8.size)
            }
            out.write(utf8)
        }
        body.writeTo(out)
        val bytes = out.toByteArray()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        System.arraycopy(digest, 0, bytes, 48, 16)
        return bytes
    }

    private fun getI32LE(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or
            ((src[off + 1].toInt() and 0xFF) shl 8) or
            ((src[off + 2].toInt() and 0xFF) shl 16) or
            ((src[off + 3].toInt() and 0xFF) shl 24)

    private fun getI64LE(src: ByteArray, off: Int): Long =
        (getI32LE(src, off).toLong() and 0xFFFFFFFFL) or
            ((getI32LE(src, off + 4).toLong() and 0xFFFFFFFFL) shl 32)
}
