package dev.shibasis.reaktor.docs

internal sealed interface YamlParseResult {
    data object Empty : YamlParseResult
    data class Parsed(val root: YamlNode) : YamlParseResult
    data class Failed(val message: String) : YamlParseResult
}

internal object FrontmatterYaml {
    fun parse(raw: String): YamlParseResult {
        if (raw.encodeToByteArray().size > DocsGrammar.MAX_BYTES) {
            return YamlParseResult.Failed("Frontmatter exceeds 512 KiB.")
        }
        return try {
            val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            val node = BlockYamlParser(lines).parseRoot()
            if (node == null) YamlParseResult.Empty else YamlParseResult.Parsed(node)
        } catch (err: YamlFailure) {
            YamlParseResult.Failed(err.message ?: "Invalid YAML frontmatter.")
        }
    }

    fun parseSingleItem(raw: String): YamlParseResult {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val first = normalized.firstOrNull { it.isNotBlank() } ?: return YamlParseResult.Empty
        val baseIndent = YamlScan.indentOf(first)
        val dedented = normalized.joinToString("\n") { line ->
            val strip = minOf(baseIndent, YamlScan.indentOf(line))
            line.substring(strip)
        }
        return parse(dedented)
    }
}

private class BlockYamlParser(private val lines: List<String>) {
    private var idx = 0

    fun parseRoot(): YamlNode? {
        skipBlanks()
        if (idx >= lines.size) return null
        val first = YamlScan.stripComment(lines[idx]).trim()
        if (first.startsWith("{") || first.startsWith("[")) {
            val joined = lines.subList(idx, lines.size).joinToString("\n")
            return FlowYamlParser(joined).parseValue(depth = 1)
        }
        return parseBlock(minIndent = YamlScan.indentOf(lines[idx]), depth = 1)
    }

    private fun parseBlock(minIndent: Int, depth: Int): YamlNode {
        YamlScan.checkDepth(depth)
        skipBlanks()
        if (idx >= lines.size) return YamlNode.Null
        val line = lines[idx]
        val indent = YamlScan.indentOf(line)
        if (indent < minIndent) return YamlNode.Null
        val content = YamlScan.stripComment(line.substring(indent))
        return when {
            content.startsWith("{") || content.startsWith("[") -> {
                val first = lines[idx]
                idx += 1
                parseInlineFlow(first, depth)
            }

            YamlScan.isSequenceLine(content) -> parseSequence(indent, depth)

            else -> parseMapping(indent, depth)
        }
    }

    private fun parseSequence(seqIndent: Int, depth: Int): YamlNode.Sequence {
        val items = mutableListOf<YamlNode>()
        while (true) {
            skipBlanks()
            val content = nextSequenceContent(seqIndent) ?: break
            items += parseSequenceItem(seqIndent, content, depth)
        }
        return YamlNode.Sequence(items)
    }

    private fun nextSequenceContent(seqIndent: Int): String? {
        if (idx >= lines.size) return null
        val line = lines[idx]
        val indent = YamlScan.indentOf(line)
        if (indent < seqIndent) return null
        if (indent > seqIndent) YamlScan.fail("Unexpected indentation in YAML sequence at line ${idx + 1}.")
        val content = YamlScan.stripComment(line.substring(indent))
        return if (YamlScan.isSequenceLine(content)) content else null
    }

    private fun parseSequenceItem(seqIndent: Int, content: String, depth: Int): YamlNode {
        val rest = content.removePrefix("-").trimStart()
        idx += 1
        if (rest.isEmpty()) {
            skipBlanks()
            if (idx >= lines.size || YamlScan.indentOf(lines[idx]) <= seqIndent) return YamlNode.Null
            return parseBlock(YamlScan.indentOf(lines[idx]), depth + 1)
        }
        if (rest.startsWith("{") || rest.startsWith("[")) return parseInlineFlow(rest, depth + 1)
        val colon = YamlScan.findMappingColon(rest)
        if (colon >= 0) {
            val inlineIndent = seqIndent + (content.length - rest.length)
            return parseInlineSequenceMapping(inlineIndent, rest, colon, depth + 1)
        }
        return parseScalarOrQuoted(rest, seqIndent)
    }

    private fun parseInlineSequenceMapping(
        baseIndent: Int,
        firstRest: String,
        colon: Int,
        depth: Int,
    ): YamlNode.Mapping {
        YamlScan.checkDepth(depth)
        val entries = linkedMapOf<String, YamlNode>()
        val firstKey = decodeYamlKey(firstRest.substring(0, colon))
        val firstRawVal = firstRest.substring(colon + 1).trim()
        entries[firstKey] = resolveMappingValue(firstRawVal, baseIndent, depth)
        readMappingEntries(entries, baseIndent, depth)
        return YamlNode.Mapping(entries)
    }

    private fun parseMapping(mapIndent: Int, depth: Int): YamlNode.Mapping {
        val entries = linkedMapOf<String, YamlNode>()
        readMappingEntries(entries, mapIndent, depth)
        return YamlNode.Mapping(entries)
    }

