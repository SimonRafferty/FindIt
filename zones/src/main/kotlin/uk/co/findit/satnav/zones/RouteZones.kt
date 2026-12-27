package uk.co.findit.satnav.zones

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.Geo
import uk.co.findit.satnav.core.LatLon

/**
 * A point of the route's line and when the vehicle is expected there. A wait at a waypoint shows as the
 * gap between the waypoint's time and the next point's.
 */
data class TimedPoint(val at: LatLon, val time: Instant)

/** One day's charge (or one crossing's, for a toll). [pence] null = amount not confirmed, never zero. */
data class Charge(val day: LocalDate, val result: ZoneResult, val pence: Int?)

/** One entry into a zone, or one use of a tolled or filtered road. */
data class ZoneVisit(
    val scheme: ZoneScheme,
    val entered: Instant,
    val left: Instant,
    /** How far along the route it is entered, for the warnings on the way. */
    val alongM: Double,
    /** For the whole stay: what to show. */
    val answer: ZoneAnswer,
    /** What this visit adds. Empty when an earlier visit already paid for the day. */
    val charges: List<Charge>,
)

data class RouteZones(
    /** Set when the file can't be trusted: say it once with the plan. */
    val message: String?,
    /** In the order they are entered. Includes those with result NONE; show only the others. */
    val visits: List<ZoneVisit>,
) {
    private val charges get() = visits.flatMap { it.charges }

    /** Charges that certainly apply. Penalties for bans are not included. */
    val totalPence: Int get() = charges.filter { it.result == ZoneResult.CHARGE }.sumOf { it.pence ?: 0 }

    /** More that may apply ("check"). */
    val mayPence: Int get() = charges.filter { it.result == ZoneResult.CHECK }.sumOf { it.pence ?: 0 }

    /** The totals are not the whole story: an amount isn't confirmed, or a zone's rules are unknown. */
    val incomplete: Boolean get() = message != null || charges.any { it.pence == null } || visits.any { it.answer.result == ZoneResult.UNKNOWN }
}

/** A stretch of the route inside a place, in metres along it and in time. */
private class Span(var fromM: Double, var toM: Double, var entered: Instant, var left: Instant, var real: Boolean)

/**
 * The zones and tolls a route enters. [route]: its line, with expected times. [stops]: indices into it
 * of the waypoints (the two ends always count as stops). A stop inside a zone keeps the vehicle there
 * to the end of that day. A day on which it only stands there is free where the scheme says so
 * ([ZoneScheme.parkedFree]), and "check" where it doesn't.
 */
fun ZoneBook.along(route: List<TimedPoint>, v: ZoneVehicle, stops: Set<Int> = emptySet(), today: LocalDate = LocalDate.now(LONDON)): RouteZones =
    alongAll(route, listOf(v), stops, today).single()

/** The same for each of [vehicles]: comparing the route with the zones, which takes the time, is done once. */
fun ZoneBook.alongAll(route: List<TimedPoint>, vehicles: List<ZoneVehicle>, stops: Set<Int> = emptySet(), today: LocalDate = LocalDate.now(LONDON)): List<RouteZones> {
    if (fault.isNotEmpty()) return vehicles.map { RouteZones(ZONES_UNKNOWN, emptyList()) }
    if (route.size < 2) return vehicles.map { RouteZones(null, emptyList()) }
    val line = Line(route)
    val stopAt = (stops + 0 + route.lastIndex).filter { it in route.indices }

    val spans = areas.values.associate { it.id to spans(it, line) }
    val found = ArrayList<Pair<ZoneScheme, Span>>()
    for (s in schemes.values) {
        if (s.areaId != null) {
            spans.getValue(s.areaId).forEach { found.add(s to it) }
        } else {
            val near = s.near!!
            stopAt.filter { Flat.metres(route[it].at, near.at) <= near.metres }.minOrNull()?.let {
                found.add(s to Span(line.alongM[it], line.alongM[it], route[it].time, route[it].time, true))
            }
        }
    }

    return vehicles.map { visits(route, line, stopAt, found, it, today) }
}

