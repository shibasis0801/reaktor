package dev.shibasis.reaktor.code.editor.markdown

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.code.editor.CodeLanguage
import dev.shibasis.reaktor.code.editor.CodeViewer
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalFonts
import dev.shibasis.reaktor.ui.machinesignal.colors
import dev.shibasis.reaktor.ui.machinesignal.shapes
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

internal val DiagramLanguages = setOf("mermaid", "diagram", "flowchart", "graph", "sequence", "state")

fun isDiagramLanguage(info: String): Boolean =
    info.trim().substringBefore(' ').lowercase() in DiagramLanguages

enum class DiagramDirection { LR, RL, TD, BT }

enum class DiagramNodeShape { Rect, Rounded, Stadium, Diamond, Circle, Database, Subroutine, StartEnd }

enum class DiagramEdgeStyle { Solid, Dashed, Thick, Line }

data class DiagramNode(
    val id: String,
    val label: String,
    val shape: DiagramNodeShape = DiagramNodeShape.Rounded,
    val subgraph: String? = null,
)

data class DiagramEdge(
    val from: String,
    val to: String,
    val label: String = "",
    val style: DiagramEdgeStyle = DiagramEdgeStyle.Solid,
)

data class DiagramSubgraph(
    val id: String,
    val title: String,
    val nodes: List<String>,
)

data class SequenceParticipant(
    val id: String,
    val label: String,
)

data class SequenceMessage(
    val from: String,
    val to: String,
    val label: String,
    val dashed: Boolean = false,
)

data class SequenceNote(
    val participants: List<String>,
    val text: String,
)

sealed interface ParsedDiagram {
    data class Flowchart(
        val direction: DiagramDirection,
        val nodes: List<DiagramNode>,
        val edges: List<DiagramEdge>,
        val subgraphs: List<DiagramSubgraph>,
        val isState: Boolean = false,
    ) : ParsedDiagram

    data class Sequence(
        val participants: List<SequenceParticipant>,
        val messages: List<SequenceMessage>,
        val notes: List<SequenceNote>,
    ) : ParsedDiagram

    data class Raw(val source: String) : ParsedDiagram
}

object MermaidDiagramParser {
    private val HeaderFlow = Regex("""^(?:graph|flowchart)\s+(LR|RL|TD|TB|BT)\b""", RegexOption.IGNORE_CASE)
    private val SubgraphStart = Regex("""^subgraph\s+(.*)$""", RegexOption.IGNORE_CASE)
    private val ParticipantDecl = Regex("""^(?:participant|actor)\s+([A-Za-z0-9_.-]+)(?:\s+as\s+(.+))?$""", RegexOption.IGNORE_CASE)
    private val SeqMessage = Regex("""^([A-Za-z0-9_.]+(?:-[A-Za-z0-9_.]+)*)\s*(-->>|->>|-->|->)\s*([A-Za-z0-9_.]+(?:-[A-Za-z0-9_.]+)*)\s*:\s*(.*)$""")
    private val SeqNote = Regex("""^Note\s+(?:over|left\s+of|right\s+of)\s+([^:]+)\s*:\s*(.*)$""", RegexOption.IGNORE_CASE)
    private val StateAlias = Regex("""^state\s+"([^"]+)"\s+as\s+([A-Za-z0-9_.-]+)$""", RegexOption.IGNORE_CASE)
    private val StateEdge = Regex("""^(\[\*\]|[A-Za-z0-9_.-]+)\s*-->\s*(\[\*\]|[A-Za-z0-9_.-]+)(?:\s*:\s*(.*))?$""")
    private val EdgeSplit = Regex("""\s*(-->\s*\|[^|]*\||-\.->\s*\|[^|]*\||==>\s*\|[^|]*\||--\s+[^-]+?\s+-->|-\.\s+[^.]+?\s+\.->|==\s+[^=]+?\s+==>|-\.->|-->|--->|==>|---)\s*""")
    private val DirectivePrefix = Regex("""^(?:style|classDef|class|click|linkStyle|direction|accTitle|accDescr)\b""", RegexOption.IGNORE_CASE)

