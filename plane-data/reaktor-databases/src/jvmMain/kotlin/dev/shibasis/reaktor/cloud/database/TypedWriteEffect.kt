package dev.shibasis.reaktor.cloud.database

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

/** What a typed write did: the rows its last row-returning statement produced, the rows it changed and its warnings. */
data class TypedWriteEffect(
    val columns: List<QueryColumn> = emptyList(),
    val rows: List<List<JsonElement>> = emptyList(),
    val affected: Long = 0,
    val statements: Int = 0,
    val warnings: List<String> = emptyList(),
)

/**
 * Runs this write on [connection] inside the caller's open transaction: each statement is prepared, its parameters are
 * bound by type, and it executes in order. It never commits or rolls back. The caller owns the transaction, so a
 * failure part-way leaves nothing applied once the caller rolls back.
 */
fun TypedWrite.executeOn(connection: Connection, maxRows: Int, timeoutSeconds: Int): TypedWriteEffect {
    require(!connection.autoCommit) { "A typed write runs inside the caller's transaction" }
    return statements.fold(TypedWriteEffect()) { effect, statement ->
        connection.prepareStatement(statement.sql).use { prepared ->
            JdbcQueryParameters.bind(prepared, statement.parameters)
            prepared.queryTimeout = timeoutSeconds
            prepared.maxRows = maxRows + 1
            effect.after(prepared, maxRows)
        }
    }
}

private fun TypedWriteEffect.after(prepared: PreparedStatement, maxRows: Int): TypedWriteEffect {
    val returnedRows = prepared.execute()
    val raised = generateSequence(prepared.warnings) { it.nextWarning }.take(MAX_WARNINGS)
    val warnings = (warnings + raised.map { "${it.sqlState}: ${it.message}" }).take(MAX_WARNINGS)
    if (!returnedRows) {
        val changed = prepared.largeUpdateCount.coerceAtLeast(0)
        return copy(affected = affected + changed, statements = statements + 1, warnings = warnings)
    }
    return prepared.resultSet.use { set ->
        val meta = set.metaData
        val columns = (1..meta.columnCount).map { QueryColumn(meta.getColumnLabel(it), meta.getColumnTypeName(it)) }
        val rows = set.rows(columns.size, maxRows)
        copy(columns = columns, rows = rows, statements = statements + 1, warnings = warnings)
    }
}

/** Reads one row past [maxRows], so a caller can tell a full result from a truncated one. */
private fun ResultSet.rows(width: Int, maxRows: Int): List<List<JsonElement>> {
    val rows = mutableListOf<List<JsonElement>>()
    while (rows.size <= maxRows && next()) rows += (1..width).map { cell(it) }
    return rows
}

private fun ResultSet.cell(index: Int): JsonElement = getString(index)?.let(::JsonPrimitive) ?: JsonNull

private const val MAX_WARNINGS = 32
