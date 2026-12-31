package uk.co.findit.satnav.core

import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/** One piece of road between two junctions, as driven. */
class Edge(
    val id: Long, val way: Long,
    /** The way id in the tiles: a piece the build cut out of a way has its own. */
    val tileWay: Long,
    val names: List<String>, val roadClass: String, val use: String, val oneWay: Boolean,
    /** The part driven. Its own points: a road that had to be snapped has others than the route. */
    val line: List<LatLon>,
    /** Metres from the start of the leg to each end of it. */
    val fromM: Double, val toM: Double,
    /** Speeds the engine reckons with; trucks have their own on some roads (0: none). */
    val kmh: Double = 0.0, val truckKmh: Double = 0.0,
    /** How built-up it is round about, 0 to 15. */
    val density: Int = 0,
    /** In the engine's words; null: not known. */
    val surface: String? = null,
    val roundabout: Boolean = false,
    /** The other roads where this one ends: only filled in by [RoadLookup.withForks]. */
    val forks: List<Fork> = emptyList(),
) {
    internal fun shifted(m: Double) = Edge(id, way, tileWay, names, roadClass, use, oneWay, line, fromM + m, toM + m, kmh, truckKmh, density, surface, roundabout, forks)

    /** Not for through traffic: a drive, a car park, a track. */
    val minor: Boolean get() = isMinor(use)

    /** [sameName]: it carries on the name of the road that ends here. */
    class Fork(val headingDeg: Double, val minor: Boolean, val sameName: Boolean)

    internal companion object {
        fun isMinor(use: String) = use !in setOf("road", "ramp", "turn_channel")
    }
}

/** The nearest road to a place: the ways it may be (ids as in the tiles), the points on them, how far off it is, and its pieces. */
class TrueRoad(val ways: Set<Long>, val places: List<LatLon>, val offM: Double, val pieces: List<Edge> = emptyList())

/**
 * Questions about roads. The Android library leaves out the engine's own call for these ("locate"),
 * so they are answered from traces and short routes.
 */
