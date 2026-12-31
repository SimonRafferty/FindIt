package uk.co.findit.satnav.core

import java.time.LocalDateTime
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject

/** Somewhere to go, with the name the user knows it by. */
data class Place(
    val name: String, val at: LatLon, val detail: String? = null,
    /** A town, suburb, lake, ...: any road near its middle that the vehicle can use will do. */
    val area: Boolean = false,
    /** A car park, or another place that is no use without driving in. */
    val driveIn: Boolean = false,
    /** The way here from the stop before it is this green lane, not a road: see [LaneTrips]. */
    val lane: LaneWay? = null,
    /** On the way here these places are closed to the vehicle, by an order that the closures in use may not have. */
    val shut: List<LatLon> = emptyList(),
    /** Its own car park, where the way to it ends if the vehicle can get in there. */
    val carPark: LatLon? = null,
)

/** The line of a green lane, already found fit to drive, in the direction it is driven. [seconds]: what it will take. */
class LaneWay(val line: List<LatLon>, val seconds: Double)

data class Trip(
    val start: LatLon,
    /** Waypoints, then the destination. */
    val stops: List<Place>,
    val figures: VehicleFigures,
    /** UK time. */
    val depart: LocalDateTime,
    val options: RouteOptions = RouteOptions(),
    /** Direction of travel, if moving: the route then begins forwards. */
    val heading: Double? = null,
    /** Keys of the size limits the driver has said may be passed on this trip. */
    val allowed: Set<String> = emptySet(),
    /** For times only. */
    val cruiseMph: Double = Vehicle.DEFAULT_CRUISE_MPH,
    /** Roads the driver has just decided against: shut, on top of every rule, until there is no way to a later stop without them. */
    val exclusions: List<Requests.Exclusion> = emptyList(),
    /** With a [heading]: turn round when nothing leads on forwards. False: then there is no route. */
    val mayTurn: Boolean = true,
    /** By bicycle: [start] may be on a footpath, which then leads to the nearest way where cycling is allowed. Only for a rider who has left the planned way: none is ever suggested unasked. */
    val footpaths: Boolean = false,
    /** Look for a way round roads that are only slow, too: see [LivePlanner], which decides whether it is worth it. */
    val aroundSlow: Boolean = false,
    /** [start] is a stop on the way, the end of a lane, and not where the vehicle stands: a closed road there is no way out. */
    val fromStop: Boolean = false,
    /** Closed for this trip whatever happens, unlike [exclusions]: the ways into a zone, say. */
    val shut: List<Requests.Exclusion> = emptyList(),
    /** For the zones it may meet: what they need to know of it. */
    val vehicle: Vehicle? = null,
    /** Zones that the route being driven keeps out of: a new one goes further to do the same. */
    val keepOut: Set<String> = emptySet(),
    /** On the way: the first route that breaks no rule, at once. What could be better about it comes later. */
    val quick: Boolean = false,
    /** Where the vehicle has just driven, oldest first: off a road that is too narrow for it, it goes back that way. */
    val came: List<LatLon> = emptyList(),
)

/** Something the driver should know about a planned route, and where, if it is at one place. */
data class RouteNote(
    val text: String, val at: LatLon? = null,
    /** The route doesn't go all the way: to be said again wherever the route is shown. */
    val stopsShort: Boolean = false,
    /** False when it isn't known which road it is on: such a note is of no use to a driver. */
    val roadKnown: Boolean = true,
)

/** A closure, ban or order that has come into force on the road ahead. */
class InForce(val kind: RecordKind, val road: String?, val dimension: Dimension?, val text: String, val at: LatLon, val key: String,
    /** Set when it is a zone's rules and not a closure. */
    val zone: ZoneMeeting? = null,
)

/**
 * All the app knows of the routing rules. Whatever is behind it must check every route against the
 * vehicle's sizes, closures and orders, and never call a route clear when it couldn't check it.
 */
interface TripPlanner {
    fun plan(trip: Trip): PlanResult

    /**
     * Has something come into force since [route] was planned that now bars the way? [trip] says when
     * and for which vehicle; the vehicle is [alongM] along the route, on its way to stop [nextStop].
     * [known]: what the route was allowed to meet ([PlanResult.Planned.met]). Null: nothing new.
     */
    fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>): InForce?

    /** The road being driven, and what is in the way on it: for a driver without a route. Null: it can't be told for certain which road that is. */
    fun ahead(look: Look): RoadView?

    /**
     * How far along [road], which the vehicle is on, it may drive before a zone that bans it, or one that the trip keeps out
     * of. What is driven while a route is worked out needs the same checks as the route.
     */
    fun clearM(trip: Trip, road: List<LatLon>): Double = Double.MAX_VALUE

    /** Looks again at a route being driven: its times as things are now, and perhaps a better way. See [LivePlanner.review]. */
    fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int): Review

    /** The legal place to stop with the shortest walk to a stop that can't be reached, or null. */
    fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>): ClosestPoint?
}

/** A size or weight limit in the way, which only the driver can decide to pass. */
class SizeLimit(
    /** Null when it is on something the app has no figure for (axle weight, say). */
    val dimension: Dimension?, val limit: Double?, val road: String?,
    /** As the reference words it, road included. */
    val text: String,
    val at: LatLon,
    /** Stays the same from plan to plan. */
    val key: String,
    /** In [PlanResult.Planned.narrow]: how far along the route it holds, from [at]. */
    val lengthM: Double = 0.0,
)

