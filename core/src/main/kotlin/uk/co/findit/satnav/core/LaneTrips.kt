package uk.co.findit.satnav.core

import java.time.LocalDateTime

/**
 * Trips with green lanes in them. The roads before, between and after the lanes are planned by [roads], with every
 * rule it has; a lane itself is never planned, only followed: its line comes with its end stop ([Place.lane]), from
 * whoever judged that it may be driven. So the exception for a lane can't spread to any other track. A trip without
 * lanes goes straight through to [roads].
 */
class LaneTrips(private val roads: TripPlanner) : TripPlanner {
    /** Consecutive legs of one kind: from the stop [first] on, counted from the trip's own first stop. */
    private class Part(val first: Int, val stops: List<Place>) {
        val lane: LaneWay? get() = stops[0].lane
    }

    private fun parts(stops: List<Place>): List<Part> {
        val out = ArrayList<Part>()
        var first = 0
        while (first < stops.size) {
            var end = first + 1
            if (stops[first].lane == null) while (end < stops.size && stops[end].lane == null) end++
            out.add(Part(first, stops.subList(first, end)))
            first = end
        }
        return out
    }

    /** The trip along the roads of [part], from the end of what comes before it. */
    private fun Trip.along(part: Part, at: LocalDateTime): Trip {
        val more = shut + part.stops.flatMap { s -> s.shut.map { Requests.Exclusion(it, null) } }
        return if (part.first == 0) copy(stops = part.stops, shut = more)
        else copy(start = stops[part.first - 1].at, stops = part.stops, depart = at, heading = null, mayTurn = true, fromStop = true, shut = more)
    }

    override fun plan(trip: Trip): PlanResult {
        if (trip.stops.none { it.lane != null }) return roads.plan(trip)
        val done = ArrayList<PlanResult.Planned>()
        var zones = ZoneFacts.NONE
        val legs = ArrayList<Leg>()
        var at = trip.depart
        val parts = parts(trip.stops)
        for ((i, part) in parts.withIndex()) {
            val from = if (part.first == 0) trip.start else trip.stops[part.first - 1].at
            // Already at the lane, or one lane begins where the other ends: no road is needed, and there may be none.
            val joins = part.stops.size == 1 && i < parts.lastIndex && Flat.metres(from, part.stops[0].at) <= JOIN_M
            val lane = part.lane?.let { if (part.first == 0) rest(it, from) else it }
                ?: if (joins) LaneWay(listOf(from, part.stops[0].at), Flat.metres(from, part.stops[0].at) / 2) else null
            if (lane != null) {
                legs.add(leg(lane))
                at = localAfter(at, lane.seconds)
                continue
            }
            val before = legs.sumOf { Flat.length(it.points) }
            when (val got = roads.plan(trip.along(part, at))) {
                is PlanResult.Unreachable -> return got.after(part.first)
                is PlanResult.Planned -> {
                    done.add(got)
                    zones += got.zones.shifted(before)
                    legs.addAll(got.route.legs)
                    at = localAfter(at, got.route.seconds)
                }
            }
        }
        return PlanResult.Planned(
            Route(legs, done.flatMap { it.route.warnings }.toSet()), done.flatMap { it.notes }.distinctBy { it.text }, done.flatMap { it.passes }.distinctBy { it.key },
            done.flatMap { it.access }.distinct(), done.firstOrNull()?.messages ?: NOTHING_CHECKED, done.flatMap { it.met }.toSet(), done.any { it.live },
            zones, done.flatMap { it.narrow }, done.firstOrNull()?.shutAhead == true,
        )
    }

