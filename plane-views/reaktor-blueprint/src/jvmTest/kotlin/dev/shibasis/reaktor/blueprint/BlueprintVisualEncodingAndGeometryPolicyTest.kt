package dev.shibasis.reaktor.blueprint

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlueprintVisualEncodingAndGeometryPolicyTest {
    @Test
    fun automaticRemainsDefaultGeometryPolicy() {
        val options = LayoutOptions()
        assertEquals(GeometryPolicy.Automatic, options.geometryPolicy)
    }

    @Test
    fun anchoredGeometryPolicyPreservesSuppliedCoordinatesAcrossInsertions() {
        val initialPlacements = mapOf(
            "a" to FixedPlacement(x = 120.0, y = 240.0, width = 200.0, height = 80.0),
            "b" to FixedPlacement(x = 460.0, y = 240.0, width = 200.0, height = 80.0),
        )
        val group1 = BlueprintGroup(
            key = "region-1",
            label = "Region 1",
            nodes = listOf(BlueprintNode("a", 0), BlueprintNode("b", 0)),
        )
        val layout1 = BlueprintEngine.layout(
            key = "anchored-v1",
            groups = listOf(group1),
            edges = listOf(BlueprintEdge("e1", "a", "b")),
            aspect = 1.6,
            options = LayoutOptions(geometryPolicy = GeometryPolicy.Anchored(initialPlacements, "rev-1")),
        )

        val expandedPlacements = initialPlacements + ("c" to FixedPlacement(x = 800.0, y = 400.0, width = 200.0, height = 80.0))
        val group2 = BlueprintGroup(
            key = "region-1",
            label = "Region 1",
            nodes = listOf(BlueprintNode("a", 0), BlueprintNode("b", 0), BlueprintNode("c", 0)),
        )
        val layout2 = BlueprintEngine.layout(
            key = "anchored-v2",
            groups = listOf(group2),
            edges = listOf(BlueprintEdge("e1", "a", "b"), BlueprintEdge("e2", "b", "c")),
            aspect = 1.6,
            options = LayoutOptions(geometryPolicy = GeometryPolicy.Anchored(expandedPlacements, "rev-2")),
        )

        assertEquals(120.0, layout1.cards.getValue("a").x)
        assertEquals(240.0, layout1.cards.getValue("a").y)
        assertEquals(layout1.cards.getValue("a").x, layout2.cards.getValue("a").x)
        assertEquals(layout1.cards.getValue("a").y, layout2.cards.getValue("a").y)
        assertEquals(layout1.cards.getValue("b").x, layout2.cards.getValue("b").x)
        assertEquals(layout1.cards.getValue("b").y, layout2.cards.getValue("b").y)
        assertEquals(800.0, layout2.cards.getValue("c").x)
        assertEquals(2, layout2.links.size)
    }

    @Test
    fun schematicGeometryPolicyOrdersColumnsLeftToRightAndRowsTopToBottom() {
        val group = BlueprintGroup(
            key = "schematic",
            label = "Schematic",
            nodes = listOf(
                BlueprintNode("in-1", 0),
                BlueprintNode("in-2", 0),
                BlueprintNode("op-1", 1),
                BlueprintNode("out-1", 2),
            ),
        )
        val policy = GeometryPolicy.Schematic(
            columnByNode = mapOf("in-1" to 0, "in-2" to 0, "op-1" to 1, "out-1" to 2),
            rowByNode = mapOf("in-1" to 0, "in-2" to 1, "op-1" to 0, "out-1" to 0),
        )
        val layout = BlueprintEngine.layout(
            key = "schematic-1",
            groups = listOf(group),
            edges = listOf(
                BlueprintEdge("e1", "in-1", "op-1"),
                BlueprintEdge("e2", "in-2", "op-1"),
                BlueprintEdge("e3", "op-1", "out-1"),
            ),
            aspect = 1.6,
            options = LayoutOptions(geometryPolicy = policy),
        )

        val in1 = layout.cards.getValue("in-1")
        val in2 = layout.cards.getValue("in-2")
        val op1 = layout.cards.getValue("op-1")
        val out1 = layout.cards.getValue("out-1")
        assertEquals(in1.x, in2.x)
        assertTrue(in1.y < in2.y)
        assertTrue(in1.x < op1.x)
        assertTrue(op1.x < out1.x)
        assertEquals(3, layout.links.size)
    }

    @Test
    fun visualEncodingPreservesPostAlphaContrastAndOverlayStyles() {
        val encoding = BlueprintVisualEncoding(
            stroke = StrokePattern.Dashed,
            band = BandPattern.Diagonal,
            endpoint = EndpointShape.HollowCircle,
            screenWidthDp = 3f,
            bandWidthDp = 8f,
            accessibleLabel = "Assisted route",
        )
        val style = LinkStyle.meaningBearing(Color.Cyan, encoding)
        assertEquals(BlueprintVisualEncoding.MEANING_BEARING_MIN_ALPHA, style.alpha)
        assertTrue(style.preserveContrast)
        assertEquals(6f to 3f, style.dash)
        assertEquals(3f, style.width)
        assertNull(style.glow)

        val layout = BlueprintEngine.layout(
            key = "ov-1",
            groups = listOf(BlueprintGroup("g", "G", listOf(BlueprintNode("a", 0), BlueprintNode("b", 0)))),
            edges = emptyList(),
            aspect = 1.6,
            options = LayoutOptions(
                geometryPolicy = GeometryPolicy.Anchored(
                    mapOf("a" to FixedPlacement(0.0, 0.0), "b" to FixedPlacement(320.0, 0.0)),
                    "r1",
                ),
            ),
        )
        val overlay = BlueprintOverlays(
            layers = listOf(BlueprintOverlay("l1", "Layer", Color.Cyan, setOf("a"), encoding = encoding)),
            wires = listOf(BlueprintOverlayWire("w1", "a", "b", "Wire", Color.Cyan, encoding = encoding)),
        ).prepare(layout)
        val wireStyle = overlay.style("w1")
        assertEquals(BlueprintVisualEncoding.MEANING_BEARING_MIN_ALPHA, wireStyle?.alpha)
        assertEquals(encoding, wireStyle?.encoding)
        assertTrue(wireStyle?.preserveContrast == true)
    }
}