sealed class PlanResult {
    class Planned(
        val route: Route,
        /** What the driver must be told about this route. */
        val notes: List<RouteNote>,
        /** Limits the driver chose to pass, still to be warned about. */
        val passes: List<SizeLimit>,
        /** "Except for access" roads used near a stop. */
        val access: List<String>,
        val messages: DataMessages,
        /** Keys of the closures and orders this route does meet, and may. */
        val met: Set<String> = emptySet(),
        /** It is another one because of news from the internet: once that is over, there may be a better way again. */
        val live: Boolean = false,
        val zones: ZoneFacts = ZoneFacts.NONE,
        /**
         * Width limits on the way that the vehicle is over and may pass all the same, each where its road begins: "except
         * for access", or the way out for a vehicle that stands there. To be shown and said there.
         */
        val narrow: List<SizeLimit> = emptyList(),
        /** The road ahead of the vehicle, the way it faced, is shut. */
        val shutAhead: Boolean = false,
    ) : PlanResult() {
        private fun but(route: Route = this.route, met: Set<String> = this.met, live: Boolean = this.live, zones: ZoneFacts = this.zones) =
            Planned(route, notes, passes, access, messages, met, live, zones, narrow, shutAhead)

        /**
         * This route may be driven, but the driver would rather stop before a street near stop [stop] (of [trip]), which begins
         * [fromM] along the route's leg [leg]: for [TripPlanner.closest]. [shut]: a place on that street, near its beginning.
         */
        fun shortOf(trip: Trip, stop: Int, leg: Int, fromM: Double, shut: LatLon) = Unreachable(
            stop, FailReason.STOP_LIMIT, "", true, emptyList(), false, messages, stop, Route(listOf(route.legs[leg]), route.warnings) to fromM,
            trip.copy(shut = trip.shut + Requests.Exclusion(shut)), avoidsNarrow = true,
        )

        fun with(route: Route) = but(route)
        /** With the road that leads to its start in front: see [Leg.after]. */
        fun after(lead: List<LatLon>, leadS: Double) = with(Route(listOf(route.legs[0].after(lead, leadS)) + route.legs.drop(1), route.warnings))
        internal fun changedByLive() = but(live = true)
        internal fun withZones(z: ZoneFacts) = but(met = met.filterNot { it.startsWith(ZonePlanner.KEY) }.toSet() + z.met.map { ZonePlanner.KEY + it }, zones = z)
    }

    class Unreachable(
        /** Which of [Trip.stops], or -1 when it is the start. */
        val stop: Int,
        val reason: FailReason,
        /** The closure, ban or limit concerned, if it is known. */
        val text: String,
        /** A small vehicle would get there. */
        val sizeCause: Boolean,
        /** The limits that would have to be passed, first met first. */
        val limits: List<SizeLimit>,
        /** True when a route exists that passes only [limits]. */
        val canContinue: Boolean,
        val messages: DataMessages,
        /** The leg that failed: from this one of [Trip.stops] less one (0: from the start). */
        internal val leg: Int,
        /** With [canContinue]: that route, and the metres along it of the first limit. */
        internal val through: Pair<Route, Double>?,
        /** The trip, with the towns already routed to replaced by the exact places where the route stops in them. */
        internal val trip: Trip,
        /** How many stops of the whole trip come before those of [trip]: for a trip with lanes in it. */
        internal val before: Int = 0,
        /** The zone whose rules are the reason. */
        internal val zone: String? = null,
        /** See [Planned.shutAhead]. */
        val shutAhead: Boolean = false,
        /** The vehicle stands on a road that is too low for it: it must turn round. */
        val tooLow: SizeLimit? = null,
        /** See [Planned.shortOf]: no street that is too narrow will do as a place to stop. */
        internal val avoidsNarrow: Boolean = false,
    ) : PlanResult() {
        /** The vehicle can get to the stop, but not away from it again. */
        val noWayOut: Boolean get() = stop >= 0 && leg + before > stop

        /** As seen from a trip with [stops] more stops in front. A fault at the start is then one of the stop before it. */
        internal fun after(stops: Int) = Unreachable(stop + stops, reason, text, sizeCause, limits, canContinue, messages, leg, through, trip, before + stops, zone, shutAhead, tooLow, avoidsNarrow)
    }
}

/**
 * [Trip.shut] keeps the route out of streets the driver wants to stop short of. When another stop lies in such a street, it
 * has to be open after all: tried one by one, and only when there is no way otherwise. [short]: the stops that end before one.
 */
fun TripPlanner.planOpening(trip: Trip, short: Set<Int>): PlanResult {
    val first = plan(trip)
    if (first !is PlanResult.Unreachable || trip.shut.isEmpty() || first.stop in short) return first
    val fewer = if (trip.shut.size > 1) trip.shut.map { trip.shut - it } else emptyList()
    return (fewer + listOf(emptyList())).firstNotNullOfOrNull { plan(trip.copy(shut = it)) as? PlanResult.Planned } ?: first
}

/** Where to stop instead. */
class ClosestPoint(val at: LatLon, val road: String?, val walkM: Double, val canDriveOut: Boolean)

/**
 * Whole trips, leg by leg (docs/ROUTING-DATA-CONTRACT.md; a port of plan() in
 * pipeline/routing/router.py), and what to do when there is no legal route.
 *
 * Everything blocks: run it off the UI thread. [keepGoing] is called between engine calls and stops
 * the work by throwing.
 */
