package dev.shibasis.reaktor.docs

internal class YamlFailure(message: String) : Exception(message)

internal sealed interface YamlNode {
    data class Mapping(val entries: Map<String, YamlNode>) : YamlNode
    data class Sequence(val items: List<YamlNode>) : YamlNode
    data class Text(val value: String, val quoted: Boolean = false) : YamlNode
    data class Whole(val value: Long) : YamlNode
    data class Decimal(val value: Double) : YamlNode
    data class Flag(val value: Boolean) : YamlNode
    data object Null : YamlNode
}

internal class FlowYamlParser(private val text: String) {
    private var pos = 0

    fun parseValue(depth: Int): YamlNode {
        skipWsAndComments()
        val node = readValue(depth)
        skipWsAndComments()
        if (pos < text.length) fail("Unexpected trailing YAML token near '${text.substring(pos).take(24)}'.")
        return node
    }

    private fun readValue(depth: Int): YamlNode {
        checkDepth(depth)
        skipWsAndComments()
        if (pos >= text.length) return YamlNode.Null
        return when (text[pos]) {
            '{' -> readMapping(depth + 1)
            '[' -> readSequence(depth + 1)
            '\'' -> YamlNode.Text(readSingleQuoted(), quoted = true)
            '"' -> YamlNode.Text(readDoubleQuoted(), quoted = true)
            '&', '*' -> fail("YAML aliases and anchors are not permitted.")
            '!' -> fail("YAML tags are not permitted.")
            else -> parsePlainScalar(readPlainToken(stopChars = ",]}:\r\n"))
        }
    }

    private fun readMapping(depth: Int): YamlNode.Mapping {
        checkDepth(depth)
        pos += 1
        val entries = linkedMapOf<String, YamlNode>()
        var done = false
        while (!done && pos < text.length) {
            skipWsAndComments()
            if (consumeChar('}')) {
                done = true
            } else {
                readMappingEntry(entries, depth)
                skipWsAndComments()
                if (consumeChar('}')) {
                    done = true
                } else if (!consumeChar(',')) {
                    fail("Expected ',' or '}' in YAML mapping.")
                }
            }
        }
        if (!done) fail("Unclosed YAML mapping '{'.")
        return YamlNode.Mapping(entries)
    }

    private fun readMappingEntry(entries: MutableMap<String, YamlNode>, depth: Int) {
        val key = readFlowKey()
        skipWsAndComments()
        if (!consumeChar(':')) fail("Expected ':' after YAML key '$key'.")
        skipWsAndComments()
        val next = text.getOrNull(pos)
        val value = if (next == ',' || next == '}') YamlNode.Null else readValue(depth)
        if (entries.containsKey(key)) fail("Duplicate YAML key '$key'.")
        entries[key] = value
    }

    private fun readSequence(depth: Int): YamlNode.Sequence {
        checkDepth(depth)
        pos += 1
        val items = mutableListOf<YamlNode>()
        var done = false
        while (!done && pos < text.length) {
            skipWsAndComments()
            if (consumeChar(']')) {
                done = true
            } else {
                items += readValue(depth)
                skipWsAndComments()
                if (consumeChar(']')) {
                    done = true
                } else if (!consumeChar(',')) {
                    fail("Expected ',' or ']' in YAML sequence.")
                }
            }
        }
        if (!done) fail("Unclosed YAML sequence '['.")
        return YamlNode.Sequence(items)
    }

    private fun readFlowKey(): String = when (val ch = text.getOrNull(pos)) {
        '\'' -> readSingleQuoted()

        '"' -> readDoubleQuoted()

        '&', '*' -> fail("YAML aliases and anchors are not permitted.")

        '!' -> fail("YAML tags are not permitted.")

        null -> fail("Unexpected end of YAML mapping.")

        else -> readPlainToken(stopChars = ":,{}\r\n[]").trim().also {
            if (it.isEmpty()) fail("Empty YAML mapping key near '$ch'.")
        }
    }

