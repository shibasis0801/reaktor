package dev.shibasis.reaktor.analytics.projection

import dev.shibasis.reaktor.analytics.AgentAggregateGuard
import dev.shibasis.reaktor.analytics.WireAliases
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

@Serializable
enum class OutputSurface {
    Dashboard,
    Extract,
    Report,
    Mcp,
    Agent,
}

@Serializable
data class GuardedReport(
    val view: String,
    val surface: OutputSurface,
    val columns: List<String>,
    val rows: List<List<String?>>,
    val suppressedRows: Int,
    val removedColumns: List<String>,
    val smallSampleWarning: Boolean,
    val wireFormatVersion: String = WIRE_FORMAT_VERSION,
) {
    companion object {
        const val WIRE_FORMAT_VERSION: String = "reaktor.analytics.report.v1"
    }
}

sealed interface ReportOutcome {
    data class Allowed(val report: GuardedReport) : ReportOutcome

    data class Refused(
        val view: String,
        val surface: OutputSurface,
        val reason: String,
    ) : ReportOutcome
}

data class ReportRequest(
    val surface: OutputSurface,
    val view: String,
    val columns: List<String>,
    val rows: List<List<String?>>,
    val personScoped: Boolean = false,
    val filterProperty: String? = null,
    val minDistinctPeople: Int = AgentAggregateGuard.MIN_K_ANONYMITY,
    val allowedViews: Set<String>? = null,
)

/**
 * Enforces identical k-anonymity, identifying-column removal, and identifying-property bans across
 * dashboards, extracts, generated reports, MCP tools, and agent surfaces.
 */
object ReportGuard {
    const val SMALL_SAMPLE_WARNING_THRESHOLD: Int = 20

    private val identifyingPropertyRegex = Regex(
        "(^|_)(id|ids|email|phone|ip|name|token|user|person|address)($|_)",
    )

    private val defaultJson = Json { ignoreUnknownKeys = true }

    fun isIdentifyingProperty(property: String?): Boolean {
        val normalized = property?.trim()?.lowercase()?.takeIf(String::isNotBlank) ?: return false
        return identifyingPropertyRegex.containsMatchIn(normalized)
    }

    fun refusalReason(
        view: String,
        personScoped: Boolean = false,
        filterProperty: String? = null,
        allowedViews: Set<String>? = null,
    ): String? {
        val normalized = view.trim().lowercase().substringAfterLast('.')
        return when {
            normalized.isEmpty() -> "View name must not be blank"
            AgentAggregateGuard.isRowLevelView(normalized) ->
                "Row-level view '$normalized' lists people or sessions one by one; use an aggregate view instead"

            personScoped -> "A query scoped to one person is not available on guarded outputs"
            isIdentifyingProperty(filterProperty) ->
                "Filtering by the identifying property '$filterProperty' is not available on guarded outputs"

            allowedViews != null && normalized !in allowedViews.mapTo(HashSet()) { it.trim().lowercase() } ->
                "Aggregate view '$normalized' is not in the permitted allowlist"

            else -> null
        }
    }

    fun projectTable(request: ReportRequest): ReportOutcome {
        val refused = refusalReason(
            view = request.view,
            personScoped = request.personScoped,
            filterProperty = request.filterProperty,
            allowedViews = request.allowedViews,
        )
        if (refused != null) {
            return ReportOutcome.Refused(request.view.trim().lowercase(), request.surface, refused)
        }
        val guarded = AgentAggregateGuard.guardTable(
            columns = request.columns,
            rows = request.rows,
            minDistinctPeople = request.minDistinctPeople,
        )
        val warning = hasSmallSample(request.columns, request.rows)
        return ReportOutcome.Allowed(
            GuardedReport(
                view = request.view.trim().lowercase().substringAfterLast('.'),
                surface = request.surface,
                columns = guarded.columns,
                rows = guarded.rows,
                suppressedRows = guarded.suppressedRows,
                removedColumns = guarded.removedColumns,
                smallSampleWarning = warning,
            ),
        )
    }

    fun hasSmallSample(
        columns: List<String>,
        rows: List<List<String?>>,
        threshold: Int = SMALL_SAMPLE_WARNING_THRESHOLD,
    ): Boolean {
        val cohortIndices = columns.indices.filter { index ->
            columns[index].trim().lowercase() in AgentAggregateGuard.CohortColumns
        }
        if (cohortIndices.isEmpty() || rows.isEmpty()) return false
        val maxPeople = rows.maxOfOrNull { row ->
            cohortIndices.maxOfOrNull { index -> row.getOrNull(index)?.trim()?.toLongOrNull() ?: 0L } ?: 0L
        } ?: return false
        return maxPeople < threshold
    }

    fun exportCsv(outcome: ReportOutcome): Result<String> = when (outcome) {
        is ReportOutcome.Refused -> Result.failure(IllegalStateException(outcome.reason))
        is ReportOutcome.Allowed -> Result.success(formatGuardedCsv(outcome.report))
    }

    fun normalizeWirePayload(payload: String, codec: Json = defaultJson): JsonElement {
        val parsed = codec.parseToJsonElement(payload)
        return WireAliases.normalizeElement(parsed, codec.configuration.classDiscriminator)
    }

    private fun formatGuardedCsv(report: GuardedReport): String = buildString {
        appendLine(report.columns.joinToString(",") { escapeCsvCell(it) })
        report.rows.forEach { row ->
            appendLine(row.joinToString(",") { cell -> escapeCsvCell(cell.orEmpty()) })
        }
    }.trimEnd('\n', '\r')

    private fun escapeCsvCell(raw: String): String {
        val neutralized = if (raw.isNotEmpty() && raw.first() in FormulaPrefixChars) "'$raw" else raw
        val needsQuotes = neutralized.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuotes) "\"${neutralized.replace("\"", "\"\"")}\"" else neutralized
    }

    private val FormulaPrefixChars = setOf('=', '+', '-', '@', '\t', '\r')
}
