package uk.co.findit.satnav.core

import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/** The four sizes the routing engine checks. [key] is the engine's name, [recordKey] the one in orders.json. */
enum class Dimension(val key: String, val recordKey: String, val most: Double) {
    HEIGHT("height", "height_m", 10.0),
    WIDTH("width", "width_m", 10.0),
    LENGTH("length", "length_m", 50.0),
    WEIGHT("weight", "weight_t", 100.0),
}

/** A reason not to plan at all, in words for the user. */
open class RoutingRefused(message: String) : Exception(message)

/**
 * The vehicle as the routing engine must see it: metres and tonnes, rounded to 2 decimals, trailer
 * included. Over [Dimension.most] the engine silently uses its own default size, so such figures,
 * and missing ones, are refused here.
 */
data class VehicleFigures(
    val type: BaseType, val sizes: Map<Dimension, Double>,
    /** On a bicycle or on foot: its speed, and whether to look for quiet ways. */
    val kmh: Double = 0.0, val quiet: Boolean = false,
) {
    init {
        for (d in Dimension.entries) {
            val value = sizes[d]
            if (value == null || !value.isFinite() || value <= 0) {
                throw RoutingRefused("The vehicle's ${d.key} is missing. Enter it before planning a route.")
            }
            if (value > d.most) {
                throw RoutingRefused("The vehicle's ${d.key} is too large to check against limits, so no route can be planned.")
            }
        }
    }

    operator fun get(d: Dimension): Double = sizes.getValue(d)

    /** Exactly at a limit is legal. */
    fun over(d: Dimension, limit: Double): Boolean = round2(this[d]) > round2(limit) + 1e-6

    val costing: String get() = when (type) {
        BaseType.HGV -> "truck"
        BaseType.BICYCLE -> "bicycle"
        BaseType.WALKING -> "pedestrian"
        else -> "auto"
    }
    val isGoods: Boolean get() = type.goods

    companion object {
        /** Towing: the greater height and width, the total length and the train weight (plan §5.3). */
        fun of(v: Vehicle): VehicleFigures {
            val t = v.trailer
            return VehicleFigures(
                v.baseType,
                mapOf(
                    Dimension.HEIGHT to round2(maxOf(v.heightM, t?.heightM ?: 0.0)),
                    Dimension.WIDTH to round2(maxOf(v.widthM, t?.widthM ?: 0.0)),
                    Dimension.LENGTH to round2(v.lengthM + (t?.lengthM ?: 0.0)),
                    Dimension.WEIGHT to round2((t?.trainWeightKg ?: v.grossWeightKg) / 1000),
                ),
                if (v.baseType.motor) 0.0 else round2(v.cruiseMph * Units.METRES_PER_MILE / 1000), v.baseType == BaseType.BICYCLE && v.quiet,
            )
        }

        /** Small enough to pass every limit: used only to find out what is in the way. */
        fun tiny(type: BaseType) = VehicleFigures(
            type,
            mapOf(Dimension.HEIGHT to 1.0, Dimension.WIDTH to 1.0, Dimension.LENGTH to 3.0, Dimension.WEIGHT to 0.8),
        )

        private fun round2(value: Double) = Math.round(value * 100) / 100.0
    }
}

/** One instruction-sized piece of a route. Names and kinds are kept for the guidance phase. */
data class Manoeuvre(
    val type: Int,
    val begin: Int,
    val end: Int,
    val seconds: Double,
    val metres: Double,
    val streets: List<String>,
    val roundaboutExit: Int?,
)

/** A part of a leg whose speed was measured. [queue]: slow enough to be called one. */
class Span(val fromM: Double, val toM: Double, val queue: Boolean)