    fun parse(source: String): ParsedDiagram {
        val lines = source.replace("\r\n", "\n").lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("%%") }
        if (lines.isEmpty()) return ParsedDiagram.Raw(source)
        val first = lines.first()
        return when {
            first.startsWith("sequenceDiagram", ignoreCase = true) -> parseSequence(lines.drop(1), source)
            first.startsWith("stateDiagram", ignoreCase = true) -> parseState(lines.drop(1), source)
            HeaderFlow.containsMatchIn(first) -> {
                val dirToken = HeaderFlow.find(first)?.groupValues?.get(1)?.uppercase() ?: "LR"
                val direction = when (dirToken) {
                    "RL" -> DiagramDirection.RL
                    "TD", "TB" -> DiagramDirection.TD
                    "BT" -> DiagramDirection.BT
                    else -> DiagramDirection.LR
                }
                parseFlowchart(lines.drop(1), direction, source)
            }
            lines.any { EdgeSplit.containsMatchIn(it) } -> parseFlowchart(lines, DiagramDirection.LR, source)
            else -> ParsedDiagram.Raw(source)
        }
    }

    private fun parseFlowchart(lines: List<String>, direction: DiagramDirection, source: String): ParsedDiagram {
        val nodes = LinkedHashMap<String, DiagramNode>()
        val edges = ArrayList<DiagramEdge>()
        val subgraphs = ArrayList<DiagramSubgraph>()
        val subgraphStack = ArrayDeque<Pair<String, String>>()
        val subgraphMembers = LinkedHashMap<String, LinkedHashSet<String>>()
        val subgraphTitles = LinkedHashMap<String, String>()

        fun registerNode(raw: String): String? {
            val parsed = parseNodeToken(raw) ?: return null
            val currentSub = subgraphStack.lastOrNull()?.first
            val existing = nodes[parsed.id]
            val merged = if (existing == null) {
                parsed.copy(subgraph = currentSub)
            } else {
                val keepLabel = existing.label != existing.id && parsed.label == parsed.id
                val keepShape = existing.shape != DiagramNodeShape.Rounded && parsed.shape == DiagramNodeShape.Rounded
                existing.copy(
                    label = if (keepLabel) existing.label else parsed.label,
                    shape = if (keepShape) existing.shape else parsed.shape,
                    subgraph = existing.subgraph ?: currentSub,
                )
            }
            nodes[parsed.id] = merged
            if (currentSub != null) subgraphMembers.getOrPut(currentSub) { LinkedHashSet() } += parsed.id
            return parsed.id
        }

        for (rawLine in lines) {
            val line = rawLine.trimEnd(';').trim()
            if (line.isEmpty() || DirectivePrefix.containsMatchIn(line)) continue
            if (line.equals("end", ignoreCase = true)) {
                if (subgraphStack.isNotEmpty()) subgraphStack.removeLast()
                continue
            }
            SubgraphStart.matchEntire(line)?.let { match ->
                val spec = match.groupValues[1].trim()
                val bracket = Regex("""^([A-Za-z0-9_.-]+)\s*\[(.+)\]$""").matchEntire(spec)
                val id = bracket?.groupValues?.get(1) ?: spec.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "group-${subgraphTitles.size + 1}" }
                val title = (bracket?.groupValues?.get(2) ?: spec).trim().trim('"')
                subgraphTitles[id] = title
                if (id !in subgraphMembers) subgraphMembers[id] = LinkedHashSet()
                subgraphStack.addLast(id to title)
                continue
            }
            val matches = EdgeSplit.findAll(line).toList()
            if (matches.isEmpty()) {
                registerNode(line)
                continue
            }
            val segments = ArrayList<String>()
            var cursor = 0
            for (m in matches) {
                segments += line.substring(cursor, m.range.first).trim()
                cursor = m.range.last + 1
            }
            segments += line.substring(cursor).trim()
            val chainIds = segments.map { seg -> seg.split('&').mapNotNull { registerNode(it.trim()) } }
            for (i in matches.indices) {
                val (style, label) = parseConnector(matches[i].value.trim())
                val fromList = chainIds[i]
                val toList = chainIds[i + 1]
                for (f in fromList) {
                    for (t in toList) {
                        edges += DiagramEdge(f, t, label, style)
                    }
                }
            }
        }
        subgraphTitles.forEach { (id, title) ->
            val members = subgraphMembers[id].orEmpty().toList()
            if (members.isNotEmpty()) subgraphs += DiagramSubgraph(id, title, members)
        }
        if (nodes.isEmpty()) return ParsedDiagram.Raw(source)
        return ParsedDiagram.Flowchart(direction, nodes.values.toList(), edges, subgraphs)
    }

    private fun parseState(lines: List<String>, source: String): ParsedDiagram {
        val nodes = LinkedHashMap<String, DiagramNode>()
        val edges = ArrayList<DiagramEdge>()
        var startCounter = 0
        var endCounter = 0
        fun ensureNode(raw: String, isSource: Boolean): String {
            if (raw == "[*]") {
                val id = if (isSource) "__start_${++startCounter}" else "__end_${++endCounter}"
                nodes[id] = DiagramNode(id, if (isSource) "Start" else "End", DiagramNodeShape.StartEnd)
                return id
            }
            return nodes.getOrPut(raw) { DiagramNode(raw, raw, DiagramNodeShape.Rounded) }.id
        }
        for (rawLine in lines) {
            val line = rawLine.trimEnd(';').trim()
            if (line.isEmpty() || DirectivePrefix.containsMatchIn(line)) continue
            StateAlias.matchEntire(line)?.let { match ->
                val label = match.groupValues[1].trim()
                val id = match.groupValues[2].trim()
                nodes[id] = DiagramNode(id, label, DiagramNodeShape.Rounded)
                continue
            }
            StateEdge.matchEntire(line)?.let { match ->
                val from = ensureNode(match.groupValues[1], isSource = true)
                val to = ensureNode(match.groupValues[2], isSource = false)
                val label = match.groupValues[3].trim()
                edges += DiagramEdge(from, to, label, DiagramEdgeStyle.Solid)
            }
        }
        if (nodes.isEmpty()) return ParsedDiagram.Raw(source)
        return ParsedDiagram.Flowchart(DiagramDirection.LR, nodes.values.toList(), edges, emptyList(), isState = true)
    }

    private fun parseSequence(lines: List<String>, source: String): ParsedDiagram {
        val participants = LinkedHashMap<String, SequenceParticipant>()
        val messages = ArrayList<SequenceMessage>()
        val notes = ArrayList<SequenceNote>()
        fun ensureParticipant(id: String, label: String? = null) {
            val existing = participants[id]
            if (existing == null) {
                participants[id] = SequenceParticipant(id, (label ?: id).trim().trim('"'))
            } else if (label != null) {
                participants[id] = existing.copy(label = label.trim().trim('"'))
            }
        }
        for (rawLine in lines) {
            val line = rawLine.trimEnd(';').trim()
            if (line.isEmpty()) continue
            ParticipantDecl.matchEntire(line)?.let { match ->
                val id = match.groupValues[1]
                val label = match.groupValues[2].takeIf { it.isNotBlank() }
                ensureParticipant(id, label)
                continue
            }
            SeqNote.matchEntire(line)?.let { match ->
                val targets = match.groupValues[1].split(',').map { it.trim() }.filter(String::isNotEmpty)
                targets.forEach { ensureParticipant(it) }
                notes += SequenceNote(targets, match.groupValues[2].trim())
                continue
            }
            SeqMessage.matchEntire(line)?.let { match ->
                val from = match.groupValues[1]
                val arrow = match.groupValues[2]
                val to = match.groupValues[3]
                val label = match.groupValues[4].trim()
                ensureParticipant(from)
                ensureParticipant(to)
                messages += SequenceMessage(from, to, label, dashed = arrow.startsWith("--"))
            }
        }
        if (participants.isEmpty() || (messages.isEmpty() && notes.isEmpty())) return ParsedDiagram.Raw(source)
        return ParsedDiagram.Sequence(participants.values.toList(), messages, notes)
    }

    private fun parseConnector(raw: String): Pair<DiagramEdgeStyle, String> {
        val pipe = Regex("""\|([^|]*)\|""").find(raw)?.groupValues?.get(1)?.trim()?.removeSurrounding("\"")
        if (pipe != null) {
            val style = when {
                raw.startsWith("-.") -> DiagramEdgeStyle.Dashed
                raw.startsWith("==") -> DiagramEdgeStyle.Thick
                else -> DiagramEdgeStyle.Solid
            }
            return style to pipe
        }
        Regex("""^--\s+(.+?)\s+-->$""").matchEntire(raw)?.let { return DiagramEdgeStyle.Solid to it.groupValues[1].trim().removeSurrounding("\"") }
        Regex("""^-\.\s+(.+?)\s+\.->$""").matchEntire(raw)?.let { return DiagramEdgeStyle.Dashed to it.groupValues[1].trim().removeSurrounding("\"") }
        Regex("""^==\s+(.+?)\s+==>$""").matchEntire(raw)?.let { return DiagramEdgeStyle.Thick to it.groupValues[1].trim().removeSurrounding("\"") }
        val style = when {
            raw.startsWith("-.") -> DiagramEdgeStyle.Dashed
            raw.startsWith("==") -> DiagramEdgeStyle.Thick
            raw == "---" -> DiagramEdgeStyle.Line
            else -> DiagramEdgeStyle.Solid
        }
        return style to ""
    }

    private fun parseNodeToken(raw: String): DiagramNode? {
        val cleaned = raw.trim().substringBefore(":::").trim()
        if (cleaned.isEmpty()) return null
        val patterns: List<Pair<Regex, DiagramNodeShape>> = listOf(
            Regex("""^([A-Za-z0-9_.-]+)\s*\(\[(.+)\]\)$""") to DiagramNodeShape.Stadium,
            Regex("""^([A-Za-z0-9_.-]+)\s*\[\((.+)\)\]$""") to DiagramNodeShape.Database,
            Regex("""^([A-Za-z0-9_.-]+)\s*\[\[(.+)\]\]$""") to DiagramNodeShape.Subroutine,
            Regex("""^([A-Za-z0-9_.-]+)\s*\(\((.+)\)\)$""") to DiagramNodeShape.Circle,
            Regex("""^([A-Za-z0-9_.-]+)\s*\{(.+)\}$""") to DiagramNodeShape.Diamond,
            Regex("""^([A-Za-z0-9_.-]+)\s*\[(.+)\]$""") to DiagramNodeShape.Rect,
            Regex("""^([A-Za-z0-9_.-]+)\s*\((.+)\)$""") to DiagramNodeShape.Rounded,
        )
        for ((regex, shape) in patterns) {
            val match = regex.matchEntire(cleaned) ?: continue
            val id = match.groupValues[1].trim()
            val label = cleanLabel(match.groupValues[2])
            return DiagramNode(id, label.ifEmpty { id }, shape)
        }
        val bare = Regex("""^([A-Za-z0-9_.-]+)$""").matchEntire(cleaned) ?: return null
        val id = bare.groupValues[1]
        return DiagramNode(id, id, DiagramNodeShape.Rounded)
    }

    private fun cleanLabel(raw: String): String = raw.trim()
        .removeSurrounding("\"")
        .replace("<br/>", "\n", ignoreCase = true)
        .replace("<br />", "\n", ignoreCase = true)
        .replace("<br>", "\n", ignoreCase = true)
        .trim()
}

