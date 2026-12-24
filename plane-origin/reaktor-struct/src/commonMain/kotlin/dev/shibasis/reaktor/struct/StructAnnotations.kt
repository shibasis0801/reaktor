package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.dynamic.BlockDocument
import dev.shibasis.reaktor.struct.dynamic.StructBuilder
import dev.shibasis.reaktor.struct.dynamic.StructValue
import dev.shibasis.reaktor.struct.evolution.SchemaBinder
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import dev.shibasis.reaktor.struct.wire.DigestCheck

/**
 * Unified typed + schema-less Rev 4 binary struct interface and entry point.
 *
 * - **Typed:** Any `data class` implementing [Struct] (plus its transitive field closure) is compiled
 *   into a zero-copy Rev 4 layout and [StructCodec] by `reaktor-compiler-plugin` — no annotations
 *   or KSP boilerplate required. Immutable `data class`es also synthesize `@JvmRecord` on JVM, and
 *   automatically support polymorphic [structBytes], [get], [has], and [toJson].
 * - **Schema-less:** [Struct.open] and [Struct.build] read and build arbitrary Rev 4 blocks directly
 *   as [Struct] without compiled data classes, with O(log F) binary-search field lookup.
 */
interface Struct {
    /** Returns the verified Rev 4 `RKSTRUCT` wire bytes for this struct. */
    fun structBytes(): ByteArray =
        error("Struct.structBytes() requires reaktor-compiler-plugin or an opened/built Struct.")

    /** Zero-copy schema-less root handle into this struct's Rev 4 block. */
    fun structRoot(): StructValue = BlockDocument.openOwned(structBytes(), verify = false).structRoot()

    /** Verified embedded Rev 4 shape definitions for this struct. */
    fun structShapes(): List<ShapeDef> = BlockDocument.openOwned(structBytes(), verify = false).structShapes()

    /** 128-bit canonical content digest hex string. */
    fun structDigestHex(): String = BlockDocument.openOwned(structBytes(), verify = false).structDigestHex()

    /** O(log F) schema-less field lookup by name. */
    operator fun get(fieldName: String): StructValue = structRoot()[fieldName]

    /** O(1) schema-less array element lookup by index. */
    operator fun get(index: Int): StructValue = structRoot()[index]

    /** Returns true if field [fieldName] exists and is present. */
    fun has(fieldName: String): Boolean = structRoot().has(fieldName)

    /** Lossless self-describing JSON rendering directly from the Rev 4 layout. */
    fun toJson(pretty: Boolean = false): String = structRoot().toJson(pretty)

    companion object {
        @Suppress("UNUSED_PARAMETER")
        fun <T : Struct> codec(): StructCodec<T> =
            error(
                "Struct.codec<T>() was not lowered by reaktor-compiler-plugin. " +
                    "Ensure compilerPlugins(Reaktor.CompilerPlugin) is enabled.",
            )

        fun <T : Struct> encode(value: T): ByteArray = value.structBytes()

        @Suppress("UNUSED_PARAMETER")
        fun <T : Struct> decode(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): T =
            error("Struct.decode<T>(bytes) was not lowered by reaktor-compiler-plugin.")

        @Suppress("UNUSED_PARAMETER")
        fun <T : Struct> decode(struct: Struct): T =
            error("Struct.decode<T>(struct) was not lowered by reaktor-compiler-plugin.")

        @Suppress("UNUSED_PARAMETER")
        fun <T : Struct> encodeList(items: List<T>): ByteArray =
            error("Struct.encodeList(items) was not lowered by reaktor-compiler-plugin.")

        @Suppress("UNUSED_PARAMETER")
        fun <T : Struct> decodeList(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<T> =
            error("Struct.decodeList<T>(bytes) was not lowered by reaktor-compiler-plugin.")

        /**
         * Opens any verified Rev 4 `RKSTRUCT` block as a zero-copy schema-less [Struct].
         */
        fun open(
            bytes: ByteArray,
            offset: Int = 0,
            length: Int = bytes.size - offset,
            verify: Boolean = true,
        ): Struct = BlockDocument.open(bytes, offset, length, verify)

        /**
         * Dynamically builds a self-describing, verified Rev 4 `RKSTRUCT` block as a [Struct].
         */
        fun build(
            shapeName: String = "Struct",
            features: Int = StructSpec.FEAT_CANONICAL_DIGEST,
            configure: StructBuilder.() -> Unit,
        ): Struct = BlockDocument.build(shapeName, features, configure)
    }
}

/**
 * Marker sub-interface of [Struct] enabling the Rev 4 string intern pool (`FEAT_STRING_INTERN_POOL`)
 * for deduplicating repeated strings (> 12 UTF-8 bytes) within a single encoded block.
 */
interface InternedStruct : Struct

/**
 * Marker sub-interface of [Struct] requesting tiled 64-row columnar layout (`FEAT_TILED_64`).
 */
interface TiledStruct : Struct

/**
 * Compiled zero-copy binary codec for a [Struct] type (and its transitive closure).
 *
 * Synthesized directly in K2 IR by `reaktor-compiler-plugin`; zero runtime reflection.
 */
interface StructCodec<T> {
    val schema: ShapeDef
    val fingerprint: Long
    val features: Int get() = StructSpec.FEAT_CANONICAL_DIGEST

