package dev.shibasis.reaktor.code

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Out-of-process code-index RPC contract for the dedicated JVM index sidecar process.
 *
 * File ceilings are intentionally spacious ([DEFAULT_MAX_FILES] = 262,144) so monorepo graphs
 * scale well past legacy 4,096/6,000 file caps without truncation.
 */
object CodeIndexLimits {
    const val DEFAULT_MAX_FILES: Int = 262_144
    const val DEFAULT_MAX_OCCURRENCES: Int = 4_000_000
    const val DEFAULT_MAX_QUERY_RESULTS: Int = 512
}

@Serializable
data class IndexLayerDescriptor(
    val layerKey: String,
    val moduleId: String,
    val provider: String,
    val tier: EvidenceTier,
    val fileCount: Int,
    val abiDigest: String,
    val candidateDigest: String,
) {
    init {
        require(SHA256_HEX_REGEX.matches(layerKey)) { "layerKey must be a 64-char SHA-256 hex digest" }
        require(moduleId.isNotBlank()) { "moduleId must be non-blank" }
        require(fileCount >= 0) { "fileCount must be non-negative" }
        require(SHA256_HEX_REGEX.matches(abiDigest)) { "abiDigest must be a 64-char SHA-256 hex digest" }
        require(SHA256_HEX_REGEX.matches(candidateDigest)) { "candidateDigest must be a 64-char SHA-256 hex digest" }
    }
}

@Serializable
data class IndexSymbolHit(
    val symbolKeyHex: String,
    val symbol: String,
    val path: String,
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
    val roles: Int,
    val tier: EvidenceTier,
    val layerKey: String,
)

@Serializable
data class IndexCapabilities(
    val protocolVersion: Int = 1,
    val providers: List<String>,
    val maxFiles: Int = CodeIndexLimits.DEFAULT_MAX_FILES,
    val maxOccurrences: Int = CodeIndexLimits.DEFAULT_MAX_OCCURRENCES,
    val supportsStackedLayers: Boolean = true,
)

@Serializable
sealed interface CodeIndexRequest {
    @Serializable
    @SerialName("capabilities")
    data object Capabilities : CodeIndexRequest

    @Serializable
    @SerialName("query_symbol")
    data class QuerySymbol(
        val workspaceId: String,
        val symbol: String,
        val minimumTier: EvidenceTier = EvidenceTier.Parsed,
        val limit: Int = 64,
    ) : CodeIndexRequest {
        init {
            require(workspaceId.isNotBlank()) { "workspaceId must be non-blank" }
            require(symbol.isNotBlank()) { "symbol must be non-blank" }
            require(limit in 1..CodeIndexLimits.DEFAULT_MAX_QUERY_RESULTS) {
                "limit must be in 1..${CodeIndexLimits.DEFAULT_MAX_QUERY_RESULTS}"
            }
        }
    }

    @Serializable
    @SerialName("qualify_plan")
    data class QualifyPlan(
        val workspaceId: String,
        val candidateDigest: String,
        val evidence: CodeEvidence,
        val minimumTier: EvidenceTier = EvidenceTier.Resolved,
    ) : CodeIndexRequest

    @Serializable
    @SerialName("invalidate_layer")
    data class InvalidateLayer(
        val workspaceId: String,
        val layerKey: String,
    ) : CodeIndexRequest

    @Serializable
    @SerialName("evict_idle")
    data class EvictIdle(
        val workspaceId: String,
        val keepLayers: Int = 8,
    ) : CodeIndexRequest
}

@Serializable
sealed interface CodeIndexResponse {
    @Serializable
    @SerialName("capabilities")
    data class Capabilities(val capabilities: IndexCapabilities) : CodeIndexResponse

    @Serializable
    @SerialName("symbol_hits")
    data class SymbolHits(
        val symbol: String,
        val symbolKeyHex: String,
        val effectiveTier: EvidenceTier?,
        val hits: List<IndexSymbolHit>,
        val totalHits: Int,
        val layerKeys: List<String>,
    ) : CodeIndexResponse

    @Serializable
    @SerialName("qualification")
    data class Qualification(
        val admitted: Boolean,
        val effectiveTier: EvidenceTier,
        val reason: String,
    ) : CodeIndexResponse

    @Serializable
    @SerialName("evicted")
    data class Evicted(val removedLayers: Int) : CodeIndexResponse

    @Serializable
    @SerialName("error")
    data class Error(val code: String, val message: String) : CodeIndexResponse
}

/**
 * Service contract implemented by the out-of-process `jvm-sidecar` code-index daemon and
 * consumed by planning/editor clients over structured RPC.
 */
interface CodeIndexService {
    suspend fun handle(request: CodeIndexRequest): CodeIndexResponse = when (request) {
        CodeIndexRequest.Capabilities -> CodeIndexResponse.Capabilities(capabilities())
        is CodeIndexRequest.QuerySymbol -> querySymbol(request)
        is CodeIndexRequest.QualifyPlan -> qualifyPlan(request)
        is CodeIndexRequest.InvalidateLayer -> invalidateLayer(request.workspaceId, request.layerKey)
        is CodeIndexRequest.EvictIdle -> evictIdle(request.workspaceId, request.keepLayers)
    }

    suspend fun capabilities(): IndexCapabilities