    private fun readSingleQuoted(): String {
        pos += 1
        val out = StringBuilder()
        while (pos < text.length) {
            val ch = text[pos]
            if (ch == '\'') {
                if (pos + 1 < text.length && text[pos + 1] == '\'') {
                    out.append('\'')
                    pos += 2
                } else {
                    pos += 1
                    return out.toString()
                }
            } else {
                out.append(ch)
                pos += 1
            }
        }
        fail("Unclosed single-quoted YAML string.")
    }

    private fun readDoubleQuoted(): String {
        pos += 1
        val out = StringBuilder()
        while (pos < text.length) {
            val ch = text[pos]
            if (ch == '"') {
                pos += 1
                return out.toString()
            }
            if (ch == '\\') {
                pos += 1
                if (pos >= text.length) fail("Unterminated escape in double-quoted YAML string.")
                out.append(decodeEscape())
            } else {
                out.append(ch)
                pos += 1
            }
        }
        fail("Unclosed double-quoted YAML string.")
    }

    private fun decodeEscape(): Char {
        val esc = text[pos]
        pos += 1
        return when (esc) {
            'n' -> '\n'

            'r' -> '\r'

            't' -> '\t'

            '"' -> '"'

            '\\' -> '\\'

            '/' -> '/'

            'u' -> {
                if (pos + 4 > text.length) fail("Invalid unicode escape in YAML string.")
                val code = text.substring(pos, pos + 4).toIntOrNull(16)
                    ?: fail("Invalid unicode escape in YAML string.")
                pos += 4
                code.toChar()
            }

            else -> esc
        }
    }

    private fun readPlainToken(stopChars: String): String {
        val start = pos
        while (pos < text.length && !isPlainStop(start, stopChars)) {
            pos += 1
        }
        return text.substring(start, pos).trim()
    }

    private fun isPlainStop(start: Int, stopChars: String): Boolean {
        val ch = text[pos]
        if (ch in stopChars) return true
        val prevWs = pos > start && (text[pos - 1] == ' ' || text[pos - 1] == '\t')
        return ch == '#' && prevWs
    }

    private fun skipWsAndComments() {
        while (pos < text.length) {
            val ch = text[pos]
            when {
                ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' -> pos += 1
                ch == '#' -> while (pos < text.length && text[pos] != '\n') pos += 1
                else -> return
            }
        }
    }

    private fun consumeChar(expected: Char): Boolean {
        if (pos < text.length && text[pos] == expected) {
            pos += 1
            return true
        }
        return false
    }

    private fun checkDepth(depth: Int) {
        if (depth > DocsGrammar.MAX_DEPTH) {
            fail("Frontmatter exceeds maximum nesting depth of ${DocsGrammar.MAX_DEPTH}.")
        }
    }

    private fun fail(message: String): Nothing = throw YamlFailure(message)

    companion object {
        private val IntPattern = Regex("^-?(?:0|[1-9][0-9]*)$")
        private val DecimalPattern = Regex("^-?(?:0|[1-9][0-9]*)\\.[0-9]+(?:[eE][+-]?[0-9]+)?$")
        private val NullLiterals = setOf("", "null", "~")

        fun parsePlainScalar(raw: String): YamlNode {
            val trimmed = raw.trim()
            if (trimmed in NullLiterals) return YamlNode.Null
            rejectUnsafeScalar(trimmed)
            return when {
                trimmed == "true" -> YamlNode.Flag(true)

                trimmed == "false" -> YamlNode.Flag(false)

                IntPattern.matches(trimmed) -> trimmed.toLongOrNull()?.let(YamlNode::Whole) ?: YamlNode.Text(trimmed)

                DecimalPattern.matches(trimmed) ->
                    trimmed.toDoubleOrNull()?.let(YamlNode::Decimal) ?: YamlNode.Text(trimmed)

                else -> YamlNode.Text(trimmed, quoted = false)
            }
        }

        private fun rejectUnsafeScalar(trimmed: String) {
            if (trimmed.startsWith("&") || trimmed.startsWith("*")) {
                throw YamlFailure("YAML aliases and anchors are not permitted.")
            }
            if (trimmed.startsWith("!")) throw YamlFailure("YAML tags are not permitted.")
        }
    }
}
