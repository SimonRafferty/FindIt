package uk.co.findit.satnav.core

import java.time.LocalDateTime
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/** Why a leg has no route. The same words as in the reference, so that the two can be compared. */
enum class FailReason(val key: String) {
    NO_PATH("no_path"), NO_ROAD("no_road"), STOP_CLOSED("stop_closed"), STOP_LIMIT("stop_limit"), STOP_BARRED("stop_barred"),
    /** The engine moved the stop elsewhere: the road there isn't for this vehicle. */
    STOP_NOT_FOR_VEHICLE("stop_not_for_vehicle"),
    TOO_MANY_TRIES("too_many_tries"),
    /** The engine couldn't say which roads the route uses: such a route is never shown. */
    NOT_CHECKED("not_checked"),
}

internal class LegFailed(
    val reason: FailReason, val text: String = "", val atStart: Boolean = false,
    /** What the vehicle is over on the road of the stop, if that is why. */
    val limits: List<SizeLimit> = emptyList(),
) : Exception(reason.key) {
    /** With a direction to set off in: the road ahead is closed or limited, so there really is no way through. */
    var shutAhead = false
}

/** A rule that a route comes up against, on one piece of road between two junctions. */
internal class Use(
    /** A [Stretch] of a record, or the number of an edge in the tiles. */
    val atom: Any,
    /** Metres from the leg's start. */
    val fromM: Double,
    val toM: Double,
    /** "Except for access": allowed in one unbroken run from a stop. Everything else is firm. */
    val soft: Boolean,
    /** A size or weight limit: what the driver's own "Continue" may pass. */
    val size: Boolean,
    /** Soft pieces of one zone form one run. */
    val zone: Any,
    val kind: RecordKind,
    val text: String,
    val road: String?,
    /** Every limit here that the vehicle is over: "Continue" must show, and have agreed to, them all. */
    val limits: List<SizeLimit>,
    /** Stays the same from plan to plan. */
    val key: String,
    val at: LatLon,
) {
    /** The widths here that the vehicle is over. */
    val narrow: List<SizeLimit> get() = limits.filter { it.dimension == Dimension.WIDTH }

    fun until(m: Double) = Use(atom, fromM, m, soft, size, zone, kind, text, road, limits, key, at)
}

/** How a leg was solved: the rules it still meets, and those that had to be opened. */
internal class Solved(val route: Route, val uses: List<Use>, val opened: Set<Any>)

/**
 * One leg: ask the engine, list every rule the answer breaks, shut those roads, ask again. A port
 * of class Leg in pipeline/routing/router.py, which explains the rules; keep the two alike.
 */
