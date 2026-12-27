package uk.co.findit.satnav.core

import java.time.LocalDateTime

/** What a zone, toll or traffic filter means for this vehicle at the time it gets there. */
enum class ZoneKind {
    CHARGE,
    /** It depends on something about the vehicle that the user hasn't filled in. */
    MAY_CHARGE,
    /** The scheme's own rules leave it open. */
    CHECK,
    UNKNOWN,
    /** Like [MAY_CHARGE], but it would be a ban. */
    MAY_BAN,
    BAN,
}

/** One zone on a route. [alongM]: where the route enters it. [text]: the line for the route page. */
class ZoneMeeting(
    val id: String, val name: String, val spoken: String, val areaId: String?, val kind: ZoneKind, val toll: Boolean,
    /** A traffic filter: there is always another way, so any detour will do. */
    val always: Boolean,
    val alongM: Double, val text: String,
    /** The most it can cost, if that is known. */
    val pence: Int? = null,
) {
    internal fun shifted(m: Double) = ZoneMeeting(id, name, spoken, areaId, kind, toll, always, alongM + m, text, pence)
}

/** A road that leads into a zone: where to shut it, its line, and its end outside. */
class ZoneGate(val shut: Requests.Exclusion, val line: List<LatLon>, val outside: LatLon)

/** The rules of zones, charges and tolls; the zones module has them. Nothing it can't tell may count as "no charge". */
interface ZoneRules {
    /** Set when the rules can't be used: to be shown with every route. */
    val message: String?

    /** Every zone that matters to this vehicle on a line with the times it is expected at each point, in order. [stops]: indices of the stops. */
    fun along(points: List<LatLon>, times: List<LocalDateTime>, stops: Set<Int>, vehicle: Vehicle): List<ZoneMeeting>
    fun gate(areaId: String): List<ZoneGate>
    fun inside(areaId: String, p: LatLon): Boolean
}

/** What a planned route has to do with zones. */
class ZoneFacts(
    /** For the route page: every charge, toll or doubt, with what the data says about paying. */
    val lines: List<String>,
    /** Areas this route was made to keep out of. */
    val shut: Set<String>,
    /** The zones it does meet, in order. */
    val meetings: List<ZoneMeeting> = emptyList(),
) {
    /** Their schemes. */
    val met: Set<String> = meetings.map { it.id }.toSet()

    operator fun plus(o: ZoneFacts) = ZoneFacts((lines + o.lines).distinct(), shut + o.shut, meetings + o.meetings)

    /** For a route that begins so many metres later. */
    fun shifted(m: Double) = ZoneFacts(lines, shut, meetings.map { it.shifted(m) })

    companion object {
        fun of(meetings: List<ZoneMeeting>, shut: Set<String>) = ZoneFacts(meetings.map { it.text }.distinct(), shut, meetings)
        val NONE = ZoneFacts(emptyList(), emptySet())
    }
}

/**
 * [roads], and the zones on them (plan, zones). A zone this vehicle is certainly banned from is as good as closed. A
 * charge, or a doubt, is avoided when the way round is short enough, unless the driver allows charges; otherwise the
 * route goes through and says so. Nothing here asks the driver anything, and details that haven't been filled in
 * never stop a route.
 */
class ZonePlanner(private val roads: TripPlanner, private val zones: ZoneRules?, private val limit: WorkLimit = WorkLimit()) : TripPlanner by roads {

