package dev.shibasis.reaktor.surface.prototype

/**
 * Compact little-endian binary wire codec for [BlueprintDocument], [BlueprintEvent],
 * and [LiveLiteralEntry] batches over `reaktor-rffi` / `reaktor-devtools` / Hermes `ArrayBuffer`s.
 */
object PrototypeWireCodec {
    private const val MAGIC: Int = 0x314F5250 // "PRO1" LE
    private const val KIND_BLUEPRINT: Int = 1
    private const val KIND_EVENT: Int = 2
    private const val KIND_LITERALS: Int = 3
    private const val KIND_TOKENS: Int = 4
    private const val MAX_DEPTH: Int = 32
    private const val MAX_NODES: Int = 512

    fun encodeBlueprint(document: BlueprintDocument): ByteArray {
        val out = ByteSink()
        out.put32(MAGIC)
        out.put32(KIND_BLUEPRINT)
        out.putString(document.id)
        out.put64(document.revision)
        out.putStringMap(document.tokens)
        encodeNode(out, document.root, depth = 0)
        return out.toByteArray()
    }

    fun decodeBlueprint(bytes: ByteArray): BlueprintDocument {
        val reader = ByteReader(bytes)
        requireHeader(reader, KIND_BLUEPRINT)
        val id = reader.readString()
        val revision = reader.read64()
        val tokens = reader.readStringMap()
        val budget = intArrayOf(MAX_NODES)
        val root = decodeNode(reader, depth = 0, budget = budget)
        reader.requireEnd()
        return BlueprintDocument(id, revision, root, tokens)
    }

    fun encodeEvent(event: BlueprintEvent): ByteArray {
        val out = ByteSink()
        out.put32(MAGIC)
        out.put32(KIND_EVENT)
        out.putString(event.nodeId)
        out.putString(event.action)
        out.putString(event.value)
        return out.toByteArray()
    }

    fun decodeEvent(bytes: ByteArray): BlueprintEvent {
        val reader = ByteReader(bytes)
        requireHeader(reader, KIND_EVENT)
        val event = BlueprintEvent(reader.readString(), reader.readString(), reader.readString())
        reader.requireEnd()
        return event
    }

    fun encodeLiterals(entries: List<LiveLiteralEntry>): ByteArray {
        val out = ByteSink()
        out.put32(MAGIC)
        out.put32(KIND_LITERALS)
        out.put32(entries.size)
        for (entry in entries) {
            out.putString(entry.key)
            out.put32(entry.kind.ordinal)
            out.putString(entry.value)
        }
        return out.toByteArray()
    }

    fun decodeLiterals(bytes: ByteArray): List<LiveLiteralEntry> {
        val reader = ByteReader(bytes)
        requireHeader(reader, KIND_LITERALS)
        val count = reader.readCount(MAX_NODES)
        val entries = List(count) {
            val key = reader.readString()
            val ordinal = reader.read32()
            val kind = LiteralKind.entries.getOrNull(ordinal) ?: error("Unknown literal kind ordinal: $ordinal")
            LiveLiteralEntry(key, kind, reader.readString())
        }
        reader.requireEnd()
        return entries
    }

    fun encodeTokenPatch(patch: TokenPatch): ByteArray {
        val out = ByteSink()
        out.put32(MAGIC)
        out.put32(KIND_TOKENS)
        out.putString(patch.themeId)
        out.put64(patch.revision)
        out.putStringMap(patch.tokens)
        return out.toByteArray()
    }

    fun decodeTokenPatch(bytes: ByteArray): TokenPatch {
        val reader = ByteReader(bytes)
        requireHeader(reader, KIND_TOKENS)
        val themeId = reader.readString()
        val revision = reader.read64()
        val tokens = reader.readStringMap()
        reader.requireEnd()
        return TokenPatch(themeId, revision, tokens)
    }

    private fun requireHeader(reader: ByteReader, expectedKind: Int) {
        val magic = reader.read32()
        require(magic == MAGIC) { "Invalid prototype frame magic: $magic" }
        val kind = reader.read32()
        require(kind == expectedKind) { "Expected prototype frame kind $expectedKind, got $kind" }
    }