    fun registerShapes(builder: BlockBuilder): Int
    fun writeRow(builder: BlockBuilder, rowOff: Int, value: T)
    fun readRow(image: ByteArray, rowOff: Int, shapes: List<ShapeDef>): T

    fun encode(value: T): ByteArray {
        val b = BlockBuilder(features, 256 + schema.rowSize)
        val sid = registerShapes(b)
        if ((schema.flags and StructSpec.SFLAG_UNION) != 0) {
            writeRow(b, StructSpec.HDR_OFF_ROOT_ANY + 8, value)
            val tag = LittleEndianOps.getI32(b.rawBuffer, StructSpec.HDR_OFF_ROOT_ANY + 8)
            val rowRef = LittleEndianOps.getI32(b.rawBuffer, StructSpec.HDR_OFF_ROOT_ANY + 12)
            b.setRootUnion(sid, tag, rowRef)
        } else {
            val rowOff = b.allocHeap(schema.rowSize, schema.alignment)
            b.setRootRef(sid, rowOff ushr 3)
            writeRow(b, rowOff, value)
        }
        return b.finish()
    }

    fun encodeInto(value: T, dst: ByteArray, offset: Int): Int {
        val bytes = encode(value)
        bytes.copyInto(dst, offset)
        return bytes.size
    }

    fun decode(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): T {
        requireSliceBounds(bytes.size, offset, length)
        val img = bytes.copyOfRange(offset, offset + length)
        val (shapes, err) = BlockVerifier.verifyShapes(
            img, RsLimits(), DigestCheck.IF_PRESENT, requireExactLength = true, verifyFingerprints = true,
        )
        require(err.ok) {
            "reaktor-struct verification failed for '${schema.name}': " +
                "${err.code} at byte ${err.byteOffset} (${err.message})"
        }
        val rootKind = SlotKind.fromCode(img[StructSpec.HDR_OFF_ROOT_ANY].toInt() and 0xFF)
        val rootSid = LittleEndianOps.getU16(img, StructSpec.HDR_OFF_ROOT_ANY + 2)
        require(rootSid in 1..shapes.size) { "Invalid root shape id $rootSid for '${schema.name}'" }
        checkGeneratedRoot(shapes, rootSid)
        if ((schema.flags and StructSpec.SFLAG_UNION) != 0) {
            require(rootKind == SlotKind.UNION) { "Expected UNION root for '${schema.name}', got $rootKind" }
            require((shapes[rootSid - 1].flags and StructSpec.SFLAG_UNION) != 0) {
                "Expected union shape for '${schema.name}', got struct shape $rootSid"
            }
            return readRow(img, StructSpec.HDR_OFF_ROOT_ANY + 8, shapes)
        }
        require(rootKind == SlotKind.REF) { "Expected REF root for '${schema.name}', got $rootKind" }
        require((shapes[rootSid - 1].flags and StructSpec.SFLAG_UNION) == 0) {
            "Expected struct shape for '${schema.name}', got union shape $rootSid"
        }
        val rowOff = (LittleEndianOps.getU32(img, StructSpec.HDR_OFF_ROOT_ANY + 8) * 8L).toInt()
        return readRow(img, rowOff, shapes)
    }

    fun decode(struct: Struct): T = struct.structBytes().let { decode(it, 0, it.size) }

    fun encodeList(items: List<T>): ByteArray {
        val b = BlockBuilder(features, 256 + items.size * (schema.rowSize + 32))
        val sid = registerShapes(b)
        val isUnion = (schema.flags and StructSpec.SFLAG_UNION) != 0
        val elemSize = if (isUnion) 8 else schema.rowSize
        val elemAlign = if (isUnion) 4 else schema.alignment
        val (elem0, aref) = b.allocArray(items.size, elemSize, elemAlign, items.size)
        b.setRootArray(if (isUnion) SlotKind.UNION else SlotKind.STRUCT, sid, aref)
        for (i in items.indices) {
            writeRow(b, elem0 + i * elemSize, items[i])
        }
        return b.finish()
    }

