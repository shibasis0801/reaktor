package dev.shibasis.reaktor.conductor.local

import dev.shibasis.reaktor.conductor.workspace.hybrid.HybridWorkspaceReader
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File

/**
 * Confined read-only workspace tool executor (`read_file`, `search`, `list`) backed by
 * [HybridWorkspaceReader], with optional caller-supplied extension tools.
 */
class WorkspaceReadTools(
    root: File,
    private val customHandlers: Map<String, Pair<ToolDefinition, suspend (JsonObject) -> ToolExecutionResult>> =
        emptyMap(),
) : WorkspaceToolExecutor {
    private val reader = HybridWorkspaceReader(root)

    override val definitions: List<ToolDefinition> =
        ReadToolSchemas.all + customHandlers.values.map { it.first }

    override suspend fun execute(invocation: ToolInvocation): ToolExecutionResult {
        customHandlers[invocation.name]?.let { (_, handler) ->
            return runCatchingCancellable { handler(invocation.arguments) }.getOrElse { error ->
                ToolExecutionResult(ok = false, output = "Refused: ${error.message}")
            }
        }
        val attempt = withContext(Dispatchers.IO) {
            runCatchingCancellable { runBuiltIn(invocation.name, invocation.arguments) }
        }
        return attempt.fold(
            onSuccess = { (output, detail) -> ToolExecutionResult(ok = true, output = output, detail = detail) },
            onFailure = { error -> ToolExecutionResult(ok = false, output = "Refused: ${error.message}") },
        )
    }

    private fun runBuiltIn(name: String, arguments: JsonObject): Pair<String, String?> = when (name) {
        "read_file" -> executeReadFile(arguments)
        "search" -> executeSearch(arguments)
        "list" -> executeList(arguments)
        else -> error("Unknown tool $name.")
    }

    private fun executeReadFile(arguments: JsonObject): Pair<String, String?> {
        val path = arguments.stringValue("path").orEmpty()
        val offset = arguments.intValue("offset") ?: 0
        val limit = (arguments.intValue("limit") ?: DEFAULT_READ_LINES).coerceAtMost(MAX_READ_LINES)
        val read = reader.read(path, offset, limit)
        val lastLine = read.firstLine + read.text.lines().size - 1
        val suffix = if (read.truncated) " (more follows)" else ""
        val header = "${read.path} lines ${read.firstLine}-$lastLine of ${read.totalLines}$suffix"
        return "$header\n${read.text}" to path.takeIf(String::isNotBlank)
    }

    private fun executeSearch(arguments: JsonObject): Pair<String, String?> {
        val query = arguments.stringValue("query").orEmpty()
        val glob = arguments.stringValue("glob")
        val found = reader.search(query, glob, MAX_SEARCH_MATCHES)
        val lines = found.matches.map { it.take(MAX_MATCH_CHARS) }.ifEmpty { listOf("No matches.") }
        val note = "More matches exist; search for something more specific or pass a glob."
            .takeIf { found.truncated }
        val output = (lines + listOfNotNull(note)).joinToString("\n")
        return output to query.takeIf(String::isNotBlank)
    }

    private fun executeList(arguments: JsonObject): Pair<String, String?> {
        val path = arguments.stringValue("path") ?: "."
        val listing = reader.list(path).joinToString("\n").ifBlank { "Empty directory." }
        return listing to path
    }

    private fun JsonObject.stringValue(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.intValue(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private const val DEFAULT_READ_LINES: Int = 250
        private const val MAX_READ_LINES: Int = 1_200
        private const val MAX_SEARCH_MATCHES: Int = 30
        private const val MAX_MATCH_CHARS: Int = 200
    }
}
