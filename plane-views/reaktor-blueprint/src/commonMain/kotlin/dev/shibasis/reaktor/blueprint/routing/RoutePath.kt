package dev.shibasis.reaktor.blueprint.routing

import kotlin.math.abs

/** A wire as corner points. Every leg is level or upright, and lanes slide whole legs in place. */
internal class RoutePath(val x: DoubleArray, val y: DoubleArray) {
    val size: Int get() = x.size
    val legs: Int get() = size - 1

    fun upright(leg: Int): Boolean = abs(x[leg] - x[leg + 1]) <= Flat

    fun length(): Double = (0 until legs).sumOf { abs(x[it + 1] - x[it]) + abs(y[it + 1] - y[it]) }

    fun points(): List<Pair<Double, Double>> = List(size) { x[it] to y[it] }

    fun slide(leg: Int, upright: Boolean, to: Double) {
        val axis = if (upright) x else y
        axis[leg] = to
        axis[leg + 1] = to
    }

    companion object {
        private const val Flat = 1e-6

        /** Joins x, y pairs into a path, dropping repeated points and corners that do not turn. */
        fun of(vararg corners: Double): RoutePath {
            val xs = ArrayList<Double>(corners.size / 2)
            val ys = ArrayList<Double>(corners.size / 2)
            for (at in corners.indices step 2) {
                val x = corners[at]
                val y = corners[at + 1]
                if (xs.isNotEmpty() && same(xs.last(), x) && same(ys.last(), y)) continue
                if (straight(xs, x) || straight(ys, y)) {
                    xs[xs.lastIndex] = x
                    ys[ys.lastIndex] = y
                } else {
                    xs += x
                    ys += y
                }
            }
            return RoutePath(xs.toDoubleArray(), ys.toDoubleArray())
        }

        private fun same(a: Double, b: Double) = abs(a - b) <= Flat

        private fun straight(axis: List<Double>, next: Double): Boolean =
            axis.size >= 2 && same(axis[axis.size - 2], axis.last()) && same(axis.last(), next)
    }
}
