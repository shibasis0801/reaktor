package dev.shibasis.reaktor.docs

data class ParsedHeading(
    val level: Int,
    val title: String,
    val anchor: String?,
)

data class ParsedQuoteHeader(
    val source: String,
    val locator: String?,
)

data class ParsedFence(
    val marker: String,
    val tail: String,
)

object DocsGrammar {
    val Anchor = Regex("[A-Za-z][A-Za-z0-9_.:-]{0,199}")
    val Key = Regex("[a-z][a-z0-9-]{0,39}")
    val Endpoint = Regex("[^#\\s]+#[a-z][a-z0-9-]{0,39}")
    val FenceLine = Regex("^ {0,3}(`{3,}|~{3,})")
    val QuoteHeader = Regex("^ {0,3}>[ \\t]*\\[!quote\\][ \\t]+((?:source|unit):[^\\s]+)")
    const val MAX_BYTES = 512 * 1024
    const val MAX_DEPTH = 24
    private const val MAX_ANCHOR_LENGTH = 200

    fun validAnchor(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_ANCHOR_LENGTH) return false
        val first = value[0]
        if (first !in 'A'..'Z' && first !in 'a'..'z') return false
        for (i in 1 until value.length) {
            if (!isAnchorChar(value[i])) return false
        }
        return true
    }

    fun validKey(value: String): Boolean = Key.matches(value)

    fun validEndpoint(value: String): Boolean = Endpoint.matches(value)

    fun parseQuoteHeader(line: String): ParsedQuoteHeader? {
        val match = QuoteHeader.matchAt(line, 0) ?: return null
        val tailStart = match.range.last + 1
        if (tailStart < line.length && !isSpaceOrTab(line[tailStart])) return null
        val locator = line.substring(tailStart).trim(::isSpaceOrTab).ifEmpty { null }
        return ParsedQuoteHeader(match.groupValues[1], locator)
    }

    fun parseFence(line: String): ParsedFence? {
        val match = FenceLine.matchAt(line, 0) ?: return null
        return ParsedFence(match.groupValues[1], line.substring(match.range.last + 1))
    }

    fun parseHeading(line: String): ParsedHeading? {
        val indentEnd = skipLeadingSpaces(line)
        val hashes = countHeadingHashes(line, indentEnd)
        if (hashes !in 1..6) return null
        val afterHashes = indentEnd + hashes
        if (afterHashes >= line.length || !isSpaceOrTab(line[afterHashes])) return null
        val titleStart = skipSpacesAndTabs(line, afterHashes)
        val end = stripClosingHashes(line, titleStart, trimTrailingSpaces(line, titleStart, line.length))
        if (end <= titleStart) return null
        return splitHeadingAnchor(line, hashes, titleStart, end)
    }

    private fun skipLeadingSpaces(line: String): Int {
        var pos = 0
        while (pos < line.length && pos < 3 && line[pos] == ' ') pos += 1
        return pos
    }

    private fun countHeadingHashes(line: String, start: Int): Int {
        var hashes = 0
        while (start + hashes < line.length && hashes < 7 && line[start + hashes] == '#') hashes += 1
        return hashes
    }

    private fun skipSpacesAndTabs(line: String, start: Int): Int {
        var pos = start
        while (pos < line.length && isSpaceOrTab(line[pos])) pos += 1
        return pos
    }

    private fun splitHeadingAnchor(line: String, level: Int, start: Int, end: Int): ParsedHeading {
        val anchorStart = findTrailingAnchorStart(line, start, end)
        if (anchorStart >= 0) {
            val anchor = line.substring(anchorStart + 2, end - 1)
            val titleEnd = trimTrailingSpaces(line, start, anchorStart)
            return ParsedHeading(level, line.substring(start, titleEnd), anchor)
        }
        return ParsedHeading(level, line.substring(start, end), anchor = null)
    }

    private fun findTrailingAnchorStart(line: String, start: Int, end: Int): Int {
        if (end - start < 4 || line[end - 1] != '}') return -1
        val minBrace = maxOf(start + 1, end - MAX_ANCHOR_LENGTH - 3)
        var i = end - 2
        while (i >= minBrace) {
            if (line[i] == '{') {
                val hasHash = i + 1 < end - 1 && line[i + 1] == '#'
                val hasSep = isSpaceOrTab(line[i - 1])
                if (hasHash && hasSep && validAnchor(line.substring(i + 2, end - 1))) return i
                return -1
            }
            i -= 1
        }
        return -1
    }

    private fun stripClosingHashes(line: String, start: Int, end: Int): Int {
        if (end <= start || line[end - 1] != '#') return end
        var hashStart = end
        while (hashStart > start && line[hashStart - 1] == '#') hashStart -= 1
        val precededBySep = hashStart == start || isSpaceOrTab(line[hashStart - 1])
        return if (precededBySep) trimTrailingSpaces(line, start, hashStart) else end
    }

    private fun trimTrailingSpaces(line: String, start: Int, end: Int): Int {
        var cur = end
        while (cur > start && isSpaceOrTab(line[cur - 1])) cur -= 1
        return cur
    }

    private fun isSpaceOrTab(ch: Char): Boolean = ch == ' ' || ch == '\t'

    private fun isAnchorChar(ch: Char): Boolean = when (ch) {
        in 'A'..'Z', in 'a'..'z', in '0'..'9', '_', '.', ':', '-' -> true
        else -> false
    }
}

enum class DocsProfile {
    Site,
    PlanDag,
}

enum class ProblemSeverity {
    Error,
    Warning,
}

data class DocsProblem(
    val path: String,
    val message: String,
    val severity: ProblemSeverity = ProblemSeverity.Error,
)

data class Read<T>(
    val value: T?,
    val problems: List<DocsProblem> = emptyList(),
) {
    val errors: List<DocsProblem>
        get() = problems.filter { it.severity == ProblemSeverity.Error }

    val warnings: List<DocsProblem>
        get() = problems.filter { it.severity == ProblemSeverity.Warning }

    val ok: Boolean
        get() = value != null && errors.isEmpty()
}
