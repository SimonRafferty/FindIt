package uk.co.findit.satnav.core

import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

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
            // Only when asked to lead on: else a bicycle or a walker just turns.
            val ahead = trip.heading.takeIf { i == 0 && !trip.mayTurn }
            val ask = Ask { own, shut -> asked(trip, trip.figures, from, stop.at, at, ahead, shut, own) }
            var ride: Ride? = null
            val route = try {
                if (trip.figures.type != BaseType.BICYCLE) ask.way(null, emptyList())
                else (offFootpath(trip, from, stop.at, at, ahead, ask).takeIf { i == 0 } ?: ride(trip.figures, ask)).also { ride = it }.route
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
            val edges = (ride?.edges ?: roads.walkLeg(leg.points, trip.figures.costing)).orEmpty()
            val driven = leg.driven(edges, DoubleArray(leg.points.size))
            legs.add(driven)
            warnings.addAll(route.warnings)
            at = localAfter(at, driven.seconds)
            from = route.end
            val left = Flat.metres(route.end, stop.at)
            // Any part of a town will do; of any other place it must be said.
            if (left > FAR_M && !stop.area) notes.add(RouteNote("The way ends ${(left / 10).roundToInt() * 10} m from ${stop.name}", stopsShort = true))
        }
        return PlanResult.Planned(Route(legs, warnings), notes, emptyList(), emptyList(), NOTHING)
    }

    private class Ride(val route: Route, val edges: List<Edge>, val score: Double)

    /** Asks the engine for a way: with these costing options on top of the usual ones, and with these roads shut. */
    private fun interface Ask { fun way(own: JSONObject?, shut: List<Requests.Exclusion>): Route }

    private fun asked(trip: Trip, v: VehicleFigures, from: LatLon, to: LatLon, at: LocalDateTime, ahead: Double?, shut: List<Requests.Exclusion>, own: JSONObject?): Route {
        val request = Requests.route(listOf(from, to), v, at, trip.options, trip.exclusions + shut, ahead)
        own?.let { o -> request.getJSONObject("costing_options").getJSONObject(v.costing).let { to -> o.keySet().forEach { k -> to.put(k, o.get(k)) } } }
        return Route.parse(engine.route(request.toString()))
    }

    /** Null: there is no such way. */
    private fun orNone(work: () -> Route): Route? = try { work() } catch (e: EngineError) { if (e.code in NO_WAY) null else throw e }

    /**
     * For a rider who has turned onto a footpath: on foot along it to where cycling is allowed again, and from there like any
     * other ride. Null: not on a footpath, or it leads nowhere.
     */
    private fun offFootpath(trip: Trip, from: LatLon, to: LatLon, at: LocalDateTime, ahead: Double?, ask: Ask): Ride? {
        if (!trip.footpaths) return null
        // Many roads have a footpath beside them: on or near a road the rider is taken to be on the road.
        val nearest = orNone { ask.way(null, emptyList()) }?.points?.first()
        if (nearest != null && Flat.metres(from, nearest) <= BESIDE_M) return null
        val exits = LinkedHashSet<LatLon>()
        for (short in listOf(false, true)) {
            keepGoing()
            val r = orNone { ask.way(JSONObject().put("ignore_access", true).apply { if (short) put("shortest", true) }, emptyList()) } ?: continue
            if (Flat.metres(from, r.points.first()) > BESIDE_M) continue
            val edges = roads.walkLeg(r.points, trip.figures.costing) ?: continue
            val barred = roads.barred(edges, trip.figures.costing)
            edges.indices.firstOrNull { it !in barred }?.let { exits.add(edges[it].line.first()) }
        }
        // On long ways the engine finds none like that.
        if (exits.isEmpty()) exits.add(nearest ?: return null)
        val foot = VehicleFigures.of(Vehicle.unpowered("", "", BaseType.WALKING, PUSH_MPH, false, Fuel.PETROL))
        return exits.mapNotNull { exit ->
            keepGoing()
            val walk = orNone { asked(trip, foot, from, exit, at, ahead, emptyList(), null) }?.takeIf { Flat.metres(from, it.points.first()) <= BESIDE_M } ?: return@mapNotNull null
            val rest = try {
                ride(trip.figures) { own, shut -> asked(trip, trip.figures, exit, to, at, null, shut, own) }
            } catch (e: EngineError) {
                if (e.code in NO_WAY) return@mapNotNull null else throw e
            }
            val metres = Flat.length(walk.points)
            Ride(joined(walk, rest.route), roads.walkLeg(walk.points, foot.costing).orEmpty() + rest.edges.map { it.shifted(metres) }, metres * PUSH + rest.score)
        }.minByOrNull { it.score }
    }

    /** Two answers of the engine, of a leg each, as if they were one: with a turn where the second begins, in place of an arrival and a start. */
    private fun joined(first: Route, second: Route): Route {
        val out = JSONObject(second.legs[0].answer!!)
        val leg = out.getJSONObject("trip").getJSONArray("legs").getJSONObject(0)
        val before = JSONObject(first.legs[0].answer!!).getJSONObject("trip").getJSONArray("legs").getJSONObject(0)
        val walked = before.getJSONArray("maneuvers").objects()
        val then = leg.getJSONArray("maneuvers").objects()
        val shift = first.points.size - 1
        for (m in then) for (k in listOf("begin_shape_index", "end_shape_index")) m.put(k, m.getInt(k) + shift)
        val turn = Geo.relativeDegrees(then.first().optDouble("bearing_after", 0.0), walked.last().optDouble("bearing_before", 0.0))
        then.first().put("type", when {
            abs(turn) <= 20 -> 8
            abs(turn) <= 45 -> if (turn > 0) 9 else 16
            abs(turn) <= 135 -> if (turn > 0) 10 else 15
            else -> if (turn > 0) 11 else 14
        })
        leg.put("maneuvers", JSONArray(walked.dropLast(1) + then)).put("shape", Polyline.encode(first.points.dropLast(1) + second.points, 1e6))
        for (s in listOf(leg, out.getJSONObject("trip")).map { it.getJSONObject("summary") }) for (k in listOf("length", "time")) s.put(k, s.getDouble(k) + before.getJSONObject("summary").getDouble(k))
        return Route.parse(out.toString())
    }

    /**
     * The best of several ways by bicycle. To the engine a main road and a side street with the same speed limit are
     * nearly the same. So it is asked for a few ways, also with the longest busy stretches of the best one shut, and they are
     * judged here by how busy the roads are.
     */
    private fun ride(v: VehicleFigures, ask: Ask): Ride {
        val until = System.nanoTime() + LOOK_NS
        fun judged(r: Route): Ride {
            val edges = roads.walkLeg(r.legs[0].points, v.costing).orEmpty()
            // Roads that aren't known can't be praised: such a way is taken only when it is the only one.
            return Ride(r, edges, if (edges.isEmpty()) Double.MAX_VALUE else edges.sumOf { (it.toM - it.fromM) * factor(it, v.quiet) } + r.legs[0].manoeuvres.size * TURN_M)
        }
        fun another(own: JSONObject?, shut: List<Requests.Exclusion> = emptyList()): Ride? {
            if (System.nanoTime() > until) return null
            keepGoing()
            return try { judged(ask.way(own, shut)) } catch (e: EngineError) { null }
        }
        val all = arrayListOf(judged(ask.way(null, emptyList())))
        another(JSONObject().put("use_roads", 0.0).put("maneuver_penalty", 0))?.let { all.add(it) }
        another(JSONObject().put("shortest", true))?.let { all.add(it) }
        if (v.quiet) {
            var last = all.minBy { it.score }
            val shut = ArrayList<Requests.Exclusion>()
            for (n in 1..ROUNDS) {
                val more = busyMiddles(last)
                if (more.isEmpty()) break
                shut += more
                last = another(null, shut) ?: break
                all.add(last)
            }
        }
        return all.minBy { it.score }
    }

    /** The middles of the longest busy stretches. */
    private fun busyMiddles(r: Ride): List<Requests.Exclusion> {
        val stretches = ArrayList<Pair<Double, Double>>()
        for (e in r.edges) if (busy(e) >= BUSY) {
            val before = stretches.lastOrNull()
            if (before != null && e.fromM - before.second < 1) stretches[stretches.lastIndex] = before.first to e.toM else stretches.add(e.fromM to e.toM)
        }
        return stretches.filter { it.second - it.first >= STRETCH_M }.sortedByDescending { it.second - it.first }.take(AT_ONCE)
            .map { Requests.Exclusion(Flat.at(r.route.legs[0].points, (it.first + it.second) / 2)) }
    }

    /** How many metres of a quiet street a metre of it is worth. */
    private fun factor(e: Edge, quiet: Boolean): Double {
        val b = busy(e)
        return (if (quiet) b else 1 + (b - 1) * DIRECTLY) * if (e.surface in ROUGH) 1.25 else 1.0
    }

    private fun busy(e: Edge): Double = if (e.use !in ROADS) 1.0 else when (e.roadClass) {
        "motorway" -> 9.0
        "trunk" -> 3.0
        "primary" -> 2.2
        "secondary" -> 1.8
        "tertiary" -> 1.2
        else -> 1.0
    }

    override fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>): InForce? = null
    override fun ahead(look: Look): RoadView? = null
    override fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int) = Review(current.route, null, 0.0)
    override fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>): ClosestPoint? = null

    private companion object {
        const val TOO_FAR = 154
        const val FAR_M = 100.0
        /** No other way by bicycle is looked for after this long. */
        const val LOOK_NS = 2_500_000_000L
        const val ROUNDS = 3
        const val AT_ONCE = 3
        const val BUSY = 1.8
        const val STRETCH_M = 100.0
        /** What a turn is worth. */
        const val TURN_M = 15.0
        /** What a metre on foot, pushing the bicycle, is worth. */
        const val PUSH = 2.5
        const val PUSH_MPH = 2.8
        /** Nearer to a road than this, the rider is on it. */
        const val BESIDE_M = 15.0
        /** For direct ways it matters only a little how busy a road is. */
        const val DIRECTLY = 0.04
        val ROADS = setOf("road", "ramp", "turn_channel")
        val ROUGH = setOf("compacted", "dirt", "gravel", "path", "impassable")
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
