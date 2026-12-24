package dev.shibasis.reaktor.docs

sealed interface RelationPatch {
    data class Add(val relation: GraphRelation) : RelationPatch
    data class Remove(val id: String) : RelationPatch
    data class Replace(val relation: GraphRelation) : RelationPatch
}

sealed interface Written {
    data class Changed(val markdown: String) : Written
    data object Unchanged : Written
    data class Refused(val problems: List<DocsProblem>) : Written
}

private data class SpliceEdit(val start: Int, val end: Int, val replacement: String)

private data class IndexedRelationSpan(val id: String, val start: Int, val end: Int)

object RelationPatches {
    fun connectRelationId(from: String, to: String): String {
        val candidate = "$to-after-$from"
        return if (DocsGrammar.validKey(candidate)) {
            candidate
        } else {
            "after-${DocsHash.sha256Hex("$to|$from").take(8)}"
        }
    }

    fun connectRelation(from: String, to: String, documentId: String): GraphRelation.Binary = GraphRelation.Binary(
        id = connectRelationId(from, to),
        kind = RelationKind.Requires,
        from = to,
        to = Endpoint(documentId, from),
    )

    fun apply(patch: RelationPatch, graph: GraphDeclaration): GraphDeclaration = when (patch) {
        is RelationPatch.Add ->
            if (graph.relations.any { it.id == patch.relation.id }) {
                graph
            } else {
                graph.copy(relations = graph.relations + patch.relation, declared = true)
            }

        is RelationPatch.Remove ->
            graph.copy(relations = graph.relations.filterNot { it.id == patch.id })

        is RelationPatch.Replace ->
            graph.copy(relations = graph.relations.map { if (it.id == patch.relation.id) patch.relation else it })
    }

    fun apply(
        patch: RelationPatch,
        markdown: String,
        owner: String,
        profile: DocsProfile,
    ): Written {
        val parsed = MarkdownDocs.parse(markdown)
        val doc = parsed.value?.takeIf { parsed.errors.isEmpty() } ?: return Written.Refused(parsed.errors)
        val beforeRead = MarkdownDocs.graph(doc, owner, profile)
        val beforeGraph = beforeRead.value?.takeIf { beforeRead.errors.isEmpty() }
            ?: return Written.Refused(beforeRead.errors)
        val preCheck = validatePatchPrecondition(patch, beforeGraph)
        if (preCheck != null) return preCheck
        val expectedGraph = apply(patch, beforeGraph)
        if (expectedGraph == beforeGraph) return Written.Unchanged

        val splice = computeSplice(patch, markdown, doc, expectedGraph) ?: return Written.Refused(
            listOf(DocsProblem("reaktor_graph.relations", "Could not locate relations span.")),
        )
        val updated = markdown.substring(0, splice.start) + splice.replacement + markdown.substring(splice.end)
        return verifyWritten(markdown, updated, splice, expectedGraph, owner, profile)
    }

    private fun verifyWritten(
        before: String,
        after: String,
        splice: SpliceEdit,
        expected: GraphDeclaration,
        owner: String,
        profile: DocsProfile,
    ): Written {
        val prefixUntouched = after.startsWith(before.substring(0, splice.start))
        val suffix = before.substring(splice.end)
        val suffixUntouched = after.endsWith(suffix) && after.length - suffix.length >= splice.start
        if (!prefixUntouched || !suffixUntouched) {
            return Written.Refused(listOf(DocsProblem("reaktor_graph.relations", "Untouched bytes check failed.")))
        }
        val afterParse = MarkdownDocs.parse(after)
        val afterDoc = afterParse.value?.takeIf { afterParse.errors.isEmpty() }
            ?: return Written.Refused(afterParse.errors)
        val afterGraph = MarkdownDocs.graph(afterDoc, owner, profile)
        if (afterGraph.errors.isNotEmpty()) return Written.Refused(afterGraph.errors)
        if (afterGraph.value != expected) {
            return Written.Refused(
                listOf(
                    DocsProblem(
                        "reaktor_graph.relations",
                        "Re-parsed graph declaration did not match expected patch result.",
                    ),
                ),
            )
        }
        return Written.Changed(after)
    }

    private fun computeSplice(
        patch: RelationPatch,
        markdown: String,
        doc: MarkdownDocument,
        expectedGraph: GraphDeclaration,
    ): SpliceEdit? {
        val eol = if ("\r\n" in markdown) "\r\n" else "\n"
        val lines = LineSlice.split(markdown)
        val relSpan = doc.map.relations
        if (relSpan != null) {
            val relLines = lines.filter { it.start >= relSpan.start && it.end <= relSpan.end }
            if (relLines.isEmpty()) return null
            return spliceExistingRelations(patch, markdown, relLines, expectedGraph, eol)
        }
        val graphSpan = doc.map.graph
        if (graphSpan != null) {
            val graphLines = lines.filter { it.start >= graphSpan.start && it.end <= graphSpan.end }
            return spliceMissingRelations(graphLines, expectedGraph, eol)
        }
        return spliceMissingGraph(lines, doc, expectedGraph, eol)
    }

