package dev.shibasis.reaktor.cloud.database

object SqlReadStatement {
    private val forbiddenWords = setOf(
        "alter", "analyze", "attach", "begin", "call", "commit", "copy", "create", "delete",
        "detach", "do", "drop", "execute", "grant", "insert", "into", "lock", "merge", "pragma",
        "reindex", "release", "replace", "reset", "revoke", "rollback", "savepoint", "set", "truncate",
        "update", "upsert", "vacuum",
    )
    private val forbiddenFunctions = setOf(
        "dblink", "dblink_connect", "dblink_exec", "lo_export", "lo_get", "lo_import", "nextval",
        "pg_advisory_lock", "pg_advisory_lock_shared", "pg_cancel_backend",
        "pg_create_logical_replication_slot", "pg_ls_dir", "pg_read_binary_file", "pg_read_file",
        "pg_reload_conf", "pg_sleep", "pg_stat_file", "pg_terminate_backend",
        "readfile", "set_config", "setval", "writefile",
    )

    fun normalize(value: String, readOnlyTransaction: Boolean = false): String {
        require(value.isNotBlank()) { "Enter a read query" }
        require('\u0000' !in value) { "Query text cannot contain a NUL byte" }
        require(value.encodeToByteArray().size <= 262_144) { "Query exceeds the 256 KiB limit" }
        val output = StringBuilder(value.length)
        val words = mutableListOf<String>()
        val wordEnds = mutableListOf<Int>()
        val quotedIdentifiers = mutableListOf<String>()
        val word = StringBuilder()
        val quotedWord = StringBuilder()
        var index = 0
        var state = LexicalState.Normal
        var dollarDelimiter: String? = null
        var blockDepth = 0
        val normalSemicolons = mutableListOf<Int>()

        fun finishWord() {
            if (word.isNotEmpty()) {
                words += word.toString().lowercase()
                wordEnds += output.length
                word.clear()
            }
        }

        while (index < value.length) {
            val current = value[index]
            when (state) {
                LexicalState.Normal -> when {
                    current == '-' && value.getOrNull(index + 1) == '-' -> {
                        finishWord()
                        output.append(' ')
                        state = LexicalState.LineComment
                        index += 2
                        continue
                    }
                    current == '/' && value.getOrNull(index + 1) == '*' -> {
                        finishWord()
                        output.append(' ')
                        state = LexicalState.BlockComment
                        blockDepth = 1
                        index += 2
                        continue
                    }
                    current == '\'' -> {
                        val isEscapeLiteral = word.length == 1 && (word[0] == 'e' || word[0] == 'E')
                        finishWord()
                        output.append(current)
                        state = if (isEscapeLiteral) LexicalState.EscapeSingleQuote else LexicalState.SingleQuote
                    }
                    current == '"' -> {
                        require(!(output.endsWith("U&", ignoreCase = true))) {
                            "Unicode escaped identifiers are not allowed"
                        }
                        finishWord()
                        quotedWord.clear()
                        output.append(current)
                        state = LexicalState.DoubleQuote
                    }
                    current == '`' -> {
                        finishWord()
                        quotedWord.clear()
                        output.append(current)
                        state = LexicalState.BacktickQuote
                    }
                    current == '$' -> {
                        val delimiter = dollarDelimiterAt(value, index)
                        if (delimiter != null) {
                            finishWord()
                            output.append(delimiter)
                            dollarDelimiter = delimiter
                            state = LexicalState.DollarQuote
                            index += delimiter.length
                            continue
                        }
                        output.append(current)
                    }
                    current == '\\' -> error("Database client meta-commands are not allowed")
                    current == ';' -> {
                        finishWord()
                        normalSemicolons += output.length
                        output.append(current)
                    }
                    current.isLetterOrDigit() || current == '_' -> {
                        word.append(current)
                        output.append(current)
                    }
                    else -> {
                        finishWord()
                        output.append(current)
                    }
                }
                LexicalState.LineComment -> if (current == '\n') {
                    output.append('\n')
                    state = LexicalState.Normal
                }
                LexicalState.BlockComment -> when {
                    current == '/' && value.getOrNull(index + 1) == '*' -> {
                        blockDepth++
                        index++
                    }
                    current == '*' && value.getOrNull(index + 1) == '/' -> {
                        blockDepth--
                        index++
                        if (blockDepth == 0) state = LexicalState.Normal
                    }
                }
                LexicalState.SingleQuote -> {
                    output.append(current)
                    if (current == '\'' && value.getOrNull(index + 1) == '\'') {
                        output.append('\'')
                        index++
                    } else if (current == '\'') {
                        state = LexicalState.Normal
                    }
                }
                LexicalState.EscapeSingleQuote -> {
                    output.append(current)
                    if (current == '\\') {
                        if (index + 1 < value.length) {
                            output.append(value[index + 1])
                            index++
                        }
                    } else if (current == '\'' && value.getOrNull(index + 1) == '\'') {
                        output.append('\'')
                        index++
                    } else if (current == '\'') {
                        state = LexicalState.Normal
                    }
                }
                LexicalState.DoubleQuote -> {
                    output.append(current)
                    if (current == '"' && value.getOrNull(index + 1) == '"') {
                        output.append('"')
                        quotedWord.append('"')
                        index++
                    } else if (current == '"') {
                        if (quotedWord.isNotEmpty()) {
                            quotedIdentifiers += quotedWord.toString().lowercase()
                            quotedWord.clear()
                        }
                        state = LexicalState.Normal
                    } else {
                        quotedWord.append(current)
                    }
                }
                LexicalState.BacktickQuote -> {
                    output.append(current)
                    if (current == '`' && value.getOrNull(index + 1) == '`') {
                        output.append('`')
                        quotedWord.append('`')
                        index++
                    } else if (current == '`') {
                        if (quotedWord.isNotEmpty()) {
                            quotedIdentifiers += quotedWord.toString().lowercase()
                            quotedWord.clear()
                        }
                        state = LexicalState.Normal
                    } else {
                        quotedWord.append(current)
                    }
                }
                LexicalState.DollarQuote -> {
                    val delimiter = checkNotNull(dollarDelimiter)
                    if (value.startsWith(delimiter, index)) {
                        output.append(delimiter)
                        index += delimiter.length
                        state = LexicalState.Normal
                        dollarDelimiter = null
                        continue
                    }
                    output.append(current)
                }
            }
            index++
        }
        finishWord()
        require(state == LexicalState.Normal || state == LexicalState.LineComment) {
            "Query contains an unterminated quote or block comment"
        }
        val rawStatement = output.toString()
        require(normalSemicolons.size <= 1 && (
            normalSemicolons.isEmpty() || rawStatement.substring(normalSemicolons.single() + 1).isBlank()
        )) {
            "Database Studio executes exactly one statement"
        }
        val statement = normalSemicolons.singleOrNull()
            ?.let { offset -> rawStatement.removeRange(offset, offset + 1) }
            ?.trim()
            ?: rawStatement.trim()
        require(statement.isNotBlank()) { "Enter a read query" }
        require(words.firstOrNull() in setOf("select", "with", "values")) {
            "Database Studio accepts only SELECT, WITH, or VALUES queries"
        }
        val forbidden = quotedIdentifiers.firstOrNull { it in forbiddenFunctions }
            ?: words.withIndex().firstOrNull { (index, word) ->
                word in forbiddenFunctions || !readOnlyTransaction && word in forbiddenWords && run {
                    var next = wordEnds[index]
                    while (rawStatement.getOrNull(next)?.isWhitespace() == true) next++
                    rawStatement.getOrNull(next) != '('
                }
            }?.value
        require(forbidden == null) { "Read query contains forbidden operation '$forbidden'" }
        require(!("for" in words && ("share" in words || "key" in words))) {
            "Locking SELECT clauses are not allowed"
        }
        return statement
    }

    private fun dollarDelimiterAt(value: String, start: Int): String? {
        var index = start + 1
        while (index < value.length && (value[index].isLetterOrDigit() || value[index] == '_')) index++
        if (value.getOrNull(index) != '$') return null
        val tag = value.substring(start + 1, index)
        if (tag.isNotEmpty() && (tag.first().isDigit() || tag.any { !it.isLetterOrDigit() && it != '_' })) return null
        return value.substring(start, index + 1)
    }

    private enum class LexicalState {
        Normal, LineComment, BlockComment, SingleQuote, EscapeSingleQuote, DoubleQuote, BacktickQuote, DollarQuote,
    }
}
