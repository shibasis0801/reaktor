package dev.shibasis.reaktor.docs

internal class QuoteTracker {
    var inSingle = false
        private set
    var inDouble = false
        private set
    private var atTokenStart = true

    val inside: Boolean
        get() = inSingle || inDouble

    fun onNewline() {
        if (!inside) atTokenStart = true
    }

    fun advance(text: String, idx: Int): Int {
        val ch = text[idx]
        if (inSingle) return stepSingle(text, idx, ch)
        if (inDouble) return stepDouble(idx, ch)
        return stepOutside(text, idx, ch)
    }

    private fun stepSingle(text: String, idx: Int, ch: Char): Int {
        if (ch == '\'') {
            if (idx + 1 < text.length && text[idx + 1] == '\'') return idx + 2
            inSingle = false
            atTokenStart = false
        }
        return idx + 1
    }

    private fun stepDouble(idx: Int, ch: Char): Int {
        if (ch == '\\') return idx + 2
        if (ch == '"') {
            inDouble = false
            atTokenStart = false
        }
        return idx + 1
    }

    private fun stepOutside(text: String, idx: Int, ch: Char): Int {
        if (atTokenStart && ch == '\'') {
            inSingle = true
            atTokenStart = false
            return idx + 1
        }
        if (atTokenStart && ch == '"') {
            inDouble = true
            atTokenStart = false
            return idx + 1
        }
        updateTokenStart(text, idx, ch)
        return idx + 1
    }

    private fun updateTokenStart(text: String, idx: Int, ch: Char) {
        if (ch == ' ' || ch == '\t') return
        if (ch in ResetTokenChars) {
            atTokenStart = true
            return
        }
        val nextChar = text.getOrNull(idx + 1)
        val nextWs = nextChar == null || nextChar in WhitespaceChars
        val isColonSep = ch == ':' && (nextWs || nextChar in TokenOpeners)
        val isDashSep = atTokenStart && ch == '-' && nextWs
        atTokenStart = isColonSep || isDashSep
    }

    companion object {
        private val ResetTokenChars = setOf('\n', '\r', '[', '{', ',')
        private val WhitespaceChars = setOf(' ', '\t', '\n', '\r')
        private val TokenOpeners = setOf('\'', '"', '[', '{')
    }
}

internal class FlowBalanceTracker {
    private val tracker = QuoteTracker()
    private var balance = 0

    val isBalanced: Boolean
        get() = !tracker.inside && balance <= 0

    fun feedLine(line: String) {
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (!tracker.inside) {
                val prevWs = i == 0 || line[i - 1] == ' ' || line[i - 1] == '\t'
                if (ch == '#' && prevWs) break
                balance += bracketDelta(ch)
            }
            i = tracker.advance(line, i)
        }
        tracker.onNewline()
    }

    private fun bracketDelta(ch: Char): Int = when (ch) {
        '{', '[' -> 1
        '}', ']' -> -1
        else -> 0
    }
}

internal object YamlScan {
    fun indentOf(line: String): Int {
        var count = 0
        while (count < line.length && line[count] == ' ') count += 1
        return count
    }

    fun isSequenceLine(content: String): Boolean =
        content == "-" || content.startsWith("- ") || content.startsWith("-\t")

    fun stripComment(line: String): String {
        val cut = findOutsideQuotes(line) { text, idx ->
            text[idx] == '#' && (idx == 0 || text[idx - 1] == ' ' || text[idx - 1] == '\t')
        }
        return if (cut >= 0) line.substring(0, cut).trimEnd() else line.trimEnd()
    }

    fun findMappingColon(text: String): Int = findOutsideQuotes(text) { str, idx ->
        str[idx] == ':' && (idx + 1 == str.length || str[idx + 1] == ' ' || str[idx + 1] == '\t')
    }

    fun findClosingBracket(text: String, openIdx: Int): Int {
        if (openIdx < 0) return -1
        val tracker = QuoteTracker()
        var depth = 0
        var i = openIdx
        while (i < text.length) {
            val ch = text[i]
            val delta = if (tracker.inside) 0 else squareDelta(ch)
            depth += delta
            if (delta < 0 && depth == 0) return i
            i = tracker.advance(text, i)
        }
        return -1
    }

    fun rejectUnsafePrefix(trimmed: String) {
        if (trimmed.startsWith("&") || trimmed.startsWith("*")) {
            throw YamlFailure("YAML aliases and anchors are not permitted.")
        }
        if (trimmed.startsWith("!")) throw YamlFailure("YAML tags are not permitted.")
    }

    fun checkDepth(depth: Int) {
        if (depth > DocsGrammar.MAX_DEPTH) {
            throw YamlFailure("Frontmatter exceeds maximum nesting depth of ${DocsGrammar.MAX_DEPTH}.")
        }
    }

    fun fail(message: String): Nothing = throw YamlFailure(message)

    private fun squareDelta(ch: Char): Int = when (ch) {
        '[' -> 1
        ']' -> -1
        else -> 0
    }

    private fun findOutsideQuotes(text: String, predicate: (String, Int) -> Boolean): Int {
        val tracker = QuoteTracker()
        var i = 0
        while (i < text.length) {
            if (!tracker.inside && predicate(text, i)) return i
            i = tracker.advance(text, i)
        }
        return -1
    }
}
