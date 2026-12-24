package dev.shibasis.reaktor.tooling.mcp.output

import dev.shibasis.reaktor.tooling.mcp.door.ResultGate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One traversal budget for all projections. No partial image, blob or malformed JSON is returned. */
internal class Disclosure(private val maximum: Int) {
    private var remaining = maximum
    private var redactions = 0

    fun filter(source: JsonObject): ResultGate.Gated = try {
        val result = visit(source, 0) as? JsonObject ?: JsonObject(mapOf("withheld" to JsonPrimitive(true)))
        if (result.toString().encodeToByteArray().size > maximum) throw Limit()
        ResultGate.Gated(result, redactions, false)
    } catch (_: Limit) {
        val notice = buildJsonObject {
            put("isError", true)
            put("content", JsonArray(listOf(buildJsonObject {
                put("type", "text")
                put("text", "Output withheld. Request a smaller projection.")
            })))
        }
        val bounded = if (notice.toString().encodeToByteArray().size <= maximum) notice else JsonObject(emptyMap())
        ResultGate.Gated(bounded, redactions, true)
    }

    private fun visit(value: JsonElement, depth: Int): JsonElement {
        if (depth > MAX_DEPTH) throw Limit()
        return when (value) {
            is JsonObject -> fields(value, depth)
            is JsonArray -> {
                charge(2 + (value.size - 1).coerceAtLeast(0))
                JsonArray(value.map { visit(it, depth + 1) })
            }
            is JsonPrimitive -> scalar(value, depth)
        }
    }

    private fun fields(value: JsonObject, depth: Int, properties: Boolean = false): JsonElement {
        if (depth > MAX_DEPTH) throw Limit()
        if (restricted(value)) return redactedObject(value, depth)
        charge(2 + (value.size - 1).coerceAtLeast(0))
        val output = linkedMapOf<String, JsonElement>()
        val before = redactions
        val structured = value["structuredContent"]?.let { visit(it, depth + 1) }
        val hideMirror = redactions > before
        for ((key, child) in value) {
            if (key.length > remaining) throw Limit()
            val safeKey = ResultGate.clean(key) { redactions++ }
            charge(JsonPrimitive(safeKey).toString().encodeToByteArray().size + 1)
            output[safeKey] = when {
                key == "structuredContent" && structured != null -> structured
                key == "content" && hideMirror -> mirror()
                key == "properties" && child is JsonObject -> fields(child, depth + 1, properties = true)
                key.normalized() in secretKeys -> schemaOrWithhold(child, properties, depth)
                else -> visit(child, depth + 1)
            }
        }
        return JsonObject(output)
    }

    /** A schema may name a secret parameter. Never project its example, default or constant value. */
    private fun schemaOrWithhold(value: JsonElement, properties: Boolean, depth: Int): JsonElement {
        if (!properties || value !is JsonObject || value["type"] != JsonPrimitive("string")) return withheld()
        if (value.size > 1) redactions++
        return visit(buildJsonObject { put("type", "string") }, depth + 1)
    }

    private fun scalar(value: JsonPrimitive, depth: Int): JsonElement {
        if (value.content.length > remaining) throw Limit()
        val clean = if (value.isString) JsonPrimitive(string(value.content, depth)) else value
        charge(clean.toString().encodeToByteArray().size)
        return clean
    }

    private fun string(value: String, depth: Int): String {
        if (value.trimStart().firstOrNull() in listOf('{', '[')) {
            if (depth >= MAX_DEPTH) throw Limit()
            val embedded = runCatching { Json.parseToJsonElement(value) }.getOrNull()
            if (embedded != null) {
                val available = remaining
                val before = redactions
                val result = visit(embedded, depth + 1)
                remaining = available
                return if (redactions > before) result.toString() else value
            }
        }
        return ResultGate.clean(value) { redactions++ }
    }

    private fun redactedObject(value: JsonObject, depth: Int): JsonObject {
        charge(2 + (value.size - 1).coerceAtLeast(0))
        val output = linkedMapOf<String, JsonElement>()
        val before = redactions
        for ((key, child) in value) {
            if (key.length > remaining) throw Limit()
            val safeKey = ResultGate.clean(key) { redactions++ }
            charge(JsonPrimitive(safeKey).toString().encodeToByteArray().size + 1)
            val normalized = key.normalized()
            output[safeKey] = if (normalized in envelopeSummaryKeys && normalized !in secretKeys && child is JsonPrimitive) {
                scalar(child, depth + 1)
            } else {
                withheld()
            }
        }
        if (redactions == before) {
            val withheldKey = "withheld"
            val extra = (if (output.isEmpty()) 0 else 1) + JsonPrimitive(withheldKey).toString().encodeToByteArray().size + 1 + 4
            charge(extra)
            output[withheldKey] = JsonPrimitive(true)
            redactions++
        }
        return JsonObject(output)
    }

    private fun restricted(value: JsonObject): Boolean = value.any { (name, field) ->
        val label = (field as? JsonPrimitive)?.content
        when (name.normalized()) {
            "sensitive" -> label.equals("true", ignoreCase = true)
            "classification", "sensitivity", "dataclass" -> label?.normalized() in restrictedClasses
            else -> false
        }
    }

    private fun mirror(): JsonArray {
        val content = JsonArray(listOf(buildJsonObject {
            put("type", "text")
            put("text", "Sensitive fields withheld. See the filtered structured result.")
        }))
        charge(content.toString().encodeToByteArray().size)
        return content
    }

    private fun withheld(): JsonPrimitive {
        redactions++
        return JsonPrimitive("[withheld]").also { charge(it.toString().length) }
    }

    private fun charge(bytes: Int) {
        if (bytes > remaining || bytes < 0) throw Limit()
        remaining -= bytes
    }

    private class Limit : RuntimeException()

    private companion object {
        const val MAX_DEPTH = 64
        val secretKeys = setOf(
            "password", "passwd", "secret", "clientsecret", "token", "accesstoken", "refreshtoken",
            "idtoken", "apikey", "authorization", "proxyauthorization", "privatekey", "cookie", "setcookie",
            "credentials", "credential", "bearertoken", "connectionstring", "sessiontoken", "secretkey",
        )
        val restrictedClasses = setOf(
            "secret", "restricted", "credential", "credentials", "sensitive", "private", "pii",
        )
        val envelopeSummaryKeys = setOf(
            "id", "taskid", "tasktitle", "environment", "status",
            "startedatmillis", "finishedatmillis", "exitcode",
            "sensitive", "classification", "sensitivity", "dataclass",
            "background", "kind", "type",
        )

        fun String.normalized() = lowercase().filter(Char::isLetterOrDigit)
    }
}
