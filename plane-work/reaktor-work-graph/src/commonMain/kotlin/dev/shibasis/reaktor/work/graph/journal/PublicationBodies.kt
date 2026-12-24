package dev.shibasis.reaktor.work.graph.journal

import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.hash.Hasher
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.journal.PublicationRef")
internal data class PublicationRef(val through: Long, val sha256: String)

/**
 * A frame is the only publication point. Immutable bodies precede it and are shared with checkpoints and archives.
 * References live on the write envelope, outside user JSON. Restore expands them before checking the V3 seals.
 */
internal class PublicationBodies(private val database: ObjectDatabase, namespace: String) {
    private val artifacts = "$namespace/artifacts"
    private val entries = ListSerializer(JournalEntry.serializer())

    suspend fun stage(frame: Frame): Frame {
        if (frame.entries.none { entry -> entry.writes.any { body(it.element) } }) return frame
        val encoded = WorkGraphJson.encodeToJsonElement(entries, frame.entries)
        val compact = transform(encoded, ::detach)
        return Frame(emptyList(), artifact = PublicationRef(frame.through, save(compact)))
    }

    suspend fun expand(frame: Frame): Frame {
        val ref = frame.artifact ?: return frame
        check(frame.entries.isEmpty() && frame.compressed == null && frame.archivedThrough == null)
        val expanded = transform(load(ref.sha256), ::restore)
        val result = Frame(WorkGraphJson.decodeFromJsonElement(entries, expanded))
        check(result.entries.isNotEmpty() && result.through == ref.through) { "Inconsistent publication range" }
        return result
    }

    private fun body(element: Any): Boolean = when (element) {
        is Record -> true
        is Subject -> external(element.extent)
        else -> false
    }

    private fun external(value: JsonElement?): Boolean = when (value) {
        null, JsonNull -> false
        is JsonPrimitive -> value.isString
        else -> true
    }

    private suspend fun transform(
        rows: JsonElement,
        change: suspend (JsonElement) -> JsonArray,
    ) = JsonArray(rows.jsonArray.map { row ->
        val entry = row.jsonObject
        JsonObject(entry + ("writes" to change(entry.getValue("writes"))))
    })

    suspend fun detach(writes: JsonElement): JsonArray = JsonArray(writes.jsonArray.map { write ->
        val row = write.jsonObject
        val element = row.getValue("element").jsonObject
        val field = payloadField(element) ?: return@map write
        val value = element.getValue(field)
        if (!external(value)) return@map write
        val reference = JsonPrimitive(save(value))
        JsonObject(row + ("element" to JsonObject(element - field)) + (Reference to reference))
    })

    suspend fun restore(writes: JsonElement): JsonArray = JsonArray(writes.jsonArray.map { write ->
        val row = write.jsonObject
        val reference = row[Reference]?.jsonPrimitive?.content ?: return@map write
        val element = row.getValue("element").jsonObject
        val field = checkNotNull(payloadField(element))
        check(field !in element) { "Ambiguous artifact payload" }
        val expanded = JsonObject(element + (field to load(reference)))
        JsonObject(row - Reference + ("element" to expanded))
    })

    private fun payloadField(element: JsonObject): String? = when (element["type"]?.jsonPrimitive?.content) {
        "subject" -> "extent"
        "record" -> "content"
        else -> null
    }

    private suspend fun save(value: JsonElement): String {
        val text = value.toString()
        val digest = Hasher.SHA256.digest(text.encodeToByteArray())
        if (!database.insert(artifacts, digest, text, String.serializer())) {
            check(read(digest) == text) { "Conflicting artifact $digest" }
        }
        return digest
    }

    private suspend fun read(digest: String) =
        checkNotNull(database.get(artifacts, digest, String::class, String.serializer())?.value) {
            "Missing work graph artifact $digest"
        }

    private suspend fun load(digest: String): JsonElement {
        val text = read(digest)
        check(Hasher.SHA256.digest(text.encodeToByteArray()) == digest) { "Corrupt work graph artifact $digest" }
        return WorkGraphJson.parseToJsonElement(text)
    }

    private companion object {
        const val Reference = "bodySha256"
    }
}
