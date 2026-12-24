package dev.shibasis.reaktor.blueprint.routing

/** The side of a box a wire meets. A wire leaves and arrives square to it. */
enum class RouteSide(internal val dx: Double, internal val dy: Double) {
    Left(-1.0, 0.0),
    Right(1.0, 0.0),
    Top(0.0, -1.0),
    Bottom(0.0, 1.0),
    ;

    val opposite: RouteSide
        get() = when (this) {
            Left -> Right
            Right -> Left
            Top -> Bottom
            Bottom -> Top
        }
}

/** One end of a wire: the point it touches, the side it meets, and the box that owns the point. */
data class RouteEnd(val x: Double, val y: Double, val side: RouteSide, val owner: String? = null)

/** A wire to solve. It runs from [from] to [to] whatever their positions: a router never swaps them. */
data class RouteRequest(val id: String, val from: RouteEnd, val to: RouteEnd)

/** A box no wire may enter: a card, or the title strip of a region. */
data class RouteBox(val id: String, val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init {
        require(left <= right && top <= bottom) { "Route box $id is inside out" }
    }
}

/** The shape that solved a wire, cheapest first. [Stub] found no clear path, so the wire stops short at both ends. */
enum class RouteTier { Direct, ThreeSegment, FiveSegment, Search, Stub }

/** A solved wire. A [RouteTier.Stub] is cut: [points] leaves the start and [arrival] reaches the end. */
data class EdgeRoute(
    val id: String,
    val tier: RouteTier,
    val points: List<Pair<Double, Double>>,
    val arrival: List<Pair<Double, Double>> = emptyList(),
)

/** Distances the router keeps, in world units. */
data class RouteOptions(
    val stub: Double = 18.0,
    val clearance: Double = 10.0,
    val lane: Double = 7.0,
    val bend: Double = 24.0,
    val reach: Double = 320.0,
    val searchLimit: Int = 20_000,
    val gridLimit: Int = 120_000,
) {
    init {
        require(clearance >= 0.0 && stub > clearance) { "A stub must clear its own card" }
        require(lane > 0.0 && reach > 0.0) { "Lanes and reach must be positive" }
        require(searchLimit > 0 && gridLimit > 0) { "Limits must be positive" }
    }

    companion object {
        /** Corner radius of a routed wire. */
        const val Corner = 10.0
    }
}
