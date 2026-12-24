package dev.shibasis.reaktor.blueprint.mounts

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntSize
import dev.shibasis.reaktor.blueprint.BlueprintBench
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintGraph
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintPerformanceSamples.Companion.percentile
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.canvas.Area
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.GraphHops
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.product.GraphMinimap
import dev.shibasis.reaktor.blueprint.product.MinimapRaster
import dev.shibasis.reaktor.blueprint.product.MinimapTrace
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphCorridors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime

class GraphScaleBudgetTest {
    private val large: BlueprintLayout<String> by lazy {
        val cards = (0 until 5_000).map { i ->
            Card("n$i", i % 100 * 260.0, i / 100 * 130.0, 220.0, 96.0, emptyList(), 0)
        }
        val frames = (0 until 10).map { system ->
            val members = (0 until 500).mapTo(LinkedHashSet()) { "n${system * 500 + it}" }
            Frame("s$system", "System $system", 0.0, system * 650.0, 26_000.0, 640.0, members, emptyList(), false)
        }
        val links = (0 until 10_000).map { i ->
            val from = cards[i % 5_000]
            val to = cards[(i * 7 + 13) % 5_000]
            val points = listOf(from.x + from.width to from.y + 48, to.x to to.y + 48)
            Link("w$i", from.id, to.id, null, null, LinkKind.Wire, listOf("w$i"), points, curve = true)
        }
        BlueprintLayout("large", cards.associateBy { it.id }, frames, links, 26_000.0, 6_500.0)
    }

    private val systemTones: Map<String, Color> by lazy {
        val palette = listOf(Color.Red, Color.Green, Color.Blue, Color.Cyan, Color.Magenta, Color.Yellow,
            Color.Black, Color.Gray, Color.DarkGray, Color.LightGray)
        large.frames.flatMapIndexed { system, frame -> frame.nodes.map { it to palette[system] } }.toMap()
    }

    private fun median(times: List<Double>) = percentile(times, .5)

    @Test fun fiveThousandCardPlansFitInsideOneFrame() {
        val cards = large.cards.values.toList()
        val bannered = BooleanArray(large.frames.size) { true }
        val extent = Area(0.0, 0.0, large.width, large.height)
        val tones = IntArray(cards.size) { it % 6 }
        fun timed(block: () -> Unit) = List(7) { measureTime(block).inWholeMicroseconds / 1_000.0 }.drop(2)
        val hops = timed { GraphHops.of(cards, large.links) }
        val corridors = timed { SurfaceGraphCorridors.plan(large.frames, large.links, bannered) }
        val raster = timed { MinimapRaster.of(cards, tones, 6, extent, 416, 256) }
        println("5k receipts: hops p50=${median(hops)}ms corridors p50=${median(corridors)}ms " +
            "raster p50=${median(raster)}ms")
        assertEquals(5_000, GraphHops.of(cards, large.links).size)
        assertTrue(median(hops) < 16.7, "Ordering 5k cards for the keyboard fits a 60Hz frame: $hops")
        assertTrue(median(corridors) < 16.7, "Bundling 10k wires fits a 60Hz frame: $corridors")
        assertTrue(median(raster) < 16.7, "Rasterising the minimap fits a 60Hz frame: $raster")
    }

    @Test fun minimapReplaysUnderHalfAMillisecondWithoutReRecording() = runBlocking(Dispatchers.Swing) {
        for (gpu in listOfNotNull(true.takeIf { MountRig.metal }, false)) {
            val canvas = GraphCanvasState(.002..16.0)
            val trace = MinimapTrace()
            val rig = MountRig(420, 260, density = 2f, gpu = gpu) {
                GraphMinimap(large, canvas, GraphFixtures.appearance, tones = systemTones, trace = trace)
            }
            try {
                canvas.resize(IntSize(1600, 1000))
                rig.frames(20)
                assertEquals(1, trace.records, "One recording after mounting")
                val warm = trace.frameNanos.size
                repeat(120) { step ->
                    canvas.restore(-step * 40.0, -step * 12.0, .2)
                    rig.frame()
                }
                val replays = trace.frameNanos.drop(warm).map { it / 1e6 }
                println("minimap ${if (gpu) "metal" else "raster"}: blocks=${trace.blocks} " +
                    "p50=${median(replays)}ms p95=${percentile(replays, .95)}ms frames=${replays.size}")
                assertTrue(replays.size >= 120, "Every camera move redraws the outline: ${replays.size}")
                assertEquals(1, trace.records, "Camera motion replays the recorded thumbnail and never re-records it")
                assertTrue(trace.blocks in 10 until large.cards.size, "Ten tones, far fewer blocks: ${trace.blocks}")
                assertTrue(median(replays) < .5, "The minimap renders in under 0.5ms per frame: p50=${median(replays)}")
            } finally {
                rig.close()
            }
        }
    }

    @Composable
    private fun ReadMap(layout: BlueprintLayout<String>, canvas: GraphCanvasState) {
        BlueprintGraph(layout, canvas, emptySet(), null,
            linkStyle = { LinkStyle(Color.Blue) },
            frameLook = { BlueprintFrameLook(BlueprintBench.icon, it.label) },
            cardLook = { BlueprintCardLook(Color.Blue, BlueprintBench.icon, it.id, "Card") },
            onCardClick = {}, onLinkClick = {}, onPaneClick = {}, modifier = Modifier.fillMaxSize(), focusable = true,
            mapLayers = true, mapDetail = true)
    }

    private suspend fun pan(name: String, layout: BlueprintLayout<String>, gpu: Boolean) {
        val canvas = GraphCanvasState()
        val rig = MountRig(1440, 900, gpu = gpu) { ReadMap(layout, canvas) }
        try {
            rig.until("$name must frame itself") { canvas.extent.isNotEmpty() && canvas.aim == null }
            rig.frames(30)
            val start = canvas.viewport()
            val pans = List(90) { step ->
                canvas.restore(start.x - step * 6.0, start.y - step * 3.0, start.zoom)
                rig.frame()
            }
            println("$name ${if (gpu) "metal" else "raster"} pan: p50=${median(pans)}ms " +
                "p95=${percentile(pans, .95)}ms worst=${pans.max()}ms zoom=${start.zoom}")
            if (gpu || layout.cards.size <= RasterGateCards) {
                assertTrue(median(pans) < 16.7, "$name pans hold 60Hz: p50=${median(pans)}ms")
            }
        } finally {
            rig.close()
        }
    }

    @Test fun readMapsPanAtSixtyHertzUpToFiveThousandCards() = runBlocking(Dispatchers.Swing) {
        val cases = listOf("bench" to BlueprintBench.layout(), "5k" to large)
        for (gpu in listOfNotNull(true.takeIf { MountRig.metal }, false)) {
            for ((name, layout) in cases) pan(name, layout, gpu)
        }
    }

    private companion object {
        const val RasterGateCards = 1_000
    }
}