/** The road from one stop to the next. */
class Leg(
    val points: List<LatLon>, val manoeuvres: List<Manoeuvre>, val metres: Double, private val fullSpeedS: Double,
    /** Seconds this vehicle has lost by each point against the engine's own times, see [RealTimes]. */
    private val lost: DoubleArray? = null,
    /** The engine's own answer for this leg: guidance reads signs and lanes from it. */
    val answer: String? = null,
    /** The roads driven, once they have been checked. Where two pieces of the check overlap a road comes twice. */
    val edges: List<Edge> = emptyList(),
    /** Seconds lost by each point where lanes are shut or traffic is slow, see [Slowdowns]. */
    private val slowed: DoubleArray? = null,
    /** The parts whose speed was measured just now, in metres from the leg's start. */
    val measured: List<Span> = emptyList(),
) {
    val seconds: Double get() = fullSpeedS + (lost?.lastOrNull() ?: 0.0) + slowedS
    /** Seconds of it lost where lanes are shut or traffic is slow. */
    val slowedS: Double get() = slowed?.lastOrNull() ?: 0.0

    /** The same leg with what the check of its roads found. */
    fun driven(edges: List<Edge>, lost: DoubleArray) = Leg(points, manoeuvres, metres, fullSpeedS, lost, answer, edges)

    internal fun slowedBy(s: Slowdowns.Slowed?) = Leg(points, manoeuvres, metres, fullSpeedS, lost, answer, edges, s?.seconds, s?.measured.orEmpty())

    /** The same leg, set off on [lead] before: the road to where this one begins, driven in [leadS] seconds. */
    fun after(lead: List<LatLon>, leadS: Double): Leg {
        val before = if (Flat.metres(lead.last(), points[0]) < 0.5) lead.dropLast(1) else lead
        if (before.isEmpty() || manoeuvres.isEmpty()) return this
        val n = before.size
        val more = Flat.length(before) + Flat.metres(before.last(), points[0])
        fun later(s: DoubleArray?) = s?.let { DoubleArray(n) + it }
        val turns = manoeuvres.mapIndexed { i, m ->
            if (i == 0) m.copy(begin = 0, end = m.end + n, seconds = m.seconds + leadS, metres = m.metres + more) else m.copy(begin = m.begin + n, end = m.end + n)
        }
        return Leg(before + points, turns, metres + more, fullSpeedS + leadS, later(lost), answer, edges.map { it.shifted(more) }, later(slowed), measured.map { Span(it.fromM + more, it.toM + more, it.queue) })
    }

    /** Seconds from the leg's start at each point, at an even speed within each manoeuvre. */
    fun times(): DoubleArray = unslowedTimes().also { out -> slowed?.forEachIndexed { k, s -> out[k] += s } }

    internal fun unslowedTimes(): DoubleArray {
        val out = DoubleArray(points.size)
        var t = 0.0
        for (m in manoeuvres) {
            var total = 0.0
            for (k in m.begin until m.end) total += Flat.metres(points[k], points[k + 1])
            if (total == 0.0) total = 1.0
            var run = 0.0
            for (k in m.begin until m.end) {
                out[k] = t + m.seconds * run / total
                run += Flat.metres(points[k], points[k + 1])
            }
            t += m.seconds
            if (m.end < out.size) out[m.end] = t
        }
        lost?.forEachIndexed { k, s -> out[k] += s }
        return out
    }
}

/**
 * The engine times every road at its full speed. These are the times a vehicle will really take: at
 * most its cruising speed, and 30 mph in towns. The engine's own allowance for turns and junctions
 * stays. Times only: which way is chosen never depends on them.
 */
object RealTimes {
    private const val KMH = 1.609344
    private const val TOWN_KMH = 30 * KMH
    /** The engine's measure of how built-up it is (0 to 15): above this is a town. */
    private const val TOWN_DENSITY = 8
    /** Faster roads through towns (over 50 mph) are timed like any other. */
    private const val TOWN_ROAD_KMH = 80.0

    /** The engine's own speed on a road, km/h. */
    internal fun full(e: Edge, truck: Boolean) = if (truck && e.truckKmh > 0) minOf(e.kmh, e.truckKmh) else e.kmh

    /** What this vehicle will really do there when the road is clear. */
    internal fun real(e: Edge, truck: Boolean, cruiseMph: Double): Double {
        val town = e.density > TOWN_DENSITY && e.kmh <= TOWN_ROAD_KMH
        return minOf(full(e, truck), cruiseMph * KMH, if (town) TOWN_KMH else Double.MAX_VALUE)
    }

    /** Seconds lost by each point of a leg that runs along these [edges]. */
    fun lost(points: List<LatLon>, edges: List<Edge>, truck: Boolean, cruiseMph: Double): DoubleArray {
        val at = arrayListOf(0.0) // so many seconds lost ...
        val extra = arrayListOf(0.0) // ... by so many metres
        var reached = 0.0
        for (e in edges) {
            val from = maxOf(e.fromM, reached) // roads where two pieces of the walk overlap come twice
            val full = full(e, truck)
            if (e.toM <= from || full <= 0) continue
            val real = real(e, truck, cruiseMph)
            at.add(from)
            extra.add(extra.last())
            at.add(e.toM)
            extra.add(extra.last() + (e.toM - from) * 3.6 * (1 / real - 1 / full))
            reached = e.toM
        }
        val out = DoubleArray(points.size)
        if (at.size == 1) return out
        val along = LegPlanner.lengths(points)
        var k = 0
        for (i in points.indices) {
            while (k < at.size - 2 && at[k + 1] < along[i]) k++
            val length = at[k + 1] - at[k]
            val part = if (length > 0) ((along[i] - at[k]) / length).coerceIn(0.0, 1.0) else 1.0
            out[i] = extra[k] + part * (extra[k + 1] - extra[k])
        }
        out[out.lastIndex] = extra.last()
        return out
    }
}

