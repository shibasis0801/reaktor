package dev.shibasis.reaktor.blueprint.product

import kotlin.math.hypot
import kotlin.math.min

/** One end of a cut wire: the first [size] numbers of [points] are its corners, as x and y in turn. */
internal class WireEnd {
    var points = FloatArray(16)
        private set
    var size = 0
        private set

    fun clear() {
        size = 0
    }

    fun point(x: Float, y: Float) {
        if (size + 2 > points.size) points = points.copyOf(points.size * 2)
        points[size++] = x
        points[size++] = y
    }
}

/**
 * Cuts a wire so that it can be drawn as an open switch. The cut lies in the middle of the longest straight run, where
 * it is easiest to see. [near] ends at the first contact and [far] starts at the second. Reused from wire to wire.
 */
internal class WireSwitch {
    val near = WireEnd()
    val far = WireEnd()

    /** Direction of the wire where it is cut. */
    var alongX = 1f
        private set
    var alongY = 0f
        private set
    var gap = 0f
        private set

    /** Cuts the corners of [points] in [from] until [to]. False when no run is long enough to hold a switch. */
    fun cut(points: FloatArray, from: Int, to: Int): Boolean {
        val run = (from until to - 2 step 2).maxByOrNull { length(points, it) } ?: return false
        val length = length(points, run)
        if (length < LeastRun) return false
        gap = min(Gap, length * GapShare)
        alongX = (points[run + 2] - points[run]) / length
        alongY = (points[run + 3] - points[run + 1]) / length
        val middleX = (points[run] + points[run + 2]) / 2
        val middleY = (points[run + 1] + points[run + 3]) / 2
        near.clear()
        for (at in from..run step 2) near.point(points[at], points[at + 1])
        near.point(middleX - alongX * gap / 2, middleY - alongY * gap / 2)
        far.clear()
        far.point(middleX + alongX * gap / 2, middleY + alongY * gap / 2)
        for (at in run + 2 until to step 2) far.point(points[at], points[at + 1])
        return true
    }

    private fun length(points: FloatArray, at: Int) =
        hypot(points[at + 2] - points[at], points[at + 3] - points[at + 1])

    private companion object {
        const val Gap = 30f
        const val GapShare = 0.5f
        const val LeastRun = 16f
    }
}
