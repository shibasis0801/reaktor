package dev.shibasis.reaktor.cloud.database.safety

/**
 * Finds PostgreSQL statements that leave state on whichever server backend runs them.
 *
 * A transaction pooler (PgBouncer, Supavisor, Hyperdrive, port 6543) hands each transaction to any free
 * backend, so a session setting outlives its statement and reaches the next client of that backend. One
 * session-level `SET default_transaction_read_only = on` made unrelated writes on a shared backend fail until
 * the backend was reset. Transaction-scoped forms are safe in every pooling mode and pass: `SET LOCAL`,
 * `SET TRANSACTION`, `SET CONSTRAINTS`, `BEGIN READ ONLY` and `set_config(…, true)`.
 *
 * Dollar-quoted bodies (functions and `DO` blocks) are scanned as procedural code. String literals and
 * comments are data and are never scanned.
 */
object SessionSettingGuard {
    private val transactionScoped = setOf("local", "transaction", "constraints")
    private val proceduralStarts = setOf("begin", "then", "else", "loop")
    private val localFlags = setOf("true", "t", "on", "yes", "1")

    /** Why [sql] would change session state on a pooled backend, or null when it would not. */
    fun violation(sql: String): String? = scan(SqlScanner(sql).scan(), procedural = false)

    private fun scan(tokens: List<SqlToken>, procedural: Boolean): String? {
        tokens.forEachIndexed { index, token ->
            when (token) {
                is SqlToken.Body -> scan(SqlScanner(token.text).scan(), procedural = true)?.let { return it }
                is SqlToken.Word -> wordViolation(tokens, index, procedural)?.let { return it }
                else -> Unit
            }
        }
        return null
    }

    private fun wordViolation(tokens: List<SqlToken>, index: Int, procedural: Boolean): String? {
        val word = (tokens[index] as SqlToken.Word).text
        val opensCall = tokens.getOrNull(index + 1) == SqlToken.OPEN
        if (word == "set_config" && opensCall) return configViolation(tokens, index + 1)
        if (!startsStatement(tokens, index, procedural)) return null
        val next = (tokens.getOrNull(index + 1) as? SqlToken.Word)?.text
        return when (word) {
            "set" -> if (next in transactionScoped) null else "SET ${next.orEmpty().uppercase()} changes the session"
            "reset" -> "RESET changes the session"
            "discard" -> "DISCARD changes the session"
            "prepare" -> if (next == "transaction") null else "PREPARE keeps a named statement on the session"
            "listen" -> "LISTEN keeps a subscription on the session"
            else -> null
        }
    }

    private fun startsStatement(tokens: List<SqlToken>, index: Int, procedural: Boolean): Boolean {
        val previous = tokens.getOrNull(index - 1) ?: return true
        if (previous == SqlToken.SEMICOLON) return true
        return procedural && previous is SqlToken.Word && previous.text in proceduralStarts
    }

    private fun configViolation(tokens: List<SqlToken>, open: Int): String? {
        val local =
            when (val flag = arguments(tokens, open).getOrNull(2)?.singleOrNull()) {
                is SqlToken.Word -> flag.text in localFlags
                is SqlToken.Literal -> flag.text.lowercase() in localFlags
                else -> false
            }
        return if (local) null else "set_config without is_local = true changes the session"
    }

    private fun arguments(tokens: List<SqlToken>, open: Int): List<List<SqlToken>> {
        val arguments = mutableListOf<MutableList<SqlToken>>(mutableListOf())
        var depth = 0
        for (token in tokens.subList(open, tokens.size)) {
            depth += token.depthChange
            when {
                depth == 0 -> return arguments
                depth == 1 && token == SqlToken.COMMA -> arguments += mutableListOf<SqlToken>()
                depth > 1 || token != SqlToken.OPEN -> arguments.last() += token
            }
        }
        return arguments
    }
}

internal sealed interface SqlToken {
    val depthChange: Int get() = 0

    data class Word(val text: String) : SqlToken

    data class Literal(val text: String) : SqlToken

    data class Body(val text: String) : SqlToken

    data class Mark(val char: Char) : SqlToken {
        override val depthChange: Int
            get() =
                when (char) {
                    '(' -> 1
                    ')' -> -1
                    else -> 0
                }
    }

    companion object {
        val OPEN = Mark('(')
        val COMMA = Mark(',')
        val SEMICOLON = Mark(';')
    }
}

/** Splits SQL into words, literals, dollar-quoted bodies and the marks that delimit statements and arguments. */
internal class SqlScanner(private val sql: String) {
    private val tokens = mutableListOf<SqlToken>()
    private var index = 0

    fun scan(): List<SqlToken> {
        while (index < sql.length) step()
        return tokens
    }

    private fun step() {
        val current = sql[index]
        when {
            sql.startsWith("--", index) -> skipLine()
            sql.startsWith("/*", index) -> skipBlock()
            current == '\'' -> tokens += SqlToken.Literal(quoted('\'', backslashEscapes = escapeString()))
            current == '"' -> tokens += SqlToken.Word(quoted('"', backslashEscapes = false).lowercase())
            current == '$' && dollarTag() != null -> tokens += SqlToken.Body(dollarBody())
            current.isLetterOrDigit() || current == '_' -> tokens += SqlToken.Word(word())
            current in MARKS -> tokens += SqlToken.Mark(sql[index++])
            else -> index++
        }
    }

    private fun skipLine() {
        val end = sql.indexOf('\n', index)
        index = if (end < 0) sql.length else end + 1
    }

    private fun skipBlock() {
        var depth = 0
        do {
            val opens = sql.startsWith("/*", index)
            val closes = !opens && sql.startsWith("*/", index)
            depth +=
                when {
                    opens -> 1
                    closes -> -1
                    else -> 0
                }
            index += if (opens || closes) 2 else 1
        } while (index < sql.length && depth > 0)
    }

    private fun escapeString(): Boolean {
        val previous = tokens.lastOrNull() as? SqlToken.Word ?: return false
        val adjacent = index > 0 && sql[index - 1].lowercaseChar() == 'e'
        val escape = previous.text == "e" && adjacent
        if (escape) tokens.removeAt(tokens.lastIndex)
        return escape
    }

    private fun quoted(quote: Char, backslashEscapes: Boolean): String {
        val text = StringBuilder()
        index++
        while (index < sql.length) {
            val current = sql[index++]
            val escaped = backslashEscapes && current == '\\' && index < sql.length
            val doubled = current == quote && sql.getOrNull(index) == quote
            if (current == quote && !doubled) return text.toString()
            text.append(if (escaped || doubled) sql[index++] else current)
        }
        return text.toString()
    }

    private fun dollarTag(): String? {
        var end = index + 1
        while (end < sql.length && (sql[end].isLetterOrDigit() || sql[end] == '_')) end++
        if (sql.getOrNull(end) != '$') return null
        val tag = sql.substring(index + 1, end)
        return if (tag.firstOrNull()?.isDigit() == true) null else sql.substring(index, end + 1)
    }

    private fun dollarBody(): String {
        val delimiter = requireNotNull(dollarTag())
        val start = index + delimiter.length
        val end = sql.indexOf(delimiter, start)
        index = if (end < 0) sql.length else end + delimiter.length
        return if (end < 0) sql.substring(start) else sql.substring(start, end)
    }

    private fun word(): String {
        val start = index
        while (index < sql.length && (sql[index].isLetterOrDigit() || sql[index] == '_')) index++
        return sql.substring(start, index).lowercase()
    }

    private companion object {
        const val MARKS = ";(),"
    }
}