    fun decodeList(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<T> {
        requireSliceBounds(bytes.size, offset, length)
        val img = bytes.copyOfRange(offset, offset + length)
        val (shapes, err) = BlockVerifier.verifyShapes(
            img, RsLimits(), DigestCheck.IF_PRESENT, requireExactLength = true, verifyFingerprints = true,
        )
        require(err.ok) {
            "reaktor-struct verification failed for 'List<${schema.name}>': ${err.code} at byte ${err.byteOffset}"
        }
        val rootKind = SlotKind.fromCode(img[StructSpec.HDR_OFF_ROOT_ANY].toInt() and 0xFF)
        require(rootKind == SlotKind.ARRAY) { "Expected ARRAY root for 'List<${schema.name}>', got $rootKind" }
        val elemKind = SlotKind.fromCode(img[StructSpec.HDR_OFF_ROOT_ANY + 1].toInt() and 0xFF)
        val rootSid = LittleEndianOps.getU16(img, StructSpec.HDR_OFF_ROOT_ANY + 2)
        require(rootSid in 1..shapes.size) { "Invalid root element shape id $rootSid for 'List<${schema.name}>'" }
        checkGeneratedRoot(shapes, rootSid)
        val isUnion = (schema.flags and StructSpec.SFLAG_UNION) != 0
        val targetShape = shapes[rootSid - 1]
        if (isUnion) {
            require(elemKind == SlotKind.UNION && (targetShape.flags and StructSpec.SFLAG_UNION) != 0) {
                "Expected ARRAY<UNION> root for 'List<${schema.name}>', got ARRAY<$elemKind>"
            }
        } else {
            require(
                (elemKind == SlotKind.STRUCT || elemKind == SlotKind.REF) &&
                    (targetShape.flags and StructSpec.SFLAG_UNION) == 0
            ) {
                "Expected ARRAY<STRUCT|REF> root for 'List<${schema.name}>', got ARRAY<$elemKind>"
            }
        }
        val elem0 = (LittleEndianOps.getU32(img, StructSpec.HDR_OFF_ROOT_ANY + 8) * 8L).toInt()
        val count = LittleEndianOps.getI32(img, elem0 - StructSpec.ARR_SIZE_BYTES)
        val out = ArrayList<T>(count)
        if (!isUnion && elemKind == SlotKind.REF) {
            for (i in 0 until count) {
                val rowOff = (LittleEndianOps.getU32(img, elem0 + i * 4) * 8L).toInt()
                out.add(readRow(img, rowOff, shapes))
            }
        } else {
            val stride = if (isUnion) 8 else targetShape.rowSize
            for (i in 0 until count) {
                out.add(readRow(img, elem0 + i * stride, shapes))
            }
        }
        return out
    }
}

/** Verified producer metadata must also describe a layout the generated reader understands. */
private fun StructCodec<*>.checkGeneratedRoot(producer: List<ShapeDef>, root: Int) {
    if (producer[root - 1].fingerprint == fingerprint) return
    require(this !is GeneratedStructCodec<*>) { "Incompatible fixed layout for ${schema.name}" }
    if (this is GeneratedStructCodecWithFps<*>) {
        val consumer = BlockBuilder(features = 0)
        val expected = registerShapes(consumer)
        val (_, error) = SchemaBinder.bind(producer, root, consumer.shapes, expected)
        require(error.ok) { "Incompatible ${schema.name} field ${error.fieldName}" }
    }
}

/**
 * Declares GPU buffer alignment and shader packing rules for a fixed-size, heap-reference-free
 * [Struct] so Kotlin, C++23, TypeScript, GLSL, and WGSL share identical byte offsets with zero
 * upload repacking.
 *
 * Supported [align] values: `16` (std140 vec4), `64` (cache-line / SIMD SoA), `256` (WebGPU UBO
 * `minUniformBufferOffsetAlignment`). Wire shape alignment stays bounded at Rev 4's 64-byte limit
 * while [rowSize] is padded to an exact multiple of [align].
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class GpuLayout(
    val align: Int = 16,
    val packing: GpuPacking = GpuPacking.STD140,
)

enum class GpuPacking {
    STD140,
    STD430,
    WGSL_STORAGE,
}

enum class Layout {
    ROW,
    COLUMNAR,
    TILED_64,
}

enum class Evolution {
    STRICT,
    FLEXIBLE,
}

enum class StructTarget {
    KMM,
    CPP23,
    SWIFT,
    TS,
    STATIC_HERMES,
    PYTHON,
    CSHARP,
    GLSL,
    WGSL,
}