    private fun encodeNode(out: ByteSink, node: BlueprintNode, depth: Int) {
        require(depth <= MAX_DEPTH) { "Blueprint depth exceeds $MAX_DEPTH" }
        out.putString(node.id)
        out.putString(node.kind)
        out.putStringMap(node.fields)
        out.put32(node.style.paddingDp)
        out.put32(node.style.spacingDp)
        val flags = (if (node.style.fillWidth) 1 else 0) or (if (node.style.fillHeight) 2 else 0)
        out.put32(flags)
        out.putString(node.action.orEmpty())
        out.put32(node.children.size)
        for (child in node.children) {
            encodeNode(out, child, depth + 1)
        }
    }

    private fun decodeNode(reader: ByteReader, depth: Int, budget: IntArray): BlueprintNode {
        require(depth <= MAX_DEPTH) { "Blueprint depth exceeds $MAX_DEPTH" }
        require(--budget[0] >= 0) { "Blueprint node count exceeds $MAX_NODES" }
        val id = reader.readString()
        val kind = reader.readString()
        val fields = reader.readStringMap()
        val paddingDp = reader.read32()
        val spacingDp = reader.read32()
        val flags = reader.read32()
        val action = reader.readString().ifEmpty { null }
        val childCount = reader.readCount(MAX_NODES)
        val children = List(childCount) { decodeNode(reader, depth + 1, budget) }
        val style = BlueprintStyle(
            paddingDp = paddingDp,
            spacingDp = spacingDp,
            fillWidth = (flags and 1) != 0,
            fillHeight = (flags and 2) != 0,
        )
        return BlueprintNode(id, kind, fields, style, action, children)
    }

    private class ByteSink(initialCapacity: Int = 256) {
        private var buffer = ByteArray(initialCapacity)
        private var pos = 0

        fun put32(value: Int) {
            ensure(4)
            buffer[pos] = value.toByte()
            buffer[pos + 1] = (value ushr 8).toByte()
            buffer[pos + 2] = (value ushr 16).toByte()
            buffer[pos + 3] = (value ushr 24).toByte()
            pos += 4
        }

        fun put64(value: Long) {
            put32(value.toInt())
            put32((value ushr 32).toInt())
        }

        fun putString(value: String) {
            val encoded = value.encodeToByteArray()
            put32(encoded.size)
            ensure(encoded.size)
            encoded.copyInto(buffer, pos)
            pos += encoded.size
        }

        fun putStringMap(map: Map<String, String>) {
            put32(map.size)
            for ((k, v) in map) {
                putString(k)
                putString(v)
            }
        }

        fun toByteArray(): ByteArray = buffer.copyOf(pos)

        private fun ensure(needed: Int) {
            if (pos + needed <= buffer.size) return
            var next = buffer.size.coerceAtLeast(64)
            while (next < pos + needed) next *= 2
            buffer = buffer.copyOf(next)
        }
    }

    private class ByteReader(private val bytes: ByteArray) {
        private var pos = 0

        fun read32(): Int {
            require(pos + 4 <= bytes.size) { "Unexpected EOF reading i32" }
            val value = (bytes[pos].toInt() and 0xFF) or
                ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return value
        }

        fun read64(): Long {
            val lo = read32().toLong() and 0xFFFF_FFFFL
            val hi = read32().toLong() and 0xFFFF_FFFFL
            return lo or (hi shl 32)
        }

        fun readCount(max: Int): Int {
            val count = read32()
            require(count in 0..max) { "Count $count outside 0..$max" }
            return count
        }

        fun readString(): String {
            val length = readCount(bytes.size - pos)
            val value = bytes.decodeToString(pos, pos + length)
            pos += length
            return value
        }

        fun readStringMap(): Map<String, String> {
            val count = readCount(MAX_NODES)
            val result = LinkedHashMap<String, String>(count)
            repeat(count) { result[readString()] = readString() }
            return result
        }

        fun requireEnd() {
            require(pos == bytes.size) { "Trailing ${bytes.size - pos} bytes in prototype frame" }
        }
    }
}
