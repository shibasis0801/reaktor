package dev.shibasis.reaktor.work.graph.hash

import dev.shibasis.reaktor.work.graph.SnapshotImage
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Set fields of the wire schema. Arrays inside a subject's opaque extent always retain their order. */
private val sets = setOf(
    "lease", "about", "members", "holders", "factors", "rights", "verifiers", "delegates",
    "consents", "to", "allowed", "verificationPool", "acceptanceCriteriaIds",
)

private val numericFields = setOf("minimum", "maximum", "value")

private fun JsonElement.ordered(schema: Boolean = true, field: String? = null): JsonElement = when (this) {
    is JsonObject -> JsonObject(keys.sorted().associateWith { name ->
        val number = name == "weight" || ("metric" in this && "unit" in this && name in numericFields)
        getValue(name).ordered(schema && name != "extent", if (number) "double" else name)
    })
    is JsonArray -> {
        val items = map { it.ordered(schema) }
        JsonArray(if (schema && field != null && field in sets) items.sortedBy { it.toString() } else items)
    }
    is JsonPrimitive -> if (schema && field == "double" && !isString) {
        // The JVM and JavaScript use different spellings for integral floating-point values.
        content.toDoubleOrNull()?.let { JsonPrimitive(it.toBits().toString(16)) } ?: this
    } else {
        this
    }
}

internal fun JsonElement.canonical(domain: String): ByteArray =
    "reaktor.v3/$domain/1\n${ordered()}".encodeToByteArray(throwOnInvalidSequence = true)

internal fun SnapshotImage.root(): String =
    Hasher.SHA256.digest(WorkGraphJson.encodeToJsonElement(SnapshotImage.serializer(), this).canonical("snapshot"))

/** The record digest names the exact UTF-8 payload independently of its journal position. */
fun contentDigest(text: String): String = Hasher.SHA256.digest(text.encodeToByteArray(throwOnInvalidSequence = true))
