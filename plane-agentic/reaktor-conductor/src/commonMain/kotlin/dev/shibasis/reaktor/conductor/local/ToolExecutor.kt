package dev.shibasis.reaktor.conductor.local

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** JSON Schema descriptor for one function tool exposed to a local OpenAI-compatible model. */
@Serializable
data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
) {
    init {
        require(name.isNotBlank()) { "Tool name must not be blank" }
    }

    fun toOpenAiJson(): JsonObject = buildJsonObject {
        put("type", "function")
        putJsonObject("function") {
            put("name", name)
            put("description", description)
            put("parameters", parameters)
        }
    }
}

/** One finalized tool invocation requested by the model during a streaming turn. */
data class ToolInvocation(
    val id: String,
    val name: String,
    val arguments: JsonObject,
    val rawArguments: String = arguments.toString(),
)

/** Outcome of executing one [ToolInvocation] against the workspace or registered handler. */
data class ToolExecutionResult(
    val ok: Boolean,
    val output: String,
    val detail: String? = null,
)

/** Executes tool calls emitted during local model turns. */
interface WorkspaceToolExecutor {
    val definitions: List<ToolDefinition>

    suspend fun execute(invocation: ToolInvocation): ToolExecutionResult

    fun openAiToolsJson(): JsonArray = buildJsonArray {
        definitions.forEach { add(it.toOpenAiJson()) }
    }
}

/** Shared OpenAI function schemas for the confined read-only workspace tools. */
object ReadToolSchemas {
    val readFile: ToolDefinition = ToolDefinition(
        name = "read_file",
        description = "Read a file of this repository with line numbers.",
        parameters = objectParameters(required = listOf("path")) {
            putJsonObject("path") {
                put("type", "string")
                put("description", "Path relative to the repository root")
            }
            putJsonObject("offset") {
                put("type", "integer")
                put("description", "First line to read, counted from 0")
            }
            putJsonObject("limit") {
                put("type", "integer")
                put("description", "How many lines to read, at most 1200")
            }
        },
    )

    val search: ToolDefinition = ToolDefinition(
        name = "search",
        description = "Search this repository for a literal string. Build output and ignored files are skipped.",
        parameters = objectParameters(required = listOf("query")) {
            putJsonObject("query") {
                put("type", "string")
            }
            putJsonObject("glob") {
                put("type", "string")
                put("description", "Optional file pattern such as *.kt")
            }
        },
    )

    val list: ToolDefinition = ToolDefinition(
        name = "list",
        description = "List one directory of this repository.",
        parameters = objectParameters(required = emptyList()) {
            putJsonObject("path") {
                put("type", "string")
                put("description", "Directory relative to the repository root; . for the root")
            }
        },
    )

    val all: List<ToolDefinition> = listOf(readFile, search, list)

    private fun objectParameters(
        required: List<String>,
        properties: JsonObjectBuilder.() -> Unit,
    ): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties", properties)
        if (required.isNotEmpty()) {
            putJsonArray("required") {
                required.forEach(::add)
            }
        }
    }
}