@Composable
fun MarkdownDiagram(
    info: String,
    source: String,
    modifier: Modifier = Modifier,
    tag: String = "markdown-diagram",
) {
    val look = rememberMarkdownLook()
    val colors = look.colors
    val parsed = remember(source) { MermaidDiagramParser.parse(source) }
    var showSource by remember(source) { mutableStateOf(false) }

    val badge = when (parsed) {
        is ParsedDiagram.Flowchart -> if (parsed.isState) {
            "State diagram · ${parsed.nodes.size} states"
        } else {
            "Architecture diagram · ${parsed.nodes.size} nodes · ${parsed.edges.size} links"
        }
        is ParsedDiagram.Sequence -> "Sequence diagram · ${parsed.participants.size} actors · ${parsed.messages.size} steps"
        is ParsedDiagram.Raw -> "Diagram (${info.ifBlank { "mermaid" }})"
    }

    val frameShape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(frameShape)
            .background(colors.surfaceAlt.copy(alpha = 0.58f))
            .border(MachineSignal.Stroke.hairline, colors.lineSubtle.copy(alpha = 0.65f), frameShape)
            .testTag(tag)
            .semantics { contentDescription = badge },
    ) {
        if (showSource || parsed is ParsedDiagram.Raw) {
            CodeViewer(
                text = source,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = if (parsed !is ParsedDiagram.Raw) MachineSignal.Space.s5 else 0.dp)
                    .heightIn(min = 64.dp, max = 320.dp)
                    .height((source.lines().size * 20 + 24).coerceIn(64, 320).dp),
                language = CodeLanguage.forId(info),
                showGutter = false,
                tag = "$tag-source",
            )
        } else {
            Box(Modifier.fillMaxWidth().padding(vertical = MachineSignal.Space.s3, horizontal = MachineSignal.Space.s2)) {
                when (parsed) {
                    is ParsedDiagram.Flowchart -> FlowchartDiagramCanvas(parsed, colors, look.fonts, "$tag-canvas")
                    is ParsedDiagram.Sequence -> SequenceDiagramCanvas(parsed, colors, look.fonts, "$tag-canvas")
                    is ParsedDiagram.Raw -> Unit
                }
            }
        }
        if (parsed !is ParsedDiagram.Raw) {
            BasicText(
                text = if (showSource) "Diagram" else "Source",
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(MachineSignal.Space.s2)
                    .clip(RoundedCornerShape(4.dp))
                    .background(colors.surface.copy(alpha = 0.72f))
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable { showSource = !showSource }
                    .padding(horizontal = 6.dp, vertical = 2.dp)
                    .testTag("$tag-toggle"),
                style = TextStyle(
                    color = colors.textMuted.copy(alpha = 0.85f),
                    fontFamily = look.fonts.ui,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
    }
}

private data class PositionedNode(
    val node: DiagramNode,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val layer: Int,
) {
    val centerX: Float get() = x + width / 2f
    val centerY: Float get() = y + height / 2f
    val right: Float get() = x + width
    val bottom: Float get() = y + height
}

@Composable
private fun FlowchartDiagramCanvas(
    diagram: ParsedDiagram.Flowchart,
    colors: MachineSignalColors,
    fonts: MachineSignalFonts,
    tag: String,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val nodeTextStyle = remember(colors, fonts) {
        TextStyle(
            color = colors.textStrong,
            fontFamily = fonts.ui,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            lineHeight = 16.sp,
        )
    }
    val edgeLabelStyle = remember(colors, fonts) {
        TextStyle(
            color = colors.textMuted,
            fontFamily = fonts.ui,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
    }
    val groupLabelStyle = remember(colors, fonts) {
        TextStyle(
            color = colors.textMuted,
            fontFamily = fonts.ui,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }

    val horizontal = diagram.direction == DiagramDirection.LR || diagram.direction == DiagramDirection.RL
    val reversed = diagram.direction == DiagramDirection.RL || diagram.direction == DiagramDirection.BT

    val layout = remember(diagram, density.density, fonts, colors) {
        val ranks = computeLayers(diagram.nodes, diagram.edges)
        val maxRank = ranks.values.maxOrNull() ?: 0
        val effectiveRanks = if (reversed) ranks.mapValues { maxRank - it.value } else ranks
        val grouped = diagram.nodes.groupBy { effectiveRanks[it.id] ?: 0 }
        val sortedLayers = grouped.keys.sorted().map { layerIdx -> layerIdx to grouped.getValue(layerIdx) }

        val padX = with(density) { 14.dp.toPx() }
        val padY = with(density) { 10.dp.toPx() }
        val minW = with(density) { 96.dp.toPx() }
        val maxW = with(density) { 210.dp.toPx() }
        val minH = with(density) { 42.dp.toPx() }
        val startSize = with(density) { 20.dp.toPx() }
        val layerGap = with(density) { if (horizontal) 64.dp.toPx() else 52.dp.toPx() }
        val siblingGap = with(density) { if (horizontal) 22.dp.toPx() else 28.dp.toPx() }
        val margin = with(density) { 28.dp.toPx() }

        val measuredSizes = diagram.nodes.associate { node ->
            if (node.shape == DiagramNodeShape.StartEnd) {
                node.id to (startSize to startSize)
            } else {
                val res = measurer.measure(
                    text = node.label,
                    style = nodeTextStyle,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 3,
                    constraints = Constraints(maxWidth = (maxW - padX * 2).toInt().coerceAtLeast(48)),
                )
                val extra = if (node.shape == DiagramNodeShape.Diamond) with(density) { 26.dp.toPx() } else 0f
                val w = max(minW, res.size.width + padX * 2 + extra)
                val h = max(minH, res.size.height + padY * 2 + (if (node.shape == DiagramNodeShape.Diamond) with(density) { 16.dp.toPx() } else 0f))
                node.id to (w to h)
            }
        }

        // Barycenter ordering per layer for cleaner crossing reduction.
        val orderInLayer = HashMap<String, Int>()
        val orderedLayers = ArrayList<Pair<Int, List<DiagramNode>>>()
        val incoming = diagram.edges.groupBy({ it.to }, { it.from })
        for ((layerIdx, layerNodes) in sortedLayers) {
            val ordered = if (orderedLayers.isEmpty()) {
                layerNodes
            } else {
                layerNodes.sortedWith(compareBy { node ->
                    val preds = incoming[node.id].orEmpty().mapNotNull(orderInLayer::get)
                    if (preds.isEmpty()) Double.MAX_VALUE else preds.average()
                })
            }
            ordered.forEachIndexed { idx, node -> orderInLayer[node.id] = idx }
            orderedLayers += layerIdx to ordered
        }

        val positioned = LinkedHashMap<String, PositionedNode>()
        var cursor = margin
        var crossMax = 0f

        if (horizontal) {
            val layerHeights = orderedLayers.map { (_, layer) ->
                layer.sumOf { (measuredSizes[it.id]?.second ?: minH).toDouble() }.toFloat() +
                    siblingGap * (layer.size - 1).coerceAtLeast(0)
            }
            val maxLayerHeight = layerHeights.maxOrNull() ?: minH
            crossMax = maxLayerHeight + margin * 2
            orderedLayers.forEachIndexed { idx, (layerIdx, layer) ->
                val layerWidth = layer.maxOfOrNull { measuredSizes[it.id]?.first ?: minW } ?: minW
                var y = margin + (maxLayerHeight - layerHeights[idx]) / 2f
                for (node in layer) {
                    val (w, h) = measuredSizes[node.id] ?: (minW to minH)
                    positioned[node.id] = PositionedNode(node, cursor + (layerWidth - w) / 2f, y, w, h, layerIdx)
                    y += h + siblingGap
                }
                cursor += layerWidth + layerGap
            }
            val totalW = (cursor - layerGap + margin).coerceAtLeast(minW + margin * 2)
            Triple(positioned, totalW, crossMax)
        } else {
            val layerWidths = orderedLayers.map { (_, layer) ->
                layer.sumOf { (measuredSizes[it.id]?.first ?: minW).toDouble() }.toFloat() +
                    siblingGap * (layer.size - 1).coerceAtLeast(0)
            }
            val maxLayerWidth = layerWidths.maxOrNull() ?: minW
            crossMax = maxLayerWidth + margin * 2
            orderedLayers.forEachIndexed { idx, (layerIdx, layer) ->
                val layerHeight = layer.maxOfOrNull { measuredSizes[it.id]?.second ?: minH } ?: minH
                var x = margin + (maxLayerWidth - layerWidths[idx]) / 2f
                for (node in layer) {
                    val (w, h) = measuredSizes[node.id] ?: (minW to minH)
                    positioned[node.id] = PositionedNode(node, x, cursor + (layerHeight - h) / 2f, w, h, layerIdx)
                    x += w + siblingGap
                }
                cursor += layerHeight + layerGap
            }
            val totalH = (cursor - layerGap + margin).coerceAtLeast(minH + margin * 2)
            Triple(positioned, crossMax, totalH)
        }
    }

    val (positioned, canvasW, canvasH) = layout
    val widthDp = with(density) { canvasW.toDp() }
    val heightDp = with(density) { canvasH.toDp() }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(MachineSignal.Space.s2),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .size(width = widthDp, height = heightDp)
                .testTag(tag),
        ) {
            val subPad = 14.dp.toPx()
            val subTop = 22.dp.toPx()
            for (sub in diagram.subgraphs) {
                val members = sub.nodes.mapNotNull(positioned::get)
                if (members.isEmpty()) continue
                val minX = members.minOf { it.x } - subPad
                val minY = members.minOf { it.y } - subTop
                val maxX = members.maxOf { it.right } + subPad
                val maxY = members.maxOf { it.bottom } + subPad
                drawRoundRect(
                    color = colors.raised.copy(alpha = 0.45f),
                    topLeft = Offset(minX, minY),
                    size = Size(maxX - minX, maxY - minY),
                    cornerRadius = CornerRadius(8.dp.toPx()),
                )
                drawRoundRect(
                    color = colors.lineSubtle,
                    topLeft = Offset(minX, minY),
                    size = Size(maxX - minX, maxY - minY),
                    cornerRadius = CornerRadius(8.dp.toPx()),
                    style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))),
                )
                val titleRes = measurer.measure(sub.title.uppercase(), style = groupLabelStyle, maxLines = 1)
                drawText(titleRes, topLeft = Offset(minX + 8.dp.toPx(), minY + 5.dp.toPx()))
            }

            // Draw edges underneath nodes
            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 5f))
            for (edge in diagram.edges) {
                val from = positioned[edge.from] ?: continue
                val to = positioned[edge.to] ?: continue
                val isBackEdge = if (horizontal) to.centerX <= from.centerX else to.centerY <= from.centerY
                val start = if (horizontal) {
                    if (!isBackEdge) Offset(from.right, from.centerY) else Offset(from.centerX, from.bottom)
                } else {
                    if (!isBackEdge) Offset(from.centerX, from.bottom) else Offset(from.right, from.centerY)
                }
                val end = if (horizontal) {
                    if (!isBackEdge) Offset(to.x, to.centerY) else Offset(to.centerX, to.bottom)
                } else {
                    if (!isBackEdge) Offset(to.centerX, to.y) else Offset(to.right, to.centerY)
                }
                val path = Path()
                path.moveTo(start.x, start.y)
                val ctrl1: Offset
                val ctrl2: Offset
                if (isBackEdge) {
                    val bulge = 32.dp.toPx()
                    ctrl1 = if (horizontal) Offset(start.x, max(from.bottom, to.bottom) + bulge) else Offset(max(from.right, to.right) + bulge, start.y)
                    ctrl2 = if (horizontal) Offset(end.x, max(from.bottom, to.bottom) + bulge) else Offset(max(from.right, to.right) + bulge, end.y)
                } else if (horizontal) {
                    val midX = (start.x + end.x) / 2f
                    ctrl1 = Offset(midX, start.y)
                    ctrl2 = Offset(midX, end.y)
                } else {
                    val midY = (start.y + end.y) / 2f
                    ctrl1 = Offset(start.x, midY)
                    ctrl2 = Offset(end.x, midY)
                }
                path.cubicTo(ctrl1.x, ctrl1.y, ctrl2.x, ctrl2.y, end.x, end.y)

                val strokeColor = when (edge.style) {
                    DiagramEdgeStyle.Thick -> colors.accent.copy(alpha = 0.82f)
                    DiagramEdgeStyle.Dashed -> colors.textMuted.copy(alpha = 0.65f)
                    else -> colors.line.copy(alpha = 0.85f)
                }
                val strokeWidth = if (edge.style == DiagramEdgeStyle.Thick) 2.dp.toPx() else 1.25.dp.toPx()
                drawPath(
                    path = path,
                    color = strokeColor,
                    style = Stroke(
                        width = strokeWidth,
                        pathEffect = if (edge.style == DiagramEdgeStyle.Dashed) dashEffect else null,
                    ),
                )
                if (edge.style != DiagramEdgeStyle.Line) {
                    drawArrowhead(ctrl2, end, strokeColor, sizePx = 7.dp.toPx())
                }
                if (edge.label.isNotBlank()) {
                    val mid = cubicPoint(start, ctrl1, ctrl2, end, 0.5f)
                    val measured = measurer.measure(edge.label, style = edgeLabelStyle, maxLines = 1)
                    val lpX = 5.dp.toPx()
                    val lpY = 2.dp.toPx()
                    val bgW = measured.size.width + lpX * 2
                    val bgH = measured.size.height + lpY * 2
                    drawRoundRect(
                        color = colors.surfaceAlt,
                        topLeft = Offset(mid.x - bgW / 2f, mid.y - bgH / 2f),
                        size = Size(bgW, bgH),
                        cornerRadius = CornerRadius(4.dp.toPx()),
                    )
                    drawRoundRect(
                        color = colors.lineSubtle,
                        topLeft = Offset(mid.x - bgW / 2f, mid.y - bgH / 2f),
                        size = Size(bgW, bgH),
                        cornerRadius = CornerRadius(4.dp.toPx()),
                        style = Stroke(width = 0.8.dp.toPx()),
                    )
                    drawText(measured, topLeft = Offset(mid.x - measured.size.width / 2f, mid.y - measured.size.height / 2f))
                }
            }

            // Draw nodes
            for (pos in positioned.values) {
                val accent = nodeAccentColor(pos.node, colors)
                val fill = when {
                    pos.node.shape == DiagramNodeShape.StartEnd -> colors.textStrong
                    accent != null -> accent.copy(alpha = 0.08f)
                    else -> colors.surface
                }
                val border = accent?.copy(alpha = 0.45f) ?: colors.line.copy(alpha = 0.85f)
                drawDiagramNodeShape(pos, fill, border, accent)
                if (pos.node.shape != DiagramNodeShape.StartEnd) {
                    val maxTextW = (pos.width - 16.dp.toPx()).toInt().coerceAtLeast(32)
                    val textLayout = measurer.measure(
                        text = pos.node.label,
                        style = nodeTextStyle,
                        overflow = TextOverflow.Ellipsis,
                        maxLines = 3,
                        constraints = Constraints(maxWidth = maxTextW),
                    )
                    drawText(
                        textLayoutResult = textLayout,
                        topLeft = Offset(
                            pos.centerX - textLayout.size.width / 2f,
                            pos.centerY - textLayout.size.height / 2f,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun SequenceDiagramCanvas(
    diagram: ParsedDiagram.Sequence,
    colors: MachineSignalColors,
    fonts: MachineSignalFonts,
    tag: String,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val actorStyle = remember(colors, fonts) {
        TextStyle(color = colors.textStrong, fontFamily = fonts.ui, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    }
    val msgStyle = remember(colors, fonts) {
        TextStyle(color = colors.textStrong, fontFamily = fonts.ui, fontSize = 11.sp, textAlign = TextAlign.Center)
    }
    val noteStyle = remember(colors, fonts) {
        TextStyle(color = colors.textMuted, fontFamily = fonts.ui, fontSize = 11.sp, textAlign = TextAlign.Center)
    }

    val colGap = with(density) { 150.dp.toPx() }
    val boxW = with(density) { 116.dp.toPx() }
    val boxH = with(density) { 36.dp.toPx() }
    val rowH = with(density) { 42.dp.toPx() }
    val margin = with(density) { 24.dp.toPx() }

    val participantCount = diagram.participants.size.coerceAtLeast(1)
    val totalSteps = diagram.messages.size + diagram.notes.size
    val canvasW = margin * 2 + boxW + (participantCount - 1) * colGap
    val canvasH = margin * 2 + boxH * 2 + (totalSteps + 1) * rowH

    val widthDp = with(density) { canvasW.toDp() }
    val heightDp = with(density) { canvasH.toDp() }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(MachineSignal.Space.s2),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .size(width = widthDp, height = heightDp)
                .testTag(tag),
        ) {
            val centers = diagram.participants.mapIndexed { idx, p ->
                p.id to (margin + boxW / 2f + idx * colGap)
            }.toMap()
            val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 5f))
            val topY = margin
            val bottomY = canvasH - margin - boxH

            // Lifelines & headers
            for (p in diagram.participants) {
                val cx = centers.getValue(p.id)
                drawLine(
                    color = colors.lineSubtle,
                    start = Offset(cx, topY + boxH),
                    end = Offset(cx, bottomY),
                    strokeWidth = 1.2.dp.toPx(),
                    pathEffect = dash,
                )
                listOf(topY, bottomY).forEach { y ->
                    drawRoundRect(
                        color = colors.surface,
                        topLeft = Offset(cx - boxW / 2f, y),
                        size = Size(boxW, boxH),
                        cornerRadius = CornerRadius(6.dp.toPx()),
                    )
                    drawRoundRect(
                        color = colors.line,
                        topLeft = Offset(cx - boxW / 2f, y),
                        size = Size(boxW, boxH),
                        cornerRadius = CornerRadius(6.dp.toPx()),
                        style = Stroke(width = 1.2.dp.toPx()),
                    )
                    val layout = measurer.measure(
                        p.label,
                        style = actorStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        constraints = Constraints(maxWidth = (boxW - 12.dp.toPx()).toInt()),
                    )
                    drawText(layout, topLeft = Offset(cx - layout.size.width / 2f, y + (boxH - layout.size.height) / 2f))
                }
            }

            // Messages
            var y = topY + boxH + rowH * 0.85f
            for (msg in diagram.messages) {
                val fromX = centers[msg.from] ?: continue
                val toX = centers[msg.to] ?: continue
                val lineColor = if (msg.dashed) colors.textMuted else colors.accent
                if (fromX == toX) {
                    val loop = 28.dp.toPx()
                    val path = Path().apply {
                        moveTo(fromX, y)
                        lineTo(fromX + loop, y)
                        lineTo(fromX + loop, y + 16.dp.toPx())
                        lineTo(fromX, y + 16.dp.toPx())
                    }
                    drawPath(path, lineColor, style = Stroke(1.4.dp.toPx(), pathEffect = if (msg.dashed) dash else null))
                    drawArrowhead(Offset(fromX + loop, y + 16.dp.toPx()), Offset(fromX, y + 16.dp.toPx()), lineColor, 6.dp.toPx())
                } else {
                    drawLine(
                        color = lineColor,
                        start = Offset(fromX, y),
                        end = Offset(toX, y),
                        strokeWidth = 1.5.dp.toPx(),
                        pathEffect = if (msg.dashed) dash else null,
                    )
                    drawArrowhead(Offset(fromX, y), Offset(toX, y), lineColor, 7.dp.toPx())
                }
                if (msg.label.isNotBlank()) {
                    val midX = if (fromX == toX) fromX + 34.dp.toPx() else (fromX + toX) / 2f
                    val measured = measurer.measure(msg.label, style = msgStyle, maxLines = 1)
                    drawText(measured, topLeft = Offset(midX - measured.size.width / 2f, y - measured.size.height - 4.dp.toPx()))
                }
                y += rowH
            }

            // Notes
            for (note in diagram.notes) {
                val xs = note.participants.mapNotNull(centers::get)
                if (xs.isEmpty()) continue
                val minX = xs.min() - 48.dp.toPx()
                val maxX = xs.max() + 48.dp.toPx()
                val noteH = 28.dp.toPx()
                drawRoundRect(
                    color = colors.source.copy(alpha = 0.12f),
                    topLeft = Offset(minX, y - noteH / 2f),
                    size = Size(maxX - minX, noteH),
                    cornerRadius = CornerRadius(5.dp.toPx()),
                )
                drawRoundRect(
                    color = colors.source.copy(alpha = 0.4f),
                    topLeft = Offset(minX, y - noteH / 2f),
                    size = Size(maxX - minX, noteH),
                    cornerRadius = CornerRadius(5.dp.toPx()),
                    style = Stroke(1.dp.toPx()),
                )
                val measured = measurer.measure(note.text, style = noteStyle, maxLines = 1)
                drawText(measured, topLeft = Offset((minX + maxX - measured.size.width) / 2f, y - measured.size.height / 2f))
                y += rowH
            }
        }
    }
}

private fun DrawScope.drawDiagramNodeShape(
    pos: PositionedNode,
    fill: Color,
    border: Color,
    accent: Color?,
) {
    val stroke = Stroke(width = 1.4.dp.toPx())
    when (pos.node.shape) {
        DiagramNodeShape.StartEnd -> {
            drawCircle(color = fill, radius = pos.width / 2f, center = Offset(pos.centerX, pos.centerY))
        }
        DiagramNodeShape.Circle -> {
            val radius = max(pos.width, pos.height) / 2f
            drawCircle(color = fill, radius = radius, center = Offset(pos.centerX, pos.centerY))
            drawCircle(color = border, radius = radius, center = Offset(pos.centerX, pos.centerY), style = stroke)
        }
        DiagramNodeShape.Diamond -> {
            val path = Path().apply {
                moveTo(pos.centerX, pos.y)
                lineTo(pos.right, pos.centerY)
                lineTo(pos.centerX, pos.bottom)
                lineTo(pos.x, pos.centerY)
                close()
            }
            drawPath(path, fill)
            drawPath(path, border, style = stroke)
        }
        DiagramNodeShape.Database -> {
            val cap = 7.dp.toPx()
            drawRoundRect(
                color = fill,
                topLeft = Offset(pos.x, pos.y + cap / 2f),
                size = Size(pos.width, pos.height - cap),
                cornerRadius = CornerRadius(8.dp.toPx()),
            )
            drawRoundRect(
                color = border,
                topLeft = Offset(pos.x, pos.y + cap / 2f),
                size = Size(pos.width, pos.height - cap),
                cornerRadius = CornerRadius(8.dp.toPx()),
                style = stroke,
            )
            drawOval(color = fill, topLeft = Offset(pos.x, pos.y), size = Size(pos.width, cap * 1.4f))
            drawOval(color = border, topLeft = Offset(pos.x, pos.y), size = Size(pos.width, cap * 1.4f), style = stroke)
        }
        DiagramNodeShape.Stadium -> {
            val r = CornerRadius(pos.height / 2f)
            drawRoundRect(color = fill, topLeft = Offset(pos.x, pos.y), size = Size(pos.width, pos.height), cornerRadius = r)
            drawRoundRect(color = border, topLeft = Offset(pos.x, pos.y), size = Size(pos.width, pos.height), cornerRadius = r, style = stroke)
        }
        DiagramNodeShape.Subroutine -> {
            val r = CornerRadius(6.dp.toPx())
            val inset = 7.dp.toPx()
            drawRoundRect(color = fill, topLeft = Offset(pos.x, pos.y), size = Size(pos.width, pos.height), cornerRadius = r)
            drawRoundRect(color = border, topLeft = Offset(pos.x, pos.y), size = Size(pos.width, pos.height), cornerRadius = r, style = stroke)
            drawLine(border, Offset(pos.x + inset, pos.y), Offset(pos.x + inset, pos.bottom), strokeWidth = 1.dp.toPx())
            drawLine(border, Offset(pos.right - inset, pos.y), Offset(pos.right - inset, pos.bottom), strokeWidth = 1.dp.toPx())
        }
        DiagramNodeShape.Rect, DiagramNodeShape.Rounded -> {
            val r = CornerRadius(if (pos.node.shape == DiagramNodeShape.Rect) 4.dp.toPx() else 8.dp.toPx())
            drawRoundRect(color = fill, topLeft = Offset(pos.x, pos.y), size = Size(pos.width, pos.height), cornerRadius = r)
            drawRoundRect(color = border, topLeft = Offset(pos.x, pos.y), size = Size(pos.width, pos.height), cornerRadius = r, style = stroke)
            if (accent != null) {
                drawRoundRect(
                    color = accent,
                    topLeft = Offset(pos.x + 1.dp.toPx(), pos.y + 4.dp.toPx()),
                    size = Size(3.dp.toPx(), pos.height - 8.dp.toPx()),
                    cornerRadius = CornerRadius(2.dp.toPx()),
                )
            }
        }
    }
}

private fun DrawScope.drawArrowhead(from: Offset, tip: Offset, color: Color, sizePx: Float) {
    val angle = atan2((tip.y - from.y).toDouble(), (tip.x - from.x).toDouble())
    val spread = 0.45
    val left = Offset(
        (tip.x - sizePx * cos(angle - spread)).toFloat(),
        (tip.y - sizePx * sin(angle - spread)).toFloat(),
    )
    val right = Offset(
        (tip.x - sizePx * cos(angle + spread)).toFloat(),
        (tip.y - sizePx * sin(angle + spread)).toFloat(),
    )
    val path = Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(left.x, left.y)
        lineTo(right.x, right.y)
        close()
    }
    drawPath(path, color)
}

