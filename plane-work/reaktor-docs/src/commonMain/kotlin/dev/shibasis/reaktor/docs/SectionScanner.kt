package dev.shibasis.reaktor.docs

internal data class LineSlice(
    val index: Int,
    val text: String,
    val start: Int,
    val contentEnd: Int,
    val end: Int,
) {
    companion object {
        fun split(raw: String): List<LineSlice> {
            val out = mutableListOf<LineSlice>()
            var pos = if (raw.startsWith("\uFEFF")) 1 else 0
            var idx = 0
            while (pos < raw.length) {
                val start = pos
                while (pos < raw.length && raw[pos] != '\n' && raw[pos] != '\r') pos += 1
                val contentEnd = pos
                if (pos < raw.length) {
                    pos += if (raw[pos] == '\r' && pos + 1 < raw.length && raw[pos + 1] == '\n') 2 else 1
                }
                out += LineSlice(idx, raw.substring(start, contentEnd), start, contentEnd, pos)
                idx += 1
            }
            return out
        }
    }
}

internal class SectionScanner(
    private val markdown: String,
    private val lines: List<LineSlice>,
    private val startIdx: Int,
) {
    private val sections = mutableListOf<Section>()
    private var heading: Block.Heading? = null
    private var sectionStart = if (startIdx < lines.size) lines[startIdx].start else markdown.length
    private var bodyStart = sectionStart
    private val blocks = mutableListOf<Block>()
    private val rendered = mutableListOf<String>()
    private val proseLines = mutableListOf<String>()
    private var proseStart = -1
    private var proseEnd = -1

    fun scan(): List<Section> {
        var i = startIdx
        while (i < lines.size) {
            i = stepLine(i)
        }
        flushProse()
        flushSection(markdown.length)
        return sections
    }

    private fun stepLine(i: Int): Int {
        val slice = lines[i]
        val fence = DocsGrammar.parseFence(slice.text)
        if (fence != null && opensFence(fence.marker, fence.tail)) {
            return consumeFence(i, fence.marker, fence.tail)
        }
        val parsedHeading = DocsGrammar.parseHeading(slice.text)
        if (parsedHeading != null) {
            if (parsedHeading.anchor != null) {
                startAnchoredSection(slice, "#".repeat(parsedHeading.level), parsedHeading.title, parsedHeading.anchor)
            } else {
                flushProse()
                val headingSpan = Span(slice.start, slice.contentEnd)
                blocks += Block.Heading(parsedHeading.level, parsedHeading.title, null, headingSpan)
                rendered += slice.text
            }
            return i + 1
        }
        val quoteHeader = DocsGrammar.parseQuoteHeader(slice.text)
        if (quoteHeader != null) {
            return consumeQuote(i, quoteHeader.source, quoteHeader.locator)
        }
        appendProse(slice)
        rendered += slice.text
        return i + 1
    }

    private fun startAnchoredSection(slice: LineSlice, hashes: String, title: String, anchor: String) {
        flushProse()
        flushSection(slice.start)
        val nextHeading = Block.Heading(hashes.length, title, anchor, Span(slice.start, slice.contentEnd))
        heading = nextHeading
        sectionStart = slice.start
        bodyStart = slice.end
        blocks += nextHeading
        rendered += "$hashes $title"
    }

    private fun consumeFence(openIdx: Int, marker: String, info: String): Int {
        flushProse()
        val openSlice = lines[openIdx]
        rendered += openSlice.text
        val bodyLines = mutableListOf<String>()
        var i = openIdx + 1
        var endOffset = openSlice.end
        while (i < lines.size) {
            val slice = lines[i]
            rendered += slice.text
            endOffset = slice.end
            val closing = DocsGrammar.parseFence(slice.text)
            if (closing != null && closesFence(marker, closing.marker, closing.tail)) {
                i += 1
                break
            }
            bodyLines += slice.text
            i += 1
        }
        blocks += Block.Fence(marker, info.trim(), bodyLines.joinToString("\n"), Span(openSlice.start, endOffset))
        return i
    }

    private fun consumeQuote(headerIdx: Int, source: String, locator: String?): Int {
        flushProse()
        val headerSlice = lines[headerIdx]
        rendered += headerSlice.text
        val quoteLines = mutableListOf<String>()
        var i = headerIdx + 1
        var endOffset = headerSlice.end
        while (i < lines.size) {
            val slice = lines[i]
            val trimmed = slice.text.trimStart()
            if (!trimmed.startsWith(">")) break
            rendered += slice.text
            val stripped = trimmed.removePrefix(">").let { if (it.startsWith(" ")) it.substring(1) else it }
            quoteLines += stripped
            endOffset = slice.end
            i += 1
        }
        blocks += Block.Quote(source, locator, quoteLines.joinToString("\n"), Span(headerSlice.start, endOffset))
        return i
    }

    private fun appendProse(slice: LineSlice) {
        if (proseStart < 0) proseStart = slice.start
        proseLines += slice.text
        proseEnd = slice.end
    }

    private fun flushProse() {
        if (proseLines.isEmpty()) return
        val text = proseLines.joinToString("\n")
        if (text.isNotBlank()) blocks += Block.Prose(text, Span(proseStart, proseEnd))
        proseLines.clear()
        proseStart = -1
        proseEnd = -1
    }

    private fun flushSection(sectionEnd: Int) {
        val rawMd = rendered.joinToString("\n").trimEnd()
        if (heading != null || rawMd.isNotBlank()) {
            val actualBodyStart = minOf(bodyStart, sectionEnd)
            val bodyEnd = trimTrailingSingleLineEnding(actualBodyStart, sectionEnd)
            val bodySpan = Span(actualBodyStart, bodyEnd)
            sections += Section(
                heading = heading,
                blocks = blocks.toList(),
                span = Span(sectionStart, sectionEnd),
                bodySpan = bodySpan,
                rawMarkdown = rawMd,
                body = markdown.substring(bodySpan.start, bodySpan.end),
            )
        }
        blocks.clear()
        rendered.clear()
    }

    private fun trimTrailingSingleLineEnding(start: Int, end: Int): Int {
        if (end <= start) return end
        return when {
            end >= start + 2 && markdown[end - 2] == '\r' && markdown[end - 1] == '\n' -> end - 2
            markdown[end - 1] == '\n' || markdown[end - 1] == '\r' -> end - 1
            else -> end
        }
    }

    private fun opensFence(run: String, tail: String): Boolean = run.first() == '~' || '`' !in tail

    private fun closesFence(open: String, run: String, tail: String): Boolean =
        run.first() == open.first() && run.length >= open.length && tail.isBlank()
}
