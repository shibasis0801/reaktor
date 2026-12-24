package dev.shibasis.dependeasy.model.migrations

import dev.shibasis.dependeasy.model.Contract
import dev.shibasis.dependeasy.model.MigrationPhase
import dev.shibasis.dependeasy.model.Postgres
import kotlinx.serialization.Serializable

@Serializable
data class MigrationClassification(
    val phase: MigrationPhase,
    val destructiveReasons: List<String> = emptyList(),
    val deletesUserData: Boolean = false,
)

/**
 * Static expand/contract classifier for SQL migrations (Postgres, D1, ClickHouse).
 * Rejects destructive DDL/DML inside Expand migrations so older live code remains safe during rung 4/5.
 */
object MigrationSqlClassifier {
    private val DropPattern = Regex("""\bDROP\s+(TABLE|COLUMN|INDEX|VIEW|MATERIALIZED\s+VIEW|CONSTRAINT|FUNCTION|TRIGGER|TYPE)\b""", RegexOption.IGNORE_CASE)
    private val AlterColumnTypePattern = Regex("""\bALTER\s+COLUMN\s+\S+\s+(SET\s+DATA\s+)?TYPE\b""", RegexOption.IGNORE_CASE)
    private val RenamePattern = Regex("""\bRENAME\s+(TO|COLUMN)\b""", RegexOption.IGNORE_CASE)
    private val TruncatePattern = Regex("""\bTRUNCATE\b""", RegexOption.IGNORE_CASE)
    private val DeleteFromPattern = Regex("""\bDELETE\s+FROM\b""", RegexOption.IGNORE_CASE)
    private val AddNotNullWithoutDefaultPattern = Regex("""\bADD\s+(COLUMN\s+)?(?!CONSTRAINT\b)\S+\s+[^;,\n]*\bNOT\s+NULL\b(?![^;,\n]*\bDEFAULT\b)""", RegexOption.IGNORE_CASE)
    private val SetNotNullPattern = Regex("""\bALTER\s+COLUMN\s+\S+\s+SET\s+NOT\s+NULL\b""", RegexOption.IGNORE_CASE)

    fun classify(sql: String): MigrationClassification {
        val stripped = stripComments(sql)
        val reasons = mutableListOf<String>()
        var deletesData = false
        DropPattern.findAll(stripped).forEach { reasons += "destructive DDL: ${it.value.replace(Regex("\\s+"), " ")}" }
        AlterColumnTypePattern.findAll(stripped).forEach { reasons += "type change: ${it.value.replace(Regex("\\s+"), " ")}" }
        RenamePattern.findAll(stripped).forEach { reasons += "breaking rename: ${it.value.replace(Regex("\\s+"), " ")}" }
        if (TruncatePattern.containsMatchIn(stripped)) {
            reasons += "destructive data truncation: TRUNCATE"
            deletesData = true
        }
        if (DeleteFromPattern.containsMatchIn(stripped)) {
            reasons += "row deletion: DELETE FROM"
            deletesData = true
        }
        if (AddNotNullWithoutDefaultPattern.containsMatchIn(stripped)) {
            reasons += "non-nullable column without DEFAULT breaks older writers"
        }
        if (SetNotNullPattern.containsMatchIn(stripped)) {
            reasons += "SET NOT NULL breaks older writers"
        }
        val phase = if (reasons.isEmpty()) MigrationPhase.Expand else MigrationPhase.Contract
        return MigrationClassification(phase, reasons.distinct(), deletesData)
    }

    fun requirePhase(sql: String, declared: MigrationPhase): MigrationClassification {
        val observed = classify(sql)
        require(declared != MigrationPhase.Expand || observed.phase == MigrationPhase.Expand) {
            "Migration declared as Expand contains Contract operations: ${observed.destructiveReasons.joinToString("; ")}"
        }
        return observed
    }

    private fun stripComments(sql: String): String = sql
        .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        .replace(Regex("""--[^\n]*"""), " ")
}
