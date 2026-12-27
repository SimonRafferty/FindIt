package uk.co.findit.satnav.trails

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.co.findit.satnav.core.EngineError
import uk.co.findit.satnav.core.Flat
import uk.co.findit.satnav.core.LatLon
import uk.co.findit.satnav.core.Polyline
import uk.co.findit.satnav.core.RouteEngine

/** A piece of the mapped network a line follows. [proper]: a surfaced public road. */
class MappedPiece(val line: List<LatLon>, val proper: Boolean, val name: String?, /** Its end meets a proper road that it crosses. */ val crossesAtEnd: String?)

/** A place along a lane where it meets a proper road. Metres from the start of the lane, as driven. */
sealed class RoadMeeting {
    abstract val fromM: Double
    data class Crossing(override val fromM: Double, val road: String?) : RoadMeeting()
    /** The lane runs along the road: ordinary guidance takes over between the two. */
    data class Along(override val fromM: Double, val toM: Double, val road: String?, val line: List<LatLon>) : RoadMeeting()
}

/**
 * Fits drawn and sparse trails to the map's own roads and tracks, for their shape only: it says
 * nothing about who may use them. Uses the routing engine's map matching, so it needs the maps, and
 * it blocks: never call it from the UI thread.
 */
class RoadMatch(private val engine: RouteEngine) {
    class Result(
        /** What to store in [MyTrail.matched]. */
        val parts: List<LinePart>,
        /** Where it leaves ordinary roads: "Split into lanes". Each is a lane by itself. */
        val lanes: List<List<LatLon>>,
        /** Share of the length that was fitted with confidence. */
        val fitted: Double,
    )

    fun match(trail: MyTrail): Result {
        val parts = ArrayList<LinePart>()
        val lanes = ArrayList<List<LatLon>>()
        var lane = ArrayList<LatLon>()
        fun endLane() { if (Flat.length(lane) >= LANE_M) lanes.add(lane); lane = ArrayList() }
        for (segment in trail.segments) {
            var before: LatLon? = null
            for (run in runs(segment.map { it.at })) {
                // Said to be a gap, not hidden: a general direction, and its length counts.
                before?.let { parts.add(LinePart(listOf(it, run.first()), true)) }
                before = run.last()
                val pieces = if (run.size > 1) trace(run) else null
                val fitted = if (pieces == null) unmatched(run) else fit(run, pieces.flatMap { it.line })
                parts.addAll(fitted)
                // Splitting: keep what isn't on proper roads. A few metres of road between two lanes is a crossing.
                if (pieces != null) for (group in grouped(pieces)) {
                    val line = group.flatMap { it.line }
                    if (group.first().proper && Flat.length(line) > CROSSING_M) endLane() else lane.addAll(line)
                }
                endLane()
            }
            endLane()
        }
        val total = parts.sumOf { Flat.length(it.points) }
        return Result(parts, lanes, if (total <= 0) 0.0 else parts.filter { !it.approximate }.sumOf { Flat.length(it.points) } / total)
    }

    /** Where a lane, as driven, crosses or runs along proper roads, for what is said on it. Empty when that can't be told: then it stays quiet. */
    fun roads(line: List<LatLon>): List<RoadMeeting> = look(line).toSay(Flat.length(line))

    /** The same with what couldn't be told marked as such, and for a line of any length, with gaps. */
    fun look(line: List<LatLon>): RoadLook {
        val meetings = ArrayList<RoadMeeting>()
        val unchecked = ArrayList<Shapes.Span>()
        val gaps = ArrayList<Shapes.Span>()
        val whole = Flat.length(line)
        var from = 0.0
        var before: LatLon? = null
        for (run in runs(line)) {
            // The gap before it: nobody knows how it is driven.
            before?.let { Flat.metres(it, run.first()) }?.let { gaps.add(Shapes.Span(from, from + it)); from += it }
            before = run.last()
            look(run, from, meetings, unchecked)
            from += Flat.length(run)
        }
        // Roads at the two ends are where the lane begins and finishes, not crossings.
        return RoadLook(meetings.filter { it is RoadMeeting.Along || it.fromM > END_M && it.fromM < whole - END_M }, unchecked, gaps)
    }