class RoadLookup(
    private val engine: RouteEngine, private val splits: Map<Long, Long>,
    /** How much of a leg is asked about at a time. */
    private val pieceM: Double = 100_000.0,
) {
    private val trueRoads = HashMap<Pair<LatLon, Boolean>, TrueRoad?>()

    /** Engine way ids differ from OSM's where the build cut a way up. */
    private fun osmWay(id: Long): Long = splits[id] ?: id

    /**
     * The roads of a whole leg, or null when any part of it can't be told.
     *
     * The engine's exact walk calls itself once for every road: on a long leg it overflows the stack
     * and ends the app, which nothing can catch. So the leg is asked about in pieces. Neighbouring
     * pieces overlap, and the roads in the overlap are kept from both: nothing is lost at a join.
     */
    fun walkLeg(points: List<LatLon>, costing: String = "auto"): List<Edge>? {
        if (points.size < 2) return null
        val along = LegPlanner.lengths(points)
        val out = ArrayList<Edge>()
        var a = 0
        while (true) {
            var b = a + 1
            while (b < points.lastIndex && b - a < PIECE_POINTS && along[b + 1] - along[a] <= pieceM) b++
            val piece = points.subList(a, b + 1)
            // Now and then the exact walk loses its way.
            out += listOf("edge_walk", "map_snap").firstNotNullOfOrNull { how ->
                trace(piece, how, Requests.EVERY_ROAD, along[a], costing = costing)?.takeIf { covers(it, piece, along[b] - along[a]) }
            } ?: return null
            if (b == points.lastIndex) return out
            val start = a
            a = b
            while (a > start + 1 && along[b] - along[a] < OVERLAP_M) a--
        }
    }

    /**
     * Which of these roads [costing] may not use, by their place in the list, whatever the direction: a footpath by bicycle, say.
     * Asked in halves, because most of them usually are allowed.
     */
    fun barred(edges: List<Edge>, costing: String): Set<Int> {
        val out = HashSet<Int>()
        fun look(from: Int, to: Int) {
            if (from >= to || passable(edges.subList(from, to), costing)) return
            if (to - from == 1) { out.add(from); return }
            val middle = (from + to) / 2
            look(from, middle)
            look(middle, to)
        }
        look(0, edges.size)
        return out
    }

    private fun passable(edges: List<Edge>, costing: String): Boolean {
        val line = edges.first().line + edges.drop(1).flatMap { it.line.drop(1) }
        val length = Flat.length(line)
        // The exact walk overflows the stack on a long piece: see [walkLeg].
        if (line.size > PIECE_POINTS || length > pieceM) return false
        val found = trace(line, "edge_walk", ANY_RULE, costing = costing) ?: return false
        return abs(found.sumOf { Flat.length(it.line) } - length) < 2 + 0.02 * length
    }

    /** Do these roads follow the whole piece, from its first point to its last without a hole? */
    private fun covers(edges: List<Edge>, piece: List<LatLon>, metres: Double): Boolean {
        val lines = edges.map { it.line }.filter { it.size > 1 }
        return lines.isNotEmpty() && Flat.metres(lines.first().first(), piece.first()) < 50 && Flat.metres(lines.last().last(), piece.last()) < 50 &&
            lines.zipWithNext().all { (p, q) -> Flat.metres(p.last(), q.first()) < 1 } && abs(lines.sumOf { Flat.length(it) } - metres) <= 50 + 0.02 * metres
    }

    /** The roads of a short route just found, each with the others that may be driven into where it ends. */
    fun withForks(points: List<LatLon>): List<Edge>? {
        val length = Flat.length(points)
        for (how in listOf("edge_walk", "map_snap")) {
            val edges = trace(points, how, Requests.EVERY_ROAD, more = FORK_FIELDS)?.takeIf { it.isNotEmpty() } ?: continue
            if (edges.last().toM > length * 0.95 - 5) return edges
            // A route inside one road: the engine names it, but gives it no length.
            edges.singleOrNull()?.let { e ->
                return listOf(Edge(e.id, e.way, e.tileWay, e.names, e.roadClass, e.use, e.oneWay, points, 0.0, length, e.kmh, e.truckKmh, e.density, e.surface, e.roundabout))
            }
        }
        return null
    }

    /** The roads of a piece cut out of a leg, snapped to the roads again. */
    fun walk(points: List<LatLon>): List<Edge>? = trace(points, "walk_or_snap", Requests.EVERY_ROAD)

    /** [match]: how the engine is to find the roads (its own names). [fromM]: where the piece begins in the leg. */
    private fun trace(points: List<LatLon>, match: String, options: JSONObject, fromM: Double = 0.0, more: List<String> = emptyList(), costing: String = "auto"): List<Edge>? {
        val request = JSONObject().put("encoded_polyline", Polyline.encode(points, 1e6)).put("shape_match", match)
            .put("costing", costing).put("costing_options", JSONObject().put(costing, options))
            .put("filters", JSONObject().put("action", "include").put("attributes", JSONArray(EDGE_FIELDS + more)))
        val answer = try {
            JSONObject(engine.traceAttributes(request.toString()))
        } catch (e: EngineError) {
            return null
        }
        val line = Polyline.decode(answer.getString("shape"), 1e6)
        var run = fromM
        return answer.optJSONArray("edges")?.objects().orEmpty().map { e ->
            val part = line.subList(e.optInt("begin_shape_index", 0), minOf(e.optInt("end_shape_index", line.lastIndex), line.lastIndex) + 1)
            val before = run
            run += Flat.length(part)
            Edge(
                e.getLong("id"), osmWay(e.getLong("way_id")), e.getLong("way_id"),
                e.optJSONArray("names")?.let { n -> (0 until n.length()).map { n.getString(it) } }.orEmpty(),
                e.optString("road_class"), e.optString("use"), e.optString("traversability") != "both", part, before, run,
                e.optDouble("speed", 0.0), e.optDouble("truck_speed", 0.0), e.optInt("density", 0),
                e.optString("surface").takeIf { it.isNotEmpty() }, e.optBoolean("roundabout"),
                e.optJSONObject("end_node")?.optJSONArray("intersecting_edges")?.objects().orEmpty()
                    .filter { it.optString("driveability") == "both" || it.optString("driveability") == "forward" }
                    .map { Edge.Fork(it.optDouble("begin_heading", 0.0), Edge.isMinor(it.optString("use")), it.optBoolean("from_edge_name_consistency")) },
            )
        }.ifEmpty { null }
    }

    /**
     * The nearest road to [p] that a car may use at all, whatever its size, or null. Pieces that
     * join nothing in the map don't count: the engine passes over them by itself, unless both ends of
     * the short route lie on the same one. [farther] looks from a distance no such piece spans.
     */
    fun trueRoad(p: LatLon, farther: Boolean = false): TrueRoad? = trueRoads.getOrPut(p to farther) {
        // A short route from p starts on that road. Several, because it may be a junction.
        val starts = ArrayList<Pair<LatLon, Edge>>()
        val scale = if (farther) 12 else 1
        for ((north, east) in AROUND) {
            val to = LatLon(p.lat + north * scale, p.lon + east * scale)
            val points = tryRoute(p, to, "auto", ANY_RULE) ?: continue
            val road = if (points.size > 1) trace(points.take(6), "walk_or_snap", ANY_RULE)?.first() else null
            starts.add(points.first() to (road ?: continue))
        }
        val best = starts.minOfOrNull { Flat.metres(p, it.first) } ?: return@getOrPut null
        val near = starts.filter { Flat.metres(p, it.first) <= best + 1 }
        TrueRoad(near.map { it.second.tileWay }.toSet(), near.map { it.first }.distinct(), best, near.map { it.second }.distinctBy { it.id })
    }

    /** Is there a way for any motor vehicle at all, if every rule, limit and closure is ignored? */
    fun joined(a: LatLon, b: LatLon): Boolean {
        val anything = JSONObject(ANY_RULE.toString())
        for (d in Dimension.entries) anything.put(d.key, VehicleFigures.tiny(BaseType.CAR)[d])
        return tryRoute(a, b, "auto", anything) != null
    }

    /** A place on a road, and whether that is an ordinary one rather than a drive, an alley or a car park's. */
    class Nearby(val at: LatLon, val ordinary: Boolean)

    /** Places on other roads within [metres] of a stop, nearest first. Some may be on roads that lead nowhere. */
    fun round(stop: LatLon, metres: Double): List<Nearby> {
        val near = LinkedHashMap<Pair<Long, Long>, Nearby>()
        for (ring in RINGS_M.filter { it <= metres }) for (bearing in 0 until 360 step 45) {
            val p = snapped(Flat.offset(stop, bearing.toDouble(), ring)) ?: continue
            if (Flat.metres(p.at, stop) <= metres) near[Math.round(p.at.lat * 1e5) to Math.round(p.at.lon * 1e5)] = p
        }
        return near.values.sortedBy { Flat.metres(it.at, stop) }
    }

    /** The road beside a point. One question instead of the many of [trueRoad], but not as sure to be the nearest. */
    private fun snapped(p: LatLon): Nearby? {
        val request = Requests.trace(listOf(p, Flat.offset(p, 0.0, 5.0)), "map_snap", "auto", ANY_RULE, listOf("edge.use", "matched.point"))
        val answer = try {
            JSONObject(engine.traceAttributes(request.toString()))
        } catch (e: EngineError) {
            return null
        }
        val use = answer.optJSONArray("edges")?.optJSONObject(0)?.optString("use") ?: return null
        val at = answer.optJSONArray("matched_points")?.optJSONObject(0) ?: return null
        return if (at.has("lat")) Nearby(LatLon(at.getDouble("lat"), at.getDouble("lon")), use == "road") else null
    }

    /** Does the walk between two places go along one of these ways (ids as in the tiles)? True too when it can't be told. */
    fun walkPasses(a: LatLon, b: LatLon, ways: Set<Long>): Boolean {
        val edges = tryRoute(a, b, "pedestrian", JSONObject())?.let { walk(it) } ?: return true
        return edges.any { it.tileWay in ways }
    }

    private fun tryRoute(a: LatLon, b: LatLon, costing: String, options: JSONObject): List<LatLon>? {
        val request = JSONObject().put("locations", JSONArray().put(Requests.point(a)).put(Requests.point(b)))
            .put("costing", costing).put("costing_options", JSONObject().put(costing, options))
            .put("units", "kilometers").put("directions_type", "none")
        return try {
            val leg = JSONObject(engine.route(request.toString())).getJSONObject("trip").getJSONArray("legs").getJSONObject(0)
            Polyline.decode(leg.getString("shape"), 1e6)
        } catch (e: EngineError) {
            null
        }
    }

    /**
     * Where a record's point lies in these tiles, when they come from another map build: on a road
     * within 10 m, running the same way (either way round), that has the same way id or name.
     */
    fun find(s: Stretch): LatLon? {
        val rad = Math.toRadians(s.headingDeg.toDouble())
        val step = 5 / 111_195.0
        val ahead = LatLon(s.at.lat + step * Math.cos(rad), s.at.lon + step * Math.sin(rad) / Math.cos(Math.toRadians(s.at.lat)))
        val request = Requests.trace(listOf(s.at, ahead), "map_snap", "auto", Requests.EVERY_ROAD, PROBE_FIELDS)
        val answer = try {
            JSONObject(engine.traceAttributes(request.toString()))
        } catch (e: EngineError) {
            return null
        }
        val edge = answer.optJSONArray("edges")?.optJSONObject(0) ?: return null
        val points = answer.optJSONArray("matched_points")?.objects().orEmpty()
        if (points.size < 2 || points[0].optDouble("distance_from_trace_point", 99.0) > PLACE_M) return null
        val a = LatLon(points[0].getDouble("lat"), points[0].getDouble("lon"))
        val b = LatLon(points[1].getDouble("lat"), points[1].getDouble("lon"))
        if (Flat.metres(a, b) < 1) return null
        val turn = Flat.angle(Geo.bearingDegrees(a, b), s.headingDeg.toDouble())
        if (minOf(turn, abs(180 - turn)) > 30) return null
        val road = roadName(s.record.road)
        val names = edge.optJSONArray("names")?.let { n -> (0 until n.length()).map { roadName(n.getString(it)) } }.orEmpty()
        return a.takeIf { osmWay(edge.getLong("way_id")) == s.way || road.isNotEmpty() && road in names }
    }

    private companion object {
        const val PIECE_POINTS = 5_000
        const val OVERLAP_M = 1_000.0
        const val PLACE_M = 10.0
        /** How far from a stop to look for other roads. */
        val RINGS_M = listOf(25.0, 50.0, 100.0, 150.0, 250.0, 400.0)
        /** Every rule but one: roads that motor vehicles may not use at all are still left out. */
        val ANY_RULE: JSONObject = JSONObject().put("ignore_restrictions", true).put("ignore_oneways", true)
        /** Degrees north and east: about 400 m each way. */
        val AROUND = listOf(0.004 to 0.0, -0.004 to 0.0, 0.0 to 0.006, 0.0 to -0.006)
        val EDGE_FIELDS = listOf(
            "edge.id", "edge.way_id", "edge.names", "edge.use", "edge.road_class", "edge.traversability",
            "edge.begin_shape_index", "edge.end_shape_index", "edge.speed", "edge.truck_speed", "edge.density", "edge.surface", "shape",
        )
        val FORK_FIELDS = listOf(
            "edge.roundabout", "edge.end_node", "node.intersecting_edge.begin_heading", "node.intersecting_edge.driveability",
            "node.intersecting_edge.use", "node.intersecting_edge.from_edge_name_consistency",
        )
        val PROBE_FIELDS = listOf("edge.way_id", "edge.names", "matched.point", "matched.distance_from_trace_point", "matched.edge_index")
    }
}
