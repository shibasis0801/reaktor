package dev.shibasis.reaktor.blueprint.product.hittest

import androidx.compose.ui.geometry.Rect
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.canvas.EdgeLabelBundler
import dev.shibasis.reaktor.blueprint.canvas.EdgeLabelCandidate
import dev.shibasis.reaktor.blueprint.product.SpatialGrid
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SurfaceGraphHitTestTest {
    @Test
    fun lazyLinkHitTestMatchesGlobalReferenceAndTracesOnlyCandidateCurves() {
        val random = Random(99)
        val linkCount = 2_500
        val fixture = buildLinkFixture(linkCount, random)
        val traces = LazyLinkTraces()
        traces.reset(linkCount)
        assertEquals(0, traces.tracedLinkCount)

        val probeIndices = listOf(0, 17, 512, 1_234, 2_499)
        for (probe in probeIndices) {
            val px = (fixture.boxes[probe * 4] + fixture.boxes[probe * 4 + 2]) * 0.5f
            val py = (fixture.boxes[probe * 4 + 1] + fixture.boxes[probe * 4 + 3]) * 0.5f
            val actual = traces.hitLink(px, py, tolerance = 18f, geometry = fixture.geometry, zoomBand = 1)
            val expected = referenceHitLink(px, py, tolerance = 18f, fixture = fixture)
            assertEquals(expected, actual, "Mismatch on direct probe near link $probe")
        }
        assertTrue(
            traces.tracedLinkCount < 100,
            "Expected lazy candidate tracing (<100), got ${traces.tracedLinkCount} of $linkCount",
        )

        for (trial in 0 until 200) {
            val x = random.nextFloat() * 12_000f
            val y = random.nextFloat() * 12_000f
            val actual = traces.hitLink(x, y, tolerance = 16f, geometry = fixture.geometry, zoomBand = 1)
            val expected = referenceHitLink(x, y, tolerance = 16f, fixture = fixture)
            assertEquals(expected, actual, "Mismatch on random trial $trial at ($x, $y)")
        }

        val samplesUs = LongArray(400)
        for (i in samplesUs.indices) {
            val target = i % linkCount
            val x = (fixture.boxes[target * 4] + fixture.boxes[target * 4 + 2]) * 0.5f
            val y = (fixture.boxes[target * 4 + 1] + fixture.boxes[target * 4 + 3]) * 0.5f
            val startNs = System.nanoTime()
            traces.hitLink(x, y, tolerance = 14f, geometry = fixture.geometry, zoomBand = 1)
            samplesUs[i] = (System.nanoTime() - startNs) / 1_000L
        }
        samplesUs.sort()
        val p95Us = samplesUs[(samplesUs.size * 95) / 100]
        assertTrue(p95Us <= 1_000L, "Expected pointer hit-test p95 <= 1000us, got ${p95Us}us")
    }

    @Test
    fun clearFrameSweepMatchesNaiveNothingAboveAcrossRandomizedAndDegenerateRects() {
        val random = Random(1337)
        for (trial in 0 until 30) {
            val frameCount = 60 + trial * 5
            val cardCount = 240 + trial * 10
            val (frames, frameBox) = randomFrames(frameCount, random)
            val cardBox = randomCards(cardCount, random)
            val expected = naiveClearRootFrames(frames, frameBox, cardBox)
            val actual = ClearFrameSweep.computeClearRootFrames(frames, frameBox, cardBox)
            assertContentEquals(expected, actual, "Sweep mismatch on trial $trial")
        }
    }

    @Test
    fun equalDistanceLinkHitBreaksTiesDeterministicallyByLowestIndexAndHandlesInvertedRects() {
        val points = floatArrayOf(
            0f, 0f, 600f, 0f,
            0f, 0f, 600f, 0f,
        )
        val start = intArrayOf(0, 4, 8)
        val boxes = floatArrayOf(0f, 0f, 600f, 0f, 0f, 0f, 600f, 0f)
        val curved = booleanArrayOf(false, false)
        val alphas = floatArrayOf(1f, 1f)
        val grid = SpatialGrid()
        grid.rebuild(boxes, 2)
        val traces = LazyLinkTraces()
        traces.reset(2)
        val geometry = LinkGeometryView(grid, boxes, points, start, curved, alphas)
        assertEquals(0, traces.hitLink(300f, 2f, 10f, geometry, zoomBand = 1))

        val frames = listOf(
            Frame("f0", "F0", 10.0, 100.0, 200.0, 50.0, emptySet(), emptyList(), false, null),
            Frame("f1", "F1", 400.0, 100.0, 100.0, 50.0, emptySet(), emptyList(), false, null),
        )
        val frameBox = floatArrayOf(10f, 100f, 210f, 150f, 400f, 100f, 500f, 150f)
        val cardBox = floatArrayOf(120f, 20f, 60f, 40f)
        val actual = ClearFrameSweep.computeClearRootFrames(frames, frameBox, cardBox)
        assertContentEquals(booleanArrayOf(false, true), actual)

        val manyFrames = List(1_500) { i ->
            Frame("mf$i", "MF$i", i * 40.0, 200.0, 30.0, 20.0, emptySet(), emptyList(), false, null)
        }
        val manyFrameBox = FloatArray(1_500 * 4)
        val manyInvertedCards = FloatArray(1_500 * 4)
        for (i in 0 until 1_500) {
            manyFrameBox[i * 4] = i * 40f
            manyFrameBox[i * 4 + 1] = 200f
            manyFrameBox[i * 4 + 2] = i * 40f + 30f
            manyFrameBox[i * 4 + 3] = 220f
            manyInvertedCards[i * 4] = i * 40f + 25f
            manyInvertedCards[i * 4 + 1] = 50f
            manyInvertedCards[i * 4 + 2] = i * 40f + 5f
            manyInvertedCards[i * 4 + 3] = 80f
        }
        val startNs = System.nanoTime()
        val manyClear = ClearFrameSweep.computeClearRootFrames(manyFrames, manyFrameBox, manyInvertedCards)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue(manyClear.all { !it })
        assertTrue(elapsedMs < 250L, "Expected O((F+V) log(F+V)) sweep on 1500 inverted rects, took ${elapsedMs}ms")
    }

    @Test
    fun screenOccupancyGridAndSpatialLabelBundlerHandleLargeNonMergingSets() {
        val grid = ScreenOccupancyGrid()
        val placed = ArrayList<Rect>(400)
        for (i in 0 until 400) {
            val r = Rect((i % 20) * 60f, (i / 20) * 40f, (i % 20) * 60f + 40f, (i / 20) * 40f + 20f)
            assertEquals(placed.any { it.overlaps(r) }, grid.overlaps(r))
            grid.insert(r)
            placed += r
        }
        assertEquals(true, grid.overlaps(Rect(10f, 5f, 30f, 15f)))
        assertEquals(false, grid.overlaps(Rect(45f, 5f, 55f, 15f)))

        val candidates = List(1_500) { i ->
            EdgeLabelCandidate(
                linkIndex = i,
                label = "label-$i",
                memberCount = 1,
                priority = i % 3,
                anchorX = (i % 50) * 300f,
                anchorY = (i / 50) * 300f,
                colorArgb = 0xFFFFFF,
            )
        }
        val bundled = EdgeLabelBundler.bundle(candidates)
        assertEquals(1_500, bundled.size)
    }

    private fun randomFrames(frameCount: Int, random: Random): Pair<List<Frame>, FloatArray> {
        val frames = ArrayList<Frame>(frameCount)
        val frameBox = FloatArray(frameCount * 4)
        for (i in 0 until frameCount) {
            val left = (random.nextInt(0, 40) * 25).toFloat()
            val top = (random.nextInt(0, 20) * 30).toFloat()
            val width = if (i % 17 == 0) 0f else (random.nextInt(1, 10) * 25).toFloat()
            val height = (random.nextInt(1, 8) * 25).toFloat()
            val parent = if (i % 4 == 0 && i > 0) "f0" else null
            frames += Frame(
                key = "f$i",
                label = "Frame $i",
                x = left.toDouble(),
                y = top.toDouble(),
                width = width.toDouble(),
                height = height.toDouble(),
                nodes = emptySet(),
                detail = emptyList(),
                muted = false,
                parent = parent,
            )
            frameBox[i * 4] = left
            frameBox[i * 4 + 1] = top
            frameBox[i * 4 + 2] = left + width
            frameBox[i * 4 + 3] = top + height
        }
        return frames to frameBox
    }

    private fun randomCards(cardCount: Int, random: Random): FloatArray {
        val cardBox = FloatArray(cardCount * 4)
        for (c in 0 until cardCount) {
            val left = (random.nextInt(0, 45) * 25).toFloat()
            val top = (random.nextInt(0, 22) * 30).toFloat()
            val width = if (c % 23 == 0) 0f else (random.nextInt(1, 6) * 20).toFloat()
            val height = (random.nextInt(1, 5) * 20).toFloat()
            cardBox[c * 4] = left
            cardBox[c * 4 + 1] = top
            cardBox[c * 4 + 2] = left + width
            cardBox[c * 4 + 3] = top + height
        }
        return cardBox
    }

    private data class LinkFixture(
        val geometry: LinkGeometryView,
        val boxes: FloatArray,
        val points: FloatArray,
        val start: IntArray,
        val curved: BooleanArray,
        val alphas: FloatArray,
    )

    private fun buildLinkFixture(linkCount: Int, random: Random): LinkFixture {
        val curved = BooleanArray(linkCount) { it % 2 == 0 }
        val start = IntArray(linkCount + 1)
        for (i in 0 until linkCount) {
            start[i + 1] = start[i] + if (curved[i]) 8 else 6
        }
        val points = FloatArray(start[linkCount])
        val boxes = FloatArray(linkCount * 4)
        val alphas = FloatArray(linkCount) { if (it % 11 == 0) 0f else 1f }
        for (i in 0 until linkCount) {
            val baseX = (i % 50) * 240f + random.nextFloat() * 40f
            val baseY = (i / 50) * 240f + random.nextFloat() * 40f
            val at = start[i]
            val pts = if (curved[i]) 4 else 3
            var l = Float.POSITIVE_INFINITY
            var t = Float.POSITIVE_INFINITY
            var r = Float.NEGATIVE_INFINITY
            var b = Float.NEGATIVE_INFINITY
            for (k in 0 until pts) {
                val px = baseX + k * 55f
                val py = baseY + (if (k % 2 == 0) 0f else 48f) + random.nextFloat() * 12f
                points[at + k * 2] = px
                points[at + k * 2 + 1] = py
                l = min(l, px)
                t = min(t, py)
                r = max(r, px)
                b = max(b, py)
            }
            boxes[i * 4] = l
            boxes[i * 4 + 1] = t
            boxes[i * 4 + 2] = r
            boxes[i * 4 + 3] = b
        }
        val grid = SpatialGrid()
        grid.rebuild(boxes, linkCount)
        val geometry = LinkGeometryView(grid, boxes, points, start, curved, alphas)
        return LinkFixture(geometry, boxes, points, start, curved, alphas)
    }

    private fun referenceHitLink(x: Float, y: Float, tolerance: Float, fixture: LinkFixture): Int {
        var best = -1
        var distance = tolerance
        val traces = LazyLinkTraces()
        traces.reset(fixture.alphas.size)
        for (i in fixture.alphas.indices) {
            if (fixture.alphas[i] <= 0f) continue
            val base = i * 4
            val outside = fixture.boxes[base + 2] < x - tolerance ||
                fixture.boxes[base] > x + tolerance ||
                fixture.boxes[base + 3] < y - tolerance ||
                fixture.boxes[base + 1] > y + tolerance
            if (outside) continue
            val coords = if (fixture.curved[i]) {
                traces.sampledCurve(i, fixture.points, fixture.start, 0)
            } else {
                fixture.points.copyOfRange(fixture.start[i], fixture.start[i + 1])
            }
            var k = 0
            while (k + 3 < coords.size) {
                val d = segment(x, y, coords[k], coords[k + 1], coords[k + 2], coords[k + 3])
                if (d < distance) {
                    distance = d
                    best = i
                }
                k += 2
            }
        }
        return best
    }

    private fun segment(x: Float, y: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val lengthSq = dx * dx + dy * dy
        val u = if (lengthSq == 0f) 0f else (((x - ax) * dx + (y - ay) * dy) / lengthSq).coerceIn(0f, 1f)
        val px = ax + u * dx - x
        val py = ay + u * dy - y
        return sqrt(px * px + py * py)
    }

    private fun naiveClearRootFrames(
        frames: List<Frame>,
        frameBox: FloatArray,
        cardBox: FloatArray,
    ): BooleanArray {
        val frameCount = frameBox.size / 4
        val cardCount = cardBox.size / 4
        return BooleanArray(frames.size) { i ->
            if (frames[i].parent != null) return@BooleanArray false
            val left = frameBox[i * 4]
            val top = frameBox[i * 4 + 1]
            val right = frameBox[i * 4 + 2]
            fun above(box: FloatArray, k: Int) =
                box[k * 4 + 1] < top && box[k * 4] < right && box[k * 4 + 2] > left
            (0 until frameCount).none { it != i && above(frameBox, it) } &&
                (0 until cardCount).none { above(cardBox, it) }
        }
    }
}