internal class LegPlanner(
    private val engine: RouteEngine,
    private val rules: RoutingRules,
    private val roads: RoadLookup,
    val from: LatLon,
    val to: LatLon,
    private val vehicle: VehicleFigures,
    private val depart: LocalDateTime,
    /** The leg starts where the vehicle stands: it may drive out of a closure it is in. */
    private val startIsVehicle: Boolean,
    /** The driver's "Continue": size and weight limits are passed where they must be. */
    private val override: Boolean,
    private val options: RouteOptions,
    private val heading: Double?,
    private val keepGoing: () -> Unit,
    /** The middle of the town, lake, ... that is the destination: any road within AREA_M of it will do. Null: exactly [to]. */
    private val area: LatLon? = null,
    private val cruiseMph: Double = Vehicle.DEFAULT_CRUISE_MPH,
    /** Shut in every request, besides the roads that are closed to this vehicle: see [Trip.exclusions]. */
    private val avoid: List<Requests.Exclusion> = emptyList(),
    /** See [Trip.aroundSlow]. */
    private val aroundSlow: Boolean = false,
) {
    private class Point(val at: LatLon, val headingDeg: Int, val dirs: Int)

    private val book = rules.book
    private val truck = vehicle.type == BaseType.HGV
    /** Where to shut each piece. */
    private val points = HashMap<Any, Point>()
    /** Pieces of the closure the vehicle stands in, and their distance from it. */
    val freed = LinkedHashMap<Any, Double>()
    /** Records near the route whose road can't be found in these tiles. */
    val notPlaced = LinkedHashSet<RoadRecord>()
    /** The pieces of road of the last route looked at. */
    private var driven: List<Edge> = emptyList()
    /** Firm rules met right at a stop: the best explanation when there is no way. */
    private var atEnds: List<Use> = emptyList()
    var passes = 0
        private set
    /** The tries ran out before every other way had been looked at. */
    var unproven = false
        private set
    /** The vehicle must be led off a road that is too narrow for it: see [solve]. */
    private var outOfNarrow = false
    /** Pieces of road in the tiles that are only too narrow, nothing else, and their line as far as it was seen. */
    private val narrow = HashMap<Long, List<LatLon>>()
    /** The width limit of each of those. */
    private val widths = HashMap<Long, Double>()
    /** Set when it leaves a narrow road by the way it came in: see [goBack]. */
    private var back: Back? = null

    /** Places to be led by, with the direction there; and the same road driven inwards again, which is shut. */
    private class Back(val through: List<Requests.Exclusion>, val shut: List<Requests.Exclusion>)

    /** Setting off in the vehicle's own direction, something firm was met within [AHEAD_M]. */
    var shutAhead = false
        private set

    // ---- questions to the engine ----

    private fun ask(closed: Set<Any>, target: JSONObject? = null): Route {
        keepGoing()
        val excluded = closed.map { atom ->
            val p = points.getValue(atom)
            Requests.Exclusion(p.at, if (p.dirs == 3) null else if (p.dirs == 1) p.headingDeg else (p.headingDeg + 180) % 360)
        }
        val tiny = VehicleFigures.tiny(vehicle.type)
        val figures = when {
            override -> tiny
            outOfNarrow -> VehicleFigures(vehicle.type, vehicle.sizes + (Dimension.WIDTH to tiny[Dimension.WIDTH]))
            else -> vehicle
        }
        val request = Requests.route(listOf(from, to), figures, depart, options, excluded + avoid + back?.shut.orEmpty(), heading)
        back?.let { b ->
            val ends = request.getJSONArray("locations")
            val by = b.through.map { Requests.point(it.at).put("type", "through").put("heading", it.headingDeg).put("heading_tolerance", 45) }
            request.put("locations", JSONArray(listOf(ends[0]) + by + ends[1]))
        }
        if (aroundSlow) {
            // Roughly when each would be reached.
            val slow = rules.live?.slow.orEmpty().filter { it.activeAt(localAfter(depart, Flat.metres(from, it.at) / 20)) }
            val pieces = slow.flatMap { Requests.slower(it) } + rules.live?.queues().orEmpty().map { (line, factor) -> Requests.slower(line, factor) }
            if (pieces.isNotEmpty()) request.put("linear_cost_factors", JSONArray(pieces))
        }
        target?.let { request.getJSONArray("locations").put(1, it) }
        val route = Route.parse(engine.route(request.toString()))
        if (SIZE_NOT_HONOURED in route.warnings) throw LegFailed(FailReason.NOT_CHECKED, "the vehicle's size could not be checked")
        return route
    }

    /** The route with the times this vehicle will take; notes the roads it runs along. */
    private fun timed(route: Route): Route {
        val leg = route.legs[0]
        driven = roads.walkLeg(leg.points) ?: throw LegFailed(FailReason.NOT_CHECKED, "the roads of this route could not be checked")
        val real = leg.driven(driven, RealTimes.lost(leg.points, driven, truck, cruiseMph))
        return Route(listOf(real.slowedBy(Slowdowns.lost(real, rules.live, depart))), route.warnings)
    }

    private fun placed(s: Stretch): Boolean = book.place(s) { roads.find(it) }

    // ---- which rules does a route break? ----

    /** Of the route [timed] last. */
    private fun uses(route: Route): List<Use> {
        val leg = route.legs[0]
        val tiles = tileRules(everywhere = override || outOfNarrow || ACCESS_OPENED in route.warnings)
        return (recordUses(leg.points, leg.times()) + tiles).sortedBy { it.fromM }
    }

    /**
     * What a route already being driven has come up against since it was planned: the first closure,
     * ban or order on this rest of a leg, setting off now, that isn't one of the [known] ones. Only
     * records depend on the time; the limits in the tiles are as they were.
     */
    fun newlyInForce(pts: List<LatLon>, times: DoubleArray, known: Set<String>): Use? =
        broken(recordUses(pts, times).toList(), emptySet(), Flat.length(pts)).filter { it.key !in known }.minByOrNull { it.fromM }

    /** The closures and orders met. [times]: seconds from the leg's start at each point. */
    private fun recordUses(pts: List<LatLon>, times: DoubleArray): Collection<Use> {
        val along = lengths(pts)
        val found = LinkedHashMap<Stretch, Use>()

        fun add(s: Stretch, way: Int, a: Double, b: Double, seconds: List<Double>) {
            val r = s.record
            if (s in found || way and s.dirs == 0 || !r.binds(vehicle)) return
            if (seconds.none { r.activeAt(localAfter(depart, it)) }) return
            if (!placed(s)) {
                notPlaced.add(r)
                return
            }
            points[s] = Point(book.point(s), s.headingDeg, s.dirs)
            val at = book.point(s)
            val over = limitsOver(r, at)
            found[s] = Use(s, maxOf(0.0, a), minOf(along.last(), b), r.accessOnly, r.hasLimits, r.zone ?: r, r.kind, r.text, r.road, over, r.id, at)
        }

        // Inside a route every road is driven from junction to junction, so passing the middle of a stretch is the test.
        var cell: Long? = null
        var near: Set<Stretch> = emptySet()
        for (k in 1 until pts.size) {
            val a = pts[k - 1]
            val b = pts[k]
            val c = RecordBook.cell(a)
            if (c != cell) {
                cell = c
                near = book.near(a)
            }
            val piece = listOf(a, b)
            for (s in near) {
                var p = book.point(s)
                if (farFrom(p, a, b)) continue
                var hit = Flat.project(p, piece)
                if (hit.offM > PASS_M) {
                    if (book.sameBuild(s) || hit.offM > NEAR_M || book.lookedFor(s)) continue
                    // Another map build, and near: find out now where this stretch lies in these tiles, then test again.
                    if (s.record.binds(vehicle) && s.record.activeAt(localAfter(depart, times[k - 1])) && !placed(s)) {
                        notPlaced.add(s.record)
                        continue
                    }
                    p = book.point(s)
                    hit = Flat.project(p, piece)
                    if (hit.offM > PASS_M) continue
                }
                val gap = turn(Flat.heading(a, b), s.headingDeg)
                val way = if (gap < 50) 1 else if (gap > 130) 2 else 0
                val middle = along[k - 1] + hit.alongM
                add(s, way, middle - s.lengthM / 2, middle + s.lengthM / 2, listOf(times[k - 1]))
            }
        }
        // The first and last roads may be driven in part only: compare them along their whole length.
        for (end in endPieces(pts, along, times)) {
            val dense = Flat.dense(end.line, 3.0)
            val close = LinkedHashSet<Stretch>()
            for (i in dense.indices step 200) close.addAll(book.near(dense[i].first))
            close.addAll(book.near(dense.last().first))
            for (s in close) {
                if (s in found || book.sameBuild(s) && end.ways.isNotEmpty() && s.way !in end.ways) continue
                if (!s.record.binds(vehicle) || end.seconds.none { s.record.activeAt(localAfter(depart, it)) }) continue
                val placed = placed(s)
                val line = book.line(s)
                val on = ArrayList<Triple<Double, Double, Int>>()
                for (k in 1 until dense.size) {
                    val (p, d) = dense[k - 1]
                    val q = dense[k].first
                    if (p == q) continue
                    val hit = Flat.project(p, line)
                    if (hit.offM > if (placed) PASS_M else NEAR_M) continue
                    val gap = turn(Flat.heading(p, q), hit.headingDeg)
                    if (gap in 50..130) continue
                    on.add(Triple(d, hit.alongM, if (gap < 50) 1 else 2))
                }
                if (on.isEmpty() || on.maxOf { it.second } - on.minOf { it.second } < 1) continue
                if (!placed) {
                    notPlaced.add(s.record) // its road can't be told in these tiles: warn, shut nothing
                } else {
                    add(s, on[on.size / 2].third, end.fromM + on.first().first, end.fromM + on.last().first, end.seconds)
                }
            }
        }
        return found.values
    }

    private fun limitsOver(r: RoadRecord, at: LatLon): List<SizeLimit> =
        r.limits.filter { (d, limit) -> vehicle.over(d, limit) }.map { (d, limit) -> SizeLimit(d, limit, r.road, r.text, at, "${r.id}:$d") }

    private class EndPiece(val line: List<LatLon>, val fromM: Double, val ways: Set<Long>, val seconds: List<Double>)

    /** The first and the last road of a route. */
    private fun endPieces(pts: List<LatLon>, along: DoubleArray, times: DoubleArray): List<EndPiece> {
        val out = ArrayList<EndPiece>()
        for (first in listOf(true, false)) {
            var line = if (first) pts.take(60) else pts.takeLast(60)
            val edges = if (line.size > 1) roads.walk(line) else null
            val ways = HashSet<Long>()
            if (edges != null) {
                line = emptyList()
                // A stop within a few metres of a junction can leave a sliver of an edge; take its neighbour along.
                for (e in (if (first) edges else edges.reversed()).take(2)) {
                    ways.add(e.way)
                    line = if (first) line.dropLast(1) + e.line else e.line.dropLast(1) + line
                    if (Flat.length(line) >= 5) break
                }
            }
            if (line.size < 2) continue
            val length = Flat.length(line)
            val fromM = if (first) 0.0 else maxOf(0.0, along.last() - length)
            val far = if (first) along.indexOfFirst { it >= length - 1 }.let { if (it < 0) along.size - 1 else it }
            else along.indexOfLast { it <= fromM + 1 }
            out.add(EndPiece(line, fromM, ways, if (first) listOf(times[0], times[far]) else listOf(times[far], times.last())))
        }
        return out
    }

    /**
     * Rules in the tiles on the roads driven: access-only roads and fords (soft), and limits the
     * vehicle is over. The engine keeps them all by itself, except in the run of "except for
     * access" roads next to a stop, where it also lifts heights and widths. So without a second
     * attempt only those two runs need looking at.
     */
    private fun tileRules(everywhere: Boolean): Collection<Use> {
        val edges = driven
        val out = ArrayList<Use>()
        if (everywhere) out.addAll(rulesOn(edges)) else {
            for (order in listOf(edges, edges.reversed())) {
                for (some in order.chunked(10)) out.addAll(rulesOn(some).ifEmpty { break })
            }
        }
        // A road met twice (from both ends, or where two pieces join) counts once.
        val merged = ArrayList<Use>()
        for (same in out.groupBy { it.atom }.values) {
            for (u in same.sortedBy { it.fromM }) {
                val last = merged.lastOrNull()
                if (last != null && last.atom == u.atom && u.fromM <= last.toM + 1) merged[merged.lastIndex] = last.until(maxOf(last.toM, u.toM))
                else merged.add(u)
            }
        }
        return merged
    }

    private fun rulesOn(edges: List<Edge>): List<Use> {
        val out = ArrayList<Use>()
        for (e in edges) {
            if (e.line.size < 2) continue
            val over = rules.tiles.limits(e.id).filter { (if (truck) it.trucks else it.cars) && vehicle.over(it.dimension, it.value) }
            val accessOnly = rules.tiles.accessOnly(e.id, truck)
            if (over.isEmpty() && !accessOnly) continue
            val road = e.names.firstOrNull()
            val middle = Flat.middle(e.line)
            points[e.id] = Point(middle, 0, 3)
            out.add(
                if (over.isNotEmpty()) {
                    val limits = over.map { sizeLimit(it, e, middle) }.distinctBy { it.key }
                    if (over.all { it.dimension == Dimension.WIDTH } && Flat.length(e.line) > (narrow[e.id]?.let { Flat.length(it) } ?: 0.0)) {
                        narrow[e.id] = e.line
                        widths[e.id] = over.minOf { it.value }
                    }
                    Use(
                        // Height and length: never.
                        e.id, e.fromM, e.toM, over.all { (it.dimension == Dimension.WEIGHT || it.dimension == Dimension.WIDTH) && it.exceptAccess }, true,
                        "${over[0].dimension} ${over[0].value}", RecordKind.LIMIT, limits[0].text, road, limits, limits[0].key, middle,
                    )
                } else {
                    Use(
                        e.id, e.fromM, e.toM, true, false, "access", RecordKind.ACCESS,
                        "Access only, ${road ?: "unnamed road"}", road, emptyList(), "way${e.way}:access", middle,
                    )
                },
            )
        }
        return out
    }

    // ---- which of them are allowed? ----

    /** The uses that are not allowed. [lifted]: opened because nothing else reaches the stop; null = all that may be opened. */
    fun broken(uses: List<Use>, lifted: Set<Any>?, length: Double): List<Use> {
        val ok = HashSet<Any>()
        for (u in uses) {
            if (u.atom in freed || (u.soft || override && u.size) && (lifted == null || u.atom in lifted)) ok.add(u.atom)
        }
        for (fromStart in listOf(true, false)) {
            val reach = HashMap<Pair<Any, Boolean>, Double>()
            for (u in if (fromStart) uses.sortedBy { it.fromM } else uses.sortedByDescending { it.toM }) {
                val near = if (fromStart) u.fromM else length - u.toM
                val far = if (fromStart) u.toM else length - u.fromM
                // From where the vehicle happens to be, a width is no short cut: only when it stands on that very road.
                val onIt = fromStart && startIsVehicle && u.narrow.isNotEmpty()
                val run = u.zone to onIt
                val so = reach[run]
                if (u.soft && near <= (if (so != null) so + GAP_M else if (onIt) 1.0 else GAP_M)) { // one unbroken run from the stop, within one zone
                    reach[run] = maxOf(so ?: 0.0, far)
                    ok.add(u.atom)
                }
            }
        }
        return uses.filter { it.atom !in ok }
    }

    /** A firm record is shut everywhere at once, which saves a pass for each piece; a soft one only where it is misused. */
    private fun wholeRecord(u: Use): Set<Any> {
        val s = u.atom as? Stretch
        if (s == null || u.soft) return setOf(u.atom)
        val out = hashSetOf<Any>(s)
        for (other in s.record.stretches) {
            if (!placed(other)) continue
            points[other] = Point(book.point(other), other.headingDeg, other.dirs)
            out.add(other)
        }
        return out
    }

    /** Plans with the given atoms opened (null: everything that may be), but never through [without]. */
    private fun attempt(lifted: Set<Any>?, without: Set<Any> = emptySet()): Pair<Route, List<Use>> {
        val shut = LinkedHashSet<Any>(without)
        while (true) {
            if (passes >= MAX_ROUTES) {
                throw LegFailed(FailReason.TOO_MANY_TRIES, "too many roads on the way are closed or restricted for this vehicle: try a stop on the way")
            }
            val closed = shut.filterTo(LinkedHashSet()) { it !in freed && (lifted == null || it !in lifted) }
            val answer = try {
                passes++
                ask(closed)
            } catch (e: EngineError) {
                if (e.code !in NO_WAY) throw RoutingRefused("The routing engine refused the request (${e.code}).")
                // With a heading, turning round comes before driving through a closure: see RoutePlanner.solve.
                // And a road the driver has turned away from shuts nobody in: without those, there may be a way that breaks no rule.
                if (startIsVehicle && back == null && heading == null && avoid.isEmpty() && lifted == null && without.isEmpty() && nextWayOut(shut)) continue
                throw LegFailed(FailReason.NO_PATH)
            }
            val route = timed(answer)
            val uses = uses(route)
            val length = Flat.length(route.points)
            val bad = uses.filter { it.atom in without }.ifEmpty { broken(uses, lifted, length) }
            if (bad.isEmpty()) {
                checkEnds(route)
                return route to uses
            }
            bad.filter { !it.soft && (it.fromM <= 1 || it.toM >= length - 1) }.let { if (it.isNotEmpty()) atEnds = it }
            // The vehicle is on this closed road already: it may drive off it.
            val here = bad.filter { startIsVehicle && back == null && it.fromM <= 1 && it.atom !in freed && standingOn(it.atom) }
            // The road it is on isn't the way ahead.
            if (heading != null && bad.any { !it.soft && it.fromM <= AHEAD_M && it !in here }) shutAhead = true
            if (here.isNotEmpty()) {
                here.forEach { freed[it.atom] = 0.0 }
                continue
            }
            if (bad.any { it.atom in without }) throw LegFailed(FailReason.NO_PATH)
            val stuck = bad.filter { it.atom in closed }
            if (stuck.isNotEmpty()) {
                // Shutting a road does not stop the engine starting or ending on it: a stop is on that road itself.
                val atStart = stuck.filter { it.fromM <= 1 }
                if (atStart.isNotEmpty() && startIsVehicle && back == null && atStart.all { canLeave(it.atom) }) {
                    atStart.forEach { freed[it.atom] = 0.0 }
                    continue
                }
                throw stopFault((atStart.ifEmpty { stuck })[0])
            }
            for (u in bad) shut.addAll(wholeRecord(u))
        }
    }

    private fun stopReason(kind: RecordKind) = when (kind) {
        RecordKind.CLOSURE -> FailReason.STOP_CLOSED
        RecordKind.LIMIT -> FailReason.STOP_LIMIT
        else -> FailReason.STOP_BARRED
    }

    private fun stopFault(u: Use) = LegFailed(stopReason(u.kind), u.text, u.fromM <= 1, u.limits)

    /** There is no way. Says so when it is because a stop lies on a closed or restricted road. */
    private fun why(): LegFailed? {
        atEnds.firstOrNull()?.let { return stopFault(it) }
        for ((p, atStart) in listOf(to to false, from to true)) {
            val place = roads.trueRoad(p)?.places?.firstOrNull() ?: continue
            for (s in book.near(place)) {
                val r = s.record
                if (atStart && startIsVehicle && canLeave(s)) continue // it may leave: that is not what stops it
                if (!r.accessOnly && r.binds(vehicle) && r.activeAt(depart) && Flat.project(place, book.line(s)).offM <= PASS_M) {
                    return LegFailed(stopReason(r.kind), r.text, atStart, limitsOver(r, book.point(s)))
                }
            }
        }
        return null
    }

    // ---- leaving a closed road ----

    /** Is the start between the ends of this closed stretch, and not just at the junction where it begins? */
    private fun standingOn(atom: Any): Boolean {
        if (!canLeave(atom)) return false
        if (atom !is Stretch) return true // its road is known to be too narrow where it stands: see solve()
        val line = book.line(atom)
        val total = Flat.length(line)
        val edge = minOf(5.0, total / 4)
        val at = Flat.project(from, line).alongM
        return edge < at && at < total - edge
    }

    /** Only a closure, a ban or a width limit may be driven out of. Never a height, length or weight limit. */
    private fun canLeave(atom: Any) =
        if (atom is Stretch) atom.record.limits.none { (d, limit) -> d != Dimension.WIDTH && vehicle.over(d, limit) } else atom in narrow

    /** The width limit of a piece that may be driven out of; null for a closure or a ban. */
    private fun widthOf(atom: Any): Double? = if (atom is Stretch) atom.record.limits[Dimension.WIDTH] else widths[atom]

    private fun lineOf(atom: Any): List<LatLon> = if (atom is Stretch) book.line(atom) else narrow.getValue(atom as Long)
    private fun lengthOf(atom: Any): Double = if (atom is Stretch) atom.lengthM else Flat.length(narrow.getValue(atom as Long))

    /** Limits in the tiles that the vehicle is over on the road where it stands (or [at] another place). None at a junction with a road that it fits. */
    fun startLimits(at: LatLon = from): List<SizeLimit> {
        val pieces = roads.trueRoad(at)?.pieces.orEmpty()
        val each = pieces.map { p ->
            rules.tiles.limits(p.id).filter { (if (truck) it.trucks else it.cars) && vehicle.over(it.dimension, it.value) }.map { sizeLimit(it, p, at) }
        }
        return if (each.any { it.isEmpty() }) emptyList() else each.flatten().distinctBy { it.key }
    }

    private fun sizeLimit(l: TileLimit, e: Edge, at: LatLon): SizeLimit {
        val road = e.names.firstOrNull()
        val text = "${l.dimension.key.replaceFirstChar { c -> c.uppercase() }} limit ${figure(l.value)} ${if (l.dimension == Dimension.WEIGHT) "t" else "m"}, ${road ?: "unnamed road"}"
        return SizeLimit(l.dimension, l.value, road, text, at, "way${e.way}:${l.dimension}:${l.value}")
    }

    /** Is the vehicle shut in, or is it the destination that can't be reached? Tries roads about 5 km away all round. */
    private fun boxedIn(shut: Set<Any>): Boolean {
        var probes = 0
        for ((east, north) in ALL_ROUND) {
            val k = 5000 / 111_195.0
            val p = LatLon(from.lat + north * k, from.lon + east * k / Math.cos(Math.toRadians(from.lat)))
            // The engine passes over roads that lead nowhere by itself.
            val target = Requests.point(p).put("search_cutoff", 1500).put("minimum_reachability", 50)
            try {
                ask(shut, target)
                return false
            } catch (e: EngineError) {
                if (e.code == NO_ROAD_NEAR) continue // the sea, or a moor
            }
            if (++probes == 4) break
        }
        return probes > 0
    }

    /**
     * There is no way. If the vehicle itself is shut in, frees the next piece of closed road, the one
     * with the shortest way to its far end: it touches a piece already freed, or can be reached over
     * open road. Never the whole closure. A width limit tighter than the one the vehicle is on (or, on
     * an open road, than the widest one) only when the others give no way out. False: nothing (more) to
     * free.
     */
    private fun nextWayOut(all: Set<Any>): Boolean {
        val shut = all.filterTo(LinkedHashSet()) { it !in freed }
        val can = shut.filter { canLeave(it) }
        if (can.isEmpty() || freed.size >= MAX_WAY_OUT || !boxedIn(shut)) return false
        val limits = can.mapNotNull { widthOf(it) }.distinct().sortedDescending()
        val least = freed.keys.mapNotNull { widthOf(it) }.minOrNull() ?: limits.firstOrNull() ?: 0.0
        for (limit in listOf(least) + limits.filter { it < least }) {
            val (metres, atom) = wayOut(can.filter { (widthOf(it) ?: limit) >= limit }, shut) ?: continue
            freed[atom] = metres
            return true
        }
        return false
    }

    /** The one of these pieces with the shortest way out, after the metres to its far end. */
    private fun wayOut(can: List<Any>, shut: Set<Any>): Pair<Double, Any>? {
        fun ends(atom: Any) = lineOf(atom).let { listOf(it.first(), it.last()) }
        val have = freed.flatMap { (atom, d) -> ends(atom).map { it to d } }
        var best: Pair<Double, Any>? = null
        val apart = ArrayList<Pair<Double, Any>>()
        for (s in can) {
            val mine = ends(s)
            val touching = have.filter { (h, _) -> mine.any { Flat.metres(it, h) < 3 } }.minOfOrNull { it.second }
            if (touching == null) {
                apart.add(mine.minOf { e -> (have.map { it.first } + from).minOf { Flat.metres(e, it) } } to s)
            } else if (best == null || touching + lengthOf(s) < best.first) {
                best = touching + lengthOf(s) to s
            }
        }
        val farthest = have.maxOfOrNull { it.second } ?: 0.0
        for ((off, s) in apart.sortedBy { it.first }.take(10)) {
            if (off > WAY_OUT_M) break
            val total = try {
                // With itself open: the engine never ends on a shut point.
                Flat.length(ask(shut - s, Requests.point(points.getValue(s).at)).points) + lengthOf(s) / 2
            } catch (e: EngineError) {
                continue
            }
            if (total <= WAY_OUT_M + lengthOf(s) + farthest && (best == null || total < best.first)) best = total to s
        }
        return best
    }

    // ---- or by the way it came in ----

    /**
     * The vehicle is on a road that is too narrow for it, and came there by these places (oldest first): makes [solve]
     * take it back out that way, which has just been shown to be wide enough. The map gives a whole street the limit
     * that may stand at one end only. Returns the line of that way back.
     *
     * Null when that is not known, or can't be driven back: one-way, closed, or something else than its width is in the
     * way. Then this planner is of no further use. Also null when the destination is on that same street, or when the
     * driver has [agreed] to its limits.
     */
    fun goBack(came: List<LatLon>, agreed: Set<String>): List<LatLon>? {
        if (!startIsVehicle || override || came.isEmpty()) return null
        val edges = roads.walk(came + from)?.filter { it.line.size > 1 }.orEmpty()
        if (edges.isEmpty() || Flat.metres(edges.last().line.last(), from) > NEAR_M) return null
        // Where did it leave the last road that it fits?
        val length = edges.last().toM
        val narrow = rulesAlong(edges).filter { it.narrow.isNotEmpty() }
        var begin = length
        for (u in narrow.sortedByDescending { it.toM }) if (u.toM >= begin - JOIN_M) begin = minOf(begin, u.fromM)
        if (begin <= JOIN_M || begin >= length - JOIN_M) return null
        if (narrow.filter { it.toM > begin }.all { u -> u.narrow.all { it.key in agreed } }) return null
        val road = edges.last().names.firstOrNull()
        if (Flat.metres(from, to) < SAME_STREET_M && startLimits(to).any { it.dimension == Dimension.WIDTH && it.road == road }) return null
        val way = withoutLoops(edges.filter { it.fromM >= begin - JOIN_M })
        if (way.isEmpty() || way.any { it.oneWay }) return null
        val path = joined(way)
        val out = RoadAhead.cut(path, Flat.project(from, path).alongM).reversed()
        if (Flat.length(out) < JOIN_M) return null
        val pieces = roads.walkLeg(out)?.filter { it.line.size > 1 } ?: return null
        for (u in rulesAlong(pieces)) {
            if (u.soft && !u.size) continue
            if (!canLeave(u.atom) || widthOf(u.atom) == null) return null
            freed[u.atom] = if (u.fromM <= 1) 0.0 else u.toM
        }
        val middles = pieces.filter { it.toM - it.fromM >= JOIN_M }.map { e ->
            val half = Flat.length(e.line) / 2
            Requests.Exclusion(Flat.at(e.line, half), Flat.heading(Flat.at(e.line, half - 1), Flat.at(e.line, half + 1)))
        }
        if (middles.isEmpty() || freed.isEmpty()) return null
        val few = if (middles.size <= MOST_THROUGH) middles else List(MOST_THROUGH) { middles[it * (middles.size - 1) / (MOST_THROUGH - 1)] }
        back = Back(few, middles.map { Requests.Exclusion(it.at, (it.headingDeg!! + 180) % 360) })
        outOfNarrow = true
        return out
    }

    /** The rules on roads driven one after the other, now. */
    private fun rulesAlong(edges: List<Edge>): List<Use> = joined(edges).let { recordUses(it, DoubleArray(it.size)) } + rulesOn(edges)

    private fun joined(edges: List<Edge>): List<LatLon> {
        val out = ArrayList<LatLon>()
        for (e in edges) for (p in e.line) if (out.isEmpty() || Flat.metres(out.last(), p) > 0.01) out.add(p)
        return out
    }

    /** The roads that lead from the first place to the last, without the detours: round the block, or in and out of a dead end. */
    private fun withoutLoops(edges: List<Edge>): List<Edge> {
        val way = ArrayList<Edge>()
        val first = edges.firstOrNull()?.line?.first() ?: return way
        for (e in edges) {
            val start = e.line.first()
            // A hole in what is known.
            if ((way.lastOrNull()?.let { Flat.project(start, it.line).offM } ?: Flat.metres(first, start)) >= 3) return emptyList()
            val before = way.indexOfFirst { Flat.metres(it.line.last(), e.line.last()) < 1 }
            when {
                Flat.metres(first, e.line.last()) < 1 -> way.clear()
                before >= 0 -> while (way.size > before + 1) way.removeAt(way.lastIndex)
                // Turned round halfway: it is on that piece still.
                way.isNotEmpty() && e.line.all { Flat.project(it, way.last().line).offM < 3 } -> {}
                else -> way.add(e)
            }
        }
        return way
    }

    // ---- does the route really start and end where it should? ----

    /** The engine moves a stop to another road without a word when the vehicle may not use the right one. */
    private fun checkEnds(route: Route) {
        val pts = route.points
        for (atStart in listOf(true, false)) {
            val stop = if (atStart) from else to
            val end = if (atStart) pts.first() else pts.last()
            if (!atStart && area != null) {
                val off = Flat.metres(end, area)
                if (off <= AREA_M) continue
                throw LegFailed(FailReason.STOP_NOT_FOR_VEHICLE, "no road within 1 km is for this vehicle (nearest is ${Math.round(off)} m away)", false)
            }
            val road = roads.trueRoad(stop) ?: throw LegFailed(FailReason.NO_ROAD, "no road near this place", atStart)
            if (reaches(road, stop, pts, atStart)) continue
            // Not on the nearest road: unless that is a piece that joins nothing.
            val other = roads.trueRoad(stop, farther = true)
            if (other == null || !reaches(other, stop, pts, atStart)) {
                val moved = (other ?: road).places.minOf { Flat.metres(end, it) }
                throw LegFailed(FailReason.STOP_NOT_FOR_VEHICLE, "the road here is not for this vehicle (nearest usable place is ${Math.round(moved)} m away)", atStart)
            }
        }
    }

    private fun reaches(road: TrueRoad, stop: LatLon, pts: List<LatLon>, atStart: Boolean): Boolean {
        val end = if (atStart) pts.first() else pts.last()
        val moved = road.places.minOf { Flat.metres(end, it) }
        // The same place, or one just as near (across a junction, say).
        if (moved <= 10 || Flat.metres(end, stop) <= road.offM + 2) return true
        // Still on the same piece of road, a little further along?
        return moved <= 50 && (if (atStart) driven.first() else driven.last()).tileWay in road.ways
    }

    // ---- a stop that can't be reached ----

    /** A height, width or length limit on a car park's own road, which is all that is in the way. */
    class Barrier(val limits: List<Use>, val atEnd: Boolean, val ways: Set<Long>)

    /**
     * After solving with the size limits lifted: the [Barrier], or null when anything else is in the
     * way: a closure, a ban, an access-only road, or a limit on an ordinary road.
     */
    fun barrier(found: Solved): Barrier? {
        val firm = found.uses.filter { it.size && !it.soft }
        val atoms = firm.map { it.atom }.toSet()
        if (firm.isEmpty() || freed.isNotEmpty() || !atoms.containsAll(found.opened)) return null
        val ways = HashSet<Long>()
        for (u in firm) {
            val on = driven.firstOrNull { it.id == u.atom } ?: return null
            if (on.use !in CAR_PARK_ROADS || rules.tiles.accessOnly(on.id, false) || u.limits.any { it.dimension == Dimension.WEIGHT }) return null
            ways.add(on.tileWay)
        }
        val atEnd = firm.map { it.fromM > driven.last().toM / 2 }.toSet()
        return if (atEnd.size == 1) Barrier(firm, atEnd.first(), ways) else null
    }

    /** Is the first or last road of the route just found an ordinary one, where a vehicle may stop? */
    fun onPublicRoad(atEnd: Boolean): Boolean {
        val e = if (atEnd) driven.last() else driven.first()
        return e.use == "road" && !rules.tiles.accessOnly(e.id, false) && e.roadClass != "motorway" && e.roadClass != "service_other" &&
            !(e.oneWay && e.roadClass in setOf("trunk", "primary"))
    }

    // ---- the leg as a whole ----

    /**
     * The engine never sets off on a road that the map says is too narrow, nor passes one. For a vehicle that stands on
     * such a road, or that is shut in by them, it is asked once more with a tiny width. Every width limit on the way is
     * then found like a closure and shut, except the shortest way out. Heights, lengths and weights
     * are asked for as they are, always.
     */
    fun solve(): Solved = if (back != null) solveOnce() else try {
        solveOnce()
    } catch (e: LegFailed) {
        e.shutAhead = shutAhead
        if (!mayLeadOut(e)) throw e
        outOfNarrow = true
        try {
            solveOnce()
        } catch (again: LegFailed) {
            outOfNarrow = false
            throw e
        }
    }

    private fun mayLeadOut(e: LegFailed): Boolean {
        if (!startIsVehicle || override || e.reason != FailReason.NO_PATH && !e.atStart || !vehicle.over(Dimension.WIDTH, VehicleFigures.tiny(vehicle.type)[Dimension.WIDTH])) return false
        val here = startLimits().map { it.dimension }.toSet()
        if (here.isNotEmpty()) return here == setOf(Dimension.WIDTH)
        // With a direction, or a road the driver has turned away from, that is not what being shut in means: see attempt().
        return e.reason == FailReason.NO_PATH && heading == null && avoid.isEmpty() && boxedIn(emptySet())
    }

    private fun solveOnce(): Solved {
        val first = try {
            val (route, uses) = attempt(emptySet())
            return Solved(route, uses, emptySet())
        } catch (e: LegFailed) {
            e
        }
        if (first.reason != FailReason.NO_PATH && first.reason != FailReason.STOP_LIMIT) throw first
        var (route, uses) = try {
            attempt(null) // everything that may be opened is open
        } catch (e: LegFailed) {
            if (e.reason != FailReason.NO_PATH) throw e
            throw if (first.reason == FailReason.NO_PATH) why() ?: first else first
        }
        // Shut again whatever wasn't needed, run by run, starting far from the stops.
        val length = Flat.length(route.points)
        var need = broken(uses, emptySet(), length).map { it.atom }.toSet()
        var tried = 0
        for (run in runs(uses.filter { it.atom in need }).sortedByDescending { minOf(it.first().fromM, length - it.last().toM) }) {
            val atoms = run.map { it.atom }.toSet()
            if (tried == MAX_RUNS || !need.containsAll(atoms)) continue
            tried++
            val (other, otherUses) = try {
                attempt(need - atoms)
            } catch (e: LegFailed) {
                if (e.reason == FailReason.TOO_MANY_TRIES) unproven = true
                continue
            }
            need = broken(otherUses, emptySet(), Flat.length(other.points)).map { it.atom }.toSet()
            route = other
            uses = otherUses
        }
        val solved = Solved(route, uses, need)
        // Continue: which size limits are passed matters more than how far.
        return if (need.isEmpty() || override) solved else lessInside(solved)
    }

    private fun openedM(uses: List<Use>, need: Set<Any>) = uses.filter { it.atom in need }.sumOf { it.toM - it.fromM }

    /**
     * The runs that are left can't be avoided whole, but perhaps crossed somewhere else, over fewer
     * metres. Shuts their middle, with everything else that may be opened open, and sees where the
     * engine goes then. Keeps the way with the least access-only road.
     */
    private fun lessInside(found: Solved): Solved {
        var best = found
        var uses = found.uses
        var need = found.opened
        val without = LinkedHashSet<Any>()
        val keep = HashSet<Any>()
        val limit = passes + MAX_INNER
        while (true) {
            val run = runs(uses.filter { it.atom in need }).map { r -> r.filter { it.atom !in keep } }
                .maxByOrNull { r -> r.sumOf { it.toM - it.fromM } }.orEmpty()
            if (run.sumOf { it.toM - it.fromM } < WORTH_M) return best
            val middle = (run.first().fromM + run.last().toM) / 2
            val order = run.sortedBy { abs((it.fromM + it.toM) / 2 - middle) }
            var n = order.size
            while (n > 0) {
                if (passes >= limit) {
                    unproven = true
                    return best
                }
                n /= 2 // the inner half, a quarter, ... the piece in the middle
                val part = order.take(maxOf(n, 1)).map { it.atom }.toSet()
                val (route, other) = try {
                    attempt(null, without + part)
                } catch (e: LegFailed) {
                    if (e.reason == FailReason.TOO_MANY_TRIES) {
                        unproven = true
                        return best
                    }
                    if (part.size == 1) {
                        keep.addAll(part) // no way without this one
                        n = 0
                    }
                    continue
                }
                without.addAll(part)
                uses = other
                need = broken(other, emptySet(), Flat.length(route.points)).map { it.atom }.toSet()
                if (openedM(uses, need) < openedM(best.uses, best.opened) - WORTH_M) best = Solved(route, uses, need)
                break
            }
        }
    }

    /** The first thing in the way of an ordinary route, for "Close as possible": the route, and metres along it. */
    fun firstBarrier(): Pair<Route, Double>? = try {
        val route = timed(ask(emptySet()))
        broken(uses(route), emptySet(), Flat.length(route.points)).minOfOrNull { it.fromM }?.let { route to it }
    } catch (e: EngineError) {
        null
    } catch (e: LegFailed) {
        null
    }

    /** A short way ahead: its line, its roads, and what is in this vehicle's way on them. */
    class Onward(val points: List<LatLon>, val edges: List<Edge>, val uses: List<Use>)

    /** The way there as a tiny vehicle would drive it. Made with [override]. Null: it can't be told. */
    fun onward(): Onward? = try {
        val route = ask(emptySet())
        roads.withForks(route.points)?.let { edges ->
            driven = edges
            // Without a route nobody knows whether the driver has any business there: a width is said all the same.
            Onward(route.points, edges, uses(route).filter { !it.soft || it.narrow.isNotEmpty() })
        }
    } catch (e: EngineError) {
        null
    } catch (e: LegFailed) {
        null
    }

    private fun runs(uses: List<Use>): List<List<Use>> {
        val out = ArrayList<MutableList<Use>>()
        for (u in uses) {
            val last = out.lastOrNull()?.last()
            if (last != null && u.zone == last.zone && u.fromM - last.toM <= GAP_M) out.last().add(u) else out.add(arrayListOf(u))
        }
        return out
    }

    companion object {
        /** A route is on a stretch when it is this close and runs the same way. */
        const val PASS_M = 6.0
        const val NEAR_M = 30.0
        /** How far from its middle a town or lake may be left. */
        const val AREA_M = 1000.0
        const val GAP_M = 50.0
        /** Pieces of one narrow road, end to end; and the least of it that counts. */
        private const val JOIN_M = 5.0
        /** So near, a road with the same name is the same street. */
        private const val SAME_STREET_M = 2000.0
        /** Places a route is led by on the way back. */
        private const val MOST_THROUGH = 18
        /** So far from the vehicle "ahead" is still the road it is on. */
        private const val AHEAD_M = 2000.0
        private val CAR_PARK_ROADS = setOf("parking_aisle", "service_road")
        /** Route requests for one leg. */
        private const val MAX_ROUTES = 160
        /** Tries to shut whole access-only runs again, and requests spent on the inside of what is left of them. */
        private const val MAX_RUNS = 12
        private const val MAX_INNER = 40
        /** A detour must save at least this much access-only road. */
        private const val WORTH_M = 25.0
        /** Pieces of closed road that may be freed, and open road between the vehicle and the closure that shuts it in. */
        private const val MAX_WAY_OUT = 60
        private const val WAY_OUT_M = 1000.0
        private const val NO_ROAD_NEAR = 171
        /** East and north. */
        private val ALL_ROUND = listOf(0.0 to 1.0, 1.0 to 0.0, 0.0 to -1.0, -1.0 to 0.0, .7 to .7, .7 to -.7, -.7 to -.7, -.7 to .7)
        private const val ACCESS_OPENED = 401
        private const val SIZE_NOT_HONOURED = 500
        /** 442 no path; 170, 171: no usable road near a stop. */
        private val NO_WAY = setOf(442, 170, 171)

        fun lengths(pts: List<LatLon>): DoubleArray {
            val out = DoubleArray(pts.size)
            for (k in 1 until pts.size) out[k] = out[k - 1] + Flat.metres(pts[k - 1], pts[k])
            return out
        }

        fun turn(a: Int, b: Int): Int = Math.floorMod(a - b, 360).let { minOf(it, 360 - it) }

        /** Quick look: certainly more than [NEAR_M] from the segment a-b. */
        fun farFrom(p: LatLon, a: LatLon, b: LatLon): Boolean =
            p.lat < minOf(a.lat, b.lat) - 0.0004 || p.lat > maxOf(a.lat, b.lat) + 0.0004 ||
                p.lon < minOf(a.lon, b.lon) - 0.0008 || p.lon > maxOf(a.lon, b.lon) + 0.0008

        /** 2.82, 7.5, 3: no zeros at the end. */
        fun figure(v: Double): String = java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
    }
}