    /** One bad place spoils the match of a long line: then its halves are tried, and theirs. */
    private fun look(run: List<LatLon>, from: Double, meetings: MutableList<RoadMeeting>, unchecked: MutableList<Shapes.Span>) {
        val own = Flat.length(run)
        if (own <= 0) return
        val pieces = trace(run)
        // Measured along the lane's own line, which may differ a little in length from the map's.
        val scale = own / (pieces?.sumOf { Flat.length(it.line) } ?: 0.0).coerceAtLeast(1.0)
        if (pieces != null && scale in 0.8..1.25) return meet(run, own, pieces, scale, from, meetings)
        var m = 0.0
        val middle = (1 until run.lastIndex).firstOrNull { m += Flat.metres(run[it - 1], run[it]); m >= own / 2 }
        if (own < LEAST_LOOK_M || middle == null) {
            unchecked.add(Shapes.Span(from, from + own))
            return
        }
        look(run.subList(0, middle + 1), from, meetings, unchecked)
        look(run.subList(middle, run.size), from + m, meetings, unchecked)
    }

    private fun meet(run: List<LatLon>, own: Double, pieces: List<MappedPiece>, scale: Double, before: Double, out: MutableList<RoadMeeting>) {
        /** The place on the lane of one on the map, near where the lengths put it: on a long line those drift apart. */
        fun placed(p: LatLon, expected: Double): Double {
            var best = Double.MAX_VALUE
            var found = expected
            var at = 0.0
            for ((a, b) in run.zipWithNext()) {
                val step = Flat.metres(a, b)
                if (at + step >= expected - DRIFT_M && at <= expected + DRIFT_M) {
                    val (t, off) = Flat.nearestOn(p, a, b)
                    if (off < best) { best = off; found = at + t * step }
                }
                at += step
            }
            return if (best < OFF_M * 1.5) found else expected
        }
        var at = 0.0
        for (group in grouped(pieces)) {
            val length = group.sumOf { Flat.length(it.line) } * scale
            val next = if (group.last() === pieces.last()) own else maxOf(at, placed(group.last().line.last(), at + length))
            if (group.first().proper) {
                val name = group.firstNotNullOfOrNull { it.name }
                out.add(if (length <= CROSSING_M) RoadMeeting.Crossing(before + at, group.first().name) else RoadMeeting.Along(before + at, before + next, name, group.flatMap { it.line }))
            } else {
                var here = at
                group.forEachIndexed { i, p ->
                    here += Flat.length(p.line) * scale
                    if (p.crossesAtEnd != null && i < group.lastIndex) out.add(RoadMeeting.Crossing(before + placed(p.line.last(), here), p.crossesAtEnd.ifEmpty { null }))
                }
            }
            at = next
        }
    }

    /** Is the vehicle, which has just come along [points], on a proper road now, and not only crossing one? */
    fun onRoad(points: List<LatLon>): Boolean {
        val pieces = (if (points.size > 1) trace(points, 20, 8) else null) ?: return false
        val road = pieces.takeLastWhile { it.proper }
        return road.sumOf { Flat.length(it.line) } >= ON_ROAD_M && road.any { p -> p.line.zipWithNext().any { (a, b) -> Flat.nearestOn(points.last(), a, b).second <= 15 } }
    }

    private fun grouped(pieces: List<MappedPiece>): List<List<MappedPiece>> {
        val out = ArrayList<ArrayList<MappedPiece>>()
        for (p in pieces) if (out.isNotEmpty() && out.last().last().proper == p.proper) out.last().add(p) else out.add(arrayListOf(p))
        return out
    }

