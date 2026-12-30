package uk.co.findit.satnav.core

import kotlin.math.roundToInt

/**
 * Routes for a bicycle or on foot. The engine knows by itself which ways each may use. No limit, zone, traffic
 * or closure is looked at: the owner's choice, as there is nearly always a way past on a bicycle or on foot. Everything blocks,
 * as in [RoutePlanner].
 */
class PathPlanner(private val engine: RouteEngine, splits: Map<Long, Long>, private val keepGoing: () -> Unit = {}) : TripPlanner {
    private val roads = RoadLookup(engine, splits)

    override fun plan(trip: Trip): PlanResult {
        require(trip.stops.isNotEmpty() && !trip.figures.type.motor)
        val legs = ArrayList<Leg>()
        val warnings = HashSet<Int>()
        val notes = ArrayList<RouteNote>()
        var from = trip.start
        var at = trip.depart
        for ((i, stop) in trip.stops.withIndex()) {
            keepGoing()
            val route = try {
                Route.parse(engine.route(Requests.route(listOf(from, stop.at), trip.figures, at, trip.options, trip.exclusions).toString()))
            } catch (e: EngineError) {
                when (e.code) {
                    TOO_FAR -> throw RoutingRefused("That is too far ${if (trip.figures.type == BaseType.WALKING) "to walk" else "for a bicycle"}: no route is worked out beyond ${if (trip.figures.type == BaseType.WALKING) 150 else 310} miles.")
                    !in NO_WAY -> throw RoutingRefused("The routing engine refused the request (${e.code}).")
                    else -> return PlanResult.Unreachable(i, FailReason.NO_PATH, "", false, emptyList(), false, NOTHING, i, null, trip)
                }
            }
            val leg = route.legs[0]
            keepGoing()
            // Only for names and the kinds of road: without them the route is as good.
            val edges = roads.walkLeg(leg.points, trip.figures.costing).orEmpty()
            legs.add(leg.driven(edges, DoubleArray(leg.points.size)))
            warnings.addAll(route.warnings)
            at = localAfter(at, route.seconds)
            from = route.end
            val left = Flat.metres(route.end, stop.at)
            // Any part of a town will do; of any other place it must be said.
            if (left > FAR_M && !stop.area) notes.add(RouteNote("The way ends ${(left / 10).roundToInt() * 10} m from ${stop.name}", stopsShort = true))
        }
        return PlanResult.Planned(Route(legs, warnings), notes, emptyList(), emptyList(), NOTHING)
    }

    override fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>): InForce? = null
    override fun ahead(look: Look): RoadView? = null
    override fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int) = Review(current.route, null, 0.0)
    override fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>): ClosestPoint? = null

    private companion object {
        const val TOO_FAR = 154
        const val FAR_M = 100.0
        val NO_WAY = setOf(442, 170, 171)
        val NOTHING = DataMessages(emptyList(), emptyList())
    }
}

/** Each trip by the planner for what it is made with. */
class EitherPlanner(private val motor: TripPlanner, private val paths: TripPlanner) : TripPlanner {
    private fun of(v: VehicleFigures) = if (v.type.motor) motor else paths

    override fun plan(trip: Trip) = of(trip.figures).plan(trip)
    override fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>) = of(trip.figures).nowInForce(trip, route, alongM, nextStop, known)
    override fun ahead(look: Look) = motor.ahead(look)
    override fun clearM(trip: Trip, road: List<LatLon>) = of(trip.figures).clearM(trip, road)
    override fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int) = of(trip.figures).review(trip, current, alongM, nextStop)
    override fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>) = of(trip.figures).closest(trip, failed, streets)
}