    private fun spliceExistingRelations(
        patch: RelationPatch,
        markdown: String,
        relLines: List<LineSlice>,
        expectedGraph: GraphDeclaration,
        eol: String,
    ): SpliceEdit? {
        val header = relLines.first()
        val colon = YamlScan.findMappingColon(header.text)
        if (colon < 0) return null
        val afterColon = header.text.substring(colon + 1)
        val stripped = YamlScan.stripComment(afterColon).trim()
        if (stripped.startsWith("[")) {
            return spliceFlowRelationsLine(header, colon, afterColon, expectedGraph)
        }
        val headerIndent = YamlScan.indentOf(header.text)
        val items = scanBlockRelationItems(relLines.drop(1), headerIndent)
        val itemIndent = if (items.isNotEmpty()) {
            YamlScan.indentOf(relLines.first { it.start == items.first().start }.text)
        } else {
            headerIndent + 2
        }
        return when (patch) {
            is RelationPatch.Add -> {
                val rendered = "${" ".repeat(itemIndent)}- ${renderRelation(patch.relation)}$eol"
                val insertAt = items.lastOrNull()?.end ?: header.end
                SpliceEdit(insertAt, insertAt, rendered)
            }

            is RelationPatch.Remove -> spliceBlockRemove(markdown, header, colon, items, patch.id)

            is RelationPatch.Replace -> {
                val target = items.firstOrNull { it.id == patch.relation.id } ?: return null
                val rendered = "${" ".repeat(itemIndent)}- ${renderRelation(patch.relation)}$eol"
                SpliceEdit(target.start, target.end, rendered)
            }
        }
    }

    private fun spliceBlockRemove(
        markdown: String,
        header: LineSlice,
        colon: Int,
        items: List<IndexedRelationSpan>,
        id: String,
    ): SpliceEdit? {
        val target = items.firstOrNull { it.id == id } ?: return null
        if (items.size > 1) return SpliceEdit(target.start, target.end, "")
        val colonEnd = header.start + colon + 1
        val afterColon = header.text.substring(colon + 1)
        val hasInlineComment = '#' in afterColon
        val keepFrom = if (hasInlineComment) colonEnd else header.contentEnd
        val preservedTail = markdown.substring(keepFrom, target.start)
        return SpliceEdit(colonEnd, target.end, " []$preservedTail")
    }

    private fun spliceFlowRelationsLine(
        header: LineSlice,
        colon: Int,
        afterColon: String,
        expectedGraph: GraphDeclaration,
    ): SpliceEdit? {
        val openIdx = afterColon.indexOf('[')
        val closeIdx = YamlScan.findClosingBracket(afterColon, openIdx)
        if (openIdx < 0 || closeIdx < 0) return null
        val valueStart = header.start + colon + 1 + openIdx
        val valueEnd = header.start + colon + 1 + closeIdx + 1
        val rendered = "[${expectedGraph.relations.joinToString(", ") { renderRelation(it) }}]"
        return SpliceEdit(valueStart, valueEnd, rendered)
    }

    private fun spliceMissingRelations(
        graphLines: List<LineSlice>,
        expectedGraph: GraphDeclaration,
        eol: String,
    ): SpliceEdit? {
        val header = graphLines.firstOrNull() ?: return null
        val graphIndent = YamlScan.indentOf(header.text)
        val childIndent = graphLines.drop(1)
            .firstOrNull { it.text.trim().isNotEmpty() && !it.text.trimStart().startsWith("#") }
            ?.let { YamlScan.indentOf(it.text) }
            ?: (graphIndent + 2)
        val insertAt = graphLines.last().end
        val block = buildString {
            append(" ".repeat(childIndent)).append("relations:")
            if (expectedGraph.relations.isEmpty()) {
                append(" []").append(eol)
            } else {
                append(eol)
                for (rel in expectedGraph.relations) {
                    append(" ".repeat(childIndent + 2)).append("- ").append(renderRelation(rel)).append(eol)
                }
            }
        }
        return SpliceEdit(insertAt, insertAt, block)
    }

    private fun spliceMissingGraph(
        lines: List<LineSlice>,
        doc: MarkdownDocument,
        expectedGraph: GraphDeclaration,
        eol: String,
    ): SpliceEdit {
        val block = buildString {
            append("reaktor_graph:").append(eol)
            append("  version: 1").append(eol)
            append("  ports: []").append(eol)
            append("  relations:")
            if (expectedGraph.relations.isEmpty()) {
                append(" []").append(eol)
            } else {
                append(eol)
                for (rel in expectedGraph.relations) {
                    append("    - ").append(renderRelation(rel)).append(eol)
                }
            }
        }
        val fmSpan = doc.map.frontmatter
        if (fmSpan != null) {
            val closing = lines.last { it.end <= fmSpan.end }
            return SpliceEdit(closing.start, closing.start, block)
        }
        return SpliceEdit(0, 0, "---$eol$block---$eol")
    }