    /** The roads and tracks that a line follows, or null when the engine finds none. */
    private fun trace(points: List<LatLon>, radiusM: Int = 60, accuracyM: Int = 20): List<MappedPiece>? {
        val request = JSONObject().put("encoded_polyline", Polyline.encode(points, 1e6)).put("shape_match", "map_snap").put("costing", "auto")
            // Every mapped road and track counts, whoever may use it.
            .put("costing_options", JSONObject().put("auto", JSONObject().put("ignore_restrictions", true).put("ignore_access", true).put("ignore_oneways", true)))
            .put("trace_options", JSONObject().put("search_radius", radiusM).put("gps_accuracy", accuracyM).put("breakage_distance", MOST_GAP_M + 500))
            .put("filters", JSONObject().put("action", "include").put("attributes", JSONArray(FIELDS)))
        val answer = try { JSONObject(engine.traceAttributes(request.toString())) } catch (e: EngineError) { return null } catch (e: JSONException) { return null }
        val shape = answer.optString("shape")
        if (Polyline.count(shape) < 2) return null
        val line = Polyline.decode(shape, 1e6)
        val edges = answer.optJSONArray("edges") ?: return null
        return (0 until edges.length()).mapNotNull { i ->
            val e = edges.getJSONObject(i)
            val from = e.optInt("begin_shape_index", 0)
            val to = minOf(e.optInt("end_shape_index", line.lastIndex), line.lastIndex)
            if (from >= to) return@mapNotNull null
            val name = e.optJSONArray("names")?.optString(0)?.takeIf { it.isNotEmpty() }
            val across = e.optJSONObject("end_node")?.optJSONArray("intersecting_edges")
            // The engine doesn't give the surface of the roads crossed. One of these classes is announced
            // even so: a crossing is always worth a word.
            val roads = if (across == null) 0 else (0 until across.length()).count { across.getJSONObject(it).let { x -> x.optString("road_class") in ROADS && x.optString("use") == "road" } }
            MappedPiece(line.subList(from, to + 1), proper(e, name), name, if (roads >= 2) "" else null)
        }.ifEmpty { null }
    }

    /**
     * The engine calls a minor road paved when the map doesn't say, and many green lanes are mapped as
     * minor roads. So one without a name or number is unclear, and stays part of the lane.
     */
    private fun proper(e: JSONObject, name: String?) = e.optString("road_class") in ROADS && e.optString("use") in setOf("road", "ramp", "turn_channel") &&
        e.optString("surface").startsWith("paved") && (name != null || e.optString("road_class") !in setOf("unclassified", "residential"))

