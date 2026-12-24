package dev.shibasis.reaktor.code.editor.markdown

object MarkdownBlocks {
    fun parse(text: String): List<MarkdownNode> =
        spans(text.replace("\r\n", "\n").replace('\r', '\n').split('\n')).map { it.node }

    fun spans(lines: List<String>, from: Int = 0): List<MarkdownSpan> = BlockReader(lines, from).read()
}

private val Atx = Regex("^ {0,3}(#{1,6})(?:[ \\t]+(.*?))?[ \\t]*$")
private val Closing = Regex("(?:^|[ \\t]+)#+[ \\t]*$")
private val Anchor = Regex("[ \\t]*\\{#([A-Za-z][A-Za-z0-9_.:-]*)}[ \\t]*$")
private val RuleLine = Regex("^ {0,3}(?:(?:\\*[ \\t]*){3,}|(?:-[ \\t]*){3,}|(?:_[ \\t]*){3,})$")
private val Setext = Regex("^ {0,3}(=+|-+)[ \\t]*$")
private val Task = Regex("^\\[([ xX])](?:[ \\t]+|$)")
private val DelimiterCell = Regex("^:?-+:?$")

private class Fence(val char: Char, val width: Int, val indent: Int, val info: String)

private class Marker(val ordered: Boolean, val char: Char, val number: Int, val content: Int, val text: String) {
    fun sibling(other: Marker) = other.ordered == ordered && other.char == char
}

private class BlockReader(private val lines: List<String>, private var at: Int) {
    fun read(): List<MarkdownSpan> = buildList {
        while (at < lines.size) {
            if (lines[at].isBlank()) {
                at++
            } else {
                val first = at
                val node = block()
                add(MarkdownSpan(node, first, at - 1))
            }
        }
    }

    private fun block(): MarkdownNode {
        val line = lines[at]
        val fence = fence(line)
        val heading = heading(line)
        val marker = marker(line)
        return when {
            fence != null -> code(fence)
            heading != null -> heading.also { at++ }
            RuleLine.matches(line) -> MarkdownNode.Rule.also { at++ }
            quoted(line) != null -> quote()
            marker != null -> items(marker)
            table(at) -> table()
            indent(line) >= 4 -> indented()
            else -> paragraph()
        }
    }

    private fun code(fence: Fence): MarkdownNode {
        at++
        val body = mutableListOf<String>()
        while (at < lines.size && !closes(fence, lines[at])) body += strip(lines[at++], fence.indent)
        if (at < lines.size) at++
        return MarkdownNode.Code(fence.info.substringBefore(' ').substringBefore('\t'), body.joinToString("\n"))
    }

    private fun quote(): MarkdownNode {
        val inner = mutableListOf<String>()
        while (at < lines.size) {
            val line = lines[at]
            val content = quoted(line)
            when {
                content != null -> inner += content
                lazily(line, inner.lastOrNull()) -> inner += line.trimStart()
                else -> break
            }
            at++
        }
        return MarkdownNode.Quote(nodes(inner))
    }

    private fun items(first: Marker): MarkdownNode {
        val items = mutableListOf<MarkdownItem>()
        var marker: Marker? = first
        while (marker != null) {
            items += item(body(marker))
            marker = sibling(first)
        }
        return MarkdownNode.Items(if (first.ordered) first.number else null, items)
    }

    private fun body(opening: Marker): MutableList<String> {
        val body = mutableListOf(opening.text)
        at++
        while (at < lines.size) {
            val line = lines[at]
            when {
                line.isBlank() -> if (continues(opening.content)) body += "" else break
                indent(line) >= opening.content -> body += strip(line, opening.content)
                lazily(line, body.last()) && marker(line) == null -> body += line.trimStart()
                else -> break
            }
            at++
        }
        return body
    }

    private fun continues(content: Int): Boolean {
        var next = at + 1
        while (next < lines.size && lines[next].isBlank()) next++
        return next < lines.size && indent(lines[next]) >= content
    }

    private fun sibling(first: Marker): Marker? {
        var next = at
        while (next < lines.size && lines[next].isBlank()) next++
        val line = lines.getOrNull(next)?.takeUnless(RuleLine::matches) ?: return null
        val marker = marker(line)?.takeIf(first::sibling) ?: return null
        at = next
        return marker
    }

    private fun item(body: MutableList<String>): MarkdownItem {
        val task = Task.find(body.first())
        if (task != null) body[0] = body.first().substring(task.value.length)
        return MarkdownItem(task?.let { it.groupValues[1] != " " }, nodes(body))
    }

    private fun table(index: Int): Boolean {
        val line = lines[index]
        val next = lines.getOrNull(index + 1) ?: return false
        return '|' in line && delimiterRow(next)?.size == cells(line).size
    }

    private fun table(): MarkdownNode {
        val head = cells(lines[at])
        val align = delimiterRow(lines[at + 1]).orEmpty()
        at += 2
        val rows = mutableListOf<List<List<MarkdownInline>>>()
        while (at < lines.size && lines[at].isNotBlank() && '|' in lines[at] && !interrupts(lines[at])) {
            val row = cells(lines[at++])
            rows += List(head.size) { MarkdownInlines.parse(row.getOrElse(it) { "" }) }
        }
        return MarkdownNode.Table(align, head.map(MarkdownInlines::parse), rows)
    }

    private fun indented(): MarkdownNode {
        val start = at
        var end = at
        val body = mutableListOf<String>()
        while (at < lines.size && (lines[at].isBlank() || indent(lines[at]) >= 4)) {
            body += strip(lines[at], 4)
            if (lines[at].isNotBlank()) end = at + 1
            at++
        }
        at = end
        return MarkdownNode.Code("", body.take(end - start).joinToString("\n"))
    }

