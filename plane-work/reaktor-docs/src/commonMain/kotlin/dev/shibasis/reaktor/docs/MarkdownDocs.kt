package dev.shibasis.reaktor.docs

data class Span(val start: Int, val end: Int)

data class SourceMap(
    val frontmatter: Span? = null,
    val frontmatterContent: Span? = null,
    val graph: Span? = null,
    val relations: Span? = null,
)

sealed interface Block {
    val span: Span

    data class Heading(
        val level: Int,
        val title: String,
        val anchor: String?,
        override val span: Span = Span(0, 0),
    ) : Block

    data class Prose(
        val markdown: String,
        override val span: Span = Span(0, 0),
    ) : Block

    data class Fence(
        val marker: String,
        val info: String,
        val body: String,
        override val span: Span = Span(0, 0),
    ) : Block

    data class Quote(
        val source: String,
        val locator: String?,
        val verbatim: String,
        override val span: Span = Span(0, 0),
    ) : Block
}

data class Section(
    val heading: Block.Heading?,
    val blocks: List<Block>,
    val span: Span = Span(0, 0),
    val bodySpan: Span = Span(0, 0),
    val rawMarkdown: String = "",
    val body: String = "",
)

class MarkdownDocument internal constructor(
    val raw: String,
    val frontmatter: String?,
    val sections: List<Section>,
    val map: SourceMap,
) {
    private val anchorGroups: Map<String, List<Int>> = sections.withIndex()
        .mapNotNull { (idx, sec) -> sec.heading?.anchor?.let { it to idx } }
        .groupBy({ it.first }, { it.second })

    val anchors: Map<String, Int> = anchorGroups
        .mapNotNull { (anchor, indices) -> indices.singleOrNull()?.let { anchor to it } }
        .toMap()

    val duplicateAnchors: Set<String> = anchorGroups
        .filterValues { it.size > 1 }
        .keys

    fun section(anchor: String): Section? = anchors[anchor]?.let(sections::get)
}

object MarkdownDocs {
    fun heading(line: String): Block.Heading? {
        val parsed = DocsGrammar.parseHeading(line) ?: return null
        return Block.Heading(level = parsed.level, title = parsed.title, anchor = parsed.anchor)
    }

    fun parse(markdown: String): Read<MarkdownDocument> {
        if (markdown.encodeToByteArray().size > DocsGrammar.MAX_BYTES) {
            return Read(null, listOf(DocsProblem("", "Document exceeds 512 KiB.")))
        }
        val lines = LineSlice.split(markdown)
        val hasFmStart = lines.firstOrNull()?.text?.trimEnd() == "---"
        val fmEnd = if (hasFmStart) {
            lines.indices.drop(1).firstOrNull { lines[it].text.trimEnd() in setOf("---", "...") }
        } else {
            null
        }
        if (hasFmStart && fmEnd == null) {
            return Read(
                null,
                listOf(DocsProblem("frontmatter", "The YAML frontmatter is missing its closing --- marker.")),
            )
        }
        val fmSlices = if (fmEnd != null) lines.subList(1, fmEnd) else emptyList()
        val frontmatter = if (fmEnd != null) fmSlices.joinToString("\n") { it.text } else null
        val sourceMap = buildSourceMap(lines, fmEnd, fmSlices)
        val bodyStartLine = fmEnd?.plus(1) ?: 0
        val sections = SectionScanner(markdown, lines, bodyStartLine).scan()
        return Read(MarkdownDocument(markdown, frontmatter, sections, sourceMap))
    }

    fun graph(document: MarkdownDocument, owner: String, profile: DocsProfile): Read<GraphDeclaration> =
        GraphReader.read(document.frontmatter, document.anchors.keys, owner, profile)

    fun graphFromFrontmatter(
        frontmatter: String?,
        anchors: Set<String>,
        owner: String,
        profile: DocsProfile,
    ): Read<GraphDeclaration> = GraphReader.read(frontmatter, anchors, owner, profile)

    private fun buildSourceMap(lines: List<LineSlice>, fmEnd: Int?, fmSlices: List<LineSlice>): SourceMap {
        if (fmEnd == null) return SourceMap()
        val fmSpan = Span(lines[0].start, lines[fmEnd].end)
        val contentSpan = if (fmSlices.isNotEmpty()) {
            Span(fmSlices.first().start, fmSlices.last().end)
        } else {
            Span(lines[0].end, lines[0].end)
        }
        val graphSpan = findYamlBlockSpan(fmSlices, key = "reaktor_graph", parentStart = 0, parentEnd = fmSlices.size)
        val relationsSpan = if (graphSpan != null) {
            val sub = fmSlices.filter { it.start >= graphSpan.start && it.end <= graphSpan.end }
            findYamlBlockSpan(sub.drop(1), key = "relations", parentStart = 0, parentEnd = maxOf(0, sub.size - 1))
        } else {
            null
        }
        return SourceMap(fmSpan, contentSpan, graphSpan, relationsSpan)
    }

    internal fun findYamlBlockSpan(slices: List<LineSlice>, key: String, parentStart: Int, parentEnd: Int): Span? {
        val headerIdx = (parentStart until parentEnd).firstOrNull { idx ->
            matchesYamlKey(slices[idx].text, key)
        } ?: return null
        val keyIndent = YamlScan.indentOf(slices[headerIdx].text)
        var lastIdx = headerIdx
        var i = headerIdx + 1
        while (i < parentEnd) {
            val text = slices[i].text
            val trimmed = text.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                if (!isYamlChildLine(text, trimmed, keyIndent)) break
                lastIdx = i
            }
            i += 1
        }
        return Span(slices[headerIdx].start, slices[lastIdx].end)
    }

    private fun matchesYamlKey(line: String, key: String): Boolean {
        val trimmed = YamlScan.stripComment(line).trimStart()
        return trimmed.startsWith("$key:") || trimmed.startsWith("'$key':") || trimmed.startsWith("\"$key\":")
    }

    private fun isYamlChildLine(line: String, trimmed: String, keyIndent: Int): Boolean {
        val indent = YamlScan.indentOf(line)
        val sameIndentSeq = indent == keyIndent && YamlScan.isSequenceLine(trimmed)
        return indent > keyIndent || sameIndentSeq
    }
}