    /** What is still ahead of a vehicle that is already on the lane; all of it for one that isn't there yet. */
    private fun rest(lane: LaneWay, from: LatLon): LaneWay {
        var best = Triple(0, 0.0, Double.MAX_VALUE)
        for (i in 1 until lane.line.size) {
            val (t, off) = Flat.nearestOn(from, lane.line[i - 1], lane.line[i])
            if (off < best.third) best = Triple(i - 1, t, off)
        }
        if (best.third > ON_LANE_M) return lane
        val (i, t, _) = best
        val line = listOf(Flat.along(lane.line[i], lane.line[i + 1], t)) + lane.line.drop(i + 1)
        val length = Flat.length(line)
        return if (length < 1) lane else LaneWay(line, lane.seconds * length / Flat.length(lane.line))
    }

    /** One long "carry on": nothing on a lane is announced by the ordinary turn-by-turn guidance. */
    private fun leg(lane: LaneWay): Leg {
        val metres = Flat.length(lane.line)
        return Leg(lane.line, listOf(Manoeuvre(8, 0, lane.line.lastIndex, lane.seconds, metres, emptyList(), null)), metres, lane.seconds)
    }

    /**
     * Does [work] for each stretch of road still ahead: its trip from now on, which legs of [route] it is, and how far
     * along those the vehicle is. [trip] holds only the stops from [nextStop] on. [work] answers whether that is enough.
     */
    private fun ahead(trip: Trip, route: Route, alongM: Double, nextStop: Int, work: (Trip, List<Int>, Double) -> Boolean) {
        val starts = route.legs.runningFold(0.0) { sum, leg -> sum + Flat.length(leg.points) }
        var at = trip.depart
        for (part in parts(trip.stops)) {
            val which = part.stops.indices.map { nextStop + part.first + it }.filter { it < route.legs.size }
            if (which.isEmpty()) return
            val length = starts[which.last() + 1] - starts[which.first()]
            // Only the first one can be partly behind the vehicle.
            val along = if (part.first == 0) (alongM - starts[which.first()]).coerceIn(0.0, length) else 0.0
            if (part.lane == null && work(trip.along(part, at), which, along)) return
            at = localAfter(at, which.sumOf { route.legs[it].seconds } * (1 - along / length.coerceAtLeast(1.0)))
        }
    }

    override fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>): InForce? {
        if (trip.stops.none { it.lane != null }) return roads.nowInForce(trip, route, alongM, nextStop, known)
        var found: InForce? = null
        ahead(trip, route, alongM, nextStop) { part, legs, along ->
            found = roads.nowInForce(part, Route(legs.map { route.legs[it] }, route.warnings), along, 0, known)
            found != null
        }
        return found
    }

    /** Lanes stay as they are; each stretch of road may get other times, and the one being driven a better way to the same lane. */
    override fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int): Review {
        if (trip.stops.none { it.lane != null }) return roads.review(trip, current, alongM, nextStop)
        val legs = current.route.legs.toMutableList()
        var better: Review? = null
        var replaced: List<Int> = emptyList()
        ahead(trip, current.route, alongM, nextStop) { part, which, along ->
            val r = roads.review(part, current.with(Route(which.map { current.route.legs[it] }, current.route.warnings)), along, 0)
            which.forEachIndexed { k, i -> legs[i] = r.route.legs[k] }
            if (r.better != null && !part.fromStop) {
                better = r
                replaced = which
            }
            false
        }
        val route = Route(legs, current.route.warnings)
        val b = better?.better ?: return Review(route, null, 0.0)
        val whole = Route(b.route.legs + legs.drop(replaced.last() + 1), b.route.warnings)
        return Review(route, b.with(whole), better!!.savesS)
    }

    override fun ahead(look: Look) = roads.ahead(look)
    override fun clearM(trip: Trip, road: List<LatLon>) = roads.clearM(trip, road)

    override fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>): ClosestPoint? =
        if (failed.before == 0 && trip.stops.none { it.lane != null }) roads.closest(trip, failed, streets)
        else roads.closest(failed.trip, failed.after(-failed.before), streets)

    private companion object {
        const val JOIN_M = 30.0
        const val ON_LANE_M = 40.0
        /** Lanes only: no road was planned, so no list of closures was looked at either. */
        val NOTHING_CHECKED = DataMessages(emptyList(), emptyList())
    }
}