private fun cubicPoint(p0: Offset, p1: Offset, p2: Offset, p3: Offset, t: Float): Offset {
    val u = 1f - t
    val tt = t * t
    val uu = u * u
    val uuu = uu * u
    val ttt = tt * t
    return Offset(
        x = uuu * p0.x + 3f * uu * t * p1.x + 3f * u * tt * p2.x + ttt * p3.x,
        y = uuu * p0.y + 3f * uu * t * p1.y + 3f * u * tt * p2.y + ttt * p3.y,
    )
}

private fun nodeAccentColor(node: DiagramNode, colors: MachineSignalColors): Color? {
    if (node.shape == DiagramNodeShape.Diamond) return colors.warn
    if (node.shape == DiagramNodeShape.Database) return colors.source
    val lower = node.label.lowercase()
    return when {
        lower.startsWith("done") || "✓" in lower -> colors.ok
        lower.startsWith("doing") || lower.startsWith("active") -> colors.accent
        lower.startsWith("blocked") || lower.startsWith("risk") -> colors.error
        lower.startsWith("decide") || lower.startsWith("decision") -> colors.warn
        else -> null
    }
}

private fun computeLayers(nodes: List<DiagramNode>, edges: List<DiagramEdge>): Map<String, Int> {
    val ids = nodes.map { it.id }
    val idSet = ids.toHashSet()
    val out = ids.associateWith { mutableListOf<String>() }
    val inDegree = ids.associateWith { 0 }.toMutableMap()
    for (edge in edges) {
        if (edge.from in idSet && edge.to in idSet && edge.from != edge.to) {
            out.getValue(edge.from) += edge.to
            inDegree[edge.to] = (inDegree[edge.to] ?: 0) + 1
        }
    }
    val rank = ids.associateWith { 0 }.toMutableMap()
    val queue = ArrayDeque(ids.filter { (inDegree[it] ?: 0) == 0 })
    val visited = HashSet<String>()
    while (queue.isNotEmpty()) {
        val u = queue.removeFirst()
        if (!visited.add(u)) continue
        val nextRank = (rank[u] ?: 0) + 1
        for (v in out.getValue(u)) {
            if (nextRank > (rank[v] ?: 0)) rank[v] = nextRank
            val rem = (inDegree[v] ?: 1) - 1
            inDegree[v] = rem
            if (rem == 0) queue.addLast(v)
        }
    }
    // Cycle-safe fallback for any nodes left in cycles
    for (id in ids) {
        if (id !in visited) {
            val predMax = edges.filter { it.to == id && it.from in visited }.maxOfOrNull { (rank[it.from] ?: 0) + 1 }
            rank[id] = predMax ?: 0
        }
    }
    return rank
}
