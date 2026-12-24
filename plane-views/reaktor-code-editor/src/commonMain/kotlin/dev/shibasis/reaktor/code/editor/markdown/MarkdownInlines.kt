package dev.shibasis.reaktor.code.editor.markdown

enum class MarkdownMark { Code, Link, Emphasis, Escape }

object MarkdownInlines {
    fun parse(text: String): List<MarkdownInline> {
        val lines = text.split('\n')
        return lines.flatMapIndexed { index, line ->
            val parsed = InlineScan(line, 0, null).read()
            if (index == 0) parsed else listOf(MarkdownInline.Break) + parsed
        }
    }

    fun marks(line: String, from: Int, emit: (Int, Int, MarkdownMark) -> Unit) {
        val marks = mutableListOf<Mark>()
        InlineScan(line, from, marks).read()
        marks.sortedWith(compareBy<Mark> { it.start }.thenByDescending { it.end })
            .forEach { emit(it.start, it.end, it.kind) }
    }
}

private class Mark(val start: Int, val end: Int, val kind: MarkdownMark)

private const val MaxRuns = 512
private const val MaxSpan = 2048
private const val Punctuation = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
private const val Trailing = "?!.,:*_~'\""
private const val Openers = "(*_~\"'"
private val BarePrefixes = listOf("https://", "http://", "file://", "www.")
private val UriAutolink = Regex("[A-Za-z][A-Za-z0-9+.-]{1,31}:[^<>\\s]*")
private val EmailAutolink = Regex(
    "[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?" +
        "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*",
)
private val Entities = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to Char(0xA0).toString(),
    "copy" to "©", "reg" to "®", "trade" to "™", "mdash" to "—", "ndash" to "–", "hellip" to "…", "middot" to "·",
    "larr" to "←", "rarr" to "→", "times" to "×", "laquo" to "«", "raquo" to "»",
)
private val PunctuationCategories = setOf(
    CharCategory.CONNECTOR_PUNCTUATION, CharCategory.DASH_PUNCTUATION, CharCategory.START_PUNCTUATION,
    CharCategory.END_PUNCTUATION, CharCategory.INITIAL_QUOTE_PUNCTUATION, CharCategory.FINAL_QUOTE_PUNCTUATION,
    CharCategory.OTHER_PUNCTUATION, CharCategory.MATH_SYMBOL, CharCategory.CURRENCY_SYMBOL,
    CharCategory.MODIFIER_SYMBOL, CharCategory.OTHER_SYMBOL,
)

private fun blank(char: Char?): Boolean = char == null || char.isWhitespace()

private fun punct(char: Char?): Boolean =
    char != null && (char in Punctuation || char.category in PunctuationCategories)

private sealed interface Piece

private class Leaf(val node: MarkdownInline) : Piece

private class Run(
    val char: Char,
    var count: Int,
    val length: Int,
    val open: Boolean,
    val close: Boolean,
    var start: Int,
    var end: Int,
) : Piece

private class InlineScan(private val line: String, private val from: Int, private val marks: MutableList<Mark>?) {
    private val pieces = ArrayList<Piece>()
    private val text = StringBuilder()
    private var runs = 0
    private val ticks: Map<Int, List<Int>> by lazy(LazyThreadSafetyMode.NONE) { backticks() }

    fun read(): List<MarkdownInline> {
        var index = from
        while (index < line.length) index = step(index)
        flush()
        emphasis()
        return settle(pieces)
    }

    private fun step(index: Int): Int = when (line[index]) {
        '\\' -> escape(index)
        '`' -> code(index)
        '*', '_' -> delimiter(index, line[index])
        '~' -> tilde(index)
        '[' -> link(index, index)
        '!' -> if (line.getOrNull(index + 1) == '[') link(index, index + 1) else literal(index, index + 1)
        '<' -> autolink(index)
        '&' -> entity(index)
        'h', 'H', 'f', 'F', 'w', 'W' -> bare(index)
        else -> literal(index, index + 1)
    }