private fun ZoneBook.visits(route: List<TimedPoint>, line: Line, stopAt: List<Int>, found: List<Pair<ZoneScheme, Span>>, v: ZoneVehicle, today: LocalDate): RouteZones {
    val paid = HashSet<Pair<String, LocalDate>>()
    val visits = ArrayList<ZoneVisit>()
    for ((s, span) in found.sortedBy { it.second.fromM }) {
        val entered = span.entered.atZone(LONDON)
        var left = span.left.atZone(LONDON)
        // When it is being driven inside: the visit, broken at each waypoint in it.
        val drives = ArrayList<Pair<ZonedDateTime, ZonedDateTime>>()
        var setOff = entered
        for (i in stopAt.sorted()) if (line.alongM[i] >= span.fromM && line.alongM[i] <= span.toM) {
            val arrived = route[i].time.atZone(LONDON)
            val end = endOfDay(arrived)
            if (end.isAfter(left)) left = end
            if (i != 0 && i != route.lastIndex) {
                drives.add(setOff to maxOf(setOff, arrived))
                setOff = route[i + 1].time.atZone(LONDON)
            }
        }
        drives.add(setOff to maxOf(setOff, span.left.atZone(LONDON)))
        val answer = drives.map { (from, to) -> evaluate(s.id, v, from, to, today, maxOf(to, left)) }.maxBy { it.result.severity }
        // Portsmouth can only be told by town: nothing to say for a vehicle it lets through.
        if (s.areaId == null && answer.result == ZoneResult.NONE) continue
        val charges = ArrayList<Charge>()
        if (answer.result == ZoneResult.CHARGE || answer.result == ZoneResult.CHECK) {
            if (s.isToll) {
                charges.add(Charge(entered.toLocalDate(), answer.result, answer.pence))
            } else {
                val driven = drives.flatMap { (from, to) -> chargingDays(s, from, to) }.toSet()
                for (day in (driven + chargingDays(s, entered, left)).sorted()) {
                    if (day !in driven && s.parkedFree) continue
                    // The rules of the day itself, so that a price change in the middle of a stay counts.
                    val that = onDay(s, v, maxOf(day, entered.toLocalDate()))
                    if (that.result == ZoneResult.NONE || that.result == ZoneResult.BAN || !paid.add(s.id to day)) continue
                    charges.add(Charge(day, if (day in driven) that.result else ZoneResult.CHECK, that.pence))
                }
            }
        }
        visits.add(ZoneVisit(s, span.entered, left.toInstant(), span.fromM, answer, charges))
    }
    return RouteZones(null, visits)
}

private fun endOfDay(t: ZonedDateTime): ZonedDateTime = t.toLocalDate().atTime(LocalTime.of(23, 59)).atZone(LONDON)

/** The route with the distance to each point. */
private class Line(val points: List<TimedPoint>) {
    val alongM = DoubleArray(points.size).also {
        for (i in 1 until points.size) it[i] = it[i - 1] + Flat.metres(points[i - 1].at, points[i].at)
    }

    fun distance(i: Int, f: Double) = alongM[i] + (alongM[i + 1] - alongM[i]) * f

    fun time(i: Int, f: Double): Instant =
        points[i].time.plusMillis(((points[i + 1].time.toEpochMilli() - points[i].time.toEpochMilli()) * f).toLong())

    fun at(i: Int, f: Double): LatLon {
        val a = points[i].at
        val b = points[i + 1].at
        return LatLon(a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f)
    }
}

// The route passes a gate stretch when it comes this close to its point, going its way (routing contract, step 2).
private const val GATE_M = 6.0
private const val ALONG_DEG = 50.0
private const val AGAINST_DEG = 130.0

/** The outlines are thinned by up to 5 m, so a road along the edge can seem just inside: less deep than this, only a gate counts. */
private const val DEPTH_M = 8.0

/** Outside for less than this is still the same visit. */
private const val GAP_M = 50.0

/** Gate pieces this far beyond their own lengths apart are another use of the road, not more of the same. */
private const val SAME_VISIT_M = 1000.0

/** Where the route is in [area]: the runs inside its outline, and the passes of its gate. */
private fun spans(area: ZoneArea, line: Line): List<Span> {
    val inside = if (area.rings.isEmpty()) ArrayList() else insideRuns(area, line)
    val passes = gatePasses(area, line)
    val gateOnly = ArrayList<Span>()
    var lastM = 0.0
    var lastLength = 0.0
    for (p in passes) {
        val run = inside.firstOrNull { p.alongM >= it.fromM - p.lengthM && p.alongM <= it.toM + p.lengthM }
        if (run != null) {
            run.real = true
            continue
        }
        val previous = gateOnly.lastOrNull()
        if (previous != null && p.alongM - lastM <= (p.lengthM + lastLength) / 2 + SAME_VISIT_M) {
            previous.toM = p.alongM
            previous.left = p.time
        } else {
            gateOnly.add(Span(p.alongM, p.alongM, p.time, p.time, true))
        }
        lastM = p.alongM
        lastLength = p.lengthM
    }
    return inside.filter { it.real } + gateOnly
}

private class Pass(val alongM: Double, val time: Instant, val lengthM: Double)

