package dev.shibasis.reaktor.analytics

import kotlinx.serialization.Serializable

/**
 * How much a property may travel. [Unclassified] is every property an app did not declare: it is treated as
 * personal until someone declares it, so an unknown key never reaches an agent or an export.
 */
@Serializable
enum class DataClass(val agentReadable: Boolean) {
    Public(agentReadable = true),
    Internal(agentReadable = true),
    Personal(agentReadable = false),
    Sensitive(agentReadable = false),
    Unclassified(agentReadable = false),
    ;

    val isPii: Boolean
        get() = !agentReadable
}

@Serializable
enum class AnalyticsViewKind {
    Aggregate,
    RowLevel,
}

@Serializable
data class AggregateCell(
    val key: String,
    val distinctPeople: Int,
    val eventCount: Long,
    val suppressed: Boolean = false,
) {
    init {
        require(key.isNotBlank()) { "AggregateCell key must not be blank" }
        require(distinctPeople >= 0) { "distinctPeople must be non-negative" }
        require(eventCount >= 0L) { "eventCount must be non-negative" }
    }

    /** The people count as shown: the small-sample indicator in place of any suppressed count. */
    val display: String
        get() = if (suppressed) AgentAggregateGuard.SMALL_SAMPLE else distinctPeople.toString()
}

/** A query result made safe for an agent or an export: small cohorts masked and identifying columns removed. */
data class GuardedTable(
    val columns: List<String>,
    val rows: List<List<String?>>,
    val suppressedRows: Int,
    val removedColumns: List<String>,
)

sealed interface AgentQueryDecision {
    data class Allowed(
        val cells: List<AggregateCell>,
        val suppressedCount: Int,
    ) : AgentQueryDecision

    data class Refused(
        val view: String,
        val reason: String,
    ) : AgentQueryDecision
}

object AgentAggregateGuard {
    const val MIN_K_ANONYMITY: Int = 10

    /** Shown wherever a count of fewer than [MIN_K_ANONYMITY] people was withheld. */
    const val SMALL_SAMPLE: String = "<$MIN_K_ANONYMITY"

    val BlockedRowLevelViews: Set<String> = setOf(
        "recent",
        "sessions",
        "people",
        "person_events",
        "funnel_people",
    )

    /** Columns that count distinct people. A row whose smallest such count is below the threshold is masked. */
    val CohortColumns: Set<String> = setOf(
        "people",
        "users",
        "persons",
        "visitors",
        "anonymous_visitors",
        "actors",
        "active",
        "identified",
        "distinct_people",
    )

    /** Columns that name a person, a session or a device. They never leave in an agent projection or an export. */
    val IdentifyingColumns: Set<String> = setOf(
        "person",
        "person_id",
        "user_id",
        "userid",
        "anonymous_id",
        "install_id",
        "device_id",
        "session_id",
        "email",
        "phone",
        "ip",
        "props",
    )

    /** Columns that only label a row. Every other cell of a masked row becomes [SMALL_SAMPLE]. */
    val DimensionColumns: Set<String> = setOf(
        "period",
        "segment",
        "breakdown",
        "day",
        "cohort",
        "platform",
        "version",
        "build",
        "os",
        "screen",
        "event_name",
        "step",
        "from_screen",
        "to_screen",
    )

    fun isRowLevelView(view: String): Boolean =
        normalizeViewName(view) in BlockedRowLevelViews

    fun classifyView(view: String): AnalyticsViewKind =
        if (isRowLevelView(view)) AnalyticsViewKind.RowLevel else AnalyticsViewKind.Aggregate

    fun evaluateView(
        view: String,
        cells: List<AggregateCell>,
        minDistinctPeople: Int = MIN_K_ANONYMITY,
        allowedAggregateViews: Set<String>? = null,
    ): AgentQueryDecision {
        require(minDistinctPeople >= MIN_K_ANONYMITY) {
            "k-anonymity threshold must be at least $MIN_K_ANONYMITY"
        }
        val normalized = normalizeViewName(view)
        if (normalized.isEmpty()) {
            return AgentQueryDecision.Refused(
                view = "",
                reason = "View name must not be blank",
            )
        }
        if (normalized in BlockedRowLevelViews) {
            return AgentQueryDecision.Refused(
                view = normalized,
                reason = "Row-level view '$normalized' is prohibited for agent queries",
            )
        }
        if (allowedAggregateViews != null) {
            val allowedSet = allowedAggregateViews.mapTo(HashSet(), ::normalizeViewName)
            if (normalized !in allowedSet) {
                return AgentQueryDecision.Refused(
                    view = normalized,
                    reason = "Aggregate view '$normalized' is not in the permitted agent allowlist",
                )
            }
        }
        return suppressSmallCells(cells, minDistinctPeople)
    }

    /**
     * Guards a tabular result for an agent or an export. Identifying columns are removed. A row whose smallest
     * people count is below [minDistinctPeople], or unreadable, keeps only its labelling cells; every other cell
     * becomes [SMALL_SAMPLE], so neither the count nor a rate derived from it can single anyone out.
     */
    fun guardTable(
        columns: List<String>,
        rows: List<List<String?>>,
        minDistinctPeople: Int = MIN_K_ANONYMITY,
    ): GuardedTable {
        require(minDistinctPeople >= MIN_K_ANONYMITY) {
            "k-anonymity threshold must be at least $MIN_K_ANONYMITY"
        }
        val names = columns.map(::normalizeColumn)
        val kept = names.indices.filter { names[it] !in IdentifyingColumns }
        val cohorts = names.indices.filter { names[it] in CohortColumns }
        var suppressed = 0
        val guarded = rows.map { row ->
            val small = cohorts.any { index ->
                (row.getOrNull(index)?.trim()?.toLongOrNull() ?: 0L) < minDistinctPeople
            }
            if (small) suppressed += 1
            kept.map { index -> if (small && names[index] !in DimensionColumns) SMALL_SAMPLE else row.getOrNull(index) }
        }
        val removed = names.indices.filter { it !in kept }.map(columns::get)
        return GuardedTable(kept.map(columns::get), guarded, suppressed, removed)
    }

    private fun normalizeViewName(view: String): String =
        view.trim().lowercase().substringAfterLast('.')

    private fun normalizeColumn(column: String): String = column.trim().lowercase()

    private fun suppressSmallCells(
        cells: List<AggregateCell>,
        minDistinctPeople: Int,
    ): AgentQueryDecision.Allowed {
        var suppressed = 0
        val guarded = cells.map { cell ->
            if (cell.distinctPeople < minDistinctPeople) {
                suppressed += 1
                AggregateCell(
                    key = cell.key,
                    distinctPeople = 0,
                    eventCount = 0L,
                    suppressed = true,
                )
            } else {
                cell.copy(suppressed = false)
            }
        }
        return AgentQueryDecision.Allowed(cells = guarded, suppressedCount = suppressed)
    }
}