class Route(val legs: List<Leg>, val warnings: Set<Int>) {
    val metres: Double get() = legs.sumOf { it.metres }
    val seconds: Double get() = legs.sumOf { it.seconds }
    val slowedS: Double get() = legs.sumOf { it.slowedS }
    val points: List<LatLon> by lazy { legs.flatMap { it.points } }
    val end: LatLon get() = legs.last().points.last()

    /** Seconds it still takes from [alongM] metres along it. */
    fun secondsFrom(alongM: Double): Double {
        var before = 0.0
        var left = 0.0
        for (leg in legs) {
            val along = LegPlanner.lengths(leg.points)
            val at = alongM - before
            before += along.last()
            if (at >= along.last()) continue
            val times = leg.times()
            val k = along.indexOfFirst { it > at }.coerceAtLeast(1)
            val now = if (at <= 0) 0.0 else times[k - 1] + (times[k] - times[k - 1]) * (at - along[k - 1]) / (along[k] - along[k - 1])
            left += leg.seconds - now
        }
        return left
    }

    companion object {
        fun parse(json: String): Route {
            val root = JSONObject(json)
            val trip = root.getJSONObject("trip")
            val legs = trip.getJSONArray("legs").objects().map { leg ->
                val summary = leg.getJSONObject("summary")
                Leg(
                    Polyline.decode(leg.getString("shape"), 1e6),
                    leg.getJSONArray("maneuvers").objects().map { m ->
                        Manoeuvre(
                            m.getInt("type"), m.getInt("begin_shape_index"), m.getInt("end_shape_index"),
                            m.getDouble("time"), m.getDouble("length") * 1000,
                            m.optJSONArray("street_names")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                            m.optInt("roundabout_exit_count", 0).takeIf { it > 0 },
                        )
                    },
                    summary.getDouble("length") * 1000, summary.getDouble("time"),
                    // The app asks for one leg at a time, so the answer is that leg's.
                    answer = json.takeIf { trip.getJSONArray("legs").length() == 1 },
                )
            }
            // Warnings turn up in either of two places.
            val codes = listOfNotNull(root.optJSONArray("warnings"), trip.optJSONArray("warnings"))
                .flatMap { it.objects() }.map { it.getInt("code") }.toSet()
            return Route(legs, codes)
        }
    }
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

object Polyline {
    fun encode(points: List<LatLon>, scale: Double): String {
        val out = StringBuilder(points.size * 6)
        var lat = 0L
        var lon = 0L
        fun put(change: Long) {
            var left = if (change < 0) (change shl 1).inv() else change shl 1
            while (left >= 0x20) {
                out.append(((left and 0x1f or 0x20) + 63).toInt().toChar())
                left = left shr 5
            }
            out.append((left + 63).toInt().toChar())
        }
        for (p in points) {
            val y = Math.round(p.lat * scale)
            val x = Math.round(p.lon * scale)
            put(y - lat)
            put(x - lon)
            lat = y
            lon = x
        }
        return out.toString()
    }

    /** How many points it holds, or -1 when it is damaged. */
    fun count(text: String): Int {
        var ends = 0
        for (c in text) {
            if (c.code !in 63..126) return -1
            if (c.code - 63 < 0x20) ends++
        }
        return if (ends % 2 != 0 || text.isNotEmpty() && text.last().code - 63 >= 0x20) -1 else ends / 2
    }

    fun decode(text: String, scale: Double): List<LatLon> {
        val out = ArrayList<LatLon>()
        var at = 0
        var lat = 0L
        var lon = 0L
        fun next(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = text[at++].code - 63
                result = result or ((b and 0x1f).toLong() shl shift)
                shift += 5
                if (b < 0x20) break
            }
            return if (result and 1L != 0L) (result shr 1).inv() else result shr 1
        }
        while (at < text.length) {
            lat += next()
            lon += next()
            out.add(LatLon(lat / scale, lon / scale))
        }
        return out
    }
}