    private fun paragraph(): MarkdownNode {
        val text = mutableListOf(lines[at++])
        while (at < lines.size) {
            val line = lines[at]
            val setext = Setext.matchEntire(line)
            when {
                line.isBlank() || (interrupts(line) && setext == null) || table(at) -> break
                setext != null -> {
                    at++
                    return MarkdownNode.Heading(if (setext.groupValues[1].first() == '=') 1 else 2, inlines(text))
                }
                else -> text += line
            }
            at++
        }
        return MarkdownNode.Paragraph(inlines(text))
    }
}

private fun nodes(lines: List<String>): List<MarkdownNode> = BlockReader(lines, 0).read().map { it.node }

private fun inlines(text: List<String>): List<MarkdownInline> = text.flatMapIndexed { index, line ->
    val trimmed = line.trim()
    val hard = index < text.lastIndex && trimmed.endsWith('\\')
    val parsed = MarkdownInlines.parse(if (hard) trimmed.dropLast(1) else trimmed)
    if (index == 0) parsed else listOf(MarkdownInline.Break) + parsed
}

private fun lazily(line: String, previous: String?): Boolean =
    line.isNotBlank() && previous?.isNotBlank() == true && !interrupts(line)

private fun interrupts(line: String): Boolean =
    fence(line) != null || Atx.matches(line) || RuleLine.matches(line) || quoted(line) != null ||
        marker(line)?.let { it.text.isNotBlank() && (!it.ordered || it.number == 1) } == true

private fun fence(line: String): Fence? {
    val indent = indent(line)
    if (indent > 3) return null
    val text = line.trimStart()
    val char = text.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
    val width = text.takeWhile { it == char }.length
    val info = text.substring(width).trim()
    return if (width < 3 || (char == '`' && '`' in info)) null else Fence(char, width, indent, info)
}

private fun closes(fence: Fence, line: String): Boolean {
    val text = line.trim()
    return indent(line) <= 3 && text.length >= fence.width && text.all { it == fence.char }
}

private fun heading(line: String): MarkdownNode.Heading? {
    val match = Atx.matchEntire(line) ?: return null
    val closed = Closing.replace(match.groupValues[2], "")
    val anchor = Anchor.find(closed)
    val title = Closing.replace(anchor?.let { closed.substring(0, it.range.first) } ?: closed, "")
    val level = match.groupValues[1].length
    return MarkdownNode.Heading(level, MarkdownInlines.parse(title.trim()), anchor?.groupValues?.get(1))
}

private fun quoted(line: String): String? {
    if (indent(line) > 3) return null
    val text = line.trimStart()
    if (!text.startsWith('>')) return null
    val rest = text.substring(1)
    return if (rest.startsWith(' ') || rest.startsWith('\t')) rest.substring(1) else rest
}

private fun marker(line: String): Marker? {
    if (indent(line) > 3) return null
    val start = line.indexOfFirst { it != ' ' }
    if (start < 0) return null
    val bullet = line[start]
    val digits = if (bullet.isDigit()) line.substring(start).takeWhile(Char::isDigit) else ""
    val delimiter = if (digits.isEmpty()) bullet else line.getOrNull(start + digits.length) ?: return null
    val valid = if (digits.isEmpty()) bullet in "-+*" else digits.length <= 9 && delimiter in ".)"
    val end = start + digits.length + 1
    val rest = line.substring(end.coerceAtMost(line.length))
    val spaced = rest.isEmpty() || rest[0] == ' ' || rest[0] == '\t'
    if (!valid || !spaced) return null
    val gap = indent(rest)
    val width = if (rest.isBlank() || gap > 4) 1 else gap
    val text = if (rest.isBlank()) "" else strip(rest, width)
    return Marker(digits.isNotEmpty(), delimiter, digits.toIntOrNull() ?: 0, end + width, text)
}

private fun delimiterRow(line: String): List<MarkdownAlign>? {
    if ('|' !in line) return null
    val cells = cells(line)
    if (cells.isEmpty() || !cells.all(DelimiterCell::matches)) return null
    return cells.map { cell ->
        when {
            cell.startsWith(':') && cell.endsWith(':') -> MarkdownAlign.Center
            cell.endsWith(':') -> MarkdownAlign.End
            cell.startsWith(':') -> MarkdownAlign.Start
            else -> MarkdownAlign.None
        }
    }
}

private fun cells(line: String): List<String> {
    var row = line.trim()
    if (row.startsWith('|')) row = row.substring(1)
    if (row.endsWith('|') && !row.endsWith("\\|")) row = row.dropLast(1)
    val cells = mutableListOf<String>()
    val cell = StringBuilder()
    var index = 0
    while (index < row.length) {
        val char = row[index]
        when {
            char == '\\' && row.getOrNull(index + 1) == '|' -> {
                cell.append('|')
                index++
            }
            char == '|' -> {
                cells += cell.toString().trim()
                cell.clear()
            }
            else -> cell.append(char)
        }
        index++
    }
    cells += cell.toString().trim()
    return cells
}

private fun indent(line: String): Int {
    var column = 0
    for (char in line) {
        column = when (char) {
            ' ' -> column + 1
            '\t' -> (column / 4 + 1) * 4
            else -> return column
        }
    }
    return column
}

private fun strip(line: String, columns: Int): String {
    var column = 0
    var index = 0
    while (index < line.length && column < columns) {
        when (line[index]) {
            ' ' -> column++
            '\t' -> {
                val next = (column / 4 + 1) * 4
                if (next > columns) return " ".repeat(next - columns) + line.substring(index + 1)
                column = next
            }
            else -> return line.substring(index)
        }
        index++
    }
    return line.substring(index)
}
