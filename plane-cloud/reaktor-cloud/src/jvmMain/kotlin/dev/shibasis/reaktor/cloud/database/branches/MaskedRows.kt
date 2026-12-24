package dev.shibasis.reaktor.cloud.database.branches

import dev.shibasis.reaktor.cloud.database.safety.CopyOnWriteBranchScope
import dev.shibasis.reaktor.cloud.database.safety.StoreRef
import java.util.UUID

/** Source column names can contain literals. Only positional columns cross into the rehearsal. */
class Snapshot(val width: Int, val rows: List<List<String?>>)

/** Stable branch-local row numbers survive deletions. A null replacement deletes a row. */
class RowChange(val row: Int, val replacement: List<String?>?)

/** A single-use local ticket. No connection, values, SQL or production admission can be recovered from it. */
class RowPlan internal constructor(
    val target: StoreRef,
    val scope: CopyOnWriteBranchScope,
    val row: Int,
    val createdAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val digest: String,
)

internal class MaskedRows(snapshot: Snapshot) {
    private val width = snapshot.width
    private val base = mutableMapOf<Int, List<String?>>()
    private val overlay = mutableMapOf<Int, List<String?>?>()
    private var pending: Pair<RowPlan, List<String?>?>? = null

    init {
        require(width in 1..MAX_COLUMNS && snapshot.rows.size <= MAX_ROWS)
        val tokens = mutableMapOf<String, String>()
        snapshot.rows.forEachIndexed { index, cells -> base[index] = mask(cells, tokens) }
    }

    private fun mask(cells: List<String?>, tokens: MutableMap<String, String>): List<String?> {
        require(cells.size == width) { "Snapshot row width changed" }
        return cells.map { value ->
            value?.let { tokens.getOrPut(it) { UUID.randomUUID().toString() } }
        }
    }

    private fun current(row: Int): List<String?>? = if (row in overlay) overlay[row] else base[row]

    fun read(): Map<Int, List<String?>> = buildMap {
        for (row in base.keys + overlay.keys) {
            current(row)?.let { put(row, it.toList()) }
        }
    }

    /** Edits use their own token dictionary so guesses cannot reveal source values. */
    fun prepare(change: RowChange): List<String?>? {
        require(change.row in 0..<MAX_ROWS)
        return change.replacement?.let { mask(it, mutableMapOf()) }
    }

    /** A new preview supersedes the preceding preview. */
    fun stage(plan: RowPlan, replacement: List<String?>?) {
        require(replacement != null || current(plan.row) != null) { "No row to delete" }
        pending = plan to replacement
    }

    fun commit(plan: RowPlan) {
        val staged = checkNotNull(pending) { "Re-plan this change" }
        check(staged.first === plan) { "Plan belongs to another branch or was superseded" }
        overlay[plan.row] = staged.second
        pending = null
    }

    fun destroy() {
        pending = null
        overlay.clear()
        base.clear()
        check(empty)
    }

    val empty: Boolean get() = pending == null && overlay.isEmpty() && base.isEmpty()

    private companion object {
        const val MAX_ROWS = 500
        const val MAX_COLUMNS = 256
    }
}