    override fun plan(trip: Trip): PlanResult {
        val z = zones
        if (trip.vehicle == null || z == null || z.message != null) {
            val got = roads.plan(trip)
            return if (got !is PlanResult.Planned || trip.vehicle == null) got else got.withZones(ZoneFacts(listOf(z?.message ?: NOT_THERE), emptySet()))
        }
        val shut = LinkedHashSet<String>()
        /** The gate the vehicle stands at has been tried open, and the route went in there. */
        var everyGate = false
        fun closing(areas: Set<String>) = trip.copy(shut = trip.shut + areas.flatMap { gate(z, it, trip, everyGate) })

        var got = when (val r = begin(trip, z, shut, ::closing)) {
            is PlanResult.Planned -> r
            is PlanResult.Unreachable -> return r
        }

        // Certain bans first: whatever they cost.
        var meets = look(z, trip, got)
        for (round in 1..MOST_ROUNDS) {
            val bans = meets.filter { barred(z, it, trip) }
            if (bans.isEmpty()) break
            for (b in bans) {
                val stop = trip.stops.indexOfFirst { z.inside(b.areaId!!, it.at) }
                // From inside it may be possible to get there without going out and in again.
                if (stop >= 0 && !(z.inside(b.areaId!!, trip.start) && b.areaId !in shut)) return banned(trip, closing(shut + b.areaId), stop, b, got)
            }
            bans.firstOrNull { it.areaId!! in shut }?.let {
                // Shut, and still on the way: it can't be kept out of.
                if (everyGate) return banned(trip, closing(shut), trip.stops.lastIndex, it, got)
                everyGate = true
            }
            shut.addAll(bans.map { it.areaId!! })
            val shutTrip = closing(shut)
            got = when (val r = roads.plan(shutTrip)) {
                is PlanResult.Planned -> r
                is PlanResult.Unreachable -> return if (r.stop < 0) r else banned(trip, shutTrip, r.stop, bans[0], got)
            }
            meets = look(z, trip, got)
        }
        meets.firstOrNull { barred(z, it, trip) }?.let { return banned(trip, closing(shut), trip.stops.lastIndex, it, got) }
        if (trip.quick) return got.withZones(ZoneFacts.of(meets, shut))

        // Then what is only better avoided: one area at a time, each only if that is worth it. None of this may cost the route there is.
        val openS = got.route.seconds
        val left = HashSet<String>()
        for (round in 1..MOST_ROUNDS) {
            val m = meets.firstOrNull { unwanted(it, trip.options) && it.areaId!! !in shut && it.areaId !in left } ?: break
            val area = m.areaId!!
            val most = if (m.always) Double.MAX_VALUE else if (area in trip.keepOut) MOST_DETOUR_S else minOf(MOST_DETOUR_S, openS * MOST_DETOUR_SHARE)
            val before = got
            val round2 = if (at(z, area, trip)) null else limit.extra {
                (roads.plan(closing(shut + area)) as? PlanResult.Planned)?.let { it to look(z, trip, it) }
                    // Out of one and into another that is forbidden is no way round.
                    ?.takeIf { (new, now) -> now.none { it.areaId == area || barred(z, it, trip) } && new.route.seconds - openS <= most && Detour.fits(new, before) }
            }
            if (round2 == null) {
                left.add(area)
            } else {
                shut.add(area)
                got = round2.first
                meets = round2.second
            }
        }
        return got.withZones(ZoneFacts.of(meets, shut))
    }

    /**
     * The first route. On the way, a new one keeps out of the zones the old one kept out of, from the start and not
     * only after a look at the way through them: unless that would lead it over roads that aren't worth it.
     */
    private fun begin(trip: Trip, z: ZoneRules, shut: MutableSet<String>, closing: (Set<String>) -> Trip): PlanResult {
        val keep = if (trip.quick) trip.keepOut.filter { !at(z, it, trip) }.toSet() else emptySet()
        if (keep.isEmpty()) return roads.plan(trip)
        val round = roads.plan(closing(keep)) as? PlanResult.Planned
        val through = if (round != null && Detour.plain(round)) null else roads.plan(trip)
        if (round == null || through is PlanResult.Planned && !Detour.fits(round, through)) return through!!
        shut.addAll(keep)
        return round
    }

    /** Does the trip begin or stop in it? */
    private fun at(z: ZoneRules, area: String, trip: Trip) = z.inside(area, trip.start) || trip.stops.any { z.inside(area, it.at) }