/** Quick flat-earth geometry for distances up to a few kilometres. */
object Flat {
    private const val M_PER_DEGREE = 111_195.0

    fun metres(a: LatLon, b: LatLon): Double =
        hypot((b.lon - a.lon) * cos(Math.toRadians((a.lat + b.lat) / 2)), b.lat - a.lat) * M_PER_DEGREE

    /** The place so many metres from [p] in a compass direction. */
    fun offset(p: LatLon, bearing: Double, metres: Double): LatLon {
        val angle = Math.toRadians(bearing)
        return LatLon(p.lat + metres * cos(angle) / M_PER_DEGREE, p.lon + metres * sin(angle) / (M_PER_DEGREE * cos(Math.toRadians(p.lat))))
    }

    /** Where on the segment a-b the nearest point to [p] is (0..1), and how far away it is. */
    fun nearestOn(p: LatLon, a: LatLon, b: LatLon): Pair<Double, Double> {
        val k = cos(Math.toRadians(p.lat))
        val ax = (a.lon - p.lon) * k
        val ay = a.lat - p.lat
        val dx = (b.lon - a.lon) * k
        val dy = b.lat - a.lat
        val t = if (dx == 0.0 && dy == 0.0) 0.0 else (-(ax * dx + ay * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
        return t to M_PER_DEGREE * hypot(ax + t * dx, ay + t * dy)
    }

    /** Where a line passes nearest to a point: how far off, how far along, and its direction there. */
    class Nearest(val offM: Double, val alongM: Double, val headingDeg: Int)

    fun project(p: LatLon, line: List<LatLon>): Nearest {
        var best = Nearest(1e9, 0.0, 0)
        var run = 0.0
        for (k in 1 until line.size) {
            val a = line[k - 1]
            val b = line[k]
            val (t, off) = nearestOn(p, a, b)
            val d = metres(a, b)
            if (off < best.offM) best = Nearest(off, run + t * d, heading(a, b))
            run += d
        }
        return best
    }

    /** Compass direction, in whole degrees. */
    fun heading(a: LatLon, b: LatLon): Int {
        val k = cos(Math.toRadians((a.lat + b.lat) / 2))
        return Math.floorMod(Math.toDegrees(kotlin.math.atan2((b.lon - a.lon) * k, b.lat - a.lat)).roundToInt(), 360)
    }

    /** Points at most [step] metres apart along a line, with how far along each is. */
    fun dense(line: List<LatLon>, step: Double): List<Pair<LatLon, Double>> {
        val out = arrayListOf(line[0] to 0.0)
        var run = 0.0
        for (k in 1 until line.size) {
            val a = line[k - 1]
            val b = line[k]
            val d = metres(a, b)
            val n = maxOf(1, (d / step).toInt() + 1)
            for (i in 1..n) out.add(along(a, b, i.toDouble() / n) to run + d * i / n)
            run += d
        }
        return out
    }

    fun along(a: LatLon, b: LatLon, t: Double) = LatLon(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)

    /** The point halfway along a line. */
    fun middle(points: List<LatLon>): LatLon = at(points, length(points) / 2)

    fun length(points: List<LatLon>): Double = points.zipWithNext { a, b -> metres(a, b) }.sum()

    fun at(points: List<LatLon>, metres: Double): LatLon {
        var left = metres
        for (i in 1 until points.size) {
            val step = metres(points[i - 1], points[i])
            if (left <= step && step > 0) return along(points[i - 1], points[i], (left / step).coerceAtLeast(0.0))
            left -= step
        }
        return points.last()
    }

    /** Smallest angle between two bearings, 0..180. */
    fun angle(a: Double, b: Double): Double = abs(Geo.relativeDegrees(a, b))
}

/** What the on-device engine can do. All of it blocks: never call it from the UI thread. */
interface RouteEngine {
    fun route(request: String): String
    fun traceAttributes(request: String): String
    fun matrix(request: String): String
}

/** The engine's own refusal: 442 is "no path". */
class EngineError(val code: Int, message: String) : Exception(message)

/** Builds requests the way docs/ROUTING-DATA-CONTRACT.md requires. */
object Requests {
    /** How gladly a bicycle uses roads with traffic, 0 to 1. */
    private const val QUIET = 0.2
    private const val DIRECT = 0.9

    /** With these three on, every mapped road counts, whatever the vehicle may use. */
    val EVERY_ROAD = JSONObject().put("ignore_restrictions", true).put("ignore_access", true).put("ignore_oneways", true)

    /** Something the route must not use: a point on the stretch of road, and which way it is barred. */
    data class Exclusion(val at: LatLon, val headingDeg: Int? = null)

    fun point(p: LatLon): JSONObject = JSONObject().put("lat", six(p.lat)).put("lon", six(p.lon))

    fun exclusion(e: Exclusion): JSONObject = point(e.at)
        // Without these two a point can close the crossing road, or a different road far away.
        .put("node_snap_tolerance", 0).put("search_cutoff", 10)
        .apply { e.headingDeg?.let { put("heading", it).put("heading_tolerance", 45) } }

    fun costingOptions(v: VehicleFigures, options: RouteOptions = RouteOptions()): JSONObject {
        val o = JSONObject()
        if (!v.type.motor) {
            // "Shortest" is left out: it would undo the choice of quiet ways.
            // On foot the shortest way, whatever it is like: the owner's choice.
            if (v.type == BaseType.WALKING) o.put("walking_speed", v.kmh).put("shortest", true)
            else o.put("bicycle_type", "Hybrid").put("cycling_speed", v.kmh).put("use_roads", if (v.quiet) QUIET else DIRECT)
            // A boat only where there is hardly another way: on foot the river buses in London are quicker than walking beside them.
            o.put("use_ferry", 0.0)
            return JSONObject().put(v.costing, o)
        }
        for (d in Dimension.entries) o.put(d.key, v[d])
        if (options.shortest) o.put("shortest", true)
        if (options.avoidTolls) o.put("use_tolls", 0.0)
        if (options.avoidMotorways) o.put("use_highways", 0.0)
        if (options.avoidFerries) o.put("use_ferry", 0.0)
        return JSONObject().put(v.costing, o)
    }

    fun route(
        stops: List<LatLon>,
        v: VehicleFigures,
        depart: LocalDateTime,
        options: RouteOptions = RouteOptions(),
        excluded: List<Exclusion> = emptyList(),
        startHeading: Double? = null,
    ): JSONObject {
        val places = JSONArray()
        stops.forEachIndexed { i, p ->
            val stop = point(p).put("search_filter", JSONObject().put("exclude_restricted", true))
            if (i == 0 && startHeading != null) {
                stop.put("heading", Geo.normalise(startHeading).roundToInt() % 360).put("heading_tolerance", 45)
            }
            places.put(stop)
        }
        val request = JSONObject()
            .put("locations", places)
            .put("costing", v.costing)
            .put("costing_options", costingOptions(v, options))
            .put("units", "kilometers")
            .put("directions_type", "maneuvers")
            .put("turn_lanes", true)
            // A time without prioritize_bidirectional makes the engine ignore "except for access".
            .put("date_time", JSONObject().put("type", 1).put("value", minute(depart)))
            .put("prioritize_bidirectional", true)
        if (excluded.isNotEmpty()) request.put("exclude_locations", JSONArray(excluded.map { exclusion(it) }))
        return request
    }

    /** Which roads a line follows. "edge_walk" follows an exact route; "map_snap" finds the nearest roads. */
    fun trace(points: List<LatLon>, match: String, costing: String, options: JSONObject, attributes: List<String>): JSONObject =
        JSONObject().put("shape", JSONArray(points.map { point(it) })).put("shape_match", match)
            .put("costing", costing).put("costing_options", JSONObject().put(costing, options))
            .put("filters", JSONObject().put("action", "include").put("attributes", JSONArray(attributes)))

    /** Roads that take longer than the map says: used less, never shut. For route requests only: it upsets the matrix. */
    fun slower(s: SlowStretch): List<JSONObject> = listOfNotNull(s.line, s.line.reversed().takeIf { s.dirs == 3 })
        .map { slower(it, s.factor) }

    fun slower(line: List<LatLon>, factor: Double): JSONObject = JSONObject().put("shape", Polyline.encode(line, 1e6)).put("factor", factor)

    private fun minute(t: LocalDateTime) = "%04d-%02d-%02dT%02d:%02d".format(java.util.Locale.ROOT, t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
    private fun six(v: Double) = Math.round(v * 1e6) / 1e6
}

/** Settings → Route options. */
data class RouteOptions(
    val shortest: Boolean = false,
    val avoidTolls: Boolean = false,
    val avoidMotorways: Boolean = false,
    val avoidFerries: Boolean = false,
    /** Drive through zones that charge. Otherwise they are avoided where the way round is short enough: see [ZonePlanner]. */
    val allowCharges: Boolean = false,
)