    private fun literal(start: Int, end: Int): Int {
        text.appendRange(line, start, end)
        return end
    }

    private fun flush() {
        if (text.isEmpty()) return
        pieces += Leaf(MarkdownInline.Text(text.toString()))
        text.clear()
    }

    private fun mark(start: Int, end: Int, kind: MarkdownMark) {
        marks?.add(Mark(start, end, kind))
    }

    private fun before(index: Int): Char? = if (index > from) line[index - 1] else null

    private fun span(index: Int, char: Char): Int {
        var end = index
        while (end < line.length && line[end] == char) end++
        return end - index
    }

    private fun escape(index: Int): Int {
        val next = line.getOrNull(index + 1)
        if (next == null || next !in Punctuation) return literal(index, index + 1)
        mark(index, index + 2, MarkdownMark.Escape)
        text.append(next)
        return index + 2
    }

    private fun backticks(): Map<Int, List<Int>> {
        val found = HashMap<Int, MutableList<Int>>()
        var index = from
        while (index < line.length) {
            if (line[index] == '`') {
                val width = span(index, '`')
                found.getOrPut(width) { mutableListOf() } += index
                index += width
            } else {
                index++
            }
        }
        return found
    }

    private fun closingTicks(after: Int, width: Int): Int? = ticks[width]?.let { starts ->
        val found = starts.binarySearch(after)
        starts.getOrNull(if (found >= 0) found else -found - 1)
    }

    private fun pastCode(index: Int): Int {
        val width = span(index, '`')
        return (closingTicks(index + width, width) ?: index) + width
    }

    private fun code(index: Int): Int {
        val width = span(index, '`')
        val close = closingTicks(index + width, width) ?: return literal(index, index + width)
        flush()
        val body = line.substring(index + width, close)
        val padded = body.length >= 2 && body.first() == ' ' && body.last() == ' ' && body.isNotBlank()
        pieces += Leaf(MarkdownInline.Code(if (padded) body.substring(1, body.length - 1) else body))
        mark(index, close + width, MarkdownMark.Code)
        return close + width
    }

    private fun delimiter(index: Int, char: Char): Int {
        val width = span(index, char)
        val before = before(index)
        val after = line.getOrNull(index + width)
        val left = !blank(after) && (!punct(after) || blank(before) || punct(before))
        val right = !blank(before) && (!punct(before) || blank(after) || punct(after))
        val open = left && (char == '*' || !right || punct(before))
        val close = right && (char == '*' || !left || punct(after))
        return run(index, width, char, open, close)
    }

    private fun tilde(index: Int): Int {
        val width = span(index, '~')
        if (width != 2) return literal(index, index + width)
        val before = before(index)
        val after = line.getOrNull(index + width)
        val left = !blank(after) && (!punct(after) || blank(before) || punct(before))
        val right = !blank(before) && (!punct(before) || blank(after) || punct(after))
        return run(index, width, '~', left, right)
    }

    private fun run(index: Int, width: Int, char: Char, open: Boolean, close: Boolean): Int {
        if (!open && !close || ++runs > MaxRuns) return literal(index, index + width)
        flush()
        pieces += Run(char, width, width, open, close, index, index + width)
        return index + width
    }

    private fun link(start: Int, bracket: Int): Int {
        val close = closingBracket(bracket) ?: return literal(start, bracket + 1)
        if (line.getOrNull(close + 1) != '(') return literal(start, bracket + 1)
        val (destination, end) = destination(close + 2) ?: return literal(start, bracket + 1)
        val target = MarkdownLink(destination.trim())
        val label = MarkdownInlines.parse(line.substring(bracket + 1, close))
        flush()
        when {
            target.opens -> {
                pieces += Leaf(MarkdownInline.Link(target, label))
                mark(start, end, MarkdownMark.Link)
            }
            target.kind == MarkdownLinkKind.Fragment -> label.forEach { pieces += Leaf(it) }
            else -> pieces += Leaf(MarkdownInline.Text(line.substring(start, end)))
        }
        return end
    }

