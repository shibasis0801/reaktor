package dev.shibasis.reaktor.blueprint.product

import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import kotlin.math.max
import kotlin.math.min

private const val CorridorBlend = .45

/** How far corridors stand in for their links: 0 from [start] up, 1 well below it. Both are logical zooms. */
internal fun corridorShare(zoom: Double, start: Double): Float =
    if (start <= 0.0) 0f else ((start - zoom) / (start * CorridorBlend)).coerceIn(0.0, 1.0).toFloat()

internal class SurfaceGraphCorridors private constructor(
    val ride: BooleanArray,
    private val ends: IntArray,
    private val hubs: IntArray,
    val counts: IntArray,
) {
    val size: Int get() = counts.size

    fun from(corridor: Int): Int = ends[corridor * 2]

    fun to(corridor: Int): Int = ends[corridor * 2 + 1]

    fun hub(corridor: Int): Int = hubs[corridor]

    companion object {
        private const val OrthogonalCorridorThreshold = 3

        fun plan(frames: List<Frame>, links: List<Link>, bannered: BooleanArray): SurfaceGraphCorridors {
            val tree = FrameTree(frames, bannered)
            val candidates = arrayOfNulls<Corridor>(links.size)
            val curvedPairs = HashSet<Long>()
            val orthogonalWeights = HashMap<Long, Int>()
            for (i in links.indices) {
                val link = links[i]
                val pair = tree.corridor(link.from, link.to) ?: continue
                candidates[i] = pair
                if (link.curve) {
                    curvedPairs += pair.key
                } else {
                    orthogonalWeights[pair.key] = (orthogonalWeights[pair.key] ?: 0) + max(1, link.members.size)
                }
            }
            val counts = LinkedHashMap<Long, Int>()
            val hubOf = HashMap<Long, Int>()
            val ride = BooleanArray(links.size) { i ->
                val pair = candidates[i] ?: return@BooleanArray false
                val link = links[i]
                val eligible = link.curve || pair.key in curvedPairs ||
                    (orthogonalWeights[pair.key] ?: 0) >= OrthogonalCorridorThreshold
                if (eligible) {
                    counts[pair.key] = (counts[pair.key] ?: 0) + max(1, link.members.size)
                    hubOf[pair.key] = pair.hub
                }
                eligible
            }
            val sorted = counts.entries.sortedByDescending { it.value }
            val ends = IntArray(sorted.size * 2)
            sorted.forEachIndexed { n, (key, _) ->
                ends[n * 2] = (key ushr 32).toInt()
                ends[n * 2 + 1] = (key and 0xFFFFFFFFL).toInt()
            }
            val hubs = IntArray(sorted.size) { hubOf.getValue(sorted[it].key) }
            return SurfaceGraphCorridors(ride, ends, hubs, IntArray(sorted.size) { sorted[it].value })
        }
    }
}

private class Corridor(a: Int, b: Int, val hub: Int) {
    val key: Long = min(a, b).toLong() shl 32 or max(a, b).toLong()
}

private class FrameTree(frames: List<Frame>, private val bannered: BooleanArray) {
    private val parent: IntArray
    private val depth: IntArray
    private val top: IntArray
    private val home = HashMap<String, Int>()

    init {
        val slot = HashMap<String, Int>(frames.size * 2).also { map ->
            frames.forEachIndexed { i, frame -> map[frame.key] = i }
        }
        parent = IntArray(frames.size) { i -> frames[i].parent?.let(slot::get)?.takeIf { it != i } ?: -1 }
        depth = IntArray(frames.size) { i -> climb(i).count() - 1 }
        top = IntArray(frames.size) { i -> climb(i).firstOrNull { bannered.getOrElse(it) { false } } ?: -1 }
        for (i in frames.indices) {
            for (id in frames[i].nodes) {
                val held = home[id]
                if (held == null || depth[i] > depth[held]) home[id] = i
            }
        }
    }

    private fun climb(frame: Int): Sequence<Int> = generateSequence(frame) { parent[it].takeIf { up -> up >= 0 } }
        .take(parent.size)

    fun corridor(from: String, to: String): Corridor? {
        val a = home[from] ?: return null
        val b = home[to] ?: return null
        val ta = top[a]
        val tb = top[b]
        if (ta < 0 || tb < 0) return null
        if (ta != tb) return Corridor(ta, tb, -1)
        return nested(a, b)
    }

    private fun nested(a: Int, b: Int): Corridor? {
        var x = a
        var y = b
        var steps = 0
        while (depth[x] > depth[y] && steps++ < parent.size) x = parent[x]
        while (depth[y] > depth[x] && steps++ < parent.size * 2) y = parent[y]
        if (x == y) return null
        while (parent[x] != parent[y] && steps++ < parent.size * 3) {
            x = parent[x]
            y = parent[y]
        }
        val hub = parent[x]
        return if (hub < 0 || hub != parent[y]) null else Corridor(x, y, hub)
    }
}