    /** Driving into a zone that bans this vehicle. One that it stands in may be driven out of. */
    private fun barred(z: ZoneRules, m: ZoneMeeting, trip: Trip) =
        m.kind == ZoneKind.BAN && m.areaId != null && !(m.alongM < OUT_M && z.inside(m.areaId, trip.start))

    /**
     * Every road into the zone. Only the one the vehicle is on already, and heading in by, stays open unless [every] is
     * set: a road beside it, such as a ring road, is no reason to.
     */
    private fun gate(z: ZoneRules, area: String, trip: Trip, every: Boolean): List<Requests.Exclusion> = z.gate(area).filter { g ->
        val here = !every && Flat.metres(g.shut.at, trip.start) <= 2_000 && g.line.zipWithNext().any { (a, b) -> Flat.nearestOn(trip.start, a, b).second <= STANDS_ON_M }
        !here || trip.heading != null && g.shut.headingDeg != null && Flat.angle(trip.heading, g.shut.headingDeg.toDouble()) > HEADS_IN_DEG
    }.map { it.shut }

    override fun clearM(trip: Trip, road: List<LatLon>): Double {
        val z = zones?.takeIf { it.message == null }
        if (z == null || trip.vehicle == null || road.size < 2) return Double.MAX_VALUE
        return z.along(road, road.map { trip.depart }, emptySet(), trip.vehicle)
            .filter { m -> barred(z, m, trip) || m.areaId in trip.keepOut && !(m.alongM < OUT_M && z.inside(m.areaId!!, trip.start)) }
            .minOfOrNull { it.alongM } ?: Double.MAX_VALUE
    }

    private fun look(z: ZoneRules, trip: Trip, p: PlanResult.Planned): List<ZoneMeeting> {
        val points = ArrayList<LatLon>()
        val times = ArrayList<LocalDateTime>()
        val stops = HashSet<Int>()
        var at = trip.depart
        for (leg in p.route.legs) {
            val t = leg.times()
            leg.points.forEachIndexed { i, q ->
                points.add(q)
                times.add(localAfter(at, t[i]))
            }
            stops.add(points.lastIndex)
            at = localAfter(at, leg.seconds)
        }
        return z.along(points, times, stops, trip.vehicle!!)
    }

    private fun banned(trip: Trip, shut: Trip, stop: Int, m: ZoneMeeting, got: PlanResult.Planned) = PlanResult.Unreachable(
        stop, FailReason.STOP_BARRED, m.text, false, emptyList(), false, got.messages, stop, null, shut.copy(stops = trip.stops), zone = m.areaId,
    )

    /** Places to stop outside the zone: first where the roads lead into it, nearest to the stop first. */
    override fun closest(trip: Trip, failed: PlanResult.Unreachable, streets: (LatLon, Double) -> List<Place>): ClosestPoint? {
        val z = zones
        val stop = failed.trip.stops.getOrNull(failed.stop)?.at
        val area = if (z == null || stop == null || failed.trip.shut.isEmpty()) null else failed.zone?.takeIf { z.inside(it, stop) }
        if (area == null) return roads.closest(trip.copy(shut = failed.trip.shut), failed, streets)
        val edge = z!!.gate(area).map { it.outside }.filter { !z.inside(area, it) }.sortedBy { Flat.metres(it, stop!!) }
        return roads.closest(trip.copy(shut = failed.trip.shut), failed) { at, radius ->
            edge.filter { Flat.metres(it, at) <= radius }.take(12).map { Place("", it) } + streets(at, radius).filter { !z.inside(area, it.at) }
        }
    }