    private fun closingBracket(open: Int): Int? {
        var depth = 0
        var index = open
        val limit = minOf(line.length, open + MaxSpan)
        while (index < limit) {
            when (line[index]) {
                '\\' -> index++
                '`' -> index = pastCode(index) - 1
                '[' -> depth++
                ']' -> if (--depth == 0) return index
            }
            index++
        }
        return null
    }

    private fun destination(at: Int): Pair<String, Int>? {
        var index = spaces(at)
        val target = StringBuilder()
        if (line.getOrNull(index) == '<') {
            index++
            while (index < line.length && line[index] != '>') {
                if (line[index] == '<') return null
                if (line[index] == '\\' && line.getOrNull(index + 1)?.let { it in Punctuation } == true) index++
                target.append(line[index++])
            }
            if (index >= line.length) return null
            index++
        } else {
            index = raw(index, target) ?: return null
        }
        index = spaces(title(spaces(index)) ?: return null)
        return if (line.getOrNull(index) == ')') target.toString() to index + 1 else null
    }

    private fun raw(at: Int, target: StringBuilder): Int? {
        var index = at
        var depth = 0
        val limit = minOf(line.length, at + MaxSpan)
        while (index < limit && !line[index].isWhitespace()) {
            val char = line[index]
            if (char == ')' && depth == 0) break
            if (char == '\\' && line.getOrNull(index + 1)?.let { it in Punctuation } == true) {
                target.append(line[index + 1])
                index += 2
                continue
            }
            if (char == '(') depth++
            if (char == ')') depth--
            target.append(char)
            index++
        }
        return index.takeIf { depth == 0 && it < limit }
    }

    private fun title(index: Int): Int? {
        val close = when (line.getOrNull(index)) {
            '"' -> '"'
            '\'' -> '\''
            '(' -> ')'
            else -> return index
        }
        var cursor = index + 1
        while (cursor < line.length && line[cursor] != close) cursor += if (line[cursor] == '\\') 2 else 1
        return if (cursor < line.length) cursor + 1 else null
    }

    private fun spaces(index: Int): Int {
        var cursor = index
        while (cursor < line.length && (line[cursor] == ' ' || line[cursor] == '\t')) cursor++
        return cursor
    }

    private fun autolink(index: Int): Int {
        var end = index + 1
        while (end < line.length && line[end] != '>' && line[end] != '<' && !line[end].isWhitespace()) end++
        if (line.getOrNull(end) != '>') return literal(index, index + 1)
        val body = line.substring(index + 1, end)
        val destination = when {
            UriAutolink.matches(body) -> body
            EmailAutolink.matches(body) -> "mailto:$body"
            else -> return literal(index, index + 1)
        }
        return linked(index, end + 1, MarkdownLink(destination), body)
    }

    private fun bare(index: Int): Int {
        val prefix = BarePrefixes.firstOrNull { line.startsWith(it, index, ignoreCase = true) }
        val before = before(index)
        if (prefix == null || !blank(before) && Openers.indexOf(before ?: ' ') < 0) return literal(index, index + 1)
        var end = index + prefix.length
        while (end < line.length && !line[end].isWhitespace() && line[end] != '<') end++
        var surplus = (index until end).count { line[it] == ')' } - (index until end).count { line[it] == '(' }
        while (end > index + prefix.length) {
            val last = line[end - 1]
            if (last in Trailing) {
                end--
            } else if (last == ')' && surplus > 0) {
                surplus--
                end--
            } else {
                break
            }
        }
        if (end <= index + prefix.length) return literal(index, index + 1)
        val body = line.substring(index, end)
        val destination = if (prefix.equals("www.", ignoreCase = true)) "https://$body" else body
        return linked(index, end, MarkdownLink(destination), body)
    }

