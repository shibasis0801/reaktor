package dev.shibasis.reaktor.cloudflare.vector

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.cloudflare.access.authorizedTenant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okio.ByteString.Companion.encodeUtf8
import kotlin.jvm.JvmInline

/**
 * Validated, compile-time mandatory tenant namespace for Vectorize isolation.
 */
@JvmInline
value class TenantNamespace private constructor(val value: String) {
    companion object {
        private const val MAX_LENGTH = 64
        private val AllowedPattern = Regex("""^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$""")

        fun of(tenantId: String): TenantNamespace {
            require(tenantId.isNotEmpty() && tenantId.length <= MAX_LENGTH) {
                "TenantNamespace must be 1..$MAX_LENGTH characters"
            }
            require(AllowedPattern.matches(tenantId)) {
                "TenantNamespace contains disallowed characters"
            }
            return TenantNamespace(tenantId)
        }
    }
}

data class VectorEntry(
    val id: String,
    val values: List<Double>,
    val namespace: String? = null,
    val metadata: JsonObject? = null,
)

data class VectorSearchHit(
    val id: String,
    val score: Double,
    val values: List<Double>? = null,
    val metadata: JsonObject? = null,
)

data class VectorSearchOptions(
    val topK: Int = 10,
    val namespace: String,
    val returnValues: Boolean = false,
    val returnMetadata: Boolean = true,
    val filter: JsonObject,
)

data class VectorSearchResult(
    val matches: List<VectorSearchHit>,
    val count: Int = matches.size,
)

data class VectorWriteResult(
    val ids: List<String> = emptyList(),
    val count: Int = ids.size,
)

interface VectorStoreBackend {
    suspend fun insert(vectors: List<VectorEntry>): VectorWriteResult
    suspend fun upsert(vectors: List<VectorEntry>): VectorWriteResult
    suspend fun query(vector: List<Double>, options: VectorSearchOptions): VectorSearchResult
    suspend fun get(ids: Collection<String>): List<VectorEntry>
    suspend fun delete(ids: Collection<String>): VectorWriteResult
}

/** The host supplies verified identity. Every operation checks its own capability before any I/O. */
class SecuredVectorIndex(
    private val backend: VectorStoreBackend,
    private val auth: AuthContext,
) {
    val tenant = TenantNamespace.of(requireNotNull(auth.tenantId))

    suspend fun insert(vectors: List<VectorEntry>): VectorWriteResult = write(vectors, backend::insert)

    suspend fun upsert(vectors: List<VectorEntry>): VectorWriteResult = write(vectors, backend::upsert)

    private suspend fun write(
        vectors: List<VectorEntry>,
        mutate: suspend (List<VectorEntry>) -> VectorWriteResult,
    ): VectorWriteResult {
        auth.authorizedTenant("vector:write")
        val bound = vectors.map(::bindVector)
        val names = bound.map(VectorEntry::id).zip(vectors.map(VectorEntry::id)).toMap()
        return mutate(bound).logical(names)
    }

    suspend fun query(
        vector: List<Double>,
        topK: Int = 10,
        returnValues: Boolean = false,
        returnMetadata: Boolean = true,
        filter: JsonObject = JsonObject(emptyMap()),
    ): VectorSearchResult {
        auth.authorizedTenant("vector:read")
        require(topK in 1..50)
        require(LOGICAL_ID !in filter)
        val options = VectorSearchOptions(topK, tenant.value, returnValues, true, stamp(filter))
        val isolated = backend.query(vector, options).matches.mapNotNull { hit ->
            val id = verifiedId(hit.id, hit.metadata) ?: return@mapNotNull null
            hit.copy(
                id = id,
                metadata = if (returnMetadata) hit.metadata?.publicFields() else null,
                values = if (returnValues) hit.values else null,
            )
        }
        return VectorSearchResult(isolated)
    }

    suspend fun get(ids: Collection<String>): List<VectorEntry> {
        auth.authorizedTenant("vector:read")
        return owned(ids).map { entry ->
            entry.copy(id = entry.metadata.string(LOGICAL_ID).orEmpty(), metadata = entry.metadata?.publicFields())
        }
    }

    suspend fun delete(ids: Collection<String>): VectorWriteResult {
        auth.authorizedTenant("vector:write")
        val names = owned(ids).associate { it.id to it.metadata.string(LOGICAL_ID).orEmpty() }
        if (names.isEmpty()) return VectorWriteResult()
        return backend.delete(names.keys).logical(names)
    }

    private suspend fun owned(ids: Collection<String>): List<VectorEntry> {
        val names = ids.associateBy(::physicalId)
        if (names.isEmpty()) return emptyList()
        return backend.get(names.keys).filter { entry ->
            entry.namespace == tenant.value && entry.id in names &&
                verifiedId(entry.id, entry.metadata) == names[entry.id]
        }
    }

    /** Vectorize upsert and delete use global IDs. Namespace filters alone cannot protect those writes. */
    private fun physicalId(id: String): String {
        require(id.isNotBlank() && id.encodeToByteArray(throwOnInvalidSequence = true).size <= 64)
        return "${tenant.value}/$id".encodeUtf8().sha256().hex()
    }

    private fun verifiedId(physical: String, metadata: JsonObject?): String? {
        if (metadata.string(TENANT_METADATA_KEY) != tenant.value) return null
        val id = metadata.string(LOGICAL_ID) ?: return null
        if (id.isBlank() || id.encodeToByteArray().size > 64) return null
        return id.takeIf { physicalId(it) == physical }
    }

    private fun bindVector(entry: VectorEntry): VectorEntry {
        require(entry.namespace == null || entry.namespace == tenant.value)
        require(entry.metadata?.containsKey(LOGICAL_ID) != true)
        val metadata = stamp(entry.metadata ?: JsonObject(emptyMap()))
        return entry.copy(
            id = physicalId(entry.id),
            namespace = tenant.value,
            metadata = JsonObject(metadata + (LOGICAL_ID to JsonPrimitive(entry.id))),
        )
    }

    private fun stamp(fields: JsonObject): JsonObject {
        require(TENANT_METADATA_KEY !in fields || fields.string(TENANT_METADATA_KEY) == tenant.value)
        return JsonObject(fields + (TENANT_METADATA_KEY to JsonPrimitive(tenant.value)))
    }

    private fun JsonObject?.string(key: String): String? =
        (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.publicFields() = JsonObject(this - LOGICAL_ID)

    private fun VectorWriteResult.logical(names: Map<String, String>): VectorWriteResult {
        val known = ids.mapNotNull(names::get)
        return VectorWriteResult(known, if (ids.isEmpty()) count.coerceIn(0, names.size) else known.size)
    }

    companion object {
        const val TENANT_METADATA_KEY: String = "tenant_id"
        private const val LOGICAL_ID = "_vector_id"
    }
}