    override fun nowInForce(trip: Trip, route: Route, alongM: Double, nextStop: Int, known: Set<String>): InForce? {
        roads.nowInForce(trip, route, alongM, nextStop, known)?.let { return it }
        val z = zones?.takeIf { it.message == null } ?: return null
        val vehicle = trip.vehicle ?: return null
        // What is left of the route, from now.
        val points = ArrayList<LatLon>()
        val times = ArrayList<LocalDateTime>()
        val stops = HashSet<Int>()
        var at = trip.depart
        var before = 0.0
        route.legs.forEachIndexed { i, leg ->
            val along = LegPlanner.lengths(leg.points)
            val from = (alongM - before).coerceIn(0.0, along.last())
            before += along.last()
            if (i < nextStop) return@forEachIndexed
            val first = along.indexOfFirst { it >= from }.coerceAtLeast(0)
            val t = leg.times()
            for (k in first..leg.points.lastIndex) {
                points.add(leg.points[k])
                times.add(localAfter(at, t[k] - t[first]))
            }
            at = localAfter(at, leg.seconds - t[first])
            stops.add(points.lastIndex)
        }
        if (points.size < 2) return null
        val m = z.along(points, times, stops, vehicle).firstOrNull {
            it.areaId != null && KEY + it.id !in known && it.alongM > AHEAD_M && (it.kind == ZoneKind.BAN || unwanted(it, trip.options))
        } ?: return null
        return InForce(RecordKind.CLOSURE, null, null, m.text, Flat.at(points, m.alongM), KEY + m.id, zone = m)
    }

    /** A way that is only faster never leads into a zone that the present one keeps out of. */
    override fun review(trip: Trip, current: PlanResult.Planned, alongM: Double, nextStop: Int): Review {
        val z = zones?.takeIf { it.message == null }
        if (z == null || trip.vehicle == null) return roads.review(trip, current, alongM, nextStop)
        val r = roads.review(trip.copy(shut = trip.shut + current.zones.shut.flatMap { gate(z, it, trip, false) }), current, alongM, nextStop)
        val better = r.better ?: return r
        val meets = look(z, trip, better)
        if (meets.any { it.id !in current.zones.met && (it.kind == ZoneKind.BAN || unwanted(it, trip.options)) }) return Review(r.route, null, 0.0)
        return Review(r.route, better.withZones(ZoneFacts.of(meets, current.zones.shut)), r.savesS)
    }

    companion object {
        /**
         * Is [new], found unseen while [old] is driven, clearly better than what is left of that from [fromM] on? It must
         * meet no charge that the old one doesn't, and be no worse for the vehicle; and either save a charge or some minutes.
         */
        fun improves(new: PlanResult.Planned, old: PlanResult.Planned, fromM: Double, options: RouteOptions): Boolean {
            fun charges(p: PlanResult.Planned, from: Double) = p.zones.meetings.filter { it.alongM >= from && (it.kind == ZoneKind.BAN || unwanted(it, options)) }.map { it.id }.toSet()
            val was = charges(old, fromM)
            val now = charges(new, 0.0)
            if (!was.containsAll(now) || !Detour.fits(new, old, fromM)) return false
            val saves = old.route.secondsFrom(fromM) - new.route.seconds
            return if (now.size < was.size) saves >= -MOST_DETOUR_S else saves >= CLEARLY_S
        }

        private fun unwanted(m: ZoneMeeting, options: RouteOptions): Boolean = m.areaId != null && when {
            m.toll -> options.avoidTolls
            m.kind == ZoneKind.BAN -> false // dealt with, or the vehicle is in it
            m.kind == ZoneKind.MAY_BAN || m.always -> true
            else -> !options.allowCharges
        }

        /**
         * How much longer a way round a charge may take: the less of these. Provisional, until the owner has decided. On the way only the minutes count: near the zone, half as much again would soon be too much.
         */
        const val MOST_DETOUR_S = 30 * 60.0
        const val MOST_DETOUR_SHARE = 0.5

        const val NOT_THERE = "Clean air zones, charges and tolls not checked: no data on this device"
        internal const val KEY = "zone:"
        private const val MOST_ROUNDS = 8
        private const val STANDS_ON_M = 20.0
        private const val HEADS_IN_DEG = 45.0
        /** The visit that a trip from inside a zone begins with. */
        private const val OUT_M = 1.0
        private const val CLEARLY_S = 120.0
        private const val AHEAD_M = 200.0
    }
}
