package dev.shibasis.reaktor.code.editor.markdown

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.code.editor.SignalMarkdown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MarkdownDiagramTest {
    @Test
    fun parsesFlowchartWithShapesSubgraphsAndLabeledEdges() {
        val source = """
            flowchart LR
              subgraph Core["Core Plane"]
                vision[Vision] --> arch(Architecture)
                arch -. "reviews" .-> dec{Approve?}
              end
              dec -->|Yes| ship([Ship Release])
              ship ==> db[(WorkGraph)]
        """.trimIndent()
        val parsed = assertIs<ParsedDiagram.Flowchart>(MermaidDiagramParser.parse(source))
        assertEquals(DiagramDirection.LR, parsed.direction)
        assertEquals(5, parsed.nodes.size)
        assertEquals(4, parsed.edges.size)
        assertEquals(1, parsed.subgraphs.size)
        assertEquals("Core Plane", parsed.subgraphs.single().title)
        assertEquals(DiagramNodeShape.Diamond, parsed.nodes.first { it.id == "dec" }.shape)
        assertEquals(DiagramNodeShape.Database, parsed.nodes.first { it.id == "db" }.shape)
        assertEquals(DiagramEdgeStyle.Dashed, parsed.edges[1].style)
        assertEquals("reviews", parsed.edges[1].label)
        assertEquals("Yes", parsed.edges[2].label)
        assertEquals(DiagramEdgeStyle.Thick, parsed.edges[3].style)
    }

    @Test
    fun parsesSequenceAndStateDiagrams() {
        val seq = assertIs<ParsedDiagram.Sequence>(
            MermaidDiagramParser.parse(
                """
                sequenceDiagram
                  participant H as Human
                  participant A as Agent
                  H->>A: Edit living plan
                  A-->>H: Sync DAG & appendix
                  Note over H,A: Shared truth
                """.trimIndent(),
            ),
        )
        assertEquals(2, seq.participants.size)
        assertEquals("Human", seq.participants[0].label)
        assertEquals(2, seq.messages.size)
        assertTrue(seq.messages[1].dashed)
        assertEquals(1, seq.notes.size)

        val state = assertIs<ParsedDiagram.Flowchart>(
            MermaidDiagramParser.parse(
                """
                stateDiagram-v2
                  [*] --> Draft
                  Draft --> Approved : human signs off
                  Approved --> [*]
                """.trimIndent(),
            ),
        )
        assertTrue(state.isState)
        assertEquals(3, state.edges.size)
        assertEquals("human signs off", state.edges[1].label)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun signalMarkdownRendersMermaidBlocksAsVisualDiagramsWithSourceToggle() = runComposeUiTest {
        val md = """
            ## Architecture

            ```mermaid
            graph LR
              plan[Living Plan] --> dag[DAG Canvas]
              dag --> agents[Multi-Agent Fleet]
            ```
        """.trimIndent()
        setContent { SignalMarkdown(md, Modifier.size(720.dp, 420.dp), tag = "diag-doc") }
        onNodeWithTag("diag-doc-preview").assertExists()
        onNodeWithTag("diag-doc-code-2-diagram").assertExists()
        onNodeWithTag("diag-doc-code-2-diagram-canvas").assertExists()
        onNodeWithTag("diag-doc-code-2-diagram-toggle").performClick()
        onNodeWithTag("diag-doc-code-2-diagram-source").assertExists()
    }
}
