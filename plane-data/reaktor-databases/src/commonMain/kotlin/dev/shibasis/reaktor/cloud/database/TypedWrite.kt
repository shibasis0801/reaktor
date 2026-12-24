package dev.shibasis.reaktor.cloud.database

import dev.shibasis.reaktor.core.digest.Sha256
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One write statement whose values travel only as typed parameters, one per `?` placeholder. Its text holds no literal,
 * quoted identifier, comment or separator, so every value it writes is a parameter that a digest binds.
 */
@Serializable
data class TypedStatement(val sql: String, val parameters: List<BoundQueryParameter> = emptyList()) {
    init {
        TypedStatements.refusal(sql, parameters)?.let { reason -> throw IllegalArgumentException(reason) }
    }

    override fun toString(): String = "TypedStatement(${sql.substringBefore('\n').take(PREVIEW)}, parameters redacted)"
}

/** Typed statements that run in order inside one transaction and settle as one write. */
@Serializable
data class TypedWrite(val statements: List<TypedStatement>) {
    init {
        require(statements.size in 1..MAX_STATEMENTS) { "A typed write runs 1 to $MAX_STATEMENTS statements" }
        require(bytes() <= MAX_BYTES) { "A typed write is at most 256 KiB of SQL and parameter values" }
    }

    /** The text an admission classifies and digests: every statement in order, one per line. */
    val text: String get() = statements.joinToString(SEPARATOR) { it.sql }

    /** The SHA-256 of every parameter in order: its statement, position, type and value, with nulls kept distinct. */
    val parameterDigest: String get() = Sha256.hex(canonicalParameters().encodeToByteArray())

    override fun toString(): String = "TypedWrite(${statements.size} statements, parameters redacted)"

    private fun bytes(): Int =
        statements.sumOf { statement ->
            statement.sql.encodeToByteArray().size +
                statement.parameters.sumOf { it.value?.encodeToByteArray()?.size ?: 0 }
        }

    private fun canonicalParameters(): String =
        statements.withIndex().joinToString("\n") { (index, statement) ->
            statement.parameters.joinToString(",", prefix = "$index:") { parameter ->
                val value = parameter.value ?: return@joinToString "${parameter.type.name}=null"
                "${parameter.type.name}=${value.length}:$value"
            }
        }

    companion object {
        const val MAX_STATEMENTS: Int = 512
        const val MAX_BYTES: Int = 262_144
        const val SEPARATOR: String = ";\n"
    }
}

/** Builds the parameters of a typed statement without spelling out their types at every call site. */
object Bind {
    fun text(value: String?) = BoundQueryParameter(QueryParameterType.Text, value)

    fun uuid(value: String?) = BoundQueryParameter(QueryParameterType.Uuid, value)

    fun json(value: String?) = BoundQueryParameter(QueryParameterType.Json, value)

    fun timestamp(value: String?) = BoundQueryParameter(QueryParameterType.Timestamp, value)
}

internal object TypedStatements {
    private const val CARRIES_VALUES =
        "A typed statement carries values only as parameters: no literal, quoted identifier, comment or separator"
    private const val DAY = "[0-9]{4}-[0-9]{2}-[0-9]{2}"
    private const val TIME = "[0-9]{2}:[0-9]{2}(:[0-9]{2}(\\.[0-9]{1,9})?)?"
    private val forbidden = setOf('\'', '"', '`', ';', '\\', '$')
    private val whitespace = setOf('\n', '\r', '\t')
    private val decimal = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")
    private val uuid = Regex("""[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""")
    private val date = Regex(DAY)
    private val timestamp = Regex("${DAY}T$TIME(Z|[+-][0-9]{2}:[0-9]{2})")

    fun refusal(sql: String, parameters: List<BoundQueryParameter>): String? =
        when {
            sql.isBlank() || sql != sql.trim() -> "A typed statement is one trimmed SQL statement"
            sql.any { it in forbidden || (it.isISOControl() && it !in whitespace) } -> CARRIES_VALUES
            "--" in sql || "/*" in sql -> CARRIES_VALUES
            sql.count { it == '?' } != parameters.size -> "Bind exactly one parameter per ? placeholder"
            else -> parameters.withIndex().firstNotNullOfOrNull { (index, value) -> valueRefusal(index + 1, value) }
        }

    private fun valueRefusal(position: Int, parameter: BoundQueryParameter): String? {
        val value = parameter.value ?: return null
        val valid = '\u0000' !in value && holds(parameter.type, value)
        return if (valid) null else "Parameter $position is not a valid ${parameter.type}"
    }

    private fun holds(type: QueryParameterType, value: String): Boolean =
        when (type) {
            QueryParameterType.Text -> true
            QueryParameterType.Integer -> value.toLongOrNull() != null
            QueryParameterType.Decimal -> decimal.matches(value)
            QueryParameterType.Boolean -> value == "true" || value == "false"
            QueryParameterType.Uuid -> uuid.matches(value)
            QueryParameterType.Date -> date.matches(value)
            QueryParameterType.Timestamp -> timestamp.matches(value)
            QueryParameterType.Json -> runCatching { Json.parseToJsonElement(value) }.isSuccess
        }
}

private const val PREVIEW = 60