class RoutePlanner(
    private val engine: RouteEngine,
    private val rules: RoutingRules,
    private val keepGoing: () -> Unit = {},
) : TripPlanner {
    private val roads = RoadLookup(engine, rules.splits)

    /** Engine requests for routes in the last plan, for tests and timing. */
    var passes = 0
        private set

    /** The last start and stop for which there was no way back out of a narrow road: not looked for again. */
    private var notBack: Pair<LatLon, LatLon>? = null

    /** [shutAhead]: see [PlanResult.Planned.shutAhead]. */
    private class Done(val leg: LegPlanner, val solved: Solved, val turnedRound: Boolean, val short: RouteNote? = null, val shutAhead: Boolean = leg.shutAhead)

    /** Solves the leg to stop [i]. When nothing leads on forwards, the vehicle may turn round. */
    private fun solve(
        trip: Trip, i: Int, to: LatLon, depart: LocalDateTime, figures: VehicleFigures, override: Boolean = false, area: LatLon? = null,
    ): Done {
        val from = if (i == 0) trip.start else trip.stops[i - 1].at
        val heading = if (i == 0) trip.heading else null
        fun leg(heading: Double?, avoid: List<Requests.Exclusion> = trip.exclusions) =
            LegPlanner(engine, rules, roads, from, to, figures, depart, i == 0 && !trip.fromStop, override, trip.options, heading, keepGoing, area, trip.cruiseMph, trip.shut + avoid, trip.aroundSlow)
        fun run(leg: LegPlanner) = try {
            leg.solve()
        } finally {
            passes += leg.passes
        }
        if (i == 0 && !trip.fromStop && !override && trip.came.isNotEmpty() && notBack != from to to) {
            val planner = leg(null)
            val out = planner.goBack(trip.came, trip.allowed)
            if (out != null) {
                val turns = heading != null && Flat.angle(heading, Geo.bearingDegrees(out.first(), Flat.at(out, minOf(15.0, Flat.length(out))))) > 90
                // Not on through the narrow road instead: another try may turn round.
                if (turns && !trip.mayTurn) throw LegFailed(FailReason.NO_PATH)
                try {
                    return Done(planner, run(planner), turns)
                } catch (e: LegFailed) {
                    // As if nobody knew how it got there.
                }
            }
            notBack = from to to
        }
        var shutAhead = false
        if (heading != null) {
            try {
                return leg(heading).let { Done(it, run(it), false) }
            } catch (e: LegFailed) {
                if (!trip.mayTurn) throw e
                shutAhead = e.shutAhead
                // Without a heading, below.
            }
        }
        if (i > 0 && trip.exclusions.isNotEmpty()) {
            try {
                return leg(null).let { Done(it, run(it), false) }
            } catch (e: LegFailed) {
                // Far from the junction the driver left, passing it may be the only way: a stop beyond it, say.
                return leg(null, emptyList()).let { Done(it, run(it), false) }
            }
        }
        return leg(null).let { Done(it, run(it), heading != null, shutAhead = shutAhead) }
    }

    /** Solves the leg to a stop that is one exact place, or as near to it as [elsewhere] may go. */
    private fun solveExact(trip: Trip, i: Int, depart: LocalDateTime, figures: VehicleFigures, override: Boolean): Done = try {
        solve(trip, i, trip.stops[i].at, depart, figures, override)
    } catch (e: LegFailed) {
        // For a tiny vehicle no limit is in the way; and "Continue" means past the limit.
        when {
            e.reason == FailReason.NO_PATH -> elsewhere(trip, i, depart, figures, override)
            e.reason == FailReason.STOP_NOT_FOR_VEHICLE && !e.atStart && !trip.stops[i].driveIn -> beside(trip, i, depart, figures, override)
            else -> null
        } ?: throw e
    }

    /**
     * The road nearest to stop [i] isn't where the engine takes any vehicle: the loading yard behind a supermarket, a private drive. Then the nearest place where one can stop, a car park's own lanes included, main roads last. Not when it
     * is the vehicle's size that is in the way: that is for the driver to decide.
     */
    private fun beside(trip: Trip, i: Int, depart: LocalDateTime, figures: VehicleFigures, override: Boolean): Done? {
        val stop = trip.stops[i]
        // For a lorry it may be a ban on lorries.
        if (figures.type == BaseType.HGV) return null
        if (tryTo { solve(trip, i, stop.at, depart, VehicleFigures.tiny(figures.type)) } != null) return null
        val yard = roads.trueRoad(stop.at)
        var main: Done? = null
        fun offM(done: Done) = Flat.metres(done.solved.route.points.last(), stop.at)
        for (at in roads.round(stop.at, OUTSIDE_M).map { it.at }.filter { p -> yard == null || yard.places.none { Flat.metres(it, p) < SAME_ROAD_M } }.take(BESIDE_TRIES)) {
            keepGoing()
            val done = tryTo { solve(trip, i, at, depart, figures, override) } ?: continue
            val last = roads.walk(done.solved.route.points.takeLast(12))?.last() ?: continue
            if (offM(done) > OUTSIDE_M || unsuitable(last) || last.tileWay in yard?.ways.orEmpty()) continue
            if (last.roadClass in MAIN_ROADS) main = main ?: done
            else {
                main = done
                break
            }
        }
        val done = main ?: return null
        val note = RouteNote("The route ends ${(offM(done) / 10 + 0.5).toInt() * 10} m from ${stop.name}, the nearest place to stop", stopsShort = true)
        return Done(done.leg, done.solved, done.turnedRound, note.takeIf { offM(done) > BESIDE_M }, done.shutAhead)
    }

    /** Places with the metres to walk from there to [target], least first: not as the crow flies, so that it isn't across a river or a bypass. */
    private fun byWalk(target: LatLon, places: List<Place>): List<Pair<Place, Double>> {
        if (places.isEmpty()) return emptyList()
        val few = places.take(MATRIX_SIZE)
        val walk = matrix(listOf(target), few.map { it.at }, "pedestrian", JSONObject())
        return few.mapIndexed { n, p -> p to (walk[n] ?: (Flat.metres(target, p.at) * 3)) }.sortedBy { it.second }
    }

    /**
     * There is no way to stop [i]: the leg to (or from) another road near it, or null.
     *
     * 1. The stop's road joins no other in the map: the nearest road that does. With every rule
     *    ignored there is still no way, so what is in the way is never a closure, a ban or a limit:
     *    those keep their own reason.
     * 2. The stop's road is a car park's, behind a height barrier: an ordinary public road close by,
     *    never past the barrier. Not when the place is the car park itself or inside it, where the
     *    barrier is the answer.
     */
    private fun elsewhere(trip: Trip, i: Int, depart: LocalDateTime, figures: VehicleFigures, override: Boolean): Done? {
        val from = if (i == 0) trip.start else trip.stops[i - 1].at
        val to = trip.stops[i].at
        fun to(p: LatLon, atEnd: Boolean) =
            if (atEnd) solve(trip, i, p, depart, figures, override)
            else solve(if (i == 0) trip.copy(start = p, heading = null, came = emptyList()) else trip.with(i - 1, p), i, to, depart, figures, override)
        fun end(done: Done, atEnd: Boolean) = done.solved.route.points.let { if (atEnd) it.last() else it.first() }
        fun short(done: Done, atEnd: Boolean, why: String): Done {
            val (stop, name) = if (atEnd) to to trip.stops[i].name else from to if (i == 0) "you" else trip.stops[i - 1].name
            val metres = (Flat.metres(end(done, atEnd), stop) / 10 + 0.5).toInt() * 10
            val note = RouteNote("The route ${if (atEnd) "ends" else "begins"} $metres m from $name: $why", stopsShort = true)
            return Done(done.leg, done.solved, done.turnedRound, note, done.shutAhead)
        }

        if (!roads.joined(from, to)) {
            for (atEnd in listOf(true, false)) {
                val stop = if (atEnd) to else from
                for (p in roads.round(stop, ISOLATED_M).map { it.at }) {
                    keepGoing()
                    if (!(if (atEnd) roads.joined(from, p) else roads.joined(p, to))) continue
                    val done = to(p, atEnd) // what is in the way of this one is the reason from now on
                    return if (Flat.metres(end(done, atEnd), stop) > 50) short(done, atEnd, "the nearest road joins no others") else done
                }
            }
            return null
        }
        if (trip.stops[i].driveIn || override) return null
        val past = tryTo { solve(trip, i, to, depart, figures, override = true) } ?: return null
        val barrier = past.leg.barrier(past.solved) ?: return null
        // The driver has already said "Continue" to this limit.
        if (barrier.limits.all { u -> u.limits.all { it.key in trip.allowed } }) return null
        val stop = if (barrier.atEnd) to else from
        if (Flat.metres(end(past, barrier.atEnd), stop) <= INSIDE_M) return null
        for (p in roads.round(stop, OUTSIDE_M).filter { it.ordinary }) {
            keepGoing()
            val done = tryTo { to(p.at, barrier.atEnd) } ?: continue
            val end = end(done, barrier.atEnd)
            if (Flat.metres(end, stop) > OUTSIDE_M || !done.leg.onPublicRoad(barrier.atEnd)) continue
            if (roads.walkPasses(end, stop, barrier.ways)) return null // even on foot the way in is under the barrier
            val limit = barrier.limits.first().text.substringBeforeLast(",").replaceFirstChar { it.lowercase() }
            return short(done, barrier.atEnd, "$limit on the way in")
        }
        return null
    }

    private fun Trip.with(stop: Int, at: LatLon) = copy(stops = stops.mapIndexed { k, s -> if (k == stop) s.copy(at = at, area = false) else s })

    /**
     * Solves the leg to stop [i] itself. The map's point for a town is often in a pedestrian street, or
     * the road there is closed: then other roads round about are tried.
     */
    private fun solveStop(trip: Trip, i: Int, depart: LocalDateTime, figures: VehicleFigures, override: Boolean = false): Done {
        val stop = trip.stops[i]
        if (stop.carPark != null && !stop.area) tryTo { solve(trip, i, stop.carPark, depart, figures) }?.let { return it }
        if (!stop.area) return solveExact(trip, i, depart, figures, override)
        val first = try {
            return solve(trip, i, stop.at, depart, figures, override, stop.at)
        } catch (e: LegFailed) {
            e
        }
        if (first.atStart || first.reason == FailReason.NOT_CHECKED || first.reason == FailReason.TOO_MANY_TRIES) throw first
        val seen = roads.trueRoad(stop.at)?.ways.orEmpty().toHashSet()
        var tries = 0
        for (metres in AREA_RINGS) for (bearing in 0 until 360 step 45) {
            keepGoing()
            val road = roads.trueRoad(Flat.offset(stop.at, bearing.toDouble(), metres)) ?: continue
            val at = road.places.first()
            if (Flat.metres(at, stop.at) > LegPlanner.AREA_M || !seen.addAll(road.ways)) continue
            if (++tries > AREA_TRIES) throw first
            tryTo { solve(trip, i, at, depart, figures, override, stop.at) }?.let { return it }
        }
        throw first
    }

    override fun plan(trip: Trip): PlanResult {
        require(trip.stops.isNotEmpty())
        // Each leg starts where the last one ended: for a town, that is known only once its leg is planned.
        var exact = trip
        passes = 0
        val legs = ArrayList<Leg>()
        val warnings = HashSet<Int>()
        val notes = LinkedHashMap<String, RouteNote>()
        val passed = LinkedHashMap<String, SizeLimit>()
        val access = LinkedHashSet<String>()
        val met = HashSet<String>()
        val narrow = ArrayList<SizeLimit>()
        var shutAhead = false
        fun note(text: String, at: LatLon? = null, roadKnown: Boolean = true) = notes.putIfAbsent(text, RouteNote(text, at, roadKnown = roadKnown))
        var t = trip.depart

        for (i in trip.stops.indices) {
            val done = try {
                solveStop(exact, i, t, trip.figures)
            } catch (e: LegFailed) {
                val used = passes // the reference doesn't count what follows
                val stuck = unreachable(exact, i, t, e)
                passes = used
                blamed(exact, i, t, stuck.first)?.let { return it }
                val through = stuck.second
                if (through == null || stuck.first.limits.any { it.key !in trip.allowed }) return stuck.first
                through
            }
            val route = done.solved.route
            done.short?.let { notes.putIfAbsent(it.text, it) }
            if (done.shutAhead) shutAhead = true
            if (done.turnedRound) note(if (done.shutAhead) "No way through ahead: turn around when possible" else "Turn around when possible")
            narrow.addAll(narrow(done))
            for (u in done.solved.uses) {
                met.add(u.key)
                when {
                    u.atom in done.leg.freed -> {
                        val standing = done.leg.freed.values.any { it == 0.0 }
                        val what = if (u.size) "too narrow for this vehicle" else "closed"
                        note((if (!standing) "The only way out is $what" else if (u.size) "You are on a road that is $what" else "You are on a closed road") + ": ${u.text}")
                    }
                    u.size && !u.soft -> for (l in u.limits) passed.putIfAbsent(l.key, l)
                    u.soft -> {
                        access.add(u.text)
                        if (u.narrow.isNotEmpty()) note("Too narrow for this vehicle, except for access: ${u.text}", u.at)
                        if (u.atom in done.solved.opened) {
                            note((if (done.leg.unproven) "Uses a road signed except for access" else "No other way there") + ": ${u.text}", u.at)
                        }
                    }
                }
            }
            for (r in done.leg.notPlaced) note("Could not be checked on this map: ${r.text}", roadKnown = false)
            for (n in notices(route, trip.figures, t)) notes.putIfAbsent(n.text, n)
            legs.addAll(route.legs)
            warnings.addAll(route.warnings)
            t = localAfter(t, route.seconds)
            if (i == trip.stops.lastIndex) trap(exact, done, t)?.let { return it }
            if (trip.stops[i].area) exact = exact.with(i, route.end)
            else if (done.leg.to != exact.stops[i].at) exact = exact.with(i, done.leg.to)
        }
        val route = Route(legs, warnings)
        val left = Flat.metres(route.end, exact.stops.last().at)
        if (left > 100) note("The road ends ${Math.round(left / 10) * 10} m from ${trip.stops.last().name}")
        return PlanResult.Planned(route, notes.values.toList(), passed.values.toList(), access.toList(), rules.messages, met, narrow = narrow, shutAhead = shutAhead)
    }

    /** There is a way to stop [stop] and none out again: [u] is what is in the way of leaving. One that lies behind the stop: [PlanResult.Unreachable.leg]. */
    private fun noWayOut(u: PlanResult.Unreachable, stop: Int, trip: Trip) =
        PlanResult.Unreachable(stop, FailReason.STOP_LIMIT, u.text, true, u.limits, u.canContinue, u.messages, stop + 1, null, trip, shutAhead = u.shutAhead)

    /**
     * Is [u] something a vehicle can be caught behind: a barrier or narrow place, not passed by the driver's own choice? A weight
     * limit is a rule, often only for some hours: whoever got in legally isn't stuck there.
     */
    private fun catches(u: PlanResult.Unreachable, trip: Trip) =
        u.sizeCause && u.limits.any { it.dimension != null && it.dimension != Dimension.WEIGHT } && !u.limits.all { it.key in trip.allowed }

    /**
     * No way on from stop [i] - 1 to [i], because of the vehicle's size ([u]): is it the stop before that is wrong? A car park may
     * have a way in without a limit in the data, and every way out under a barrier.
     */
    private fun blamed(trip: Trip, i: Int, t: LocalDateTime, u: PlanResult.Unreachable): PlanResult.Unreachable? {
        if (i == 0 || u.stop < i - 1 || !catches(u, trip)) return null
        val from = if (i == 1) trip.start else trip.stops[i - 2].at
        tryTo { solve(trip.with(i - 1, from), i, trip.stops[i].at, t, trip.figures) } ?: return null
        return noWayOut(u, i - 1, trip)
    }

    /** The same for the last stop: it is off the public road, and from there the vehicle can't get back to where it came from. */
    private fun trap(trip: Trip, done: Done, t: LocalDateTime): PlanResult.Unreachable? {
        val last = trip.stops.lastIndex
        val end = done.solved.route.end
        // In there already, or as good as: too late to say.
        if (done.leg.onPublicRoad(true) || trip.stops[last].lane != null || Flat.metres(trip.start, end) < IN_THERE_M) return null
        val pts = done.solved.route.legs.last().points
        val back = Flat.at(pts, (Flat.length(pts) - 2000).coerceAtLeast(0.0))
        if (Flat.metres(back, end) < 50) return null
        val out = trip.with(last, end).let { it.copy(stops = it.stops + Place("", back), exclusions = emptyList(), mayTurn = true) }
        val e = try {
            solve(out, last + 1, back, t, trip.figures)
            return null
        } catch (e: LegFailed) {
            e
        }
        val u = unreachable(out, last + 1, t, e).first
        return if (catches(u, trip)) noWayOut(u, last, trip) else null
    }

    /** See [PlanResult.Planned.narrow]. Streets with the same limit one after the other, an estate say, count once. */
    private fun narrow(done: Done): List<SizeLimit> {
        class Street(val limit: SizeLimit, val fromM: Double, var toM: Double)
        val streets = ArrayList<Street>()
        for (u in done.solved.uses.sortedBy { it.fromM }) {
            if (!u.soft && u.atom !in done.leg.freed) continue
            for (l in u.narrow) {
                val last = streets.lastOrNull { it.limit.limit == l.limit }
                if (last == null || u.fromM > last.toM + LegPlanner.GAP_M) streets.add(Street(l, u.fromM, u.toM)) else last.toM = maxOf(last.toM, u.toM)
            }
        }
        return streets.map { s ->
            with(s.limit) { SizeLimit(dimension, limit, road, text, Flat.at(done.solved.route.points, s.fromM), key, s.toM - s.fromM) }
        }
    }

    override fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>): InForce? {
        var depart = trip.depart
        var before = 0.0
        route.legs.forEachIndexed { i, leg ->
            val along = LegPlanner.lengths(leg.points)
            val from = (alongM - before).coerceIn(0.0, along.last())
            before += along.last()
            if (i < nextStop) return@forEachIndexed
            // What is left of this leg, from where the vehicle is.
            val times = leg.times()
            val next = along.indexOfFirst { it > from }
            if (next < 1) return@forEachIndexed
            val part = (from - along[next - 1]) / (along[next] - along[next - 1])
            val here = Flat.along(leg.points[next - 1], leg.points[next], part)
            val now = times[next - 1] + part * (times[next] - times[next - 1])
            val points = listOf(here) + leg.points.drop(next)
            val seconds = DoubleArray(points.size) { if (it == 0) 0.0 else times[next + it - 1] - now }
            val planner = LegPlanner(engine, rules, roads, here, points.last(), trip.figures, depart, i == nextStop && !trip.fromStop, false, trip.options, null, keepGoing)
            planner.newlyInForce(points, seconds, known)?.let { u ->
                return InForce(u.kind, u.road, u.limits.firstOrNull()?.dimension, u.text, u.at, u.key)
            }
            depart = localAfter(depart, seconds.last())
        }
        return null
    }

    override fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int) = Review(current.route, null, 0.0)

    /** The same route with the time lost on slow roads ([live]) as it is now: [depart] is this moment, [alongM] along it, before stop [nextStop]. */
    internal fun retimed(route: Route, depart: LocalDateTime, alongM: Double, nextStop: Int, live: LiveRules? = rules.live): Route {
        var at: LocalDateTime? = null
        var before = 0.0
        return Route(route.legs.mapIndexed { i, leg ->
            val along = LegPlanner.lengths(leg.points)
            val here = (alongM - before).coerceIn(0.0, along.last())
            before += along.last()
            if (i < nextStop) return@mapIndexed leg
            // When this leg began, or will.
            val began = at ?: localAfter(depart, -leg.unslowedTimes()[along.indexOfFirst { it >= here }.coerceAtLeast(0)])
            leg.slowedBy(Slowdowns.lost(leg, live, began)).also { at = localAfter(began, it.seconds) }
        }, route.warnings)
    }

    /** Without [keepGoing]: it is looked at in the middle of other work too. */
    override fun ahead(look: Look): RoadView? = RoadAhead(roads) { from, heading, to ->
        LegPlanner(engine, rules, roads, from, to, look.figures, look.depart, true, true, RouteOptions(), heading, {}).onward()
    }.view(look)

    /** Why, and whether the driver's own decision could change it: then also the route that passes the limits. */
    private fun unreachable(trip: Trip, i: Int, t: LocalDateTime, failed: LegFailed): Pair<PlanResult.Unreachable, Done?> {
        val to = trip.stops[i].at
        // On a road that is too low the vehicle must turn round: it is never led past the limit.
        val low = if (i > 0 || trip.fromStop || failed.reason != FailReason.NO_PATH && !failed.atStart) null
        else LegPlanner(engine, rules, roads, trip.start, to, trip.figures, t, true, false, trip.options, null, keepGoing).startLimits().firstOrNull { it.dimension == Dimension.HEIGHT }
            ?: failed.limits.takeIf { failed.atStart }?.firstOrNull { it.dimension == Dimension.HEIGHT }
        val e = if (low == null) failed else LegFailed(FailReason.STOP_LIMIT, low.text, true).also { it.shutAhead = failed.shutAhead }
        // One of several ways to go on from here: the next is tried, and nobody is told why this one failed.
        if ((trip.exclusions.isNotEmpty() || !trip.mayTurn) && trip.allowed.isEmpty()) {
            return PlanResult.Unreachable(if (e.atStart) i - 1 else i, e.reason, e.text, false, emptyList(), false, rules.messages, i, null, trip, shutAhead = e.shutAhead, tooLow = low) to null
        }
        // Closures, bans and private roads are not about size: a tiny vehicle would be stopped too.
        val sizeCause = tryTo { solveStop(trip, i, t, VehicleFigures.tiny(trip.figures.type)) } != null
        val through = if (sizeCause) tryTo { solveStop(trip, i, t, trip.figures, override = true) } else null
        val firm = through?.solved?.uses.orEmpty().filter { it.size && !it.soft }
        var limits = firm.flatMap { it.limits }.distinctBy { it.key }
        if (through != null && limits.isEmpty()) {
            // It must still be the driver's decision, even if what is in the way can't be named.
            limits = listOf(SizeLimit(null, null, null, e.text.ifEmpty { "a size or weight limit" }, to, "unnamed:$to"))
        }
        val result = PlanResult.Unreachable(
            if (e.atStart) i - 1 else i, e.reason, e.text, sizeCause, limits, through != null, rules.messages, i,
            through?.let { it.solved.route to (firm.minOfOrNull { u -> u.fromM } ?: Flat.length(it.solved.route.points)) }, trip, shutAhead = e.shutAhead, tooLow = low,
        )
        return result to through
    }

    private fun tryTo(work: () -> Done): Done? = try {
        work()
    } catch (e: LegFailed) {
        null
    }

    // ---- warnings that don't change the route ----

    /** Fords, limits nobody could read, and orders whose exact road isn't known. */
    private fun notices(route: Route, figures: VehicleFigures, depart: LocalDateTime): List<RouteNote> {
        val leg = route.legs[0]
        val pts = leg.points
        val times = leg.times()
        val out = LinkedHashMap<String, RouteNote>()
        val placed = rules.placedWarnings
        for (k in 1 until pts.size) {
            val ends = listOfNotNull(pts.first().takeIf { k == 1 }, pts.last().takeIf { k == pts.lastIndex })
            for (s in placed.near(pts[k - 1])) {
                val r = s.record
                val at = placed.point(s)
                if (r.text in out || ends.isEmpty() && LegPlanner.farFrom(at, pts[k - 1], pts[k])) continue
                // Passed right through, or a stop is on it.
                val met = Flat.nearestOn(at, pts[k - 1], pts[k]).second <= LegPlanner.PASS_M ||
                    ends.any { Flat.project(it, placed.line(s)).offM <= LegPlanner.PASS_M }
                if (met && r.binds(figures) && r.activeAt(localAfter(depart, times[k - 1]))) out[r.text] = RouteNote(r.text, at)
            }
        }
        if (rules.unplaced.isEmpty()) return out.values.toList()

        val south = pts.minOf { it.lat } - 0.001
        val west = pts.minOf { it.lon } - 0.001
        val north = pts.maxOf { it.lat } + 0.001
        val east = pts.maxOf { it.lon } + 0.001
        // Every half hour of the trip, so that a ban in force only while passing isn't missed.
        val moments = (0 until times.last().toInt() step 1800).map { localAfter(depart, it.toDouble()) } + localAfter(depart, times.last())
        fun cell(y: Int, x: Int) = y.toLong() shl 32 or (x.toLong() and 0xffffffffL)
        fun row(p: LatLon) = floor(p.lat / 0.002).toInt()
        fun column(p: LatLon) = floor(p.lon / 0.002).toInt()
        val grid = HashMap<Long, ArrayList<Pair<LatLon, LatLon>>>()
        Flat.dense(pts, 50.0).zipWithNext { (p, _), (q, _) -> grid.getOrPut(cell(row(p), column(p))) { ArrayList() }.add(p to q) }
        fun beside(p: LatLon): Boolean {
            for (y in -1..1) for (x in -1..1) {
                val near = grid[cell(row(p) + y, column(p) + x)] ?: continue
                if (near.any { (a, b) -> Flat.nearestOn(p, a, b).second <= LegPlanner.NEAR_M }) return true
            }
            return false
        }
        for (r in rules.unplaced) {
            val box = r.box
            if (north < box[0] || south > box[2] || east < box[1] || west > box[3] || !r.binds(figures)) continue
            if (moments.none { r.activeAt(it) }) continue
            val at = r.publishedLines().firstNotNullOfOrNull { line -> Flat.dense(line, 25.0).firstOrNull { beside(it.first) }?.first } ?: continue
            val text = "Reported near here, exact road not known: ${r.text}"
            out.putIfAbsent(text, RouteNote(text, at, roadKnown = false))
        }
        return out.values.toList()
    }

    // ---- close as possible ----

    /**
     * The best legal stopping place near an unreachable stop. [streets] gives named road points
     * near a position, nearest first.
     */
    override fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>): ClosestPoint? {
        val i = maxOf(failed.stop, 0)
        val target = trip.stops[i]
        val from = if (i == 0) trip.start else failed.trip.stops[i - 1].at
        // An ordinary route shows where the closure begins; past a size limit only the special one does.
        val ahead = failed.through?.takeIf { failed.leg == i }
            ?: LegPlanner(engine, rules, roads, from, target.at, trip.figures, trip.depart, i == 0 && !trip.fromStop, false, trip.options, null, keepGoing, cruiseMph = trip.cruiseMph, avoid = trip.shut).firstBarrier()
        val before = ahead?.let { (route, blockedAt) -> beforeBarrier(route, blockedAt) }.orEmpty()
        val tried = HashSet<LatLon>()
        var fallback: ClosestPoint? = null
        // Next to a narrow street most named roads are as narrow: the road that leads there comes first.
        for (radius in (if (failed.avoidsNarrow) listOf(0.0) else emptyList()) + listOf(400.0, STREETS_M, 1500.0, 5000.0, 20_000.0)) {
            keepGoing()
            // The search data knows only roads with a name: a car park's lanes have none.
            // First any of them; if all the nearest are in a car park that is shut to the vehicle, those of public roads.
            val nameless = if (radius == 400.0 || radius == STREETS_M) roads.round(target.at, radius).filter { failed.leg <= i && radius == 400.0 || it.ordinary }.take(MATRIX_SIZE / 2).map { Place("", it.at) } else emptyList()
            val candidates = (before + nameless + if (radius == 0.0) emptyList() else streets(target.at, radius)).filter { it.at !in tried }.distinctBy { it.at }.take(MATRIX_SIZE)
            if (candidates.isEmpty()) continue
            val reachable = matrix(listOf(from), candidates.map { it.at }, trip.figures.costing, Requests.costingOptions(trip.figures))
            for ((c, metres) in byWalk(target.at, candidates.filterIndexed { n, _ -> reachable[n] != null }).take(MAX_CANDIDATES)) {
                keepGoing()
                tried.add(c.at)
                val solved = tryTo { solve(failed.trip, i, c.at, trip.depart, trip.figures) }?.solved ?: continue
                val leg = solved.route.legs.last()
                if (failed.avoidsNarrow && solved.uses.any { it.narrow.isNotEmpty() && it.toM >= Flat.length(leg.points) - LegPlanner.GAP_M }) continue
                val last = roads.walk(leg.points.takeLast(12))?.last() ?: continue
                if (unsuitable(last) || metres > MOST_WALK_M) continue
                if (failed.leg > i && !leaves(failed.trip, i, leg)) continue
                // The true end of the route, not the candidate: the figure shown must be honest.
                val stop = ClosestPoint(leg.points.last(), last.names.firstOrNull() ?: c.name.takeIf { it.isNotEmpty() }, metres, canDriveOut(leg, trip))
                if (stop.canDriveOut) return stop
                if (fallback == null || metres < fallback.walkM) fallback = stop
            }
            if (fallback != null) return fallback
        }
        return null
    }

    /** From the end of [leg], which leads near stop [i], is there a way on to the next stop, or back? */
    private fun leaves(trip: Trip, i: Int, leg: Leg): Boolean {
        val next = trip.stops.getOrNull(i + 1)?.at ?: Flat.at(leg.points, (Flat.length(leg.points) - 2000).coerceAtLeast(0.0))
        val on = trip.with(i, leg.points.last()).copy(stops = trip.stops.take(i) + Place("", leg.points.last()) + Place("", next), exclusions = emptyList())
        return tryTo { solve(on, i + 1, next, trip.depart, trip.figures) } != null
    }

    /** The last roads before the first thing in the way, nearest to it first. */
    private fun beforeBarrier(route: Route, blockedAt: Double): List<Place> {
        val edges = roads.walkLeg(route.legs[0].points) ?: return emptyList()
        return edges.filter { it.line.size > 1 && it.toM <= blockedAt + 1 && it.toM - it.fromM > 1 }.distinctBy { it.id }
            .takeLast(4).reversed().map { Place(it.names.firstOrNull().orEmpty(), Flat.middle(it.line)) }
    }

    private fun unsuitable(e: Edge): Boolean =
        e.roadClass == "motorway" || e.use == "ramp" || e.use == "ferry" || (e.oneWay && e.roadClass in setOf("trunk", "primary"))

    /** Can it carry on the way it arrived and get back without turning in the road? */
    private fun canDriveOut(leg: Leg, trip: Trip): Boolean {
        val length = Flat.length(leg.points)
        val back = Flat.at(leg.points, (length - 2000).coerceAtLeast(0.0))
        if (Flat.metres(back, leg.points.last()) < 50) return true
        val request = Requests.route(listOf(leg.points.last(), back), trip.figures, trip.depart, trip.options, emptyList(), arrival(leg.points))
        val out = try {
            Route.parse(engine.route(request.toString()))
        } catch (e: EngineError) {
            return false
        }
        return HEADING_IGNORED !in out.warnings && out.legs.none { l -> l.manoeuvres.any { it.type in U_TURNS } || doublesBack(l.points) }
    }

    private fun doublesBack(points: List<LatLon>): Boolean {
        val line = points.zipWithNext().filter { (a, b) -> Flat.metres(a, b) > 0.5 }.map { (a, b) -> Geo.bearingDegrees(a, b) }
        return line.zipWithNext().any { (a, b) -> Flat.angle(a, b) > 170 }
    }

    private fun arrival(points: List<LatLon>): Double? {
        val length = Flat.length(points)
        return if (length < 5) null else Geo.bearingDegrees(Flat.at(points, length - 10), points.last())
    }

    /** Road metres from the one source to each target, or null where there is no way. */
    private fun matrix(from: List<LatLon>, to: List<LatLon>, costing: String, options: JSONObject): List<Double?> {
        fun place(p: LatLon) = Requests.point(p).put("search_filter", JSONObject().put("exclude_restricted", true))
        val request = JSONObject().put("sources", JSONArray(from.map { place(it) })).put("targets", JSONArray(to.map { place(it) }))
            .put("costing", costing).put("costing_options", options).put("units", "kilometers")
        return try {
            val row = JSONObject(engine.matrix(request.toString())).getJSONArray("sources_to_targets").getJSONArray(0)
            to.indices.map { i -> row.optJSONObject(i)?.takeIf { !it.isNull("distance") }?.getDouble("distance")?.times(1000) }
        } catch (e: EngineError) {
            to.map { null }
        }
    }

    private companion object {
        const val STREETS_M = 401.0
        /** Farther than this isn't near a place. */
        const val MOST_WALK_M = 30_000.0
        const val IN_THERE_M = 300.0
        const val MAX_CANDIDATES = 5
        const val MATRIX_SIZE = 24
        /** Metres from the middle of a town at which to look for another road, and how many to plan a route to. */
        val AREA_RINGS = listOf(200.0, 500.0, 900.0)
        const val AREA_TRIES = 8
        /** How far from a stop on an isolated road to look for one that leads somewhere. */
        const val ISOLATED_M = 400.0
        /** A stop behind a car park's height barrier may be left on a public road this close to it. */
        const val OUTSIDE_M = 150.0
        /** A place this close to the road behind the barrier is inside the car park itself. */
        const val INSIDE_M = 40.0
        /** This near is there, and nothing needs saying. */
        const val BESIDE_M = 75.0
        const val BESIDE_TRIES = 10
        const val SAME_ROAD_M = 10.0
        val MAIN_ROADS = setOf("trunk", "primary")
        const val HEADING_IGNORED = 215
        val U_TURNS = setOf(12, 13)
    }
}