    private fun scanBlockRelationItems(bodyLines: List<LineSlice>, headerIndent: Int): List<IndexedRelationSpan> {
        val starts = findRelationItemStarts(bodyLines, headerIndent)
        return starts.mapIndexedNotNull { pos, startIdx ->
            val nextStart = if (pos + 1 < starts.size) starts[pos + 1] else bodyLines.size
            val lastContent = (startIdx until nextStart).lastOrNull { idx ->
                val trimmed = bodyLines[idx].text.trim()
                trimmed.isNotEmpty() && !trimmed.startsWith("#")
            } ?: startIdx
            val snippet = bodyLines.subList(startIdx, lastContent + 1).joinToString("\n") { it.text }
            val id = extractRelationId(snippet) ?: return@mapIndexedNotNull null
            IndexedRelationSpan(id, bodyLines[startIdx].start, bodyLines[lastContent].end)
        }
    }

    private fun findRelationItemStarts(bodyLines: List<LineSlice>, headerIndent: Int): List<Int> {
        val starts = mutableListOf<Int>()
        var itemIndent: Int? = null
        var i = 0
        while (i < bodyLines.size) {
            val line = bodyLines[i]
            val trimmed = line.text.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val indent = YamlScan.indentOf(line.text)
                if (indent < headerIndent) break
                if (YamlScan.isSequenceLine(trimmed) && (itemIndent == null || indent == itemIndent)) {
                    itemIndent = indent
                    starts += i
                }
            }
            i += 1
        }
        return starts
    }
}

private fun validatePatchPrecondition(patch: RelationPatch, before: GraphDeclaration): Written? = when (patch) {
    is RelationPatch.Add -> {
        val existing = before.relations.firstOrNull { it.id == patch.relation.id }
        when {
            existing == null -> null

            existing == patch.relation -> Written.Unchanged

            else -> Written.Refused(
                listOf(
                    DocsProblem(
                        "reaktor_graph.relations",
                        "Relation id '${patch.relation.id}' already exists with a different definition.",
                    ),
                ),
            )
        }
    }

    is RelationPatch.Replace -> {
        val existing = before.relations.firstOrNull { it.id == patch.relation.id }
        if (existing == null) {
            val msg = "Cannot replace unknown relation '${patch.relation.id}'."
            Written.Refused(listOf(DocsProblem("reaktor_graph.relations", msg)))
        } else {
            null
        }
    }

    is RelationPatch.Remove -> {
        val exists = before.relations.any { it.id == patch.id }
        if (!exists) {
            val msg = "Cannot remove unknown relation '${patch.id}'."
            Written.Refused(listOf(DocsProblem("reaktor_graph.relations", msg)))
        } else {
            null
        }
    }
}

private fun extractRelationId(snippet: String): String? {
    val parsed = FrontmatterYaml.parseSingleItem(snippet) as? YamlParseResult.Parsed ?: return null
    val seq = parsed.root as? YamlNode.Sequence ?: return null
    val map = seq.items.singleOrNull() as? YamlNode.Mapping ?: return null
    return (map.entries["id"] as? YamlNode.Text)?.value
}

private val BareScalar = Regex("^[A-Za-z0-9_./#-]+$")
private val ReservedPlain = setOf("true", "false", "null", "~")
private val PlainNumber = Regex("^-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+(?:[eE][+-]?[0-9]+)?)?$")

internal fun renderRelation(relation: GraphRelation): String = when (relation) {
    is GraphRelation.Binary ->
        "{id: ${renderScalar(relation.id)}, kind: ${renderScalar(relation.kind.wire)}, " +
            "from: ${renderScalar(relation.from)}, to: ${renderScalar(relation.to.toString())}}"

    is GraphRelation.Hyper -> {
        val parts = relation.participants.joinToString(", ") { p ->
            val fields = buildList {
                if (p.document != null) add("document: ${renderScalar(p.document)}")
                add("port: ${renderScalar(p.port)}")
                add("role: ${renderScalar(p.role)}")
                if (p.ordinal != 0) add("ordinal: ${p.ordinal}")
            }
            "{${fields.joinToString(", ")}}"
        }
        "{id: ${renderScalar(relation.id)}, kind: ${renderScalar(relation.kind.wire)}, participants: [$parts]}"
    }
}

internal fun renderScalar(value: String): String {
    val safePlain = BareScalar.matches(value) && value !in ReservedPlain && !PlainNumber.matches(value)
    if (safePlain) return value
    return buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
}
