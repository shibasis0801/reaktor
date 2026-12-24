package dev.shibasis.reaktor.code

import kotlin.jvm.JvmInline

/**
 * Compact 64-bit symbol hash (`SHA-256(canonicalAddress)[0..8)` big-endian) for fast stacked
 * lookup tables. Callers MUST still verify exact canonical string equality on hit.
 */
@JvmInline
value class SymbolKey(val bits: Long) : Comparable<SymbolKey> {
    override fun compareTo(other: SymbolKey): Int = bits.toULong().compareTo(other.bits.toULong())

    fun toHex(): String {
        val bytes = ByteArray(8)
        for (i in 0 until 8) {
            bytes[i] = ((bits ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
        return toLowerHex(bytes)
    }

    companion object {
        fun of(canonicalAddress: String): SymbolKey {
            require(canonicalAddress.isNotBlank()) { "Canonical symbol address must be non-blank" }
            return SymbolKey(sha256Prefix64(canonicalAddress))
        }
    }
}

data class SymbolEntry(
    val key: SymbolKey,
    val symbol: String,
    val path: String,
    val span: CodeSpan,
    val roles: Int,
    val tier: EvidenceTier,
    val layerKey: String,
) {
    val isDefinition: Boolean get() = (roles and 1) != 0
}

interface SymbolLayer {
    val layerKey: String
    val tier: EvidenceTier
    val tombstonedPaths: Set<String>
    val indexedFileCount: Int

    fun lookupByKey(key: SymbolKey): List<SymbolEntry>

    fun lookupExact(symbol: String): List<SymbolEntry> =
        lookupByKey(SymbolKey.of(symbol)).filter { it.symbol == symbol }
}

class MemorySymbolLayer(
    override val layerKey: String,
    override val tier: EvidenceTier,
    entries: List<SymbolEntry>,
    override val tombstonedPaths: Set<String> = emptySet(),
    override val indexedFileCount: Int = entries.mapTo(HashSet()) { it.path }.size,
) : SymbolLayer {
    private val byKey: Map<SymbolKey, List<SymbolEntry>> = entries.groupBy { it.key }

    override fun lookupByKey(key: SymbolKey): List<SymbolEntry> = byKey[key].orEmpty()
}

data class StackedLookupResult(
    val symbol: String,
    val key: SymbolKey,
    val entries: List<SymbolEntry>,
    val effectiveTier: EvidenceTier?,
    val sourceLayerKeys: List<String>,
)

/**
 * Evaluates a stack of [SymbolLayer]s ordered highest-precedence first (e.g., overlay -> resolved
 * delta -> compiled base). Higher layers shadow or tombstone matching paths from lower layers.
 */
class StackedSymbolLookup(val layers: List<SymbolLayer>) {
    fun lookup(symbol: String): StackedLookupResult {
        val key = SymbolKey.of(symbol)
        val shadowedPaths = HashSet<String>()
        val collected = ArrayList<SymbolEntry>()
        val usedLayers = LinkedHashSet<String>()
        var weakestTier: EvidenceTier? = null

        for (layer in layers) {
            val hits = layer.lookupByKey(key).filter { it.symbol == symbol && it.path !in shadowedPaths }
            if (hits.isNotEmpty()) {
                collected.addAll(hits)
                usedLayers.add(layer.layerKey)
                weakestTier = weakestTier?.let { minOf(it, layer.tier) } ?: layer.tier
                for (hit in hits) {
                    shadowedPaths.add(hit.path)
                }
            }
            shadowedPaths.addAll(layer.tombstonedPaths)
        }
        val ordered = collected.sortedWith(compareBy({ it.path }, { it.span.start }, { it.span.end }))
        return StackedLookupResult(symbol, key, ordered, weakestTier, usedLayers.toList())
    }

    fun lookupQualified(symbol: String, minimumTier: EvidenceTier = EvidenceTier.Resolved): StackedLookupResult {
        val result = lookup(symbol)
        val tier = result.effectiveTier
        require(tier != null && tier.satisfies(minimumTier)) {
            "Symbol '$symbol' does not meet required evidence tier $minimumTier (found ${tier ?: "none"})"
        }
        return result
    }
}