    suspend fun querySymbol(request: CodeIndexRequest.QuerySymbol): CodeIndexResponse.SymbolHits

    suspend fun qualifyPlan(request: CodeIndexRequest.QualifyPlan): CodeIndexResponse.Qualification

    suspend fun invalidateLayer(workspaceId: String, layerKey: String): CodeIndexResponse.Evicted

    suspend fun evictIdle(workspaceId: String, keepLayers: Int = 8): CodeIndexResponse.Evicted
}

/**
 * Stacked-layer [CodeIndexService] coordinating per-workspace mounted layers, evidence gating,
 * layer invalidation, and idle eviction.
 */
class StackedCodeIndex(
    private val providers: List<String>,
    private val maxFiles: Int = CodeIndexLimits.DEFAULT_MAX_FILES,
    private val maxOccurrences: Int = CodeIndexLimits.DEFAULT_MAX_OCCURRENCES,
) : CodeIndexService {
    private data class MountedLayer(val descriptor: IndexLayerDescriptor, val layer: SymbolLayer)

    private val workspaces = LinkedHashMap<String, MutableList<MountedLayer>>()

    fun mountLayer(workspaceId: String, descriptor: IndexLayerDescriptor, layer: SymbolLayer) {
        require(workspaceId.isNotBlank()) { "workspaceId must be non-blank" }
        require(descriptor.layerKey == layer.layerKey) { "Layer descriptor key must match SymbolLayer.layerKey" }
        require(descriptor.fileCount <= maxFiles) {
            "Layer fileCount (${descriptor.fileCount}) exceeds maxFiles ($maxFiles)"
        }
        val stack = workspaces.getOrPut(workspaceId) { ArrayList() }
        stack.removeAll { it.descriptor.layerKey == descriptor.layerKey }
        stack.add(0, MountedLayer(descriptor, layer))
    }

    fun mountedLayers(workspaceId: String): List<IndexLayerDescriptor> =
        workspaces[workspaceId]?.map { it.descriptor }.orEmpty()

    override suspend fun capabilities(): IndexCapabilities = IndexCapabilities(
        providers = providers,
        maxFiles = maxFiles,
        maxOccurrences = maxOccurrences,
        supportsStackedLayers = true,
    )

    override suspend fun querySymbol(request: CodeIndexRequest.QuerySymbol): CodeIndexResponse.SymbolHits {
        val stack = workspaces[request.workspaceId].orEmpty().map { it.layer }
        val result = StackedSymbolLookup(stack).lookup(request.symbol)
        val admitted = result.effectiveTier?.satisfies(request.minimumTier) == true
        val visibleEntries = if (admitted) result.entries else emptyList()
        val hits = visibleEntries.take(request.limit).map { entry ->
            IndexSymbolHit(
                symbolKeyHex = entry.key.toHex(),
                symbol = entry.symbol,
                path = entry.path,
                startLine = entry.span.start.line,
                startColumn = entry.span.start.column,
                endLine = entry.span.end.line,
                endColumn = entry.span.end.column,
                roles = entry.roles,
                tier = entry.tier,
                layerKey = entry.layerKey,
            )
        }
        return CodeIndexResponse.SymbolHits(
            symbol = result.symbol,
            symbolKeyHex = result.key.toHex(),
            effectiveTier = result.effectiveTier,
            hits = hits,
            totalHits = visibleEntries.size,
            layerKeys = result.sourceLayerKeys,
        )
    }

    override suspend fun qualifyPlan(request: CodeIndexRequest.QualifyPlan): CodeIndexResponse.Qualification {
        val minimum = request.minimumTier
        val evidence = request.evidence
        val failureReason = when {
            !minimum.qualifiedForPlanning ->
                "Minimum planning tier must be at least Resolved; received $minimum"

            !evidence.tier.satisfies(minimum) ->
                "Planning requires $minimum or stronger evidence; received ${evidence.tier}"

            evidence.candidateDigest != request.candidateDigest ->
                "Candidate digest mismatch (${evidence.candidateDigest} != ${request.candidateDigest})"

            else -> null
        }
        return if (failureReason == null) {
            CodeIndexResponse.Qualification(true, evidence.tier, "Qualified at ${evidence.tier}")
        } else {
            CodeIndexResponse.Qualification(false, evidence.tier, failureReason)
        }
    }

    override suspend fun invalidateLayer(workspaceId: String, layerKey: String): CodeIndexResponse.Evicted {
        val stack = workspaces[workspaceId] ?: return CodeIndexResponse.Evicted(0)
        val before = stack.size
        stack.removeAll { it.descriptor.layerKey == layerKey }
        return CodeIndexResponse.Evicted(before - stack.size)
    }

    override suspend fun evictIdle(workspaceId: String, keepLayers: Int): CodeIndexResponse.Evicted {
        require(keepLayers >= 0) { "keepLayers must be non-negative" }
        val stack = workspaces[workspaceId] ?: return CodeIndexResponse.Evicted(0)
        if (stack.size <= keepLayers) return CodeIndexResponse.Evicted(0)
        val removed = stack.size - keepLayers
        while (stack.size > keepLayers) {
            stack.removeAt(stack.lastIndex)
        }
        return CodeIndexResponse.Evicted(removed)
    }
}
