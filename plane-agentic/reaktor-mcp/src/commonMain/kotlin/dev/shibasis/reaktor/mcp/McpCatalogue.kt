package dev.shibasis.reaktor.mcp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Only static descriptors survive handoff. Resource membership and contents are caller-specific. */
@Serializable
data class McpCatalogue(
    val tools: JsonArray,
    val resourceTemplates: JsonArray,
    val ttlMs: Long = 60_000L,
    val cacheScope: String = "private",
    val budget: McpDiscoveryBudget = McpDiscoveryBudget(),
    val descriptorVersion: String = MCP_DESCRIPTOR_VERSION,
    val prompts: JsonArray = JsonArray(emptyList()),
) {
    init {
        require(descriptorVersion == MCP_DESCRIPTOR_VERSION) { "Unsupported MCP catalogue version" }
    }

    fun server(name: String, version: String, instructions: String, toolsListChanged: Boolean = false) =
        ReaktorMcpServer(
            name, version, instructions, tools.map { tool(it.jsonObject) },
            toolsListChanged = toolsListChanged,
            ttlMs = ttlMs,
            cacheScope = cacheScope,
            resourceTemplates = resourceTemplates.map { template(it.jsonObject) },
            prompts = prompts.map { prompt(it.jsonObject) },
            discoveryBudget = budget,
        )

    companion object {
        private const val Waiting = "The workspace is still starting. Nothing ran. Retry this call in a few seconds."
        val Starting: JsonObject = buildJsonObject {
            putJsonArray("content") {
                addJsonObject {
                    put("type", "text")
                    put("text", Waiting)
                }
            }
            put("isError", true)
        }

        fun of(server: ReaktorMcpServer): McpCatalogue = server.handoff()

        fun tools(server: ReaktorMcpServer): JsonArray = server.catalogue.tools

        private fun tool(json: JsonObject): McpTool {
            val annotations = json["annotations"] as? JsonObject ?: JsonObject(emptyMap())
            val meta = json.descriptorMeta()
            fun hint(key: String) = (annotations[key] as? JsonPrimitive)?.booleanOrNull ?: false
            return McpTool(
                json.text("name"), json.text("description"), json.getValue("inputSchema").jsonObject,
                readOnly = hint("readOnlyHint"), idempotent = hint("idempotentHint"),
                destructive = hint("destructiveHint"), openWorld = hint("openWorldHint"), raw = true,
                effect = (meta[MCP_META_EFFECT] as? JsonPrimitive)?.contentOrNull,
                alwaysLoad = (meta[MCP_ALWAYS_LOAD] as? JsonPrimitive)?.booleanOrNull ?: false,
                title = (json["title"] as? JsonPrimitive)?.contentOrNull,
                outputSchema = json["outputSchema"] as? JsonObject,
                metadata = parseMcpOperationMetadata(meta),
            ) { Starting }
        }

        private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

        private fun template(json: JsonObject) = McpResourceTemplate(
            json.text("uriTemplate"), json.text("name"), json.text("description"), json.text("mimeType"),
        )

        private fun prompt(json: JsonObject) = McpPrompt(
            json.text("name"), json.text("description"),
            (json["arguments"] as? JsonArray).orEmpty().map {
                val arg = it.jsonObject
                McpPromptArgument(arg.text("name"), arg.text("description"), arg["required"] == JsonPrimitive(true))
            },
        ) { error(Waiting) }
    }
}

internal fun JsonArray.restrict(key: String, allowed: Set<String>) = JsonArray(
    filter { it.jsonObject.getValue(key).jsonPrimitive.content in allowed },
)

/** Unrecognized restrictions on a stored or imported descriptor must never become an unrestricted tool. */
internal fun JsonObject.descriptorMeta(): JsonObject {
    val raw = this["_meta"] ?: return JsonObject(emptyMap())
    require(raw is JsonObject) { "Invalid MCP descriptor metadata" }
    val known = parseMcpOperationMetadata(raw).toMcpMeta()
    for (key in listOf(MCP_META_PRINCIPAL, MCP_META_DATA_CLASSIFICATION, MCP_META_PERMISSION, MCP_META_CONFIRMATION)) {
        require(raw[key] == known[key]) { "Invalid MCP access metadata" }
    }
    return raw
}