private fun gatePasses(area: ZoneArea, line: Line): List<Pass> {
    // A coarse grid of the route's segments, so that each gate point is compared with a few.
    val cell = 0.005
    fun key(y: Int, x: Int) = y.toLong() shl 32 or (x.toLong() and 0xffffffffL)
    fun index(d: Double) = floor(d / cell).toInt()
    val wanted = HashMap<Long, ArrayList<GateStretch>>()
    for (g in area.gate) wanted.getOrPut(key(index(g.at.lat), index(g.at.lon))) { ArrayList(2) }.add(g)

    val best = LinkedHashMap<GateStretch, ArrayList<Pass>>()
    for (i in 0 until line.points.size - 1) {
        val a = line.points[i].at
        val b = line.points[i + 1].at
        if (a == b) continue
        val bearing = Geo.bearingDegrees(a, b)
        val margin = 0.0002
        for (y in index(minOf(a.lat, b.lat) - margin)..index(maxOf(a.lat, b.lat) + margin)) {
            for (x in index(minOf(a.lon, b.lon) - margin)..index(maxOf(a.lon, b.lon) + margin)) {
                for (g in wanted[key(y, x)] ?: continue) {
                    val (f, metres) = Flat.nearestOn(g.at, a, b)
                    if (metres > GATE_M) continue
                    val turn = abs(Geo.relativeDegrees(bearing, g.headingDeg.toDouble()))
                    if (!(g.dirs and 1 != 0 && turn <= ALONG_DEG || g.dirs and 2 != 0 && turn >= AGAINST_DEG)) continue
                    val along = line.distance(i, f)
                    val seen = best.getOrPut(g) { ArrayList(1) }
                    // Two segments that meet at the gate point are one pass.
                    if (seen.none { abs(it.alongM - along) < 100 }) seen.add(Pass(along, line.time(i, f), g.lengthM))
                }
            }
        }
    }
    return best.values.flatten().sortedBy { it.alongM }
}

private fun insideRuns(area: ZoneArea, line: Line): ArrayList<Span> {
    val edges = area.rings.flatMap { ring -> ring.indices.map { ring[it] to ring[(it + 1) % ring.size] } }
    val south = edges.minOf { it.first.lat }
    val north = edges.maxOf { it.first.lat }
    val west = edges.minOf { it.first.lon }
    val east = edges.maxOf { it.first.lon }

    fun deep(p: LatLon): Boolean {
        val dLat = DEPTH_M / 111_195.0
        val dLon = dLat / cos(Math.toRadians(p.lat))
        return edges.none { (a, b) ->
            !(minOf(a.lat, b.lat) > p.lat + dLat || maxOf(a.lat, b.lat) < p.lat - dLat ||
                minOf(a.lon, b.lon) > p.lon + dLon || maxOf(a.lon, b.lon) < p.lon - dLon) && Flat.nearestOn(p, a, b).second <= DEPTH_M
        }
    }

    val runs = ArrayList<Span>()
    val cuts = ArrayList<Double>()
    for (i in 0 until line.points.size - 1) {
        val a = line.points[i].at
        val b = line.points[i + 1].at
        if (maxOf(a.lat, b.lat) < south || minOf(a.lat, b.lat) > north || maxOf(a.lon, b.lon) < west || minOf(a.lon, b.lon) > east) continue
        // Cut the segment where it crosses the outline: each piece is then wholly in or out.
        cuts.clear()
        cuts.add(0.0)
        val dx = b.lon - a.lon
        val dy = b.lat - a.lat
        for ((c, d) in edges) {
            if (maxOf(c.lat, d.lat) < minOf(a.lat, b.lat) || minOf(c.lat, d.lat) > maxOf(a.lat, b.lat)) continue
            val ex = d.lon - c.lon
            val ey = d.lat - c.lat
            val cross = dx * ey - dy * ex
            if (cross == 0.0) continue
            val f = ((c.lon - a.lon) * ey - (c.lat - a.lat) * ex) / cross
            val g = ((c.lon - a.lon) * dy - (c.lat - a.lat) * dx) / cross
            if (f > 0 && f < 1 && g >= 0 && g <= 1) cuts.add(f)
        }
        cuts.add(1.0)
        cuts.sort()
        for (k in 0 until cuts.size - 1) {
            val f0 = cuts[k]
            val f1 = cuts[k + 1]
            if (!area.contains(line.at(i, (f0 + f1) / 2))) continue
            val from = line.distance(i, f0)
            var run = runs.lastOrNull()
            if (run != null && from - run.toM <= GAP_M) {
                run.toM = line.distance(i, f1)
                run.left = line.time(i, f1)
            } else {
                run = Span(from, line.distance(i, f1), line.time(i, f0), line.time(i, f1), false)
                runs.add(run)
            }
            if (!run.real) run.real = doubleArrayOf(0.25, 0.5, 0.75).any { deep(line.at(i, f0 + (f1 - f0) * it)) }
        }
    }
    return runs
}
