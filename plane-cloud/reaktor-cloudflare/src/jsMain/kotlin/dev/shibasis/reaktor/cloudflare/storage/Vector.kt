package dev.shibasis.reaktor.cloudflare.storage

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.cloudflare.RawVectorizeIndex
import dev.shibasis.reaktor.cloudflare.RawVectorizeMatch
import dev.shibasis.reaktor.cloudflare.RawVectorizeMatches
import dev.shibasis.reaktor.cloudflare.RawVectorizeMutationResult
import dev.shibasis.reaktor.cloudflare.RawVectorizeQueryOptions
import dev.shibasis.reaktor.cloudflare.RawVectorizeVector
import dev.shibasis.reaktor.cloudflare.runtime.bindingRead
import dev.shibasis.reaktor.cloudflare.runtime.bindingWrite
import dev.shibasis.reaktor.cloudflare.runtime.dynamicToJsonElement
import dev.shibasis.reaktor.cloudflare.runtime.toDynamic
import dev.shibasis.reaktor.cloudflare.vector.SecuredVectorIndex
import dev.shibasis.reaktor.cloudflare.vector.VectorEntry
import dev.shibasis.reaktor.cloudflare.vector.VectorSearchHit
import dev.shibasis.reaktor.cloudflare.vector.VectorSearchOptions
import dev.shibasis.reaktor.cloudflare.vector.VectorSearchResult
import dev.shibasis.reaktor.cloudflare.vector.VectorStoreBackend
import dev.shibasis.reaktor.cloudflare.vector.VectorWriteResult
import kotlinx.coroutines.await
import kotlinx.serialization.json.JsonObject

/** Only the authorized facade escapes the binding. */
class VectorIndex internal constructor(raw: RawVectorizeIndex, bindingName: String? = null) {
    private val backend = VectorBindingBackend(raw, bindingName)

    fun secured(auth: AuthContext): SecuredVectorIndex = SecuredVectorIndex(backend, auth)
}

private class VectorBindingBackend(
    private val raw: RawVectorizeIndex,
    private val bindingName: String?,
) : VectorStoreBackend {
    override suspend fun insert(vectors: List<VectorEntry>): VectorWriteResult =
        bindingWrite(bindingName, "insert") {
            raw.insert(vectors.map(VectorEntry::toRaw).toTypedArray()).await().toModel()
        }

    override suspend fun upsert(vectors: List<VectorEntry>): VectorWriteResult =
        bindingWrite(bindingName, "upsert") {
            raw.upsert(vectors.map(VectorEntry::toRaw).toTypedArray()).await().toModel()
        }

    override suspend fun query(vector: List<Double>, options: VectorSearchOptions): VectorSearchResult =
        bindingRead(bindingName, "query") {
            raw.query(vector.map(Double::toNumber).toTypedArray(), options.toRaw()).await().toModel()
        }

    override suspend fun get(ids: Collection<String>): List<VectorEntry> =
        bindingRead(bindingName, "get") { raw.getByIds(ids.toTypedArray()).await().map(RawVectorizeVector::toModel) }

    override suspend fun delete(ids: Collection<String>): VectorWriteResult =
        bindingWrite(bindingName, "delete") { raw.deleteByIds(ids.toTypedArray()).await().toModel() }
}

private fun VectorEntry.toRaw(): RawVectorizeVector {
    val vector = js("({})").unsafeCast<RawVectorizeVector>()
    vector.id = id
    vector.values = values.map(Double::toNumber).toTypedArray()
    vector.namespace = namespace
    vector.metadata = metadata?.toDynamic()
    return vector
}

private fun VectorSearchOptions.toRaw(): RawVectorizeQueryOptions {
    val options = js("({})").unsafeCast<RawVectorizeQueryOptions>()
    options.topK = topK
    options.namespace = namespace
    options.returnValues = returnValues
    options.returnMetadata = "all"
    options.filter = filter?.toDynamic()
    return options
}

private fun RawVectorizeVector.toModel(): VectorEntry =
    VectorEntry(
        id = id,
        values = values.map(Number::toDouble),
        namespace = namespace,
        metadata = dynamicToJsonElement(metadata) as? JsonObject,
    )

private fun RawVectorizeMatch.toModel(): VectorSearchHit =
    VectorSearchHit(
        id = id,
        score = score.toDouble(),
        values = values?.map(Number::toDouble),
        metadata = dynamicToJsonElement(metadata) as? JsonObject,
    )

private fun RawVectorizeMatches.toModel(): VectorSearchResult =
    VectorSearchResult(
        matches = matches.map(RawVectorizeMatch::toModel),
        count = count?.toInt() ?: matches.size,
    )

private fun RawVectorizeMutationResult.toModel(): VectorWriteResult =
    VectorWriteResult(
        ids = ids?.toList().orEmpty(),
        count = count?.toInt() ?: ids?.size ?: 0,
    )

private fun Double.toNumber(): Number = this