    companion object {
        /** Never look for a way across a gap longer than this: it would be invented. */
        private const val MOST_GAP_M = 1_000
        /** Points further apart than this may cut a bend. */
        private const val SPARSE_M = 60.0
        private const val OFF_M = 40.0
        private const val CROSSING_M = 30.0
        private const val END_M = 25.0
        private const val LANE_M = 200.0
        private const val LEAST_LOOK_M = 600.0
        private const val DRIFT_M = 200.0
        private const val ON_ROAD_M = 60.0
        private val ROADS = setOf("motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential")
        private val FIELDS = listOf(
            "shape", "edge.names", "edge.road_class", "edge.use", "edge.surface", "edge.begin_shape_index", "edge.end_shape_index",
            "node.intersecting_edge.road_class", "node.intersecting_edge.use",
        )

        /** Recordings are dense enough to follow as they are. */
        fun needed(t: MyTrail): Boolean = t.origin != TrailOrigin.RECORDED && t.segments.any { s -> s.zipWithNext().any { (a, b) -> Flat.metres(a.at, b.at) > SPARSE_M } }

        /** Cuts a line where the points are too far apart to guess the way between them. */
        private fun runs(points: List<LatLon>): List<List<LatLon>> {
            val out = arrayListOf(arrayListOf<LatLon>())
            for (p in points) {
                if (out.last().isNotEmpty() && Flat.metres(out.last().last(), p) > MOST_GAP_M) out.add(arrayListOf())
                out.last().add(p)
            }
            return out
        }

        /** The points as they are: exact where they are close together, approximate where they aren't. */
        fun unmatched(points: List<LatLon>): List<LinePart> =
            joined(points.zipWithNext().filter { (a, b) -> a != b }.map { (a, b) -> LinePart(listOf(a, b), Flat.metres(a, b) > SPARSE_M) })

        /**
         * Between each two points, the map's line where it is believable: both points lie close to it, and
         * it isn't much longer than the straight line. Otherwise the straight line, marked approximate.
         */
        internal fun fit(points: List<LatLon>, road: List<LatLon>): List<LinePart> {
            val along = DoubleArray(road.size)
            for (i in 1 until road.size) along[i] = along[i - 1] + Flat.metres(road[i - 1], road[i])
            // A jump inside the engine's answer is a hole in the match, not a road.
            val broken = (1 until road.size).filter { along[it] - along[it - 1] > 150 && Flat.metres(road[it - 1], road[it]) > 150 }.map { along[it] }
            var from = 0.0
            // Straight-line metres since the last point that had a place: how far on to look.
            var since = 0.0
            var placed = false
            val places = points.mapIndexed { i, p ->
                if (i > 0) since += Flat.metres(points[i - 1], p)
                val reach = if (!placed) Double.MAX_VALUE else from + 1.7 * since + 150
                var best = Double.MAX_VALUE
                var at = from
                for (k in 1 until road.size) {
                    if (along[k] < from || along[k - 1] > reach) continue
                    val (t, off) = Flat.nearestOn(p, road[k - 1], road[k])
                    val here = maxOf(from, along[k - 1] + t * (along[k] - along[k - 1]))
                    // The first good place wins over a slightly better one further on, where a line crosses itself.
                    if (off < best - 5) { best = off; at = here }
                }
                if (best > OFF_M) return@mapIndexed null
                from = at
                since = 0.0
                placed = true
                at
            }
            val out = ArrayList<LinePart>()
            for (i in 1 until points.size) {
                val a = places[i - 1]
                val b = places[i]
                val straight = Flat.metres(points[i - 1], points[i])
                if (straight == 0.0) continue
                val sound = a != null && b != null && b - a <= maxOf(1.6 * straight, straight + 80) && b - a >= 0.8 * straight - 2 * OFF_M && b > a && broken.none { it > a && it - 150 < b }
                out.add(
                    if (sound) LinePart(cut(road, along, a!!, b!!), false)
                    else LinePart(listOf(points[i - 1], points[i]), straight > SPARSE_M),
                )
            }
            return joined(out)
        }

        private fun cut(road: List<LatLon>, along: DoubleArray, a: Double, b: Double): List<LatLon> =
            listOf(Flat.at(road, a)) + road.indices.filter { along[it] > a && along[it] < b }.map { road[it] } + Flat.at(road, b)

        /** Neighbours of the same kind become one part. */
        private fun joined(parts: List<LinePart>): List<LinePart> {
            val out = ArrayList<LinePart>()
            for (p in parts) {
                val last = out.lastOrNull()
                if (last != null && last.approximate == p.approximate && Flat.metres(last.points.last(), p.points.first()) < 1) {
                    out[out.lastIndex] = LinePart(last.points + p.points.drop(1), p.approximate)
                } else out.add(p)
            }
            return out
        }
    }
}

/** Names for recordings, from the junction nearest the start. Works offline. */
object TrailNames {
    /** [streets]: named or numbered roads near the start, nearest first, with how far away. [place]: the nearest town or village. */
    fun forStart(streets: List<Pair<String, Double>>, place: String?, start: java.time.LocalDateTime): String {
        val near = streets.filter { it.first.isNotBlank() && it.second <= NEAR_M }.map { it.first }.distinct()
        return SafeText.name(
            when {
                near.size > 1 -> "${near[0]} - ${near[1]}"
                near.size == 1 -> near[0]
                !place.isNullOrBlank() -> "Lane near $place"
                else -> "Recording " + start.format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy HH.mm", java.util.Locale.UK))
            },
        )
    }

    private const val NEAR_M = 300.0
}