    private fun readMappingEntries(entries: MutableMap<String, YamlNode>, mapIndent: Int, depth: Int) {
        while (true) {
            skipBlanks()
            val content = nextMappingContent(mapIndent) ?: break
            val colon = YamlScan.findMappingColon(content)
            if (colon < 0) YamlScan.fail("Expected 'key: value' in YAML mapping at line ${idx + 1}.")
            val key = decodeYamlKey(content.substring(0, colon))
            val rawVal = content.substring(colon + 1).trim()
            idx += 1
            if (entries.containsKey(key)) YamlScan.fail("Duplicate YAML key '$key'.")
            entries[key] = resolveMappingValue(rawVal, mapIndent, depth)
        }
    }

    private fun nextMappingContent(mapIndent: Int): String? {
        if (idx >= lines.size) return null
        val line = lines[idx]
        val indent = YamlScan.indentOf(line)
        if (indent < mapIndent) return null
        if (indent > mapIndent) YamlScan.fail("Unexpected indentation in YAML mapping at line ${idx + 1}.")
        val content = YamlScan.stripComment(line.substring(indent))
        return if (YamlScan.isSequenceLine(content)) null else content
    }

    private fun resolveMappingValue(rawVal: String, parentIndent: Int, depth: Int): YamlNode {
        if (rawVal.isEmpty()) {
            skipBlanks()
            if (idx >= lines.size) return YamlNode.Null
            val nextIndent = YamlScan.indentOf(lines[idx])
            val nextContent = YamlScan.stripComment(lines[idx].substring(nextIndent))
            val sameIndentSeq = nextIndent == parentIndent && YamlScan.isSequenceLine(nextContent)
            return if (nextIndent > parentIndent || sameIndentSeq) {
                parseBlock(nextIndent, depth + 1)
            } else {
                YamlNode.Null
            }
        }
        if (rawVal in BlockScalarHeaders) return parseBlockScalar(parentIndent, rawVal)
        if (rawVal.startsWith("{") || rawVal.startsWith("[")) return parseInlineFlow(rawVal, depth + 1)
        return parseScalarOrQuoted(rawVal, parentIndent)
    }

    private fun parseInlineFlow(firstChunk: String, depth: Int): YamlNode {
        val tracker = FlowBalanceTracker()
        tracker.feedLine(firstChunk)
        val buffer = StringBuilder(firstChunk)
        while (!tracker.isBalanced && idx < lines.size) {
            val nextLine = lines[idx]
            buffer.append('\n').append(nextLine)
            tracker.feedLine(nextLine)
            idx += 1
        }
        return FlowYamlParser(buffer.toString()).parseValue(depth)
    }

    private fun parseBlockScalar(parentIndent: Int, header: String): YamlNode.Text {
        val folded = header.startsWith(">")
        val collected = mutableListOf<String>()
        var blockIndent: Int? = null
        while (idx < lines.size) {
            val line = lines[idx]
            val indent = YamlScan.indentOf(line)
            if (line.isNotBlank() && indent <= parentIndent) break
            if (line.isBlank()) {
                collected += ""
            } else {
                val base = blockIndent ?: indent.also { blockIndent = it }
                collected += line.substring(minOf(base, line.length))
            }
            idx += 1
        }
        val joined = if (folded) collected.joinToString(" ").trim() else collected.joinToString("\n").trimEnd('\n')
        return YamlNode.Text(joined, quoted = true)
    }

    private fun parseScalarOrQuoted(raw: String, parentIndent: Int): YamlNode {
        if (raw.startsWith("'") || raw.startsWith("\"")) return FlowYamlParser(raw).parseValue(depth = 1)
        YamlScan.rejectUnsafePrefix(raw)
        val combined = StringBuilder(raw)
        while (idx < lines.size) {
            val line = lines[idx]
            val indent = YamlScan.indentOf(line)
            val stripped = YamlScan.stripComment(line).trim()
            val blocked = YamlScan.isSequenceLine(stripped) || YamlScan.findMappingColon(stripped) >= 0
            if (stripped.isEmpty() || indent <= parentIndent || blocked) break
            combined.append(' ').append(stripped)
            idx += 1
        }
        return FlowYamlParser.parsePlainScalar(combined.toString())
    }

    private fun skipBlanks() {
        while (idx < lines.size) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) idx += 1 else break
        }
    }

    companion object {
        private val BlockScalarHeaders = setOf("|", "|-", "|+", ">", ">-", ">+")
    }
}

private fun decodeYamlKey(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) YamlScan.fail("YAML mapping key cannot be empty.")
    YamlScan.rejectUnsafePrefix(trimmed)
    if (trimmed.startsWith("'") || trimmed.startsWith("\"")) {
        val parsed = FlowYamlParser(trimmed).parseValue(depth = 1)
        return (parsed as? YamlNode.Text)?.value ?: YamlScan.fail("Invalid quoted YAML key.")
    }
    return trimmed
}