    private fun linked(start: Int, end: Int, target: MarkdownLink, label: String): Int {
        if (!target.opens) return literal(start, end)
        flush()
        pieces += Leaf(MarkdownInline.Link(target, listOf(MarkdownInline.Text(label))))
        mark(start, end, MarkdownMark.Link)
        return end
    }

    private fun entity(index: Int): Int {
        val limit = minOf(line.length, index + 34)
        var end = index + 1
        while (end < limit && line[end] != ';') end++
        if (end >= limit) return literal(index, index + 1)
        val value = decode(line.substring(index + 1, end)) ?: return literal(index, index + 1)
        text.append(value)
        return end + 1
    }

    private fun emphasis() {
        var closer = 0
        while (closer < pieces.size) {
            val run = pieces[closer] as? Run
            val opener = if (run != null && run.close && run.count > 0) opener(closer, run) else -1
            closer = if (opener < 0) closer + 1 else match(opener, closer)
        }
    }

    private fun opener(closer: Int, run: Run): Int {
        for (index in closer - 1 downTo 0) {
            val candidate = pieces[index] as? Run ?: continue
            val usable = candidate.char == run.char && candidate.open && candidate.count > 0
            if (usable && pairs(candidate, run)) return index
        }
        return -1
    }

    private fun pairs(opener: Run, closer: Run): Boolean = when {
        opener.char == '~' -> opener.count == closer.count
        (opener.close || closer.open) && (opener.length + closer.length) % 3 == 0 ->
            opener.length % 3 == 0 && closer.length % 3 == 0
        else -> true
    }

    private fun match(at: Int, end: Int): Int {
        val opener = pieces[at] as Run
        val closer = pieces[end] as Run
        val used = if (opener.char == '~') opener.count else if (opener.count >= 2 && closer.count >= 2) 2 else 1
        val inner = settle(pieces.subList(at + 1, end))
        val node = when {
            opener.char == '~' -> MarkdownInline.Strike(inner)
            used == 2 -> MarkdownInline.Strong(inner)
            else -> MarkdownInline.Emphasis(inner)
        }
        mark(opener.end - used, closer.start + used, MarkdownMark.Emphasis)
        opener.count -= used
        opener.end -= used
        closer.count -= used
        closer.start += used
        pieces.subList(at + 1, end).clear()
        pieces.add(at + 1, Leaf(node))
        var next = at + 2
        if (opener.count == 0) {
            pieces.removeAt(at)
            next--
        }
        if (closer.count == 0) pieces.removeAt(next)
        return next
    }

    private fun settle(list: List<Piece>): List<MarkdownInline> {
        val settled = ArrayList<MarkdownInline>(list.size)
        for (piece in list) {
            val node = when (piece) {
                is Leaf -> piece.node
                is Run -> {
                    if (piece.count == 0) continue
                    MarkdownInline.Text(piece.char.toString().repeat(piece.count))
                }
            }
            val last = settled.lastOrNull()
            if (node is MarkdownInline.Text && last is MarkdownInline.Text) {
                settled[settled.lastIndex] = MarkdownInline.Text(last.text + node.text)
            } else {
                settled += node
            }
        }
        return settled
    }
}

private fun decode(name: String): String? = when {
    name.startsWith("#x") || name.startsWith("#X") -> name.drop(2).toIntOrNull(16)?.let(::codePoint)
    name.startsWith("#") -> name.drop(1).toIntOrNull()?.let(::codePoint)
    else -> Entities[name]
}

private fun codePoint(value: Int): String {
    if (value <= 0 || value > 0x10FFFF || value in 0xD800..0xDFFF) return Char(0xFFFD).toString()
    if (value < 0x10000) return Char(value).toString()
    val offset = value - 0x10000
    return charArrayOf(Char(0xD800 + (offset shr 10)), Char(0xDC00 + (offset and 0x3FF))).concatToString()
}
