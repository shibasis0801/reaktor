package dev.shibasis.reaktor.blueprint.routing

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.assertTrue

/** A grid of cards [columns] wide, spaced like a finished region. */
internal fun lattice(columns: Int, rows: Int, missing: Set<Int> = emptySet()): List<RouteBox> =
    (0 until columns * rows).filterNot(missing::contains).map { slot ->
        val left = slot % columns * 360.0
        val top = slot / columns * 136.0
        RouteBox("card$slot", left, top, left + 272.0, top + 92.0)
    }

internal fun RouteBox.out(row: Int = 1) = RouteEnd(right, top + row * 18.0, RouteSide.Right, id)

internal fun RouteBox.into(row: Int = 1) = RouteEnd(left, top + row * 18.0, RouteSide.Left, id)

/** The boxes a drawn wire passes through, ignoring wires that only touch a side. */
internal fun pierced(points: List<Pair<Double, Double>>, boxes: List<RouteBox>): List<String> =
    boxes.filter { box -> points.zipWithNext().any { (a, b) -> enters(a, b, box) } }.map(RouteBox::id)

private fun enters(a: Pair<Double, Double>, b: Pair<Double, Double>, box: RouteBox): Boolean =
    min(a.first, b.first) < box.right - Skin && max(a.first, b.first) > box.left + Skin &&
        min(a.second, b.second) < box.bottom - Skin && max(a.second, b.second) > box.top + Skin

internal fun assertSquare(route: EdgeRoute) {
    route.points.zipWithNext().forEach { (a, b) ->
        val straight = abs(a.first - b.first) < Skin || abs(a.second - b.second) < Skin
        assertTrue(straight, "${route.id} has a slanted leg $a → $b")
    }
}

/** Where two wires cross each other, not counting shared or touching legs. */
internal fun crossings(first: EdgeRoute, second: EdgeRoute): Int =
    first.points.zipWithNext().sumOf { (a, b) -> second.points.zipWithNext().count { (c, d) -> cross(a, b, c, d) } }

private fun cross(
    a: Pair<Double, Double>,
    b: Pair<Double, Double>,
    c: Pair<Double, Double>,
    d: Pair<Double, Double>,
): Boolean {
    val firstLevel = abs(a.second - b.second) < Skin
    val secondLevel = abs(c.second - d.second) < Skin
    if (firstLevel == secondLevel) return false
    val (level, upright) = if (firstLevel) (a to b) to (c to d) else (c to d) to (a to b)
    val x = upright.first.first
    val y = level.first.second
    return x > min(level.first.first, level.second.first) + Skin &&
        x < max(level.first.first, level.second.first) - Skin &&
        y > min(upright.first.second, upright.second.second) + Skin &&
        y < max(upright.first.second, upright.second.second) - Skin
}

private const val Skin = 0.05
